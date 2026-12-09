package dev.voxelc.adapter.world;

import dev.voxelc.adapter.registry.BlockProfileRegistry;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.lod.QuadLodBaker;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;

/**
 * Adapts an immutable {@link BlockAndTintGetter} (such as {@link CowSectionSnapshot}) into
 * {@link SubchunkExtractor.SubchunkSource} for background section extraction.
 */
public final class MinecraftSubchunkSource implements SubchunkExtractor.SubchunkSource {

    private static final ThreadLocal<VanillaFluidQuadBridge> FLUID_BRIDGE_POOL =
            ThreadLocal.withInitial(VanillaFluidQuadBridge::new);
    private static final ThreadLocal<MinecraftSubchunkSource> REUSABLE_SOURCE_POOL = new ThreadLocal<>();

    private SectionPos sectionPos;
    private BlockAndTintGetter region;
    private ResourcePackAssetContext assetContext;
    private BlockProfileRegistry blockProfiles;
    private BlockStateDescriptorTable blockDescriptors;
    private MacroMaskRegistry cutoutAlphaMaskRegistry;
    private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
    private final MinecraftSubchunkQuadCollector quadCollector;
    private final VanillaFluidQuadBridge fluidQuadBridge = FLUID_BRIDGE_POOL.get();
    private final RandomSource blockSeedRandom = RandomSource.create(0L);
    private final List<BlockStateModelPart> reusableParts = new ArrayList<>(4);
    private final List<SubchunkExtractor.StaticModelQuad> reusableModelQuads = new ArrayList<>(16);
    private boolean nativeFluidsActive;
    private final BlockState[] stateClassCacheKeys = new BlockState[128];
    private final float[] stateClassCacheShades = new float[128];
    private final SubchunkExtractor.BlockClassification[] stateClassCacheVals =
            new SubchunkExtractor.BlockClassification[128];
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
     * Creates a section source backed by {@code region} at {@code sectionPos} with explicit
     * {@link ResourcePackAssetContext} and {@link MacroMaskRegistry} (Pure DI).
     */
    public MinecraftSubchunkSource(
            SectionPos sectionPos,
            BlockAndTintGetter region,
            ResourcePackAssetContext assetContext,
            MacroMaskRegistry cutoutAlphaMaskRegistry
    ) {
        this.sectionPos = Objects.requireNonNull(sectionPos, "sectionPos");
        this.region = Objects.requireNonNull(region, "region");
        this.assetContext = Objects.requireNonNull(assetContext, "assetContext");
        this.blockProfiles = assetContext.blockProfiles();
        this.blockDescriptors = assetContext.blockStateDescriptors();
        this.cutoutAlphaMaskRegistry = cutoutAlphaMaskRegistry;
        this.quadCollector = new MinecraftSubchunkQuadCollector(
                this.sectionPos, this.region, this.cutoutAlphaMaskRegistry, this.assetContext.cutoutSpriteMasks());
        Minecraft mc = Minecraft.getInstance();
        this.nativeFluidsActive = mc != null && mc.getModelManager() != null;
        Arrays.fill(this.biomePalette, 0xFFFFFFFF);
    }

    /** Borrows a thread-local {@link MinecraftSubchunkSource} bound to this section (must call {@link #releasePooled()}). */
    static MinecraftSubchunkSource acquirePooled(
            SectionPos sectionPos,
            BlockAndTintGetter region,
            ResourcePackAssetContext assetContext,
            MacroMaskRegistry cutoutAlphaMaskRegistry) {
        MinecraftSubchunkSource src = REUSABLE_SOURCE_POOL.get();
        if (src == null) {
            src = new MinecraftSubchunkSource(sectionPos, region, assetContext, cutoutAlphaMaskRegistry);
            REUSABLE_SOURCE_POOL.set(src);
            return src;
        }
        src.rebind(sectionPos, region, assetContext, cutoutAlphaMaskRegistry);
        return src;
    }

    private void rebind(
            SectionPos sectionPos,
            BlockAndTintGetter region,
            ResourcePackAssetContext assetContext,
            MacroMaskRegistry cutoutAlphaMaskRegistry) {
        this.sectionPos = Objects.requireNonNull(sectionPos, "sectionPos");
        this.region = Objects.requireNonNull(region, "region");
        if (this.assetContext != assetContext) {
            Arrays.fill(this.stateClassCacheKeys, null);
            Arrays.fill(this.stateClassCacheVals, null);
        }
        this.assetContext = Objects.requireNonNull(assetContext, "assetContext");
        this.blockProfiles = assetContext.blockProfiles();
        this.blockDescriptors = assetContext.blockStateDescriptors();
        this.cutoutAlphaMaskRegistry = cutoutAlphaMaskRegistry;
        this.quadCollector.rebind(
                this.sectionPos, this.region, this.cutoutAlphaMaskRegistry, this.assetContext.cutoutSpriteMasks());
        Minecraft mc = Minecraft.getInstance();
        this.nativeFluidsActive = mc != null && mc.getModelManager() != null;
        if (this.biomePaletteCount > 1) {
            Arrays.fill(this.biomePalette, 1, this.biomePaletteCount, 0xFFFFFFFF);
        }
        this.biomePalette[0] = 0xFFFFFFFF;
        this.biomePaletteCount = 1;
        this.reusableParts.clear();
        this.reusableModelQuads.clear();
    }

    /** Drops transient per-section snapshot references after {@link SubchunkExtractor#extractAndPack} finishes. */
    void releasePooled() {
        this.sectionPos = null;
        this.region = null;
        this.quadCollector.clearTransientRefs();
        this.reusableParts.clear();
        this.reusableModelQuads.clear();
    }

    /** @return 256-entry packed ARGB biome palette populated during solid face material resolution. */
    public int[] biomePalette() {
        return biomePalette;
    }

    @Override
    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
        int bx = sectionPos.minBlockX() + x;
        int by = sectionPos.minBlockY() + y;
        int bz = sectionPos.minBlockZ() + z;
        mutablePos.set(bx, by, bz);
        BlockState state = region.getBlockState(mutablePos);
        BlockRenderProfile profile = blockProfiles.resolve(state);
        BlockRenderProfile.StreamRoute route = profile.streamRoute();
        if (route == BlockRenderProfile.StreamRoute.AIR) {
            return SubchunkExtractor.BlockClassification.AIR;
        }

        int stateId = Block.BLOCK_STATE_REGISTRY.getId(state);
        boolean hasDescriptor = stateId >= 0 && stateId < blockDescriptors.size();
        int descFlags = hasDescriptor ? blockDescriptors.flags(stateId) : 0;
        boolean modelFlagsBaked = hasDescriptor && BlockStateFlagBit.MODEL_FLAGS_BAKED.isSet(descFlags);

        boolean fullSolid = route == BlockRenderProfile.StreamRoute.STREAM0_SOLID;
        boolean hasBe = route == BlockRenderProfile.StreamRoute.BLOCK_ENTITY;
        BlockStateModelSet modelSet = null;
        boolean routedCustom3D;
        if (modelFlagsBaked) {
            routedCustom3D = fullSolid && BlockStateFlagBit.CUSTOM_3D_MODEL.isSet(descFlags);
        } else {
            modelSet = resolveModelSet();
            routedCustom3D = fullSolid
                    && assetContext.custom3DModels().isCustom3DModel(state, modelSet, blockSeedRandom, reusableParts);
        }
        if (routedCustom3D) {
            fullSolid = false;
        }
        FluidQuadExtractor.FluidKind fluidKind = switch (route) {
            case FLUID_WATER -> FluidQuadExtractor.FluidKind.WATER;
            case FLUID_LAVA -> FluidQuadExtractor.FluidKind.LAVA;
            default -> FluidQuadExtractor.FluidKind.NONE;
        };

        float fluidHeight = 0.0f;
        int fluidColor = 0xFFFFFFFF;
        float flowX = 0.0f;
        float flowZ = 0.0f;
        boolean canCacheByState = (fluidKind == FluidQuadExtractor.FluidKind.NONE) || nativeFluidsActive;
        if (fluidKind != FluidQuadExtractor.FluidKind.NONE && !nativeFluidsActive) {
            FluidState fluid = region.getFluidState(mutablePos);
            boolean submergedSameSource = false;
            if (fluid.isSource()) {
                mutablePos.set(bx, by + 1, bz);
                FluidState aboveFluid = region.getFluidState(mutablePos);
                mutablePos.set(bx, by, bz);
                if (!aboveFluid.isEmpty() && aboveFluid.getType().isSame(fluid.getType())) {
                    submergedSameSource = true;
                }
            }
            if (submergedSameSource) {
                fluidHeight = 1.0f;
            } else {
                fluidHeight = fluid.getHeight(region, mutablePos);
                Vec3 flow = fluid.getFlow(region, mutablePos);
                flowX = (float) flow.x;
                flowZ = (float) flow.z;
            }
            if (fluidKind == FluidQuadExtractor.FluidKind.WATER) {
                int rgb = quadCollector.getOrComputeWaterTint(x, z, mutablePos);
                int r = (rgb >>> 16) & 0xFF;
                int g = (rgb >>> 8) & 0xFF;
                int b = rgb & 0xFF;
                fluidColor = 0xFF000000 | (b << 16) | (g << 8) | r;
            }
        }

        boolean hasStaticModel = routedCustom3D
                || route == BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL
                || ((route == BlockRenderProfile.StreamRoute.BLOCK_ENTITY
                        || fluidKind != FluidQuadExtractor.FluidKind.NONE)
                    && profile.hasRandomOffset());
        float shadeBrightness = state.getShadeBrightness(region, mutablePos);
        if (canCacheByState && stateId >= 0) {
            int cacheSlot = stateId & 127;
            if (stateClassCacheKeys[cacheSlot] == state && stateClassCacheShades[cacheSlot] == shadeBrightness) {
                return stateClassCacheVals[cacheSlot];
            }
        }
        boolean lightPermeable = hasDescriptor
                ? BlockStateFlagBit.LIGHT_PERMEABLE.isSet(descFlags)
                : profile.lightPermeable();
        boolean fluidSolidOccludes = hasDescriptor
                ? BlockStateFlagBit.FLUID_SOLID_OCCLUDES.isSet(descFlags)
                : state.isSolid();
        int lightEmission = hasDescriptor
                ? blockDescriptors.lightEmission(stateId)
                : (state.getLightEmission() & 0xF);
        boolean blocksMotion = fullSolid || (hasDescriptor
                ? BlockStateFlagBit.BLOCKS_MOTION.isSet(descFlags)
                : !state.getCollisionShape(region, mutablePos).isEmpty());
        boolean volumetricCutout;
        if (modelFlagsBaked) {
            volumetricCutout = BlockStateFlagBit.VOLUMETRIC_HIGH_FILL_CUTOUT.isSet(descFlags);
        } else {
            if (modelSet == null) {
                modelSet = resolveModelSet();
            }
            volumetricCutout = assetContext.cutoutSpriteMasks().isVolumetricHighFillCutout(
                    state, profile, region, mutablePos, modelSet,
                    cutoutAlphaMaskRegistry, blockSeedRandom, reusableParts);
        }
        int lodOverride = profile.cutoutLodTagOverride();
        boolean emissiveRendering = hasDescriptor
                ? BlockStateFlagBit.EMISSIVE_RENDERING.isSet(descFlags)
                : state.emissiveRendering();
        SubchunkExtractor.BlockClassification result;
        if (!hasBe && fluidKind == FluidQuadExtractor.FluidKind.NONE && lightEmission == 0
                && !emissiveRendering
                && lodOverride < 0
                && (shadeBrightness == 0.2f || shadeBrightness == 1.0f)) {
            int idx = (fullSolid ? 1 : 0)
                    | (hasStaticModel ? 2 : 0)
                    | (shadeBrightness == 0.2f ? 4 : 0)
                    | (lightPermeable ? 8 : 0)
                    | (fluidSolidOccludes ? 16 : 0)
                    | (blocksMotion ? 32 : 0)
                    | (volumetricCutout ? 64 : 0);
            result = CANONICAL_CLASSIFICATIONS[idx];
        } else {
            result = new SubchunkExtractor.BlockClassification(
                    fullSolid,
                    hasBe,
                    fluidKind,
                    fluidHeight,
                    shadeBrightness,
                    lightPermeable,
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
        if (canCacheByState && stateId >= 0) {
            int cacheSlot = stateId & 127;
            stateClassCacheKeys[cacheSlot] = state;
            stateClassCacheShades[cacheSlot] = shadeBrightness;
            stateClassCacheVals[cacheSlot] = result;
        }
        return result;
    }

    @Override
    public int samplePackedLight(int x, int y, int z) {
        if (region instanceof CowSectionSnapshot cow) {
            return cow.samplePackedLightLocal(x, y, z);
        }
        mutablePos.set(
                sectionPos.minBlockX() + x,
                sectionPos.minBlockY() + y,
                sectionPos.minBlockZ() + z);
        int sky = region.getBrightness(LightLayer.SKY, mutablePos) & 0xF;
        int block = region.getBrightness(LightLayer.BLOCK, mutablePos) & 0xF;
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
        int materialId = assetContext.blockMaterials().resolveMaterialId(state, dir);
        int tintIndex = assetContext.blockMaterials().resolveFaceTintIndex(state, dir);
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
        reusableModelQuads.clear();
        QuadLodBaker.InputQuadBuffer tmp = new QuadLodBaker.InputQuadBuffer(16);
        extractStaticModelQuadsInto(x, y, z, tmp);
        for (int i = 0; i < tmp.size(); i++) {
            reusableModelQuads.add(new SubchunkExtractor.StaticModelQuad(
                    tmp.p0x(i), tmp.p0y(i), tmp.p0z(i),
                    tmp.p1x(i), tmp.p1y(i), tmp.p1z(i),
                    tmp.p3x(i), tmp.p3y(i), tmp.p3z(i),
                    tmp.renderLayer(i), tmp.emissive(i), tmp.cardinalHint(i),
                    tmp.packedColor(i), tmp.cutoutMaskId(i),
                    tmp.uvOriginU(i), tmp.uvOriginV(i),
                    tmp.uvAxisUU(i), tmp.uvAxisUV(i), tmp.uvAxisVU(i), tmp.uvAxisVV(i),
                    tmp.bakedShadeWord(i), tmp.bakedLightWord(i)));
        }
        return reusableModelQuads;
    }

    @Override
    public void extractStaticModelQuadsInto(int x, int y, int z, QuadLodBaker.InputQuadBuffer out) {
        out.clear();
        int wx = sectionPos.minBlockX() + x;
        int wy = sectionPos.minBlockY() + y;
        int wz = sectionPos.minBlockZ() + z;
        mutablePos.set(wx, wy, wz);
        BlockState state = region.getBlockState(mutablePos);
        BlockRenderProfile profile = blockProfiles.resolve(state);
        if (profile.streamRoute() == BlockRenderProfile.StreamRoute.AIR) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getModelManager() == null) {
            return;
        }
        BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
        if (modelSet == null) {
            return;
        }
        int stateId = Block.BLOCK_STATE_REGISTRY.getId(state);
        boolean hasDescriptor = stateId >= 0 && stateId < blockDescriptors.size();
        int descFlags = hasDescriptor ? blockDescriptors.flags(stateId) : 0;
        boolean routedCustom3D = profile.streamRoute() == BlockRenderProfile.StreamRoute.STREAM0_SOLID
                && (hasDescriptor && BlockStateFlagBit.MODEL_FLAGS_BAKED.isSet(descFlags)
                        ? BlockStateFlagBit.CUSTOM_3D_MODEL.isSet(descFlags)
                        : assetContext.custom3DModels().isCustom3DModel(state, modelSet, blockSeedRandom, reusableParts));
        if (!profile.hasRandomOffset() && !routedCustom3D) {
            return;
        }
        BlockStateModel model = modelSet.get(state);
        if (model == null) {
            return;
        }
        reusableParts.clear();
        blockSeedRandom.setSeed(state.getSeed(mutablePos));
        model.collectParts(blockSeedRandom, reusableParts);
        if (reusableParts.isEmpty()) {
            return;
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

        for (int pi = 0; pi < reusableParts.size(); pi++) {
            BlockStateModelPart part = reusableParts.get(pi);
            mutablePos.set(wx, wy, wz);
            quadCollector.collectLitStaticQuadsInto(
                    part.getQuads(null), mutablePos, state, baseX, baseY, baseZ, null,
                    foliageTint, layer, emissive, useAo, out);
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
                quadCollector.collectLitStaticQuadsInto(
                        faceQuads, mutablePos, state, baseX, baseY, baseZ, qDir,
                        foliageTint, layer, emissive, useAo, out);
            }
        }
    }

    @Override
    public boolean extractNativeFluidQuads(
            int x,
            int y,
            int z,
            dev.voxelc.core.lod.Stream1QuadList.Builder out,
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
                assetContext.activeLodTable(),
                blockId(x, y, z), blockTags(x, y, z),
                out, maxQuads);
    }

    @Override
    public int residentNeighborMask() {
        return region instanceof CowSectionSnapshot cow ? cow.residentCardinalMask() : 0x3F;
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
    public CompiledLodTable compiledLodTable() {
        return assetContext.activeLodTable();
    }

    @Override
    public ModelPrototype modelPrototype(int x, int y, int z) {
        mutablePos.set(sectionPos.minBlockX() + x, sectionPos.minBlockY() + y, sectionPos.minBlockZ() + z);
        return assetContext.modelPrototypeScanner().resolveBlockState(region.getBlockState(mutablePos));
    }

    @Override
    public String blockId(int x, int y, int z) {
        mutablePos.set(sectionPos.minBlockX() + x, sectionPos.minBlockY() + y, sectionPos.minBlockZ() + z);
        return assetContext.blockStateLookups().resolveBlockId(region.getBlockState(mutablePos).getBlock());
    }

    @Override
    public Set<String> blockTags(int x, int y, int z) {
        mutablePos.set(sectionPos.minBlockX() + x, sectionPos.minBlockY() + y, sectionPos.minBlockZ() + z);
        return assetContext.blockStateLookups().resolveBlockTags(region.getBlockState(mutablePos));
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
