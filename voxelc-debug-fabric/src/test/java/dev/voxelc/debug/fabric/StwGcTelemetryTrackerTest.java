package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.GarbageCollectorMXBean;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import javax.management.ObjectName;
import org.junit.jupiter.api.Test;

/**
 * Pure-Java L0 tests for {@link StwGcTelemetryTracker}: verifies strict STW-only collector
 * filtering (excluding {@code Concurrent} / {@code Cycles} beans) and immutable packed 64-bit ring
 * slots.
 */
final class StwGcTelemetryTrackerTest {

    @Test
    void filtersOutConcurrentAndCycleCollectorsAndTracksStwPausesInImmutablePackedSlots() {
        assertTrue(StwGcTelemetryTracker.isStwPauseCollector("G1 Young Generation"));
        assertTrue(StwGcTelemetryTracker.isStwPauseCollector("G1 Old Generation"));
        assertTrue(StwGcTelemetryTracker.isStwPauseCollector("ZGC Pauses"));
        assertTrue(StwGcTelemetryTracker.isStwPauseCollector("ZGC Minor Pauses"));
        assertTrue(StwGcTelemetryTracker.isStwPauseCollector("ZGC Major Pauses"));
        assertFalse(StwGcTelemetryTracker.isStwPauseCollector("G1 Concurrent GC"));
        assertFalse(StwGcTelemetryTracker.isStwPauseCollector("ZGC Cycles"));
        assertFalse(StwGcTelemetryTracker.isStwPauseCollector("ZGC Minor Cycles"));
        assertFalse(StwGcTelemetryTracker.isStwPauseCollector("ZGC Major Cycles"));
        assertFalse(StwGcTelemetryTracker.isStwPauseCollector("Shenandoah Cycles"));
        assertFalse(StwGcTelemetryTracker.isStwPauseCollector(""));
        assertFalse(StwGcTelemetryTracker.isStwPauseCollector(null));

        FakeGcBean young = new FakeGcBean("G1 Young Generation");
        FakeGcBean concurrent = new FakeGcBean("G1 Concurrent GC");
        FakeGcBean zgcCycles = new FakeGcBean("ZGC Cycles");

        StwGcTelemetryTracker tracker =
                new StwGcTelemetryTracker(List.of(young, concurrent, zgcCycles));

        // Concurrent GC firing 15 cycles must NOT affect STW counters or emit STW pause slots
        concurrent.count.addAndGet(15L);
        concurrent.timeMs.addAndGet(450L);
        zgcCycles.count.addAndGet(8L);
        zgcCycles.timeMs.addAndGet(200L);
        tracker.sampleFrame(100L);

        StwGcTelemetryTracker.Snapshot afterConc = tracker.snapshot(16);
        assertEquals("G1 Young Generation", afterConc.stwCollectorNames());
        assertEquals("G1 Concurrent GC+ZGC Cycles", afterConc.excludedConcurrentNames());
        assertEquals(0L, afterConc.stwCollectionCount());
        assertEquals(0L, afterConc.stwCollectionTimeMs());
        assertEquals(0, afterConc.recentPackedSlots().length);

        // Real STW Young GC pause of 38ms on frame 101 emits an exact immutable packed slot
        young.count.addAndGet(1L);
        young.timeMs.addAndGet(38L);
        tracker.sampleFrame(101L);

        StwGcTelemetryTracker.Snapshot afterStw = tracker.snapshot(16);
        assertEquals(1L, afterStw.stwCollectionCount());
        assertEquals(38L, afterStw.stwCollectionTimeMs());
        assertEquals(1, afterStw.recentPackedSlots().length);
        long slot = afterStw.recentPackedSlots()[0];
        assertEquals(101L, StwGcTelemetryTracker.unpackFrameIndex(slot));
        assertEquals(38L, StwGcTelemetryTracker.unpackDurationMs(slot));
        assertEquals(1L, StwGcTelemetryTracker.unpackDeltaCount(slot));

        // Pause occurring AFTER frame 101 Stage-2 start (before onEndWorldRender) must NOT be
        // attributed to 101;
        // sampleFrameIfNotSampled(101) skips, and frame 102's Stage-2 entry attributes the 130ms
        // pause to frame 102!
        young.count.addAndGet(1L);
        young.timeMs.addAndGet(130L);
        tracker.sampleFrameIfNotSampled(101L);
        assertEquals(
                1,
                tracker.snapshot(16).recentPackedSlots().length,
                "onWorldFrameCompleted must not steal mid-Stage-2 STW pauses away from the next frameIntervalMs");
        tracker.sampleFrame(102L);
        StwGcTelemetryTracker.Snapshot afterAligned = tracker.snapshot(16);
        assertEquals(2, afterAligned.recentPackedSlots().length);
        long slot2 = afterAligned.recentPackedSlots()[1];
        assertEquals(102L, StwGcTelemetryTracker.unpackFrameIndex(slot2));
        assertEquals(130L, StwGcTelemetryTracker.unpackDurationMs(slot2));
        assertEquals(1L, StwGcTelemetryTracker.unpackDeltaCount(slot2));
    }

    private static final class FakeGcBean implements GarbageCollectorMXBean {
        private final String name;
        final AtomicLong count = new AtomicLong();
        final AtomicLong timeMs = new AtomicLong();

        FakeGcBean(String name) {
            this.name = name;
        }

        @Override
        public long getCollectionCount() {
            return count.get();
        }

        @Override
        public long getCollectionTime() {
            return timeMs.get();
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public boolean isValid() {
            return true;
        }

        @Override
        public String[] getMemoryPoolNames() {
            return new String[0];
        }

        @Override
        public ObjectName getObjectName() {
            return null;
        }
    }
}
