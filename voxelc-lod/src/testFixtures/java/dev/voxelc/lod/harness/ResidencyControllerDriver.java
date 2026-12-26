package dev.voxelc.lod.harness;

import dev.voxelc.lod.control.HorizonArenaPort;

/**
 * Harness adapter connecting either {@code L-1a}'s real nested-monotone residency controller or a
 * test/fault-injected reference fixture to {@link ResidencyFuzzOracle}.
 */
public interface ResidencyControllerDriver {

    /**
     * Per-frame control-plane outcome returned by {@link #stepFrame(TimelineFrame,
     * HorizonArenaPort)}.
     *
     * @param admissionPaused {@code true} when dual-watermark {@code P_admit}/{@code P_evict}
     *     paused new admissions
     * @param diskBoundKeys keys emitted toward disk/cache persistence (must have {@code
     *     PackedNodeKey[56:55] == 0})
     */
    record StepOutcome(boolean admissionPaused, long[] diskBoundKeys) {
        private static final long[] EMPTY = new long[0];

        /** Non-paused step with zero disk-bound key emissions. */
        public static final StepOutcome ACTIVE_EMPTY = new StepOutcome(false, EMPTY);

        public StepOutcome {
            diskBoundKeys = diskBoundKeys == null ? EMPTY : diskBoundKeys.clone();
        }
    }

    /** Notifies the controller of a clean world/dimension epoch switch after arena reset. */
    void onDimensionReset(long newWorldEpoch, HorizonArenaPort arena);

    /** Advances the controller by one frame against {@code arena} and returns step telemetry. */
    StepOutcome stepFrame(TimelineFrame frame, HorizonArenaPort arena);
}
