package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.voxelc.debug.core.flight.FlightTrack;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("fast")
final class ColdFrontierAndFlightCommandTest {

    @TempDir static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Class<?> cmdClass;
    private static Method runColdBackwardMethod;
    private static Method computeStartupMinMethod;
    private static Method computeStartupTimeoutMethod;
    private static Method computeStartupMaxPollsMethod;
    private static Method planBackwardFlightMethod;
    private static Method runRadialLoadMethod;
    private static Method handleFlightReplayMethod;
    private static Method parseOriginMethod;
    private static Method miniJsonParse;
    private static Method outcomePassedMethod;
    private static Method outcomeJsonMethod;

    @BeforeAll
    static void compileTools() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc =
                compiler.run(
                        null,
                        null,
                        errBuf,
                        "-sourcepath",
                        repoRoot.resolve("tools").toAbsolutePath().toString(),
                        "-d",
                        compiledDir.toString(),
                        repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                        repoRoot.resolve("tools/ColdFrontierAndFlightCommand.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString(),
                        repoRoot.resolve("tools/ScenarioRunnerCommand.java").toString());
        assertEquals(
                0,
                rc,
                "tools compilation failed: "
                        + errBuf.toString(StandardCharsets.UTF_8)
                        + diags.getDiagnostics());

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        ColdFrontierAndFlightCommandTest.class.getClassLoader());
        cmdClass = Class.forName("ColdFrontierAndFlightCommand", true, toolLoader);
        runColdBackwardMethod =
                cmdClass.getDeclaredMethod(
                        "runColdBackwardFrontierProbe",
                        HttpClient.class,
                        int.class,
                        double[].class,
                        double.class,
                        double.class,
                        boolean.class,
                        long.class);
        runColdBackwardMethod.setAccessible(true);
        computeStartupMinMethod =
                cmdClass.getDeclaredMethod("computeStartupMinResidentSections", int.class);
        computeStartupMinMethod.setAccessible(true);
        computeStartupTimeoutMethod =
                cmdClass.getDeclaredMethod("computeStartupWaitTimeoutMs", int.class);
        computeStartupTimeoutMethod.setAccessible(true);
        computeStartupMaxPollsMethod =
                cmdClass.getDeclaredMethod("computeStartupMaxPolls", long.class, long.class);
        computeStartupMaxPollsMethod.setAccessible(true);
        planBackwardFlightMethod =
                cmdClass.getDeclaredMethod(
                        "planBackwardFlight", int.class, double.class, double.class);
        planBackwardFlightMethod.setAccessible(true);
        runRadialLoadMethod =
                cmdClass.getDeclaredMethod(
                        "runRadialLoadOrderProbe",
                        HttpClient.class,
                        int.class,
                        double[].class,
                        int.class,
                        boolean.class,
                        long.class);
        runRadialLoadMethod.setAccessible(true);
        handleFlightReplayMethod =
                cmdClass.getDeclaredMethod(
                        "handleFlightReplay",
                        HttpClient.class,
                        int.class,
                        Path.class,
                        List.class,
                        PrintStream.class,
                        PrintStream.class,
                        long.class);
        handleFlightReplayMethod.setAccessible(true);
        parseOriginMethod =
                cmdClass.getDeclaredMethod("parseOriginOpt", List.class, double[].class);
        parseOriginMethod.setAccessible(true);

        Class<?> outcomeClass = Class.forName("ProbeCommand$SemanticOutcome", true, toolLoader);
        outcomePassedMethod = outcomeClass.getDeclaredMethod("passed");
        outcomePassedMethod.setAccessible(true);
        outcomeJsonMethod = outcomeClass.getDeclaredMethod("json");
        outcomeJsonMethod.setAccessible(true);

        Class<?> miniJsonClass = Class.forName("CliSupport$MiniJson", true, toolLoader);
        miniJsonParse = miniJsonClass.getDeclaredMethod("parse", String.class);
        miniJsonParse.setAccessible(true);
    }

    @AfterAll
    static void closeLoader() throws IOException {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void coldBackwardFrontierSamplesOverdueLod1PendingTrendAndMultipleBursts() throws Exception {
        double[] parsedOrigin =
                (double[])
                        parseOriginMethod.invoke(
                                null,
                                List.of("--origin", "2800,150,-2600"),
                                new double[] {2400, 140, 2400});
        assertEquals(2800.0, parsedOrigin[0], 1e-6);
        assertEquals(150.0, parsedOrigin[1], 1e-6);
        assertEquals(-2600.0, parsedOrigin[2], 1e-6);

        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MockServer srv = new MockServer()) {
            srv.probeReply.set(
                    "{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0}");
            Object cleanOut =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {2400.0, 140.0, 2400.0},
                            75.0,
                            2.0,
                            false,
                            0L);
            assertTrue((boolean) outcomePassedMethod.invoke(cleanOut));
            Map<String, Object> cleanMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(cleanOut));
            assertEquals("COLD_BACKWARD_FRONTIER", cleanMap.get("id"));
            assertEquals(4L, ((Number) cleanMap.get("probesChecked")).longValue());
            assertEquals(3L, ((Number) cleanMap.get("auditsChecked")).longValue());
            assertEquals(0L, ((Number) cleanMap.get("auditMoatPxMax")).longValue());
            assertEquals(75.0, ((Number) cleanMap.get("speedMps")).doubleValue(), 1e-6);
            assertTrue(((Number) cleanMap.get("maxOverdueLod1")).longValue() >= 12L);
            assertEquals("spiked_and_draining", cleanMap.get("pendingTrend"));

            // Sustained unbaked moat reported by frame-audit MUST fail COLD_BACKWARD_FRONTIER even
            // with 0 probe flicker!
            srv.auditReply.set(
                    "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,"
                            + "\"seamMoatSkyPixelCount\":640,\"transitionBand\":{\"missingColumns\":4,\"unbakedMoatColumns\":4}}");
            Object moatFailOut =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {2400.0, 140.0, 2400.0},
                            75.0,
                            2.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(moatFailOut),
                    "Unbaked sky moat from frame-audit must fail COLD_BACKWARD_FRONTIER");
            Map<String, Object> moatMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(moatFailOut));
            assertEquals(640L, ((Number) moatMap.get("auditMoatPxMax")).longValue());
            assertEquals(4L, ((Number) moatMap.get("auditUnbakedMoatColsMax")).longValue());

            // Stale L0 sample must surface exact (sx,sy,sz,cheb,px) diagnostics when
            // outsideRdStaleLod0SlotCount > 0!
            srv.auditReply.set(
                    "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,"
                            + "\"seamMoatSkyPixelCount\":0,\"transitionBand\":{\"missingColumns\":0,\"unbakedMoatColumns\":0},"
                            + "\"lodIntegrity\":{\"outsideRdStaleLod0SlotCount\":10,\"outsideRdStaleLod0PixelCount\":0,"
                            + "\"samples\":[{\"sx\":132,\"sy\":4,\"sz\":170,\"lod\":0,\"cheb\":23,\"pixels\":0}]}}");
            Object staleFailOut =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {2400.0, 140.0, 2400.0},
                            75.0,
                            2.0,
                            false,
                            0L);
            assertFalse((boolean) outcomePassedMethod.invoke(staleFailOut));
            Map<String, Object> staleMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(staleFailOut));
            assertEquals(10L, ((Number) staleMap.get("auditStaleLod0SlotsMax")).longValue());
            assertEquals("sx=132,sy=4,sz=170,cheb=23,px=0", staleMap.get("firstStaleLod0Sample"));

            srv.auditReply.set(
                    "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,"
                            + "\"seamMoatSkyPixelCount\":0,\"transitionBand\":{\"missingColumns\":0,\"unbakedMoatColumns\":0}}");

            // Flicker in one burst fails strict and succeeds in reportOnly
            srv.probeReply.set(
                    "{\"ok\":true,\"passed\":false,\"abaFlickerCount\":4,\"rotationalHoleCount\":1,\"flashCount\":2}");
            Object failOut =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {2400.0, 140.0, 2400.0},
                            75.0,
                            2.0,
                            false,
                            0L);
            assertFalse((boolean) outcomePassedMethod.invoke(failOut));
            Map<String, Object> failMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(failOut));
            assertEquals(4L, ((Number) failMap.get("abaFlickerMax")).longValue());
            assertEquals(2L, ((Number) failMap.get("flashMax")).longValue());
            assertEquals(1L, ((Number) failMap.get("rotHoleMax")).longValue());

            // Radial load order probe passes concentric fill and rejects row-major scanline
            srv.lodMapReply.set(
                    "{\"ok\":true,\"radialLoadOrder\":{\"passed\":true,\"sampleCount\":120,"
                            + "\"spearmanRho\":0.94,\"radialAuc\":0.98,\"farBeforeNearInversionRate\":0.02,\"verdict\":\"RADIAL_CONCENTRIC\"}}");
            Object radPass =
                    runRadialLoadMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {3200.0, 140.0, 3200.0},
                            12,
                            false,
                            0L);
            assertTrue((boolean) outcomePassedMethod.invoke(radPass));

            srv.lodMapReply.set(
                    "{\"ok\":true,\"radialLoadOrder\":{\"passed\":false,\"sampleCount\":120,"
                            + "\"spearmanRho\":0.01,\"radialAuc\":0.50,\"farBeforeNearInversionRate\":0.42,\"verdict\":\"ROW_SCAN_OR_NON_RADIAL\"}}");
            Object radFail =
                    runRadialLoadMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {3200.0, 140.0, 3200.0},
                            12,
                            false,
                            0L);
            assertFalse((boolean) outcomePassedMethod.invoke(radFail));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void coldBackwardFrontierExtractsMetricsFromFailingProbeJsonWithOkFalse() throws Exception {
        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MockServer srv = new MockServer()) {
            srv.probeReply.set(
                    "{\"ok\":false,\"passed\":false,\"abaFlickerCount\":5,\"rotationalHoleCount\":3,\"flashCount\":2}");
            Object failOut =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {2400.0, 140.0, 2400.0},
                            75.0,
                            2.0,
                            false,
                            0L);
            assertFalse((boolean) outcomePassedMethod.invoke(failOut));
            Map<String, Object> failMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(failOut));
            assertEquals(4L, ((Number) failMap.get("probesChecked")).longValue());
            assertEquals(4L, ((Number) failMap.get("probeFailures")).longValue());
            assertEquals(5L, ((Number) failMap.get("abaFlickerMax")).longValue());
            assertEquals(2L, ((Number) failMap.get("flashMax")).longValue());
            assertEquals(3L, ((Number) failMap.get("rotHoleMax")).longValue());

            // Error JSON lacking probe fields must NOT increment probesChecked
            srv.probeReply.set(
                    "{\"ok\":false,\"errorCode\":\"CAPTURE_UNAVAILABLE\",\"error\":\"not active\"}");
            Object errOut =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {2400.0, 140.0, 2400.0},
                            75.0,
                            2.0,
                            true,
                            0L);
            assertFalse((boolean) outcomePassedMethod.invoke(errOut));
            Map<String, Object> errMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(errOut));
            assertEquals(0L, ((Number) errMap.get("probesChecked")).longValue());
            assertEquals(4L, ((Number) errMap.get("probeFailures")).longValue());
            assertEquals(0L, ((Number) errMap.get("abaFlickerMax")).longValue());
            assertEquals(0L, ((Number) errMap.get("flashMax")).longValue());
            assertEquals(0L, ((Number) errMap.get("rotHoleMax")).longValue());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void flightReplayDrivesKeyframesAndRunsOptionalProbes(@TempDir Path tempRepo) throws Exception {
        Path flightsDir = tempRepo.resolve("voxelc-adapter/run/voxelc-automation/flights");
        FlightTrack track =
                new FlightTrack(
                        "demo_track",
                        "world",
                        "terrain",
                        50,
                        List.of(
                                new FlightTrack.Keyframe(0L, 100.0, 130.0, 200.0, 15.0f, 10.0f),
                                new FlightTrack.Keyframe(2000L, 150.0, 132.0, 250.0, 20.0f, 12.0f),
                                new FlightTrack.Keyframe(
                                        4000L, 200.0, 135.0, 300.0, 25.0f, 14.0f)));
        track.save(flightsDir);

        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MockServer srv = new MockServer()) {
            srv.probeReply.set(
                    "{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0}");
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            int rc =
                    (int)
                            handleFlightReplayMethod.invoke(
                                    null,
                                    http,
                                    srv.port(),
                                    tempRepo,
                                    List.of("demo_track", "--probe", "--speed-scale", "2.0"),
                                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                    new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                                    0L);
            assertEquals(0, rc, errBuf.toString(StandardCharsets.UTF_8));
            assertEquals(3, srv.posePosts.size());
            assertEquals(2, srv.probePosts.size());
            Map<String, Object> rep =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outBuf.toString(StandardCharsets.UTF_8));
            assertEquals(Boolean.TRUE, rep.get("ok"));
            assertEquals("demo_track", rep.get("track"));
            assertEquals(3L, ((Number) rep.get("keyframes")).longValue());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void radialLoadOrderWaitsForDelayedColdArrivalsAndEnforcesStrictCriteria() throws Exception {
        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MockServer srv = new MockServer()) {
            // Simulate C2ME cold-teleport spike: 25 polls of 0 arrivals, then concentric ramp to
            // 160 samples.
            srv.lodMapSeq.set(0);
            srv.lodMapQueries.clear();
            srv.lodMapResponder.set(seq -> {
                if (seq <= 25) {
                    return "{\"ok\":true,\"radialLoadOrder\":{\"passed\":false,\"sampleCount\":0,"
                            + "\"spearmanRho\":0.0,\"radialAuc\":0.0,\"farBeforeNearInversionRate\":1.0,"
                            + "\"verdict\":\"INSUFFICIENT_SAMPLES\"}}";
                }
                int samples =
                        switch (seq) {
                            case 26 -> 20;
                            case 27 -> 60;
                            case 28 -> 105;
                            default -> 160;
                        };
                return "{\"ok\":true,\"radialLoadOrder\":{\"passed\":true,\"sampleCount\":"
                        + samples
                        + ",\"spearmanRho\":0.91,\"radialAuc\":0.96,\"farBeforeNearInversionRate\":0.03,"
                        + "\"verdict\":\"RADIAL_CONCENTRIC\"}}";
            });
            Object delayedPass =
                    runRadialLoadMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {7200.0, 140.0, 7200.0},
                            16,
                            false,
                            0L);
            assertTrue(
                    (boolean) outcomePassedMethod.invoke(delayedPass),
                    "Delayed concentric cold arrivals past old 12-poll cap must pass");
            Map<String, Object> passMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(delayedPass));
            assertEquals(160L, ((Number) passMap.get("sampleCount")).longValue());
            assertEquals(29L, ((Number) passMap.get("pollsOk")).longValue());
            assertTrue(((Number) passMap.get("firstArrivalWaitMs")).longValue() >= 0L);
            assertTrue(srv.lodMapQueries.getFirst().contains("resetRadial=true"));
            assertFalse(srv.lodMapQueries.get(1).contains("resetRadial=true"));

            // Delayed non-radial (row-major scanline) ramp MUST still fail strictly.
            srv.lodMapSeq.set(0);
            srv.lodMapResponder.set(seq -> {
                if (seq <= 20) {
                    return "{\"ok\":true,\"radialLoadOrder\":{\"passed\":false,\"sampleCount\":0,"
                            + "\"spearmanRho\":0.0,\"radialAuc\":0.0,\"farBeforeNearInversionRate\":1.0,"
                            + "\"verdict\":\"INSUFFICIENT_SAMPLES\"}}";
                }
                int samples = seq == 21 ? 40 : 160;
                return "{\"ok\":true,\"radialLoadOrder\":{\"passed\":false,\"sampleCount\":"
                        + samples
                        + ",\"spearmanRho\":0.05,\"radialAuc\":0.51,\"farBeforeNearInversionRate\":0.44,"
                        + "\"verdict\":\"ROW_SCAN_OR_NON_RADIAL\"}}";
            });
            Object delayedFail =
                    runRadialLoadMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {7200.0, 140.0, 7200.0},
                            16,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(delayedFail),
                    "Non-radial delayed arrivals must still fail strictly");
            Map<String, Object> failMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(delayedFail));
            assertEquals(160L, ((Number) failMap.get("sampleCount")).longValue());
            assertEquals("ROW_SCAN_OR_NON_RADIAL", failMap.get("verdict"));

            // Persistent zero arrivals terminates cleanly at first-arrival budget with
            // INSUFFICIENT_SAMPLES.
            srv.lodMapSeq.set(0);
            srv.lodMapResponder.set(_ ->
                    "{\"ok\":true,\"radialLoadOrder\":{\"passed\":false,\"sampleCount\":0,"
                            + "\"spearmanRho\":0.0,\"radialAuc\":0.0,\"farBeforeNearInversionRate\":1.0,"
                            + "\"verdict\":\"INSUFFICIENT_SAMPLES\"}}");
            Object neverArrived =
                    runRadialLoadMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {7200.0, 140.0, 7200.0},
                            16,
                            false,
                            0L);
            assertFalse((boolean) outcomePassedMethod.invoke(neverArrived));
            Map<String, Object> zeroMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(neverArrived));
            assertEquals(0L, ((Number) zeroMap.get("sampleCount")).longValue());
            assertEquals(80L, ((Number) zeroMap.get("pollsOk")).longValue());
            assertEquals(-1L, ((Number) zeroMap.get("firstArrivalWaitMs")).longValue());
        }
    }

    @Test
    void coldBackwardFrontierScalesStartupTargetAndFlightEnvelopeByRenderDistance()
            throws Exception {
        var defaultSpeedField = cmdClass.getDeclaredField("DEFAULT_COLD_SPEED_MPS");
        defaultSpeedField.setAccessible(true);
        double defaultSpeed = defaultSpeedField.getDouble(null);
        var defaultDurField = cmdClass.getDeclaredField("DEFAULT_COLD_DURATION_SEC");
        defaultDurField.setAccessible(true);
        double defaultDur = defaultDurField.getDouble(null);
        assertEquals(
                45.0,
                defaultSpeed,
                1e-6,
                "Default cold backward speed should be 45 m/s (1.5x Elytra)");
        assertEquals(
                5.0,
                defaultDur,
                1e-6,
                "Default cold backward duration should be 5.0 s (~225m / 14 chunks)");

        assertEquals(512, (int) computeStartupMinMethod.invoke(null, 8));
        assertEquals(864, (int) computeStartupMinMethod.invoke(null, 12));
        assertEquals(1536, (int) computeStartupMinMethod.invoke(null, 16));
        assertEquals(2048, (int) computeStartupMinMethod.invoke(null, 20));
        assertEquals(2048, (int) computeStartupMinMethod.invoke(null, 32));

        assertEquals(20_000L, (long) computeStartupTimeoutMethod.invoke(null, 4));
        assertEquals(20_000L, (long) computeStartupTimeoutMethod.invoke(null, 8));
        assertEquals(20_000L, (long) computeStartupTimeoutMethod.invoke(null, 12));
        assertEquals(20_000L, (long) computeStartupTimeoutMethod.invoke(null, 13));
        assertEquals(45_000L, (long) computeStartupTimeoutMethod.invoke(null, 14));
        assertEquals(45_000L, (long) computeStartupTimeoutMethod.invoke(null, 15));
        assertEquals(60_000L, (long) computeStartupTimeoutMethod.invoke(null, 16));
        assertEquals(60_000L, (long) computeStartupTimeoutMethod.invoke(null, 20));
        assertEquals(60_000L, (long) computeStartupTimeoutMethod.invoke(null, 32));
        assertEquals(134, (int) computeStartupMaxPollsMethod.invoke(null, 20_000L, 150L));
        assertEquals(300, (int) computeStartupMaxPollsMethod.invoke(null, 45_000L, 150L));
        assertEquals(400, (int) computeStartupMaxPollsMethod.invoke(null, 60_000L, 150L));

        Class<?> planClass =
                Class.forName("ColdFrontierAndFlightCommand$FlightPlan", true, toolLoader);
        Method totalStepsM = planClass.getDeclaredMethod("totalSteps");
        Method cp1M = planClass.getDeclaredMethod("cp1");
        Method cp2M = planClass.getDeclaredMethod("cp2");
        Method cp3M = planClass.getDeclaredMethod("cp3");
        Method plannedDistM = planClass.getDeclaredMethod("plannedTotalDistM");
        totalStepsM.setAccessible(true);
        cp1M.setAccessible(true);
        cp2M.setAccessible(true);
        cp3M.setAccessible(true);
        plannedDistM.setAccessible(true);

        Object planRd16 = planBackwardFlightMethod.invoke(null, 16, defaultSpeed, defaultDur);
        int steps16 = (int) totalStepsM.invoke(planRd16);
        int cp1_16 = (int) cp1M.invoke(planRd16);
        int cp2_16 = (int) cp2M.invoke(planRd16);
        int cp3_16 = (int) cp3M.invoke(planRd16);
        double dist16 = (double) plannedDistM.invoke(planRd16);
        assertEquals(
                225.0,
                dist16,
                1e-6,
                "Default RD=16 total travel distance must stay ~225m inside initial disk");
        assertTrue(cp1_16 >= 2 && cp1_16 < cp2_16 && cp2_16 < cp3_16 && cp3_16 <= steps16);
        double probeDist16 = defaultSpeed * (32.0 / 60.0);
        double d1_16 = cp1_16 * (defaultSpeed * 0.1) + probeDist16;
        double d3_16 = cp3_16 * (defaultSpeed * 0.1) + 3.0 * probeDist16;
        assertTrue(
                d1_16 >= 156.0 && d3_16 <= 246.0,
                "RD=16 audit checkpoints must fall within the initial disk envelope, got ["
                        + d1_16
                        + ", "
                        + d3_16
                        + "]");

        Object planRd12 = planBackwardFlightMethod.invoke(null, 12, defaultSpeed, defaultDur);
        int steps12 = (int) totalStepsM.invoke(planRd12);
        int cp1_12 = (int) cp1M.invoke(planRd12);
        int cp2_12 = (int) cp2M.invoke(planRd12);
        int cp3_12 = (int) cp3M.invoke(planRd12);
        assertTrue(cp1_12 >= 2 && cp1_12 < cp2_12 && cp2_12 < cp3_12 && cp3_12 <= steps12);
        double d1_12 = cp1_12 * (defaultSpeed * 0.1) + probeDist16;
        double d3_12 = cp3_12 * (defaultSpeed * 0.1) + 3.0 * probeDist16;
        assertTrue(
                d1_12 >= 116.0 && d3_12 <= 186.0,
                "RD=12 audit checkpoints must tighten to RD=12 envelope, got ["
                        + d1_12
                        + ", "
                        + d3_12
                        + "]");
    }

    @Test
    @SuppressWarnings("unchecked")
    void coldBackwardFrontierWaitsForInitialLocalTerrainBeforeFlyingBackward() throws Exception {
        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MockServer srv = new MockServer()) {
            AtomicInteger poseCountAtConvergence = new AtomicInteger(-1);
            srv.statusSeq.set(0);
            srv.posePosts.clear();
            srv.probePosts.clear();
            srv.statusResponder.set(seq -> {
                // Polls 1-2: stale pre-teleport camera far from origin (0,0) with old chunks ->
                // must NOT exit!
                if (seq <= 2) {
                    return "{\"ok\":true,\"renderDistance\":16,\"camX\":0.0,\"camZ\":0.0,\"terrainPendingCount\":0,"
                            + "\"horizonOverdueLod1Count\":0,\"vclodDirtyRegions\":0,"
                            + "\"residentSections\":2400,\"vvlVoxelCErrorCount\":0}";
                }
                // Polls 3-8: virgin C2ME chunkgen at (9600,9600), 0 resident sections.
                if (seq <= 8) {
                    return "{\"ok\":true,\"renderDistance\":16,\"camX\":9600.0,\"camZ\":9600.0,\"terrainPendingCount\":0,"
                            + "\"horizonOverdueLod1Count\":0,\"vclodDirtyRegions\":0,"
                            + "\"residentSections\":0,\"vvlVoxelCErrorCount\":0}";
                }
                // Polls 9-10: tiny 50-chunk startup island (309 / 1100 sections < 1536 at RD=16)
                // with pending=0 -> must NOT exit!
                if (seq <= 10) {
                    int res = seq == 9 ? 309 : 1100;
                    return "{\"ok\":true,\"renderDistance\":16,\"camX\":9600.0,\"camZ\":9600.0,\"terrainPendingCount\":0,"
                            + "\"horizonOverdueLod1Count\":0,\"vclodDirtyRegions\":1,"
                            + "\"residentSections\":"
                            + res
                            + ",\"vvlVoxelCErrorCount\":0}";
                }
                // Polls 11-13: resident >= 1536, but pending rising (0 -> 100 -> 200) then spiking
                // (2400 > 256) -> must NOT exit!
                if (seq <= 13) {
                    int pending = seq == 11 ? 100 : (seq == 12 ? 200 : 2400);
                    return "{\"ok\":true,\"renderDistance\":16,\"camX\":9600.0,\"camZ\":9600.0,\"terrainPendingCount\":"
                            + pending
                            + ","
                            + "\"horizonOverdueLod1Count\":4,\"vclodDirtyRegions\":5,"
                            + "\"residentSections\":1600,\"vvlVoxelCErrorCount\":0}";
                }
                // Poll 14: initial RD=16 terrain disk converged (resident >= 1536 AND pending <=
                // 256 trending down 2400 -> 140)!
                if (seq == 14) {
                    poseCountAtConvergence.set(srv.posePosts.size());
                    return "{\"ok\":true,\"renderDistance\":16,\"camX\":9600.0,\"camZ\":9600.0,\"terrainPendingCount\":140,"
                            + "\"horizonOverdueLod1Count\":0,\"vclodDirtyRegions\":1,"
                            + "\"residentSections\":1720,\"vvlVoxelCErrorCount\":0}";
                }
                // Flight steps (seq >= 15): real terrain stays resident while flying backward.
                int res = Math.max(1450, 1720 - (seq - 14) * 5);
                return "{\"ok\":true,\"renderDistance\":16,\"camX\":9600.0,\"camZ\":9600.0,\"terrainPendingCount\":80,"
                        + "\"horizonOverdueLod1Count\":2,\"vclodDirtyRegions\":3,"
                        + "\"residentSections\":"
                        + res
                        + ",\"vvlVoxelCErrorCount\":0}";
            });

            Object out =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {9600.0, 140.0, 9600.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertTrue(
                    (boolean) outcomePassedMethod.invoke(out),
                    "Cold backward frontier should pass once RD-scaled initial local terrain is awaited");
            assertEquals(
                    1,
                    poseCountAtConvergence.get(),
                    "No backward-flight poses may be sent before RD=16 terrain reaches >= 1536 sections and drains");
            assertEquals(
                    36,
                    srv.posePosts.size(),
                    "Expected 1 initial origin pose + 34 flight steps + 1 trail-aligned yaw-sweep aim pose");
            Map<String, Object> m =
                    (Map<String, Object>) miniJsonParse.invoke(null, outcomeJsonMethod.invoke(out));
            assertEquals(45.0, ((Number) m.get("speedMps")).doubleValue(), 1e-6);
            assertEquals(16L, ((Number) m.get("rdChunks")).longValue());
            assertEquals(1536L, ((Number) m.get("startupMinTargetSections")).longValue());
            assertEquals(60_000L, ((Number) m.get("startupTimeoutMs")).longValue());
            assertEquals(225.0, ((Number) m.get("plannedTravelDistM")).doubleValue(), 1e-6);
            assertEquals(1720L, ((Number) m.get("startupResidentSections")).longValue());
            assertTrue(
                    ((Number) m.get("minResidentSections")).longValue() >= 1450L,
                    "Flight must start over real resident terrain, not a tiny 50-chunk island");

            // Verify yaw sweep aims across the freshly visited backward-flight trail (NOT +144 deg
            // into ungenerated air!)
            String yawSweepPose = srv.posePosts.getLast();
            assertTrue(
                    yawSweepPose.contains("\"yaw\":-1.00"),
                    "Yaw sweep must start at yaw-36 (-1.00 deg) across the backward-flight trail, got "
                            + yawSweepPose);
            String yawSweepProbe = srv.probePosts.getLast();
            assertTrue(
                    yawSweepProbe.contains("\"label\":\"cold_back_unfrozen_yaw_sweep\"")
                            && yawSweepProbe.contains("\"frames\":16")
                            && yawSweepProbe.contains("\"yawDegPerFrame\":2.50"),
                    "Yaw sweep must pan 16x2.5 deg across the visited trail, got " + yawSweepProbe);

            // RD=12 relaxes startup threshold proportionally (12*12*6 = 864 sections) so 920
            // sections converges cleanly.
            AtomicInteger rd12PoseAtConv = new AtomicInteger(-1);
            srv.statusSeq.set(0);
            srv.posePosts.clear();
            srv.statusResponder.set(seq -> {
                if (seq == 1) {
                    return "{\"ok\":true,\"renderDistance\":12,\"camX\":4800.0,\"camZ\":4800.0,\"terrainPendingCount\":0,"
                            + "\"residentSections\":700,\"vvlVoxelCErrorCount\":0}";
                }
                if (seq == 2) {
                    rd12PoseAtConv.set(srv.posePosts.size());
                }
                return "{\"ok\":true,\"renderDistance\":12,\"camX\":4800.0,\"camZ\":4800.0,\"terrainPendingCount\":0,"
                        + "\"residentSections\":920,\"vvlVoxelCErrorCount\":0}";
            });
            Object rd12Out =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {4800.0, 140.0, 4800.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertTrue((boolean) outcomePassedMethod.invoke(rd12Out));
            assertEquals(1, rd12PoseAtConv.get());
            Map<String, Object> rd12Map =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(rd12Out));
            assertEquals(12L, ((Number) rd12Map.get("rdChunks")).longValue());
            assertEquals(864L, ((Number) rd12Map.get("startupMinTargetSections")).longValue());
            assertEquals(20_000L, ((Number) rd12Map.get("startupTimeoutMs")).longValue());
            assertEquals(920L, ((Number) rd12Map.get("startupResidentSections")).longValue());

            // Even after startup wait timeout with 0 sections, moat/hole/flash failures remain
            // strictly fatal.
            srv.statusSeq.set(0);
            srv.statusResponder.set(_ ->
                    "{\"ok\":true,\"renderDistance\":16,\"camX\":4800.0,\"camZ\":4800.0,\"terrainPendingCount\":0,"
                            + "\"horizonOverdueLod1Count\":0,\"vclodDirtyRegions\":0,"
                            + "\"residentSections\":0,\"vvlVoxelCErrorCount\":0}");
            srv.auditReply.set(
                    "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":12,"
                            + "\"seamMoatSkyPixelCount\":5000,\"transitionBand\":{\"missingColumns\":18,\"unbakedMoatColumns\":18}}");
            Object timedOutFail =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {4800.0, 140.0, 4800.0},
                            60.0,
                            1.0,
                            false,
                            0L);
            assertFalse((boolean) outcomePassedMethod.invoke(timedOutFail));
            Map<String, Object> failMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(timedOutFail));
            assertEquals(0L, ((Number) failMap.get("startupResidentSections")).longValue());
            assertEquals(60_000L, ((Number) failMap.get("startupTimeoutMs")).longValue());
            assertEquals(12L, ((Number) failMap.get("auditHolePxMax")).longValue());
            assertEquals(5000L, ((Number) failMap.get("auditMoatPxMax")).longValue());
            assertEquals(18L, ((Number) failMap.get("auditMissingColsMax")).longValue());
            assertEquals(18L, ((Number) failMap.get("auditUnbakedMoatColsMax")).longValue());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void coldBackwardFrontierScalesStartupWaitTimeoutForHighRdC2me() throws Exception {
        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MockServer srv = new MockServer()) {
            // Virgin RD=16 C2ME still generating past old 20s cap (134 polls at 150ms): must wait
            // until pending drains!
            AtomicInteger poseCountAtDrain = new AtomicInteger(-1);
            srv.statusSeq.set(0);
            srv.posePosts.clear();
            srv.statusResponder.set(seq -> {
                if (seq <= 180) {
                    return "{\"ok\":true,\"renderDistance\":16,\"camX\":16000.0,\"camZ\":16000.0,"
                            + "\"terrainPendingCount\":10856,\"horizonOverdueLod1Count\":0,"
                            + "\"vclodDirtyRegions\":12,\"residentSections\":7939,\"vvlVoxelCErrorCount\":0}";
                }
                if (seq == 181) {
                    return "{\"ok\":true,\"renderDistance\":16,\"camX\":16000.0,\"camZ\":16000.0,"
                            + "\"terrainPendingCount\":512,\"horizonOverdueLod1Count\":0,"
                            + "\"vclodDirtyRegions\":2,\"residentSections\":9600,\"vvlVoxelCErrorCount\":0}";
                }
                if (seq == 182) {
                    poseCountAtDrain.set(srv.posePosts.size());
                    return "{\"ok\":true,\"renderDistance\":16,\"camX\":16000.0,\"camZ\":16000.0,"
                            + "\"terrainPendingCount\":200,\"horizonOverdueLod1Count\":0,"
                            + "\"vclodDirtyRegions\":1,\"residentSections\":9850,\"vvlVoxelCErrorCount\":0}";
                }
                return "{\"ok\":true,\"renderDistance\":16,\"camX\":16000.0,\"camZ\":16000.0,"
                        + "\"terrainPendingCount\":64,\"horizonOverdueLod1Count\":0,"
                        + "\"vclodDirtyRegions\":1,\"residentSections\":9850,\"vvlVoxelCErrorCount\":0}";
            });
            Object rd16Out =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {16000.0, 140.0, 16000.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertTrue(
                    (boolean) outcomePassedMethod.invoke(rd16Out),
                    "RD=16 virgin C2ME draining past old 20s poll cap must converge before flying backward");
            assertEquals(
                    1,
                    poseCountAtDrain.get(),
                    "No backward flight pose may be sent until RD=16 pending drains past poll 180");
            Map<String, Object> rd16Map =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(rd16Out));
            assertEquals(16L, ((Number) rd16Map.get("rdChunks")).longValue());
            assertEquals(60_000L, ((Number) rd16Map.get("startupTimeoutMs")).longValue());
            assertEquals(9850L, ((Number) rd16Map.get("startupResidentSections")).longValue());
            assertEquals(200L, ((Number) rd16Map.get("pendingStart")).longValue());

            // RD=12 keeps the tighter 20s startup timeout cap (134 startup polls at 150ms) and
            // still fails strictly.
            srv.statusSeq.set(0);
            srv.posePosts.clear();
            srv.statusResponder.set(_ ->
                    "{\"ok\":true,\"renderDistance\":12,\"camX\":4800.0,\"camZ\":4800.0,"
                            + "\"terrainPendingCount\":4096,\"horizonOverdueLod1Count\":0,"
                            + "\"vclodDirtyRegions\":4,\"residentSections\":920,\"vvlVoxelCErrorCount\":0}");
            srv.auditReply.set(
                    "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":5,"
                            + "\"seamMoatSkyPixelCount\":120,\"transitionBand\":{\"missingColumns\":3,\"unbakedMoatColumns\":1}}");
            Object rd12Stuck =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {4800.0, 140.0, 4800.0},
                            60.0,
                            1.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(rd12Stuck),
                    "Stuck RD=12 with non-zero audit holes/moats must fail strictly");
            Map<String, Object> rd12Map =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(rd12Stuck));
            long rd12Steps = ((Number) rd12Map.get("stepsSampled")).longValue();
            assertEquals(20_000L, ((Number) rd12Map.get("startupTimeoutMs")).longValue());
            assertEquals(
                    134L + rd12Steps,
                    srv.statusSeq.get(),
                    "RD=12 startup wait must stay capped at 20s (134 polls), not expand to high-RD cap");

            // RD=14 scales to 45s (300 startup polls at 150ms) and still fails strictly on audit
            // defects.
            srv.statusSeq.set(0);
            srv.posePosts.clear();
            srv.statusResponder.set(_ ->
                    "{\"ok\":true,\"renderDistance\":14,\"camX\":4800.0,\"camZ\":4800.0,"
                            + "\"terrainPendingCount\":4096,\"horizonOverdueLod1Count\":0,"
                            + "\"vclodDirtyRegions\":4,\"residentSections\":1200,\"vvlVoxelCErrorCount\":0}");
            Object rd14Stuck =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {4800.0, 140.0, 4800.0},
                            60.0,
                            1.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(rd14Stuck),
                    "Stuck RD=14 with non-zero audit holes/moats must fail strictly");
            Map<String, Object> rd14Map =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(rd14Stuck));
            long rd14Steps = ((Number) rd14Map.get("stepsSampled")).longValue();
            assertEquals(45_000L, ((Number) rd14Map.get("startupTimeoutMs")).longValue());
            assertEquals(
                    300L + rd14Steps,
                    srv.statusSeq.get(),
                    "RD=14 startup wait must scale to 45s (300 polls)");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void coldBackwardFrontierAllowsInFlightRearMissingColsWhileGatingInFrustumAndSettled360()
            throws Exception {
        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MockServer srv = new MockServer()) {
            srv.probeReply.set(
                    "{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0}");
            // 1. In-flight rear-hemisphere C2ME arrivals (missingColumns=81,
            // inFrustumMissingColumns=0, all visual=0)
            //    followed by settled 360 missingColumns=0 -> MUST PASS!
            srv.auditResponder.set(req ->
                    req.contains("cold_back_settled_audit")
                            ? "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0}}"
                            : "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":81,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0}}");
            Object rearPass =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {35200.0, 140.0, 35200.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertTrue(
                    (boolean) outcomePassedMethod.invoke(rearPass),
                    "Rear-hemisphere in-flight C2ME arrivals with 0 in-frustum/moat/hole and 0 settled must pass");
            Map<String, Object> passMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(rearPass));
            assertEquals(81L, ((Number) passMap.get("auditMissingColsMax")).longValue());
            assertEquals(0L, ((Number) passMap.get("auditInFrustumMissingColsMax")).longValue());
            assertEquals(0L, ((Number) passMap.get("settledMissingCols")).longValue());
            assertEquals(0L, ((Number) passMap.get("auditFailures")).longValue());

            // 2. Visible in-frustum missing column during flight -> MUST FAIL!
            srv.auditResponder.set(req ->
                    req.contains("cold_back_settled_audit")
                            ? "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0}}"
                            : "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":12,\"inFrustumMissingColumns\":2,\"unbakedMoatColumns\":0}}");
            Object inFrustumFail =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {35200.0, 140.0, 35200.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(inFrustumFail),
                    "In-frustum missing wake columns during backward flight must FAIL");
            Map<String, Object> inFMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(inFrustumFail));
            assertEquals(2L, ((Number) inFMap.get("auditInFrustumMissingColsMax")).longValue());

            // 3. Post-flight settled 360 missingColumns > 0 -> MUST FAIL!
            srv.auditResponder.set(req ->
                    req.contains("cold_back_settled_audit")
                            ? "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":3,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0}}"
                            : "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":81,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0}}");
            Object settledFail =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {35200.0, 140.0, 35200.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(settledFail),
                    "Settled post-flight 360 missingColumns > 0 must FAIL");
            Map<String, Object> setMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(settledFail));
            assertEquals(3L, ((Number) setMap.get("settledMissingCols")).longValue());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void coldBackwardFrontierReportsExactDefectCountersAndGatesRealDefectsStrictly()
            throws Exception {
        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MockServer srv = new MockServer()) {
            srv.probeReply.set(
                    "{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0}");
            // 1. Transient in-flight ringMismatch <= 24 with 0 hard defects and 0 settled -> PASSES
            // + prints counters!
            srv.auditResponder.set(req ->
                    req.contains("cold_back_settled_audit")
                            ? "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"insideRdMacroPixelCount\":0,\"blackSectionCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0,\"insideRdVramMacroColumns\":0},"
                                    + "\"lodIntegrity\":{\"disallowedLodSlotCount\":0,\"outsideRdStaleLod0SlotCount\":0,"
                                    + "\"outsideRdStaleLod0PixelCount\":0,\"retainedUnbakedHandoffLod0SlotCount\":0,"
                                    + "\"mixedLodColumnCount\":0,\"lodRingMismatchSlotCount\":0,\"insideRdEvictedSectionCount\":0}}"
                            : "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"insideRdMacroPixelCount\":0,\"blackSectionCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":12,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0,\"insideRdVramMacroColumns\":0},"
                                    + "\"lodIntegrity\":{\"disallowedLodSlotCount\":0,\"outsideRdStaleLod0SlotCount\":0,"
                                    + "\"outsideRdStaleLod0PixelCount\":0,\"retainedUnbakedHandoffLod0SlotCount\":18,"
                                    + "\"mixedLodColumnCount\":0,\"lodRingMismatchSlotCount\":9,\"insideRdEvictedSectionCount\":0}}");
            Object transientPass =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {35200.0, 140.0, 35200.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertTrue(
                    (boolean) outcomePassedMethod.invoke(transientPass),
                    "In-flight transient ringMismatch<=24 + tracked handoff with 0 hard/settled defects must pass");
            Map<String, Object> passMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(transientPass));
            assertEquals(
                    18L, ((Number) passMap.get("auditRetainedHandoffLod0SlotsMax")).longValue());
            assertEquals(9L, ((Number) passMap.get("auditRingMisSlotsMax")).longValue());
            assertEquals(0L, ((Number) passMap.get("auditStaleLod0SlotsMax")).longValue());
            assertEquals(0L, ((Number) passMap.get("settledRingMisSlots")).longValue());
            assertEquals(0L, ((Number) passMap.get("settledStaleLod0Slots")).longValue());

            // 2. Excess in-flight ringMismatch (> 24) -> MUST FAIL!
            srv.auditResponder.set(req ->
                    req.contains("cold_back_settled_audit")
                            ? "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0},"
                                    + "\"lodIntegrity\":{\"outsideRdStaleLod0SlotCount\":0,\"mixedLodColumnCount\":0,\"lodRingMismatchSlotCount\":0}}"
                            : "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0},"
                                    + "\"lodIntegrity\":{\"outsideRdStaleLod0SlotCount\":0,\"mixedLodColumnCount\":0,\"lodRingMismatchSlotCount\":25}}");
            Object ringOverFail =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {35200.0, 140.0, 35200.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(ringOverFail),
                    "In-flight ringMismatch > 24 must FAIL");
            Map<String, Object> ringOverMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(ringOverFail));
            assertEquals(25L, ((Number) ringOverMap.get("auditRingMisSlotsMax")).longValue());

            // 3. Leaked staleL0 OR mixedLodColumn OR settled ringMismatch -> MUST STRICTLY FAIL +
            // report exact counters!
            srv.auditResponder.set(req ->
                    req.contains("cold_back_settled_audit")
                            ? "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0},"
                                    + "\"lodIntegrity\":{\"outsideRdStaleLod0SlotCount\":1,\"mixedLodColumnCount\":0,\"lodRingMismatchSlotCount\":2}}"
                            : "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0},"
                                    + "\"lodIntegrity\":{\"outsideRdStaleLod0SlotCount\":3,\"outsideRdStaleLod0PixelCount\":240,\"mixedLodColumnCount\":1,\"lodRingMismatchSlotCount\":0}}");
            Object realDefectFail =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {35200.0, 140.0, 35200.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(realDefectFail),
                    "Leaked stale L0, mixed LOD column, and settled ring mismatch must strictly FAIL");
            Map<String, Object> defMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(realDefectFail));
            assertEquals(3L, ((Number) defMap.get("auditStaleLod0SlotsMax")).longValue());
            assertEquals(240L, ((Number) defMap.get("auditStaleLod0PxMax")).longValue());
            assertEquals(1L, ((Number) defMap.get("auditMixedLodColsMax")).longValue());
            assertEquals(1L, ((Number) defMap.get("settledStaleLod0Slots")).longValue());
            assertEquals(2L, ((Number) defMap.get("settledRingMisSlots")).longValue());

            // 4. Rear uncompiled in-flight inside-RD placeholder (inFrustumInsideRdVramMacro=0,
            // settled=0) passes,
            //    while inFrustumInsideRdVramMacro > 0 OR settled insideRdVramMacro > 0 strictly
            // fails!
            srv.auditResponder.set(req ->
                    req.contains("cold_back_settled_audit")
                            ? "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"insideRdMacroPixelCount\":0,\"blackSectionCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                                    + "\"unbakedMoatColumns\":0,\"insideRdVramMacroColumns\":0,\"inFrustumInsideRdVramMacroColumns\":0}}"
                            : "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"insideRdMacroPixelCount\":0,\"blackSectionCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                                    + "\"unbakedMoatColumns\":0,\"insideRdVramMacroColumns\":40,\"inFrustumInsideRdVramMacroColumns\":0}}");
            Object rearMacroPass =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {35200.0, 140.0, 35200.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertTrue(
                    (boolean) outcomePassedMethod.invoke(rearMacroPass),
                    "In-flight rear uncompiled placeholder (inFrustumInsideRdVramMacro=0, settled=0) must pass");
            Map<String, Object> rearMacroMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(rearMacroPass));
            assertEquals(
                    40L, ((Number) rearMacroMap.get("auditInsideRdVramMacroColsMax")).longValue());
            assertEquals(
                    0L,
                    ((Number) rearMacroMap.get("auditInFrustumInsideRdVramMacroColsMax"))
                            .longValue());
            assertEquals(
                    0L, ((Number) rearMacroMap.get("settledInsideRdVramMacroCols")).longValue());

            srv.auditResponder.set(req ->
                    req.contains("cold_back_settled_audit")
                            ? "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                                    + "\"unbakedMoatColumns\":0,\"insideRdVramMacroColumns\":0,\"inFrustumInsideRdVramMacroColumns\":0}}"
                            : "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                                    + "\"unbakedMoatColumns\":0,\"insideRdVramMacroColumns\":4,\"inFrustumInsideRdVramMacroColumns\":1}}");
            Object frontMacroFail =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {35200.0, 140.0, 35200.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(frontMacroFail),
                    "In-frustum or L0-known insideRdVramMacro > 0 must strictly FAIL");

            srv.auditResponder.set(req ->
                    req.contains("cold_back_settled_audit")
                            ? "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                                    + "\"unbakedMoatColumns\":0,\"insideRdVramMacroColumns\":2,\"inFrustumInsideRdVramMacroColumns\":0}}"
                            : "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                    + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                                    + "\"unbakedMoatColumns\":0,\"insideRdVramMacroColumns\":4,\"inFrustumInsideRdVramMacroColumns\":0}}");
            Object settledMacroFail =
                    runColdBackwardMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            new double[] {35200.0, 140.0, 35200.0},
                            45.0,
                            5.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(settledMacroFail),
                    "Settled insideRdVramMacro > 0 must strictly FAIL");
        }
    }

    private static final class MockServer implements AutoCloseable {
        private final HttpServer server;
        final List<String> posePosts = new CopyOnWriteArrayList<>();
        final List<String> probePosts = new CopyOnWriteArrayList<>();
        final List<String> auditPosts = new CopyOnWriteArrayList<>();
        final List<String> lodMapQueries = new CopyOnWriteArrayList<>();
        final AtomicInteger statusSeq = new AtomicInteger(0);
        final AtomicInteger lodMapSeq = new AtomicInteger(0);
        final AtomicReference<IntFunction<String>> statusResponder = new AtomicReference<>();
        final AtomicReference<IntFunction<String>> lodMapResponder = new AtomicReference<>();
        final AtomicReference<java.util.function.Function<String, String>> auditResponder =
                new AtomicReference<>();
        final AtomicReference<String> probeReply =
                new AtomicReference<>(
                        "{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0}");
        final AtomicReference<String> auditReply =
                new AtomicReference<>(
                        "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                + "\"transitionBand\":{\"missingColumns\":0,\"unbakedMoatColumns\":0}}");
        final AtomicReference<String> lodMapReply =
                new AtomicReference<>(
                        "{\"ok\":true,\"radialLoadOrder\":{\"passed\":true,\"sampleCount\":64,"
                                + "\"spearmanRho\":0.92,\"radialAuc\":0.97,\"farBeforeNearInversionRate\":0.01,\"verdict\":\"RADIAL_CONCENTRIC\"}}");

        MockServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/api/automation/pose",
                    ex -> {
                        posePosts.add(drain(ex));
                        replyJson(ex, 200, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/automation/status",
                    ex -> {
                        drain(ex);
                        int seq = statusSeq.incrementAndGet();
                        IntFunction<String> custom = statusResponder.get();
                        if (custom != null) {
                            replyJson(ex, 200, custom.apply(seq));
                            return;
                        }
                        int pending = seq == 1 ? 0 : (seq < 10 ? 1800 : 400);
                        int overdue = seq < 10 ? 14 : 2;
                        int dirty = seq < 10 ? 9 : 2;
                        int resident = Math.max(500, 2000 - seq * 25);
                        replyJson(
                                ex,
                                200,
                                "{\"ok\":true,\"terrainPendingCount\":"
                                        + pending
                                        + ",\"horizonOverdueLod1Count\":"
                                        + overdue
                                        + ",\"vclodDirtyRegions\":"
                                        + dirty
                                        + ",\"residentSections\":"
                                        + resident
                                        + ",\"vvlVoxelCErrorCount\":0}");
                    });
            server.createContext(
                    "/api/capture/probe",
                    ex -> {
                        probePosts.add(drain(ex));
                        replyJson(ex, 200, probeReply.get());
                    });
            server.createContext(
                    "/api/inspect/frame-audit",
                    ex -> {
                        String body = drain(ex);
                        auditPosts.add(body);
                        var custom = auditResponder.get();
                        replyJson(ex, 200, custom != null ? custom.apply(body) : auditReply.get());
                    });
            server.createContext(
                    "/api/inspect/lod-map",
                    ex -> {
                        drain(ex);
                        lodMapQueries.add(String.valueOf(ex.getRequestURI().getRawQuery()));
                        int seq = lodMapSeq.incrementAndGet();
                        IntFunction<String> custom = lodMapResponder.get();
                        replyJson(ex, 200, custom != null ? custom.apply(seq) : lodMapReply.get());
                    });
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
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
