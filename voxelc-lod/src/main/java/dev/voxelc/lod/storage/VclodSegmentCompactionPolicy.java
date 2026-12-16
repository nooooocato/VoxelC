package dev.voxelc.lod.storage;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure stateless compaction eligibility and victim-selection policy for {@link VclodPyramidDiskStore}.
 *
 * <p>Prevents live-flight compaction storms and write-amplification spikes by enforcing higher
 * dead-byte/low-utilization floors, a {@code 60 s} cooldown, a {@code 5 s} quiet-write window, and
 * at most {@code 1} compacted segment per non-forced cycle, while keeping explicit forced compaction
 * ({@code force == true}) immediate for maintenance and unit tests.
 */
final class VclodSegmentCompactionPolicy {

    /** Minimum dead record bytes across live segments required before non-forced live compaction ({@code 24 MiB}). */
    static final long COMPACT_MIN_DEAD_BYTES = 24L * 1024L * 1024L;
    /** Minimum dead-byte ratio ({@code 50%}) across total written bytes required before dead-byte compaction. */
    static final long COMPACT_DEAD_PERCENT_THRESHOLD = 50L;
    /** Minimum live segment count ({@code 16}) before low-utilization consolidation activates. */
    static final int COMPACT_MIN_SEGMENTS_LOW_UTIL = 16;
    /** Maximum live utilization ({@code < 40%}) triggering low-utilization segment consolidation. */
    static final long COMPACT_LOW_UTIL_PERCENT_THRESHOLD = 40L;
    /** Minimum cooldown ({@code 60 s}) between non-forced live compactions. */
    static final long DEFAULT_COMPACTION_COOLDOWN_NANOS = 60_000_000_000L;
    /** Quiet-write window ({@code 5 s}) after the last segment write/mount before live compaction may run. */
    static final long DEFAULT_QUIET_WRITE_WINDOW_NANOS = 5_000_000_000L;
    /** Maximum segments compacted per non-forced live cooldown cycle ({@code 1}). */
    static final int MAX_LIVE_SEGMENTS_PER_CYCLE = 1;

    private VclodSegmentCompactionPolicy() {
    }

    static boolean isLiveCompactionEligible(
            List<VclodPyramidDiskStore.MappedSegment> liveSegments,
            long liveIndexedRecordBytes,
            long segmentSizeBytes,
            long nowNanos,
            long lastWriteOrMountNanos,
            long lastCompactionNanos,
            long cooldownNanos,
            long quietWindowNanos) {
        if (liveSegments.isEmpty()) {
            return false;
        }
        if (quietWindowNanos > 0L && lastWriteOrMountNanos != 0L
                && (nowNanos - lastWriteOrMountNanos) < quietWindowNanos) {
            return false;
        }
        if (cooldownNanos > 0L && lastCompactionNanos != 0L
                && (nowNanos - lastCompactionNanos) < cooldownNanos) {
            return false;
        }
        return exceedsFragmentationThresholds(liveSegments, liveIndexedRecordBytes, segmentSizeBytes);
    }

    static boolean exceedsFragmentationThresholds(
            List<VclodPyramidDiskStore.MappedSegment> liveSegments,
            long liveIndexedRecordBytes,
            long segmentSizeBytes) {
        int segCount = liveSegments.size();
        if (segCount == 0) {
            return false;
        }
        long totalWritten = 0L;
        for (int i = 0; i < segCount; i++) {
            totalWritten += liveSegments.get(i).writeCursor;
        }
        long deadBytes = Math.max(0L, totalWritten - liveIndexedRecordBytes);
        boolean highDead = deadBytes >= COMPACT_MIN_DEAD_BYTES
                && deadBytes * 100L >= Math.max(1L, totalWritten) * COMPACT_DEAD_PERCENT_THRESHOLD;
        long totalAllocated = (long) segCount * Math.max(1L, segmentSizeBytes);
        long utilDenom = Math.max(1L, Math.max(totalWritten, totalAllocated));
        boolean lowUtilManySegments = segCount >= COMPACT_MIN_SEGMENTS_LOW_UTIL
                && liveIndexedRecordBytes * 100L < utilDenom * COMPACT_LOW_UTIL_PERCENT_THRESHOLD;
        return highDead || lowUtilManySegments;
    }

    /**
     * Selects segments to compact: returns all live segments when {@code force == true}, or at most
     * {@value #MAX_LIVE_SEGMENTS_PER_CYCLE} single highest-value victim segment during live runtime.
     */
    static List<VclodPyramidDiskStore.MappedSegment> selectCandidates(
            List<VclodPyramidDiskStore.MappedSegment> liveSegments,
            VclodPyramidDiskStore.MappedSegment activeWriteSegment,
            long segmentSizeBytes,
            boolean force) {
        List<VclodPyramidDiskStore.MappedSegment> candidates = new ArrayList<>();
        int segCount = liveSegments.size();
        if (segCount == 0) {
            return candidates;
        }
        if (force) {
            candidates.addAll(liveSegments);
            return candidates;
        }
        VclodPyramidDiskStore.MappedSegment bestZeroLive = null;
        VclodPyramidDiskStore.MappedSegment bestDeadVictim = null;
        long bestDeadBytes = -1L;
        VclodPyramidDiskStore.MappedSegment bestSmallVictim = null;
        long bestSmallLiveBytes = Long.MAX_VALUE;
        for (int i = 0; i < segCount; i++) {
            VclodPyramidDiskStore.MappedSegment seg = liveSegments.get(i);
            if (seg.liveBytes <= 0L) {
                if (bestZeroLive == null || seg.writeCursor > bestZeroLive.writeCursor) {
                    bestZeroLive = seg;
                }
                continue;
            }
            long segDead = Math.max(0L, seg.writeCursor - seg.liveBytes);
            if (seg.writeCursor > 0L
                    && segDead * 100L >= seg.writeCursor * COMPACT_DEAD_PERCENT_THRESHOLD
                    && segDead > bestDeadBytes) {
                bestDeadBytes = segDead;
                bestDeadVictim = seg;
            }
            if (segCount >= COMPACT_MIN_SEGMENTS_LOW_UTIL
                    && seg != activeWriteSegment
                    && seg.liveBytes * 100L < segmentSizeBytes * COMPACT_LOW_UTIL_PERCENT_THRESHOLD
                    && seg.liveBytes < bestSmallLiveBytes) {
                bestSmallLiveBytes = seg.liveBytes;
                bestSmallVictim = seg;
            }
        }
        VclodPyramidDiskStore.MappedSegment victim = bestZeroLive != null
                ? bestZeroLive
                : (bestDeadVictim != null ? bestDeadVictim : bestSmallVictim);
        if (victim != null) {
            candidates.add(victim);
        }
        return candidates;
    }
}
