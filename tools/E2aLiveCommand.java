import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JDK 25 JEP 458 sibling CLI handler for Lane-4 moving-world {@code e2a-live} performance verification
 * ({@code [DEC-20261209-01]}): launches VVL-free {@code runClientWithAgent} (in-memory VSync/FPS-cap OFF),
 * drives scripted {@code 30 m/s} flight + {@code 360°} yaw sweep + settled {@code Y=400} dive + exit,
 * and delegates ALL thresholds, math, hot-pass ISA filtering, JSON serialization, and verdict validation
 * directly to the single source of truth {@link E2aLiveEvaluator}.
 */
public final class E2aLiveCommand {

    private static final Pattern SAMPLE_PATTERN = Pattern.compile(
            "\"frameIndex\":(\\d+).*?\"frameIntervalMs\":(null|[0-9.]+).*?\"cpuTotalMs\":([0-9.]+)");
    private static final Pattern VCLOD_CLOSE_PID_PATTERN = Pattern.compile(
            "VoxelC \\.vclod cache closed in ([0-9.]+) ms \\(pid=(\\d+),");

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
        boolean quick = args.contains("--quick");
        boolean roundtrip = args.contains("--roundtrip");
        boolean strictArena = args.contains("--strict-arena");
        boolean failFast = !args.contains("--baseline-only") && !args.contains("--no-fail-fast");
        // Lane 4 defaults to VVL-free runClientWithAgent; --with-vvl is diagnostic only (perturbedByVvl=true).
        boolean withVvl = args.contains("--with-vvl") && !args.contains("--no-vvl");
        boolean baselineOnly = args.contains("--baseline-only");
        // B1-B3 visual/semantic oracles belong to Lane 2 (e2a-run); opt-in on Lane 4 via --with-semantic.
        boolean runSemantic = args.contains("--with-semantic") && !args.contains("--skip-semantic");
        String flightMode = "cold".equalsIgnoreCase(VoxelCDebugCli.parseStrOpt(args, "--mode", "warm"))
                ? "cold" : "warm";
        String size = VoxelCDebugCli.parseStrOpt(args, "--size", "2560x1440");
        int rd = VoxelCDebugCli.parseIntOpt(args, "--rd", 12);
        int horizonChunks = VoxelCDebugCli.parseIntOpt(args, "--horizon", 128);
        int flightSeconds = Math.max(8, VoxelCDebugCli.parseIntOpt(args, "--flight-sec", quick ? 10 : 30));
        double defaultZOffset = "cold".equals(flightMode) ? 2000.0 : 0.0;
        double zOffset = Double.parseDouble(
                VoxelCDebugCli.parseStrOpt(args, "--z-offset", Double.toString(defaultZOffset)));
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
        double exitFlushMs = -1.0;
        long clientPid = -1L;
        int livePort = port;
        Map<Long, double[]> seg1Samples = new LinkedHashMap<>();
        Map<Long, double[]> seg2Samples = new LinkedHashMap<>();

        try {
            if (!reuseRunning) {
                launched = spawnLiveClient(
                        repoRoot, nonce, size, rd, perfCompat, withVvl, Math.max(300, flightSeconds + 240));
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

            // Configure Clipmap horizon obeying engine's active CompiledLodPolicyTable maxActiveLod (no forced LOD 3 leak).
            String bootStatus = VoxelCDebugCli.get(http, livePort, "/api/automation/status", 15).body();
            int policyMaxLod = VoxelCDebugCli.parseIntOpt(
                    args, "--clipmap-max-lod", VoxelCDebugCli.extractInt(bootStatus, "policyMaxActiveLod", 1));
            double x = 0.5;
            double y = 132.0;
            double z = 0.5 + zOffset;
            VoxelCDebugCli.post(http, livePort, "/api/config",
                    "{\"clipmapMaxLod\":" + policyMaxLod + ",\"clipmapLodScale\":1.0,\"qualityErrorPx\":1.5,\"maxFrustumDistance\":"
                            + horizonChunks + "}", 15);
            VoxelCDebugCli.post(http, livePort, "/api/automation/pose",
                    String.format(Locale.ROOT,
                            "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":0.0,\"pitch\":12.0,\"fov\":70,\"timeOfDay\":6000,\"weather\":\"clear\",\"tickFreeze\":false}",
                            x, y, z),
                    30);
            awaitPoseSettled(http, livePort, 1500L);
            long seg1SkipUpTo = queryLatestFrameIndex(http, livePort);

            statusStart = VoxelCDebugCli.get(http, livePort, "/api/automation/status", 15).body();
            isaBody = VoxelCDebugCli.get(http, livePort, "/api/shader-isa", 20).body();
            maxHotVgpr = E2aLiveEvaluator.extractMaxHotVgpr(isaBody);
            maxLocalMemBytes = maxLocalMem(isaBody);
            clientPid = VoxelCDebugCli.extractLong(statusStart, "pid", -1L);

            E2aLiveEvaluator.Thresholds preCheck = E2aLiveEvaluator.Thresholds.DEFAULT;
            String preAbortReason = failFast
                    ? detectPreFlightHardFailure(statusStart, withVvl, maxHotVgpr, maxLocalMemBytes, preCheck)
                    : null;
            if (preAbortReason != null) {
                err.println("[E2A_LIVE_FAST_FAIL] Aborting flight before Leg A due to hard static gate breach: "
                        + preAbortReason);
                statusEnd = statusStart;
                vvlErrors = VoxelCDebugCli.extractInt(statusEnd, "vvlVoxelCErrorCount", 0);
            } else {
                if (!jfrOutArg.isBlank() && clientPid > 0L) {
                    startJfr(clientPid, err);
                }

                // Leg A: 30 m/s elytra-speed horizontal flight (outbound or --roundtrip) with /api/metrics + Arena telemetry.
                double stepMeters = 3.0; // 10 Hz pose advance -> 30 m/s horizontal flight
                int flightSteps = flightSeconds * 10;
                int halfSteps = flightSteps / 2;
                long lod0EvictStart = VoxelCDebugCli.extractLong(statusStart, "lod0PressureEvictionCount", 0L);
                boolean anyArenaPaused = statusStart.contains("\"arenaPaused\":true");
                int peakGenPoolPct = VoxelCDebugCli.extractInt(statusStart, "generalPoolUtilPct", 0);
                boolean midFlightAborted = false;
                for (int i = 0; i < flightSteps; i++) {
                    long stepStart = System.nanoTime();
                    boolean returnLeg = roundtrip && i >= halfSteps;
                    z += returnLeg ? -stepMeters : stepMeters;
                    double baseYaw = returnLeg ? 180.0 : 0.0;
                    double yaw = (baseYaw + (((i / 40) % 2 == 0) ? 0.0 : 12.0)) % 360.0;
                    String pose = String.format(Locale.ROOT,
                            "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":12.0,\"tickFreeze\":false}",
                            x, y, z, yaw);
                    VoxelCDebugCli.post(http, livePort, "/api/automation/pose", pose, 15);
                    if ((i % 2) == 0) {
                        pollMetricsInto(http, livePort, seg1Samples, seg1SkipUpTo);
                    }
                    if (i > 0 && (i % 20) == 0) {
                        String midStatus = VoxelCDebugCli.get(http, livePort, "/api/automation/status", 10).body();
                        if (midStatus.contains("\"arenaPaused\":true")) {
                            anyArenaPaused = true;
                        }
                        peakGenPoolPct = Math.max(peakGenPoolPct, VoxelCDebugCli.extractInt(midStatus, "generalPoolUtilPct", 0));
                        long lod0EvictNow = VoxelCDebugCli.extractLong(midStatus, "lod0PressureEvictionCount", lod0EvictStart);
                        if (failFast && seg1Samples.size() >= preCheck.minSampleCount()
                                && VoxelCDebugCli.extractInt(midStatus, "vvlVoxelCErrorCount", 0) > preCheck.maxVvlErrors()) {
                            err.println("[E2A_LIVE_FAST_FAIL] Aborting flight mid-Leg-A on live VVL error");
                            midFlightAborted = true;
                            break;
                        }
                        if (strictArena && (anyArenaPaused || lod0EvictNow > lod0EvictStart)) {
                            err.println("[E2A_LIVE_FAST_FAIL] Arena pressure breach mid-flight (paused=" + anyArenaPaused
                                    + ", lod0Evict=" + (lod0EvictNow - lod0EvictStart) + ", peakGenPct=" + peakGenPoolPct + ")");
                            midFlightAborted = true;
                            break;
                        }
                    }
                    sleepRemainder(stepStart, 100L);
                }
                if (anyArenaPaused) {
                    err.println("[E2A_LIVE_ARENA_WARN] Arena admission paused during flight (peakGenPct=" + peakGenPoolPct + "%)");
                }

                if (!midFlightAborted) {
                    // Leg B: Rapid 360-degree yaw sweep (20 steps x 18 deg = 360 deg).
                    for (int i = 0; i < 20; i++) {
                        long stepStart = System.nanoTime();
                        double yaw = (i * 18.0) % 360.0;
                        String pose = String.format(Locale.ROOT,
                                "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":10.0,\"tickFreeze\":false}",
                                x, y, z, yaw);
                        VoxelCDebugCli.post(http, livePort, "/api/automation/pose", pose, 15);
                        pollMetricsInto(http, livePort, seg1Samples, seg1SkipUpTo);
                        sleepRemainder(stepStart, 80L);
                    }

                    // Leg C: Teleport to Y=400 high-altitude open-sky, settle adaptively (excluded from steady metrics),
                    // then run dive down to Y=110.
                    VoxelCDebugCli.post(http, livePort, "/api/automation/pose",
                            String.format(Locale.ROOT,
                                    "{\"x\":%.2f,\"y\":400.00,\"z\":%.2f,\"yaw\":35.0,\"pitch\":55.0,\"tickFreeze\":false}",
                                    x, z),
                            15);
                    awaitPoseSettled(http, livePort, 1500L);
                    long seg2SkipUpTo = queryLatestFrameIndex(http, livePort);
                    for (int i = 1; i <= 29; i++) {
                        long stepStart = System.nanoTime();
                        double diveY = 400.0 - i * 10.0;
                        double pitch = i < 5 ? 55.0 : 35.0;
                        String pose = String.format(Locale.ROOT,
                                "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":35.0,\"pitch\":%.2f,\"tickFreeze\":false}",
                                x, diveY, z, pitch);
                        VoxelCDebugCli.post(http, livePort, "/api/automation/pose", pose, 15);
                        pollMetricsInto(http, livePort, seg2Samples, seg2SkipUpTo);
                        sleepRemainder(stepStart, 100L);
                    }

                    // Adaptive settle for horizon hole, VRAM & ISA inspection.
                    awaitPoseSettled(http, livePort, 1500L);
                    pollMetricsInto(http, livePort, seg2Samples, seg2SkipUpTo);
                }

                statusEnd = VoxelCDebugCli.get(http, livePort, "/api/automation/status", 15).body();
                isaBody = VoxelCDebugCli.get(http, livePort, "/api/shader-isa", 20).body();
                maxHotVgpr = E2aLiveEvaluator.extractMaxHotVgpr(isaBody);
                maxLocalMemBytes = maxLocalMem(isaBody);
                vvlErrors = VoxelCDebugCli.extractInt(statusEnd, "vvlVoxelCErrorCount", 0);

                if (!jfrOutArg.isBlank() && clientPid > 0L) {
                    Path jfrPath = Path.of(jfrOutArg).toAbsolutePath().normalize();
                    if (jfrPath.getParent() != null) {
                        Files.createDirectories(jfrPath.getParent());
                    }
                    stopJfr(clientPid, jfrPath, err);
                }

                if (runSemantic && !midFlightAborted) {
                    ByteArrayOutputStream semOut = new ByteArrayOutputStream();
                    int semRc = ProbeCommand.handleSemanticProbe(
                            http, livePort, List.of("--oracles", "B1,B2,B3"),
                            new PrintStream(semOut, true, StandardCharsets.UTF_8), err);
                    semanticOk = (semRc == 0);
                }
            }
        } finally {
            VoxelCDebugCli.InstanceInfo tearInst = VoxelCDebugCli.readInstanceInfo(instanceFile);
            if (tearInst == null) {
                tearInst = inst;
            }
            if (!keepRunning) {
                try {
                    ByteArrayOutputStream sdOut = new ByteArrayOutputStream();
                    int sdCode = VoxelCDebugCli.handleShutdown(http, livePort, tearInst, instanceFile,
                            new PrintStream(sdOut, true, StandardCharsets.UTF_8), err);
                    teardownVerified = sdCode == 0
                            && sdOut.toString(StandardCharsets.UTF_8).contains("\"teardownVerified\":true");
                } catch (Exception shutdownEx) {
                    teardownVerified = false;
                    err.println("[E2A_LIVE_TEARDOWN_WARN] Graceful shutdown failed: " + shutdownEx.getMessage());
                } finally {
                    if (launched != null && launched.isAlive()) {
                        launched.descendants().forEach(ProcessHandle::destroyForcibly);
                        launched.destroyForcibly();
                    }
                }
                exitFlushMs = readExitFlushMs(repoRoot, clientPid);
            }
        }

        int totalSamples = seg1Samples.size() + seg2Samples.size();
        int droppedFrames = computeDroppedFrames(seg1Samples) + computeDroppedFrames(seg2Samples);
        double[] frameMs = new double[totalSamples];
        double[] rtMs = new double[totalSamples];
        int idx = 0;
        for (double[] pair : seg1Samples.values()) {
            frameMs[idx] = pair[0];
            rtMs[idx] = pair[1];
            idx++;
        }
        for (double[] pair : seg2Samples.values()) {
            frameMs[idx] = pair[0];
            rtMs[idx] = pair[1];
            idx++;
        }

        E2aLiveEvaluator.Thresholds thresholds = E2aLiveEvaluator.Thresholds.DEFAULT;
        double onePctLowFps = E2aLiveEvaluator.computePercentileLowFps(frameMs, 0.99);
        double pointOnePctLowFps = E2aLiveEvaluator.computePercentileLowFps(frameMs, 0.999);
        int spikesOver50 = E2aLiveEvaluator.countSpikesOverMs(frameMs, 50.0);
        int voxelcAttributedSpikesOver50 = E2aLiveEvaluator.countVoxelCAttributedSpikes(
                frameMs, rtMs, 50.0, thresholds.voxelcSpikeAttributionRtMs());
        double rtP99Ms = E2aLiveEvaluator.computePercentileMs(rtMs, 0.99);
        double rtMaxMs = E2aLiveEvaluator.computeMaxMs(rtMs);

        long t0 = extractLong(statusStart, "timestampNanos", 0L);
        long t1 = extractLong(statusEnd, "timestampNanos", 0L);
        double elapsedSec = Math.max(0.001, (t1 - t0) / 1_000_000_000.0);
        long alloc0 = extractLong(statusStart, "totalAllocatedBytes", 0L);
        long alloc1 = extractLong(statusEnd, "totalAllocatedBytes", 0L);
        double jvmTotalAllocMBps = Math.max(0.0, (alloc1 - alloc0) / (1024.0 * 1024.0) / elapsedSec);
        long vcAlloc0 = extractLong(statusStart, "voxelcClientAllocatedBytes", -1L);
        long vcAlloc1 = extractLong(statusEnd, "voxelcClientAllocatedBytes", -1L);
        double gcAllocMBps = (vcAlloc0 >= 0L && vcAlloc1 >= vcAlloc0)
                ? Math.max(0.0, (vcAlloc1 - vcAlloc0) / (1024.0 * 1024.0) / elapsedSec)
                : jvmTotalAllocMBps;

        long deltaGcCount = Math.max(0L,
                extractLong(statusEnd, "gcCollectionCount", 0L) - extractLong(statusStart, "gcCollectionCount", 0L));
        long deltaGcTimeMs = Math.max(0L,
                extractLong(statusEnd, "gcCollectionTimeMs", 0L) - extractLong(statusStart, "gcCollectionTimeMs", 0L));
        String gcName = extractStr(statusEnd, "gcName", "");
        double voxelcAttributedOnePctLowFps = E2aLiveEvaluator.computeGcExcludedOnePercentLowFps(
                frameMs, rtMs, null, deltaGcCount, deltaGcTimeMs, thresholds.voxelcSpikeAttributionRtMs());

        long deltaWritten = Math.max(0L,
                extractLong(statusEnd, "vclodBytesWritten", 0L) - extractLong(statusStart, "vclodBytesWritten", 0L));
        long deltaGen = Math.max(0L,
                extractLong(statusEnd, "vclodBytesGenerated", 0L) - extractLong(statusStart, "vclodBytesGenerated", 0L));
        double vclodWriteAmp = deltaGen > 0L ? ((double) deltaWritten / (double) deltaGen) : 0.0;

        long vramUsedBytes = Math.max(0L, extractLong(statusEnd, "vramUsedBytes", 0L));
        double vramUsedMiB = vramUsedBytes / (1024.0 * 1024.0);
        int horizonHoleCount = VoxelCDebugCli.extractInt(statusEnd, "horizonHoleCount", 0);
        int liveThreads = VoxelCDebugCli.extractInt(statusEnd, "liveThreadCount", 0);
        int vpW = VoxelCDebugCli.extractInt(statusEnd, "viewportWidth", 2560);
        int vpH = VoxelCDebugCli.extractInt(statusEnd, "viewportHeight", 1440);
        boolean vvlEnabled = extractBool(statusEnd, "vvlEnabled", withVvl);
        boolean debugAllocatorEnabled = extractBool(statusEnd, "debugAllocatorEnabled", withVvl);
        boolean perturbedByVvl = withVvl || vvlEnabled || debugAllocatorEnabled;
        boolean enableVsync = extractBool(statusEnd, "enableVsync", false);
        int maxFps = VoxelCDebugCli.extractInt(statusEnd, "maxFps", 0);
        String clientNonce = extractStr(statusEnd, "e2aNonce", extractStr(statusStart, "e2aNonce", ""));
        String gitHead = runGit(repoRoot, "rev-parse", "HEAD").trim();
        String dirtyDiffSha = computeDirtyWorktreeSha(repoRoot);

        E2aLiveEvaluator.LiveMetrics metrics = new E2aLiveEvaluator.LiveMetrics(
                clientNonce, clientPid, gitHead, dirtyDiffSha, perfCompat, flightMode, flightSeconds,
                keepRunning, vvlEnabled, debugAllocatorEnabled, perturbedByVvl, enableVsync, maxFps, gcName,
                vpW, vpH, rd, horizonChunks, totalSamples, droppedFrames, liveThreads,
                onePctLowFps, voxelcAttributedOnePctLowFps, pointOnePctLowFps, spikesOver50,
                voxelcAttributedSpikesOver50, rtP99Ms, rtMaxMs, gcAllocMBps, jvmTotalAllocMBps,
                deltaGcCount, deltaGcTimeMs, deltaWritten, deltaGen, vclodWriteAmp, exitFlushMs,
                vramUsedMiB, horizonHoleCount, vvlErrors, maxHotVgpr, maxLocalMemBytes,
                runSemantic, semanticOk, teardownVerified);
        E2aLiveEvaluator.Verdict verdict = E2aLiveEvaluator.evaluate(
                metrics, thresholds, nonce, gitHead, dirtyDiffSha);
        String verdictJson = verdict.toJson();

        if (verdictPath.getParent() != null) {
            Files.createDirectories(verdictPath.getParent());
        }
        Files.writeString(verdictPath, verdictJson + "\n", StandardCharsets.UTF_8);
        out.println(verdictJson);
        if (!verdict.passed() && !baselineOnly) {
            err.println("[E2A_LIVE_FAILED] Failed gates: " + verdict.failedGates() + " (" + verdictPath + ")");
            return 1;
        }
        return 0;
    }

    /** Mechanically validates a persisted Lane-4 ({@code e2a_live_verdict.json}) or Lane-2 ({@code e2a_verdict.json}) verdict. */
    static int handleVerifyVerdict(Path repoRoot, List<String> args, PrintStream out, PrintStream err) throws Exception {
        String rawPath = "build/reports/e2a/e2a_live_verdict.json";
        String expectedNonce = "";
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if ("--nonce".equals(a) && i + 1 < args.size()) {
                expectedNonce = args.get(++i);
            } else if (!a.startsWith("--")) {
                rawPath = a;
            }
        }
        Path verdictPath = Path.of(rawPath);
        if (!verdictPath.isAbsolute()) {
            verdictPath = repoRoot.resolve(verdictPath).normalize();
        }
        if (!Files.isRegularFile(verdictPath)) {
            err.println("[VERIFY_VERDICT_FAILED] File not found: " + verdictPath);
            return 1;
        }
        String json = Files.readString(verdictPath, StandardCharsets.UTF_8);
        String liveHead = runGit(repoRoot, "rev-parse", "HEAD").trim();
        String liveDirtySha = computeDirtyWorktreeSha(repoRoot);
        List<String> failures = E2aLiveEvaluator.verifyVerdictJson(expectedNonce, liveHead, liveDirtySha, json);
        int samples = VoxelCDebugCli.extractInt(json, "sampleCount", 0);
        boolean ok = failures.isEmpty();
        StringBuilder failuresJson = new StringBuilder("[");
        for (int i = 0; i < failures.size(); i++) {
            if (i > 0) {
                failuresJson.append(',');
            }
            failuresJson.append(VoxelCDebugCli.quote(failures.get(i)));
        }
        failuresJson.append(']');
        out.println("{\"ok\":" + ok + ",\"verdictPath\":" + VoxelCDebugCli.quote(verdictPath.toString())
                + ",\"gitHead\":" + VoxelCDebugCli.quote(liveHead)
                + ",\"sampleCount\":" + samples
                + ",\"failures\":" + failuresJson + "}");
        if (!ok) {
            err.println("[VERIFY_VERDICT_FAILED] Invalid/stale verdict: " + failures);
            return 1;
        }
        return 0;
    }

    /** Reads exact PID-matched {@code exitFlushMs} from {@code last_close_metrics.json} (with PID-tagged log fallback). */
    static double readExitFlushMs(Path repoRoot, long expectedPid) {
        Path sidecar = repoRoot.resolve("voxelc-adapter/run/cache/voxelc/lod/last_close_metrics.json");
        try {
            if (Files.isRegularFile(sidecar)) {
                String json = Files.readString(sidecar, StandardCharsets.UTF_8);
                long filePid = extractLong(json, "pid", -1L);
                if (expectedPid <= 0L || filePid == expectedPid) {
                    Matcher m = Pattern.compile("\"exitFlushMs\"\\s*:\\s*([0-9.]+)").matcher(json);
                    if (m.find()) {
                        return Double.parseDouble(m.group(1));
                    }
                }
            }
        } catch (Exception _) {
            // Fall through to PID-tagged log check
        }
        Path logPath = repoRoot.resolve("voxelc-adapter/run/logs/latest.log");
        try {
            if (!Files.isRegularFile(logPath)) {
                return -1.0;
            }
            String content = Files.readString(logPath, StandardCharsets.UTF_8);
            Matcher pm = VCLOD_CLOSE_PID_PATTERN.matcher(content);
            double matched = -1.0;
            while (pm.find()) {
                if (expectedPid <= 0L || Long.parseLong(pm.group(2)) == expectedPid) {
                    matched = Double.parseDouble(pm.group(1));
                }
            }
            return matched;
        } catch (Exception _) {
            return -1.0;
        }
    }

    /** Hashes both tracked diff (`git diff HEAD`) and untracked files (`git status --porcelain`). */
    static String computeDirtyWorktreeSha(Path repoRoot) throws IOException, InterruptedException {
        String trackedDiff = runGit(repoRoot, "diff", "HEAD");
        String status = runGit(repoRoot, "status", "--porcelain", "--untracked-files=all");
        return sha256Hex(trackedDiff + "\n--STATUS--\n" + status);
    }

    private static long queryLatestFrameIndex(HttpClient http, int port) {
        try {
            HttpResponse<String> res = VoxelCDebugCli.get(http, port, "/api/metrics", 10);
            if (res.statusCode() != 200 || res.body() == null) {
                return -1L;
            }
            long maxFi = -1L;
            Matcher m = SAMPLE_PATTERN.matcher(res.body());
            while (m.find()) {
                maxFi = Math.max(maxFi, Long.parseLong(m.group(1)));
            }
            return maxFi;
        } catch (Exception _) {
            return -1L;
        }
    }

    private static void pollMetricsInto(HttpClient http, int port, Map<Long, double[]> out, long skipUpToFrame) {
        try {
            HttpResponse<String> res = VoxelCDebugCli.get(http, port, "/api/metrics", 10);
            if (res.statusCode() != 200 || res.body() == null) {
                return;
            }
            Matcher m = SAMPLE_PATTERN.matcher(res.body());
            while (m.find()) {
                long fi = Long.parseLong(m.group(1));
                if (fi <= skipUpToFrame) {
                    continue;
                }
                String rawInterval = m.group(2);
                double intervalMs = "null".equals(rawInterval) ? 0.0 : Double.parseDouble(rawInterval);
                double cpuMs = Double.parseDouble(m.group(3));
                out.putIfAbsent(fi, new double[]{intervalMs, cpuMs});
            }
        } catch (Exception _) {
            // Transient poll hiccup ignored; moving-world flight continues.
        }
    }

    private static int computeDroppedFrames(Map<Long, double[]> segmentSamples) {
        if (segmentSamples.size() <= 1) {
            return 0;
        }
        long minFi = Long.MAX_VALUE;
        long maxFi = Long.MIN_VALUE;
        for (Long fi : segmentSamples.keySet()) {
            if (fi < minFi) minFi = fi;
            if (fi > maxFi) maxFi = fi;
        }
        long span = (maxFi - minFi) + 1L;
        return (int) Math.max(0L, span - segmentSamples.size());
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

    static String detectPreFlightHardFailure(
            String statusJson,
            boolean allowVvlDiagnostic,
            int maxHotVgpr,
            long maxLocalMemBytes,
            E2aLiveEvaluator.Thresholds thresholds) {
        boolean vvlOn = extractBool(statusJson, "vvlEnabled", false);
        boolean dbgAlloc = extractBool(statusJson, "debugAllocatorEnabled", false);
        if (!allowVvlDiagnostic && (vvlOn || dbgAlloc)) {
            return "perturbedByVvl";
        }
        if (extractBool(statusJson, "enableVsync", false)) {
            return "enableVsync";
        }
        int maxFps = VoxelCDebugCli.extractInt(statusJson, "maxFps", 0);
        if (maxFps > 0 && maxFps < 260) {
            return "maxFpsCapped(" + maxFps + ")";
        }
        int vvlErr = VoxelCDebugCli.extractInt(statusJson, "vvlVoxelCErrorCount", 0);
        if (vvlErr > thresholds.maxVvlErrors()) {
            return "vvlVoxelCErrorCount(" + vvlErr + ")";
        }
        if (maxHotVgpr > thresholds.maxHotVgpr()) {
            return "maxHotVgpr(" + maxHotVgpr + ")";
        }
        if (maxLocalMemBytes > thresholds.maxLocalMemBytes()) {
            return "localMemBytes(" + maxLocalMemBytes + ")";
        }
        return null;
    }

    private static void awaitPoseSettled(HttpClient http, int port, long maxWaitMs) throws InterruptedException {
        long start = System.currentTimeMillis();
        Thread.sleep(Math.min(200L, maxWaitMs));
        while (System.currentTimeMillis() - start < maxWaitMs) {
            try {
                HttpResponse<String> res = VoxelCDebugCli.get(http, port, "/api/automation/status", 5);
                String st = res.body();
                if (res.statusCode() == 200 && st != null
                        && !st.contains("\"arenaPaused\":true")
                        && VoxelCDebugCli.extractInt(st, "terrainPendingCount", 1) == 0
                        && VoxelCDebugCli.extractInt(st, "terrainPendingUploadCount", 0) == 0
                        && VoxelCDebugCli.extractInt(st, "steadyFrames", 0) >= 2) {
                    return;
                }
            } catch (Exception _) {
                // Keep waiting up to maxWaitMs cap
            }
            Thread.sleep(120L);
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

    private static String runGit(Path repoRoot, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("--no-optional-locks");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd)
                .directory(repoRoot.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out;
    }

    private static String extractStr(String json, String key, String def) {
        if (json == null) return def;
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : def;
    }

    private static boolean extractBool(String json, String key, boolean def) {
        if (json == null) return def;
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(true|false)").matcher(json);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : def;
    }

    private static long extractLong(String json, String key, long def) {
        if (json == null) return def;
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : def;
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
}
