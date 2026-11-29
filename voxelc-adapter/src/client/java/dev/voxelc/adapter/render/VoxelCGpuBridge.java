package dev.voxelc.adapter.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.RenderpearlResolveBridge;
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
import dev.voxelc.core.shader.CompiledShader;
import dev.voxelc.core.shader.GlslPostProcessor;
import dev.voxelc.core.shader.ShaderCompileOptions;
import dev.voxelc.core.shader.SlangShaderCompiler;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanBindlessDescriptorSet;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import dev.voxelc.core.vulkan.runtime.VulkanDynamicQuadRing;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.core.vulkan.runtime.VulkanSync2;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    private RenderpearlResolveBridge resolveBridge;
    private VoxelCLiveRenderer.CompiledPipelineBundle activeBundle;
    private int allocatedQuadSlots;
    private int uploadedMaterialVersion = -1;
    private boolean sectionSortDirty;
    private boolean hiZPyramidPrimed;
    private boolean loggedFirstSectionUpload;
    private boolean loggedFirstDispatch;
    private boolean loggedSkippedFrameWarning;
    private boolean loggedMissingMainTargetWarning;
    private boolean loggedMissingResolveTargetWarning;
    private boolean closed;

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
        ensureReady(device, bundle, config, subgroupSizeControlEnabled, 32, 32, bindlessTexturesEnabled);
    }

    void ensureReady(
            VkDevice device,
            VoxelCLiveRenderer.CompiledPipelineBundle bundle,
            TerrainConfig config,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            boolean bindlessTexturesEnabled) {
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
            long bindlessLayout = bindlessDescriptorSet != null
                    ? bindlessDescriptorSet.descriptorSetLayout()
                    : 0L;
            pipelines = new VulkanComputePipelineSet(
                    device,
                    bundle.computeSpirv(),
                    bindlessLayout,
                    subgroupSizeControlEnabled,
                    minSubgroupSize,
                    maxSubgroupSize);
            if (oldPipelines != null) {
                oldPipelines.close();
            }
            resolveBridge.ensurePipelines(
                    bundle.resolveVertGlsl(),
                    bundle.resolveFragNoDepthGlsl(),
                    bundle.resolveFragDepthGlsl(),
                    bundle.resolveFragDiffGlsl());
            activeBundle = bundle;
            LOGGER.info("VoxelC built VulkanComputePipelineSet (11 passes, bindlessSet1={}) & Renderpearl resolve pipelines.",
                    bindlessLayout != 0L);
        }
    }

    /**
     * Drains up to {@code maxUploads} completed section extractions from {@code coordinator} and
     * uploads them into {@link VmaRegionArena}.
     */
    void drainAndUploadSections(
            TerrainCoordinator coordinator,
            int maxUploads,
            long frameIndex,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame) {
        if (arena == null || closed) {
            return;
        }
        List<TerrainCoordinator.CompletedSection> completed = coordinator.drainPendingUploads(maxUploads);
        if (completed.isEmpty()) {
            return;
        }
        int camSecX = camFrame != null ? Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16) : 0;
        int camSecY = camFrame != null ? Math.floorDiv((int) Math.floor(camFrame.camPosY()), 16) : 0;
        int camSecZ = camFrame != null ? Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16) : 0;

        for (TerrainCoordinator.CompletedSection sec : completed) {
            SubchunkExtractor.ExtractedSection ext = sec.extracted();
            SectionSnapshot snap = ext.snapshot();
            GreedyMesher.MeshResult mesh = GreedyMesher.mesh(snap);
            List<QuadData> voxelQuads = mesh.quads();
            List<GeneralQuadLayout.GeneralQuad> generalQuads = ext.stream1Quads();

            ByteBuffer voxelBuf = packVoxelQuads(voxelQuads);
            ByteBuffer generalBuf = packGeneralQuads(generalQuads);
            packOccupancy(mesh.occupancyBitmap());
            packLightGrid(snap.lightGrid());
            packBiomePalette(snap.biomePalette());

            boolean hasTranslucent = generalQuads.stream()
                    .anyMatch(q -> GeneralQuadLayout.renderLayer(q.packedMeta()) == GeneralQuadLayout.LAYER_TRANSLUCENT);

            VmaRegionArena.ResidentSection uploaded = arena.uploadSection(
                    new VmaRegionArena.SectionKey(sec.sectionX(), sec.sectionY(), sec.sectionZ()),
                    voxelBuf, voxelQuads.size(),
                    generalBuf, generalQuads.size(),
                    occupancyScratch,
                    lightGridScratch,
                    biomePaletteScratch,
                    hasTranslucent,
                    frameIndex,
                    key -> !hasLastCamera || SectionFrustumCuller.intersectsSection(
                            lastFrustumPlanes, key.sx(), key.sy(), key.sz(), lastCamX, lastCamY, lastCamZ),
                    key -> Math.max(
                            Math.abs(key.sx() - camSecX),
                            Math.max(Math.abs(key.sy() - camSecY), Math.abs(key.sz() - camSecZ)))
            );
            allocatedQuadSlots += uploaded.voxelQuadCount();
            sectionSortDirty = true;
        }
        if (!loggedFirstSectionUpload && arena.residentCount() > 0) {
            loggedFirstSectionUpload = true;
            LOGGER.info("VoxelC uploaded first {} sections (total resident={}, allocatedQuadSlots={}).",
                    completed.size(), arena.residentCount(), allocatedQuadSlots);
        }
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
            int heavyTileChunkQuads) {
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

        VmaVulkanRuntime.ViewportResources vr = runtime.viewportResources();
        if (vr == null || vr.sizing().width() != w || vr.sizing().height() != h) {
            vr = runtime.allocateViewportResources(w, h, config.maxSetupQuads(), MAX_INDICES_PER_BIN);
            sectionSortDirty = true;
            hiZPyramidPrimed = false;
        }
        resolveBridge.ensureTargets(w, h);

        int maxWorkItems = vr.sizing().maxWorkItemsPerBin();
        boolean diffCompare = dev.voxelc.adapter.VoxelCClientMod.isDiffCompareActive(mode, config);
        int effectiveShaderModeId = diffCompare ? DebugViewMode.SHADED.shaderModeId() : mode.shaderModeId();
        int frameFlags = (heavyTileChunkQuads & 0xFFFF) << 16;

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
                effectiveHiZMode);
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
                    key -> Math.max(
                            Math.abs(key.sx() - camSecX),
                            Math.max(Math.abs(key.sy() - camSecY), Math.abs(key.sz() - camSecZ)))
            );
            if (evicted > 0) {
                sectionSortDirty = true;
            }
        }

        Minecraft mc = Minecraft.getInstance();
        int dispatchedSections = vanillaVisibilityBridge.preparePrimaryCameraDispatch(
                mc,
                arena,
                config.maxFrustumDistance(),
                config.maxUploadsPerFrame(),
                frameIndex,
                lastFrustumPlanes,
                lastCamX,
                lastCamY,
                lastCamZ,
                compactDispatchSlots
        );
        if (dispatchedSections >= 0) {
            sectionSortOrder.uploadFilteredSlots(cmd, vr.sectionOrder().buffer(), compactDispatchSlots, dispatchedSections);
            arena.touchSectionSlots(compactDispatchSlots, dispatchedSections, frameIndex);
            sectionSortDirty = false;
        } else {
            sectionSortOrder.updateAndUpload(
                    cmd,
                    vr.sectionOrder().buffer(),
                    lastCamX,
                    lastCamY,
                    lastCamZ,
                    arena.activeSectionSlotBound(),
                    arena,
                    sectionSortDirty);
            sectionSortDirty = false;
            dispatchedSections = arena.activeSectionSlotBound();
        }

        ShadingUniformsLayout.ShadingUniforms shadingUniforms =
                RenderpearlCameraExtractor.buildShadingUniforms(camFrame);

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
        int dynamicQuadCount = registrySync.lastDynamicQuadCount();
        long dynamicBufHandle = 0L;
        if (dynamicQuadRing != null) {
            if (dynamicQuadCount > 0) {
                dynamicQuadRing.flushPendingCopy(cmd);
            }
            dynamicBufHandle = dynamicQuadRing.activeDeviceBufferHandle();
        }
        long bindlessSetHandle = bindlessDescriptorSet != null ? bindlessDescriptorSet.descriptorSet() : 0L;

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
                (pass, isStart) -> gpuTelemetry.recordPassTimestamp(cmd, frameIndex, pass, isStart)
        );

        gpuTelemetry.recordPassTimestamp(cmd, frameIndex, dev.voxelc.core.telemetry.VulkanTimestampProfiler.Pass.RESOLVE, true);
        copyOverlayToResolveTargets(cmd, vr, w, h, !diffCompare && mode.writesDepth());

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

    int allocatedQuadSlots() {
        return allocatedQuadSlots;
    }

    /** Evicts all GPU-resident sections in chunk column {@code (chunkX, chunkZ)}. */
    void evictChunkColumn(int chunkX, int chunkZ) {
        if (arena == null || closed) {
            return;
        }
        if (arena.evictChunkColumn(chunkX, chunkZ) > 0) {
            sectionSortDirty = true;
        }
    }

    /** Clears all GPU-resident sections on world unload / dimension switch. */
    void resetWorld() {
        if (arena != null && !closed) {
            arena.reset();
            sectionSortDirty = true;
        }
        allocatedQuadSlots = 0;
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

    private void copyOverlayToResolveTargets(
            VkCommandBuffer cmd,
            VmaVulkanRuntime.ViewportResources vr,
            int width,
            int height,
            boolean copyDepth) {
        long dstColor = resolveBridge.overlayColorImageHandle();
        long dstDepth = resolveBridge.overlayDepthImageHandle();
        if (dstColor == 0L || (copyDepth && dstDepth == 0L)) {
            if (!loggedMissingResolveTargetWarning) {
                loggedMissingResolveTargetWarning = true;
                LOGGER.warn(
                        "VoxelC skipping overlay copy: resolve target handles unavailable (dstColor=0x{}, dstDepth=0x{}, copyDepth={}).",
                        Long.toHexString(dstColor),
                        Long.toHexString(dstDepth),
                        copyDepth);
            }
            return;
        }
        loggedMissingResolveTargetWarning = false;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int count = copyDepth ? 2 : 1;
            VkImageMemoryBarrier2.Buffer preBarriers = VkImageMemoryBarrier2.calloc(count * 2, stack);
            fillBarrier(preBarriers.get(0), vr.overlayColor().image(),
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            fillBarrier(preBarriers.get(1), dstColor,
                    VK13.VK_PIPELINE_STAGE_2_NONE, 0L,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            if (copyDepth) {
                fillBarrier(preBarriers.get(2), vr.overlayDepth().image(),
                        VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
                fillBarrier(preBarriers.get(3), dstDepth,
                        VK13.VK_PIPELINE_STAGE_2_NONE, 0L,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            }
            VulkanSync2.cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(preBarriers));

            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
            region.srcSubresource(s -> s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1));
            region.dstSubresource(s -> s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1));
            region.extent(e -> e.width(width).height(height).depth(1));
            VK10.vkCmdCopyImage(cmd, vr.overlayColor().image(), VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    dstColor, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
            if (copyDepth) {
                VK10.vkCmdCopyImage(cmd, vr.overlayDepth().image(), VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        dstDepth, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
            }

            VkImageMemoryBarrier2.Buffer postBarriers = VkImageMemoryBarrier2.calloc(count * 2, stack);
            fillBarrier(postBarriers.get(0), dstColor,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            fillBarrier(postBarriers.get(1), vr.overlayColor().image(),
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            if (copyDepth) {
                fillBarrier(postBarriers.get(2), dstDepth,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                fillBarrier(postBarriers.get(3), vr.overlayDepth().image(),
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                        VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                        VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
            VulkanSync2.cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(postBarriers));
        }
    }

    private static void fillBarrier(
            VkImageMemoryBarrier2 b, long image,
            long srcStage, long srcAccess, long dstStage, long dstAccess,
            int oldLayout, int newLayout) {
        b.sType$Default()
                .srcStageMask(srcStage).srcAccessMask(srcAccess)
                .dstStageMask(dstStage).dstAccessMask(dstAccess)
                .oldLayout(oldLayout).newLayout(newLayout)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(r -> r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1));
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

    private void packBiomePalette(int[] palette) {
        biomePaletteScratch.clear();
        for (int i = 0; i < 256; i++) {
            biomePaletteScratch.putInt(i * Integer.BYTES, palette[i]);
        }
        biomePaletteScratch.position(0).limit(256 * Integer.BYTES);
    }

    private static volatile Method cachedCompileModuleMethod;

    static Map<String, String> buildComputeCompileMacros(
            dev.voxelc.api.HardwareSnapshot hw,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask
    ) {
        dev.voxelc.api.HardwareSnapshot resolved = hw != null ? hw : dev.voxelc.api.HardwareSnapshot.UNKNOWN;
        int heavyTileChunkQuads = resolved.heavyTileChunkQuads() > 0 ? resolved.heavyTileChunkQuads() : 256;
        int cutoutCompactCap = heavyTileChunkQuads > 256 ? 512 : 256;
        return Map.of(
                "RASTER_BATCH_SIZE", Integer.toString(resolved.rasterBatchSize() > 0 ? resolved.rasterBatchSize() : 8),
                "TRANSLUCENT_BATCH_SIZE", Integer.toString(resolved.translucentBatchSize() > 0 ? resolved.translucentBatchSize() : 4),
                "MICRO_MAX_PIXELS", Integer.toString(resolved.microMaxPixels() > 0 ? resolved.microMaxPixels() : 16),
                "MICRO_CUTOUT_MAX_PIXELS", Integer.toString(resolved.microCutoutMaxPixels() > 0 ? resolved.microCutoutMaxPixels() : 8),
                "HEAVY_TILE_CHUNK_QUADS", Integer.toString(heavyTileChunkQuads),
                "CUTOUT_COMPACT_CAP", Integer.toString(cutoutCompactCap),
                "ENABLE_CUTOUT_ALPHA_MASK", enableCutoutAlphaMask ? "1" : "0",
                "USE_SHARED_INT64_ATOMICS", useSharedInt64Atomics ? "1" : "0"
        );
    }

    static VoxelCLiveRenderer.CompiledPipelineBundle compileAllShaders(
            Supplier<SlangShaderCompiler> compilerFactory,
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
            Supplier<SlangShaderCompiler> compilerFactory,
            LongSupplier nanoTimeSupplier,
            dev.voxelc.api.HardwareSnapshot hardwareSnapshot,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask) {
        long startNanos = nanoTimeSupplier.getAsLong();
        Map<String, String> computeMacros = buildComputeCompileMacros(
                hardwareSnapshot, useSharedInt64Atomics, enableCutoutAlphaMask);
        LOGGER.info("VoxelC compiling {} compute passes with macros: {}",
                ComputePassId.values().length, new java.util.TreeMap<>(computeMacros));
        ShaderCompileOptions computeOptions = ShaderCompileOptions.spirv15(computeMacros);

        EnumMap<ComputePassId, byte[]> spirvByPass = new EnumMap<>(ComputePassId.class);
        try (SlangShaderCompiler compiler = Objects.requireNonNull(
                compilerFactory.get(), "compilerFactory returned null")) {
            for (ComputePassId pass : ComputePassId.values()) {
                String path = pass.shaderPath();
                String moduleName = path.endsWith(".slang")
                        ? path.substring(0, path.length() - ".slang".length())
                        : path;
                CompiledShader compiled = invokeCompileModule(
                        compiler,
                        moduleName,
                        pass.entryPoint(),
                        computeOptions
                );
                spirvByPass.put(pass, compiled.bytecode());
            }

            String resolveVert = GlslPostProcessor.stripResolveSamplerSuffixes(
                    invokeCompileModule(compiler, "resolve", "vertexMain", ShaderCompileOptions.glsl460(Map.of()))
                            .asUtf8Text());
            String resolveFragNoDepth = GlslPostProcessor.stripResolveSamplerSuffixes(
                    invokeCompileModule(compiler, "resolve", "fragmentMain", ShaderCompileOptions.glsl460(Map.of()))
                            .asUtf8Text());
            String resolveFragDepth = GlslPostProcessor.stripResolveSamplerSuffixes(
                    invokeCompileModule(compiler, "resolve", "fragmentMain",
                            ShaderCompileOptions.glsl460(Map.of("VOXELC_WRITE_DEPTH", "1")))
                            .asUtf8Text());
            String resolveFragDiff = GlslPostProcessor.stripResolveSamplerSuffixes(
                    invokeCompileModule(compiler, "resolve", "fragmentMain",
                            ShaderCompileOptions.glsl460(Map.of("VOXELC_DIFF_COMPARE", "1")))
                            .asUtf8Text());

            long elapsedMs = Math.max(0L, (nanoTimeSupplier.getAsLong() - startNanos) / 1_000_000L);
            return new VoxelCLiveRenderer.CompiledPipelineBundle(
                    spirvByPass, resolveVert, resolveFragNoDepth, resolveFragDepth, resolveFragDiff, elapsedMs);
        }
    }

    private static CompiledShader invokeCompileModule(
            SlangShaderCompiler compiler,
            String moduleName,
            String entryPoint,
            ShaderCompileOptions options) {
        try {
            Method compileMethod = findCompileModuleMethod();
            return (CompiledShader) compileMethod.invoke(compiler, moduleName, entryPoint, null, options);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Slang shader compilation failed for " + moduleName, cause);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to invoke SlangShaderCompiler.compileModule", e);
        }
    }

    private static Method findCompileModuleMethod() throws ReflectiveOperationException {
        Method m = cachedCompileModuleMethod;
        if (m != null) {
            return m;
        }
        for (Method candidate : SlangShaderCompiler.class.getMethods()) {
            if ("compileModule".equals(candidate.getName()) && candidate.getParameterCount() == 4) {
                cachedCompileModuleMethod = candidate;
                return candidate;
            }
        }
        throw new NoSuchMethodException("SlangShaderCompiler.compileModule(4)");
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
