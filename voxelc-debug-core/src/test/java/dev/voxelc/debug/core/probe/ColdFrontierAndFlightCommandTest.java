package dev.voxelc.debug.core.probe;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.voxelc.debug.core.flight.FlightTrack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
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
import javax.tools.JavaFileObject;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("fast")
final class ColdFrontierAndFlightCommandTest {

    @TempDir
    static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Class<?> cmdClass;
    private static Method runColdBackwardMethod;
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
        int rc = compiler.run(null, null, errBuf,
                "-sourcepath", repoRoot.resolve("tools").toAbsolutePath().toString(),
                "-d", compiledDir.toString(),
                repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                repoRoot.resolve("tools/ColdFrontierAndFlightCommand.java").toString(),
                repoRoot.resolve("tools/ProbeCommand.java").toString(),
                repoRoot.resolve("tools/ScenarioRunnerCommand.java").toString());
        assertEquals(0, rc, "tools compilation failed: " + errBuf.toString(StandardCharsets.UTF_8) + diags.getDiagnostics());

        toolLoader = new URLClassLoader(
                new URL[]{compiledDir.toUri().toURL()}, ColdFrontierAndFlightCommandTest.class.getClassLoader());
        cmdClass = Class.forName("ColdFrontierAndFlightCommand", true, toolLoader);
        runColdBackwardMethod = cmdClass.getDeclaredMethod(
                "runColdBackwardFrontierProbe",
                HttpClient.class, int.class, double[].class, double.class, double.class, boolean.class, long.class);
        runColdBackwardMethod.setAccessible(true);
        runRadialLoadMethod = cmdClass.getDeclaredMethod(
                "runRadialLoadOrderProbe",
                HttpClient.class, int.class, double[].class, int.class, boolean.class, long.class);
        runRadialLoadMethod.setAccessible(true);
        handleFlightReplayMethod = cmdClass.getDeclaredMethod(
                "handleFlightReplay",
                HttpClient.class, int.class, Path.class, List.class, PrintStream.class, PrintStream.class, long.class);
        handleFlightReplayMethod.setAccessible(true);
        parseOriginMethod = cmdClass.getDeclaredMethod("parseOriginOpt", List.class, double[].class);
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
        double[] parsedOrigin = (double[]) parseOriginMethod.invoke(
                null, List.of("--origin", "2800,150,-2600"), new double[]{2400, 140, 2400});
        assertEquals(2800.0, parsedOrigin[0], 1e-6);
        assertEquals(150.0, parsedOrigin[1], 1e-6);
        assertEquals(-2600.0, parsedOrigin[2], 1e-6);

        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
             MockServer srv = new MockServer()) {
            srv.probeReply.set("{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0}");
            Object cleanOut = runColdBackwardMethod.invoke(
                    null, http, srv.port(), new double[]{2400.0, 140.0, 2400.0}, 75.0, 2.0, false, 0L);
            assertTrue((boolean) outcomePassedMethod.invoke(cleanOut));
            Map<String, Object> cleanMap = (Map<String, Object>) miniJsonParse.invoke(null, outcomeJsonMethod.invoke(cleanOut));
            assertEquals("COLD_BACKWARD_FRONTIER", cleanMap.get("id"));
            assertEquals(4L, ((Number) cleanMap.get("probesChecked")).longValue());
            assertEquals(3L, ((Number) cleanMap.get("auditsChecked")).longValue());
            assertEquals(0L, ((Number) cleanMap.get("auditMoatPxMax")).longValue());
            assertEquals(75.0, ((Number) cleanMap.get("speedMps")).doubleValue(), 1e-6);
            assertTrue(((Number) cleanMap.get("maxOverdueLod1")).longValue() >= 12L);
            assertEquals("spiked_and_draining", cleanMap.get("pendingTrend"));

            // Sustained unbaked moat reported by frame-audit MUST fail COLD_BACKWARD_FRONTIER even with 0 probe flicker!
            srv.auditReply.set("{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,"
                    + "\"seamMoatSkyPixelCount\":640,\"transitionBand\":{\"missingColumns\":4,\"unbakedMoatColumns\":4}}");
            Object moatFailOut = runColdBackwardMethod.invoke(
                    null, http, srv.port(), new double[]{2400.0, 140.0, 2400.0}, 75.0, 2.0, false, 0L);
            assertFalse((boolean) outcomePassedMethod.invoke(moatFailOut),
                    "Unbaked sky moat from frame-audit must fail COLD_BACKWARD_FRONTIER");
            Map<String, Object> moatMap = (Map<String, Object>) miniJsonParse.invoke(null, outcomeJsonMethod.invoke(moatFailOut));
            assertEquals(640L, ((Number) moatMap.get("auditMoatPxMax")).longValue());
            assertEquals(4L, ((Number) moatMap.get("auditUnbakedMoatColsMax")).longValue());
            srv.auditReply.set("{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,"
                    + "\"seamMoatSkyPixelCount\":0,\"transitionBand\":{\"missingColumns\":0,\"unbakedMoatColumns\":0}}");

            // Flicker in one burst fails strict and succeeds in reportOnly
            srv.probeReply.set("{\"ok\":true,\"passed\":false,\"abaFlickerCount\":4,\"rotationalHoleCount\":1,\"flashCount\":2}");
            Object failOut = runColdBackwardMethod.invoke(
                    null, http, srv.port(), new double[]{2400.0, 140.0, 2400.0}, 75.0, 2.0, false, 0L);
            assertFalse((boolean) outcomePassedMethod.invoke(failOut));
            Map<String, Object> failMap = (Map<String, Object>) miniJsonParse.invoke(null, outcomeJsonMethod.invoke(failOut));
            assertEquals(4L, ((Number) failMap.get("abaFlickerMax")).longValue());
            assertEquals(2L, ((Number) failMap.get("flashMax")).longValue());
            assertEquals(1L, ((Number) failMap.get("rotHoleMax")).longValue());

            // Radial load order probe passes concentric fill and rejects row-major scanline
            srv.lodMapReply.set("{\"ok\":true,\"radialLoadOrder\":{\"passed\":true,\"sampleCount\":120,"
                    + "\"spearmanRho\":0.94,\"radialAuc\":0.98,\"farBeforeNearInversionRate\":0.02,\"verdict\":\"RADIAL_CONCENTRIC\"}}");
            Object radPass = runRadialLoadMethod.invoke(
                    null, http, srv.port(), new double[]{3200.0, 140.0, 3200.0}, 12, false, 0L);
            assertTrue((boolean) outcomePassedMethod.invoke(radPass));

            srv.lodMapReply.set("{\"ok\":true,\"radialLoadOrder\":{\"passed\":false,\"sampleCount\":120,"
                    + "\"spearmanRho\":0.01,\"radialAuc\":0.50,\"farBeforeNearInversionRate\":0.42,\"verdict\":\"ROW_SCAN_OR_NON_RADIAL\"}}");
            Object radFail = runRadialLoadMethod.invoke(
                    null, http, srv.port(), new double[]{3200.0, 140.0, 3200.0}, 12, false, 0L);
            assertFalse((boolean) outcomePassedMethod.invoke(radFail));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void coldBackwardFrontierExtractsMetricsFromFailingProbeJsonWithOkFalse() throws Exception {
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
             MockServer srv = new MockServer()) {
            srv.probeReply.set("{\"ok\":false,\"passed\":false,\"abaFlickerCount\":5,\"rotationalHoleCount\":3,\"flashCount\":2}");
            Object failOut = runColdBackwardMethod.invoke(
                    null, http, srv.port(), new double[]{2400.0, 140.0, 2400.0}, 75.0, 2.0, false, 0L);
            assertFalse((boolean) outcomePassedMethod.invoke(failOut));
            Map<String, Object> failMap = (Map<String, Object>) miniJsonParse.invoke(null, outcomeJsonMethod.invoke(failOut));
            assertEquals(4L, ((Number) failMap.get("probesChecked")).longValue());
            assertEquals(4L, ((Number) failMap.get("probeFailures")).longValue());
            assertEquals(5L, ((Number) failMap.get("abaFlickerMax")).longValue());
            assertEquals(2L, ((Number) failMap.get("flashMax")).longValue());
            assertEquals(3L, ((Number) failMap.get("rotHoleMax")).longValue());

            // Error JSON lacking probe fields must NOT increment probesChecked
            srv.probeReply.set("{\"ok\":false,\"errorCode\":\"CAPTURE_UNAVAILABLE\",\"error\":\"not active\"}");
            Object errOut = runColdBackwardMethod.invoke(
                    null, http, srv.port(), new double[]{2400.0, 140.0, 2400.0}, 75.0, 2.0, true, 0L);
            assertFalse((boolean) outcomePassedMethod.invoke(errOut));
            Map<String, Object> errMap = (Map<String, Object>) miniJsonParse.invoke(null, outcomeJsonMethod.invoke(errOut));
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
        FlightTrack track = new FlightTrack("demo_track", "world", "terrain", 50, List.of(
                new FlightTrack.Keyframe(0L, 100.0, 130.0, 200.0, 15.0f, 10.0f),
                new FlightTrack.Keyframe(2000L, 150.0, 132.0, 250.0, 20.0f, 12.0f),
                new FlightTrack.Keyframe(4000L, 200.0, 135.0, 300.0, 25.0f, 14.0f)));
        track.save(flightsDir);

        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
             MockServer srv = new MockServer()) {
            srv.probeReply.set("{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0}");
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            int rc = (int) handleFlightReplayMethod.invoke(
                    null, http, srv.port(), tempRepo,
                    List.of("demo_track", "--probe", "--speed-scale", "2.0"),
                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                    new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                    0L);
            assertEquals(0, rc, errBuf.toString(StandardCharsets.UTF_8));
            assertEquals(3, srv.posePosts.size());
            assertEquals(2, srv.probePosts.size());
            Map<String, Object> rep = (Map<String, Object>) miniJsonParse.invoke(null, outBuf.toString(StandardCharsets.UTF_8));
            assertEquals(Boolean.TRUE, rep.get("ok"));
            assertEquals("demo_track", rep.get("track"));
            assertEquals(3L, ((Number) rep.get("keyframes")).longValue());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void radialLoadOrderWaitsForDelayedColdArrivalsAndEnforcesStrictCriteria() throws Exception {
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
             MockServer srv = new MockServer()) {
            // Simulate C2ME cold-teleport spike: 25 polls of 0 arrivals, then concentric ramp to 160 samples.
            srv.lodMapSeq.set(0);
            srv.lodMapQueries.clear();
            srv.lodMapResponder.set(seq -> {
                if (seq <= 25) {
                    return "{\"ok\":true,\"radialLoadOrder\":{\"passed\":false,\"sampleCount\":0,"
                            + "\"spearmanRho\":0.0,\"radialAuc\":0.0,\"farBeforeNearInversionRate\":1.0,"
                            + "\"verdict\":\"INSUFFICIENT_SAMPLES\"}}";
                }
                int samples = switch (seq) {
                    case 26 -> 20;
                    case 27 -> 60;
                    case 28 -> 105;
                    default -> 160;
                };
                return "{\"ok\":true,\"radialLoadOrder\":{\"passed\":true,\"sampleCount\":" + samples
                        + ",\"spearmanRho\":0.91,\"radialAuc\":0.96,\"farBeforeNearInversionRate\":0.03,"
                        + "\"verdict\":\"RADIAL_CONCENTRIC\"}}";
            });
            Object delayedPass = runRadialLoadMethod.invoke(
                    null, http, srv.port(), new double[]{7200.0, 140.0, 7200.0}, 16, false, 0L);
            assertTrue((boolean) outcomePassedMethod.invoke(delayedPass),
                    "Delayed concentric cold arrivals past old 12-poll cap must pass");
            Map<String, Object> passMap = (Map<String, Object>) miniJsonParse.invoke(
                    null, outcomeJsonMethod.invoke(delayedPass));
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
                return "{\"ok\":true,\"radialLoadOrder\":{\"passed\":false,\"sampleCount\":" + samples
                        + ",\"spearmanRho\":0.05,\"radialAuc\":0.51,\"farBeforeNearInversionRate\":0.44,"
                        + "\"verdict\":\"ROW_SCAN_OR_NON_RADIAL\"}}";
            });
            Object delayedFail = runRadialLoadMethod.invoke(
                    null, http, srv.port(), new double[]{7200.0, 140.0, 7200.0}, 16, false, 0L);
            assertFalse((boolean) outcomePassedMethod.invoke(delayedFail),
                    "Non-radial delayed arrivals must still fail strictly");
            Map<String, Object> failMap = (Map<String, Object>) miniJsonParse.invoke(
                    null, outcomeJsonMethod.invoke(delayedFail));
            assertEquals(160L, ((Number) failMap.get("sampleCount")).longValue());
            assertEquals("ROW_SCAN_OR_NON_RADIAL", failMap.get("verdict"));

            // Persistent zero arrivals terminates cleanly at first-arrival budget with INSUFFICIENT_SAMPLES.
            srv.lodMapSeq.set(0);
            srv.lodMapResponder.set(_ -> "{\"ok\":true,\"radialLoadOrder\":{\"passed\":false,\"sampleCount\":0,"
                    + "\"spearmanRho\":0.0,\"radialAuc\":0.0,\"farBeforeNearInversionRate\":1.0,"
                    + "\"verdict\":\"INSUFFICIENT_SAMPLES\"}}");
            Object neverArrived = runRadialLoadMethod.invoke(
                    null, http, srv.port(), new double[]{7200.0, 140.0, 7200.0}, 16, false, 0L);
            assertFalse((boolean) outcomePassedMethod.invoke(neverArrived));
            Map<String, Object> zeroMap = (Map<String, Object>) miniJsonParse.invoke(
                    null, outcomeJsonMethod.invoke(neverArrived));
            assertEquals(0L, ((Number) zeroMap.get("sampleCount")).longValue());
            assertEquals(80L, ((Number) zeroMap.get("pollsOk")).longValue());
            assertEquals(-1L, ((Number) zeroMap.get("firstArrivalWaitMs")).longValue());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void coldBackwardFrontierWaitsForInitialLocalTerrainBeforeFlyingBackward() throws Exception {
        var defaultSpeedField = cmdClass.getDeclaredField("DEFAULT_COLD_SPEED_MPS");
        defaultSpeedField.setAccessible(true);
        double defaultSpeed = defaultSpeedField.getDouble(null);
        assertTrue(defaultSpeed >= 45.0 && defaultSpeed <= 60.0,
                "Default cold backward flight speed should be challenging yet realistic (45..60 m/s), got " + defaultSpeed);

        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
             MockServer srv = new MockServer()) {
            AtomicInteger poseCountAtConvergence = new AtomicInteger(-1);
            srv.statusSeq.set(0);
            srv.posePosts.clear();
            srv.statusResponder.set(seq -> {
                // Polls 1-2: stale pre-teleport camera far from origin (0,0) with old chunks -> must NOT exit!
                if (seq <= 2) {
                    return "{\"ok\":true,\"camX\":0.0,\"camZ\":0.0,\"terrainPendingCount\":0,"
                            + "\"horizonOverdueLod1Count\":0,\"vclodDirtyRegions\":0,"
                            + "\"residentSections\":2400,\"vvlVoxelCErrorCount\":0}";
                }
                // Polls 3-10: virgin C2ME chunkgen at (4800,4800), 0 resident sections.
                if (seq <= 10) {
                    return "{\"ok\":true,\"camX\":4800.0,\"camZ\":4800.0,\"terrainPendingCount\":0,"
                            + "\"horizonOverdueLod1Count\":0,\"vclodDirtyRegions\":0,"
                            + "\"residentSections\":0,\"vvlVoxelCErrorCount\":0}";
                }
                // Polls 11-13: initial cold chunks streaming in & uploading.
                if (seq <= 13) {
                    int res = seq == 11 ? 120 : (seq == 12 ? 320 : 900);
                    return "{\"ok\":true,\"camX\":4800.0,\"camZ\":4800.0,\"terrainPendingCount\":600,"
                            + "\"horizonOverdueLod1Count\":4,\"vclodDirtyRegions\":5,"
                            + "\"residentSections\":" + res + ",\"vvlVoxelCErrorCount\":0}";
                }
                // Poll 14: initial local terrain around cold origin converged!
                if (seq == 14) {
                    poseCountAtConvergence.set(srv.posePosts.size());
                    return "{\"ok\":true,\"camX\":4800.0,\"camZ\":4800.0,\"terrainPendingCount\":0,"
                            + "\"horizonOverdueLod1Count\":0,\"vclodDirtyRegions\":1,"
                            + "\"residentSections\":1400,\"vvlVoxelCErrorCount\":0}";
                }
                // Flight steps (seq >= 15): real terrain stays resident while flying backward.
                int res = Math.max(1100, 1400 - (seq - 14) * 10);
                return "{\"ok\":true,\"camX\":4800.0,\"camZ\":4800.0,\"terrainPendingCount\":80,"
                        + "\"horizonOverdueLod1Count\":2,\"vclodDirtyRegions\":3,"
                        + "\"residentSections\":" + res + ",\"vvlVoxelCErrorCount\":0}";
            });

            Object out = runColdBackwardMethod.invoke(
                    null, http, srv.port(), new double[]{4800.0, 140.0, 4800.0}, 55.0, 2.0, false, 0L);
            assertTrue((boolean) outcomePassedMethod.invoke(out),
                    "Cold backward frontier should pass once initial local terrain is awaited");
            assertEquals(1, poseCountAtConvergence.get(),
                    "No backward-flight poses may be sent before initial cold terrain becomes resident");
            assertEquals(21, srv.posePosts.size(), "Expected 1 initial origin pose + 20 flight steps");
            Map<String, Object> m = (Map<String, Object>) miniJsonParse.invoke(null, outcomeJsonMethod.invoke(out));
            assertEquals(55.0, ((Number) m.get("speedMps")).doubleValue(), 1e-6);
            assertEquals(1400L, ((Number) m.get("startupResidentSections")).longValue());
            assertTrue(((Number) m.get("minResidentSections")).longValue() >= 1100L,
                    "Flight must start over real resident terrain, not 0-section virgin air");

            // Even after startup wait timeout with 0 sections, moat/hole/flash failures remain strictly fatal.
            srv.statusSeq.set(0);
            srv.statusResponder.set(_ -> "{\"ok\":true,\"camX\":4800.0,\"camZ\":4800.0,\"terrainPendingCount\":0,"
                    + "\"horizonOverdueLod1Count\":0,\"vclodDirtyRegions\":0,"
                    + "\"residentSections\":0,\"vvlVoxelCErrorCount\":0}");
            srv.auditReply.set("{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":12,"
                    + "\"seamMoatSkyPixelCount\":5000,\"transitionBand\":{\"missingColumns\":18,\"unbakedMoatColumns\":18}}");
            Object timedOutFail = runColdBackwardMethod.invoke(
                    null, http, srv.port(), new double[]{4800.0, 140.0, 4800.0}, 60.0, 1.0, false, 0L);
            assertFalse((boolean) outcomePassedMethod.invoke(timedOutFail));
            Map<String, Object> failMap = (Map<String, Object>) miniJsonParse.invoke(
                    null, outcomeJsonMethod.invoke(timedOutFail));
            assertEquals(0L, ((Number) failMap.get("startupResidentSections")).longValue());
            assertEquals(12L, ((Number) failMap.get("auditHolePxMax")).longValue());
            assertEquals(5000L, ((Number) failMap.get("auditMoatPxMax")).longValue());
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
        final AtomicReference<String> probeReply = new AtomicReference<>(
                "{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0}");
        final AtomicReference<String> auditReply = new AtomicReference<>(
                "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                        + "\"transitionBand\":{\"missingColumns\":0,\"unbakedMoatColumns\":0}}");
        final AtomicReference<String> lodMapReply = new AtomicReference<>(
                "{\"ok\":true,\"radialLoadOrder\":{\"passed\":true,\"sampleCount\":64,"
                        + "\"spearmanRho\":0.92,\"radialAuc\":0.97,\"farBeforeNearInversionRate\":0.01,\"verdict\":\"RADIAL_CONCENTRIC\"}}");

        MockServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/automation/pose", ex -> {
                posePosts.add(drain(ex));
                replyJson(ex, 200, "{\"ok\":true}");
            });
            server.createContext("/api/automation/status", ex -> {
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
                replyJson(ex, 200, "{\"ok\":true,\"terrainPendingCount\":" + pending
                        + ",\"horizonOverdueLod1Count\":" + overdue
                        + ",\"vclodDirtyRegions\":" + dirty
                        + ",\"residentSections\":" + resident
                        + ",\"vvlVoxelCErrorCount\":0}");
            });
            server.createContext("/api/capture/probe", ex -> {
                probePosts.add(drain(ex));
                replyJson(ex, 200, probeReply.get());
            });
            server.createContext("/api/inspect/frame-audit", ex -> {
                auditPosts.add(drain(ex));
                replyJson(ex, 200, auditReply.get());
            });
            server.createContext("/api/inspect/lod-map", ex -> {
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
