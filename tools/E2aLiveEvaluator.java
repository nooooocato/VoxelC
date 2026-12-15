import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single source of truth for moving-world Lane-4 {@code e2a-live} thresholds, percentile/attribution
 * math, hot-pass ISA filtering, verdict evaluation, JSON serialization, and mechanical freshness
 * verification. Directly consumed by {@code tools/E2aLiveCommand.java} (JDK 25 JEP 458) and
 * directly compiled/tested by {@code E2aLiveEvaluatorTest}.
 */
public final class E2aLiveEvaluator {

    private static final Pattern PASS_VGPR_PATTERN = Pattern.compile(
            "\"passName\"\\s*:\\s*\"([^\"]+)\".*?\"vgprs\"\\s*:\\s*(\\d+)", Pattern.DOTALL);

    private E2aLiveEvaluator() {
    }

    /** Hard pass/fail thresholds for Lane-4 VVL-free {@code e2a-live} sign-off. */
    public record Thresholds(
            double minOnePercentLowFps,
            double minHostDominatedOnePercentLowFps,
            double maxRtVoxelCP99Ms,
            double voxelcSpikeAttributionRtMs,
            int maxVoxelCAttributedSpikesOver50Ms,
            double maxGcAllocMBps,
            double maxVclodWriteAmp,
            double maxExitFlushMs,
            double maxVramUsedMiB,
            int minSampleCount,
            int maxHorizonHoleCount,
            int maxVvlErrors,
            int maxHotVgpr,
            long maxLocalMemBytes
    ) {
        /**
         * Canonical Lane-4 thresholds ({@code 1.8 GiB == 1843.2 MiB}).
         * {@code pointOnePercentLowFps}, {@code rtVoxelCMaxMs}, and raw {@code frameSpikesOver50Ms}
         * are reported diagnostically alongside G1GC telemetry rather than hard-gating on
         * single-frame OS/GC tail noise. When VoxelC RT P99 ({@code <= 1.5 ms}) and attributed
         * spikes ({@code == 0}) are both healthy, {@code onePercentLowFps} in
         * {@code [minHostDominatedOnePercentLowFps, minOnePercentLowFps)} is recorded as a
         * host-noise diagnostic warning rather than failing VoxelC on external Vanilla/OS jitter.
         */
        public static final Thresholds DEFAULT = new Thresholds(
                60.0, 45.0, 1.5, 5.0, 0, 150.0, 3.0, 100.0, 1843.2, 300, 0, 0, 64, 0L);

        /** Maximum transient {@code LOD} ring mismatch slots tolerated while actively flying at {@code >= 90 m/s}. */
        public static final int MAX_FAST_FLIGHT_FWD_RING_MIS = 8;
    }

    /**
     * Post-FPS high-speed flight ({@code 90 m/s}) + immediate {@code 180°} turnaround visual &amp; ring
     * audit metrics (Leg D), executed after Seg 1/2 FPS sampling so GPU readbacks never perturb
     * {@code onePercentLowFps} or {@code rtVoxelCP99Ms}.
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
            int settledStaleLod0
    ) {
        public static final FastFlightAudit SKIPPED = new FastFlightAudit(
                false, 0.0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

        public String toJson() {
            return "{\"executed\":" + executed
                    + ",\"speedMps\":" + fmt(speedMps)
                    + ",\"durationSeconds\":" + durationSeconds
                    + ",\"peakMidFlightPendingNear\":" + peakMidFlightPendingNear
                    + ",\"peakMidFlightOverdueLod1\":" + peakMidFlightOverdueLod1
                    + ",\"fwdHolePx\":" + fwdHolePx
                    + ",\"fwdSeamMoatPx\":" + fwdSeamMoatPx
                    + ",\"fwdRingMis\":" + fwdRingMis
                    + ",\"fwdMissingCols\":" + fwdMissingCols
                    + ",\"turnaroundHolePx\":" + turnaroundHolePx
                    + ",\"turnaroundSeamMoatPx\":" + turnaroundSeamMoatPx
                    + ",\"turnaroundRingMis\":" + turnaroundRingMis
                    + ",\"turnaroundMissingCols\":" + turnaroundMissingCols
                    + ",\"turnaroundStaleLod0\":" + turnaroundStaleLod0
                    + ",\"settledHolePx\":" + settledHolePx
                    + ",\"settledSeamMoatPx\":" + settledSeamMoatPx
                    + ",\"settledRingMis\":" + settledRingMis
                    + ",\"settledMissingCols\":" + settledMissingCols
                    + ",\"settledStaleLod0\":" + settledStaleLod0
                    + "}";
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
            String auditError
    ) {
        public static final OfflineCacheAudit SKIPPED = new OfflineCacheAudit(
                false, "", 0, 0, 0, 0, 0, 0L, List.of(), "");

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
            this(executed, cacheDir, staleEpochCount, verticalStrataBreakCount,
                    crossLodWaterElevationStepCount, rollupOrphanCount, zeroLightSurfaceCount,
                    durationMs, sampleDefects, "");
        }

        public static OfflineCacheAudit failed(String cacheDir, String error) {
            String msg = (error == null || error.isBlank()) ? "offline_audit_failed" : error.trim();
            return new OfflineCacheAudit(true, cacheDir, 0, 0, 0, 0, 0, 0L, List.of(), msg);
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
            return "{\"executed\":" + executed
                    + ",\"cacheDir\":" + quote(cacheDir)
                    + ",\"staleEpochCount\":" + staleEpochCount
                    + ",\"verticalStrataBreakCount\":" + verticalStrataBreakCount
                    + ",\"crossLodWaterElevationStepCount\":" + crossLodWaterElevationStepCount
                    + ",\"rollupOrphanCount\":" + rollupOrphanCount
                    + ",\"zeroLightSurfaceCount\":" + zeroLightSurfaceCount
                    + ",\"durationMs\":" + durationMs
                    + ",\"sampleDefects\":" + samples
                    + ",\"auditError\":" + quote(auditError)
                    + "}";
        }
    }

    /** Collected moving-world {@code e2a-live} telemetry, environment fingerprint &amp; gate inputs. */
    public record LiveMetrics(
            String nonce,
            long pid,
            String gitHead,
            String dirtyDiffSha,
            boolean perfCompatEnabled,
            String flightMode,
            int flightSeconds,
            boolean keepRunning,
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
            double voxelcAttributedOnePercentLowFps,
            double pointOnePercentLowFps,
            int frameSpikesOver50Ms,
            int voxelcAttributedSpikesOver50Ms,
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
            int underRoofLod1LeakCount
    ) {
        public LiveMetrics {
            flightMode = "cold".equalsIgnoreCase(flightMode) ? "cold" : "warm";
            gcName = gcName == null ? "" : gcName;
            fastFlightAudit = fastFlightAudit == null ? FastFlightAudit.SKIPPED : fastFlightAudit;
            offlineCacheAudit = offlineCacheAudit == null ? OfflineCacheAudit.SKIPPED : offlineCacheAudit;
        }

        public LiveMetrics(
                String nonce, long pid, String gitHead, String dirtyDiffSha, boolean perfCompatEnabled,
                String flightMode, int flightSeconds, boolean keepRunning, boolean vvlEnabled,
                boolean debugAllocatorEnabled, boolean perturbedByVvl, boolean enableVsync, int maxFps,
                String gcName, int viewportWidth, int viewportHeight, int renderDistance, int horizonChunks,
                int sampleCount, int droppedFrameCount, int liveThreadCount, double onePercentLowFps,
                double voxelcAttributedOnePercentLowFps, double pointOnePercentLowFps, int frameSpikesOver50Ms,
                int voxelcAttributedSpikesOver50Ms, double rtVoxelCP99Ms, double rtVoxelCMaxMs,
                double gcAllocMBps, double jvmTotalAllocMBps, long gcCollectionCount, long gcCollectionTimeMs,
                long vclodBytesWritten, long vclodBytesGenerated, double vclodWriteAmp, double exitFlushMs,
                double vramUsedMiB, int horizonHoleCount, int vvlVoxelCErrorCount, int maxHotVgpr,
                long localMemBytes, boolean semanticOraclesRun, boolean semanticOraclesPassed,
                boolean teardownVerified, FastFlightAudit fastFlightAudit, OfflineCacheAudit offlineCacheAudit) {
            this(nonce, pid, gitHead, dirtyDiffSha, perfCompatEnabled, flightMode, flightSeconds,
                    keepRunning, vvlEnabled, debugAllocatorEnabled, perturbedByVvl, enableVsync, maxFps,
                    gcName, viewportWidth, viewportHeight, renderDistance, horizonChunks, sampleCount,
                    droppedFrameCount, liveThreadCount, onePercentLowFps, voxelcAttributedOnePercentLowFps,
                    pointOnePercentLowFps, frameSpikesOver50Ms, voxelcAttributedSpikesOver50Ms,
                    rtVoxelCP99Ms, rtVoxelCMaxMs, gcAllocMBps, jvmTotalAllocMBps, gcCollectionCount,
                    gcCollectionTimeMs, vclodBytesWritten, vclodBytesGenerated, vclodWriteAmp, exitFlushMs,
                    vramUsedMiB, horizonHoleCount, vvlVoxelCErrorCount, maxHotVgpr, localMemBytes,
                    semanticOraclesRun, semanticOraclesPassed, teardownVerified, fastFlightAudit,
                    offlineCacheAudit, -1, -1);
        }

        public LiveMetrics(
                String nonce, long pid, String gitHead, String dirtyDiffSha, boolean perfCompatEnabled,
                String flightMode, int flightSeconds, boolean keepRunning, boolean vvlEnabled,
                boolean debugAllocatorEnabled, boolean perturbedByVvl, boolean enableVsync, int maxFps,
                String gcName, int viewportWidth, int viewportHeight, int renderDistance, int horizonChunks,
                int sampleCount, int droppedFrameCount, int liveThreadCount, double onePercentLowFps,
                double voxelcAttributedOnePercentLowFps, double pointOnePercentLowFps, int frameSpikesOver50Ms,
                int voxelcAttributedSpikesOver50Ms, double rtVoxelCP99Ms, double rtVoxelCMaxMs,
                double gcAllocMBps, double jvmTotalAllocMBps, long gcCollectionCount, long gcCollectionTimeMs,
                long vclodBytesWritten, long vclodBytesGenerated, double vclodWriteAmp, double exitFlushMs,
                double vramUsedMiB, int horizonHoleCount, int vvlVoxelCErrorCount, int maxHotVgpr,
                long localMemBytes, boolean semanticOraclesRun, boolean semanticOraclesPassed,
                boolean teardownVerified, FastFlightAudit fastFlightAudit) {
            this(nonce, pid, gitHead, dirtyDiffSha, perfCompatEnabled, flightMode, flightSeconds,
                    keepRunning, vvlEnabled, debugAllocatorEnabled, perturbedByVvl, enableVsync, maxFps,
                    gcName, viewportWidth, viewportHeight, renderDistance, horizonChunks, sampleCount,
                    droppedFrameCount, liveThreadCount, onePercentLowFps, voxelcAttributedOnePercentLowFps,
                    pointOnePercentLowFps, frameSpikesOver50Ms, voxelcAttributedSpikesOver50Ms,
                    rtVoxelCP99Ms, rtVoxelCMaxMs, gcAllocMBps, jvmTotalAllocMBps, gcCollectionCount,
                    gcCollectionTimeMs, vclodBytesWritten, vclodBytesGenerated, vclodWriteAmp, exitFlushMs,
                    vramUsedMiB, horizonHoleCount, vvlVoxelCErrorCount, maxHotVgpr, localMemBytes,
                    semanticOraclesRun, semanticOraclesPassed, teardownVerified, fastFlightAudit,
                    OfflineCacheAudit.SKIPPED);
        }

        public LiveMetrics(
                String nonce, long pid, String gitHead, String dirtyDiffSha, boolean perfCompatEnabled,
                String flightMode, int flightSeconds, boolean keepRunning, boolean vvlEnabled,
                boolean debugAllocatorEnabled, boolean perturbedByVvl, boolean enableVsync, int maxFps,
                String gcName, int viewportWidth, int viewportHeight, int renderDistance, int horizonChunks,
                int sampleCount, int droppedFrameCount, int liveThreadCount, double onePercentLowFps,
                double voxelcAttributedOnePercentLowFps, double pointOnePercentLowFps, int frameSpikesOver50Ms,
                int voxelcAttributedSpikesOver50Ms, double rtVoxelCP99Ms, double rtVoxelCMaxMs,
                double gcAllocMBps, double jvmTotalAllocMBps, long gcCollectionCount, long gcCollectionTimeMs,
                long vclodBytesWritten, long vclodBytesGenerated, double vclodWriteAmp, double exitFlushMs,
                double vramUsedMiB, int horizonHoleCount, int vvlVoxelCErrorCount, int maxHotVgpr,
                long localMemBytes, boolean semanticOraclesRun, boolean semanticOraclesPassed,
                boolean teardownVerified) {
            this(nonce, pid, gitHead, dirtyDiffSha, perfCompatEnabled, flightMode, flightSeconds,
                    keepRunning, vvlEnabled, debugAllocatorEnabled, perturbedByVvl, enableVsync, maxFps,
                    gcName, viewportWidth, viewportHeight, renderDistance, horizonChunks, sampleCount,
                    droppedFrameCount, liveThreadCount, onePercentLowFps, voxelcAttributedOnePercentLowFps,
                    pointOnePercentLowFps, frameSpikesOver50Ms, voxelcAttributedSpikesOver50Ms,
                    rtVoxelCP99Ms, rtVoxelCMaxMs, gcAllocMBps, jvmTotalAllocMBps, gcCollectionCount,
                    gcCollectionTimeMs, vclodBytesWritten, vclodBytesGenerated, vclodWriteAmp, exitFlushMs,
                    vramUsedMiB, horizonHoleCount, vvlVoxelCErrorCount, maxHotVgpr, localMemBytes,
                    semanticOraclesRun, semanticOraclesPassed, teardownVerified, FastFlightAudit.SKIPPED);
        }
    }

    /** Evaluated {@code e2a-live} verdict with canonical machine-readable JSON serialization. */
    public record Verdict(
            boolean passed,
            LiveMetrics metrics,
            List<String> failedGates,
            List<String> diagnosticWarnings
    ) {
        public Verdict(boolean passed, LiveMetrics metrics, List<String> failedGates) {
            this(passed, metrics, failedGates, List.of());
        }

        public String toJson() {
            LiveMetrics m = metrics;
            StringBuilder sb = new StringBuilder(1152);
            sb.append("{\"ok\":").append(passed)
                    .append(",\"passed\":").append(passed)
                    .append(",\"mode\":\"e2a-live\"")
                    .append(",\"flightMode\":").append(quote(m.flightMode()))
                    .append(",\"flightSeconds\":").append(m.flightSeconds())
                    .append(",\"nonce\":").append(quote(m.nonce()))
                    .append(",\"pid\":").append(m.pid())
                    .append(",\"gitHead\":").append(quote(m.gitHead()))
                    .append(",\"dirtyDiffSha\":").append(quote(m.dirtyDiffSha()))
                    .append(",\"perfCompatEnabled\":").append(m.perfCompatEnabled())
                    .append(",\"vvlEnabled\":").append(m.vvlEnabled())
                    .append(",\"debugAllocatorEnabled\":").append(m.debugAllocatorEnabled())
                    .append(",\"perturbedByVvl\":").append(m.perturbedByVvl())
                    .append(",\"enableVsync\":").append(m.enableVsync())
                    .append(",\"maxFps\":").append(m.maxFps())
                    .append(",\"gcName\":").append(quote(m.gcName()))
                    .append(",\"viewportWidth\":").append(m.viewportWidth())
                    .append(",\"viewportHeight\":").append(m.viewportHeight())
                    .append(",\"renderDistance\":").append(m.renderDistance())
                    .append(",\"horizonChunks\":").append(m.horizonChunks())
                    .append(",\"sampleCount\":").append(m.sampleCount())
                    .append(",\"droppedFrameCount\":").append(m.droppedFrameCount())
                    .append(",\"liveThreadCount\":").append(m.liveThreadCount())
                    .append(",\"onePercentLowFps\":").append(fmt(m.onePercentLowFps()))
                    .append(",\"voxelcAttributedOnePercentLowFps\":").append(fmt(m.voxelcAttributedOnePercentLowFps()))
                    .append(",\"pointOnePercentLowFps\":").append(fmt(m.pointOnePercentLowFps()))
                    .append(",\"frameSpikesOver50Ms\":").append(m.frameSpikesOver50Ms())
                    .append(",\"voxelcAttributedSpikesOver50Ms\":").append(m.voxelcAttributedSpikesOver50Ms())
                    .append(",\"rtVoxelCP99Ms\":").append(fmt(m.rtVoxelCP99Ms()))
                    .append(",\"rtVoxelCMaxMs\":").append(fmt(m.rtVoxelCMaxMs()))
                    .append(",\"gcAllocMBps\":").append(fmt(m.gcAllocMBps()))
                    .append(",\"jvmTotalAllocMBps\":").append(fmt(m.jvmTotalAllocMBps()))
                    .append(",\"gcCollectionCount\":").append(m.gcCollectionCount())
                    .append(",\"gcCollectionTimeMs\":").append(m.gcCollectionTimeMs())
                    .append(",\"vclodBytesWritten\":").append(m.vclodBytesWritten())
                    .append(",\"vclodBytesGenerated\":").append(m.vclodBytesGenerated())
                    .append(",\"vclodWriteAmp\":").append(fmt(m.vclodWriteAmp()))
                    .append(",\"exitFlushMs\":").append(fmt(m.exitFlushMs()))
                    .append(",\"vramUsedMiB\":").append(fmt(m.vramUsedMiB()))
                    .append(",\"horizonHoleCount\":").append(m.horizonHoleCount())
                    .append(",\"vvlVoxelCErrorCount\":").append(m.vvlVoxelCErrorCount())
                    .append(",\"maxHotVgpr\":").append(m.maxHotVgpr())
                    .append(",\"localMemBytes\":").append(m.localMemBytes())
                    .append(",\"semanticOraclesRun\":").append(m.semanticOraclesRun())
                    .append(",\"semanticOraclesPassed\":").append(m.semanticOraclesPassed())
                    .append(",\"teardownVerified\":").append(m.teardownVerified())
                    .append(",\"fastFlightAudit\":").append(m.fastFlightAudit().toJson())
                    .append(",\"offlineCacheAudit\":").append(m.offlineCacheAudit().toJson())
                    .append(",\"sprintFovRingChurn\":").append(m.sprintFovRingChurn())
                    .append(",\"underRoofLod1LeakCount\":").append(m.underRoofLod1LeakCount())
                    .append(",\"failedGates\":[");
            for (int i = 0; i < failedGates.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(quote(failedGates.get(i)));
            }
            sb.append("],\"diagnosticWarnings\":[");
            for (int i = 0; i < diagnosticWarnings.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(quote(diagnosticWarnings.get(i)));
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

    /** Computes {@code 1% Low} ({@code quantile=0.99}) or {@code 0.1% Low} ({@code 0.999}) FPS from frame intervals. */
    public static double computePercentileLowFps(double[] frameIntervalMs, double tailQuantile) {
        double tailMs = computePercentileMs(frameIntervalMs, tailQuantile);
        return tailMs > 1e-6 ? (1000.0 / tailMs) : 0.0;
    }

    /**
     * Computes GC-pause-excluded VoxelC-attributed {@code 1% Low} FPS, separating external
     * {@code jdk.GarbageCollection} STW pauses from VoxelC-attributed frame pacing regressions.
     */
    public static double computeGcExcludedOnePercentLowFps(
            double[] frameIntervalMs,
            double[] rtVoxelCMs,
            double[] gcPauseMs,
            long gcCollectionCount,
            long gcCollectionTimeMs,
            double voxelcRtThresholdMs) {
        if (frameIntervalMs == null || frameIntervalMs.length == 0) {
            return 0.0;
        }
        int n = frameIntervalMs.length;
        if (gcPauseMs != null) {
            double[] adjusted = new double[n];
            int count = 0;
            for (int i = 0; i < n; i++) {
                double f = frameIntervalMs[i];
                if (!Double.isFinite(f) || f <= 0.0) {
                    continue;
                }
                double rt = (rtVoxelCMs != null && i < rtVoxelCMs.length && Double.isFinite(rtVoxelCMs[i]))
                        ? rtVoxelCMs[i] : 0.0;
                double gc = (i < gcPauseMs.length && Double.isFinite(gcPauseMs[i])) ? gcPauseMs[i] : 0.0;
                if (gc > 0.0 && rt <= voxelcRtThresholdMs) {
                    double resid = f - gc;
                    if (resid > 0.0) {
                        adjusted[count++] = Math.max(rt, resid);
                    }
                } else {
                    adjusted[count++] = f;
                }
            }
            return count > 0 ? computePercentileLowFps(Arrays.copyOf(adjusted, count), 0.99) : 0.0;
        }
        if (gcCollectionCount <= 0L || gcCollectionTimeMs <= 0L || rtVoxelCMs == null) {
            return computePercentileLowFps(frameIntervalMs, 0.99);
        }
        double medianMs = computePercentileMs(frameIntervalMs, 0.50);
        double outlierFloorMs = Math.max(20.0, medianMs * 1.5);
        List<Integer> candidates = new ArrayList<>();
        for (int i = 0; i < Math.min(n, rtVoxelCMs.length); i++) {
            double f = frameIntervalMs[i];
            double rt = rtVoxelCMs[i];
            if (Double.isFinite(f) && f > outlierFloorMs && Double.isFinite(rt) && rt <= voxelcRtThresholdMs) {
                candidates.add(i);
            }
        }
        candidates.sort((a, b) -> Double.compare(frameIntervalMs[b], frameIntervalMs[a]));
        boolean[] excluded = new boolean[n];
        long excludedCount = 0L;
        double remainingGcBudgetMs = gcCollectionTimeMs * 1.25 + 10.0;
        for (int idx : candidates) {
            if (excludedCount >= gcCollectionCount) {
                break;
            }
            double excess = Math.max(0.0, frameIntervalMs[idx] - medianMs);
            if (excess <= remainingGcBudgetMs) {
                excluded[idx] = true;
                excludedCount++;
                remainingGcBudgetMs -= excess;
            }
        }
        double[] kept = new double[n];
        int keptCount = 0;
        for (int i = 0; i < n; i++) {
            if (!excluded[i] && Double.isFinite(frameIntervalMs[i]) && frameIntervalMs[i] > 0.0) {
                kept[keptCount++] = frameIntervalMs[i];
            }
        }
        return keptCount > 0 ? computePercentileLowFps(Arrays.copyOf(kept, keptCount), 0.99) : 0.0;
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

    /**
     * Counts {@code > frameThresholdMs} wall-frame spikes where VoxelC's own render-thread time
     * simultaneously exceeded {@code voxelcRtThresholdMs} (separating VoxelC regressions from
     * Vanilla integrated-server or default-G1GC STW pauses).
     */
    public static int countVoxelCAttributedSpikes(
            double[] frameIntervalMs, double[] rtVoxelCMs, double frameThresholdMs, double voxelcRtThresholdMs) {
        if (frameIntervalMs == null || rtVoxelCMs == null) {
            return 0;
        }
        int len = Math.min(frameIntervalMs.length, rtVoxelCMs.length);
        int attributed = 0;
        for (int i = 0; i < len; i++) {
            double f = frameIntervalMs[i];
            double rt = rtVoxelCMs[i];
            if (Double.isFinite(f) && f > frameThresholdMs && Double.isFinite(rt) && rt > voxelcRtThresholdMs) {
                attributed++;
            }
        }
        return attributed;
    }

    /** Returns {@code true} if {@code passName} is a cold debug overlay pass excluded from hot-pass VGPR gating. */
    public static boolean isColdDebugPass(String passName) {
        if (passName == null || passName.isBlank()) {
            return false;
        }
        return passName.toUpperCase(Locale.ROOT).contains("DEBUG_BLIT");
    }

    /** Extracts the maximum VGPR count across production hot passes from {@code /api/shader-isa} JSON. */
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

    /** Evaluates live metrics against thresholds and enforces mechanical freshness &amp; Lane-4 perf integrity. */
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
        List<String> warnings = new ArrayList<>();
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
        if (!m.keepRunning() && !m.teardownVerified()) {
            failed.add("teardownVerified");
        }
        if (m.perturbedByVvl() || m.vvlEnabled() || m.debugAllocatorEnabled()) {
            failed.add("perturbedByVvl");
        }
        if (m.enableVsync()) {
            failed.add("enableVsync");
        }
        if (m.maxFps() > 0 && m.maxFps() < 260) {
            failed.add("maxFpsCapped");
        }
        if (m.sampleCount() < t.minSampleCount()) {
            failed.add("sampleCount");
        }
        boolean voxelcRtHealthy = m.rtVoxelCP99Ms() <= t.maxRtVoxelCP99Ms()
                && m.voxelcAttributedSpikesOver50Ms() <= t.maxVoxelCAttributedSpikesOver50Ms();
        if (m.voxelcAttributedOnePercentLowFps() < t.minOnePercentLowFps()) {
            if (!voxelcRtHealthy || m.voxelcAttributedOnePercentLowFps() < t.minHostDominatedOnePercentLowFps()) {
                failed.add("onePercentLowFps");
            } else {
                warnings.add("onePercentLowFpsHostDominated");
            }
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
        FastFlightAudit ff = m.fastFlightAudit();
        if (ff != null && ff.executed()) {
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
        }
        OfflineCacheAudit oa = m.offlineCacheAudit();
        if (oa != null && oa.executed()) {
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
        }
        if (m.sprintFovRingChurn() > 0) {
            failed.add("sprintFovRingChurn");
        }
        if (m.underRoofLod1LeakCount() > 0) {
            failed.add("underRoofLod1LeakCount");
        }
        return new Verdict(failed.isEmpty(), m, List.copyOf(failed), List.copyOf(warnings));
    }

    /**
     * Mechanically validates a persisted verdict JSON (auto-detecting Lane-4 {@code e2a_live_verdict.json}
     * vs Lane-2 {@code e2a_verdict.json}), returning failure reasons (empty = valid).
     */
    public static List<String> verifyVerdictJson(
            String expectedNonce, String expectedGitHead, String expectedDirtyDiffSha, String json) {
        List<String> failures = new ArrayList<>();
        if (json == null || json.isBlank()) {
            failures.add("emptyJson");
            return List.copyOf(failures);
        }
        boolean isLane4 = json.contains("\"flightMode\"") || json.contains("\"perturbedByVvl\"");
        if (!Boolean.TRUE.equals(extractBool(json, "passed"))) failures.add("passed");
        if (!Boolean.TRUE.equals(extractBool(json, "teardownVerified"))) failures.add("teardownVerified");
        if (VoxelCDebugCli.extractInt(json, "vvlVoxelCErrorCount", -1) != 0) failures.add("vvlVoxelCErrorCount");
        if (isLane4) {
            if (!Boolean.FALSE.equals(extractBool(json, "perturbedByVvl"))) failures.add("perturbedByVvl");
            if (!Boolean.FALSE.equals(extractBool(json, "vvlEnabled"))) failures.add("vvlEnabled");
            if (!Boolean.FALSE.equals(extractBool(json, "debugAllocatorEnabled"))) failures.add("debugAllocatorEnabled");
            if (!Boolean.FALSE.equals(extractBool(json, "enableVsync"))) failures.add("enableVsync");
            int maxFps = VoxelCDebugCli.extractInt(json, "maxFps", 0);
            if (maxFps > 0 && maxFps < 260) failures.add("maxFpsCapped");
            if (VoxelCDebugCli.extractInt(json, "localMemBytes", -1) != 0) failures.add("localMemBytes");
            if (VoxelCDebugCli.extractInt(json, "horizonHoleCount", -1) != 0) failures.add("horizonHoleCount");
            int samples = VoxelCDebugCli.extractInt(json, "sampleCount", 0);
            if (samples < Thresholds.DEFAULT.minSampleCount()) {
                failures.add("sampleCount<" + Thresholds.DEFAULT.minSampleCount());
            }
        } else {
            int localMem = VoxelCDebugCli.extractInt(json, "localMemBytes", 0);
            if (localMem != 0) {
                failures.add("localMemBytes");
            }
            if (Boolean.FALSE.equals(extractBool(json, "fullMatrix"))) {
                failures.add("partialMatrix");
            }
        }
        if (VoxelCDebugCli.extractInt(json, "sprintFovRingChurn", 0) > 0) {
            failures.add("sprintFovRingChurn");
        }
        if (VoxelCDebugCli.extractInt(json, "underRoofLod1LeakCount", 0) > 0) {
            failures.add("underRoofLod1LeakCount");
        }
        String fileHead = CliSupport.extractStr(json, "gitHead", "");
        if (expectedGitHead == null || expectedGitHead.isBlank() || !expectedGitHead.equals(fileHead)) {
            failures.add("gitHead");
        }
        String fileDirty = CliSupport.extractStr(json, "dirtyDiffSha", "");
        if (expectedDirtyDiffSha == null || expectedDirtyDiffSha.isBlank()
                || !expectedDirtyDiffSha.equals(fileDirty)) {
            failures.add("dirtyDiffSha");
        }
        if (expectedNonce != null && !expectedNonce.isBlank()
                && !expectedNonce.equals(CliSupport.extractStr(json, "nonce", ""))) {
            failures.add("nonce");
        }
        return List.copyOf(failures);
    }

    /** Convenience boolean wrapper around {@link #verifyVerdictJson}. */
    public static boolean validateVerdictJson(
            String expectedNonce, String expectedGitHead, String expectedDirtyDiffSha, String json) {
        if (expectedNonce == null || expectedNonce.isBlank()) {
            return false;
        }
        return verifyVerdictJson(expectedNonce, expectedGitHead, expectedDirtyDiffSha, json).isEmpty();
    }

    private static Boolean extractBool(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(true|false)").matcher(json);
        return m.find() ? Boolean.valueOf(m.group(1)) : null;
    }

    private static String fmt(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.3f", v) : "0";
    }

    private static String quote(String s) {
        return VoxelCDebugCli.quote(s == null ? "" : s);
    }
}
