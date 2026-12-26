package dev.voxelc.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.agent.analysis.BandwidthEstimator;
import dev.voxelc.agent.analysis.BottleneckClassifier;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuDiagnosticsReader;
import dev.voxelc.api.HardwareSnapshot;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

class DiagnosticsAnalyticsTest {

    private static final ValueLayout.OfInt LE_INT =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LE_LONG =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    @Test
    void rollingTelemetryRingKeepsLatestCapacityFramesInOrder() {
        FrameTelemetryRing ring = new FrameTelemetryRing();
        assertTrue(ring.latest().isEmpty());

        int total = FrameTelemetryRing.CAPACITY + 30;
        for (int i = 1; i <= total; i++) {
            ring.record(sampleFrame(i, DebugViewMode.SHADED, 8.0, 1.0, 2.0, 2.2, 0, true));
        }

        assertEquals(FrameTelemetryRing.CAPACITY, ring.size());
        assertEquals(total, ring.totalRecorded());
        assertEquals(total, ring.latest().orElseThrow().frameIndex());

        List<FrameTelemetryRecord> recent = ring.snapshot(5);
        assertEquals(5, recent.size());
        assertEquals(total - 4L, recent.getFirst().frameIndex());
        assertEquals(total, recent.getLast().frameIndex());
    }

    @Test
    void bottleneckClassifierFollowsExactSpecPriorityOrder() {
        assertEquals(
                BottleneckClassifier.BottleneckKind.INACTIVE,
                BottleneckClassifier.classify(
                        DebugViewMode.OFF, 10, 10.0, 5.0, 3.0, 4.0, 3.0, 2.0));
        assertEquals(
                BottleneckClassifier.BottleneckKind.TILE_BINNING,
                BottleneckClassifier.classify(
                        DebugViewMode.SHADED, 1, 10.0, 5.0, 0.1, 0.1, 0.1, 0.1));
        assertEquals(
                BottleneckClassifier.BottleneckKind.CPU_BOUND,
                BottleneckClassifier.classify(
                        DebugViewMode.SHADED, 0, 5.0, 2.0, 0.1, 0.1, 0.1, 0.1));
        assertEquals(
                BottleneckClassifier.BottleneckKind.BALANCED,
                BottleneckClassifier.classify(
                        DebugViewMode.SHADED, 0, 1.0, 0.0005, 0.0, 0.0, 0.0, 0.0));
        assertEquals(
                BottleneckClassifier.BottleneckKind.TILE_BINNING,
                BottleneckClassifier.classify(
                        DebugViewMode.SHADED, 0, 1.0, 10.0, 4.6, 1.0, 1.0, 1.0));
        assertEquals(
                BottleneckClassifier.BottleneckKind.MEMORY_BANDWIDTH,
                BottleneckClassifier.classify(
                        DebugViewMode.SHADED, 0, 1.0, 10.0, 1.0, 5.6, 2.0, 2.0));
        assertEquals(
                BottleneckClassifier.BottleneckKind.GPU_COMPUTE,
                BottleneckClassifier.classify(
                        DebugViewMode.SHADED, 0, 1.0, 10.0, 1.0, 2.0, 3.0, 1.5));
        assertEquals(
                BottleneckClassifier.BottleneckKind.BALANCED,
                BottleneckClassifier.classify(
                        DebugViewMode.SHADED, 0, 1.0, 10.0, 2.0, 3.0, 2.0, 1.5));
    }

    @Test
    void bottleneckClassifierAccountsForDynamicSetupTransferAndSkyCloudsPasses() {
        double[] dynTimings = new double[FrameTelemetryRecord.PASS_COUNT];
        dynTimings[13] = 5.0; // QUAD_SETUP_DYNAMIC -> rasterMs -> GPU_COMPUTE (> 0.40 * 10)
        int[] counters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
        FrameTelemetryRecord dynFrame =
                new FrameTelemetryRecord(
                        1L,
                        DebugViewMode.SHADED,
                        16.0,
                        1.0,
                        1 << 13,
                        dynTimings,
                        counters,
                        10.0,
                        10.5,
                        1920,
                        1080,
                        10,
                        10,
                        0L,
                        true,
                        HardwareSnapshot.UNKNOWN);
        assertEquals(
                BottleneckClassifier.BottleneckKind.GPU_COMPUTE,
                BottleneckClassifier.classify(dynFrame));

        double[] transferTimings = new double[FrameTelemetryRecord.PASS_COUNT];
        transferTimings[14] =
                6.0; // TRANSFER -> bandwidthMs (> 0.55 * 10 && > rasterMs + shadingMs)
        FrameTelemetryRecord transferFrame =
                new FrameTelemetryRecord(
                        2L,
                        DebugViewMode.SHADED,
                        16.0,
                        1.0,
                        1 << 14,
                        transferTimings,
                        counters,
                        10.0,
                        10.5,
                        1920,
                        1080,
                        10,
                        10,
                        0L,
                        true,
                        HardwareSnapshot.UNKNOWN);
        assertEquals(
                BottleneckClassifier.BottleneckKind.MEMORY_BANDWIDTH,
                BottleneckClassifier.classify(transferFrame));

        double[] skyTimings = new double[FrameTelemetryRecord.PASS_COUNT];
        skyTimings[17] =
                5.0; // ENV_SKY_CLOUDS -> shadingMs -> GPU_COMPUTE (since bandwidthMs=5.0 <= 5.5)
        FrameTelemetryRecord skyFrame =
                new FrameTelemetryRecord(
                        3L,
                        DebugViewMode.SHADED,
                        16.0,
                        1.0,
                        1 << 17,
                        skyTimings,
                        counters,
                        10.0,
                        10.5,
                        1920,
                        1080,
                        10,
                        10,
                        0L,
                        true,
                        HardwareSnapshot.UNKNOWN);
        assertEquals(
                BottleneckClassifier.BottleneckKind.GPU_COMPUTE,
                BottleneckClassifier.classify(skyFrame));

        double[] seedTimings = new double[FrameTelemetryRecord.PASS_COUNT];
        seedTimings[19] =
                6.0; // SEED_VANILLA_SOLID -> bandwidthMs (> 0.55 * 10 && > rasterMs + shadingMs)
        FrameTelemetryRecord seedFrame =
                new FrameTelemetryRecord(
                        4L,
                        DebugViewMode.SHADED,
                        16.0,
                        1.0,
                        1 << 19,
                        seedTimings,
                        counters,
                        10.0,
                        10.5,
                        1920,
                        1080,
                        10,
                        10,
                        0L,
                        true,
                        HardwareSnapshot.UNKNOWN);
        assertEquals(
                BottleneckClassifier.BottleneckKind.MEMORY_BANDWIDTH,
                BottleneckClassifier.classify(seedFrame));
    }

    @Test
    void bandwidthEstimatorMatchesActiveInactiveFormulasAnd50UsFloor() {
        FrameTelemetryRecord active =
                sampleFrame(1, DebugViewMode.SHADED, 16.0, 1.0, 2.0, 2.0, 0, true);
        BandwidthEstimator.BandwidthEstimate est = BandwidthEstimator.estimate(active);
        long expectedBytes =
                1920L * 1080L * 48L + (100L + 50L) * 32L + 5000L * 12L + 400L * 16L + 4096L;
        assertEquals(expectedBytes, est.estimatedBytes());
        assertEquals((expectedBytes / 1e9) / (2.0 / 1000.0), est.gbps(), 1e-6);

        // 50us floor when gpuWindowMs is 0
        FrameTelemetryRecord tinyWindow =
                sampleFrame(2, DebugViewMode.SHADED, 16.0, 1.0, 0.0, 0.0, 0, true);
        BandwidthEstimator.BandwidthEstimate floored = BandwidthEstimator.estimate(tinyWindow);
        assertEquals((expectedBytes / 1e9) / (0.05 / 1000.0), floored.gbps(), 1e-6);

        // Inactive OFF mode only counts stagingUploadBytes
        FrameTelemetryRecord off =
                sampleFrame(3, DebugViewMode.OFF, 16.0, 0.5, Double.NaN, Double.NaN, 0, false);
        BandwidthEstimator.BandwidthEstimate offEst = BandwidthEstimator.estimate(off);
        assertEquals(4096L, offEst.estimatedBytes());
    }

    @Test
    void ffmReaderReadsLittleEndianCountersAndDecodesSentinels() {
        FfmGpuDiagnosticsReader reader = new FfmGpuDiagnosticsReader();
        assertTrue(reader.isAvailable());

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(GpuDiagnosticsReader.DIAGNOSTIC_BUFFER_BYTES);
            buf.set(LE_INT, 0L, 2);
            buf.set(LE_INT, 44L, 999);
            buf.set(LE_INT, 60L, FfmGpuDiagnosticsReader.UNSET_SENTINEL);
            buf.set(LE_INT, 64L, FfmGpuDiagnosticsReader.UNSET_SENTINEL);

            assertEquals(2, reader.readCounter(buf, 0));
            assertEquals(999, reader.readCounter(buf, 11));
            int[] all = new int[GpuDiagnosticsReader.DIAGNOSTIC_COUNTER_COUNT];
            assertEquals(20, reader.readAllCounters(buf, all));
            assertEquals(0, FfmGpuDiagnosticsReader.decodeMinActiveTileQuads(all[15]));
            assertEquals(-1, FfmGpuDiagnosticsReader.decodeHeaviestTileId(all[16]));
            assertEquals(0, FfmGpuDiagnosticsReader.decodeHeaviestTileId(0));

            MemorySegment tsBuf = arena.allocate(16L);
            tsBuf.set(LE_LONG, 8L, 123_456_789_012L);
            assertEquals(123_456_789_012L, reader.readTimestamp(tsBuf, 1));
        }
    }

    @Test
    void detailedF7HudFormatterOutputsTaggedLinesWithNaForUnmeasuredMetrics() {
        FrameTelemetryRing ring = new FrameTelemetryRing();
        DetailedF7HudFormatter formatter = new DetailedF7HudFormatter(ring);
        assertTrue(formatter.isAvailable());

        // Unmeasured / OFF frame
        ring.record(sampleFrame(1, DebugViewMode.OFF, 0.0, 0.4, Double.NaN, Double.NaN, 0, false));
        List<String> offLines = formatter.buildDetailedLines();
        assertTrue(
                offLines.size() >= 18 && offLines.size() <= 20,
                "Expected 18-20 lines, got " + offLines.size());
        assertTrue(offLines.stream().allMatch(line -> line.startsWith("[VoxelC|")));
        assertTrue(offLines.stream().anyMatch(line -> line.contains("n/a")));
        assertTrue(offLines.stream().anyMatch(line -> line.contains("TileCls=")));
        assertTrue(offLines.stream().anyMatch(line -> line.contains("LdsWrites=")));
    }

    private static FrameTelemetryRecord sampleFrame(
            long frameIndex,
            DebugViewMode mode,
            double intervalMs,
            double cpuMs,
            double gpuTotalMs,
            double gpuSpanMs,
            int measuredMask,
            boolean rasterCountersAvailable) {
        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        int[] counters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
        counters[1] = 100; // visibleSections
        counters[2] = 50; // culledSections
        counters[3] = 5000; // binnedQuads
        counters[11] = 400; // microRasterizedQuads
        counters[15] = FfmGpuDiagnosticsReader.UNSET_SENTINEL;
        counters[16] = FfmGpuDiagnosticsReader.UNSET_SENTINEL;
        return new FrameTelemetryRecord(
                frameIndex,
                mode,
                intervalMs,
                cpuMs,
                measuredMask,
                timings,
                counters,
                gpuTotalMs,
                gpuSpanMs,
                1920,
                1080,
                100,
                128,
                4096L,
                rasterCountersAvailable,
                HardwareSnapshot.UNKNOWN);
    }
}
