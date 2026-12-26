package dev.voxelc.debug.fabric;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Lock-free, zero-allocation diagnostic STW-only GC pause tracker backed by immutable packed 64-bit
 * ring slots. Strictly excludes concurrent background GC cycles (e.g. {@code G1 Concurrent GC},
 * {@code ZGC Cycles}, {@code Shenandoah Cycles}) and is strictly diagnostic — NEVER subtracted from
 * FPS.
 */
final class StwGcTelemetryTracker {

    /** Power-of-two ring capacity for immutable packed STW pause slots. */
    static final int RING_CAPACITY = 256;

    private static final int RING_MASK = RING_CAPACITY - 1;
    private static final long FRAME_MASK = 0xF_FFFF_FFFFL; // 36 bits
    private static final long DURATION_MASK = 0xFFFFL; // 16 bits (up to 65,535 ms)
    private static final long COUNT_MASK = 0xFFFL; // 12 bits (up to 4,095 pauses)

    private final GarbageCollectorMXBean[] stwCollectors;
    private final String stwCollectorNames;
    private final String excludedConcurrentNames;
    private final AtomicLongArray packedSlots = new AtomicLongArray(RING_CAPACITY);
    private final AtomicLong writeSeq = new AtomicLong(0L);
    private long lastSampledCount;
    private long lastSampledTimeMs;
    private long lastSampledFrameIndex = Long.MIN_VALUE;

    /** Diagnostic snapshot of STW-only GC counters and recent immutable packed pause slots. */
    record Snapshot(
            String stwCollectorNames,
            String excludedConcurrentNames,
            long stwCollectionCount,
            long stwCollectionTimeMs,
            long[] recentPackedSlots) {}

    StwGcTelemetryTracker() {
        this(ManagementFactory.getGarbageCollectorMXBeans());
    }

    StwGcTelemetryTracker(List<GarbageCollectorMXBean> allBeans) {
        List<GarbageCollectorMXBean> stw = new ArrayList<>();
        StringBuilder stwNames = new StringBuilder();
        StringBuilder excludedNames = new StringBuilder();
        if (allBeans != null) {
            for (GarbageCollectorMXBean gc : allBeans) {
                if (gc == null) {
                    continue;
                }
                String name = gc.getName();
                if (isStwPauseCollector(name)) {
                    stw.add(gc);
                    appendName(stwNames, name);
                } else if (name != null && !name.isBlank()) {
                    appendName(excludedNames, name);
                }
            }
        }
        this.stwCollectors = stw.toArray(GarbageCollectorMXBean[]::new);
        this.stwCollectorNames = stwNames.toString();
        this.excludedConcurrentNames = excludedNames.toString();
        this.lastSampledCount = readCumulativeCount();
        this.lastSampledTimeMs = readCumulativeTimeMs();
    }

    /**
     * Returns {@code true} strictly for Stop-The-World pause collectors, filtering out concurrent
     * background GC cycle beans such as {@code G1 Concurrent GC} or {@code ZGC Cycles}.
     */
    static boolean isStwPauseCollector(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        if (name.contains("Concurrent") || name.contains("Cycles")) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return !lower.contains("concurrent") && !lower.contains("cycles");
    }

    /**
     * Packs frame index, STW pause duration (ms), and pause count delta into one immutable 64-bit
     * slot.
     */
    static long packSlot(long frameIndex, long durationMs, long deltaCount) {
        long f = Math.max(0L, frameIndex) & FRAME_MASK;
        long d = Math.clamp(durationMs, 0L, DURATION_MASK);
        long c = Math.clamp(deltaCount, 0L, COUNT_MASK);
        return (f << 28) | (d << 12) | c;
    }

    static long unpackFrameIndex(long packedSlot) {
        return (packedSlot >>> 28) & FRAME_MASK;
    }

    static long unpackDurationMs(long packedSlot) {
        return (packedSlot >>> 12) & DURATION_MASK;
    }

    static long unpackDeltaCount(long packedSlot) {
        return packedSlot & COUNT_MASK;
    }

    /**
     * Zero-allocation render-thread sample recording an immutable packed ring slot only when an STW
     * GC fires.
     */
    void sampleFrame(long frameIndex) {
        lastSampledFrameIndex = frameIndex;
        long count = readCumulativeCount();
        long timeMs = readCumulativeTimeMs();
        long deltaCount = count - lastSampledCount;
        long deltaTimeMs = timeMs - lastSampledTimeMs;
        if (deltaCount > 0L || deltaTimeMs > 0L) {
            lastSampledCount = Math.max(lastSampledCount, count);
            lastSampledTimeMs = Math.max(lastSampledTimeMs, timeMs);
            long packed = packSlot(frameIndex, Math.max(0L, deltaTimeMs), Math.max(0L, deltaCount));
            long seq = writeSeq.getAndIncrement();
            packedSlots.set((int) (seq & RING_MASK), packed);
        }
    }

    /**
     * Fallback sample for frames where Stage-2 entry did not run; prevents double-sampling or
     * 1-frame shift.
     */
    void sampleFrameIfNotSampled(long frameIndex) {
        if (frameIndex != lastSampledFrameIndex) {
            sampleFrame(frameIndex);
        }
    }

    /**
     * Reads current STW-only totals and up to {@code maxEvents} most recent immutable packed slots.
     */
    Snapshot snapshot(int maxEvents) {
        long count = readCumulativeCount();
        long timeMs = readCumulativeTimeMs();
        long end = writeSeq.get();
        int available = (int) Math.min(end, RING_CAPACITY);
        int take = Math.max(0, Math.min(available, maxEvents));
        long[] recent = new long[take];
        long start = end - take;
        for (int i = 0; i < take; i++) {
            recent[i] = packedSlots.get((int) ((start + i) & RING_MASK));
        }
        return new Snapshot(stwCollectorNames, excludedConcurrentNames, count, timeMs, recent);
    }

    private long readCumulativeCount() {
        long total = 0L;
        for (GarbageCollectorMXBean gc : stwCollectors) {
            long c = gc.getCollectionCount();
            if (c > 0L) {
                total += c;
            }
        }
        return total;
    }

    private long readCumulativeTimeMs() {
        long total = 0L;
        for (GarbageCollectorMXBean gc : stwCollectors) {
            long t = gc.getCollectionTime();
            if (t > 0L) {
                total += t;
            }
        }
        return total;
    }

    private static void appendName(StringBuilder sb, String name) {
        if (!sb.isEmpty()) {
            sb.append('+');
        }
        sb.append(name);
    }
}
