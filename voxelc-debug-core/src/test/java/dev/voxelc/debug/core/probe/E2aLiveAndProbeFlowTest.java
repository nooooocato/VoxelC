package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fast (<2s) end-to-end HTTP flow &amp; regression tests for {@code tools/E2aLiveCommand.java} and
 * {@code tools/ProbeCommand.java}, compiled directly via JDK {@link JavaCompiler} and exercised
 * against an ephemeral localhost {@link HttpServer} (port 0).
 */
final class E2aLiveAndProbeFlowTest {

    @TempDir static Path compiledDir;

    private static Path repoRoot;
    private static URLClassLoader toolLoader;
    private static Method cliRunMethod;
    private static Method miniJsonParse;
    private static Method handleE2aLiveTestMethod;
    private static Class<?> probeCommandClass;

    @BeforeAll
    static void compileTools() throws Exception {
        repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot, "Could not locate repository root");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK javac compiler must be available");

        ByteArrayOutputStream diagOut = new ByteArrayOutputStream();
        int rc =
                compiler.run(
                        null,
                        null,
                        diagOut,
                        "-sourcepath",
                        repoRoot.resolve("tools").toAbsolutePath().toString(),
                        "-d",
                        compiledDir.toString(),
                        repoRoot.resolve("tools/E2aGateThresholds.java").toString(),
                        repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                        repoRoot.resolve("tools/CliSupport.java").toString(),
                        repoRoot.resolve("tools/HotEvalCommand.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveEvaluator.java").toString(),
                        repoRoot.resolve("tools/ScenarioRunnerCommand.java").toString());
        assertEquals(
                0,
                rc,
                "tools/*.java must compile cleanly:\n" + diagOut.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        E2aLiveAndProbeFlowTest.class.getClassLoader());
        Class<?> cliClass = Class.forName("VoxelCDebugCli", true, toolLoader);
        cliRunMethod =
                cliClass.getMethod("run", String[].class, PrintStream.class, PrintStream.class);

        Class<?> miniJsonClass = Class.forName("CliSupport$MiniJson", true, toolLoader);
        miniJsonParse = miniJsonClass.getDeclaredMethod("parse", String.class);
        miniJsonParse.setAccessible(true);

        Class<?> instInfoClass = Class.forName("VoxelCDebugCli$InstanceInfo", true, toolLoader);
        Class<?> e2aLiveClass = Class.forName("E2aLiveCommand", true, toolLoader);
        handleE2aLiveTestMethod =
                e2aLiveClass.getDeclaredMethod(
                        "handleE2aLive",
                        HttpClient.class,
                        int.class,
                        instInfoClass,
                        Path.class,
                        Path.class,
                        List.class,
                        PrintStream.class,
                        PrintStream.class,
                        long.class,
                        long.class);
        handleE2aLiveTestMethod.setAccessible(true);

        probeCommandClass = Class.forName("ProbeCommand", true, toolLoader);
    }

    @AfterAll
    static void closeToolLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    // -------------------------------------------------------------------------
    // 1. E2aLiveCommand end-to-end tests
    // -------------------------------------------------------------------------

    @Test
    void e2aLivePreFlightStaticGatesAbortBeforeLegAAndWriteVerdict(@TempDir Path tempDir)
            throws Exception {
        record PreFlightCase(
                String name,
                int vgprs,
                long localMem,
                boolean vsync,
                boolean vvl,
                String expectedGate) {}
        List<PreFlightCase> cases =
                List.of(
                        new PreFlightCase("hotVgpr", 68, 0L, false, false, "maxHotVgpr"),
                        new PreFlightCase("localMem", 52, 16L, false, false, "localMemBytes"),
                        new PreFlightCase("vsync", 52, 0L, true, false, "enableVsync"),
                        new PreFlightCase("vvlOn", 52, 0L, false, true, "perturbedByVvl"));

        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            for (PreFlightCase tc : cases) {
                String nonce = "nonce-pre-" + tc.name();
                MockLiveServer srv = new MockLiveServer(nonce);
                try {
                    srv.isaVgprs.set(tc.vgprs());
                    srv.isaLocalMemBytes.set(tc.localMem());
                    srv.enableVsync.set(tc.vsync());
                    srv.vvlEnabled.set(tc.vvl());

                    Path verdictFile = tempDir.resolve("verdict_" + tc.name() + ".json");
                    RunOutcome res =
                            invokeE2aLive(
                                    http,
                                    srv.port(),
                                    tempDir,
                                    List.of(
                                            "--reuse-running",
                                            "--keep-running",
                                            "--quick",
                                            "--nonce",
                                            nonce,
                                            "--out",
                                            verdictFile.toString()));

                    assertEquals(
                            1,
                            res.rc(),
                            "Pre-flight breach '"
                                    + tc.name()
                                    + "' must exit 1; err="
                                    + res.stderr());
                    assertEquals(
                            1,
                            srv.posePosts.size(),
                            "Pre-flight breach '"
                                    + tc.name()
                                    + "' must abort before Leg A/B/C (only 1 setup pose)");
                    assertTrue(
                            Files.isRegularFile(verdictFile),
                            "Verdict file must be written for " + tc.name());

                    Map<String, Object> verdict =
                            asMap(parseJson(Files.readString(verdictFile, StandardCharsets.UTF_8)));
                    assertEquals(
                            Boolean.FALSE,
                            verdict.get("passed"),
                            "Verdict must be failed for " + tc.name());
                    List<Object> failedGates = asList(verdict.get("failedGates"));
                    assertTrue(
                            failedGates.contains(tc.expectedGate()),
                            "failedGates for '"
                                    + tc.name()
                                    + "' must contain '"
                                    + tc.expectedGate()
                                    + "', got "
                                    + failedGates);
                } finally {
                    srv.close();
                }
            }
        }
    }

    @Test
    void e2aLiveCleanQuickRunAppliesPolicyLodAndCompletesAllThreeLegs(@TempDir Path tempDir)
            throws Exception {
        String nonce = "nonce-clean-quick";
        MockLiveServer srv = new MockLiveServer(nonce);
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            Path verdictFile = tempDir.resolve("clean_quick_verdict.json");
            RunOutcome res =
                    invokeE2aLive(
                            http,
                            srv.port(),
                            tempDir,
                            List.of(
                                    "--reuse-running",
                                    "--keep-running",
                                    "--quick",
                                    "--nonce",
                                    nonce,
                                    "--out",
                                    verdictFile.toString()));

            assertEquals(
                    0,
                    res.rc(),
                    "Clean --quick e2a-live must pass; err="
                            + res.stderr()
                            + " out="
                            + res.stdout());
            assertEquals(1, srv.configPosts.size(), "Expected initial /api/config setup POST");
            Map<String, Object> cfg = asMap(parseJson(srv.configPosts.getFirst()));
            assertEquals(
                    1L,
                    ((Number) cfg.get("clipmapMaxLod")).longValue(),
                    "e2a-live must honor policyMaxActiveLod=1 (NEVER hardcode clipmapMaxLod=3)");

            // 1 setup + 100 Leg A (--quick=10s*10Hz) + 20 Leg B yaw sweep + 1 Leg C Y=400 + 29 Leg
            // C dive
            // + (1 setup + 30 Leg D --quick=3s*10Hz + 1 turnaround) = 183 poses
            assertEquals(
                    183, srv.posePosts.size(), "Expected all 4 legs (1+100+20+1+29+32=183 poses)");
            assertEquals(
                    3,
                    srv.frameAuditPosts.size(),
                    "Leg D must run 3 frame-audits (fwd, turnaroundImm, turnaroundSettled)");

            // Verify Leg B: 20 yaw sweep poses (0..342 step 18, pitch=10)
            for (int i = 0; i < 20; i++) {
                Map<String, Object> p = asMap(parseJson(srv.posePosts.get(101 + i)));
                assertEquals(
                        i * 18.0,
                        ((Number) p.get("yaw")).doubleValue(),
                        1e-2,
                        "Leg B yaw at step " + i);
                assertEquals(
                        10.0,
                        ((Number) p.get("pitch")).doubleValue(),
                        1e-2,
                        "Leg B pitch at step " + i);
            }

            // Verify Leg C: teleport Y=400 followed by dive down to Y=110
            Map<String, Object> diveTop = asMap(parseJson(srv.posePosts.get(121)));
            Map<String, Object> diveEnd = asMap(parseJson(srv.posePosts.get(150)));
            assertEquals(
                    400.0,
                    ((Number) diveTop.get("y")).doubleValue(),
                    1e-2,
                    "Leg C must start at Y=400");
            assertEquals(
                    110.0,
                    ((Number) diveEnd.get("y")).doubleValue(),
                    1e-2,
                    "Leg C must finish dive at Y=110");

            Map<String, Object> verdict =
                    asMap(parseJson(Files.readString(verdictFile, StandardCharsets.UTF_8)));
            assertEquals(
                    Boolean.TRUE, verdict.get("passed"), "Clean verdict must pass: " + verdict);
            assertEquals("PASS", verdict.get("verdictState"));
            assertEquals(
                    Boolean.FALSE,
                    verdict.get("signoffEligible"),
                    "--quick / --keep-running must mark signoffEligible=false");
            assertEquals(0L, ((Number) verdict.get("droppedFrameCount")).longValue());
            assertTrue(
                    ((Number) verdict.get("sampleCount")).intValue() >= 350,
                    "Expected >=350 samples");
            assertTrue(asList(verdict.get("failedGates")).isEmpty(), "Expected zero failedGates");

            // Raw frames.csv and env.json sidecars MUST be persisted alongside verdict JSON
            Path csvSidecar = verdictFile.resolveSibling(String.valueOf(verdict.get("framesCsv")));
            Path envSidecar = verdictFile.resolveSibling(String.valueOf(verdict.get("envJson")));
            assertTrue(
                    Files.isRegularFile(csvSidecar),
                    "Raw frames.csv sidecar must exist: " + csvSidecar);
            assertTrue(
                    Files.isRegularFile(envSidecar), "env.json sidecar must exist: " + envSidecar);
            assertTrue(
                    Files.readString(csvSidecar, StandardCharsets.UTF_8)
                            .startsWith("segment,frameIndex,"));
        } finally {
            srv.close();
        }
    }

    @Test
    void e2aLiveReturnsExit2OnHostNoiseAndExit1OnDroppedFrames(@TempDir Path tempDir)
            throws Exception {
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            // 1. Raw 1% low = 50.0 FPS (20.0ms frameInterval, 0.9ms RT) -> INCONCLUSIVE_HOST_NOISE
            // (exit 2, passed=false)
            MockLiveServer hostNoiseSrv = new MockLiveServer("nonce-hn-exit2");
            hostNoiseSrv.frameIntervalMs.set(20.0);
            try {
                Path verdictFile = tempDir.resolve("hn_verdict.json");
                RunOutcome res =
                        invokeE2aLive(
                                http,
                                hostNoiseSrv.port(),
                                tempDir,
                                List.of(
                                        "--reuse-running",
                                        "--keep-running",
                                        "--quick",
                                        "--nonce",
                                        "nonce-hn-exit2",
                                        "--out",
                                        verdictFile.toString()));
                assertEquals(
                        2,
                        res.rc(),
                        "45-60 FPS host noise must return exit 2; err=" + res.stderr());
                Map<String, Object> verdict =
                        asMap(parseJson(Files.readString(verdictFile, StandardCharsets.UTF_8)));
                assertEquals(Boolean.FALSE, verdict.get("passed"));
                assertEquals("INCONCLUSIVE_HOST_NOISE", verdict.get("verdictState"));
            } finally {
                hostNoiseSrv.close();
            }

            // 2. Dropped frames (frameIndex gap) -> hard FAIL (exit 1, passed=false)
            MockLiveServer dropSrv = new MockLiveServer("nonce-drop-exit1");
            dropSrv.injectFrameDropGap.set(true);
            try {
                Path verdictFile = tempDir.resolve("drop_verdict.json");
                RunOutcome res =
                        invokeE2aLive(
                                http,
                                dropSrv.port(),
                                tempDir,
                                List.of(
                                        "--reuse-running",
                                        "--keep-running",
                                        "--quick",
                                        "--nonce",
                                        "nonce-drop-exit1",
                                        "--out",
                                        verdictFile.toString()));
                assertEquals(
                        1,
                        res.rc(),
                        "Dropped telemetry frames must return exit 1; err=" + res.stderr());
                Map<String, Object> verdict =
                        asMap(parseJson(Files.readString(verdictFile, StandardCharsets.UTF_8)));
                assertEquals(Boolean.FALSE, verdict.get("passed"));
                assertEquals("FAIL", verdict.get("verdictState"));
                assertTrue(((Number) verdict.get("droppedFrameCount")).intValue() > 0);
                assertTrue(asList(verdict.get("failedGates")).contains("droppedFrameCount"));
            } finally {
                dropSrv.close();
            }
        }
    }

    @Test
    void e2aLiveRoundtripAdvancesOutboundAndReturnsToStartingZ(@TempDir Path tempDir)
            throws Exception {
        String nonce = "nonce-roundtrip";
        MockLiveServer srv = new MockLiveServer(nonce);
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            Path verdictFile = tempDir.resolve("roundtrip_verdict.json");
            RunOutcome res =
                    invokeE2aLive(
                            http,
                            srv.port(),
                            tempDir,
                            List.of(
                                    "--flight-sec",
                                    "8",
                                    "--roundtrip",
                                    "--reuse-running",
                                    "--keep-running",
                                    "--nonce",
                                    nonce,
                                    "--out",
                                    verdictFile.toString()));

            assertEquals(0, res.rc(), "Clean --roundtrip run must exit 0; err=" + res.stderr());
            // 1 setup + 80 Leg A (40 out + 40 back) + 20 Leg B + 1 + 29 Leg C + 52 Leg D (1+50+1) =
            // 183 poses
            assertEquals(
                    183, srv.posePosts.size(), "Expected 183 total poses for 8s roundtrip + Leg D");

            double expectedZ = 0.50;
            for (int i = 0; i < 40; i++) {
                expectedZ += 3.0;
                Map<String, Object> p = asMap(parseJson(srv.posePosts.get(1 + i)));
                double z = ((Number) p.get("z")).doubleValue();
                double yaw = ((Number) p.get("yaw")).doubleValue();
                assertEquals(expectedZ, z, 1e-2, "Outbound step " + i + " Z mismatch");
                assertTrue(
                        Math.abs(yaw - 0.0) < 1e-2 || Math.abs(yaw - 12.0) < 1e-2,
                        "Outbound yaw must be 0 or 12 at step " + i + ", got " + yaw);
            }
            for (int i = 0; i < 40; i++) {
                expectedZ -= 3.0;
                Map<String, Object> p = asMap(parseJson(srv.posePosts.get(41 + i)));
                double z = ((Number) p.get("z")).doubleValue();
                double yaw = ((Number) p.get("yaw")).doubleValue();
                assertEquals(expectedZ, z, 1e-2, "Return step " + i + " Z mismatch");
                assertTrue(
                        Math.abs(yaw - 180.0) < 1e-2 || Math.abs(yaw - 192.0) < 1e-2,
                        "Return yaw must be 180 or 192 at step " + i + ", got " + yaw);
            }
            Map<String, Object> legAEnd = asMap(parseJson(srv.posePosts.get(80)));
            assertEquals(
                    0.50,
                    ((Number) legAEnd.get("z")).doubleValue(),
                    1e-2,
                    "Roundtrip Leg A must end back at starting z=0.50");
        } finally {
            srv.close();
        }
    }

    @Test
    void e2aLiveStrictArenaAbortsMidFlightAndFailsVerdictOnPauseOrLod0Eviction(
            @TempDir Path tempDir) throws Exception {
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            // Case A: mid-flight arenaPaused:true while metrics yield >=350 fast 100 FPS samples
            verifyStrictArenaMidFlightFailure(http, tempDir, "arena_pause", true, 0);
            // Case B: mid-flight lod0PressureEvictionCount 0 -> 2 while metrics stay 100 FPS
            verifyStrictArenaMidFlightFailure(http, tempDir, "lod0_evict", false, 2);
        }
    }

    private static void verifyStrictArenaMidFlightFailure(
            HttpClient http,
            Path tempDir,
            String tag,
            boolean flipArenaPaused,
            int midFlightLod0Evict)
            throws Exception {
        String nonce = "nonce-strict-" + tag;
        MockLiveServer srv = new MockLiveServer(nonce);
        try {
            srv.midFlightArenaPaused.set(flipArenaPaused);
            srv.midFlightLod0Evictions.set(midFlightLod0Evict);

            Path verdictFile = tempDir.resolve("strict_" + tag + "_verdict.json");
            RunOutcome res =
                    invokeE2aLive(
                            http,
                            srv.port(),
                            tempDir,
                            List.of(
                                    "--flight-sec",
                                    "8",
                                    "--strict-arena",
                                    "--reuse-running",
                                    "--keep-running",
                                    "--nonce",
                                    nonce,
                                    "--out",
                                    verdictFile.toString()));

            assertTrue(
                    srv.posePosts.size() < 81,
                    "--strict-arena ("
                            + tag
                            + ") must abort Leg A early (<81 poses), got "
                            + srv.posePosts.size());
            for (int i = 1; i < srv.posePosts.size(); i++) {
                Map<String, Object> p = asMap(parseJson(srv.posePosts.get(i)));
                assertTrue(
                        ((Number) p.get("y")).doubleValue() < 200.0,
                        "Leg C must be skipped after --strict-arena abort (" + tag + ")");
                assertTrue(
                        Math.abs(((Number) p.get("pitch")).doubleValue() - 10.0) > 0.1,
                        "Leg B must be skipped after --strict-arena abort (" + tag + ")");
            }

            assertEquals(
                    1,
                    res.rc(),
                    "--strict-arena breach ("
                            + tag
                            + ") MUST return exit 1 (never silent 0); out="
                            + res.stdout());
            Map<String, Object> verdict =
                    asMap(parseJson(Files.readString(verdictFile, StandardCharsets.UTF_8)));
            assertTrue(
                    ((Number) verdict.get("sampleCount")).intValue() >= 350,
                    "Test must accumulate >=350 fast samples so failure comes strictly from strictArenaBreach");
            assertEquals(
                    Boolean.FALSE,
                    verdict.get("passed"),
                    "--strict-arena breach (" + tag + ") must record passed:false in verdict JSON");
            List<Object> failedGates = asList(verdict.get("failedGates"));
            assertTrue(
                    failedGates.contains("strictArenaBreach"),
                    "failedGates for '"
                            + tag
                            + "' must contain 'strictArenaBreach', got "
                            + failedGates);
        } finally {
            srv.close();
        }
    }

    @Test
    void e2aLiveFailsWhenFastFlightTurnaroundAuditDetectsWaterSlitOrMissingSubchunks(
            @TempDir Path tempDir) throws Exception {
        String nonce = "nonce-ff-fail";
        MockLiveServer srv = new MockLiveServer(nonce);
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            srv.frameAuditReply.set(
                    "{"
                            + "\"ok\":true,\"passed\":false,\"viewportWidth\":1280,\"viewportHeight\":720,"
                            + "\"interiorSkyHolePixelCount\":51,\"seamMoatSkyPixelCount\":0,"
                            + "\"transitionBand\":{\"missingColumns\":4},"
                            + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":12,\"outsideRdStaleLod0SlotCount\":0}}");
            Path verdictFile = tempDir.resolve("ff_fail_verdict.json");
            RunOutcome res =
                    invokeE2aLive(
                            http,
                            srv.port(),
                            tempDir,
                            List.of(
                                    "--reuse-running",
                                    "--keep-running",
                                    "--quick",
                                    "--nonce",
                                    nonce,
                                    "--out",
                                    verdictFile.toString()));

            assertEquals(
                    1, res.rc(), "Fast-flight visual/ring defect must fail e2a-live with exit 1");
            Map<String, Object> verdict =
                    asMap(parseJson(Files.readString(verdictFile, StandardCharsets.UTF_8)));
            assertEquals(Boolean.FALSE, verdict.get("passed"));
            List<Object> failed = asList(verdict.get("failedGates"));
            assertTrue(failed.contains("fastFlightTurnaroundHoles"), "failed=" + failed);
            assertTrue(failed.contains("fastFlightTurnaroundMissingSubchunks"), "failed=" + failed);
            assertTrue(failed.contains("fastFlightSettledHoles"), "failed=" + failed);
            assertTrue(failed.contains("fastFlightSettledRingLag"), "failed=" + failed);
        } finally {
            srv.close();
        }
    }

    @Test
    void e2aLiveWarmModeWaitsPostTeleportRelativeWindowAndDrainsDirtyPages(@TempDir Path tempDir)
            throws Exception {
        String nonce = "nonce-warm-post-tp";
        MockLiveServer srv = new MockLiveServer(nonce);
        srv.metricFrameSeq.set(5_000);
        srv.initialDirtyRegions.set(4);
        srv.dirtyDrainStatusPolls.set(20);
        srv.midFlightGeneratedDeltaBytes.set(1_024L);
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            Path verdictFile = tempDir.resolve("warm_post_tp_verdict.json");
            RunOutcome res =
                    invokeE2aLive(
                            http,
                            srv.port(),
                            tempDir,
                            List.of(
                                    "--reuse-running",
                                    "--keep-running",
                                    "--quick",
                                    "--skip-flight-audit",
                                    "--mode",
                                    "warm",
                                    "--nonce",
                                    nonce,
                                    "--out",
                                    verdictFile.toString()),
                            0L,
                            20L);

            assertEquals(
                    0,
                    res.rc(),
                    "Warm mode must drain old-location dirty pages before statusStart; err="
                            + res.stderr()
                            + " out="
                            + res.stdout());
            Map<String, Object> verdict =
                    asMap(parseJson(Files.readString(verdictFile, StandardCharsets.UTF_8)));
            assertEquals(
                    0L,
                    ((Number) verdict.get("vclodBytesWritten")).longValue(),
                    "Pre-existing dirty flush must complete BEFORE seg1 statusStart (zero fake write-amp)");
            assertEquals(
                    0.0,
                    ((Number) verdict.get("vclodWriteAmp")).doubleValue(),
                    1e-6,
                    "vclodWriteAmp must stay 0.0 when old dirty pages drained during warmup");

            Path csvSidecar = verdictFile.resolveSibling(String.valueOf(verdict.get("framesCsv")));
            long firstSeg1Frame = firstSegmentFrame(csvSidecar, "seg1");
            assertTrue(
                    firstSeg1Frame >= 5_600L,
                    "Warm mode must wait >=600 post-teleport frames even when boot frame >=2500; firstSeg1Frame="
                            + firstSeg1Frame);
        } finally {
            srv.close();
        }
    }

    @Test
    void e2aLiveWarmModeRespectsColdBootFrameFloorAndDeferredDirtyQuietWindow(@TempDir Path tempDir)
            throws Exception {
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            // Case A: fresh cold JVM boot (frame=1500, where 1500+600=2100 < 2500) still waits
            // for the >=2500 C2 JIT floor
            MockLiveServer coldBootSrv = new MockLiveServer("nonce-warm-cold-boot");
            coldBootSrv.metricFrameSeq.set(1_500);
            try {
                Path verdictFile = tempDir.resolve("warm_cold_boot_verdict.json");
                RunOutcome res =
                        invokeE2aLive(
                                http,
                                coldBootSrv.port(),
                                tempDir,
                                List.of(
                                        "--reuse-running",
                                        "--keep-running",
                                        "--quick",
                                        "--skip-flight-audit",
                                        "--mode",
                                        "warm",
                                        "--nonce",
                                        "nonce-warm-cold-boot",
                                        "--out",
                                        verdictFile.toString()),
                                0L,
                                20L);
                assertEquals(0, res.rc(), "err=" + res.stderr());
                Map<String, Object> verdict =
                        asMap(parseJson(Files.readString(verdictFile, StandardCharsets.UTF_8)));
                Path csvSidecar =
                        verdictFile.resolveSibling(String.valueOf(verdict.get("framesCsv")));
                long firstSeg1Frame = firstSegmentFrame(csvSidecar, "seg1");
                assertTrue(
                        firstSeg1Frame >= 2_500L,
                        "Fresh cold JVM boot must still wait >=2500 warmup frames; got "
                                + firstSeg1Frame);
            } finally {
                coldBootSrv.close();
            }

            // Case B: warm-deferred in-RD dirty count (constant >0, flat bytesWritten) exits
            // cleanly after quiet window without hitting maxWaitMs timeout
            MockLiveServer deferredSrv = new MockLiveServer("nonce-warm-deferred");
            deferredSrv.metricFrameSeq.set(5_000);
            deferredSrv.initialDirtyRegions.set(2);
            deferredSrv.keepDirtyDeferred.set(true);
            try {
                Path verdictFile = tempDir.resolve("warm_deferred_verdict.json");
                RunOutcome res =
                        invokeE2aLive(
                                http,
                                deferredSrv.port(),
                                tempDir,
                                List.of(
                                        "--reuse-running",
                                        "--keep-running",
                                        "--quick",
                                        "--skip-flight-audit",
                                        "--mode",
                                        "warm",
                                        "--nonce",
                                        "nonce-warm-deferred",
                                        "--out",
                                        verdictFile.toString()),
                                0L,
                                20L);
                assertEquals(0, res.rc(), "err=" + res.stderr());
                assertFalse(
                        res.stderr().contains("[E2A_LIVE_WARMUP_TIMEOUT]"),
                        "Deferred in-RD dirty regions with flat bytesWritten must settle without timeout; err="
                                + res.stderr());
                Map<String, Object> verdict =
                        asMap(parseJson(Files.readString(verdictFile, StandardCharsets.UTF_8)));
                Path csvSidecar =
                        verdictFile.resolveSibling(String.valueOf(verdict.get("framesCsv")));
                long firstSeg1Frame = firstSegmentFrame(csvSidecar, "seg1");
                assertTrue(
                        firstSeg1Frame >= 5_600L,
                        "Expected >=5600 post-teleport frame; got " + firstSeg1Frame);
            } finally {
                deferredSrv.close();
            }
        }
    }

    @Test
    void e2aLiveColdModeSkipsWarmPostTeleportFrameWindow(@TempDir Path tempDir) throws Exception {
        String nonce = "nonce-cold-no-warm";
        MockLiveServer srv = new MockLiveServer(nonce);
        srv.metricFrameSeq.set(5_000);
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            Path verdictFile = tempDir.resolve("cold_no_warm_verdict.json");
            RunOutcome res =
                    invokeE2aLive(
                            http,
                            srv.port(),
                            tempDir,
                            List.of(
                                    "--reuse-running",
                                    "--keep-running",
                                    "--quick",
                                    "--skip-flight-audit",
                                    "--mode",
                                    "cold",
                                    "--nonce",
                                    nonce,
                                    "--out",
                                    verdictFile.toString()),
                            0L,
                            20L);
            assertEquals(0, res.rc(), "err=" + res.stderr());
            Map<String, Object> verdict =
                    asMap(parseJson(Files.readString(verdictFile, StandardCharsets.UTF_8)));
            Path csvSidecar = verdictFile.resolveSibling(String.valueOf(verdict.get("framesCsv")));
            long firstSeg1Frame = firstSegmentFrame(csvSidecar, "seg1");
            assertTrue(
                    firstSeg1Frame < 5_300L,
                    "--mode cold must not wait 600 warm frames; got firstSeg1Frame="
                            + firstSeg1Frame);
        } finally {
            srv.close();
        }
    }

    // -------------------------------------------------------------------------
    // 2. ProbeCommand end-to-end tests
    // -------------------------------------------------------------------------

    @Test
    void frameAuditStrictXrayFirstPreservesNative2560x1440ViewportCoordinates(@TempDir Path tempDir)
            throws Exception {
        MockLiveServer srv = new MockLiveServer("nonce-audit-xray");
        try {
            srv.frameAuditReply.set(
                    "{"
                            + "\"ok\":true,\"passed\":false,\"viewportWidth\":2560,\"viewportHeight\":1440,"
                            + "\"terrainPixelCount\":120000,\"blackSectionCount\":1,"
                            + "\"blackSections\":[{\"slot\":7,\"sx\":0,\"sy\":4,\"sz\":0,\"lod\":0,"
                            + "\"sampleX\":1200,\"sampleY\":700}]}");

            RunOutcome res = runCli(tempDir, srv.port(), "frame-audit", "--strict", "--xray-first");
            assertEquals(
                    1,
                    res.rc(),
                    "Failed strict frame-audit must return exit 1; err=" + res.stderr());
            assertEquals(
                    1, srv.pixelPosts.size(), "--xray-first must issue exactly 1 auto-xray POST");

            Map<String, Object> xrayReq = asMap(parseJson(srv.pixelPosts.getFirst()));
            assertEquals(
                    1200L,
                    ((Number) xrayReq.get("x")).longValue(),
                    "Auto-xray X must stay 1200 in native 2560x1440 viewport (NOT double-scaled to 2400!)");
            assertEquals(
                    700L,
                    ((Number) xrayReq.get("y")).longValue(),
                    "Auto-xray Y must stay 700 in native 2560x1440 viewport (NOT double-scaled to 1400!)");
            assertTrue(res.stdout().contains("\"autoXray\""), res.stdout());
        } finally {
            srv.close();
        }
    }

    @Test
    void semanticProbeCleanupRestoresOriginalClipmapMaxLodAndFrustumDistance(@TempDir Path tempDir)
            throws Exception {
        MockLiveServer srv = new MockLiveServer("nonce-sem-b3");
        try {
            srv.configGetReply.set("{\"clipmapMaxLod\":1,\"maxFrustumDistance\":96}");
            srv.policyMaxActiveLod.set(1);
            srv.pixelResponder.set(body ->
                    "{\"ok\":true,\"isSky\":false,\"streamType\":0,\"clipmapLod\":0,"
                            + "\"stages\":{\"4_after_translucent\":[0.35,0.08,0.08]}}");

            RunOutcome res = runCli(tempDir, srv.port(), "semantic-probe", "--oracles", "B3");
            assertEquals(
                    0,
                    res.rc(),
                    "Clean B3 semantic-probe must pass; err="
                            + res.stderr()
                            + " out="
                            + res.stdout());
            assertTrue(
                    srv.configPosts.size() >= 2,
                    "Expected B3 temporary /api/config POST plus final cleanup POST, got "
                            + srv.configPosts);

            for (String posted : srv.configPosts) {
                Map<String, Object> obj = asMap(parseJson(posted));
                if (obj.containsKey("clipmapMaxLod")) {
                    assertFalse(
                            ((Number) obj.get("clipmapMaxLod")).intValue() == 3,
                            "semantic-probe must NEVER POST clipmapMaxLod:3! body=" + posted);
                }
            }
            Map<String, Object> finalCleanup = asMap(parseJson(srv.configPosts.getLast()));
            assertEquals(
                    1L,
                    ((Number) finalCleanup.get("clipmapMaxLod")).longValue(),
                    "Final cleanup POST must restore original clipmapMaxLod=1; body="
                            + srv.configPosts.getLast());
            assertEquals(
                    96L,
                    ((Number) finalCleanup.get("maxFrustumDistance")).longValue(),
                    "Final cleanup POST must restore original maxFrustumDistance=96; body="
                            + srv.configPosts.getLast());
        } finally {
            srv.close();
        }
    }

    @Test
    void inspectPixelsSupportsSingleRequestBatchAndTransparentLegacyFallback() throws Exception {
        MockLiveServer srv = new MockLiveServer("nonce-xray-batch");
        List<int[]> coords =
                List.of(new int[] {320, 180}, new int[] {640, 360}, new int[] {960, 540});
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            // 1. Batch round-trip: 1 single HTTP POST returns all 3 pixel objects
            srv.pixelResponder.set(body ->
                    "{"
                            + "\"ok\":true,\"batch\":true,\"results\":["
                            + "{\"ok\":true,\"x\":320,\"y\":180,\"isSky\":false,\"clipmapLod\":0},"
                            + "{\"ok\":true,\"x\":640,\"y\":360,\"isSky\":false,\"clipmapLod\":1},"
                            + "{\"ok\":true,\"x\":960,\"y\":540,\"isSky\":true}"
                            + "]}");

            List<String> batchRes = invokeInspectPixels(http, srv.port(), coords, 1280, 720);
            assertEquals(
                    1, srv.pixelPosts.size(), "Batch inspectPixels must issue exactly 1 HTTP POST");
            assertTrue(
                    srv.pixelPosts.getFirst().contains("[[320,180],[640,360],[960,540]]"),
                    srv.pixelPosts.getFirst());
            assertEquals(3, batchRes.size());
            assertTrue(
                    batchRes.get(0).contains("\"x\":320")
                            && batchRes.get(0).contains("\"clipmapLod\":0"));
            assertTrue(
                    batchRes.get(1).contains("\"x\":640")
                            && batchRes.get(1).contains("\"clipmapLod\":1"));
            assertTrue(
                    batchRes.get(2).contains("\"x\":960")
                            && batchRes.get(2).contains("\"isSky\":true"));

            // 2. Legacy fallback: batch response lacks "results" -> transparently issues 3
            // single-pixel POSTs
            srv.pixelPosts.clear();
            srv.pixelResponder.set(body -> {
                Map<String, Object> req = asMap(parseJson(body));
                if (req.containsKey("pixels")) {
                    return "{\"ok\":false,\"error\":\"legacy client without batch support\"}";
                }
                int x = ((Number) req.get("x")).intValue();
                int y = ((Number) req.get("y")).intValue();
                return "{\"ok\":true,\"x\":"
                        + x
                        + ",\"y\":"
                        + y
                        + ",\"isSky\":false,\"clipmapLod\":0}";
            });

            List<String> fallbackRes = invokeInspectPixels(http, srv.port(), coords, 1280, 720);
            assertEquals(
                    4,
                    srv.pixelPosts.size(),
                    "Legacy fallback must issue 1 batch probe + 3 individual single-pixel POSTs");
            assertEquals(3, fallbackRes.size());
            assertEquals(
                    320L, ((Number) asMap(parseJson(fallbackRes.get(0))).get("x")).longValue());
            assertEquals(
                    640L, ((Number) asMap(parseJson(fallbackRes.get(1))).get("x")).longValue());
            assertEquals(
                    960L, ((Number) asMap(parseJson(fallbackRes.get(2))).get("x")).longValue());
        } finally {
            srv.close();
        }
    }

    @Test
    void classifyChangedPathsCoversSchemaAndLodRuntimeModulesWithoutDowngradingToL0()
            throws Exception {
        Method classify = probeCommandClass.getMethod("classifyChangedPaths", List.class);

        Map<String, Object> schemaPlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of(
                                                        "voxelc-schema/src/main/java/dev/voxelc/schema/PackedNodeKey.java"))));
        assertEquals(
                Boolean.TRUE,
                schemaPlan.get("T-A"),
                "voxelc-schema must trigger T-A: " + schemaPlan);
        assertEquals(
                Boolean.TRUE,
                schemaPlan.get("T-B"),
                "voxelc-schema must trigger T-B: " + schemaPlan);
        assertEquals(Boolean.FALSE, schemaPlan.get("T-C"), "schemaPlan=" + schemaPlan);
        assertEquals(Boolean.FALSE, schemaPlan.get("T-P"), "schemaPlan=" + schemaPlan);

        Map<String, Object> lodCodecPlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of(
                                                        "voxelc-lod/src/main/java/dev/voxelc/lod/codec/BakeDictionaryCodec.java"))));
        assertEquals(
                Boolean.TRUE,
                lodCodecPlan.get("T-A"),
                "voxelc-lod must trigger T-A: " + lodCodecPlan);
        assertEquals(
                Boolean.TRUE,
                lodCodecPlan.get("T-B"),
                "voxelc-lod must trigger T-B: " + lodCodecPlan);

        Map<String, Object> lodControlPlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of(
                                                        "voxelc-lod/src/main/java/dev/voxelc/lod/control/CutSetMaskSolver.java"))));
        assertEquals(Boolean.TRUE, lodControlPlan.get("T-A"), "lodControlPlan=" + lodControlPlan);
        assertEquals(Boolean.TRUE, lodControlPlan.get("T-B"), "lodControlPlan=" + lodControlPlan);
        assertEquals(
                Boolean.TRUE,
                lodControlPlan.get("T-P"),
                "CutSet change must trigger T-P: " + lodControlPlan);

        Map<String, Object> lodDesiredPlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of(
                                                        "voxelc-lod/src/main/java/dev/voxelc/lod/control/LodDesiredField.java"))));
        assertEquals(Boolean.TRUE, lodDesiredPlan.get("T-A"), "lodDesiredPlan=" + lodDesiredPlan);
        assertEquals(Boolean.TRUE, lodDesiredPlan.get("T-B"), "lodDesiredPlan=" + lodDesiredPlan);
        assertEquals(
                Boolean.TRUE,
                lodDesiredPlan.get("T-P"),
                "LodDesired change must trigger T-P: " + lodDesiredPlan);

        Map<String, Object> lodControlOtherPlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of(
                                                        "voxelc-lod/src/main/java/dev/voxelc/lod/control/RootHorizonGridScanner.java"))));
        assertEquals(
                Boolean.TRUE,
                lodControlOtherPlan.get("T-A"),
                "lodControlOtherPlan=" + lodControlOtherPlan);
        assertEquals(
                Boolean.TRUE,
                lodControlOtherPlan.get("T-B"),
                "lodControlOtherPlan=" + lodControlOtherPlan);
        assertEquals(
                Boolean.TRUE,
                lodControlOtherPlan.get("T-P"),
                "Any voxelc-lod/control path must trigger T-P: " + lodControlOtherPlan);

        Method validateVerdict =
                probeCommandClass.getMethod("validateVerdictJson", String.class, String.class);
        String failedWithNestedPass =
                "{\"ok\":false,\"passed\":false,\"nonce\":\"n-1\",\"pid\":1234,"
                        + "\"vvlVoxelCErrorCount\":0,\"teardownVerified\":true,"
                        + "\"watertightOracles\":{\"passed\":false,\"waterSeam\":{\"passed\":true}}}";
        assertEquals(
                Boolean.FALSE,
                validateVerdict.invoke(null, "n-1", failedWithNestedPass),
                "validateVerdictJson must reject top-level passed=false even when nested waterSeam has passed=true");
        String passedVerdict =
                "{\"ok\":true,\"passed\":true,\"nonce\":\"n-1\",\"pid\":1234,"
                        + "\"vvlVoxelCErrorCount\":0,\"teardownVerified\":true,"
                        + "\"watertightOracles\":{\"passed\":true,\"waterSeam\":{\"passed\":true}}}";
        assertEquals(
                Boolean.TRUE,
                validateVerdict.invoke(null, "n-1", passedVerdict),
                "validateVerdictJson must accept top-level passed=true verdict");

        Map<String, Object> lodStoragePlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of(
                                                        "voxelc-lod/src/main/java/dev/voxelc/lod/storage/PackIndexStore.java"))));
        assertEquals(Boolean.TRUE, lodStoragePlan.get("T-A"), "lodStoragePlan=" + lodStoragePlan);
        assertEquals(Boolean.TRUE, lodStoragePlan.get("T-B"), "lodStoragePlan=" + lodStoragePlan);
        assertEquals(
                Boolean.TRUE,
                lodStoragePlan.get("T-P"),
                "Any voxelc-lod/storage path must trigger T-P: " + lodStoragePlan);

        Map<String, Object> dualWatermarkPlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of(
                                                        "voxelc-core/src/main/java/dev/voxelc/core/lod/DualWatermarkPolicy.java"))));
        assertEquals(
                Boolean.TRUE,
                dualWatermarkPlan.get("T-A"),
                "dualWatermarkPlan=" + dualWatermarkPlan);
        assertEquals(
                Boolean.TRUE,
                dualWatermarkPlan.get("T-B"),
                "dualWatermarkPlan=" + dualWatermarkPlan);
        assertEquals(
                Boolean.TRUE,
                dualWatermarkPlan.get("T-P"),
                "DualWatermark change must trigger T-P: " + dualWatermarkPlan);

        Map<String, Object> lodRollupPlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of(
                                                        "voxelc-lod/src/main/java/dev/voxelc/lod/rollup/PorterDuffPyramidRollup.java"))));
        assertEquals(Boolean.TRUE, lodRollupPlan.get("T-A"), "lodRollupPlan=" + lodRollupPlan);
        assertEquals(Boolean.TRUE, lodRollupPlan.get("T-B"), "lodRollupPlan=" + lodRollupPlan);
        assertEquals(
                Boolean.TRUE,
                lodRollupPlan.get("T-P"),
                "Rollup change must trigger T-P: " + lodRollupPlan);

        Map<String, Object> testOnlyPlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of(
                                                        "voxelc-lod/src/test/java/dev/voxelc/lod/control/CutSetMaskSolverTest.java"))));
        assertEquals(
                Boolean.FALSE,
                testOnlyPlan.get("T-A"),
                "src/test must remain pure L0: " + testOnlyPlan);
        assertEquals(
                Boolean.FALSE,
                testOnlyPlan.get("T-B"),
                "src/test must remain pure L0: " + testOnlyPlan);
        assertEquals(
                Boolean.FALSE,
                testOnlyPlan.get("T-P"),
                "src/test must remain pure L0: " + testOnlyPlan);
        assertEquals(
                Boolean.FALSE,
                testOnlyPlan.get("unknownAreaTriggered"),
                "testOnlyPlan=" + testOnlyPlan);
        assertEquals(
                List.of("L0"), asList(testOnlyPlan.get("lanes")), "testOnlyPlan=" + testOnlyPlan);

        Map<String, Object> kratosPlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of(
                                                        "kratos/PROTOCOL.md",
                                                        "scripts/check-ledger.mjs"))));
        assertEquals(
                Boolean.FALSE,
                kratosPlan.get("unknownAreaTriggered"),
                "kratos/scripts must be known: " + kratosPlan);
        assertEquals(
                List.of("L0"),
                asList(kratosPlan.get("lanes")),
                "kratos/scripts must route to L0: " + kratosPlan);

        Map<String, Object> unknownPlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of("rogue-module/src/main/java/Rogue.java"))));
        assertEquals(
                Boolean.TRUE,
                unknownPlan.get("unknownAreaTriggered"),
                "unregistered dir must fail closed: " + unknownPlan);
        assertEquals(
                List.of("T-A", "T-B", "T-C", "T-P"),
                asList(unknownPlan.get("lanes")),
                "unknownPlan=" + unknownPlan);

        Map<String, Object> dotSlashCorePlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(
                                                null,
                                                List.of(
                                                        "./voxelc-core/src/main/java/dev/voxelc/core/Foo.java"))));
        assertEquals(
                Boolean.FALSE,
                dotSlashCorePlan.get("unknownAreaTriggered"),
                "dotSlashCorePlan=" + dotSlashCorePlan);
        assertEquals(
                List.of("T-A", "T-B"),
                asList(dotSlashCorePlan.get("lanes")),
                "leading ./ must not bypass RENDER_LANE_PREFIXES: " + dotSlashCorePlan);

        Map<String, Object> dotSlashRoguePlan =
                asMap(
                        parseJson(
                                (String)
                                        classify.invoke(null, List.of("./rogue-module/Foo.java"))));
        assertEquals(
                Boolean.TRUE,
                dotSlashRoguePlan.get("unknownAreaTriggered"),
                "leading ./ must not bypass fail-closed unknown dir check: " + dotSlashRoguePlan);
        assertEquals(
                List.of("T-A", "T-B", "T-C", "T-P"),
                asList(dotSlashRoguePlan.get("lanes")),
                "dotSlashRoguePlan=" + dotSlashRoguePlan);
    }

    @Test
    void e2aPlanCliFilesFlagRoutesLodControlAndSchemaPaths(@TempDir Path tempDir) throws Exception {
        RunOutcome lodRes =
                runCli(
                        tempDir,
                        1,
                        "e2a-plan",
                        "--files",
                        "voxelc-lod/src/main/java/dev/voxelc/lod/control/CutSetMaskSolver.java");
        assertEquals(0, lodRes.rc(), "stderr=" + lodRes.stderr() + " out=" + lodRes.stdout());
        Map<String, Object> lodJson = asMap(parseJson(lodRes.stdout()));
        assertEquals(Boolean.TRUE, lodJson.get("T-A"), "lodJson=" + lodJson);
        assertEquals(Boolean.TRUE, lodJson.get("T-B"), "lodJson=" + lodJson);
        assertEquals(Boolean.TRUE, lodJson.get("T-P"), "lodJson=" + lodJson);
        assertEquals(
                List.of("T-A", "T-B", "T-P"), asList(lodJson.get("lanes")), "lodJson=" + lodJson);

        RunOutcome schemaRes =
                runCli(
                        tempDir,
                        1,
                        "e2a-plan",
                        "--files",
                        "voxelc-schema/src/main/java/dev/voxelc/schema/PackedNodeKey.java");
        assertEquals(
                0, schemaRes.rc(), "stderr=" + schemaRes.stderr() + " out=" + schemaRes.stdout());
        Map<String, Object> schemaJson = asMap(parseJson(schemaRes.stdout()));
        assertEquals(Boolean.TRUE, schemaJson.get("T-A"), "schemaJson=" + schemaJson);
        assertEquals(Boolean.TRUE, schemaJson.get("T-B"), "schemaJson=" + schemaJson);
        assertEquals(Boolean.FALSE, schemaJson.get("T-P"), "schemaJson=" + schemaJson);
        assertEquals(
                List.of("T-A", "T-B"), asList(schemaJson.get("lanes")), "schemaJson=" + schemaJson);

        RunOutcome emptyFiles = runCli(tempDir, 1, "e2a-plan", "--files");
        assertEquals(2, emptyFiles.rc(), "Missing --files value must exit 2");
    }

    // -------------------------------------------------------------------------
    // Reflection & CLI Invocation Helpers
    // -------------------------------------------------------------------------

    private record RunOutcome(int rc, String stdout, String stderr) {}

    private static RunOutcome invokeE2aLive(
            HttpClient http, int port, Path tempDir, List<String> args) throws Exception {
        return invokeE2aLive(http, port, tempDir, args, 0L, 0L);
    }

    private static RunOutcome invokeE2aLive(
            HttpClient http,
            int port,
            Path tempDir,
            List<String> args,
            long flightStepMs,
            long settleCapMs)
            throws Exception {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Path nonexistentInst = tempDir.resolve("nonexistent-instance.json");
        int rc =
                (int)
                        handleE2aLiveTestMethod.invoke(
                                null,
                                http,
                                port,
                                null,
                                nonexistentInst,
                                repoRoot,
                                args,
                                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                                flightStepMs,
                                settleCapMs);
        return new RunOutcome(
                rc,
                outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8));
    }

    private static long firstSegmentFrame(Path framesCsv, String segment) throws IOException {
        for (String line : Files.readAllLines(framesCsv, StandardCharsets.UTF_8)) {
            if (line.startsWith(segment + ",")) {
                String[] cols = line.split(",");
                return Long.parseLong(cols[1]);
            }
        }
        throw new AssertionError("No rows found for segment '" + segment + "' in " + framesCsv);
    }

    private static RunOutcome runCli(Path tempDir, int port, String... subArgs) throws Exception {
        List<String> argv = new ArrayList<>();
        argv.add("--repo-root");
        argv.add(repoRoot.toString());
        argv.add("--instance-file");
        argv.add(tempDir.resolve("nonexistent-instance.json").toString());
        argv.add("--port");
        argv.add(Integer.toString(port));
        argv.addAll(Arrays.asList(subArgs));
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc =
                (int)
                        cliRunMethod.invoke(
                                null,
                                argv.toArray(String[]::new),
                                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        return new RunOutcome(
                rc,
                outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    private static List<String> invokeInspectPixels(
            HttpClient http, int port, List<int[]> coords, int liveW, int liveH) throws Exception {
        try {
            Method m5 =
                    probeCommandClass.getDeclaredMethod(
                            "inspectPixels",
                            HttpClient.class,
                            int.class,
                            List.class,
                            int.class,
                            int.class);
            m5.setAccessible(true);
            return (List<String>) m5.invoke(null, http, port, coords, liveW, liveH);
        } catch (NoSuchMethodException _) {
            Method m6 =
                    probeCommandClass.getDeclaredMethod(
                            "inspectPixels",
                            HttpClient.class,
                            int.class,
                            List.class,
                            int.class,
                            int.class,
                            boolean.class);
            m6.setAccessible(true);
            return (List<String>) m6.invoke(null, http, port, coords, liveW, liveH, true);
        }
    }

    private static Object parseJson(String raw) {
        try {
            return miniJsonParse.invoke(null, raw);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new AssertionError("Unexpected exception from MiniJson.parse", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        assertInstanceOf(Map.class, o, "Expected JSON object, got: " + o);
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        assertInstanceOf(List.class, o, "Expected JSON array, got: " + o);
        return (List<Object>) o;
    }

    // -------------------------------------------------------------------------
    // Ephemeral Localhost Mock Client Server
    // -------------------------------------------------------------------------

    private static final class MockLiveServer implements AutoCloseable {
        private final HttpServer server;
        private final String nonce;

        final List<String> configPosts = new CopyOnWriteArrayList<>();
        final List<String> posePosts = new CopyOnWriteArrayList<>();
        final List<String> pixelPosts = new CopyOnWriteArrayList<>();
        final List<String> frameAuditPosts = new CopyOnWriteArrayList<>();

        final AtomicInteger isaVgprs = new AtomicInteger(52);
        final AtomicLong isaLocalMemBytes = new AtomicLong(0L);
        final AtomicBoolean enableVsync = new AtomicBoolean(false);
        final AtomicBoolean vvlEnabled = new AtomicBoolean(false);
        final AtomicInteger policyMaxActiveLod = new AtomicInteger(1);
        final AtomicBoolean midFlightArenaPaused = new AtomicBoolean(false);
        final AtomicInteger midFlightLod0Evictions = new AtomicInteger(0);
        final AtomicInteger metricFrameSeq = new AtomicInteger(0);
        final AtomicReference<Double> frameIntervalMs = new AtomicReference<>(10.0);
        final AtomicBoolean injectFrameDropGap = new AtomicBoolean(false);
        final AtomicInteger initialDirtyRegions = new AtomicInteger(0);
        final AtomicInteger dirtyDrainStatusPolls = new AtomicInteger(0);
        final AtomicInteger statusPollCountAfterPose = new AtomicInteger(0);
        final AtomicBoolean keepDirtyDeferred = new AtomicBoolean(false);
        final AtomicLong midFlightGeneratedDeltaBytes = new AtomicLong(0L);

        final AtomicReference<String> configGetReply =
                new AtomicReference<>("{\"clipmapMaxLod\":1,\"maxFrustumDistance\":128}");
        final AtomicReference<String> frameAuditReply =
                new AtomicReference<>(
                        "{\"ok\":true,\"passed\":true,\"viewportWidth\":1280,\"viewportHeight\":720}");
        final AtomicReference<Function<String, String>> pixelResponder =
                new AtomicReference<>(
                        body -> "{\"ok\":true,\"isSky\":false,\"clipmapLod\":0,\"worldY\":64.0}");

        MockLiveServer(String nonce) throws IOException {
            this.nonce = nonce;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/api/automation/status",
                    ex -> {
                        drain(ex);
                        replyJson(ex, 200, buildStatusJson());
                    });
            server.createContext(
                    "/api/automation/await-steady",
                    ex -> {
                        drain(ex);
                        replyJson(ex, 200, "{\"ok\":true,\"newVvlErrors\":[]}");
                    });
            server.createContext(
                    "/api/automation/pose",
                    ex -> {
                        posePosts.add(drain(ex));
                        replyJson(ex, 200, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/automation/command",
                    ex -> {
                        drain(ex);
                        replyJson(ex, 200, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/config",
                    ex -> {
                        String body = drain(ex);
                        if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                            replyJson(ex, 200, configGetReply.get());
                        } else {
                            configPosts.add(body);
                            replyJson(ex, 200, "{\"ok\":true}");
                        }
                    });
            server.createContext(
                    "/api/shader-isa",
                    ex -> {
                        drain(ex);
                        replyJson(
                                ex,
                                200,
                                "[{\"passName\":\"BLIT_VOXEL\",\"analysis\":{\"vgprs\":"
                                        + isaVgprs.get()
                                        + ",\"sgprs\":32,\"spillInstructionCount\":0,\"explicitSpillBytes\":0,\"localMemoryBytes\":"
                                        + isaLocalMemBytes.get()
                                        + "}}]");
                    });
            server.createContext(
                    "/api/metrics",
                    ex -> {
                        drain(ex);
                        replyJson(ex, 200, buildMetricsJson());
                    });
            server.createContext(
                    "/api/inspect/frame-audit",
                    ex -> {
                        frameAuditPosts.add(drain(ex));
                        replyJson(ex, 200, frameAuditReply.get());
                    });
            server.createContext(
                    "/api/inspect/pixel",
                    ex -> {
                        String body = drain(ex);
                        pixelPosts.add(body);
                        replyJson(ex, 200, pixelResponder.get().apply(body));
                    });
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        private String buildStatusJson() {
            boolean midFlight = posePosts.size() >= 15;
            boolean arenaPaused = midFlight && midFlightArenaPaused.get();
            int lod0Evict = midFlight ? midFlightLod0Evictions.get() : 0;
            int postPosePolls =
                    posePosts.isEmpty() ? 0 : statusPollCountAfterPose.incrementAndGet();
            int drainAt = dirtyDrainStatusPolls.get();
            boolean drained = drainAt <= 0 || postPosePolls >= drainAt;
            int dirtyRegions;
            long bytesWritten;
            if (keepDirtyDeferred.get()) {
                dirtyRegions = initialDirtyRegions.get();
                bytesWritten = 1024L;
            } else if (drainAt <= 0) {
                dirtyRegions = 0;
                bytesWritten = 1024L;
            } else if (drained) {
                dirtyRegions = 0;
                bytesWritten = 1024L + 65_536L;
            } else {
                int initDirty = initialDirtyRegions.get();
                int remaining = Math.max(1, initDirty - ((postPosePolls * initDirty) / drainAt));
                dirtyRegions = remaining;
                bytesWritten = 1024L + ((long) postPosePolls * 2_048L);
            }
            long bytesGenerated = 1024L + (midFlight ? midFlightGeneratedDeltaBytes.get() : 0L);
            return "{"
                    + "\"ok\":true,\"worldLoaded\":true,\"ready\":true,\"windowIconified\":false,"
                    + "\"e2aNonce\":\""
                    + nonce
                    + "\",\"pid\":4242,"
                    + "\"timestampNanos\":"
                    + System.nanoTime()
                    + ","
                    + "\"totalAllocatedBytes\":10485760,\"voxelcClientAllocatedBytes\":10485760,"
                    + "\"gcCollectionCount\":0,\"gcCollectionTimeMs\":0,\"gcName\":\"G1 Young Generation\","
                    + "\"vclodBytesWritten\":"
                    + bytesWritten
                    + ",\"vclodBytesGenerated\":"
                    + bytesGenerated
                    + ",\"vclodDirtyRegions\":"
                    + dirtyRegions
                    + ","
                    + "\"vramUsedBytes\":524288000,\"horizonHoleCount\":0,\"liveThreadCount\":16,"
                    + "\"viewportWidth\":2560,\"viewportHeight\":1440,\"renderDistance\":12,"
                    + "\"policyMaxActiveLod\":"
                    + policyMaxActiveLod.get()
                    + ","
                    + "\"vvlEnabled\":"
                    + vvlEnabled.get()
                    + ",\"debugAllocatorEnabled\":false,"
                    + "\"enableVsync\":"
                    + enableVsync.get()
                    + ",\"maxFps\":260,"
                    + "\"vvlVoxelCErrorCount\":0,\"terrainPendingCount\":0,\"terrainPendingUploadCount\":0,"
                    + "\"vanillaChunksCompiling\":0,\"steadyFrames\":5,"
                    + "\"arenaPaused\":"
                    + arenaPaused
                    + ",\"generalPoolUtilPct\":42,"
                    + "\"lod0PressureEvictionCount\":"
                    + lod0Evict
                    + "}";
        }

        private String buildMetricsJson() {
            StringBuilder sb = new StringBuilder(2400);
            sb.append("{\"samples\":[");
            double interval = frameIntervalMs.get();
            for (int i = 0; i < 40; i++) {
                if (i > 0) sb.append(',');
                int step = (injectFrameDropGap.get() && i == 20) ? 5 : 1;
                int fi = metricFrameSeq.addAndGet(step);
                sb.append(
                        String.format(
                                Locale.ROOT,
                                "{\"frameIndex\":%d,\"frameIntervalMs\":%.2f,\"cpuTotalMs\":0.9}",
                                fi,
                                interval));
            }
            return sb.append("]}").toString();
        }

        private static String drain(HttpExchange ex) throws IOException {
            return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        }

        private static void replyJson(HttpExchange ex, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
