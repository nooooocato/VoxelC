package dev.voxelc.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.agent.analysis.BandwidthEstimator;
import dev.voxelc.agent.inspector.MetricsJsonSerializer;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * FR-5 coverage for the agent-side PCIe surface: {@link BandwidthEstimator} must report upload
 * bandwidth (not GPU traffic), {@link MetricsJsonSerializer} must emit the new PCIe fields, and
 * {@link DetailedF7HudFormatter} must render them with {@code n/a} when unmeasured.
 */
class PcieTelemetrySurfaceTest {

    @Test
    void bandwidthEstimatorSeparatesUploadBandwidthFromGpuTraffic() {
        FrameTelemetryRecord record = frame(1L, DebugViewMode.SHADED, 0L, 16_720L, 6, 2.0, 2.0);

        BandwidthEstimator.BandwidthEstimate est = BandwidthEstimator.estimate(record);

        long expectedGpuBytes =
                1920L * 1080L * 48L + (100L + 50L) * 32L + 5000L * 12L + 400L * 16L + 16_720L;
        assertEquals(expectedGpuBytes, est.estimatedBytes());
        assertEquals((16_720L / 1e9) / (2.0 / 1000.0), est.pcieUploadGbps(), 1e-6);
        // PCIe upload bytes must be the exact staged byte count, never GPU traffic.
        assertEquals(16_720L, est.pcieUploadBytes());
    }

    @Test
    void bandwidthEstimatorReportsZeroUploadBandwidthWhenNothingStaged() {
        FrameTelemetryRecord off = frame(2L, DebugViewMode.OFF, 0L, 0L, 0, Double.NaN, Double.NaN);

        BandwidthEstimator.BandwidthEstimate est = BandwidthEstimator.estimate(off);

        assertEquals(0L, est.estimatedBytes());
        assertEquals(0.0, est.gbps());
        assertEquals(0.0, est.pcieUploadGbps());
        assertEquals(0L, est.pcieUploadBytes());
    }

    @Test
    void metricsJsonSerializerEmitsPcieCopyCountAndReadbackBytes() {
        FrameTelemetryRecord active = frame(3L, DebugViewMode.SHADED, 9_000L, 16_720L, 6, 2.0, 2.0);

        String json = MetricsJsonSerializer.serializeSample(active);

        assertTrue(json.contains("\"stagingUploadBytes\":16720"), json);
        assertTrue(json.contains("\"pcieCopyCount\":6"), json);
        assertTrue(json.contains("\"pcieReadbackCopyCount\":1"), json);
        assertTrue(json.contains("\"pcieTotalCopyCount\":7"), json);
        assertTrue(json.contains("\"pcieReadbackBytes\":9000"), json);
    }

    @Test
    void metricsJsonSerializerEmitsPcieFieldsForOffFramesToo() {
        FrameTelemetryRecord off = frame(4L, DebugViewMode.OFF, 0L, 0L, 0, Double.NaN, Double.NaN);

        String payload =
                MetricsJsonSerializer.serializeMetricsPayload(
                        off, List.of(off), HardwareSnapshot.UNKNOWN);

        assertTrue(payload.contains("\"pcieCopyCount\":0"), payload);
        assertTrue(payload.contains("\"pcieReadbackBytes\":0"), payload);
        assertTrue(payload.contains("\"gpuTotalMs\":null"), payload);
    }

    @Test
    void detailedHudShowsPcieUploadAndCopyCountAndNaForOffFrames() {
        FrameTelemetryRing ring = new FrameTelemetryRing();
        DetailedF7HudFormatter formatter = new DetailedF7HudFormatter(ring);

        ring.record(frame(5L, DebugViewMode.SHADED, 9_000L, 16_720L, 6, 2.0, 2.0));
        List<String> activeLines = formatter.buildDetailedLines();
        String cpuLine =
                activeLines.stream()
                        .filter(line -> line.startsWith("[VoxelC|CPU]"))
                        .findFirst()
                        .orElseThrow();
        assertTrue(cpuLine.contains("Staging=16720B"), cpuLine);
        assertTrue(cpuLine.contains("UpCopies=6"), cpuLine);
        String pcieLine =
                activeLines.stream()
                        .filter(line -> line.startsWith("[VoxelC|PCIe]"))
                        .findFirst()
                        .orElseThrow(() ->
                                new AssertionError("Missing [VoxelC|PCIe] line in " + activeLines));
        assertTrue(pcieLine.contains("Readback="), pcieLine);
        assertTrue(pcieLine.contains("UpCopies=6"), pcieLine);
        assertTrue(pcieLine.contains("RbCopies=1"), pcieLine);

        ring.record(frame(6L, DebugViewMode.OFF, 0L, 0L, 0, Double.NaN, Double.NaN));
        List<String> offLines = formatter.buildDetailedLines();
        String offCpuLine =
                offLines.stream()
                        .filter(line -> line.startsWith("[VoxelC|CPU]"))
                        .findFirst()
                        .orElseThrow();
        assertTrue(offCpuLine.contains("Staging=0B"), offCpuLine);
        String offPcieLine =
                offLines.stream()
                        .filter(line -> line.startsWith("[VoxelC|PCIe]"))
                        .findFirst()
                        .orElseThrow();
        // OFF frames carry a record but no dispatch, so every PCIe field must render n/a.
        assertTrue(offPcieLine.contains("Upload=n/a"), offPcieLine);
        assertTrue(offPcieLine.contains("Readback=n/a"), offPcieLine);
        assertTrue(offPcieLine.contains("UpCopies=n/a"), offPcieLine);
        assertTrue(offPcieLine.contains("RbCopies=n/a"), offPcieLine);
        assertTrue(offPcieLine.contains("Transfer=n/a"), offPcieLine);
    }

    private static FrameTelemetryRecord frame(
            long frameIndex,
            DebugViewMode mode,
            long readbackBytes,
            long uploadBytes,
            int copyCount,
            double gpuTotalMs,
            double gpuSpanMs) {
        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        int[] counters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
        counters[1] = 100;
        counters[2] = 50;
        counters[3] = 5000;
        counters[11] = 400;
        counters[15] = FfmGpuDiagnosticsReader.UNSET_SENTINEL;
        counters[16] = FfmGpuDiagnosticsReader.UNSET_SENTINEL;
        return new FrameTelemetryRecord(
                frameIndex,
                mode,
                16.0,
                1.0,
                0,
                timings,
                counters,
                gpuTotalMs,
                gpuSpanMs,
                1920,
                1080,
                100,
                128,
                uploadBytes,
                copyCount,
                1,
                readbackBytes,
                true,
                HardwareSnapshot.UNKNOWN);
    }
}
