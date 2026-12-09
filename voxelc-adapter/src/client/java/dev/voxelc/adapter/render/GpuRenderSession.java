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
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.lod.ClipmapLodManager;
import dev.voxelc.core.lod.ClipmapVolume3DManager;
import dev.voxelc.core.lod.LodParameterSolver;
import dev.voxelc.core.material.GpuTextureFormatNegotiator;
import dev.voxelc.core.rendergraph.DeferredCloseQueue;
import dev.voxelc.core.rendergraph.HandTileRoi;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.AsyncTransferUploadDispatcher;
import dev.voxelc.core.vulkan.runtime.BackendStrategyBundle;
import dev.voxelc.core.vulkan.runtime.FrameDispatchRequest;
import dev.voxelc.core.vulkan.runtime.HandSubFrameRequest;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.core.vulkan.runtime.VulkanHostGraphicsPort;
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
 * Owns live Vulkan/VMA GPU runtime, compute pipelines, and shared {@link RenderpearlResolveBridge},
 * coordinating {@link SectionResidencyCoordinator} and {@link GpuBindlessMaterialState} to execute
 * world frames, sky/cloud uniform packing, and isolated first-person hand sub-frames from
 * {@link FrameContext}.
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
    private final Matrix4f prevHiZCamRelViewProj = new Matrix4f();
    private final Matrix4f prevHiZReprojScratch = new Matrix4f();
    private double prevHiZCamX;
    private double prevHiZCamY;
    private double prevHiZCamZ;
    private float prevHiZFwdX;
    private float prevHiZFwdY;
    private float prevHiZFwdZ;
    private boolean hasPrevHiZCamera;

    private final SectionResidencyCoordinator sectionResidency;
    private final GpuBindlessMaterialState bindlessMaterials;
    private final SkyAndCloudExtractor skyAndCloudExtractor;
    private final RenderpearlResolveBridge resolveBridge;
    private final VoxelCGpuTelemetry gpuTelemetry = new VoxelCGpuTelemetry();
    private final DeferredCloseQueue<VulkanComputePipelineSet> retiredPipelines =
            new DeferredCloseQueue<>(3);
    private final ClipmapVolume3DManager clipmapVolume3D =
            new ClipmapVolume3DManager(this::uploadClipmapVolume3DSlice);
    private final ClipmapLodManager clipmapLodManager = new ClipmapLodManager();
    private VkCommandBuffer activeClipmapUploadCmd;

    private VmaVulkanRuntime runtime;
    private VulkanHostGraphicsPort.TransferQueueInfo transferQueueInfo;
    private AsyncTransferUploadDispatcher asyncTransferDispatcher;
    private VulkanComputePipelineSet pipelines;
    private GpuFrameLifecycleHook frameLifecycleHook;
    private CompiledPipelineBundle activeBundle;
    private BackendStrategyBundle activeStrategies = BackendStrategyBundle.BASELINE;
    private BiConsumer<CompiledPipelineBundle, Integer> pipelineSwapObserver;

    private boolean twoPhaseHiZEnabled = ConfigKey.TWO_PHASE_HIZ_ENABLED.defaultBool();
    private boolean twoPhaseHiZInitialized;
    private long lastFrameIndex;
    private boolean closed;
    private boolean hiZPyramidPrimed;
    private boolean loggedFirstDispatch;
    private boolean loggedFirstSkyClouds;
    private boolean loggedFirstHandDispatch;
    private boolean loggedSkippedFrameWarning;
    private boolean loggedMissingMainTargetWarning;

    GpuRenderSession() {
        this(new SectionCompileHooks(), new SkyAndCloudExtractor(),
                ResourcePackAssetContext.createDefault(), new RenderpearlResolveBridge());
    }

    public GpuRenderSession(
            SectionCompileHooks sectionCompileHooks,
            SkyAndCloudExtractor skyAndCloudExtractor,
            ResourcePackAssetContext assetContext,
            RenderpearlResolveBridge resolveBridge) {
        this.sectionResidency = new SectionResidencyCoordinator(sectionCompileHooks);
        this.bindlessMaterials = new GpuBindlessMaterialState(assetContext);
        this.skyAndCloudExtractor = Objects.requireNonNull(skyAndCloudExtractor, "skyAndCloudExtractor");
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
        bindlessMaterials.setTierATextureCoordinator(coordinator);
    }

    /** Returns the active {@link VmaVulkanRuntime}, or {@code null} before GPU init. */
    public VmaVulkanRuntime runtime() {
        return runtime;
    }

    /** Returns the per-session 2D XZ cylindrical {@link ClipmapLodManager} (FR-5). */
    public ClipmapLodManager clipmapLodManager() {
        return clipmapLodManager;
    }

    private void uploadClipmapVolume3DSlice(
            int cascade, int x, int y, int z, int w, int h, int d,
            boolean clearOnly, ByteBuffer rgba8Data
    ) {
        if (runtime != null && activeClipmapUploadCmd != null && !closed) {
            runtime.recordClipmapVolume3DUpload(activeClipmapUploadCmd, cascade, x, y, z, w, h, d, rgba8Data);
        }
    }

    /** Returns the active resident {@code ownerSlot} for section {@code (sx, sy, sz)}, or {@code -1}. */
    public int findResidentSectionSlot(int sx, int sy, int sz) {
        return sectionResidency.findResidentSectionSlot(sx, sy, sz);
    }

    /** Returns the resident section descriptor at {@code ownerSlot}, or {@code null}. */
    public VmaRegionArena.ResidentSection residentSectionAtSlot(int ownerSlot) {
        return sectionResidency.residentSectionAtSlot(ownerSlot);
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
        return bindlessMaterials.bindlessLayoutHandle();
    }

    /** Resets per-frame PCIe transfer accounting at frame start (Stage 1 before section uploads). */
    void beginTransferFrame() {
        gpuTelemetry.beginTransferFrame();
    }

    /** Applies runtime configuration updates pushed by {@code ClientLifecycleBus#onConfigChanged}. */
    public void onConfigChanged(ConfigTable config) {
        if (config == null) {
            return;
        }
        boolean nextTwoPhase = config.getBool(ConfigKey.TWO_PHASE_HIZ_ENABLED);
        if (twoPhaseHiZInitialized
                && VanillaVisibilityBridge.shouldResetHiZPrimeOnToggle(twoPhaseHiZEnabled, nextTwoPhase)) {
            hiZPyramidPrimed = false;
            hasPrevHiZCamera = false;
        }
        twoPhaseHiZEnabled = nextTwoPhase;
        twoPhaseHiZInitialized = true;
        bindlessMaterials.onConfigChanged(config, lastFrameIndex);
    }

    /**
     * Ensures VMA runtime, persistent arena, compute pipelines, and Renderpearl resolve pipelines
     * are initialized and up-to-date for {@code bundle}.
     */
    void ensureReady(
            VkDevice device,
            CompiledPipelineBundle bundle,
            ConfigTable config,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            boolean bindlessTexturesEnabled,
            long frameIndex,
            ShaderArtifactCache artifactCache,
            String pipelineCacheKey) {
        ensureReady(
                device, bundle, config, subgroupSizeControlEnabled, minSubgroupSize, maxSubgroupSize,
                bindlessTexturesEnabled, false, frameIndex, artifactCache, pipelineCacheKey,
                GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED);
    }

    void ensureReady(
            VkDevice device,
            CompiledPipelineBundle bundle,
            ConfigTable config,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            boolean bindlessTexturesEnabled,
            boolean samplerAnisotropyEnabled,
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
        lastFrameIndex = Math.max(lastFrameIndex, frameIndex);
        if (!twoPhaseHiZInitialized) {
            twoPhaseHiZEnabled = config.getBool(ConfigKey.TWO_PHASE_HIZ_ENABLED);
            twoPhaseHiZInitialized = true;
        }

        if (runtime == null) {
            runtime = new VmaVulkanRuntime(device);
            VulkanPhysicalDeviceInfo probedInfo = VulkanPhysicalDeviceProber.probe(
                    device.getPhysicalDevice(), true, true, false,
                    bindlessTexturesEnabled, subgroupSizeControlEnabled);
            VmaBufferFactory.ArenaCapacityConfig solvedCap =
                    AdaptiveParameterSolver.solveArenaCapacityConfig(probedInfo);
            int quadCap = config.sourceLayer(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS) == ConfigKey.LAYER_BUILTIN
                    ? solvedCap.voxelQuadCapacity()
                    : config.getInt(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS);
            int maxSections = config.sourceLayer(ConfigKey.MAX_RESIDENT_SECTIONS) == ConfigKey.LAYER_BUILTIN
                    ? solvedCap.maxSectionSlots()
                    : config.getInt(ConfigKey.MAX_RESIDENT_SECTIONS);
            int generalCap = Math.max(VmaBufferFactory.MIN_STATIC_GENERAL_QUADS,
                    quadCap >= solvedCap.voxelQuadCapacity()
                            ? solvedCap.generalQuadCapacity()
                            : Math.min(Math.max(1, quadCap / 4), solvedCap.generalQuadCapacity()));
            VmaBufferFactory.ArenaCapacityConfig effectiveCap = new VmaBufferFactory.ArenaCapacityConfig(
                    quadCap,
                    generalCap,
                    maxSections,
                    Math.min(maxSections, solvedCap.maxLightGridSlots()),
                    Math.min(maxSections, solvedCap.maxBiomePaletteSlots()));
            sectionResidency.initializeArena(runtime, effectiveCap);
            runtime.allocateFullClipmapVolume3D();
            bindlessMaterials.initialize(
                    device, runtime, bindlessTexturesEnabled, samplerAnisotropyEnabled,
                    config, compressionCapabilities);
            gpuTelemetry.ensureReady(runtime);
            VulkanHostGraphicsPort.TransferQueueInfo qInfo = transferQueueInfoOrNull();
            if (qInfo != null && qInfo.hasDedicatedTransferQueue()) {
                asyncTransferDispatcher = new AsyncTransferUploadDispatcher(
                        runtime, qInfo.transferQueue(), qInfo.transferQueueFamily(),
                        qInfo.graphicsQueue(), qInfo.graphicsQueueFamily());
            }
            if (frameLifecycleHook != null) {
                frameLifecycleHook.onGpuInitialized(runtime);
            }
            LOGGER.info(
                    "VoxelC initialized VmaVulkanRuntime, 9-pool VmaRegionArena (quadCap={}, maxSections={}), Stream 2 ring ({} quads), bindless={}.",
                    quadCap,
                    maxSections,
                    VoxelCRegistrySync.DEFAULT_DYNAMIC_CAPACITY_QUADS,
                    bindlessMaterials.isBindlessReady());
        }

        if (pipelines == null || activeBundle != bundle) {
            swapPipelines(
                    device, bundle, subgroupSizeControlEnabled, minSubgroupSize, maxSubgroupSize,
                    frameIndex, artifactCache, pipelineCacheKey);
        }
        retiredPipelines.drainExpired(frameIndex);
    }

    private void swapPipelines(
            VkDevice device,
            CompiledPipelineBundle bundle,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            long frameIndex,
            ShaderArtifactCache artifactCache,
            String pipelineCacheKey) {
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

    void setStreamingOutcomeListeners(
            SectionUploadController.SectionUploadOutcomeListener uploadListener,
            SectionResidencyCoordinator.ArenaEvictionListener evictionListener) {
        sectionResidency.setStreamingOutcomeListeners(uploadListener, evictionListener);
    }

    boolean isArenaReady() {
        return sectionResidency.isReady() && runtime != null && !closed;
    }

    boolean isArenaAdmissionPaused() {
        return sectionResidency.isArenaAdmissionPaused();
    }

    public int maxResidentSections() {
        return sectionResidency.maxResidentSections();
    }

    void drainDeferredArenaFrees(long frameIndex) {
        if (!closed) {
            sectionResidency.drainDeferredFrees(frameIndex);
        }
    }

    /**
     * Drains up to {@code maxUploads} completed section extractions from {@code coordinator} using
     * current-frame frustum planes from {@code ctx} and uploads them into {@link VmaRegionArena}.
     */
    boolean drainAndUploadSections(
            TerrainCoordinator coordinator,
            int maxUploads,
            FrameContext ctx) {
        if (runtime == null || closed) {
            return false;
        }
        return sectionResidency.drainAndUploadSections(runtime, coordinator, maxUploads, ctx);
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
            ConfigTable config,
            FrameContext ctx) {
        executeWorldFrame(cmd, mc, mainTarget, config, ctx, null);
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
            ConfigTable config,
            FrameContext ctx,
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
        lastFrameIndex = Math.max(lastFrameIndex, frameIndex);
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

        float currFwdX = camFrame.forwardX();
        float currFwdY = camFrame.forwardY();
        float currFwdZ = camFrame.forwardZ();
        float fwdLenSq = currFwdX * currFwdX + currFwdY * currFwdY + currFwdZ * currFwdZ;
        if (fwdLenSq > 1e-8f) {
            float inv = (float) (1.0 / Math.sqrt(fwdLenSq));
            currFwdX *= inv;
            currFwdY *= inv;
            currFwdZ *= inv;
        }
        double dCamX = camX - prevHiZCamX;
        double dCamY = camY - prevHiZCamY;
        double dCamZ = camZ - prevHiZCamZ;
        boolean teleported = hasPrevHiZCamera && (dCamX * dCamX + dCamY * dCamY + dCamZ * dCamZ) > (16.0 * 16.0);
        float fwdDot = (hasPrevHiZCamera && !teleported)
                ? (currFwdX * prevHiZFwdX + currFwdY * prevHiZFwdY + currFwdZ * prevHiZFwdZ)
                : -1.0f;
        int effectiveHiZMode = VanillaVisibilityBridge.resolveEffectiveHiZMode(
                twoPhaseHiZEnabled, hiZPyramidPrimed && hasPrevHiZCamera, fwdDot);
        if (hasPrevHiZCamera && !teleported) {
            prevHiZCamRelViewProj.translate((float) dCamX, (float) dCamY, (float) dCamZ, prevHiZReprojScratch);
        } else {
            prevHiZReprojScratch.set(camFrame.camRelViewProj());
        }

        sectionResidency.drainDeferredFrees(frameIndex);
        sectionResidency.evictRetentionSectionsIfDue(frameIndex, config, frustumPlanes, camX, camY, camZ);
        float absProjM11 = LodParameterSolver.absProjM11FromFocalGain(camFrame.lodFocalGain());
        int minY = (mc != null && mc.level != null) ? mc.level.getMinY() : -64;
        int maxY = (mc != null && mc.level != null) ? (mc.level.getMinY() + mc.level.getHeight()) : 320;
        clipmapLodManager.updateFrame(config, h, absProjM11, camX, camY, camZ, minY, maxY, clipmapVolume3D);
        final int dispatchedSections = sectionResidency.prepareSectionDispatch(
                mc, config, frustumPlanes, camX, camY, camZ, frameIndex, diffCompare,
                ctx.angularVelocityDegPerSec());
        writeFrameAndShadingUniformBuffers(
                camFrame, prevHiZReprojScratch, config, dispatchedSections, effectiveShaderModeId, frameFlags,
                ctx.elapsedSeconds(), maxWorkItems, effectiveHiZMode,
                ctx.microMaxPixels(), ctx.microCutoutMaxPixels(), diffCompare);

        HostGraphicsPort.SamplerImageHandles atlas = RenderpearlHandleUnwrapper.unwrapBlockAtlas();
        HostGraphicsPort.SamplerImageHandles lightmap = RenderpearlHandleUnwrapper.unwrapLightmap();

        gpuTelemetry.pollAndBeginFrame(cmd, frameIndex, mode, residentSections());
        bindlessMaterials.syncMaterials(runtime);
        bindlessMaterials.syncAtlasAndReclaim(frameIndex, atlas.imageViewHandle(), atlas.samplerHandle());
        ByteBuffer activeSkyCloudBuf = prepareSkyCloudUniforms(mode, frameIndex, camFrame, ctx.skyCloudState());
        final int dynamicQuadCount = bindlessMaterials.prepareWorldFrameDynamicQuads(frameIndex);
        ctx.setDynamicQuadCount(dynamicQuadCount);
        long dynamicBufHandle = bindlessMaterials.dynamicBufferHandle();
        long bindlessSetHandle = bindlessMaterials.bindlessSetHandleForFrame(frameIndex);

        if (!vr.hasInternalOverlayImages() && !resolveBridge.hasDirectLdrTarget()) {
            vr = runtime.ensureInternalOverlayTargets();
        }
        runtime.beginFrameSlots(frameIndex);
        if (sectionResidency.willUploadSectionOrder(camX, camY, camZ, dispatchedSections)) {
            runtime.advanceSectionOrderSlot();
        }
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
                            sectionResidency.hasActiveStaticGeneralQuads()))
                    .outputTarget(outputTarget)
                    .vanillaSolidSeed(vanillaSeed)
                    .strategies(activeStrategies)
                    .preBarrierTransfers(() -> {
                        sectionResidency.flushSectionOrderTransfers(
                                cmd, runtime, camX, camY, camZ, dispatchedSections);
                        activeClipmapUploadCmd = cmd;
                        try {
                            clipmapVolume3D.flushDirtySlicesWithinBudget(
                                    ClipmapVolume3DManager.MAX_UPLOAD_BYTES_PER_FRAME);
                        } finally {
                            activeClipmapUploadCmd = null;
                        }
                        if (asyncTransferDispatcher != null) {
                            asyncTransferDispatcher.recordPendingGraphicsAcquires(cmd);
                        }
                        bindlessMaterials.flushPendingTransfers(cmd, frameIndex, dynamicQuadCount);
                    })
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
        prevHiZCamRelViewProj.set(camFrame.camRelViewProj());
        prevHiZCamX = camX;
        prevHiZCamY = camY;
        prevHiZCamZ = camZ;
        prevHiZFwdX = currFwdX;
        prevHiZFwdY = currFwdY;
        prevHiZFwdZ = currFwdZ;
        hasPrevHiZCamera = true;

        if (!loggedFirstDispatch) {
            loggedFirstDispatch = true;
            LOGGER.info(
                    "VoxelC dispatched first live Vulkan compute + resolve frame ({}x{}, mode={}, residentSections={}).",
                    w, h, mode.name(), residentSections());
        }
    }

    private ViewportResourceSet ensureViewportResourcesForFrame(
            int w, int h, ConfigTable config, boolean diffCompare, long frameIndex) {
        ViewportResourceSet prevVr = runtime.viewportResources();
        ViewportResourceSet vr = runtime.allocateViewportResources(
                w, h, config.getInt(ConfigKey.MAX_SETUP_QUADS), MAX_INDICES_PER_BIN, frameIndex,
                activeStrategies.hiZStrategy().usesSamplerFilterMinmax(),
                sectionResidency.maxResidentSections());
        if (vr != prevVr) {
            sectionResidency.markSortDirty();
            hiZPyramidPrimed = false;
            hasPrevHiZCamera = false;
        }
        resolveBridge.ensureTargets(w, h, diffCompare, frameIndex);
        return vr;
    }

    private void writeFrameAndShadingUniformBuffers(
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            Matrix4f prevCamRelViewProj,
            ConfigTable config,
            int dispatchedSections,
            int effectiveShaderModeId,
            int frameFlags,
            float elapsedSeconds,
            int maxWorkItems,
            int effectiveHiZMode,
            int microMaxPixels,
            int microCutoutMaxPixels,
            boolean diffCompare) {
        boolean disableVanillaRenderFog = !diffCompare
                && config.getInt(ConfigKey.CLIPMAP_MAX_LOD) > 0
                && config.getBool(ConfigKey.CLIPMAP_DISABLE_VANILLA_FOG);
        ShadingUniformsLayout.ShadingUniforms shadingUniforms =
                RenderpearlCameraExtractor.buildShadingUniforms(camFrame, disableVanillaRenderFog);
        frameUniformsBuf.clear();
        RenderpearlCameraExtractor.writeWorldFrameUniforms(
                camFrame, prevCamRelViewProj, config, dispatchedSections, effectiveShaderModeId, frameFlags,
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
            ConfigTable config,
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
        lastFrameIndex = Math.max(lastFrameIndex, frameIndex);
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
        long dynamicBufHandle = bindlessMaterials.dynamicBufferHandle();
        long bindlessSetHandle = bindlessMaterials.syncBindlessForFrame(frameIndex);
        var outputTarget = resolveBridge.acquireComputeOutputTarget(
                false, vr, runtime.viewportImagesInitialized());

        if (frameLifecycleHook != null) {
            frameLifecycleHook.onBeforeHandSubFrame(frameIndex, cmd, runtime, vr.sizing(), outputTarget);
        }
        DynamicQuadRingBuffer cpuDynRing = bindlessMaterials.registrySync().dynamicQuadRing();
        HandTileRoi handRoi = (cpuDynRing != null && cpuDynRing.hasSubRangeBounds())
                ? HandTileRoi.fromAabb(
                        cpuDynRing.subRangeMinX(), cpuDynRing.subRangeMinY(), cpuDynRing.subRangeMinZ(),
                        cpuDynRing.subRangeMaxX(), cpuDynRing.subRangeMaxY(), cpuDynRing.subRangeMaxZ(),
                        handFrameUniformsBuf, 0,
                        w, h,
                        Math.min(config.getFloat(ConfigKey.NEAR_EPSILON), 0.02f))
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
                    .preBarrierTransfers(() -> bindlessMaterials.flushDynamicCopyOnly(cmd))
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
            SkyAndCloudExtractor.CapturedSkyCloudState skyState) {
        if (!mode.isShaded()) {
            return null;
        }
        VoxelCRegistrySync registrySync = bindlessMaterials.registrySync();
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
        return sectionResidency.residentSections();
    }

    int lastDispatchedSectionSlots() {
        return sectionResidency.lastDispatchedSectionSlots();
    }

    int allocatedQuadSlots() {
        return sectionResidency.allocatedQuadSlots();
    }

    static int prepareFrameDynamicQuads(
            long frameIndex,
            VoxelCRegistrySync registrySync,
            DynamicQuadRingBuffer.DynamicQuadRingBackend dynamicQuadRing) {
        return GpuBindlessMaterialState.prepareFrameDynamicQuads(frameIndex, registrySync, dynamicQuadRing);
    }

    /** Evicts all GPU-resident sections in chunk column {@code (chunkX, chunkZ)}. */
    public void evictChunkColumn(int chunkX, int chunkZ) {
        if (!closed) {
            sectionResidency.evictChunkColumn(chunkX, chunkZ);
        }
    }

    /** Configures host transfer &amp; graphics queue info for {@link AsyncTransferUploadDispatcher}. */
    void setTransferQueueInfo(VulkanHostGraphicsPort.TransferQueueInfo info) {
        this.transferQueueInfo = info;
    }

    private VulkanHostGraphicsPort.TransferQueueInfo transferQueueInfoOrNull() {
        return transferQueueInfo;
    }

    /** Clears all GPU-resident sections on world unload / dimension switch / resource reload. */
    public void resetWorld() {
        if (asyncTransferDispatcher != null) {
            asyncTransferDispatcher.fenceForWorldReset();
        }
        clipmapVolume3D.reset();
        sectionResidency.resetWorld();
        bindlessMaterials.invalidateUploadedMaterialVersion();
        hiZPyramidPrimed = false;
        hasPrevHiZCamera = false;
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
        return bindlessMaterials.registrySync();
    }

    /** Enables or disables {@code USAGE_COPY_SRC} on this session's resolve overlay targets (dev debug harness only). */
    public void setDebugCopySrcEnabled(boolean enabled) {
        resolveBridge.setDebugCopySrcEnabled(enabled);
    }

    static void uploadBaselineMaterialTable(ArenaPoolBackend backend, BlockMaterialRegistry materials) {
        GpuBindlessMaterialState.uploadBaselineMaterialTable(backend, materials);
    }

    /** Returns a point-in-time {@code poolId -> [width, height, mipLevels]} snapshot for active Tier A color pools. */
    public Map<Integer, int[]> snapshotTierAColorPoolDimensions() {
        return bindlessMaterials.snapshotTierAColorPoolDimensions();
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            if (runtime != null) {
                runtime.waitDeviceIdle();
            }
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
            bindlessMaterials.close();
            sectionResidency.close();
            if (asyncTransferDispatcher != null) {
                asyncTransferDispatcher.close();
                asyncTransferDispatcher = null;
            }
            if (runtime != null) {
                runtime.close();
                runtime = null;
            }
        }
    }
}
