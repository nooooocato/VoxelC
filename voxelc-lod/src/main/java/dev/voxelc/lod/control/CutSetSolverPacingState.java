package dev.voxelc.lod.control;

import java.util.List;

/**
 * Stateful Render-Thread pacing and change-tracking state for {@link CutSetMaskSolver}, owned by
 * {@link NestedMonotoneResidencyController}.
 *
 * <p>Eliminates redundant full-cache sweeps on smooth moving frames without delaying urgent L0
 * precedence, RD-edge hole closure, or high-pressure coarsening:
 *
 * <ul>
 *   <li>Skips {@code reconcileL0Precedence} in O(1) whenever {@code l0Mask.mutationVersion()} and
 *       {@code cache.mutationVersion()} are unchanged and no prior urgent RD-edge work remains.
 *   <li>Gates full-cache {@code collectCoarsenCandidates} to {@code >= 4.0 m} camera movement,
 *       every {@code 8} moving frames, {@code pEvict >= 0.70}, zoom/radii change, or truncated
 *       retry.
 *   <li>Gates full-cache {@code admitPacedRefinements} to {@code >= 2.0 m} camera movement, every
 *       {@code 4} moving frames, {@code dataRevision}/cache/zoom/radii change, or pending retry.
 *   <li>Enforces a {@code 450 us} soft Render-Thread budget on non-urgent Phase 3/6 sweeps while
 *       never starving urgent Phase 1/2/5 safety paths.
 * </ul>
 */
public final class CutSetSolverPacingState {

    /** Default soft Render-Thread time budget ({@code 450 us}) for non-urgent Phase 3/6 scans. */
    static final long DEFAULT_SOFT_NON_URGENT_BUDGET_NANOS = 450_000L;

    /**
     * Max resident nodes inspected per frame during cruise rolling {@code admitPacedRefinements}
     * scan.
     */
    static final int MAX_REFINE_SCAN_PER_FRAME = 768;

    /**
     * Expanded refine slice during sprint flight ({@code >= 35 m/s}) bounded by {@link
     * #REFINE_SCAN_BUDGET_NANOS}.
     */
    static final int SPRINT_REFINE_SCAN_PER_FRAME = 3_072;

    /**
     * Dedicated per-frame scan cap over compact {@code ACTIVE SUPER} ({@code L2..L4}) nodes before
     * optional {@code fine1m}.
     */
    static final int MAX_ACTIVE_SUPER_SCAN_PER_FRAME = 1_024;

    /** Expanded {@code ACTIVE SUPER} scan cap during sprint flight ({@code >= 35 m/s}). */
    static final int SPRINT_ACTIVE_SUPER_SCAN_PER_FRAME = 4_096;

    /**
     * Max resident nodes inspected per frame during cruise rolling {@code collectCoarsenCandidates}
     * scan.
     */
    static final int MAX_COARSEN_SCAN_PER_FRAME = 1_024;

    /**
     * Expanded coarsen slice during sprint flight ({@code >= 35 m/s}) bounded by {@link
     * #COARSEN_SCAN_BUDGET_NANOS}.
     */
    static final int SPRINT_COARSEN_SCAN_PER_FRAME = 4_096;

    /** Dedicated Render-Thread time cap ({@code 150 us}) for rolling refine candidate scanning. */
    static final long REFINE_SCAN_BUDGET_NANOS = 150_000L;

    /** Dedicated Render-Thread time cap ({@code 250 us}) for committing grouped refinements. */
    static final long REFINE_COMMIT_BUDGET_NANOS = 250_000L;

    /** Dedicated Render-Thread time cap ({@code 150 us}) for rolling coarsen candidate scanning. */
    static final long COARSEN_SCAN_BUDGET_NANOS = 150_000L;

    /** Dedicated Render-Thread time cap ({@code 200 us}) for committing 0-B coarsen transitions. */
    static final long COARSEN_COMMIT_BUDGET_NANOS = 200_000L;

    /**
     * Dedicated Render-Thread time cap ({@code 100 us}) for incremental dormant super-node dataRev
     * sweeps.
     */
    static final long DORMANT_RECONCILE_BUDGET_NANOS = 100_000L;

    /**
     * Dedicated Render-Thread time cap ({@code 80 us}) for rolling {@code DERIVED -> NATIVE}
     * upgrade slices.
     */
    static final long DERIVED_UPGRADE_BUDGET_NANOS = 80_000L;

    /**
     * Minimum guaranteed structural scan floor ({@code 50 us}) when warm deadline expired before
     * refine scan.
     */
    static final long EXPIRED_REFINE_SCAN_FLOOR_NANOS = 50_000L;

    /**
     * Bounded probe ceiling ({@code 80 us}) for committing >= 1 structural refine group after warm
     * deadline expiry.
     */
    static final long EXPIRED_REFINE_COMMIT_FLOOR_NANOS = 80_000L;

    /**
     * Consecutive deadline-deferred refine frames before unlocking one bounded anti-livelock
     * forward-progress pass.
     */
    static final int MAX_CONSECUTIVE_REFINE_BUDGET_DEFERRALS = 3;

    /**
     * Shared total warm-frame solve ceiling ({@code 220 us}) across all non-urgent phases combined.
     */
    public static final long MAX_SHARED_WARM_SOLVE_BUDGET_NANOS = 220_000L;

    /**
     * Shared total post-teleport grace solve ceiling ({@code 1000 us}) preventing multi-ms teleport
     * spikes without starving VVL catchup.
     */
    public static final long MAX_TELEPORT_SOLVE_BUDGET_NANOS = 1_000_000L;

    /**
     * Minimum guaranteed scan budget ({@code 100 us}) for mandatory ring refinement during fast
     * flight.
     */
    static final long FAST_FLIGHT_MIN_REFINE_SCAN_BUDGET_NANOS = 100_000L;

    /**
     * Minimum guaranteed commit budget ({@code 120 us}) for mandatory ring refinement during fast
     * flight.
     */
    static final long FAST_FLIGHT_MIN_REFINE_COMMIT_BUDGET_NANOS = 120_000L;

    /** Calm-cruise 2-phase solver split across alternating {@code SOLVER_ONLY} ticks. */
    public enum CruiseSolverPhase {
        /**
         * Full unsplit solver (bootstrap, teleport, pressure, {@code >= 38 m/s} flight, {@code >
         * 64} retained, tests).
         */
        FULL,
        /**
         * Calm cruise Phase A (chunk crossing / even solver tick): coarsen + urgent backfill +
         * roots, skip non-urgent refine.
         */
        COARSEN_AND_HANDOFF,
        /**
         * Calm cruise Phase B (odd solver tick, 2 frames later): urgent backfill + refine +
         * retention, skip non-urgent coarsen.
         */
        REFINE_AND_RETENTION,
        /**
         * Atomic L0-mask precedence & urgent RD-edge reconciliation only (calm SNAPSHOT_ONLY
         * frames; skips non-urgent coarsen/refine/roots).
         */
        L0_MASK_RECONCILE_ONLY
    }

    /**
     * Max Phase-6 horizon uploads emitted per warm cruise frame (1 atomic structural group may
     * still exceed).
     */
    static final int WARM_CRUISE_PHASE6_UPLOAD_CAP = 24;

    /** Max Phase-6 horizon uploads emitted per calm interleaved {@code SOLVER_ONLY} cruise tick. */
    static final int WARM_INTERLEAVE_CRUISE_PHASE6_UPLOAD_CAP = 6;

    /**
     * Max Phase-6 horizon uploads emitted per warm sprint/zoom frame (90 m/s fastFlight headroom
     * without RT bursts).
     */
    static final int WARM_SPRINT_PHASE6_UPLOAD_CAP = 48;

    /**
     * Max {@code DERIVED -> NATIVE} COW upgrades emitted per calm interleaved {@code SOLVER_ONLY}
     * cruise tick.
     */
    static final int WARM_INTERLEAVE_CRUISE_DERIVED_UPGRADE_CAP = 4;

    /** Max optional {@code L1_1M} fine-detail upgrades emitted per warm cruise frame. */
    static final int WARM_CRUISE_FINE1M_UPLOAD_CAP = 4;

    /**
     * Max optional {@code L1_1M} fine-detail upgrades emitted per calm interleaved {@code
     * SOLVER_ONLY} cruise tick.
     */
    static final int WARM_INTERLEAVE_CRUISE_FINE1M_UPLOAD_CAP = 2;

    /** Max optional {@code L1_1M} fine-detail upgrades emitted per warm sprint frame. */
    static final int WARM_SPRINT_FINE1M_UPLOAD_CAP = 8;

    private static final double COARSEN_MIN_MOVE_SQ = 16.0; // 4.0 m
    private static final double REFINE_MIN_MOVE_SQ = 4.0; // 2.0 m
    private static final double FAST_FLIGHT_STEP_METERS = 2.0;
    private static final double SPRINT_FLIGHT_STEP_METERS = 4.0;
    private static final double FAST_FLIGHT_WINDOW_METERS = 2.4;
    private static final double SPRINT_FLIGHT_WINDOW_METERS = 3.5;
    private static final double HOST_FAST_FLIGHT_SPEED_MPS = 38.0;
    private static final double HOST_SPRINT_FLIGHT_SPEED_MPS = 55.0;
    private static final int COARSEN_MAX_SKIP_FRAMES = 8;
    private static final int REFINE_MAX_SKIP_FRAMES = 4;

    private long softNonUrgentBudgetNanos = DEFAULT_SOFT_NON_URGENT_BUDGET_NANOS;
    private boolean warmStrictDeadlineEnabled;
    private CruiseSolverPhase cruiseSolverPhase = CruiseSolverPhase.FULL;

    // Flight velocity detector: prefers FPS-invariant wall-clock speed from host when provided (< 0
    // falls back to deterministic frame-window detector for pure-JDK tests).
    private double hostHorizSpeedMps = -1.0;
    private boolean hasPrevFramePos;
    private double prevFrameCamX;
    private double prevFrameCamZ;
    private long moveWindowStartFrame;
    private double moveWindowAccumMeters;
    private int fastFlightHoldFrames;
    private int sprintFlightHoldFrames;
    final int[] unionAabbScratch = new int[4];

    // L0 precedence reconcile state + previous-reconcile live L0 XZ AABB & O(dirty) cursors
    private boolean hasL0ReconcileState;
    private ColumnEmptyMaskView lastL0MaskInstance;
    private long lastL0MaskVersion;
    private long lastL0MaskRemovalVersion;
    private long lastL0CacheVersion;
    private long lastL0ReadableVer = Long.MIN_VALUE;
    private boolean lastL0HadUrgentRdEdge;
    private long lastL0MaskDirtySeq;
    private long lastL0CacheDirtySeq;
    private long lastDormantReadableVer = Long.MIN_VALUE;
    private int dormantDataRevCursor;
    private int dormantDataRevRemaining;
    private boolean hasPrevL0Bounds;
    private int prevL0MinCx = Integer.MAX_VALUE;
    private int prevL0MaxCx = Integer.MIN_VALUE;
    private int prevL0MinCz = Integer.MAX_VALUE;
    private int prevL0MaxCz = Integer.MIN_VALUE;
    private final PrimitiveLongList deferredL0UrgentKeys = new PrimitiveLongList();
    final PrimitiveLongHashSet dirtyColsScratch = new PrimitiveLongHashSet(64);
    final PrimitiveLongHashSet visitedHorizScratch = new PrimitiveLongHashSet(64);
    final PrimitiveLongHashSet visitedNodesScratch = new PrimitiveLongHashSet(128);
    final PrimitiveLongList dirtyNodesScratch = new PrimitiveLongList();
    private final PrimitiveLongList primDescScratch = new PrimitiveLongList();
    private final PrimitiveLongHashSet hideSetScratch = new PrimitiveLongHashSet(16);
    private final PrimitiveLongHashSet unhideSetScratch = new PrimitiveLongHashSet(16);
    private final PrimitiveLongHashSet retireSetScratch = new PrimitiveLongHashSet(16);
    private final PrimitiveLongHashSet uploadedKeySetScratch = new PrimitiveLongHashSet(32);
    private final PrimitiveLongHashSet seenKeysScratch = new PrimitiveLongHashSet(32);
    private final PrimitiveLongHashSet completedColsScratch = new PrimitiveLongHashSet(16);
    private final PrimitiveLongHashSet blockedColsScratch = new PrimitiveLongHashSet(32);
    private final LodDesiredField.MutableDesiredNodeResult refineDesiredScratch =
            new LodDesiredField.MutableDesiredNodeResult();

    // Super-node in-place refresh state
    private boolean hasSuperRefreshState;
    private long lastSuperRefreshDataRevision;

    // Rolling DERIVED -> NATIVE upgrade state (O(1) skip when readableDataVersion & derived count
    // unchanged)
    private long lastDerivedUpgradeReadableVer = Long.MIN_VALUE;
    private int lastDerivedUpgradeCount = -1;
    private int derivedUpgradeCursor;
    private int derivedUpgradeRemaining;

    // Rolling coarsen sweep state
    private boolean hasCoarsenState;
    private double lastCoarsenCamX;
    private double lastCoarsenCamY;
    private double lastCoarsenCamZ;
    private long lastCoarsenRadiiHash;
    private boolean lastCoarsenZoomActive;
    private boolean lastCoarsenTruncated;
    private boolean coarsenDirtyAfterSuperRefresh;
    private boolean coarsenDeferredByCoverage;
    private long coarsenDeferredDataRev = Long.MIN_VALUE;
    final boolean[] coarsenDeferredScratch = new boolean[1];
    private int framesSinceLastCoarsen;
    private int coarsenCursor;
    private int coarsenRemainingInCycle;
    private int dormantCoarsenCursor;
    private int dormantCoarsenRemainingInCycle;
    private boolean dormantCoarsenDoneInCycle;
    private boolean fine1mCoarsenDoneInCycle;

    // Rolling paced refinement sweep state + negative L1_1M lookup cache
    private boolean hasRefineState;
    private double lastRefineCamX;
    private double lastRefineCamY;
    private double lastRefineCamZ;
    private long lastRefineRadiiHash;
    private long lastRefineCacheVersion;
    private long lastRefineReadableVer = Long.MIN_VALUE;
    private boolean lastRefineZoomActive;
    private boolean lastRefineHadPending;
    private int framesSinceLastRefine;
    private int refineCursor;
    private int refineRemainingInCycle;
    private int superRefineCursor;
    private int superRefineRemainingInCycle;
    private boolean superRefineDoneInCycle;
    private boolean fine1mRefineDoneInCycle;
    private int consecutiveRefineBudgetDeferrals;
    private boolean refineBudgetDeferredThisSweep;

    // Telemetry counters
    private long skippedL0Reconciles;
    private long incrementalL0Reconciles;
    private long fullL0Reconciles;
    private long l0AabbSkippedNodes;
    private long skippedCoarsenSweeps;
    private long skippedRefineSweeps;
    private long skippedMissingFine1mLookups;
    private long softBudgetDeferrals;
    private long cruisePhaseDeferredRefines;

    /** Clears all pacing windows and counters (e.g. on world/dimension epoch reset). */
    public void reset() {
        invalidate();
        cruiseSolverPhase = CruiseSolverPhase.FULL;
        hostHorizSpeedMps = -1.0;
        hasPrevFramePos = false;
        moveWindowAccumMeters = 0.0;
        fastFlightHoldFrames = 0;
        sprintFlightHoldFrames = 0;
        coarsenCursor = 0;
        dormantCoarsenCursor = 0;
        refineCursor = 0;
        superRefineCursor = 0;
        lastDormantReadableVer = Long.MIN_VALUE;
        dormantDataRevCursor = 0;
        dormantDataRevRemaining = 0;
        lastDerivedUpgradeReadableVer = Long.MIN_VALUE;
        lastDerivedUpgradeCount = -1;
        derivedUpgradeCursor = 0;
        derivedUpgradeRemaining = 0;
        skippedL0Reconciles = 0L;
        incrementalL0Reconciles = 0L;
        fullL0Reconciles = 0L;
        l0AabbSkippedNodes = 0L;
        skippedCoarsenSweeps = 0L;
        skippedRefineSweeps = 0L;
        skippedMissingFine1mLookups = 0L;
        softBudgetDeferrals = 0L;
        cruisePhaseDeferredRefines = 0L;
    }

    /** Invalidates cached sweep baselines (e.g. after rollback) while preserving counters. */
    public void invalidate() {
        hasL0ReconcileState = false;
        lastL0MaskInstance = null;
        lastL0HadUrgentRdEdge = true;
        lastL0ReadableVer = Long.MIN_VALUE;
        lastDormantReadableVer = Long.MIN_VALUE;
        dormantDataRevCursor = 0;
        dormantDataRevRemaining = 0;
        lastDerivedUpgradeReadableVer = Long.MIN_VALUE;
        lastDerivedUpgradeCount = -1;
        derivedUpgradeRemaining = 0;
        deferredL0UrgentKeys.clear();
        hasPrevL0Bounds = false;
        prevL0MinCx = Integer.MAX_VALUE;
        prevL0MaxCx = Integer.MIN_VALUE;
        prevL0MinCz = Integer.MAX_VALUE;
        prevL0MaxCz = Integer.MIN_VALUE;
        hasSuperRefreshState = false;
        hasCoarsenState = false;
        lastCoarsenTruncated = false;
        coarsenDirtyAfterSuperRefresh = false;
        coarsenDeferredByCoverage = false;
        coarsenDeferredDataRev = Long.MIN_VALUE;
        framesSinceLastCoarsen = 0;
        coarsenRemainingInCycle = 0;
        dormantCoarsenRemainingInCycle = 0;
        dormantCoarsenDoneInCycle = false;
        fine1mCoarsenDoneInCycle = false;
        hasRefineState = false;
        lastRefineReadableVer = Long.MIN_VALUE;
        lastRefineHadPending = false;
        framesSinceLastRefine = 0;
        refineRemainingInCycle = 0;
        superRefineRemainingInCycle = 0;
        superRefineDoneInCycle = false;
        fine1mRefineDoneInCycle = false;
        consecutiveRefineBudgetDeferrals = 0;
        refineBudgetDeferredThisSweep = false;
    }

    /**
     * Binds an FPS-invariant wall-clock horizontal speed (m/s) from the host ({@code < 0} restores
     * frame-window fallback).
     */
    public void setHostHorizSpeedMps(double speedMps) {
        this.hostHorizSpeedMps = Double.isFinite(speedMps) ? speedMps : -1.0;
    }

    /** Updates camera flight speed detectors at the start of each solve. */
    void updateFrameMotion(long frameIndex, LodDesiredField.CameraFieldInput camera) {
        if (fastFlightHoldFrames > 0) {
            fastFlightHoldFrames--;
        }
        if (sprintFlightHoldFrames > 0) {
            sprintFlightHoldFrames--;
        }
        if (hostHorizSpeedMps >= 0.0) {
            double stepDist =
                    hasPrevFramePos
                            ? Math.hypot(
                                    camera.camX() - prevFrameCamX, camera.camZ() - prevFrameCamZ)
                            : 0.0;
            if (stepDist >= SPRINT_FLIGHT_STEP_METERS
                    || hostHorizSpeedMps >= HOST_SPRINT_FLIGHT_SPEED_MPS) {
                sprintFlightHoldFrames = Math.max(sprintFlightHoldFrames, 32);
                fastFlightHoldFrames = Math.max(fastFlightHoldFrames, 32);
            } else if (hostHorizSpeedMps >= HOST_FAST_FLIGHT_SPEED_MPS) {
                fastFlightHoldFrames = Math.max(fastFlightHoldFrames, 28);
            }
            hasPrevFramePos = true;
            prevFrameCamX = camera.camX();
            prevFrameCamZ = camera.camZ();
            return;
        }
        if (hasPrevFramePos) {
            double dx = camera.camX() - prevFrameCamX;
            double dz = camera.camZ() - prevFrameCamZ;
            double stepDist = Math.hypot(dx, dz);
            if (stepDist >= FAST_FLIGHT_STEP_METERS) {
                fastFlightHoldFrames = Math.max(fastFlightHoldFrames, 28);
            }
            if (stepDist >= SPRINT_FLIGHT_STEP_METERS) {
                sprintFlightHoldFrames = Math.max(sprintFlightHoldFrames, 32);
            }
            if (frameIndex < moveWindowStartFrame || (frameIndex - moveWindowStartFrame) >= 8L) {
                moveWindowStartFrame = frameIndex;
                moveWindowAccumMeters = stepDist;
            } else {
                moveWindowAccumMeters += stepDist;
            }
            if (moveWindowAccumMeters >= FAST_FLIGHT_WINDOW_METERS) {
                fastFlightHoldFrames = Math.max(fastFlightHoldFrames, 20);
            }
            if (moveWindowAccumMeters >= SPRINT_FLIGHT_WINDOW_METERS) {
                sprintFlightHoldFrames = Math.max(sprintFlightHoldFrames, 24);
            }
        } else {
            moveWindowStartFrame = frameIndex;
            moveWindowAccumMeters = 0.0;
        }
        hasPrevFramePos = true;
        prevFrameCamX = camera.camX();
        prevFrameCamZ = camera.camZ();
    }

    boolean isFastFlightActive() {
        return fastFlightHoldFrames > 0;
    }

    /**
     * Fast-flight deadline/scan override is active only in unsplit {@link CruiseSolverPhase#FULL}
     * mode.
     */
    boolean isFastFlightBudgetOverrideActive() {
        return cruiseSolverPhase == CruiseSolverPhase.FULL && fastFlightHoldFrames > 0;
    }

    boolean isSprintFlightActive() {
        return sprintFlightHoldFrames > 0;
    }

    /**
     * Sprint scan/upload expansion is active only in unsplit {@link CruiseSolverPhase#FULL} mode.
     */
    boolean isSprintFlightBudgetOverrideActive() {
        return cruiseSolverPhase == CruiseSolverPhase.FULL && sprintFlightHoldFrames > 0;
    }

    /**
     * Configures the active calm-cruise 2-phase split mode ({@code null} defaults to {@link
     * CruiseSolverPhase#FULL}).
     */
    void setCruiseSolverPhase(CruiseSolverPhase phase) {
        this.cruiseSolverPhase = phase != null ? phase : CruiseSolverPhase.FULL;
    }

    public CruiseSolverPhase cruiseSolverPhase() {
        return cruiseSolverPhase;
    }

    public long cruisePhaseDeferredRefines() {
        return cruisePhaseDeferredRefines;
    }

    long coarsenScanBudgetNanos() {
        return softNonUrgentBudgetNanos > 0L
                ? Math.min(COARSEN_SCAN_BUDGET_NANOS, softNonUrgentBudgetNanos)
                : 0L;
    }

    long coarsenCommitBudgetNanos() {
        return softNonUrgentBudgetNanos > 0L
                ? Math.min(COARSEN_COMMIT_BUDGET_NANOS, softNonUrgentBudgetNanos)
                : 0L;
    }

    long refineScanBudgetNanos() {
        return softNonUrgentBudgetNanos > 0L
                ? Math.min(REFINE_SCAN_BUDGET_NANOS, softNonUrgentBudgetNanos)
                : 0L;
    }

    long refineCommitBudgetNanos() {
        return softNonUrgentBudgetNanos > 0L
                ? Math.min(REFINE_COMMIT_BUDGET_NANOS, softNonUrgentBudgetNanos)
                : 0L;
    }

    /**
     * Computes the shared wall-clock deadline across all non-urgent phases of a single warm
     * non-bootstrap solve ({@code 0L} when strict warm-frame deadline is inactive).
     */
    long computeSolveDeadlineNanos(long solveStartNanos) {
        if (!warmStrictDeadlineEnabled || softNonUrgentBudgetNanos <= 0L || solveStartNanos == 0L) {
            return 0L;
        }
        return solveStartNanos + softNonUrgentBudgetNanos;
    }

    /**
     * Enables or disables the shared warm-frame total solve deadline (active on warm non-bootstrap
     * frames).
     */
    void setWarmStrictDeadlineEnabled(boolean enabled) {
        this.warmStrictDeadlineEnabled = enabled;
    }

    /**
     * Returns the effective nanosecond budget for a non-urgent phase under {@code
     * solveDeadlineNanos}: {@code 0L} when unbounded, {@code -1L} when the shared frame budget is
     * already exhausted, otherwise a positive cap bounded by both {@code phaseCapNanos} and
     * remaining frame budget.
     */
    long remainingPhaseBudgetNanos(long solveDeadlineNanos, long phaseCapNanos) {
        if (solveDeadlineNanos <= 0L) {
            return 0L;
        }
        long remaining = solveDeadlineNanos - System.nanoTime();
        if (remaining <= 0L) {
            return -1L;
        }
        return phaseCapNanos > 0L ? Math.min(phaseCapNanos, remaining) : remaining;
    }

    int beginDormantDataRevSlice(long readableVer, boolean dataRevisionChanged, int totalDormant) {
        if (totalDormant <= 0) {
            dormantDataRevRemaining = 0;
            dormantDataRevCursor = 0;
            if (readableVer > 0L) {
                lastDormantReadableVer = readableVer;
            }
            return 0;
        }
        boolean newRev =
                readableVer > 0L ? (readableVer != lastDormantReadableVer) : dataRevisionChanged;
        if (newRev) {
            if (readableVer > 0L) {
                lastDormantReadableVer = readableVer;
            }
            dormantDataRevRemaining = totalDormant;
            if (dormantDataRevCursor >= totalDormant) {
                dormantDataRevCursor = 0;
            }
        } else if (dormantDataRevRemaining > totalDormant) {
            dormantDataRevRemaining = totalDormant;
        }
        return dormantDataRevRemaining;
    }

    int dormantDataRevCursor() {
        return dormantDataRevCursor;
    }

    boolean hasDormantDataRevRemaining() {
        return dormantDataRevRemaining > 0;
    }

    void advanceDormantDataRevCursor(int start, int scanned, int totalDormant) {
        if (totalDormant <= 0) {
            dormantDataRevCursor = 0;
            dormantDataRevRemaining = 0;
            return;
        }
        dormantDataRevCursor = (start + scanned) % totalDormant;
        dormantDataRevRemaining = Math.max(0, dormantDataRevRemaining - scanned);
    }

    int beginDerivedUpgradeSlice(long readableVer, boolean dataRevisionChanged, int totalDerived) {
        if (totalDerived <= 0) {
            derivedUpgradeCursor = 0;
            derivedUpgradeRemaining = 0;
            lastDerivedUpgradeCount = 0;
            if (readableVer > 0L) {
                lastDerivedUpgradeReadableVer = readableVer;
            }
            return 0;
        }
        if (readableVer > 0L
                && readableVer == lastDerivedUpgradeReadableVer
                && totalDerived == lastDerivedUpgradeCount
                && derivedUpgradeRemaining == 0) {
            return 0;
        }
        boolean restart =
                readableVer <= 0L
                        || readableVer != lastDerivedUpgradeReadableVer
                        || totalDerived != lastDerivedUpgradeCount
                        || (dataRevisionChanged && readableVer == 0L);
        if (restart) {
            derivedUpgradeRemaining = totalDerived;
            if (derivedUpgradeCursor >= totalDerived) {
                derivedUpgradeCursor = 0;
            }
        } else if (derivedUpgradeRemaining > totalDerived) {
            derivedUpgradeRemaining = totalDerived;
        }
        return derivedUpgradeRemaining;
    }

    int derivedUpgradeCursor() {
        return derivedUpgradeCursor;
    }

    boolean hasDerivedUpgradeRemaining() {
        return derivedUpgradeRemaining > 0;
    }

    void advanceDerivedUpgradeCursor(
            int start, int scanned, int totalDerived, long readableVer, boolean keepDirtyForRetry) {
        if (totalDerived <= 0) {
            derivedUpgradeCursor = 0;
            derivedUpgradeRemaining = 0;
            lastDerivedUpgradeCount = 0;
            if (readableVer > 0L && !keepDirtyForRetry) {
                lastDerivedUpgradeReadableVer = readableVer;
            }
            return;
        }
        derivedUpgradeCursor = (start + scanned) % totalDerived;
        derivedUpgradeRemaining = Math.max(0, derivedUpgradeRemaining - scanned);
        if (keepDirtyForRetry) {
            lastDerivedUpgradeReadableVer = Long.MIN_VALUE;
            lastDerivedUpgradeCount = -1;
        } else if (derivedUpgradeRemaining == 0) {
            lastDerivedUpgradeReadableVer = readableVer > 0L ? readableVer : Long.MIN_VALUE;
            lastDerivedUpgradeCount = totalDerived;
        }
    }

    long effectiveRefineCommitBudgetNanos(long solveDeadlineNanos, boolean fastFlight) {
        long budget =
                solveDeadlineNanos > 0L
                        ? remainingPhaseBudgetNanos(solveDeadlineNanos, refineCommitBudgetNanos())
                        : refineCommitBudgetNanos();
        if (fastFlight && budget < FAST_FLIGHT_MIN_REFINE_COMMIT_BUDGET_NANOS) {
            return FAST_FLIGHT_MIN_REFINE_COMMIT_BUDGET_NANOS;
        }
        return budget;
    }

    boolean isRefineBudgetStarved() {
        return consecutiveRefineBudgetDeferrals >= MAX_CONSECUTIVE_REFINE_BUDGET_DEFERRALS;
    }

    void recordRefineBudgetDeferral() {
        consecutiveRefineBudgetDeferrals++;
        refineBudgetDeferredThisSweep = true;
        recordSoftBudgetDeferral();
    }

    boolean shouldSkipOutOfHorizonEvict() {
        return cruiseSolverPhase == CruiseSolverPhase.L0_MASK_RECONCILE_ONLY;
    }

    boolean shouldStopRefineCommit(
            long commitBudgetNs, long commitStartNs, int structuralCommitted, boolean zoomActive) {
        if (commitBudgetNs == 0L) {
            return false;
        }
        if (commitBudgetNs < 0L) {
            if (zoomActive) {
                return false;
            }
            if (!isRefineBudgetStarved()) {
                consecutiveRefineBudgetDeferrals++;
                refineBudgetDeferredThisSweep = true;
                return true;
            }
            if (structuralCommitted > 0) {
                consecutiveRefineBudgetDeferrals = 0;
                return true;
            }
            if ((System.nanoTime() - commitStartNs) >= EXPIRED_REFINE_COMMIT_FLOOR_NANOS) {
                consecutiveRefineBudgetDeferrals = 0;
                return true;
            }
            return false;
        }
        return structuralCommitted > 0 && (System.nanoTime() - commitStartNs) >= commitBudgetNs;
    }

    int maxCoarsenOps(int pressureRetireNeeded) {
        if (isSprintFlightBudgetOverrideActive()) {
            return Math.max(256, pressureRetireNeeded + 256);
        }
        if (isFastFlightBudgetOverrideActive()) {
            return Math.max(128, pressureRetireNeeded + 128);
        }
        return Math.max(64, pressureRetireNeeded + 64);
    }

    int maxCoarsenScanPerFrame() {
        return isSprintFlightBudgetOverrideActive()
                ? SPRINT_COARSEN_SCAN_PER_FRAME
                : MAX_COARSEN_SCAN_PER_FRAME;
    }

    int maxRefineScanPerFrame() {
        return isSprintFlightBudgetOverrideActive()
                ? SPRINT_REFINE_SCAN_PER_FRAME
                : MAX_REFINE_SCAN_PER_FRAME;
    }

    int coarsenCursor() {
        return coarsenCursor;
    }

    int coarsenRemainingInCycle() {
        return coarsenRemainingInCycle;
    }

    int dormantCoarsenCursor() {
        return dormantCoarsenCursor;
    }

    int dormantCoarsenRemainingInCycle() {
        return dormantCoarsenRemainingInCycle;
    }

    boolean hasCoarsenRemainingInCycle() {
        return dormantCoarsenRemainingInCycle > 0 || coarsenRemainingInCycle > 0;
    }

    int beginDormantSuperCoarsenSlice(int totalDormantSupers, boolean forceFullScan) {
        if (totalDormantSupers <= 0) {
            dormantCoarsenRemainingInCycle = 0;
            dormantCoarsenDoneInCycle = true;
            return 0;
        }
        int cap = maxCoarsenScanPerFrame();
        if (forceFullScan) {
            dormantCoarsenDoneInCycle = false;
            dormantCoarsenRemainingInCycle = totalDormantSupers;
            return totalDormantSupers;
        }
        if (dormantCoarsenDoneInCycle && coarsenRemainingInCycle > 0) {
            return 0;
        }
        dormantCoarsenDoneInCycle = false;
        if (dormantCoarsenRemainingInCycle <= 0
                || dormantCoarsenRemainingInCycle > totalDormantSupers) {
            dormantCoarsenRemainingInCycle = totalDormantSupers;
        }
        return Math.min(cap, dormantCoarsenRemainingInCycle);
    }

    void advanceDormantSuperCoarsenCursor(int start, int scanned, int totalDormantSupers) {
        if (totalDormantSupers <= 0) {
            dormantCoarsenCursor = 0;
            dormantCoarsenRemainingInCycle = 0;
            dormantCoarsenDoneInCycle = true;
            return;
        }
        dormantCoarsenCursor = (start + scanned) % totalDormantSupers;
        dormantCoarsenRemainingInCycle = Math.max(0, dormantCoarsenRemainingInCycle - scanned);
        if (dormantCoarsenRemainingInCycle == 0) {
            dormantCoarsenDoneInCycle = true;
        }
    }

    int beginCoarsenSlice(int totalEntries, boolean forceFullScan) {
        if (totalEntries <= 0) {
            coarsenRemainingInCycle = 0;
            fine1mCoarsenDoneInCycle = true;
            return 0;
        }
        int cap = maxCoarsenScanPerFrame();
        if (forceFullScan) {
            fine1mCoarsenDoneInCycle = false;
            coarsenRemainingInCycle = totalEntries;
            return totalEntries;
        }
        if (fine1mCoarsenDoneInCycle && dormantCoarsenRemainingInCycle > 0) {
            return 0;
        }
        fine1mCoarsenDoneInCycle = false;
        if (coarsenRemainingInCycle <= 0 || coarsenRemainingInCycle > totalEntries) {
            coarsenRemainingInCycle = totalEntries;
        }
        return Math.min(cap, coarsenRemainingInCycle);
    }

    void advanceCoarsenCursor(int start, int scanned, int totalEntries) {
        if (totalEntries <= 0) {
            coarsenCursor = 0;
            coarsenRemainingInCycle = 0;
            fine1mCoarsenDoneInCycle = true;
            return;
        }
        coarsenCursor = (start + scanned) % totalEntries;
        coarsenRemainingInCycle = Math.max(0, coarsenRemainingInCycle - scanned);
        if (coarsenRemainingInCycle == 0) {
            fine1mCoarsenDoneInCycle = true;
        }
    }

    void clearFine1mCoarsenCycle() {
        coarsenRemainingInCycle = 0;
        fine1mCoarsenDoneInCycle = true;
    }

    int refineCursor() {
        return refineCursor;
    }

    int refineRemainingInCycle() {
        return refineRemainingInCycle;
    }

    boolean hasRefineRemainingInCycle() {
        return refineRemainingInCycle > 0 || superRefineRemainingInCycle > 0;
    }

    void clearFine1mRefineCycle() {
        refineRemainingInCycle = 0;
        fine1mRefineDoneInCycle = true;
    }

    int superRefineCursor() {
        return superRefineCursor;
    }

    int beginSuperRefineSlice(int totalActiveSupers, boolean forceFullScan) {
        if (totalActiveSupers <= 0) {
            superRefineRemainingInCycle = 0;
            superRefineDoneInCycle = true;
            return 0;
        }
        int cap =
                isSprintFlightBudgetOverrideActive()
                        ? SPRINT_ACTIVE_SUPER_SCAN_PER_FRAME
                        : MAX_ACTIVE_SUPER_SCAN_PER_FRAME;
        if (forceFullScan) {
            superRefineDoneInCycle = false;
            superRefineRemainingInCycle = totalActiveSupers;
            return totalActiveSupers;
        }
        if (superRefineDoneInCycle && refineRemainingInCycle > 0) {
            return 0;
        }
        superRefineDoneInCycle = false;
        if (superRefineRemainingInCycle <= 0 || superRefineRemainingInCycle > totalActiveSupers) {
            superRefineRemainingInCycle = totalActiveSupers;
        }
        return Math.min(cap, superRefineRemainingInCycle);
    }

    void advanceSuperRefineCursor(int start, int scanned, int totalActiveSupers) {
        if (totalActiveSupers <= 0) {
            superRefineCursor = 0;
            superRefineRemainingInCycle = 0;
            superRefineDoneInCycle = true;
            return;
        }
        superRefineCursor = (start + scanned) % totalActiveSupers;
        superRefineRemainingInCycle = Math.max(0, superRefineRemainingInCycle - scanned);
        if (superRefineRemainingInCycle == 0) {
            superRefineDoneInCycle = true;
        }
    }

    int beginRefineSlice(int totalEntries, boolean forceFullScan) {
        if (totalEntries <= 0) {
            refineRemainingInCycle = 0;
            fine1mRefineDoneInCycle = true;
            return 0;
        }
        int cap = maxRefineScanPerFrame();
        if (forceFullScan) {
            fine1mRefineDoneInCycle = false;
            refineRemainingInCycle = totalEntries;
            return totalEntries;
        }
        if (fine1mRefineDoneInCycle && superRefineRemainingInCycle > 0) {
            return 0;
        }
        fine1mRefineDoneInCycle = false;
        if (refineRemainingInCycle <= 0 || refineRemainingInCycle > totalEntries) {
            refineRemainingInCycle = totalEntries;
        }
        return Math.min(cap, refineRemainingInCycle);
    }

    void advanceRefineCursor(int start, int scanned, int totalEntries) {
        if (totalEntries <= 0) {
            refineCursor = 0;
            refineRemainingInCycle = 0;
            fine1mRefineDoneInCycle = true;
            return;
        }
        refineCursor = (start + scanned) % totalEntries;
        refineRemainingInCycle = Math.max(0, refineRemainingInCycle - scanned);
        if (refineRemainingInCycle == 0) {
            fine1mRefineDoneInCycle = true;
        }
    }

    void recordSkippedMissingFine1mLookup() {
        skippedMissingFine1mLookups++;
    }

    /**
     * Populates {@code out4} with {@code [unionMinCx, unionMaxCx, unionMinCz, unionMaxCz]} covering
     * both the current live {@code L0} AABB and the previous reconcile's {@code L0} AABB so newly
     * evicted boundary columns are always reconciled. Returns {@code false} when bounds are
     * unavailable.
     */
    boolean populateUnionL0Aabb(ColumnEmptyMaskView mask, int[] out4) {
        if (!mask.hasLiveL0Bounds() || !hasPrevL0Bounds) {
            return false;
        }
        int curMinX = mask.minL0Cx();
        int curMaxX = mask.maxL0Cx();
        int curMinZ = mask.minL0Cz();
        int curMaxZ = mask.maxL0Cz();
        boolean curNonEmpty = curMinX <= curMaxX && curMinZ <= curMaxZ;
        boolean prevNonEmpty = prevL0MinCx <= prevL0MaxCx && prevL0MinCz <= prevL0MaxCz;
        if (!curNonEmpty && !prevNonEmpty) {
            out4[0] = Integer.MAX_VALUE;
            out4[1] = Integer.MIN_VALUE;
            out4[2] = Integer.MAX_VALUE;
            out4[3] = Integer.MIN_VALUE;
            return true;
        }
        if (!prevNonEmpty) {
            out4[0] = curMinX;
            out4[1] = curMaxX;
            out4[2] = curMinZ;
            out4[3] = curMaxZ;
            return true;
        }
        if (!curNonEmpty) {
            out4[0] = prevL0MinCx;
            out4[1] = prevL0MaxCx;
            out4[2] = prevL0MinCz;
            out4[3] = prevL0MaxCz;
            return true;
        }
        out4[0] = Math.min(curMinX, prevL0MinCx);
        out4[1] = Math.max(curMaxX, prevL0MaxCx);
        out4[2] = Math.min(curMinZ, prevL0MinCz);
        out4[3] = Math.max(curMaxZ, prevL0MaxCz);
        return true;
    }

    void recordL0AabbSkippedNodes(int count) {
        l0AabbSkippedNodes += count;
    }

    public long l0AabbSkippedNodes() {
        return l0AabbSkippedNodes;
    }

    public long skippedMissingFine1mLookups() {
        return skippedMissingFine1mLookups;
    }

    /**
     * Configures the soft non-urgent RT time budget in nanoseconds ({@code <= 0} disables budget
     * cap).
     */
    void setSoftNonUrgentBudgetNanos(long budgetNanos) {
        this.softNonUrgentBudgetNanos = budgetNanos;
    }

    public long skippedL0Reconciles() {
        return skippedL0Reconciles;
    }

    public long incrementalL0Reconciles() {
        return incrementalL0Reconciles;
    }

    public long fullL0Reconciles() {
        return fullL0Reconciles;
    }

    boolean hasIncrementalL0Baseline(ColumnEmptyMaskView mask) {
        return hasL0ReconcileState
                && mask == lastL0MaskInstance
                && mask instanceof ColumnEmptyMaskTable;
    }

    PrimitiveLongHashSet acquireHideSet() {
        hideSetScratch.clearAndTrim(256);
        return hideSetScratch;
    }

    PrimitiveLongHashSet acquireUnhideSet() {
        unhideSetScratch.clearAndTrim(256);
        return unhideSetScratch;
    }

    PrimitiveLongHashSet acquireRetireSet() {
        retireSetScratch.clearAndTrim(512);
        return retireSetScratch;
    }

    PrimitiveLongHashSet acquireUploadedKeySet() {
        uploadedKeySetScratch.clearAndTrim(512);
        return uploadedKeySetScratch;
    }

    PrimitiveLongHashSet acquireSeenKeys() {
        seenKeysScratch.clearAndTrim(512);
        return seenKeysScratch;
    }

    PrimitiveLongHashSet acquireCompletedCols() {
        completedColsScratch.clearAndTrim(256);
        return completedColsScratch;
    }

    PrimitiveLongHashSet acquireBlockedCols() {
        blockedColsScratch.clearAndTrim(256);
        return blockedColsScratch;
    }

    PrimitiveLongList acquirePrimDescScratch() {
        primDescScratch.clear();
        return primDescScratch;
    }

    LodDesiredField.MutableDesiredNodeResult acquireRefineDesiredScratch() {
        return refineDesiredScratch;
    }

    /**
     * Caps per-frame Phase-6 admission budget on warm non-bootstrap frames so GPU upload bursts
     * stay bounded.
     */
    int capWarmPhase6Budget(int budget, long solveDeadlineNanos, boolean zoomActive) {
        return capWarmPhase6Budget(budget, solveDeadlineNanos, zoomActive, 0);
    }

    /**
     * Caps per-frame Phase-6 admission budget on warm non-bootstrap frames, deducting uploads
     * already queued by Phases 4/5 on calm interleaved cruise ticks so {@code applyDelta} never
     * stacks urgent handoff swaps with Phase-6 root/refinement bursts on the same Render-Thread
     * frame.
     */
    int capWarmPhase6Budget(
            int budget, long solveDeadlineNanos, boolean zoomActive, int existingUploads) {
        if (cruiseSolverPhase == CruiseSolverPhase.L0_MASK_RECONCILE_ONLY) {
            return 0;
        }
        if (solveDeadlineNanos <= 0L || budget <= 0) {
            return budget;
        }
        int cap;
        if (zoomActive || isSprintFlightBudgetOverrideActive()) {
            cap = WARM_SPRINT_PHASE6_UPLOAD_CAP;
        } else if (cruiseSolverPhase != CruiseSolverPhase.FULL) {
            cap =
                    Math.max(
                            0,
                            WARM_INTERLEAVE_CRUISE_PHASE6_UPLOAD_CAP
                                    - Math.max(0, existingUploads));
        } else {
            cap = WARM_CRUISE_PHASE6_UPLOAD_CAP;
        }
        return Math.min(budget, cap);
    }

    /**
     * Caps {@code DERIVED -> NATIVE} COW upgrades on calm interleaved cruise ticks while leaving
     * {@code FULL} uncapped.
     */
    int maxDerivedUpgradesPerFrame(int defaultCap) {
        if (cruiseSolverPhase == CruiseSolverPhase.L0_MASK_RECONCILE_ONLY) {
            return 0;
        }
        return cruiseSolverPhase != CruiseSolverPhase.FULL
                ? Math.min(defaultCap, WARM_INTERLEAVE_CRUISE_DERIVED_UPGRADE_CAP)
                : defaultCap;
    }

    /**
     * Caps optional {@code L1_1M} fine-detail uploads per warm frame while leaving bootstrap/zoom
     * uncapped.
     */
    int warmFine1mUploadCap(long solveDeadlineNanos, boolean zoomActive) {
        if (solveDeadlineNanos <= 0L || zoomActive) {
            return Integer.MAX_VALUE;
        }
        if (cruiseSolverPhase != CruiseSolverPhase.FULL) {
            return WARM_INTERLEAVE_CRUISE_FINE1M_UPLOAD_CAP;
        }
        return isSprintFlightBudgetOverrideActive()
                ? WARM_SPRINT_FINE1M_UPLOAD_CAP
                : WARM_CRUISE_FINE1M_UPLOAD_CAP;
    }

    /**
     * Defers non-urgent refinement on calm Phase-A ticks or when the shared warm solve deadline is
     * already exhausted.
     */
    boolean shouldDeferRefineForCruisePhaseOrBudget(
            boolean zoomActive,
            boolean hadPhase6RootUploads,
            int currentUploadCount,
            long solveStartNanos,
            long solveDeadlineNanos) {
        if (!zoomActive
                && (cruiseSolverPhase == CruiseSolverPhase.COARSEN_AND_HANDOFF
                        || cruiseSolverPhase == CruiseSolverPhase.L0_MASK_RECONCILE_ONLY)) {
            markRefineDeferred();
            cruisePhaseDeferredRefines++;
            return true;
        }
        if (!zoomActive
                && !isFastFlightBudgetOverrideActive()
                && cruiseSolverPhase != CruiseSolverPhase.FULL
                && solveDeadlineNanos > 0L
                && currentUploadCount >= WARM_INTERLEAVE_CRUISE_PHASE6_UPLOAD_CAP) {
            markRefineDeferred();
            cruisePhaseDeferredRefines++;
            return true;
        }
        if (!zoomActive
                && !isFastFlightBudgetOverrideActive()
                && ((hadPhase6RootUploads
                                && currentUploadCount >= 16
                                && isNonUrgentBudgetExceeded(solveStartNanos))
                        || (solveDeadlineNanos > 0L && System.nanoTime() >= solveDeadlineNanos))) {
            if (currentUploadCount == 0 && isRefineBudgetStarved()) {
                return false;
            }
            recordRefineBudgetDeferral();
            markRefineDeferred();
            return true;
        }
        return false;
    }

    long lastL0MaskDirtySeq() {
        return lastL0MaskDirtySeq;
    }

    long lastL0MaskRemovalVersion() {
        return lastL0MaskRemovalVersion;
    }

    long lastL0CacheDirtySeq() {
        return lastL0CacheDirtySeq;
    }

    long lastL0ReadableVer() {
        return lastL0ReadableVer;
    }

    PrimitiveLongList deferredL0UrgentKeys() {
        return deferredL0UrgentKeys;
    }

    void recordIncrementalL0ReconcileCount() {
        incrementalL0Reconciles++;
    }

    void recordFullL0ReconcileCount() {
        fullL0Reconciles++;
    }

    public long skippedCoarsenSweeps() {
        return skippedCoarsenSweeps;
    }

    public long skippedRefineSweeps() {
        return skippedRefineSweeps;
    }

    public long softBudgetDeferrals() {
        return softBudgetDeferrals;
    }

    boolean isNonUrgentBudgetExceeded(long solveStartNanos) {
        return softNonUrgentBudgetNanos > 0L
                && (System.nanoTime() - solveStartNanos) >= softNonUrgentBudgetNanos;
    }

    void recordSoftBudgetDeferral() {
        softBudgetDeferrals++;
    }

    /** Returns {@code true} when Phase 2 {@code reconcileL0Precedence} can safely skip in O(1). */
    boolean canSkipL0Reconcile(
            ColumnEmptyMaskView mask,
            long cacheVersion,
            long readableVer,
            boolean dataRevisionChanged,
            boolean phase1RetiredAny) {
        boolean effectiveDataChange =
                (readableVer != lastL0ReadableVer) || (dataRevisionChanged && readableVer == 0L);
        if (!hasL0ReconcileState
                || effectiveDataChange
                || phase1RetiredAny
                || lastL0HadUrgentRdEdge
                || dormantDataRevRemaining > 0) {
            return false;
        }
        if (mask != lastL0MaskInstance) {
            return false;
        }
        long maskVer = mask.mutationVersion();
        if (mask != ColumnEmptyMaskView.EMPTY
                && !(mask instanceof ColumnEmptyMaskTable)
                && maskVer == 0L) {
            // Anonymous test stubs returning default 0L mutationVersion must never be skipped.
            return false;
        }
        if (maskVer == lastL0MaskVersion && cacheVersion == lastL0CacheVersion) {
            skippedL0Reconciles++;
            return true;
        }
        return false;
    }

    void recordL0Reconcile(
            ColumnEmptyMaskView mask,
            PyramidResidencyCache cache,
            long readableVer,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            boolean hadUrgentOrMutations) {
        hasL0ReconcileState = true;
        lastL0MaskInstance = mask;
        lastL0MaskVersion = mask.mutationVersion();
        lastL0MaskRemovalVersion = mask.removalVersion();
        lastL0CacheVersion = cache.mutationVersion();
        lastL0ReadableVer = readableVer;
        lastL0HadUrgentRdEdge = hadUrgentOrMutations;
        if (mask instanceof ColumnEmptyMaskTable table) {
            lastL0MaskDirtySeq = table.dirtyWriteSeq();
        }
        lastL0CacheDirtySeq = cache.dirtyNodeWriteSeq();
        deferredL0UrgentKeys.clear();
        for (int i = 0, n = urgentSplitNodes.size(); i < n; i++) {
            deferredL0UrgentKeys.add(urgentSplitNodes.get(i).tieredKey);
        }
        for (int i = 0, n = parentsWithVacatedL0.size(); i < n; i++) {
            deferredL0UrgentKeys.add(parentsWithVacatedL0.get(i).tieredKey);
        }
        if (mask.hasLiveL0Bounds()) {
            hasPrevL0Bounds = true;
            prevL0MinCx = mask.minL0Cx();
            prevL0MaxCx = mask.maxL0Cx();
            prevL0MinCz = mask.minL0Cz();
            prevL0MaxCz = mask.maxL0Cz();
        } else {
            hasPrevL0Bounds = false;
        }
    }

    private boolean needsSuperRefreshRevision(long dataRev, boolean dataRevisionChanged) {
        return dataRevisionChanged
                && !(hasSuperRefreshState
                        && dataRev > 0L
                        && dataRev == lastSuperRefreshDataRevision);
    }

    boolean shouldRefreshUpdatedSuperNodes(long dataRev, boolean dataRevisionChanged) {
        return cruiseSolverPhase != CruiseSolverPhase.L0_MASK_RECONCILE_ONLY
                && needsSuperRefreshRevision(dataRev, dataRevisionChanged);
    }

    boolean isSuperRefreshDeferredByPhase(long dataRev, boolean dataRevisionChanged) {
        return cruiseSolverPhase == CruiseSolverPhase.L0_MASK_RECONCILE_ONLY
                && needsSuperRefreshRevision(dataRev, dataRevisionChanged);
    }

    void recordSuperRefresh(
            long dataRev, boolean completedWithoutCap, boolean emittedSuperRefresh) {
        if (emittedSuperRefresh) coarsenDirtyAfterSuperRefresh = true;
        hasSuperRefreshState = completedWithoutCap;
        if (completedWithoutCap) lastSuperRefreshDataRevision = dataRev;
    }

    void markCoarsenDeferredByCoverage(long dataRev) {
        coarsenDeferredByCoverage = true;
        coarsenDeferredDataRev = dataRev;
    }

    private boolean isCoarsenCameraMoved(
            LodDesiredField.CameraFieldInput cam, LodDesiredField.BaselineRingRadii radii) {
        return !hasCoarsenState
                || computeRadiiHash(cam, radii) != lastCoarsenRadiiHash
                || horizMoveSq(cam.camX(), cam.camZ(), lastCoarsenCamX, lastCoarsenCamZ)
                        >= COARSEN_MIN_MOVE_SQ
                || Math.abs(cam.camY() - lastCoarsenCamY) >= 4.0;
    }

    boolean hasPendingCoarsenWork(
            LodDesiredField.CameraFieldInput cam, LodDesiredField.BaselineRingRadii radii) {
        return lastCoarsenTruncated
                || dormantCoarsenRemainingInCycle > 0
                || (coarsenRemainingInCycle > 0 && !isFastFlightActive())
                || coarsenDirtyAfterSuperRefresh
                || isCoarsenCameraMoved(cam, radii);
    }

    boolean shouldRunFullCoarsenSweep(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            DualWatermarkPressureController.ControlDirective directive) {
        return shouldRunFullCoarsenSweep(camera, radii, directive, false, Long.MIN_VALUE);
    }

    boolean shouldRunFullCoarsenSweep(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            DualWatermarkPressureController.ControlDirective directive,
            boolean hasZoomCleanup) {
        return shouldRunFullCoarsenSweep(camera, radii, directive, hasZoomCleanup, Long.MIN_VALUE);
    }

    boolean shouldRunFullCoarsenSweep(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            DualWatermarkPressureController.ControlDirective directive,
            boolean hasZoomCleanup,
            long readableDataVersion) {
        boolean urgent =
                directive.targetRetireSlots() > 0
                        || directive.admissionPaused()
                        || camera.zoomActive()
                        || lastCoarsenZoomActive
                        || hasZoomCleanup;
        boolean wakeup =
                coarsenDirtyAfterSuperRefresh
                        || (coarsenDeferredByCoverage
                                && readableDataVersion != Long.MIN_VALUE
                                && readableDataVersion != coarsenDeferredDataRev);
        if ((cruiseSolverPhase == CruiseSolverPhase.REFINE_AND_RETENTION
                        || cruiseSolverPhase == CruiseSolverPhase.L0_MASK_RECONCILE_ONLY)
                && !urgent
                && !wakeup) {
            skippedCoarsenSweeps++;
            return false;
        }
        boolean fresh =
                urgent
                        || wakeup
                        || isCoarsenCameraMoved(camera, radii)
                        || ((horizMoveSq(
                                                        camera.camX(),
                                                        camera.camZ(),
                                                        lastCoarsenCamX,
                                                        lastCoarsenCamZ)
                                                > 0.0
                                        || Math.abs(camera.camY() - lastCoarsenCamY) > 0.0)
                                && ++framesSinceLastCoarsen >= COARSEN_MAX_SKIP_FRAMES);
        if (fresh) {
            coarsenDirtyAfterSuperRefresh = false;
            coarsenDeferredByCoverage = false;
            coarsenRemainingInCycle = 0;
            dormantCoarsenRemainingInCycle = 0;
            dormantCoarsenDoneInCycle = false;
            fine1mCoarsenDoneInCycle = false;
            return true;
        }
        if (lastCoarsenTruncated) {
            dormantCoarsenRemainingInCycle = 0;
            dormantCoarsenDoneInCycle = false;
            fine1mCoarsenDoneInCycle = false;
            return true;
        }
        if (hasCoarsenRemainingInCycle() || isFastFlightBudgetOverrideActive()) {
            return true;
        }
        skippedCoarsenSweeps++;
        return false;
    }

    void recordCoarsenSweep(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            boolean truncated) {
        hasCoarsenState = true;
        lastCoarsenCamX = camera.camX();
        lastCoarsenCamY = camera.camY();
        lastCoarsenCamZ = camera.camZ();
        lastCoarsenRadiiHash = computeRadiiHash(camera, radii);
        lastCoarsenZoomActive = camera.zoomActive();
        lastCoarsenTruncated = truncated;
        framesSinceLastCoarsen = 0;
    }

    /**
     * Returns {@code true} when rolling/full {@code admitPacedRefinements} should execute this
     * frame.
     */
    boolean shouldRunPacedRefineSweep(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            long cacheVersion,
            long readableVer,
            boolean dataRevisionChanged,
            boolean hadPhase6RootUploads) {
        boolean effectiveDataChange =
                (readableVer != lastRefineReadableVer)
                        || (dataRevisionChanged && readableVer == 0L);
        boolean freshTrigger =
                !hasRefineState
                        || effectiveDataChange
                        || hadPhase6RootUploads
                        || camera.zoomActive()
                        || lastRefineZoomActive
                        || computeRadiiHash(camera, radii) != lastRefineRadiiHash;
        if (!freshTrigger) {
            double distSq =
                    horizMoveSq(camera.camX(), camera.camZ(), lastRefineCamX, lastRefineCamZ);
            double dy = Math.abs(camera.camY() - lastRefineCamY);
            if (distSq >= REFINE_MIN_MOVE_SQ || dy >= 2.0) {
                freshTrigger = true;
            } else if ((distSq > 0.0 || dy > 0.0)
                    && ++framesSinceLastRefine >= REFINE_MAX_SKIP_FRAMES) {
                freshTrigger = true;
            }
        }
        if (freshTrigger || cacheVersion != lastRefineCacheVersion || lastRefineHadPending) {
            // Restart super-node ring coverage on fresh trigger or cache swap-remove mutation.
            if (freshTrigger) {
                refineRemainingInCycle = 0;
            }
            if (freshTrigger || cacheVersion != lastRefineCacheVersion) {
                superRefineRemainingInCycle = 0;
            }
            superRefineDoneInCycle = false;
            fine1mRefineDoneInCycle = false;
            refineBudgetDeferredThisSweep = false;
            return true;
        }
        if (hasRefineRemainingInCycle()) {
            refineBudgetDeferredThisSweep = false;
            return true;
        }
        skippedRefineSweeps++;
        return false;
    }

    void recordRefineSweep(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            long cacheVersion,
            long readableVer,
            boolean hadPending) {
        recordRefineSweep(camera, radii, cacheVersion, readableVer, hadPending, false);
    }

    void recordRefineSweep(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            long cacheVersion,
            long readableVer,
            boolean hadPending,
            boolean madeProgress) {
        hasRefineState = true;
        lastRefineCamX = camera.camX();
        lastRefineCamY = camera.camY();
        lastRefineCamZ = camera.camZ();
        lastRefineRadiiHash = computeRadiiHash(camera, radii);
        lastRefineCacheVersion = cacheVersion;
        lastRefineReadableVer = readableVer;
        lastRefineZoomActive = camera.zoomActive();
        lastRefineHadPending = hadPending;
        framesSinceLastRefine = 0;
        if (!refineBudgetDeferredThisSweep || madeProgress || !hadPending) {
            consecutiveRefineBudgetDeferrals = 0;
        }
        refineBudgetDeferredThisSweep = false;
    }

    void markRefineDeferred() {
        lastRefineHadPending = true;
    }

    private static double horizMoveSq(double x0, double z0, double x1, double z1) {
        double dx = x0 - x1;
        double dz = z0 - z1;
        return dx * dx + dz * dz;
    }

    private static long computeRadiiHash(
            LodDesiredField.CameraFieldInput camera, LodDesiredField.BaselineRingRadii radii) {
        long h = Double.doubleToLongBits(radii.r1Fine1mBlocks());
        h = h * 31L + Double.doubleToLongBits(radii.r1Blocks());
        h = h * 31L + Double.doubleToLongBits(radii.r2Blocks());
        h = h * 31L + Double.doubleToLongBits(radii.r3Blocks());
        h = h * 31L + Double.doubleToLongBits(radii.rMaxBlocks());
        h = h * 31L + (camera.allowFine1m() ? 1L : 0L);
        return h;
    }
}
