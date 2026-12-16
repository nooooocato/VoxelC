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
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.adapter.texture.TierATextureCoordinator;
import dev.voxelc.adapter.world.CowSectionStreamDriver;
import dev.voxelc.adapter.world.LiveColumnArchivePolicy;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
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
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.lod.HorizonBeaconStream2Emitter;
import dev.voxelc.lod.LodParameterSolver;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
import dev.voxelc.core.streaming.StreamingFreezeState;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.runtime.VulkanHostGraphicsPort;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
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
    /** Callback used when a chunk unloads completely outside the active Clipmap horizon. */
    @FunctionalInterface
    public interface HardColumnEvictor {
        void evict(int chunkX, int chunkZ);
    }

    private final FrameContext frameContext = new FrameContext();
    private final CowSectionStreamDriver streamDriver = new CowSectionStreamDriver();
    private final float[] clipmapRingRadiiScratch = new float[LodParameterSolver.CLIPMAP_CASCADE_COUNT];
    private final SpyglassZoomTracker spyglassZoomTracker = new SpyglassZoomTracker();
    private final BlockPos.MutableBlockPos roofProbePos = new BlockPos.MutableBlockPos();
    private int lastRoofProbeBx = Integer.MIN_VALUE;
    private int lastRoofProbeBy = Integer.MIN_VALUE;
    private int lastRoofProbeBz = Integer.MIN_VALUE;
    private boolean cachedUnderSolidRoof;
    private final ClipmapViewportDebouncer viewportDebouncer = new ClipmapViewportDebouncer();
    private final BackendCapabilityState capabilityState;
    private final VclodRegionDiskCache vclodDiskCache;
    private final long startNanos;

    private volatile TierATextureCoordinator tierATextureCoordinator;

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

    private long frameIndex;
    private long lastUnfreezeReconcileFrame = Long.MIN_VALUE;
    private long lastObservedUploadFailCount;
    private int readmitCooldownFrames;
    private int uploadFailBackoffShift;
    private float prevCamFwdX;
    private float prevCamFwdY;
    private float prevCamFwdZ;
    private boolean hasPrevCamFwd;
    private volatile Runnable fallbackReloadHandler;
    private volatile DoubleUnaryOperator elapsedSecondsFilter;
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
        this.capabilityState = new BackendCapabilityState(this.controller, this.backendPort);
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
        this.vclodDiskCache = new VclodRegionDiskCache(resolveVclodCacheDir(), Lz4BlockCompressor.fast());
        syncVclodMaterialPalette();
        this.streamDriver.scheduler().setLodRingSelector((horizDist, dist3d, curLod) -> {
            double d = this.cachedUnderSolidRoof ? Math.max(0.0, dist3d) : horizDist;
            int maxLod = this.gpuSession.activeMaxLod();
            int base = LodParameterSolver.selectBaseLod(d, this.clipmapRingRadiiScratch, maxLod);
            if (curLod >= 0 && curLod <= maxLod && base != curLod) {
                double hyst = LodParameterSolver.HYSTERESIS_BLOCKS;
                if (base > curLod && d <= this.clipmapRingRadiiScratch[curLod] + hyst) {
                    return curLod;
                }
                if (base < curLod && curLod > 0 && d >= Math.max(0.0, this.clipmapRingRadiiScratch[curLod - 1] - hyst)) {
                    return curLod;
                }
            }
            return this.gpuSession.lodPolicyTable().clampActiveLod(base);
        });
        this.streamDriver.scheduler().setColumnLod1BackedPredicate((cx, cz) -> {
            int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
            int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
            if (this.vclodDiskCache.hasLoadedColumnLod1Data(cx, cz)) {
                return true;
            }
            if (this.vclodDiskCache.hasPersistedRegion(rx, rz)
                    && !this.vclodDiskCache.isRegionLoadedInRam(rx, rz)) {
                this.vclodDiskCache.requestAsyncLod1RegionLoad(rx, rz);
                return true;
            }
            return false;
        });
        this.streamDriver.setVclodDiskCache(this.vclodDiskCache);
        this.streamDriver.setResidentSectionPredicate((sx, sy, sz) -> gpuSession.findResidentSectionSlot(sx, sy, sz) >= 0);
        this.gpuSession.setPipelineSwapObserver(this.shaderManager::notifyGpuPipelineSwapped);
        this.terrainCoordinator.setSectionDropListener(this.streamDriver::onSectionDropped);
        this.gpuSession.setLiveChunkLoadedChecker((cx, cz) -> {
            Minecraft mc = safeMinecraft();
            return mc != null && mc.level != null
                    && mc.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null;
        });
        this.gpuSession.setStreamingOutcomeListeners(
                this.streamDriver::onSectionUploadOutcome,
                this::onArenaSectionEvicted);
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

    /** Returns the {@code .vclod} LZ4 region disk cache with 4-layer SSD wear protection. */
    public VclodRegionDiskCache vclodDiskCache() { return vclodDiskCache; }

    /** Switches the active {@code .vclod} cache subdirectory to isolate worlds and dimensions. */
    public void switchVclodWorldScope(String worldScopeId) {
        if (!closed) {
            vclodDiskCache.switchWorldScope(worldScopeId);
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
     * Returns whether near-ring ({@code <= R_1}) horizon tiles or cold disk loads are still settling.
     *
     * @return {@code true} if near-ring horizon work is still pending
     */
    public boolean isHorizonNearPending() {
        if (vclodDiskCache.hasPendingAsyncLoads()) {
            return true;
        }
        double horizonPoolUtil = gpuSession.maxHorizonArenaPoolUtilization();
        int dirtyCount = streamDriver.scheduler().inRangeDirtyCount();
        int pressureEvictedCount = streamDriver.scheduler().residency().pressureEvictedCount();
        return isHorizonNearPending(
                FrameContext.isDiffCompareActive(controller.viewMode(), controller.config()),
                gpuSession.isArenaAdmissionPaused(),
                gpuSession.isHorizonAdmissionPaused(),
                horizonPoolUtil,
                dirtyCount,
                pressureEvictedCount,
                gpuSession.isHorizonSettling() || terrainCoordinator.queuedCodecTaskCount() > 0);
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
                || vclodDiskCache.hasPendingAsyncLoads();
    }

    /**
     * Returns whether {@code nodeKey} lies within Chebyshev radius {@code radiusChunks} of camera.
     */
    static boolean isNearLiveColumnKey(long nodeKey, int camSecX, int camSecZ, int radiusChunks) {
        int sx = PackedNodeKey.originSectionX(nodeKey);
        int sz = PackedNodeKey.originSectionZ(nodeKey);
        return Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)) <= radiusChunks;
    }

    static final double HORIZON_NEAR_SEAM_LIMIT = 0.82;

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
        long stage1StartNanos = nanoTimeSupplier.getAsLong();
        boolean stage1FrameInitialized = false;
        try {
            boolean vulkanActive = isVulkanBackendActiveSafe();
            // Stage 0: Frame Boundary Guard — atlas handle diff check ONLY here, NEVER mid-frame.
            if (vulkanActive) {
                checkBlockAtlasAtFrameBoundary();
            }

            // Stage 1: Ingest & Prepare.
            frameIndex++;
            DebugViewMode activeMode = controller.viewMode();
            boolean diffCompare = FrameContext.isDiffCompareActive(activeMode, controller.config());
            float elapsedSeconds = computeElapsedSeconds();

            TierATextureCoordinator tierACoord = this.tierATextureCoordinator;
            if (vulkanActive && tierACoord != null) {
                int promoted = tierACoord.drainAndPromoteAtStage0(
                        frameIndex, 64,
                        assetContext.blockMaterials(),
                        gpuSession.registrySync().macroMaskRegistry(),
                        gpuSession.registrySync().dynamicAnimRegistry());
                if (promoted > 0) {
                    vclodDiskCache.invalidateMaterialUvEpoch();
                }
                tierACoord.advanceAnimations(elapsedSeconds, gpuSession.registrySync().dynamicAnimRegistry());
            }

            var freezeState = controller.streamingFreezeState();
            boolean streamingFrozen = freezeState.isFrozen();
            frameContext.beginFrame(
                    frameIndex, viewportWidth, viewportHeight, windowIconified,
                    activeMode, diffCompare, controller.effectiveRenderDebugFilter(activeMode), elapsedSeconds);
            stage1FrameInitialized = true;
            frameContext.setStreamingFreeze(
                    streamingFrozen, freezeState.originX(), freezeState.originY(), freezeState.originZ());
            frameContext.markStage1Prepared();

            RenderpearlCameraExtractor.CapturedCameraFrame camFrame = cameraExtractor.extractFrameState(
                    cameraRenderState, fogColor, frameContext.levelProjectionOrNull(), viewportWidth, viewportHeight);
            frameContext.setCameraFrame(camFrame);

            SkyAndCloudExtractor.CapturedSkyCloudState skyState =
                    skyAndCloudExtractor.extractFrameState(levelRenderState, cameraRenderState, renderSky);
            frameContext.setSkyCloudState(skyState);

            gpuSession.beginTransferFrame();

            if (activeMode.isEnabled() && vulkanActive) {
                updateCoordinatorCameraState(camFrame);
                if (!streamingFrozen && freezeState.consumeReconcilePending()) {
                    reconcileStreamingAfterUnfreeze(freezeState);
                }
                double dtSec = Double.isFinite(lastFrameIntervalMs) && lastFrameIntervalMs > 0.0
                        ? (lastFrameIntervalMs * 0.001) : (1.0 / 60.0);
                float omegaDegPerSec = updateAngularVelocityDegPerSec(camFrame, dtSec);
                frameContext.setAngularVelocityDegPerSec(omegaDegPerSec);
                if (gpuSession.isArenaReady()) {
                    gpuSession.drainDeferredArenaFrees(frameIndex);
                }
                if (gpuSession.isArenaReady() && !streamingFrozen) {
                    handleArenaPressureRecovery(camFrame, omegaDegPerSec);
                }
                Minecraft mc = safeMinecraft();
                if (mc != null && mc.level != null && camFrame != null) {
                    pumpWorldStreamingStage1(
                            mc, camFrame, dtSec, omegaDegPerSec,
                            viewportWidth, viewportHeight, diffCompare, streamingFrozen, freezeState);
                } else if (gpuSession.isArenaReady() && !streamingFrozen) {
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
            emitHorizonBeaconBeams(camFrame, clipmapRingRadiiScratch[0]);
        } finally {
            if (stage1FrameInitialized) {
                frameContext.setStage1CpuNanos(nanoTimeSupplier.getAsLong() - stage1StartNanos);
            }
        }
    }

    private final List<VclodV5Codec.PageBeacon> horizonBeaconsScratch =
            new ArrayList<>(64);
    private final float[] whiteBeamUvScratch = new float[]{0.5f, 0.5f, 0.5f, 0.5f};

    private void emitHorizonBeaconBeams(
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            double liveRadiusBlocks) {
        if (camFrame == null || dynamicCaptureSession.state() != DynamicFrameCaptureSession.State.WORLD_3D
                || FrameContext.isDiffCompareActive(controller.viewMode(), controller.config())) {
            return;
        }
        vclodDiskCache.collectActivePageBeacons(
                horizonBeaconsScratch, HorizonBeaconStream2Emitter.MAX_FRAME_BEAM_QUADS);
        if (horizonBeaconsScratch.isEmpty()) {
            return;
        }
        float whiteU = 0.5f;
        float whiteV = 0.5f;
        var mats = assetContext.blockMaterials();
        int whiteMatId = mats.resolveMaterialIdByStableKey(new VclodCodec.MaterialKey(
                "minecraft:block/white_concrete", VclodCodec.MaterialKey.ROLE_TOP));
        if (whiteMatId <= 0) {
            whiteMatId = mats.resolveMaterialIdByStableKey(new VclodCodec.MaterialKey(
                    "minecraft:block/white_wool", VclodCodec.MaterialKey.ROLE_TOP));
        }
        if (whiteMatId > 0 && mats.resolveFirstVariantAtlasUv(whiteMatId, whiteBeamUvScratch)) {
            whiteU = (whiteBeamUvScratch[0] + whiteBeamUvScratch[2]) * 0.5f;
            whiteV = (whiteBeamUvScratch[1] + whiteBeamUvScratch[3]) * 0.5f;
        }
        double horizonMeters = Math.max(
                liveRadiusBlocks,
                LodParameterSolver.effectiveHorizonDistanceChunks(controller.config()) * 16.0);
        var dynamicQuadRing = gpuSession.registrySync().dynamicQuadRing();
        HorizonBeaconStream2Emitter.emitCameraFacingBeams(
                horizonBeaconsScratch,
                camFrame.camPosX(), camFrame.camPosY(), camFrame.camPosZ(),
                liveRadiusBlocks, horizonMeters,
                whiteU, whiteV,
                dynamicQuadRing != null ? dynamicQuadRing::appendQuadRaw : null);
    }

    /** Computes static baseline {@code |P_11| = 1 / tan(fov / 2)} from player's configured FOV (immune to Spyglass). */
    static float baselineRingAbsProjM11(int configuredFovDeg) {
        return SpyglassZoomTracker.baselineRingAbsProjM11(configuredFovDeg);
    }

    int stabilizeClipmapViewportHeight(int rawViewportHeight, long nowNanos) {
        return viewportDebouncer.stabilize(rawViewportHeight, nowNanos);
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
                    activeMode, diffCompare, controller.effectiveRenderDebugFilter(activeMode), elapsedSeconds);
            gpuSession.beginTransferFrame();
        } else {
            frameContext.updateExecutionMetadata(
                    viewportWidth, viewportHeight, activeMode, diffCompare,
                    controller.effectiveRenderDebugFilter(activeMode), elapsedSeconds);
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
                viewportWidth, viewportHeight, activeMode, diffCompare,
                controller.effectiveRenderDebugFilter(activeMode), elapsedSeconds);
        var freezeState = controller.streamingFreezeState();
        frameContext.setStreamingFreeze(
                freezeState.isFrozen(), freezeState.originX(), freezeState.originY(), freezeState.originZ());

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
            if (!capabilityState.isProbed()) {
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
            capabilityState.ensureSolvedMicroThresholdsCached(viewportWidth, viewportHeight);
            int heavyTileChunkQuads = AdaptiveParameterSolver.solveActiveHeavyTileChunkQuads(
                    capabilityState.hardwareSnapshot(), viewportWidth, viewportHeight);
            frameContext.setAdaptiveParams(
                    heavyTileChunkQuads,
                    capabilityState.cachedMicroMaxPixels(),
                    capabilityState.cachedMicroCutoutMaxPixels());
            if (shaderManager.pipelineState() == ShaderPipelineManager.PipelineState.UNINITIALIZED) {
                triggerAsyncShaderCompile();
            }
            executeWorldGpuStep(activeMode, viewportWidth, viewportHeight, preparedFrame);
            long stage2Nanos = Math.max(0L, nanoTimeSupplier.getAsLong() - frameStartNanos);
            return (frameContext.stage1CpuNanos() + stage2Nanos) / 1_000_000.0;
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
        if (gpuSession.isReadyForBundle(bundle)) {
            return;
        }
        CapabilityEvaluator.CapabilityDecision decision = capabilityState.lastDecision();
        boolean subgroupControl = decision != null && decision.subgroupSizeControl();
        boolean bindlessTextures = decision != null && decision.bindlessTextures();
        boolean samplerAnisotropy = backendPort.enabledFeatures().contains("samplerAnisotropy");
        boolean r32SfloatStorage = decision == null || decision.r32SfloatStorageImage();
        gpuSession.ensureReady(
                vkDevice, bundle, controller.config(), subgroupControl,
                capabilityState.minSubgroupSize(), capabilityState.maxSubgroupSize(),
                bindlessTextures, samplerAnisotropy, frameIndex,
                shaderManager.artifactCache(), shaderManager.resolvePipelineCacheKey(vkDevice),
                capabilityState.compressionCapabilities());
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

    void markCapabilityProbedForTest() {
        capabilityState.markProbedForTest();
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
                controller.effectiveRenderDebugFilter(mode),
                computeElapsedSeconds());
        frameContext.setAdaptiveParams(
                AdaptiveParameterSolver.solveActiveHeavyTileChunkQuads(capabilityState.hardwareSnapshot(), width, height),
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
                            capabilityState.hardwareSnapshot(), viewportWidth, viewportHeight),
                    dynamicQuadCount, handQuadCount);
        }
        dynamicCaptureSession.endFrameOrAbort();
        frameContext.endFrame();
        if (!closed && (frameIndex & 63L) == 0L && isVulkanBackendActiveSafe()) {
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
    // Capability Probing, Async Shaders & Cold Lifecycle Helpers
    // -------------------------------------------------------------------------

    /** Probes Vulkan backend capabilities once and updates {@link VoxelCControlController} status. */
    public CapabilityEvaluator.CapabilityDecision probeBackendCapabilities() {
        return capabilityState.probeBackendCapabilities();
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
        return maxArenaUtil < VmaRegionArena.PRESSURE_LOW_WATER;
    }

    /** Returns {@code true} when visible in-frustum live pressure-evicted sections may be readmitted. */
    static boolean allowNearPressureReadmission(double maxArenaUtil, int inRangeDirtyCount) {
        return allowGeneralPressureReadmission(maxArenaUtil)
                || (maxArenaUtil < VmaRegionArena.PRESSURE_HIGH_WATER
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
        return maxArenaUtil < VmaRegionArena.PRESSURE_HIGH_WATER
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
        if (controller.streamingFreezeState().isFrozen()) {
            controller.streamingFreezeState().recordDeferredUnload(chunkX, chunkZ);
            return;
        }
        streamDriver.onChunkUnload(chunkX, chunkZ);
        gpuSession.evictChunkColumn(chunkX, chunkZ);
        sectionCompileHooks.onChunkColumnUnload(chunkX, chunkZ);
        residentSections = gpuSession.residentSections();
        LOGGER.debug("VoxelC chunk unloaded: ({}, {}).", chunkX, chunkZ);
    }

    private void onArenaSectionEvicted(int sx, int sy, int sz, VmaRegionArena.EvictionReason reason) {
        streamDriver.onArenaSectionEvicted(sx, sy, sz, reason);
        boolean horizonEnabled = controller.viewMode().isEnabled()
                && !FrameContext.isDiffCompareActive(controller.viewMode(), controller.config());
        int activeMaxLod = gpuSession.lodPolicyTable().clampActiveLod(
                controller.config().getInt(ConfigKey.CLIPMAP_MAX_LOD));
        if (vclodDiskCache == null || !LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                horizonEnabled, activeMaxLod, reason, vclodDiskCache.hasLoadedColumnLod1Data(sx, sz))) {
            return;
        }
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.level == null) {
            return;
        }
        LevelChunk chunk = mc.level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
        if (chunk != null) {
            streamDriver.archiveColumnAtomicIfMissing(
                    mc.level, chunk, terrainCoordinator, assetContext, vclodDiskCache, false);
        }
    }

    /**
     * Read-only pre-teleport archive hook: archives still-lit columns before
     * {@code ClientChunkCache.updateViewCenter} hides them from {@code drop()} and
     * {@code queueLightRemoval()} strips lighting. Never evicts live {@code L0} slots prematurely.
     */
    public void onLiveChunkPreTeleportArchive(ClientLevel level, LevelChunk chunk) {
        if (chunk == null || controller.streamingFreezeState().isFrozen()) {
            return;
        }
        boolean horizonEnabled = controller.viewMode().isEnabled()
                && !FrameContext.isDiffCompareActive(controller.viewMode(), controller.config());
        int activeMaxLod = gpuSession.lodPolicyTable().clampActiveLod(
                controller.config().getInt(ConfigKey.CLIPMAP_MAX_LOD));
        if (vclodDiskCache == null
                || !LiveColumnArchivePolicy.shouldArchiveUnloadingColumn(horizonEnabled, activeMaxLod)) {
            return;
        }
        streamDriver.archiveColumnAtomicIfMissing(
                level, chunk, terrainCoordinator, assetContext, vclodDiskCache, false);
    }

    /** Transitions an unloading live chunk into the single-owner radial quadtree horizon or delegates to {@code hardEvictor}. */
    public void onLiveChunkUnloading(
            ClientLevel level, LevelChunk chunk, HardColumnEvictor hardEvictor) {
        if (chunk == null) {
            return;
        }
        int cx = chunk.getPos().x();
        int cz = chunk.getPos().z();
        if (controller.streamingFreezeState().isFrozen()) {
            controller.streamingFreezeState().recordDeferredUnload(cx, cz);
            return;
        }
        boolean horizonEnabled = controller.viewMode().isEnabled()
                && !FrameContext.isDiffCompareActive(controller.viewMode(), controller.config());
        int activeMaxLod = gpuSession.lodPolicyTable().clampActiveLod(
                controller.config().getInt(ConfigKey.CLIPMAP_MAX_LOD));
        if (vclodDiskCache == null
                || !LiveColumnArchivePolicy.shouldArchiveUnloadingColumn(horizonEnabled, activeMaxLod)) {
            hardEvictor.evict(cx, cz);
            residentSections = gpuSession.residentSections();
            return;
        }
        terrainCoordinator.onChunkUnload(cx, cz);
        sectionCompileHooks.onChunkColumnUnload(cx, cz);
        streamDriver.archiveColumnAtomicIfMissing(
                level, chunk, terrainCoordinator, assetContext, vclodDiskCache, false);
        streamDriver.onChunkUnload(cx, cz);
        // 1C ResidencyTier isolation: evictChunkColumn evicts strictly L0_LIVE slots without touching L1.
        gpuSession.evictChunkColumn(cx, cz);
        residentSections = gpuSession.residentSections();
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
        streamDriver.onWorldReset();
        gpuSession.resetWorld();
        sectionCompileHooks.clearShortCircuitedSections();
        residentSections = 0;
        allocatedQuadSlots = 0;
        if (worldUnloaded) {
            controller.streamingFreezeState().reset();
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

    private void handleArenaPressureRecovery(
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            float omegaDegPerSec) {
        long curFailCount = gpuSession.nonPausedAllocationFailureCount();
        double curMaxUtil = gpuSession.maxArenaPoolUtilization();
        if (curFailCount > lastObservedUploadFailCount) {
            lastObservedUploadFailCount = curFailCount;
            int shift = Math.min(3, uploadFailBackoffShift++);
            readmitCooldownFrames = computeReadmitCooldownFrames(shift);
        } else {
            if (curMaxUtil < VmaRegionArena.PRESSURE_LOW_WATER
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
            return;
        }
        if (gpuSession.isArenaAdmissionPaused()
                || streamDriver.scheduler().residency().pressureEvictedCount() <= 0
                || streamDriver.scheduler().inRangeDirtyCount() > 512) {
            return;
        }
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
                    key -> SectionFrustumCuller.intersectsSection(
                            planes,
                            PackedNodeKey.originSectionX(key),
                            PackedNodeKey.originSectionY(key),
                            PackedNodeKey.originSectionZ(key),
                            cx, cy, cz),
                    64);
        }
        if (readmitted == 0 && terrainCoordinator.queuedCount() <= 32 && camFrame != null
                && allowInFrustumLod0Readmit(readmitCooldownFrames, maxUtil, inRangeDirty)
                && (readmitCooldownFrames > 0 || uploadFailBackoffShift < 2 || maxUtil < 0.78)) {
            readmitNearPressureEvicted(camFrame, maxUtil);
        }
    }

    private void readmitNearPressureEvicted(
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            double maxUtil) {
        Minecraft mcRef = Minecraft.getInstance();
        int liveRd = (mcRef != null && mcRef.options != null)
                ? mcRef.options.getEffectiveRenderDistance() : 12;
        boolean generalOk = readmitCooldownFrames == 0 && allowGeneralPressureReadmission(maxUtil);
        int nearBudget = generalOk ? 32 : (maxUtil < 0.82 ? 16 : 8);
        int camCx = Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16);
        int camCz = Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16);
        int nearReadmitted = 0;
        if (frameContext.hasFrustumPlanes()) {
            float[] planes = frameContext.frustumPlanes();
            double cx = camFrame.camPosX();
            double cy = camFrame.camPosY();
            double cz = camFrame.camPosZ();
            nearReadmitted = streamDriver.scheduler().readmitPressureEvicted(
                    key -> PackedNodeKey.nodeShift(key) == 0
                            && isNearLiveColumnKey(key, camCx, camCz, liveRd)
                            && SectionFrustumCuller.intersectsSection(
                                    planes,
                                    PackedNodeKey.originSectionX(key),
                                    PackedNodeKey.originSectionY(key),
                                    PackedNodeKey.originSectionZ(key),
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

    private long lastObservedVclodDataGen = Long.MIN_VALUE;
    private boolean vclodReconcilePending;
    private long lastVclodReconcileFrame = Long.MIN_VALUE;

    private void pumpWorldStreamingStage1(
            Minecraft mc,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            double dtSec,
            float omegaDegPerSec,
            int viewportWidth,
            int viewportHeight,
            boolean diffCompare,
            boolean streamingFrozen,
            StreamingFreezeState freezeState) {
        streamDriver.scheduler().updateCameraViewState(
                frameContext.hasFrustumPlanes() ? frameContext.frustumPlanes() : null,
                camFrame.forwardX(), camFrame.forwardY(), camFrame.forwardZ(),
                omegaDegPerSec);
        int configuredFovDeg = (mc.options != null && mc.options.fov() != null)
                ? mc.options.fov().get() : 70;
        float ringAbsProjM11 = baselineRingAbsProjM11(configuredFovDeg);
        int liveRdChunks = mc.options != null ? mc.options.getEffectiveRenderDistance() : 12;
        long frameNowNanos = nanoTimeSupplier.getAsLong();
        int stableClipmapH = stabilizeClipmapViewportHeight(
                Math.max(1, viewportHeight), frameNowNanos);
        frameContext.setClipmapViewportHeight(stableClipmapH);
        frameContext.setClipmapRingAbsProjM11(ringAbsProjM11);
        int camBx = (int) Math.floor(camFrame.camPosX());
        int camBy = (int) Math.floor(camFrame.camPosY());
        int camBz = (int) Math.floor(camFrame.camPosZ());
        if ((frameIndex & 3L) == 0L || Math.abs(camBx - lastRoofProbeBx) >= 2
                || Math.abs(camBy - lastRoofProbeBy) >= 2 || Math.abs(camBz - lastRoofProbeBz) >= 2) {
            lastRoofProbeBx = camBx;
            lastRoofProbeBy = camBy;
            lastRoofProbeBz = camBz;
            roofProbePos.set(camBx, camBy, camBz);
            boolean skyVisible = mc.level.canSeeSky(roofProbePos);
            int solidRoofTopY = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, camBx, camBz);
            cachedUnderSolidRoof = LodParameterSolver.isCameraUnderSolidRoof(
                    skyVisible, camBy, solidRoofTopY)
                    || (!skyVisible && streamDriver.scheduler().isCameraSubterranean());
        }
        frameContext.setCameraUnderSolidRoof(cachedUnderSolidRoof);
        double ringCamX = streamingFrozen ? freezeState.originX() : camFrame.camPosX();
        double ringCamY = streamingFrozen ? freezeState.originY() : camFrame.camPosY();
        double ringCamZ = streamingFrozen ? freezeState.originZ() : camFrame.camPosZ();
        boolean scoping = mc.player != null && mc.player.isScoping();
        spyglassZoomTracker.update(
                scoping, ringAbsProjM11, camFrame.lodFocalGain(),
                Math.max(1, viewportWidth), Math.max(1, viewportHeight),
                omegaDegPerSec, frameNowNanos);
        vclodDiskCache.updateSpyglassReadGate(
                spyglassZoomTracker.zoomAllowed(), spyglassZoomTracker.panSuppressionActive());
        vclodDiskCache.onRenderFrameEpoch(frameIndex);
        vclodDiskCache.updateCameraBounds(
                Math.floorDiv((int) Math.floor(ringCamX), 16),
                Math.floorDiv((int) Math.floor(ringCamZ), 16), liveRdChunks);

        int horizonMaxDist = Math.max(
                liveRdChunks, LodParameterSolver.effectiveHorizonDistanceChunks(controller.config()));
        int maxActiveLod = Math.max(1, gpuSession.lodPolicyTable().clampActiveLod(
                controller.config().getInt(ConfigKey.CLIPMAP_MAX_LOD)));
        float baselineFovDeg = Math.clamp((float) configuredFovDeg, 30.0f, 110.0f);
        float liveProjP11 = LodParameterSolver.absProjM11FromFocalGain(camFrame.lodFocalGain());
        float liveFovDeg = (float) Math.clamp(
                Math.toDegrees(2.0 * Math.atan(1.0 / Math.max(0.1, liveProjP11))), 5.0, 140.0);
        int minSecY = mc.level.getMinSectionY();
        int maxSecY = Math.max(minSecY, mc.level.getMaxSectionY() - 1);
        float errPx = Math.max(0.25f, controller.config().getFloat(ConfigKey.QUALITY_ERROR_PX));
        LodDesiredField.CameraFieldInput fieldInput = new LodDesiredField.CameraFieldInput(
                ringCamX, ringCamY, ringCamZ,
                camFrame.forwardX(), camFrame.forwardY(), camFrame.forwardZ(),
                baselineFovDeg, liveFovDeg,
                stableClipmapH, errPx,
                Math.max(1, liveRdChunks), Math.max(1, horizonMaxDist),
                spyglassZoomTracker.zoomAllowed(),
                spyglassZoomTracker.effectiveZoomGain(),
                spyglassZoomTracker.zoomHalfAngleDeg(),
                maxActiveLod, minSecY, maxSecY, true);
        LodDesiredField.BaselineRingRadii solvedRadii = LodDesiredField.solveBaselineRingRadii(fieldInput);
        gpuSession.updateBaselineRingRadii(solvedRadii, maxActiveLod);
        gpuSession.copyBaselineRingRadiiBlocks(clipmapRingRadiiScratch);

        long currentVclodGen = vclodDiskCache.pyramidDataGeneration();
        if (currentVclodGen != lastObservedVclodDataGen) {
            lastObservedVclodDataGen = currentVclodGen;
            vclodReconcilePending = true;
        }
        if (vclodReconcilePending && !streamingFrozen && (frameIndex - lastVclodReconcileFrame) >= 16L) {
            vclodReconcilePending = false;
            lastVclodReconcileFrame = frameIndex;
            streamDriver.scheduler().forceReconcileResidentLods();
        }
        boolean admissionPaused = gpuSession.isArenaAdmissionPaused();
        boolean hasHighPrioDirty = streamDriver.scheduler().residency().hasHighPriorityDirty();
        if (!streamingFrozen
                && (!admissionPaused || hasHighPrioDirty || gpuSession.maxArenaPoolUtilization() < 0.92)) {
            streamDriver.pumpMainThreadSnapshots(
                    mc.level, camFrame.camPosX(), camFrame.camPosY(), camFrame.camPosZ(), dtSec,
                    Math.max(4, liveRdChunks), clipmapRingRadiiScratch, terrainCoordinator,
                    gpuSession.registrySync().macroMaskRegistry(), assetContext,
                    CowSectionStreamDriver.DEFAULT_MAX_SNAPSHOTS_PER_FRAME);
        }
        boolean uploaded = false;
        if (gpuSession.isArenaReady() && !streamingFrozen) {
            gpuSession.pollGpuVisibilityFeedback(frameIndex);
            uploaded = gpuSession.drainAndUploadSections(
                    terrainCoordinator, currentUploadBudget(), frameContext);
        }
        if (gpuSession.isArenaReady() && !streamingFrozen && frameIndex != lastUnfreezeReconcileFrame) {
            gpuSession.evictRetentionSectionsIfDue(
                    frameIndex, controller.config(), liveRdChunks,
                    frameContext.hasFrustumPlanes() ? frameContext.frustumPlanes() : null,
                    camFrame.camPosX(), camFrame.camPosY(), camFrame.camPosZ());
        }
        boolean horizonChanged = false;
        if (gpuSession.isArenaReady() && !diffCompare
                && vclodDiskCache.hasAnyKnownHorizonData()) {
            if (!streamingFrozen && liveRdChunks > 0) {
                int maxLod0Dist = LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(
                        controller.config(), liveRdChunks) + 2;
                streamDriver.pruneL0EmptyMaskOutsideRadius(
                        Math.floorDiv((int) Math.floor(ringCamX), 16),
                        Math.floorDiv((int) Math.floor(ringCamZ), 16),
                        maxLod0Dist);
            }
            NestedMonotoneResidencyController.StepResult step = gpuSession.stepHorizonResidency(
                    vclodDiskCache, frameIndex, fieldInput, streamDriver.l0EmptyMaskView(), streamingFrozen);
            horizonChanged = step != null && !step.emittedDelta().isEmpty();
        }
        if (gpuSession.isArenaReady()) {
            frameContext.markSectionsUploaded(uploaded || horizonChanged);
            frameContext.markSectionsDrained();
            residentSections = gpuSession.residentSections();
            allocatedQuadSlots = gpuSession.allocatedQuadSlots();
        }
    }

    private void reconcileStreamingAfterUnfreeze(StreamingFreezeState freezeState) {
        lastUnfreezeReconcileFrame = frameIndex;
        Minecraft mc = safeMinecraft();
        freezeState.drainDeferredUnloads((cx, cz) -> {
            boolean stillLoaded = mc != null && mc.level != null
                    && mc.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null;
            if (!stillLoaded) {
                terrainCoordinator.onChunkUnload(cx, cz);
                streamDriver.onChunkUnload(cx, cz);
                sectionCompileHooks.onChunkColumnUnload(cx, cz);
                gpuSession.evictChunkColumn(cx, cz);
            }
        });
        streamDriver.scheduler().forceReconcileResidentLods();
        gpuSession.onUnfreezeReconcile();
        residentSections = gpuSession.residentSections();
        allocatedQuadSlots = gpuSession.allocatedQuadSlots();
    }

    private void syncVclodMaterialPalette() {
        var mats = assetContext.blockMaterials();
        vclodDiskCache.setMaterialPaletteAdapter(
                mats.computeResourcePackHash() ^ VclodCodec.MACRO_GEOMETRY_ABI_SALT,
                mats::stableKeyForMaterialId,
                mats::resolveMaterialIdByStableKey);
        vclodDiskCache.setMaterialUvLookup(
                (matId, outUv4) -> CowSectionStreamDriver.resolveMaterialAtlasUv(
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
                capabilityState.hardwareSnapshot(), viewportWidth, viewportHeight);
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
                    LodParameterSolver.effectiveHorizonDistanceChunks(controller.config()));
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

    private ShaderPipelineManager.CompileRequestContext buildCompileRequestContext() {
        return capabilityState.buildCompileRequestContext(
                lastViewportWidth, lastViewportHeight, gpuSession::bindlessLayoutHandle);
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
