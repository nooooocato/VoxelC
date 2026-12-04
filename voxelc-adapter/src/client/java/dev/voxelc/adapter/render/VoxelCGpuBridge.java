package dev.voxelc.adapter.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.RenderpearlResolveBridge;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.port.ResolveTargetPort;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import dev.voxelc.core.vulkan.runtime.BackendStrategyBundle;
import dev.voxelc.core.vulkan.runtime.DeferredCloseQueue;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanBindlessDescriptorSet;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import dev.voxelc.core.vulkan.runtime.VulkanDynamicQuadRing;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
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

    private final ByteBuffer frameUniformsBuf =
            ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer shadingUniformsBuf =
            ByteBuffer.allocateDirect(ShadingUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer skyCloudUniformsBuf =
            ByteBuffer.allocateDirect(SkyAndCloudUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer handFrameUniformsBuf =
            ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer handShadingUniformsBuf =
            ByteBuffer.allocateDirect(ShadingUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final SectionUploadController sectionUploadController = new SectionUploadController();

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
    private CompiledPipelineBundle activeBundle;
    private BackendStrategyBundle activeStrategies = BackendStrategyBundle.BASELINE;
    private int allocatedQuadSlots;
    private int uploadedMaterialVersion = -1;
    private boolean sectionSortDirty;
    private boolean hiZPyramidPrimed;
    private boolean loggedFirstDispatch;
    private boolean loggedFirstSkyClouds;
    private boolean loggedFirstHandDispatch;
    private boolean loggedSkippedFrameWarning;
    private boolean loggedMissingMainTargetWarning;
    private int lastDispatchedSectionSlots;
    private boolean closed;

    /** Configures whether direct-write host {@code R32_SFLOAT} storage images are supported. */
    void setDirectDepthStorageSupported(boolean supported) {
        if (resolveBridge != null) {
            resolveBridge.setDirectDepthStorageSupported(supported);
        }
    }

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
            CompiledPipelineBundle bundle,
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
        boolean uploaded = sectionUploadController.drainAndUploadSections(
                arena, runtime, coordinator, maxUploads, frameIndex, camFrame,
                hasLastCamera, lastFrustumPlanes, lastCamX, lastCamY, lastCamZ);
        if (uploaded) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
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
            Minecraft mc,
            RenderTarget mainTarget,
            boolean diffCompare,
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
            VanillaVisibilityBridge.SectionCoordPredicate trackedPredicate) {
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

        ViewportResourceSet prevVr = runtime.viewportResources();
        ViewportResourceSet vr = runtime.allocateViewportResources(
                w, h, config.maxSetupQuads(), MAX_INDICES_PER_BIN, frameIndex,
                activeStrategies.hiZStrategy().usesSamplerFilterMinmax());
        if (vr != prevVr) {
            sectionSortDirty = true;
            hiZPyramidPrimed = false;
        }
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
                    key -> SectionUploadController.chebyshevDistXz(key, camSecX, camSecZ)
            );
            if (evicted > 0) {
                allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
                sectionSortDirty = true;
            }
        }

        VanillaVisibilityBridge.SectionRecoveryAction recoveryAction =
                (mc != null && mc.level != null)
                        ? (sx, sy, sz) -> mc.level.setSectionRangeDirty(sx, sy, sz, sx, sy, sz)
                        : null;
        boolean cameraInsideSolid = isCameraInsideSolidBlock(mc, lastCamX, lastCamY, lastCamZ);
        int dispatchedSections = vanillaVisibilityBridge.preparePrimaryCameraDispatch(
                arena,
                config.maxFrustumDistance(),
                lastFrustumPlanes,
                lastCamX,
                lastCamY,
                lastCamZ,
                compactDispatchSlots,
                frameIndex,
                trackedPredicate,
                recoveryAction,
                cameraInsideSolid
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
        ByteBuffer activeSkyCloudBuf = null;
        if (mode.isShaded()) {
            SkyAndCloudExtractor.CapturedSkyCloudState skyState = SkyAndCloudExtractor.latestState();
            SkyAndCloudExtractor.SkyTextureBindings skyTex = SkyAndCloudExtractor.resolveTextures(
                    registrySync, skyState != null ? skyState.moonPhaseName() : null);
            SkyAndCloudUniformsLayout.SkyAndCloudUniforms skyUniforms =
                    SkyAndCloudExtractor.buildUniforms(camFrame, skyState, skyTex);
            if (!loggedFirstSkyClouds && skyState != null
                    && (skyUniforms.skyMode() != SkyAndCloudUniformsLayout.SKY_MODE_NONE || frameIndex >= 5L)) {
                loggedFirstSkyClouds = true;
                LOGGER.info(
                        "VoxelC first ENV_SKY_CLOUDS frame: skyMode={}, flags=0x{}, cloudMode={}, cloudH={}, camY={}, cloudRange={}, cloudEnd={}, slots=[cel={}, end={}, cloud={} ({}x{})], cloudRgb=({}, {}, {}).",
                        skyUniforms.skyMode(), Integer.toHexString(skyUniforms.flags()),
                        skyState.cloudMode(), skyUniforms.cloudHeight(), skyUniforms.camPosY(),
                        skyUniforms.cloudMaxDistBlocks(), camFrame.cloudEnd(),
                        skyUniforms.celestialsSlot(), skyUniforms.endSkySlot(), skyUniforms.cloudsTexSlot(),
                        skyUniforms.cloudTexW(), skyUniforms.cloudTexH(),
                        skyUniforms.cloudR(), skyUniforms.cloudG(), skyUniforms.cloudB());
            }
            skyCloudUniformsBuf.clear();
            SkyAndCloudUniformsLayout.writeTo(skyUniforms, skyCloudUniformsBuf, 0);
            skyCloudUniformsBuf.position(0).limit(SkyAndCloudUniformsLayout.BYTE_SIZE);
            activeSkyCloudBuf = skyCloudUniformsBuf;
        }
        registrySync.endDynamicFrameAndUpload();
        final int dynamicQuadCount = registrySync.lastDynamicQuadCount();
        long dynamicBufHandle = dynamicQuadRing != null ? dynamicQuadRing.activeDeviceBufferHandle() : 0L;
        long bindlessSetHandle = bindlessDescriptorSet != null ? bindlessDescriptorSet.descriptorSet() : 0L;

        if (!vr.hasInternalOverlayImages() && !resolveBridge.hasDirectLdrTarget()) {
            vr = runtime.ensureInternalOverlayTargets();
        }
        runtime.beginFrameSlots(frameIndex);
        final ViewportResourceSet activeVr = vr;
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
                activeSkyCloudBuf,
                atlas.imageViewHandle(),
                atlas.samplerHandle(),
                lightmap.imageViewHandle(),
                lightmap.samplerHandle(),
                dynamicBufHandle,
                dynamicQuadCount,
                arena != null && arena.hasActiveStaticGeneralQuads(),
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

    /**
     * Executes an isolated Stream 2 compute sub-frame for First-Person Hand rendering during
     * {@code GameRenderer.render3dHud}, rasterizing {@code [handQuadOffset .. handQuadOffset + handQuadCount)}
     * with {@code hudProjection} and resolving only non-transparent pixels onto {@code mainTarget}.
     */
    void executeHandSubFrame(
            VkCommandBuffer cmd,
            RenderTarget mainTarget,
            boolean diffCompare,
            long frameIndex,
            DebugViewMode mode,
            TerrainConfig config,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            org.joml.Matrix4f hudProjection,
            float elapsedSeconds,
            int viewportWidth,
            int viewportHeight,
            int heavyTileChunkQuads,
            int microMaxPixels,
            int microCutoutMaxPixels,
            int handQuadOffset,
            int handQuadCount) {
        if (handQuadCount <= 0
                || runtime == null
                || pipelines == null
                || resolveBridge == null
                || camFrame == null
                || mainTarget == null
                || closed
                || !VulkanFrameExecutor.shouldRecordMode(mode)) {
            return;
        }
        ViewportResourceSet vr = runtime.viewportResources();
        if (vr == null) {
            return;
        }
        if (!vr.hasInternalOverlayImages() && !resolveBridge.hasDirectLdrTarget()) {
            vr = runtime.ensureInternalOverlayTargets();
        }
        int w = Math.max(1, viewportWidth);
        int h = Math.max(1, viewportHeight);
        resolveBridge.ensureTargets(w, h, diffCompare, frameIndex);
        int effectiveShaderModeId = diffCompare ? DebugViewMode.SHADED.shaderModeId() : mode.shaderModeId();
        int frameFlags = FrameUniformsLayout.packFrameFlags(heavyTileChunkQuads);
        float maxWorkItems = vr.sizing().maxWorkItemsPerBin();

        FrameUniformsLayout.FrameUniforms handFrameUniforms = RenderpearlCameraExtractor.buildHandFrameUniforms(
                camFrame, hudProjection, config, effectiveShaderModeId, frameFlags,
                elapsedSeconds, maxWorkItems, microMaxPixels, microCutoutMaxPixels);
        ShadingUniformsLayout.ShadingUniforms handShadingUniforms =
                RenderpearlCameraExtractor.buildHandShadingUniforms(camFrame);

        handFrameUniformsBuf.clear();
        FrameUniformsLayout.writeTo(handFrameUniforms, handFrameUniformsBuf, 0);
        handFrameUniformsBuf.position(0).limit(FrameUniformsLayout.BYTE_SIZE);

        handShadingUniformsBuf.clear();
        ShadingUniformsLayout.writeTo(handShadingUniforms, handShadingUniformsBuf, 0);
        handShadingUniformsBuf.position(0).limit(ShadingUniformsLayout.BYTE_SIZE);

        RenderpearlCameraExtractor.SamplerHandles atlas = RenderpearlCameraExtractor.unwrapBlockAtlas();
        RenderpearlCameraExtractor.SamplerHandles lightmap = RenderpearlCameraExtractor.unwrapLightmap();
        long dynamicBufHandle = dynamicQuadRing != null ? dynamicQuadRing.activeDeviceBufferHandle() : 0L;
        long bindlessSetHandle = bindlessDescriptorSet != null ? bindlessDescriptorSet.descriptorSet() : 0L;
        var outputTarget = resolveBridge.acquireComputeOutputTarget(
                false, vr, runtime.viewportImagesInitialized());

        VulkanFrameExecutor.recordDynamicSubFrame(
                cmd,
                pipelines,
                runtime,
                mode,
                handFrameUniformsBuf,
                handShadingUniformsBuf,
                atlas.imageViewHandle(),
                atlas.samplerHandle(),
                lightmap.imageViewHandle(),
                lightmap.samplerHandle(),
                dynamicBufHandle,
                handQuadOffset,
                handQuadCount,
                bindlessSetHandle,
                outputTarget,
                activeStrategies,
                () -> {
                    if (dynamicQuadRing != null) {
                        dynamicQuadRing.flushPendingCopy(cmd);
                    }
                });

        long internalColorImg = vr.overlayColor() != null ? vr.overlayColor().image() : 0L;
        long internalDepthImg = vr.overlayDepth() != null ? vr.overlayDepth().image() : 0L;
        resolveBridge.copyFromInternalOverlayIfNeeded(
                cmd, internalColorImg, internalDepthImg, w, h, false);
        if (diffCompare) {
            resolveBridge.resolveHandDiffToMainTarget(mainTarget);
        } else {
            resolveBridge.resolveHandToMainTarget(mode, mainTarget);
        }
        if (!loggedFirstHandDispatch) {
            loggedFirstHandDispatch = true;
            LOGGER.info(
                    "VoxelC first FIRST_PERSON_HAND sub-frame resolved (offset={}, count={}, hasHudProj={}, diffCompare={}).",
                    handQuadOffset, handQuadCount, hudProjection != null, diffCompare);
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

    /** Clears all GPU-resident sections on world unload / dimension switch / resource reload. */
    void resetWorld() {
        if (arena != null && !closed) {
            arena.reset();
            sectionSortDirty = true;
        }
        vanillaVisibilityBridge.reset();
        sectionSortOrder.reset();
        allocatedQuadSlots = 0;
        lastDispatchedSectionSlots = 0;
        uploadedMaterialVersion = -1;
        hiZPyramidPrimed = false;
        sectionUploadController.resetFirstUploadLog();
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
            ByteBuffer animBuf = registrySync.packDynamicAnimFrames();
            if (animBuf.remaining() > 0) {
                runtime.writePool(dev.voxelc.core.arena.ArenaPoolId.DYNAMIC_ANIM_FRAME, 0L, animBuf);
            }
        }
    }

    static void uploadBaselineMaterialTable(ArenaPoolBackend backend) {
        Objects.requireNonNull(backend, "backend");
        BlockMaterialRegistry.shared().uploadTo(backend);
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

    private static boolean isCameraInsideSolidBlock(Minecraft mc, double camX, double camY, double camZ) {
        if (mc == null || mc.level == null) {
            return false;
        }
        return mc.level.getBlockState(net.minecraft.core.BlockPos.containing(camX, camY, camZ)).isSolidRender();
    }
}
