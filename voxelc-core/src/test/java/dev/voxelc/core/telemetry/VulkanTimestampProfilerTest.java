package dev.voxelc.core.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuPassId;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

class VulkanTimestampProfilerTest {

    @Test
    void ringConstantsAndPassEnumMatchSpecSection33() {
        assertEquals(3, VulkanTimestampProfiler.FRAMES_IN_FLIGHT);
        assertEquals(42, VulkanTimestampProfiler.QUERIES_PER_FRAME);
        assertEquals(126, VulkanTimestampProfiler.TOTAL_QUERIES);
        assertEquals(22, FrameTelemetryRecord.PASS_COUNT);
        assertEquals(FrameTelemetryRecord.PASS_COUNT, GpuPassId.values().length);

        long disjointCount =
                Arrays.stream(GpuPassId.values()).filter(GpuPassId::includedInGpuTotal).count();
        assertEquals(19L, disjointCount);
        assertFalse(GpuPassId.HIZ_BUILD.includedInGpuTotal());
        assertFalse(GpuPassId.FRAME_SPAN.includedInGpuTotal());
        assertTrue(GpuPassId.ENV_SKY_CLOUDS.includedInGpuTotal());
        assertFalse(GpuPassId.HAND_SUBFRAME.includedInGpuTotal());
        assertTrue(GpuPassId.SEED_VANILLA_SOLID.includedInGpuTotal());
        assertTrue(GpuPassId.valueOf("TILE_CLASSIFY").includedInGpuTotal());
        assertTrue(GpuPassId.RASTER_MICRO_CUTOUT.includedInGpuTotal());

        assertEquals(0, VulkanTimestampProfiler.baseQueryIndex(0));
        assertEquals(42, VulkanTimestampProfiler.baseQueryIndex(1));
        assertEquals(84, VulkanTimestampProfiler.baseQueryIndex(2));
        assertEquals(0, VulkanTimestampProfiler.baseQueryIndex(3));
        assertEquals(25, VulkanTimestampProfiler.endQueryIndex(0, GpuPassId.FRAME_SPAN));
        assertEquals(115, VulkanTimestampProfiler.endQueryIndex(2, GpuPassId.QUAD_SETUP_GENERAL));
        assertEquals(117, VulkanTimestampProfiler.endQueryIndex(2, GpuPassId.ENV_SKY_CLOUDS));
        assertEquals(119, VulkanTimestampProfiler.endQueryIndex(2, GpuPassId.HAND_SUBFRAME));
        assertEquals(121, VulkanTimestampProfiler.endQueryIndex(2, GpuPassId.SEED_VANILLA_SOLID));
        assertEquals(
                123, VulkanTimestampProfiler.endQueryIndex(2, GpuPassId.valueOf("TILE_CLASSIFY")));
        assertEquals(125, VulkanTimestampProfiler.endQueryIndex(2, GpuPassId.RASTER_MICRO_CUTOUT));
    }

    @Test
    void excludesHiZBuildAndFrameSpanFromGpuTotalAndComputesUnattributedGpuMs() {
        // 1 tick = 1000 ns = 0.001 ms
        VulkanTimestampProfiler profiler = new VulkanTimestampProfiler(1000.0f);

        profiler.beginFrame(0L, true);
        profiler.markPassWritten(0L, GpuPassId.CLEAR);
        profiler.markPassWritten(0L, GpuPassId.RASTER_LARRABEE);
        profiler.markPassWritten(0L, GpuPassId.HIZ_BUILD);
        profiler.markPassWritten(0L, GpuPassId.FRAME_SPAN);

        // Before frame 3, readback returns EMPTY
        assertEquals(
                VulkanTimestampProfiler.Snapshot.EMPTY,
                profiler.readback(2L, (_, _, _, _) -> true));

        // On frame 3, reads back frame 0 (firstQuery = 0)
        VulkanTimestampProfiler.Snapshot snap =
                profiler.readback(
                        3L,
                        (firstQuery, count, flags, out) -> {
                            assertEquals(0, firstQuery);
                            assertEquals(VulkanTimestampProfiler.QUERIES_PER_FRAME, count);
                            assertEquals(
                                    VK10.VK_QUERY_RESULT_64_BIT
                                            | VK10.VK_QUERY_RESULT_WITH_AVAILABILITY_BIT,
                                    flags);
                            // CLEAR: 1.0 ms (1000 ticks)
                            writePair(out, GpuPassId.CLEAR, 1000L, 2000L, 1L);
                            // RASTER_LARRABEE: 2.5 ms (2500 ticks)
                            writePair(out, GpuPassId.RASTER_LARRABEE, 2000L, 4500L, 1L);
                            // HIZ_BUILD (nested): 0.8 ms (800 ticks) -> MUST NOT be added to
                            // gpuTotalMs
                            writePair(out, GpuPassId.HIZ_BUILD, 4500L, 5300L, 1L);
                            // FRAME_SPAN (enclosing): 4.0 ms (4000 ticks) -> MUST NOT be added to
                            // gpuTotalMs
                            writePair(out, GpuPassId.FRAME_SPAN, 1000L, 5000L, 1L);
                            return true;
                        });

        assertEquals(0L, snap.readbackFrameIndex());
        assertTrue(snap.isMeasured(GpuPassId.CLEAR));
        assertTrue(snap.isMeasured(GpuPassId.RASTER_LARRABEE));
        assertTrue(snap.isMeasured(GpuPassId.HIZ_BUILD));
        assertTrue(snap.isMeasured(GpuPassId.FRAME_SPAN));
        assertFalse(snap.isMeasured(GpuPassId.BLIT_VOXEL));

        assertEquals(1.0, snap.timingMs(GpuPassId.CLEAR), 1e-6);
        assertEquals(2.5, snap.timingMs(GpuPassId.RASTER_LARRABEE), 1e-6);
        assertEquals(0.8, snap.hiZBuildMs(), 1e-6);
        assertEquals(4.0, snap.gpuSpanMs(), 1e-6);
        // gpuTotalMs = CLEAR (1.0) + RASTER_LARRABEE (2.5) = 3.5 (excludes HIZ_BUILD and
        // FRAME_SPAN!)
        assertEquals(3.5, snap.gpuTotalMs(), 1e-6);
        // unattributedGpuMs = max(0, 4.0 - 3.5) = 0.5
        assertEquals(0.5, snap.unattributedGpuMs(), 1e-6);
        assertTrue(Double.isNaN(snap.timingMs(GpuPassId.BLIT_VOXEL)));
    }

    @Test
    void omitsPassesWithZeroAvailabilityWordAndOffFrames() {
        VulkanTimestampProfiler profiler = new VulkanTimestampProfiler(1000.0f);

        // Frame 0: active, but end availability word is 0 (not ready)
        profiler.beginFrame(0L, true);
        profiler.markPassWritten(0L, GpuPassId.CLEAR);

        VulkanTimestampProfiler.Snapshot partial =
                profiler.readback(
                        3L,
                        (_, _, _, out) -> {
                            out[0] = 100L;
                            out[1] = 1L; // start available
                            out[2] = 500L;
                            out[3] = 0L; // end NOT available
                            return true;
                        });
        assertEquals(0, partial.measuredPassesMask());
        assertTrue(Double.isNaN(partial.gpuTotalMs()));

        // Frame 1: OFF mode -> readback on frame 4 returns EMPTY without invoking backend
        profiler.beginFrame(1L, false);
        VulkanTimestampProfiler.Snapshot offSnap =
                profiler.readback(
                        4L,
                        (_, _, _, _) -> {
                            throw new AssertionError(
                                    "Backend should not be queried for inactive OFF frame");
                        });
        assertEquals(VulkanTimestampProfiler.Snapshot.EMPTY, offSnap);
    }

    private static void writePair(
            long[] out, GpuPassId pass, long startTicks, long endTicks, long avail) {
        int s = VulkanTimestampProfiler.startQueryOffset(pass) * 2;
        int e = VulkanTimestampProfiler.endQueryOffset(pass) * 2;
        out[s] = startTicks;
        out[s + 1] = avail;
        out[e] = endTicks;
        out[e + 1] = avail;
    }
}
