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
        Class<?> cmdClass = Class.forName("ColdFrontierAndFlightCommand", true, toolLoader);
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

    private static final class MockServer implements AutoCloseable {
        private final HttpServer server;
        final List<String> posePosts = new CopyOnWriteArrayList<>();
        final List<String> probePosts = new CopyOnWriteArrayList<>();
        final List<String> auditPosts = new CopyOnWriteArrayList<>();
        final AtomicInteger statusSeq = new AtomicInteger(0);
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
                replyJson(ex, 200, lodMapReply.get());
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
