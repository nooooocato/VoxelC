package dev.voxelc.adapter.world;

import dev.voxelc.adapter.registry.BlockProfileRegistry;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.adapter.registry.VoxelCRenderWiring;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.meshing.SectionSnapshot;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

/**
 * Adapts Minecraft 26.3's immutable {@link RenderSectionRegion} snapshot into
 * {@link SubchunkExtractor.SubchunkSource} for background section extraction.
 */
public final class MinecraftSubchunkSource implements SubchunkExtractor.SubchunkSource {

    private final SectionPos sectionPos;
    private final RenderSectionRegion region;
    private final BlockProfileRegistry blockProfiles;
    private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
    private final int[] biomePalette = new int[256];
    private int biomePaletteCount = 1;

    /**
     * Creates a section source backed by {@code region} at {@code sectionPos}.
     *
     * @param sectionPos section coordinates
     * @param region     immutable 3x3x3 section region snapshot
     */
    public MinecraftSubchunkSource(SectionPos sectionPos, RenderSectionRegion region) {
        this(sectionPos, region, VoxelCRenderWiring.shared().blockProfiles());
    }

    /**
     * Creates a section source with an explicit {@link BlockProfileRegistry} (Pure DI).
     */
    public MinecraftSubchunkSource(
            SectionPos sectionPos,
            RenderSectionRegion region,
            BlockProfileRegistry blockProfiles
    ) {
        this.sectionPos = Objects.requireNonNull(sectionPos, "sectionPos");
        this.region = Objects.requireNonNull(region, "region");
        this.blockProfiles = Objects.requireNonNull(blockProfiles, "blockProfiles");
        Arrays.fill(this.biomePalette, 0xFFFFFFFF);
    }

    /** @return 256-entry packed ARGB biome palette populated during solid face material resolution. */
    public int[] biomePalette() {
        return biomePalette;
    }

    @Override
    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
        mutablePos.set(
                sectionPos.minBlockX() + x,
                sectionPos.minBlockY() + y,
                sectionPos.minBlockZ() + z);
        BlockState state = region.getBlockState(mutablePos);
        BlockRenderProfile profile = blockProfiles.resolve(state);
        BlockRenderProfile.StreamRoute route = profile.streamRoute();
        if (route == BlockRenderProfile.StreamRoute.AIR) {
            return SubchunkExtractor.BlockClassification.AIR;
        }

        boolean fullSolid = route == BlockRenderProfile.StreamRoute.STREAM0_SOLID;
        boolean hasBe = route == BlockRenderProfile.StreamRoute.BLOCK_ENTITY;
        FluidQuadExtractor.FluidKind fluidKind = switch (route) {
            case FLUID_WATER -> FluidQuadExtractor.FluidKind.WATER;
            case FLUID_LAVA -> FluidQuadExtractor.FluidKind.LAVA;
            default -> FluidQuadExtractor.FluidKind.NONE;
        };

        float fluidHeight = 0.0f;
        int fluidColor = 0xFFFFFFFF;
        if (fluidKind != FluidQuadExtractor.FluidKind.NONE) {
            FluidState fluid = region.getFluidState(mutablePos);
            fluidHeight = fluid.getHeight(region, mutablePos);
            if (fluidKind == FluidQuadExtractor.FluidKind.WATER) {
                int rgb = region.getBlockTint(mutablePos, BiomeColors.WATER_COLOR_RESOLVER);
                int r = (rgb >>> 16) & 0xFF;
                int g = (rgb >>> 8) & 0xFF;
                int b = rgb & 0xFF;
                fluidColor = 0xFF000000 | (b << 16) | (g << 8) | r;
            }
        }

        boolean hasStaticModel = route == BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL
                || (fluidKind != FluidQuadExtractor.FluidKind.NONE && profile.hasRandomOffset());
        float shadeBrightness = profile.castsAo() ? 0.2f : 1.0f;
        return new SubchunkExtractor.BlockClassification(
                fullSolid,
                hasBe,
                fluidKind,
                fluidHeight,
                shadeBrightness,
                profile.lightPermeable(),
                hasStaticModel,
                fluidColor);
    }

    @Override
    public int samplePackedLight(int x, int y, int z) {
        mutablePos.set(
                sectionPos.minBlockX() + x,
                sectionPos.minBlockY() + y,
                sectionPos.minBlockZ() + z);
        LevelLightEngine lightEngine = region.getLightEngine();
        int sky = lightEngine.getLayerListener(LightLayer.SKY).getLightValue(mutablePos) & 0xF;
        int block = lightEngine.getLayerListener(LightLayer.BLOCK).getLightValue(mutablePos) & 0xF;
        return (sky << 4) | block;
    }

    @Override
    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(int x, int y, int z, QuadDirection dir) {
        mutablePos.set(
                sectionPos.minBlockX() + x,
                sectionPos.minBlockY() + y,
                sectionPos.minBlockZ() + z);
        BlockState state = region.getBlockState(mutablePos);
        BlockRenderProfile profile = blockProfiles.resolve(state);
        if (profile.streamRoute() == BlockRenderProfile.StreamRoute.AIR) {
            return new SectionSnapshot.FaceMaterial(0, 0, false);
        }
        int materialId = BlockMaterialRegistry.shared().resolveMaterialId(state, dir);
        boolean tinted = profile.isTintedFace(dir);
        int biomeIdx = 0;
        if (tinted) {
            int rgb = region.getBlockTint(
                    mutablePos,
                    profile.isFoliageTint()
                            ? BiomeColors.FOLIAGE_COLOR_RESOLVER
                            : BiomeColors.GRASS_COLOR_RESOLVER);
            biomeIdx = internBiomeColor(0xFF000000 | (rgb & 0x00FFFFFF));
        }
        return new SectionSnapshot.FaceMaterial(materialId, biomeIdx, tinted);
    }

    private int internBiomeColor(int argb) {
        for (int i = 0; i < biomePaletteCount; i++) {
            if (biomePalette[i] == argb) {
                return i;
            }
        }
        if (biomePaletteCount < biomePalette.length) {
            int idx = biomePaletteCount++;
            biomePalette[idx] = argb;
            return idx;
        }
        return biomePaletteCount - 1;
    }

    private static final Direction[] ALL_DIRECTIONS = Direction.values();

    @Override
    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
        int wx = sectionPos.minBlockX() + x;
        int wy = sectionPos.minBlockY() + y;
        int wz = sectionPos.minBlockZ() + z;
        mutablePos.set(wx, wy, wz);
        BlockState state = region.getBlockState(mutablePos);
        if (state.isAir() || state.getRenderShape() != RenderShape.MODEL) {
            return List.of();
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getModelManager() == null) {
            return List.of();
        }
        BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
        if (modelSet == null) {
            return List.of();
        }
        BlockStateModel model = modelSet.get(state);
        if (model == null) {
            return List.of();
        }
        List<BlockStateModelPart> parts = new ArrayList<>(2);
        model.collectParts(RandomSource.create(state.getSeed(mutablePos)), parts);
        if (parts.isEmpty()) {
            return List.of();
        }

        BlockRenderProfile profile = blockProfiles.resolve(state);
        int layer = profile.renderLayer();
        boolean emissive = profile.emissive();
        boolean foliageTint = profile.isFoliageTint();
        Vec3 blockOffset = profile.hasRandomOffset() ? state.getOffset(mutablePos) : Vec3.ZERO;
        float baseX = x + (float) blockOffset.x;
        float baseY = y + (float) blockOffset.y;
        float baseZ = z + (float) blockOffset.z;
        int selfLight = samplePackedLight(x, y, z) & 0xFF;
        int selfLightWord = packUniformByteWord(selfLight);
        List<SubchunkExtractor.StaticModelQuad> out = new ArrayList<>();

        for (BlockStateModelPart part : parts) {
            collectStaticQuads(
                    part.getQuads(null), baseX, baseY, baseZ, null, foliageTint, layer, emissive,
                    packUniformByteWord(255), selfLightWord, out);
            for (Direction mcDir : ALL_DIRECTIONS) {
                QuadDirection qDir = fromMcDirection(mcDir);
                mutablePos.set(wx + qDir.normalX(), wy + qDir.normalY(), wz + qDir.normalZ());
                if (region.getBlockState(mutablePos).isSolidRender()) {
                    continue;
                }
                int faceLight = samplePackedLight(
                        x + qDir.normalX(), y + qDir.normalY(), z + qDir.normalZ()) & 0xFF;
                int faceShade = directionalShadeByte(qDir);
                mutablePos.set(wx, wy, wz);
                collectStaticQuads(
                        part.getQuads(mcDir), baseX, baseY, baseZ, qDir, foliageTint, layer, emissive,
                        packUniformByteWord(faceShade), packUniformByteWord(faceLight), out);
            }
        }
        return out;
    }

    private static int packUniformByteWord(int b) {
        int v = b & 0xFF;
        return v | (v << 8) | (v << 16) | (v << 24);
    }

    private static int directionalShadeByte(QuadDirection dir) {
        return switch (dir) {
            case UP -> 255;          // 1.0
            case DOWN -> 128;        // 0.5
            case NORTH, SOUTH -> 204;// 0.8
            case EAST, WEST -> 153;  // 0.6
        };
    }

    private void collectStaticQuads(
            List<BakedQuad> quads,
            float baseX, float baseY, float baseZ,
            QuadDirection dirHint,
            boolean foliageTint,
            int layer,
            boolean emissive,
            int bakedShadeWord,
            int bakedLightWord,
            List<SubchunkExtractor.StaticModelQuad> out
    ) {
        if (quads.isEmpty()) {
            return;
        }
        for (BakedQuad q : quads) {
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

            int packedColor = 0xFFFFFFFF;
            if (q.materialInfo().isTinted()) {
                int rgb = region.getBlockTint(
                        mutablePos,
                        foliageTint ? BiomeColors.FOLIAGE_COLOR_RESOLVER : BiomeColors.GRASS_COLOR_RESOLVER);
                int r = (rgb >>> 16) & 0xFF;
                int g = (rgb >>> 8) & 0xFF;
                int b = rgb & 0xFF;
                packedColor = 0xFF000000 | (b << 16) | (g << 8) | r;
            }
            out.add(new SubchunkExtractor.StaticModelQuad(
                    baseX + p0.x(), baseY + p0.y(), baseZ + p0.z(),
                    baseX + p1.x(), baseY + p1.y(), baseZ + p1.z(),
                    baseX + p3.x(), baseY + p3.y(), baseZ + p3.z(),
                    layer, emissive, dirHint, packedColor, 0,
                    u0, v0, duU, dvU, duV, dvV,
                    bakedShadeWord, bakedLightWord));
        }
    }

    private static QuadDirection fromMcDirection(Direction dir) {
        return switch (dir) {
            case EAST -> QuadDirection.EAST;
            case WEST -> QuadDirection.WEST;
            case UP -> QuadDirection.UP;
            case DOWN -> QuadDirection.DOWN;
            case SOUTH -> QuadDirection.SOUTH;
            case NORTH -> QuadDirection.NORTH;
        };
    }

    @Override
    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
        int wx = sectionPos.minBlockX() + x;
        int wy = sectionPos.minBlockY() + y;
        int wz = sectionPos.minBlockZ() + z;
        mutablePos.set(wx, wy, wz);
        FluidState self = region.getFluidState(mutablePos);
        if (self.isEmpty()) {
            return false;
        }
        mutablePos.set(wx + dir.normalX(), wy + dir.normalY(), wz + dir.normalZ());
        FluidState neighborFluid = region.getFluidState(mutablePos);
        if (!neighborFluid.isEmpty() && neighborFluid.getType().isSame(self.getType())) {
            return false;
        }
        BlockState neighborState = region.getBlockState(mutablePos);
        return !neighborState.isSolidRender();
    }

    @Override
    public float[] resolveFluidSpriteUv(FluidQuadExtractor.FluidKind fluidKind) {
        return resolveFluidModelUv(fluidKind, false);
    }

    @Override
    public float[] resolveFluidFlowSpriteUv(FluidQuadExtractor.FluidKind fluidKind) {
        return resolveFluidModelUv(fluidKind, true);
    }

    private static float[] resolveFluidModelUv(FluidQuadExtractor.FluidKind fluidKind, boolean flowing) {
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
