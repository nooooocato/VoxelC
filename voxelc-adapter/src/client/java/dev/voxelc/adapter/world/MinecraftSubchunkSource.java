package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.adapter.registry.BlockProfileRegistry;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.adapter.registry.VoxelCRenderWiring;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.material.CutoutAlphaMaskRegistry;
import dev.voxelc.core.meshing.SectionSnapshot;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;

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
    private final MinecraftSubchunkQuadCollector quadCollector;
    private final VanillaFluidQuadBridge fluidQuadBridge = new VanillaFluidQuadBridge();
    private final RandomSource blockSeedRandom = RandomSource.create(0L);
    private final List<BlockStateModelPart> reusableParts = new ArrayList<>(4);
    private final List<SubchunkExtractor.StaticModelQuad> reusableModelQuads = new ArrayList<>(16);
    private final int[] biomePalette = new int[256];
    private int biomePaletteCount = 1;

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
                    fluidSolidOccludes, 0, blocksMotion, volumetricCutout, -1, false);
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
        this.quadCollector = new MinecraftSubchunkQuadCollector(
                this.sectionPos, this.region, this.cutoutAlphaMaskRegistry);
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
                int rgb = quadCollector.getOrComputeWaterTint(x, z, mutablePos);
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
        boolean emissiveRendering = state.emissiveRendering();
        if (!hasBe && fluidKind == FluidQuadExtractor.FluidKind.NONE && lightEmission == 0
                && !emissiveRendering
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
                lodOverride,
                emissiveRendering);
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
            int rgb = quadCollector.resolveBlockQuadTintRgb(mutablePos, state, tintIndex, profile.isFoliageTint());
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
            quadCollector.prepareBlockAo(state, wx, wy, wz);
        }
        reusableModelQuads.clear();

        for (BlockStateModelPart part : reusableParts) {
            mutablePos.set(wx, wy, wz);
            quadCollector.collectLitStaticQuads(
                    part.getQuads(null), mutablePos, state, baseX, baseY, baseZ, null,
                    foliageTint, layer, emissive, useAo, reusableModelQuads);
            for (Direction mcDir : ALL_DIRECTIONS) {
                QuadDirection qDir = MinecraftSubchunkQuadCollector.fromMcDirection(mcDir);
                mutablePos.set(wx + qDir.normalX(), wy + qDir.normalY(), wz + qDir.normalZ());
                if (!Block.shouldRenderFace(state, region.getBlockState(mutablePos), mcDir)) {
                    continue;
                }
                List<BakedQuad> faceQuads = part.getQuads(mcDir);
                if (faceQuads.isEmpty()) {
                    continue;
                }
                mutablePos.set(wx, wy, wz);
                quadCollector.collectLitStaticQuads(
                        faceQuads, mutablePos, state, baseX, baseY, baseZ, qDir,
                        foliageTint, layer, emissive, useAo, reusableModelQuads);
            }
        }
        return reusableModelQuads;
    }

    @Override
    public boolean extractNativeFluidQuads(
            int x, int y, int z, List<GeneralQuadLayout.GeneralQuad> out, int maxQuads) {
        return extractNativeFluidQuads(x, y, z, out, null, maxQuads);
    }

    @Override
    public boolean extractNativeFluidQuads(
            int x,
            int y,
            int z,
            List<GeneralQuadLayout.GeneralQuad> out,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> outSidecars,
            int maxQuads
    ) {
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
                out, outSidecars, maxQuads);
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
        return MinecraftSubchunkQuadCollector.resolveFluidModelUv(fluidKind, false);
    }

    @Override
    public float[] resolveFluidFlowSpriteUv(FluidQuadExtractor.FluidKind fluidKind) {
        return MinecraftSubchunkQuadCollector.resolveFluidModelUv(fluidKind, true);
    }
}
