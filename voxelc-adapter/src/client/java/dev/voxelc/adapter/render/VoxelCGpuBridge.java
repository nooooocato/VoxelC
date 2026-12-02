package dev.voxelc.adapter.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.RenderpearlResolveBridge;
import dev.voxelc.adapter.port.ResolveTargetPort;
import dev.voxelc.adapter.mixin.FrontendGpuDeviceAccessor;
import dev.voxelc.adapter.mixin.VulkanCommandEncoderAccessor;
import dev.voxelc.adapter.mixin.VulkanDeviceAccessor;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.material.MaterialTable;
import dev.voxelc.core.meshing.GreedyMesher;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.meshing.VoxelCoords;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.compiler.cache.GlslPostProcessor;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import dev.voxelc.core.vulkan.runtime.BackendStrategyBundle;
import dev.voxelc.core.vulkan.runtime.DeferredCloseQueue;
import dev.voxelc.core.vulkan.runtime.SpecializationConstants;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanBindlessDescriptorSet;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import dev.voxelc.core.vulkan.runtime.VulkanDynamicQuadRing;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.core.vulkan.runtime.VulkanSync2;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns live Vulkan/VMA GPU resources ({@link VmaVulkanRuntime}, {@link VmaRegionArena},
 * {@link VulkanComputePipelineSet}, {@link RenderpearlResolveBridge}) and executes per-frame
 * section uploads, compute passes, and fullscreen resolve onto Minecraft's main target.
 */
final class VoxelCGpuBridge implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    private static final int MAX_INDICES_PER_BIN = 2_097_152;
    static final long DEFAULT_UPLOAD_TIME_BUDGET_NANOS = 2_000_000L;
    static final double DEFAULT_STAGING_WATERMARK_RATIO = 0.75;

    private final ByteBuffer frameUniformsBuf =
            ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer shadingUniformsBuf =
            ByteBuffer.allocateDirect(ShadingUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer occupancyScratch =
            ByteBuffer.allocate(VoxelCoords.OCCUPANCY_WORDS * Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer lightGridScratch =
            ByteBuffer.allocate(VoxelCoords.PADDED_VOLUME).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer biomePaletteScratch =
            ByteBuffer.allocate(256 * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);

    private final SectionSortOrder sectionSortOrder = new SectionSortOrder();
    private final VanillaVisibilityBridge vanillaVisibilityBridge = new VanillaVisibilityBridge();
    private final int[] compactDispatchSlots = new int[PrimId.MAX_RESIDENT_SECTIONS];
    private final float[] lastFrustumPlanes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private double lastCamX;
    private double lastCamY;
    private double lastCamZ;
    private boolean hasLastCamera;
    private boolean lastTwoPhaseHiZEnabled = TerrainConfig.DEFAULT_TWO_PHASE_HIZ;
    private final VoxelCGpuTelemetry gpuTelemetry = new VoxelCGpuTelemetry();
    private final VoxelCRegistrySync registrySync = new VoxelCRegistrySync();
    private VmaVulkanRuntime runtime;
    private VmaRegionArena arena;
    private VulkanDynamicQuadRing dynamicQuadRing;
    private VulkanBindlessDescriptorSet bindlessDescriptorSet;
    private VulkanComputePipelineSet pipelines;
    private final DeferredCloseQueue<VulkanComputePipelineSet> retiredPipelines =
            new DeferredCloseQueue<>(3);
    private ResolveTargetPort resolveBridge;
    private VoxelCLiveRenderer.CompiledPipelineBundle activeBundle;
    private BackendStrategyBundle activeStrategies = BackendStrategyBundle.BASELINE;
    private int allocatedQuadSlots;
    private int uploadedMaterialVersion = -1;
    private boolean sectionSortDirty;
    private boolean hiZPyramidPrimed;
    private boolean loggedFirstSectionUpload;
    private boolean loggedFirstDispatch;
    private boolean loggedSkippedFrameWarning;
    private boolean loggedMissingMainTargetWarning;
    private int lastDispatchedSectionSlots;
    private boolean closed;

    /** Returns the active bindless {@code set=1} descriptor set layout handle, or {@code 0L}. */
    long bindlessLayoutHandle() {
        return bindlessDescriptorSet != null ? bindlessDescriptorSet.descriptorSetLayout() : 0L;
    }

    /**
     * Ensures VMA runtime, persistent arena, compute pipelines, and Renderpearl resolve pipelines
     * are initialized and up-to-date for {@code bundle}.
     */
    void ensureReady(
            VkDevice device,
            VoxelCLiveRenderer.CompiledPipelineBundle bundle,
            TerrainConfig config,
            boolean subgroupSizeControlEnabled,
            boolean bindlessTexturesEnabled) {
        ensureReady(device, bundle, config, subgroupSizeControlEnabled, 32, 32, bindlessTexturesEnabled,
                0L, null, null);
    }

    void ensureReady(
            VkDevice device,
            VoxelCLiveRenderer.CompiledPipelineBundle bundle,
            TerrainConfig config,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            boolean bindlessTexturesEnabled) {
        ensureReady(device, bundle, config, subgroupSizeControlEnabled, minSubgroupSize, maxSubgroupSize,
                bindlessTexturesEnabled, 0L, null, null);
    }

    void ensureReady(
            VkDevice device,
            VoxelCLiveRenderer.CompiledPipelineBundle bundle,
            TerrainConfig config,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            boolean bindlessTexturesEnabled,
            long frameIndex,
            ShaderArtifactCache artifactCache,
            String pipelineCacheKey) {
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(bundle, "bundle");
        Objects.requireNonNull(config, "config");
        if (closed) {
            return;
        }

        if (runtime == null) {
            runtime = new VmaVulkanRuntime(device);
            arena = new VmaRegionArena(
                    runtime, config.quadArenaCapacitySlots(), config.maxResidentSections());
            dynamicQuadRing = new VulkanDynamicQuadRing(
                    runtime, VoxelCRegistrySync.DEFAULT_DYNAMIC_CAPACITY_QUADS);
            registrySync.attachDynamicBackend(dynamicQuadRing);
            if (bindlessTexturesEnabled) {
                try {
                    bindlessDescriptorSet = new VulkanBindlessDescriptorSet(device);
                    registrySync.attachBindlessBackend(bindlessDescriptorSet);
                } catch (RuntimeException ex) {
                    LOGGER.warn("VoxelC bindless set=1 allocation failed; Stream 2 will fall back to slot 0 atlas.", ex);
                    bindlessDescriptorSet = null;
                    registrySync.attachBindlessBackend(null);
                }
            }
            uploadBaselineMaterialTable(runtime);
            gpuTelemetry.ensureReady(runtime);
            resolveBridge = new RenderpearlResolveBridge();
            LOGGER.info(
                    "VoxelC initialized VmaVulkanRuntime, 9-pool VmaRegionArena (quadCap={}, maxSections={}), Stream 2 ring ({} quads), bindless={}.",
                    config.quadArenaCapacitySlots(),
                    config.maxResidentSections(),
                    VoxelCRegistrySync.DEFAULT_DYNAMIC_CAPACITY_QUADS,
                    bindlessDescriptorSet != null
            );
        }

        if (pipelines == null || activeBundle != bundle) {
            VulkanComputePipelineSet oldPipelines = pipelines;
            long bindlessLayout = bindlessLayoutHandle();
            VulkanComputePipelineSet prebuilt = bundle.takePrebuiltCompute(
                    bindlessLayout, subgroupSizeControlEnabled, minSubgroupSize, maxSubgroupSize);
            pipelines = prebuilt != null
                    ? prebuilt
                    : new VulkanComputePipelineSet(
                            device,
                            bundle.computeSpirv(),
                            bindlessLayout,
                            subgroupSizeControlEnabled,
                            minSubgroupSize,
                            maxSubgroupSize,
                            artifactCache,
                            pipelineCacheKey,
                            bundle.specializationConstants());
            if (prebuilt == null) {
                bundle.closeUnusedPrebuilt();
            }
            if (oldPipelines != null) {
                retiredPipelines.retire(oldPipelines, frameIndex);
            }
            resolveBridge.ensurePipelines(
                    bundle.resolveVertGlsl(),
                    bundle.resolveFragNoDepthGlsl(),
                    bundle.resolveFragDepthGlsl(),
                    bundle.resolveFragDiffGlsl());
            activeBundle = bundle;
            activeStrategies = BackendStrategyBundle.assemble(bundle.backendProfile());
            LOGGER.info("VoxelC {} VulkanComputePipelineSet (11 passes, bindlessSet1={}) & Renderpearl resolve pipelines.",
                    prebuilt != null ? "swapped pre-built" : "built",
                    bindlessLayout != 0L);
        }
        retiredPipelines.drainExpired(frameIndex);
    }

    /**
     * Drains up to {@code maxUploads} completed section extractions from {@code coordinator} using
     * a dual budget ({@code 2.0 ms} frame time + {@code 75%} staging slab watermark, with at least
     * 1 section guaranteed) and uploads them into {@link VmaRegionArena}.
     */
    void drainAndUploadSections(
            TerrainCoordinator coordinator,
            int maxUploads,
            long frameIndex,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame) {
        if (arena == null || runtime == null || closed) {
            return;
        }
        int camSecX = camFrame != null ? Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16) : 0;
        int camSecY = camFrame != null ? Math.floorDiv((int) Math.floor(camFrame.camPosY()), 16) : 0;
        int camSecZ = camFrame != null ? Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16) : 0;
        long stagingWatermarkBytes = (long) (runtime.stagingSlabCapacityBytes() * DEFAULT_STAGING_WATERMARK_RATIO);

        int uploadedCount = drainWithDualBudget(
                coordinator,
                maxUploads,
                DEFAULT_UPLOAD_TIME_BUDGET_NANOS,
                stagingWatermarkBytes,
                runtime::stagingSlabUsedBytes,
                System::nanoTime,
                sec -> uploadCompletedSection(sec, camSecX, camSecY, camSecZ, frameIndex));

        if (!loggedFirstSectionUpload && uploadedCount > 0 && arena.residentCount() > 0) {
            loggedFirstSectionUpload = true;
            LOGGER.info("VoxelC uploaded first {} sections (total resident={}, allocatedQuadSlots={}).",
                    uploadedCount, arena.residentCount(), allocatedQuadSlots);
        }
    }

    static int drainWithDualBudget(
            TerrainCoordinator coordinator,
            int maxUploads,
            long timeBudgetNanos,
            long stagingWatermarkBytes,
            LongSupplier stagingUsedBytesSupplier,
            LongSupplier nanoTimeSupplier,
            Consumer<TerrainCoordinator.CompletedSection> uploader) {
        long startNanos = nanoTimeSupplier.getAsLong();
        int uploaded = 0;
        TerrainCoordinator.CompletedSection prio;
        while ((prio = coordinator.pollPriorityUpload()) != null) {
            uploader.accept(prio);
            uploaded++;
            if (uploaded >= 1
                    && ((nanoTimeSupplier.getAsLong() - startNanos) >= timeBudgetNanos
                    || stagingUsedBytesSupplier.getAsLong() >= stagingWatermarkBytes)) {
                break;
            }
        }
        int bgUploaded = 0;
        while (bgUploaded < maxUploads) {
            if (uploaded >= 1
                    && ((nanoTimeSupplier.getAsLong() - startNanos) >= timeBudgetNanos
                    || stagingUsedBytesSupplier.getAsLong() >= stagingWatermarkBytes)) {
                break;
            }
            TerrainCoordinator.CompletedSection bg = coordinator.pollBackgroundUpload();
            if (bg == null) {
                break;
            }
            uploader.accept(bg);
            uploaded++;
            bgUploaded++;
        }
        coordinator.pumpQueuedSections();
        return uploaded;
    }

    private void uploadCompletedSection(
            TerrainCoordinator.CompletedSection sec,
            int camSecX,
            int camSecY,
            int camSecZ,
            long frameIndex) {
        dev.voxelc.adapter.world.BackgroundSectionPacker.PackedSectionPayload packed = sec.packed();
        ByteBuffer voxelBuf;
        int voxelQuadCount;
        ByteBuffer generalBuf;
        int generalQuadCount;
        ByteBuffer occBuf;
        ByteBuffer lightBuf;
        ByteBuffer biomeBuf;
        boolean hasTranslucent;

        if (packed != null) {
            voxelQuadCount = packed.voxelQuadCount();
            voxelBuf = ByteBuffer.wrap(packed.voxelQuads()).order(ByteOrder.LITTLE_ENDIAN);
            generalQuadCount = packed.generalQuadCount();
            generalBuf = ByteBuffer.wrap(packed.generalQuads()).order(ByteOrder.LITTLE_ENDIAN);
            occBuf = ByteBuffer.wrap(packed.occupancy()).order(ByteOrder.LITTLE_ENDIAN);
            lightBuf = ByteBuffer.wrap(packed.lightGrid()).order(ByteOrder.LITTLE_ENDIAN);
            biomeBuf = ByteBuffer.wrap(packed.biomePalette(), 0, packed.biomePaletteBytes())
                    .order(ByteOrder.LITTLE_ENDIAN);
            hasTranslucent = packed.hasTranslucent();
        } else {
            SubchunkExtractor.ExtractedSection ext = sec.extracted();
            SectionSnapshot snap = ext.snapshot();
            GreedyMesher.MeshResult mesh = GreedyMesher.mesh(snap);
            List<QuadData> voxelQuads = mesh.quads();
            List<GeneralQuadLayout.GeneralQuad> generalQuads = ext.stream1Quads();
            voxelQuadCount = voxelQuads.size();
            voxelBuf = packVoxelQuads(voxelQuads);
            generalQuadCount = generalQuads.size();
            generalBuf = packGeneralQuads(generalQuads);
            packOccupancy(mesh.occupancyBitmap());
            packLightGrid(snap.lightGrid());
            packBiomePalette(snap.biomePalette());
            occBuf = occupancyScratch;
            lightBuf = lightGridScratch;
            biomeBuf = biomePaletteScratch;
            hasTranslucent = generalQuads.stream()
                    .anyMatch(q -> GeneralQuadLayout.renderLayer(q.packedMeta()) == GeneralQuadLayout.LAYER_TRANSLUCENT);
        }

        VmaRegionArena.ResidentSection uploaded = arena.uploadSection(
                new VmaRegionArena.SectionKey(sec.sectionX(), sec.sectionY(), sec.sectionZ()),
                voxelBuf, voxelQuadCount,
                generalBuf, generalQuadCount,
                occBuf,
                lightBuf,
                biomeBuf,
                hasTranslucent,
                frameIndex,
                key -> !hasLastCamera || SectionFrustumCuller.intersectsSection(
                        lastFrustumPlanes, key.sx(), key.sy(), key.sz(), lastCamX, lastCamY, lastCamZ),
                key -> chebyshevDistXz(key, camSecX, camSecZ)
        );
        allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
        sectionSortDirty = true;
    }

    private static int chebyshevDistXz(VmaRegionArena.SectionKey key, int camSecX, int camSecZ) {
        return Math.max(Math.abs(key.sx() - camSecX), Math.abs(key.sz() - camSecZ));
    }

    /** @return {@code true} if the given section is currently resident in {@link VmaRegionArena}. */
    boolean isSectionResident(int sectionX, int sectionY, int sectionZ) {
        return arena != null && !closed
                && arena.containsSection(sectionX, sectionY, sectionZ);
    }

    /** Measures visible non-empty section coverage for pre-takeover gating. */
    VanillaVisibilityBridge.VisibleCoverage measureVisibleCoverage(
            Minecraft mc,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            int nearRadius
    ) {
        if (arena == null || closed || camFrame == null) {
            return new VanillaVisibilityBridge.VisibleCoverage(0, 0, 0);
        }
        int camSecX = Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16);
        int camSecY = Math.floorDiv((int) Math.floor(camFrame.camPosY()), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16);
        return vanillaVisibilityBridge.measureVisibleCoverage(mc, arena, camSecX, camSecY, camSecZ, nearRadius);
    }

    /**
     * Executes the full 11-pass compute pipeline, copies {@code overlayColor}/{@code overlayDepth}
     * into Renderpearl's resolve targets, and draws the fullscreen resolve pass onto {@code mainTarget}.
     */
    void executeFrame(
            VkCommandBuffer cmd,
            long frameIndex,
            DebugViewMode mode,
            TerrainConfig config,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            float elapsedSeconds,
            int viewportWidth,
            int viewportHeight,
            int heavyTileChunkQuads,
            int microMaxPixels,
            int microCutoutMaxPixels,
            VanillaVisibilityBridge.SectionTrackedPredicate trackedPredicate) {
        if (runtime == null || pipelines == null || resolveBridge == null || camFrame == null || closed) {
            if (!closed && !loggedSkippedFrameWarning) {
                loggedSkippedFrameWarning = true;
                LOGGER.warn(
                        "VoxelC skipping GPU frame execution (runtime={}, pipelines={}, resolveBridge={}, camFrame={}).",
                        runtime != null,
                        pipelines != null,
                        resolveBridge != null,
                        camFrame != null);
            }
            return;
        }
        loggedSkippedFrameWarning = false;
        int w = Math.max(1, viewportWidth);
        int h = Math.max(1, viewportHeight);
        // Reset PCIe transfer accounting before any copy is recorded for this frame (FR-5).
        gpuTelemetry.beginTransferFrame();

        VmaVulkanRuntime.ViewportResources prevVr = runtime.viewportResources();
        VmaVulkanRuntime.ViewportResources vr = runtime.allocateViewportResources(
                w, h, config.maxSetupQuads(), MAX_INDICES_PER_BIN, frameIndex,
                activeStrategies.hiZStrategy().usesSamplerFilterMinmax());
        if (vr != prevVr) {
            sectionSortDirty = true;
            hiZPyramidPrimed = false;
        }
        boolean diffCompare = dev.voxelc.adapter.VoxelCClientMod.isDiffCompareActive(mode, config);
        resolveBridge.ensureTargets(w, h, diffCompare, frameIndex);

        int maxWorkItems = vr.sizing().maxWorkItemsPerBin();
        int effectiveShaderModeId = diffCompare ? DebugViewMode.SHADED.shaderModeId() : mode.shaderModeId();
        int frameFlags = FrameUniformsLayout.packFrameFlags(heavyTileChunkQuads);

        boolean twoPhaseEnabled = config.twoPhaseHiZEnabled();
        if (VanillaVisibilityBridge.shouldResetHiZPrimeOnToggle(lastTwoPhaseHiZEnabled, twoPhaseEnabled)) {
            hiZPyramidPrimed = false;
        }
        lastTwoPhaseHiZEnabled = twoPhaseEnabled;
        int effectiveHiZMode = VanillaVisibilityBridge.resolveEffectiveHiZMode(twoPhaseEnabled, hiZPyramidPrimed);

        FrameUniformsLayout.FrameUniforms frameUniforms = RenderpearlCameraExtractor.buildFrameUniforms(
                camFrame,
                config,
                arena.activeSectionSlotBound(),
                effectiveShaderModeId,
                frameFlags,
                elapsedSeconds,
                maxWorkItems,
                effectiveHiZMode,
                microMaxPixels,
                microCutoutMaxPixels);
        System.arraycopy(frameUniforms.frustumPlanes(), 0, lastFrustumPlanes, 0, SectionFrustumCuller.FRUSTUM_PLANE_FLOATS);
        lastCamX = camFrame.camPosX();
        lastCamY = camFrame.camPosY();
        lastCamZ = camFrame.camPosZ();
        hasLastCamera = true;

        if ((frameIndex % 30L) == 0L) {
            int camSecX = Math.floorDiv((int) Math.floor(lastCamX), 16);
            int camSecY = Math.floorDiv((int) Math.floor(lastCamY), 16);
            int camSecZ = Math.floorDiv((int) Math.floor(lastCamZ), 16);
            int evicted = arena.evictOutOfRetentionWithGrace(
                    config.maxFrustumDistance(),
                    config.outOfFrustumRetentionDistance(),
                    0,
                    frameIndex,
                    60L,
                    key -> SectionFrustumCuller.intersectsSection(
                            lastFrustumPlanes, key.sx(), key.sy(), key.sz(), lastCamX, lastCamY, lastCamZ),
                    key -> chebyshevDistXz(key, camSecX, camSecZ)
            );
            if (evicted > 0) {
                allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
                sectionSortDirty = true;
            }
        }

        Minecraft mc = Minecraft.getInstance();
        int dispatchedSections = vanillaVisibilityBridge.preparePrimaryCameraDispatch(
                mc,
                arena,
                config.maxFrustumDistance(),
                Math.max(config.maxUploadsPerFrame(), 64),
                frameIndex,
                lastFrustumPlanes,
                lastCamX,
                lastCamY,
                lastCamZ,
                compactDispatchSlots,
                trackedPredicate
        );
        final boolean useHybridSlots = dispatchedSections >= 0;
        final boolean uploadHybridSlots = useHybridSlots && (sectionSortDirty || !vanillaVisibilityBridge.wasLastDispatchClean());
        final boolean uploadFallbackSort = !useHybridSlots;
        final boolean prevSortDirty = sectionSortDirty;
        if (useHybridSlots) {
            arena.touchSectionSlots(compactDispatchSlots, dispatchedSections, frameIndex);
        } else {
            dispatchedSections = arena.activeSectionSlotBound();
        }
        sectionSortDirty = false;

        ShadingUniformsLayout.ShadingUniforms shadingUniforms =
                RenderpearlCameraExtractor.buildShadingUniforms(camFrame);

        lastDispatchedSectionSlots = dispatchedSections;

        frameUniformsBuf.clear();
        FrameUniformsLayout.writeTo(frameUniforms, frameUniformsBuf, 0);
        frameUniformsBuf.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, dispatchedSections);
        frameUniformsBuf.position(0).limit(FrameUniformsLayout.BYTE_SIZE);

        shadingUniformsBuf.clear();
        ShadingUniformsLayout.writeTo(shadingUniforms, shadingUniformsBuf, 0);
        shadingUniformsBuf.position(0).limit(ShadingUniformsLayout.BYTE_SIZE);

        RenderpearlCameraExtractor.SamplerHandles atlas = RenderpearlCameraExtractor.unwrapBlockAtlas();
        RenderpearlCameraExtractor.SamplerHandles lightmap = RenderpearlCameraExtractor.unwrapLightmap();

        gpuTelemetry.pollAndBeginFrame(cmd, frameIndex, mode, residentSections());

        renderpearlSyncMaterials();
        registrySync.syncBlockAtlasPin(atlas.imageViewHandle(), atlas.samplerHandle());
        registrySync.reclaimRetiredBindlessSlots(frameIndex);
        registrySync.endDynamicFrameAndUpload();
        final int dynamicQuadCount = registrySync.lastDynamicQuadCount();
        long dynamicBufHandle = dynamicQuadRing != null ? dynamicQuadRing.activeDeviceBufferHandle() : 0L;
        long bindlessSetHandle = bindlessDescriptorSet != null ? bindlessDescriptorSet.descriptorSet() : 0L;

        if (!vr.hasInternalOverlayImages() && !resolveBridge.hasDirectLdrTarget()) {
            vr = runtime.ensureInternalOverlayTargets();
        }
        runtime.beginFrameSlots(frameIndex);
        final VmaVulkanRuntime.ViewportResources activeVr = vr;
        final int finalDispatchedSections = dispatchedSections;
        var outputTarget = resolveBridge.acquireComputeOutputTarget(
                false, activeVr, runtime.viewportImagesInitialized());
        VulkanFrameExecutor.recordFrame(
                cmd,
                pipelines,
                runtime,
                mode,
                dispatchedSections,
                frameUniformsBuf,
                shadingUniformsBuf,
                atlas.imageViewHandle(),
                atlas.samplerHandle(),
                lightmap.imageViewHandle(),
                lightmap.samplerHandle(),
                dynamicBufHandle,
                dynamicQuadCount,
                bindlessSetHandle,
                outputTarget,
                activeStrategies,
                () -> {
                    if (uploadHybridSlots) {
                        sectionSortOrder.uploadFilteredSlots(
                                runtime.activeSectionOrder().buffer(), compactDispatchSlots, finalDispatchedSections,
                                pciRecordingSink(cmd));
                    } else if (uploadFallbackSort) {
                        sectionSortOrder.updateAndUpload(
                                runtime.activeSectionOrder().buffer(),
                                lastCamX,
                                lastCamY,
                                lastCamZ,
                                finalDispatchedSections,
                                arena,
                                prevSortDirty,
                                pciRecordingSink(cmd));
                    }
                    if (dynamicQuadRing != null && dynamicQuadCount > 0) {
                        dynamicQuadRing.flushPendingCopy(cmd);
                    }
                },
                (pass, isStart) -> gpuTelemetry.recordPassTimestamp(cmd, frameIndex, pass, isStart)
        );

        gpuTelemetry.recordPassTimestamp(cmd, frameIndex, dev.voxelc.core.telemetry.VulkanTimestampProfiler.Pass.RESOLVE, true);
        long internalColorImg = vr.overlayColor() != null ? vr.overlayColor().image() : 0L;
        long internalDepthImg = vr.overlayDepth() != null ? vr.overlayDepth().image() : 0L;
        resolveBridge.copyFromInternalOverlayIfNeeded(
                cmd, internalColorImg, internalDepthImg, w, h, !diffCompare && mode.writesDepth());

        RenderTarget mainTarget = (mc != null && mc.gameRenderer != null)
                ? mc.gameRenderer.mainRenderTarget()
                : null;
        if (mainTarget != null) {
            loggedMissingMainTargetWarning = false;
            if (diffCompare) {
                resolveBridge.resolveDiffToMainTarget(mainTarget);
            } else {
                resolveBridge.resolveToMainTarget(mode, mainTarget);
            }
        } else if (!loggedMissingMainTargetWarning) {
            loggedMissingMainTargetWarning = true;
            LOGGER.warn("VoxelC computed frame ({}x{}, mode={}) but Minecraft mainRenderTarget was null; resolve skipped.",
                    w, h, mode.name());
        }
        gpuTelemetry.recordPassTimestamp(cmd, frameIndex, dev.voxelc.core.telemetry.VulkanTimestampProfiler.Pass.RESOLVE, false);
        gpuTelemetry.recordEndAndCounterCopy(cmd, frameIndex, vr.diagCounters().buffer(), mode);
        hiZPyramidPrimed = true;

        if (!loggedFirstDispatch) {
            loggedFirstDispatch = true;
            LOGGER.info(
                    "VoxelC dispatched first live Vulkan compute + resolve frame ({}x{}, mode={}, residentSections={}).",
                    w, h, mode.name(), residentSections());
        }
    }

    int residentSections() {
        return arena != null ? arena.residentCount() : 0;
    }

    /**
     * Builds a {@code sectionOrder} chunk sink that writes via persistent ReBAR direct-write when
     * mapped (advancing the triple-buffered ring slot on the first chunk) or falls back to
     * {@code vkCmdUpdateBuffer}, recording all bytes in this frame's PCIe ledger (FR-3 &amp; FR-5).
     *
     * @param cmd active command buffer
     * @return recording chunk upload sink
     */
    private SectionSortOrder.ChunkUploadSink pciRecordingSink(VkCommandBuffer cmd) {
        return (dstBuf, dstOff, data) -> {
            VmaVulkanRuntime.GpuBuffer target = dstOff == 0L
                    ? runtime.advanceSectionOrderSlot()
                    : runtime.activeSectionOrder();
            runtime.writeBufferOrUpdate(cmd, target, dstOff, data);
        };
    }

    /**
     * Returns the section slot bound actually dispatched to {@code quad_setup} on the most recent
     * frame, or {@code 0} before the first dispatch.
     *
     * @return dispatched section slot bound
     */
    int lastDispatchedSectionSlots() {
        return lastDispatchedSectionSlots;
    }

    int allocatedQuadSlots() {
        return arena != null ? arena.allocatedVoxelQuadSlots() : allocatedQuadSlots;
    }

    /** Evicts all GPU-resident sections in chunk column {@code (chunkX, chunkZ)}. */
    void evictChunkColumn(int chunkX, int chunkZ) {
        if (arena == null || closed) {
            return;
        }
        if (arena.evictChunkColumn(chunkX, chunkZ) > 0) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
    }

    /** Clears all GPU-resident sections on world unload / dimension switch. */
    void resetWorld() {
        if (arena != null && !closed) {
            arena.reset();
            sectionSortDirty = true;
        }
        vanillaVisibilityBridge.reset();
        sectionSortOrder.reset();
        allocatedQuadSlots = 0;
        lastDispatchedSectionSlots = 0;
        hiZPyramidPrimed = false;
        loggedFirstSectionUpload = false;
    }

    VoxelCGpuTelemetry telemetry() {
        return gpuTelemetry;
    }

    VoxelCRegistrySync registrySync() {
        return registrySync;
    }

    private void renderpearlSyncMaterials() {
        BlockMaterialRegistry registry = BlockMaterialRegistry.shared();
        int currentVersion = registry.version();
        if (runtime != null && currentVersion != uploadedMaterialVersion) {
            registry.uploadTo(runtime);
            uploadedMaterialVersion = currentVersion;
        }
        if (runtime != null) {
            registrySync.syncCutoutAlphaMasks(runtime);
        }
    }

    static void uploadBaselineMaterialTable(ArenaPoolBackend backend) {
        Objects.requireNonNull(backend, "backend");
        BlockMaterialRegistry.shared().uploadTo(backend);
    }

    static VkDevice tryUnwrapVkDevice() {
        VulkanDevice vd = unwrapVulkanDevice();
        return vd != null ? ((VulkanDeviceAccessor) (Object) vd).voxelc$getVkDevice() : null;
    }

    static VkCommandBuffer tryUnwrapCommandBuffer() {
        VulkanDevice vd = unwrapVulkanDevice();
        if (vd == null) {
            return null;
        }
        VulkanCommandEncoder encoder = ((VulkanDeviceAccessor) (Object) vd).voxelc$getCommandEncoder();
        return encoder != null ? ((VulkanCommandEncoderAccessor) (Object) encoder).voxelc$getCurrentCommandBuffer() : null;
    }

    private static VulkanDevice unwrapVulkanDevice() {
        GpuDevice gpu = RenderSystem.tryGetDevice();
        if (gpu == null) {
            return null;
        }
        GpuDeviceBackend backend = ((FrontendGpuDeviceAccessor) (Object) gpu).voxelc$getBackend();
        return backend instanceof VulkanDevice vd ? vd : null;
    }

    private static ByteBuffer packVoxelQuads(List<QuadData> quads) {
        if (quads.isEmpty()) {
            return ByteBuffer.allocate(0);
        }
        ByteBuffer buf = ByteBuffer.allocate(quads.size() * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < quads.size(); i++) {
            quads.get(i).writeTo(buf, i * QuadData.BYTE_SIZE);
        }
        buf.position(0).limit(quads.size() * QuadData.BYTE_SIZE);
        return buf;
    }

    private static ByteBuffer packGeneralQuads(List<GeneralQuadLayout.GeneralQuad> quads) {
        if (quads.isEmpty()) {
            return ByteBuffer.allocate(0);
        }
        ByteBuffer buf = ByteBuffer.allocate(quads.size() * GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < quads.size(); i++) {
            GeneralQuadLayout.writeTo(quads.get(i), buf, i * GeneralQuadLayout.BYTE_SIZE);
        }
        buf.position(0).limit(quads.size() * GeneralQuadLayout.BYTE_SIZE);
        return buf;
    }

    private void packOccupancy(long[] words) {
        occupancyScratch.clear();
        for (int i = 0; i < VoxelCoords.OCCUPANCY_WORDS; i++) {
            occupancyScratch.putLong(i * Long.BYTES, words[i]);
        }
        occupancyScratch.position(0).limit(VoxelCoords.OCCUPANCY_WORDS * Long.BYTES);
    }

    private void packLightGrid(byte[] lightGrid) {
        lightGridScratch.clear();
        lightGridScratch.put(lightGrid, 0, VoxelCoords.PADDED_VOLUME);
        lightGridScratch.position(0).limit(VoxelCoords.PADDED_VOLUME);
    }

    static int effectiveBiomePaletteCount(int[] palette) {
        if (palette == null || palette.length == 0) {
            return 0;
        }
        int lastUsed = 0;
        for (int i = palette.length - 1; i >= 1; i--) {
            if (palette[i] != 0xFFFFFFFF) {
                lastUsed = i;
                break;
            }
        }
        return lastUsed + 1;
    }

    private void packBiomePalette(int[] palette) {
        biomePaletteScratch.clear();
        int count = effectiveBiomePaletteCount(palette);
        for (int i = 0; i < count; i++) {
            biomePaletteScratch.putInt(i * Integer.BYTES, palette[i]);
        }
        biomePaletteScratch.position(0).limit(count * Integer.BYTES);
    }

    static Map<String, String> buildComputeCompileMacros(
            dev.voxelc.api.HardwareSnapshot hw,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask
    ) {
        return buildComputeCompileMacros(hw, useSharedInt64Atomics, enableCutoutAlphaMask, false, false);
    }

    static Map<String, String> buildComputeCompileMacros(
            dev.voxelc.api.HardwareSnapshot hw,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask,
            boolean useSamplerFilterMinmax,
            boolean useFastHalf
    ) {
        dev.voxelc.api.HardwareSnapshot resolved = hw != null ? hw : dev.voxelc.api.HardwareSnapshot.UNKNOWN;
        int heavyTileChunkQuads = resolved.heavyTileChunkQuads() > 0 ? resolved.heavyTileChunkQuads() : 256;
        int cutoutCompactCap = heavyTileChunkQuads > 256 ? 512 : 256;
        // FR-1 & FR-2: MICRO_MAX_PIXELS / MICRO_CUTOUT_MAX_PIXELS travel in FrameUniforms.tuningParams
        // (Tier C), and HEAVY_TILE_CHUNK_QUADS / ENABLE_CUTOUT_ALPHA_MASK / ENABLE_TILE_LIGHTS travel
        // via Vulkan VkSpecializationInfo (Tier B), so none of them invalidate the SPIR-V disk cache.
        return Map.of(
                "RASTER_BATCH_SIZE", Integer.toString(resolved.rasterBatchSize() > 0 ? resolved.rasterBatchSize() : 8),
                "TRANSLUCENT_BATCH_SIZE", Integer.toString(resolved.translucentBatchSize() > 0 ? resolved.translucentBatchSize() : 4),
                "CUTOUT_COMPACT_CAP", Integer.toString(cutoutCompactCap),
                "USE_SHARED_INT64_ATOMICS", useSharedInt64Atomics ? "1" : "0"
        );
    }

    static VoxelCLiveRenderer.CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            boolean useSharedInt64Atomics) {
        return compileAllShaders(
                compilerFactory,
                nanoTimeSupplier,
                dev.voxelc.api.HardwareSnapshot.UNKNOWN,
                useSharedInt64Atomics,
                true);
    }

    static VoxelCLiveRenderer.CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            dev.voxelc.api.HardwareSnapshot hardwareSnapshot,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask) {
        return compileAllShaders(
                compilerFactory,
                nanoTimeSupplier,
                hardwareSnapshot,
                useSharedInt64Atomics,
                enableCutoutAlphaMask,
                false,
                false);
    }

    static VoxelCLiveRenderer.CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            dev.voxelc.api.HardwareSnapshot hardwareSnapshot,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask,
            boolean useSamplerFilterMinmax,
            boolean useFastHalf) {
        BackendProfile fallbackProfile = useFastHalf
                ? BackendProfile.TBDR_LOW_BANDWIDTH
                : (useSamplerFilterMinmax ? BackendProfile.IMR_SSBO_MINMAX : BackendProfile.BASELINE_SSBO);
        return compileAllShaders(
                compilerFactory,
                nanoTimeSupplier,
                hardwareSnapshot,
                useSharedInt64Atomics,
                enableCutoutAlphaMask,
                fallbackProfile);
    }

    static VoxelCLiveRenderer.CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            dev.voxelc.api.HardwareSnapshot hardwareSnapshot,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask,
            BackendProfile requestedProfile) {
        long startNanos = nanoTimeSupplier.getAsLong();
        BackendProfile backendProfile = clampToSupportedLiveProfile(requestedProfile);
        Map<String, String> computeMacros = buildComputeCompileMacros(
                hardwareSnapshot,
                useSharedInt64Atomics,
                enableCutoutAlphaMask,
                backendProfile.usesSamplerFilterMinmax(),
                backendProfile.usesFastHalf());
        VirtualShaderOverlay profileOverlay = BackendConfigGenerator.generateOverlay(backendProfile);
        SpecializationConstants specConstants = SpecializationConstants.from(
                hardwareSnapshot, enableCutoutAlphaMask, false);

        LOGGER.info("VoxelC compiling {} compute passes (profile={}, macros={})",
                ComputePassId.values().length, backendProfile, new java.util.TreeMap<>(computeMacros));
        ShaderCompileOptions computeOptions = ShaderCompileOptions.spirv15(computeMacros, profileOverlay);

        EnumMap<ComputePassId, byte[]> spirvByPass = new EnumMap<>(ComputePassId.class);
        try (ShaderCompilerBackend compiler = Objects.requireNonNull(
                compilerFactory.get(), "compilerFactory returned null")) {
            List<CompileRequest> requests = new ArrayList<>();
            List<ComputePassId> order = new ArrayList<>();
            for (ComputePassId pass : ComputePassId.values()) {
                String path = pass.shaderPath();
                String moduleName = path.endsWith(".slang")
                        ? path.substring(0, path.length() - ".slang".length())
                        : path;
                ShaderCompileOptions passOptions = computeOptions;
                if (!pass.compileMacros().isEmpty()) {
                    Map<String, String> merged = new HashMap<>(computeMacros);
                    merged.putAll(pass.compileMacros());
                    passOptions = ShaderCompileOptions.spirv15(merged, profileOverlay);
                }
                requests.add(CompileRequest.classpath(moduleName, pass.entryPoint(), passOptions));
                order.add(pass);
            }
            List<CompiledArtifact> compiledBatch = compiler.compileBatch(requests);
            for (int i = 0; i < order.size(); i++) {
                spirvByPass.put(order.get(i), compiledBatch.get(i).bytecode());
            }

            String resolveVert = GlslPostProcessor.stripResolveSamplerSuffixes(
                    compiler.compile(CompileRequest.classpath(
                            "resolve", "vertexMain", ShaderCompileOptions.glsl460(Map.of())))
                            .asUtf8Text());
            String resolveFragNoDepth = GlslPostProcessor.stripResolveSamplerSuffixes(
                    compiler.compile(CompileRequest.classpath(
                            "resolve", "fragmentMain", ShaderCompileOptions.glsl460(Map.of())))
                            .asUtf8Text());
            String resolveFragDepth = GlslPostProcessor.stripResolveSamplerSuffixes(
                    compiler.compile(CompileRequest.classpath(
                            "resolve", "fragmentMain",
                            ShaderCompileOptions.glsl460(Map.of("VOXELC_WRITE_DEPTH", "1"))))
                            .asUtf8Text());
            String resolveFragDiff = GlslPostProcessor.stripResolveSamplerSuffixes(
                    compiler.compile(CompileRequest.classpath(
                            "resolve", "fragmentMain",
                            ShaderCompileOptions.glsl460(Map.of("VOXELC_DIFF_COMPARE", "1"))))
                            .asUtf8Text());

            long elapsedMs = Math.max(0L, (nanoTimeSupplier.getAsLong() - startNanos) / 1_000_000L);
            return new VoxelCLiveRenderer.CompiledPipelineBundle(
                    spirvByPass,
                    resolveVert,
                    resolveFragNoDepth,
                    resolveFragDepth,
                    resolveFragDiff,
                    elapsedMs,
                    backendProfile,
                    specConstants,
                    null);
        }
    }

    /**
     * Clamps {@link dev.voxelc.core.hardware.CapabilityEvaluator#resolveProfile} output to
     * SSBO-backed profiles until {@code ViewportResources} allocates an {@code R64_UINT} storage
     * image visibility buffer.
     */
    static BackendProfile clampToSupportedLiveProfile(BackendProfile requested) {
        if (requested == null) {
            return BackendProfile.BASELINE_SSBO;
        }
        return requested.usesImage64VisBuffer() ? BackendProfile.IMR_SSBO_MINMAX : requested;
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            gpuTelemetry.close();
            if (resolveBridge != null) {
                resolveBridge.close();
                resolveBridge = null;
            }
            if (pipelines != null) {
                pipelines.close();
                pipelines = null;
            }
            retiredPipelines.close();
            registrySync.attachBindlessBackend(null);
            if (bindlessDescriptorSet != null) {
                bindlessDescriptorSet.close();
                bindlessDescriptorSet = null;
            }
            if (dynamicQuadRing != null) {
                dynamicQuadRing.close();
                dynamicQuadRing = null;
            }
            if (arena != null) {
                arena.close();
                arena = null;
            }
            if (runtime != null) {
                runtime.close();
                runtime = null;
            }
        }
    }
}
