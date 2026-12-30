import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Honest 3-state single source of truth for moving-world Lane-4 {@code e2a-live} percentile math,
 * raw {@code frames.csv} / {@code env.json} persistence and full recomputation, hot-pass ISA
 * filtering, verdict evaluation ({@link VerdictState}), JSON serialization, and tamper-resistant
 * {@code verify-verdict} validation.
 *
 * <p>All gate thresholds are sourced strictly from {@link E2aGateThresholds} (guarded in CI by
 * {@code [GATE-EDIT]}). Zero GC-pause subtraction or 45-FPS warning-pass waivers exist here.
 */
public final class E2aLiveEvaluator {

    private static final Pattern PASS_VGPR_PATTERN =
            Pattern.compile(
                    "\"passName\"\\s*:\\s*\"([^\"]+)\".*?\"vgprs\"\\s*:\\s*(\\d+)", Pattern.DOTALL);
    private static final String FRAMES_CSV_HEADER =
            "segment,frameIndex,frameIntervalMs,rtVoxelCMs,stwGcPauseMs";

    private E2aLiveEvaluator() {}

    /** Honest 3-state Lane-4 verdict outcome; only {@link #PASS} sets {@code passed=true}. */
    public enum VerdictState {
        PASS(0),
        FAIL(1),
        INCONCLUSIVE_HOST_NOISE(2);

        private final int exitCode;

        VerdictState(int exitCode) {
            this.exitCode = exitCode;
        }

        public int exitCode() {
            return exitCode;
        }
    }

    /** Hard pass/fail thresholds for Lane-4 VVL-free {@code e2a-live} sign-off. */
    public record Thresholds(
            double minOnePercentLowFps,
            double minHostNoiseOnePercentLowFps,
            double maxRtVoxelCP99Ms,
            double spikeThresholdMs,
            int maxRawSpikesOver50Ms,
            double voxelcSpikeAttributionRtMs,
            int maxVoxelCAttributedSpikesOver50Ms,
            int maxDroppedFrameCount,
            double maxGcAllocMBps,
            double maxVclodWriteAmp,
            double maxExitFlushMs,
            double maxVramUsedMiB,
            int minSampleCount,
            int minSignoffFlightSeconds,
            int maxHorizonHoleCount,
            int maxVvlErrors,
            int maxHotVgpr,
            long maxLocalMemBytes) {
        /** Canonical Lane-4 thresholds sourced strictly from {@link E2aGateThresholds}. */
        public static final Thresholds DEFAULT =
                new Thresholds(
                        E2aGateThresholds.MIN_RAW_ONE_PERCENT_LOW_FPS,
                        E2aGateThresholds.INCONCLUSIVE_HOST_NOISE_FLOOR_FPS,
                        E2aGateThresholds.MAX_RT_VOXELC_P99_MS,
                        E2aGateThresholds.SPIKE_THRESHOLD_MS,
                        E2aGateThresholds.MAX_RAW_SPIKES_OVER_50_MS,
                        E2aGateThresholds.VOXELC_SPIKE_ATTRIBUTION_RT_MS,
                        E2aGateThresholds.MAX_VOXELC_ATTRIBUTED_SPIKES_OVER_50_MS,
                        E2aGateThresholds.MAX_DROPPED_FRAME_COUNT,
                        E2aGateThresholds.MAX_GC_ALLOC_MB_PER_SEC,
                        E2aGateThresholds.MAX_VCLOD_WRITE_AMP,
                        E2aGateThresholds.MAX_EXIT_FLUSH_MS,
                        E2aGateThresholds.MAX_VRAM_8GB_MIB,
                        E2aGateThresholds.MIN_SAMPLE_COUNT,
                        E2aGateThresholds.MIN_SIGNOFF_FLIGHT_SECONDS,
                        E2aGateThresholds.MAX_HORIZON_HOLE_COUNT,
                        E2aGateThresholds.MAX_VVL_ERRORS,
                        E2aGateThresholds.MAX_HOT_VGPR,
                        E2aGateThresholds.MAX_LOCAL_MEM_BYTES);

        /**
         * Maximum transient {@code LOD} ring mismatch slots tolerated while actively flying at
         * {@code >= 90 m/s}.
         */
        public static final int MAX_FAST_FLIGHT_FWD_RING_MIS =
                E2aGateThresholds.MAX_FAST_FLIGHT_FWD_RING_MIS;
    }

    /** Single persisted raw frame sample row from {@code frames.csv}. */
    public record FrameRow(
            String segment,
            long frameIndex,
            double frameIntervalMs,
            double rtVoxelCMs,
            double stwGcPauseMs) {
        public FrameRow {
            segment = (segment == null || segment.isBlank()) ? "seg1" : segment.trim();
        }
    }

    /** Recomputed raw frame statistics derived directly from persisted {@code frames.csv}. */
    public record RawFrameStats(
            int sampleCount,
            int droppedFrameCount,
            double onePercentLowFps,
            double pointOnePercentLowFps,
            int frameSpikesOver50Ms,
            int voxelcAttributedSpikesOver50Ms,
            int stwGcCoincidentSpikesOver50Ms,
            double rtVoxelCP99Ms,
            double rtVoxelCMaxMs) {}

    /**
     * Post-FPS high-speed flight ({@code 90 m/s}) + immediate {@code 180°} turnaround visual &amp;
     * ring audit metrics (Leg D), executed after Seg 1/2 FPS sampling so GPU readbacks never
     * perturb {@code onePercentLowFps} or {@code rtVoxelCP99Ms}.
     */
    public record FastFlightAudit(
            boolean executed,
            double speedMps,
            int durationSeconds,
            int peakMidFlightPendingNear,
            int peakMidFlightOverdueLod1,
            int fwdHolePx,
            int fwdSeamMoatPx,
            int fwdRingMis,
            int fwdMissingCols,
            int turnaroundHolePx,
            int turnaroundSeamMoatPx,
            int turnaroundRingMis,
            int turnaroundMissingCols,
            int turnaroundStaleLod0,
            int settledHolePx,
            int settledSeamMoatPx,
            int settledRingMis,
            int settledMissingCols,
            int settledStaleLod0,
            int sentinelMaterialSlotCount,
            int sentinelMaterialQuadCount) {
        public static final FastFlightAudit SKIPPED =
                new FastFlightAudit(
                        false, 0.0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

        /**
         * Backwards-compatible 19-arg constructor defaulting {@code sentinelMaterialSlotCount} and
         * {@code sentinelMaterialQuadCount} to {@code 0}.
         */
        public FastFlightAudit(
                boolean executed,
                double speedMps,
                int durationSeconds,
                int peakMidFlightPendingNear,
                int peakMidFlightOverdueLod1,
                int fwdHolePx,
                int fwdSeamMoatPx,
                int fwdRingMis,
                int fwdMissingCols,
                int turnaroundHolePx,
                int turnaroundSeamMoatPx,
                int turnaroundRingMis,
                int turnaroundMissingCols,
                int turnaroundStaleLod0,
                int settledHolePx,
                int settledSeamMoatPx,
                int settledRingMis,
                int settledMissingCols,
                int settledStaleLod0) {
            this(
                    executed,
                    speedMps,
                    durationSeconds,
                    peakMidFlightPendingNear,
                    peakMidFlightOverdueLod1,
                    fwdHolePx,
                    fwdSeamMoatPx,
                    fwdRingMis,
                    fwdMissingCols,
                    turnaroundHolePx,
                    turnaroundSeamMoatPx,
                    turnaroundRingMis,
                    turnaroundMissingCols,
                    turnaroundStaleLod0,
                    settledHolePx,
                    settledSeamMoatPx,
                    settledRingMis,
                    settledMissingCols,
                    settledStaleLod0,
                    0,
                    0);
        }

        public String toJson() {
            return "{\"executed\":"
                    + executed
                    + ",\"speedMps\":"
                    + fmt(speedMps)
                    + ",\"durationSeconds\":"
                    + durationSeconds
                    + ",\"peakMidFlightPendingNear\":"
                    + peakMidFlightPendingNear
                    + ",\"peakMidFlightOverdueLod1\":"
                    + peakMidFlightOverdueLod1
                    + ",\"fwdHolePx\":"
                    + fwdHolePx
                    + ",\"fwdSeamMoatPx\":"
                    + fwdSeamMoatPx
                    + ",\"fwdRingMis\":"
                    + fwdRingMis
                    + ",\"fwdMissingCols\":"
                    + fwdMissingCols
                    + ",\"turnaroundHolePx\":"
                    + turnaroundHolePx
                    + ",\"turnaroundSeamMoatPx\":"
                    + turnaroundSeamMoatPx
                    + ",\"turnaroundRingMis\":"
                    + turnaroundRingMis
                    + ",\"turnaroundMissingCols\":"
                    + turnaroundMissingCols
                    + ",\"turnaroundStaleLod0\":"
                    + turnaroundStaleLod0
                    + ",\"settledHolePx\":"
                    + settledHolePx
                    + ",\"settledSeamMoatPx\":"
                    + settledSeamMoatPx
                    + ",\"settledRingMis\":"
                    + settledRingMis
                    + ",\"settledMissingCols\":"
                    + settledMissingCols
                    + ",\"settledStaleLod0\":"
                    + settledStaleLod0
                    + ",\"sentinelMaterialSlotCount\":"
                    + sentinelMaterialSlotCount
                    + ",\"sentinelMaterialQuadCount\":"
                    + sentinelMaterialQuadCount
                    + "}";
        }

        static FastFlightAudit fromMap(Map<String, Object> m) {
            if (m == null || m.isEmpty() || !jsonBool(m, "executed", false)) {
                return SKIPPED;
            }
            return new FastFlightAudit(
                    true,
                    CliSupport.jsonDouble(m, "speedMps", 0.0),
                    CliSupport.jsonInt(m, "durationSeconds", 0),
                    CliSupport.jsonInt(m, "peakMidFlightPendingNear", 0),
                    CliSupport.jsonInt(m, "peakMidFlightOverdueLod1", 0),
                    CliSupport.jsonInt(m, "fwdHolePx", 0),
                    CliSupport.jsonInt(m, "fwdSeamMoatPx", 0),
                    CliSupport.jsonInt(m, "fwdRingMis", 0),
                    CliSupport.jsonInt(m, "fwdMissingCols", 0),
                    CliSupport.jsonInt(m, "turnaroundHolePx", 0),
                    CliSupport.jsonInt(m, "turnaroundSeamMoatPx", 0),
                    CliSupport.jsonInt(m, "turnaroundRingMis", 0),
                    CliSupport.jsonInt(m, "turnaroundMissingCols", 0),
                    CliSupport.jsonInt(m, "turnaroundStaleLod0", 0),
                    CliSupport.jsonInt(m, "settledHolePx", 0),
                    CliSupport.jsonInt(m, "settledSeamMoatPx", 0),
                    CliSupport.jsonInt(m, "settledRingMis", 0),
                    CliSupport.jsonInt(m, "settledMissingCols", 0),
                    CliSupport.jsonInt(m, "settledStaleLod0", 0),
                    CliSupport.jsonInt(m, "sentinelMaterialSlotCount", 0),
                    CliSupport.jsonInt(m, "sentinelMaterialQuadCount", 0));
        }
    }

    /** Post-flush offline {@code .vclod5} disk audit gate telemetry ({@code FR-6}). */
    public record OfflineCacheAudit(
            boolean executed,
            String cacheDir,
            int staleEpochCount,
            int verticalStrataBreakCount,
            int crossLodWaterElevationStepCount,
            int rollupOrphanCount,
            int zeroLightSurfaceCount,
            long durationMs,
            List<String> sampleDefects,
            String auditError,
            int sentinelMaterialQuadCount) {
        public static final OfflineCacheAudit SKIPPED =
                new OfflineCacheAudit(false, "", 0, 0, 0, 0, 0, 0L, List.of(), "", 0);

        public OfflineCacheAudit(
                boolean executed,
                String cacheDir,
                int staleEpochCount,
                int verticalStrataBreakCount,
                int crossLodWaterElevationStepCount,
                int rollupOrphanCount,
                int zeroLightSurfaceCount,
                long durationMs,
                List<String> sampleDefects) {
            this(
                    executed,
                    cacheDir,
                    staleEpochCount,
                    verticalStrataBreakCount,
                    crossLodWaterElevationStepCount,
                    rollupOrphanCount,
                    zeroLightSurfaceCount,
                    durationMs,
                    sampleDefects,
                    "",
                    0);
        }

        public OfflineCacheAudit(
                boolean executed,
                String cacheDir,
                int staleEpochCount,
                int verticalStrataBreakCount,
                int crossLodWaterElevationStepCount,
                int rollupOrphanCount,
                int zeroLightSurfaceCount,
                long durationMs,
                List<String> sampleDefects,
                String auditError) {
            this(
                    executed,
                    cacheDir,
                    staleEpochCount,
                    verticalStrataBreakCount,
                    crossLodWaterElevationStepCount,
                    rollupOrphanCount,
                    zeroLightSurfaceCount,
                    durationMs,
                    sampleDefects,
                    auditError,
                    0);
        }

        public static OfflineCacheAudit failed(String cacheDir, String error) {
            String msg = (error == null || error.isBlank()) ? "offline_audit_failed" : error.trim();
            return new OfflineCacheAudit(true, cacheDir, 0, 0, 0, 0, 0, 0L, List.of(), msg, 0);
        }

        public OfflineCacheAudit {
            cacheDir = cacheDir == null ? "" : cacheDir;
            sampleDefects = sampleDefects == null ? List.of() : List.copyOf(sampleDefects);
            auditError = auditError == null ? "" : auditError;
        }

        public String toJson() {
            StringBuilder samples = new StringBuilder("[");
            for (int i = 0; i < sampleDefects.size(); i++) {
                if (i > 0) {
                    samples.append(',');
                }
                samples.append(quote(sampleDefects.get(i)));
            }
            samples.append(']');
            return "{\"executed\":"
                    + executed
                    + ",\"cacheDir\":"
                    + quote(cacheDir)
                    + ",\"staleEpochCount\":"
                    + staleEpochCount
                    + ",\"verticalStrataBreakCount\":"
                    + verticalStrataBreakCount
                    + ",\"crossLodWaterElevationStepCount\":"
                    + crossLodWaterElevationStepCount
                    + ",\"rollupOrphanCount\":"
                    + rollupOrphanCount
                    + ",\"zeroLightSurfaceCount\":"
                    + zeroLightSurfaceCount
                    + ",\"durationMs\":"
                    + durationMs
                    + ",\"sampleDefects\":"
                    + samples
                    + ",\"auditError\":"
                    + quote(auditError)
                    + ",\"sentinelMaterialQuadCount\":"
                    + sentinelMaterialQuadCount
                    + "}";
        }

        static OfflineCacheAudit fromMap(Map<String, Object> m) {
            if (m == null || m.isEmpty() || !jsonBool(m, "executed", false)) {
                return SKIPPED;
            }
            List<String> defects = new ArrayList<>();
            for (Object item : CliSupport.jsonList(m, "sampleDefects")) {
                if (item != null) {
                    defects.add(String.valueOf(item));
                }
            }
            return new OfflineCacheAudit(
                    true,
                    CliSupport.jsonStr(m, "cacheDir", ""),
                    CliSupport.jsonInt(m, "staleEpochCount", 0),
                    CliSupport.jsonInt(m, "verticalStrataBreakCount", 0),
                    CliSupport.jsonInt(m, "crossLodWaterElevationStepCount", 0),
                    CliSupport.jsonInt(m, "rollupOrphanCount", 0),
                    CliSupport.jsonInt(m, "zeroLightSurfaceCount", 0),
                    CliSupport.jsonLong(m, "durationMs", 0L),
                    defects,
                    CliSupport.jsonStr(m, "auditError", ""),
                    CliSupport.jsonInt(m, "sentinelMaterialQuadCount", 0));
        }
    }

    /**
     * Collected moving-world {@code e2a-live} telemetry, environment fingerprint &amp; raw gate
     * inputs.
     */
    public record LiveMetrics(
            String nonce,
            long pid,
            String gitHead,
            String dirtyDiffSha,
            boolean perfCompatEnabled,
            String flightMode,
            int flightSeconds,
            boolean keepRunning,
            boolean signoffEligible,
            boolean vvlEnabled,
            boolean debugAllocatorEnabled,
            boolean perturbedByVvl,
            boolean enableVsync,
            int maxFps,
            String gcName,
            int viewportWidth,
            int viewportHeight,
            int renderDistance,
            int horizonChunks,
            int sampleCount,
            int droppedFrameCount,
            int liveThreadCount,
            double onePercentLowFps,
            double pointOnePercentLowFps,
            int frameSpikesOver50Ms,
            int voxelcAttributedSpikesOver50Ms,
            int stwGcCoincidentSpikesOver50Ms,
            double rtVoxelCP99Ms,
            double rtVoxelCMaxMs,
            double gcAllocMBps,
            double jvmTotalAllocMBps,
            long gcCollectionCount,
            long gcCollectionTimeMs,
            long vclodBytesWritten,
            long vclodBytesGenerated,
            double vclodWriteAmp,
            double exitFlushMs,
            double vramUsedMiB,
            int horizonHoleCount,
            int vvlVoxelCErrorCount,
            int maxHotVgpr,
            long localMemBytes,
            boolean semanticOraclesRun,
            boolean semanticOraclesPassed,
            boolean teardownVerified,
            FastFlightAudit fastFlightAudit,
            OfflineCacheAudit offlineCacheAudit,
            int sprintFovRingChurn,
            int underRoofLod1LeakCount,
            boolean strictArenaBreached) {
        public LiveMetrics {
            flightMode = "cold".equalsIgnoreCase(flightMode) ? "cold" : "warm";
            gcName = gcName == null ? "" : gcName;
            fastFlightAudit = fastFlightAudit == null ? FastFlightAudit.SKIPPED : fastFlightAudit;
            offlineCacheAudit =
                    offlineCacheAudit == null ? OfflineCacheAudit.SKIPPED : offlineCacheAudit;
        }

        public LiveMetrics withRawStats(RawFrameStats stats) {
            return new LiveMetrics(
                    nonce,
                    pid,
                    gitHead,
                    dirtyDiffSha,
                    perfCompatEnabled,
                    flightMode,
                    flightSeconds,
                    keepRunning,
                    signoffEligible,
                    vvlEnabled,
                    debugAllocatorEnabled,
                    perturbedByVvl,
                    enableVsync,
                    maxFps,
                    gcName,
                    viewportWidth,
                    viewportHeight,
                    renderDistance,
                    horizonChunks,
                    stats.sampleCount(),
                    stats.droppedFrameCount(),
                    liveThreadCount,
                    stats.onePercentLowFps(),
                    stats.pointOnePercentLowFps(),
                    stats.frameSpikesOver50Ms(),
                    stats.voxelcAttributedSpikesOver50Ms(),
                    stats.stwGcCoincidentSpikesOver50Ms(),
                    stats.rtVoxelCP99Ms(),
                    stats.rtVoxelCMaxMs(),
                    gcAllocMBps,
                    jvmTotalAllocMBps,
                    gcCollectionCount,
                    gcCollectionTimeMs,
                    vclodBytesWritten,
                    vclodBytesGenerated,
                    vclodWriteAmp,
                    exitFlushMs,
                    vramUsedMiB,
                    horizonHoleCount,
                    vvlVoxelCErrorCount,
                    maxHotVgpr,
                    localMemBytes,
                    semanticOraclesRun,
                    semanticOraclesPassed,
                    teardownVerified,
                    fastFlightAudit,
                    offlineCacheAudit,
                    sprintFovRingChurn,
                    underRoofLod1LeakCount,
                    strictArenaBreached);
        }
    }

    /**
     * Evaluated 3-state {@code e2a-live} verdict with canonical machine-readable JSON
     * serialization.
     */
    public record Verdict(
            boolean passed,
            VerdictState verdictState,
            LiveMetrics metrics,
            List<String> failedGates,
            List<String> diagnosticWarnings,
            String framesCsvFile,
            String envJsonFile,
            String framesCsvSha256,
            String envJsonSha256) {
        public Verdict(
                boolean passed,
                VerdictState verdictState,
                LiveMetrics metrics,
                List<String> failedGates,
                List<String> diagnosticWarnings) {
            this(passed, verdictState, metrics, failedGates, diagnosticWarnings, "", "", "", "");
        }

        public Verdict withArtifacts(
                String framesCsvFile,
                String envJsonFile,
                String framesCsvSha256,
                String envJsonSha256) {
            return new Verdict(
                    passed,
                    verdictState,
                    metrics,
                    failedGates,
                    diagnosticWarnings,
                    framesCsvFile == null ? "" : framesCsvFile,
                    envJsonFile == null ? "" : envJsonFile,
                    framesCsvSha256 == null ? "" : framesCsvSha256,
                    envJsonSha256 == null ? "" : envJsonSha256);
        }

        public String toJson() {
            LiveMetrics m = metrics;
            StringBuilder sb = new StringBuilder(1408);
            sb.append("{\"ok\":")
                    .append(passed)
                    .append(",\"passed\":")
                    .append(passed)
                    .append(",\"verdictState\":")
                    .append(quote(verdictState.name()))
                    .append(",\"signoffEligible\":")
                    .append(m.signoffEligible())
                    .append(",\"mode\":\"e2a-live\"");
            appendFlightAndIdentityJson(sb, m);
            appendEnvironmentFlagsJson(sb, m);
            sb.append(",\"sampleCount\":")
                    .append(m.sampleCount())
                    .append(",\"droppedFrameCount\":")
                    .append(m.droppedFrameCount())
                    .append(",\"liveThreadCount\":")
                    .append(m.liveThreadCount())
                    .append(",\"onePercentLowFps\":")
                    .append(fmt(m.onePercentLowFps()))
                    .append(",\"pointOnePercentLowFps\":")
                    .append(fmt(m.pointOnePercentLowFps()))
                    .append(",\"frameSpikesOver50Ms\":")
                    .append(m.frameSpikesOver50Ms())
                    .append(",\"voxelcAttributedSpikesOver50Ms\":")
                    .append(m.voxelcAttributedSpikesOver50Ms())
                    .append(",\"stwGcCoincidentSpikesOver50Ms\":")
                    .append(m.stwGcCoincidentSpikesOver50Ms())
                    .append(",\"rtVoxelCP99Ms\":")
                    .append(fmt(m.rtVoxelCP99Ms()))
                    .append(",\"rtVoxelCMaxMs\":")
                    .append(fmt(m.rtVoxelCMaxMs()));
            appendRuntimeAuditMetricsJson(sb, m);
            sb.append(",\"framesCsv\":")
                    .append(quote(framesCsvFile))
                    .append(",\"envJson\":")
                    .append(quote(envJsonFile))
                    .append(",\"framesCsvSha256\":")
                    .append(quote(framesCsvSha256))
                    .append(",\"envJsonSha256\":")
                    .append(quote(envJsonSha256))
                    .append(",\"failedGates\":")
                    .append(CliSupport.quoteStringList(failedGates))
                    .append(",\"diagnosticWarnings\":")
                    .append(CliSupport.quoteStringList(diagnosticWarnings))
                    .append('}');
            return sb.toString();
        }
    }

    /** Formats raw per-frame samples into canonical CSV for {@code frames.csv}. */
    public static String formatFramesCsv(List<FrameRow> rows) {
        StringBuilder sb = new StringBuilder(Math.max(128, (rows == null ? 0 : rows.size()) * 40));
        sb.append(FRAMES_CSV_HEADER).append('\n');
        if (rows != null) {
            for (FrameRow r : rows) {
                sb.append(r.segment())
                        .append(',')
                        .append(r.frameIndex())
                        .append(',')
                        .append(fmt4(r.frameIntervalMs()))
                        .append(',')
                        .append(fmt4(r.rtVoxelCMs()))
                        .append(',')
                        .append(fmt4(r.stwGcPauseMs()))
                        .append('\n');
            }
        }
        return sb.toString();
    }

    /** Parses raw per-frame CSV rows; throws {@link IllegalArgumentException} on corrupt input. */
    public static List<FrameRow> parseFramesCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<FrameRow> out = new ArrayList<>();
        String[] lines = csv.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) {
                continue;
            }
            if (i == 0 && line.startsWith("segment,")) {
                continue;
            }
            String[] cols = line.split(",");
            if (cols.length < 4) {
                throw new IllegalArgumentException(
                        "Malformed frames.csv row " + (i + 1) + ": " + line);
            }
            String seg = cols[0].trim();
            long fi = Long.parseLong(cols[1].trim());
            double frameMs = Double.parseDouble(cols[2].trim());
            double rtMs = Double.parseDouble(cols[3].trim());
            double stwGcMs = cols.length >= 5 ? Double.parseDouble(cols[4].trim()) : 0.0;
            if (!Double.isFinite(frameMs) || !Double.isFinite(rtMs) || !Double.isFinite(stwGcMs)) {
                throw new IllegalArgumentException("Non-finite frames.csv value at row " + (i + 1));
            }
            out.add(new FrameRow(seg, fi, frameMs, rtMs, Math.max(0.0, stwGcMs)));
        }
        return List.copyOf(out);
    }

    /**
     * Recomputes all raw frame pacing, spike, drop, and RT metrics directly from {@code frames.csv}
     * rows.
     */
    public static RawFrameStats computeRawFrameStats(List<FrameRow> rows, Thresholds t) {
        Objects.requireNonNull(t, "thresholds");
        if (rows == null || rows.isEmpty()) {
            return new RawFrameStats(0, 0, 0.0, 0.0, 0, 0, 0, 0.0, 0.0);
        }
        int n = rows.size();
        double[] frameMs = new double[n];
        double[] rtMs = new double[n];
        Map<String, Set<Long>> segFrames = new LinkedHashMap<>();
        int stwCoincident = 0;
        boolean anyPositiveStw = false;
        for (int i = 0; i < n; i++) {
            FrameRow r = rows.get(i);
            frameMs[i] = r.frameIntervalMs();
            rtMs[i] = r.rtVoxelCMs();
            segFrames.computeIfAbsent(r.segment(), _ -> new LinkedHashSet<>()).add(r.frameIndex());
            if (r.stwGcPauseMs() > 0.0) {
                anyPositiveStw = true;
            }
            if (r.frameIntervalMs() > t.spikeThresholdMs()
                    && r.rtVoxelCMs() <= t.voxelcSpikeAttributionRtMs()
                    && r.stwGcPauseMs() >= E2aGateThresholds.MIN_STW_GC_MS_PER_COINCIDENT_SPIKE) {
                stwCoincident++;
            }
        }
        int dropped = 0;
        for (Set<Long> fis : segFrames.values()) {
            dropped += computeDroppedFrames(fis);
        }
        double low1Pct = computePercentileLowFps(frameMs, 0.99);
        double low01Pct = computePercentileLowFps(frameMs, 0.999);
        int rawSpikes = countSpikesOverMs(frameMs, t.spikeThresholdMs());
        int vcSpikes =
                countVoxelCAttributedSpikes(
                        frameMs, rtMs, t.spikeThresholdMs(), t.voxelcSpikeAttributionRtMs());
        double rtP99 = computePercentileMs(rtMs, 0.99);
        double rtMax = computeMaxMs(rtMs);
        int coincidentOut = anyPositiveStw ? stwCoincident : -1;
        return new RawFrameStats(
                n, dropped, low1Pct, low01Pct, rawSpikes, vcSpikes, coincidentOut, rtP99, rtMax);
    }

    /** Counts missing frame indices inside one contiguous segment key set. */
    public static int computeDroppedFrames(Set<Long> frameIndices) {
        if (frameIndices == null || frameIndices.size() <= 1) {
            return 0;
        }
        long minFi = Long.MAX_VALUE;
        long maxFi = Long.MIN_VALUE;
        for (Long fi : frameIndices) {
            if (fi < minFi) {
                minFi = fi;
            }
            if (fi > maxFi) {
                maxFi = fi;
            }
        }
        long span = (maxFi - minFi) + 1L;
        return (int) Math.max(0L, span - frameIndices.size());
    }

    /** Serializes the full environment &amp; non-frame gate inputs into {@code env.json}. */
    public static String serializeEnvJson(
            LiveMetrics m, String framesCsvFile, String framesCsvSha256) {
        Objects.requireNonNull(m, "metrics");
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"schema\":1");
        appendFlightAndIdentityJson(sb, m);
        sb.append(",\"signoffEligible\":").append(m.signoffEligible());
        appendEnvironmentFlagsJson(sb, m);
        sb.append(",\"liveThreadCount\":").append(m.liveThreadCount());
        appendRuntimeAuditMetricsJson(sb, m);
        sb.append(",\"framesCsv\":")
                .append(quote(framesCsvFile))
                .append(",\"framesCsvSha256\":")
                .append(quote(framesCsvSha256))
                .append('}');
        return sb.toString();
    }

    private static void appendFlightAndIdentityJson(StringBuilder sb, LiveMetrics m) {
        sb.append(",\"flightMode\":")
                .append(quote(m.flightMode()))
                .append(",\"flightSeconds\":")
                .append(m.flightSeconds())
                .append(",\"keepRunning\":")
                .append(m.keepRunning())
                .append(",\"nonce\":")
                .append(quote(m.nonce()))
                .append(",\"pid\":")
                .append(m.pid())
                .append(",\"gitHead\":")
                .append(quote(m.gitHead()))
                .append(",\"dirtyDiffSha\":")
                .append(quote(m.dirtyDiffSha()))
                .append(",\"perfCompatEnabled\":")
                .append(m.perfCompatEnabled());
    }

    private static void appendEnvironmentFlagsJson(StringBuilder sb, LiveMetrics m) {
        sb.append(",\"vvlEnabled\":")
                .append(m.vvlEnabled())
                .append(",\"debugAllocatorEnabled\":")
                .append(m.debugAllocatorEnabled())
                .append(",\"perturbedByVvl\":")
                .append(m.perturbedByVvl())
                .append(",\"enableVsync\":")
                .append(m.enableVsync())
                .append(",\"maxFps\":")
                .append(m.maxFps())
                .append(",\"gcName\":")
                .append(quote(m.gcName()))
                .append(",\"viewportWidth\":")
                .append(m.viewportWidth())
                .append(",\"viewportHeight\":")
                .append(m.viewportHeight())
                .append(",\"renderDistance\":")
                .append(m.renderDistance())
                .append(",\"horizonChunks\":")
                .append(m.horizonChunks());
    }

    private static void appendRuntimeAuditMetricsJson(StringBuilder sb, LiveMetrics m) {
        sb.append(",\"gcAllocMBps\":")
                .append(fmt(m.gcAllocMBps()))
                .append(",\"jvmTotalAllocMBps\":")
                .append(fmt(m.jvmTotalAllocMBps()))
                .append(",\"gcCollectionCount\":")
                .append(m.gcCollectionCount())
                .append(",\"gcCollectionTimeMs\":")
                .append(m.gcCollectionTimeMs())
                .append(",\"vclodBytesWritten\":")
                .append(m.vclodBytesWritten())
                .append(",\"vclodBytesGenerated\":")
                .append(m.vclodBytesGenerated())
                .append(",\"vclodWriteAmp\":")
                .append(fmt(m.vclodWriteAmp()))
                .append(",\"exitFlushMs\":")
                .append(fmt(m.exitFlushMs()))
                .append(",\"vramUsedMiB\":")
                .append(fmt(m.vramUsedMiB()))
                .append(",\"horizonHoleCount\":")
                .append(m.horizonHoleCount())
                .append(",\"vvlVoxelCErrorCount\":")
                .append(m.vvlVoxelCErrorCount())
                .append(",\"maxHotVgpr\":")
                .append(m.maxHotVgpr())
                .append(",\"localMemBytes\":")
                .append(m.localMemBytes())
                .append(",\"semanticOraclesRun\":")
                .append(m.semanticOraclesRun())
                .append(",\"semanticOraclesPassed\":")
                .append(m.semanticOraclesPassed())
                .append(",\"teardownVerified\":")
                .append(m.teardownVerified())
                .append(",\"strictArenaBreached\":")
                .append(m.strictArenaBreached())
                .append(",\"fastFlightAudit\":")
                .append(m.fastFlightAudit().toJson())
                .append(",\"offlineCacheAudit\":")
                .append(m.offlineCacheAudit().toJson())
                .append(",\"sprintFovRingChurn\":")
                .append(m.sprintFovRingChurn())
                .append(",\"underRoofLod1LeakCount\":")
                .append(m.underRoofLod1LeakCount());
    }

    /**
     * Reconstructs {@link LiveMetrics} from persisted {@code env.json} + recomputed {@link
     * RawFrameStats}.
     */
    public static LiveMetrics metricsFromEnvAndFrames(String envJson, RawFrameStats stats) {
        Objects.requireNonNull(stats, "stats");
        Map<String, Object> m = CliSupport.parseJsonObject(envJson);
        if (m.isEmpty()) {
            throw new IllegalArgumentException("Malformed or empty env.json");
        }
        return new LiveMetrics(
                CliSupport.jsonStr(m, "nonce", ""),
                CliSupport.jsonLong(m, "pid", -1L),
                CliSupport.jsonStr(m, "gitHead", ""),
                CliSupport.jsonStr(m, "dirtyDiffSha", ""),
                jsonBool(m, "perfCompatEnabled", false),
                CliSupport.jsonStr(m, "flightMode", "warm"),
                CliSupport.jsonInt(m, "flightSeconds", 0),
                jsonBool(m, "keepRunning", false),
                jsonBool(m, "signoffEligible", false),
                jsonBool(m, "vvlEnabled", false),
                jsonBool(m, "debugAllocatorEnabled", false),
                jsonBool(m, "perturbedByVvl", false),
                jsonBool(m, "enableVsync", false),
                CliSupport.jsonInt(m, "maxFps", 0),
                CliSupport.jsonStr(m, "gcName", ""),
                CliSupport.jsonInt(m, "viewportWidth", 0),
                CliSupport.jsonInt(m, "viewportHeight", 0),
                CliSupport.jsonInt(m, "renderDistance", 0),
                CliSupport.jsonInt(m, "horizonChunks", 0),
                stats.sampleCount(),
                stats.droppedFrameCount(),
                CliSupport.jsonInt(m, "liveThreadCount", 0),
                stats.onePercentLowFps(),
                stats.pointOnePercentLowFps(),
                stats.frameSpikesOver50Ms(),
                stats.voxelcAttributedSpikesOver50Ms(),
                stats.stwGcCoincidentSpikesOver50Ms(),
                stats.rtVoxelCP99Ms(),
                stats.rtVoxelCMaxMs(),
                CliSupport.jsonDouble(m, "gcAllocMBps", 0.0),
                CliSupport.jsonDouble(m, "jvmTotalAllocMBps", 0.0),
                CliSupport.jsonLong(m, "gcCollectionCount", 0L),
                CliSupport.jsonLong(m, "gcCollectionTimeMs", 0L),
                CliSupport.jsonLong(m, "vclodBytesWritten", 0L),
                CliSupport.jsonLong(m, "vclodBytesGenerated", 0L),
                CliSupport.jsonDouble(m, "vclodWriteAmp", 0.0),
                CliSupport.jsonDouble(m, "exitFlushMs", -1.0),
                CliSupport.jsonDouble(m, "vramUsedMiB", 0.0),
                CliSupport.jsonInt(m, "horizonHoleCount", 0),
                CliSupport.jsonInt(m, "vvlVoxelCErrorCount", 0),
                CliSupport.jsonInt(m, "maxHotVgpr", 0),
                CliSupport.jsonLong(m, "localMemBytes", 0L),
                jsonBool(m, "semanticOraclesRun", false),
                jsonBool(m, "semanticOraclesPassed", true),
                jsonBool(m, "teardownVerified", false),
                FastFlightAudit.fromMap(CliSupport.jsonObj(m, "fastFlightAudit")),
                OfflineCacheAudit.fromMap(CliSupport.jsonObj(m, "offlineCacheAudit")),
                CliSupport.jsonInt(m, "sprintFovRingChurn", -1),
                CliSupport.jsonInt(m, "underRoofLod1LeakCount", -1),
                jsonBool(m, "strictArenaBreached", false));
    }

    /**
     * Computes percentile frame time in milliseconds (e.g. {@code 0.99} for p99) over positive
     * finite samples.
     */
    public static double computePercentileMs(double[] rawSamplesMs, double quantile) {
        if (rawSamplesMs == null || rawSamplesMs.length == 0) {
            return 0.0;
        }
        double[] valid = new double[rawSamplesMs.length];
        int n = 0;
        for (double v : rawSamplesMs) {
            if (Double.isFinite(v) && v > 0.0) {
                valid[n++] = v;
            }
        }
        if (n == 0) {
            return 0.0;
        }
        Arrays.sort(valid, 0, n);
        double q = Math.clamp(quantile, 0.0, 1.0);
        int idx = Math.clamp((int) Math.floor(q * n), 0, n - 1);
        return valid[idx];
    }

    /** Computes maximum positive finite sample in milliseconds. */
    public static double computeMaxMs(double[] rawSamplesMs) {
        if (rawSamplesMs == null || rawSamplesMs.length == 0) {
            return 0.0;
        }
        double max = 0.0;
        for (double v : rawSamplesMs) {
            if (Double.isFinite(v) && v > max) {
                max = v;
            }
        }
        return max;
    }

    /**
     * Computes {@code 1% Low} ({@code quantile=0.99}) or {@code 0.1% Low} ({@code 0.999}) FPS from
     * raw frame intervals.
     */
    public static double computePercentileLowFps(double[] frameIntervalMs, double tailQuantile) {
        double tailMs = computePercentileMs(frameIntervalMs, tailQuantile);
        return tailMs > 1e-6 ? (1000.0 / tailMs) : 0.0;
    }

    /**
     * Counts frames strictly exceeding {@code thresholdMs} (e.g. {@code 50.0} ms stutter spikes).
     */
    public static int countSpikesOverMs(double[] frameIntervalMs, double thresholdMs) {
        if (frameIntervalMs == null) {
            return 0;
        }
        int spikes = 0;
        for (double v : frameIntervalMs) {
            if (Double.isFinite(v) && v > thresholdMs) {
                spikes++;
            }
        }
        return spikes;
    }

    /**
     * Diagnostic attribution counter: counts {@code > frameThresholdMs} wall-frame spikes where
     * VoxelC's own render-thread time simultaneously exceeded {@code voxelcRtThresholdMs}. Purely
     * diagnostic — never excuses raw {@code frameSpikesOver50Ms > 0}.
     */
    public static int countVoxelCAttributedSpikes(
            double[] frameIntervalMs,
            double[] rtVoxelCMs,
            double frameThresholdMs,
            double voxelcRtThresholdMs) {
        if (frameIntervalMs == null || rtVoxelCMs == null) {
            return 0;
        }
        int len = Math.min(frameIntervalMs.length, rtVoxelCMs.length);
        int attributed = 0;
        for (int i = 0; i < len; i++) {
            double f = frameIntervalMs[i];
            double rt = rtVoxelCMs[i];
            if (Double.isFinite(f)
                    && f > frameThresholdMs
                    && Double.isFinite(rt)
                    && rt > voxelcRtThresholdMs) {
                attributed++;
            }
        }
        return attributed;
    }

    /**
     * Returns {@code true} if {@code passName} is a cold debug overlay pass excluded from hot-pass
     * VGPR gating.
     */
    public static boolean isColdDebugPass(String passName) {
        if (passName == null || passName.isBlank()) {
            return false;
        }
        return passName.toUpperCase(Locale.ROOT).contains("DEBUG_BLIT");
    }

    /**
     * Extracts the maximum VGPR count across production hot passes from {@code /api/shader-isa}
     * JSON.
     */
    public static int extractMaxHotVgpr(String isaJson) {
        if (isaJson == null || isaJson.isBlank()) {
            return 0;
        }
        int max = 0;
        Matcher m = PASS_VGPR_PATTERN.matcher(isaJson);
        while (m.find()) {
            String passName = m.group(1);
            if (!isColdDebugPass(passName)) {
                max = Math.max(max, Integer.parseInt(m.group(2)));
            }
        }
        return max;
    }

    /**
     * Evaluates raw live metrics against {@link Thresholds} using strict 3-state semantics: {@link
     * VerdictState#PASS}, {@link VerdictState#INCONCLUSIVE_HOST_NOISE} ({@code passed=false}, exit
     * 2), or {@link VerdictState#FAIL} ({@code passed=false}, exit 1).
     */
    public static Verdict evaluate(
            LiveMetrics m,
            Thresholds t,
            String expectedNonce,
            String expectedGitHead,
            String expectedDirtyDiffSha) {
        Objects.requireNonNull(m, "metrics");
        Objects.requireNonNull(t, "thresholds");
        List<String> hardFailed = new ArrayList<>();
        List<String> hostNoise = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        collectFreshnessAndEnvFailures(
                m, t, expectedNonce, expectedGitHead, expectedDirtyDiffSha, hardFailed);
        collectResourceAndAuditFailures(m, t, hardFailed);

        boolean voxelcHealthyForHostNoise =
                m.rtVoxelCP99Ms() <= t.maxRtVoxelCP99Ms()
                        && m.gcAllocMBps() <= t.maxGcAllocMBps()
                        && m.voxelcAttributedSpikesOver50Ms()
                                <= t.maxVoxelCAttributedSpikesOver50Ms()
                        && m.droppedFrameCount() <= t.maxDroppedFrameCount();

        if (m.onePercentLowFps() < t.minOnePercentLowFps()) {
            if (voxelcHealthyForHostNoise
                    && m.onePercentLowFps() >= t.minHostNoiseOnePercentLowFps()) {
                hostNoise.add("onePercentLowFpsHostNoise");
            } else {
                hardFailed.add("onePercentLowFps");
            }
        }
        if (m.frameSpikesOver50Ms() > t.maxRawSpikesOver50Ms()) {
            if (voxelcHealthyForHostNoise
                    && m.onePercentLowFps() >= t.minHostNoiseOnePercentLowFps()
                    && isStwGcCoincident(m)) {
                hostNoise.add("frameSpikesOver50MsStwGcCoincident");
            } else {
                hardFailed.add("frameSpikesOver50Ms");
            }
        }

        if (!hardFailed.isEmpty()) {
            List<String> combined = new ArrayList<>(hardFailed);
            combined.addAll(hostNoise);
            return new Verdict(
                    false, VerdictState.FAIL, m, List.copyOf(combined), List.copyOf(warnings));
        }
        if (!hostNoise.isEmpty()) {
            warnings.addAll(hostNoise);
            return new Verdict(
                    false,
                    VerdictState.INCONCLUSIVE_HOST_NOISE,
                    m,
                    List.copyOf(hostNoise),
                    List.copyOf(warnings));
        }
        return new Verdict(true, VerdictState.PASS, m, List.of(), List.copyOf(warnings));
    }

    private static void collectFreshnessAndEnvFailures(
            LiveMetrics m,
            Thresholds t,
            String expectedNonce,
            String expectedGitHead,
            String expectedDirtyDiffSha,
            List<String> failed) {
        if (expectedNonce == null || expectedNonce.isBlank() || !expectedNonce.equals(m.nonce())) {
            failed.add("nonce");
        }
        if (m.pid() <= 0L) {
            failed.add("pid");
        }
        if (expectedGitHead == null
                || expectedGitHead.isBlank()
                || !expectedGitHead.equals(m.gitHead())) {
            failed.add("gitHead");
        }
        if (expectedDirtyDiffSha == null
                || expectedDirtyDiffSha.isBlank()
                || !expectedDirtyDiffSha.equals(m.dirtyDiffSha())) {
            failed.add("dirtyDiffSha");
        }
        if (!m.keepRunning() && !m.teardownVerified()) {
            failed.add("teardownVerified");
        }
        if (m.perturbedByVvl() || m.vvlEnabled() || m.debugAllocatorEnabled()) {
            failed.add("perturbedByVvl");
        }
        if (m.enableVsync()) {
            failed.add("enableVsync");
        }
        if (m.maxFps() > 0 && m.maxFps() < E2aGateThresholds.MIN_UNCAPPED_MAX_FPS) {
            failed.add("maxFpsCapped");
        }
        if (m.sampleCount() < t.minSampleCount()) {
            failed.add("sampleCount");
        }
        if (m.droppedFrameCount() > t.maxDroppedFrameCount()) {
            failed.add("droppedFrameCount");
        }
        if (m.rtVoxelCP99Ms() > t.maxRtVoxelCP99Ms()) {
            failed.add("rtVoxelCP99Ms");
        }
        if (m.voxelcAttributedSpikesOver50Ms() > t.maxVoxelCAttributedSpikesOver50Ms()) {
            failed.add("voxelcAttributedSpikesOver50Ms");
        }
        if (m.gcAllocMBps() > t.maxGcAllocMBps()) {
            failed.add("gcAllocMBps");
        }
        if (m.strictArenaBreached()) {
            failed.add("strictArenaBreach");
        }
    }

    private static void collectResourceAndAuditFailures(
            LiveMetrics m, Thresholds t, List<String> failed) {
        if (m.vclodWriteAmp() > t.maxVclodWriteAmp()) {
            failed.add("vclodWriteAmp");
        }
        if (!m.keepRunning() && (m.exitFlushMs() < 0.0 || m.exitFlushMs() > t.maxExitFlushMs())) {
            failed.add("exitFlushMs");
        }
        if (m.vramUsedMiB() > t.maxVramUsedMiB()) {
            failed.add("vramUsedMiB");
        }
        if (m.horizonHoleCount() > t.maxHorizonHoleCount()) {
            failed.add("horizonHoleCount");
        }
        if (m.vvlVoxelCErrorCount() > t.maxVvlErrors()) {
            failed.add("vvlVoxelCErrorCount");
        }
        if (m.maxHotVgpr() > t.maxHotVgpr()) {
            failed.add("maxHotVgpr");
        }
        if (m.localMemBytes() > t.maxLocalMemBytes()) {
            failed.add("localMemBytes");
        }
        if (m.semanticOraclesRun() && !m.semanticOraclesPassed()) {
            failed.add("semanticOraclesPassed");
        }
        collectFastFlightFailures(m.fastFlightAudit(), failed);
        collectOfflineAuditFailures(m.offlineCacheAudit(), failed);
        if (m.sprintFovRingChurn() > 0) {
            failed.add("sprintFovRingChurn");
        }
        if (m.underRoofLod1LeakCount() > 0) {
            failed.add("underRoofLod1LeakCount");
        }
    }

    private static void collectFastFlightFailures(FastFlightAudit ff, List<String> failed) {
        if (ff == null || !ff.executed()) {
            return;
        }
        if (ff.fwdHolePx() > 0 || ff.fwdSeamMoatPx() > 0) {
            failed.add("fastFlightFwdHoles");
        }
        if (ff.fwdRingMis() > Thresholds.MAX_FAST_FLIGHT_FWD_RING_MIS) {
            failed.add("fastFlightFwdRingLag");
        }
        if (ff.turnaroundHolePx() > 0 || ff.turnaroundSeamMoatPx() > 0) {
            failed.add("fastFlightTurnaroundHoles");
        }
        if (ff.turnaroundMissingCols() > 0) {
            failed.add("fastFlightTurnaroundMissingSubchunks");
        }
        if (ff.settledHolePx() > 0 || ff.settledSeamMoatPx() > 0) {
            failed.add("fastFlightSettledHoles");
        }
        if (ff.settledRingMis() > 0) {
            failed.add("fastFlightSettledRingLag");
        }
        if (ff.settledMissingCols() > 0) {
            failed.add("fastFlightSettledMissingSubchunks");
        }
        if (ff.settledStaleLod0() > 0) {
            failed.add("fastFlightSettledStaleLod0");
        }
        if (ff.sentinelMaterialSlotCount() > 0 || ff.sentinelMaterialQuadCount() > 0) {
            failed.add("fastFlightSentinelMaterial");
        }
    }

    private static void collectOfflineAuditFailures(OfflineCacheAudit oa, List<String> failed) {
        if (oa == null || !oa.executed()) {
            return;
        }
        if (!oa.auditError().isEmpty()) {
            failed.add("offlineAuditExecutionError");
        }
        if (oa.staleEpochCount() > 0) {
            failed.add("offlineAuditStaleEpoch");
        }
        if (oa.verticalStrataBreakCount() > 0) {
            failed.add("offlineAuditVerticalStrataBreak");
        }
        if (oa.crossLodWaterElevationStepCount() > 0) {
            failed.add("offlineAuditWaterElevationStep");
        }
        if (oa.sentinelMaterialQuadCount() > 0) {
            failed.add("offlineAuditSentinelMaterialQuad");
        }
    }

    private static boolean isStwGcCoincident(LiveMetrics m) {
        if (m.frameSpikesOver50Ms() <= 0) {
            return false;
        }
        if (m.gcCollectionCount() <= 0L || m.gcCollectionTimeMs() <= 0L) {
            return false;
        }
        if (m.stwGcCoincidentSpikesOver50Ms() >= 0) {
            return m.stwGcCoincidentSpikesOver50Ms() >= m.frameSpikesOver50Ms();
        }
        return m.gcCollectionCount() >= m.frameSpikesOver50Ms()
                && m.gcCollectionTimeMs()
                        >= (long) m.frameSpikesOver50Ms()
                                * E2aGateThresholds.MIN_STW_GC_MS_PER_COINCIDENT_SPIKE;
    }

    /**
     * Mechanically validates a persisted verdict JSON with strict sign-off defaults ({@code
     * allowDirty=false}, non-blank {@code expectedNonce} mandatory).
     */
    public static List<String> verifyVerdictJson(
            String expectedNonce,
            String expectedGitHead,
            String expectedDirtyDiffSha,
            String json) {
        return verifyVerdictJson(expectedNonce, expectedGitHead, expectedDirtyDiffSha, json, false);
    }

    /**
     * Mechanically validates a persisted verdict JSON (auto-detecting Lane-4 {@code
     * e2a_live_verdict.json} vs Lane-2 {@code e2a_verdict.json}), rejecting blank nonces, dirty
     * worktrees (unless {@code allowDirty}), non-signoff runs, dropped frames, non-{@code PASS}
     * states, and forged metric summaries.
     */
    public static List<String> verifyVerdictJson(
            String expectedNonce,
            String expectedGitHead,
            String expectedDirtyDiffSha,
            String json,
            boolean allowDirty) {
        return verifyVerdictJson(
                expectedNonce, expectedGitHead, expectedDirtyDiffSha, json, allowDirty, List.of());
    }

    /**
     * Mechanically validates a persisted verdict JSON with optional diff-derived {@code
     * requiredDomains} (blocks scoped verdicts from sneaking past full sign-off when {@code
     * requiredDomains} is absent or uncovered).
     */
    public static List<String> verifyVerdictJson(
            String expectedNonce,
            String expectedGitHead,
            String expectedDirtyDiffSha,
            String json,
            boolean allowDirty,
            List<String> requiredDomains) {
        List<String> failures = new ArrayList<>();
        if (json == null || json.isBlank()) {
            failures.add("emptyJson");
            return List.copyOf(failures);
        }
        boolean isLane4 = isLane4VerdictJson(json);
        if (!Boolean.TRUE.equals(extractBool(json, "passed"))) {
            failures.add("passed");
        }
        if (!Boolean.TRUE.equals(extractBool(json, "teardownVerified"))) {
            failures.add("teardownVerified");
        }
        if (VoxelCDebugCli.extractInt(json, "vvlVoxelCErrorCount", -1) != 0) {
            failures.add("vvlVoxelCErrorCount");
        }
        if (isLane4) {
            verifyLane4JsonFields(json, failures);
        } else {
            verifyLane2JsonFields(json, requiredDomains, failures);
        }
        if (VoxelCDebugCli.extractInt(json, "sprintFovRingChurn", 0) > 0) {
            failures.add("sprintFovRingChurn");
        }
        if (VoxelCDebugCli.extractInt(json, "underRoofLod1LeakCount", 0) > 0) {
            failures.add("underRoofLod1LeakCount");
        }
        verifyProvenanceFields(
                expectedNonce, expectedGitHead, expectedDirtyDiffSha, allowDirty, json, failures);
        return List.copyOf(failures);
    }

    @SuppressWarnings("unchecked")
    private static void verifyLane2JsonFields(
            String json, List<String> requiredDomains, List<String> failures) {
        Map<String, Object> root;
        try {
            Object parsed = CliSupport.MiniJson.parse(json);
            if (!(parsed instanceof Map<?, ?> m)) {
                failures.add("invalidJson");
                return;
            }
            root = (Map<String, Object>) m;
        } catch (RuntimeException _) {
            failures.add("invalidJson");
            return;
        }
        int localMem = CliSupport.jsonInt(root, "localMemBytes", -1);
        if (localMem != 0) {
            failures.add("localMemBytes");
        }
        if (root.containsKey("maxHotVgpr")) {
            int hotVgpr = CliSupport.jsonInt(root, "maxHotVgpr", Integer.MAX_VALUE);
            if (hotVgpr > E2aGateThresholds.MAX_HOT_VGPR) {
                failures.add("maxHotVgpr");
            }
        }
        if (Boolean.TRUE.equals(root.get("abortedEarly"))) {
            failures.add("abortedEarly");
        }
        Map<String, Object> esc = CliSupport.jsonObj(root, "escalation");
        if (Boolean.TRUE.equals(esc.get("required"))) {
            failures.add("escalationUnresolved");
        }
        boolean isFullMatrix = Boolean.TRUE.equals(root.get("fullMatrix"));
        String profile = CliSupport.jsonStr(root, "profile", "");
        if (isFullMatrix) {
            if (Boolean.FALSE.equals(root.get("fixedFlightPassed"))) {
                failures.add("fixedFlightPassed");
            }
            if (Boolean.FALSE.equals(root.get("randomFlightPassed"))) {
                failures.add("randomFlightPassed");
            }
            if (Boolean.FALSE.equals(root.get("semanticOraclesPassed"))) {
                failures.add("semanticOraclesPassed");
            }
            if (!profile.isBlank()
                    && !E2aScopeClassifier.DOMAIN_FULL.equalsIgnoreCase(profile)
                    && !E2aScopeClassifier.DOMAIN_LOD_STREAMING.equalsIgnoreCase(profile)) {
                failures.add("fullMatrixProfileMismatch:" + profile);
            }
            if (requiredDomains != null && !requiredDomains.isEmpty()) {
                if (profile.isBlank()) {
                    failures.add("missingProfile");
                } else if (!E2aScopeClassifier.doesProfileCoverDomains(profile, requiredDomains)) {
                    failures.add(
                            "scopeInsufficient:required=" + requiredDomains + ",actual=" + profile);
                }
            }
        } else {
            if (profile.isBlank() || E2aScopeClassifier.DOMAIN_FULL.equalsIgnoreCase(profile)) {
                failures.add("partialMatrix");
            } else if (requiredDomains == null || requiredDomains.isEmpty()) {
                failures.add("scopedProfileRequiresBaseCheck");
            } else if (requiredDomains.contains("EMPTY_DIFF")) {
                failures.add("emptyBaseDiff");
            } else if (!E2aScopeClassifier.doesProfileCoverDomains(profile, requiredDomains)) {
                failures.add(
                        "scopeInsufficient:required=" + requiredDomains + ",actual=" + profile);
            }
        }
    }

    private static void verifyLane4JsonFields(String json, List<String> failures) {
        Thresholds t = Thresholds.DEFAULT;
        String state = CliSupport.extractStr(json, "verdictState", "");
        if (!VerdictState.PASS.name().equals(state)) {
            failures.add("verdictState:" + (state.isEmpty() ? "MISSING" : state));
        }
        if (!Boolean.TRUE.equals(extractBool(json, "signoffEligible"))) {
            failures.add("signoffEligible");
        }
        if (!Boolean.FALSE.equals(extractBool(json, "perturbedByVvl"))) {
            failures.add("perturbedByVvl");
        }
        if (!Boolean.FALSE.equals(extractBool(json, "vvlEnabled"))) {
            failures.add("vvlEnabled");
        }
        if (!Boolean.FALSE.equals(extractBool(json, "debugAllocatorEnabled"))) {
            failures.add("debugAllocatorEnabled");
        }
        if (!Boolean.FALSE.equals(extractBool(json, "enableVsync"))) {
            failures.add("enableVsync");
        }
        int maxFps = VoxelCDebugCli.extractInt(json, "maxFps", 0);
        if (maxFps > 0 && maxFps < E2aGateThresholds.MIN_UNCAPPED_MAX_FPS) {
            failures.add("maxFpsCapped");
        }
        if (VoxelCDebugCli.extractInt(json, "localMemBytes", -1) != 0) {
            failures.add("localMemBytes");
        }
        if (VoxelCDebugCli.extractInt(json, "horizonHoleCount", -1) != 0) {
            failures.add("horizonHoleCount");
        }
        int samples = VoxelCDebugCli.extractInt(json, "sampleCount", 0);
        if (samples < t.minSampleCount()) {
            failures.add("sampleCount<" + t.minSampleCount());
        }
        int dropped = VoxelCDebugCli.extractInt(json, "droppedFrameCount", -1);
        if (dropped < 0 || dropped > t.maxDroppedFrameCount()) {
            failures.add("droppedFrameCount");
        }
        int flightSec = VoxelCDebugCli.extractInt(json, "flightSeconds", 0);
        if (flightSec < t.minSignoffFlightSeconds()) {
            failures.add("flightSeconds<" + t.minSignoffFlightSeconds());
        }
        double rawLowFps = CliSupport.extractDouble(json, "onePercentLowFps", -1.0);
        if (rawLowFps < t.minOnePercentLowFps()) {
            failures.add("onePercentLowFps");
        }
        int rawSpikes = VoxelCDebugCli.extractInt(json, "frameSpikesOver50Ms", -1);
        if (rawSpikes < 0 || rawSpikes > t.maxRawSpikesOver50Ms()) {
            failures.add("frameSpikesOver50Ms");
        }
        double rtP99 = CliSupport.extractDouble(json, "rtVoxelCP99Ms", Double.POSITIVE_INFINITY);
        if (rtP99 > t.maxRtVoxelCP99Ms()) {
            failures.add("rtVoxelCP99Ms");
        }
        double exitFlush = CliSupport.extractDouble(json, "exitFlushMs", -1.0);
        if (exitFlush < 0.0 || exitFlush > t.maxExitFlushMs()) {
            failures.add("exitFlushMs");
        }
        double vram = CliSupport.extractDouble(json, "vramUsedMiB", Double.POSITIVE_INFINITY);
        if (vram > t.maxVramUsedMiB()) {
            failures.add("vramUsedMiB");
        }
        if (VoxelCDebugCli.extractInt(json, "maxHotVgpr", Integer.MAX_VALUE) > t.maxHotVgpr()) {
            failures.add("maxHotVgpr");
        }
    }

    private static void verifyProvenanceFields(
            String expectedNonce,
            String expectedGitHead,
            String expectedDirtyDiffSha,
            boolean allowDirty,
            String json,
            List<String> failures) {
        String fileHead = CliSupport.extractStr(json, "gitHead", "");
        if (expectedGitHead == null
                || expectedGitHead.isBlank()
                || !expectedGitHead.equals(fileHead)) {
            failures.add("gitHead");
        }
        String fileDirty = CliSupport.extractStr(json, "dirtyDiffSha", "");
        if (!allowDirty) {
            if (!"clean".equals(expectedDirtyDiffSha) || !"clean".equals(fileDirty)) {
                failures.add("dirtyDiffSha");
            }
        } else if (expectedDirtyDiffSha == null
                || expectedDirtyDiffSha.isBlank()
                || !expectedDirtyDiffSha.equals(fileDirty)) {
            failures.add("dirtyDiffSha");
        }
        if (expectedNonce == null || expectedNonce.isBlank()) {
            failures.add("nonceRequired");
        } else if (!expectedNonce.equals(CliSupport.extractStr(json, "nonce", ""))) {
            failures.add("nonce");
        }
    }

    /**
     * Full tamper-resistant verification of a persisted verdict file plus sibling {@code
     * frames.csv} and {@code env.json}: never trusts {@code "passed":true} — recomputes raw frame
     * stats and runs {@link #evaluate} from scratch.
     */
    public static List<String> verifyVerdictBundle(
            Path verdictPath,
            String expectedNonce,
            String expectedGitHead,
            String expectedDirtyDiffSha,
            boolean allowDirty)
            throws IOException {
        return verifyVerdictBundle(
                verdictPath,
                expectedNonce,
                expectedGitHead,
                expectedDirtyDiffSha,
                allowDirty,
                List.of());
    }

    public static List<String> verifyVerdictBundle(
            Path verdictPath,
            String expectedNonce,
            String expectedGitHead,
            String expectedDirtyDiffSha,
            boolean allowDirty,
            List<String> requiredDomains)
            throws IOException {
        List<String> failures = new ArrayList<>();
        if (verdictPath == null || !Files.isRegularFile(verdictPath)) {
            failures.add("verdictFileMissing");
            return List.copyOf(failures);
        }
        String json = Files.readString(verdictPath, StandardCharsets.UTF_8);
        failures.addAll(
                verifyVerdictJson(
                        expectedNonce,
                        expectedGitHead,
                        expectedDirtyDiffSha,
                        json,
                        allowDirty,
                        requiredDomains));
        if (!isLane4VerdictJson(json)) {
            return List.copyOf(failures);
        }

        Path parentDir = verdictPath.toAbsolutePath().normalize().getParent();
        String csvRel = CliSupport.extractStr(json, "framesCsv", "frames.csv");
        String envRel = CliSupport.extractStr(json, "envJson", "env.json");
        Path csvPath = resolveSafeSibling(parentDir, csvRel.isBlank() ? "frames.csv" : csvRel);
        Path envPath = resolveSafeSibling(parentDir, envRel.isBlank() ? "env.json" : envRel);
        if (csvPath == null || !Files.isRegularFile(csvPath)) {
            failures.add("missingRawFramesCsv");
        }
        if (envPath == null || !Files.isRegularFile(envPath)) {
            failures.add("missingEnvJson");
        }
        if (csvPath == null
                || !Files.isRegularFile(csvPath)
                || envPath == null
                || !Files.isRegularFile(envPath)) {
            return List.copyOf(failures);
        }

        String csvText = Files.readString(csvPath, StandardCharsets.UTF_8);
        String envText = Files.readString(envPath, StandardCharsets.UTF_8);
        String expectedCsvSha = CliSupport.extractStr(json, "framesCsvSha256", "");
        if (!expectedCsvSha.isBlank() && !expectedCsvSha.equals(CliSupport.sha256Hex(csvText))) {
            failures.add("framesCsvSha256Mismatch");
        }
        String expectedEnvSha = CliSupport.extractStr(json, "envJsonSha256", "");
        if (!expectedEnvSha.isBlank() && !expectedEnvSha.equals(CliSupport.sha256Hex(envText))) {
            failures.add("envJsonSha256Mismatch");
        }

        try {
            List<FrameRow> rows = parseFramesCsv(csvText);
            RawFrameStats stats = computeRawFrameStats(rows, Thresholds.DEFAULT);
            LiveMetrics recomputedMetrics = metricsFromEnvAndFrames(envText, stats);
            Verdict recomputed =
                    evaluate(
                            recomputedMetrics,
                            Thresholds.DEFAULT,
                            expectedNonce,
                            expectedGitHead,
                            expectedDirtyDiffSha);
            if (!recomputedMetrics.signoffEligible()
                    || recomputedMetrics.keepRunning()
                    || recomputedMetrics.flightSeconds()
                            < Thresholds.DEFAULT.minSignoffFlightSeconds()) {
                addUnique(failures, "recomputed:signoffEligible");
            }
            if (!recomputed.passed() || recomputed.verdictState() != VerdictState.PASS) {
                addUnique(failures, "recomputedState:" + recomputed.verdictState().name());
                for (String fg : recomputed.failedGates()) {
                    addUnique(failures, "recomputed:" + fg);
                }
            }
            crossCheckClaimedVsRecomputed(json, stats, failures);
        } catch (IllegalArgumentException ex) {
            addUnique(failures, "corruptRawBundle:" + ex.getMessage());
        }
        return List.copyOf(failures);
    }

    private static void crossCheckClaimedVsRecomputed(
            String json, RawFrameStats stats, List<String> failures) {
        int claimedSamples = VoxelCDebugCli.extractInt(json, "sampleCount", -1);
        int claimedDrops = VoxelCDebugCli.extractInt(json, "droppedFrameCount", -1);
        int claimedSpikes = VoxelCDebugCli.extractInt(json, "frameSpikesOver50Ms", -1);
        double claimedLowFps = CliSupport.extractDouble(json, "onePercentLowFps", -1.0);
        double claimedRtP99 = CliSupport.extractDouble(json, "rtVoxelCP99Ms", -1.0);
        if (claimedSamples != stats.sampleCount()
                || claimedDrops != stats.droppedFrameCount()
                || claimedSpikes != stats.frameSpikesOver50Ms()
                || Math.abs(claimedLowFps - stats.onePercentLowFps()) > 0.05
                || Math.abs(claimedRtP99 - stats.rtVoxelCP99Ms()) > 0.05) {
            addUnique(failures, "verdictTamperedSummaryMismatch");
        }
    }

    private static Path resolveSafeSibling(Path dir, String fileName) {
        if (dir == null || fileName == null || fileName.isBlank()) {
            return null;
        }
        Path candidate = dir.resolve(fileName).normalize();
        return candidate.startsWith(dir) ? candidate : null;
    }

    private static boolean isLane4VerdictJson(String json) {
        return json.contains("\"flightMode\"")
                || json.contains("\"perturbedByVvl\"")
                || json.contains("\"mode\":\"e2a-live\"");
    }

    private static void addUnique(List<String> list, String value) {
        if (!list.contains(value)) {
            list.add(value);
        }
    }

    /** Convenience boolean wrapper around {@link #verifyVerdictJson}. */
    public static boolean validateVerdictJson(
            String expectedNonce,
            String expectedGitHead,
            String expectedDirtyDiffSha,
            String json) {
        return verifyVerdictJson(expectedNonce, expectedGitHead, expectedDirtyDiffSha, json, false)
                .isEmpty();
    }

    private static boolean jsonBool(Map<String, Object> m, String key, boolean def) {
        if (m == null) {
            return def;
        }
        Object v = m.get(key);
        return v instanceof Boolean b ? b : def;
    }

    private static Boolean extractBool(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(true|false)").matcher(json);
        return m.find() ? Boolean.valueOf(m.group(1)) : null;
    }

    private static String fmt(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.3f", v) : "0";
    }

    private static String fmt4(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.4f", v) : "0";
    }

    private static String quote(String s) {
        return VoxelCDebugCli.quote(s == null ? "" : s);
    }
}
