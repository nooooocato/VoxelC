package dev.voxelc.agent.inspector;

import dev.voxelc.agent.analysis.BandwidthEstimator;
import dev.voxelc.api.DriverIsaMetrics;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuOccupancyModel;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.PipelineCompileConfig;
import dev.voxelc.api.PipelineExecutableReport;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Runtime GPU microarchitecture &amp; dynamic PMU triage advisor combining live telemetry ({@link
 * FrameTelemetryRecord}), hardware capabilities ({@link HardwareSnapshot}), and driver pipeline ISA
 * statistics ({@link DriverIsaMetrics} + {@link GpuOccupancyModel}) for Web Inspector {@code
 * /api/gpu-profile} and {@link GpuMicroarchAdvisor#toMarkdownReport}.
 */
public final class GpuMicroarchAdvisor {

    private static final String TIMESTAMP_ONLY_LIMITER = "Timestamp-Only";

    private static final List<String> NON_ISA_TIMED_PASSES =
            List.of(
                    GpuPassId.PHASE2.name(),
                    GpuPassId.RESOLVE.name(),
                    GpuPassId.TRANSFER.name(),
                    GpuPassId.HAND_SUBFRAME.name());

    private static final Map<String, Integer> PASS_TIMING_ORDINAL = buildPassTimingOrdinals();

    private static Map<String, Integer> buildPassTimingOrdinals() {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (GpuPassId pass : GpuPassId.values()) {
            for (String shaderName : pass.shaderPassNames()) {
                map.put(shaderName, pass.ordinal());
            }
        }
        return Collections.unmodifiableMap(map);
    }

    /**
     * Synthesized non-automatable GPU PMU triage signal (branch divergence, barrier stalls, LDS
     * bank conflicts, coalescing/cache hit rate, local memory, occupancy cliffs, Sync2 bubbles).
     */
    public record PmuRiskSignal(
            String id,
            String category,
            String severity,
            String summary,
            String measuredValue,
            String targetPass,
            List<String> pmuCounters) {}

    /** Joined per-pass live timing + driver ISA + theoretical occupancy row. */
    public record PassProfileRow(
            String passName,
            double gpuMs,
            DriverIsaMetrics isa,
            GpuOccupancyModel.OccupancyResult occupancy) {}

    /** Complete triage snapshot built from latest frame metrics and captured driver ISA reports. */
    public record ProfileSnapshot(
            HardwareSnapshot hardware,
            GpuOccupancyModel.ArchProfile archProfile,
            String recommendedTool,
            List<PassProfileRow> passes,
            List<PassProfileRow> topHotPasses,
            List<PmuRiskSignal> signals,
            PipelineCompileConfig compileConfig) {
        public ProfileSnapshot {
            compileConfig = compileConfig != null ? compileConfig : PipelineCompileConfig.EMPTY;
        }

        public ProfileSnapshot(
                HardwareSnapshot hardware,
                GpuOccupancyModel.ArchProfile archProfile,
                String recommendedTool,
                List<PassProfileRow> passes,
                List<PassProfileRow> topHotPasses,
                List<PmuRiskSignal> signals) {
            this(
                    hardware,
                    archProfile,
                    recommendedTool,
                    passes,
                    topHotPasses,
                    signals,
                    PipelineCompileConfig.EMPTY);
        }
    }

    private GpuMicroarchAdvisor() {}

    /**
     * Evaluates the current runtime snapshot and captured pipeline executable reports into a
     * structured profile.
     */
    public static ProfileSnapshot analyze(
            WebInspectorServer.MetricsSnapshot metrics, List<PipelineExecutableReport> reports) {
        return analyze(metrics, reports, PipelineCompileConfig.EMPTY);
    }

    /**
     * Evaluates the current runtime snapshot, captured pipeline executable reports, and compile
     * config into a structured profile.
     */
    public static ProfileSnapshot analyze(
            WebInspectorServer.MetricsSnapshot metrics,
            List<PipelineExecutableReport> reports,
            PipelineCompileConfig compileConfig) {
        HardwareSnapshot hw =
                (metrics != null && metrics.hardware() != null)
                        ? metrics.hardware()
                        : HardwareSnapshot.UNKNOWN;
        FrameTelemetryRecord latest = metrics != null ? metrics.latest() : null;
        GpuOccupancyModel.ArchProfile profile =
                GpuOccupancyModel.inferProfile(
                        hw.gpuName(), hw.vendorId(), hw.subgroupSize(), hw.maxSharedMemoryBytes());
        String tool = recommendProfilerTool(hw);

        List<PassProfileRow> rows = new ArrayList<>();
        Set<String> seenPasses = new HashSet<>();
        if (reports != null) {
            for (PipelineExecutableReport r : reports) {
                DriverIsaMetrics m = DriverIsaMetrics.fromReport(r);
                GpuOccupancyModel.OccupancyResult occ = m.computeOccupancy(profile);
                double ms = measuredPassMs(latest, m.passName());
                rows.add(new PassProfileRow(m.passName(), ms, m, occ));
                seenPasses.add(m.passName().toUpperCase(Locale.ROOT));
            }
        }

        List<PassProfileRow> hotCandidates = new ArrayList<>(rows);
        for (String timedPass : NON_ISA_TIMED_PASSES) {
            if (!seenPasses.contains(timedPass)) {
                double ms = measuredPassMs(latest, timedPass);
                if (Double.isFinite(ms) && ms > 0.0) {
                    hotCandidates.add(timestampOnlyRow(timedPass, ms));
                }
            }
        }

        List<PassProfileRow> hotPasses =
                hotCandidates.stream()
                        .filter(p -> Double.isFinite(p.gpuMs()) && p.gpuMs() > 0.0)
                        .sorted(Comparator.comparingDouble(PassProfileRow::gpuMs).reversed())
                        .limit(2)
                        .toList();

        List<PmuRiskSignal> signals = buildSignals(latest, hw, profile, rows, hotPasses);
        return new ProfileSnapshot(
                hw,
                profile,
                tool,
                List.copyOf(rows),
                List.copyOf(hotPasses),
                List.copyOf(signals),
                compileConfig != null ? compileConfig : PipelineCompileConfig.EMPTY);
    }

    /** Serializes the triage snapshot as JSON for {@code GET /api/gpu-profile}. */
    public static String toJson(
            WebInspectorServer.MetricsSnapshot metrics, List<PipelineExecutableReport> reports) {
        return toJson(metrics, reports, PipelineCompileConfig.EMPTY);
    }

    /**
     * Serializes the triage snapshot and effective compile config as JSON for {@code GET
     * /api/gpu-profile}.
     */
    public static String toJson(
            WebInspectorServer.MetricsSnapshot metrics,
            List<PipelineExecutableReport> reports,
            PipelineCompileConfig compileConfig) {
        ProfileSnapshot snap = analyze(metrics, reports, compileConfig);
        StringBuilder sb = new StringBuilder(2048);
        sb.append("{\"gpuName\":\"")
                .append(MetricsJsonSerializer.escapeJson(snap.hardware().gpuName()))
                .append('"');
        sb.append(",\"vendorId\":").append(snap.hardware().vendorId());
        sb.append(",\"archProfile\":\"")
                .append(MetricsJsonSerializer.escapeJson(snap.archProfile().id()))
                .append('"');
        sb.append(",\"archDisplayName\":\"")
                .append(MetricsJsonSerializer.escapeJson(snap.archProfile().displayName()))
                .append('"');
        sb.append(",\"recommendedTool\":\"")
                .append(MetricsJsonSerializer.escapeJson(snap.recommendedTool()))
                .append('"');
        sb.append(",\"passOrdinals\":");
        MetricsJsonSerializer.appendPassOrdinalsJson(sb);
        sb.append(",\"compileConfig\":");
        ShaderIsaStore.appendCompileConfigJson(sb, snap.compileConfig());

        sb.append(",\"topHotPasses\":[");
        for (int i = 0; i < snap.topHotPasses().size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            PassProfileRow hot = snap.topHotPasses().get(i);
            boolean timestampOnly = TIMESTAMP_ONLY_LIMITER.equals(hot.occupancy().limiter());
            sb.append("{\"passName\":\"")
                    .append(MetricsJsonSerializer.escapeJson(hot.passName()))
                    .append('"')
                    .append(",\"gpuMs\":")
                    .append(MetricsJsonSerializer.formatFloat(hot.gpuMs()))
                    .append(",\"vgprs\":")
                    .append(timestampOnly ? 0 : hot.isa().vgprs())
                    .append(",\"occupancyPct\":")
                    .append(
                            !timestampOnly && hot.occupancy().profile().modeled()
                                    ? MetricsJsonSerializer.formatFloat(
                                            hot.occupancy().occupancyPct())
                                    : "null")
                    .append(",\"limiter\":\"")
                    .append(MetricsJsonSerializer.escapeJson(hot.occupancy().limiter()))
                    .append('"')
                    .append(",\"recommendedCounters\":[");
            List<String> ctrs = countersForHotPass(snap.hardware(), hot.passName());
            for (int j = 0; j < ctrs.size(); j++) {
                if (j > 0) {
                    sb.append(',');
                }
                sb.append('"').append(MetricsJsonSerializer.escapeJson(ctrs.get(j))).append('"');
            }
            sb.append("]}");
        }
        sb.append("],\"archProfiles\":[");
        boolean firstArch = true;
        for (GpuOccupancyModel.ArchProfile ap : GpuOccupancyModel.ArchProfile.values()) {
            if (!ap.modeled()) {
                continue;
            }
            if (!firstArch) {
                sb.append(',');
            }
            firstArch = false;
            appendArchProfileJson(sb, ap);
        }
        sb.append("],\"signals\":[");
        for (int i = 0; i < snap.signals().size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            PmuRiskSignal sig = snap.signals().get(i);
            sb.append("{\"id\":\"")
                    .append(MetricsJsonSerializer.escapeJson(sig.id()))
                    .append('"')
                    .append(",\"category\":\"")
                    .append(MetricsJsonSerializer.escapeJson(sig.category()))
                    .append('"')
                    .append(",\"severity\":\"")
                    .append(MetricsJsonSerializer.escapeJson(sig.severity()))
                    .append('"')
                    .append(",\"summary\":\"")
                    .append(MetricsJsonSerializer.escapeJson(sig.summary()))
                    .append('"')
                    .append(",\"measuredValue\":\"")
                    .append(MetricsJsonSerializer.escapeJson(sig.measuredValue()))
                    .append('"')
                    .append(",\"targetPass\":\"")
                    .append(MetricsJsonSerializer.escapeJson(sig.targetPass()))
                    .append('"')
                    .append(",\"pmuCounters\":[");
            for (int j = 0; j < sig.pmuCounters().size(); j++) {
                if (j > 0) {
                    sb.append(',');
                }
                sb.append('"')
                        .append(MetricsJsonSerializer.escapeJson(sig.pmuCounters().get(j)))
                        .append('"');
            }
            sb.append("]}");
        }
        sb.append("]}");
        return sb.toString();
    }

    /**
     * Formats an actionable Markdown PMU capture checklist for {@code GET
     * /api/gpu-profile?format=markdown}.
     */
    public static String toMarkdownReport(
            WebInspectorServer.MetricsSnapshot metrics, List<PipelineExecutableReport> reports) {
        return toMarkdownReport(metrics, reports, PipelineCompileConfig.EMPTY);
    }

    /** Formats an actionable Markdown PMU capture checklist including effective compile config. */
    public static String toMarkdownReport(
            WebInspectorServer.MetricsSnapshot metrics,
            List<PipelineExecutableReport> reports,
            PipelineCompileConfig compileConfig) {
        ProfileSnapshot snap = analyze(metrics, reports, compileConfig);
        PipelineCompileConfig cfg = snap.compileConfig();
        StringBuilder md = new StringBuilder(2048);
        md.append("# VoxelC Runtime GPU Microarchitecture & PMU Triage Report\n\n");
        md.append("- **GPU**: `")
                .append(snap.hardware().gpuName())
                .append("` (Inferred Profile: `")
                .append(snap.archProfile().id())
                .append("`)\n");
        md.append("- **Compile Config**: `BackendProfile=")
                .append(cfg.backendProfile())
                .append("`, `compileMacros=")
                .append(new TreeMap<>(cfg.compileMacros()))
                .append("`, `specConstants=")
                .append(new TreeMap<>(cfg.specConstants()))
                .append("`\n");
        md.append("- **Recommended Capture Tool**: ").append(snap.recommendedTool()).append('\n');
        md.append("- **Captured Pipelines**: ").append(snap.passes().size()).append("\n\n");

        if (!snap.topHotPasses().isEmpty()) {
            md.append("## Top-2 Hottest Passes & Recommended PMU Counters\n\n");
            for (PassProfileRow hot : snap.topHotPasses()) {
                boolean timestampOnly = TIMESTAMP_ONLY_LIMITER.equals(hot.occupancy().limiter());
                String occText =
                        timestampOnly ? TIMESTAMP_ONLY_LIMITER : hot.occupancy().formatCompact();
                md.append(
                        String.format(
                                Locale.ROOT,
                                "- **`%s`** (%.3f ms, VGPR=%d, SGPR=%s, LDS=%d B, Occ=%s)\n",
                                hot.passName(),
                                hot.gpuMs(),
                                timestampOnly ? 0 : hot.isa().vgprs(),
                                (!timestampOnly && hot.isa().sgprs() > 0)
                                        ? Integer.toString(hot.isa().sgprs())
                                        : "-",
                                timestampOnly ? 0L : hot.isa().sharedMemoryBytes(),
                                occText));
                md.append("  - Counters: `")
                        .append(
                                String.join(
                                        "`, `",
                                        countersForHotPass(snap.hardware(), hot.passName())))
                        .append("`\n");
            }
            md.append(
                    "\n> Note: `RASTER_LARRABEE_CUTOUT` shares hardware timestamp query `Pass.RASTER_LARRABEE` (Phase 1) / `Pass.PHASE2` (Phase 2); `HIZ_BUILD_PASS_A` and `HIZ_BUILD_PASS_B` share `Pass.HIZ_BUILD`.\n\n");
        }

        md.append("## Dynamic PMU Risk Signals\n\n");
        md.append("| Severity | Category | Signal | Measured | Target Pass | Capture Counters |\n");
        md.append("| :---: | :--- | :--- | :--- | :--- | :--- |\n");
        for (PmuRiskSignal sig : snap.signals()) {
            md.append("| `")
                    .append(sig.severity())
                    .append("` | `")
                    .append(sig.category())
                    .append("` | ")
                    .append(sig.summary())
                    .append(" | `")
                    .append(sig.measuredValue())
                    .append('`')
                    .append(" | `")
                    .append(sig.targetPass())
                    .append('`')
                    .append(" | `")
                    .append(String.join("`, `", sig.pmuCounters()))
                    .append("` |\n");
        }
        md.append('\n');
        return md.toString();
    }

    private static List<PmuRiskSignal> buildSignals(
            FrameTelemetryRecord latest,
            HardwareSnapshot hw,
            GpuOccupancyModel.ArchProfile profile,
            List<PassProfileRow> rows,
            List<PassProfileRow> hotPasses) {
        List<PmuRiskSignal> list = new ArrayList<>();
        boolean isAmd = isAmdVendor(hw);
        String hottestPass =
                hotPasses.isEmpty() ? "RASTER_LARRABEE" : hotPasses.getFirst().passName();
        long maxLds = rows.stream().mapToLong(r -> r.isa().sharedMemoryBytes()).max().orElse(0L);

        if (latest != null && latest.viewMode().isEnabled()) {
            list.add(buildTileSkewSignal(latest, isAmd));
            list.add(buildDivergenceSignal(latest, isAmd));
            list.add(buildLdsSignal(latest, maxLds, isAmd));
            list.add(buildCoalescingSignal(latest, isAmd));
            list.add(buildSyncBubbleSignal(latest, hottestPass, isAmd));
        }
        list.add(buildIsaPressureSignal(profile, rows, hottestPass, isAmd));
        return list;
    }

    private static PmuRiskSignal buildTileSkewSignal(FrameTelemetryRecord latest, boolean isAmd) {
        long maxTile = Integer.toUnsignedLong(latest.diagnosticCounter(5));
        long activeTiles = Integer.toUnsignedLong(latest.diagnosticCounter(6));
        long totalTileQuads = Integer.toUnsignedLong(latest.diagnosticCounter(7));
        long splitTiles = Integer.toUnsignedLong(latest.diagnosticCounter(12));
        double avgTile = activeTiles > 0 ? (double) totalTileQuads / activeTiles : 0.0;
        double skew = avgTile > 0.5 ? maxTile / avgTile : 0.0;
        String sev = (skew > 6.0 || maxTile > 512) ? "WARN" : "OK";
        List<String> ctrs =
                isAmd
                        ? List.of("SQ_WAIT_ANY", "SQ_INSTS_VALU", "Barrier Latency (RGP)")
                        : List.of(
                                "smsp__warp_issue_stalled_barrier_per_warp_active",
                                "smsp__warp_issue_stalled_long_scoreboard_per_warp_active");
        return new PmuRiskSignal(
                "tile_skew_barrier",
                "BARRIER_STALL",
                sev,
                "Tile quad skew / group-barrier tail-wave wait risk",
                String.format(
                        Locale.ROOT,
                        "skew=%.1fx (max=%d, avg=%.1f, split=%d)",
                        skew,
                        maxTile,
                        avgTile,
                        splitTiles),
                "RASTER_LARRABEE",
                ctrs);
    }

    private static PmuRiskSignal buildDivergenceSignal(FrameTelemetryRecord latest, boolean isAmd) {
        long earlyZ = Integer.toUnsignedLong(latest.diagnosticCounter(14));
        long cutoutHits = Integer.toUnsignedLong(latest.diagnosticCounter(13));
        String acceptVal = "unmeasured";
        String divSev = "OK";
        if (latest.rasterCountersAvailable()) {
            long tested = Integer.toUnsignedLong(latest.diagnosticCounter(18));
            long accepted = Integer.toUnsignedLong(latest.diagnosticCounter(19));
            double pct = tested > 0 ? (accepted * 100.0) / tested : 100.0;
            acceptVal =
                    String.format(
                            Locale.ROOT,
                            "subblock=%.1f%%, cutout=%d, earlyZ=%d",
                            pct,
                            cutoutHits,
                            earlyZ);
            if (tested > 1000 && pct < 35.0) {
                divSev = "WARN";
            }
        }
        String target = cutoutHits > 0 ? "RASTER_LARRABEE_CUTOUT" : "RASTER_LARRABEE";
        List<String> ctrs =
                isAmd
                        ? List.of(
                                "SQ_ACTIVE_INST_VALU",
                                "TA_FLAT_READ_WAVEFRONTS",
                                "TCP_TCC_READ_REQ_sum")
                        : List.of(
                                "smsp__thread_inst_executed_per_inst_executed",
                                "smsp__inst_executed_pipe_xu");
        return new PmuRiskSignal(
                "subblock_divergence",
                "BRANCH_DIVERGENCE",
                divSev,
                "Warp execution mask efficiency & cutout alpha divergence",
                acceptVal,
                target,
                ctrs);
    }

    private static PmuRiskSignal buildLdsSignal(
            FrameTelemetryRecord latest, long maxLds, boolean isAmd) {
        long activeTiles = Integer.toUnsignedLong(latest.diagnosticCounter(6));
        long splitTiles = Integer.toUnsignedLong(latest.diagnosticCounter(12));
        long ldsDepthWrites =
                latest.rasterCountersAvailable()
                        ? Integer.toUnsignedLong(latest.diagnosticCounter(17))
                        : 0L;
        double writesPerTile = activeTiles > 0 ? (double) ldsDepthWrites / activeTiles : 0.0;
        double writesPerPixel = writesPerTile / 1024.0;
        String sev =
                (writesPerTile > 3072.0 || (splitTiles > 0 && writesPerTile > 2048.0))
                        ? "WARN"
                        : "OK";
        String target = "RASTER_LARRABEE";
        List<String> ctrs =
                isAmd
                        ? List.of("SQ_LDS_BANK_CONFLICT", "SQ_LDS_ADDR_CONFLICT")
                        : List.of(
                                "l1tex__data_bank_conflicts_pipe_lsu_mem_shared",
                                "smsp__warp_issue_stalled_mio_throttle");
        return new PmuRiskSignal(
                "lds_bank_conflict",
                "LDS_BANK_CONFLICT",
                sev,
                "LDS depth-write overdraw & bank-conflict pressure (2x2 checkerboard SoA)",
                String.format(
                        Locale.ROOT,
                        "%.1f writes/tile (%.2f/px), split=%d, maxLDS=%d B",
                        writesPerTile,
                        writesPerPixel,
                        splitTiles,
                        maxLds),
                target,
                ctrs);
    }

    private static PmuRiskSignal buildCoalescingSignal(FrameTelemetryRecord latest, boolean isAmd) {
        double bwGbps = BandwidthEstimator.estimate(latest).gbps();
        double gpuTotal = Double.isFinite(latest.gpuTotalMs()) ? latest.gpuTotalMs() : 0.0;
        double blitVoxelMs = positiveOrZero(measuredPassMs(latest, "BLIT_VOXEL"));
        double blitGeneralMs = positiveOrZero(measuredPassMs(latest, "BLIT_GENERAL"));
        double blitMs = blitVoxelMs + blitGeneralMs;
        double blitShare = gpuTotal > 0.01 ? (blitMs * 100.0) / gpuTotal : 0.0;
        String targetPass = blitGeneralMs > blitVoxelMs ? "BLIT_GENERAL" : "BLIT_VOXEL";
        List<String> ctrs =
                isAmd
                        ? List.of("TCP_TOTAL_CACHE_ACCESSES_sum", "TCC_HIT_sum", "TCC_MISS_sum")
                        : List.of(
                                "l1tex__t_sector_hit_rate",
                                "lts__t_sector_hit_rate",
                                "smsp__sass_average_data_bytes_per_sector_mem_global_op_ld");
        return new PmuRiskSignal(
                "coalescing_cache",
                "MEMORY_COALESCING_CACHE",
                blitShare > 55.0 ? "WARN" : "OK",
                "Blit/LightGrid memory coalescing & L1/L2 sector hit rate",
                String.format(
                        Locale.ROOT,
                        "est>=%.1f GB/s (lower-bound), blit=%.1f%% of GPU",
                        bwGbps,
                        blitShare),
                targetPass,
                ctrs);
    }

    private static PmuRiskSignal buildSyncBubbleSignal(
            FrameTelemetryRecord latest, String hottestPass, boolean isAmd) {
        double gpuSpan = Double.isFinite(latest.gpuSpanMs()) ? latest.gpuSpanMs() : 0.0;
        double unattr =
                (gpuSpan > 0.01 && Double.isFinite(latest.gpuTotalMs()))
                        ? Math.max(0.0, gpuSpan - latest.gpuTotalMs())
                        : 0.0;
        double unattrPct = gpuSpan > 0.01 ? (unattr * 100.0) / gpuSpan : 0.0;
        List<String> ctrs =
                isAmd
                        ? List.of("Command Processor / Barrier Timeline (RGP)")
                        : List.of("Vulkan Timeline / Semaphore Sync Stalls (Nsight GPU Trace)");
        return new PmuRiskSignal(
                "sync2_bubble",
                "PIPELINE_BUBBLE",
                unattrPct > 25.0 ? "WARN" : "OK",
                "Sync2 barrier drain & indirect-dispatch GPU idle gap",
                String.format(Locale.ROOT, "%.3f ms unattr (%.1f%% of span)", unattr, unattrPct),
                hottestPass,
                ctrs);
    }

    private static void appendArchProfileJson(StringBuilder sb, GpuOccupancyModel.ArchProfile ap) {
        sb.append("{\"id\":\"")
                .append(MetricsJsonSerializer.escapeJson(ap.id()))
                .append('"')
                .append(",\"displayName\":\"")
                .append(MetricsJsonSerializer.escapeJson(ap.displayName()))
                .append('"')
                .append(",\"vendor\":\"")
                .append(MetricsJsonSerializer.escapeJson(ap.vendor()))
                .append('"')
                .append(",\"wave\":")
                .append(ap.waveSize())
                .append(",\"maxW\":")
                .append(ap.maxWarpsPerCu())
                .append(",\"maxB\":")
                .append(ap.maxBlocksPerCu())
                .append(",\"regF\":")
                .append(ap.regFilePerCu())
                .append(",\"subP\":")
                .append(ap.subPartitions())
                .append(",\"rUnit\":")
                .append(ap.regAllocUnit())
                .append(",\"vSimd\":")
                .append(ap.vgprsPerSimd())
                .append(",\"vUnit\":")
                .append(ap.vgprAllocUnit())
                .append(",\"simds\":")
                .append(ap.simdsPerCu())
                .append(",\"ldsMax\":")
                .append(ap.maxSharedBytesPerCu())
                .append(",\"ldsU\":")
                .append(ap.sharedAllocUnit())
                .append(",\"hasSgpr\":")
                .append(ap.hasSgpr())
                .append(",\"sSimd\":")
                .append(ap.sgprsPerSimd())
                .append(",\"sUnit\":")
                .append(ap.sgprAllocUnit())
                .append(",\"sCap\":")
                .append(ap.sgprArchCap())
                .append(",\"isIntelXe\":")
                .append(ap.isIntelXe())
                .append('}');
    }

    private static PmuRiskSignal buildIsaPressureSignal(
            GpuOccupancyModel.ArchProfile profile,
            List<PassProfileRow> rows,
            String hottestPass,
            boolean isAmd) {
        List<String> lmemPasses = new ArrayList<>();
        List<String> lowOccPasses = new ArrayList<>();
        String isaSev = "OK";
        for (PassProfileRow row : rows) {
            DriverIsaMetrics m = row.isa();
            if (m.hasSpillOrScratchViolation(profile) || m.hasSgprHardViolation(profile)) {
                isaSev = "CRIT";
                lmemPasses.add(m.passName() + "(regressed)");
            } else {
                if (m.hasSgprSoftWarning(profile) && "OK".equals(isaSev)) {
                    isaSev = "WARN";
                }
                if (m.hasAnyLocalMemory()) {
                    lmemPasses.add(
                            m.passName()
                                    + "("
                                    + (m.localMemoryBytes() + m.explicitSpillBytes())
                                    + "B<=base)");
                }
            }
            if (row.occupancy().profile().modeled()
                    && Double.isFinite(row.occupancy().occupancyPct())
                    && row.occupancy().occupancyPct() > 0.0
                    && row.occupancy().occupancyPct() < 50.0) {
                lowOccPasses.add(
                        String.format(
                                Locale.ROOT,
                                "%s=%.0f%%(%s)",
                                m.passName(),
                                row.occupancy().occupancyPct(),
                                row.occupancy().limiter()));
            }
        }
        String occText =
                profile.modeled()
                        ? (lowOccPasses.isEmpty() ? "none" : String.join(", ", lowOccPasses))
                        : "unmodeled";
        String target =
                lowOccPasses.isEmpty() ? hottestPass : lowOccPasses.getFirst().split("=")[0];
        List<String> ctrs =
                isAmd
                        ? List.of(
                                "SQ_WAVES",
                                "SPI_CS_NUM_THREADGROUPS",
                                "ISA Scratch/VGPR/SGPR Audit")
                        : List.of(
                                "l1tex__t_sectors_pipe_lsu_mem_local",
                                "sm__warps_active.avg.pct_of_peak_sustained_active");
        return new PmuRiskSignal(
                "driver_isa_pressure",
                "OCCUPANCY_CLIFF",
                isaSev,
                "Driver local-memory scratch arrays, SGPR pressure & occupancy cliffs (<50%)",
                "lmem="
                        + (lmemPasses.isEmpty() ? "0B" : String.join(", ", lmemPasses))
                        + " | occ<50%: "
                        + occText,
                target,
                ctrs);
    }

    private static List<String> countersForHotPass(HardwareSnapshot hw, String passName) {
        boolean isAmd = isAmdVendor(hw);
        String upper = passName.toUpperCase(Locale.ROOT);
        if (upper.contains("BLIT")
                || upper.contains("SKY")
                || upper.contains("RESOLVE")
                || upper.contains("TRANSFER")
                || upper.contains("SEED")
                || upper.contains("CLASSIFY")) {
            return isAmd
                    ? List.of(
                            "TCC_HIT_sum",
                            "TCP_TOTAL_CACHE_ACCESSES_sum",
                            "SQ_INSTS_TEX",
                            "SQ_WAVES")
                    : List.of(
                            "l1tex__t_sector_hit_rate",
                            "lts__t_sector_hit_rate",
                            "smsp__inst_executed_pipe_xu",
                            "sm__warps_active.avg.pct_of_peak_sustained_active");
        }
        if (upper.contains("HIZ")) {
            return isAmd
                    ? List.of("SQ_LDS_BANK_CONFLICT", "SQ_WAIT_ANY", "SQ_WAVES")
                    : List.of(
                            "l1tex__data_bank_conflicts_pipe_lsu_mem_shared",
                            "smsp__warp_issue_stalled_barrier_per_warp_active");
        }
        return isAmd
                ? List.of(
                        "SQ_WAIT_ANY",
                        "SQ_LDS_BANK_CONFLICT",
                        "TA_FLAT_READ_WAVEFRONTS",
                        "SQ_WAVES")
                : List.of(
                        "smsp__warp_issue_stalled_barrier_per_warp_active",
                        "smsp__thread_inst_executed_per_inst_executed",
                        "l1tex__data_bank_conflicts_pipe_lsu_mem_shared",
                        "l1tex__t_sectors_pipe_lsu_mem_local");
    }

    private static String recommendProfilerTool(HardwareSnapshot hw) {
        if (hw.vendorId() == 0x10DE || containsIgnoreCase(hw.gpuName(), "nvidia")) {
            return "NVIDIA Nsight Graphics (GPU Trace / Range Profiler)";
        }
        if (hw.vendorId() == 0x1002
                || containsIgnoreCase(hw.gpuName(), "amd")
                || containsIgnoreCase(hw.gpuName(), "radeon")) {
            return "AMD Radeon GPU Profiler (RGP) + RGA";
        }
        if (hw.vendorId() == 0x8086 || containsIgnoreCase(hw.gpuName(), "intel")) {
            return "Intel Graphics Performance Analyzers (GPA) / RenderDoc";
        }
        return "RenderDoc / Vendor GPU Profiler";
    }

    private static boolean isAmdVendor(HardwareSnapshot hw) {
        return hw.vendorId() == 0x1002
                || containsIgnoreCase(hw.gpuName(), "amd")
                || containsIgnoreCase(hw.gpuName(), "radeon")
                || containsIgnoreCase(hw.gpuName(), "radv");
    }

    private static boolean containsIgnoreCase(String s, String needle) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static PassProfileRow timestampOnlyRow(String passName, double gpuMs) {
        DriverIsaMetrics emptyIsa =
                new DriverIsaMetrics(passName, 0, 0, 0, 0, 0L, 0L, 0L, 0L, false, 0L, 0L);
        GpuOccupancyModel.OccupancyResult tsOnlyOcc =
                new GpuOccupancyModel.OccupancyResult(
                        GpuOccupancyModel.ArchProfile.UNMODELED,
                        0,
                        0,
                        0,
                        Double.NaN,
                        TIMESTAMP_ONLY_LIMITER,
                        0,
                        0,
                        0,
                        0,
                        0);
        return new PassProfileRow(passName, gpuMs, emptyIsa, tsOnlyOcc);
    }

    private static double measuredPassMs(FrameTelemetryRecord latest, String passName) {
        if (latest == null || !latest.viewMode().isEnabled()) {
            return Double.NaN;
        }
        Integer ord = PASS_TIMING_ORDINAL.get(passName.toUpperCase(Locale.ROOT));
        if (ord == null || !latest.isPassMeasured(ord)) {
            return Double.NaN;
        }
        return latest.passTimingMs(ord);
    }

    private static double positiveOrZero(double val) {
        return Double.isFinite(val) && val > 0.0 ? val : 0.0;
    }
}
