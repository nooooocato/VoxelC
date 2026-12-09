import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JDK 25 JEP 458 sibling CLI handler for moving-world {@code e2a-live} verification
 * ({@code [DEC-20261209-01]}): {@code 1440p}, {@code tickFreeze=false}, {@code 128c} horizon,
 * scripted {@code 30 m/s} elytra flight + {@code 360°} yaw sweep + {@code Y=400} dive + world exit,
 * collecting real frame-time percentiles, Render-Thread p99, GC allocation rate, {@code .vclod}
 * write amplification, exit flush latency, permanent horizon-hole counts, and optional JFR recording.
 */
public final class E2aLiveCommand {

    private static final double MIN_ONE_PERCENT_LOW_FPS = 60.0;
    private static final double MIN_POINT_ONE_PERCENT_LOW_FPS = 30.0;
    private static final int MAX_SPIKES_OVER_50MS = 0;
    private static final double MAX_RT_P99_MS = 1.5;
    private static final double MAX_ZGC_ALLOC_MBPS = 50.0;
    private static final double MAX_VCLOD_WRITE_AMP = 3.0;
    private static final double MAX_EXIT_FLUSH_MS = 250.0;
    private static final int MAX_HOT_VGPR = 64;

    private static final Pattern SAMPLE_PATTERN = Pattern.compile(
            "\"frameIndex\":(\\d+).*?\"frameIntervalMs\":(null|[0-9.]+).*?\"cpuTotalMs\":([0-9.]+)");
    private static final Pattern VCLOD_CLOSE_MS_PATTERN = Pattern.compile(
            "VoxelC \\.vclod cache closed in ([0-9.]+) ms");

    private E2aLiveCommand() {
    }

    static int handleE2aLive(
            HttpClient http,
            int port,
            VoxelCDebugCli.InstanceInfo inst,
            Path instanceFile,
            Path repoRoot,
            List<String> args,
            PrintStream out,
            PrintStream err) throws Exception {
        boolean reuseRunning = args.contains("--reuse-running");
        boolean keepRunning = args.contains("--keep-running");
        boolean perfCompat = args.contains("--perf-compat");
        boolean noVvl = args.contains("--no-vvl");
        boolean baselineOnly = args.contains("--baseline-only");
        boolean skipSemantic = args.contains("--skip-semantic");
        String size = VoxelCDebugCli.parseStrOpt(args, "--size", "2560x1440");
        int rd = VoxelCDebugCli.parseIntOpt(args, "--rd", 12);
        int horizonChunks = VoxelCDebugCli.parseIntOpt(args, "--horizon", 128);
        int flightSeconds = Math.max(8, VoxelCDebugCli.parseIntOpt(args, "--flight-sec", 30));
        String jfrOutArg = VoxelCDebugCli.parseStrOpt(args, "--jfr-out", "");
        String outFileArg = VoxelCDebugCli.parseStrOpt(args, "--out", "");
        String nonce = VoxelCDebugCli.parseStrOpt(args, "--nonce",
                reuseRunning && inst != null ? readLiveNonce(http, port) : UUID.randomUUID().toString());
        if (nonce.isBlank()) {
            nonce = UUID.randomUUID().toString();
        }
        Path verdictPath = outFileArg.isBlank()
                ? repoRoot.resolve("build/reports/e2a/e2a_live_verdict.json")
                : Path.of(outFileArg).toAbsolutePath().normalize();

        Process launched = null;
        String statusStart = "";
        String statusEnd = "";
        String isaBody = "";
        int maxHotVgpr = 0;
        long maxLocalMemBytes = 0L;
        int vvlErrors = 0;
        boolean semanticOk = true;
        boolean teardownVerified = false;
        double exitFlushMs = 0.0;
        long clientPid = -1L;
        int livePort = port;
        Map<Long, double[]> frameSamples = new LinkedHashMap<>();

        try {
            if (!reuseRunning) {
                launched = spawnLiveClient(repoRoot, nonce, size, rd, perfCompat, !noVvl, Math.max(300, flightSeconds + 240));
                waitForInstanceFile(instanceFile, 150_000L);
            }
            VoxelCDebugCli.InstanceInfo liveInst = VoxelCDebugCli.readInstanceInfo(instanceFile);
            livePort = liveInst != null && liveInst.port() > 0 ? liveInst.port() : port;
            ByteArrayOutputStream sinkOut = new ByteArrayOutputStream();
            int readyCode = VoxelCDebugCli.handleWaitReady(
                    http, instanceFile, livePort, List.of("--timeout", "180"), null, null,
                    new PrintStream(sinkOut, true, StandardCharsets.UTF_8), err);
            if (readyCode != 0) {
                err.println("[E2A_LIVE] wait-ready failed with exit " + readyCode);
                return readyCode;
            }

            // Configure 128-chunk Clipmap horizon & unlock live world ticks (tickFreeze=false).
            VoxelCDebugCli.post(http, livePort, "/api/config",
                    "{\"clipmapMaxLod\":3,\"clipmapLodScale\":1.0,\"qualityErrorPx\":1.5,\"maxFrustumDistance\":"
                            + horizonChunks + "}", 15);
            VoxelCDebugCli.post(http, livePort, "/api/automation/pose",
                    "{\"x\":0.5,\"y\":132.0,\"z\":0.5,\"yaw\":0.0,\"pitch\":12.0,\"fov\":70,\"timeOfDay\":6000,\"weather\":\"clear\",\"tickFreeze\":false}",
                    30);
            Thread.sleep(1000L);

            statusStart = VoxelCDebugCli.get(http, livePort, "/api/automation/status", 15).body();
            clientPid = VoxelCDebugCli.extractLong(statusStart, "pid", -1L);
            if (!jfrOutArg.isBlank() && clientPid > 0L) {
                startJfr(clientPid, err);
            }

            // Leg A: 30 m/s elytra-speed horizontal flight (tickFreeze=false) with continuous /api/metrics polling.
            double x = 0.5;
            double y = 132.0;
            double z = 0.5;
            double stepMeters = 3.0; // 10 Hz pose advance -> 30 m/s horizontal flight
            int flightSteps = flightSeconds * 10;
            for (int i = 0; i < flightSteps; i++) {
                long stepStart = System.nanoTime();
                z += stepMeters;
                double yaw = (i / 40) % 2 == 0 ? 0.0 : 12.0;
                String pose = String.format(Locale.ROOT,
                        "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":12.0,\"tickFreeze\":false}",
                        x, y, z, yaw);
                VoxelCDebugCli.post(http, livePort, "/api/automation/pose", pose, 15);
                if ((i % 2) == 0) {
                    pollMetricsInto(http, livePort, frameSamples);
                }
                sleepRemainder(stepStart, 100L);
            }

            // Leg B: Rapid 360-degree yaw sweep (20 steps x 18 deg = 360 deg).
            for (int i = 0; i < 20; i++) {
                long stepStart = System.nanoTime();
                double yaw = (i * 18.0) % 360.0;
                String pose = String.format(Locale.ROOT,
                        "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":10.0,\"tickFreeze\":false}",
                        x, y, z, yaw);
                VoxelCDebugCli.post(http, livePort, "/api/automation/pose", pose, 15);
                pollMetricsInto(http, livePort, frameSamples);
                sleepRemainder(stepStart, 80L);
            }

            // Leg C: Y=400 high-altitude open-sky -> rapid dive down to Y=110.
            for (int i = 0; i <= 29; i++) {
                long stepStart = System.nanoTime();
                double diveY = 400.0 - i * 10.0;
                double pitch = i < 5 ? 55.0 : 35.0;
                String pose = String.format(Locale.ROOT,
                        "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":35.0,\"pitch\":%.2f,\"tickFreeze\":false}",
                        x, diveY, z, pitch);
                VoxelCDebugCli.post(http, livePort, "/api/automation/pose", pose, 15);
                pollMetricsInto(http, livePort, frameSamples);
                sleepRemainder(stepStart, 100L);
            }

            // Brief settle for horizon hole & ISA inspection.
            Thread.sleep(1500L);
            pollMetricsInto(http, livePort, frameSamples);
            statusEnd = VoxelCDebugCli.get(http, livePort, "/api/automation/status", 15).body();
            isaBody = VoxelCDebugCli.get(http, livePort, "/api/shader-isa", 20).body();
            maxHotVgpr = maxIntField(isaBody, "vgprs");
            maxLocalMemBytes = maxLocalMem(isaBody);
            vvlErrors = VoxelCDebugCli.extractInt(statusEnd, "vvlVoxelCErrorCount", 0);

            if (!jfrOutArg.isBlank() && clientPid > 0L) {
                Path jfrPath = Path.of(jfrOutArg).toAbsolutePath().normalize();
                if (jfrPath.getParent() != null) {
                    Files.createDirectories(jfrPath.getParent());
                }
                stopJfr(clientPid, jfrPath, err);
            }

            if (!skipSemantic) {
                ByteArrayOutputStream semOut = new ByteArrayOutputStream();
                int semRc = ProbeCommand.handleSemanticProbe(
                        http, livePort, List.of("--oracles", "B1,B2,B3"),
                        new PrintStream(semOut, true, StandardCharsets.UTF_8), err);
                semanticOk = (semRc == 0);
            }
        } finally {
            VoxelCDebugCli.InstanceInfo tearInst = VoxelCDebugCli.readInstanceInfo(instanceFile);
            if (tearInst == null) {
                tearInst = inst;
            }
            if (!keepRunning) {
                long shutdownStartNs = System.nanoTime();
                ByteArrayOutputStream sdOut = new ByteArrayOutputStream();
                int sdCode = VoxelCDebugCli.handleShutdown(http, livePort, tearInst, instanceFile,
                        new PrintStream(sdOut, true, StandardCharsets.UTF_8), err);
                double wallShutdownMs = (System.nanoTime() - shutdownStartNs) / 1_000_000.0;
                teardownVerified = sdCode == 0 && sdOut.toString(StandardCharsets.UTF_8).contains("\"teardownVerified\":true");
                if (launched != null && launched.isAlive()) {
                    launched.descendants().forEach(ProcessHandle::destroyForcibly);
                    launched.destroyForcibly();
                }
                double loggedFlushMs = parseLastVclodCloseMs(repoRoot.resolve("voxelc-adapter/run/logs/latest.log"));
                exitFlushMs = loggedFlushMs >= 0.0 ? loggedFlushMs : wallShutdownMs;
            }
        }

        double[] frameMs = new double[frameSamples.size()];
        double[] rtMs = new double[frameSamples.size()];
        int idx = 0;
        for (double[] pair : frameSamples.values()) {
            frameMs[idx] = pair[0];
            rtMs[idx] = pair[1];
            idx++;
        }
        double onePctLowFps = computePercentileLowFps(frameMs, 0.99);
        double pointOnePctLowFps = computePercentileLowFps(frameMs, 0.999);
        int spikesOver50 = countSpikesOverMs(frameMs, 50.0);
        double rtP99Ms = computePercentileMs(rtMs, 0.99);

        long t0 = extractLong(statusStart, "timestampNanos", 0L);
        long t1 = extractLong(statusEnd, "timestampNanos", 0L);
        double elapsedSec = Math.max(0.001, (t1 - t0) / 1_000_000_000.0);
        long alloc0 = extractLong(statusStart, "totalAllocatedBytes", 0L);
        long alloc1 = extractLong(statusEnd, "totalAllocatedBytes", 0L);
        double jvmTotalAllocMBps = Math.max(0.0, (alloc1 - alloc0) / (1024.0 * 1024.0) / elapsedSec);
        long vcAlloc0 = extractLong(statusStart, "voxelcClientAllocatedBytes", -1L);
        long vcAlloc1 = extractLong(statusEnd, "voxelcClientAllocatedBytes", -1L);
        double zgcAllocMBps = (vcAlloc0 >= 0L && vcAlloc1 >= vcAlloc0)
                ? Math.max(0.0, (vcAlloc1 - vcAlloc0) / (1024.0 * 1024.0) / elapsedSec)
                : jvmTotalAllocMBps;

        long written0 = extractLong(statusStart, "vclodBytesWritten", 0L);
        long written1 = extractLong(statusEnd, "vclodBytesWritten", 0L);
        long gen0 = extractLong(statusStart, "vclodBytesGenerated", 0L);
        long gen1 = extractLong(statusEnd, "vclodBytesGenerated", 0L);
        long deltaWritten = Math.max(0L, written1 - written0);
        long deltaGen = Math.max(0L, gen1 - gen0);
        double vclodWriteAmp = deltaGen > 0L ? ((double) deltaWritten / (double) deltaGen) : 0.0;

        int horizonHoleCount = VoxelCDebugCli.extractInt(statusEnd, "horizonHoleCount", 0);
        int liveThreads = VoxelCDebugCli.extractInt(statusEnd, "liveThreadCount", 0);
        int vpW = VoxelCDebugCli.extractInt(statusEnd, "viewportWidth", 2560);
        int vpH = VoxelCDebugCli.extractInt(statusEnd, "viewportHeight", 1440);
        String clientNonce = extractStr(statusEnd, "e2aNonce", nonce);
        String gitHead = runGit(repoRoot, "rev-parse", "HEAD").trim();
        String dirtyDiffSha = sha256Hex(runGit(repoRoot, "diff", "HEAD"));

        List<String> failedGates = new ArrayList<>();
        if (!nonce.equals(clientNonce)) failedGates.add("nonce");
        if (clientPid <= 0L) failedGates.add("pid");
        if (!teardownVerified) failedGates.add("teardownVerified");
        if (onePctLowFps < MIN_ONE_PERCENT_LOW_FPS) failedGates.add("onePercentLowFps");
        if (pointOnePctLowFps < MIN_POINT_ONE_PERCENT_LOW_FPS) failedGates.add("pointOnePercentLowFps");
        if (spikesOver50 > MAX_SPIKES_OVER_50MS) failedGates.add("frameSpikesOver50Ms");
        if (rtP99Ms > MAX_RT_P99_MS) failedGates.add("rtVoxelCP99Ms");
        if (zgcAllocMBps > MAX_ZGC_ALLOC_MBPS) failedGates.add("zgcAllocMBps");
        if (vclodWriteAmp > MAX_VCLOD_WRITE_AMP) failedGates.add("vclodWriteAmp");
        if (exitFlushMs > MAX_EXIT_FLUSH_MS) failedGates.add("exitFlushMs");
        if (horizonHoleCount > 0) failedGates.add("horizonHoleCount");
        if (vvlErrors > 0) failedGates.add("vvlVoxelCErrorCount");
        if (maxHotVgpr > MAX_HOT_VGPR) failedGates.add("maxHotVgpr");
        if (maxLocalMemBytes > 0L) failedGates.add("localMemBytes");
        if (!semanticOk) failedGates.add("semanticOraclesPassed");
        boolean passed = failedGates.isEmpty();

        StringBuilder gatesJson = new StringBuilder("[");
        for (int i = 0; i < failedGates.size(); i++) {
            if (i > 0) gatesJson.append(',');
            gatesJson.append(VoxelCDebugCli.quote(failedGates.get(i)));
        }
        gatesJson.append(']');

        String verdict = "{"
                + "\"ok\":" + passed
                + ",\"passed\":" + passed
                + ",\"mode\":\"e2a-live\""
                + ",\"nonce\":" + VoxelCDebugCli.quote(clientNonce)
                + ",\"pid\":" + clientPid
                + ",\"gitHead\":" + VoxelCDebugCli.quote(gitHead)
                + ",\"dirtyDiffSha\":" + VoxelCDebugCli.quote(dirtyDiffSha)
                + ",\"perfCompatEnabled\":" + perfCompat
                + ",\"viewportWidth\":" + vpW
                + ",\"viewportHeight\":" + vpH
                + ",\"renderDistance\":" + rd
                + ",\"horizonChunks\":" + horizonChunks
                + ",\"sampleCount\":" + frameSamples.size()
                + ",\"liveThreadCount\":" + liveThreads
                + ",\"onePercentLowFps\":" + fmt(onePctLowFps)
                + ",\"pointOnePercentLowFps\":" + fmt(pointOnePctLowFps)
                + ",\"frameSpikesOver50Ms\":" + spikesOver50
                + ",\"rtVoxelCP99Ms\":" + fmt(rtP99Ms)
                + ",\"zgcAllocMBps\":" + fmt(zgcAllocMBps)
                + ",\"jvmTotalAllocMBps\":" + fmt(jvmTotalAllocMBps)
                + ",\"vclodBytesWritten\":" + deltaWritten
                + ",\"vclodBytesGenerated\":" + deltaGen
                + ",\"vclodWriteAmp\":" + fmt(vclodWriteAmp)
                + ",\"exitFlushMs\":" + fmt(exitFlushMs)
                + ",\"horizonHoleCount\":" + horizonHoleCount
                + ",\"vvlVoxelCErrorCount\":" + vvlErrors
                + ",\"maxHotVgpr\":" + maxHotVgpr
                + ",\"localMemBytes\":" + maxLocalMemBytes
                + ",\"semanticOraclesPassed\":" + semanticOk
                + ",\"teardownVerified\":" + teardownVerified
                + ",\"failedGates\":" + gatesJson
                + "}";
        if (verdictPath.getParent() != null) {
            Files.createDirectories(verdictPath.getParent());
        }
        Files.writeString(verdictPath, verdict + "\n", StandardCharsets.UTF_8);
        out.println(verdict);
        if (!passed && !baselineOnly) {
            err.println("[E2A_LIVE_FAILED] Failed gates: " + failedGates + " (" + verdictPath + ")");
            return 1;
        }
        return 0;
    }

    private static void pollMetricsInto(HttpClient http, int port, Map<Long, double[]> out) {
        try {
            HttpResponse<String> res = VoxelCDebugCli.get(http, port, "/api/metrics", 10);
            if (res.statusCode() != 200 || res.body() == null) {
                return;
            }
            Matcher m = SAMPLE_PATTERN.matcher(res.body());
            while (m.find()) {
                long fi = Long.parseLong(m.group(1));
                String rawInterval = m.group(2);
                double intervalMs = "null".equals(rawInterval) ? 0.0 : Double.parseDouble(rawInterval);
                double cpuMs = Double.parseDouble(m.group(3));
                out.putIfAbsent(fi, new double[]{intervalMs, cpuMs});
            }
        } catch (Exception _) {
            // Transient poll hiccup ignored; moving-world flight continues.
        }
    }

    private static Process spawnLiveClient(
            Path repoRoot, String nonce, String size, int rd, boolean perfCompat, boolean useVvl, int ttlSec) throws IOException {
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String gradle = win ? repoRoot.resolve("gradlew.bat").toString() : "./gradlew";
        String task = useVvl ? ":voxelc-adapter:runClientVvl" : ":voxelc-adapter:runClientWithAgent";
        ProcessBuilder pb = new ProcessBuilder(
                gradle, task,
                "-Dvoxelc.automation=true",
                "-Dvoxelc.automationSize=" + size,
                "-Dvoxelc.automation.renderDistance=" + rd,
                "-Dvoxelc.perfCompat=" + perfCompat,
                "-Dvoxelc.e2a.nonce=" + nonce,
                "-Dvoxelc.e2a.ttlSeconds=" + ttlSec,
                "-Dvoxelc.e2a.parentPid=" + ProcessHandle.current().pid(),
                "--max-workers=1");
        pb.directory(repoRoot.toFile());
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        return pb.start();
    }

    private static void startJfr(long pid, PrintStream err) {
        try {
            Process p = new ProcessBuilder("jcmd", Long.toString(pid),
                    "JFR.start", "name=voxelc_e2a_live", "settings=profile").redirectErrorStream(true).start();
            p.waitFor();
        } catch (Exception ex) {
            err.println("[E2A_LIVE] jcmd JFR.start skipped: " + ex.getMessage());
        }
    }

    private static void stopJfr(long pid, Path jfrOut, PrintStream err) {
        try {
            Process p = new ProcessBuilder("jcmd", Long.toString(pid),
                    "JFR.stop", "name=voxelc_e2a_live", "filename=" + jfrOut).redirectErrorStream(true).start();
            p.waitFor();
        } catch (Exception ex) {
            err.println("[E2A_LIVE] jcmd JFR.stop skipped: " + ex.getMessage());
        }
    }

    private static double parseLastVclodCloseMs(Path logPath) {
        try {
            if (!Files.isRegularFile(logPath)) {
                return -1.0;
            }
            String content = Files.readString(logPath, StandardCharsets.UTF_8);
            Matcher m = VCLOD_CLOSE_MS_PATTERN.matcher(content);
            double last = -1.0;
            while (m.find()) {
                last = Double.parseDouble(m.group(1));
            }
            return last;
        } catch (Exception _) {
            return -1.0;
        }
    }

    private static void sleepRemainder(long startNs, long targetMs) throws InterruptedException {
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        if (elapsedMs < targetMs) {
            Thread.sleep(targetMs - elapsedMs);
        }
    }

    private static String readLiveNonce(HttpClient http, int port) {
        try {
            return extractStr(VoxelCDebugCli.get(http, port, "/api/automation/status", 10).body(), "e2aNonce", "");
        } catch (Exception _) {
            return "";
        }
    }

    private static void waitForInstanceFile(Path file, long timeoutMs) throws InterruptedException {
        for (long end = System.currentTimeMillis() + timeoutMs; System.currentTimeMillis() < end; ) {
            if (VoxelCDebugCli.readInstanceInfo(file) != null) {
                return;
            }
            Thread.sleep(500L);
        }
    }

    private static double computePercentileMs(double[] samples, double quantile) {
        double[] valid = new double[samples.length];
        int n = 0;
        for (double v : samples) {
            if (Double.isFinite(v) && v > 0.0) {
                valid[n++] = v;
            }
        }
        if (n == 0) return 0.0;
        Arrays.sort(valid, 0, n);
        int idx = Math.clamp((int) Math.floor(quantile * n), 0, n - 1);
        return valid[idx];
    }

    private static double computePercentileLowFps(double[] frameMs, double tailQuantile) {
        double tailMs = computePercentileMs(frameMs, tailQuantile);
        return tailMs > 1e-6 ? 1000.0 / tailMs : 0.0;
    }

    private static int countSpikesOverMs(double[] frameMs, double thresholdMs) {
        int c = 0;
        for (double v : frameMs) {
            if (Double.isFinite(v) && v > thresholdMs) c++;
        }
        return c;
    }

    private static String runGit(Path repoRoot, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(repoRoot.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out;
    }

    private static String extractStr(String json, String key, String def) {
        if (json == null) return def;
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : def;
    }

    private static long extractLong(String json, String key, long def) {
        if (json == null) return def;
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : def;
    }

    private static int maxIntField(String json, String key) {
        if (json == null) return 0;
        int max = 0;
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(\\d+)").matcher(json);
        while (m.find()) {
            max = Math.max(max, Integer.parseInt(m.group(1)));
        }
        return max;
    }

    private static long maxLocalMem(String json) {
        if (json == null) return 0L;
        long max = 0L;
        Matcher m = Pattern.compile("\"(?:explicitSpillBytes|localMemoryBytes)\"\\s*:\\s*(\\d+)").matcher(json);
        while (m.find()) {
            max = Math.max(max, Long.parseLong(m.group(1)) & 0xFFFFFFFFL);
        }
        return max;
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Exception _) {
            return "";
        }
    }

    private static String fmt(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.3f", v) : "0";
    }
}
