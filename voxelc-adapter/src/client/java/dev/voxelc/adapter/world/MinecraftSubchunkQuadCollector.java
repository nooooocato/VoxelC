package dev.voxelc.adapter.world;

import com.mojang.blaze3d.vertex.QuadInstance;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.QuadLodBaker;
import dev.voxelc.core.material.CutoutAlphaMaskRegistry;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.joml.Vector3fc;

/**
 * Lights, tints, and packs Stream 1 {@link BakedQuad}s and fluid sprite UVs for
 * {@link MinecraftSubchunkSource}.
 */
final class MinecraftSubchunkQuadCollector {

    private final SectionPos sectionPos;
    private final RenderSectionRegion region;
    private final CutoutAlphaMaskRegistry cutoutAlphaMaskRegistry;
    private final CutoutSpriteMaskCache cutoutSpriteMasks;
    private final BlockModelLighter modelLighter = new BlockModelLighter();
    private final SmoothBlockLighter smoothLighter = new SmoothBlockLighter();
    private final QuadInstance quadInstance = new QuadInstance();
    private final ColumnTintCache columnTintCache = new ColumnTintCache();

    MinecraftSubchunkQuadCollector(
            SectionPos sectionPos,
            RenderSectionRegion region,
            CutoutAlphaMaskRegistry cutoutAlphaMaskRegistry,
            CutoutSpriteMaskCache cutoutSpriteMasks) {
        this.sectionPos = sectionPos;
        this.region = region;
        this.cutoutAlphaMaskRegistry = cutoutAlphaMaskRegistry;
        this.cutoutSpriteMasks = cutoutSpriteMasks;
    }

    void prepareBlockAo(BlockState state, int wx, int wy, int wz) {
        smoothLighter.prepareBlock(region, state, wx, wy, wz);
    }

    int getOrComputeWaterTint(int lx, int lz, BlockPos pos) {
        return columnTintCache.getOrComputeWater(
                lx, lz, () -> region.getBlockTint(pos, BiomeColors.WATER_COLOR_RESOLVER));
    }

    int resolveBlockQuadTintRgb(
            BlockPos pos, BlockState state, int tintIndex, boolean foliageTint) {
        int lx = pos.getX() - sectionPos.minBlockX();
        int lz = pos.getZ() - sectionPos.minBlockZ();
        return columnTintCache.getOrComputeBlockTint(lx, lz, state, tintIndex, foliageTint, () -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getBlockColors() != null) {
                BlockTintSource src = mc.getBlockColors().getTintSource(state, tintIndex);
                // Match vanilla BlockColors: unregistered tintIndex (e.g. stonecutter saw) returns white.
                return src != null ? src.colorInWorld(state, region, pos) : 0xFFFFFF;
            }
            return region.getBlockTint(
                    pos,
                    foliageTint ? BiomeColors.FOLIAGE_COLOR_RESOLVER : BiomeColors.GRASS_COLOR_RESOLVER);
        });
    }

    static boolean isBakedEmissiveQuad(
            boolean profileEmissive, int stateLightEmission, int quadLightEmission) {
        return profileEmissive || stateLightEmission > 0 || quadLightEmission > 0;
    }

    static QuadDirection resolveEffectiveCardinalHint(
            QuadDirection cullFaceDir,
            QuadDirection quadNormalDir,
            float euX, float euY, float euZ,
            float evX, float evY, float evZ) {
        if (cullFaceDir == null) {
            return null;
        }
        float nx = euY * evZ - euZ * evY;
        float ny = euZ * evX - euX * evZ;
        float nz = euX * evY - euY * evX;
        float lenSq = nx * nx + ny * ny + nz * nz;
        QuadDirection candidate = quadNormalDir != null ? quadNormalDir : cullFaceDir;
        float dot = nx * candidate.normalX() + ny * candidate.normalY() + nz * candidate.normalZ();
        if (lenSq > 1e-10f && (dot * dot) > 0.98f * lenSq) {
            return candidate;
        }
        return null;
    }

    void collectLitStaticQuads(
            List<BakedQuad> quads,
            BlockPos pos,
            BlockState state,
            float baseX, float baseY, float baseZ,
            QuadDirection dirHint,
            boolean foliageTint,
            int layer,
            boolean emissive,
            boolean useAo,
            List<SubchunkExtractor.StaticModelQuad> out) {
        if (quads.isEmpty()) {
            return;
        }
        for (BakedQuad q : quads) {
            int quadEmission = q.materialInfo().lightEmission();
            boolean fullBright = emissive || quadEmission >= 15;
            boolean useBakedEmissive = isBakedEmissiveQuad(emissive, state.getLightEmission(), quadEmission);
            int shadeWord;
            int lightWord;
            if (useAo) {
                SmoothBlockLighter.BakedQuadLight baked =
                        smoothLighter.lightQuadAo(q, quadEmission, fullBright);
                shadeWord = baked.shadeWord();
                lightWord = baked.lightWord();
            } else {
                quadInstance.setColor(0xFFFFFFFF);
                quadInstance.setLightCoords(0);
                modelLighter.prepareQuadFlat(
                        region, state, pos, BlockModelLighter.CHECK_LIGHT, q, quadInstance);
                shadeWord = 0;
                lightWord = 0;
                for (int c = 0; c < 4; c++) {
                    // Clamp shade byte to >= 1 so v2_types.hasBakedVertexLight() remains true.
                    int shadeByte = Math.max(1, quadInstance.getColor(c) & 0xFF);
                    int lightByte;
                    if (fullBright) {
                        lightByte = 0xFF;
                    } else {
                        int lc = quadInstance.getLightCoordsWithEmission(c, quadEmission);
                        int blk = Math.clamp((LightCoordsUtil.smoothBlock(lc) + 8) >> 4, 0, 15);
                        int sky = Math.clamp((LightCoordsUtil.smoothSky(lc) + 8) >> 4, 0, 15);
                        lightByte = (sky << 4) | blk;
                    }
                    shadeWord |= (shadeByte & 0xFF) << (c * 8);
                    lightWord |= (lightByte & 0xFF) << (c * 8);
                }
            }

            Vector3fc p0 = q.position0();
            Vector3fc p1 = q.position(1);
            Vector3fc p3 = q.position(3);
            long uv0 = q.packedUV0();
            long uv1 = q.packedUV(1);
            long uv3 = q.packedUV(3);
            float u0 = UVPair.unpackU(uv0);
            float v0 = UVPair.unpackV(uv0);
            float duU = UVPair.unpackU(uv1) - u0;
            float dvU = UVPair.unpackV(uv1) - v0;
            float duV = UVPair.unpackU(uv3) - u0;
            float dvV = UVPair.unpackV(uv3) - v0;
            float p0x = p0.x();
            float p0y = p0.y();
            float p0z = p0.z();
            float p1x = p1.x();
            float p1y = p1.y();
            float p1z = p1.z();
            float p3x = p3.x();
            float p3y = p3.y();
            float p3z = p3.z();
            float euX = p1x - p0x;
            float euY = p1y - p0y;
            float euZ = p1z - p0z;
            float evX = p3x - p0x;
            float evY = p3y - p0y;
            float evZ = p3z - p0z;
            QuadDirection quadNormalDir = q.direction() != null ? fromMcDirection(q.direction()) : null;
            // When cullface == null, orient axis-aligned BakedQuads outward using q.direction() so
            // solid-backed overlay detection and backface culling agree with Minecraft's face normal.
            if (dirHint == null && quadNormalDir != null) {
                float nx = euY * evZ - euZ * evY;
                float ny = euZ * evX - euX * evZ;
                float nz = euX * evY - euY * evX;
                float dot = nx * quadNormalDir.normalX()
                        + ny * quadNormalDir.normalY()
                        + nz * quadNormalDir.normalZ();
                float lenSq = nx * nx + ny * ny + nz * nz;
                if (lenSq > 1e-10f && (dot * dot) > 0.81f * lenSq && dot < 0.0f) {
                    float tx = p1x;
                    float ty = p1y;
                    float tz = p1z;
                    p1x = p3x;
                    p1y = p3y;
                    p1z = p3z;
                    p3x = tx;
                    p3y = ty;
                    p3z = tz;
                    euX = p1x - p0x;
                    euY = p1y - p0y;
                    euZ = p1z - p0z;
                    evX = p3x - p0x;
                    evY = p3y - p0y;
                    evZ = p3z - p0z;
                    float tu = duU;
                    float tv = dvU;
                    duU = duV;
                    dvU = dvV;
                    duV = tu;
                    dvV = tv;
                    shadeWord = QuadLodBaker.swapCorners1And3(shadeWord);
                    lightWord = QuadLodBaker.swapCorners1And3(lightWord);
                }
            }
            QuadDirection effectiveDirHint = resolveEffectiveCardinalHint(
                    dirHint, quadNormalDir, euX, euY, euZ, evX, evY, evZ);

            int packedColor = 0xFFFFFFFF;
            if (q.materialInfo().isTinted()) {
                int rgb = resolveBlockQuadTintRgb(pos, state, q.materialInfo().tintIndex(), foliageTint);
                int r = (rgb >>> 16) & 0xFF;
                int g = (rgb >>> 8) & 0xFF;
                int b = rgb & 0xFF;
                packedColor = 0xFF000000 | (b << 16) | (g << 8) | r;
            }
            int quadLayer = resolveQuadRenderLayer(q, layer);
            int cutoutMaskId = cutoutSpriteMasks.resolveCutoutMaskId(
                    q, quadLayer, fullBright, u0, v0, duU, dvU, duV, dvV, cutoutAlphaMaskRegistry);
            out.add(new SubchunkExtractor.StaticModelQuad(
                    baseX + p0x, baseY + p0y, baseZ + p0z,
                    baseX + p1x, baseY + p1y, baseZ + p1z,
                    baseX + p3x, baseY + p3y, baseZ + p3z,
                    quadLayer, useBakedEmissive, effectiveDirHint, packedColor, cutoutMaskId,
                    u0, v0, duU, dvU, duV, dvV,
                    shadeWord, lightWord));
        }
    }

    static QuadDirection fromMcDirection(Direction dir) {
        return switch (dir) {
            case EAST -> QuadDirection.EAST;
            case WEST -> QuadDirection.WEST;
            case UP -> QuadDirection.UP;
            case DOWN -> QuadDirection.DOWN;
            case SOUTH -> QuadDirection.SOUTH;
            case NORTH -> QuadDirection.NORTH;
        };
    }

    private static int resolveQuadRenderLayer(BakedQuad quad, int fallbackLayer) {
        ChunkSectionLayer mcLayer = quad.materialInfo().layer();
        if (mcLayer == null) {
            return fallbackLayer;
        }
        return switch (mcLayer) {
            case SOLID -> GeneralQuadLayout.LAYER_OPAQUE;
            case CUTOUT -> GeneralQuadLayout.LAYER_CUTOUT;
            case TRANSLUCENT -> GeneralQuadLayout.LAYER_TRANSLUCENT;
        };
    }

    static float[] resolveFluidModelUv(FluidQuadExtractor.FluidKind fluidKind, boolean flowing) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getModelManager() != null) {
                FluidState fs = fluidKind == FluidQuadExtractor.FluidKind.LAVA
                        ? Fluids.LAVA.defaultFluidState()
                        : Fluids.WATER.defaultFluidState();
                var fluidModelSet = mc.getModelManager().getFluidStateModelSet();
                if (fluidModelSet != null) {
                    var fm = fluidModelSet.get(fs);
                    if (fm != null) {
                        var mat = flowing ? fm.flowingMaterial() : fm.stillMaterial();
                        if (mat == null) {
                            mat = fm.stillMaterial();
                        }
                        if (mat != null && mat.sprite() != null) {
                            var s = mat.sprite();
                            return flowing
                                    ? new float[]{s.getU0(), s.getV0(), s.getU(0.5f), s.getV(0.5f)}
                                    : new float[]{s.getU0(), s.getV0(), s.getU1(), s.getV1()};
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return new float[]{0f, 0f, 1f, 1f};
    }
}
