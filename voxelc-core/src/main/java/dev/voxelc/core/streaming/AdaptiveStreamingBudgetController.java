package dev.voxelc.core.streaming;

/**
 * Unified, zero-allocation, closed-loop Render-Thread streaming budget controller.
 *
 * <p>Replaces fragmented open-loop hardcoded thresholds across snapshot capture, LOD 0 uploads,
 * radial horizon quadtree swaps, async disk load queuing, and live chunk unload rescue with a
 * single closed-loop control surface driven by real runtime feedback:
 * <ul>
 *   <li>Non-streaming Render-Thread EMA ({@code totalRtNanos - streamingRtNanos});</li>
 *   <li>Per-swap radial horizon cost EMA ({@code elapsedNanos / transitions});</li>
 *   <li>AIMD staging-slab ceiling ratio reacting to {@code RingStagingBelt} overflow flushes;</li>
 *   <li>Continuous camera flight demand (with discrete pose-jump displacement fallback);</li>
 *   <li>Live dirty/upload/near-hole/overdue/codec-queue backpressure signals.</li>
 * </ul>
 *
 * <p>Pure JDK 25 primitives and math only; allocates zero heap objects per frame by mutating a
 * single reusable {@link FrameBudget} instance.
 */
public final class AdaptiveStreamingBudgetController {

    /** Steady-state total Render-Thread target ({@code 1.15 ms}) when idle or walking. */
    public static final long STEADY_RT_TARGET_NANOS = 1_150_000L;

    /** Elevated total Render-Thread target ({@code 1.45 ms}) under flight or near-hole demand. */
    public static final long DEMAND_RT_TARGET_NANOS = 1_450_000L;

    /** Minimum per-stage Render-Thread floor ({@code 0.08 ms}) guaranteeing forward progress. */
    public static final long MIN_STAGE_BUDGET_NANOS = 80_000L;

    /** Minimum unified streaming time envelope ({@code 0.24 ms}) across all three stages. */
    public static final long MIN_TOTAL_STREAMING_BUDGET_NANOS = MIN_STAGE_BUDGET_NANOS * 3L;

    /** Minimum horizon floor ({@code 0.16 ms}) preserved when near-ring holes are pending. */
    public static final long NEAR_HOLE_HORIZON_FLOOR_NANOS = 160_000L;

    /** Initial conservative estimate for non-streaming Render-Thread overhead ({@code 0.18 ms}). */
    public static final long INITIAL_NON_STREAMING_RT_NANOS = 180_000L;

    /** Maximum single-frame non-streaming RT sample accepted into EMA (filters GC STW spikes). */
    private static final long MAX_NON_STREAMING_SAMPLE_NANOS = 4_000_000L;

    /** Initial per-swap radial horizon cost estimate ({@code 55 us/swap}). */
    public static final long INITIAL_EMA_NS_PER_RADIAL_SWAP = 55_000L;

    /** Lower clamp for radial swap cost EMA ({@code 25 us/swap}). */
    public static final long MIN_EMA_NS_PER_RADIAL_SWAP = 25_000L;

    /** Upper clamp for radial swap cost EMA ({@code 400 us/swap}). */
    public static final long MAX_EMA_NS_PER_RADIAL_SWAP = 400_000L;

    /** Initial AIMD total staging-slab utilization ceiling ({@code 86%}). */
    public static final double INITIAL_STAGING_RATIO = 0.86;

    /** Lower AIMD floor for total staging-slab utilization ceiling ({@code 70%}). */
    public static final double MIN_STAGING_RATIO = 0.70;

    /** Upper AIMD cap for total staging-slab utilization ceiling ({@code 90%}). */
    public static final double MAX_STAGING_RATIO = 0.90;

    /** Multiplicative/step backoff applied on any frame with staging slab overflow ({@code -6%}). */
    public static final double STAGING_OVERFLOW_BACKOFF = 0.06;

    /** Gentle additive recovery step after {@link #STAGING_RECOVERY_CLEAN_FRAMES} clean flushes. */
    public static final double STAGING_RECOVERY_STEP = 0.01;

    /** Consecutive overflow-free flushes required before incrementing staging ceiling by {@code +1%}. */
    public static final int STAGING_RECOVERY_CLEAN_FRAMES = 8;

    /** Minimum fraction of staging slab strictly reserved for Horizon above LOD 0 ({@code 12%}). */
    public static final double MIN_HORIZON_RESERVE_RATIO = 0.12;

    /** Maximum fraction of staging slab strictly reserved for Horizon under peak demand ({@code 30%}). */
    public static final double MAX_HORIZON_RESERVE_RATIO = 0.30;

    /** Minimum radial swaps permitted per frame for steady progress. */
    public static final int MIN_RADIAL_SWAPS = 4;

    /** Maximum radial swaps permitted per frame under light terrain / high headroom. */
    public static final int MAX_RADIAL_SWAPS = 28;

    /** Radial swap cap when Horizon arena is admission-paused or pool utilization >= {@code 72%}. */
    public static final int THROTTLED_MAX_RADIAL_SWAPS = 8;

    /** Horizon pool utilization threshold prioritizing Phase C coarsening over expansion. */
    public static final double HORIZON_POOL_THROTTLE_UTIL = 0.72;

    /** Minimum async cold disk loads queued per frame. */
    public static final int MIN_ASYNC_LOADS_PER_FRAME = 16;

    /** Maximum async cold disk loads queued per frame under high crossing speed or near backlog. */
    public static final int MAX_ASYNC_LOADS_PER_FRAME = 32;

    /** Unthrottled deep-strata unload rescue budget ({@code 1.50 ms}) when codec queue <= 50%. */
    public static final long DEFAULT_UNLOAD_DEEP_BUDGET_NANOS = 1_500_000L;

    /** Minimum deep-strata unload rescue budget ({@code 0.25 ms}) at >= 95% codec queue saturation. */
    public static final long MIN_UNLOAD_DEEP_BUDGET_NANOS = 250_000L;

    /** Maximum per-column section cap at start of gradual codec backpressure ({@code > 50%}). */
    public static final int BACKPRESSURE_START_SECTIONS_PER_COLUMN = 24;

    /** Minimum per-column section cap at peak codec backpressure ({@code >= 95%}). */
    public static final int MIN_UNLOAD_SECTIONS_PER_COLUMN = 6;

    private static final double NON_STREAMING_EMA_ALPHA = 0.20;
    private static final double RADIAL_SWAP_EMA_ALPHA = 0.25;
    private static final double FLIGHT_DEMAND_SPEED_FLOOR = 8.0;
    private static final double FLIGHT_DEMAND_SPEED_SPAN = 52.0;
    private static final double FLIGHT_DEMAND_DECAY_TAU_SEC = 0.35;
    private static final double CONCENTRIC_FLIGHT_DEMAND_THRESHOLD = 0.15;
    private static final long DISP_SAMPLE_WINDOW_NANOS = 200_000_000L;
    private static final long MIN_INSTANT_JUMP_DT_NANOS = 16_000_000L;
    private static final double INSTANT_JUMP_DISP_BLOCKS = 6.0;

    /**
     * Reusable mutable per-frame budget slice populated in-place by {@link #planFrame}.
     * Zero per-frame heap allocations.
     */
    public static final class FrameBudget {
        private long totalStreamingBudgetNanos;
        private long snapshotTimeBudgetNanos;
        private long uploadTimeBudgetNanos;
        private long horizonTimeBudgetNanos;
        private long lod0StagingWatermarkBytes;
        private long horizonStagingWatermarkBytes;
        private int maxRadialSwaps;
        private int maxAsyncLoadsPerFrame;
        private boolean concentricBacklogActive;
        private long unloadRescueDeepBudgetNanos;
        private int unloadRescueMaxSectionsPerColumn;
        private boolean hasNearRingBacklog;
        private boolean throttleHorizonSwaps;
        private long emaNsPerSwapSnapshot;

        FrameBudget() {
            resetDefaults();
        }

        void resetDefaults() {
            this.totalStreamingBudgetNanos = STEADY_RT_TARGET_NANOS - INITIAL_NON_STREAMING_RT_NANOS;
            this.snapshotTimeBudgetNanos = 320_000L;
            this.uploadTimeBudgetNanos = 320_000L;
            this.horizonTimeBudgetNanos = this.totalStreamingBudgetNanos - 640_000L;
            this.lod0StagingWatermarkBytes = 0L;
            this.horizonStagingWatermarkBytes = 0L;
            this.maxRadialSwaps = 12;
            this.maxAsyncLoadsPerFrame = MIN_ASYNC_LOADS_PER_FRAME;
            this.concentricBacklogActive = false;
            this.unloadRescueDeepBudgetNanos = DEFAULT_UNLOAD_DEEP_BUDGET_NANOS;
            this.unloadRescueMaxSectionsPerColumn = Integer.MAX_VALUE;
            this.hasNearRingBacklog = false;
            this.throttleHorizonSwaps = false;
            this.emaNsPerSwapSnapshot = INITIAL_EMA_NS_PER_RADIAL_SWAP;
        }

        /** @return unified Render-Thread streaming time envelope for all three stages combined. */
        public long totalStreamingBudgetNanos() {
            return totalStreamingBudgetNanos;
        }

        /** @return planned Stage-1 main-thread COW snapshot capture time slice in nanoseconds. */
        public long snapshotTimeBudgetNanos() {
            return snapshotTimeBudgetNanos;
        }

        /** @return planned Stage-1 LOD 0 section upload time slice in nanoseconds. */
        public long uploadTimeBudgetNanos() {
            return uploadTimeBudgetNanos;
        }

        /** @return planned Stage-1 radial horizon quadtree time slice in nanoseconds. */
        public long horizonTimeBudgetNanos() {
            return horizonTimeBudgetNanos;
        }

        /**
         * Computes the effective upload time budget after snapshots complete, rolling unused
         * snapshot time forward or tightening on snapshot overshoot while preserving the
         * planned horizon slice and minimal upload floor.
         */
        public long remainingUploadBudgetNanos(long elapsedSnapshotNanos) {
            long elapsed = Math.max(0L, elapsedSnapshotNanos);
            long remainingForUpload = totalStreamingBudgetNanos - elapsed - horizonTimeBudgetNanos;
            long upper = Math.max(MIN_STAGE_BUDGET_NANOS, totalStreamingBudgetNanos - MIN_STAGE_BUDGET_NANOS);
            return Math.clamp(remainingForUpload, MIN_STAGE_BUDGET_NANOS, upper);
        }

        /**
         * Computes the remaining horizon time budget after snapshots and uploads finish:
         * unused time from earlier stages flows automatically into Horizon, while earlier
         * overshoots tighten Horizon down to its forward-progress floor (elevated to
         * {@link #NEAR_HOLE_HORIZON_FLOOR_NANOS} whenever near-ring holes are pending).
         */
        public long remainingHorizonBudgetNanos(long elapsedStreamingNanos) {
            long elapsed = Math.max(0L, elapsedStreamingNanos);
            long remaining = totalStreamingBudgetNanos - elapsed;
            long floor = hasNearRingBacklog ? NEAR_HOLE_HORIZON_FLOOR_NANOS : MIN_STAGE_BUDGET_NANOS;
            long ceiling = Math.max(floor, totalStreamingBudgetNanos);
            return Math.clamp(remaining, floor, ceiling);
        }

        /**
         * Computes the effective radial swap cap matching an actual remaining horizon time budget
         * (e.g. from {@link #remainingHorizonBudgetNanos(long)}).
         */
        public int effectiveMaxRadialSwaps(long effectiveHorizonBudgetNanos) {
            return computeRadialSwaps(
                    Math.max(MIN_STAGE_BUDGET_NANOS, effectiveHorizonBudgetNanos),
                    emaNsPerSwapSnapshot,
                    throttleHorizonSwaps);
        }

        /** @return LOD 0 staging-slab byte watermark (strictly below {@link #horizonStagingWatermarkBytes()}). */
        public long lod0StagingWatermarkBytes() {
            return lod0StagingWatermarkBytes;
        }

        /** @return Horizon staging-slab byte watermark (reserving 12%–30% headroom above LOD 0). */
        public long horizonStagingWatermarkBytes() {
            return horizonStagingWatermarkBytes;
        }

        /** @return planned radial horizon swaps/frame derived from {@code horizonTimeBudget / emaNsPerRadialSwap}. */
        public int maxRadialSwaps() {
            return maxRadialSwaps;
        }

        /** @return continuous async cold-disk load cap per frame in {@code [16, 32]}. */
        public int maxAsyncLoadsPerFrame() {
            return maxAsyncLoadsPerFrame;
        }

        /** @return {@code true} when continuous flight demand >= 0.15 OR near-ring holes are pending. */
        public boolean concentricBacklogActive() {
            return concentricBacklogActive;
        }

        /** @return adaptive deep-strata unload rescue time cap per frame in nanoseconds. */
        public long unloadRescueDeepBudgetNanos() {
            return unloadRescueDeepBudgetNanos;
        }

        /** @return adaptive per-column unload rescue section cap under gradual codec backpressure. */
        public int unloadRescueMaxSectionsPerColumn() {
            return unloadRescueMaxSectionsPerColumn;
        }
    }

    private final FrameBudget budget = new FrameBudget();

    private long emaNonStreamingRtNanos = INITIAL_NON_STREAMING_RT_NANOS;
    private boolean hasFrameTimingSample;
    private long emaNsPerRadialSwap = INITIAL_EMA_NS_PER_RADIAL_SWAP;
    private double effectiveTotalStagingRatio = INITIAL_STAGING_RATIO;
    private int consecutiveCleanFlushFrames;

    private double lastCamX = Double.NaN;
    private double lastCamZ = Double.NaN;
    private long lastSampleNanos;
    private double sampledDispSpeed;
    private long lastPlanNanos;
    private boolean hasPlanClock;
    private double flightDemand;

    /** Resets all closed-loop EMA, AIMD, and motion-history state (called on world switch/reset). */
    public void reset() {
        emaNonStreamingRtNanos = INITIAL_NON_STREAMING_RT_NANOS;
        hasFrameTimingSample = false;
        emaNsPerRadialSwap = INITIAL_EMA_NS_PER_RADIAL_SWAP;
        effectiveTotalStagingRatio = INITIAL_STAGING_RATIO;
        consecutiveCleanFlushFrames = 0;
        lastCamX = Double.NaN;
        lastCamZ = Double.NaN;
        lastSampleNanos = 0L;
        sampledDispSpeed = 0.0;
        lastPlanNanos = 0L;
        hasPlanClock = false;
        flightDemand = 0.0;
        budget.resetDefaults();
    }

    /**
     * Records completed frame Render-Thread timings to track non-streaming RT overhead.
     *
     * @param totalRtNanos     total VoxelC Render-Thread work on the completed frame
     * @param streamingRtNanos portion spent in Stage-1 streaming (snapshots + uploads + horizon)
     */
    public void recordFrameTiming(long totalRtNanos, long streamingRtNanos) {
        long safeTotal = Math.max(0L, totalRtNanos);
        long safeStreaming = Math.max(0L, streamingRtNanos);
        long nonStreaming = Math.min(MAX_NON_STREAMING_SAMPLE_NANOS, Math.max(0L, safeTotal - safeStreaming));
        if (!hasFrameTimingSample) {
            emaNonStreamingRtNanos = nonStreaming;
            hasFrameTimingSample = true;
        } else {
            emaNonStreamingRtNanos = Math.round(
                    emaNonStreamingRtNanos * (1.0 - NON_STREAMING_EMA_ALPHA)
                            + nonStreaming * NON_STREAMING_EMA_ALPHA);
        }
    }

    /**
     * Records elapsed Render-Thread cost and committed transitions from a radial horizon pump.
     *
     * @param elapsedNanos wall-clock nanoseconds spent in {@code pumpRadialHorizon}
     * @param transitions  number of quadtree transitions committed
     */
    public void recordRadialHorizonOutcome(long elapsedNanos, int transitions) {
        if (transitions <= 0 || elapsedNanos <= 0L) {
            return;
        }
        long perSwap = Math.clamp(elapsedNanos / transitions, MIN_EMA_NS_PER_RADIAL_SWAP, MAX_EMA_NS_PER_RADIAL_SWAP);
        emaNsPerRadialSwap = Math.clamp(
                Math.round(emaNsPerRadialSwap * (1.0 - RADIAL_SWAP_EMA_ALPHA) + perSwap * RADIAL_SWAP_EMA_ALPHA),
                MIN_EMA_NS_PER_RADIAL_SWAP,
                MAX_EMA_NS_PER_RADIAL_SWAP);
    }

    /**
     * Updates AIMD staging-slab ceiling ratio from the previous frame's {@code RingStagingBelt} flush.
     *
     * @param overflowCount number of elastic overflow staging buffers allocated on that flush
     */
    public void recordStagingFlush(int overflowCount) {
        if (overflowCount > 0) {
            effectiveTotalStagingRatio = Math.max(
                    MIN_STAGING_RATIO, effectiveTotalStagingRatio - STAGING_OVERFLOW_BACKOFF);
            consecutiveCleanFlushFrames = 0;
        } else {
            consecutiveCleanFlushFrames++;
            if (consecutiveCleanFlushFrames >= STAGING_RECOVERY_CLEAN_FRAMES) {
                effectiveTotalStagingRatio = Math.min(
                        MAX_STAGING_RATIO, effectiveTotalStagingRatio + STAGING_RECOVERY_STEP);
                consecutiveCleanFlushFrames = 0;
            }
        }
    }

    /**
     * Computes all Stage-1 streaming budgets deterministically from closed-loop telemetry and
     * current live backlog/motion signals, updating and returning the reusable {@link FrameBudget}.
     */
    public FrameBudget planFrame(
            long stagingSlabCapacityBytes,
            long unloadRescueConsumedNanos,
            int liveDirtyInRangeCount,
            boolean hasHighPriorityDirty,
            int pendingUploadCount,
            int pendingNearOnlyCount,
            int overdueLod1Count,
            boolean horizonAdmissionPaused,
            double horizonPoolUtil,
            double horizontalSpeedBlocksPerSec,
            double camX,
            double camZ,
            long nowNanos,
            int lookAheadChunks,
            int queuedCodecTasks,
            int maxQueuedCodecTasks,
            boolean initialTakeoverReady) {
        int safeDirty = Math.max(0, liveDirtyInRangeCount);
        int safePendingUploads = Math.max(0, pendingUploadCount);
        int safeNearOnly = Math.max(0, pendingNearOnlyCount);
        int safeOverdue = Math.max(0, overdueLod1Count);
        double safePoolUtil = Double.isFinite(horizonPoolUtil) ? Math.max(0.0, horizonPoolUtil) : 0.0;

        double effectiveSpeed = updateMotionAndFlightDemand(horizontalSpeedBlocksPerSec, camX, camZ, nowNanos);

        double nearPressure = Math.clamp(safeNearOnly / 16.0, 0.0, 1.0);
        double demandBoost = Math.max(flightDemand, nearPressure);
        long rtTargetNanos = STEADY_RT_TARGET_NANOS
                + Math.round((DEMAND_RT_TARGET_NANOS - STEADY_RT_TARGET_NANOS) * demandBoost);
        long availableStreaming = rtTargetNanos - emaNonStreamingRtNanos - Math.max(0L, unloadRescueConsumedNanos);
        long totalStreaming = Math.clamp(availableStreaming, MIN_TOTAL_STREAMING_BUDGET_NANOS, DEMAND_RT_TARGET_NANOS);

        partitionStageBudgets(
                totalStreaming, safeDirty, hasHighPriorityDirty, safePendingUploads,
                safeNearOnly, safeOverdue, horizonAdmissionPaused, initialTakeoverReady);

        computeStagingWatermarks(stagingSlabCapacityBytes, nearPressure);

        boolean throttleSwaps = horizonAdmissionPaused || safePoolUtil >= HORIZON_POOL_THROTTLE_UTIL;
        budget.throttleHorizonSwaps = throttleSwaps;
        budget.hasNearRingBacklog = safeNearOnly > 0;
        budget.emaNsPerSwapSnapshot = emaNsPerRadialSwap;
        budget.maxRadialSwaps = computeRadialSwaps(budget.horizonTimeBudgetNanos, emaNsPerRadialSwap, throttleSwaps);

        double speedScale = lookAheadChunks > 0 ? 1.0 : 0.5;
        double chunkCrossingRate = (effectiveSpeed / 16.0) * speedScale;
        double asyncDemand = Math.clamp(
                chunkCrossingRate / 5.0 + safeNearOnly / 24.0 + safeOverdue / 32.0, 0.0, 1.0);
        budget.maxAsyncLoadsPerFrame = MIN_ASYNC_LOADS_PER_FRAME
                + (int) Math.round((MAX_ASYNC_LOADS_PER_FRAME - MIN_ASYNC_LOADS_PER_FRAME) * asyncDemand);
        budget.concentricBacklogActive = flightDemand >= CONCENTRIC_FLIGHT_DEMAND_THRESHOLD || safeNearOnly > 0;

        computeUnloadRescueCaps(queuedCodecTasks, maxQueuedCodecTasks);
        return budget;
    }

    private double updateMotionAndFlightDemand(
            double horizontalSpeedBlocksPerSec, double camX, double camZ, long nowNanos) {
        double reportedSpeed = Double.isFinite(horizontalSpeedBlocksPerSec)
                ? Math.max(0.0, horizontalSpeedBlocksPerSec) : 0.0;
        boolean validPos = Double.isFinite(camX) && Double.isFinite(camZ);
        if (validPos) {
            if (Double.isNaN(lastCamX)) {
                lastCamX = camX;
                lastCamZ = camZ;
                lastSampleNanos = nowNanos;
                sampledDispSpeed = 0.0;
            } else {
                long dtNanos = nowNanos - lastSampleNanos;
                double disp = Math.hypot(camX - lastCamX, camZ - lastCamZ);
                if (dtNanos >= DISP_SAMPLE_WINDOW_NANOS) {
                    sampledDispSpeed = disp * 1_000_000_000.0 / dtNanos;
                    lastCamX = camX;
                    lastCamZ = camZ;
                    lastSampleNanos = nowNanos;
                } else if (dtNanos > 0L && disp >= INSTANT_JUMP_DISP_BLOCKS) {
                    double instantSpeed = disp * 1_000_000_000.0 / Math.max(dtNanos, MIN_INSTANT_JUMP_DT_NANOS);
                    sampledDispSpeed = Math.max(sampledDispSpeed, instantSpeed);
                } else if (dtNanos < 0L) {
                    lastCamX = camX;
                    lastCamZ = camZ;
                    lastSampleNanos = nowNanos;
                    sampledDispSpeed = 0.0;
                }
            }
        }
        double effectiveSpeed = Math.max(reportedSpeed, sampledDispSpeed);
        double speedDemand = Math.clamp(
                (effectiveSpeed - FLIGHT_DEMAND_SPEED_FLOOR) / FLIGHT_DEMAND_SPEED_SPAN, 0.0, 1.0);
        if (hasPlanClock && nowNanos > lastPlanNanos) {
            double dtSec = Math.min(2.0, (nowNanos - lastPlanNanos) * 1.0e-9);
            double decay = Math.exp(-dtSec / FLIGHT_DEMAND_DECAY_TAU_SEC);
            flightDemand = Math.max(speedDemand, flightDemand * decay);
        } else {
            flightDemand = speedDemand;
        }
        lastPlanNanos = nowNanos;
        hasPlanClock = true;
        return effectiveSpeed;
    }

    private void partitionStageBudgets(
            long totalStreaming,
            int liveDirtyCount,
            boolean hasHighPriorityDirty,
            int pendingUploadCount,
            int pendingNearOnlyCount,
            int overdueLod1Count,
            boolean horizonAdmissionPaused,
            boolean initialTakeoverReady) {
        double dirtyDemand = Math.clamp(liveDirtyCount / 64.0, 0.0, 1.0);
        double uploadDemand = Math.clamp(pendingUploadCount / 48.0, 0.0, 1.0);
        double nearDemand = Math.clamp(pendingNearOnlyCount / 16.0, 0.0, 1.0);
        double overdueDemand = Math.clamp(overdueLod1Count / 16.0, 0.0, 1.0);

        double wSnap = (liveDirtyCount > 0 || hasHighPriorityDirty)
                ? (0.25 + 0.55 * dirtyDemand + (hasHighPriorityDirty ? 0.25 : 0.0))
                : 0.12;
        double wUpload = pendingUploadCount > 0
                ? (0.25 + 0.65 * uploadDemand)
                : 0.12;
        if (!initialTakeoverReady) {
            wSnap += 0.30;
            wUpload += 0.35;
        }
        double wHorizon = horizonAdmissionPaused
                ? (0.25 + 0.20 * overdueDemand)
                : (0.25 + 0.50 * flightDemand + 0.55 * nearDemand + 0.20 * overdueDemand);

        long distributable = Math.max(0L, totalStreaming - MIN_TOTAL_STREAMING_BUDGET_NANOS);
        double sumW = wSnap + wUpload + wHorizon;
        long snapBudget = MIN_STAGE_BUDGET_NANOS + Math.round(distributable * (wSnap / sumW));
        long uploadBudget = MIN_STAGE_BUDGET_NANOS + Math.round(distributable * (wUpload / sumW));
        long horizonBudget = totalStreaming - snapBudget - uploadBudget;
        if (horizonBudget < MIN_STAGE_BUDGET_NANOS) {
            long deficit = MIN_STAGE_BUDGET_NANOS - horizonBudget;
            long trimSnap = Math.min(deficit, Math.max(0L, snapBudget - MIN_STAGE_BUDGET_NANOS));
            snapBudget -= trimSnap;
            deficit -= trimSnap;
            long trimUpload = Math.min(deficit, Math.max(0L, uploadBudget - MIN_STAGE_BUDGET_NANOS));
            uploadBudget -= trimUpload;
            horizonBudget = totalStreaming - snapBudget - uploadBudget;
        }

        budget.totalStreamingBudgetNanos = totalStreaming;
        budget.snapshotTimeBudgetNanos = snapBudget;
        budget.uploadTimeBudgetNanos = uploadBudget;
        budget.horizonTimeBudgetNanos = horizonBudget;
    }

    private void computeStagingWatermarks(long stagingSlabCapacityBytes, double nearPressure) {
        long cap = Math.max(0L, stagingSlabCapacityBytes);
        if (cap == 0L) {
            budget.horizonStagingWatermarkBytes = 0L;
            budget.lod0StagingWatermarkBytes = 0L;
            return;
        }
        double horizonDemand = Math.max(flightDemand, nearPressure);
        double horizonReserveRatio = MIN_HORIZON_RESERVE_RATIO
                + (MAX_HORIZON_RESERVE_RATIO - MIN_HORIZON_RESERVE_RATIO) * horizonDemand;
        double lod0Ratio = Math.max(0.25, effectiveTotalStagingRatio - horizonReserveRatio);
        long horizonWatermark = Math.max(1L, Math.round(cap * effectiveTotalStagingRatio));
        long lod0Watermark = Math.min(horizonWatermark - 1L, Math.max(0L, Math.round(cap * lod0Ratio)));
        budget.horizonStagingWatermarkBytes = horizonWatermark;
        budget.lod0StagingWatermarkBytes = lod0Watermark;
    }

    private void computeUnloadRescueCaps(int queuedCodecTasks, int maxQueuedCodecTasks) {
        double codecUtil = maxQueuedCodecTasks > 0
                ? Math.clamp((double) Math.max(0, queuedCodecTasks) / maxQueuedCodecTasks, 0.0, 1.0)
                : 0.0;
        if (codecUtil <= 0.50) {
            budget.unloadRescueDeepBudgetNanos = DEFAULT_UNLOAD_DEEP_BUDGET_NANOS;
            budget.unloadRescueMaxSectionsPerColumn = Integer.MAX_VALUE;
            return;
        }
        double pressure = Math.clamp((codecUtil - 0.50) / 0.45, 0.0, 1.0);
        budget.unloadRescueDeepBudgetNanos = DEFAULT_UNLOAD_DEEP_BUDGET_NANOS
                - Math.round((DEFAULT_UNLOAD_DEEP_BUDGET_NANOS - MIN_UNLOAD_DEEP_BUDGET_NANOS) * pressure);
        budget.unloadRescueMaxSectionsPerColumn = BACKPRESSURE_START_SECTIONS_PER_COLUMN
                - (int) Math.round(
                        (BACKPRESSURE_START_SECTIONS_PER_COLUMN - MIN_UNLOAD_SECTIONS_PER_COLUMN) * pressure);
    }

    private static int computeRadialSwaps(long horizonBudgetNanos, long nsPerSwap, boolean throttled) {
        long safeNsPerSwap = Math.max(MIN_EMA_NS_PER_RADIAL_SWAP, nsPerSwap);
        int swaps = (int) Math.clamp(horizonBudgetNanos / safeNsPerSwap, MIN_RADIAL_SWAPS, MAX_RADIAL_SWAPS);
        return throttled ? Math.min(swaps, THROTTLED_MAX_RADIAL_SWAPS) : swaps;
    }

    /** @return latest reusable {@link FrameBudget} computed by {@link #planFrame}. */
    public FrameBudget currentBudget() {
        return budget;
    }

    /** @return current smoothed non-streaming Render-Thread overhead in nanoseconds. */
    public long emaNonStreamingRtNanos() {
        return emaNonStreamingRtNanos;
    }

    /** @return current smoothed cost per radial horizon swap in nanoseconds. */
    public long emaNsPerRadialSwap() {
        return emaNsPerRadialSwap;
    }

    /** @return current AIMD-controlled total staging-slab utilization ratio in {@code [0.70, 0.90]}. */
    public double effectiveTotalStagingRatio() {
        return effectiveTotalStagingRatio;
    }

    /** @return current continuous flight demand in {@code [0.0, 1.0]}. */
    public double flightDemand() {
        return flightDemand;
    }
}
