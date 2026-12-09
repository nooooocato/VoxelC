package dev.voxelc.debug.core.probe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java moving-world {@code e2a-live} telemetry percentile calculator, threshold evaluator,
 * and mechanical freshness validator ({@code gitHead == HEAD} &amp; {@code dirtyDiffSha} match).
 */
public final class E2aLiveEvaluator {

    private E2aLiveEvaluator() {
    }

    /** Hard pass/fail thresholds from {@code [DEC-20261209-01]} / {@code FR-4}. */
    public record Thresholds(
            double minOnePercentLowFps,
            double minPointOnePercentLowFps,
            int maxFrameSpikesOver50Ms,
            double maxRtVoxelCP99Ms,
            double maxZgcAllocMBps,
            double maxVclodWriteAmp,
            double maxExitFlushMs,
            int maxHorizonHoleCount,
            int maxVvlErrors,
            int maxHotVgpr,
            long maxLocalMemBytes
    ) {
        public static final Thresholds DEFAULT = new Thresholds(
                60.0, 30.0, 0, 1.5, 50.0, 3.0, 250.0, 0, 0, 64, 0L);
    }

    /** Collected moving-world {@code e2a-live} telemetry &amp; visual oracle measurements. */
    public record LiveMetrics(
            String nonce,
            long pid,
            String gitHead,
            String dirtyDiffSha,
            boolean perfCompatEnabled,
            int viewportWidth,
            int viewportHeight,
            int renderDistance,
            int horizonChunks,
            double onePercentLowFps,
            double pointOnePercentLowFps,
            int frameSpikesOver50Ms,
            double rtVoxelCP99Ms,
            double zgcAllocMBps,
            double vclodWriteAmp,
            double exitFlushMs,
            int horizonHoleCount,
            int vvlVoxelCErrorCount,
            int abaFlickerCount,
            int rotationalHoleCount,
            int flashCount,
            int maxHotVgpr,
            long localMemBytes,
            boolean semanticOraclesPassed,
            boolean teardownVerified
    ) {
    }

    /** Evaluated {@code e2a-live} verdict with machine-readable JSON serialization. */
    public record Verdict(
            boolean passed,
            LiveMetrics metrics,
            List<String> failedGates
    ) {
        public String toJson() {
            LiveMetrics m = metrics;
            StringBuilder sb = new StringBuilder(768);
            sb.append("{\"ok\":").append(passed)
                    .append(",\"passed\":").append(passed)
                    .append(",\"mode\":\"e2a-live\"")
                    .append(",\"nonce\":").append(quote(m.nonce()))
                    .append(",\"pid\":").append(m.pid())
                    .append(",\"gitHead\":").append(quote(m.gitHead()))
                    .append(",\"dirtyDiffSha\":").append(quote(m.dirtyDiffSha()))
                    .append(",\"perfCompatEnabled\":").append(m.perfCompatEnabled())
                    .append(",\"viewportWidth\":").append(m.viewportWidth())
                    .append(",\"viewportHeight\":").append(m.viewportHeight())
                    .append(",\"renderDistance\":").append(m.renderDistance())
                    .append(",\"horizonChunks\":").append(m.horizonChunks())
                    .append(",\"onePercentLowFps\":").append(fmt(m.onePercentLowFps()))
                    .append(",\"pointOnePercentLowFps\":").append(fmt(m.pointOnePercentLowFps()))
                    .append(",\"frameSpikesOver50Ms\":").append(m.frameSpikesOver50Ms())
                    .append(",\"rtVoxelCP99Ms\":").append(fmt(m.rtVoxelCP99Ms()))
                    .append(",\"zgcAllocMBps\":").append(fmt(m.zgcAllocMBps()))
                    .append(",\"vclodWriteAmp\":").append(fmt(m.vclodWriteAmp()))
                    .append(",\"exitFlushMs\":").append(fmt(m.exitFlushMs()))
                    .append(",\"horizonHoleCount\":").append(m.horizonHoleCount())
                    .append(",\"vvlVoxelCErrorCount\":").append(m.vvlVoxelCErrorCount())
                    .append(",\"abaFlickerCount\":").append(m.abaFlickerCount())
                    .append(",\"rotationalHoleCount\":").append(m.rotationalHoleCount())
                    .append(",\"flashCount\":").append(m.flashCount())
                    .append(",\"maxHotVgpr\":").append(m.maxHotVgpr())
                    .append(",\"localMemBytes\":").append(m.localMemBytes())
                    .append(",\"semanticOraclesPassed\":").append(m.semanticOraclesPassed())
                    .append(",\"teardownVerified\":").append(m.teardownVerified())
                    .append(",\"failedGates\":[");
            for (int i = 0; i < failedGates.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(quote(failedGates.get(i)));
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    /** Computes percentile frame time in milliseconds (e.g. {@code 0.99} for p99) over positive finite samples. */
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

    /** Computes {@code 1% Low} ({@code quantile=0.99}) or {@code 0.1% Low} ({@code 0.999}) FPS from frame intervals. */
    public static double computePercentileLowFps(double[] frameIntervalMs, double tailQuantile) {
        double tailMs = computePercentileMs(frameIntervalMs, tailQuantile);
        return tailMs > 1e-6 ? (1000.0 / tailMs) : 0.0;
    }

    /** Counts frames strictly exceeding {@code thresholdMs} (e.g. {@code 50.0} ms stutter spikes). */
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

    /** Evaluates live metrics against thresholds and enforces mechanical freshness &amp; teardown invariants. */
    public static Verdict evaluate(
            LiveMetrics m,
            Thresholds t,
            String expectedNonce,
            String expectedGitHead,
            String expectedDirtyDiffSha
    ) {
        Objects.requireNonNull(m, "metrics");
        Objects.requireNonNull(t, "thresholds");
        List<String> failed = new ArrayList<>();
        if (expectedNonce == null || expectedNonce.isBlank() || !expectedNonce.equals(m.nonce())) {
            failed.add("nonce");
        }
        if (m.pid() <= 0L) {
            failed.add("pid");
        }
        if (expectedGitHead == null || expectedGitHead.isBlank() || !expectedGitHead.equals(m.gitHead())) {
            failed.add("gitHead");
        }
        if (expectedDirtyDiffSha == null || expectedDirtyDiffSha.isBlank()
                || !expectedDirtyDiffSha.equals(m.dirtyDiffSha())) {
            failed.add("dirtyDiffSha");
        }
        if (!m.teardownVerified()) {
            failed.add("teardownVerified");
        }
        if (m.onePercentLowFps() < t.minOnePercentLowFps()) {
            failed.add("onePercentLowFps");
        }
        if (m.pointOnePercentLowFps() < t.minPointOnePercentLowFps()) {
            failed.add("pointOnePercentLowFps");
        }
        if (m.frameSpikesOver50Ms() > t.maxFrameSpikesOver50Ms()) {
            failed.add("frameSpikesOver50Ms");
        }
        if (m.rtVoxelCP99Ms() > t.maxRtVoxelCP99Ms()) {
            failed.add("rtVoxelCP99Ms");
        }
        if (m.zgcAllocMBps() > t.maxZgcAllocMBps()) {
            failed.add("zgcAllocMBps");
        }
        if (m.vclodWriteAmp() > t.maxVclodWriteAmp()) {
            failed.add("vclodWriteAmp");
        }
        if (m.exitFlushMs() > t.maxExitFlushMs()) {
            failed.add("exitFlushMs");
        }
        if (m.horizonHoleCount() > t.maxHorizonHoleCount()) {
            failed.add("horizonHoleCount");
        }
        if (m.vvlVoxelCErrorCount() > t.maxVvlErrors()) {
            failed.add("vvlVoxelCErrorCount");
        }
        if (m.abaFlickerCount() > 0) {
            failed.add("abaFlickerCount");
        }
        if (m.rotationalHoleCount() > 0) {
            failed.add("rotationalHoleCount");
        }
        if (m.flashCount() > 0) {
            failed.add("flashCount");
        }
        if (m.maxHotVgpr() > t.maxHotVgpr()) {
            failed.add("maxHotVgpr");
        }
        if (m.localMemBytes() > t.maxLocalMemBytes()) {
            failed.add("localMemBytes");
        }
        if (!m.semanticOraclesPassed()) {
            failed.add("semanticOraclesPassed");
        }
        return new Verdict(failed.isEmpty(), m, List.copyOf(failed));
    }

    /** Mechanically validates a persisted {@code e2a_live_verdict.json} against current HEAD, diff, and nonce. */
    public static boolean validateVerdictJson(
            String expectedNonce, String expectedGitHead, String expectedDirtyDiffSha, String json) {
        if (json == null || json.isBlank() || expectedNonce == null || expectedNonce.isBlank()
                || expectedGitHead == null || expectedGitHead.isBlank()
                || expectedDirtyDiffSha == null || expectedDirtyDiffSha.isBlank()) {
            return false;
        }
        return json.contains("\"passed\":true")
                && json.contains("\"teardownVerified\":true")
                && json.contains("\"vvlVoxelCErrorCount\":0")
                && json.contains("\"localMemBytes\":0")
                && json.contains("\"horizonHoleCount\":0")
                && expectedNonce.equals(extractStr(json, "nonce"))
                && expectedGitHead.equals(extractStr(json, "gitHead"))
                && expectedDirtyDiffSha.equals(extractStr(json, "dirtyDiffSha"));
    }

    private static String extractStr(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : "";
    }

    private static String fmt(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.3f", v) : "0";
    }

    private static String quote(String s) {
        String safe = s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
        return "\"" + safe + "\"";
    }
}
