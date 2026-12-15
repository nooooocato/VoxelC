package dev.voxelc.lod.control;

/**
 * Frozen {@code C-0} pure-JDK arena control port decoupling {@code :voxelc-lod}'s nested monotone
 * control plane ({@code L-1a}) from both headless outside-judge oracles
 * ({@code T-1} {@code InMemoryHorizonArenaOracle}) and the live GPU arena adapter
 * ({@code L-1b} {@code VmaRegionArena} bridge).
 */
public interface HorizonArenaPort {

    /** Applies one frame's batched nested-monotone hide/unhide/upload/retire transitions. */
    ApplyResult applyDelta(CutSetDelta delta);

    /** Samples resident + net-new inflight pool utilization and compile-time EMA for {@code frameIndex}. */
    ArenaPressureSnapshot snapshotPressure(long frameIndex);

    /** Advances {@code N+3} deferred-free quarantine through {@code completedFrameIndex}; returns reclaimed slots. */
    int drainQuarantine(long completedFrameIndex);

    /** Clears all horizon residency state cleanly on world/dimension epoch change. */
    void resetForEpoch(long newWorldEpoch);

    /** Immutable per-batch execution outcome returned by {@link #applyDelta(CutSetDelta)}. */
    record ApplyResult(
            int uploadedCount,
            int hiddenCount,
            int unhiddenCount,
            int retiredCount,
            int failedCapacityCount
    ) {
        /** Zero-action apply result. */
        public static final ApplyResult EMPTY = new ApplyResult(0, 0, 0, 0, 0);

        public ApplyResult {
            if (uploadedCount < 0 || hiddenCount < 0 || unhiddenCount < 0
                    || retiredCount < 0 || failedCapacityCount < 0) {
                throw new IllegalArgumentException("ApplyResult counts must be non-negative");
            }
        }
    }
}
