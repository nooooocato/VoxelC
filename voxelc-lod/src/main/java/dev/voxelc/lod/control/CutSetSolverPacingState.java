package dev.voxelc.lod.control;

/**
 * Stateful Render-Thread pacing and change-tracking state for {@link CutSetMaskSolver}, owned by
 * {@link NestedMonotoneResidencyController}.
 *
 * <p>Eliminates redundant full-cache sweeps on smooth moving frames without delaying urgent L0
 * precedence, RD-edge hole closure, or high-pressure coarsening:
 * <ul>
 *   <li>Skips {@code reconcileL0Precedence} in O(1) whenever {@code l0Mask.mutationVersion()} and
 *       {@code cache.mutationVersion()} are unchanged and no prior urgent RD-edge work remains.</li>
 *   <li>Gates full-cache {@code collectCoarsenCandidates} to {@code >= 4.0 m} camera movement,
 *       every {@code 8} moving frames, {@code pEvict >= 0.70}, zoom/radii change, or truncated retry.</li>
 *   <li>Gates full-cache {@code admitPacedRefinements} to {@code >= 2.0 m} camera movement,
 *       every {@code 4} moving frames, {@code dataRevision}/cache/zoom/radii change, or pending retry.</li>
 *   <li>Enforces a {@code 450 us} soft Render-Thread budget on non-urgent Phase 3/6 sweeps while
 *       never starving urgent Phase 1/2/5 safety paths.</li>
 * </ul>
 */
public final class CutSetSolverPacingState {

    /** Default soft Render-Thread time budget ({@code 450 us}) for non-urgent Phase 3/6 scans. */
    static final long DEFAULT_SOFT_NON_URGENT_BUDGET_NANOS = 450_000L;
    private static final double COARSEN_MIN_MOVE_SQ = 16.0; // 4.0 m
    private static final double REFINE_MIN_MOVE_SQ = 4.0;   // 2.0 m
    private static final int COARSEN_MAX_SKIP_FRAMES = 8;
    private static final int REFINE_MAX_SKIP_FRAMES = 4;
    private static final double COARSEN_PRESSURE_THRESHOLD = 0.70;

    private long softNonUrgentBudgetNanos = DEFAULT_SOFT_NON_URGENT_BUDGET_NANOS;

    // L0 precedence reconcile state
    private boolean hasL0ReconcileState;
    private ColumnEmptyMaskView lastL0MaskInstance;
    private long lastL0MaskVersion;
    private long lastL0CacheVersion;
    private long lastL0DataRevision;
    private boolean lastL0HadUrgentRdEdge;

    // Super-node in-place refresh state
    private boolean hasSuperRefreshState;
    private long lastSuperRefreshDataRevision;

    // Full-cache coarsen sweep state
    private boolean hasCoarsenState;
    private double lastCoarsenCamX;
    private double lastCoarsenCamY;
    private double lastCoarsenCamZ;
    private long lastCoarsenRadiiHash;
    private boolean lastCoarsenZoomActive;
    private boolean lastCoarsenTruncated;
    private int framesSinceLastCoarsen;

    // Full-cache paced refinement sweep state
    private boolean hasRefineState;
    private double lastRefineCamX;
    private double lastRefineCamY;
    private double lastRefineCamZ;
    private long lastRefineRadiiHash;
    private long lastRefineCacheVersion;
    private long lastRefineDataRevision;
    private boolean lastRefineZoomActive;
    private boolean lastRefineHadPending;
    private int framesSinceLastRefine;

    // Telemetry counters
    private long skippedL0Reconciles;
    private long skippedCoarsenSweeps;
    private long skippedRefineSweeps;
    private long softBudgetDeferrals;

    /** Clears all pacing windows and counters (e.g. on world/dimension epoch reset). */
    public void reset() {
        invalidate();
        skippedL0Reconciles = 0L;
        skippedCoarsenSweeps = 0L;
        skippedRefineSweeps = 0L;
        softBudgetDeferrals = 0L;
    }

    /** Invalidates cached sweep baselines (e.g. after rollback) while preserving counters. */
    public void invalidate() {
        hasL0ReconcileState = false;
        lastL0MaskInstance = null;
        lastL0HadUrgentRdEdge = true;
        hasSuperRefreshState = false;
        hasCoarsenState = false;
        lastCoarsenTruncated = false;
        framesSinceLastCoarsen = 0;
        hasRefineState = false;
        lastRefineHadPending = false;
        framesSinceLastRefine = 0;
    }

    /** Configures the soft non-urgent RT time budget in nanoseconds ({@code <= 0} disables budget cap). */
    void setSoftNonUrgentBudgetNanos(long budgetNanos) {
        this.softNonUrgentBudgetNanos = budgetNanos;
    }

    public long skippedL0Reconciles() {
        return skippedL0Reconciles;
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
            long dataRev,
            boolean dataRevisionChanged,
            boolean phase1RetiredAny) {
        boolean effectiveDataChange = (dataRev != lastL0DataRevision) || (dataRevisionChanged && dataRev == 0L);
        if (!hasL0ReconcileState || effectiveDataChange || phase1RetiredAny || lastL0HadUrgentRdEdge) {
            return false;
        }
        if (mask != lastL0MaskInstance) {
            return false;
        }
        long maskVer = mask.mutationVersion();
        if (mask != ColumnEmptyMaskView.EMPTY && !(mask instanceof ColumnEmptyMaskTable) && maskVer == 0L) {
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
            ColumnEmptyMaskView mask, long cacheVersion, long dataRev, boolean hadUrgentOrMutations) {
        hasL0ReconcileState = true;
        lastL0MaskInstance = mask;
        lastL0MaskVersion = mask.mutationVersion();
        lastL0CacheVersion = cacheVersion;
        lastL0DataRevision = dataRev;
        lastL0HadUrgentRdEdge = hadUrgentOrMutations;
    }

    /** Returns {@code true} when Phase 4 super-node in-place refresh should inspect resident super-nodes. */
    boolean shouldRefreshUpdatedSuperNodes(long dataRev, boolean dataRevisionChanged) {
        if (!dataRevisionChanged) {
            return false;
        }
        if (hasSuperRefreshState && dataRev > 0L && dataRev == lastSuperRefreshDataRevision) {
            return false;
        }
        return true;
    }

    void recordSuperRefresh(long dataRev, boolean completedWithoutCap) {
        if (completedWithoutCap) {
            hasSuperRefreshState = true;
            lastSuperRefreshDataRevision = dataRev;
        } else {
            hasSuperRefreshState = false;
        }
    }

    /** Returns {@code true} when full-cache {@code collectCoarsenCandidates} should execute this frame. */
    boolean shouldRunFullCoarsenSweep(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            DualWatermarkPressureController.ControlDirective directive) {
        if (!hasCoarsenState || lastCoarsenTruncated
                || directive.pEvict() >= COARSEN_PRESSURE_THRESHOLD
                || directive.targetRetireSlots() > 0
                || directive.admissionPaused()
                || camera.zoomActive()
                || lastCoarsenZoomActive
                || computeRadiiHash(camera, radii) != lastCoarsenRadiiHash) {
            return true;
        }
        double distSq = horizMoveSq(camera.camX(), camera.camZ(), lastCoarsenCamX, lastCoarsenCamZ);
        double dy = Math.abs(camera.camY() - lastCoarsenCamY);
        if (distSq >= COARSEN_MIN_MOVE_SQ || dy >= 4.0) {
            return true;
        }
        if ((distSq > 0.0 || dy > 0.0) && ++framesSinceLastCoarsen >= COARSEN_MAX_SKIP_FRAMES) {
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

    /** Returns {@code true} when full-cache {@code admitPacedRefinements} should execute this frame. */
    boolean shouldRunPacedRefineSweep(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            long cacheVersion,
            long dataRev,
            boolean dataRevisionChanged,
            boolean hadPhase6RootUploads) {
        boolean effectiveDataChange = (dataRev != lastRefineDataRevision) || (dataRevisionChanged && dataRev == 0L);
        if (!hasRefineState || lastRefineHadPending
                || effectiveDataChange
                || hadPhase6RootUploads
                || cacheVersion != lastRefineCacheVersion
                || camera.zoomActive()
                || lastRefineZoomActive
                || computeRadiiHash(camera, radii) != lastRefineRadiiHash) {
            return true;
        }
        double distSq = horizMoveSq(camera.camX(), camera.camZ(), lastRefineCamX, lastRefineCamZ);
        double dy = Math.abs(camera.camY() - lastRefineCamY);
        if (distSq >= REFINE_MIN_MOVE_SQ || dy >= 2.0) {
            return true;
        }
        if ((distSq > 0.0 || dy > 0.0) && ++framesSinceLastRefine >= REFINE_MAX_SKIP_FRAMES) {
            return true;
        }
        skippedRefineSweeps++;
        return false;
    }

    void recordRefineSweep(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            long cacheVersion,
            long dataRev,
            boolean hadPending) {
        hasRefineState = true;
        lastRefineCamX = camera.camX();
        lastRefineCamY = camera.camY();
        lastRefineCamZ = camera.camZ();
        lastRefineRadiiHash = computeRadiiHash(camera, radii);
        lastRefineCacheVersion = cacheVersion;
        lastRefineDataRevision = dataRev;
        lastRefineZoomActive = camera.zoomActive();
        lastRefineHadPending = hadPending;
        framesSinceLastRefine = 0;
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
