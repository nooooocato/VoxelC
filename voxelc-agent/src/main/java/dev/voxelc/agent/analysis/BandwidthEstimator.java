package dev.voxelc.agent.analysis;

import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuPassId;
import java.util.Objects;

/**
 * Estimates per-frame effective GPU memory bandwidth using the exact Spec Section 3.3 formula
 * (including the 50 microsecond GPU window floor).
 */
public final class BandwidthEstimator {

    /** Minimum GPU time window floor in milliseconds (50 microseconds). */
    public static final double MIN_GPU_WINDOW_MS = 0.05;

    private BandwidthEstimator() {}

    /**
     * Immutable bandwidth estimate result.
     *
     * @param estimatedBytes estimated total GPU memory traffic on the frame
     * @param gbps effective GPU throughput in gigabytes per second (SI {@code 1e9} bytes/sec)
     * @param pcieUploadBytes PCIe host-to-device bytes staged this frame
     * @param pcieUploadGbps PCIe upload throughput in GB/s over the same GPU window
     */
    public record BandwidthEstimate(
            long estimatedBytes, double gbps, long pcieUploadBytes, double pcieUploadGbps) {}

    /**
     * Estimates effective GPU memory bandwidth for a {@link FrameTelemetryRecord}.
     *
     * @param record frame telemetry sample
     * @return bandwidth estimate
     */
    public static BandwidthEstimate estimate(FrameTelemetryRecord record) {
        Objects.requireNonNull(record, "record");
        long stagingBytes = Math.max(0L, record.stagingUploadBytes());
        long bytes;
        if (record.viewMode().isEnabled()) {
            long pixels = Math.max(0L, (long) record.viewportWidth() * record.viewportHeight());
            long visibleSections = Integer.toUnsignedLong(record.diagnosticCounter(1));
            long culledSections = Integer.toUnsignedLong(record.diagnosticCounter(2));
            long binnedQuads = Integer.toUnsignedLong(record.diagnosticCounter(3));
            long microQuads = Integer.toUnsignedLong(record.diagnosticCounter(11));
            bytes =
                    pixels * 48L
                            + (visibleSections + culledSections) * 32L
                            + binnedQuads * 12L
                            + microQuads * 16L
                            + stagingBytes;
        } else {
            bytes = stagingBytes;
        }

        double gpuWindowMs =
                Math.max(
                        selectGpuWindowMs(record.gpuSpanMs(), record.gpuTotalMs()),
                        MIN_GPU_WINDOW_MS);
        double transferWindowMs = selectTransferWindowMs(record, gpuWindowMs);
        double gbps = bytes <= 0L ? 0.0 : (bytes / 1e9) / (gpuWindowMs / 1000.0);
        double pcieUploadGbps =
                stagingBytes <= 0L ? 0.0 : (stagingBytes / 1e9) / (transferWindowMs / 1000.0);
        return new BandwidthEstimate(bytes, gbps, stagingBytes, pcieUploadGbps);
    }

    private static double selectTransferWindowMs(
            FrameTelemetryRecord record, double fallbackGpuWindowMs) {
        if (record.isPassMeasured(GpuPassId.TRANSFER)) {
            double transferMs = record.passTimingMs(GpuPassId.TRANSFER);
            if (Double.isFinite(transferMs) && transferMs > 0.0) {
                return Math.max(transferMs, MIN_GPU_WINDOW_MS);
            }
        }
        return fallbackGpuWindowMs;
    }

    private static double selectGpuWindowMs(double gpuSpanMs, double gpuTotalMs) {
        if (Double.isFinite(gpuSpanMs) && gpuSpanMs > 0.0) {
            return gpuSpanMs;
        }
        if (Double.isFinite(gpuTotalMs) && gpuTotalMs > 0.0) {
            return gpuTotalMs;
        }
        return 0.0;
    }
}
