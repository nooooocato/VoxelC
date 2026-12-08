package dev.voxelc.agent.analysis;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuPassId;

import java.util.Objects;

/**
 * Classifies per-frame performance bottlenecks following the exact 8-step priority order in Spec Section 3.3.
 */
public final class BottleneckClassifier {

    private BottleneckClassifier() {
    }

    /**
     * Classified frame bottleneck category.
     */
    public enum BottleneckKind {
        INACTIVE,
        TILE_BINNING,
        CPU_BOUND,
        MEMORY_BANDWIDTH,
        GPU_COMPUTE,
        BALANCED
    }

    /**
     * Classifies a frame from explicit pass aggregates using the exact Spec Section 3.3 priority order:
     * <ol>
     *   <li>{@code !viewMode.isEnabled()} -&gt; {@code INACTIVE}</li>
     *   <li>{@code binIndexOverflows > 0} -&gt; {@code TILE_BINNING}</li>
     *   <li>{@code cpuTotalMs > gpuTotalMs && cpuTotalMs > 2.0} -&gt; {@code CPU_BOUND}</li>
     *   <li>{@code gpuTotalMs <= 0.001} -&gt; {@code BALANCED}</li>
     *   <li>{@code tileBinningMs > 0.45 * gpuTotalMs} -&gt; {@code TILE_BINNING}</li>
     *   <li>{@code bandwidthMs > 0.55 * gpuTotalMs && bandwidthMs > rasterMs + shadingMs} -&gt; {@code MEMORY_BANDWIDTH}</li>
     *   <li>{@code rasterMs + shadingMs > 0.40 * gpuTotalMs} -&gt; {@code GPU_COMPUTE}</li>
     *   <li>Default -&gt; {@code BALANCED}</li>
     * </ol>
     *
     * @param viewMode          active debug view mode
     * @param binIndexOverflows diagnostic counter {@code [0]} bin index overflows
     * @param cpuTotalMs        CPU frame time in ms
     * @param gpuTotalMs        disjoint GPU pass sum in ms
     * @param tileBinningMs     prefix sum + scatter pass time in ms
     * @param bandwidthMs       clear + blit + resolve pass time in ms
     * @param rasterMs          quad setup + Larrabee + phase2 + translucent pass time in ms
     * @param shadingMs         blit voxel + blit general + debug blit pass time in ms
     * @return classified bottleneck
     */
    public static BottleneckKind classify(
            DebugViewMode viewMode,
            int binIndexOverflows,
            double cpuTotalMs,
            double gpuTotalMs,
            double tileBinningMs,
            double bandwidthMs,
            double rasterMs,
            double shadingMs
    ) {
        Objects.requireNonNull(viewMode, "viewMode");
        if (!viewMode.isEnabled()) {
            return BottleneckKind.INACTIVE;
        }
        if (binIndexOverflows > 0) {
            return BottleneckKind.TILE_BINNING;
        }
        double gpu = Double.isFinite(gpuTotalMs) ? gpuTotalMs : 0.0;
        double cpu = Double.isFinite(cpuTotalMs) ? cpuTotalMs : 0.0;
        if (cpu > gpu && cpu > 2.0) {
            return BottleneckKind.CPU_BOUND;
        }
        if (gpu <= 0.001) {
            return BottleneckKind.BALANCED;
        }
        if (tileBinningMs > 0.45 * gpu) {
            return BottleneckKind.TILE_BINNING;
        }
        double computeMs = rasterMs + shadingMs;
        if (bandwidthMs > 0.55 * gpu && bandwidthMs > computeMs) {
            return BottleneckKind.MEMORY_BANDWIDTH;
        }
        if (computeMs > 0.40 * gpu) {
            return BottleneckKind.GPU_COMPUTE;
        }
        return BottleneckKind.BALANCED;
    }

    /**
     * Classifies a {@link FrameTelemetryRecord} by summing its measured pass buckets.
     *
     * @param record frame telemetry record
     * @return classified bottleneck
     */
    public static BottleneckKind classify(FrameTelemetryRecord record) {
        Objects.requireNonNull(record, "record");
        double clearMs = passOrZero(record, 0);
        double quadSetupMs = passOrZero(record, 1) + passOrZero(record, 13) + passOrZero(record, 15);
        double prefixSumMs = passOrZero(record, 2);
        double scatterMs = passOrZero(record, 3);
        double rasterLarrabeeMs = passOrZero(record, 4);
        double phase2Ms = passOrZero(record, 6);
        double blitVoxelMs = passOrZero(record, 7);
        double blitGeneralMs = passOrZero(record, 8);
        double translucentMs = passOrZero(record, 9);
        double resolveMs = passOrZero(record, 10);
        double debugBlitMs = passOrZero(record, 11);
        double transferMs = passOrZero(record, 14);
        double envSkyCloudsMs = passOrZero(record, 17);
        double seedVanillaSolidMs = passOrZero(record, GpuPassId.SEED_VANILLA_SOLID.ordinal());
        double tileClassifyMs = passOrZero(record, GpuPassId.TILE_CLASSIFY.ordinal());

        double tileBinningMs = prefixSumMs + scatterMs;
        double shadingMs = tileClassifyMs + blitVoxelMs + blitGeneralMs + debugBlitMs + envSkyCloudsMs;
        double bandwidthMs = clearMs + seedVanillaSolidMs + shadingMs + resolveMs + transferMs;
        double rasterMs = quadSetupMs + rasterLarrabeeMs + phase2Ms + translucentMs;

        return classify(
                record.viewMode(),
                record.diagnosticCounter(0),
                record.cpuTotalMs(),
                record.gpuTotalMs(),
                tileBinningMs,
                bandwidthMs,
                rasterMs,
                shadingMs
        );
    }

    private static double passOrZero(FrameTelemetryRecord record, int ordinal) {
        if (!record.isPassMeasured(ordinal)) {
            return 0.0;
        }
        double value = record.passTimingMs(ordinal);
        return Double.isFinite(value) && value > 0.0 ? value : 0.0;
    }
}
