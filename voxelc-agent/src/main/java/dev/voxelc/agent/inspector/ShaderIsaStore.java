package dev.voxelc.agent.inspector;

import dev.voxelc.api.DriverIsaMetrics;
import dev.voxelc.api.ExecutableStatistic;
import dev.voxelc.api.GpuOccupancyModel;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.InternalRepresentation;
import dev.voxelc.api.PipelineExecutableReport;
import dev.voxelc.api.ShaderInspectionSink;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Thread-safe store for captured {@link PipelineExecutableReport} instances exposed via
 * {@code GET /api/shader-isa} in {@link WebInspectorServer}.
 */
public final class ShaderIsaStore implements ShaderInspectionSink {

    private final CopyOnWriteArrayList<PipelineExecutableReport> reports = new CopyOnWriteArrayList<>();

    @Override
    public void publishReport(PipelineExecutableReport report) {
        if (report == null) {
            return;
        }
        reports.removeIf(existing ->
                existing.passName().equals(report.passName())
                        && existing.executableName().equals(report.executableName()));
        reports.add(report);
    }

    @Override
    public void clearReports() {
        reports.clear();
    }

    /**
     * Returns an immutable snapshot of all captured reports.
     *
     * @return captured reports
     */
    public List<PipelineExecutableReport> snapshot() {
        return List.copyOf(reports);
    }

    /**
     * Serializes all captured reports as JSON for {@code GET /api/shader-isa} using {@link HardwareSnapshot#UNKNOWN}.
     *
     * @return JSON string
     */
    public String toJson() {
        return toJson(HardwareSnapshot.UNKNOWN);
    }

    /**
     * Serializes all captured reports as JSON for {@code GET /api/shader-isa}, including decoded
     * registers, NVIDIA local-memory decoding, SGPR guards, and occupancy analysis for {@code hardware}.
     *
     * @param hardware active hardware snapshot (nullable, falls back to {@link HardwareSnapshot#UNKNOWN})
     * @return JSON string
     */
    public String toJson(HardwareSnapshot hardware) {
        HardwareSnapshot hw = hardware == null ? HardwareSnapshot.UNKNOWN : hardware;
        GpuOccupancyModel.ArchProfile profile = GpuOccupancyModel.inferProfile(
                hw.gpuName(), hw.vendorId(), hw.subgroupSize(), hw.maxSharedMemoryBytes());

        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"archProfile\":\"").append(MetricsJsonSerializer.escapeJson(profile.id())).append('"');
        sb.append(",\"gpuName\":\"").append(MetricsJsonSerializer.escapeJson(hw.gpuName())).append('"');
        sb.append(",\"reports\":[");
        List<PipelineExecutableReport> snap = snapshot();
        for (int i = 0; i < snap.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendReportJson(sb, snap.get(i), profile);
        }
        sb.append("]}");
        return sb.toString();
    }

    /**
     * Formats all captured reports as a human-readable ISA/statistics text dump.
     *
     * @return plain-text dump
     */
    public String toTextDump() {
        List<PipelineExecutableReport> snap = snapshot();
        if (snap.isEmpty()) {
            return "; No pipeline executable reports captured yet.\n";
        }
        StringBuilder sb = new StringBuilder(1024);
        for (PipelineExecutableReport r : snap) {
            sb.append("=== ").append(r.passName())
                    .append(" (").append(r.executableName())
                    .append(", stages=").append(r.stages())
                    .append(", subgroupSize=").append(r.subgroupSize())
                    .append(") ===\n");
            for (ExecutableStatistic s : r.statistics()) {
                sb.append("  stat: ").append(s.name())
                        .append(" = ").append(s.value())
                        .append(" (").append(s.description()).append(")\n");
            }
            for (InternalRepresentation ir : r.internalRepresentations()) {
                sb.append("  --- IR: ").append(ir.name())
                        .append(" (").append(ir.description()).append(") ---\n");
                if (ir.isText()) {
                    sb.append(ir.text()).append('\n');
                } else {
                    sb.append("  <binary ").append(ir.data().length).append(" bytes>\n");
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static void appendReportJson(
            StringBuilder sb,
            PipelineExecutableReport r,
            GpuOccupancyModel.ArchProfile profile
    ) {
        DriverIsaMetrics m = DriverIsaMetrics.fromReport(r);
        GpuOccupancyModel.OccupancyResult occ = m.computeOccupancy(profile);

        sb.append("{\"passName\":\"").append(MetricsJsonSerializer.escapeJson(r.passName())).append('"');
        sb.append(",\"executableName\":\"").append(MetricsJsonSerializer.escapeJson(r.executableName())).append('"');
        sb.append(",\"stages\":\"").append(MetricsJsonSerializer.escapeJson(r.stages())).append('"');
        sb.append(",\"subgroupSize\":").append(m.subgroupSize() > 0 ? m.subgroupSize() : r.subgroupSize());

        sb.append(",\"analysis\":{");
        sb.append("\"modeled\":").append(profile.modeled());
        sb.append(",\"workgroupThreads\":").append(m.workgroupThreads());
        sb.append(",\"vgprs\":").append(m.vgprs());
        sb.append(",\"sgprs\":").append(m.sgprs());
        sb.append(",\"sharedMemoryBytes\":").append(m.sharedMemoryBytes());
        sb.append(",\"explicitSpillBytes\":").append(m.explicitSpillBytes());
        sb.append(",\"spillInstructionCount\":").append(m.spillInstructionCount());
        sb.append(",\"localMemoryBytes\":").append(m.localMemoryBytes());
        sb.append(",\"localMemoryBaselineBytes\":")
                .append(DriverIsaMetrics.maxAllowedLocalScratchBytes(r.passName(), profile));
        sb.append(",\"localMemoryFlaggedHigh32\":").append(m.localMemoryFlaggedHigh32());
        sb.append(",\"stackSizeBytes\":").append(m.stackSizeBytes());
        sb.append(",\"binarySizeBytes\":").append(m.binarySizeBytes());
        sb.append(",\"occupancyPct\":").append(profile.modeled()
                ? MetricsJsonSerializer.formatFloat(occ.occupancyPct()) : "null");
        sb.append(",\"activeBlocksPerCu\":").append(occ.activeBlocksPerCu());
        sb.append(",\"activeWarpsPerCu\":").append(occ.activeWarpsPerCu());
        sb.append(",\"maxWarpsPerCu\":").append(occ.maxWarpsPerCu());
        sb.append(",\"limiter\":\"").append(MetricsJsonSerializer.escapeJson(occ.limiter())).append('"');
        sb.append(",\"spillViolation\":").append(m.hasSpillOrScratchViolation(profile));
        sb.append(",\"localMemoryRegression\":").append(m.hasLocalMemoryRegression(profile));
        sb.append(",\"sgprWarning\":").append(m.hasSgprSoftWarning(profile));
        sb.append(",\"sgprViolation\":").append(m.hasSgprHardViolation(profile));
        sb.append('}');

        sb.append(",\"statistics\":[");
        List<ExecutableStatistic> stats = r.statistics();
        for (int i = 0; i < stats.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ExecutableStatistic s = stats.get(i);
            sb.append("{\"name\":\"").append(MetricsJsonSerializer.escapeJson(s.name())).append('"')
                    .append(",\"description\":\"").append(MetricsJsonSerializer.escapeJson(s.description())).append('"')
                    .append(",\"format\":\"").append(MetricsJsonSerializer.escapeJson(s.format())).append('"')
                    .append(",\"value\":\"").append(MetricsJsonSerializer.escapeJson(s.value())).append("\"}");
        }
        sb.append(']');

        sb.append(",\"internalRepresentations\":[");
        List<InternalRepresentation> irs = r.internalRepresentations();
        for (int i = 0; i < irs.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            InternalRepresentation ir = irs.get(i);
            sb.append("{\"name\":\"").append(MetricsJsonSerializer.escapeJson(ir.name())).append('"')
                    .append(",\"description\":\"").append(MetricsJsonSerializer.escapeJson(ir.description())).append('"')
                    .append(",\"isText\":").append(ir.isText())
                    .append(",\"text\":\"").append(MetricsJsonSerializer.escapeJson(ir.text())).append('"')
                    .append(",\"byteLength\":").append(ir.data().length).append('}');
        }
        sb.append("]}");
    }
}
