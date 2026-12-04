package dev.voxelc.core.telemetry;

import dev.voxelc.api.FrameTelemetryRecord;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the FR-5 timestamp wiring: {@link VulkanTimestampProfiler.Pass#QUAD_SETUP_DYNAMIC}
 * and {@link VulkanTimestampProfiler.Pass#TRANSFER} both own dedicated hardware query pairs
 * without colliding with any pre-existing pass.
 *
 * <p>The per-frame query window grows from 13 to 15 pairs; no {@code std430} struct, byte size
 * or {@code ArrayStride} is affected by this profiler-only change.
 */
class VulkanTimestampProfilerTransferTest {

    @Test
    void transferAndQuadSetupDynamicOwnDedicatedNonOverlappingQueryPairs() {
        assertTrue(VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC.hasHardwareQueries(),
                "QUAD_SETUP_DYNAMIC must be hardware-timestamped (FR-5)");
        assertTrue(VulkanTimestampProfiler.Pass.TRANSFER.hasHardwareQueries(),
                "TRANSFER must be hardware-timestamped (FR-5)");
        assertTrue(VulkanTimestampProfiler.Pass.TRANSFER.includedInGpuTotal(),
                "TRANSFER is a disjoint PCIe window and must feed gpuTotalMs");
        assertTrue(VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC.includedInGpuTotal());

        // No two measured passes may share a query slot: every frame records all of them.
        Map<Integer, VulkanTimestampProfiler.Pass> slotOwner = new HashMap<>();
        for (VulkanTimestampProfiler.Pass pass : VulkanTimestampProfiler.Pass.values()) {
            if (!pass.hasHardwareQueries()) {
                continue;
            }
            assertTrue(pass.startQueryOffset() >= 0 && pass.endQueryOffset() >= 0,
                    pass + " offsets must be non-negative");
            assertTrue(pass.startQueryOffset() < pass.endQueryOffset(), pass + " start must precede end");
            for (int slot = pass.startQueryOffset(); slot <= pass.endQueryOffset(); slot++) {
                VulkanTimestampProfiler.Pass previous = slotOwner.put(slot, pass);
                assertTrue(previous == null || previous == pass,
                        "query slot " + slot + " shared by " + previous + " and " + pass);
            }
        }
        assertFalse(slotOwner.isEmpty());

        int measuredPassCount = (int) slotOwner.values().stream().distinct().count();
        assertEquals(measuredPassCount * 2, VulkanTimestampProfiler.QUERIES_PER_FRAME,
                "per-frame query window must be sized exactly for the measured passes");
        assertTrue(slotOwner.keySet().stream().allMatch(slot -> slot < VulkanTimestampProfiler.QUERIES_PER_FRAME));
        assertEquals(VulkanTimestampProfiler.QUERIES_PER_FRAME, VulkanTimestampProfiler.TOTAL_QUERIES
                / VulkanTimestampProfiler.FRAMES_IN_FLIGHT);
        assertEquals(VulkanTimestampProfiler.Pass.values().length, FrameTelemetryRecord.PASS_COUNT);
    }

    @Test
    void quadSetupDynamicAndTransferTimingsReadBackIntoSnapshot() {
        VulkanTimestampProfiler profiler = new VulkanTimestampProfiler(1000.0f);
        profiler.beginFrame(0L, true);
        profiler.markPassWritten(0L, VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC);
        profiler.markPassWritten(0L, VulkanTimestampProfiler.Pass.TRANSFER);
        profiler.markPassWritten(0L, VulkanTimestampProfiler.Pass.ENV_SKY_CLOUDS);
        profiler.markPassWritten(0L, VulkanTimestampProfiler.Pass.HAND_SUBFRAME);
        profiler.markPassWritten(0L, VulkanTimestampProfiler.Pass.FRAME_SPAN);

        VulkanTimestampProfiler.Snapshot snap = profiler.readback(3L, (firstQuery, count, _, out) -> {
            assertEquals(0, firstQuery);
            assertEquals(VulkanTimestampProfiler.QUERIES_PER_FRAME, count);
            writePair(out, VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC, 100L, 900L, 1L);
            writePair(out, VulkanTimestampProfiler.Pass.TRANSFER, 1000L, 1400L, 1L);
            writePair(out, VulkanTimestampProfiler.Pass.ENV_SKY_CLOUDS, 1500L, 1800L, 1L);
            writePair(out, VulkanTimestampProfiler.Pass.HAND_SUBFRAME, 6000L, 6500L, 1L);
            writePair(out, VulkanTimestampProfiler.Pass.FRAME_SPAN, 0L, 5000L, 1L);
            return true;
        });

        // 1 tick = 1000 ns = 0.001 ms
        assertEquals(0.8, snap.timingMs(VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC), 1e-6);
        assertEquals(0.4, snap.timingMs(VulkanTimestampProfiler.Pass.TRANSFER), 1e-6);
        assertEquals(0.3, snap.timingMs(VulkanTimestampProfiler.Pass.ENV_SKY_CLOUDS), 1e-6);
        assertEquals(0.5, snap.timingMs(VulkanTimestampProfiler.Pass.HAND_SUBFRAME), 1e-6);
        assertTrue(snap.isMeasured(VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC));
        assertTrue(snap.isMeasured(VulkanTimestampProfiler.Pass.TRANSFER));
        assertTrue(snap.isMeasured(VulkanTimestampProfiler.Pass.ENV_SKY_CLOUDS));
        assertTrue(snap.isMeasured(VulkanTimestampProfiler.Pass.HAND_SUBFRAME));
        // gpuTotalMs sums only measured disjoint passes: QUAD_SETUP_DYNAMIC + TRANSFER + ENV_SKY_CLOUDS
        // (FRAME_SPAN and post-span HAND_SUBFRAME are excluded!).
        assertEquals(1.5, snap.gpuTotalMs(), 1e-6);
        assertEquals(5.0, snap.gpuSpanMs(), 1e-6);
    }

    @Test
    void queryIndexHelpersGuardPassesWithoutHardwareQueries() {
        assertEquals(
                VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC.startQueryOffset(),
                VulkanTimestampProfiler.startQueryIndex(0L, VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC));
        assertEquals(
                VulkanTimestampProfiler.QUERIES_PER_FRAME
                        + VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC.startQueryOffset(),
                VulkanTimestampProfiler.startQueryIndex(1L, VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC));
        assertThrows(IllegalArgumentException.class,
                () -> VulkanTimestampProfiler.startQueryIndex(0L, VulkanTimestampProfiler.Pass.POST_PROCESS));
    }

    private static void writePair(long[] out, VulkanTimestampProfiler.Pass pass, long start, long end, long avail) {
        int s = pass.startQueryOffset() * 2;
        int e = pass.endQueryOffset() * 2;
        out[s] = start;
        out[s + 1] = avail;
        out[e] = end;
        out[e + 1] = avail;
    }
}