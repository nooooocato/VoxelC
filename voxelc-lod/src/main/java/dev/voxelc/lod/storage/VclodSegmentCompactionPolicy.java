package dev.voxelc.lod.storage;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure stateless compaction eligibility and victim-selection policy for {@link
 * VclodPyramidDiskStore}.
 *
 * <p>Reclaims pure-{@code zeroLive} ({@code liveBytes <= 0 && seg != activeWriteSegment}) dead
 * segments immediately in bulk with {@code 0 B} copied ({@code 0} SSD write amplification), while
 * preventing live-copy compaction storms by enforcing dead-byte/low-utilization floors, a {@code 60
 * s} cooldown, a {@code 5 s} quiet-write window, highest-dead-ratio victim ranking (lowest
 * write-amp per reclaimed byte), and at most {@code 1} live-copied segment per non-forced cycle.
 * Explicit forced compaction ({@code force == true}) remains immediate for maintenance and unit
 * tests.
 */
final class VclodSegmentCompactionPolicy {

    /**
     * Minimum dead record bytes across live segments required before non-forced live compaction
     * ({@code 24 MiB}).
     */
    static final long COMPACT_MIN_DEAD_BYTES = 24L * 1024L * 1024L;

    /**
     * Minimum dead-byte ratio ({@code 50%}) across total written bytes required before dead-byte
     * compaction.
     */
    static final long COMPACT_DEAD_PERCENT_THRESHOLD = 50L;

    /** Minimum live segment count ({@code 16}) before low-utilization consolidation activates. */
    static final int COMPACT_MIN_SEGMENTS_LOW_UTIL = 16;

    /**
     * Maximum live utilization ({@code < 40%}) triggering low-utilization segment consolidation.
     */
    static final long COMPACT_LOW_UTIL_PERCENT_THRESHOLD = 40L;

    /** Minimum cooldown ({@code 60 s}) between non-forced live-copy compactions. */
    static final long DEFAULT_COMPACTION_COOLDOWN_NANOS = 60_000_000_000L;

    /**
     * Quiet-write window ({@code 5 s}) after the last segment write/mount before live-copy
     * compaction may run.
     */
    static final long DEFAULT_QUIET_WRITE_WINDOW_NANOS = 5_000_000_000L;

    /** Maximum live-copy segments compacted per non-forced cooldown cycle ({@code 1}). */
    static final int MAX_LIVE_SEGMENTS_PER_CYCLE = 1;

    record CompactionSummary(
            int zeroLiveCount,
            int eligibleSegmentCount,
            long eligibleWrittenBytes,
            long eligibleLiveBytes) {}

    private VclodSegmentCompactionPolicy() {}

    static CompactionSummary summarize(
            List<VclodPyramidDiskStore.MappedSegment> liveSegments,
            VclodPyramidDiskStore.MappedSegment activeWriteSegment) {
        int segCount = liveSegments.size();
        int zeroLive = 0;
        long eligibleWritten = 0L;
        long eligibleLive = 0L;
        boolean excludeActive = segCount > 1 && activeWriteSegment != null;
        for (int i = 0; i < segCount; i++) {
            VclodPyramidDiskStore.MappedSegment seg = liveSegments.get(i);
            if (seg != activeWriteSegment && seg.liveBytes <= 0L) {
                zeroLive++;
            }
            if (excludeActive && seg == activeWriteSegment) {
                continue;
            }
            eligibleWritten += seg.writeCursor;
            eligibleLive += seg.liveBytes;
        }
        int eligibleCount = excludeActive ? (segCount - 1) : segCount;
        return new CompactionSummary(zeroLive, eligibleCount, eligibleWritten, eligibleLive);
    }

    static boolean hasZeroLiveSegments(
            List<VclodPyramidDiskStore.MappedSegment> liveSegments,
            VclodPyramidDiskStore.MappedSegment activeWriteSegment) {
        for (int i = 0, n = liveSegments.size(); i < n; i++) {
            VclodPyramidDiskStore.MappedSegment seg = liveSegments.get(i);
            if (seg != activeWriteSegment && seg.liveBytes <= 0L) {
                return true;
            }
        }
        return false;
    }

    /**
     * Wait-free policy probe evaluated on the Render Thread using precomputed fragmentation parity
     * flag.
     */
    static boolean isLikelyDueWaitFree(
            int zeroLiveCount,
            boolean liveCopyFragmented,
            long nowNanos,
            long lastWriteOrMountNanos,
            long lastCompactionNanos,
            long cooldownNanos,
            long quietWindowNanos) {
        if (zeroLiveCount > 0) {
            return true;
        }
        if (!liveCopyFragmented) {
            return false;
        }
        if (quietWindowNanos > 0L
                && lastWriteOrMountNanos != 0L
                && (nowNanos - lastWriteOrMountNanos) < quietWindowNanos) {
            return false;
        }
        return cooldownNanos <= 0L
                || lastCompactionNanos == 0L
                || (nowNanos - lastCompactionNanos) >= cooldownNanos;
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
        if (quietWindowNanos > 0L
                && lastWriteOrMountNanos != 0L
                && (nowNanos - lastWriteOrMountNanos) < quietWindowNanos) {
            return false;
        }
        if (cooldownNanos > 0L
                && lastCompactionNanos != 0L
                && (nowNanos - lastCompactionNanos) < cooldownNanos) {
            return false;
        }
        return exceedsFragmentationThresholds(
                liveSegments, liveIndexedRecordBytes, segmentSizeBytes);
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
        return exceedsFragmentationCounts(
                segCount, totalWritten, liveIndexedRecordBytes, segmentSizeBytes);
    }

    private static boolean exceedsFragmentationCounts(
            int segCount, long totalWritten, long liveIndexedRecordBytes, long segmentSizeBytes) {
        if (segCount <= 0) {
            return false;
        }
        long deadBytes = Math.max(0L, totalWritten - liveIndexedRecordBytes);
        boolean highDead =
                deadBytes >= COMPACT_MIN_DEAD_BYTES
                        && deadBytes * 100L
                                >= Math.max(1L, totalWritten) * COMPACT_DEAD_PERCENT_THRESHOLD;
        long totalAllocated = (long) segCount * Math.max(1L, segmentSizeBytes);
        long utilDenom = Math.max(1L, Math.max(totalWritten, totalAllocated));
        boolean lowUtilManySegments =
                segCount >= COMPACT_MIN_SEGMENTS_LOW_UTIL
                        && liveIndexedRecordBytes * 100L
                                < utilDenom * COMPACT_LOW_UTIL_PERCENT_THRESHOLD;
        return highDead || lowUtilManySegments;
    }

    /**
     * Checks live-copy fragmentation against compaction-eligible segments (shared by sync and
     * wait-free paths).
     */
    static boolean exceedsLiveCopyFragmentation(
            List<VclodPyramidDiskStore.MappedSegment> liveSegments,
            VclodPyramidDiskStore.MappedSegment activeWriteSegment,
            long segmentSizeBytes) {
        int totalSegs = liveSegments.size();
        if (totalSegs == 0) {
            return false;
        }
        CompactionSummary s = summarize(liveSegments, activeWriteSegment);
        long deadBytes = Math.max(0L, s.eligibleWrittenBytes() - s.eligibleLiveBytes());
        boolean highDead =
                deadBytes >= COMPACT_MIN_DEAD_BYTES
                        && deadBytes * 100L
                                >= Math.max(1L, s.eligibleWrittenBytes())
                                        * COMPACT_DEAD_PERCENT_THRESHOLD;
        long totalWrittenAll =
                s.eligibleWrittenBytes()
                        + ((totalSegs > 1 && activeWriteSegment != null)
                                ? activeWriteSegment.writeCursor
                                : 0L);
        long totalLiveAll =
                s.eligibleLiveBytes()
                        + ((totalSegs > 1 && activeWriteSegment != null)
                                ? activeWriteSegment.liveBytes
                                : 0L);
        long totalAllocated = (long) totalSegs * Math.max(1L, segmentSizeBytes);
        long utilDenom = Math.max(1L, Math.max(totalWrittenAll, totalAllocated));
        boolean lowUtilManySegments =
                totalSegs >= COMPACT_MIN_SEGMENTS_LOW_UTIL
                        && totalLiveAll * 100L < utilDenom * COMPACT_LOW_UTIL_PERCENT_THRESHOLD;
        return highDead || lowUtilManySegments;
    }

    /**
     * Checks live-copy eligibility against segments eligible for non-active compaction (zero
     * busy-poll).
     */
    static boolean isLiveCopyEligible(
            List<VclodPyramidDiskStore.MappedSegment> liveSegments,
            VclodPyramidDiskStore.MappedSegment activeWriteSegment,
            long segmentSizeBytes,
            long nowNanos,
            long lastWriteOrMountNanos,
            long lastCompactionNanos,
            long cooldownNanos,
            long quietWindowNanos) {
        if (liveSegments.isEmpty()) {
            return false;
        }
        if (quietWindowNanos > 0L
                && lastWriteOrMountNanos != 0L
                && (nowNanos - lastWriteOrMountNanos) < quietWindowNanos) {
            return false;
        }
        if (cooldownNanos > 0L
                && lastCompactionNanos != 0L
                && (nowNanos - lastCompactionNanos) < cooldownNanos) {
            return false;
        }
        return exceedsLiveCopyFragmentation(liveSegments, activeWriteSegment, segmentSizeBytes);
    }

    /**
     * Selects segments to retire/compact:
     *
     * <ul>
     *   <li>When {@code force == true}: returns all live segments.
     *   <li>When {@code force == false}: always collects ALL {@code zeroLive} non-active segments
     *       ({@code 0 B} copied, {@code 0} SSD write amplification), plus at most {@value
     *       #MAX_LIVE_SEGMENTS_PER_CYCLE} single lowest-write-amp live-copy victim when {@code
     *       liveCopyEligible == true}.
     * </ul>
     */
    static List<VclodPyramidDiskStore.MappedSegment> selectCandidates(
            List<VclodPyramidDiskStore.MappedSegment> liveSegments,
            VclodPyramidDiskStore.MappedSegment activeWriteSegment,
            long segmentSizeBytes,
            boolean force,
            boolean liveCopyEligible) {
        List<VclodPyramidDiskStore.MappedSegment> candidates = new ArrayList<>();
        int segCount = liveSegments.size();
        if (segCount == 0) {
            return candidates;
        }
        if (force) {
            candidates.addAll(liveSegments);
            return candidates;
        }
        for (int i = 0; i < segCount; i++) {
            VclodPyramidDiskStore.MappedSegment seg = liveSegments.get(i);
            if (seg != activeWriteSegment && seg.liveBytes <= 0L) {
                candidates.add(seg);
            }
        }
        if (!candidates.isEmpty() || !liveCopyEligible) {
            return candidates;
        }
        VclodPyramidDiskStore.MappedSegment bestDeadVictim = null;
        double bestDeadRatio = -1.0;
        long bestDeadBytes = -1L;
        VclodPyramidDiskStore.MappedSegment bestSmallVictim = null;
        long bestSmallLiveBytes = Long.MAX_VALUE;
        for (int i = 0; i < segCount; i++) {
            VclodPyramidDiskStore.MappedSegment seg = liveSegments.get(i);
            if (seg.liveBytes <= 0L) {
                continue;
            }
            if (segCount > 1 && seg == activeWriteSegment) {
                continue;
            }
            long segDead = Math.max(0L, seg.writeCursor - seg.liveBytes);
            if (seg.writeCursor > 0L
                    && segDead * 100L >= seg.writeCursor * COMPACT_DEAD_PERCENT_THRESHOLD) {
                double ratio = (double) segDead / (double) seg.writeCursor;
                if (ratio > bestDeadRatio + 1e-9
                        || (Math.abs(ratio - bestDeadRatio) <= 1e-9 && segDead > bestDeadBytes)) {
                    bestDeadRatio = ratio;
                    bestDeadBytes = segDead;
                    bestDeadVictim = seg;
                }
            }
            if (segCount >= COMPACT_MIN_SEGMENTS_LOW_UTIL
                    && seg != activeWriteSegment
                    && seg.liveBytes * 100L < segmentSizeBytes * COMPACT_LOW_UTIL_PERCENT_THRESHOLD
                    && seg.liveBytes < bestSmallLiveBytes) {
                bestSmallLiveBytes = seg.liveBytes;
                bestSmallVictim = seg;
            }
        }
        VclodPyramidDiskStore.MappedSegment victim =
                bestDeadVictim != null ? bestDeadVictim : bestSmallVictim;
        if (victim != null) {
            candidates.add(victim);
        }
        return candidates;
    }

    /**
     * Retires selected candidate segments behind the Render-Thread quiescence fence; returns count
     * retired.
     */
    static int retireCandidates(
            List<VclodPyramidDiskStore.MappedSegment> liveSegments,
            List<VclodPyramidDiskStore.MappedSegment> candidates,
            java.util.IdentityHashMap<VclodPyramidDiskStore.MappedSegment, Boolean> candidateSet,
            long fenceEpoch,
            java.util.ArrayDeque<VclodPyramidDiskStore.MappedSegment> retiredAwaitingQuiescence,
            java.util.concurrent.atomic.AtomicInteger retiredSegmentCount) {
        int retiredCount = 0;
        liveSegments.removeIf(candidateSet::containsKey);
        for (VclodPyramidDiskStore.MappedSegment oldSeg : candidates) {
            oldSeg.deleteOnClose = true;
            if (oldSeg.retired.compareAndSet(false, true)) {
                oldSeg.retiredAtRenderEpoch = fenceEpoch;
                retiredAwaitingQuiescence.addLast(oldSeg);
                retiredSegmentCount.incrementAndGet();
                retiredCount++;
            }
        }
        return retiredCount;
    }
}
