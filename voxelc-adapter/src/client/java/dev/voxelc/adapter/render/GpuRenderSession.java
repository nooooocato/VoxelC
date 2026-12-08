package dev.voxelc.adapter.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.commands.RenderPass;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlHandleUnwrapper;
import dev.voxelc.adapter.backend.vulkan.RenderpearlResolveBridge;
import dev.voxelc.adapter.texture.TierATextureCoordinator;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.material.GpuTextureFormatNegotiator;
import dev.voxelc.core.material.TierATextureArrayPoolManager;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import dev.voxelc.core.vulkan.runtime.BackendStrategyBundle;
import dev.voxelc.core.rendergraph.DeferredCloseQueue;
import dev.voxelc.core.rendergraph.HandTileRoi;
import dev.voxelc.core.vulkan.runtime.FrameDispatchRequest;
import dev.voxelc.core.vulkan.runtime.HandSubFrameRequest;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanBindlessDescriptorSet;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import dev.voxelc.core.vulkan.runtime.VulkanDynamicQuadRing;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.core.vulkan.runtime.VulkanTierAArrayBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns live Vulkan/VMA GPU resources, persistent section arena, compute pipelines, Stream 2 ring,
 * bindless descriptor set, and shared {@link RenderpearlResolveBridge}, executing world frames,
 * sky/cloud uniform packing, and isolated first-person hand sub-frames from {@link FrameContext}.
 */
public final class GpuRenderSession implements AutoCloseable {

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
    private final Matrix4f handScratchProj = new Matrix4f();
    private final Matrix4f handScratchCombined = new Matrix4f();

    private final SectionUploadController sectionUploadController;
    private final SectionSortOrder sectionSortOrder = new SectionSortOrder();
    private final VanillaVisibilityBridge vanillaVisibilityBridge;
    private final SkyAndCloudExtractor skyAndCloudExtractor;
    private final ResourcePackAssetContext assetContext;
    private final RenderpearlResolveBridge resolveBridge;
    private final int[] compactDispatchSlots = new int[PrimId.MAX_RESIDENT_SECTIONS];
    private final VoxelCGpuTelemetry gpuTelemetry = new VoxelCGpuTelemetry();
    private final VoxelCRegistrySync registrySync = new VoxelCRegistrySync();
    private final DeferredCloseQueue<VulkanComputePipelineSet> retiredPipelines =
            new DeferredCloseQueue<>(3);

    private VmaVulkanRuntime runtime;
    private VmaRegionArena arena;
    private VulkanDynamicQuadRing dynamicQuadRing;
    private VulkanBindlessDescriptorSet bindlessDescriptorSet;
    private VulkanTierAArrayBackend tierABackend;
    private TierATextureArrayPoolManager tierAPoolManager;
    private TierATextureCoordinator tierATextureCoordinator;
    private VulkanComputePipelineSet pipelines;
    private GpuFrameLifecycleHook frameLifecycleHook;
    private CompiledPipelineBundle activeBundle;
    private BackendStrategyBundle activeStrategies = BackendStrategyBundle.BASELINE;
    private BiConsumer<CompiledPipelineBundle, Integer> pipelineSwapObserver;

    private int uploadedMaterialVersion = -1;
    private boolean twoPhaseHiZEnabled = TerrainConfig.DEFAULT_TWO_PHASE_HIZ;
    private boolean twoPhaseHiZInitialized;
    private boolean closed;
    private int allocatedQuadSlots;
    private boolean sectionSortDirty;
    private boolean hiZPyramidPrimed;
    private boolean loggedFirstDispatch;
    private boolean loggedFirstSkyClouds;
    private boolean loggedFirstHandDispatch;
    private boolean loggedSkippedFrameWarning;
    private boolean loggedMissingMainTargetWarning;
    private int lastDispatchedSectionSlots;
    private boolean pendingUploadHybridSlots;
    private boolean pendingUploadFallbackSort;
    private boolean pendingPrevSortDirty;

    GpuRenderSession() {
        this(new SectionCompileHooks(), new SkyAndCloudExtractor(),
                ResourcePackAssetContext.createDefault(), new RenderpearlResolveBridge());
    }

    public GpuRenderSession(
            SectionCompileHooks sectionCompileHooks,
            SkyAndCloudExtractor skyAndCloudExtractor,
            ResourcePackAssetContext assetContext,
            RenderpearlResolveBridge resolveBridge) {
        Objects.requireNonNull(sectionCompileHooks, "sectionCompileHooks");
        this.sectionUploadController = new SectionUploadController(sectionCompileHooks);
        this.vanillaVisibilityBridge = new VanillaVisibilityBridge(sectionCompileHooks);
        this.skyAndCloudExtractor = Objects.requireNonNull(skyAndCloudExtractor, "skyAndCloudExtractor");
        this.assetContext = Objects.requireNonNull(assetContext, "assetContext");
        this.resolveBridge = Objects.requireNonNull(resolveBridge, "resolveBridge");
    }

    /** Returns the single shared {@link RenderpearlResolveBridge} used by this GPU session. */
    public RenderpearlResolveBridge resolveBridge() {
        return resolveBridge;
    }

    /** Installs an optional cold-path {@link GpuFrameLifecycleHook} ({@code null} in release builds). */
    public void setFrameLifecycleHook(GpuFrameLifecycleHook hook) {
        this.frameLifecycleHook = hook;
        if (hook != null && runtime != null) {
            hook.onGpuInitialized(runtime);
        }
    }

    /** Attaches the runtime-owned {@link TierATextureCoordinator} for Tier A pool wiring. */
    public void setTierATextureCoordinator(TierATextureCoordinator coordinator) {
        this.tierATextureCoordinator = coordinator;
    }

    /** Returns the active {@link VmaVulkanRuntime}, or {@code null} before GPU init. */
    public VmaVulkanRuntime runtime() {
        return runtime;
    }

    /** Returns the active resident {@code ownerSlot} for section {@code (sx, sy, sz)}, or {@code -1}. */
    public int findResidentSectionSlot(int sx, int sy, int sz) {
        return arena != null ? arena.findSectionSlot(sx, sy, sz) : -1;
    }

    /** Returns the resident section descriptor at {@code ownerSlot}, or {@code null}. */
    public VmaRegionArena.ResidentSection residentSectionAtSlot(int ownerSlot) {
        return arena != null ? arena.residentAtSlot(ownerSlot) : null;
    }

    /** Configures whether direct-write host {@code R32_SFLOAT} storage images are supported. */
    void setDirectDepthStorageSupported(boolean supported) {
        resolveBridge.setDirectDepthStorageSupported(supported);
    }

    /** Registers an optional callback invoked after {@link #ensureReady} swaps compute &amp; resolve pipelines. */
    void setPipelineSwapObserver(BiConsumer<CompiledPipelineBundle, Integer> observer) {
        this.pipelineSwapObserver = observer;
    }

    /** Returns the active bindless {@code set=2} descriptor set layout handle, or {@code 0L}. */
    long bindlessLayoutHandle() {
        return bindlessDescriptorSet != null ? bindlessDescriptorSet.descriptorSetLayout() : 0L;
    }

    /** Resets per-frame PCIe transfer accounting at frame start (Stage 1 before section uploads). */
    void beginTransferFrame() {
        gpuTelemetry.beginTransferFrame();
    }

    /** Applies runtime configuration updates pushed by {@code ClientLifecycleBus#onConfigChanged}. */
    public void onConfigChanged(TerrainConfig config) {
        if (config == null) {
            return;
        }
        boolean nextTwoPhase = config.twoPhaseHiZEnabled();
        if (twoPhaseHiZInitialized
                && VanillaVisibilityBridge.shouldResetHiZPrimeOnToggle(twoPhaseHiZEnabled, nextTwoPhase)) {
            hiZPyramidPrimed = false;
        }
        twoPhaseHiZEnabled = nextTwoPhase;
        twoPhaseHiZInitialized = true;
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
        ensureReady(
                device, bundle, config, subgroupSizeControlEnabled, minSubgroupSize, maxSubgroupSize,
                bindlessTexturesEnabled, frameIndex, artifactCache, pipelineCacheKey,
                GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED);
    }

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
            String pipelineCacheKey,
            GpuTextureFormatNegotiator.CompressionCapabilities compressionCapabilities) {
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(bundle, "bundle");
        Objects.requireNonNull(config, "config");
        if (closed) {
            return;
        }
        if (!twoPhaseHiZInitialized) {
            twoPhaseHiZEnabled = config.twoPhaseHiZEnabled();
            twoPhaseHiZInitialized = true;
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
                    tierABackend = new VulkanTierAArrayBackend(runtime);
                    tierAPoolManager = new TierATextureArrayPoolManager(
                            registrySync.bindlessTextureRegistry(), tierABackend);
                    if (tierATextureCoordinator != null) {
                        GpuTextureFormatNegotiator.CompressionCapabilities effectiveCaps =
                                compressionCapabilities != null
                                        ? compressionCapabilities
                                        : GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED;
                        tierATextureCoordinator.attachGpuBackend(
                                tierAPoolManager,
                                tierABackend::enqueueLayerMipUpload,
                                new GpuTextureFormatNegotiator(effectiveCaps));
                    }
                } catch (RuntimeException ex) {
                    LOGGER.warn("VoxelC bindless set=2 / Tier A pool init failed; falling back to slot 0 atlas.", ex);
                    if (tierABackend != null) {
                        tierABackend.close();
                        tierABackend = null;
                    }
                    tierAPoolManager = null;
                    bindlessDescriptorSet = null;
                    registrySync.attachBindlessBackend(null);
                }
            }
            uploadBaselineMaterialTable(runtime, assetContext.blockMaterials());
            uploadedMaterialVersion = assetContext.blockMaterials().version();
            gpuTelemetry.ensureReady(runtime);
            if (frameLifecycleHook != null) {
                frameLifecycleHook.onGpuInitialized(runtime);
            }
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
            VulkanComputePipelineSet newPipelines = prebuilt != null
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
            try {
                resolveBridge.ensurePipelines(
                        bundle.resolveVertGlsl(),
                        bundle.resolveFragNoDepthGlsl(),
                        bundle.resolveFragDepthGlsl(),
                        bundle.resolveFragDiffGlsl());
            } catch (Throwable t) {
                newPipelines.close();
                throw t;
            }
            pipelines = newPipelines;
            if (oldPipelines != null) {
                retiredPipelines.retire(oldPipelines, frameIndex);
            }
            activeBundle = bundle;
            activeStrategies = BackendStrategyBundle.assemble(bundle.backendProfile());
            DiagnosticsSpi.shaderInspectionSink().publishCompileConfig(bundle.compileConfig());
            if (pipelineSwapObserver != null) {
                pipelineSwapObserver.accept(bundle, pipelines.publishedIsaPassCount());
            }
            LOGGER.info("VoxelC {} VulkanComputePipelineSet ({} passes, bindlessSet2={}) & Renderpearl resolve pipelines.",
                    prebuilt != null ? "swapped pre-built" : "built",
                    ComputePassId.PASS_COUNT,
                    bindlessLayout != 0L);
        }
        retiredPipelines.drainExpired(frameIndex);
    }

    boolean isArenaReady() {
        return arena != null && runtime != null && !closed;
    }

    /**
     * Drains up to {@code maxUploads} completed section extractions from {@code coordinator} using
     * current-frame frustum planes from {@code ctx} and uploads them into {@link VmaRegionArena}.
     */
    boolean drainAndUploadSections(
            TerrainCoordinator coordinator,
            int maxUploads,
            FrameContext ctx) {
        if (arena == null || runtime == null || closed) {
            return false;
        }
        boolean uploaded = sectionUploadController.drainAndUploadSections(
                arena, runtime, coordinator, maxUploads, ctx);
        if (uploaded) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
        return uploaded;
    }

    /**
     * Executes the full 11-pass compute pipeline, copies {@code overlayColor}/{@code overlayDepth}
     * into Renderpearl's resolve targets if needed, and draws the fullscreen resolve pass onto
     * {@code mainTarget}.
     */
    void executeWorldFrame(
            VkCommandBuffer cmd,
            Minecraft mc,
            RenderTarget mainTarget,
            TerrainConfig config,
            FrameContext ctx,
            VanillaVisibilityBridge.SectionCoordPredicate trackedPredicate) {
        executeWorldFrame(cmd, mc, mainTarget, config, ctx, trackedPredicate, null);
    }

    /**
     * Executes the full compute pipeline (optionally pre-executing Vanilla {@code executeSolid}
     * fallback features and seeding {@code uOutColor}/{@code uOutDepth} from {@code mainTarget}
     * so translucent and cutout geometry depth-test and blend cleanly against End Portal / Gateway
     * and custom mod solid BlockEntities), then resolves onto {@code mainTarget}.
     */
    void executeWorldFrame(
            VkCommandBuffer cmd,
            Minecraft mc,
            RenderTarget mainTarget,
            TerrainConfig config,
            FrameContext ctx,
            VanillaVisibilityBridge.SectionCoordPredicate trackedPredicate,
            Consumer<RenderPass> vanillaSolidPrepassDrawer) {
        RenderpearlCameraExtractor.CapturedCameraFrame camFrame = ctx.cameraFrame();
        if (runtime == null || pipelines == null || camFrame == null || closed) {
            if (!closed && !loggedSkippedFrameWarning) {
                loggedSkippedFrameWarning = true;
                LOGGER.warn(
                        "VoxelC skipping GPU frame execution (runtime={}, pipelines={}, camFrame={}).",
                        runtime != null, pipelines != null, camFrame != null);
            }
            return;
        }
        loggedSkippedFrameWarning = false;

        long frameIndex = ctx.frameIndex();
        DebugViewMode mode = ctx.activeMode();
        boolean diffCompare = ctx.diffCompare();
        int w = Math.max(1, ctx.viewportWidth());
        int h = Math.max(1, ctx.viewportHeight());
        float[] frustumPlanes = ctx.frustumPlanes();
        double camX = camFrame.camPosX();
        double camY = camFrame.camPosY();
        double camZ = camFrame.camPosZ();

        ViewportResourceSet vr = ensureViewportResourcesForFrame(w, h, config, diffCompare, frameIndex);
        int maxWorkItems = vr.sizing().maxWorkItemsPerBin();
        int effectiveShaderModeId = diffCompare ? DebugViewMode.SHADED.shaderModeId() : mode.shaderModeId();
        int frameFlags = FrameUniformsLayout.packFrameFlags(ctx.heavyTileChunkQuads());
        int effectiveHiZMode = VanillaVisibilityBridge.resolveEffectiveHiZMode(twoPhaseHiZEnabled, hiZPyramidPrimed);

        evictRetentionSectionsIfDue(frameIndex, config, frustumPlanes, camX, camY, camZ);
        final int dispatchedSections = prepareSectionDispatchAndUploadFlags(
                mc, config, frustumPlanes, camX, camY, camZ, frameIndex, trackedPredicate);
        writeFrameAndShadingUniformBuffers(
                camFrame, config, dispatchedSections, effectiveShaderModeId, frameFlags,
                ctx.elapsedSeconds(), maxWorkItems, effectiveHiZMode,
                ctx.microMaxPixels(), ctx.microCutoutMaxPixels());

        HostGraphicsPort.SamplerImageHandles atlas = RenderpearlHandleUnwrapper.unwrapBlockAtlas();
        HostGraphicsPort.SamplerImageHandles lightmap = RenderpearlHandleUnwrapper.unwrapLightmap();

        gpuTelemetry.pollAndBeginFrame(cmd, frameIndex, mode, residentSections());
        syncMaterials();
        registrySync.syncBlockAtlasPin(frameIndex, atlas.imageViewHandle(), atlas.samplerHandle());
        registrySync.reclaimRetiredBindlessSlots(frameIndex);
        ByteBuffer activeSkyCloudBuf = prepareSkyCloudUniforms(mode, frameIndex, camFrame, ctx.skyCloudState());
        final int dynamicQuadCount = prepareFrameDynamicQuads(frameIndex, registrySync, dynamicQuadRing);
        ctx.setDynamicQuadCount(dynamicQuadCount);
        long dynamicBufHandle = dynamicQuadRing != null ? dynamicQuadRing.activeDeviceBufferHandle() : 0L;
        long bindlessSetHandle = bindlessDescriptorSet != null
                ? bindlessDescriptorSet.descriptorSetHandleForFrame(frameIndex)
                : 0L;

        if (!vr.hasInternalOverlayImages() && !resolveBridge.hasDirectLdrTarget()) {
            vr = runtime.ensureInternalOverlayTargets();
        }
        runtime.beginFrameSlots(frameIndex);
        var outputTarget = resolveBridge.acquireComputeOutputTarget(
                false, vr, runtime.viewportImagesInitialized());
        FrameDispatchRequest.VanillaSolidSeedInput vanillaSeed = executeVanillaSolidPrepassIfNeeded(
                cmd, mainTarget, mode, diffCompare, vanillaSolidPrepassDrawer, ctx);
        if (frameLifecycleHook != null) {
            frameLifecycleHook.onBeforeWorldFrame(frameIndex, cmd, runtime, vr.sizing(), outputTarget);
        }
        try {
            VulkanFrameExecutor.recordFrame(FrameDispatchRequest.builder()
                    .cmd(cmd)
                    .pipelines(pipelines)
                    .runtime(runtime)
                    .mode(mode)
                    .activeSectionSlots(dispatchedSections)
                    .uniforms(frameUniformsBuf, shadingUniformsBuf, activeSkyCloudBuf)
                    .externalTextures(new FrameDispatchRequest.ExternalTextures(
                            atlas.imageViewHandle(), atlas.samplerHandle(),
                            lightmap.imageViewHandle(), lightmap.samplerHandle(),
                            bindlessSetHandle))
                    .dynamicStream(new FrameDispatchRequest.DynamicStreamInput(
                            dynamicBufHandle, 0, dynamicQuadCount,
                            arena != null && arena.hasActiveStaticGeneralQuads()))
                    .outputTarget(outputTarget)
                    .vanillaSolidSeed(vanillaSeed)
                    .strategies(activeStrategies)
                    .preBarrierTransfers(() -> flushPreBarrierTransfers(
                            cmd, frameIndex, camX, camY, camZ, dispatchedSections, dynamicQuadCount))
                    .timestampSink((pass, isStart) -> gpuTelemetry.recordPassTimestamp(cmd, frameIndex, pass, isStart))
                    .build());

            gpuTelemetry.recordPassTimestamp(cmd, frameIndex, GpuPassId.RESOLVE, true);
            long internalColorImg = vr.overlayColor() != null ? vr.overlayColor().image() : 0L;
            long internalDepthImg = vr.overlayDepth() != null ? vr.overlayDepth().image() : 0L;
            resolveBridge.copyFromInternalOverlayIfNeeded(
                    cmd, internalColorImg, internalDepthImg, w, h, !diffCompare && mode.writesDepth());
        } finally {
            if (frameLifecycleHook != null) {
                frameLifecycleHook.onAfterWorldFrame(frameIndex, runtime);
            }
            if (vanillaSeed.isActive() && mainTarget != null) {
                resolveBridge.emitPostVanillaSolidReadBarrier(cmd, mainTarget);
            }
        }

        resolveWorldOutputToMainTarget(mainTarget, mode, diffCompare, w, h);
        gpuTelemetry.recordPassTimestamp(cmd, frameIndex, GpuPassId.RESOLVE, false);
        gpuTelemetry.recordEndAndCounterCopy(cmd, frameIndex, vr.diagCounters().buffer(), mode);
        hiZPyramidPrimed = true;

        if (!loggedFirstDispatch) {
            loggedFirstDispatch = true;
            LOGGER.info(
                    "VoxelC dispatched first live Vulkan compute + resolve frame ({}x{}, mode={}, residentSections={}).",
                    w, h, mode.name(), residentSections());
        }
    }

    private ViewportResourceSet ensureViewportResourcesForFrame(
            int w, int h, TerrainConfig config, boolean diffCompare, long frameIndex) {
        ViewportResourceSet prevVr = runtime.viewportResources();
        ViewportResourceSet vr = runtime.allocateViewportResources(
                w, h, config.maxSetupQuads(), MAX_INDICES_PER_BIN, frameIndex,
                activeStrategies.hiZStrategy().usesSamplerFilterMinmax());
        if (vr != prevVr) {
            sectionSortDirty = true;
            hiZPyramidPrimed = false;
        }
        resolveBridge.ensureTargets(w, h, diffCompare, frameIndex);
        return vr;
    }

    private void evictRetentionSectionsIfDue(
            long frameIndex, TerrainConfig config, float[] frustumPlanes, double camX, double camY, double camZ) {
        if ((frameIndex % 30L) != 0L) {
            return;
        }
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        int evicted = arena.evictOutOfRetentionWithGrace(
                config.maxFrustumDistance(),
                config.outOfFrustumRetentionDistance(),
                0,
                frameIndex,
                60L,
                key -> SectionFrustumCuller.intersectsSection(
                        frustumPlanes, key.sx(), key.sy(), key.sz(), camX, camY, camZ),
                key -> SectionUploadController.chebyshevDistXz(key, camSecX, camSecZ)
        );
        if (evicted > 0) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
    }

    private int prepareSectionDispatchAndUploadFlags(
            Minecraft mc,
            TerrainConfig config,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            long frameIndex,
            VanillaVisibilityBridge.SectionCoordPredicate trackedPredicate) {
        VanillaVisibilityBridge.SectionRecoveryAction recoveryAction =
                (mc != null && mc.level != null)
                        ? (sx, sy, sz) -> mc.level.setSectionRangeDirty(sx, sy, sz, sx, sy, sz)
                        : null;
        boolean cameraInsideSolid = isCameraInsideSolidBlock(mc, camX, camY, camZ);
        int dispatchedSections = vanillaVisibilityBridge.preparePrimaryCameraDispatch(
                arena, config.maxFrustumDistance(), frustumPlanes, camX, camY, camZ,
                compactDispatchSlots, frameIndex, trackedPredicate, recoveryAction, cameraInsideSolid);
        boolean useHybridSlots = dispatchedSections >= 0;
        pendingUploadHybridSlots = useHybridSlots && (sectionSortDirty || !vanillaVisibilityBridge.wasLastDispatchClean());
        pendingUploadFallbackSort = !useHybridSlots;
        pendingPrevSortDirty = sectionSortDirty;
        if (useHybridSlots) {
            arena.touchSectionSlots(compactDispatchSlots, dispatchedSections, frameIndex);
        } else {
            dispatchedSections = arena.activeSectionSlotBound();
        }
        sectionSortDirty = false;
        lastDispatchedSectionSlots = dispatchedSections;
        return dispatchedSections;
    }

    private void writeFrameAndShadingUniformBuffers(
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            TerrainConfig config,
            int dispatchedSections,
            int effectiveShaderModeId,
            int frameFlags,
            float elapsedSeconds,
            int maxWorkItems,
            int effectiveHiZMode,
            int microMaxPixels,
            int microCutoutMaxPixels) {
        ShadingUniformsLayout.ShadingUniforms shadingUniforms =
                RenderpearlCameraExtractor.buildShadingUniforms(camFrame);
        frameUniformsBuf.clear();
        RenderpearlCameraExtractor.writeWorldFrameUniforms(
                camFrame, config, dispatchedSections, effectiveShaderModeId, frameFlags,
                elapsedSeconds, maxWorkItems, effectiveHiZMode, microMaxPixels, microCutoutMaxPixels,
                frameUniformsBuf, 0);
        frameUniformsBuf.position(0).limit(FrameUniformsLayout.BYTE_SIZE);

        shadingUniformsBuf.clear();
        ShadingUniformsLayout.writeTo(shadingUniforms, shadingUniformsBuf, 0);
        shadingUniformsBuf.position(0).limit(ShadingUniformsLayout.BYTE_SIZE);
    }

    private FrameDispatchRequest.VanillaSolidSeedInput executeVanillaSolidPrepassIfNeeded(
            VkCommandBuffer cmd,
            RenderTarget mainTarget,
            DebugViewMode mode,
            boolean diffCompare,
            Consumer<RenderPass> vanillaSolidPrepassDrawer,
            FrameContext ctx) {
        if (diffCompare || !mode.isShaded() || vanillaSolidPrepassDrawer == null || mainTarget == null) {
            return FrameDispatchRequest.VanillaSolidSeedInput.NONE;
        }
        FrameDispatchRequest.VanillaSolidSeedInput vanillaSeed =
                resolveBridge.executeVanillaSolidPrepass(cmd, mainTarget, vanillaSolidPrepassDrawer);
        if (vanillaSeed.isActive()) {
            ctx.markVanillaSolidPrepassed();
        }
        return vanillaSeed;
    }

    private void flushPreBarrierTransfers(
            VkCommandBuffer cmd, long frameIndex,
            double camX, double camY, double camZ, int dispatchedSections, int dynamicQuadCount) {
        if (pendingUploadHybridSlots) {
            sectionSortOrder.uploadFilteredSlots(
                    runtime.activeSectionOrder().buffer(), compactDispatchSlots,
                    dispatchedSections, pciRecordingSink(cmd));
        } else if (pendingUploadFallbackSort) {
            sectionSortOrder.updateAndUpload(
                    runtime.activeSectionOrder().buffer(), camX, camY, camZ,
                    dispatchedSections, arena, pendingPrevSortDirty, pciRecordingSink(cmd));
        }
        if (dynamicQuadRing != null && dynamicQuadCount > 0) {
            dynamicQuadRing.flushPendingCopy(cmd);
        }
        if (tierABackend != null) {
            tierABackend.flushPendingOperations(cmd, frameIndex);
        }
        if (bindlessDescriptorSet != null) {
            bindlessDescriptorSet.syncForFrame(frameIndex);
        }
    }

    private void resolveWorldOutputToMainTarget(
            RenderTarget mainTarget, DebugViewMode mode, boolean diffCompare, int w, int h) {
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
    }

    /**
     * Executes an isolated Stream 2 compute sub-frame for First-Person Hand rendering during
     * {@code GameRenderer.render3dHud}, rasterizing {@code [handQuadOffset .. handQuadOffset + handQuadCount)}
     * with {@code ctx.hudProjectionOrNull()} and resolving non-transparent pixels onto {@code mainTarget}.
     */
    boolean executeHandSubFrame(
            VkCommandBuffer cmd,
            RenderTarget mainTarget,
            TerrainConfig config,
            FrameContext ctx) {
        if (closed || ctx == null) {
            return false;
        }
        int handQuadCount = ctx.handQuadCount();
        int handQuadOffset = ctx.handQuadOffset();
        DebugViewMode mode = ctx.activeMode();
        RenderpearlCameraExtractor.CapturedCameraFrame camFrame = ctx.cameraFrame();
        if (handQuadCount <= 0
                || runtime == null
                || pipelines == null
                || camFrame == null
                || mainTarget == null
                || !VulkanFrameExecutor.shouldRecordMode(mode)) {
            return false;
        }
        ViewportResourceSet vr = runtime.viewportResources();
        if (vr == null) {
            return false;
        }
        if (!vr.hasInternalOverlayImages() && !resolveBridge.hasDirectLdrTarget()) {
            vr = runtime.ensureInternalOverlayTargets();
        }
        long frameIndex = ctx.frameIndex();
        boolean diffCompare = ctx.diffCompare();
        int w = Math.max(1, ctx.viewportWidth());
        int h = Math.max(1, ctx.viewportHeight());
        resolveBridge.ensureTargets(w, h, diffCompare, frameIndex);

        int effectiveShaderModeId = diffCompare ? DebugViewMode.SHADED.shaderModeId() : mode.shaderModeId();
        int frameFlags = FrameUniformsLayout.packFrameFlags(ctx.heavyTileChunkQuads());
        float maxWorkItems = vr.sizing().maxWorkItemsPerBin();
        Matrix4f hudProjection = ctx.hudProjectionOrNull();

        handFrameUniformsBuf.clear();
        RenderpearlCameraExtractor.writeHandFrameUniforms(
                camFrame, hudProjection, config, effectiveShaderModeId, frameFlags,
                ctx.elapsedSeconds(), maxWorkItems, ctx.microMaxPixels(), ctx.microCutoutMaxPixels(),
                handScratchProj, handScratchCombined, handFrameUniformsBuf, 0);
        handFrameUniformsBuf.position(0).limit(FrameUniformsLayout.BYTE_SIZE);

        ShadingUniformsLayout.ShadingUniforms handShadingUniforms =
                RenderpearlCameraExtractor.buildHandShadingUniforms(camFrame);
        handShadingUniformsBuf.clear();
        ShadingUniformsLayout.writeTo(handShadingUniforms, handShadingUniformsBuf, 0);
        handShadingUniformsBuf.position(0).limit(ShadingUniformsLayout.BYTE_SIZE);

        HostGraphicsPort.SamplerImageHandles atlas = RenderpearlHandleUnwrapper.unwrapBlockAtlas();
        HostGraphicsPort.SamplerImageHandles lightmap = RenderpearlHandleUnwrapper.unwrapLightmap();
        long dynamicBufHandle = dynamicQuadRing != null ? dynamicQuadRing.activeDeviceBufferHandle() : 0L;
        long bindlessSetHandle = bindlessDescriptorSet != null
                ? bindlessDescriptorSet.syncForFrame(frameIndex)
                : 0L;
        var outputTarget = resolveBridge.acquireComputeOutputTarget(
                false, vr, runtime.viewportImagesInitialized());

        if (frameLifecycleHook != null) {
            frameLifecycleHook.onBeforeHandSubFrame(frameIndex, cmd, runtime, vr.sizing(), outputTarget);
        }
        DynamicQuadRingBuffer cpuDynRing = registrySync != null ? registrySync.dynamicQuadRing() : null;
        HandTileRoi handRoi = (cpuDynRing != null && cpuDynRing.hasSubRangeBounds())
                ? HandTileRoi.fromAabb(
                        cpuDynRing.subRangeMinX(), cpuDynRing.subRangeMinY(), cpuDynRing.subRangeMinZ(),
                        cpuDynRing.subRangeMaxX(), cpuDynRing.subRangeMaxY(), cpuDynRing.subRangeMaxZ(),
                        handFrameUniformsBuf, 0,
                        w, h,
                        Math.min(config.nearEpsilon(), 0.02f))
                : HandTileRoi.fullScreen(w, h);
        try {
            VulkanFrameExecutor.recordHandSubFrame(HandSubFrameRequest.builder()
                    .cmd(cmd)
                    .pipelines(pipelines)
                    .runtime(runtime)
                    .mode(mode)
                    .uniforms(handFrameUniformsBuf, handShadingUniformsBuf)
                    .externalTextures(new FrameDispatchRequest.ExternalTextures(
                            atlas.imageViewHandle(), atlas.samplerHandle(),
                            lightmap.imageViewHandle(), lightmap.samplerHandle(),
                            bindlessSetHandle))
                    .dynamicStream(dynamicBufHandle, handQuadOffset, handQuadCount)
                    .outputTarget(outputTarget)
                    .strategies(activeStrategies)
                    .handTileRoi(handRoi)
                    .preBarrierTransfers(() -> {
                        if (dynamicQuadRing != null) {
                            dynamicQuadRing.flushPendingCopy(cmd);
                        }
                    })
                    .timestampSink((pass, isStart) -> gpuTelemetry.recordPassTimestamp(cmd, frameIndex, pass, isStart))
                    .build());
        } finally {
            if (frameLifecycleHook != null) {
                frameLifecycleHook.onAfterHandSubFrame(frameIndex, runtime);
            }
        }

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
        return true;
    }

    private ByteBuffer prepareSkyCloudUniforms(
            DebugViewMode mode,
            long frameIndex,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            SkyAndCloudExtractor.CapturedSkyCloudState skyState
    ) {
        if (!mode.isShaded()) {
            return null;
        }
        SkyAndCloudExtractor.SkyTextureBindings skyTex = skyAndCloudExtractor.resolveTextures(
                registrySync.isBindlessBackendAttached(),
                registrySync.bindlessGeneration(),
                registrySync.bindlessTextureRegistry(),
                skyState != null ? skyState.moonPhaseName() : null);
        SkyAndCloudUniformsLayout.SkyAndCloudUniforms skyUniforms =
                SkyAndCloudExtractor.buildUniforms(camFrame, skyState, skyTex);
        SkyAndCloudUniformsLayout.SkyAtmosphere atmos = skyUniforms.atmosphere();
        SkyAndCloudUniformsLayout.CloudConfig clouds = skyUniforms.clouds();
        SkyAndCloudUniformsLayout.CelestialSprites sprites = skyUniforms.sprites();
        if (!loggedFirstSkyClouds && skyState != null
                && (atmos.skyMode() != SkyAndCloudUniformsLayout.SKY_MODE_NONE || frameIndex >= 5L)) {
            loggedFirstSkyClouds = true;
            LOGGER.info(
                    "VoxelC first ENV_SKY_CLOUDS frame: skyMode={}, flags=0x{}, cloudMode={}, cloudH={}, camY={}, cloudRange={}, cloudEnd={}, slots=[cel={}, end={}, cloud={} ({}x{})], cloudRgb=({}, {}, {}).",
                    atmos.skyMode(), Integer.toHexString(atmos.flags()),
                    skyState.cloudMode(), clouds.height(), clouds.camPosY(),
                    clouds.maxDistBlocks(), camFrame.cloudEnd(),
                    sprites.celestialsSlot(), sprites.endSkySlot(), sprites.cloudsTexSlot(),
                    clouds.texW(), clouds.texH(),
                    clouds.r(), clouds.g(), clouds.b());
        }
        skyCloudUniformsBuf.clear();
        SkyAndCloudUniformsLayout.writeTo(skyUniforms, skyCloudUniformsBuf, 0);
        skyCloudUniformsBuf.position(0).limit(SkyAndCloudUniformsLayout.BYTE_SIZE);
        return skyCloudUniformsBuf;
    }

    public int residentSections() {
        return arena != null ? arena.residentCount() : 0;
    }

    private SectionSortOrder.ChunkUploadSink pciRecordingSink(VkCommandBuffer cmd) {
        return (dstBuf, dstOff, data) -> {
            VmaVulkanRuntime.GpuBuffer target = dstOff == 0L
                    ? runtime.advanceSectionOrderSlot()
                    : runtime.activeSectionOrder();
            runtime.writeBufferOrUpdate(cmd, target, dstOff, data);
        };
    }

    int lastDispatchedSectionSlots() {
        return lastDispatchedSectionSlots;
    }

    int allocatedQuadSlots() {
        return arena != null ? arena.allocatedVoxelQuadSlots() : allocatedQuadSlots;
    }

    /**
     * Resolves the Stream 2 dynamic quad count for {@code frameIndex} without double-flushing or
     * wiping pending copy regions when world capture already ran for {@code frameIndex}.
     * When Stream 2 capture was skipped for {@code frameIndex} (e.g. post-world-unload frame 1 or
     * disabled mode), advances the ring backend slot, clears stale quads, and returns {@code 0}.
     */
    static int prepareFrameDynamicQuads(
            long frameIndex,
            VoxelCRegistrySync registrySync,
            DynamicQuadRingBuffer.DynamicQuadRingBackend dynamicQuadRing) {
        if (registrySync.hasUploadedDynamicFrame(frameIndex)) {
            return registrySync.lastDynamicQuadCount();
        }
        if (dynamicQuadRing != null) {
            dynamicQuadRing.beginFrame(frameIndex);
        }
        registrySync.resetDynamicQuadRing();
        return 0;
    }

    /** Evicts all GPU-resident sections in chunk column {@code (chunkX, chunkZ)}. */
    public void evictChunkColumn(int chunkX, int chunkZ) {
        if (arena == null || closed) {
            return;
        }
        if (arena.evictChunkColumn(chunkX, chunkZ) > 0) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
    }

    /** Clears all GPU-resident sections on world unload / dimension switch / resource reload. */
    public void resetWorld() {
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

    boolean isHiZPyramidPrimedForTest() {
        return hiZPyramidPrimed;
    }

    void setHiZPyramidPrimedForTest(boolean primed) {
        this.hiZPyramidPrimed = primed;
    }

    VoxelCGpuTelemetry telemetry() {
        return gpuTelemetry;
    }

    public VoxelCRegistrySync registrySync() {
        return registrySync;
    }

    /** Enables or disables {@code USAGE_COPY_SRC} on this session's resolve overlay targets (dev debug harness only). */
    public void setDebugCopySrcEnabled(boolean enabled) {
        resolveBridge.setDebugCopySrcEnabled(enabled);
    }

    private void syncMaterials() {
        BlockMaterialRegistry registry = assetContext.blockMaterials();
        int currentVersion = registry.version();
        if (runtime != null && currentVersion != uploadedMaterialVersion) {
            registry.uploadTo(runtime);
            uploadedMaterialVersion = currentVersion;
        }
        if (runtime != null) {
            registrySync.syncMacroMasks(runtime);
            ByteBuffer animBuf = registrySync.packDynamicAnimFrames();
            if (animBuf.remaining() > 0) {
                runtime.writePool(ArenaPoolId.DYNAMIC_ANIM_FRAME, 0L, animBuf);
            }
        }
    }

    static void uploadBaselineMaterialTable(ArenaPoolBackend backend, BlockMaterialRegistry materials) {
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(materials, "materials");
        materials.uploadTo(backend);
    }

    /** Returns a point-in-time {@code poolId -> [width, height, mipLevels]} snapshot for active Tier A color pools. */
    public Map<Integer, int[]> snapshotTierAColorPoolDimensions() {
        TierATextureArrayPoolManager mgr = this.tierAPoolManager;
        return mgr != null
                ? mgr.snapshotPoolDimensions(TierATextureArrayPoolManager.PoolKind.COLOR)
                : Map.of();
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            if (frameLifecycleHook != null) {
                frameLifecycleHook.close();
                frameLifecycleHook = null;
            }
            gpuTelemetry.close();
            resolveBridge.close();
            if (pipelines != null) {
                pipelines.close();
                pipelines = null;
            }
            retiredPipelines.close();
            if (tierATextureCoordinator != null) {
                tierATextureCoordinator.detachGpuBackend();
            }
            if (tierABackend != null) {
                tierABackend.close();
                tierABackend = null;
            }
            tierAPoolManager = null;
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
