package dev.voxelc.lod.control;

import java.util.Arrays;

/**
 * Frozen {@code C-0} pure-JDK arena control port decoupling {@code :voxelc-lod}'s nested monotone
 * control plane ({@code L-1a}) from both headless outside-judge oracles ({@code T-1} {@code
 * InMemoryHorizonArenaOracle}) and the live GPU arena adapter ({@code L-1b} {@code VmaRegionArena}
 * bridge).
 */
public interface HorizonArenaPort {

    /** Applies one frame's batched nested-monotone hide/unhide/upload/retire transitions. */
    ApplyResult applyDelta(CutSetDelta delta);

    /**
     * Samples resident + net-new inflight pool utilization and compile-time EMA for {@code
     * frameIndex}.
     */
    ArenaPressureSnapshot snapshotPressure(long frameIndex);

    /**
     * Advances {@code N+3} deferred-free quarantine through {@code completedFrameIndex}; returns
     * reclaimed slots.
     */
    int drainQuarantine(long completedFrameIndex);

    /** Clears all horizon residency state cleanly on world/dimension epoch change. */
    void resetForEpoch(long newWorldEpoch);

    /**
     * Immutable-view per-batch execution outcome returned by {@link #applyDelta(CutSetDelta)}.
     *
     * <p>{@code uploadOutcomes} may reference a caller-owned zero-allocation reusable scratch array
     * whose valid prefix is {@code [0 .. uploadOutcomeCount)}, aligned 1:1 with {@link
     * CutSetDelta#uploads()}.
     */
    record ApplyResult(
            int uploadedCount,
            int hiddenCount,
            int unhiddenCount,
            int retiredCount,
            int failedCapacityCount,
            byte[] uploadOutcomes,
            int uploadOutcomeCount) {
        /** Upload succeeded and allocated or COW-updated its GPU arena slot. */
        public static final byte OUTCOME_UPLOADED = 0;

        /** Upload rejected due to GPU arena VRAM/slot capacity or slab fragmentation. */
        public static final byte OUTCOME_FAILED_CAPACITY = 1;

        /**
         * Upload skipped due to transient RAM/LRU cache miss (NOT VRAM capacity; must NOT hide
         * parent).
         */
        public static final byte OUTCOME_MISSING_LRU = 2;

        /**
         * Upload payload packed to 0 quads (confirmed empty geometry; must NOT register ghost
         * ACTIVE entry).
         */
        public static final byte OUTCOME_EMPTY_GEOMETRY = 3;

        /**
         * Upload payload became 0 quads after Stream-1 shedding (must NOT register ghost ACTIVE
         * entry).
         */
        public static final byte OUTCOME_EMPTY_SHED = 4;

        /** Shared zero-length outcome array for simple/back-compat callers. */
        public static final byte[] EMPTY_OUTCOMES = new byte[0];

        /** Zero-action apply result. */
        public static final ApplyResult EMPTY = new ApplyResult(0, 0, 0, 0, 0, EMPTY_OUTCOMES, 0);

        public ApplyResult {
            if (uploadedCount < 0
                    || hiddenCount < 0
                    || unhiddenCount < 0
                    || retiredCount < 0
                    || failedCapacityCount < 0
                    || uploadOutcomeCount < 0) {
                throw new IllegalArgumentException("ApplyResult counts must be non-negative");
            }
            if (uploadOutcomes == null) {
                uploadOutcomes = EMPTY_OUTCOMES;
                uploadOutcomeCount = 0;
            } else if (uploadOutcomeCount > uploadOutcomes.length) {
                throw new IllegalArgumentException(
                        "uploadOutcomeCount ("
                                + uploadOutcomeCount
                                + ") > uploadOutcomes.length ("
                                + uploadOutcomes.length
                                + ")");
            }
        }

        /** Backwards-compatible 5-arg constructor without per-upload outcome codes. */
        public ApplyResult(
                int uploadedCount,
                int hiddenCount,
                int unhiddenCount,
                int retiredCount,
                int failedCapacityCount) {
            this(
                    uploadedCount,
                    hiddenCount,
                    unhiddenCount,
                    retiredCount,
                    failedCapacityCount,
                    EMPTY_OUTCOMES,
                    0);
        }

        /**
         * Convenience 6-arg constructor using {@code uploadOutcomes.length} as the outcome count.
         */
        public ApplyResult(
                int uploadedCount,
                int hiddenCount,
                int unhiddenCount,
                int retiredCount,
                int failedCapacityCount,
                byte[] uploadOutcomes) {
            this(
                    uploadedCount,
                    hiddenCount,
                    unhiddenCount,
                    retiredCount,
                    failedCapacityCount,
                    uploadOutcomes != null ? uploadOutcomes : EMPTY_OUTCOMES,
                    uploadOutcomes != null ? uploadOutcomes.length : 0);
        }

        /** Returns {@code true} iff per-upload outcome codes cover all {@code expectedUploads}. */
        public boolean hasUploadOutcomes(int expectedUploads) {
            return expectedUploads > 0 && uploadOutcomeCount >= expectedUploads;
        }

        /**
         * Returns the outcome code for upload {@code index}, defaulting to {@link
         * #OUTCOME_UPLOADED}.
         */
        public byte outcomeAt(int index) {
            if (index < 0 || index >= uploadOutcomeCount) {
                return OUTCOME_UPLOADED;
            }
            return uploadOutcomes[index];
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof ApplyResult that)) {
                return false;
            }
            return uploadedCount == that.uploadedCount
                    && hiddenCount == that.hiddenCount
                    && unhiddenCount == that.unhiddenCount
                    && retiredCount == that.retiredCount
                    && failedCapacityCount == that.failedCapacityCount
                    && uploadOutcomeCount == that.uploadOutcomeCount
                    && Arrays.equals(
                            uploadOutcomes,
                            0,
                            uploadOutcomeCount,
                            that.uploadOutcomes,
                            0,
                            that.uploadOutcomeCount);
        }

        @Override
        public int hashCode() {
            int result = Integer.hashCode(uploadedCount);
            result = 31 * result + Integer.hashCode(hiddenCount);
            result = 31 * result + Integer.hashCode(unhiddenCount);
            result = 31 * result + Integer.hashCode(retiredCount);
            result = 31 * result + Integer.hashCode(failedCapacityCount);
            result = 31 * result + Integer.hashCode(uploadOutcomeCount);
            for (int i = 0; i < uploadOutcomeCount; i++) {
                result = 31 * result + Byte.hashCode(uploadOutcomes[i]);
            }
            return result;
        }
    }
}
