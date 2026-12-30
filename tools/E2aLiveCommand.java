import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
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
 * JDK 25 JEP 458 sibling CLI handler for Lane-4 moving-world {@code e2a-live} performance
 * verification ({@code [DEC-20261209-01]}): launches VVL-free {@code runClientWithAgent} (in-memory
 * VSync/FPS-cap OFF), drives scripted {@code 30 m/s} flight + {@code 360°} yaw sweep + settled
 * {@code Y=400} dive + exit, and delegates ALL thresholds, math, hot-pass ISA filtering, JSON
 * serialization, and verdict validation directly to the single source of truth {@link
 * E2aLiveEvaluator}.
 */
public final class E2aLiveCommand {

    private static final Pattern VCLOD_CLOSE_PID_PATTERN =
            Pattern.compile("VoxelC \\.vclod cache closed in ([0-9.]+) ms \\(pid=(\\d+),");

    static final long WARMUP_MIN_COLD_JVM_FRAMES = 2_500L;
    static final long WARMUP_MIN_POST_TELEPORT_FRAMES = 600L;
    static final long WARMUP_DEFAULT_MAX_WAIT_MS = 20_000L;
    static final long WARMUP_DIRTY_QUIET_MS = 3_500L;
    static final long WARMUP_DEFAULT_POLL_MS = 250L;

    private E2aLiveCommand() {}

    static int handleE2aLive(
            HttpClient http,
            int port,
            VoxelCDebugCli.InstanceInfo inst,
            Path instanceFile,
            Path repoRoot,
            List<String> args,
            PrintStream out,
            PrintStream err)
            throws Exception {
        return handleE2aLive(http, port, inst, instanceFile, repoRoot, args, out, err, 100L, 1500L);
    }

    /**
     * Package-private seam allowing fast deterministic unit tests to shrink per-step sleep
     * intervals.
     */
    static int handleE2aLive(
            HttpClient http,
            int port,
            VoxelCDebugCli.InstanceInfo inst,
            Path instanceFile,
            Path repoRoot,
            List<String> args,
            PrintStream out,
            PrintStream err,
            long flightStepMs,
            long settleCapMs)
            throws Exception {
        long stepMs = Math.max(0L, flightStepMs);
        long yawStepMs = stepMs == 0L ? 0L : Math.max(1L, (stepMs * 4L) / 5L);
        long settleMs = Math.max(0L, settleCapMs);

        boolean reuseRunning = args.contains("--reuse-running");
        boolean keepRunning = args.contains("--keep-running");
        boolean perfCompat = args.contains("--perf-compat");
        boolean quick = args.contains("--quick");
        boolean roundtrip = args.contains("--roundtrip");
        boolean strictArena = args.contains("--strict-arena");
        boolean skipFlightAudit = args.contains("--skip-flight-audit");
        boolean skipOfflineAudit = args.contains("--skip-offline-audit");
        boolean failFast = !args.contains("--baseline-only") && !args.contains("--no-fail-fast");
        // Lane 4 defaults to VVL-free runClientWithAgent; --with-vvl is diagnostic only
        // (perturbedByVvl=true).
        boolean withVvl = args.contains("--with-vvl") && !args.contains("--no-vvl");
        boolean baselineOnly = args.contains("--baseline-only");
        // B1-B3 visual/semantic oracles belong to Lane 2 (e2a-run); opt-in on Lane 4 via
        // --with-semantic.
        boolean runSemantic = args.contains("--with-semantic") && !args.contains("--skip-semantic");
        String flightMode =
                "cold".equalsIgnoreCase(VoxelCDebugCli.parseStrOpt(args, "--mode", "warm"))
                        ? "cold"
                        : "warm";
        String size = VoxelCDebugCli.parseStrOpt(args, "--size", "2560x1440");
        int rd = VoxelCDebugCli.parseIntOpt(args, "--rd", 12);
        int horizonChunks = VoxelCDebugCli.parseIntOpt(args, "--horizon", 128);
        int flightSeconds =
                Math.max(8, VoxelCDebugCli.parseIntOpt(args, "--flight-sec", quick ? 10 : 30));
        boolean signoffEligible =
                !quick
                        && !skipFlightAudit
                        && !skipOfflineAudit
                        && !keepRunning
                        && !withVvl
                        && !baselineOnly
                        && flightSeconds >= E2aGateThresholds.MIN_SIGNOFF_FLIGHT_SECONDS;
        double legASpeedMps =
                Math.max(
                        5.0,
                        Double.parseDouble(
                                VoxelCDebugCli.parseStrOpt(args, "--speed-mps", "30.0")));
        double fastSpeedMps =
                Math.max(
                        30.0,
                        Double.parseDouble(
                                VoxelCDebugCli.parseStrOpt(args, "--fast-speed-mps", "90.0")));
        int fastSeconds =
                Math.max(2, VoxelCDebugCli.parseIntOpt(args, "--fast-sec", quick ? 3 : 5));
        double defaultZOffset = "cold".equals(flightMode) ? 2000.0 : 0.0;
        double zOffset =
                Double.parseDouble(
                        VoxelCDebugCli.parseStrOpt(
                                args, "--z-offset", Double.toString(defaultZOffset)));
        String jfrOutArg = VoxelCDebugCli.parseStrOpt(args, "--jfr-out", "");
        String outFileArg = VoxelCDebugCli.parseStrOpt(args, "--out", "");
        String nonce =
                VoxelCDebugCli.parseStrOpt(
                        args,
                        "--nonce",
                        reuseRunning && inst != null
                                ? readLiveNonce(http, port)
                                : UUID.randomUUID().toString());
        if (nonce.isBlank()) {
            nonce = UUID.randomUUID().toString();
        }
        Path verdictPath =
                outFileArg.isBlank()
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
        int sprintFovRingChurn = -1;
        int underRoofLod1LeakCount = -1;
        boolean teardownVerified = false;
        boolean strictArenaBreached = false;
        double exitFlushMs = -1.0;
        long clientPid = -1L;
        int livePort = port;
        Map<Long, double[]> seg1Samples = new LinkedHashMap<>();
        Map<Long, double[]> seg2Samples = new LinkedHashMap<>();
        Map<Long, Double> stwGcPauseByFrame = new LinkedHashMap<>();
        E2aLiveEvaluator.FastFlightAudit fastFlightAudit = E2aLiveEvaluator.FastFlightAudit.SKIPPED;

        try {
            if (!reuseRunning) {
                String task =
                        withVvl
                                ? ":voxelc-adapter:runClientVvl"
                                : ":voxelc-adapter:runClientWithAgent";
                launched =
                        CliSupport.spawnClient(
                                repoRoot,
                                task,
                                nonce,
                                size,
                                rd,
                                perfCompat,
                                Math.max(300, flightSeconds + 240),
                                1,
                                true);
                CliSupport.waitForInstanceFile(instanceFile, 150_000L);
            }
            CliSupport.LiveReadyResult ready =
                    CliSupport.waitForLiveReady(http, instanceFile, port, "E2A_LIVE", err);
            livePort = ready.livePort();
            if (ready.exitCode() != 0) {
                return ready.exitCode();
            }

            // Configure Clipmap horizon obeying engine's active CompiledLodPolicyTable maxActiveLod
            // (no forced LOD 3 leak).
            String bootStatus =
                    VoxelCDebugCli.get(http, livePort, "/api/automation/status", 15).body();
            int policyMaxLod =
                    VoxelCDebugCli.parseIntOpt(
                            args,
                            "--clipmap-max-lod",
                            VoxelCDebugCli.extractInt(bootStatus, "policyMaxActiveLod", 1));
            double x = 0.5;
            double y = 132.0;
            double z = 0.5 + zOffset;
            VoxelCDebugCli.post(
                    http,
                    livePort,
                    "/api/config",
                    "{\"clipmapMaxLod\":"
                            + policyMaxLod
                            + ",\"clipmapLodScale\":1.0,\"qualityErrorPx\":1.5,\"maxFrustumDistance\":"
                            + horizonChunks
                            + "}",
                    15);
            VoxelCDebugCli.post(
                    http,
                    livePort,
                    "/api/automation/pose",
                    String.format(
                            Locale.ROOT,
                            "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":0.0,\"pitch\":12.0,\"fov\":70,\"timeOfDay\":6000,\"weather\":\"clear\",\"tickFreeze\":false}",
                            x,
                            y,
                            z),
                    30);
            long postTeleportFrame =
                    ("warm".equals(flightMode) && settleMs > 0L)
                            ? CliSupport.queryLatestMetricFrame(http, livePort)
                            : -1L;
            CliSupport.awaitPoseDrain(http, livePort, settleMs);
            if ("warm".equals(flightMode) && settleMs > 0L) {
                boolean liveScale = settleMs >= 1_000L;
                long warmPollMs =
                        liveScale
                                ? WARMUP_DEFAULT_POLL_MS
                                : Math.min(WARMUP_DEFAULT_POLL_MS, Math.max(1L, settleMs / 4L));
                long dirtyQuietMs =
                        liveScale
                                ? WARMUP_DIRTY_QUIET_MS
                                : Math.min(WARMUP_DIRTY_QUIET_MS, Math.max(20L, settleMs * 2L));
                long warmMaxWaitMs =
                        liveScale
                                ? WARMUP_DEFAULT_MAX_WAIT_MS
                                : Math.min(
                                        WARMUP_DEFAULT_MAX_WAIT_MS,
                                        Math.max(500L, settleMs * 100L));
                awaitPostTeleportWarmup(
                        http,
                        livePort,
                        postTeleportFrame,
                        WARMUP_MIN_COLD_JVM_FRAMES,
                        WARMUP_MIN_POST_TELEPORT_FRAMES,
                        warmMaxWaitMs,
                        dirtyQuietMs,
                        warmPollMs,
                        err);
            }
            long seg1SkipUpTo = CliSupport.queryLatestMetricFrame(http, livePort);

            statusStart = VoxelCDebugCli.get(http, livePort, "/api/automation/status", 15).body();
            isaBody = VoxelCDebugCli.get(http, livePort, "/api/shader-isa", 20).body();
            maxHotVgpr = E2aLiveEvaluator.extractMaxHotVgpr(isaBody);
            maxLocalMemBytes = CliSupport.maxLocalMem(isaBody);
            clientPid = VoxelCDebugCli.extractLong(statusStart, "pid", -1L);

            E2aLiveEvaluator.Thresholds preCheck = E2aLiveEvaluator.Thresholds.DEFAULT;
            String preAbortReason =
                    failFast
                            ? detectPreFlightHardFailure(
                                    statusStart, withVvl, maxHotVgpr, maxLocalMemBytes, preCheck)
                            : null;
            if (preAbortReason != null) {
                err.println(
                        "[E2A_LIVE_FAST_FAIL] Aborting flight before Leg A due to hard static gate breach: "
                                + preAbortReason);
                statusEnd = statusStart;
                vvlErrors = VoxelCDebugCli.extractInt(statusEnd, "vvlVoxelCErrorCount", 0);
            } else {
                if (!jfrOutArg.isBlank() && clientPid > 0L) {
                    startJfr(clientPid, err);
                }

                // Leg A: horizontal flight (default 30 m/s elytra speed, outbound or --roundtrip)
                // with /api/metrics + Arena telemetry.
                double stepMeters = legASpeedMps / 10.0; // 10 Hz pose advance
                int flightSteps = flightSeconds * 10;
                int halfSteps = flightSteps / 2;
                long lod0EvictStart =
                        VoxelCDebugCli.extractLong(statusStart, "lod0PressureEvictionCount", 0L);
                boolean anyArenaPaused = statusStart.contains("\"arenaPaused\":true");
                int peakGenPoolPct =
                        VoxelCDebugCli.extractInt(statusStart, "generalPoolUtilPct", 0);
                int peakMidPendingNear = 0;
                int peakMidOverdueLod1 = 0;
                boolean midFlightAborted = false;
                for (int i = 0; i < flightSteps; i++) {
                    long stepStart = System.nanoTime();
                    boolean returnLeg = roundtrip && i >= halfSteps;
                    z += returnLeg ? -stepMeters : stepMeters;
                    double baseYaw = returnLeg ? 180.0 : 0.0;
                    double yaw = (baseYaw + (((i / 40) % 2 == 0) ? 0.0 : 12.0)) % 360.0;
                    String pose =
                            String.format(
                                    Locale.ROOT,
                                    "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":12.0,\"tickFreeze\":false}",
                                    x,
                                    y,
                                    z,
                                    yaw);
                    VoxelCDebugCli.post(http, livePort, "/api/automation/pose", pose, 15);
                    CliSupport.pollMetricsInto(http, livePort, seg1Samples, seg1SkipUpTo);
                    if (i > 0 && (i % 20) == 0) {
                        String midStatus =
                                VoxelCDebugCli.get(http, livePort, "/api/automation/status", 10)
                                        .body();
                        collectStwGcEvents(midStatus, stwGcPauseByFrame);
                        CliSupport.pollMetricsInto(http, livePort, seg1Samples, seg1SkipUpTo);
                        if (midStatus.contains("\"arenaPaused\":true")) {
                            anyArenaPaused = true;
                        }
                        peakGenPoolPct =
                                Math.max(
                                        peakGenPoolPct,
                                        VoxelCDebugCli.extractInt(
                                                midStatus, "generalPoolUtilPct", 0));
                        peakMidPendingNear =
                                Math.max(
                                        peakMidPendingNear,
                                        VoxelCDebugCli.extractInt(
                                                midStatus, "horizonPendingNearCount", 0));
                        peakMidOverdueLod1 =
                                Math.max(
                                        peakMidOverdueLod1,
                                        VoxelCDebugCli.extractInt(
                                                midStatus, "horizonOverdueLod1Count", 0));
                        long lod0EvictNow =
                                VoxelCDebugCli.extractLong(
                                        midStatus, "lod0PressureEvictionCount", lod0EvictStart);
                        if (failFast
                                && seg1Samples.size() >= preCheck.minSampleCount()
                                && VoxelCDebugCli.extractInt(midStatus, "vvlVoxelCErrorCount", 0)
                                        > preCheck.maxVvlErrors()) {
                            err.println(
                                    "[E2A_LIVE_FAST_FAIL] Aborting flight mid-Leg-A on live VVL error");
                            midFlightAborted = true;
                            break;
                        }
                        if (strictArena && (anyArenaPaused || lod0EvictNow > lod0EvictStart)) {
                            err.println(
                                    "[E2A_LIVE_FAST_FAIL] Arena pressure breach mid-flight (paused="
                                            + anyArenaPaused
                                            + ", lod0Evict="
                                            + (lod0EvictNow - lod0EvictStart)
                                            + ", peakGenPct="
                                            + peakGenPoolPct
                                            + ")");
                            strictArenaBreached = true;
                            midFlightAborted = true;
                            break;
                        }
                    }
                    sleepRemainder(stepStart, stepMs);
                }
                if (anyArenaPaused) {
                    err.println(
                            "[E2A_LIVE_ARENA_WARN] Arena admission paused during flight (peakGenPct="
                                    + peakGenPoolPct
                                    + "%)");
                }

                if (!midFlightAborted) {
                    // Leg B: Rapid 360-degree yaw sweep (20 steps x 18 deg = 360 deg).
                    for (int i = 0; i < 20; i++) {
                        long stepStart = System.nanoTime();
                        double yaw = (i * 18.0) % 360.0;
                        String pose =
                                String.format(
                                        Locale.ROOT,
                                        "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":10.0,\"tickFreeze\":false}",
                                        x,
                                        y,
                                        z,
                                        yaw);
                        VoxelCDebugCli.post(http, livePort, "/api/automation/pose", pose, 15);
                        CliSupport.pollMetricsInto(http, livePort, seg1Samples, seg1SkipUpTo);
                        sleepRemainder(stepStart, yawStepMs);
                    }

                    // Leg C: Teleport to Y=400 high-altitude open-sky, settle adaptively (excluded
                    // from steady metrics),
                    // then run dive down to Y=110.
                    VoxelCDebugCli.post(
                            http,
                            livePort,
                            "/api/automation/pose",
                            String.format(
                                    Locale.ROOT,
                                    "{\"x\":%.2f,\"y\":400.00,\"z\":%.2f,\"yaw\":35.0,\"pitch\":55.0,\"tickFreeze\":false}",
                                    x,
                                    z),
                            15);
                    CliSupport.awaitPoseDrain(http, livePort, settleMs);
                    long seg2SkipUpTo = CliSupport.queryLatestMetricFrame(http, livePort);
                    for (int i = 1; i <= 29; i++) {
                        long stepStart = System.nanoTime();
                        double diveY = 400.0 - i * 10.0;
                        double pitch = i < 5 ? 55.0 : 35.0;
                        String pose =
                                String.format(
                                        Locale.ROOT,
                                        "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":35.0,\"pitch\":%.2f,\"tickFreeze\":false}",
                                        x,
                                        diveY,
                                        z,
                                        pitch);
                        VoxelCDebugCli.post(http, livePort, "/api/automation/pose", pose, 15);
                        CliSupport.pollMetricsInto(http, livePort, seg2Samples, seg2SkipUpTo);
                        sleepRemainder(stepStart, stepMs);
                    }

                    CliSupport.awaitPoseDrain(http, livePort, settleMs);
                    CliSupport.pollMetricsInto(http, livePort, seg2Samples, seg2SkipUpTo);
                }

                // Lock steady-state perf/GC/VCLOD status strictly BEFORE Leg D so 90 m/s sprint &
                // GPU readbacks
                // never skew seg1/seg2 gcAllocMBps, vclodWriteAmp, or settled horizonHoleCount.
                statusEnd = VoxelCDebugCli.get(http, livePort, "/api/automation/status", 15).body();
                collectStwGcEvents(statusEnd, stwGcPauseByFrame);
                if (strictArena) {
                    long lod0EvictEnd =
                            VoxelCDebugCli.extractLong(
                                    statusEnd, "lod0PressureEvictionCount", lod0EvictStart);
                    if (anyArenaPaused
                            || statusEnd.contains("\"arenaPaused\":true")
                            || lod0EvictEnd > lod0EvictStart) {
                        strictArenaBreached = true;
                    }
                }
                isaBody = VoxelCDebugCli.get(http, livePort, "/api/shader-isa", 20).body();
                maxHotVgpr = E2aLiveEvaluator.extractMaxHotVgpr(isaBody);
                maxLocalMemBytes = CliSupport.maxLocalMem(isaBody);
                vvlErrors = VoxelCDebugCli.extractInt(statusEnd, "vvlVoxelCErrorCount", 0);

                // Leg D: Post-FPS high-speed sprint (default 90 m/s) + mid-flight forward audit +
                // immediate & settled
                // 180-degree turnaround audits (runs strictly AFTER seg1/seg2 FPS and statusEnd
                // lock).
                if (!midFlightAborted && !skipFlightAudit) {
                    double fastStartZ = "cold".equals(flightMode) ? (z + 32.0) : (0.5 + zOffset);
                    fastFlightAudit =
                            runFastFlightAndTurnaroundAudit(
                                    http,
                                    livePort,
                                    x,
                                    132.0,
                                    fastStartZ,
                                    fastSpeedMps,
                                    fastSeconds,
                                    stepMs,
                                    settleMs,
                                    peakMidPendingNear,
                                    peakMidOverdueLod1,
                                    err);
                    String postLegDStatus =
                            VoxelCDebugCli.get(http, livePort, "/api/automation/status", 15).body();
                    vvlErrors =
                            Math.max(
                                    vvlErrors,
                                    VoxelCDebugCli.extractInt(
                                            postLegDStatus, "vvlVoxelCErrorCount", 0));
                }

                if (!jfrOutArg.isBlank() && clientPid > 0L) {
                    Path jfrPath = Path.of(jfrOutArg).toAbsolutePath().normalize();
                    if (jfrPath.getParent() != null) {
                        Files.createDirectories(jfrPath.getParent());
                    }
                    stopJfr(clientPid, jfrPath, err);
                }

                if (runSemantic && !midFlightAborted) {
                    ByteArrayOutputStream semOut = new ByteArrayOutputStream();
                    int semRc =
                            ProbeCommand.handleSemanticProbe(
                                    http,
                                    livePort,
                                    List.of("--oracles", "B1,B2,B3,SPRINT_FOV,CAVE_BFS"),
                                    new PrintStream(semOut, true, StandardCharsets.UTF_8),
                                    err);
                    semanticOk = (semRc == 0);
                    String semBody = semOut.toString(StandardCharsets.UTF_8);
                    sprintFovRingChurn =
                            VoxelCDebugCli.extractInt(semBody, "ringTileChurnCount", 0);
                    underRoofLod1LeakCount =
                            VoxelCDebugCli.extractInt(semBody, "underRoofLod1LeakCount", 0);
                }
            }
        } finally {
            if (!keepRunning) {
                teardownVerified =
                        CliSupport.shutdownAndDestroy(
                                http,
                                livePort,
                                inst,
                                instanceFile,
                                launched,
                                "E2A_LIVE_TEARDOWN_WARN",
                                err);
                exitFlushMs = readExitFlushMs(repoRoot, clientPid);
            }
        }

        E2aLiveEvaluator.OfflineCacheAudit offlineCacheAudit =
                E2aLiveEvaluator.OfflineCacheAudit.SKIPPED;
        if (!keepRunning && teardownVerified && !skipOfflineAudit) {
            offlineCacheAudit = runPostFlushOfflineAudit(repoRoot, statusEnd, err);
        }

        E2aLiveEvaluator.Thresholds thresholds = E2aLiveEvaluator.Thresholds.DEFAULT;
        List<E2aLiveEvaluator.FrameRow> rawRows =
                new ArrayList<>(seg1Samples.size() + seg2Samples.size());
        for (Map.Entry<Long, double[]> e : seg1Samples.entrySet()) {
            long fi = e.getKey();
            double[] pair = e.getValue();
            rawRows.add(
                    new E2aLiveEvaluator.FrameRow(
                            "seg1", fi, pair[0], pair[1], stwGcPauseByFrame.getOrDefault(fi, 0.0)));
        }
        for (Map.Entry<Long, double[]> e : seg2Samples.entrySet()) {
            long fi = e.getKey();
            double[] pair = e.getValue();
            rawRows.add(
                    new E2aLiveEvaluator.FrameRow(
                            "seg2", fi, pair[0], pair[1], stwGcPauseByFrame.getOrDefault(fi, 0.0)));
        }
        E2aLiveEvaluator.RawFrameStats rawStats =
                E2aLiveEvaluator.computeRawFrameStats(rawRows, thresholds);

        long t0 = VoxelCDebugCli.extractLong(statusStart, "timestampNanos", 0L);
        long t1 = VoxelCDebugCli.extractLong(statusEnd, "timestampNanos", 0L);
        double elapsedSec = Math.max(0.001, (t1 - t0) / 1_000_000_000.0);
        long alloc0 = VoxelCDebugCli.extractLong(statusStart, "totalAllocatedBytes", 0L);
        long alloc1 = VoxelCDebugCli.extractLong(statusEnd, "totalAllocatedBytes", 0L);
        double jvmTotalAllocMBps =
                Math.max(0.0, (alloc1 - alloc0) / (1024.0 * 1024.0) / elapsedSec);
        long vcAlloc0 = VoxelCDebugCli.extractLong(statusStart, "voxelcClientAllocatedBytes", -1L);
        long vcAlloc1 = VoxelCDebugCli.extractLong(statusEnd, "voxelcClientAllocatedBytes", -1L);
        double gcAllocMBps =
                (vcAlloc0 >= 0L && vcAlloc1 >= vcAlloc0)
                        ? Math.max(0.0, (vcAlloc1 - vcAlloc0) / (1024.0 * 1024.0) / elapsedSec)
                        : jvmTotalAllocMBps;

        long deltaGcCount =
                Math.max(0L, extractStwGcCount(statusEnd) - extractStwGcCount(statusStart));
        long deltaGcTimeMs =
                Math.max(0L, extractStwGcTimeMs(statusEnd) - extractStwGcTimeMs(statusStart));
        String gcName = CliSupport.extractStr(statusEnd, "gcName", "");

        long deltaWritten =
                Math.max(
                        0L,
                        VoxelCDebugCli.extractLong(statusEnd, "vclodBytesWritten", 0L)
                                - VoxelCDebugCli.extractLong(statusStart, "vclodBytesWritten", 0L));
        long deltaGen =
                Math.max(
                        0L,
                        VoxelCDebugCli.extractLong(statusEnd, "vclodBytesGenerated", 0L)
                                - VoxelCDebugCli.extractLong(
                                        statusStart, "vclodBytesGenerated", 0L));
        double vclodWriteAmp = deltaGen > 0L ? ((double) deltaWritten / (double) deltaGen) : 0.0;

        long vramUsedBytes =
                Math.max(0L, VoxelCDebugCli.extractLong(statusEnd, "vramUsedBytes", 0L));
        double vramUsedMiB = vramUsedBytes / (1024.0 * 1024.0);
        int horizonHoleCount = VoxelCDebugCli.extractInt(statusEnd, "horizonHoleCount", 0);
        if (horizonHoleCount > 0) {
            err.printf(
                    Locale.ROOT,
                    "[HORIZON_HOLE_DETAIL] total=%d pendingNear=%d overdueLod1=%d dirtyRegions=%d terrainPending=%d%n",
                    horizonHoleCount,
                    VoxelCDebugCli.extractInt(statusEnd, "horizonPendingNearCount", -1),
                    VoxelCDebugCli.extractInt(statusEnd, "horizonOverdueLod1Count", -1),
                    VoxelCDebugCli.extractInt(statusEnd, "vclodDirtyRegions", -1),
                    VoxelCDebugCli.extractInt(statusEnd, "terrainPendingCount", -1));
        }
        int liveThreads = VoxelCDebugCli.extractInt(statusEnd, "liveThreadCount", 0);
        int vpW = VoxelCDebugCli.extractInt(statusEnd, "viewportWidth", 2560);
        int vpH = VoxelCDebugCli.extractInt(statusEnd, "viewportHeight", 1440);
        boolean vvlEnabled = CliSupport.extractBool(statusEnd, "vvlEnabled", withVvl);
        boolean debugAllocatorEnabled =
                CliSupport.extractBool(statusEnd, "debugAllocatorEnabled", withVvl);
        boolean perturbedByVvl = withVvl || vvlEnabled || debugAllocatorEnabled;
        boolean enableVsync = CliSupport.extractBool(statusEnd, "enableVsync", false);
        int maxFps = VoxelCDebugCli.extractInt(statusEnd, "maxFps", 0);
        String clientNonce =
                CliSupport.extractStr(
                        statusEnd, "e2aNonce", CliSupport.extractStr(statusStart, "e2aNonce", ""));
        String gitHead = CliSupport.runGit(repoRoot, "rev-parse", "HEAD").trim();
        String dirtyDiffSha = computeDirtyWorktreeSha(repoRoot);

        E2aLiveEvaluator.LiveMetrics metrics =
                new E2aLiveEvaluator.LiveMetrics(
                        clientNonce,
                        clientPid,
                        gitHead,
                        dirtyDiffSha,
                        perfCompat,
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
                        vpW,
                        vpH,
                        rd,
                        horizonChunks,
                        rawStats.sampleCount(),
                        rawStats.droppedFrameCount(),
                        liveThreads,
                        rawStats.onePercentLowFps(),
                        rawStats.pointOnePercentLowFps(),
                        rawStats.frameSpikesOver50Ms(),
                        rawStats.voxelcAttributedSpikesOver50Ms(),
                        rawStats.stwGcCoincidentSpikesOver50Ms(),
                        rawStats.rtVoxelCP99Ms(),
                        rawStats.rtVoxelCMaxMs(),
                        gcAllocMBps,
                        jvmTotalAllocMBps,
                        deltaGcCount,
                        deltaGcTimeMs,
                        deltaWritten,
                        deltaGen,
                        vclodWriteAmp,
                        exitFlushMs,
                        vramUsedMiB,
                        horizonHoleCount,
                        vvlErrors,
                        maxHotVgpr,
                        maxLocalMemBytes,
                        runSemantic,
                        semanticOk,
                        teardownVerified,
                        fastFlightAudit,
                        offlineCacheAudit,
                        sprintFovRingChurn,
                        underRoofLod1LeakCount,
                        strictArenaBreached);
        E2aLiveEvaluator.Verdict verdict =
                E2aLiveEvaluator.evaluate(metrics, thresholds, nonce, gitHead, dirtyDiffSha);

        if (verdictPath.getParent() != null) {
            Files.createDirectories(verdictPath.getParent());
        }
        String framesCsvName = sidecarFileName(verdictPath, "frames.csv");
        String envJsonName = sidecarFileName(verdictPath, "env.json");
        Path framesCsvPath = verdictPath.resolveSibling(framesCsvName);
        Path envJsonPath = verdictPath.resolveSibling(envJsonName);
        String framesCsvText = E2aLiveEvaluator.formatFramesCsv(rawRows);
        String framesCsvSha = CliSupport.sha256Hex(framesCsvText);
        String envJsonText =
                E2aLiveEvaluator.serializeEnvJson(metrics, framesCsvName, framesCsvSha) + "\n";
        String envJsonSha = CliSupport.sha256Hex(envJsonText);
        Files.writeString(framesCsvPath, framesCsvText, StandardCharsets.UTF_8);
        Files.writeString(envJsonPath, envJsonText, StandardCharsets.UTF_8);

        verdict = verdict.withArtifacts(framesCsvName, envJsonName, framesCsvSha, envJsonSha);
        String verdictJson = verdict.toJson();
        Files.writeString(verdictPath, verdictJson + "\n", StandardCharsets.UTF_8);
        out.println(verdictJson);
        if (!verdict.passed() && !baselineOnly) {
            if (verdict.verdictState() == E2aLiveEvaluator.VerdictState.INCONCLUSIVE_HOST_NOISE) {
                err.println(
                        "[E2A_LIVE_INCONCLUSIVE_HOST_NOISE] Host/STW-GC noise blocked sign-off: "
                                + verdict.failedGates()
                                + " ("
                                + verdictPath
                                + ")");
                return verdict.verdictState().exitCode();
            }
            err.println(
                    "[E2A_LIVE_FAILED] Failed gates: "
                            + verdict.failedGates()
                            + " ("
                            + verdictPath
                            + ")");
            return verdict.verdictState().exitCode();
        }
        return 0;
    }

    /**
     * Mechanically validates a persisted Lane-4 ({@code e2a_live_verdict.json} + raw bundle) or
     * Lane-2 verdict.
     */
    static int handleVerifyVerdict(
            Path repoRoot, List<String> args, PrintStream out, PrintStream err) throws Exception {
        String rawPath = "build/reports/e2a/e2a_live_verdict.json";
        String expectedNonce = "";
        String baseSha = "";
        boolean allowDirty = false;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if ("--nonce".equals(a) && i + 1 < args.size()) {
                expectedNonce = args.get(++i);
            } else if ("--base".equals(a) && i + 1 < args.size()) {
                baseSha = args.get(++i);
            } else if ("--allow-dirty".equals(a)) {
                allowDirty = true;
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
        String liveHead = CliSupport.runGit(repoRoot, "rev-parse", "HEAD").trim();
        String liveDirtySha = computeDirtyWorktreeSha(repoRoot);
        List<String> requiredDomains = List.of();
        if (!baseSha.isBlank()) {
            String trimmedBase = baseSha.trim();
            if (trimmedBase.startsWith("-")) {
                err.println("[VERIFY_VERDICT_FAILED] Invalid --base ref: " + baseSha);
                return 1;
            }
            CliSupport.GitResult diffRes =
                    allowDirty
                            ? CliSupport.runGitWithExit(
                                    repoRoot, "diff", "--name-only", trimmedBase, "--")
                            : CliSupport.runGitWithExit(
                                    repoRoot, "diff", "--name-only", trimmedBase, liveHead, "--");
            if (diffRes.exitCode() != 0) {
                err.println(
                        "[VERIFY_VERDICT_FAILED] git diff failed (exit "
                                + diffRes.exitCode()
                                + ") for --base "
                                + trimmedBase);
                return 1;
            }
            List<String> changed = new ArrayList<>();
            for (String line : diffRes.stdout().split("\\R")) {
                if (!line.isBlank()) {
                    changed.add(line.trim());
                }
            }
            if (allowDirty) {
                CliSupport.GitResult untracked =
                        CliSupport.runGitWithExit(
                                repoRoot, "ls-files", "--others", "--exclude-standard");
                if (untracked.exitCode() == 0) {
                    for (String line : untracked.stdout().split("\\R")) {
                        if (!line.isBlank()) {
                            changed.add(line.trim());
                        }
                    }
                }
            }
            requiredDomains =
                    changed.isEmpty()
                            ? List.of("EMPTY_DIFF")
                            : E2aScopeClassifier.classify(changed, false).domains();
        }
        List<String> failures =
                E2aLiveEvaluator.verifyVerdictBundle(
                        verdictPath,
                        expectedNonce,
                        liveHead,
                        liveDirtySha,
                        allowDirty,
                        requiredDomains);
        int samples = VoxelCDebugCli.extractInt(json, "sampleCount", 0);
        boolean ok = failures.isEmpty();
        out.println(
                "{\"ok\":"
                        + ok
                        + ",\"signoffVerified\":"
                        + (ok && !allowDirty)
                        + ",\"allowDirty\":"
                        + allowDirty
                        + ",\"verdictPath\":"
                        + VoxelCDebugCli.quote(verdictPath.toString())
                        + ",\"gitHead\":"
                        + VoxelCDebugCli.quote(liveHead)
                        + ",\"dirtyDiffSha\":"
                        + VoxelCDebugCli.quote(liveDirtySha)
                        + ",\"sampleCount\":"
                        + samples
                        + ",\"failures\":"
                        + CliSupport.quoteStringList(failures)
                        + "}");
        if (!ok) {
            err.println("[VERIFY_VERDICT_FAILED] Invalid/stale verdict: " + failures);
            return 1;
        }
        return 0;
    }

    /**
     * Reads exact PID-matched {@code exitFlushMs} from {@code last_close_metrics.json} (with
     * PID-tagged log fallback).
     */
    static double readExitFlushMs(Path repoRoot, long expectedPid) {
        Path sidecar =
                repoRoot.resolve("voxelc-adapter/run/cache/voxelc/lod/last_close_metrics.json");
        try {
            if (Files.isRegularFile(sidecar)) {
                String json = Files.readString(sidecar, StandardCharsets.UTF_8);
                long filePid = VoxelCDebugCli.extractLong(json, "pid", -1L);
                if (expectedPid <= 0L || filePid == expectedPid) {
                    double v = CliSupport.extractDouble(json, "exitFlushMs", -1.0);
                    if (v >= 0.0) {
                        return v;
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

    /**
     * Returns {@code "clean"} when worktree has zero tracked or untracked changes; else hashes
     * both.
     */
    static String computeDirtyWorktreeSha(Path repoRoot) throws IOException, InterruptedException {
        String trackedDiff = CliSupport.runGit(repoRoot, "diff", "HEAD");
        String status =
                CliSupport.runGit(repoRoot, "status", "--porcelain", "--untracked-files=all");
        if (trackedDiff.isBlank() && status.isBlank()) {
            return "clean";
        }
        return CliSupport.sha256Hex(trackedDiff + "\n--STATUS--\n" + status);
    }

    private static String sidecarFileName(Path verdictPath, String defaultName) {
        String name = verdictPath.getFileName() != null ? verdictPath.getFileName().toString() : "";
        if ("e2a_live_verdict.json".equals(name) || name.isBlank()) {
            return defaultName;
        }
        String stem = name.endsWith(".json") ? name.substring(0, name.length() - 5) : name;
        return stem + "_" + defaultName;
    }

    private static long extractStwGcCount(String statusJson) {
        long stw = VoxelCDebugCli.extractLong(statusJson, "stwGcCollectionCount", -1L);
        return stw >= 0L ? stw : VoxelCDebugCli.extractLong(statusJson, "gcCollectionCount", 0L);
    }

    private static long extractStwGcTimeMs(String statusJson) {
        long stw = VoxelCDebugCli.extractLong(statusJson, "stwGcCollectionTimeMs", -1L);
        return stw >= 0L ? stw : VoxelCDebugCli.extractLong(statusJson, "gcCollectionTimeMs", 0L);
    }

    @SuppressWarnings("unchecked")
    private static void collectStwGcEvents(String statusJson, Map<Long, Double> outPauseByFrame) {
        if (statusJson == null || !statusJson.contains("\"stwGcRecentEvents\"")) {
            return;
        }
        Map<String, Object> root = CliSupport.parseJsonObject(statusJson);
        Map<String, Object> host = CliSupport.jsonObj(root, "hostTelemetry");
        List<Object> events =
                CliSupport.jsonList(host.isEmpty() ? root : host, "stwGcRecentEvents");
        for (Object item : events) {
            if (item instanceof Map<?, ?> rawMap) {
                Map<String, Object> ev = (Map<String, Object>) rawMap;
                long fi = CliSupport.jsonLong(ev, "frameIndex", -1L);
                double durMs = CliSupport.jsonDouble(ev, "durationMs", 0.0);
                if (fi >= 0L && durMs > 0.0) {
                    outPauseByFrame.merge(fi, durMs, Math::max);
                }
            }
        }
    }

    static String detectPreFlightHardFailure(
            String statusJson,
            boolean allowVvlDiagnostic,
            int maxHotVgpr,
            long maxLocalMemBytes,
            E2aLiveEvaluator.Thresholds thresholds) {
        boolean vvlOn = CliSupport.extractBool(statusJson, "vvlEnabled", false);
        boolean dbgAlloc = CliSupport.extractBool(statusJson, "debugAllocatorEnabled", false);
        if (!allowVvlDiagnostic && (vvlOn || dbgAlloc)) {
            return "perturbedByVvl";
        }
        if (CliSupport.extractBool(statusJson, "enableVsync", false)) {
            return "enableVsync";
        }
        int maxFps = VoxelCDebugCli.extractInt(statusJson, "maxFps", 0);
        if (maxFps > 0 && maxFps < E2aGateThresholds.MIN_UNCAPPED_MAX_FPS) {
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

    private static void startJfr(long pid, PrintStream err) {
        try {
            Process p =
                    new ProcessBuilder(
                                    "jcmd",
                                    Long.toString(pid),
                                    "JFR.start",
                                    "name=voxelc_e2a_live",
                                    "settings=profile")
                            .redirectErrorStream(true)
                            .start();
            p.waitFor();
        } catch (Exception ex) {
            err.println("[E2A_LIVE] jcmd JFR.start skipped: " + ex.getMessage());
        }
    }

    private static void stopJfr(long pid, Path jfrOut, PrintStream err) {
        try {
            Process p =
                    new ProcessBuilder(
                                    "jcmd",
                                    Long.toString(pid),
                                    "JFR.stop",
                                    "name=voxelc_e2a_live",
                                    "filename=" + jfrOut)
                            .redirectErrorStream(true)
                            .start();
            p.waitFor();
        } catch (Exception ex) {
            err.println("[E2A_LIVE] jcmd JFR.stop skipped: " + ex.getMessage());
        }
    }

    private static E2aLiveEvaluator.FastFlightAudit runFastFlightAndTurnaroundAudit(
            HttpClient http,
            int port,
            double x,
            double y,
            double startZ,
            double fastSpeedMps,
            int fastSeconds,
            long stepMs,
            long settleMs,
            int initialPeakPendingNear,
            int initialPeakOverdueLod1,
            PrintStream err)
            throws Exception {
        int peakPendingNear = initialPeakPendingNear;
        int peakOverdueLod1 = initialPeakOverdueLod1;
        VoxelCDebugCli.post(
                http,
                port,
                "/api/automation/pose",
                String.format(
                        Locale.ROOT,
                        "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":0.0,\"pitch\":22.0,\"tickFreeze\":false}",
                        x,
                        y,
                        startZ),
                15);
        CliSupport.awaitPoseDrain(http, port, settleMs);

        double curZ = startZ;
        double stepMeters = fastSpeedMps / 10.0;
        int fastSteps = fastSeconds * 10;
        for (int i = 1; i <= fastSteps; i++) {
            long stepStart = System.nanoTime();
            curZ += stepMeters;
            VoxelCDebugCli.post(
                    http,
                    port,
                    "/api/automation/pose",
                    String.format(
                            Locale.ROOT,
                            "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":0.0,\"pitch\":22.0,\"tickFreeze\":false}",
                            x,
                            y,
                            curZ),
                    15);
            if ((i % 10) == 0) {
                String mid = VoxelCDebugCli.get(http, port, "/api/automation/status", 10).body();
                peakPendingNear =
                        Math.max(
                                peakPendingNear,
                                VoxelCDebugCli.extractInt(mid, "horizonPendingNearCount", 0));
                peakOverdueLod1 =
                        Math.max(
                                peakOverdueLod1,
                                VoxelCDebugCli.extractInt(mid, "horizonOverdueLod1Count", 0));
            }
            sleepRemainder(stepStart, stepMs);
        }

        // 1) Mid-flight forward audit (no settle): checks approaching L1..L3 ring progression and
        // zero sky holes.
        String fwdAudit =
                VoxelCDebugCli.post(
                                http,
                                port,
                                "/api/inspect/frame-audit",
                                "{\"label\":\"e2a_live_fast_fwd\",\"strict360\":false}",
                                40)
                        .body();
        int fwdHolePx = VoxelCDebugCli.extractInt(fwdAudit, "interiorSkyHolePixelCount", 0);
        int fwdSeamMoatPx = VoxelCDebugCli.extractInt(fwdAudit, "seamMoatSkyPixelCount", 0);
        int fwdRingMis = VoxelCDebugCli.extractInt(fwdAudit, "lodRingMismatchSlotCount", 0);
        int fwdMissingCols = VoxelCDebugCli.extractInt(fwdAudit, "missingColumns", 0);
        int fwdSentinelSlots = VoxelCDebugCli.extractInt(fwdAudit, "sentinelMaterialSlotCount", 0);
        int fwdSentinelQuads = VoxelCDebugCli.extractInt(fwdAudit, "sentinelMaterialQuadCount", 0);
        if (fwdHolePx > 0
                || fwdSeamMoatPx > 0
                || fwdMissingCols > 0
                || fwdRingMis > E2aLiveEvaluator.Thresholds.MAX_FAST_FLIGHT_FWD_RING_MIS) {
            logHoleClusterDiagnostic(http, port, "e2a_live_fast_fwd", fwdAudit, err);
        }

        // 2) Immediate 180-degree turnaround audit: catches missing subchunks & fragmented LOD 1
        // behind player.
        VoxelCDebugCli.post(
                http,
                port,
                "/api/automation/pose",
                String.format(
                        Locale.ROOT,
                        "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":180.0,\"pitch\":22.0,\"tickFreeze\":false}",
                        x,
                        y,
                        curZ),
                15);
        if (stepMs > 0L) {
            Thread.sleep(Math.min(150L, Math.max(50L, stepMs)));
        }
        String backImmAudit =
                VoxelCDebugCli.post(
                                http,
                                port,
                                "/api/inspect/frame-audit",
                                "{\"label\":\"e2a_live_turnaround_immediate\",\"strict360\":false,\"checkUnbakedMoats\":true}",
                                40)
                        .body();
        int turnHolePx = VoxelCDebugCli.extractInt(backImmAudit, "interiorSkyHolePixelCount", 0);
        int turnSeamMoatPx = VoxelCDebugCli.extractInt(backImmAudit, "seamMoatSkyPixelCount", 0);
        int turnRingMis = VoxelCDebugCli.extractInt(backImmAudit, "lodRingMismatchSlotCount", 0);
        int turnMissingCols = VoxelCDebugCli.extractInt(backImmAudit, "missingColumns", 0);
        int turnStaleLod0 =
                VoxelCDebugCli.extractInt(backImmAudit, "outsideRdStaleLod0SlotCount", 0);
        int turnSentinelSlots =
                VoxelCDebugCli.extractInt(backImmAudit, "sentinelMaterialSlotCount", 0);
        int turnSentinelQuads =
                VoxelCDebugCli.extractInt(backImmAudit, "sentinelMaterialQuadCount", 0);
        if (turnHolePx > 0 || turnSeamMoatPx > 0 || turnMissingCols > 0) {
            logHoleClusterDiagnostic(
                    http, port, "e2a_live_turnaround_immediate", backImmAudit, err);
        }

        // 3) Settled 180-degree turnaround audit (2.0s): catches permanent fragmented L1, water
        // slits, and stuck LOD rings.
        if (settleMs > 0L) {
            Thread.sleep(Math.max(2000L, settleMs));
        }
        String backSettledAudit =
                VoxelCDebugCli.post(
                                http,
                                port,
                                "/api/inspect/frame-audit",
                                "{\"label\":\"e2a_live_turnaround_settled\",\"strict360\":false,\"checkUnbakedMoats\":true}",
                                40)
                        .body();
        int setHolePx = VoxelCDebugCli.extractInt(backSettledAudit, "interiorSkyHolePixelCount", 0);
        int setSeamMoatPx = VoxelCDebugCli.extractInt(backSettledAudit, "seamMoatSkyPixelCount", 0);
        int setRingMis = VoxelCDebugCli.extractInt(backSettledAudit, "lodRingMismatchSlotCount", 0);
        int setMissingCols = VoxelCDebugCli.extractInt(backSettledAudit, "missingColumns", 0);
        int setStaleLod0 =
                VoxelCDebugCli.extractInt(backSettledAudit, "outsideRdStaleLod0SlotCount", 0);
        int setSentinelSlots =
                VoxelCDebugCli.extractInt(backSettledAudit, "sentinelMaterialSlotCount", 0);
        int setSentinelQuads =
                VoxelCDebugCli.extractInt(backSettledAudit, "sentinelMaterialQuadCount", 0);
        int sentinelMaterialSlots =
                Math.max(fwdSentinelSlots, Math.max(turnSentinelSlots, setSentinelSlots));
        int sentinelMaterialQuads =
                Math.max(fwdSentinelQuads, Math.max(turnSentinelQuads, setSentinelQuads));
        if (setHolePx > 0
                || setSeamMoatPx > 0
                || setRingMis > 0
                || setMissingCols > 0
                || setStaleLod0 > 0) {
            logHoleClusterDiagnostic(
                    http, port, "e2a_live_turnaround_settled", backSettledAudit, err);
        }

        if (fwdHolePx > 0
                || fwdRingMis > E2aLiveEvaluator.Thresholds.MAX_FAST_FLIGHT_FWD_RING_MIS
                || turnHolePx > 0
                || turnMissingCols > 0
                || setHolePx > 0
                || setRingMis > 0
                || setMissingCols > 0
                || setStaleLod0 > 0
                || sentinelMaterialSlots > 0
                || sentinelMaterialQuads > 0) {
            err.printf(
                    Locale.ROOT,
                    "[E2A_LIVE_FLIGHT_AUDIT] speed=%.0fm/s fwd(hole=%d,moat=%d,ringMis=%d,missCol=%d) "
                            + "turnImm(hole=%d,moat=%d,ringMis=%d,missCol=%d,staleL0=%d) "
                            + "turnSettled(hole=%d,moat=%d,ringMis=%d,missCol=%d,staleL0=%d) "
                            + "sentinel(slots=%d,quads=%d)%n",
                    fastSpeedMps,
                    fwdHolePx,
                    fwdSeamMoatPx,
                    fwdRingMis,
                    fwdMissingCols,
                    turnHolePx,
                    turnSeamMoatPx,
                    turnRingMis,
                    turnMissingCols,
                    turnStaleLod0,
                    setHolePx,
                    setSeamMoatPx,
                    setRingMis,
                    setMissingCols,
                    setStaleLod0,
                    sentinelMaterialSlots,
                    sentinelMaterialQuads);
        }
        return new E2aLiveEvaluator.FastFlightAudit(
                true,
                fastSpeedMps,
                fastSeconds,
                peakPendingNear,
                peakOverdueLod1,
                fwdHolePx,
                fwdSeamMoatPx,
                fwdRingMis,
                fwdMissingCols,
                turnHolePx,
                turnSeamMoatPx,
                turnRingMis,
                turnMissingCols,
                turnStaleLod0,
                setHolePx,
                setSeamMoatPx,
                setRingMis,
                setMissingCols,
                setStaleLod0,
                sentinelMaterialSlots,
                sentinelMaterialQuads);
    }

    private static void logHoleClusterDiagnostic(
            HttpClient http, int port, String label, String auditJson, PrintStream err) {
        int idx = auditJson.indexOf("\"holeClusters\"");
        if (idx >= 0) {
            int end = Math.min(auditJson.length(), idx + 360);
            String snippet = auditJson.substring(idx, end);
            err.printf(Locale.ROOT, "[E2A_LIVE_HOLE_DETAIL] %s %s%n", label, snippet);
            int cx = VoxelCDebugCli.extractInt(snippet, "centerX", -1);
            int cy = VoxelCDebugCli.extractInt(snippet, "centerY", -1);
            int minX = VoxelCDebugCli.extractInt(snippet, "minX", cx);
            int maxX = VoxelCDebugCli.extractInt(snippet, "maxX", cx);
            int minY = VoxelCDebugCli.extractInt(snippet, "minY", cy);
            int maxY = VoxelCDebugCli.extractInt(snippet, "maxY", cy);
            if (cx >= 0 && cy >= 0) {
                try {
                    String xray =
                            VoxelCDebugCli.post(
                                            http,
                                            port,
                                            "/api/inspect/pixel",
                                            String.format(
                                                    Locale.ROOT,
                                                    "{\"pixels\":[[%d,%d],[%d,%d],[%d,%d],[%d,%d],[%d,%d]],\"compact\":true}",
                                                    cx,
                                                    cy,
                                                    cx,
                                                    Math.max(0, minY - 4),
                                                    cx,
                                                    maxY + 4,
                                                    Math.max(0, minX - 4),
                                                    cy,
                                                    maxX + 4,
                                                    cy),
                                            20)
                                    .body();
                    err.printf(
                            Locale.ROOT,
                            "[E2A_LIVE_HOLE_XRAY] %s (%d,%d) %s%n",
                            label,
                            cx,
                            cy,
                            summarizeBatchXray(xray));
                } catch (Exception ex) {
                    err.printf(
                            Locale.ROOT,
                            "[E2A_LIVE_HOLE_XRAY_WARN] %s %s%n",
                            label,
                            ex.getMessage());
                }
            }
        }
        int liIdx = auditJson.indexOf("\"lodIntegrity\"");
        if (liIdx >= 0) {
            int liEnd = Math.min(auditJson.length(), liIdx + 500);
            err.printf(
                    Locale.ROOT,
                    "[E2A_LIVE_LOD_INTEGRITY] %s %s%n",
                    label,
                    auditJson.substring(liIdx, liEnd));
        }
        CliSupport.captureFourLayerForensics(http, port, label, auditJson, err);
    }

    private static E2aLiveEvaluator.OfflineCacheAudit runPostFlushOfflineAudit(
            Path repoRoot, String statusJson, PrintStream err) {
        try {
            String worldName =
                    CliSupport.extractStr(statusJson, "activeWorldName", "voxelc_autotest_terrain");
            if (worldName.isBlank()) {
                worldName = "voxelc_autotest_terrain";
            }
            Path lodRoot = repoRoot.resolve("voxelc-adapter/run/cache/voxelc/lod");
            Path worldPy = lodRoot.resolve("sp_" + worldName + "__minecraft_overworld/pyramid_v5");
            if (!Files.isDirectory(worldPy)) {
                worldPy = lodRoot.resolve(worldName + "/pyramid_v5");
            }
            if (!Files.isDirectory(worldPy)) {
                return E2aLiveEvaluator.OfflineCacheAudit.SKIPPED;
            }
            try {
                ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
                ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
                int rc =
                        VoxelCDebugCli.runDebugCoreMain(
                                repoRoot,
                                "dev.voxelc.debug.core.offline.VclodInspectCli",
                                List.of("audit", worldPy.toString()),
                                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                                false);
                String json = outBuf.toString(StandardCharsets.UTF_8).trim();
                Map<String, Object> parsed = CliSupport.parseJsonObject(json);
                if (rc != 0 || !Boolean.TRUE.equals(parsed.get("ok"))) {
                    String errText = errBuf.toString(StandardCharsets.UTF_8).trim();
                    err.println("[E2A_LIVE_OFFLINE_AUDIT_FAIL] rc=" + rc + " err=" + errText);
                    return E2aLiveEvaluator.OfflineCacheAudit.failed(
                            worldPy.toString(),
                            "cli_rc=" + rc + (errText.isEmpty() ? "" : ":" + errText));
                }
                int staleEpoch = CliSupport.jsonInt(parsed, "staleEpochCount", 0);
                int strataBreak = CliSupport.jsonInt(parsed, "verticalStrataBreakCount", 0);
                int waterStep = CliSupport.jsonInt(parsed, "crossLodWaterElevationStepCount", 0);
                int orphans = CliSupport.jsonInt(parsed, "rollupOrphanCount", 0);
                int zeroLight = CliSupport.jsonInt(parsed, "zeroLightSurfaceCount", 0);
                int sentinelMaterialQuads =
                        CliSupport.jsonInt(parsed, "sentinelMaterialQuadCount", 0);
                long durMs = CliSupport.jsonLong(parsed, "durationMs", 0L);
                List<String> samples = new ArrayList<>();
                Map<String, Integer> perKind = new LinkedHashMap<>();
                for (Object rawItem : CliSupport.jsonList(parsed, "sampleDefects")) {
                    if (samples.size() >= 12) {
                        break;
                    }
                    if (rawItem instanceof Map<?, ?> itemMap) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> d = (Map<String, Object>) itemMap;
                        String kind = CliSupport.jsonStr(d, "kind", "DEFECT");
                        int count = perKind.getOrDefault(kind, 0);
                        if (count < 3) {
                            perKind.put(kind, count + 1);
                            samples.add(
                                    kind
                                            + "@"
                                            + CliSupport.jsonInt(d, "cx", 0)
                                            + ","
                                            + CliSupport.jsonInt(d, "sy", 0)
                                            + ","
                                            + CliSupport.jsonInt(d, "cz", 0));
                        }
                    }
                }
                return new E2aLiveEvaluator.OfflineCacheAudit(
                        true,
                        worldPy.toString(),
                        staleEpoch,
                        strataBreak,
                        waterStep,
                        orphans,
                        zeroLight,
                        durMs,
                        samples,
                        "",
                        sentinelMaterialQuads);
            } catch (Exception ex) {
                err.println("[E2A_LIVE_OFFLINE_AUDIT_FAIL] " + ex.getMessage());
                return E2aLiveEvaluator.OfflineCacheAudit.failed(
                        worldPy.toString(), ex.getMessage());
            }
        } catch (Exception ex) {
            err.println("[E2A_LIVE_OFFLINE_AUDIT_FAIL] " + ex.getMessage());
            return E2aLiveEvaluator.OfflineCacheAudit.failed("", ex.getMessage());
        }
    }

    private static String summarizeBatchXray(String xrayJson) {
        if (xrayJson == null || xrayJson.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(256);
        int pos = 0;
        int count = 0;
        while (count < 8) {
            int next = xrayJson.indexOf("\"pixelX\":", pos);
            if (next < 0) {
                break;
            }
            int end = xrayJson.indexOf("\"pixelX\":", next + 9);
            String chunk = end > 0 ? xrayJson.substring(next, end) : xrayJson.substring(next);
            int px = VoxelCDebugCli.extractInt(chunk, "pixelX", -1);
            int py = VoxelCDebugCli.extractInt(chunk, "pixelY", -1);
            boolean sky = CliSupport.extractBool(chunk, "isSky", false);
            int sx = VoxelCDebugCli.extractInt(chunk, "sectionX", 0);
            int sy = VoxelCDebugCli.extractInt(chunk, "sectionY", 0);
            int sz = VoxelCDebugCli.extractInt(chunk, "sectionZ", 0);
            int lod = VoxelCDebugCli.extractInt(chunk, "clipmapLod", -1);
            double wy = CliSupport.extractDouble(chunk, "worldY", 0.0);
            if (count > 0) {
                sb.append(" | ");
            }
            if (sky) {
                sb.append(String.format(Locale.ROOT, "(%d,%d)=SKY", px, py));
            } else {
                sb.append(
                        String.format(
                                Locale.ROOT,
                                "(%d,%d)=sec(%d,%d,%d)L%d y=%.2f",
                                px,
                                py,
                                sx,
                                sy,
                                sz,
                                lod,
                                wy));
            }
            count++;
            if (end < 0) {
                break;
            }
            pos = end;
        }
        return sb.toString();
    }

    /**
     * Waits after the initial setup teleport until both the relative post-teleport warmup window
     * (preserving the cold-JVM C2 floor) and post-teleport streaming / old-location {@code .vclod5}
     * dirty-page flushes have converged, bounded by {@code maxWaitMs}.
     */
    static boolean awaitPostTeleportWarmup(
            HttpClient http,
            int port,
            long initialPostTeleportFrame,
            long minColdJvmFrames,
            long minPostTeleportFrames,
            long maxWaitMs,
            long dirtyQuietMs,
            long pollIntervalMs,
            PrintStream err)
            throws InterruptedException {
        long startNs = System.nanoTime();
        long deadlineNs = startNs + Math.max(1L, maxWaitMs) * 1_000_000L;
        long dirtyQuietNs = Math.max(0L, dirtyQuietMs) * 1_000_000L;
        long pollMs = Math.max(1L, pollIntervalMs);

        long anchorFrame = initialPostTeleportFrame;
        long latestFrame = initialPostTeleportFrame;
        long targetFrame =
                anchorFrame >= 0L
                        ? Math.max(minColdJvmFrames, anchorFrame + minPostTeleportFrames)
                        : minColdJvmFrames;
        int lastDirtyRegions = -1;
        long lastBytesWritten = -1L;
        long lastDirtyActivityNs = startNs;
        int lastTerrainPending = -1;
        int lastHorizonHoles = -1;

        while (true) {
            long polledFrame = CliSupport.queryLatestMetricFrame(http, port);
            if (polledFrame >= 0L) {
                latestFrame = Math.max(latestFrame, polledFrame);
                if (anchorFrame < 0L) {
                    anchorFrame = polledFrame;
                    targetFrame = Math.max(minColdJvmFrames, anchorFrame + minPostTeleportFrames);
                }
            }
            boolean frameTargetReached = anchorFrame >= 0L && latestFrame >= targetFrame;

            String st = queryStatusBodyQuietly(http, port);
            boolean streamConverged = isWarmupStatusConverged(st);
            boolean dirtyDrained = false;
            if (st != null) {
                int dirtyRegions = VoxelCDebugCli.extractInt(st, "vclodDirtyRegions", 0);
                long bytesWritten = VoxelCDebugCli.extractLong(st, "vclodBytesWritten", 0L);
                lastTerrainPending = VoxelCDebugCli.extractInt(st, "terrainPendingCount", -1);
                lastHorizonHoles = VoxelCDebugCli.extractInt(st, "horizonHoleCount", -1);
                long nowNs = System.nanoTime();
                if (lastDirtyRegions < 0
                        || dirtyRegions != lastDirtyRegions
                        || bytesWritten != lastBytesWritten) {
                    if (lastDirtyRegions >= 0) {
                        lastDirtyActivityNs = nowNs;
                    }
                    lastDirtyRegions = dirtyRegions;
                    lastBytesWritten = bytesWritten;
                }
                dirtyDrained = dirtyRegions == 0 || (nowNs - lastDirtyActivityNs) >= dirtyQuietNs;
            }
            if (frameTargetReached && streamConverged && dirtyDrained) {
                return true;
            }
            long remNs = deadlineNs - System.nanoTime();
            if (remNs <= 0L) {
                if (err != null) {
                    err.printf(
                            Locale.ROOT,
                            "[E2A_LIVE_WARMUP_TIMEOUT] anchorFrame=%d latestFrame=%d targetFrame=%d dirtyRegions=%d terrainPending=%d horizonHoles=%d%n",
                            anchorFrame,
                            latestFrame,
                            targetFrame,
                            lastDirtyRegions,
                            lastTerrainPending,
                            lastHorizonHoles);
                }
                return false;
            }
            Thread.sleep(Math.min(pollMs, Math.max(1L, remNs / 1_000_000L)));
        }
    }

    private static String queryStatusBodyQuietly(HttpClient http, int port) {
        try {
            var res = VoxelCDebugCli.get(http, port, "/api/automation/status", 10);
            return res.statusCode() == 200 ? res.body() : null;
        } catch (Exception _) {
            return null;
        }
    }

    private static boolean isWarmupStatusConverged(String st) {
        return st != null
                && !st.contains("\"arenaPaused\":true")
                && !st.contains("\"horizonNearPending\":true")
                && VoxelCDebugCli.extractInt(st, "horizonHoleCount", 1) == 0
                && VoxelCDebugCli.extractInt(st, "terrainPendingCount", 1) == 0
                && VoxelCDebugCli.extractInt(st, "terrainPendingUploadCount", 0) == 0
                && VoxelCDebugCli.extractInt(st, "steadyFrames", 0) >= 2;
    }

    private static void sleepRemainder(long startNs, long targetMs) throws InterruptedException {
        if (targetMs <= 0L) {
            return;
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        if (elapsedMs < targetMs) {
            Thread.sleep(targetMs - elapsedMs);
        }
    }

    private static String readLiveNonce(HttpClient http, int port) {
        try {
            return CliSupport.extractStr(
                    VoxelCDebugCli.get(http, port, "/api/automation/status", 10).body(),
                    "e2aNonce",
                    "");
        } catch (Exception _) {
            return "";
        }
    }
}
