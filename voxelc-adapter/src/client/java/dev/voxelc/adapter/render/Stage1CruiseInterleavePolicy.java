package dev.voxelc.adapter.render;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.lod.control.CutSetSolverPacingState;

/**
 * Pure 2-phase Stage-1 frame-pacing interleaving policy and wall-clock horizontal speed tracker for
 * {@link WorldStreamingStage1Coordinator}.
 *
 * <p>On calm warm cruise frames ({@code < 38 m/s} horizontal speed, {@code VRAM < 75%}, no
 * high-priority block edits, not bootstrapping/frozen/teleporting), separates {@code
 * pumpMainThreadSnapshots} and {@code CutSetMaskSolver}/{@code RetainedLod0Handoff} across
 * alternating even/odd frames (~58 Hz each at 115 FPS) so both keep their full unstarved budgets
 * without stacking on the same Render-Thread frame. High-speed flight ({@code 45 m/s} cold
 * frontier, {@code 90 m/s} Leg D sprint), teleports, bootstrap, arena pressure, and high-priority
 * edits bypass immediately to {@link PhasePlan#RUN_BOTH}.
 */
final class Stage1CruiseInterleavePolicy {

    /**
     * Horizontal flight speed threshold ({@code 38 m/s}) separating calm cruise from fast/sprint
     * flight.
     */
    static final double FAST_BYPASS_SPEED_MPS = 38.0;

    /**
     * Cold terrain streaming backlog ({@code > 512} pending sections) bypassing calm cruise
     * interleaving to {@code RUN_BOTH + FULL}.
     */
    static final int COLD_TERRAIN_PENDING_BYPASS_THRESHOLD = 512;

    /**
     * Horizontal speed ceiling ({@code 4 m/s}) for stationary world-join/teleport {@code L0}
     * catch-up bursts.
     */
    static final double STATIONARY_L0_CATCHUP_MAX_SPEED_MPS = 4.0;

    /**
     * Minimum in-range dirty {@code L0} sections required alongside {@code dirtyCount > 512} to
     * engage catch-up.
     */
    static final int STATIONARY_L0_CATCHUP_DIRTY_THRESHOLD = 256;

    /**
     * Baseline unrendered visible surface floor unlocking {@link Stage1Regime#CATCHUP_BURST}
     * without cave false-triggers.
     */
    static final int COLD_UNRENDERED_SURFACE_BURST_THRESHOLD = 512;

    /**
     * Scales the cold unrendered-surface burst threshold linearly with live RD so normal RD=16/24
     * cruise crescents stay interleaved.
     */
    static int resolveColdSurfaceBurstThreshold(int liveRdChunks) {
        return Math.max(COLD_UNRENDERED_SURFACE_BURST_THRESHOLD, Math.max(0, liveRdChunks) * 40);
    }

    /**
     * Cold horizon archive/near-ring backlog ({@code > 32} pending jobs) bypassing calm cruise
     * interleaving to {@code RUN_BOTH + FULL}.
     */
    static final int COLD_HORIZON_BACKLOG_BYPASS_THRESHOLD = 32;

    /**
     * Retained column count above which the solver/handoff phase takes immediate priority during
     * cruise.
     */
    static final int RETAINED_SOLVER_PRIORITY_THRESHOLD = 64;

    /**
     * Maximum consecutive skipped snapshot frames before yielding one snapshot frame (prevents
     * border-jiggle starvation).
     */
    static final int MAX_CONSECUTIVE_SNAPSHOT_SKIPS = 3;

    /**
     * Maximum consecutive Phase-A coarsen-only ticks before yielding a Phase-B refine tick
     * (prevents border-jiggle starvation).
     */
    static final int MAX_CONSECUTIVE_COARSEN_ONLY_TICKS = 2;

    private static final int SPEED_RING_SLOTS = 6;
    private static final long SPEED_BUCKET_NANOS = 100_000_000L;
    private static final long MIN_WINDOW_NANOS = 80_000_000L;
    private static final double TELEPORT_RESET_DIST_SQ = 64.0 * 64.0;
    private static final double INSTANT_SPRINT_STEP_SQ = 4.0 * 4.0;
    private static final double SETTLED_CRUISE_SPRINT_STEP_SQ = 6.5 * 6.5;
    private static final long INSTANT_SPRINT_HOLD_NANOS = 500_000_000L;
    private static final double INSTANT_SPRINT_FLOOR_MPS = 50.0;

    /**
     * Holds {@code RUN_BOTH + FULL} for {@code 12.0 s} after {@code >= 38 m/s} flight (or {@code >=
     * 4.0 m} step) so cold-flight yaw-sweep/settle pauses stay unstarved at O(1) cost.
     */
    static final long FAST_FLIGHT_HOLD_NANOS = 12_000_000_000L;

    private static final double VERTICAL_MOVE_MIN_DELTA = 0.05;
    private static final long VERTICAL_MOVE_HOLD_NANOS = 500_000_000L;
    private static final long SLOW_VERTICAL_MOVE_HOLD_NANOS = 200_000_000L;
    private static final float ANGULAR_MOVE_MIN_OMEGA_DEG_PER_SEC = 5.0f;
    private static final long ANGULAR_MOVE_HOLD_NANOS = 250_000_000L;
    private static final double SLOW_FRAME_DT_SEC_THRESHOLD = 0.018;
    static final int STATIONARY_HEAVY_DIRTY_BACKLOG_THRESHOLD = 512;
    private static final double STATIONARY_HORIZ_SPEED_EPS = 0.5;
    private static final double HORIZ_MOVE_STEP_SQ_EPS = 0.05 * 0.05;
    static final long STATIONARY_IDLE_DETECT_NANOS = 180_000_000L;
    private static final long WORLD_JOIN_ARM_TIMEOUT_NANOS = 4_000_000_000L;
    static final int MAX_BOOTSTRAP_VIEW_CENTER_ANCHOR_FRAMES = 60;
    private static final int BOOTSTRAP_ANCHOR_MIN_CHEB_CHUNKS = 8;

    /** Unified top-level Stage-1 operating regime driving both interleaving and RT budgets. */
    enum Stage1Regime {
        CALM_INTERLEAVED,
        CATCHUP_BURST,
        PRESSURE_RECOVERY
    }

    private enum CatchupLatchState {
        IDLE,
        ARMED,
        DRAINING
    }

    enum PhasePlan {
        RUN_BOTH(true, true, false),
        SNAPSHOT_ONLY(true, false, true),
        SOLVER_ONLY(false, true, true);

        private final boolean runSnapshots;
        private final boolean runSolver;
        private final boolean interleaved;

        PhasePlan(boolean runSnapshots, boolean runSolver, boolean interleaved) {
            this.runSnapshots = runSnapshots;
            this.runSolver = runSolver;
            this.interleaved = interleaved;
        }

        boolean runSnapshots() {
            return runSnapshots;
        }

        boolean runSolver() {
            return runSolver;
        }

        boolean interleaved() {
            return interleaved;
        }
    }

    private final double[] ringX = new double[SPEED_RING_SLOTS];
    private final double[] ringZ = new double[SPEED_RING_SLOTS];
    private final long[] ringNanos = new long[SPEED_RING_SLOTS];
    private int ringHead;
    private int sampleCount;
    private double lastX = Double.NaN;
    private double lastY = Double.NaN;
    private double lastZ = Double.NaN;
    private long instantSprintUntilNanos = Long.MIN_VALUE;
    private long fastFlightBypassUntilNanos = Long.MIN_VALUE;
    private long verticalMoveUntilNanos = Long.MIN_VALUE;
    private long slowVerticalMoveUntilNanos = Long.MIN_VALUE;
    private float prevCamFwdX;
    private float prevCamFwdY;
    private float prevCamFwdZ;
    private boolean hasPrevCamFwd;
    private long angularMoveUntilNanos = Long.MIN_VALUE;
    private double smoothedFrameDtSec = 1.0 / 60.0;
    private boolean stationaryHeavyDrainLatched;
    private long lastHorizMoveNanos = Long.MIN_VALUE;
    private long lastSpeedSampleNanos = Long.MIN_VALUE;
    private double cachedHorizSpeedMps;
    private int consecutiveFastSpeedBuckets;
    private int consecutiveSnapshotSkips;
    private boolean nextSolverPhaseRefine;
    private int consecutiveCoarsenOnlyTicks;
    private boolean pendingMovedChunkForSolver;
    private boolean lastHorizonStepPendingWork;
    private CatchupLatchState catchupLatchState = CatchupLatchState.ARMED;
    private long catchupArmedAtNanos = Long.MIN_VALUE;
    private boolean hasPendingInitialViewCenter;
    private int pendingInitialViewCenterCx;
    private int pendingInitialViewCenterCz;
    private int bootstrapAnchorFramesRemaining;

    void reset() {
        ringHead = 0;
        sampleCount = 0;
        lastX = Double.NaN;
        lastY = Double.NaN;
        lastZ = Double.NaN;
        instantSprintUntilNanos = Long.MIN_VALUE;
        fastFlightBypassUntilNanos = Long.MIN_VALUE;
        verticalMoveUntilNanos = Long.MIN_VALUE;
        slowVerticalMoveUntilNanos = Long.MIN_VALUE;
        angularMoveUntilNanos = Long.MIN_VALUE;
        hasPrevCamFwd = false;
        smoothedFrameDtSec = 1.0 / 60.0;
        stationaryHeavyDrainLatched = false;
        lastHorizMoveNanos = Long.MIN_VALUE;
        lastSpeedSampleNanos = Long.MIN_VALUE;
        cachedHorizSpeedMps = 0.0;
        consecutiveFastSpeedBuckets = 0;
        consecutiveSnapshotSkips = 0;
        nextSolverPhaseRefine = false;
        consecutiveCoarsenOnlyTicks = 0;
        pendingMovedChunkForSolver = false;
        lastHorizonStepPendingWork = false;
        catchupLatchState = CatchupLatchState.ARMED;
        catchupArmedAtNanos = Long.MIN_VALUE;
        hasPendingInitialViewCenter = false;
        bootstrapAnchorFramesRemaining = 0;
    }

    /**
     * Records Vanilla's initial chunk view center so pre-spawn {@code (0,0)} frames anchor LOD at
     * spawn.
     */
    void recordInitialViewCenter(int chunkX, int chunkZ) {
        this.hasPendingInitialViewCenter = true;
        this.pendingInitialViewCenterCx = chunkX;
        this.pendingInitialViewCenterCz = chunkZ;
        this.bootstrapAnchorFramesRemaining = MAX_BOOTSTRAP_VIEW_CENTER_ANCHOR_FRAMES;
    }

    /**
     * Returns {@code true} during initial world-join frames when {@code LocalPlayer} has not yet
     * received {@code ClientboundPlayerPositionPacket} (so {@code camFrame} still sits near {@code
     * (0, 0)} while {@code ClientChunkCache.updateViewCenter} already delivered the true spawn
     * chunk far away).
     */
    boolean shouldAnchorBootstrapAtInitialViewCenter(
            double rawCamX, double rawCamZ, boolean streamingFrozen) {
        if (!hasPendingInitialViewCenter || streamingFrozen) {
            return false;
        }
        boolean camAtOrigin = Math.abs(rawCamX) < 16.0 && Math.abs(rawCamZ) < 16.0;
        boolean spawnFarFromOrigin =
                Math.max(Math.abs(pendingInitialViewCenterCx), Math.abs(pendingInitialViewCenterCz))
                        >= BOOTSTRAP_ANCHOR_MIN_CHEB_CHUNKS;
        if (!camAtOrigin || !spawnFarFromOrigin || bootstrapAnchorFramesRemaining <= 0) {
            hasPendingInitialViewCenter = false;
            bootstrapAnchorFramesRemaining = 0;
            return false;
        }
        bootstrapAnchorFramesRemaining--;
        return true;
    }

    double pendingInitialViewCenterBlockX() {
        return (pendingInitialViewCenterCx << 4) + 8.0;
    }

    double pendingInitialViewCenterBlockZ() {
        return (pendingInitialViewCenterCz << 4) + 8.0;
    }

    /** Arms the one-shot stationary {@code L0} catch-up latch on world join or long teleport. */
    void armWorldJoinL0Catchup(long nowNanos) {
        this.catchupLatchState = CatchupLatchState.ARMED;
        this.catchupArmedAtNanos = nowNanos;
    }

    /**
     * Records whether the latest solver step still has pending horizon work (used for stationary
     * settle convergence).
     */
    void recordHorizonPendingWork(boolean hasPendingWork) {
        this.lastHorizonStepPendingWork = hasPendingWork;
    }

    /**
     * Returns {@code true} while vertical motion hold is active (keeps Leg C dives interleaved).
     */
    boolean isVerticalMoveActive() {
        return verticalMoveUntilNanos != Long.MIN_VALUE
                && lastSpeedSampleNanos != Long.MIN_VALUE
                && lastSpeedSampleNanos < verticalMoveUntilNanos;
    }

    /** Returns {@code true} while the 12s post-fast-flight burst hold is active. */
    boolean isFastFlightHoldActive() {
        return fastFlightBypassUntilNanos != Long.MIN_VALUE
                && lastSpeedSampleNanos != Long.MIN_VALUE
                && lastSpeedSampleNanos < fastFlightBypassUntilNanos;
    }

    /**
     * Resolves the unified {@link Stage1Regime} so phase interleaving, Stage-1 RT deadline,
     * snapshot burst mode, and solver ceiling stay strictly synchronized.
     */
    Stage1Regime resolveRegime(
            boolean streamingFrozen,
            boolean initialBootstrap,
            boolean inTeleportGrace,
            double maxArenaUtil,
            double horizSpeedMps,
            boolean hasHighPrioDirty,
            boolean surfaceBacklogBurst,
            int horizonBacklogCount) {
        if (maxArenaUtil >= VmaRegionArena.PRESSURE_LOW_WATER) {
            return Stage1Regime.PRESSURE_RECOVERY;
        }
        if (streamingFrozen) {
            return Stage1Regime.CALM_INTERLEAVED;
        }
        if (initialBootstrap
                || inTeleportGrace
                || hasHighPrioDirty
                || horizSpeedMps >= FAST_BYPASS_SPEED_MPS
                || isFastFlightHoldActive()
                || surfaceBacklogBurst
                || horizonBacklogCount > COLD_HORIZON_BACKLOG_BYPASS_THRESHOLD) {
            return Stage1Regime.CATCHUP_BURST;
        }
        return Stage1Regime.CALM_INTERLEAVED;
    }

    /**
     * Returns {@code true} when an unfamiliar-area cold {@code L0} dirty storm ({@code >=
     * stormThreshold} in-range dirty sections) should lift Stage-1 from calm 0.48 ms interleaving
     * into {@code RUN_BOTH + FULL} catch-up even after prior flight has latched {@code
     * updateWorldJoinL0Catchup} to {@code IDLE}, while leaving warm 30 m/s cruise, Leg B stationary
     * yaw sweeps ({@code <= 800} dirty), Leg C vertical dives, and high-VRAM pressure frames
     * untouched.
     */
    static boolean isHeavyColdDirtyStorm(
            boolean streamingFrozen,
            boolean verticalMoveActive,
            double maxArenaUtil,
            int l0DirtyCount,
            int stormThreshold,
            boolean hasInRangeDirtyAtThreshold) {
        return !streamingFrozen
                && !verticalMoveActive
                && maxArenaUtil < VmaRegionArena.PRESSURE_LOW_WATER
                && l0DirtyCount >= stormThreshold
                && hasInRangeDirtyAtThreshold;
    }

    /**
     * Stateful 3-state one-shot latch ({@code ARMED -> DRAINING -> IDLE}) accelerating stationary
     * {@code L0} catch-up ONLY during initial world join or post-teleport bootstrap: survives the
     * brief {@code dirty == 0} gap right after teleport while the server sends destination chunks,
     * activates once backlog arrives, and permanently latches {@code IDLE} once converged or
     * horizontal movement begins (never firing on warm Leg A cruise, Leg B yaw sweep, or Leg C
     * dive).
     */
    boolean updateWorldJoinL0Catchup(
            long nowNanos,
            boolean streamingFrozen,
            double horizSpeedMps,
            double maxArenaUtil,
            int l0ResidentCount,
            int l0DirtyCount,
            boolean hasUnlitBacklog,
            boolean hasInRangeDirtyBacklog) {
        if (catchupLatchState == CatchupLatchState.IDLE) {
            return false;
        }
        if (horizSpeedMps >= STATIONARY_L0_CATCHUP_MAX_SPEED_MPS) {
            catchupLatchState = CatchupLatchState.IDLE;
            return false;
        }
        if (catchupLatchState == CatchupLatchState.ARMED) {
            if (l0DirtyCount > COLD_TERRAIN_PENDING_BYPASS_THRESHOLD || hasUnlitBacklog) {
                catchupLatchState = CatchupLatchState.DRAINING;
            } else {
                if (catchupArmedAtNanos == Long.MIN_VALUE) {
                    catchupArmedAtNanos = nowNanos;
                } else if ((nowNanos - catchupArmedAtNanos) >= WORLD_JOIN_ARM_TIMEOUT_NANOS) {
                    catchupLatchState = CatchupLatchState.IDLE;
                }
                return false;
            }
        }
        if (l0ResidentCount >= 512
                && l0DirtyCount <= STATIONARY_L0_CATCHUP_DIRTY_THRESHOLD
                && !hasUnlitBacklog) {
            catchupLatchState = CatchupLatchState.IDLE;
            return false;
        }
        if (streamingFrozen
                || isVerticalMoveActive()
                || maxArenaUtil >= VmaRegionArena.PRESSURE_LOW_WATER) {
            return false;
        }
        return l0DirtyCount > COLD_TERRAIN_PENDING_BYPASS_THRESHOLD && hasInRangeDirtyBacklog;
    }

    boolean isAngularMoveActive() {
        return angularMoveUntilNanos != Long.MIN_VALUE
                && lastSpeedSampleNanos != Long.MIN_VALUE
                && lastSpeedSampleNanos < angularMoveUntilNanos;
    }

    /** Tracks smoothed frame interval so stationary burst catch-up engages below ~55.5 FPS. */
    void updateFrameDtSec(double dtSec) {
        if (Double.isFinite(dtSec) && dtSec > 0.0) {
            smoothedFrameDtSec = smoothedFrameDtSec * 0.8 + Math.clamp(dtSec, 0.001, 0.25) * 0.2;
        }
    }

    boolean isSlowFramePacing() {
        return smoothedFrameDtSec >= SLOW_FRAME_DT_SEC_THRESHOLD;
    }

    /**
     * Returns {@code true} when horizontal movement has ceased: either the 500 ms windowed speed is
     * below {@link #STATIONARY_HORIZ_SPEED_EPS} or no XZ step {@code >= 0.05 m} occurred for at
     * least {@link #STATIONARY_IDLE_DETECT_NANOS} ({@code 180 ms}, safely above 10 Hz cruise pose
     * intervals).
     */
    boolean isHorizontallyStationary(double horizSpeedMps) {
        if (horizSpeedMps < STATIONARY_HORIZ_SPEED_EPS) {
            return true;
        }
        return lastHorizMoveNanos != Long.MIN_VALUE
                && lastSpeedSampleNanos != Long.MIN_VALUE
                && (lastSpeedSampleNanos - lastHorizMoveNanos) >= STATIONARY_IDLE_DETECT_NANOS;
    }

    /**
     * Expands the horizon solver's per-frame upload ceiling ONLY for bootstrap, teleport grace, or
     * fast flight ({@code >= 38 m/s} / 12 s hold) so L0 surface storms never disable staged column
     * uploads during calm cruise.
     */
    boolean shouldExpandSolverCeiling(
            boolean initialBootstrap, boolean inTeleportGrace, double horizSpeedMps) {
        return initialBootstrap
                || inTeleportGrace
                || horizSpeedMps >= FAST_BYPASS_SPEED_MPS
                || isFastFlightHoldActive();
    }

    /**
     * Returns {@code true} when sustained slow frame pacing ({@code <= ~55.5 FPS}, {@code >= 18 ms}
     * EMA) or a latched heavy stationary backlog needs expanded dirty-drain budgets to preserve
     * wall-clock settle convergence without inflating high-FPS cruise {@code p99}.
     */
    boolean isSlowFrameStationaryDrain(
            boolean streamingFrozen, double maxArenaUtil, double horizSpeedMps, int l0DirtyCount) {
        boolean slowVertActive =
                slowVerticalMoveUntilNanos != Long.MIN_VALUE
                        && lastSpeedSampleNanos != Long.MIN_VALUE
                        && lastSpeedSampleNanos < slowVerticalMoveUntilNanos;
        boolean stationaryEligible =
                !streamingFrozen
                        && !slowVertActive
                        && !isAngularMoveActive()
                        && maxArenaUtil < VmaRegionArena.PRESSURE_LOW_WATER
                        && isHorizontallyStationary(horizSpeedMps)
                        && l0DirtyCount > 0;
        if (!stationaryEligible) {
            stationaryHeavyDrainLatched = false;
            return false;
        }
        if (l0DirtyCount >= STATIONARY_HEAVY_DIRTY_BACKLOG_THRESHOLD) {
            stationaryHeavyDrainLatched = true;
        }
        return isSlowFramePacing() || stationaryHeavyDrainLatched;
    }

    boolean isStationaryHeavyDrainLatched() {
        return stationaryHeavyDrainLatched;
    }

    /**
     * Tracks vertical Y motion so vertical dives (e.g. Leg C Y=400->110) stay interleaved rather
     * than triggering stationary settle bypass.
     */
    void updateVerticalMotion(double camY, long nowNanos) {
        if (!Double.isNaN(lastY) && Math.abs(camY - lastY) >= VERTICAL_MOVE_MIN_DELTA) {
            verticalMoveUntilNanos = nowNanos + VERTICAL_MOVE_HOLD_NANOS;
            slowVerticalMoveUntilNanos = nowNanos + SLOW_VERTICAL_MOVE_HOLD_NANOS;
        } else {
            if (verticalMoveUntilNanos != Long.MIN_VALUE && nowNanos >= verticalMoveUntilNanos) {
                verticalMoveUntilNanos = Long.MIN_VALUE;
            }
            if (slowVerticalMoveUntilNanos != Long.MIN_VALUE
                    && nowNanos >= slowVerticalMoveUntilNanos) {
                slowVerticalMoveUntilNanos = Long.MIN_VALUE;
            }
        }
        lastY = camY;
    }

    /** Computes camera angular speed (deg/s) from successive unit forward vectors. */
    float computeAngularVelocityDegPerSec(float fx, float fy, float fz, double dtSec) {
        float lenSq = fx * fx + fy * fy + fz * fz;
        if (!Float.isFinite(lenSq) || lenSq <= 1e-8f) {
            return 0.0f;
        }
        float inv = (float) (1.0 / Math.sqrt(lenSq));
        fx *= inv;
        fy *= inv;
        fz *= inv;
        float omega = 0.0f;
        if (hasPrevCamFwd && dtSec > 1e-4) {
            double dot =
                    Math.clamp(fx * prevCamFwdX + fy * prevCamFwdY + fz * prevCamFwdZ, -1.0, 1.0);
            omega = (float) (Math.toDegrees(Math.acos(dot)) / Math.max(dtSec, 1.0 / 240.0));
        }
        prevCamFwdX = fx;
        prevCamFwdY = fy;
        prevCamFwdZ = fz;
        hasPrevCamFwd = true;
        return omega;
    }

    /**
     * Tracks in-place yaw/pitch rotation so rapid 360-degree yaw sweeps (e.g. Leg B) stay
     * budget-bounded rather than triggering stationary dirty-drain bursts.
     */
    void updateAngularMotion(float omegaDegPerSec, long nowNanos) {
        if (Float.isFinite(omegaDegPerSec)
                && Math.abs(omegaDegPerSec) >= ANGULAR_MOVE_MIN_OMEGA_DEG_PER_SEC) {
            angularMoveUntilNanos = nowNanos + ANGULAR_MOVE_HOLD_NANOS;
        } else if (angularMoveUntilNanos != Long.MIN_VALUE && nowNanos >= angularMoveUntilNanos) {
            angularMoveUntilNanos = Long.MIN_VALUE;
        }
    }

    /**
     * Updates the {@code 500 ms} wall-clock horizontal XZ speed estimate using {@code nowNanos}.
     * Robust against 10 Hz / 20 TPS discrete pose steps where per-frame velocity predictors spike.
     */
    double updateHorizontalSpeed(double camX, double camZ, long nowNanos) {
        if (sampleCount == 0 || Double.isNaN(lastX)) {
            seedRing(camX, camZ, nowNanos);
            return 0.0;
        }
        double dx = camX - lastX;
        double dz = camZ - lastZ;
        double stepDistSq = dx * dx + dz * dz;
        lastX = camX;
        lastZ = camZ;

        if (stepDistSq >= TELEPORT_RESET_DIST_SQ) {
            consecutiveFastSpeedBuckets = 0;
            seedRing(camX, camZ, nowNanos);
            return 0.0;
        }
        if (stepDistSq >= HORIZ_MOVE_STEP_SQ_EPS) {
            lastHorizMoveNanos = nowNanos;
        }
        double instantStepThresholdSq =
                (sampleCount >= SPEED_RING_SLOTS && cachedHorizSpeedMps < FAST_BYPASS_SPEED_MPS)
                        ? SETTLED_CRUISE_SPRINT_STEP_SQ
                        : INSTANT_SPRINT_STEP_SQ;
        if (stepDistSq >= instantStepThresholdSq) {
            instantSprintUntilNanos = nowNanos + INSTANT_SPRINT_HOLD_NANOS;
        } else if (instantSprintUntilNanos != Long.MIN_VALUE
                && nowNanos >= instantSprintUntilNanos) {
            instantSprintUntilNanos = Long.MIN_VALUE;
        }

        long headDelta = nowNanos - ringNanos[ringHead];
        if (headDelta < 0L) {
            consecutiveFastSpeedBuckets = 0;
            seedRing(camX, camZ, nowNanos);
            return 0.0;
        }
        boolean pushedBucket = false;
        if (headDelta >= SPEED_BUCKET_NANOS) {
            ringHead = (ringHead + 1) % SPEED_RING_SLOTS;
            ringX[ringHead] = camX;
            ringZ[ringHead] = camZ;
            ringNanos[ringHead] = nowNanos;
            if (sampleCount < SPEED_RING_SLOTS) {
                sampleCount++;
            }
            pushedBucket = true;
        }

        int oldestIdx = sampleCount < SPEED_RING_SLOTS ? 0 : ((ringHead + 1) % SPEED_RING_SLOTS);
        long spanNanos = nowNanos - ringNanos[oldestIdx];
        double speed =
                spanNanos >= MIN_WINDOW_NANOS
                        ? Math.hypot(camX - ringX[oldestIdx], camZ - ringZ[oldestIdx])
                                / (spanNanos * 1e-9)
                        : 0.0;
        lastSpeedSampleNanos = nowNanos;
        boolean instantSprintActive =
                instantSprintUntilNanos != Long.MIN_VALUE && nowNanos < instantSprintUntilNanos;
        if (instantSprintActive) {
            speed = Math.max(speed, INSTANT_SPRINT_FLOOR_MPS);
        }
        if (instantSprintActive) {
            fastFlightBypassUntilNanos = nowNanos + FAST_FLIGHT_HOLD_NANOS;
        } else if (sampleCount >= SPEED_RING_SLOTS && speed >= FAST_BYPASS_SPEED_MPS) {
            if (pushedBucket) {
                consecutiveFastSpeedBuckets++;
            }
            if (consecutiveFastSpeedBuckets >= 2) {
                fastFlightBypassUntilNanos = nowNanos + FAST_FLIGHT_HOLD_NANOS;
            }
        } else {
            if (pushedBucket) {
                consecutiveFastSpeedBuckets = 0;
            }
            if (fastFlightBypassUntilNanos != Long.MIN_VALUE
                    && nowNanos >= fastFlightBypassUntilNanos) {
                fastFlightBypassUntilNanos = Long.MIN_VALUE;
            }
        }
        cachedHorizSpeedMps = speed;
        return speed;
    }

    double horizontalSpeedBlocksPerSec() {
        return cachedHorizSpeedMps;
    }

    /**
     * Stateless decision helper for Stage-1 cruise interleaving (zero cold-backlog convenience
     * overload).
     */
    static PhasePlan decidePhase(
            long frameIndex,
            boolean streamingFrozen,
            boolean initialBootstrap,
            boolean inTeleportGrace,
            double maxArenaUtil,
            double speedBlocksPerSec,
            boolean hasHighPrioDirty,
            boolean movedChunk,
            int retainedCount) {
        return decidePhase(
                frameIndex,
                streamingFrozen,
                initialBootstrap,
                inTeleportGrace,
                maxArenaUtil,
                speedBlocksPerSec,
                hasHighPrioDirty,
                movedChunk,
                retainedCount,
                0,
                0);
    }

    /**
     * Stateless decision helper for Stage-1 cruise interleaving with cold streaming backlog bypass.
     */
    static PhasePlan decidePhase(
            long frameIndex,
            boolean streamingFrozen,
            boolean initialBootstrap,
            boolean inTeleportGrace,
            double maxArenaUtil,
            double speedBlocksPerSec,
            boolean hasHighPrioDirty,
            boolean movedChunk,
            int retainedCount,
            int terrainPendingCount,
            int horizonBacklogCount) {
        if (streamingFrozen
                || initialBootstrap
                || inTeleportGrace
                || maxArenaUtil >= VmaRegionArena.PRESSURE_LOW_WATER
                || speedBlocksPerSec >= FAST_BYPASS_SPEED_MPS
                || hasHighPrioDirty
                || terrainPendingCount > COLD_TERRAIN_PENDING_BYPASS_THRESHOLD
                || horizonBacklogCount > COLD_HORIZON_BACKLOG_BYPASS_THRESHOLD) {
            return PhasePlan.RUN_BOTH;
        }
        if (retainedCount > RETAINED_SOLVER_PRIORITY_THRESHOLD) {
            return PhasePlan.SOLVER_ONLY;
        }
        return (frameIndex & 1L) == 0L ? PhasePlan.SNAPSHOT_ONLY : PhasePlan.SOLVER_ONLY;
    }

    /**
     * Stateful wrapper enforcing {@link #MAX_CONSECUTIVE_SNAPSHOT_SKIPS} anti-starvation ceiling.
     */
    PhasePlan selectPhase(
            long frameIndex,
            boolean streamingFrozen,
            boolean initialBootstrap,
            boolean inTeleportGrace,
            double maxArenaUtil,
            double speedBlocksPerSec,
            boolean hasHighPrioDirty,
            boolean movedChunk,
            int retainedCount) {
        return selectPhase(
                frameIndex,
                streamingFrozen,
                initialBootstrap,
                inTeleportGrace,
                maxArenaUtil,
                speedBlocksPerSec,
                hasHighPrioDirty,
                movedChunk,
                retainedCount,
                0,
                0);
    }

    /**
     * Stateful wrapper enforcing {@link #MAX_CONSECUTIVE_SNAPSHOT_SKIPS} with cold streaming
     * backlog bypass.
     */
    PhasePlan selectPhase(
            long frameIndex,
            boolean streamingFrozen,
            boolean initialBootstrap,
            boolean inTeleportGrace,
            double maxArenaUtil,
            double speedBlocksPerSec,
            boolean hasHighPrioDirty,
            boolean movedChunk,
            int retainedCount,
            int terrainPendingCount,
            int horizonBacklogCount) {
        boolean cooldownActive =
                fastFlightBypassUntilNanos != Long.MIN_VALUE
                        && lastSpeedSampleNanos != Long.MIN_VALUE
                        && lastSpeedSampleNanos < fastFlightBypassUntilNanos;
        boolean verticalMoveActive =
                verticalMoveUntilNanos != Long.MIN_VALUE
                        && lastSpeedSampleNanos != Long.MIN_VALUE
                        && lastSpeedSampleNanos < verticalMoveUntilNanos;
        boolean slowVertActive =
                slowVerticalMoveUntilNanos != Long.MIN_VALUE
                        && lastSpeedSampleNanos != Long.MIN_VALUE
                        && lastSpeedSampleNanos < slowVerticalMoveUntilNanos;
        boolean stationaryPendingWork =
                (lastHorizonStepPendingWork || terrainPendingCount > 0)
                        && !(terrainPendingCount > 0 ? slowVertActive : verticalMoveActive)
                        && !isAngularMoveActive()
                        && isHorizontallyStationary(speedBlocksPerSec);
        double effectiveSpeed =
                (cooldownActive || stationaryPendingWork)
                        ? Math.max(speedBlocksPerSec, FAST_BYPASS_SPEED_MPS)
                        : speedBlocksPerSec;
        PhasePlan plan =
                decidePhase(
                        frameIndex,
                        streamingFrozen,
                        initialBootstrap,
                        inTeleportGrace,
                        maxArenaUtil,
                        effectiveSpeed,
                        hasHighPrioDirty,
                        movedChunk,
                        retainedCount,
                        terrainPendingCount,
                        horizonBacklogCount);
        if (plan == PhasePlan.SOLVER_ONLY
                && consecutiveSnapshotSkips >= MAX_CONSECUTIVE_SNAPSHOT_SKIPS) {
            consecutiveSnapshotSkips = 0;
            return PhasePlan.SNAPSHOT_ONLY;
        }
        if (plan.runSnapshots()) {
            consecutiveSnapshotSkips = 0;
        } else {
            consecutiveSnapshotSkips++;
        }
        if (movedChunk && !plan.runSolver()) {
            pendingMovedChunkForSolver = true;
        }
        return plan;
    }

    /**
     * Selects the 2-phase calm-cruise solver split for a frame whose Stage-1 {@link PhasePlan} runs
     * the solver: non-interleaved {@link PhasePlan#RUN_BOTH} frames and high retained backlogs
     * ({@code > 64}) always run {@link CutSetSolverPacingState.CruiseSolverPhase#FULL}; calm {@link
     * PhasePlan#SOLVER_ONLY} ticks alternate {@code COARSEN_AND_HANDOFF} (chunk crossing / even
     * solver tick) with {@code REFINE_AND_RETENTION} on the very next solver tick.
     */
    CutSetSolverPacingState.CruiseSolverPhase selectSolverPhase(
            PhasePlan plan, boolean movedChunk, int retainedCount) {
        if (plan == null || !plan.runSolver()) {
            return CutSetSolverPacingState.CruiseSolverPhase.FULL;
        }
        boolean effectiveMovedChunk = movedChunk || pendingMovedChunkForSolver;
        pendingMovedChunkForSolver = false;
        if (plan != PhasePlan.SOLVER_ONLY || retainedCount > RETAINED_SOLVER_PRIORITY_THRESHOLD) {
            nextSolverPhaseRefine = false;
            consecutiveCoarsenOnlyTicks = 0;
            return CutSetSolverPacingState.CruiseSolverPhase.FULL;
        }
        boolean preferCoarsen = effectiveMovedChunk || !nextSolverPhaseRefine;
        if (preferCoarsen && consecutiveCoarsenOnlyTicks < MAX_CONSECUTIVE_COARSEN_ONLY_TICKS) {
            nextSolverPhaseRefine = true;
            consecutiveCoarsenOnlyTicks++;
            return CutSetSolverPacingState.CruiseSolverPhase.COARSEN_AND_HANDOFF;
        }
        nextSolverPhaseRefine = false;
        consecutiveCoarsenOnlyTicks = 0;
        return CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION;
    }

    static long resolveStage1DeadlineOffsetNanos(
            boolean heavyStationary, boolean snapUploadBurst, long calmNanos, long burstNanos) {
        if (heavyStationary) {
            return burstNanos * 2L;
        }
        return snapUploadBurst ? burstNanos : calmNanos;
    }

    static int resolveEffectiveUploadBudget(
            int baseUploadBudget,
            int defaultMaxSnaps,
            boolean heavyStationary,
            boolean burstMinActive) {
        if (!burstMinActive) {
            return baseUploadBudget;
        }
        return Math.max(baseUploadBudget, defaultMaxSnaps * (heavyStationary ? 2 : 1));
    }

    /**
     * Returns {@code true} when {@code pruneL0EmptyMaskOutsideRadius} should run on the solver
     * frame ({@code FULL} or {@code retainedAfter > 64}); calm interleaved {@code
     * COARSEN_AND_HANDOFF} and {@code REFINE_AND_RETENTION} ticks offload pruning to the
     * alternating even {@code SNAPSHOT_ONLY} frame.
     */
    static boolean shouldPruneL0MaskOnSolverFrame(
            CutSetSolverPacingState.CruiseSolverPhase solverPhase, int retainedAfter) {
        return solverPhase == CutSetSolverPacingState.CruiseSolverPhase.FULL
                || retainedAfter > RETAINED_SOLVER_PRIORITY_THRESHOLD;
    }

    /**
     * Pure decision helper for deferring {@code evictRetentionSectionsIfDue} off calm interleaved
     * {@code COARSEN_AND_HANDOFF} and {@code REFINE_AND_RETENTION} frames onto the alternating even
     * {@link PhasePlan#SNAPSHOT_ONLY} frame while keeping {@code FULL}, bypass, high-retained, and
     * anti-starvation sweeps immediate.
     */
    static boolean shouldDeferRetentionSweep(
            CutSetSolverPacingState.CruiseSolverPhase solverPhase,
            boolean bypassEnvelope,
            boolean movedChunk,
            int retainedBefore,
            int retainedAfter,
            long stage1ElapsedNanos,
            long deferThresholdNanos,
            int consecutiveRetentionDefers,
            int maxConsecutiveDefers) {
        if (bypassEnvelope
                || retainedAfter > RETAINED_SOLVER_PRIORITY_THRESHOLD
                || consecutiveRetentionDefers >= maxConsecutiveDefers) {
            return false;
        }
        if (solverPhase != CutSetSolverPacingState.CruiseSolverPhase.FULL) {
            return true;
        }
        return retainedAfter == retainedBefore
                && ((!movedChunk && stage1ElapsedNanos > deferThresholdNanos)
                        || (movedChunk && retainedAfter == 0 && stage1ElapsedNanos > 350_000L));
    }

    private void seedRing(double camX, double camZ, long nowNanos) {
        ringHead = 0;
        sampleCount = 1;
        ringX[0] = camX;
        ringZ[0] = camZ;
        ringNanos[0] = nowNanos;
        lastX = camX;
        lastZ = camZ;
        instantSprintUntilNanos = Long.MIN_VALUE;
        fastFlightBypassUntilNanos = Long.MIN_VALUE;
        verticalMoveUntilNanos = Long.MIN_VALUE;
        slowVerticalMoveUntilNanos = Long.MIN_VALUE;
        angularMoveUntilNanos = Long.MIN_VALUE;
        stationaryHeavyDrainLatched = false;
        lastHorizMoveNanos = nowNanos;
        lastSpeedSampleNanos = nowNanos;
        cachedHorizSpeedMps = 0.0;
    }
}
