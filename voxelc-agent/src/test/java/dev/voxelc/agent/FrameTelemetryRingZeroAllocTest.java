package dev.voxelc.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.management.ThreadMXBean;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import java.lang.management.ManagementFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Integration audit verifying {@link FrameTelemetryRing#record(FrameTelemetryRecord)} allocates
 * zero heap bytes in steady-state per-frame telemetry publishing.
 */
@Tag("integration")
final class FrameTelemetryRingZeroAllocTest {

    @Test
    void recordTelemetrySampleAllocatesZeroHeapBytesInSteadyState() {
        java.lang.management.ThreadMXBean raw = ManagementFactory.getThreadMXBean();
        assumeTrue(raw instanceof ThreadMXBean, "com.sun.management.ThreadMXBean unavailable");
        ThreadMXBean bean = (ThreadMXBean) raw;
        assumeTrue(bean.isThreadAllocatedMemorySupported(), "Thread allocated memory unsupported");
        if (!bean.isThreadAllocatedMemoryEnabled()) {
            bean.setThreadAllocatedMemoryEnabled(true);
        }

        FrameTelemetryRing ring = new FrameTelemetryRing();
        FrameTelemetryRecord sample =
                new FrameTelemetryRecord(
                        1L,
                        DebugViewMode.SHADED,
                        16.6,
                        1.2,
                        0,
                        new double[FrameTelemetryRecord.PASS_COUNT],
                        new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT],
                        2.4,
                        2.5,
                        1920,
                        1080,
                        128,
                        256,
                        4096L,
                        1,
                        0,
                        0L,
                        true,
                        null);

        for (int i = 0; i < 500; i++) {
            ring.record(sample);
        }
        long before = bean.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < 2_000; i++) {
            ring.record(sample);
        }
        long allocated = bean.getCurrentThreadAllocatedBytes() - before;
        assertEquals(
                0L,
                allocated,
                "FrameTelemetryRing.record allocated "
                        + allocated
                        + " bytes across 2000 steady-state pushes");
    }
}
