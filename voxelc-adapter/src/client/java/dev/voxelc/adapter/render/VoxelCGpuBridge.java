package dev.voxelc.adapter.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlHandleUnwrapper;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import dev.voxelc.core.vulkan.runtime.FrameDispatchRequest;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.Minecraft;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns live Vulkan/VMA GPU resources (via {@link GpuBridgeResources}) and executes per-frame
 * section uploads, compute passes, and fullscreen resolve onto Minecraft's main target.
 */
final class VoxelCGpuBridge implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    private static final int MAX_INDICES_PER_BIN = 2_097_152;

    private final ByteBuffer frameUniformsBuf =
            ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer shadingUniformsBuf =
            ByteBuffer.allocateDirect(ShadingUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final SectionUploadController sectionUploadController;
    private final SectionSortOrder sectionSortOrder = new SectionSortOrder();
    private final VanillaVisibilityBridge vanillaVisibilityBridge;
    private final GpuHandAndSkyPassExecutor handAndSkyExecutor;
    private final int[] compactDispatchSlots = new int[PrimId.MAX_RESIDENT_SECTIONS];
    private final float[] lastFrustumPlanes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private double lastCamX;
    private double lastCamY;
    private double lastCamZ;
    private boolean hasLastCamera;
    private boolean lastTwoPhaseHiZEnabled = TerrainConfig.DEFAULT_TWO_PHASE_HIZ;
    private final VoxelCGpuTelemetry gpuTelemetry = new VoxelCGpuTelemetry();
    private final VoxelCRegistrySync registrySync = new VoxelCRegistrySync();
    private final GpuBridgeResources resources = new GpuBridgeResources();
    private int allocatedQuadSlots;
    private boolean sectionSortDirty;
    private boolean hiZPyramidPrimed;
    private boolean loggedFirstDispatch;
    private boolean loggedSkippedFrameWarning;
    private boolean loggedMissingMainTargetWarning;
    private int lastDispatchedSectionSlots;

    VoxelCGpuBridge() {
        this(new SectionCompileHooks(), new SkyAndCloudExtractor());
    }

    VoxelCGpuBridge(SectionCompileHooks sectionCompileHooks, SkyAndCloudExtractor skyAndCloudExtractor) {
        this.sectionUploadController = new SectionUploadController(sectionCompileHooks);
        this.vanillaVisibilityBridge = new VanillaVisibilityBridge(sectionCompileHooks);
        this.handAndSkyExecutor = new GpuHandAndSkyPassExecutor(skyAndCloudExtractor);
    }

    /** Configures whether direct-write host {@code R32_SFLOAT} storage images are supported. */
    void setDirectDepthStorageSupported(boolean supported) {
        resources.setDirectDepthStorageSupported(supported);
    }

    /** Returns the active bindless {@code set=1} descriptor set layout handle, or {@code 0L}. */
    long bindlessLayoutHandle() {
        return resources.bindlessLayoutHandle();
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
        resources.ensureReady(
                device, bundle, config, registrySync, gpuTelemetry,
                subgroupSizeControlEnabled, minSubgroupSize, maxSubgroupSize,
                bindlessTexturesEnabled, frameIndex, artifactCache, pipelineCacheKey);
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
        if (resources.arena == null || resources.runtime == null || resources.closed) {
            return;
        }
        boolean uploaded = sectionUploadController.drainAndUploadSections(
                resources.arena, resources.runtime, coordinator, maxUploads, frameIndex, camFrame,
                hasLastCamera, lastFrustumPlanes, lastCamX, lastCamY, lastCamZ);
        if (uploaded) {
            allocatedQuadSlots = resources.arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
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
        if (resources.runtime == null || resources.pipelines == null
                || resources.resolveBridge == null || camFrame == null || resources.closed) {
            if (!resources.closed && !loggedSkippedFrameWarning) {
                loggedSkippedFrameWarning = true;
                LOGGER.warn(
                        "VoxelC skipping GPU frame execution (runtime={}, pipelines={}, resolveBridge={}, camFrame={}).",
                        resources.runtime != null,
                        resources.pipelines != null,
                        resources.resolveBridge != null,
                        camFrame != null);
            }
            return;
        }
        loggedSkippedFrameWarning = false;
        int w = Math.max(1, viewportWidth);
        int h = Math.max(1, viewportHeight);
        // Reset PCIe transfer accounting before any copy is recorded for this frame (FR-5).
        gpuTelemetry.beginTransferFrame();

        ViewportResourceSet prevVr = resources.runtime.viewportResources();
        ViewportResourceSet vr = resources.runtime.allocateViewportResources(
                w, h, config.maxSetupQuads(), MAX_INDICES_PER_BIN, frameIndex,
                resources.activeStrategies.hiZStrategy().usesSamplerFilterMinmax());
        if (vr != prevVr) {
            sectionSortDirty = true;
            hiZPyramidPrimed = false;
        }
        resources.resolveBridge.ensureTargets(w, h, diffCompare, frameIndex);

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
                resources.arena.activeSectionSlotBound(),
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
            int evicted = resources.arena.evictOutOfRetentionWithGrace(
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
                allocatedQuadSlots = resources.arena.allocatedVoxelQuadSlots();
                sectionSortDirty = true;
            }
        }

        VanillaVisibilityBridge.SectionRecoveryAction recoveryAction =
                (mc != null && mc.level != null)
                        ? (sx, sy, sz) -> mc.level.setSectionRangeDirty(sx, sy, sz, sx, sy, sz)
                        : null;
        boolean cameraInsideSolid = isCameraInsideSolidBlock(mc, lastCamX, lastCamY, lastCamZ);
        int dispatchedSections = vanillaVisibilityBridge.preparePrimaryCameraDispatch(
                resources.arena,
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
            resources.arena.touchSectionSlots(compactDispatchSlots, dispatchedSections, frameIndex);
        } else {
            dispatchedSections = resources.arena.activeSectionSlotBound();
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

        HostGraphicsPort.SamplerImageHandles atlas = RenderpearlHandleUnwrapper.unwrapBlockAtlas();
        HostGraphicsPort.SamplerImageHandles lightmap = RenderpearlHandleUnwrapper.unwrapLightmap();

        gpuTelemetry.pollAndBeginFrame(cmd, frameIndex, mode, residentSections());

        resources.syncMaterials(registrySync);
        registrySync.syncBlockAtlasPin(frameIndex, atlas.imageViewHandle(), atlas.samplerHandle());
        registrySync.reclaimRetiredBindlessSlots(frameIndex);
        ByteBuffer activeSkyCloudBuf = handAndSkyExecutor.prepareSkyCloudUniforms(
                mode, frameIndex, camFrame, registrySync);
        if (resources.dynamicQuadRing != null) {
            resources.dynamicQuadRing.beginFrame(frameIndex);
        }
        registrySync.endDynamicFrameAndUpload();
        final int dynamicQuadCount = registrySync.lastDynamicQuadCount();
        long dynamicBufHandle = resources.dynamicQuadRing != null
                ? resources.dynamicQuadRing.activeDeviceBufferHandle() : 0L;
        long bindlessSetHandle = resources.bindlessDescriptorSet != null
                ? resources.bindlessDescriptorSet.descriptorSet() : 0L;

        if (!vr.hasInternalOverlayImages() && !resources.resolveBridge.hasDirectLdrTarget()) {
            vr = resources.runtime.ensureInternalOverlayTargets();
        }
        resources.runtime.beginFrameSlots(frameIndex);
        final ViewportResourceSet activeVr = vr;
        final int finalDispatchedSections = dispatchedSections;
        var outputTarget = resources.resolveBridge.acquireComputeOutputTarget(
                false, activeVr, resources.runtime.viewportImagesInitialized());
        VulkanFrameExecutor.recordFrame(new FrameDispatchRequest(
                cmd,
                resources.pipelines,
                resources.runtime,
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
                resources.arena != null && resources.arena.hasActiveStaticGeneralQuads(),
                bindlessSetHandle,
                outputTarget,
                resources.activeStrategies,
                () -> {
                    if (uploadHybridSlots) {
                        sectionSortOrder.uploadFilteredSlots(
                                resources.runtime.activeSectionOrder().buffer(), compactDispatchSlots,
                                finalDispatchedSections, pciRecordingSink(cmd));
                    } else if (uploadFallbackSort) {
                        sectionSortOrder.updateAndUpload(
                                resources.runtime.activeSectionOrder().buffer(),
                                lastCamX,
                                lastCamY,
                                lastCamZ,
                                finalDispatchedSections,
                                resources.arena,
                                prevSortDirty,
                                pciRecordingSink(cmd));
                    }
                    if (resources.dynamicQuadRing != null && dynamicQuadCount > 0) {
                        resources.dynamicQuadRing.flushPendingCopy(cmd);
                    }
                },
                (pass, isStart) -> gpuTelemetry.recordPassTimestamp(cmd, frameIndex, pass, isStart)
        ));

        gpuTelemetry.recordPassTimestamp(cmd, frameIndex, dev.voxelc.core.telemetry.VulkanTimestampProfiler.Pass.RESOLVE, true);
        long internalColorImg = vr.images().overlayColor() != null ? vr.images().overlayColor().image() : 0L;
        long internalDepthImg = vr.images().overlayDepth() != null ? vr.images().overlayDepth().image() : 0L;
        resources.resolveBridge.copyFromInternalOverlayIfNeeded(
                cmd, internalColorImg, internalDepthImg, w, h, !diffCompare && mode.writesDepth());

        if (mainTarget != null) {
            loggedMissingMainTargetWarning = false;
            if (diffCompare) {
                resources.resolveBridge.resolveDiffToMainTarget(mainTarget);
            } else {
                resources.resolveBridge.resolveToMainTarget(mode, mainTarget);
            }
        } else if (!loggedMissingMainTargetWarning) {
            loggedMissingMainTargetWarning = true;
            LOGGER.warn("VoxelC computed frame ({}x{}, mode={}) but Minecraft mainRenderTarget was null; resolve skipped.",
                    w, h, mode.name());
        }
        gpuTelemetry.recordPassTimestamp(cmd, frameIndex, dev.voxelc.core.telemetry.VulkanTimestampProfiler.Pass.RESOLVE, false);
        gpuTelemetry.recordEndAndCounterCopy(cmd, frameIndex, vr.worldBuffers().diagCounters().buffer(), mode);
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
        if (resources.closed) {
            return;
        }
        handAndSkyExecutor.executeHandSubFrame(
                cmd, resources.runtime, resources.pipelines, resources.resolveBridge,
                resources.dynamicQuadRing, resources.bindlessDescriptorSet,
                resources.activeStrategies, mainTarget, diffCompare, frameIndex, mode, config, camFrame,
                hudProjection, elapsedSeconds, viewportWidth, viewportHeight, heavyTileChunkQuads,
                microMaxPixels, microCutoutMaxPixels, handQuadOffset, handQuadCount,
                (pass, isStart) -> gpuTelemetry.recordPassTimestamp(cmd, frameIndex, pass, isStart));
    }

    int residentSections() {
        return resources.arena != null ? resources.arena.residentCount() : 0;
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
                    ? resources.runtime.advanceSectionOrderSlot()
                    : resources.runtime.activeSectionOrder();
            resources.runtime.writeBufferOrUpdate(cmd, target, dstOff, data);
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
        return resources.arena != null ? resources.arena.allocatedVoxelQuadSlots() : allocatedQuadSlots;
    }

    /** Evicts all GPU-resident sections in chunk column {@code (chunkX, chunkZ)}. */
    void evictChunkColumn(int chunkX, int chunkZ) {
        if (resources.arena == null || resources.closed) {
            return;
        }
        if (resources.arena.evictChunkColumn(chunkX, chunkZ) > 0) {
            allocatedQuadSlots = resources.arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
    }

    /** Clears all GPU-resident sections on world unload / dimension switch / resource reload. */
    void resetWorld() {
        if (resources.arena != null && !resources.closed) {
            resources.arena.reset();
            sectionSortDirty = true;
        }
        vanillaVisibilityBridge.reset();
        sectionSortOrder.reset();
        allocatedQuadSlots = 0;
        lastDispatchedSectionSlots = 0;
        resources.uploadedMaterialVersion = -1;
        hiZPyramidPrimed = false;
        sectionUploadController.resetFirstUploadLog();
    }

    VoxelCGpuTelemetry telemetry() {
        return gpuTelemetry;
    }

    VoxelCRegistrySync registrySync() {
        return registrySync;
    }

    static void uploadBaselineMaterialTable(ArenaPoolBackend backend) {
        GpuBridgeResources.uploadBaselineMaterialTable(backend);
    }

    @Override
    public void close() {
        resources.closeAll(registrySync, gpuTelemetry);
    }

    private static boolean isCameraInsideSolidBlock(Minecraft mc, double camX, double camY, double camZ) {
        if (mc == null || mc.level == null) {
            return false;
        }
        return mc.level.getBlockState(net.minecraft.core.BlockPos.containing(camX, camY, camZ)).isSolidRender();
    }
}
