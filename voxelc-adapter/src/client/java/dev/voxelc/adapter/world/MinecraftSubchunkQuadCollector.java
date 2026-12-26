package dev.voxelc.adapter.world;

import com.mojang.blaze3d.vertex.QuadInstance;
import dev.voxelc.adapter.lod.CutoutSpriteMaskHelper;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.lod.Stream1InputQuadBuffer;
import dev.voxelc.lod.TopologicalQuadClassifier;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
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
 * Lights, tints, and packs Stream 1 {@link BakedQuad}s and fluid sprite UVs for {@link
 * MinecraftSubchunkSource}.
 */
public final class MinecraftSubchunkQuadCollector {

    private SectionPos sectionPos;
    private BlockAndTintGetter region;
    private MacroMaskRegistry cutoutAlphaMaskRegistry;
    private BlockMaterialRegistry blockMaterials;
    private final BlockModelLighter modelLighter = new BlockModelLighter();
    private final SmoothBlockLighter smoothLighter = new SmoothBlockLighter();
    private final QuadInstance quadInstance = new QuadInstance();
    private final ColumnTintCache columnTintCache = new ColumnTintCache();
    private final SpriteMaskCache spriteMaskCache = new SpriteMaskCache();

    /**
     * Per-thread direct-mapped identity cache avoiding {@code Identifier.toString()} on cutout
     * quads.
     */
    private static final class SpriteMaskCache {
        private static final int SIZE = 64;
        private static final int MASK = SIZE - 1;
        private final TextureAtlasSprite[] sprites = new TextureAtlasSprite[SIZE];
        private final int[] normalIds = new int[SIZE];
        private final int[] transposedIds = new int[SIZE];
        private MacroMaskRegistry boundRegistry;
        private int boundMaskCount = -1;

        SpriteMaskCache() {
            Arrays.fill(normalIds, -1);
            Arrays.fill(transposedIds, -1);
        }

        private static int slot(TextureAtlasSprite sprite) {
            return (System.identityHashCode(sprite) * 0x9E3779B9) >>> 26;
        }

        void clear() {
            Arrays.fill(sprites, null);
            Arrays.fill(normalIds, -1);
            Arrays.fill(transposedIds, -1);
            boundRegistry = null;
            boundMaskCount = -1;
        }

        int resolve(
                MacroMaskRegistry registry,
                TextureAtlasSprite sprite,
                CutoutSpriteMaskHelper.UvOrientation orientation,
                boolean fullBright) {
            int countNow = registry.size();
            if (registry != boundRegistry || countNow != boundMaskCount) {
                clear();
                boundRegistry = registry;
                boundMaskCount = countNow;
            }
            boolean transposed = orientation == CutoutSpriteMaskHelper.UvOrientation.TRANSPOSED;
            int idx = slot(sprite) & MASK;
            if (sprites[idx] == sprite) {
                int cached = transposed ? transposedIds[idx] : normalIds[idx];
                if (cached >= 0) {
                    return cached;
                }
            } else {
                sprites[idx] = sprite;
                normalIds[idx] = -1;
                transposedIds[idx] = -1;
            }
            int resolved =
                    resolveMaskIdForOrientation(
                            registry, sprite.contents().name().toString(), orientation, fullBright);
            boundMaskCount = registry.size();
            if (transposed) {
                transposedIds[idx] = resolved;
            } else {
                normalIds[idx] = resolved;
            }
            return resolved;
        }
    }

    MinecraftSubchunkQuadCollector(
            SectionPos sectionPos,
            BlockAndTintGetter region,
            MacroMaskRegistry cutoutAlphaMaskRegistry) {
        this(sectionPos, region, cutoutAlphaMaskRegistry, null);
    }

    MinecraftSubchunkQuadCollector(
            SectionPos sectionPos,
            BlockAndTintGetter region,
            MacroMaskRegistry cutoutAlphaMaskRegistry,
            BlockMaterialRegistry blockMaterials) {
        rebind(sectionPos, region, cutoutAlphaMaskRegistry, blockMaterials);
    }

    void rebind(
            SectionPos sectionPos,
            BlockAndTintGetter region,
            MacroMaskRegistry cutoutAlphaMaskRegistry) {
        rebind(sectionPos, region, cutoutAlphaMaskRegistry, null);
    }

    void rebind(
            SectionPos sectionPos,
            BlockAndTintGetter region,
            MacroMaskRegistry cutoutAlphaMaskRegistry,
            BlockMaterialRegistry blockMaterials) {
        this.sectionPos = sectionPos;
        this.region = region;
        this.cutoutAlphaMaskRegistry = cutoutAlphaMaskRegistry;
        this.blockMaterials = blockMaterials;
        this.columnTintCache.reset();
    }

    void clearTransientRefs() {
        this.sectionPos = null;
        this.region = null;
        this.cutoutAlphaMaskRegistry = null;
        this.blockMaterials = null;
        this.smoothLighter.clearLevelRef();
        this.columnTintCache.reset();
        this.spriteMaskCache.clear();
    }

    void prepareBlockAo(BlockState state, int wx, int wy, int wz) {
        smoothLighter.prepareBlock(region, state, wx, wy, wz);
    }

    int getOrComputeWaterTint(int lx, int lz, BlockPos pos) {
        int cached = columnTintCache.lookupWater(lx, lz);
        if (cached != -1) {
            return cached;
        }
        int rgb = region.getBlockTint(pos, BiomeColors.WATER_COLOR_RESOLVER) & 0xFFFFFF;
        columnTintCache.putWater(lx, lz, rgb);
        return rgb;
    }

    int resolveBlockQuadTintRgb(
            BlockPos pos, BlockState state, int tintIndex, boolean foliageTint) {
        int lx = pos.getX() - sectionPos.minBlockX();
        int lz = pos.getZ() - sectionPos.minBlockZ();
        int cached = columnTintCache.lookupBlockTint(lx, lz, state, tintIndex, foliageTint);
        if (cached != Integer.MIN_VALUE) {
            return cached;
        }
        int rgb;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getBlockColors() != null) {
            BlockTintSource src = mc.getBlockColors().getTintSource(state, tintIndex);
            // Match vanilla BlockColors: unregistered tintIndex (e.g. stonecutter saw) returns
            // white.
            rgb = src != null ? src.colorInWorld(state, region, pos) : 0xFFFFFF;
        } else {
            rgb =
                    region.getBlockTint(
                            pos,
                            foliageTint
                                    ? BiomeColors.FOLIAGE_COLOR_RESOLVER
                                    : BiomeColors.GRASS_COLOR_RESOLVER);
        }
        columnTintCache.putBlockTint(lx, lz, state, tintIndex, foliageTint, rgb);
        return rgb;
    }

    static boolean isBakedEmissiveQuad(
            boolean profileEmissive, int stateLightEmission, int quadLightEmission) {
        return profileEmissive
                || stateLightEmission >= TopologicalQuadClassifier.EMISSIVE_PROTECT_MIN_LIGHT
                || quadLightEmission >= TopologicalQuadClassifier.EMISSIVE_PROTECT_MIN_LIGHT;
    }

    static QuadDirection resolveEffectiveCardinalHint(
            QuadDirection cullFaceDir,
            QuadDirection quadNormalDir,
            float euX,
            float euY,
            float euZ,
            float evX,
            float evY,
            float evZ) {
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
            float baseX,
            float baseY,
            float baseZ,
            QuadDirection dirHint,
            boolean foliageTint,
            int layer,
            boolean emissive,
            boolean useAo,
            List<SubchunkExtractor.StaticModelQuad> out) {
        if (quads.isEmpty()) {
            return;
        }
        Stream1InputQuadBuffer tmp = new Stream1InputQuadBuffer(quads.size());
        collectLitStaticQuadsInto(
                quads,
                pos,
                state,
                baseX,
                baseY,
                baseZ,
                dirHint,
                foliageTint,
                layer,
                emissive,
                useAo,
                tmp);
        for (int i = 0; i < tmp.size(); i++) {
            out.add(toStaticModelQuad(tmp, i));
        }
    }

    void collectLitStaticQuadsInto(
            List<BakedQuad> quads,
            BlockPos pos,
            BlockState state,
            float baseX,
            float baseY,
            float baseZ,
            QuadDirection dirHint,
            boolean foliageTint,
            int layer,
            boolean emissive,
            boolean useAo,
            Stream1InputQuadBuffer out) {
        if (quads.isEmpty()) {
            return;
        }
        int stateEmission = state.getLightEmission();
        for (int qi = 0; qi < quads.size(); qi++) {
            BakedQuad q = quads.get(qi);
            int quadEmission = q.materialInfo().lightEmission();
            boolean fullBright = emissive || quadEmission >= 15;
            boolean useBakedEmissive = isBakedEmissiveQuad(emissive, stateEmission, quadEmission);
            int shadeWord;
            int lightWord;
            if (useAo) {
                long packed = smoothLighter.lightQuadAoPacked(q, quadEmission, fullBright);
                shadeWord = (int) (packed >>> 32);
                lightWord = (int) packed;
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
            float p0x = p0.x(), p0y = p0.y(), p0z = p0.z();
            float p1x = p1.x(), p1y = p1.y(), p1z = p1.z();
            float p3x = p3.x(), p3y = p3.y(), p3z = p3.z();
            float euX = p1x - p0x, euY = p1y - p0y, euZ = p1z - p0z;
            float evX = p3x - p0x, evY = p3y - p0y, evZ = p3z - p0z;
            QuadDirection quadNormalDir =
                    q.direction() != null ? fromMcDirection(q.direction()) : null;
            QuadDirection effectiveDirHint =
                    resolveEffectiveCardinalHint(
                            dirHint, quadNormalDir, euX, euY, euZ, evX, evY, evZ);
            // Canonicalize winding BEFORE cutout-mask UV classification so Stream1QuadEncoder never
            // flips edgeU<->edgeV (IDENTITY<->TRANSPOSED) after resolveCutoutMaskId has selected a
            // mask.
            QuadDirection orientDir =
                    effectiveDirHint != null
                            ? effectiveDirHint
                            : (dirHint == null ? quadNormalDir : null);
            if (orientDir != null) {
                float nx = euY * evZ - euZ * evY;
                float ny = euZ * evX - euX * evZ;
                float nz = euX * evY - euY * evX;
                float dot =
                        nx * orientDir.normalX()
                                + ny * orientDir.normalY()
                                + nz * orientDir.normalZ();
                float lenSq = nx * nx + ny * ny + nz * nz;
                boolean shouldFlip =
                        effectiveDirHint != null
                                ? (dot < 0.0f)
                                : (lenSq > 1e-10f && (dot * dot) > 0.81f * lenSq && dot < 0.0f);
                if (shouldFlip) {
                    float tx = p1x, ty = p1y, tz = p1z;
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
                    float tu = duU, tv = dvU;
                    duU = duV;
                    dvU = dvV;
                    duV = tu;
                    dvV = tv;
                    shadeWord = GeneralQuadLayout.swapCorners1And3(shadeWord);
                    lightWord = GeneralQuadLayout.swapCorners1And3(lightWord);
                }
            }

            int packedColor = 0xFFFFFFFF;
            if (q.materialInfo().isTinted()) {
                int rgb =
                        resolveBlockQuadTintRgb(
                                pos, state, q.materialInfo().tintIndex(), foliageTint);
                packedColor =
                        0xFF000000 | ((rgb & 0xFF) << 16) | (rgb & 0xFF00) | ((rgb >>> 16) & 0xFF);
            }
            int quadLayer = resolveQuadRenderLayer(q, layer);
            int cutoutMaskId =
                    resolveCutoutMaskId(q, quadLayer, fullBright, u0, v0, duU, dvU, duV, dvV);
            int materialId = 0;
            if (quadLayer == GeneralQuadLayout.LAYER_CUTOUT && blockMaterials != null) {
                TextureAtlasSprite sprite = q.materialInfo().sprite();
                if (sprite != null
                        && sprite.contents() != null
                        && !sprite.contents().isAnimated()) {
                    int promotedId = blockMaterials.resolvePromotedTierACutoutMaterialId(sprite);
                    if (promotedId > 0) {
                        float su0 = sprite.getU0();
                        float sv0 = sprite.getV0();
                        float su1 = sprite.getU1();
                        float sv1 = sprite.getV1();
                        float suSpan = su1 - su0;
                        float svSpan = sv1 - sv0;
                        float u2 = u0 + duU + duV;
                        float v2 = v0 + dvU + dvV;
                        float minU = Math.min(Math.min(u0, u0 + duU), Math.min(u0 + duV, u2));
                        float maxU = Math.max(Math.max(u0, u0 + duU), Math.max(u0 + duV, u2));
                        float minV = Math.min(Math.min(v0, v0 + dvU), Math.min(v0 + dvV, v2));
                        float maxV = Math.max(Math.max(v0, v0 + dvU), Math.max(v0 + dvV, v2));
                        if (suSpan > 1e-6f
                                && svSpan > 1e-6f
                                && minU >= su0 - 1e-3f
                                && maxU <= su1 + 1e-3f
                                && minV >= sv0 - 1e-3f
                                && maxV <= sv1 + 1e-3f) {
                            float invU = 1.0f / suSpan;
                            float invV = 1.0f / svSpan;
                            u0 = (u0 - su0) * invU;
                            v0 = (v0 - sv0) * invV;
                            duU *= invU;
                            dvU *= invV;
                            duV *= invU;
                            dvV *= invV;
                            materialId = promotedId;
                        }
                    }
                }
            }
            out.add(
                    baseX + p0x,
                    baseY + p0y,
                    baseZ + p0z,
                    baseX + p1x,
                    baseY + p1y,
                    baseZ + p1z,
                    baseX + p3x,
                    baseY + p3y,
                    baseZ + p3z,
                    quadLayer,
                    useBakedEmissive,
                    effectiveDirHint,
                    packedColor,
                    cutoutMaskId,
                    u0,
                    v0,
                    duU,
                    dvU,
                    duV,
                    dvV,
                    shadeWord,
                    lightWord,
                    materialId);
        }
    }

    private int resolveCutoutMaskId(
            BakedQuad q,
            int quadLayer,
            boolean fullBright,
            float u0,
            float v0,
            float duU,
            float dvU,
            float duV,
            float dvV) {
        if (q == null
                || quadLayer != GeneralQuadLayout.LAYER_CUTOUT
                || cutoutAlphaMaskRegistry == null) {
            return 0;
        }
        TextureAtlasSprite sprite = q.materialInfo().sprite();
        if (sprite == null || sprite.contents() == null || sprite.contents().isAnimated()) {
            return 0;
        }
        CutoutSpriteMaskHelper.UvOrientation orientation =
                CutoutSpriteMaskHelper.classifyFullStaticSpriteUv(
                        u0,
                        v0,
                        duU,
                        dvU,
                        duV,
                        dvV,
                        sprite.getU0(),
                        sprite.getV0(),
                        sprite.getU1(),
                        sprite.getV1(),
                        false);
        if (orientation == CutoutSpriteMaskHelper.UvOrientation.NONE) {
            return 0;
        }
        return spriteMaskCache.resolve(cutoutAlphaMaskRegistry, sprite, orientation, fullBright);
    }

    public static int resolveMaskIdForOrientation(
            MacroMaskRegistry registry,
            String spriteKey,
            CutoutSpriteMaskHelper.UvOrientation orientation,
            boolean fullBright) {
        if (registry == null
                || spriteKey == null
                || spriteKey.isEmpty()
                || orientation == null
                || orientation == CutoutSpriteMaskHelper.UvOrientation.NONE) {
            return 0;
        }
        boolean transposed = orientation == CutoutSpriteMaskHelper.UvOrientation.TRANSPOSED;
        int id =
                transposed
                        ? registry.findOrCreateTransposedMaskId(
                                spriteKey, GeneralQuadLayout.ALPHA_CUTOFF_0_5)
                        : registry.findMaskId(spriteKey, GeneralQuadLayout.ALPHA_CUTOFF_0_5);
        if (id > 0) {
            return id;
        }
        return transposed
                ? registry.findOrCreateTransposedMaskId(
                        spriteKey, GeneralQuadLayout.ALPHA_CUTOFF_0_1)
                : registry.findMaskId(spriteKey, GeneralQuadLayout.ALPHA_CUTOFF_0_1);
    }

    private static SubchunkExtractor.StaticModelQuad toStaticModelQuad(
            Stream1InputQuadBuffer b, int i) {
        return new SubchunkExtractor.StaticModelQuad(
                b.p0x(i),
                b.p0y(i),
                b.p0z(i),
                b.p1x(i),
                b.p1y(i),
                b.p1z(i),
                b.p3x(i),
                b.p3y(i),
                b.p3z(i),
                b.renderLayer(i),
                b.emissive(i),
                b.cardinalHint(i),
                b.packedColor(i),
                b.cutoutMaskId(i),
                b.uvOriginU(i),
                b.uvOriginV(i),
                b.uvAxisUU(i),
                b.uvAxisUV(i),
                b.uvAxisVU(i),
                b.uvAxisVV(i),
                b.bakedShadeWord(i),
                b.bakedLightWord(i));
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
                FluidState fs =
                        fluidKind == FluidQuadExtractor.FluidKind.LAVA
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
                                    ? new float[] {s.getU0(), s.getV0(), s.getU(0.5f), s.getV(0.5f)}
                                    : new float[] {s.getU0(), s.getV0(), s.getU1(), s.getV1()};
                        }
                    }
                }
            }
        } catch (Throwable _) {
            // Fall back to full [0..1] sprite UV bounds when atlas probe fails
        }
        return new float[] {0f, 0f, 1f, 1f};
    }
}
