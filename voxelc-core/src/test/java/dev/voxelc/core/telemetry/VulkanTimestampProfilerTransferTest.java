package dev.voxelc.core.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuPassId;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link GpuPassId#QUAD_SETUP_DYNAMIC} and {@link GpuPassId#TRANSFER} hardware query pairs
 * dynamically assigned by {@link VulkanTimestampProfiler}.
 */
class VulkanTimestampProfilerTransferTest {

    @Test
    void transferAndQuadSetupDynamicOwnDedicatedNonOverlappingQueryPairs() {
        assertTrue(
                GpuPassId.QUAD_SETUP_DYNAMIC.hasHardwareQueries(),
                "QUAD_SETUP_DYNAMIC must be hardware-timestamped (FR-5)");
        assertTrue(
                GpuPassId.TRANSFER.hasHardwareQueries(),
                "TRANSFER must be hardware-timestamped (FR-5)");
        assertTrue(
                GpuPassId.TRANSFER.includedInGpuTotal(),
                "TRANSFER is a disjoint PCIe window and must feed gpuTotalMs");
        assertTrue(GpuPassId.QUAD_SETUP_DYNAMIC.includedInGpuTotal());

        Map<Integer, GpuPassId> slotOwner = new HashMap<>();
        for (GpuPassId pass : GpuPassId.values()) {
            if (!pass.hasHardwareQueries()) {
                continue;
            }
            int start = VulkanTimestampProfiler.startQueryOffset(pass);
            int end = VulkanTimestampProfiler.endQueryOffset(pass);
            assertTrue(start >= 0 && end >= 0, pass + " offsets must be non-negative");
            assertTrue(start < end, pass + " start must precede end");
            for (int slot = start; slot <= end; slot++) {
                GpuPassId previous = slotOwner.put(slot, pass);
                assertTrue(
                        previous == null || previous == pass,
                        "query slot " + slot + " shared by " + previous + " and " + pass);
            }
        }
        assertFalse(slotOwner.isEmpty());

        int measuredPassCount = (int) slotOwner.values().stream().distinct().count();
        assertEquals(
                measuredPassCount * 2,
                VulkanTimestampProfiler.QUERIES_PER_FRAME,
                "per-frame query window must be sized exactly for the measured passes");
        assertTrue(
                slotOwner.keySet().stream()
                        .allMatch(slot -> slot < VulkanTimestampProfiler.QUERIES_PER_FRAME));
        assertEquals(
                VulkanTimestampProfiler.QUERIES_PER_FRAME,
                VulkanTimestampProfiler.TOTAL_QUERIES / VulkanTimestampProfiler.FRAMES_IN_FLIGHT);
        assertEquals(GpuPassId.values().length, FrameTelemetryRecord.PASS_COUNT);
    }

    @Test
    void quadSetupDynamicAndTransferTimingsReadBackIntoSnapshot() {
        VulkanTimestampProfiler profiler = new VulkanTimestampProfiler(1000.0f);
        profiler.beginFrame(0L, true);
        profiler.markPassWritten(0L, GpuPassId.QUAD_SETUP_DYNAMIC);
        profiler.markPassWritten(0L, GpuPassId.TRANSFER);
        profiler.markPassWritten(0L, GpuPassId.ENV_SKY_CLOUDS);
        profiler.markPassWritten(0L, GpuPassId.HAND_SUBFRAME);
        profiler.markPassWritten(0L, GpuPassId.FRAME_SPAN);

        VulkanTimestampProfiler.Snapshot snap =
                profiler.readback(
                        3L,
                        (firstQuery, count, _, out) -> {
                            assertEquals(0, firstQuery);
                            assertEquals(VulkanTimestampProfiler.QUERIES_PER_FRAME, count);
                            writePair(out, GpuPassId.QUAD_SETUP_DYNAMIC, 100L, 900L, 1L);
                            writePair(out, GpuPassId.TRANSFER, 1000L, 1400L, 1L);
                            writePair(out, GpuPassId.ENV_SKY_CLOUDS, 1500L, 1800L, 1L);
                            writePair(out, GpuPassId.HAND_SUBFRAME, 6000L, 6500L, 1L);
                            writePair(out, GpuPassId.FRAME_SPAN, 0L, 5000L, 1L);
                            return true;
                        });

        assertEquals(0.8, snap.timingMs(GpuPassId.QUAD_SETUP_DYNAMIC), 1e-6);
        assertEquals(0.4, snap.timingMs(GpuPassId.TRANSFER), 1e-6);
        assertEquals(0.3, snap.timingMs(GpuPassId.ENV_SKY_CLOUDS), 1e-6);
        assertEquals(0.5, snap.timingMs(GpuPassId.HAND_SUBFRAME), 1e-6);
        assertTrue(snap.isMeasured(GpuPassId.QUAD_SETUP_DYNAMIC));
        assertTrue(snap.isMeasured(GpuPassId.TRANSFER));
        assertTrue(snap.isMeasured(GpuPassId.ENV_SKY_CLOUDS));
        assertTrue(snap.isMeasured(GpuPassId.HAND_SUBFRAME));
        assertEquals(1.5, snap.gpuTotalMs(), 1e-6);
        assertEquals(5.0, snap.gpuSpanMs(), 1e-6);
    }

    @Test
    void queryIndexHelpersGuardPassesWithoutHardwareQueries() {
        int qsdStart = VulkanTimestampProfiler.startQueryOffset(GpuPassId.QUAD_SETUP_DYNAMIC);
        assertEquals(
                qsdStart,
                VulkanTimestampProfiler.startQueryIndex(0L, GpuPassId.QUAD_SETUP_DYNAMIC));
        assertEquals(
                VulkanTimestampProfiler.QUERIES_PER_FRAME + qsdStart,
                VulkanTimestampProfiler.startQueryIndex(1L, GpuPassId.QUAD_SETUP_DYNAMIC));
        assertThrows(
                IllegalArgumentException.class,
                () -> VulkanTimestampProfiler.startQueryIndex(0L, GpuPassId.POST_PROCESS));
    }

    private static void writePair(long[] out, GpuPassId pass, long start, long end, long avail) {
        int s = VulkanTimestampProfiler.startQueryOffset(pass) * 2;
        int e = VulkanTimestampProfiler.endQueryOffset(pass) * 2;
        out[s] = start;
        out[s + 1] = avail;
        out[e] = end;
        out[e + 1] = avail;
    }
}
