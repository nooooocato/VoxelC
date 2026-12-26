package dev.voxelc.agent.inspector;

import dev.voxelc.agent.analysis.BandwidthEstimator;
import dev.voxelc.agent.analysis.BottleneckClassifier;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.api.HardwareSnapshot;
import java.util.List;
import java.util.Locale;

/**
 * Zero-dependency JSON serializer for {@code GET /api/metrics} adhering to Spec Section 3.6's
 * strict {@code null}-for-unmeasured and {@code OFF}-mode contract.
 */
public final class MetricsJsonSerializer {

    /** Maximum history samples included in {@code /api/metrics}. */
    public static final int MAX_HISTORY = 512;

    private static final int UNSET_SENTINEL = 0xFFFFFFFF;

    private MetricsJsonSerializer() {}

    /**
     * Formats a floating-point number with {@code %.4f} and trailing zeros stripped; non-finite
     * values serialize as {@code "0"}.
     *
     * @param value double value
     * @return formatted JSON number token
     */
    public static String formatFloat(double value) {
        if (!Double.isFinite(value)) {
            return "0";
        }
        String s = String.format(Locale.ROOT, "%.4f", value);
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '0') {
            end--;
        }
        if (end > 0 && s.charAt(end - 1) == '.') {
            end--;
        }
        String trimmed = s.substring(0, end);
        return "-0".equals(trimmed) || trimmed.isEmpty() ? "0" : trimmed;
    }

    /**
     * Serializes the full {@code /api/metrics} JSON payload.
     *
     * @param latest latest frame telemetry record (may be {@code null})
     * @param history rolling frame history (capped to last {@link #MAX_HISTORY} entries)
     * @param hardware hardware snapshot (defaults to {@link HardwareSnapshot#UNKNOWN} if null)
     * @return JSON payload string
     */
    public static String serializeMetricsPayload(
            FrameTelemetryRecord latest,
            List<FrameTelemetryRecord> history,
            HardwareSnapshot hardware) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\"latest\":");
        sb.append(latest == null ? "null" : serializeSample(latest));
        sb.append(",\"history\":[");
        if (history != null && !history.isEmpty()) {
            int start = Math.max(0, history.size() - MAX_HISTORY);
            for (int i = start; i < history.size(); i++) {
                if (i > start) {
                    sb.append(',');
                }
                sb.append(serializeSample(history.get(i)));
            }
        }
        sb.append("],\"hardware\":");
        sb.append(serializeHardware(hardware == null ? HardwareSnapshot.UNKNOWN : hardware));
        sb.append(",\"passOrdinals\":");
        appendPassOrdinalsJson(sb);
        sb.append(",\"passCatalog\":");
        appendPassCatalogJson(sb);
        sb.append('}');
        return sb.toString();
    }

    /** Appends the canonical {@link GpuPassId} shader-name-to-ordinal map as a JSON object. */
    public static void appendPassOrdinalsJson(StringBuilder sb) {
        sb.append('{');
        boolean first = true;
        for (GpuPassId pass : GpuPassId.values()) {
            for (String shaderName : pass.shaderPassNames()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append('"').append(escapeJson(shaderName)).append("\":").append(pass.ordinal());
            }
        }
        sb.append('}');
    }

    /**
     * Appends the ordered canonical {@link GpuPassId} catalog as a JSON array so external tools
     * (such as {@code tools/LiveGpuCheck.java}) never hardcode duplicate pass-name lists.
     */
    public static void appendPassCatalogJson(StringBuilder sb) {
        sb.append('[');
        GpuPassId[] passes = GpuPassId.values();
        for (int i = 0; i < passes.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            GpuPassId pass = passes[i];
            sb.append("{\"ordinal\":")
                    .append(pass.ordinal())
                    .append(",\"name\":\"")
                    .append(escapeJson(pass.name()))
                    .append('"')
                    .append(",\"displayName\":\"")
                    .append(escapeJson(pass.displayName()))
                    .append('"')
                    .append(",\"hasHardwareQueries\":")
                    .append(pass.hasHardwareQueries())
                    .append(",\"includedInGpuTotal\":")
                    .append(pass.includedInGpuTotal())
                    .append(",\"shaderPassNames\":[");
            List<String> names = pass.shaderPassNames();
            for (int j = 0; j < names.size(); j++) {
                if (j > 0) {
                    sb.append(',');
                }
                sb.append('"').append(escapeJson(names.get(j))).append('"');
            }
            sb.append("]}");
        }
        sb.append(']');
    }

    /**
     * Serializes a single {@link FrameTelemetryRecord} sample.
     *
     * @param r frame telemetry record
     * @return JSON object string
     */
    public static String serializeSample(FrameTelemetryRecord r) {
        boolean active = r.viewMode().isEnabled();
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"frameIndex\":").append(r.frameIndex());
        sb.append(",\"viewMode\":\"").append(escapeJson(r.viewMode().name())).append('"');
        sb.append(",\"frameIntervalMs\":");
        sb.append(
                r.frameIntervalMs() > 0.0 && Double.isFinite(r.frameIntervalMs())
                        ? formatFloat(r.frameIntervalMs())
                        : "null");
        sb.append(",\"cpuTotalMs\":").append(formatFloat(r.cpuTotalMs()));
        sb.append(",\"viewportWidth\":").append(r.viewportWidth());
        sb.append(",\"viewportHeight\":").append(r.viewportHeight());
        sb.append(",\"residentSections\":").append(r.residentSections());
        sb.append(",\"activeSectionSlotBound\":").append(r.activeSectionSlotBound());
        sb.append(",\"stagingUploadBytes\":").append(r.stagingUploadBytes());
        sb.append(",\"pcieCopyCount\":").append(r.pcieCopyCount());
        sb.append(",\"pcieReadbackCopyCount\":").append(r.pcieReadbackCopyCount());
        sb.append(",\"pcieTotalCopyCount\":").append(r.totalPcieCopyCount());
        sb.append(",\"pcieReadbackBytes\":").append(r.pcieReadbackBytes());
        sb.append(",\"dynamicQuadCount\":").append(active ? r.dynamicQuadCount() : 0);
        sb.append(",\"handQuadCount\":").append(active ? r.handQuadCount() : 0);
        BottleneckClassifier.BottleneckKind bottleneck = BottleneckClassifier.classify(r);
        BandwidthEstimator.BandwidthEstimate bw = BandwidthEstimator.estimate(r);
        sb.append(",\"bottleneck\":\"").append(escapeJson(bottleneck.name())).append('"');
        sb.append(",\"estimatedBandwidthGbps\":").append(formatFloat(bw.gbps()));
        sb.append(",\"estimatedBandwidthBytes\":").append(bw.estimatedBytes());
        sb.append(",\"pcieUploadGbps\":").append(formatFloat(bw.pcieUploadGbps()));

        if (!active) {
            sb.append(",\"gpuTotalMs\":null,\"gpuSpanMs\":null,\"unattributedGpuMs\":null");
            sb.append(",\"passTimingsMs\":[");
            for (int i = 0; i < FrameTelemetryRecord.PASS_COUNT; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append("null");
            }
            sb.append("],\"minActiveTileQuads\":null,\"heaviestTileId\":null");
            sb.append(
                    ",\"rasterSharedAtomics\":null,\"subblockSlotsTested\":null,\"subblockSlotsAccepted\":null");
            sb.append(",\"diagnosticCounters\":null}");
            return sb.toString();
        }

        boolean hasGpuTotal = Double.isFinite(r.gpuTotalMs());
        boolean hasGpuSpan = Double.isFinite(r.gpuSpanMs());
        sb.append(",\"gpuTotalMs\":").append(hasGpuTotal ? formatFloat(r.gpuTotalMs()) : "null");
        sb.append(",\"gpuSpanMs\":").append(hasGpuSpan ? formatFloat(r.gpuSpanMs()) : "null");
        sb.append(",\"unattributedGpuMs\":");
        sb.append(
                hasGpuTotal && hasGpuSpan
                        ? formatFloat(Math.max(0.0, r.gpuSpanMs() - r.gpuTotalMs()))
                        : "null");

        sb.append(",\"passTimingsMs\":[");
        for (int i = 0; i < FrameTelemetryRecord.PASS_COUNT; i++) {
            if (i > 0) {
                sb.append(',');
            }
            double timing = r.passTimingMs(i);
            sb.append(
                    r.isPassMeasured(i) && Double.isFinite(timing) ? formatFloat(timing) : "null");
        }
        sb.append(']');

        boolean occOk = r.rasterCountersAvailable();
        int rawMin = r.diagnosticCounter(15);
        int rawHeaviest = r.diagnosticCounter(16);
        sb.append(",\"minActiveTileQuads\":");
        sb.append(
                occOk && rawMin != UNSET_SENTINEL
                        ? Long.toString(Integer.toUnsignedLong(rawMin))
                        : "null");
        sb.append(",\"heaviestTileId\":");
        sb.append(occOk && rawHeaviest != UNSET_SENTINEL ? Integer.toString(rawHeaviest) : "null");
        sb.append(",\"rasterSharedAtomics\":");
        sb.append(occOk ? Long.toString(Integer.toUnsignedLong(r.diagnosticCounter(17))) : "null");
        sb.append(",\"subblockSlotsTested\":");
        sb.append(occOk ? Long.toString(Integer.toUnsignedLong(r.diagnosticCounter(18))) : "null");
        sb.append(",\"subblockSlotsAccepted\":");
        sb.append(occOk ? Long.toString(Integer.toUnsignedLong(r.diagnosticCounter(19))) : "null");

        sb.append(",\"diagnosticCounters\":[");
        for (int i = 0; i < FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT; i++) {
            if (i > 0) {
                sb.append(',');
            }
            int raw = r.diagnosticCounter(i);
            if (i >= 15 && !occOk) {
                sb.append("null");
            } else if ((i == 15 || i == 16) && raw == UNSET_SENTINEL) {
                sb.append("null");
            } else if (i == 16) {
                sb.append(raw);
            } else {
                sb.append(Integer.toUnsignedLong(raw));
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    /**
     * Serializes a {@link HardwareSnapshot} into JSON.
     *
     * @param hw hardware snapshot
     * @return JSON object string
     */
    public static String serializeHardware(HardwareSnapshot hw) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"gpuName\":\"").append(escapeJson(hw.gpuName())).append('"');
        sb.append(",\"vendorId\":").append(hw.vendorId());
        sb.append(",\"architectureTier\":\"").append(escapeJson(hw.architectureTier())).append('"');
        sb.append(",\"vulkanApiVersion\":\"").append(escapeJson(hw.vulkanApiVersion())).append('"');
        sb.append(",\"computeUnits\":").append(hw.computeUnits());
        sb.append(",\"subgroupSize\":").append(hw.subgroupSize());
        sb.append(",\"maxSharedMemoryBytes\":").append(hw.maxSharedMemoryBytes());
        sb.append(",\"dedicatedVramBytes\":").append(hw.dedicatedVramBytes());
        sb.append(",\"shaderBufferInt64Atomics\":").append(hw.shaderBufferInt64Atomics());
        sb.append(",\"shaderSharedInt64Atomics\":").append(hw.shaderSharedInt64Atomics());
        sb.append(",\"bindlessTextures\":").append(hw.bindlessTextures());
        sb.append(",\"subgroupSizeControl\":").append(hw.subgroupSizeControl());
        sb.append(",\"samplerFilterMinmax\":").append(hw.samplerFilterMinmax());
        sb.append(",\"hasPackedDp4a\":").append(hw.hasPackedDp4a());
        sb.append(",\"microMaxPixels\":").append(hw.microMaxPixels());
        sb.append(",\"microCutoutMaxPixels\":").append(hw.microCutoutMaxPixels());
        sb.append(",\"heavyTileChunkQuads\":").append(hw.heavyTileChunkQuads());
        sb.append(",\"rasterBatchSize\":").append(hw.rasterBatchSize());
        sb.append(",\"translucentBatchSize\":").append(hw.translucentBatchSize());
        sb.append('}');
        return sb.toString();
    }

    /**
     * Escapes a string for safe inclusion inside JSON double quotes.
     *
     * @param s raw string
     * @return escaped JSON string body
     */
    public static String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
