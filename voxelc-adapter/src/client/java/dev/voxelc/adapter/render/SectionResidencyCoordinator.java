package dev.voxelc.adapter.render;

import dev.voxelc.adapter.lod.AdapterHorizonArenaPort;
import dev.voxelc.adapter.lod.VclodPyramidDataSource;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.arena.GpuVisibilityFeedbackController;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.visibility.RenderDebugFilter;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.lod.LodParameterSolver;
import dev.voxelc.lod.control.ColumnEmptyMaskView;
import dev.voxelc.lod.control.CutSetDelta;
import dev.voxelc.lod.control.CutSetSolverPacingState;
import dev.voxelc.lod.control.DualWatermarkPressureController;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
import dev.voxelc.lod.control.PyramidResidencyCache;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.util.Objects;
import java.util.function.IntConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Owns GPU section residency lifecycle, frustum-prioritized {@code L0_LIVE} upload draining, {@code
 * L-1a} {@link NestedMonotoneResidencyController} horizon control via {@link
 * AdapterHorizonArenaPort}, retention eviction, visibility dispatch ordering, and {@code
 * uSectionOrder} PCIe transfer scheduling extracted from {@link GpuRenderSession}.
 */
public final class SectionResidencyCoordinator implements AutoCloseable {

    private static final int HORIZON_UNLOAD_MARGIN_CHUNKS = 2;
    private static final double HARD_TELEPORT_DIST_SQ = 64.0 * 64.0;
    private static final long POST_TELEPORT_IMMEDIATE_SWEEP_FRAMES = 8L;
    private static final long PERIODIC_RETENTION_SWEEP_INTERVAL_FRAMES = 40L;

    /**
     * Callback notifying {@code CowSectionStreamDriver} when a resident {@code L0_LIVE} section is
     * evicted.
     */
    @FunctionalInterface
    interface ArenaEvictionListener {
        void onArenaSectionEvicted(int sx, int sy, int sz, VmaRegionArena.EvictionReason reason);

        /**
         * Returns {@code true} iff {@code (cx, cz)} is explicitly retained in {@link
         * RetainedLod0HandoffTracker}.
         */
        default boolean isRetainedLod0Column(int cx, int cz) {
            return false;
        }

        /**
         * Fast O(1) guard allowing retention eviction to skip per-section retained-column checks
         * when none exist.
         */
        default boolean hasRetainedLod0Columns() {
            return true;
        }
    }

    private final SectionUploadController sectionUploadController;
    private final SectionSortOrder sectionSortOrder = new SectionSortOrder();
    private final VanillaVisibilityBridge vanillaVisibilityBridge;
    private final GpuVisibilityFeedbackController gpuVisibilityFeedback =
            new GpuVisibilityFeedbackController();
    private final BlockPos.MutableBlockPos caveProbePos = new BlockPos.MutableBlockPos();
    private final ReusableSectionOrderSink sectionOrderSink = new ReusableSectionOrderSink();
    private static final DualWatermarkPressureController.ControlConfig LIVE_HORIZON_CONTROL_CONFIG =
            new DualWatermarkPressureController.ControlConfig(
                    DualWatermarkPressureController.DEFAULT_PAUSE_ADMIT_THRESHOLD,
                    DualWatermarkPressureController.DEFAULT_UNLATCH_EVICT_THRESHOLD,
                    DualWatermarkPressureController.DEFAULT_UNLATCH_ADMIT_THRESHOLD,
                    DualWatermarkPressureController.DEFAULT_PROACTIVE_COARSEN_EVICT,
                    DualWatermarkPressureController.DEFAULT_PAUSED_TARGET_EVICT,
                    DualWatermarkPressureController.DEFAULT_QUARANTINE_FRAMES,
                    512,
                    DualWatermarkPressureController.DEFAULT_MAX_COARSEN_OPS_PER_FRAME,
                    DualWatermarkPressureController.DEFAULT_MIN_COMPILE_TIME_MS);

    private final AdapterHorizonArenaPort horizonArenaPort = new AdapterHorizonArenaPort();
    private final NestedMonotoneResidencyController horizonController =
            new NestedMonotoneResidencyController(horizonArenaPort, LIVE_HORIZON_CONTROL_CONFIG);
    private VclodPyramidDataSource pyramidDataSource;
    private long horizonWorldEpoch;
    private int[] compactDispatchSlots = new int[PrimId.MAX_RESIDENT_SECTIONS];
    private volatile ArenaEvictionListener arenaEvictionListener;
    private volatile long sprintFovChurnCount;
    private float lastObservedBaselineFovDeg = Float.NaN;
    private float lastObservedLiveFovDeg = Float.NaN;
    private volatile int horizonConsecutiveQuietFrames = 3;
    private double lastHorizonStepCamX = Double.NaN;
    private double lastHorizonStepCamZ = Double.NaN;
    private long lastHorizonStepReadableVer = Long.MIN_VALUE;
    private long lastHorizonStepMaskVer = Long.MIN_VALUE;
    private int lastHorizonStepMaxLod = -1;
    private int lastHorizonStepViewportH = -1;
    private boolean lastHorizonStepZoomActive;
    private float lastHorizonStepClipmapLodScale = Float.NaN;
    private volatile int lastCutSetUploads;
    private volatile int lastCutSetHides;
    private volatile int lastCutSetUnhides;
    private volatile int lastCutSetRetires;
    private volatile boolean lastCapacityRollback;

    private VmaRegionArena arena;
    private int allocatedQuadSlots;
    private boolean sectionSortDirty;
    private int lastDispatchedSectionSlots;
    private boolean pendingUploadHybridSlots;
    private boolean pendingUploadFallbackSort;
    private boolean pendingPrevSortDirty;
    private int lastRetentionCamSecX = Integer.MIN_VALUE;
    private int lastRetentionCamSecZ = Integer.MIN_VALUE;
    private double lastRetentionCamX = Double.NaN;
    private double lastRetentionCamZ = Double.NaN;
    private long postTeleportImmediateSweepUntilFrame = Long.MIN_VALUE;
    private long lastRetentionCheckFrame = Long.MIN_VALUE;
    private long lastRetentionSweepFrame = Long.MIN_VALUE;
    private long lastVisibilityPollFrame = Long.MIN_VALUE;
    private boolean closed;

    public SectionResidencyCoordinator(SectionCompileHooks sectionCompileHooks) {
        Objects.requireNonNull(sectionCompileHooks, "sectionCompileHooks");
        this.sectionUploadController = new SectionUploadController(sectionCompileHooks);
        this.vanillaVisibilityBridge = new VanillaVisibilityBridge(sectionCompileHooks);
    }

    void setStreamingOutcomeListeners(
            SectionUploadController.SectionUploadOutcomeListener uploadListener,
            ArenaEvictionListener evictionListener) {
        sectionUploadController.setUploadOutcomeListener(uploadListener);
        this.arenaEvictionListener = evictionListener;
        if (arena != null) {
            attachArenaEvictionListener(arena);
        }
    }

    void setLiveChunkLoadedChecker(SectionUploadController.LiveChunkLoadedChecker checker) {
        sectionUploadController.setLiveChunkLoadedChecker(checker);
    }

    /** Allocates the backing {@link VmaRegionArena} with decoupled Arena V3 capacities. */
    void initializeArena(
            VmaVulkanRuntime runtime, VmaBufferFactory.ArenaCapacityConfig capacityConfig) {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(capacityConfig, "capacityConfig");
        if (closed || arena != null) {
            return;
        }
        this.arena = new VmaRegionArena(runtime, capacityConfig);
        horizonArenaPort.bindArena(this.arena);
        attachArenaEvictionListener(this.arena);
        int dispatchCap = Math.max(PrimId.MAX_RESIDENT_SECTIONS, capacityConfig.maxSectionSlots());
        if (compactDispatchSlots.length < dispatchCap) {
            compactDispatchSlots = new int[dispatchCap];
        }
    }

    /**
     * Allocates the backing {@link VmaRegionArena} once the {@link VmaVulkanRuntime} is created.
     */
    void initializeArena(VmaVulkanRuntime runtime, int quadCapacitySlots, int maxResidentSections) {
        Objects.requireNonNull(runtime, "runtime");
        if (closed || arena != null) {
            return;
        }
        this.arena = new VmaRegionArena(runtime, quadCapacitySlots, maxResidentSections);
        horizonArenaPort.bindArena(this.arena);
        attachArenaEvictionListener(this.arena);
        int dispatchCap = Math.max(PrimId.MAX_RESIDENT_SECTIONS, maxResidentSections);
        if (compactDispatchSlots.length < dispatchCap) {
            compactDispatchSlots = new int[dispatchCap];
        }
    }

    /** Binds a pre-built {@link VmaRegionArena} for pure-JDK headless unit tests. */
    void bindArenaForTest(VmaRegionArena testArena) {
        this.arena = Objects.requireNonNull(testArena, "testArena");
        horizonArenaPort.bindArena(testArena);
        attachArenaEvictionListener(testArena);
    }

    private void attachArenaEvictionListener(VmaRegionArena targetArena) {
        targetArena.setDetailedEvictionListener((sx, sy, sz, evictedLod, reason) -> {
            ArenaEvictionListener listener = arenaEvictionListener;
            if (listener != null && evictedLod == 0) {
                listener.onArenaSectionEvicted(sx, sy, sz, reason);
            }
        });
    }

    boolean isReady() {
        return arena != null && !closed;
    }

    int findResidentSectionSlot(int sx, int sy, int sz) {
        return arena != null ? arena.findSectionSlot(sx, sy, sz) : -1;
    }

    VmaRegionArena.ResidentSection residentSectionAtSlot(int ownerSlot) {
        return arena != null ? arena.residentAtSlot(ownerSlot) : null;
    }

    SectionMetaLayout.SectionMeta sectionMetaAtSlot(int ownerSlot) {
        return arena != null ? arena.sectionMetaAtSlot(ownerSlot) : null;
    }

    boolean isSlotHidden(int ownerSlot) {
        return arena != null && arena.isSlotHidden(ownerSlot);
    }

    boolean isSlotActive(int ownerSlot) {
        return arena != null && arena.isActive(ownerSlot);
    }

    boolean isNodeActiveInArena(long tieredNodeKey) {
        if (arena == null || closed) {
            return false;
        }
        int slot = arena.findNodeSlot(tieredNodeKey);
        return slot >= 0 && !arena.isSlotHidden(slot);
    }

    void forEachActivePrimarySlot(IntConsumer consumer) {
        if (arena == null || closed) {
            return;
        }
        int[] primarySlots = arena.activePrimarySlotsArray();
        int count = arena.activePrimaryCount();
        for (int i = 0; i < count; i++) {
            consumer.accept(primarySlots[i]);
        }
    }

    NestedMonotoneResidencyController horizonController() {
        return horizonController;
    }

    PyramidResidencyCache horizonResidencyCache() {
        return horizonController.cache();
    }

    AdapterHorizonArenaPort horizonArenaPort() {
        return horizonArenaPort;
    }

    long sprintFovChurnCount() {
        return sprintFovChurnCount;
    }

    boolean hasActiveStaticGeneralQuads() {
        return arena != null && arena.hasActiveStaticGeneralQuads();
    }

    int residentSections() {
        return arena != null ? arena.residentCount() : 0;
    }

    int allocatedQuadSlots() {
        return arena != null ? arena.allocatedVoxelQuadSlots() : allocatedQuadSlots;
    }

    int lastDispatchedSectionSlots() {
        return lastDispatchedSectionSlots;
    }

    void markSortDirty() {
        this.sectionSortDirty = true;
    }

    int maxResidentSections() {
        return arena != null ? arena.maxResidentSections() : PrimId.MAX_RESIDENT_SECTIONS;
    }

    boolean isArenaAdmissionPaused() {
        return arena != null && !closed && arena.isAdmissionPaused();
    }

    boolean isHorizonArenaAdmissionPaused() {
        return arena != null && !closed && arena.isHorizonAdmissionPaused();
    }

    double maxArenaPoolUtilization() {
        return arena != null && !closed ? arena.maxPoolUtilization() : 0.0;
    }

    double maxHorizonArenaPoolUtilization() {
        return arena != null && !closed ? arena.maxHorizonPoolUtilization() : 0.0;
    }

    long nonPausedAllocationFailureCount() {
        return arena != null && !closed ? arena.nonPausedAllocationFailureCount() : 0L;
    }

    long pausedAdmissionRejectCount() {
        return arena != null && !closed ? arena.pausedAdmissionRejectCount() : 0L;
    }

    long lod0PressureEvictionCount() {
        return arena != null && !closed ? arena.lod0PressureEvictionCount() : 0L;
    }

    String arenaPoolSummary() {
        return arena != null && !closed ? arena.poolUtilizationSummary() : "uninitialized";
    }

    int voxelPoolUtilizationPct() {
        return arena != null && !closed ? arena.voxelPoolUtilizationPct() : 0;
    }

    int generalPoolUtilizationPct() {
        return arena != null && !closed ? arena.generalPoolUtilizationPct() : 0;
    }

    int lightGridPoolUtilizationPct() {
        return arena != null && !closed ? arena.lightGridPoolUtilizationPct() : 0;
    }

    void collectStream1Audit(
            double camX, double camY, double camZ, int[] outNear16, int[] outFar16) {
        if (arena != null && !closed) {
            arena.collectStream1Audit(camX, camY, camZ, outNear16, outFar16);
        }
    }

    long failedUploadCount() {
        return sectionUploadController.failedUploadCount();
    }

    int evictPressureIfPaused(
            long frameIndex, float[] frustumPlanes, double camX, double camY, double camZ) {
        if (arena == null || closed || !arena.needsProactivePressureRelief()) {
            return 0;
        }
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        return arena.evictPressureVictimsByNode(
                frameIndex,
                512,
                nk ->
                        frustumPlanes != null
                                && SectionFrustumCuller.intersectsNode(
                                        frustumPlanes, nk, camX, camY, camZ),
                (sx, sy, sz) -> Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)));
    }

    int evictRetainedLod0UnderPressure(
            long frameIndex,
            int liveRdDist,
            int maxVictimSections,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ) {
        if (arena == null || closed || maxVictimSections <= 0) {
            return 0;
        }
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        int evicted =
                arena.evictRetainedLod0UnderPressure(
                        frameIndex,
                        liveRdDist,
                        maxVictimSections,
                        nk ->
                                frustumPlanes != null
                                        && SectionFrustumCuller.intersectsNode(
                                                frustumPlanes, nk, camX, camY, camZ),
                        (sx, sy, sz) -> Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)));
        if (evicted > 0) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
        return evicted;
    }

    boolean evictLod0Section(int sx, int sy, int sz) {
        if (arena == null || closed) {
            return false;
        }
        long l0Key =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(sx, sy, sz), ResidencyTier.L0_LIVE);
        if (arena.evictNode(l0Key)) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
            return true;
        }
        return false;
    }

    void drainDeferredFrees(long frameIndex) {
        if (arena != null && !closed) {
            arena.drainDeferredFrees(frameIndex);
        }
    }

    /**
     * Polls the completed triple-buffered GPU Hi-Z visibility bitset without blocking the Render
     * Thread.
     */
    int pollGpuVisibilityFeedback(long frameIndex, VmaVulkanRuntime runtime) {
        if (arena == null || runtime == null || closed || lastVisibilityPollFrame == frameIndex) {
            return 0;
        }
        lastVisibilityPollFrame = frameIndex;
        if (arena.maxPoolUtilization() < 0.65 && arena.nonPausedAllocationFailureCount() == 0L) {
            arena.setGpuVisibilityFeedbackActive(false);
            return 0;
        }
        return gpuVisibilityFeedback.pollCompletedReadback(
                frameIndex, runtime::mapSectionVisibleReadback, arena);
    }

    /**
     * Records frame submission metadata for async GPU visibility-feedback warmup/fast-turn guards.
     */
    void recordGpuVisibilitySubmission(
            long frameIndex,
            int hiZMode,
            double angularVelocityDegPerSec,
            boolean activeRenderFrame) {
        if (!closed) {
            gpuVisibilityFeedback.recordFrameSubmission(
                    frameIndex, hiZMode, angularVelocityDegPerSec, activeRenderFrame);
        }
    }

    /** Executes one closed-loop {@code L-1a} nested-monotone horizon residency step. */
    NestedMonotoneResidencyController.StepResult stepHorizonResidency(
            VclodRegionDiskCache diskCache,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            ColumnEmptyMaskView l0Mask,
            boolean streamingFrozen) {
        return stepHorizonResidency(
                diskCache,
                frameIndex,
                camera,
                l0Mask,
                streamingFrozen,
                0L,
                CutSetSolverPacingState.CruiseSolverPhase.FULL);
    }

    /**
     * Executes one closed-loop {@code L-1a} horizon residency step bounded by {@code
     * nonUrgentBudgetNanos}.
     */
    NestedMonotoneResidencyController.StepResult stepHorizonResidency(
            VclodRegionDiskCache diskCache,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            ColumnEmptyMaskView l0Mask,
            boolean streamingFrozen,
            long nonUrgentBudgetNanos,
            CutSetSolverPacingState.CruiseSolverPhase cruiseSolverPhase) {
        return stepHorizonResidency(
                diskCache,
                frameIndex,
                camera,
                l0Mask,
                streamingFrozen,
                nonUrgentBudgetNanos,
                nonUrgentBudgetNanos > CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS,
                -1.0,
                cruiseSolverPhase);
    }

    /**
     * Executes one closed-loop {@code L-1a} horizon residency step with explicit ceiling and
     * wall-clock host speed.
     */
    NestedMonotoneResidencyController.StepResult stepHorizonResidency(
            VclodRegionDiskCache diskCache,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            ColumnEmptyMaskView l0Mask,
            boolean streamingFrozen,
            long nonUrgentBudgetNanos,
            boolean expandedSolveCeiling,
            double hostHorizSpeedMps,
            CutSetSolverPacingState.CruiseSolverPhase cruiseSolverPhase) {
        if (arena == null || closed || diskCache == null || camera == null) {
            return null;
        }
        if (pyramidDataSource == null || pyramidDataSource.diskCache() != diskCache) {
            pyramidDataSource = new VclodPyramidDataSource(diskCache);
            horizonArenaPort.bindDataSource(pyramidDataSource);
        }
        int camCx = Math.floorDiv((int) Math.floor(camera.camX()), 16);
        int camCz = Math.floorDiv((int) Math.floor(camera.camZ()), 16);
        horizonArenaPort.updateCameraChunk(camCx, camCz);
        horizonController.setStreamingFrozen(streamingFrozen);
        horizonController.setFrameSolveBudgetNanos(nonUrgentBudgetNanos, expandedSolveCeiling);
        horizonController.setHostHorizSpeedMps(hostHorizSpeedMps);
        horizonController.setCruiseSolverPhase(cruiseSolverPhase);

        long readableVer = pyramidDataSource.readableDataVersion();
        long maskVer = l0Mask != null ? l0Mask.mutationVersion() : 0L;
        boolean canSkipSteadyStep =
                !streamingFrozen
                        && horizonConsecutiveQuietFrames >= 3
                        && !camera.zoomActive()
                        && !lastHorizonStepZoomActive
                        && !Double.isNaN(lastHorizonStepCamX)
                        && readableVer == lastHorizonStepReadableVer
                        && !diskCache.hasPendingAsyncLoads()
                        && maskVer == lastHorizonStepMaskVer
                        && camera.maxActiveLod() == lastHorizonStepMaxLod
                        && camera.viewportHeight() == lastHorizonStepViewportH
                        && Float.isFinite(lastHorizonStepClipmapLodScale)
                        && Math.abs(camera.clipmapLodScale() - lastHorizonStepClipmapLodScale)
                                < 1e-4f
                        && Float.isFinite(lastObservedBaselineFovDeg)
                        && Math.abs(camera.baselineFovDeg() - lastObservedBaselineFovDeg) < 0.01f
                        && !arena.isHorizonAdmissionPaused()
                        && arena.quarantinePendingSlots() == 0
                        && ((camera.camX() - lastHorizonStepCamX)
                                                * (camera.camX() - lastHorizonStepCamX)
                                        + (camera.camZ() - lastHorizonStepCamZ)
                                                * (camera.camZ() - lastHorizonStepCamZ))
                                < 4.0;

        NestedMonotoneResidencyController.StepResult step = null;
        if (canSkipSteadyStep) {
            arena.drainDeferredFrees(frameIndex);
            lastCutSetUploads = 0;
            lastCutSetHides = 0;
            lastCutSetUnhides = 0;
            lastCutSetRetires = 0;
            lastCapacityRollback = false;
        } else {
            step = horizonController.stepFrame(frameIndex, camera, l0Mask, pyramidDataSource);
            CutSetDelta emitted = step.emittedDelta();
            lastCutSetUploads = emitted.uploads().size();
            lastCutSetHides = emitted.hideCount();
            lastCutSetUnhides = emitted.unhideCount();
            lastCutSetRetires = emitted.retireCount();
            lastCapacityRollback = step.capacityRollbackExecuted();
            lastHorizonStepCamX = camera.camX();
            lastHorizonStepCamZ = camera.camZ();
            lastHorizonStepReadableVer = readableVer;
            lastHorizonStepMaskVer = maskVer;
            lastHorizonStepMaxLod = camera.maxActiveLod();
            lastHorizonStepViewportH = camera.viewportHeight();
            lastHorizonStepZoomActive = camera.zoomActive();
            lastHorizonStepClipmapLodScale = camera.clipmapLodScale();
            if (!step.emittedDelta().isEmpty()) {
                allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
                if (!isPureHiddenPreUploadDelta(emitted)) {
                    sectionSortDirty = true;
                }
                horizonConsecutiveQuietFrames = 0;
            } else if (step.hasPendingWork()) {
                horizonConsecutiveQuietFrames = 0;
            } else if (horizonConsecutiveQuietFrames < 16) {
                horizonConsecutiveQuietFrames++;
            }
        }
        boolean sprintOnlyFovToggle =
                !camera.zoomActive()
                        && Float.isFinite(lastObservedBaselineFovDeg)
                        && Math.abs(camera.baselineFovDeg() - lastObservedBaselineFovDeg) < 0.01f
                        && Float.isFinite(lastObservedLiveFovDeg)
                        && Math.abs(camera.liveFovDeg() - lastObservedLiveFovDeg) > 0.5f;
        if (sprintOnlyFovToggle) {
            // Baseline-FOV LodDesiredField is mathematically sprint-FOV invariant; verify zero
            // delta churn.
            var altCam =
                    new LodDesiredField.CameraFieldInput(
                            camera.camX(),
                            camera.camY(),
                            camera.camZ(),
                            camera.lookDirX(),
                            camera.lookDirY(),
                            camera.lookDirZ(),
                            camera.baselineFovDeg(),
                            lastObservedLiveFovDeg,
                            camera.viewportHeight(),
                            camera.errorPx(),
                            camera.vanillaRdChunks(),
                            camera.horizonRadiusChunks(),
                            false,
                            1.0f,
                            camera.zoomHalfAngleDeg(),
                            camera.maxActiveLod(),
                            camera.minSecY(),
                            camera.maxSecY(),
                            camera.allowFine1m(),
                            camera.clipmapLodScale());
            if (!LodDesiredField.solveBaselineRingRadii(camera)
                    .equals(LodDesiredField.solveBaselineRingRadii(altCam))) {
                sprintFovChurnCount++;
            }
        }
        lastObservedBaselineFovDeg = camera.baselineFovDeg();
        lastObservedLiveFovDeg = camera.liveFovDeg();
        return step;
    }

    private static boolean isPureHiddenPreUploadDelta(CutSetDelta delta) {
        int n = delta.uploads().size();
        if (n == 0
                || delta.unhideCount() != 0
                || delta.retireCount() != 0
                || delta.hideCount() != n) {
            return false;
        }
        long[] hides = delta.hideKeys();
        for (int i = 0; i < n; i++) {
            long uk = delta.uploads().get(i).tieredNodeKey();
            boolean matched = false;
            for (int j = 0; j < n; j++) {
                if (hides[j] == uk) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return false;
            }
        }
        return true;
    }

    int horizonActiveNodeCount() {
        return horizonController.cache().telemetrySnapshot().activeNodeCount();
    }

    int horizonDormantParentCount() {
        return horizonController.cache().telemetrySnapshot().dormantHiddenNodeCount();
    }

    GpuRenderSession.HorizonWatchTelemetry snapshotHorizonWatchTelemetry() {
        PyramidResidencyCache cache = horizonController.cache();
        PyramidResidencyCache.CacheTelemetrySnapshot snap = cache.telemetrySnapshot();
        int[] lodCounts = new int[3];
        cache.fillActiveSuperLodCounts(lodCounts);
        return new GpuRenderSession.HorizonWatchTelemetry(
                snap.worldEpoch(),
                snap.activeNodeCount(),
                snap.dormantHiddenNodeCount(),
                snap.retiringQuarantineNodeCount(),
                snap.activeL1_1mCount(),
                snap.activeL1_2mCount(),
                lodCounts[0],
                lodCounts[1],
                lodCounts[2],
                lastCutSetUploads,
                lastCutSetHides,
                lastCutSetUnhides,
                lastCutSetRetires,
                lastCapacityRollback,
                isHorizonAdmissionPaused());
    }

    boolean isHorizonAdmissionPaused() {
        return horizonController.pressureController().isAdmissionPaused();
    }

    /**
     * Returns {@code true} while {@link NestedMonotoneResidencyController} is still converging
     * after motion/teleport.
     */
    boolean isHorizonSettling() {
        return arena != null
                && !closed
                && !horizonController.isStreamingFrozen()
                && horizonConsecutiveQuietFrames < 3;
    }

    void onUnfreezeReconcile() {
        lastRetentionCheckFrame = Long.MIN_VALUE;
        lastRetentionSweepFrame = Long.MIN_VALUE;
        lastRetentionCamSecX = Integer.MIN_VALUE;
        lastRetentionCamSecZ = Integer.MIN_VALUE;
        lastHorizonStepCamX = Double.NaN;
        lastHorizonStepReadableVer = Long.MIN_VALUE;
        horizonConsecutiveQuietFrames = 0;
        sectionSortDirty = true;
        vanillaVisibilityBridge.reset();
    }

    boolean drainAndUploadSections(
            VmaVulkanRuntime runtime,
            TerrainCoordinator coordinator,
            int maxUploads,
            FrameContext ctx) {
        return drainAndUploadSections(runtime, coordinator, maxUploads, ctx, 0L, 0L);
    }

    boolean drainAndUploadSections(
            VmaVulkanRuntime runtime,
            TerrainCoordinator coordinator,
            int maxUploads,
            FrameContext ctx,
            long uploadTimeBudgetNanos,
            long lod0StagingWatermarkBytes) {
        if (arena == null || runtime == null || closed || (ctx != null && ctx.streamingFrozen())) {
            return false;
        }
        arena.drainDeferredFrees(ctx != null ? ctx.frameIndex() : 0L);
        boolean uploaded =
                sectionUploadController.drainAndUploadSections(
                        arena,
                        runtime,
                        coordinator,
                        maxUploads,
                        ctx,
                        uploadTimeBudgetNanos,
                        lod0StagingWatermarkBytes);
        if (uploaded) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
        return uploaded;
    }

    void evictRetentionSectionsIfDue(
            long frameIndex,
            ConfigTable config,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ) {
        evictRetentionSectionsIfDue(frameIndex, config, 0, frustumPlanes, camX, camY, camZ);
    }

    void evictRetentionSectionsIfDue(
            long frameIndex,
            ConfigTable config,
            int liveRdChunks,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ) {
        evictRetentionSectionsIfDue(
                frameIndex, config, liveRdChunks, frustumPlanes, camX, camY, camZ, false);
    }

    void evictRetentionSectionsIfDue(
            long frameIndex,
            ConfigTable config,
            int liveRdChunks,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            boolean streamingFrozen) {
        if (arena == null || closed || streamingFrozen || lastRetentionCheckFrame == frameIndex) {
            return;
        }
        lastRetentionCheckFrame = frameIndex;
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        boolean hardTeleport =
                !Double.isNaN(lastRetentionCamX)
                        && ((camX - lastRetentionCamX) * (camX - lastRetentionCamX)
                                        + (camZ - lastRetentionCamZ) * (camZ - lastRetentionCamZ))
                                >= HARD_TELEPORT_DIST_SQ;
        if (hardTeleport) {
            postTeleportImmediateSweepUntilFrame =
                    frameIndex + POST_TELEPORT_IMMEDIATE_SWEEP_FRAMES;
        }
        boolean inTeleportSweepWindow =
                hardTeleport || frameIndex <= postTeleportImmediateSweepUntilFrame;
        boolean movedChunk =
                lastRetentionCamSecX == Integer.MIN_VALUE
                        || camSecX != lastRetentionCamSecX
                        || camSecZ != lastRetentionCamSecZ;
        boolean periodicSweepDue =
                lastRetentionSweepFrame == Long.MIN_VALUE
                        || (frameIndex - lastRetentionSweepFrame)
                                >= PERIODIC_RETENTION_SWEEP_INTERVAL_FRAMES;
        lastRetentionCamX = camX;
        lastRetentionCamZ = camZ;
        if (!inTeleportSweepWindow && !movedChunk && !periodicSweepDue) {
            return;
        }
        lastRetentionSweepFrame = frameIndex;
        lastRetentionCamSecX = camSecX;
        lastRetentionCamSecZ = camSecZ;
        // Keep macro LODs across 360-deg horizon [0 .. max(liveRd, effectiveHorizonDist) + 2].
        // Keep ordinary L0_LIVE strictly bounded to liveRd + 2, and ONLY exempt columns explicitly
        // tracked in RetainedLod0HandoffTracker within liveRd + 6 while VRAM utilization < 75%
        // (bypassed on teleport).
        int horizonDist = LodParameterSolver.effectiveHorizonDistanceChunks(config);
        int retentionDist = Math.max(liveRdChunks, horizonDist) + HORIZON_UNLOAD_MARGIN_CHUNKS + 1;
        double maxUtil = arena.maxPoolUtilization();
        int effectiveLiveRd =
                liveRdChunks > 0
                        ? LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(
                                config, liveRdChunks)
                        : 0;
        int maxLod0Dist = liveRdChunks <= 0 ? retentionDist : (effectiveLiveRd + 2);
        int maxRetainedLod0Dist =
                liveRdChunks <= 0
                        ? retentionDist
                        : Math.min(
                                retentionDist,
                                effectiveLiveRd
                                        + RetainedLod0HandoffTracker.MAX_RETAIN_MARGIN_CHUNKS);
        ArenaEvictionListener listener = arenaEvictionListener;
        ArenaEvictionListener retainedChecker =
                (!inTeleportSweepWindow
                                && liveRdChunks > 0
                                && maxUtil < VmaRegionArena.PRESSURE_LOW_WATER
                                && listener != null
                                && listener.hasRetainedLod0Columns())
                        ? listener
                        : null;
        long graceFrames =
                inTeleportSweepWindow ? 0L : VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES;
        int evicted =
                arena.evictLod0OutOfRetentionWithGraceByNode(
                        retentionDist,
                        retentionDist,
                        retentionDist,
                        maxLod0Dist,
                        frameIndex,
                        graceFrames,
                        nk ->
                                frustumPlanes != null
                                        && SectionFrustumCuller.intersectsNode(
                                                frustumPlanes, nk, camX, camY, camZ),
                        (sx, sy, sz) -> {
                            int rawCheb = Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ));
                            if (retainedChecker != null
                                    && rawCheb > maxLod0Dist
                                    && rawCheb <= maxRetainedLod0Dist
                                    && retainedChecker.isRetainedLod0Column(sx, sz)) {
                                return maxLod0Dist;
                            }
                            return rawCheb;
                        });
        if (evicted > 0) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
    }

    int prepareSectionDispatch(
            Minecraft mc,
            ConfigTable config,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            long frameIndex,
            RenderDebugFilter renderFilter,
            float angularVelocityDegPerSec) {
        return prepareSectionDispatch(
                mc,
                config,
                frustumPlanes,
                camX,
                camY,
                camZ,
                frameIndex,
                renderFilter,
                angularVelocityDegPerSec,
                false);
    }

    int prepareSectionDispatch(
            Minecraft mc,
            ConfigTable config,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            long frameIndex,
            RenderDebugFilter renderFilter,
            float angularVelocityDegPerSec,
            boolean streamingFrozen) {
        return prepareSectionDispatch(
                mc,
                config,
                frustumPlanes,
                camX,
                camY,
                camZ,
                frameIndex,
                renderFilter,
                angularVelocityDegPerSec,
                streamingFrozen,
                false);
    }

    int prepareSectionDispatch(
            Minecraft mc,
            ConfigTable config,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            long frameIndex,
            RenderDebugFilter renderFilter,
            float angularVelocityDegPerSec,
            boolean streamingFrozen,
            boolean cameraUnderSolidRoof) {
        if (arena == null || closed) {
            lastDispatchedSectionSlots = 0;
            pendingUploadHybridSlots = false;
            pendingUploadFallbackSort = false;
            return 0;
        }
        boolean bypassCaveCulling =
                streamingFrozen || shouldBypassCaveCulling(mc, camX, camY, camZ);
        int liveRd =
                (mc != null && mc.options != null) ? mc.options.getEffectiveRenderDistance() : 12;
        int bfsCap = Math.clamp(liveRd, 6, 8);
        int effectiveMaxFrustumDist =
                Math.max(liveRd, LodParameterSolver.effectiveHorizonDistanceChunks(config));
        if (streamingFrozen) {
            effectiveMaxFrustumDist = Math.max(effectiveMaxFrustumDist * 2 + 32, 256);
        }
        int dispatchedSections =
                vanillaVisibilityBridge.preparePrimaryCameraDispatch(
                        arena,
                        bfsCap,
                        effectiveMaxFrustumDist,
                        frustumPlanes,
                        camX,
                        camY,
                        camZ,
                        compactDispatchSlots,
                        bypassCaveCulling,
                        renderFilter,
                        angularVelocityDegPerSec,
                        cameraUnderSolidRoof);
        boolean useHybridSlots = dispatchedSections >= 0;
        pendingUploadHybridSlots =
                useHybridSlots
                        && (sectionSortDirty || !vanillaVisibilityBridge.wasLastDispatchClean());
        pendingUploadFallbackSort = !useHybridSlots;
        pendingPrevSortDirty = sectionSortDirty;
        if (useHybridSlots) {
            double maxUtil = arena.maxPoolUtilization();
            // Skip LRU slot touches completely below 60% VRAM utilization (40%+ free headroom, no
            // pressure).
            if (maxUtil >= 0.60) {
                if (dispatchedSections > 256) {
                    // HOT_SECTION_PROTECTION_FRAMES is 180 frames; widen rolling stripe to 16 under
                    // low
                    // VRAM pressure (< 70%) and tighten back to 4 under pressure to cut L3 cache
                    // misses 4x.
                    int stride = maxUtil < 0.70 ? 16 : 4;
                    arena.touchSectionSlotsStrided(
                            compactDispatchSlots,
                            dispatchedSections,
                            frameIndex,
                            stride,
                            (int) (frameIndex & (stride - 1)));
                } else {
                    arena.touchSectionSlots(compactDispatchSlots, dispatchedSections, frameIndex);
                }
            }
        } else {
            dispatchedSections = arena.activeSectionSlotBound();
        }
        sectionSortDirty = false;
        lastDispatchedSectionSlots = dispatchedSections;
        return dispatchedSections;
    }

    /**
     * Returns {@code true} if {@link #flushSectionOrderTransfers} will write a fresh {@code
     * SECTION_ORDER} buffer this frame.
     */
    boolean willUploadSectionOrder(double camX, double camY, double camZ, int dispatchedSections) {
        if (arena == null || closed || dispatchedSections <= 0) {
            return false;
        }
        if (pendingUploadHybridSlots) {
            return true;
        }
        return pendingUploadFallbackSort
                && sectionSortOrder.needsResort(
                        camX, camY, camZ, dispatchedSections, pendingPrevSortDirty);
    }

    void flushSectionOrderTransfers(
            VkCommandBuffer cmd,
            VmaVulkanRuntime runtime,
            double camX,
            double camY,
            double camZ,
            int dispatchedSections) {
        if (arena == null || runtime == null || closed) {
            return;
        }
        if (pendingUploadHybridSlots) {
            sectionOrderSink.bind(cmd, runtime);
            try {
                sectionSortOrder.uploadFilteredSlots(
                        runtime.activeSectionOrder().buffer(),
                        compactDispatchSlots,
                        dispatchedSections,
                        sectionOrderSink);
            } finally {
                sectionOrderSink.unbind();
            }
        } else if (pendingUploadFallbackSort) {
            sectionOrderSink.bind(cmd, runtime);
            try {
                sectionSortOrder.updateAndUpload(
                        runtime.activeSectionOrder().buffer(),
                        camX,
                        camY,
                        camZ,
                        dispatchedSections,
                        arena,
                        pendingPrevSortDirty,
                        sectionOrderSink);
            } finally {
                sectionOrderSink.unbind();
            }
        }
    }

    void evictChunkColumn(int chunkX, int chunkZ) {
        if (arena == null || closed) {
            return;
        }
        if (arena.evictChunkColumn(chunkX, chunkZ) > 0) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
    }

    void resetWorld() {
        horizonWorldEpoch++;
        horizonController.resetForEpoch(horizonWorldEpoch);
        if (arena != null && !closed) {
            arena.reset();
            sectionSortDirty = true;
        }
        vanillaVisibilityBridge.reset();
        sectionSortOrder.reset();
        gpuVisibilityFeedback.reset();
        allocatedQuadSlots = 0;
        lastDispatchedSectionSlots = 0;
        lastRetentionCamSecX = Integer.MIN_VALUE;
        lastRetentionCamSecZ = Integer.MIN_VALUE;
        lastRetentionCamX = Double.NaN;
        lastRetentionCamZ = Double.NaN;
        postTeleportImmediateSweepUntilFrame = Long.MIN_VALUE;
        lastRetentionCheckFrame = Long.MIN_VALUE;
        lastRetentionSweepFrame = Long.MIN_VALUE;
        lastVisibilityPollFrame = Long.MIN_VALUE;
        lastHorizonStepCamX = Double.NaN;
        lastHorizonStepReadableVer = Long.MIN_VALUE;
        lastHorizonStepMaskVer = Long.MIN_VALUE;
        lastHorizonStepClipmapLodScale = Float.NaN;
        horizonConsecutiveQuietFrames = 3;
        lastObservedBaselineFovDeg = Float.NaN;
        lastObservedLiveFovDeg = Float.NaN;
        sectionUploadController.resetFirstUploadLog();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        gpuVisibilityFeedback.reset();
        if (arena != null) {
            arena.close();
            arena = null;
        }
    }

    private static final class ReusableSectionOrderSink
            implements SectionSortOrder.ChunkUploadSink {
        private VkCommandBuffer cmd;
        private VmaVulkanRuntime runtime;

        void bind(VkCommandBuffer cmd, VmaVulkanRuntime runtime) {
            this.cmd = cmd;
            this.runtime = runtime;
        }

        void unbind() {
            this.cmd = null;
            this.runtime = null;
        }

        @Override
        public void updateBuffer(long dstBuffer, long dstOffset, java.nio.ByteBuffer data) {
            runtime.writeBufferOrUpdate(cmd, runtime.activeSectionOrder(), dstOffset, data);
        }
    }

    private boolean shouldBypassCaveCulling(Minecraft mc, double camX, double camY, double camZ) {
        if (mc == null || mc.level == null) {
            return false;
        }
        if (!mc.smartCull || (mc.player != null && mc.player.isSpectator())) {
            return true;
        }
        int by = (int) Math.floor(camY);
        if (by < mc.level.getMinY() || by >= mc.level.getMaxY()) {
            return false;
        }
        caveProbePos.set((int) Math.floor(camX), by, (int) Math.floor(camZ));
        return mc.level.getBlockState(caveProbePos).isSolidRender();
    }
}
