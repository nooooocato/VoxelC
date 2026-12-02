package dev.voxelc.adapter.world;

import com.mojang.blaze3d.vertex.QuadInstance;
import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.adapter.registry.BlockProfileRegistry;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.adapter.registry.VoxelCRenderWiring;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.lod.QuadLodBaker;
import dev.voxelc.core.material.CutoutAlphaMaskRegistry;
import dev.voxelc.core.meshing.SectionSnapshot;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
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
    private final CutoutAlphaMaskRegistry cutoutAlphaMaskRegistry;
    private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
    private final BlockModelLighter modelLighter = new BlockModelLighter();
    private final SmoothBlockLighter smoothLighter = new SmoothBlockLighter();
    private final QuadInstance quadInstance = new QuadInstance();
    private final VanillaFluidQuadBridge fluidQuadBridge = new VanillaFluidQuadBridge();
    private final RandomSource blockSeedRandom = RandomSource.create(0L);
    private final List<BlockStateModelPart> reusableParts = new ArrayList<>(4);
    private final List<SubchunkExtractor.StaticModelQuad> reusableModelQuads = new ArrayList<>(16);
    private final int[] biomePalette = new int[256];
    private int biomePaletteCount = 1;
    private final int[] blockTintRgbCache = new int[4096];
    private final int[] blockTintTagCache = new int[4096];

    private static final SubchunkExtractor.BlockClassification[] CANONICAL_CLASSIFICATIONS =
            buildCanonicalClassifications();

    private static SubchunkExtractor.BlockClassification[] buildCanonicalClassifications() {
        SubchunkExtractor.BlockClassification[] table = new SubchunkExtractor.BlockClassification[128];
        for (int i = 0; i < 128; i++) {
            boolean fullSolid = (i & 1) != 0;
            boolean hasStaticModel = (i & 2) != 0;
            float shade = (i & 4) != 0 ? 0.2f : 1.0f;
            boolean lightPermeable = (i & 8) != 0;
            boolean fluidSolidOccludes = (i & 16) != 0;
            boolean blocksMotion = (i & 32) != 0;
            boolean volumetricCutout = (i & 64) != 0;
            table[i] = new SubchunkExtractor.BlockClassification(
                    fullSolid, false, FluidQuadExtractor.FluidKind.NONE, 0.0f,
                    shade, lightPermeable, hasStaticModel, 0xFFFFFFFF, 0.0f, 0.0f,
                    fluidSolidOccludes, 0, blocksMotion, volumetricCutout, -1);
        }
        return table;
    }

    /**
     * Creates a section source backed by {@code region} at {@code sectionPos}.
     *
     * @param sectionPos section coordinates
     * @param region     immutable 3x3x3 section region snapshot
     */
    public MinecraftSubchunkSource(SectionPos sectionPos, RenderSectionRegion region) {
        this(sectionPos, region, VoxelCRenderWiring.shared().blockProfiles(), null);
    }

    /**
     * Creates a section source backed by {@code region} with an explicit {@link CutoutAlphaMaskRegistry}.
     */
    public MinecraftSubchunkSource(
            SectionPos sectionPos,
            RenderSectionRegion region,
            CutoutAlphaMaskRegistry cutoutAlphaMaskRegistry
    ) {
        this(sectionPos, region, VoxelCRenderWiring.shared().blockProfiles(), cutoutAlphaMaskRegistry);
    }

    /**
     * Creates a section source with an explicit {@link BlockProfileRegistry} (Pure DI).
     */
    public MinecraftSubchunkSource(
            SectionPos sectionPos,
            RenderSectionRegion region,
            BlockProfileRegistry blockProfiles
    ) {
        this(sectionPos, region, blockProfiles, null);
    }

    /**
     * Creates a section source with explicit registries (Pure DI).
     */
    public MinecraftSubchunkSource(
            SectionPos sectionPos,
            RenderSectionRegion region,
            BlockProfileRegistry blockProfiles,
            CutoutAlphaMaskRegistry cutoutAlphaMaskRegistry
    ) {
        this.sectionPos = Objects.requireNonNull(sectionPos, "sectionPos");
        this.region = Objects.requireNonNull(region, "region");
        this.blockProfiles = Objects.requireNonNull(blockProfiles, "blockProfiles");
        this.cutoutAlphaMaskRegistry = cutoutAlphaMaskRegistry;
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
        float flowX = 0.0f;
        float flowZ = 0.0f;
        if (fluidKind != FluidQuadExtractor.FluidKind.NONE) {
            FluidState fluid = region.getFluidState(mutablePos);
            fluidHeight = fluid.getHeight(region, mutablePos);
            Vec3 flow = fluid.getFlow(region, mutablePos);
            flowX = (float) flow.x;
            flowZ = (float) flow.z;
            if (fluidKind == FluidQuadExtractor.FluidKind.WATER) {
                int rgb = region.getBlockTint(mutablePos, BiomeColors.WATER_COLOR_RESOLVER);
                int r = (rgb >>> 16) & 0xFF;
                int g = (rgb >>> 8) & 0xFF;
                int b = rgb & 0xFF;
                fluidColor = 0xFF000000 | (b << 16) | (g << 8) | r;
            }
        }

        boolean hasStaticModel = route == BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL
                || ((route == BlockRenderProfile.StreamRoute.BLOCK_ENTITY
                        || fluidKind != FluidQuadExtractor.FluidKind.NONE)
                    && profile.hasRandomOffset());
        float shadeBrightness = state.getShadeBrightness(region, mutablePos);
        boolean fluidSolidOccludes = state.isSolid();
        int lightEmission = state.getLightEmission() & 0xF;
        boolean blocksMotion = fullSolid || !state.getCollisionShape(region, mutablePos).isEmpty();
        BlockStateModelSet modelSet = resolveModelSet();
        boolean volumetricCutout = CutoutSpriteMaskHelper.isVolumetricHighFillCutout(
                state, profile, region, mutablePos, modelSet,
                cutoutAlphaMaskRegistry, blockSeedRandom, reusableParts);
        int lodOverride = profile.cutoutLodTagOverride();
        if (!hasBe && fluidKind == FluidQuadExtractor.FluidKind.NONE && lightEmission == 0
                && lodOverride < 0
                && (shadeBrightness == 0.2f || shadeBrightness == 1.0f)) {
            int idx = (fullSolid ? 1 : 0)
                    | (hasStaticModel ? 2 : 0)
                    | (shadeBrightness == 0.2f ? 4 : 0)
                    | (profile.lightPermeable() ? 8 : 0)
                    | (fluidSolidOccludes ? 16 : 0)
                    | (blocksMotion ? 32 : 0)
                    | (volumetricCutout ? 64 : 0);
            return CANONICAL_CLASSIFICATIONS[idx];
        }
        return new SubchunkExtractor.BlockClassification(
                fullSolid,
                hasBe,
                fluidKind,
                fluidHeight,
                shadeBrightness,
                profile.lightPermeable(),
                hasStaticModel,
                fluidColor,
                flowX,
                flowZ,
                fluidSolidOccludes,
                lightEmission,
                blocksMotion,
                volumetricCutout,
                lodOverride);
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
        int tintIndex = BlockMaterialRegistry.shared().resolveFaceTintIndex(state, dir);
        boolean tinted = tintIndex >= 0;
        int biomeIdx = 0;
        if (tinted) {
            int rgb = resolveBlockQuadTintRgb(state, tintIndex, profile.isFoliageTint());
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

    private static BlockStateModelSet resolveModelSet() {
        Minecraft mc = Minecraft.getInstance();
        return (mc != null && mc.getModelManager() != null)
                ? mc.getModelManager().getBlockStateModelSet()
                : null;
    }

    @Override
    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
        int wx = sectionPos.minBlockX() + x;
        int wy = sectionPos.minBlockY() + y;
        int wz = sectionPos.minBlockZ() + z;
        mutablePos.set(wx, wy, wz);
        BlockState state = region.getBlockState(mutablePos);
        BlockRenderProfile profile = blockProfiles.resolve(state);
        if (profile.streamRoute() == BlockRenderProfile.StreamRoute.AIR || !profile.hasRandomOffset()) {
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
        reusableParts.clear();
        blockSeedRandom.setSeed(state.getSeed(mutablePos));
        model.collectParts(blockSeedRandom, reusableParts);
        if (reusableParts.isEmpty()) {
            return List.of();
        }

        int layer = profile.renderLayer();
        boolean emissive = profile.emissive();
        boolean foliageTint = profile.isFoliageTint();
        Vec3 blockOffset = profile.hasRandomOffset() ? state.getOffset(mutablePos) : Vec3.ZERO;
        float baseX = x + (float) blockOffset.x;
        float baseY = y + (float) blockOffset.y;
        float baseZ = z + (float) blockOffset.z;
        boolean aoEnabled = mc.options == null || mc.options.ambientOcclusion().get();
        boolean useAo = aoEnabled
                && state.getLightEmission() == 0
                && reusableParts.getFirst().useAmbientOcclusion();
        if (useAo) {
            smoothLighter.prepareBlock(region, state, wx, wy, wz);
        }
        reusableModelQuads.clear();

        for (BlockStateModelPart part : reusableParts) {
            mutablePos.set(wx, wy, wz);
            collectLitStaticQuads(
                    part.getQuads(null), state, baseX, baseY, baseZ, null,
                    foliageTint, layer, emissive, useAo, reusableModelQuads);
            for (Direction mcDir : ALL_DIRECTIONS) {
                QuadDirection qDir = fromMcDirection(mcDir);
                mutablePos.set(wx + qDir.normalX(), wy + qDir.normalY(), wz + qDir.normalZ());
                if (!Block.shouldRenderFace(state, region.getBlockState(mutablePos), mcDir)) {
                    continue;
                }
                List<BakedQuad> faceQuads = part.getQuads(mcDir);
                if (faceQuads.isEmpty()) {
                    continue;
                }
                mutablePos.set(wx, wy, wz);
                collectLitStaticQuads(
                        faceQuads, state, baseX, baseY, baseZ, qDir,
                        foliageTint, layer, emissive, useAo, reusableModelQuads);
            }
        }
        return reusableModelQuads;
    }

    /**
     * Lights and collects Stream 1 {@link BakedQuad}s using Minecraft 26.3's exact
     * {@link BlockModelLighter} ({@code prepareQuadAmbientOcclusion} / {@code prepareQuadFlat})
     * so AO, partial-face bilinear blending, leaves, dirt paths, slabs, stairs, and emitters
     * match vanilla bit-for-bit.
     */
    private void collectLitStaticQuads(
            List<BakedQuad> quads,
            BlockState state,
            float baseX, float baseY, float baseZ,
            QuadDirection dirHint,
            boolean foliageTint,
            int layer,
            boolean emissive,
            boolean useAo,
            List<SubchunkExtractor.StaticModelQuad> out
    ) {
        if (quads.isEmpty()) {
            return;
        }
        for (BakedQuad q : quads) {
            int quadEmission = q.materialInfo().lightEmission();
            boolean fullBright = emissive || quadEmission >= 15;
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
                        region, state, mutablePos, BlockModelLighter.CHECK_LIGHT, q, quadInstance);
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
            // When cullface == null, orient axis-aligned BakedQuads outward using q.direction() so
            // solid-backed overlay detection and backface culling agree with Minecraft's face normal.
            if (dirHint == null && q.direction() != null) {
                QuadDirection qd = fromMcDirection(q.direction());
                float euX = p1x - p0x;
                float euY = p1y - p0y;
                float euZ = p1z - p0z;
                float evX = p3x - p0x;
                float evY = p3y - p0y;
                float evZ = p3z - p0z;
                float nx = euY * evZ - euZ * evY;
                float ny = euZ * evX - euX * evZ;
                float nz = euX * evY - euY * evX;
                float dot = nx * qd.normalX() + ny * qd.normalY() + nz * qd.normalZ();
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

            int packedColor = 0xFFFFFFFF;
            if (q.materialInfo().isTinted()) {
                int rgb = resolveBlockQuadTintRgb(state, q.materialInfo().tintIndex(), foliageTint);
                int r = (rgb >>> 16) & 0xFF;
                int g = (rgb >>> 8) & 0xFF;
                int b = rgb & 0xFF;
                packedColor = 0xFF000000 | (b << 16) | (g << 8) | r;
            }
            int quadLayer = resolveQuadRenderLayer(q, layer);
            int cutoutMaskId = CutoutSpriteMaskHelper.resolveCutoutMaskId(
                    q, quadLayer, fullBright, u0, v0, duU, dvU, duV, dvV, cutoutAlphaMaskRegistry);
            out.add(new SubchunkExtractor.StaticModelQuad(
                    baseX + p0x, baseY + p0y, baseZ + p0z,
                    baseX + p1x, baseY + p1y, baseZ + p1z,
                    baseX + p3x, baseY + p3y, baseZ + p3z,
                    quadLayer, fullBright, dirHint, packedColor, cutoutMaskId,
                    u0, v0, duU, dvU, duV, dvV,
                    shadeWord, lightWord));
        }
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

    private int resolveBlockQuadTintRgb(BlockState state, int tintIndex, boolean foliageTint) {
        int lx = mutablePos.getX() - sectionPos.minBlockX();
        int ly = mutablePos.getY() - sectionPos.minBlockY();
        int lz = mutablePos.getZ() - sectionPos.minBlockZ();
        int cacheIdx = -1;
        int tag = 0;
        if ((lx | ly | lz) >= 0 && lx < 16 && ly < 16 && lz < 16) {
            cacheIdx = (ly << 8) | (lz << 4) | lx;
            tag = ((tintIndex + 1) << 1) | (foliageTint ? 1 : 0) | 0x10000;
            if (blockTintTagCache[cacheIdx] == tag) {
                return blockTintRgbCache[cacheIdx];
            }
        }
        int rgb;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getBlockColors() != null) {
            BlockTintSource src = mc.getBlockColors().getTintSource(state, tintIndex);
            // Match vanilla BlockColors: unregistered tintIndex (e.g. stonecutter saw) returns white.
            rgb = src != null ? src.colorInWorld(state, region, mutablePos) : 0xFFFFFF;
        } else {
            rgb = region.getBlockTint(
                    mutablePos,
                    foliageTint ? BiomeColors.FOLIAGE_COLOR_RESOLVER : BiomeColors.GRASS_COLOR_RESOLVER);
        }
        if (cacheIdx >= 0) {
            blockTintTagCache[cacheIdx] = tag;
            blockTintRgbCache[cacheIdx] = rgb;
        }
        return rgb;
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
    public boolean extractNativeFluidQuads(
            int x, int y, int z, List<GeneralQuadLayout.GeneralQuad> out, int maxQuads) {
        int wx = sectionPos.minBlockX() + x;
        int wy = sectionPos.minBlockY() + y;
        int wz = sectionPos.minBlockZ() + z;
        mutablePos.set(wx, wy, wz);
        BlockState blockState = region.getBlockState(mutablePos);
        FluidState fluidState = blockState.getFluidState();
        if (fluidState.isEmpty()) {
            return true;
        }
        return fluidQuadBridge.extractFluidQuads(
                region, mutablePos, blockState, fluidState,
                MicroLodGsonLoader.shared().activeTable(),
                blockId(x, y, z), blockTags(x, y, z),
                out, maxQuads);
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

    private static final ConcurrentHashMap<Block, String> BLOCK_ID_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Block, Set<String>> BLOCK_TAGS_CACHE = new ConcurrentHashMap<>();

    /** Clears cached block IDs and block tags on resource/datapack reloads. */
    public static void clearCache() {
        BLOCK_ID_CACHE.clear();
        BLOCK_TAGS_CACHE.clear();
    }

    @Override
    public CompiledLodTable compiledLodTable() {
        return MicroLodGsonLoader.shared().activeTable();
    }

    @Override
    public ModelPrototype modelPrototype(int x, int y, int z) {
        mutablePos.set(sectionPos.minBlockX() + x, sectionPos.minBlockY() + y, sectionPos.minBlockZ() + z);
        return VanillaModelPrototypeScanner.shared().resolveBlockState(region.getBlockState(mutablePos));
    }

    @Override
    public String blockId(int x, int y, int z) {
        mutablePos.set(sectionPos.minBlockX() + x, sectionPos.minBlockY() + y, sectionPos.minBlockZ() + z);
        Block block = region.getBlockState(mutablePos).getBlock();
        return BLOCK_ID_CACHE.computeIfAbsent(block, b -> BuiltInRegistries.BLOCK.getKey(b).toString());
    }

    @Override
    public Set<String> blockTags(int x, int y, int z) {
        mutablePos.set(sectionPos.minBlockX() + x, sectionPos.minBlockY() + y, sectionPos.minBlockZ() + z);
        BlockState state = region.getBlockState(mutablePos);
        return BLOCK_TAGS_CACHE.computeIfAbsent(state.getBlock(), _ -> {
            Set<String> tags = new LinkedHashSet<>();
            state.tags().forEach(t -> tags.add("#" + t.location()));
            return tags.isEmpty() ? Set.of() : Set.copyOf(tags);
        });
    }

    @Override
    public int blockStateHash(int x, int y, int z) {
        mutablePos.set(sectionPos.minBlockX() + x, sectionPos.minBlockY() + y, sectionPos.minBlockZ() + z);
        return System.identityHashCode(region.getBlockState(mutablePos));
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
