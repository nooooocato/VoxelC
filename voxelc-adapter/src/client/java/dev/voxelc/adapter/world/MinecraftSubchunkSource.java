package dev.voxelc.adapter.world;

import dev.voxelc.adapter.registry.BlockProfileRegistry;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.lod.DynamicModelTopologyCache;
import dev.voxelc.lod.ModelPrototype;
import dev.voxelc.lod.Stream1InputQuadBuffer;
import dev.voxelc.lod.Stream1LodConfig;
import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.lod.TopologicalQuadClassifier;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.SectionExtractScratch;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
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
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;

/**
 * Adapts an immutable {@link BlockAndTintGetter} (such as {@link CowSectionSnapshot}) into {@link
 * SubchunkExtractor.SubchunkSource} for background section extraction.
 */
public final class MinecraftSubchunkSource implements SubchunkExtractor.SubchunkSource {

    private static final ThreadLocal<VanillaFluidQuadBridge> FLUID_BRIDGE_POOL =
            ThreadLocal.withInitial(VanillaFluidQuadBridge::new);
    private static final ThreadLocal<MinecraftSubchunkSource> REUSABLE_SOURCE_POOL =
            new ThreadLocal<>();

    private static final BlockState AIR_STATE = Blocks.AIR.defaultBlockState();
    private SectionPos sectionPos;
    private int minBlockX;
    private int minBlockY;
    private int minBlockZ;
    private BlockAndTintGetter region;
    private CowSectionSnapshot cowSnapshot;
    private final BlockState[] centerFlatScratch = new BlockState[4096];
    private BlockState[] activeCenterFlat;
    private BlockState activeUniformCenter;
    private ResourcePackAssetContext assetContext;
    private BlockProfileRegistry blockProfiles;
    private BlockStateDescriptorTable blockDescriptors;
    private MacroMaskRegistry cutoutAlphaMaskRegistry;
    private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
    private final MinecraftSubchunkQuadCollector quadCollector;
    private final BoundaryFluidAwareView boundaryFluidView = new BoundaryFluidAwareView();
    private final VanillaFluidQuadBridge fluidQuadBridge = FLUID_BRIDGE_POOL.get();
    private final RandomSource blockSeedRandom = RandomSource.create(0L);
    private final List<BlockStateModelPart> reusableParts = new ArrayList<>(4);
    private final List<SubchunkExtractor.StaticModelQuad> reusableModelQuads = new ArrayList<>(16);
    private boolean nativeFluidsActive;
    private final BlockState[] stateClassCacheKeys = new BlockState[128];
    private final float[] stateClassCacheShades = new float[128];
    private final SubchunkExtractor.BlockClassification[] stateClassCacheVals =
            new SubchunkExtractor.BlockClassification[128];
    private final BlockState[] packedCacheKeys = new BlockState[128];
    private final byte[] packedCacheFluidKinds = new byte[128];
    private final int[] packedCacheTokens = new int[128];
    private BlockState lastPackedState;
    private int lastPackedToken;
    private byte lastPackedFluidKind;
    private static final int FACE_CACHE_SIZE = 512;
    private static final int FACE_CACHE_MASK = FACE_CACHE_SIZE - 1;
    private final BlockState[] faceCacheStates = new BlockState[FACE_CACHE_SIZE];
    private final byte[] faceCacheDirs = new byte[FACE_CACHE_SIZE];
    private final int[] faceCacheMatIds = new int[FACE_CACHE_SIZE];
    private final int[] faceCacheTintIndices = new int[FACE_CACHE_SIZE];
    private final boolean[] faceCacheFoliage = new boolean[FACE_CACHE_SIZE];
    private final SectionSnapshot.FaceMaterial[] faceCacheUntinted =
            new SectionSnapshot.FaceMaterial[FACE_CACHE_SIZE];
    private BlockState lastFaceState;
    private int lastFaceDirOrd = -1;
    private int lastFaceSlot = -1;
    private final BlockState[] protoCacheKeys = new BlockState[64];
    private final ModelPrototype[] protoCacheVals = new ModelPrototype[64];
    private BlockState lastProtoState;
    private ModelPrototype lastProtoVal;
    private final int[] biomePalette = new int[256];
    private int biomePaletteCount = 1;

    private static final SectionSnapshot.FaceMaterial AIR_FACE_MATERIAL =
            new SectionSnapshot.FaceMaterial(0, 0, false);

    private static final SubchunkExtractor.BlockClassification[] CANONICAL_CLASSIFICATIONS =
            buildCanonicalClassifications();

    private static SubchunkExtractor.BlockClassification[] buildCanonicalClassifications() {
        SubchunkExtractor.BlockClassification[] table =
                new SubchunkExtractor.BlockClassification[128];
        for (int i = 0; i < 128; i++) {
            boolean fullSolid = (i & 1) != 0;
            boolean hasStaticModel = (i & 2) != 0;
            float shade = (i & 4) != 0 ? 0.2f : 1.0f;
            boolean lightPermeable = (i & 8) != 0;
            boolean fluidSolidOccludes = (i & 16) != 0;
            boolean blocksMotion = (i & 32) != 0;
            boolean volumetricCutout = (i & 64) != 0;
            table[i] =
                    new SubchunkExtractor.BlockClassification(
                            fullSolid,
                            false,
                            FluidQuadExtractor.FluidKind.NONE,
                            0.0f,
                            shade,
                            lightPermeable,
                            hasStaticModel,
                            0xFFFFFFFF,
                            0.0f,
                            0.0f,
                            fluidSolidOccludes,
                            0,
                            blocksMotion,
                            volumetricCutout,
                            -1,
                            false);
        }
        return table;
    }

    /**
     * Creates a section source backed by {@code region} at {@code sectionPos} with explicit {@link
     * ResourcePackAssetContext} and {@link MacroMaskRegistry} (Pure DI).
     */
    public MinecraftSubchunkSource(
            SectionPos sectionPos,
            BlockAndTintGetter region,
            ResourcePackAssetContext assetContext,
            MacroMaskRegistry cutoutAlphaMaskRegistry) {
        this.sectionPos = Objects.requireNonNull(sectionPos, "sectionPos");
        this.region = Objects.requireNonNull(region, "region");
        bindRegionCenterCache();
        this.assetContext = Objects.requireNonNull(assetContext, "assetContext");
        this.blockProfiles = assetContext.blockProfiles();
        this.blockDescriptors = assetContext.blockStateDescriptors();
        this.cutoutAlphaMaskRegistry = cutoutAlphaMaskRegistry;
        this.quadCollector =
                new MinecraftSubchunkQuadCollector(
                        this.sectionPos,
                        this.region,
                        this.cutoutAlphaMaskRegistry,
                        this.assetContext.blockMaterials());
        this.boundaryFluidView.rebind(this.sectionPos, this.region, residentNeighborMask());
        Minecraft mc = Minecraft.getInstance();
        this.nativeFluidsActive = mc != null && mc.getModelManager() != null;
        Arrays.fill(this.biomePalette, 0xFFFFFFFF);
    }

    /**
     * Borrows a thread-local {@link MinecraftSubchunkSource} bound to this section (must call
     * {@link #releasePooled()}).
     */
    static MinecraftSubchunkSource acquirePooled(
            SectionPos sectionPos,
            BlockAndTintGetter region,
            ResourcePackAssetContext assetContext,
            MacroMaskRegistry cutoutAlphaMaskRegistry) {
        MinecraftSubchunkSource src = REUSABLE_SOURCE_POOL.get();
        if (src == null) {
            src =
                    new MinecraftSubchunkSource(
                            sectionPos, region, assetContext, cutoutAlphaMaskRegistry);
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
        bindRegionCenterCache();
        if (this.assetContext != assetContext) {
            clearAssetDependentCaches();
        }
        this.assetContext = Objects.requireNonNull(assetContext, "assetContext");
        this.blockProfiles = assetContext.blockProfiles();
        this.blockDescriptors = assetContext.blockStateDescriptors();
        this.cutoutAlphaMaskRegistry = cutoutAlphaMaskRegistry;
        this.quadCollector.rebind(
                this.sectionPos,
                this.region,
                this.cutoutAlphaMaskRegistry,
                this.assetContext.blockMaterials());
        this.boundaryFluidView.rebind(this.sectionPos, this.region, residentNeighborMask());
        Minecraft mc = Minecraft.getInstance();
        boolean nextNativeFluids = mc != null && mc.getModelManager() != null;
        if (this.nativeFluidsActive != nextNativeFluids) {
            Arrays.fill(this.packedCacheKeys, null);
            this.lastPackedState = null;
        }
        this.nativeFluidsActive = nextNativeFluids;
        if (this.biomePaletteCount > 1) {
            Arrays.fill(this.biomePalette, 1, this.biomePaletteCount, 0xFFFFFFFF);
        }
        this.biomePalette[0] = 0xFFFFFFFF;
        this.biomePaletteCount = 1;
        this.reusableParts.clear();
        this.reusableModelQuads.clear();
    }

    /**
     * Drops transient per-section snapshot references after {@link
     * SubchunkExtractor#extractAndPack} finishes.
     */
    void releasePooled() {
        this.sectionPos = null;
        this.region = null;
        this.cowSnapshot = null;
        this.activeCenterFlat = null;
        this.activeUniformCenter = null;
        this.quadCollector.clearTransientRefs();
        this.boundaryFluidView.clearTransientRefs();
        this.reusableParts.clear();
        this.reusableModelQuads.clear();
    }

    private void bindRegionCenterCache() {
        this.minBlockX = this.sectionPos.minBlockX();
        this.minBlockY = this.sectionPos.minBlockY();
        this.minBlockZ = this.sectionPos.minBlockZ();
        if (this.region instanceof CowSectionSnapshot cow) {
            this.cowSnapshot = cow;
            BlockState[] flat = cow.resolveCenterStates4096(this.centerFlatScratch);
            this.activeCenterFlat = flat;
            this.activeUniformCenter = flat == null ? cow.uniformCenterStateOrAir() : null;
        } else {
            this.cowSnapshot = null;
            this.activeCenterFlat = null;
            this.activeUniformCenter = null;
        }
    }

    private BlockState localState(int x, int y, int z) {
        if ((x | y | z) >= 0 && x < 16 && y < 16 && z < 16) {
            BlockState[] flat = this.activeCenterFlat;
            if (flat != null) {
                BlockState st = flat[(y << 8) | (z << 4) | x];
                return st != null ? st : AIR_STATE;
            }
            BlockState uni = this.activeUniformCenter;
            if (uni != null) {
                return uni;
            }
        }
        CowSectionSnapshot cow = this.cowSnapshot;
        if (cow != null) {
            return cow.blockStateLocal(x, y, z);
        }
        mutablePos.set(minBlockX + x, minBlockY + y, minBlockZ + z);
        return region.getBlockState(mutablePos);
    }

    /**
     * @return 256-entry packed ARGB biome palette populated during solid face material resolution.
     */
    public int[] biomePalette() {
        return biomePalette;
    }

    private void clearAssetDependentCaches() {
        Arrays.fill(this.stateClassCacheKeys, null);
        Arrays.fill(this.stateClassCacheVals, null);
        Arrays.fill(this.packedCacheKeys, null);
        Arrays.fill(this.faceCacheStates, null);
        Arrays.fill(this.faceCacheUntinted, null);
        Arrays.fill(this.protoCacheKeys, null);
        Arrays.fill(this.protoCacheVals, null);
        this.lastPackedState = null;
        this.lastFaceState = null;
        this.lastFaceDirOrd = -1;
        this.lastFaceSlot = -1;
        this.lastProtoState = null;
        this.lastProtoVal = null;
    }

    private static int smearIdentity(Object key) {
        int h = System.identityHashCode(key) * 0x9E3779B9;
        return h ^ (h >>> 16);
    }

    private static boolean hasStaticShadeBrightness(BlockState state) {
        Block block = state.getBlock();
        return block != null && !block.hasDynamicShape();
    }

    @Override
    public void classifyPacked(int x, int y, int z, SubchunkExtractor.MutableCellData out) {
        BlockState state = localState(x, y, z);
        if (state == lastPackedState) {
            writeCachedPackedCell(lastPackedToken, lastPackedFluidKind, out);
            return;
        }
        int slot = smearIdentity(state) & 127;
        if (packedCacheKeys[slot] == state) {
            int token = packedCacheTokens[slot];
            byte fk = packedCacheFluidKinds[slot];
            lastPackedState = state;
            lastPackedToken = token;
            lastPackedFluidKind = fk;
            writeCachedPackedCell(token, fk, out);
            return;
        }
        int bx = minBlockX + x;
        int by = minBlockY + y;
        int bz = minBlockZ + z;
        mutablePos.set(bx, by, bz);
        classifyPackedSlow(state, slot, x, y, z, bx, by, bz, out);
    }

    private static void writeCachedPackedCell(
            int token, byte fluidKindCode, SubchunkExtractor.MutableCellData out) {
        out.tokenFlags = token;
        out.fluidKindCode = fluidKindCode;
        out.fluidHeight = 0.0f;
        out.fluidColor = 0xFFFFFFFF;
        out.fluidFlowX = 0.0f;
        out.fluidFlowZ = 0.0f;
    }

    private void classifyPackedSlow(
            BlockState state,
            int slot,
            int x,
            int y,
            int z,
            int bx,
            int by,
            int bz,
            SubchunkExtractor.MutableCellData out) {
        BlockRenderProfile profile = blockProfiles.resolve(state);
        BlockRenderProfile.StreamRoute route = profile.streamRoute();
        if (route == BlockRenderProfile.StreamRoute.AIR) {
            out.tokenFlags = 0;
            out.fluidKindCode = 0;
            cachePackedState(state, slot, 0, (byte) 0);
            return;
        }
        int stateId = Block.BLOCK_STATE_REGISTRY.getId(state);
        FluidQuadExtractor.FluidKind fluidKind = fluidKindForRoute(route);
        populateFluidSample(fluidKind, x, y, z, bx, by, bz, out);
        float shadeBrightness = state.getShadeBrightness(region, mutablePos);
        int token = computePackedToken(state, stateId, profile, route, fluidKind, shadeBrightness);
        out.tokenFlags = token;
        boolean canCache =
                ((fluidKind == FluidQuadExtractor.FluidKind.NONE) || nativeFluidsActive)
                        && hasStaticShadeBrightness(state);
        if (canCache) {
            cachePackedState(state, slot, token, (byte) fluidKind.ordinal());
        }
    }

    private void cachePackedState(BlockState state, int slot, int token, byte fluidKindCode) {
        packedCacheKeys[slot] = state;
        packedCacheTokens[slot] = token;
        packedCacheFluidKinds[slot] = fluidKindCode;
        lastPackedState = state;
        lastPackedToken = token;
        lastPackedFluidKind = fluidKindCode;
    }

    private static FluidQuadExtractor.FluidKind fluidKindForRoute(
            BlockRenderProfile.StreamRoute route) {
        return switch (route) {
            case FLUID_WATER -> FluidQuadExtractor.FluidKind.WATER;
            case FLUID_LAVA -> FluidQuadExtractor.FluidKind.LAVA;
            default -> FluidQuadExtractor.FluidKind.NONE;
        };
    }

    private void populateFluidSample(
            FluidQuadExtractor.FluidKind fluidKind,
            int x,
            int y,
            int z,
            int bx,
            int by,
            int bz,
            SubchunkExtractor.MutableCellData out) {
        out.fluidKindCode = (byte) fluidKind.ordinal();
        if (fluidKind == FluidQuadExtractor.FluidKind.NONE || nativeFluidsActive) {
            out.fluidHeight = 0.0f;
            out.fluidColor = 0xFFFFFFFF;
            out.fluidFlowX = 0.0f;
            out.fluidFlowZ = 0.0f;
            return;
        }
        FluidState fluid = region.getFluidState(mutablePos);
        boolean submergedSame = false;
        if (fluid.isSource()) {
            mutablePos.set(bx, by + 1, bz);
            FluidState aboveFluid = region.getFluidState(mutablePos);
            mutablePos.set(bx, by, bz);
            submergedSame = !aboveFluid.isEmpty() && aboveFluid.getType().isSame(fluid.getType());
        }
        if (submergedSame) {
            out.fluidHeight = 1.0f;
            out.fluidFlowX = 0.0f;
            out.fluidFlowZ = 0.0f;
        } else {
            out.fluidHeight = fluid.getHeight(region, mutablePos);
            Vec3 flow = fluid.getFlow(region, mutablePos);
            out.fluidFlowX = (float) flow.x;
            out.fluidFlowZ = (float) flow.z;
        }
        if (fluidKind == FluidQuadExtractor.FluidKind.WATER) {
            int rgb = quadCollector.getOrComputeWaterTint(x, z, mutablePos);
            out.fluidColor =
                    0xFF000000 | ((rgb & 0xFF) << 16) | (rgb & 0x00FF00) | ((rgb >>> 16) & 0xFF);
        } else {
            out.fluidColor = 0xFFFFFFFF;
        }
    }

    private int computePackedToken(
            BlockState state,
            int stateId,
            BlockRenderProfile profile,
            BlockRenderProfile.StreamRoute route,
            FluidQuadExtractor.FluidKind fluidKind,
            float shadeBrightness) {
        boolean hasDesc = stateId >= 0 && stateId < blockDescriptors.size();
        long descFlags = hasDesc ? blockDescriptors.flags(stateId) : 0L;
        boolean modelFlagsBaked = hasDesc && BlockStateFlagBit.MODEL_FLAGS_BAKED.isSet(descFlags);
        boolean fullSolid = route == BlockRenderProfile.StreamRoute.STREAM0_SOLID;
        boolean hasBe = route == BlockRenderProfile.StreamRoute.BLOCK_ENTITY;
        boolean routedCustom3D =
                modelFlagsBaked
                        ? (fullSolid && BlockStateFlagBit.CUSTOM_3D_MODEL.isSet(descFlags))
                        : (fullSolid
                                && assetContext
                                        .custom3DModels()
                                        .isCustom3DModel(
                                                state,
                                                resolveModelSet(),
                                                blockSeedRandom,
                                                reusableParts));
        if (routedCustom3D) {
            fullSolid = false;
        }
        boolean isFluid = fluidKind != FluidQuadExtractor.FluidKind.NONE;
        boolean hasStaticModel =
                routedCustom3D
                        || route == BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL
                        || ((hasBe || isFluid) && profile.hasRandomOffset());
        boolean lightPermeable =
                hasDesc
                        ? BlockStateFlagBit.LIGHT_PERMEABLE.isSet(descFlags)
                        : profile.lightPermeable();
        boolean fluidSolidOccludes =
                hasDesc ? BlockStateFlagBit.FLUID_SOLID_OCCLUDES.isSet(descFlags) : state.isSolid();
        int lightEmission =
                hasDesc
                        ? blockDescriptors.lightEmission(stateId)
                        : (state.getLightEmission() & 0xF);
        boolean blocksMotion =
                fullSolid
                        || (hasDesc
                                ? BlockStateFlagBit.BLOCKS_MOTION.isSet(descFlags)
                                : !state.getCollisionShape(region, mutablePos).isEmpty());
        boolean volumetricCutout =
                modelFlagsBaked
                        ? BlockStateFlagBit.VOLUMETRIC_HIGH_FILL_CUTOUT.isSet(descFlags)
                        : isFallbackVolumetricCutout(state, profile);
        boolean emissiveRendering =
                hasDesc
                        ? BlockStateFlagBit.EMISSIVE_RENDERING.isSet(descFlags)
                        : state.emissiveRendering();
        boolean isSolidOpaque = fullSolid && !hasBe && !isFluid;
        boolean isAoSolid = isSolidOpaque || (fullSolid && hasBe) || shadeBrightness < 0.8f;
        boolean isLightBlocking = isSolidOpaque || (fullSolid && hasBe) || !lightPermeable;
        return (isSolidOpaque ? SectionExtractScratch.FLAG_SOLID_OPAQUE : 0)
                | (isAoSolid ? SectionExtractScratch.FLAG_AO_SOLID : 0)
                | (isLightBlocking ? SectionExtractScratch.FLAG_LIGHT_BLOCKING : 0)
                | (emissiveRendering ? SectionExtractScratch.FLAG_EMISSIVE_RENDER : 0)
                | (hasStaticModel ? SectionExtractScratch.FLAG_STATIC_MODEL : 0)
                | (volumetricCutout ? SectionExtractScratch.FLAG_VOLUMETRIC : 0)
                | (blocksMotion ? SectionExtractScratch.FLAG_BLOCKS_MOTION : 0)
                | (hasBe ? SectionExtractScratch.FLAG_BLOCK_ENTITY : 0)
                | (lightEmission > 0 ? SectionExtractScratch.FLAG_LIGHT_EMITTING : 0)
                | (fluidSolidOccludes ? SectionExtractScratch.FLAG_FLUID_SOLID_OCC : 0)
                | ((fluidKind.ordinal() & 0x3) << SectionExtractScratch.FLUID_KIND_SHIFT);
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
        long descFlags = hasDescriptor ? blockDescriptors.flags(stateId) : 0L;
        boolean modelFlagsBaked =
                hasDescriptor && BlockStateFlagBit.MODEL_FLAGS_BAKED.isSet(descFlags);

        boolean fullSolid = route == BlockRenderProfile.StreamRoute.STREAM0_SOLID;
        boolean hasBe = route == BlockRenderProfile.StreamRoute.BLOCK_ENTITY;
        BlockStateModelSet modelSet = null;
        boolean routedCustom3D;
        if (modelFlagsBaked) {
            routedCustom3D = fullSolid && BlockStateFlagBit.CUSTOM_3D_MODEL.isSet(descFlags);
        } else {
            modelSet = resolveModelSet();
            routedCustom3D =
                    fullSolid
                            && assetContext
                                    .custom3DModels()
                                    .isCustom3DModel(
                                            state, modelSet, blockSeedRandom, reusableParts);
        }
        if (routedCustom3D) {
            fullSolid = false;
        }
        FluidQuadExtractor.FluidKind fluidKind =
                switch (route) {
                    case FLUID_WATER -> FluidQuadExtractor.FluidKind.WATER;
                    case FLUID_LAVA -> FluidQuadExtractor.FluidKind.LAVA;
                    default -> FluidQuadExtractor.FluidKind.NONE;
                };

        float fluidHeight = 0.0f;
        int fluidColor = 0xFFFFFFFF;
        float flowX = 0.0f;
        float flowZ = 0.0f;
        boolean canCacheByState =
                (fluidKind == FluidQuadExtractor.FluidKind.NONE) || nativeFluidsActive;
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

        boolean hasStaticModel =
                routedCustom3D
                        || route == BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL
                        || ((route == BlockRenderProfile.StreamRoute.BLOCK_ENTITY
                                        || fluidKind != FluidQuadExtractor.FluidKind.NONE)
                                && profile.hasRandomOffset());
        float shadeBrightness = state.getShadeBrightness(region, mutablePos);
        if (canCacheByState && stateId >= 0) {
            int cacheSlot = stateId & 127;
            if (stateClassCacheKeys[cacheSlot] == state
                    && stateClassCacheShades[cacheSlot] == shadeBrightness) {
                return stateClassCacheVals[cacheSlot];
            }
        }
        boolean lightPermeable =
                hasDescriptor
                        ? BlockStateFlagBit.LIGHT_PERMEABLE.isSet(descFlags)
                        : profile.lightPermeable();
        boolean fluidSolidOccludes =
                hasDescriptor
                        ? BlockStateFlagBit.FLUID_SOLID_OCCLUDES.isSet(descFlags)
                        : state.isSolid();
        int lightEmission =
                hasDescriptor
                        ? blockDescriptors.lightEmission(stateId)
                        : (state.getLightEmission() & 0xF);
        boolean blocksMotion =
                fullSolid
                        || (hasDescriptor
                                ? BlockStateFlagBit.BLOCKS_MOTION.isSet(descFlags)
                                : !state.getCollisionShape(region, mutablePos).isEmpty());
        boolean volumetricCutout =
                modelFlagsBaked
                        ? BlockStateFlagBit.VOLUMETRIC_HIGH_FILL_CUTOUT.isSet(descFlags)
                        : isFallbackVolumetricCutout(state, profile);
        int lodOverride = profile.cutoutLodTagOverride();
        boolean emissiveRendering =
                hasDescriptor
                        ? BlockStateFlagBit.EMISSIVE_RENDERING.isSet(descFlags)
                        : state.emissiveRendering();
        SubchunkExtractor.BlockClassification result;
        if (!hasBe
                && fluidKind == FluidQuadExtractor.FluidKind.NONE
                && lightEmission == 0
                && !emissiveRendering
                && lodOverride < 0
                && (shadeBrightness == 0.2f || shadeBrightness == 1.0f)) {
            int idx =
                    (fullSolid ? 1 : 0)
                            | (hasStaticModel ? 2 : 0)
                            | (shadeBrightness == 0.2f ? 4 : 0)
                            | (lightPermeable ? 8 : 0)
                            | (fluidSolidOccludes ? 16 : 0)
                            | (blocksMotion ? 32 : 0)
                            | (volumetricCutout ? 64 : 0);
            result = CANONICAL_CLASSIFICATIONS[idx];
        } else {
            result =
                    new SubchunkExtractor.BlockClassification(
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
        if (cowSnapshot != null) {
            return cowSnapshot.samplePackedLightLocal(x, y, z);
        }
        mutablePos.set(minBlockX + x, minBlockY + y, minBlockZ + z);
        int sky = region.getBrightness(LightLayer.SKY, mutablePos) & 0xF;
        int block = region.getBrightness(LightLayer.BLOCK, mutablePos) & 0xF;
        return (sky << 4) | block;
    }

    @Override
    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
            int x, int y, int z, QuadDirection dir) {
        BlockState state = localState(x, y, z);
        int dirOrd = dir.ordinal();
        int slot;
        if (state == lastFaceState && dirOrd == lastFaceDirOrd && lastFaceSlot >= 0) {
            slot = lastFaceSlot;
        } else {
            slot = (smearIdentity(state) ^ (dirOrd * 0x517CC1B7)) & FACE_CACHE_MASK;
            if (faceCacheStates[slot] != state || faceCacheDirs[slot] != (byte) dirOrd) {
                populateFaceCacheSlot(slot, state, dir, dirOrd);
            }
            lastFaceState = state;
            lastFaceDirOrd = dirOrd;
            lastFaceSlot = slot;
        }
        SectionSnapshot.FaceMaterial untinted = faceCacheUntinted[slot];
        if (untinted != null) {
            return untinted;
        }
        mutablePos.set(minBlockX + x, minBlockY + y, minBlockZ + z);
        int rgb =
                quadCollector.resolveBlockQuadTintRgb(
                        mutablePos, state, faceCacheTintIndices[slot], faceCacheFoliage[slot]);
        int biomeIdx = internBiomeColor(0xFF000000 | (rgb & 0x00FFFFFF));
        return new SectionSnapshot.FaceMaterial(faceCacheMatIds[slot], biomeIdx, true);
    }

    private void populateFaceCacheSlot(int slot, BlockState state, QuadDirection dir, int dirOrd) {
        BlockRenderProfile profile = blockProfiles.resolve(state);
        faceCacheStates[slot] = state;
        faceCacheDirs[slot] = (byte) dirOrd;
        if (profile.streamRoute() == BlockRenderProfile.StreamRoute.AIR) {
            faceCacheMatIds[slot] = 0;
            faceCacheTintIndices[slot] = -1;
            faceCacheFoliage[slot] = false;
            faceCacheUntinted[slot] = AIR_FACE_MATERIAL;
            return;
        }
        int materialId = assetContext.blockMaterials().resolveMaterialId(state, dir);
        int tintIndex = assetContext.blockMaterials().resolveFaceTintIndex(state, dir);
        faceCacheMatIds[slot] = materialId;
        faceCacheTintIndices[slot] = tintIndex;
        faceCacheFoliage[slot] = profile.isFoliageTint();
        faceCacheUntinted[slot] =
                tintIndex < 0 ? new SectionSnapshot.FaceMaterial(materialId, 0, false) : null;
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

    private boolean isFallbackVolumetricCutout(BlockState state, BlockRenderProfile profile) {
        return profile.streamRoute() == BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL
                && profile.renderLayer() == GeneralQuadLayout.LAYER_CUTOUT
                && !profile.emissive()
                && BlockStateDescriptorBaker.isFoliageCanopyBlock(state.getBlock())
                && state.isCollisionShapeFullBlock(region, mutablePos);
    }

    @Override
    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
        reusableModelQuads.clear();
        Stream1InputQuadBuffer tmp = new Stream1InputQuadBuffer(16);
        extractStaticModelQuadsInto(x, y, z, tmp);
        for (int i = 0; i < tmp.size(); i++) {
            reusableModelQuads.add(
                    new SubchunkExtractor.StaticModelQuad(
                            tmp.p0x(i),
                            tmp.p0y(i),
                            tmp.p0z(i),
                            tmp.p1x(i),
                            tmp.p1y(i),
                            tmp.p1z(i),
                            tmp.p3x(i),
                            tmp.p3y(i),
                            tmp.p3z(i),
                            tmp.renderLayer(i),
                            tmp.emissive(i),
                            tmp.cardinalHint(i),
                            tmp.packedColor(i),
                            tmp.cutoutMaskId(i),
                            tmp.uvOriginU(i),
                            tmp.uvOriginV(i),
                            tmp.uvAxisUU(i),
                            tmp.uvAxisUV(i),
                            tmp.uvAxisVU(i),
                            tmp.uvAxisVV(i),
                            tmp.bakedShadeWord(i),
                            tmp.bakedLightWord(i)));
        }
        return reusableModelQuads;
    }

    @Override
    public void extractStaticModelQuadsInto(int x, int y, int z, Stream1InputQuadBuffer out) {
        out.clear();
        BlockState state = localState(x, y, z);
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
        long descFlags = hasDescriptor ? blockDescriptors.flags(stateId) : 0L;
        boolean routedCustom3D =
                profile.streamRoute() == BlockRenderProfile.StreamRoute.STREAM0_SOLID
                        && (hasDescriptor && BlockStateFlagBit.MODEL_FLAGS_BAKED.isSet(descFlags)
                                ? BlockStateFlagBit.CUSTOM_3D_MODEL.isSet(descFlags)
                                : assetContext
                                        .custom3DModels()
                                        .isCustom3DModel(
                                                state, modelSet, blockSeedRandom, reusableParts));
        if (!profile.hasRandomOffset() && !routedCustom3D) {
            return;
        }
        BlockStateModel model = modelSet.get(state);
        if (model == null) {
            return;
        }
        int wx = minBlockX + x;
        int wy = minBlockY + y;
        int wz = minBlockZ + z;
        mutablePos.set(wx, wy, wz);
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
        boolean useAo =
                aoEnabled
                        && state.getLightEmission() == 0
                        && reusableParts.getFirst().useAmbientOcclusion();
        if (useAo) {
            quadCollector.prepareBlockAo(state, wx, wy, wz);
        }

        for (int pi = 0; pi < reusableParts.size(); pi++) {
            BlockStateModelPart part = reusableParts.get(pi);
            mutablePos.set(wx, wy, wz);
            quadCollector.collectLitStaticQuadsInto(
                    part.getQuads(null),
                    mutablePos,
                    state,
                    baseX,
                    baseY,
                    baseZ,
                    null,
                    foliageTint,
                    layer,
                    emissive,
                    useAo,
                    out);
            for (Direction mcDir : ALL_DIRECTIONS) {
                QuadDirection qDir = MinecraftSubchunkQuadCollector.fromMcDirection(mcDir);
                BlockState neighborState =
                        localState(x + qDir.normalX(), y + qDir.normalY(), z + qDir.normalZ());
                if (!Block.shouldRenderFace(state, neighborState, mcDir)) {
                    continue;
                }
                List<BakedQuad> faceQuads = part.getQuads(mcDir);
                if (faceQuads.isEmpty()) {
                    continue;
                }
                mutablePos.set(wx, wy, wz);
                quadCollector.collectLitStaticQuadsInto(
                        faceQuads,
                        mutablePos,
                        state,
                        baseX,
                        baseY,
                        baseZ,
                        qDir,
                        foliageTint,
                        layer,
                        emissive,
                        useAo,
                        out);
            }
        }
    }

    @Override
    public boolean extractNativeFluidQuads(
            int x, int y, int z, Stream1QuadList.Builder out, int maxQuads) {
        BlockState blockState = localState(x, y, z);
        FluidState fluidState = blockState.getFluidState();
        if (fluidState.isEmpty()) {
            return true;
        }
        mutablePos.set(minBlockX + x, minBlockY + y, minBlockZ + z);
        BlockAndTintGetter fluidRegion =
                boundaryFluidView.hasUnloadedHorizontalBoundary() ? boundaryFluidView : region;
        return fluidQuadBridge.extractFluidQuads(
                fluidRegion,
                mutablePos,
                blockState,
                fluidState,
                assetContext.activeStream1LodConfig(),
                blockId(x, y, z),
                blockTags(x, y, z),
                assetContext.blockMaterials(),
                out,
                maxQuads);
    }

    @Override
    public int residentNeighborMask() {
        return region instanceof CowSectionSnapshot cow ? cow.residentCardinalMask() : 0x3F;
    }

    @Override
    public int neighborOctantFullOpaque8(QuadDirection dir) {
        return region instanceof CowSectionSnapshot cow
                ? cow.neighborOctantFullOpaque8(dir.dir())
                : -1;
    }

    @Override
    public void onOctantFullOpaque8Computed(byte octantMask8) {
        if (region instanceof CowSectionSnapshot cow) {
            cow.setComputedOctantFullOpaque8(octantMask8);
        }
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
        int nx = x + dir.normalX();
        int nz = z + dir.normalZ();
        if ((nx < 0 || nx > 15 || nz < 0 || nz > 15)
                && (residentNeighborMask() & (1 << dir.dir())) == 0) {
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
    public Stream1LodConfig stream1LodConfig() {
        return assetContext.activeStream1LodConfig();
    }

    @Override
    public DynamicModelTopologyCache dynamicTopologyCache() {
        return assetContext.dynamicTopologyCache();
    }

    @Override
    public ModelPrototype modelPrototype(int x, int y, int z) {
        BlockState state = localState(x, y, z);
        if (state == lastProtoState && lastProtoVal != null) {
            return lastProtoVal;
        }
        int slot = smearIdentity(state) & 63;
        if (protoCacheKeys[slot] == state) {
            ModelPrototype cached = protoCacheVals[slot];
            lastProtoState = state;
            lastProtoVal = cached;
            return cached;
        }
        ModelPrototype computed;
        if (BlockStateDescriptorBaker.isStrictFullCubeGlass(state)) {
            computed = ModelPrototype.CUBE_GLASS;
        } else {
            int stateId = Block.BLOCK_STATE_REGISTRY.getId(state);
            if (stateId >= 0
                    && stateId < blockDescriptors.size()
                    && BlockStateFlagBit.VOLUMETRIC_HIGH_FILL_CUTOUT.isSet(
                            blockDescriptors.flags(stateId))) {
                computed = ModelPrototype.CUBE_VOLUMETRIC;
            } else {
                computed = ModelPrototype.UNKNOWN;
            }
        }
        protoCacheKeys[slot] = state;
        protoCacheVals[slot] = computed;
        lastProtoState = state;
        lastProtoVal = computed;
        return computed;
    }

    @Override
    public boolean isStructuralLattice(int x, int y, int z) {
        BlockState state = localState(x, y, z);
        int stateId = Block.BLOCK_STATE_REGISTRY.getId(state);
        if (stateId >= 0 && stateId < blockDescriptors.size()) {
            return BlockStateFlagBit.STRUCTURAL_LATTICE.isSet(blockDescriptors.flags(stateId));
        }
        Block block = state.getBlock();
        return BlockStateDescriptorBaker.isStructuralLatticeBlock(
                block, BuiltInRegistries.BLOCK.getKey(block));
    }

    @Override
    public boolean isEmissiveProtect(int x, int y, int z) {
        return stateLightEmission(x, y, z) >= TopologicalQuadClassifier.EMISSIVE_PROTECT_MIN_LIGHT;
    }

    @Override
    public int stateLightEmission(int x, int y, int z) {
        BlockState state = localState(x, y, z);
        int stateId = Block.BLOCK_STATE_REGISTRY.getId(state);
        return (stateId >= 0 && stateId < blockDescriptors.size())
                ? blockDescriptors.lightEmission(stateId)
                : (state.getLightEmission() & 0xF);
    }

    @Override
    public String blockId(int x, int y, int z) {
        return assetContext.blockStateLookups().resolveBlockId(localState(x, y, z).getBlock());
    }

    @Override
    public Set<String> blockTags(int x, int y, int z) {
        return assetContext.blockStateLookups().resolveBlockTags(localState(x, y, z));
    }

    @Override
    public int blockStateHash(int x, int y, int z) {
        return System.identityHashCode(localState(x, y, z));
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
