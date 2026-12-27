package dev.voxelc.adapter.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.commands.RenderPass;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlHandleUnwrapper;
import dev.voxelc.adapter.backend.vulkan.RenderpearlResolveBridge;
import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.dynamic.DynamicCollectionController;
import dev.voxelc.adapter.dynamic.DynamicFrameCaptureSession;
import dev.voxelc.adapter.dynamic.Stream2ConsumerPool;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.adapter.storage.Lz4BlockCompressor;
import dev.voxelc.adapter.texture.TierATextureCoordinator;
import dev.voxelc.adapter.world.CowSectionStreamDriver;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.vulkan.runtime.VulkanHostGraphicsPort;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.DoubleUnaryOperator;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Explicit 4-stage client frame pipeline (Layer 3) delegating telemetry accounting to {@link
 * PipelineTelemetryState}, Stage 1 world streaming and retention-gated {@code L0 -> L1} handoff to
 * {@link WorldStreamingStage1Coordinator}, and Vanilla/VoxelC ownership routing to {@link
 * RenderOwnership}.
 */
public final class ClientFramePipeline implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    /** Pause clamp threshold in milliseconds per Spec Section 4.4 &amp; 5.3. */
    public static final double MAX_FRAME_INTERVAL_MS = PipelineTelemetryState.MAX_FRAME_INTERVAL_MS;

    static final double HORIZON_NEAR_SEAM_LIMIT =
            WorldStreamingStage1Coordinator.HORIZON_NEAR_SEAM_LIMIT;

    /** Callback used when a chunk unloads completely outside the active Clipmap horizon. */
    @FunctionalInterface
    public interface HardColumnEvictor {
        void evict(int chunkX, int chunkZ);
    }

    private final VoxelCControlController controller;
    private final HostGraphicsPort backendPort;
    private final TerrainCoordinator terrainCoordinator;
    private final RenderpearlCameraExtractor cameraExtractor;
    private final SkyAndCloudExtractor skyAndCloudExtractor;
    private final SectionCompileHooks sectionCompileHooks;
    private final DynamicFrameCaptureSession dynamicCaptureSession;
    private final ResourcePackAssetContext assetContext;
    private final ShaderPipelineManager shaderManager;
    private final GpuRenderSession gpuSession;
    private final LongSupplier nanoTimeSupplier;
    private final Supplier<HostGraphicsPort.SamplerImageHandles> blockAtlasSupplier;

    private final FrameContext frameContext = new FrameContext();
    private final BackendCapabilityState capabilityState;
    private final VclodRegionDiskCache vclodDiskCache;
    private final PipelineTelemetryState telemetryState;
    private final WorldStreamingStage1Coordinator stage1Coordinator;

    private volatile TierATextureCoordinator tierATextureCoordinator;
    private volatile RenderOwnership renderOwnership = RenderOwnership.VANILLA;
    private volatile boolean initialTakeoverReady;
    private volatile Runnable fallbackReloadHandler;
    private boolean closed;

    /** Convenience constructor for headless unit tests creating default collaborators. */
    public ClientFramePipeline(
            VoxelCControlController controller,
            HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier) {
        this(
                controller,
                backendPort,
                terrainCoordinator,
                new RenderpearlCameraExtractor(),
                new SkyAndCloudExtractor(),
                new SectionCompileHooks(),
                compilerFactory,
                nanoTimeSupplier);
    }

    /** Convenience constructor for unit tests with explicit extractors and compile hooks. */
    public ClientFramePipeline(
            VoxelCControlController controller,
            HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator,
            RenderpearlCameraExtractor cameraExtractor,
            SkyAndCloudExtractor skyAndCloudExtractor,
            SectionCompileHooks sectionCompileHooks,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier) {
        this(
                controller,
                backendPort,
                terrainCoordinator,
                cameraExtractor,
                skyAndCloudExtractor,
                sectionCompileHooks,
                new DynamicFrameCaptureSession(),
                ResourcePackAssetContext.createDefault(),
                compilerFactory,
                nanoTimeSupplier);
    }

    private ClientFramePipeline(
            VoxelCControlController controller,
            HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator,
            RenderpearlCameraExtractor cameraExtractor,
            SkyAndCloudExtractor skyAndCloudExtractor,
            SectionCompileHooks sectionCompileHooks,
            DynamicFrameCaptureSession dynamicCaptureSession,
            ResourcePackAssetContext assetContext,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier) {
        this(
                controller,
                backendPort,
                terrainCoordinator,
                cameraExtractor,
                skyAndCloudExtractor,
                sectionCompileHooks,
                dynamicCaptureSession,
                assetContext,
                new ShaderPipelineManager(compilerFactory, nanoTimeSupplier, null),
                new GpuRenderSession(
                        sectionCompileHooks,
                        skyAndCloudExtractor,
                        assetContext,
                        backendPort instanceof RenderpearlVulkanBackendPort rp
                                ? rp.resolveBridge()
                                : new RenderpearlResolveBridge()),
                nanoTimeSupplier,
                RenderpearlHandleUnwrapper::unwrapBlockAtlas);
    }

    /** Production Pure-DI constructor wired directly from {@code VoxelCClientRuntime}. */
    public ClientFramePipeline(
            VoxelCControlController controller,
            HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator,
            RenderpearlCameraExtractor cameraExtractor,
            SkyAndCloudExtractor skyAndCloudExtractor,
            SectionCompileHooks sectionCompileHooks,
            DynamicFrameCaptureSession dynamicCaptureSession,
            ResourcePackAssetContext assetContext,
            ShaderPipelineManager shaderManager,
            GpuRenderSession gpuSession,
            LongSupplier nanoTimeSupplier,
            Supplier<HostGraphicsPort.SamplerImageHandles> blockAtlasSupplier) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.backendPort = Objects.requireNonNull(backendPort, "backendPort");
        this.capabilityState = new BackendCapabilityState(this.controller, this.backendPort);
        this.terrainCoordinator = Objects.requireNonNull(terrainCoordinator, "terrainCoordinator");
        this.cameraExtractor = Objects.requireNonNull(cameraExtractor, "cameraExtractor");
        this.skyAndCloudExtractor =
                Objects.requireNonNull(skyAndCloudExtractor, "skyAndCloudExtractor");
        this.sectionCompileHooks =
                Objects.requireNonNull(sectionCompileHooks, "sectionCompileHooks");
        this.dynamicCaptureSession =
                Objects.requireNonNull(dynamicCaptureSession, "dynamicCaptureSession");
        this.assetContext = Objects.requireNonNull(assetContext, "assetContext");
        this.shaderManager = Objects.requireNonNull(shaderManager, "shaderManager");
        this.gpuSession = Objects.requireNonNull(gpuSession, "gpuSession");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
        this.blockAtlasSupplier = Objects.requireNonNull(blockAtlasSupplier, "blockAtlasSupplier");
        this.telemetryState = new PipelineTelemetryState(nanoTimeSupplier.getAsLong());
        this.vclodDiskCache =
                new VclodRegionDiskCache(resolveVclodCacheDir(), Lz4BlockCompressor.fast());
        this.vclodDiskCache.setRequireMaterialPaletteAdapter(true);
        this.stage1Coordinator =
                new WorldStreamingStage1Coordinator(
                        this.controller,
                        this.terrainCoordinator,
                        this.sectionCompileHooks,
                        this.dynamicCaptureSession,
                        this.assetContext,
                        this.gpuSession,
                        this.vclodDiskCache,
                        this.nanoTimeSupplier);
        this.gpuSession.setPipelineSwapObserver(this.shaderManager::notifyGpuPipelineSwapped);
    }

    /** Creates an on-disk shader compiler factory and cache for production live startup. */
    public static ShaderPipelineManager createDiskBackedShaderManager(
            Path gameDirectory,
            LongSupplier nanoTimeSupplier,
            ResourcePackAssetContext assetContext) {
        ShaderArtifactCache cache = ShaderPipelineManager.openArtifactCache(gameDirectory);
        return new ShaderPipelineManager(
                ShaderPipelineManager.diskCachingCompilerFactory(cache), nanoTimeSupplier, cache);
    }

    public FrameContext frameContext() {
        return frameContext;
    }

    public CowSectionStreamDriver streamDriver() {
        return stage1Coordinator.streamDriver();
    }

    public VclodRegionDiskCache vclodDiskCache() {
        return vclodDiskCache;
    }

    public GpuRenderSession gpuSession() {
        return gpuSession;
    }

    public DynamicCollectionController dynamicCollectionController() {
        return gpuSession.registrySync().dynamicCollectionController();
    }

    public VoxelCRegistrySync registrySync() {
        return gpuSession.registrySync();
    }

    public ShaderPipelineManager shaderPipelineManager() {
        return shaderManager;
    }

    public ShaderPipelineManager.PipelineState pipelineState() {
        return shaderManager.pipelineState();
    }

    public String lastError() {
        return shaderManager.lastError();
    }

    public double lastFrameIntervalMs() {
        return telemetryState.lastFrameIntervalMs();
    }

    public long frameIndex() {
        return telemetryState.frameIndex();
    }

    public int residentSections() {
        return telemetryState.residentSections();
    }

    public int shaderRecompileCount() {
        return shaderManager.shaderRecompileCount();
    }

    public int reloadAttemptCount() {
        return shaderManager.reloadAttemptCount();
    }

    public RenderOwnership renderOwnership() {
        return renderOwnership;
    }

    WorldStreamingStage1Coordinator stage1Coordinator() {
        return stage1Coordinator;
    }

    /** Switches the active {@code .vclod} cache subdirectory to isolate worlds and dimensions. */
    public void switchVclodWorldScope(String worldScopeId) {
        if (!closed) {
            vclodDiskCache.switchWorldScope(worldScopeId);
        }
    }

    public void prefetchHorizonSkeletonAt(int chunkX, int chunkZ) {
        if (!closed) {
            stage1Coordinator.prefetchHorizonSkeletonAt(chunkX, chunkZ);
        }
    }

    /**
     * Applies runtime configuration updates pushed by {@code ClientLifecycleBus#onConfigChanged}.
     */
    public void onConfigChanged(ConfigTable updated) {
        if (!closed) {
            stage1Coordinator.onConfigChanged(updated);
        }
    }

    /**
     * Returns whether near-ring ({@code <= R_1}) horizon tiles or cold disk loads are still
     * settling.
     */
    public boolean isHorizonNearPending() {
        return stage1Coordinator.isHorizonNearPending();
    }

    public boolean isRetainedLod0Column(int cx, int cz) {
        return stage1Coordinator.isRetainedLod0Column(cx, cz);
    }

    public boolean isRetainedLod0ActivelyMoving() {
        return stage1Coordinator.isRetainedLod0ActivelyMoving();
    }

    static boolean isHorizonNearPending(
            boolean diffCompare,
            boolean admissionPaused,
            boolean horizonAdmissionPaused,
            double horizonPoolUtil,
            int dirtyCount,
            int pressureEvictedCount,
            boolean nearRingPending) {
        return WorldStreamingStage1Coordinator.isHorizonNearPending(
                diffCompare,
                admissionPaused,
                horizonAdmissionPaused,
                horizonPoolUtil,
                dirtyCount,
                pressureEvictedCount,
                nearRingPending);
    }

    public boolean hasPendingSections() {
        return terrainCoordinator.queuedCount() > 0
                || terrainCoordinator.pendingUploadCount() > 0
                || terrainCoordinator.currentEpochInFlightCount() > 0
                || vclodDiskCache.hasPendingAsyncLoads();
    }

    /**
     * Returns whether VoxelC's shader pipeline and GPU section arena are ready to suppress Vanilla
     * terrain.
     */
    public boolean isTerrainReadyForTakeover() {
        return shaderManager.pipelineState() == ShaderPipelineManager.PipelineState.READY
                && telemetryState.residentSections() > 0
                && initialTakeoverReady;
    }

    public void setFallbackReloadHandler(Runnable handler) {
        this.fallbackReloadHandler = Objects.requireNonNull(handler, "handler");
    }

    public void setElapsedSecondsFilter(DoubleUnaryOperator filter) {
        telemetryState.setElapsedSecondsFilter(filter);
    }

    public void setTierATextureCoordinator(TierATextureCoordinator coordinator) {
        this.tierATextureCoordinator = coordinator;
    }

    /**
     * Extends the far plane when Clipmap LOD is active and copies {@code projection} into {@link
     * FrameContext}.
     */
    public void captureLevelProjectionMatrix(Matrix4f projection) {
        if (projection != null
                && controller.viewMode().isEnabled()
                && !FrameContext.isDiffCompareActive(controller.viewMode(), controller.config())) {
            RenderpearlCameraExtractor.extendReversedZFarToInfiniteInPlace(projection);
        }
        frameContext.captureLevelProjection(projection);
    }

    public void captureHudProjection(Projection projection) {
        frameContext.captureHudProjection(projection);
    }

    public void captureHudProjectionMatrix(Matrix4f projection) {
        frameContext.captureHudProjectionMatrix(projection);
    }

    /** World render entry guard at {@code GameRenderer.renderLevel} HEAD. */
    public void onBeginWorldRender() {
        if (closed) {
            return;
        }
        DynamicFrameCaptureSession.State state = dynamicCaptureSession.state();
        if (state != DynamicFrameCaptureSession.State.IDLE) {
            LOGGER.warn(
                    "VoxelC detected unclosed DynamicFrameCaptureSession state {} at renderLevel entry; aborting stale frame.",
                    state);
            dynamicCaptureSession.endFrameOrAbort();
            frameContext.endFrame();
        }
    }

    // -------------------------------------------------------------------------
    // Stage 0 (Frame Boundary Guard) & Stage 1 (Ingest & Prepare)
    // -------------------------------------------------------------------------

    /**
     * Executes Stage 0 (frame-boundary atlas-handle diff guard) followed by Stage 1 (Ingest &amp;
     * Prepare): populates {@link FrameContext}, extracts current-frame frustum planes, pumps world
     * streaming &amp; retention-gated {@code L0 -> L1} handoff, and opens Stream 2 world-3D
     * capture.
     */
    public void onBeforeLevelRender(
            LevelRenderState levelRenderState,
            CameraRenderState cameraRenderState,
            Vector4f fogColor,
            boolean renderSky,
            int viewportWidth,
            int viewportHeight,
            boolean windowIconified,
            boolean suppressVanilla) {
        if (closed) {
            return;
        }
        telemetryState.beginStage1Timing(nanoTimeSupplier.getAsLong());
        boolean stage1FrameInitialized = false;
        try {
            boolean vulkanActive = isVulkanBackendActiveSafe();
            if (vulkanActive) {
                checkBlockAtlasAtFrameBoundary();
            }

            long currentFrame = telemetryState.advanceFrameIndex();
            DebugViewMode activeMode = controller.viewMode();
            boolean diffCompare = FrameContext.isDiffCompareActive(activeMode, controller.config());
            float elapsedSeconds =
                    telemetryState.computeElapsedSeconds(nanoTimeSupplier.getAsLong());

            TierATextureCoordinator tierACoord = this.tierATextureCoordinator;
            if (vulkanActive && tierACoord != null) {
                int promoted =
                        tierACoord.drainAndPromoteAtStage0(
                                currentFrame,
                                64,
                                assetContext.blockMaterials(),
                                gpuSession.registrySync().macroMaskRegistry(),
                                gpuSession.registrySync().dynamicAnimRegistry());
                if (promoted > 0) {
                    vclodDiskCache.invalidateMaterialUvEpoch();
                }
                tierACoord.advanceAnimations(
                        elapsedSeconds, gpuSession.registrySync().dynamicAnimRegistry());
            }

            var freezeState = controller.streamingFreezeState();
            boolean streamingFrozen = freezeState.isFrozen();
            frameContext.beginFrame(
                    currentFrame,
                    viewportWidth,
                    viewportHeight,
                    windowIconified,
                    activeMode,
                    diffCompare,
                    controller.effectiveRenderDebugFilter(activeMode),
                    elapsedSeconds);
            stage1FrameInitialized = true;
            frameContext.setStreamingFreeze(
                    streamingFrozen,
                    freezeState.originX(),
                    freezeState.originY(),
                    freezeState.originZ());
            frameContext.markStage1Prepared();

            RenderpearlCameraExtractor.CapturedCameraFrame camFrame =
                    cameraExtractor.extractFrameState(
                            cameraRenderState,
                            fogColor,
                            frameContext.levelProjectionOrNull(),
                            viewportWidth,
                            viewportHeight);
            frameContext.setCameraFrame(camFrame);

            SkyAndCloudExtractor.CapturedSkyCloudState skyState =
                    skyAndCloudExtractor.extractFrameState(
                            levelRenderState, cameraRenderState, renderSky);
            frameContext.setSkyCloudState(skyState);

            gpuSession.beginTransferFrame();

            if (activeMode.isEnabled() && vulkanActive) {
                stage1Coordinator.executeActiveStage1(
                        currentFrame,
                        camFrame,
                        frameContext,
                        telemetryState,
                        viewportWidth,
                        viewportHeight,
                        diffCompare,
                        streamingFrozen,
                        freezeState,
                        currentUploadBudget());
            }

            boolean modeEnabled = activeMode.isEnabled();
            boolean takeoverReady = isTerrainReadyForTakeover();
            if (!modeEnabled || !takeoverReady || windowIconified) {
                dynamicCaptureSession.endFrameOrAbort();
                return;
            }
            dynamicCaptureSession.beginWorld3D(
                    gpuSession.registrySync(),
                    currentFrame,
                    suppressVanilla,
                    takeoverReady,
                    modeEnabled,
                    windowIconified);
            stage1Coordinator.emitHorizonBeaconBeams(camFrame);
        } finally {
            if (stage1FrameInitialized) {
                telemetryState.endStage1Timing(frameContext, nanoTimeSupplier.getAsLong());
            }
        }
    }

    /** Stage 0 helper checking whether the host block atlas {@code VkImageView} handle changed. */
    boolean checkBlockAtlasAtFrameBoundary() {
        HostGraphicsPort.SamplerImageHandles atlas = blockAtlasSupplier.get();
        if (atlas != null
                && atlas.isValid()
                && gpuSession
                        .registrySync()
                        .syncBlockAtlasPin(
                                telemetryState.frameIndex(),
                                atlas.imageViewHandle(),
                                atlas.samplerHandle())) {
            Runnable handler = fallbackReloadHandler;
            if (handler != null) {
                handler.run();
            } else {
                onResourceReloadFallback(atlas.imageViewHandle(), atlas.samplerHandle());
            }
            return true;
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Stage 2 (Execute)
    // -------------------------------------------------------------------------

    public void onLevelRenderFrame(int viewportWidth, int viewportHeight) {
        onLevelRenderFrame(viewportWidth, viewportHeight, null);
    }

    public void onLevelRenderFrame(
            int viewportWidth,
            int viewportHeight,
            FeatureRenderDispatcher.PreparedFrame preparedFrame) {
        dynamicCaptureSession.finishWorld3DIfActive();
        if (closed) {
            return;
        }
        long frameStartNanos = nanoTimeSupplier.getAsLong();
        boolean standaloneTestCall = !frameContext.isStage1Prepared();
        double frameIntervalMs =
                telemetryState.beginStage2Timing(frameStartNanos, standaloneTestCall);

        DebugViewMode activeMode = controller.viewMode();
        boolean diffCompare = FrameContext.isDiffCompareActive(activeMode, controller.config());
        float elapsedSeconds = telemetryState.computeElapsedSeconds(frameStartNanos);

        if (standaloneTestCall) {
            long currentFrame = telemetryState.advanceFrameIndex();
            frameContext.beginFrame(
                    currentFrame,
                    viewportWidth,
                    viewportHeight,
                    viewportWidth <= 0 || viewportHeight <= 0,
                    activeMode,
                    diffCompare,
                    controller.effectiveRenderDebugFilter(activeMode),
                    elapsedSeconds);
            gpuSession.beginTransferFrame();
        } else {
            frameContext.updateExecutionMetadata(
                    viewportWidth,
                    viewportHeight,
                    activeMode,
                    diffCompare,
                    controller.effectiveRenderDebugFilter(activeMode),
                    elapsedSeconds);
        }

        long currentFrame = telemetryState.frameIndex();
        shaderManager.pollCompletedShaderSwap(currentFrame, controller::onFrameThrowable);
        if (!shaderManager.isReloadInFlight() && shaderManager.consumePendingShaderReload()) {
            LOGGER.info(
                    "VoxelC executing queued asynchronous shader reload on frame {}.",
                    currentFrame);
            triggerAsyncShaderCompile();
        }

        activeMode = controller.viewMode();
        diffCompare = FrameContext.isDiffCompareActive(activeMode, controller.config());
        frameContext.updateExecutionMetadata(
                viewportWidth,
                viewportHeight,
                activeMode,
                diffCompare,
                controller.effectiveRenderDebugFilter(activeMode),
                elapsedSeconds);
        var freezeState = controller.streamingFreezeState();
        frameContext.setStreamingFreeze(
                freezeState.isFrozen(),
                freezeState.originX(),
                freezeState.originY(),
                freezeState.originZ());

        double cpuMs =
                activeMode.isEnabled()
                        ? executeActiveFrameStep(
                                activeMode,
                                viewportWidth,
                                viewportHeight,
                                preparedFrame,
                                frameStartNanos)
                        : recordInactiveFrameStep(currentFrame);

        telemetryState.recordCpuTotalMs(cpuMs);
        frameContext.markStage2Executed(frameIntervalMs, cpuMs);
        updateRenderOwnershipAndVanillaShortCircuit(activeMode, diffCompare);

        if (standaloneTestCall) {
            onEndWorldRender();
        }
    }

    private double executeActiveFrameStep(
            DebugViewMode activeMode,
            int viewportWidth,
            int viewportHeight,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            long frameStartNanos) {
        try {
            if (!capabilityState.isProbed()) {
                probeBackendCapabilities();
            }
            CapabilityEvaluator.BackendStatus status = controller.backendStatus();
            if (status != CapabilityEvaluator.BackendStatus.ACTIVE) {
                logInactiveStatusIfNeeded(activeMode, status, controller.failureReason());
                return Double.NaN;
            }
            if (viewportWidth <= 0 || viewportHeight <= 0) {
                telemetryState.clearInactiveWarning();
                return Double.NaN;
            }
            telemetryState.clearInactiveWarning();
            telemetryState.updateViewport(viewportWidth, viewportHeight);
            capabilityState.ensureSolvedMicroThresholdsCached(viewportWidth, viewportHeight);
            int heavyTileChunkQuads =
                    AdaptiveParameterSolver.solveActiveHeavyTileChunkQuads(
                            capabilityState.hardwareSnapshot(), viewportWidth, viewportHeight);
            frameContext.setAdaptiveParams(
                    heavyTileChunkQuads,
                    capabilityState.cachedMicroMaxPixels(),
                    capabilityState.cachedMicroCutoutMaxPixels());
            if (shaderManager.pipelineState()
                    == ShaderPipelineManager.PipelineState.UNINITIALIZED) {
                triggerAsyncShaderCompile();
            }
            executeWorldGpuStep(activeMode, viewportWidth, viewportHeight, preparedFrame);
            return telemetryState.endStage2Timing(
                    frameContext, frameStartNanos, nanoTimeSupplier.getAsLong());
        } catch (Throwable t) {
            recordFailure(t);
            return Double.NaN;
        }
    }

    private double recordInactiveFrameStep(long currentFrame) {
        telemetryState.clearInactiveWarning();
        telemetryState.clearDispatchUnavailableWarning();
        gpuSession.telemetry().recordInactiveFrame(currentFrame);
        return Double.NaN;
    }

    private void updateRenderOwnershipAndVanillaShortCircuit(
            DebugViewMode activeMode, boolean diffCompare) {
        boolean hadShortCircuitedBefore = sectionCompileHooks.hasShortCircuitedSections();
        boolean prevShortCircuited = renderOwnership.shortCircuitsVanillaCompile();
        boolean backendActive =
                controller.backendStatus() == CapabilityEvaluator.BackendStatus.ACTIVE;
        boolean suppressionEffective = controller.isVanillaSuppressionEffective();
        boolean takeoverReady = isTerrainReadyForTakeover();
        boolean nowShortCircuited =
                VanillaVisibilityBridge.updateVanillaCompileShortCircuit(
                        sectionCompileHooks,
                        activeMode,
                        backendActive,
                        suppressionEffective,
                        diffCompare,
                        takeoverReady,
                        prevShortCircuited,
                        controller::rebuildSections);
        renderOwnership =
                RenderOwnership.resolve(
                        activeMode,
                        backendActive,
                        suppressionEffective,
                        diffCompare,
                        takeoverReady,
                        frameContext.windowIconified(),
                        closed);
        if (!nowShortCircuited && (prevShortCircuited || hadShortCircuitedBefore)) {
            telemetryState.recordVanillaRedrawFrame(telemetryState.frameIndex());
        }
    }

    private void executeWorldGpuStep(
            DebugViewMode mode,
            int viewportWidth,
            int viewportHeight,
            FeatureRenderDispatcher.PreparedFrame preparedFrame) {
        terrainCoordinator.beginFrame();
        if (shaderManager.pipelineState() != ShaderPipelineManager.PipelineState.READY) {
            return;
        }
        VkDevice vkDevice = resolveDispatchDevice(mode, viewportWidth, viewportHeight);
        VkCommandBuffer vkCmd = vkDevice != null ? unwrapVkCommandBuffer(backendPort) : null;
        if (vkDevice == null || vkCmd == null) {
            logDispatchUnavailableOnce(
                    mode, viewportWidth, viewportHeight, vkDevice != null, false);
            return;
        }
        telemetryState.clearDispatchUnavailableWarning();

        CompiledPipelineBundle bundle = resolveCompiledBundle(mode);
        if (bundle == null) {
            return;
        }

        ensureGpuSessionReadyForFrame(vkDevice, bundle);
        ensureFrame0SectionsDrained(viewportWidth, viewportHeight);

        Minecraft mc = safeMinecraft();
        RenderTarget mainTarget =
                (mc != null && mc.gameRenderer != null) ? mc.gameRenderer.mainRenderTarget() : null;
        Consumer<RenderPass> vanillaSolidPrepassDrawer =
                shouldRunVanillaSolidPrepass(mode, frameContext.diffCompare(), preparedFrame)
                        ? preparedFrame::executeSolid
                        : null;
        gpuSession.executeWorldFrame(
                vkCmd,
                mc,
                mainTarget,
                controller.config(),
                frameContext,
                vanillaSolidPrepassDrawer);
        telemetryState.updateResidencyCounts(
                gpuSession.residentSections(), gpuSession.allocatedQuadSlots());

        if (!initialTakeoverReady) {
            initialTakeoverReady = true;
            LOGGER.info(
                    "VoxelC immediate native takeover enabled on frame {} (resident={}).",
                    telemetryState.frameIndex(),
                    telemetryState.residentSections());
        }
    }

    private VkDevice resolveDispatchDevice(
            DebugViewMode mode, int viewportWidth, int viewportHeight) {
        long devHandle = backendPort.deviceHandle();
        long cmdHandle = backendPort.currentCommandBufferHandle();
        if (devHandle == 0L || cmdHandle == 0L) {
            logDispatchUnavailableOnce(mode, viewportWidth, viewportHeight, false, false);
            return null;
        }
        return unwrapVkDevice(backendPort);
    }

    private void logDispatchUnavailableOnce(
            DebugViewMode mode,
            int viewportWidth,
            int viewportHeight,
            boolean devOk,
            boolean cmdOk) {
        if (telemetryState.markDispatchUnavailableWarningLogged()) {
            LOGGER.warn(
                    "VoxelC skipping active frame (mode={}, {}x{}): VkDevice=0x{} (unwrapped={}), VkCmd=0x{} (unwrapped={}).",
                    mode.name(),
                    viewportWidth,
                    viewportHeight,
                    Long.toHexString(backendPort.deviceHandle()),
                    devOk,
                    Long.toHexString(backendPort.currentCommandBufferHandle()),
                    cmdOk);
        }
    }

    private CompiledPipelineBundle resolveCompiledBundle(DebugViewMode mode) {
        CompiledPipelineBundle bundle = shaderManager.activeBundle();
        if (!bundle.isCompiled()) {
            if (telemetryState.markUncompiledBundleWarningLogged()) {
                LOGGER.warn(
                        "VoxelC skipping active frame (mode={}): bundle not compiled (passes={}).",
                        mode.name(),
                        bundle.computeSpirv().size());
            }
            return null;
        }
        telemetryState.clearUncompiledBundleWarning();
        return bundle;
    }

    private void ensureGpuSessionReadyForFrame(VkDevice vkDevice, CompiledPipelineBundle bundle) {
        if (gpuSession.isReadyForBundle(bundle)) {
            return;
        }
        CapabilityEvaluator.CapabilityDecision decision = capabilityState.lastDecision();
        boolean subgroupControl = decision != null && decision.subgroupSizeControl();
        boolean bindlessTextures = decision != null && decision.bindlessTextures();
        boolean samplerAnisotropy = backendPort.enabledFeatures().contains("samplerAnisotropy");
        boolean r32SfloatStorage = decision == null || decision.r32SfloatStorageImage();
        gpuSession.ensureReady(
                vkDevice,
                bundle,
                controller.config(),
                subgroupControl,
                capabilityState.minSubgroupSize(),
                capabilityState.maxSubgroupSize(),
                bindlessTextures,
                samplerAnisotropy,
                telemetryState.frameIndex(),
                shaderManager.artifactCache(),
                shaderManager.resolvePipelineCacheKey(vkDevice),
                capabilityState.compressionCapabilities());
        gpuSession.setDirectDepthStorageSupported(r32SfloatStorage);
    }

    private void ensureFrame0SectionsDrained(int viewportWidth, int viewportHeight) {
        if (!frameContext.sectionsDrainedThisFrame()) {
            Minecraft mc = safeMinecraft();
            var camFrame = frameContext.cameraFrame();
            if (mc != null
                    && mc.level != null
                    && camFrame != null
                    && controller.viewMode().isEnabled()) {
                var freezeState = controller.streamingFreezeState();
                stage1Coordinator.executeActiveStage1(
                        telemetryState.frameIndex(),
                        camFrame,
                        frameContext,
                        telemetryState,
                        viewportWidth,
                        viewportHeight,
                        frameContext.diffCompare(),
                        freezeState.isFrozen(),
                        freezeState,
                        currentUploadBudget());
                return;
            }
            stage1Coordinator.updateCoordinatorCameraState(camFrame);
            boolean uploaded =
                    gpuSession.drainAndUploadSections(
                            terrainCoordinator, currentUploadBudget(), frameContext);
            frameContext.markSectionsUploaded(uploaded);
            frameContext.markSectionsDrained();
        }
    }

    public boolean consumeVanillaSolidPrepassed() {
        return frameContext.consumeVanillaSolidPrepassed();
    }

    boolean shouldRunVanillaSolidPrepass(
            DebugViewMode mode,
            boolean diffCompare,
            FeatureRenderDispatcher.PreparedFrame preparedFrame) {
        if (diffCompare
                || !mode.isShaded()
                || preparedFrame == null
                || !isTerrainReadyForTakeover()
                || !controller.isVanillaSuppressionEffective()) {
            return false;
        }
        return dynamicCaptureSession.wasWorld3DCapturedThisFrame()
                ? dynamicCaptureSession.hasVanillaSolidFallback()
                : !preparedFrame.isEmpty();
    }

    void setTakeoverReadyForTest(int residentSectionsCount, boolean takeoverReady) {
        telemetryState.setResidentSections(residentSectionsCount);
        this.initialTakeoverReady = takeoverReady;
    }

    void markCapabilityProbedForTest() {
        capabilityState.markProbedForTest();
    }

    // -------------------------------------------------------------------------
    // Stage 3 (Hand Sub-Frame)
    // -------------------------------------------------------------------------

    /** Opens Stream 2 capture for First-Person Hand rendering inside {@code renderItemInHand}. */
    public void beginFirstPersonHand(boolean suppressVanillaHand, boolean diffCompare) {
        if (closed
                || (!suppressVanillaHand && !diffCompare)
                || shaderManager.pipelineState() != ShaderPipelineManager.PipelineState.READY
                || !controller.viewMode().isEnabled()) {
            return;
        }
        dynamicCaptureSession.beginFirstPersonHand(
                gpuSession.registrySync(),
                telemetryState.frameIndex(),
                suppressVanillaHand,
                controller.viewMode().isEnabled());
    }

    /** Closes First-Person Hand Stream 2 capture and dispatches the isolated hand GPU sub-frame. */
    public void endFirstPersonHand() {
        Stream2ConsumerPool.HandCaptureRange range = dynamicCaptureSession.finishHandIfActive();
        if (closed
                || range.quadCount() <= 0
                || shaderManager.pipelineState() != ShaderPipelineManager.PipelineState.READY
                || frameContext.windowIconified()
                || telemetryState.lastViewportWidth() <= 0
                || telemetryState.lastViewportHeight() <= 0) {
            return;
        }
        DebugViewMode mode = controller.viewMode();
        if (!mode.isEnabled()) {
            return;
        }
        VkCommandBuffer vkCmd = unwrapVkCommandBuffer(backendPort);
        Minecraft mc = safeMinecraft();
        RenderTarget mainTarget =
                (mc != null && mc.gameRenderer != null) ? mc.gameRenderer.mainRenderTarget() : null;
        if (vkCmd == null || mainTarget == null || frameContext.cameraFrame() == null) {
            return;
        }
        int width = mainTarget.width;
        int height = mainTarget.height;
        if (width <= 0 || height <= 0) {
            return;
        }
        frameContext.updateExecutionMetadata(
                width,
                height,
                mode,
                FrameContext.isDiffCompareActive(mode, controller.config()),
                controller.effectiveRenderDebugFilter(mode),
                telemetryState.computeElapsedSeconds(nanoTimeSupplier.getAsLong()));
        frameContext.setAdaptiveParams(
                AdaptiveParameterSolver.solveActiveHeavyTileChunkQuads(
                        capabilityState.hardwareSnapshot(), width, height),
                capabilityState.cachedMicroMaxPixels(),
                capabilityState.cachedMicroCutoutMaxPixels());
        frameContext.setHandQuadRange(range.quadOffset(), range.quadCount());
        if (!gpuSession.executeHandSubFrame(vkCmd, mainTarget, controller.config(), frameContext)) {
            frameContext.setHandQuadRange(0, 0);
        }
    }

    // -------------------------------------------------------------------------
    // Stage 4 (Telemetry & Cleanup)
    // -------------------------------------------------------------------------

    /** Stage 4 exit hook at {@code GameRenderer.renderLevel} RETURN. */
    public void onEndWorldRender() {
        if (!closed && frameContext.isStage2Executed()) {
            telemetryState.publishStage4Telemetry(frameContext, capabilityState, gpuSession);
        }
        dynamicCaptureSession.endFrameOrAbort();
        frameContext.endFrame();
        if (!closed && (telemetryState.frameIndex() & 15L) == 0L && isVulkanBackendActiveSafe()) {
            vclodDiskCache.scheduleDueFlushesAsync(nanoTimeSupplier.getAsLong());
        }
    }

    private boolean isVulkanBackendActiveSafe() {
        try {
            return backendPort.isVulkanBackendActive();
        } catch (Throwable _) {
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Capability Probing, Async Shaders & Cold Lifecycle Delegates
    // -------------------------------------------------------------------------

    public CapabilityEvaluator.CapabilityDecision probeBackendCapabilities() {
        return capabilityState.probeBackendCapabilities();
    }

    public void prewarmShadersWhenBackendReady() {
        if (closed
                || shaderManager.pipelineState()
                        != ShaderPipelineManager.PipelineState.UNINITIALIZED
                || !backendPort.isVulkanBackendActive()) {
            return;
        }
        if (!capabilityState.isProbed()) {
            CapabilityEvaluator.CapabilityDecision decision = probeBackendCapabilities();
            if (!decision.isActive()) {
                return;
            }
        }
        if (controller.backendStatus() == CapabilityEvaluator.BackendStatus.ACTIVE) {
            triggerAsyncShaderCompile();
        }
    }

    public CompletableFuture<Void> triggerAsyncShaderCompile() {
        if (closed) {
            return CompletableFuture.completedFuture(null);
        }
        return shaderManager.triggerAsyncShaderCompile(this::buildCompileRequestContext);
    }

    public boolean queueShaderReload() {
        return !closed && shaderManager.queueShaderReload();
    }

    public int pendingShortCircuitedVanillaSections() {
        return sectionCompileHooks.shortCircuitedSectionCount();
    }

    public long lastVanillaRedrawFrameIndex() {
        return telemetryState.lastVanillaRedrawFrameIndex();
    }

    public void onChunkLoaded(ClientLevel level, int chunkX, int chunkZ) {
        stage1Coordinator.onChunkLoaded(level, chunkX, chunkZ);
    }

    public void onChunkColumnEvicted(int chunkX, int chunkZ) {
        stage1Coordinator.onChunkColumnEvicted(chunkX, chunkZ, telemetryState);
    }

    public void onLiveChunkPreTeleportArchive(ClientLevel level, LevelChunk chunk) {
        stage1Coordinator.onLiveChunkPreTeleportArchive(level, chunk);
    }

    public void onLiveChunkUnloading(
            ClientLevel level, LevelChunk chunk, HardColumnEvictor hardEvictor) {
        stage1Coordinator.onLiveChunkUnloading(level, chunk, hardEvictor, telemetryState);
    }

    public void resetGpuAndVisibility(boolean worldUnloaded) {
        if (worldUnloaded) {
            vclodDiskCache.flushAllAsync();
        }
        stage1Coordinator.onWorldReset(worldUnloaded);
        gpuSession.resetWorld();
        sectionCompileHooks.clearShortCircuitedSections();
        telemetryState.resetWorldResidency();
        if (worldUnloaded) {
            controller.streamingFreezeState().reset();
            frameContext.resetWorld();
            initialTakeoverReady = false;
            renderOwnership = RenderOwnership.VANILLA;
            sectionCompileHooks.setVanillaCompileShortCircuited(false);
        } else {
            controller.rebuildSections();
        }
    }

    private void onResourceReloadFallback(long atlasViewHandle, long atlasSamplerHandle) {
        long nextEpoch = terrainCoordinator.onWorldSwitch();
        dynamicCaptureSession.endFrameOrAbort();
        dynamicCaptureSession.invalidateCache();
        gpuSession.registrySync().resetDynamicQuadRing();
        TierATextureCoordinator tierACoord = this.tierATextureCoordinator;
        if (tierACoord != null) {
            tierACoord.resetGpuStateForRegistryClear(telemetryState.frameIndex());
        }
        gpuSession
                .registrySync()
                .clearOnResourceReload(
                        telemetryState.frameIndex(), atlasViewHandle, atlasSamplerHandle);
        assetContext.reload(null, gpuSession.registrySync().macroMaskRegistry());
        skyAndCloudExtractor.invalidateTextureSlots();
        resetGpuAndVisibility(false);
        LOGGER.info(
                "VoxelC block atlas reloaded (fallback); cleared GPU arena, advanced terrain worldEpoch to {}, and requested section rebuild.",
                nextEpoch);
    }

    public CompactF3HudFormatter.CompactHudSnapshot buildCompactHudSnapshot() {
        return telemetryState.buildCompactHudSnapshot(controller, shaderManager, gpuSession);
    }

    FrameTelemetryRecord buildTelemetryRecord(
            DebugViewMode mode,
            double frameIntervalMs,
            double cpuMs,
            int viewportWidth,
            int viewportHeight,
            int residentSectionsValue,
            long stagingUploadBytes,
            int pcieCopyCount,
            int pcieReadbackCopyCount,
            long pcieReadbackBytes) {
        return telemetryState.buildTelemetryRecord(
                capabilityState,
                gpuSession,
                frameContext,
                mode,
                frameIntervalMs,
                cpuMs,
                viewportWidth,
                viewportHeight,
                residentSectionsValue,
                stagingUploadBytes,
                pcieCopyCount,
                pcieReadbackCopyCount,
                pcieReadbackBytes);
    }

    static float baselineRingAbsProjM11(int configuredFovDeg) {
        return SpyglassZoomTracker.baselineRingAbsProjM11(configuredFovDeg);
    }

    int stabilizeClipmapViewportHeight(int rawViewportHeight, long nowNanos) {
        return stage1Coordinator.stabilizeClipmapViewportHeight(rawViewportHeight, nowNanos);
    }

    static boolean isNearLiveColumnKey(long nodeKey, int camSecX, int camSecZ, int radiusChunks) {
        return WorldStreamingStage1Coordinator.isNearLiveColumnKey(
                nodeKey, camSecX, camSecZ, radiusChunks);
    }

    static boolean allowGeneralPressureReadmission(double maxArenaUtil) {
        return WorldStreamingStage1Coordinator.allowGeneralPressureReadmission(maxArenaUtil);
    }

    static boolean allowNearPressureReadmission(double maxArenaUtil, int inRangeDirtyCount) {
        return WorldStreamingStage1Coordinator.allowNearPressureReadmission(
                maxArenaUtil, inRangeDirtyCount);
    }

    static int computeReadmitCooldownFrames(int backoffShift) {
        return WorldStreamingStage1Coordinator.computeReadmitCooldownFrames(backoffShift);
    }

    static int decayReadmitCooldown(int cooldownFrames, float omegaDegPerSec) {
        return WorldStreamingStage1Coordinator.decayReadmitCooldown(cooldownFrames, omegaDegPerSec);
    }

    static boolean allowInFrustumLod0Readmit(
            int cooldownFrames, double maxArenaUtil, int inRangeDirtyCount) {
        return WorldStreamingStage1Coordinator.allowInFrustumLod0Readmit(
                cooldownFrames, maxArenaUtil, inRangeDirtyCount);
    }

    static int outOfFrustumGuardRadius(int liveRdChunks) {
        return WorldStreamingStage1Coordinator.outOfFrustumGuardRadius(liveRdChunks);
    }

    static boolean allowFarOutOfFrustumReadmit(double maxArenaUtil) {
        return WorldStreamingStage1Coordinator.allowFarOutOfFrustumReadmit(maxArenaUtil);
    }

    private int currentUploadBudget() {
        return initialTakeoverReady
                ? Math.max(controller.config().getInt(ConfigKey.MAX_UPLOADS_PER_FRAME), 64)
                : TerrainCoordinator.MAX_PENDING_UPLOADS;
    }

    private ShaderPipelineManager.CompileRequestContext buildCompileRequestContext() {
        return capabilityState.buildCompileRequestContext(
                telemetryState.lastViewportWidth(),
                telemetryState.lastViewportHeight(),
                gpuSession::bindlessLayoutHandle);
    }

    private void logInactiveStatusIfNeeded(
            DebugViewMode activeMode, CapabilityEvaluator.BackendStatus status, String reason) {
        if (telemetryState.markInactiveWarningLogged()) {
            LOGGER.warn(
                    "VoxelC viewMode={} cannot render because backend status is {} ({}).",
                    activeMode.name(),
                    status.name(),
                    reason);
        }
    }

    private void recordFailure(Throwable error) {
        dynamicCaptureSession.endFrameOrAbort();
        frameContext.consumeVanillaSolidPrepassed();
        shaderManager.recordFailure(error, controller::onFrameThrowable);
    }

    private static VkDevice unwrapVkDevice(HostGraphicsPort backendPort) {
        VkDevice vkDevice =
                backendPort instanceof VulkanHostGraphicsPort vkPort
                        ? vkPort.vkDevice()
                        : RenderpearlVulkanBackendPort.tryUnwrapVkDevice();
        return vkDevice != null ? vkDevice : RenderpearlVulkanBackendPort.tryUnwrapVkDevice();
    }

    private static VkCommandBuffer unwrapVkCommandBuffer(HostGraphicsPort backendPort) {
        VkCommandBuffer vkCmd =
                backendPort instanceof VulkanHostGraphicsPort vkPort
                        ? vkPort.currentVkCommandBuffer()
                        : RenderpearlVulkanBackendPort.tryUnwrapCommandBuffer();
        return vkCmd != null ? vkCmd : RenderpearlVulkanBackendPort.tryUnwrapCommandBuffer();
    }

    private static Path resolveVclodCacheDir() {
        Minecraft mc = safeMinecraft();
        Path base =
                (mc != null && mc.gameDirectory != null)
                        ? mc.gameDirectory.toPath()
                        : Path.of(System.getProperty("java.io.tmpdir", "."));
        return base.resolve("cache").resolve("voxelc").resolve("lod");
    }

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            renderOwnership = RenderOwnership.PAUSED;
            sectionCompileHooks.setVanillaCompileShortCircuited(false);
            sectionCompileHooks.clearShortCircuitedSections();
            dynamicCaptureSession.reset();
            frameContext.resetWorld();
            // Stop background worker producers & flush disk cache BEFORE destroying Vulkan/VMA
            // state.
            terrainCoordinator.close();
            shaderManager.close();
            vclodDiskCache.close();
            gpuSession.close();
            LOGGER.info("VoxelC client frame pipeline closed cleanly.");
        }
    }
}
