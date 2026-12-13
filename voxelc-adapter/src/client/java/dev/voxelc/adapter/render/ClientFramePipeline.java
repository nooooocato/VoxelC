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
import dev.voxelc.adapter.texture.TierATextureCoordinator;
import dev.voxelc.adapter.world.CowSectionStreamDriver;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.adapter.world.VclodHorizonStreamer;
import dev.voxelc.adapter.world.VclodRegionDiskCache;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.config.VulkanCapabilityClamp;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.lod.LodParameterSolver;
import dev.voxelc.core.material.GpuTextureFormatNegotiator;
import dev.voxelc.core.vulkan.runtime.VulkanHostGraphicsPort;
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
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Explicit 4-stage client frame pipeline (Layer 3) replacing the legacy
 * {@code VoxelCLiveRenderer -> LiveRendererCapabilitySession} chain:
 * <ol>
 *   <li><b>Stage 0 (Frame Boundary Guard)</b>: fallback block-atlas handle diff check strictly before
 *       per-frame state preparation (never mid-frame).</li>
 *   <li><b>Stage 1 (Ingest &amp; Prepare at {@code onBeforeLevelRender})</b>: populate
 *       {@link FrameContext}, extract current-frame frustum planes, call {@code beginTransferFrame()},
 *       execute the single per-frame {@code drainAndUploadSections} before {@code submitTransientBlocks},
 *       and open Stream 2 world-3D capture.</li>
 *   <li><b>Stage 2 (Execute at {@code onBeforeMainPassExecute} / {@code onAfterFrameGraphExecute})</b>:
 *       finish Stream 2 world capture, ensure {@link GpuRenderSession} ready (with Frame-0 catch-up
 *       drain only if Stage 1 skipped before arena init), and dispatch compute + resolve.</li>
 *   <li><b>Stage 3 (Hand Sub-Frame at {@code onBeginFirstPersonHand} / {@code onEndFirstPersonHand})</b>:
 *       capture and execute isolated first-person hand sub-frame via {@link GpuRenderSession}.</li>
 *   <li><b>Stage 4 (Telemetry &amp; Cleanup at {@code onEndWorldRender})</b>: publish frame telemetry,
 *       fail-safe abort any unclosed dynamic capture, and reset per-frame flags on {@link FrameContext}.</li>
 * </ol>
 */
public final class ClientFramePipeline implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    /** Pause clamp threshold in milliseconds per Spec Section 4.4 &amp; 5.3. */
    public static final double MAX_FRAME_INTERVAL_MS = 2_000.0;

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
    private final CowSectionStreamDriver streamDriver = new CowSectionStreamDriver();
    private final VclodHorizonStreamer horizonStreamer = new VclodHorizonStreamer(streamDriver.scheduler());
    private final float[] clipmapRingRadiiScratch = new float[LodParameterSolver.CLIPMAP_CASCADE_COUNT];
    private final SpyglassZoomTracker spyglassZoomTracker = new SpyglassZoomTracker();
    private final VclodRegionDiskCache vclodDiskCache;
    private final long startNanos;

    private volatile CapabilityEvaluator.CapabilityDecision lastCapabilityDecision;
    private volatile HardwareSnapshot lastHardwareSnapshot = HardwareSnapshot.UNKNOWN;
    private volatile int lastMinSubgroupSize = 32;
    private volatile int lastMaxSubgroupSize = 32;
    private volatile int lastMaxSamplerAnisotropy = 1;
    private volatile GpuTextureFormatNegotiator.CompressionCapabilities lastCompressionCapabilities =
            GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED;
    private volatile TierATextureCoordinator tierATextureCoordinator;

    private int cachedSolvedViewportWidth = -1;
    private int cachedSolvedViewportHeight = -1;
    private HardwareSnapshot cachedSolvedHardware;
    private int cachedSolvedMicroMaxPixels = RenderpearlCameraExtractor.DEFAULT_MICRO_MAX_PIXELS;
    private int cachedSolvedMicroCutoutMaxPixels = RenderpearlCameraExtractor.DEFAULT_MICRO_CUTOUT_MAX_PIXELS;

    private long lastFrameNanos = -1L;
    private boolean loggedInactiveWarning;
    private boolean loggedDispatchUnavailableWarning;
    private boolean loggedUncompiledBundleWarning;

    private volatile double lastFrameIntervalMs;
    private volatile double lastCpuTotalMs = Double.NaN;
    private volatile int residentSections;
    private volatile int allocatedQuadSlots;
    private volatile boolean initialTakeoverReady;
    private boolean wasVanillaCompileShortCircuited;
    private volatile long lastVanillaRedrawFrameIndex = -100L;
    private volatile int lastViewportWidth;
    private volatile int lastViewportHeight;
    private static final long CLIPMAP_RESIZE_DEBOUNCE_NANOS = 300_000_000L;
    private int stableClipmapViewportHeight;
    private int pendingClipmapViewportHeight;
    private long pendingClipmapResizeSinceNanos;

    private long frameIndex;
    private long lastObservedUploadFailCount;
    private int readmitCooldownFrames;
    private int uploadFailBackoffShift;
    private float prevCamFwdX;
    private float prevCamFwdY;
    private float prevCamFwdZ;
    private boolean hasPrevCamFwd;
    private volatile Runnable fallbackReloadHandler;
    private volatile DoubleUnaryOperator elapsedSecondsFilter;
    private boolean capabilityProbed;
    private boolean closed;

    /** Convenience constructor for headless unit tests creating default collaborators. */
    public ClientFramePipeline(
            VoxelCControlController controller, HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator, Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier) {
        this(controller, backendPort, terrainCoordinator, new RenderpearlCameraExtractor(),
                new SkyAndCloudExtractor(), new SectionCompileHooks(), compilerFactory, nanoTimeSupplier);
    }

    /** Convenience constructor for unit tests with explicit extractors and compile hooks. */
    public ClientFramePipeline(
            VoxelCControlController controller, HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator, RenderpearlCameraExtractor cameraExtractor,
            SkyAndCloudExtractor skyAndCloudExtractor, SectionCompileHooks sectionCompileHooks,
            Supplier<ShaderCompilerBackend> compilerFactory, LongSupplier nanoTimeSupplier) {
        this(controller, backendPort, terrainCoordinator, cameraExtractor, skyAndCloudExtractor,
                sectionCompileHooks, new DynamicFrameCaptureSession(),
                ResourcePackAssetContext.createDefault(), compilerFactory, nanoTimeSupplier);
    }

    private ClientFramePipeline(
            VoxelCControlController controller, HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator, RenderpearlCameraExtractor cameraExtractor,
            SkyAndCloudExtractor skyAndCloudExtractor, SectionCompileHooks sectionCompileHooks,
            DynamicFrameCaptureSession dynamicCaptureSession, ResourcePackAssetContext assetContext,
            Supplier<ShaderCompilerBackend> compilerFactory, LongSupplier nanoTimeSupplier) {
        this(controller, backendPort, terrainCoordinator, cameraExtractor, skyAndCloudExtractor,
                sectionCompileHooks, dynamicCaptureSession, assetContext,
                new ShaderPipelineManager(compilerFactory, nanoTimeSupplier, null),
                new GpuRenderSession(sectionCompileHooks, skyAndCloudExtractor, assetContext,
                        backendPort instanceof RenderpearlVulkanBackendPort rp
                                ? rp.resolveBridge() : new RenderpearlResolveBridge()),
                nanoTimeSupplier, RenderpearlHandleUnwrapper::unwrapBlockAtlas);
    }

    /** Production Pure-DI constructor wired directly from {@code VoxelCClientRuntime}. */
    public ClientFramePipeline(
            VoxelCControlController controller, HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator, RenderpearlCameraExtractor cameraExtractor,
            SkyAndCloudExtractor skyAndCloudExtractor, SectionCompileHooks sectionCompileHooks,
            DynamicFrameCaptureSession dynamicCaptureSession, ResourcePackAssetContext assetContext,
            ShaderPipelineManager shaderManager, GpuRenderSession gpuSession,
            LongSupplier nanoTimeSupplier, Supplier<HostGraphicsPort.SamplerImageHandles> blockAtlasSupplier) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.backendPort = Objects.requireNonNull(backendPort, "backendPort");
        this.terrainCoordinator = Objects.requireNonNull(terrainCoordinator, "terrainCoordinator");
        this.cameraExtractor = Objects.requireNonNull(cameraExtractor, "cameraExtractor");
        this.skyAndCloudExtractor = Objects.requireNonNull(skyAndCloudExtractor, "skyAndCloudExtractor");
        this.sectionCompileHooks = Objects.requireNonNull(sectionCompileHooks, "sectionCompileHooks");
        this.dynamicCaptureSession = Objects.requireNonNull(dynamicCaptureSession, "dynamicCaptureSession");
        this.assetContext = Objects.requireNonNull(assetContext, "assetContext");
        this.shaderManager = Objects.requireNonNull(shaderManager, "shaderManager");
        this.gpuSession = Objects.requireNonNull(gpuSession, "gpuSession");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
        this.blockAtlasSupplier = Objects.requireNonNull(blockAtlasSupplier, "blockAtlasSupplier");
        this.startNanos = nanoTimeSupplier.getAsLong();
        this.vclodDiskCache = new VclodRegionDiskCache(resolveVclodCacheDir());
        syncVclodMaterialPalette();
        this.streamDriver.scheduler().setLodRingSelector((horizDist, dist3d, curLod) ->
                this.gpuSession.clipmapLodManager().policyTable().clampActiveLod(
                        this.gpuSession.clipmapLodManager().selectLodWithHysteresis(horizDist, dist3d, curLod)));
        this.streamDriver.setVclodDiskCache(this.vclodDiskCache);
        this.streamDriver.setResidentSectionPredicate((sx, sy, sz) -> gpuSession.findResidentSectionSlot(sx, sy, sz) >= 0);
        CowSectionStreamDriver.bindHorizonCoordinator(this.streamDriver.scheduler(), this.terrainCoordinator);
        this.gpuSession.setPipelineSwapObserver(this.shaderManager::notifyGpuPipelineSwapped);
        this.terrainCoordinator.setSectionDropListener((sx, sy, sz) -> {
            this.streamDriver.onSectionDropped(sx, sy, sz);
            this.horizonStreamer.onSectionDropped(sx, sy, sz);
        });
        this.gpuSession.setLiveChunkLoadedChecker((cx, cz) -> {
            Minecraft mc = safeMinecraft();
            return mc != null && mc.level != null
                    && mc.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null;
        });
        this.gpuSession.setStreamingOutcomeListeners(
                (sx, sy, sz, lod, uploaded, empty) -> {
                    this.streamDriver.onSectionUploadOutcome(sx, sy, sz, lod, uploaded, empty);
                    boolean liveLoaded = true;
                    if (lod == 0) {
                        Minecraft mc = safeMinecraft();
                        if (mc != null && mc.level != null) {
                            liveLoaded = mc.level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false) != null;
                        }
                    }
                    this.horizonStreamer.onSectionUploadOutcome(sx, sy, sz, lod, uploaded, empty, liveLoaded);
                },
                (sx, sy, sz) -> {
                    this.streamDriver.onArenaSectionEvicted(sx, sy, sz);
                    this.horizonStreamer.onArenaSectionEvicted(sx, sz);
                });
    }

    /** Creates an on-disk shader compiler factory and cache for production live startup. */
    public static ShaderPipelineManager createDiskBackedShaderManager(
            Path gameDirectory,
            LongSupplier nanoTimeSupplier,
            ResourcePackAssetContext assetContext) {
        ShaderArtifactCache cache = ShaderPipelineManager.openArtifactCache(gameDirectory);
        return new ShaderPipelineManager(
                ShaderPipelineManager.diskCachingCompilerFactory(cache),
                nanoTimeSupplier,
                cache);
    }

    /** Returns the reusable per-frame {@link FrameContext}. */
    public FrameContext frameContext() { return frameContext; }

    /** Returns the authoritative COW world streaming driver. */
    public CowSectionStreamDriver streamDriver() { return streamDriver; }

    /** Returns the out-of-RD {@code .vclod} horizon retention and progressive ring streamer. */
    public VclodHorizonStreamer horizonStreamer() { return horizonStreamer; }

    /** Returns the {@code .vclod} LZ4 region disk cache with 4-layer SSD wear protection. */
    public VclodRegionDiskCache vclodDiskCache() { return vclodDiskCache; }

    /** Switches the active {@code .vclod} cache subdirectory to isolate worlds and dimensions. */
    public void switchVclodWorldScope(String worldScopeId) {
        if (!closed) {
            vclodDiskCache.switchWorldScope(worldScopeId);
            horizonStreamer.onWorldReset();
        }
    }

    /** Returns the live {@link GpuRenderSession}. */
    public GpuRenderSession gpuSession() { return gpuSession; }

    /** Returns the Stream 2 {@link DynamicCollectionController}. */
    public DynamicCollectionController dynamicCollectionController() { return gpuSession.registrySync().dynamicCollectionController(); }

    /** Returns the auxiliary GPU {@link VoxelCRegistrySync}. */
    public VoxelCRegistrySync registrySync() { return gpuSession.registrySync(); }

    /** Returns the async {@link ShaderPipelineManager}. */
    public ShaderPipelineManager shaderPipelineManager() { return shaderManager; }

    /** Returns the current {@link ShaderPipelineManager.PipelineState}. */
    public ShaderPipelineManager.PipelineState pipelineState() { return shaderManager.pipelineState(); }

    /** Returns the latest shader or frame error message, or empty string if healthy. */
    public String lastError() { return shaderManager.lastError(); }

    /** Returns the latest wall-clock frame interval in milliseconds. */
    public double lastFrameIntervalMs() { return lastFrameIntervalMs; }

    /** Returns the monotonic client frame index. */
    public long frameIndex() { return frameIndex; }

    /** Returns the cached GPU-resident section count. */
    public int residentSections() { return residentSections; }

    /** Returns the number of seamless shader hot-recompiles completed in this session. */
    public int shaderRecompileCount() { return shaderManager.shaderRecompileCount(); }

    /** Returns the number of seamless shader reload attempts initiated in this session. */
    public int reloadAttemptCount() { return shaderManager.reloadAttemptCount(); }

    /**
     * Returns whether any sections are currently queued, meshing, or waiting for GPU upload.
     *
     * @return {@code true} if terrain work is still pending
     */
    public boolean isHorizonNearPending() {
        if (vclodDiskCache.hasPendingAsyncLoads()) {
            return true;
        }
        double horizonPoolUtil = gpuSession.maxHorizonArenaPoolUtilization();
        int dirtyCount = streamDriver.scheduler().inRangeDirtyCount();
        int pressureEvictedCount = streamDriver.scheduler().residency().pressureEvictedCount();
        boolean nearPending = allowHorizonBackfill360(horizonPoolUtil)
                ? horizonStreamer.isNearRingScanPending(vclodDiskCache)
                : horizonStreamer.isForwardNearRingScanPending(vclodDiskCache);
        return isHorizonNearPending(
                FrameContext.isDiffCompareActive(controller.viewMode(), controller.config()),
                gpuSession.isArenaAdmissionPaused(),
                gpuSession.isHorizonArenaAdmissionPaused(),
                horizonPoolUtil,
                dirtyCount,
                pressureEvictedCount,
                nearPending);
    }

    static boolean isHorizonNearPending(
            boolean diffCompare,
            boolean admissionPaused,
            boolean horizonAdmissionPaused,
            double horizonPoolUtil,
            int dirtyCount,
            int pressureEvictedCount,
            boolean nearRingPending) {
        if (diffCompare || admissionPaused || horizonAdmissionPaused
                || dirtyCount > 512 || pressureEvictedCount > 0
                || horizonPoolUtil >= HORIZON_NEAR_SEAM_LIMIT) {
            return false;
        }
        return nearRingPending;
    }

    public boolean hasPendingSections() {
        return terrainCoordinator.queuedCount() > 0
                || terrainCoordinator.pendingUploadCount() > 0
                || terrainCoordinator.currentEpochInFlightCount() > 0
                || vclodDiskCache.hasPendingAsyncLoads()
                || (!FrameContext.isDiffCompareActive(controller.viewMode(), controller.config())
                        && horizonStreamer.isNearRingScanPending(vclodDiskCache));
    }

    /**
     * Returns whether out-of-RD {@code .vclod} horizon streaming should run this frame.
     *
     * <p>Near-ring horizon ({@code <= 40} chunks) stays enabled whenever admission is not paused
     * ({@code < PRESSURE_HIGH_WATER}) so post-eviction recovery in {@code [0.75..0.85)} cannot
     * deadlock near horizon columns, while speculative far rings stop at {@code 0.83} to avoid
     * crossing the {@code 0.85} Schmidt trigger.
     */
    static boolean isNearLiveColumnKey(long nodeKey, int camSecX, int camSecZ, int radiusChunks) {
        int sx = dev.voxelc.core.streaming.NodeKey.originSectionX(nodeKey);
        int sz = dev.voxelc.core.streaming.NodeKey.originSectionZ(nodeKey);
        return Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)) <= radiusChunks;
    }

    static final double HORIZON_BACKFILL_360_LIMIT = 0.72;
    static final double HORIZON_FORWARD_FULL_LIMIT = 0.78;
    static final double HORIZON_NEAR_SEAM_LIMIT = 0.82;

    static boolean allowHorizonBackfill360(double horizonPoolUtil) {
        return horizonPoolUtil < HORIZON_BACKFILL_360_LIMIT;
    }

    static int computeHorizonDispatchBudget(
            double horizonPoolUtil, int pendingTotal, boolean forwardNearPending) {
        int maxPending;
        int maxDispatch;
        if (horizonPoolUtil < HORIZON_BACKFILL_360_LIMIT) {
            maxPending = 96;
            maxDispatch = 96;
        } else if (horizonPoolUtil < HORIZON_FORWARD_FULL_LIMIT) {
            maxPending = 48;
            maxDispatch = 32;
        } else if (horizonPoolUtil < HORIZON_NEAR_SEAM_LIMIT && forwardNearPending) {
            maxPending = 16;
            maxDispatch = 8;
        } else {
            return 0;
        }
        return Math.min(maxDispatch, Math.max(0, maxPending - Math.max(0, pendingTotal)));
    }

    static boolean shouldPumpHorizon(
            boolean admissionPaused,
            boolean diffCompare,
            double maxPoolUtil,
            int dirtyCount,
            boolean nearRingPending) {
        return shouldPumpHorizon(
                admissionPaused, diffCompare, maxPoolUtil, dirtyCount, nearRingPending, 0);
    }

    static boolean shouldPumpHorizon(
            boolean admissionPaused,
            boolean diffCompare,
            double maxPoolUtil,
            int dirtyCount,
            boolean nearRingPending,
            int pressureEvictedCount) {
        if (admissionPaused || diffCompare || dirtyCount > 512 || pressureEvictedCount > 0) {
            return false;
        }
        double limit = nearRingPending ? VmaRegionArena.PRESSURE_HIGH_WATER : 0.83;
        return maxPoolUtil < limit;
    }

    /**
     * Allows bounded cached {@code .vclod} placeholder streaming during cold world join even while
     * {@code dirtyCount > 512}, so cached LOD terrain paints immediately and gets seamlessly replaced
     * as Vanilla {@code LOD 0} chunks finish compiling.
     */
    static boolean shouldBootstrapColdLodPlaceholders(
            boolean admissionPaused,
            boolean diffCompare,
            double maxPoolUtil,
            int dirtyCount,
            int pressureEvictedCount,
            boolean hasKnownVclodRegions) {
        return hasKnownVclodRegions
                && !admissionPaused
                && !diffCompare
                && dirtyCount > 512
                && pressureEvictedCount == 0
                && maxPoolUtil < HORIZON_BACKFILL_360_LIMIT;
    }

    /**
     * Returns whether VoxelC's shader pipeline and GPU section arena are ready to suppress Vanilla terrain.
     *
     * @return {@code true} when pipelines are ready, at least one section is resident, and takeover is armed
     */
    public boolean isTerrainReadyForTakeover() {
        return shaderManager.pipelineState() == ShaderPipelineManager.PipelineState.READY
                && residentSections > 0 && initialTakeoverReady;
    }

    /**
     * Registers the fallback resource reload handler triggered strictly at Stage 0 frame boundary.
     *
     * @param handler callback executed when the block atlas handle changes
     */
    public void setFallbackReloadHandler(Runnable handler) { this.fallbackReloadHandler = Objects.requireNonNull(handler, "handler"); }

    /** Registers an optional filter overriding {@code elapsedSeconds} (used by deterministic Pose Lock). */
    public void setElapsedSecondsFilter(DoubleUnaryOperator filter) { this.elapsedSecondsFilter = filter; }

    /** Attaches the runtime-owned {@link TierATextureCoordinator} for Stage-0 promotions &amp; animation ticks. */
    public void setTierATextureCoordinator(TierATextureCoordinator coordinator) {
        this.tierATextureCoordinator = coordinator;
    }

    /**
     * Extends the far plane when Clipmap LOD is active (preventing Vanilla's {@code 4 * RD} far plane
     * from clipping 128-chunk horizon rings) and copies {@code projection} into {@link FrameContext}.
     *
     * @param projection Minecraft level projection matrix (mutated in-place before {@code ProjectionMatrixBuffer})
     */
    public void captureLevelProjectionMatrix(Matrix4f projection) {
        if (projection != null
                && controller.viewMode().isEnabled()
                && !FrameContext.isDiffCompareActive(controller.viewMode(), controller.config())) {
            RenderpearlCameraExtractor.extendReversedZFarToInfiniteInPlace(projection);
        }
        frameContext.captureLevelProjection(projection);
    }

    /**
     * Copies {@code projection} into {@link FrameContext}'s reusable 3D HUD projection matrix.
     *
     * @param projection Minecraft 3D HUD projection wrapper
     */
    public void captureHudProjection(Projection projection) { frameContext.captureHudProjection(projection); }

    /**
     * Copies {@code projection} into {@link FrameContext}'s reusable 3D HUD projection matrix.
     *
     * @param projection raw 3D HUD projection matrix
     */
    public void captureHudProjectionMatrix(Matrix4f projection) { frameContext.captureHudProjectionMatrix(projection); }

    /**
     * World render entry guard at {@code GameRenderer.renderLevel} HEAD: recovers cleanly if an
     * uncaught exception on the previous frame bypassed {@code @At("RETURN")} and left
     * {@link DynamicFrameCaptureSession} outside {@link DynamicFrameCaptureSession.State#IDLE}.
     */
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
     * Prepare): populates {@link FrameContext}, extracts current-frame frustum planes, resets PCIe
     * transfer accounting, drains ready section uploads once before {@code submitTransientBlocks},
     * and opens Stream 2 world-3D capture.
     */
    public void onBeforeLevelRender(
            LevelRenderState levelRenderState,
            CameraRenderState cameraRenderState,
            Vector4f fogColor,
            boolean renderSky,
            int viewportWidth,
            int viewportHeight,
            boolean windowIconified,
            boolean suppressVanilla
    ) {
        if (closed) {
            return;
        }
        // Stage 0: Frame Boundary Guard — atlas handle diff check ONLY here, NEVER mid-frame.
        checkBlockAtlasAtFrameBoundary();

        // Stage 1: Ingest & Prepare.
        frameIndex++;
        DebugViewMode activeMode = controller.viewMode();
        boolean diffCompare = FrameContext.isDiffCompareActive(activeMode, controller.config());
        float elapsedSeconds = computeElapsedSeconds();

        TierATextureCoordinator tierACoord = this.tierATextureCoordinator;
        if (tierACoord != null) {
            int promoted = tierACoord.drainAndPromoteAtStage0(
                    frameIndex, 64,
                    assetContext.blockMaterials(),
                    gpuSession.registrySync().macroMaskRegistry(),
                    gpuSession.registrySync().dynamicAnimRegistry());
            if (promoted > 0) {
                gpuSession.onTierAMaterialsPromoted();
            }
            tierACoord.advanceAnimations(elapsedSeconds, gpuSession.registrySync().dynamicAnimRegistry());
        }

        frameContext.beginFrame(
                frameIndex, viewportWidth, viewportHeight, windowIconified,
                activeMode, diffCompare, elapsedSeconds);
        frameContext.markStage1Prepared();

        RenderpearlCameraExtractor.CapturedCameraFrame camFrame = cameraExtractor.extractFrameState(
                cameraRenderState, fogColor, frameContext.levelProjectionOrNull(), viewportWidth, viewportHeight);
        frameContext.setCameraFrame(camFrame);

        SkyAndCloudExtractor.CapturedSkyCloudState skyState =
                skyAndCloudExtractor.extractFrameState(levelRenderState, cameraRenderState, renderSky);
        frameContext.setSkyCloudState(skyState);

        gpuSession.beginTransferFrame();

        if (activeMode.isEnabled()) {
            updateCoordinatorCameraState(camFrame);
            double dtSec = Double.isFinite(lastFrameIntervalMs) && lastFrameIntervalMs > 0.0
                    ? (lastFrameIntervalMs * 0.001) : (1.0 / 60.0);
            float omegaDegPerSec = updateAngularVelocityDegPerSec(camFrame, dtSec);
            frameContext.setAngularVelocityDegPerSec(omegaDegPerSec);
            boolean urgentPressureRecovery = false;
            if (gpuSession.isArenaReady()) {
                gpuSession.drainDeferredArenaFrees(frameIndex);
                long curFailCount = gpuSession.nonPausedAllocationFailureCount();
                double curMaxUtil = gpuSession.maxArenaPoolUtilization();
                if (curFailCount > lastObservedUploadFailCount) {
                    lastObservedUploadFailCount = curFailCount;
                    int shift = Math.min(3, uploadFailBackoffShift++);
                    readmitCooldownFrames = computeReadmitCooldownFrames(shift);
                } else {
                    if (curMaxUtil < dev.voxelc.core.arena.VmaRegionArena.PRESSURE_LOW_WATER
                            || streamDriver.scheduler().residency().pressureEvictedCount() == 0
                            || (frameIndex % 120L == 0L && readmitCooldownFrames == 0)) {
                        uploadFailBackoffShift = 0;
                    }
                    readmitCooldownFrames = decayReadmitCooldown(readmitCooldownFrames, omegaDegPerSec);
                }
                if (gpuSession.isArenaAdmissionPaused() && camFrame != null) {
                    gpuSession.evictPressureIfPaused(
                            frameIndex,
                            frameContext.hasFrustumPlanes() ? frameContext.frustumPlanes() : null,
                            camFrame.camPosX(), camFrame.camPosY(), camFrame.camPosZ());
                    urgentPressureRecovery = true;
                } else if (!gpuSession.isArenaAdmissionPaused()
                        && streamDriver.scheduler().residency().pressureEvictedCount() > 0
                        && streamDriver.scheduler().inRangeDirtyCount() <= 512) {
                    double maxUtil = gpuSession.maxArenaPoolUtilization();
                    int inRangeDirty = streamDriver.scheduler().inRangeDirtyCount();
                    int readmitted = 0;
                    if (readmitCooldownFrames == 0
                            && allowGeneralPressureReadmission(maxUtil)
                            && frameContext.hasFrustumPlanes() && camFrame != null) {
                        float[] planes = frameContext.frustumPlanes();
                        double cx = camFrame.camPosX();
                        double cy = camFrame.camPosY();
                        double cz = camFrame.camPosZ();
                        readmitted = streamDriver.scheduler().readmitPressureEvicted(
                                key -> dev.voxelc.core.vulkan.compute.SectionFrustumCuller.intersectsSection(
                                        planes,
                                        dev.voxelc.core.streaming.NodeKey.originSectionX(key),
                                        dev.voxelc.core.streaming.NodeKey.originSectionY(key),
                                        dev.voxelc.core.streaming.NodeKey.originSectionZ(key),
                                        cx, cy, cz),
                                64);
                    }
                    int nearReadmitted = 0;
                    if (readmitted == 0 && terrainCoordinator.queuedCount() <= 32 && camFrame != null
                            && allowInFrustumLod0Readmit(readmitCooldownFrames, maxUtil, inRangeDirty)
                            && (readmitCooldownFrames > 0 || uploadFailBackoffShift < 2 || maxUtil < 0.78)) {
                        Minecraft mcRef = Minecraft.getInstance();
                        int liveRd = (mcRef != null && mcRef.options != null)
                                ? mcRef.options.getEffectiveRenderDistance() : 12;
                        boolean generalOk = readmitCooldownFrames == 0 && allowGeneralPressureReadmission(maxUtil);
                        int nearBudget = generalOk ? 32 : (maxUtil < 0.82 ? 16 : 8);
                        int camCx = Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16);
                        int camCz = Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16);
                        // Always prioritize visible in-frustum live LOD 0 sections across full liveRd so
                        // RD=32 chunks never stay stranded as EVICTED holes (exempted from readmit cooldown);
                        // only readmit out-of-frustum sections once utilization clears below PRESSURE_LOW_WATER.
                        if (frameContext.hasFrustumPlanes()) {
                            float[] planes = frameContext.frustumPlanes();
                            double cx = camFrame.camPosX();
                            double cy = camFrame.camPosY();
                            double cz = camFrame.camPosZ();
                            nearReadmitted = streamDriver.scheduler().readmitPressureEvicted(
                                    key -> dev.voxelc.core.streaming.NodeKey.nodeShift(key) == 0
                                            && isNearLiveColumnKey(key, camCx, camCz, liveRd)
                                            && dev.voxelc.core.vulkan.compute.SectionFrustumCuller.intersectsSection(
                                                    planes,
                                                    dev.voxelc.core.streaming.NodeKey.originSectionX(key),
                                                    dev.voxelc.core.streaming.NodeKey.originSectionY(key),
                                                    dev.voxelc.core.streaming.NodeKey.originSectionZ(key),
                                                    cx, cy, cz),
                                    nearBudget);
                        }
                        if (nearReadmitted == 0 && generalOk) {
                            int guardRd = outOfFrustumGuardRadius(liveRd);
                            nearReadmitted = streamDriver.scheduler().readmitPressureEvicted(
                                    key -> isNearLiveColumnKey(key, camCx, camCz, guardRd),
                                    nearBudget);
                        }
                        if (nearReadmitted == 0 && allowFarOutOfFrustumReadmit(maxUtil)) {
                            streamDriver.scheduler().readmitPressureEvicted(16);
                        }
                    }
                    urgentPressureRecovery = (readmitted > 0 || nearReadmitted > 0);
                }
            }
            Minecraft mc = safeMinecraft();
            if (mc != null && mc.level != null && camFrame != null) {
                streamDriver.scheduler().updateCameraViewState(
                        frameContext.hasFrustumPlanes() ? frameContext.frustumPlanes() : null,
                        camFrame.forwardX(), camFrame.forwardY(), camFrame.forwardZ(),
                        omegaDegPerSec);
                // Decouple 360-deg Clipmap rings completely from Spyglass/sprint/zoom dynamic FOV:
                // always solve concentric rings from the player's static configured FOV, while Band-2
                // FocalZoomConeScheduler refines strictly the narrow target Spyglass cone!
                int configuredFovDeg = (mc.options != null && mc.options.fov() != null)
                        ? mc.options.fov().get() : 70;
                float ringAbsProjM11 = baselineRingAbsProjM11(configuredFovDeg);
                int liveRdChunks = mc.options != null ? mc.options.getEffectiveRenderDistance() : 12;
                int stableClipmapH = stabilizeClipmapViewportHeight(
                        Math.max(1, viewportHeight), nanoTimeSupplier.getAsLong());
                frameContext.setClipmapViewportHeight(stableClipmapH);
                gpuSession.clipmapLodManager().updateFrame(
                        controller.config(),
                        stableClipmapH,
                        ringAbsProjM11,
                        camFrame.camPosX(), camFrame.camPosY(), camFrame.camPosZ(),
                        mc.level.getMinY(), mc.level.getMinY() + mc.level.getHeight(),
                        liveRdChunks);
                gpuSession.clipmapLodManager().copyRingRadiiBlocks(clipmapRingRadiiScratch);
                boolean scoping = mc.player != null && mc.player.isScoping();
                spyglassZoomTracker.update(
                        scoping, ringAbsProjM11, camFrame.lodFocalGain(),
                        Math.max(1, viewportWidth), Math.max(1, viewportHeight));
                streamDriver.scheduler().updateZoomViewState(
                        Math.max(1, viewportHeight),
                        spyglassZoomTracker.targetAbsProjM11(),
                        spyglassZoomTracker.effectiveZoomGain(),
                        clipmapRingRadiiScratch[0],
                        spyglassZoomTracker.zoomAllowed(),
                        spyglassZoomTracker.stage1ConeCosThreshold());
                vclodDiskCache.onRenderFrameEpoch(frameIndex);
                boolean useRadialQuadtree = gpuSession.isArenaReady()
                        && !diffCompare
                        && vclodDiskCache.hasAnyKnownPyramidPages();
                if (!useRadialQuadtree
                        && streamDriver.scheduler().focalZoomConeScheduler().isZoomActive()
                        && gpuSession.isArenaReady()) {
                    gpuSession.pumpFocalZoomRefinements(
                            streamDriver.scheduler().focalZoomConeScheduler(),
                            vclodDiskCache, frameIndex, 8, 8);
                }
                int camCx = Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16);
                int camCz = Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16);
                vclodDiskCache.updateCameraBounds(camCx, camCz, liveRdChunks);
                horizonStreamer.beginFrame(frameIndex);
                int horizonMaxDist = Math.max(
                        liveRdChunks,
                        dev.voxelc.core.lod.LodParameterSolver.effectiveHorizonDistanceChunks(controller.config()));
                boolean admissionPaused = gpuSession.isArenaAdmissionPaused();
                double horizonPoolUtil = gpuSession.maxHorizonArenaPoolUtilization();
                boolean allowBackfill360 = allowHorizonBackfill360(horizonPoolUtil);
                boolean nearRingPending = allowBackfill360
                        ? horizonStreamer.isNearRingScanPending(vclodDiskCache)
                        : horizonStreamer.isForwardNearRingScanPending(vclodDiskCache);
                int inRangeDirtyNow = streamDriver.scheduler().inRangeDirtyCount();
                int pendingTotal = terrainCoordinator.queuedCount()
                        + terrainCoordinator.inFlightCount()
                        + terrainCoordinator.pendingUploadCount();
                int pressureEvictedNow = urgentPressureRecovery
                        ? streamDriver.scheduler().residency().pressureEvictedCount()
                        : 0;
                boolean hasKnownVclod = vclodDiskCache.hasAnyKnownRegions();
                boolean coldLodBootstrap = shouldBootstrapColdLodPlaceholders(
                        gpuSession.isHorizonArenaAdmissionPaused(),
                        diffCompare,
                        horizonPoolUtil,
                        inRangeDirtyNow,
                        pressureEvictedNow,
                        hasKnownVclod);
                boolean interiorSeedPending = hasKnownVclod
                        && horizonStreamer.isInteriorPreSeedPending(vclodDiskCache)
                        && !gpuSession.isHorizonArenaAdmissionPaused()
                        && !diffCompare
                        && pressureEvictedNow == 0
                        && horizonPoolUtil < HORIZON_BACKFILL_360_LIMIT;
                int horizonBudget = computeHorizonDispatchBudget(
                        horizonPoolUtil, pendingTotal, horizonStreamer.isForwardNearRingScanPending(vclodDiskCache));
                if (inRangeDirtyNow > 32) {
                    horizonBudget = Math.min(horizonBudget, 24);
                }
                if (coldLodBootstrap || interiorSeedPending) {
                    int queueHeadroom = Math.max(0, terrainCoordinator.maxQueuedSections() - 16 - pendingTotal);
                    horizonBudget = Math.max(horizonBudget, Math.min(interiorSeedPending ? 64 : 32, queueHeadroom));
                }
                boolean shouldRunHorizon = horizonBudget > 0 && (coldLodBootstrap || interiorSeedPending || shouldPumpHorizon(
                        gpuSession.isHorizonArenaAdmissionPaused(),
                        diffCompare,
                        horizonPoolUtil,
                        inRangeDirtyNow,
                        nearRingPending,
                        pressureEvictedNow));
                int radialTransitions = 0;
                if (useRadialQuadtree) {
                    int maxActiveLod = gpuSession.clipmapLodManager().policyTable().clampActiveLod(
                            controller.config().getInt(ConfigKey.CLIPMAP_MAX_LOD));
                    int maxRadialSwaps = gpuSession.isHorizonArenaAdmissionPaused()
                            ? 8
                            : (horizonPoolUtil < HORIZON_BACKFILL_360_LIMIT ? 16 : 8);
                    radialTransitions = gpuSession.pumpRadialHorizon(
                            vclodDiskCache,
                            clipmapRingRadiiScratch,
                            (cx, cz) -> mc.level.getChunkSource().getChunk(
                                    cx, cz, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false) != null,
                            camFrame.camPosX(), camFrame.camPosZ(),
                            liveRdChunks, horizonMaxDist, maxActiveLod, frameIndex, maxRadialSwaps,
                            streamDriver.scheduler().focalZoomConeScheduler());
                }
                // During cold world join, pre-seed cached LOD placeholders inside live RD BEFORE pumping
                // slow LOD 0 snapshots so cached terrain paints immediately like a placeholder payload.
                if (!useRadialQuadtree && shouldRunHorizon && interiorSeedPending) {
                    pumpHorizonStreamingStep(
                            mc, camFrame, camCx, camCz, liveRdChunks, horizonMaxDist,
                            horizonBudget, allowBackfill360, horizonPoolUtil);
                }
                if (!admissionPaused || streamDriver.scheduler().residency().hasHighPriorityDirty()) {
                    int snapshotCap = (!useRadialQuadtree && interiorSeedPending)
                            ? (CowSectionStreamDriver.DEFAULT_MAX_SNAPSHOTS_PER_FRAME / 2)
                            : CowSectionStreamDriver.DEFAULT_MAX_SNAPSHOTS_PER_FRAME;
                    streamDriver.pumpMainThreadSnapshots(
                            mc.level, camFrame.camPosX(), camFrame.camPosY(), camFrame.camPosZ(), dtSec,
                            horizonMaxDist,
                            clipmapRingRadiiScratch, terrainCoordinator,
                            gpuSession.registrySync().macroMaskRegistry(), assetContext,
                            snapshotCap);
                }
                if (!useRadialQuadtree && shouldRunHorizon && !interiorSeedPending) {
                    pumpHorizonStreamingStep(
                            mc, camFrame, camCx, camCz, liveRdChunks, horizonMaxDist,
                            horizonBudget, allowBackfill360, horizonPoolUtil);
                }
                if (gpuSession.isArenaReady()) {
                    boolean uploaded = gpuSession.drainAndUploadSections(
                            terrainCoordinator, currentUploadBudget(), frameContext);
                    frameContext.markSectionsUploaded(uploaded || radialTransitions > 0);
                    frameContext.markSectionsDrained();
                    residentSections = gpuSession.residentSections();
                    allocatedQuadSlots = gpuSession.allocatedQuadSlots();
                }
            } else if (gpuSession.isArenaReady()) {
                boolean uploaded = gpuSession.drainAndUploadSections(
                        terrainCoordinator, currentUploadBudget(), frameContext);
                frameContext.markSectionsUploaded(uploaded);
                frameContext.markSectionsDrained();
                residentSections = gpuSession.residentSections();
                allocatedQuadSlots = gpuSession.allocatedQuadSlots();
            }
        }

        boolean modeEnabled = activeMode.isEnabled();
        boolean takeoverReady = isTerrainReadyForTakeover();
        if (!modeEnabled || !takeoverReady || windowIconified) {
            dynamicCaptureSession.endFrameOrAbort();
            return;
        }
        dynamicCaptureSession.beginWorld3D(
                gpuSession.registrySync(), frameIndex, suppressVanilla,
                takeoverReady, modeEnabled, windowIconified);
    }

    /**
     * Debounces continuous window-drag viewport-height jitter ({@code 300 ms}) strictly for
     * 360-degree Clipmap ring radii so dragging a window border does not trigger destructive
     * mid-drag LOD churn while rendering still resizes immediately on frame 0.
     */
    /** Computes static baseline {@code |P_11| = 1 / tan(fov / 2)} from player's configured FOV (immune to Spyglass). */
    static float baselineRingAbsProjM11(int configuredFovDeg) {
        double clamped = Math.clamp(configuredFovDeg, 30, 110);
        return (float) (1.0 / Math.tan(Math.toRadians(clamped * 0.5)));
    }

    /**
     * Zero-allocation Spyglass &amp; FOV-zoom state tracker: immediately targets the final narrow
     * Spyglass focal cone while {@code isScoping()} is active, and immediately suppresses zoom on
     * release so zoom-out FOV lerp animations never waste LOD swaps on intermediate focal lengths.
     */
    static final class SpyglassZoomTracker {
        private static final float SPYGLASS_TARGET_MULTIPLIER = 10.0f;
        private static final float COOLDOWN_CLEAR_REL_ZOOM = 1.15f;
        private static final float MOD_ZOOM_OUT_DROP_RATIO = 0.90f;

        private boolean wasScoping;
        private boolean zoomOutCooldown;
        private float peakRelZoom = 1.0f;
        private boolean zoomAllowed;
        private float targetAbsProjM11 = dev.voxelc.core.layout.FrameUniformsLayout.REFERENCE_FOCAL_P11;
        private float effectiveZoomGain = 1.0f;
        private double stage1ConeCosThreshold =
                dev.voxelc.core.streaming.FocalZoomConeScheduler.STAGE1_DEFAULT_CONE_COS_THRESHOLD;

        void reset() {
            wasScoping = false;
            zoomOutCooldown = false;
            peakRelZoom = 1.0f;
            zoomAllowed = false;
            targetAbsProjM11 = dev.voxelc.core.layout.FrameUniformsLayout.REFERENCE_FOCAL_P11;
            effectiveZoomGain = 1.0f;
            stage1ConeCosThreshold =
                    dev.voxelc.core.streaming.FocalZoomConeScheduler.STAGE1_DEFAULT_CONE_COS_THRESHOLD;
        }

        void update(
                boolean scoping,
                float baseProjM11,
                float liveLodFocalGain,
                int viewportWidth,
                int viewportHeight) {
            float safeBaseP11 = (Float.isFinite(baseProjM11) && baseProjM11 > 0.1f)
                    ? baseProjM11 : dev.voxelc.core.layout.FrameUniformsLayout.REFERENCE_FOCAL_P11;
            float baseGain = dev.voxelc.core.layout.FrameUniformsLayout.computeLodFocalGain(safeBaseP11);
            float liveP11 = dev.voxelc.core.lod.LodParameterSolver.absProjM11FromFocalGain(liveLodFocalGain);
            float relZoom = liveLodFocalGain / Math.max(0.1f, baseGain);
            double aspect = viewportHeight > 0
                    ? Math.clamp((double) viewportWidth / viewportHeight, 1.0, 2.5)
                    : (16.0 / 9.0);

            if (scoping) {
                wasScoping = true;
                zoomOutCooldown = false;
                peakRelZoom = Math.max(peakRelZoom, relZoom);
                zoomAllowed = true;
                targetAbsProjM11 = Math.max(liveP11, safeBaseP11 * SPYGLASS_TARGET_MULTIPLIER);
                effectiveZoomGain = Math.max(relZoom, SPYGLASS_TARGET_MULTIPLIER);
                stage1ConeCosThreshold = dev.voxelc.core.streaming.FocalZoomConeScheduler
                        .targetConeCosForProjM11(targetAbsProjM11, aspect);
                return;
            }
            if (wasScoping) {
                wasScoping = false;
                zoomOutCooldown = true;
                peakRelZoom = 1.0f;
                deactivate(safeBaseP11);
                return;
            }
            if (zoomOutCooldown) {
                deactivate(safeBaseP11);
                if (relZoom <= COOLDOWN_CLEAR_REL_ZOOM) {
                    zoomOutCooldown = false;
                    peakRelZoom = 1.0f;
                }
                return;
            }
            if (relZoom > dev.voxelc.core.streaming.FocalZoomConeScheduler.ZOOM_ACTIVE_GAIN_THRESHOLD) {
                if (peakRelZoom > 1.35f && relZoom < peakRelZoom * MOD_ZOOM_OUT_DROP_RATIO) {
                    zoomOutCooldown = true;
                    peakRelZoom = 1.0f;
                    deactivate(safeBaseP11);
                    return;
                }
                peakRelZoom = Math.max(peakRelZoom, relZoom);
                zoomAllowed = true;
                targetAbsProjM11 = liveP11;
                effectiveZoomGain = relZoom;
                stage1ConeCosThreshold = dev.voxelc.core.streaming.FocalZoomConeScheduler
                        .targetConeCosForProjM11(targetAbsProjM11, aspect);
            } else {
                peakRelZoom = 1.0f;
                deactivate(safeBaseP11);
            }
        }

        private void deactivate(float baseProjM11) {
            zoomAllowed = false;
            targetAbsProjM11 = baseProjM11;
            effectiveZoomGain = 1.0f;
            stage1ConeCosThreshold =
                    dev.voxelc.core.streaming.FocalZoomConeScheduler.STAGE1_DEFAULT_CONE_COS_THRESHOLD;
        }

        boolean zoomAllowed() { return zoomAllowed; }
        float targetAbsProjM11() { return targetAbsProjM11; }
        float effectiveZoomGain() { return effectiveZoomGain; }
        double stage1ConeCosThreshold() { return stage1ConeCosThreshold; }
    }

    int stabilizeClipmapViewportHeight(int rawViewportHeight, long nowNanos) {
        int clamped = Math.max(1, rawViewportHeight);
        if (stableClipmapViewportHeight <= 0) {
            stableClipmapViewportHeight = clamped;
            pendingClipmapViewportHeight = clamped;
            pendingClipmapResizeSinceNanos = nowNanos;
            return clamped;
        }
        if (clamped == stableClipmapViewportHeight) {
            pendingClipmapViewportHeight = clamped;
            return stableClipmapViewportHeight;
        }
        if (clamped != pendingClipmapViewportHeight) {
            pendingClipmapViewportHeight = clamped;
            pendingClipmapResizeSinceNanos = nowNanos;
            return stableClipmapViewportHeight;
        }
        if ((nowNanos - pendingClipmapResizeSinceNanos) >= CLIPMAP_RESIZE_DEBOUNCE_NANOS) {
            stableClipmapViewportHeight = clamped;
        }
        return stableClipmapViewportHeight;
    }

    private void pumpHorizonStreamingStep(
            Minecraft mc,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            int camCx,
            int camCz,
            int liveRdChunks,
            int horizonMaxDist,
            int horizonBudget,
            boolean allowBackfill360,
            double horizonPoolUtil) {
        var vel = streamDriver.scheduler().velocityPredictor();
        double velSpeed = vel.speedBlocksPerSec();
        double velX = vel.dirX() * velSpeed;
        double velZ = vel.dirZ() * velSpeed;
        horizonStreamer.prefetchTravelAheadRegions(
                camCx, camCz, liveRdChunks, vel.dirX(), vel.dirZ(), vclodDiskCache);
        horizonStreamer.pumpOutOfRdHorizon(
                mc.level, camFrame.camPosX(), camFrame.camPosZ(),
                camFrame.forwardX(), camFrame.forwardZ(), velX, velZ, liveRdChunks,
                horizonMaxDist,
                gpuSession.clipmapLodManager().policyTable().clampActiveLod(
                        controller.config().getInt(ConfigKey.CLIPMAP_MAX_LOD)),
                gpuSession.clipmapLodManager(), terrainCoordinator,
                horizonResidentPredicate,
                vclodDiskCache,
                horizonBudget,
                allowBackfill360,
                horizonPoolUtil >= HORIZON_FORWARD_FULL_LIMIT);
    }

    /**
     * Stage 0 helper checking whether the host block atlas {@code VkImageView} handle changed.
     * Fires {@code fallbackReloadHandler} strictly at the frame boundary before any frame state
     * or Stream 2 capture begins.
     */
    boolean checkBlockAtlasAtFrameBoundary() {
        HostGraphicsPort.SamplerImageHandles atlas = blockAtlasSupplier.get();
        if (atlas != null && atlas.isValid()
                && gpuSession.registrySync().syncBlockAtlasPin(
                        frameIndex, atlas.imageViewHandle(), atlas.samplerHandle())) {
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

    /**
     * Executes Stage 2 of the frame pipeline: finishes Stream 2 world capture, probes capabilities
     * and polls async shader swaps, ensures {@link GpuRenderSession} readiness (running a catch-up
     * drain only if Stage 1 skipped on Frame 0 before arena initialization), and dispatches the
     * compute + resolve world frame.
     *
     * <p>When invoked standalone in headless unit tests without a preceding Stage 1 call, also
     * runs Stage 4 telemetry publication and per-frame cleanup so single-call tests stay self-contained.
     */
    public void onLevelRenderFrame(int viewportWidth, int viewportHeight) {
        onLevelRenderFrame(viewportWidth, viewportHeight, null);
    }

    /**
     * Executes Stage 2 of the frame pipeline with an optional Vanilla {@link FeatureRenderDispatcher.PreparedFrame}
     * so un-captured solid fallback features (End Portal, End Gateway, custom mod solid BlockEntities)
     * execute before VoxelC's compute blit/translucent passes and blend cleanly.
     */
    public void onLevelRenderFrame(
            int viewportWidth,
            int viewportHeight,
            FeatureRenderDispatcher.PreparedFrame preparedFrame) {
        dynamicCaptureSession.finishWorld3DIfActive();
        if (closed) {
            return;
        }
        long frameStartNanos = nanoTimeSupplier.getAsLong();
        double frameIntervalMs = sampleWallIntervalMs(frameStartNanos);
        lastFrameIntervalMs = frameIntervalMs;

        boolean standaloneTestCall = !frameContext.isStage1Prepared();
        DebugViewMode activeMode = controller.viewMode();
        boolean diffCompare = FrameContext.isDiffCompareActive(activeMode, controller.config());
        float elapsedSeconds = computeElapsedSeconds();

        if (standaloneTestCall) {
            frameIndex++;
            frameContext.beginFrame(
                    frameIndex, viewportWidth, viewportHeight,
                    viewportWidth <= 0 || viewportHeight <= 0,
                    activeMode, diffCompare, elapsedSeconds);
            gpuSession.beginTransferFrame();
        } else {
            frameContext.updateExecutionMetadata(
                    viewportWidth, viewportHeight, activeMode, diffCompare, elapsedSeconds);
        }

        shaderManager.pollCompletedShaderSwap(frameIndex, controller::onFrameThrowable);
        if (!shaderManager.isReloadInFlight() && shaderManager.consumePendingShaderReload()) {
            LOGGER.info("VoxelC executing queued asynchronous shader reload on frame {}.", frameIndex);
            triggerAsyncShaderCompile();
        }

        // Re-read viewMode in case shader failure forced fallback to OFF.
        activeMode = controller.viewMode();
        diffCompare = FrameContext.isDiffCompareActive(activeMode, controller.config());
        frameContext.updateExecutionMetadata(
                viewportWidth, viewportHeight, activeMode, diffCompare, elapsedSeconds);

        double cpuMs = activeMode.isEnabled()
                ? executeActiveFrameStep(activeMode, viewportWidth, viewportHeight, preparedFrame, frameStartNanos)
                : recordInactiveFrameStep();

        lastCpuTotalMs = cpuMs;
        frameContext.markStage2Executed(frameIntervalMs, cpuMs);
        updateVanillaCompileShortCircuitState();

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
            if (!capabilityProbed) {
                probeBackendCapabilities();
            }
            CapabilityEvaluator.BackendStatus status = controller.backendStatus();
            if (status != CapabilityEvaluator.BackendStatus.ACTIVE) {
                logInactiveStatusIfNeeded(activeMode, status, controller.failureReason());
                return Double.NaN;
            }
            if (viewportWidth <= 0 || viewportHeight <= 0) {
                loggedInactiveWarning = false;
                return Double.NaN;
            }
            loggedInactiveWarning = false;
            lastViewportWidth = viewportWidth;
            lastViewportHeight = viewportHeight;
            ensureSolvedMicroThresholdsCached(viewportWidth, viewportHeight);
            int heavyTileChunkQuads = AdaptiveParameterSolver.solveActiveHeavyTileChunkQuads(
                    lastHardwareSnapshot, viewportWidth, viewportHeight);
            frameContext.setAdaptiveParams(
                    heavyTileChunkQuads, cachedSolvedMicroMaxPixels, cachedSolvedMicroCutoutMaxPixels);
            if (shaderManager.pipelineState() == ShaderPipelineManager.PipelineState.UNINITIALIZED) {
                triggerAsyncShaderCompile();
            }
            executeWorldGpuStep(activeMode, viewportWidth, viewportHeight, preparedFrame);
            return (nanoTimeSupplier.getAsLong() - frameStartNanos) / 1_000_000.0;
        } catch (Throwable t) {
            recordFailure(t);
            return Double.NaN;
        }
    }

    private double recordInactiveFrameStep() {
        loggedInactiveWarning = false;
        loggedDispatchUnavailableWarning = false;
        gpuSession.telemetry().recordInactiveFrame(frameIndex);
        return Double.NaN;
    }

    private void updateVanillaCompileShortCircuitState() {
        boolean hadShortCircuitedBefore = sectionCompileHooks.hasShortCircuitedSections();
        boolean prevShortCircuited = wasVanillaCompileShortCircuited;
        wasVanillaCompileShortCircuited = VanillaVisibilityBridge.updateVanillaCompileShortCircuit(
                sectionCompileHooks,
                controller.viewMode(),
                controller.backendStatus() == CapabilityEvaluator.BackendStatus.ACTIVE,
                controller.isVanillaSuppressionEffective(),
                FrameContext.isDiffCompareActive(controller.viewMode(), controller.config()),
                isTerrainReadyForTakeover(),
                wasVanillaCompileShortCircuited,
                controller::rebuildSections);
        if (!wasVanillaCompileShortCircuited && (prevShortCircuited || hadShortCircuitedBefore)) {
            lastVanillaRedrawFrameIndex = frameIndex;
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
            logDispatchUnavailableOnce(mode, viewportWidth, viewportHeight, vkDevice != null, false);
            return;
        }
        loggedDispatchUnavailableWarning = false;

        CompiledPipelineBundle bundle = resolveCompiledBundle(mode);
        if (bundle == null) {
            return;
        }

        ensureGpuSessionReadyForFrame(vkDevice, bundle);
        ensureFrame0SectionsDrained();

        Minecraft mc = safeMinecraft();
        RenderTarget mainTarget =
                (mc != null && mc.gameRenderer != null) ? mc.gameRenderer.mainRenderTarget() : null;
        Consumer<RenderPass> vanillaSolidPrepassDrawer =
                shouldRunVanillaSolidPrepass(mode, frameContext.diffCompare(), preparedFrame)
                        ? preparedFrame::executeSolid
                        : null;
        gpuSession.executeWorldFrame(
                vkCmd, mc, mainTarget, controller.config(), frameContext, vanillaSolidPrepassDrawer);
        residentSections = gpuSession.residentSections();
        allocatedQuadSlots = gpuSession.allocatedQuadSlots();

        if (!initialTakeoverReady) {
            initialTakeoverReady = true;
            LOGGER.info("VoxelC immediate native takeover enabled on frame {} (resident={}).",
                    frameIndex, residentSections);
        }
    }

    private VkDevice resolveDispatchDevice(DebugViewMode mode, int viewportWidth, int viewportHeight) {
        long devHandle = backendPort.deviceHandle();
        long cmdHandle = backendPort.currentCommandBufferHandle();
        if (devHandle == 0L || cmdHandle == 0L) {
            logDispatchUnavailableOnce(mode, viewportWidth, viewportHeight, false, false);
            return null;
        }
        return unwrapVkDevice(backendPort);
    }

    private void logDispatchUnavailableOnce(
            DebugViewMode mode, int viewportWidth, int viewportHeight, boolean devOk, boolean cmdOk) {
        if (!loggedDispatchUnavailableWarning) {
            loggedDispatchUnavailableWarning = true;
            LOGGER.warn("VoxelC skipping active frame (mode={}, {}x{}): VkDevice=0x{} (unwrapped={}), VkCmd=0x{} (unwrapped={}).",
                    mode.name(), viewportWidth, viewportHeight,
                    Long.toHexString(backendPort.deviceHandle()), devOk,
                    Long.toHexString(backendPort.currentCommandBufferHandle()), cmdOk);
        }
    }

    private CompiledPipelineBundle resolveCompiledBundle(DebugViewMode mode) {
        CompiledPipelineBundle bundle = shaderManager.activeBundle();
        if (!bundle.isCompiled()) {
            if (!loggedUncompiledBundleWarning) {
                loggedUncompiledBundleWarning = true;
                LOGGER.warn("VoxelC skipping active frame (mode={}): bundle not compiled (passes={}).",
                        mode.name(), bundle.computeSpirv().size());
            }
            return null;
        }
        loggedUncompiledBundleWarning = false;
        return bundle;
    }

    private void ensureGpuSessionReadyForFrame(VkDevice vkDevice, CompiledPipelineBundle bundle) {
        boolean subgroupControl = lastCapabilityDecision != null && lastCapabilityDecision.subgroupSizeControl();
        boolean bindlessTextures = lastCapabilityDecision != null && lastCapabilityDecision.bindlessTextures();
        boolean samplerAnisotropy = backendPort.enabledFeatures().contains("samplerAnisotropy");
        boolean r32SfloatStorage = lastCapabilityDecision == null || lastCapabilityDecision.r32SfloatStorageImage();
        gpuSession.ensureReady(
                vkDevice, bundle, controller.config(), subgroupControl,
                lastMinSubgroupSize, lastMaxSubgroupSize, bindlessTextures, samplerAnisotropy, frameIndex,
                shaderManager.artifactCache(), shaderManager.resolvePipelineCacheKey(vkDevice),
                lastCompressionCapabilities);
        gpuSession.setDirectDepthStorageSupported(r32SfloatStorage);
    }

    private void ensureFrame0SectionsDrained() {
        if (!frameContext.sectionsDrainedThisFrame()) {
            updateCoordinatorCameraState(frameContext.cameraFrame());
            boolean uploaded = gpuSession.drainAndUploadSections(terrainCoordinator, currentUploadBudget(), frameContext);
            frameContext.markSectionsUploaded(uploaded);
            frameContext.markSectionsDrained();
        }
    }

    /**
     * Consumes the per-frame flag indicating Vanilla {@code executeSolid} already ran in VoxelC's prepass.
     *
     * @return {@code true} if Vanilla solid features were already executed in the prepass this frame
     */
    public boolean consumeVanillaSolidPrepassed() {
        return frameContext.consumeVanillaSolidPrepassed();
    }

    boolean shouldRunVanillaSolidPrepass(
            DebugViewMode mode,
            boolean diffCompare,
            FeatureRenderDispatcher.PreparedFrame preparedFrame) {
        if (diffCompare || !mode.isShaded() || preparedFrame == null
                || !isTerrainReadyForTakeover() || !controller.isVanillaSuppressionEffective()) {
            return false;
        }
        return dynamicCaptureSession.wasWorld3DCapturedThisFrame()
                ? dynamicCaptureSession.hasVanillaSolidFallback()
                : !preparedFrame.isEmpty();
    }

    void setTakeoverReadyForTest(int residentSectionsCount, boolean takeoverReady) {
        this.residentSections = Math.max(0, residentSectionsCount);
        this.initialTakeoverReady = takeoverReady;
    }

    // -------------------------------------------------------------------------
    // Stage 3 (Hand Sub-Frame)
    // -------------------------------------------------------------------------

    /** Opens Stream 2 capture for First-Person Hand rendering inside {@code renderItemInHand}. */
    public void beginFirstPersonHand(boolean suppressVanillaHand, boolean diffCompare) {
        if (closed || (!suppressVanillaHand && !diffCompare)
                || shaderManager.pipelineState() != ShaderPipelineManager.PipelineState.READY
                || !controller.viewMode().isEnabled()) {
            return;
        }
        dynamicCaptureSession.beginFirstPersonHand(
                gpuSession.registrySync(), frameIndex, suppressVanillaHand, controller.viewMode().isEnabled());
    }

    /** Closes First-Person Hand Stream 2 capture and dispatches the isolated hand GPU sub-frame. */
    public void endFirstPersonHand() {
        Stream2ConsumerPool.HandCaptureRange range = dynamicCaptureSession.finishHandIfActive();
        if (closed || range.quadCount() <= 0
                || shaderManager.pipelineState() != ShaderPipelineManager.PipelineState.READY
                || frameContext.windowIconified()
                || lastViewportWidth <= 0 || lastViewportHeight <= 0) {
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
                width, height, mode,
                FrameContext.isDiffCompareActive(mode, controller.config()),
                computeElapsedSeconds());
        frameContext.setAdaptiveParams(
                AdaptiveParameterSolver.solveActiveHeavyTileChunkQuads(lastHardwareSnapshot, width, height),
                cachedSolvedMicroMaxPixels,
                cachedSolvedMicroCutoutMaxPixels);
        frameContext.setHandQuadRange(range.quadOffset(), range.quadCount());
        if (!gpuSession.executeHandSubFrame(vkCmd, mainTarget, controller.config(), frameContext)) {
            frameContext.setHandQuadRange(0, 0);
        }
    }

    // -------------------------------------------------------------------------
    // Stage 4 (Telemetry & Cleanup)
    // -------------------------------------------------------------------------

    /**
     * Stage 4 exit hook at {@code GameRenderer.renderLevel} RETURN: publishes frame telemetry when
     * Stage 2 executed, fail-safe aborts any unclosed Stream 2 capture, and resets per-frame flags
     * on {@link FrameContext}.
     */
    public void onEndWorldRender() {
        if (!closed && frameContext.isStage2Executed()) {
            DebugViewMode activeMode = frameContext.activeMode();
            int viewportWidth = frameContext.viewportWidth();
            int viewportHeight = frameContext.viewportHeight();
            int dispatchedSlotBound = activeMode.isEnabled()
                    ? gpuSession.lastDispatchedSectionSlots() : residentSections;
            int dynamicQuadCount = activeMode.isEnabled() ? frameContext.dynamicQuadCount() : 0;
            int handQuadCount = activeMode.isEnabled() ? frameContext.handQuadCount() : 0;
            gpuSession.telemetry().publishIfAttached(
                    frameContext.frameIndex(), activeMode,
                    frameContext.frameIntervalMs(), frameContext.cpuTotalMs(),
                    viewportWidth, viewportHeight, residentSections, dispatchedSlotBound,
                    AdaptiveParameterSolver.resolveSnapshotForViewport(
                            lastHardwareSnapshot, viewportWidth, viewportHeight),
                    dynamicQuadCount, handQuadCount);
        }
        dynamicCaptureSession.endFrameOrAbort();
        frameContext.endFrame();
        if (!closed && (frameIndex & 63L) == 0L) {
            vclodDiskCache.scheduleDueFlushesAsync(nanoTimeSupplier.getAsLong());
        }
    }

    // -------------------------------------------------------------------------
    // Capability Probing, Async Shaders & Cold Lifecycle Helpers
    // -------------------------------------------------------------------------

    /** Probes Vulkan backend capabilities once and updates {@link VoxelCControlController} status. */
    public CapabilityEvaluator.CapabilityDecision probeBackendCapabilities() {
        capabilityProbed = true;
        CapabilityEvaluator.CapabilityDecision decision;
        AdaptiveParameterSolver.SolvedParameters solvedBaseline = null;
        if (backendPort instanceof RenderpearlVulkanBackendPort renderpearlPort) {
            RenderpearlVulkanBackendPort.ProbeResult probe = renderpearlPort.probeIfNeeded(true);
            decision = probe.decision();
            lastHardwareSnapshot = probe.hardwareSnapshot();
            lastMinSubgroupSize = probe.minSubgroupSize();
            lastMaxSubgroupSize = probe.maxSubgroupSize();
            lastMaxSamplerAnisotropy = probe.maxSamplerAnisotropy();
            lastCompressionCapabilities = probe.compressionCapabilities();
            solvedBaseline = probe.solvedParameters().orElse(null);
        } else {
            decision = RenderpearlVulkanBackendPort.evaluateFallbackCapabilities(backendPort);
            lastHardwareSnapshot = HardwareSnapshot.UNKNOWN;
            lastMinSubgroupSize = 32;
            lastMaxSubgroupSize = 32;
            lastMaxSamplerAnisotropy = backendPort.enabledFeatures().contains("samplerAnisotropy") ? 16 : 1;
            lastCompressionCapabilities = GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED;
        }
        lastCapabilityDecision = decision;
        controller.setBackendStatus(decision.status(), decision.reason());
        if (decision.isActive()) {
            controller.setHardwareSnapshot(lastHardwareSnapshot);
            applyProbedHardwareLimits();
            if (solvedBaseline != null) {
                controller.applyAutoBaseline(solvedBaseline);
            }
            LOGGER.info(
                    "VoxelC Vulkan backend ACTIVE (device=0x{}, sharedInt64Atomics={}, bindless={}, subgroupSizeControl={}).",
                    Long.toHexString(backendPort.deviceHandle()),
                    decision.shaderSharedInt64Atomics(),
                    decision.bindlessTextures(),
                    decision.subgroupSizeControl());
        } else {
            LOGGER.error(
                    "VoxelC backend unavailable: status={} reason='{}' (vulkanActive={}, int64Atomics={}).",
                    decision.status().name(),
                    decision.reason(),
                    backendPort.isVulkanBackendActive(),
                    backendPort.isBufferInt64AtomicsEnabled());
        }
        return decision;
    }

    private void applyProbedHardwareLimits() {
        controller.setHardwareLimits(new VulkanCapabilityClamp.HardwareLimits(
                lastMaxSamplerAnisotropy,
                ConfigKey.MAX_RESIDENT_SECTIONS.maxBits(),
                FrameUniformsLayout.MAX_RASTER_QUADS,
                ConfigKey.QUAD_ARENA_CAPACITY_SLOTS.maxBits(),
                Runtime.getRuntime().availableProcessors()));
    }

    private float updateAngularVelocityDegPerSec(
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame, double dtSec) {
        if (camFrame == null) {
            return 0.0f;
        }
        float fx = camFrame.forwardX();
        float fy = camFrame.forwardY();
        float fz = camFrame.forwardZ();
        float lenSq = fx * fx + fy * fy + fz * fz;
        if (lenSq <= 1e-8f) {
            return 0.0f;
        }
        float inv = (float) (1.0 / Math.sqrt(lenSq));
        fx *= inv;
        fy *= inv;
        fz *= inv;
        float omega = 0.0f;
        if (hasPrevCamFwd && dtSec > 1e-4) {
            double dot = Math.clamp(fx * prevCamFwdX + fy * prevCamFwdY + fz * prevCamFwdZ, -1.0, 1.0);
            double angleDeg = Math.toDegrees(Math.acos(dot));
            omega = (float) (angleDeg / Math.max(dtSec, 1.0 / 240.0));
        }
        prevCamFwdX = fx;
        prevCamFwdY = fy;
        prevCamFwdZ = fz;
        hasPrevCamFwd = true;
        return omega;
    }

    /** Pre-warms Slang shader compilation on client tick once Renderpearl's Vulkan device is active. */
    public void prewarmShadersWhenBackendReady() {
        if (closed
                || shaderManager.pipelineState() != ShaderPipelineManager.PipelineState.UNINITIALIZED
                || !backendPort.isVulkanBackendActive()) {
            return;
        }
        if (!capabilityProbed) {
            CapabilityEvaluator.CapabilityDecision decision = probeBackendCapabilities();
            if (!decision.isActive()) {
                return;
            }
        }
        if (controller.backendStatus() == CapabilityEvaluator.BackendStatus.ACTIVE) {
            triggerAsyncShaderCompile();
        }
    }

    /** Triggers asynchronous compilation of all compute passes + {@code resolve.slang}. */
    public CompletableFuture<Void> triggerAsyncShaderCompile() {
        if (closed) {
            return CompletableFuture.completedFuture(null);
        }
        return shaderManager.triggerAsyncShaderCompile(this::buildCompileRequestContext);
    }

    /** Queues an asynchronous shader reload for the next active frame (used by F9). */
    public boolean queueShaderReload() {
        return !closed && shaderManager.queueShaderReload();
    }

    /** Returns {@code true} when pool utilization has cleared below pressure low-water for general readmission. */
    static boolean allowGeneralPressureReadmission(double maxArenaUtil) {
        return maxArenaUtil < dev.voxelc.core.arena.VmaRegionArena.PRESSURE_LOW_WATER;
    }

    /** Returns {@code true} when visible in-frustum live pressure-evicted sections may be readmitted. */
    static boolean allowNearPressureReadmission(double maxArenaUtil, int inRangeDirtyCount) {
        return allowGeneralPressureReadmission(maxArenaUtil)
                || (maxArenaUtil < dev.voxelc.core.arena.VmaRegionArena.PRESSURE_HIGH_WATER
                        && inRangeDirtyCount <= 128);
    }

    /** Caps readmission cooldown to {@code <= 15} frames across backoff shifts ({@code FM-3}). */
    static int computeReadmitCooldownFrames(int backoffShift) {
        return Math.min(15, 4 << Math.clamp(backoffShift, 0, 3));
    }

    /** Resets readmission cooldown immediately when turning ({@code omega >= 30 deg/s}), else decrements by 1. */
    static int decayReadmitCooldown(int cooldownFrames, float omegaDegPerSec) {
        if (omegaDegPerSec >= 30.0f) {
            return 0;
        }
        return Math.max(0, cooldownFrames - 1);
    }

    /** Exempts in-frustum {@code LOD 0} readmission from active {@code readmitCooldownFrames}. */
    static boolean allowInFrustumLod0Readmit(
            int cooldownFrames, double maxArenaUtil, int inRangeDirtyCount) {
        if (cooldownFrames <= 0) {
            return allowNearPressureReadmission(maxArenaUtil, inRangeDirtyCount);
        }
        return maxArenaUtil < dev.voxelc.core.arena.VmaRegionArena.PRESSURE_HIGH_WATER
                && inRangeDirtyCount <= 128;
    }

    /** Clamps out-of-frustum fallback readmission to the 12-chunk near rotational guard. */
    static int outOfFrustumGuardRadius(int liveRdChunks) {
        return Math.min(Math.max(2, liveRdChunks), 12);
    }

    /** Permits unbounded out-of-frustum readmission only with ample pool headroom ({@code < 65%}). */
    static boolean allowFarOutOfFrustumReadmit(double maxArenaUtil) {
        return maxArenaUtil < 0.65;
    }

    /** Returns how many short-circuited vanilla sections are still awaiting paced redraw. */
    public int pendingShortCircuitedVanillaSections() {
        return sectionCompileHooks.shortCircuitedSectionCount();
    }

    /** Returns the most recent frame index on which vanilla redraw/rebuild was triggered. */
    public long lastVanillaRedrawFrameIndex() {
        return lastVanillaRedrawFrameIndex;
    }

    /** Evicts GPU arena and compile-hook tracking for an unloaded chunk column. */
    public void onChunkColumnEvicted(int chunkX, int chunkZ) {
        horizonStreamer.onHorizonColumnHardEvicted(chunkX, chunkZ);
        streamDriver.onChunkUnload(chunkX, chunkZ);
        gpuSession.evictChunkColumn(chunkX, chunkZ);
        sectionCompileHooks.onChunkColumnUnload(chunkX, chunkZ);
        residentSections = gpuSession.residentSections();
        LOGGER.debug("VoxelC chunk unloaded: ({}, {}).", chunkX, chunkZ);
    }

    /** Transitions an unloading live chunk into the {@code .vclod} horizon or delegates to {@code hardEvictor}. */
    private final VclodHorizonStreamer.ResidentSectionPredicate horizonResidentPredicate =
            new VclodHorizonStreamer.ResidentSectionPredicate() {
                @Override
                public boolean isResident(int sx, int sy, int sz) {
                    return gpuSession.findResidentSectionSlot(sx, sy, sz) >= 0;
                }

                @Override
                public int residentLod(int sx, int sy, int sz) {
                    return gpuSession.residentSectionLod(sx, sy, sz);
                }
            };

    public void onLiveChunkUnloading(
            ClientLevel level, LevelChunk chunk, VclodHorizonStreamer.HardColumnEvictor hardEvictor) {
        Minecraft mc = safeMinecraft();
        RenderpearlCameraExtractor.CapturedCameraFrame cam = frameContext.cameraFrame();
        double camX = (mc != null && mc.player != null) ? mc.player.getX()
                : (cam != null ? cam.camPosX() : (chunk.getPos().x() * 16.0));
        double camY = (mc != null && mc.player != null) ? mc.player.getEyeY()
                : (cam != null ? cam.camPosY() : 128.0);
        double camZ = (mc != null && mc.player != null) ? mc.player.getZ()
                : (cam != null ? cam.camPosZ() : (chunk.getPos().z() * 16.0));
        boolean horizonEnabled = controller.viewMode().isEnabled()
                && !FrameContext.isDiffCompareActive(controller.viewMode(), controller.config());
        // When RadialHorizonQuadtreeStreamer owns a PERSISTED pyramid_v5 region AND this column is
        // either cold-persisted or already cached in RAM, skip redundant legacy snapshot capture on unload;
        // unpersisted sibling quadrants or columns shed by LANE_CODEC fall through for seamless rescue!
        if (horizonEnabled && chunk != null
                && shouldSkipLegacyUnloadCapture(vclodDiskCache, chunk.getPos().x(), chunk.getPos().z())) {
            int cx = chunk.getPos().x();
            int cz = chunk.getPos().z();
            terrainCoordinator.onChunkUnload(cx, cz);
            sectionCompileHooks.onChunkColumnUnload(cx, cz);
            streamDriver.onChunkUnload(cx, cz);
            gpuSession.onRadialLiveChunkUnloaded(cx, cz);
            residentSections = gpuSession.residentSections();
            return;
        }
        int activeMaxLod = gpuSession.clipmapLodManager().policyTable().clampActiveLod(
                controller.config().getInt(ConfigKey.CLIPMAP_MAX_LOD));
        int effectiveUnloadMaxLod = vclodDiskCache.hasAnyKnownPyramidPages()
                ? Math.min(1, activeMaxLod)
                : activeMaxLod;
        double r1Chunks = Math.max(16.0, gpuSession.clipmapLodManager().ringOuterRadiusBlocks(1) / 16.0);
        int unloadHorizonCap = vclodDiskCache.hasAnyKnownPyramidPages()
                ? (int) Math.ceil(r1Chunks)
                : dev.voxelc.core.lod.LodParameterSolver.effectiveHorizonDistanceChunks(controller.config());
        horizonStreamer.onLiveChunkUnloading(
                level, chunk, horizonEnabled, camX, camY, camZ,
                unloadHorizonCap,
                effectiveUnloadMaxLod,
                gpuSession.clipmapLodManager(), streamDriver, terrainCoordinator, sectionCompileHooks,
                horizonResidentPredicate,
                assetContext, vclodDiskCache, hardEvictor);
        if (chunk != null) {
            gpuSession.onRadialLiveChunkUnloaded(chunk.getPos().x(), chunk.getPos().z());
        }
        residentSections = gpuSession.residentSections();
    }

    /**
     * Returns {@code true} iff {@code (chunkX, chunkZ)} is safely backed by a persisted {@code pyramid_v5}
     * region (cold on disk, or warm in RAM with this exact column already cached), allowing unload to
     * skip legacy snapshot capture without stranding partial-page or {@code LANE_CODEC}-shed columns.
     */
    static boolean shouldSkipLegacyUnloadCapture(VclodRegionDiskCache diskCache, int chunkX, int chunkZ) {
        if (diskCache == null || !diskCache.hasAnyKnownPyramidPages()) {
            return false;
        }
        int px = dev.voxelc.core.lod.VclodV5Codec.pageCoordFromChunk(chunkX);
        int pz = dev.voxelc.core.lod.VclodV5Codec.pageCoordFromChunk(chunkZ);
        if (!diskCache.hasPersistedPyramidPage(px, pz)) {
            return false;
        }
        int rx = chunkX >> VclodRegionDiskCache.REGION_SHIFT;
        int rz = chunkZ >> VclodRegionDiskCache.REGION_SHIFT;
        if (!diskCache.hasPersistedRegion(rx, rz)) {
            return false;
        }
        return !diskCache.isRegionLoadedInRam(rx, rz) || diskCache.hasLoadedColumnData(chunkX, chunkZ);
    }

    /**
     * Resets GPU arena, section compile tracking, and takeover flags during resource reload or
     * world unload (invoked by {@code ClientLifecycleBus} after Participant #1 advances epoch).
     */
    public void resetGpuAndVisibility(boolean worldUnloaded) {
        if (worldUnloaded) {
            vclodDiskCache.flushAllAsync();
        }
        spyglassZoomTracker.reset();
        horizonStreamer.onWorldReset();
        streamDriver.onWorldReset();
        gpuSession.resetWorld();
        sectionCompileHooks.clearShortCircuitedSections();
        residentSections = 0;
        allocatedQuadSlots = 0;
        if (worldUnloaded) {
            frameContext.resetWorld();
            hasPrevCamFwd = false;
            initialTakeoverReady = false;
            wasVanillaCompileShortCircuited = false;
            sectionCompileHooks.setVanillaCompileShortCircuited(false);
        } else {
            syncVclodMaterialPalette();
            controller.rebuildSections();
        }
    }

    private void syncVclodMaterialPalette() {
        var mats = assetContext.blockMaterials();
        vclodDiskCache.setMaterialPaletteAdapter(
                mats.computeResourcePackHash() ^ dev.voxelc.core.lod.VclodCodec.MACRO_GEOMETRY_ABI_SALT,
                mats::stableKeyForMaterialId,
                mats::resolveMaterialIdByStableKey);
        vclodDiskCache.setMaterialUvLookup(
                (matId, outUv4) -> dev.voxelc.adapter.world.CowSectionStreamDriver.resolveMaterialAtlasUv(
                        mats, matId, outUv4));
    }

    private void onResourceReloadFallback(long atlasViewHandle, long atlasSamplerHandle) {
        long nextEpoch = terrainCoordinator.onWorldSwitch();
        dynamicCaptureSession.endFrameOrAbort();
        dynamicCaptureSession.invalidateCache();
        gpuSession.registrySync().resetDynamicQuadRing();
        TierATextureCoordinator tierACoord = this.tierATextureCoordinator;
        if (tierACoord != null) {
            tierACoord.resetGpuStateForRegistryClear(frameIndex);
        }
        gpuSession.registrySync().clearOnResourceReload(frameIndex, atlasViewHandle, atlasSamplerHandle);
        assetContext.reload(null, gpuSession.registrySync().macroMaskRegistry());
        skyAndCloudExtractor.invalidateTextureSlots();
        resetGpuAndVisibility(false);
        LOGGER.info(
                "VoxelC block atlas reloaded (fallback); cleared GPU arena, advanced terrain worldEpoch to {}, and requested section rebuild.",
                nextEpoch);
    }

    /** Builds a live {@link CompactF3HudFormatter.CompactHudSnapshot}. */
    public CompactF3HudFormatter.CompactHudSnapshot buildCompactHudSnapshot() {
        String effectiveError = !shaderManager.lastError().isBlank()
                ? shaderManager.lastError()
                : controller.failureReason();
        int realMaxResidentSections = gpuSession.isArenaReady()
                ? gpuSession.maxResidentSections()
                : controller.config().getInt(ConfigKey.MAX_RESIDENT_SECTIONS);
        return new CompactF3HudFormatter.CompactHudSnapshot(
                controller.backendStatus(),
                controller.viewMode(),
                controller.isVanillaSuppressionEffective(),
                lastFrameIntervalMs,
                gpuSession.telemetry().gpuTotalMs(),
                lastCpuTotalMs,
                residentSections,
                realMaxResidentSections,
                allocatedQuadSlots,
                gpuSession.voxelPoolUtilizationPct(),
                gpuSession.generalPoolUtilizationPct(),
                gpuSession.lightGridPoolUtilizationPct(),
                gpuSession.isArenaAdmissionPaused(),
                shaderManager.pipelineState().name(),
                effectiveError);
    }

    /** Builds a {@link FrameTelemetryRecord} for one frame (exposed for unit tests). */
    FrameTelemetryRecord buildTelemetryRecord(
            DebugViewMode mode, double frameIntervalMs, double cpuMs, int viewportWidth, int viewportHeight,
            int residentSectionsValue, long stagingUploadBytes, int pcieCopyCount,
            int pcieReadbackCopyCount, long pcieReadbackBytes) {
        HardwareSnapshot liveHw = AdaptiveParameterSolver.resolveSnapshotForViewport(
                lastHardwareSnapshot, viewportWidth, viewportHeight);
        int dispatchedSlotBound = mode.isEnabled()
                ? gpuSession.lastDispatchedSectionSlots() : residentSectionsValue;
        return gpuSession.telemetry().buildTelemetryRecord(
                frameIndex, mode, frameIntervalMs, cpuMs, viewportWidth, viewportHeight,
                residentSectionsValue, dispatchedSlotBound, stagingUploadBytes,
                pcieCopyCount, pcieReadbackCopyCount, pcieReadbackBytes, liveHw,
                frameContext.dynamicQuadCount(), frameContext.handQuadCount());
    }

    private int currentUploadBudget() {
        return initialTakeoverReady
                ? Math.max(controller.config().getInt(ConfigKey.MAX_UPLOADS_PER_FRAME), 64)
                : TerrainCoordinator.MAX_PENDING_UPLOADS;
    }

    private void updateCoordinatorCameraState(RenderpearlCameraExtractor.CapturedCameraFrame camFrame) {
        if (camFrame != null) {
            int maxFrustum = Math.max(
                    controller.config().getInt(ConfigKey.MAX_FRUSTUM_DISTANCE),
                    dev.voxelc.core.lod.LodParameterSolver.effectiveHorizonDistanceChunks(controller.config()));
            terrainCoordinator.updateCameraState(
                    Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16),
                    Math.floorDiv((int) Math.floor(camFrame.camPosY()), 16),
                    Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16),
                    camFrame.forwardX(), camFrame.forwardY(), camFrame.forwardZ(),
                    maxFrustum + 2);
        }
    }

    private float computeElapsedSeconds() {
        double live = Math.max(0.0, (nanoTimeSupplier.getAsLong() - startNanos) / 1_000_000_000.0);
        DoubleUnaryOperator filter = elapsedSecondsFilter;
        return (float) (filter != null ? filter.applyAsDouble(live) : live);
    }

    private void ensureSolvedMicroThresholdsCached(int viewportWidth, int viewportHeight) {
        HardwareSnapshot hw = lastHardwareSnapshot;
        if (viewportWidth == cachedSolvedViewportWidth
                && viewportHeight == cachedSolvedViewportHeight
                && hw == cachedSolvedHardware) {
            return;
        }
        int[] solved = AdaptiveParameterSolver.solveActiveMicroThresholds(hw, viewportWidth, viewportHeight);
        cachedSolvedViewportWidth = viewportWidth;
        cachedSolvedViewportHeight = viewportHeight;
        cachedSolvedHardware = hw;
        cachedSolvedMicroMaxPixels = solved[0];
        cachedSolvedMicroCutoutMaxPixels = solved[1];
    }

    private ShaderPipelineManager.CompileRequestContext buildCompileRequestContext() {
        HardwareSnapshot compileSnapshot = AdaptiveParameterSolver.resolveSnapshotForViewport(
                lastHardwareSnapshot, lastViewportWidth, lastViewportHeight);
        BackendProfile resolvedProfile = lastCapabilityDecision != null
                ? lastCapabilityDecision.backendProfile()
                : BackendProfile.BASELINE_SSBO;
        if (lastCapabilityDecision != null
                && resolvedProfile.usesSamplerFilterMinmax()
                && !lastCapabilityDecision.samplerFilterMinmax()) {
            resolvedProfile = BackendProfile.BASELINE_SSBO;
        }
        boolean subgroupControl = lastCapabilityDecision != null && lastCapabilityDecision.subgroupSizeControl();
        boolean bindlessTextures = lastCapabilityDecision != null && lastCapabilityDecision.bindlessTextures();
        return new ShaderPipelineManager.CompileRequestContext(
                compileSnapshot,
                resolvedProfile,
                backendPort.deviceHandle(),
                gpuSession::bindlessLayoutHandle,
                subgroupControl,
                bindlessTextures,
                lastMinSubgroupSize,
                lastMaxSubgroupSize);
    }

    private double sampleWallIntervalMs(long nowNanos) {
        if (lastFrameNanos < 0L) {
            lastFrameNanos = nowNanos;
            return 0.0;
        }
        double intervalMs = (nowNanos - lastFrameNanos) / 1_000_000.0;
        lastFrameNanos = nowNanos;
        return (!Double.isFinite(intervalMs)
                        || intervalMs <= 0.0
                        || intervalMs > MAX_FRAME_INTERVAL_MS)
                ? 0.0
                : intervalMs;
    }

    private void logInactiveStatusIfNeeded(
            DebugViewMode activeMode, CapabilityEvaluator.BackendStatus status, String reason) {
        if (!loggedInactiveWarning) {
            loggedInactiveWarning = true;
            LOGGER.warn("VoxelC viewMode={} cannot render because backend status is {} ({}).",
                    activeMode.name(), status.name(), reason);
        }
    }

    private void recordFailure(Throwable error) {
        dynamicCaptureSession.endFrameOrAbort();
        frameContext.consumeVanillaSolidPrepassed();
        shaderManager.recordFailure(error, controller::onFrameThrowable);
    }

    private static VkDevice unwrapVkDevice(HostGraphicsPort backendPort) {
        VkDevice vkDevice = backendPort instanceof VulkanHostGraphicsPort vkPort
                ? vkPort.vkDevice()
                : RenderpearlVulkanBackendPort.tryUnwrapVkDevice();
        return vkDevice != null ? vkDevice : RenderpearlVulkanBackendPort.tryUnwrapVkDevice();
    }

    private static VkCommandBuffer unwrapVkCommandBuffer(HostGraphicsPort backendPort) {
        VkCommandBuffer vkCmd = backendPort instanceof VulkanHostGraphicsPort vkPort
                ? vkPort.currentVkCommandBuffer()
                : RenderpearlVulkanBackendPort.tryUnwrapCommandBuffer();
        return vkCmd != null ? vkCmd : RenderpearlVulkanBackendPort.tryUnwrapCommandBuffer();
    }

    private static Path resolveVclodCacheDir() {
        Minecraft mc = safeMinecraft();
        Path base = (mc != null && mc.gameDirectory != null)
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
            wasVanillaCompileShortCircuited = false;
            sectionCompileHooks.setVanillaCompileShortCircuited(false);
            sectionCompileHooks.clearShortCircuitedSections();
            dynamicCaptureSession.reset();
            frameContext.resetWorld();
            // Stop background worker producers & flush disk cache BEFORE destroying Vulkan/VMA state.
            terrainCoordinator.close();
            shaderManager.close();
            vclodDiskCache.close();
            gpuSession.close();
            LOGGER.info("VoxelC client frame pipeline closed cleanly.");
        }
    }
}
