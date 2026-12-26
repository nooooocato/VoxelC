package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
import java.util.function.Function;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fast L0 unit tests for {@code VisualOracleProbes.runBackwardFlightProbe} and backward-flight
 * temporal flicker / gated drop / ocean seabed-hole evaluators.
 */
final class BackwardFlightOracleTest {

    @TempDir static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Method runBackwardFlightMethod;
    private static Method computeBackwardVectorMethod;
    private static Method isAbruptDropMethod;
    private static Method isGatedDropFailureMethod;
    private static Method isExposedSeabedHoleMethod;
    private static Method miniJsonParse;
    private static Method outcomePassedMethod;
    private static Method outcomeJsonMethod;

    @BeforeAll
    static void compileTools() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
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
                        repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                        repoRoot.resolve("tools/CliSupport.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString(),
                        repoRoot.resolve("tools/VisualOracleProbes.java").toString());
        assertEquals(
                0,
                rc,
                "tools/*.java must compile cleanly:\n" + diagOut.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        BackwardFlightOracleTest.class.getClassLoader());
        Class<?> probesClass = Class.forName("VisualOracleProbes", true, toolLoader);
        runBackwardFlightMethod =
                probesClass.getDeclaredMethod(
                        "runBackwardFlightProbe",
                        HttpClient.class,
                        int.class,
                        int.class,
                        int.class,
                        boolean.class,
                        long.class,
                        int.class);
        runBackwardFlightMethod.setAccessible(true);
        computeBackwardVectorMethod =
                probesClass.getDeclaredMethod(
                        "computeBackwardFlightVector", double.class, double.class);
        computeBackwardVectorMethod.setAccessible(true);
        isAbruptDropMethod =
                probesClass.getDeclaredMethod(
                        "isAbruptResidentDrop", int.class, int.class, int.class);
        isAbruptDropMethod.setAccessible(true);
        isGatedDropFailureMethod =
                probesClass.getDeclaredMethod(
                        "isGatedResidentDropFailure",
                        int.class,
                        int.class,
                        int.class,
                        int.class,
                        int.class,
                        int.class);
        isGatedDropFailureMethod.setAccessible(true);
        isExposedSeabedHoleMethod =
                probesClass.getDeclaredMethod("isExposedSeabedHole", String.class);
        isExposedSeabedHoleMethod.setAccessible(true);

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
    void backwardFlightEvaluatorsDetectOppositeVectorGatedDropsAndSeabedHole() throws Exception {
        for (double yaw : new double[] {0.0, 15.0, 70.7, 145.0, -120.5}) {
            double speed = 7.0;
            double[] back = (double[]) computeBackwardVectorMethod.invoke(null, yaw, speed);
            double rad = Math.toRadians(yaw);
            double fwdX = -Math.sin(rad) * speed;
            double fwdZ = Math.cos(rad) * speed;
            double dot = back[0] * fwdX + back[1] * fwdZ;
            assertEquals(
                    -speed * speed,
                    dot,
                    1e-6,
                    "Backward vector must oppose forward look at yaw=" + yaw);
        }

        assertTrue((boolean) isAbruptDropMethod.invoke(null, 3000, 2750, 15));
        assertFalse((boolean) isAbruptDropMethod.invoke(null, 3000, 2751, 15));
        assertFalse((boolean) isAbruptDropMethod.invoke(null, 3000, 2200, 75));
        assertFalse((boolean) isAbruptDropMethod.invoke(null, 3000, 2200, 88));
        assertFalse((boolean) isAbruptDropMethod.invoke(null, -1, 2200, 10));

        // Seamless L1->L2 coarsening (rawDropCount > 0 with 0 visual/pressure defects) must NOT
        // fail
        assertFalse((boolean) isGatedDropFailureMethod.invoke(null, 6, 0, 0, 0, 0, 0));
        assertTrue((boolean) isGatedDropFailureMethod.invoke(null, 1, 12, 0, 0, 0, 0));
        assertTrue((boolean) isGatedDropFailureMethod.invoke(null, 1, 0, 2, 0, 0, 0));
        assertTrue((boolean) isGatedDropFailureMethod.invoke(null, 1, 0, 0, 3, 0, 0));
        assertTrue((boolean) isGatedDropFailureMethod.invoke(null, 1, 0, 0, 0, 1, 0));
        assertTrue((boolean) isGatedDropFailureMethod.invoke(null, 1, 0, 0, 0, 0, 4));

        assertTrue(
                (boolean)
                        isExposedSeabedHoleMethod.invoke(
                                null,
                                "{\"ok\":true,\"isSky\":false,\"clipmapLod\":1,\"tintType\":0,\"worldY\":48.0,"
                                        + "\"stages\":{\"2_after_blit_opaque\":[0.1,0.1,0.1],\"4_after_translucent\":[0.1,0.1,0.1]}}"));
        assertFalse(
                (boolean)
                        isExposedSeabedHoleMethod.invoke(
                                null,
                                "{\"ok\":true,\"isSky\":false,\"clipmapLod\":1,\"tintType\":4,\"worldY\":62.89}"));
        assertFalse(
                (boolean)
                        isExposedSeabedHoleMethod.invoke(
                                null,
                                "{\"ok\":true,\"isSky\":false,\"clipmapLod\":0,\"tintType\":0,\"worldY\":48.0,"
                                        + "\"stages\":{\"2_after_blit_opaque\":[0.3,0.25,0.15],\"4_after_translucent\":[0.15,0.45,0.52]}}"));
        assertFalse(
                (boolean) isExposedSeabedHoleMethod.invoke(null, "{\"ok\":true,\"isSky\":true}"));
    }

    @Test
    void backwardFlightOracleAllowsSeamlessCoarseningAndFailsOnFlickerPressureOrSeabedHole()
            throws Exception {
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            // 1. Clean run with legitimate L1->L2 coarsening drop (476 sections) and 0
            // holes/flicker -> PASS
            try (MockProbeServer srv = new MockProbeServer()) {
                srv.statusResponder.set(step -> {
                    int res = (step == 6) ? 2524 : 3000;
                    return statusJson(res, 22, 0);
                });
                Object outcome =
                        runBackwardFlightMethod.invoke(
                                null, http, srv.port(), 1280, 720, false, 0L, 14);
                assertTrue((boolean) outcomePassedMethod.invoke(outcome));
                Map<String, Object> parsed = asMap((String) outcomeJsonMethod.invoke(outcome));
                assertEquals("BACKWARD_FLIGHT", parsed.get("id"));
                assertEquals(Boolean.TRUE, parsed.get("passed"));
                assertEquals(Boolean.TRUE, parsed.get("strictPassed"));
                assertEquals(28L, ((Number) parsed.get("stepsSampled")).longValue());
                assertEquals(2L, ((Number) parsed.get("probesChecked")).longValue());
                assertEquals(0L, ((Number) parsed.get("probeFailures")).longValue());
                assertEquals(0L, ((Number) parsed.get("abaFlickerCount")).longValue());
                assertEquals(0L, ((Number) parsed.get("rotationalHoleCount")).longValue());
                assertEquals(0L, ((Number) parsed.get("flashCount")).longValue());
                assertEquals(1L, ((Number) parsed.get("rawDropCount")).longValue());
                assertEquals(476L, ((Number) parsed.get("maxSingleStepDrop")).longValue());
                assertEquals(0L, ((Number) parsed.get("abruptDropCount")).longValue());
                assertEquals(0L, ((Number) parsed.get("seabedHolePixels")).longValue());
                assertTrue(((Number) parsed.get("oceanWaterHits")).longValue() > 0L);

                // Verify consecutive flight steps move strictly opposite to camera yaw at 7.0
                // m/step (70 m/s)
                assertTrue(srv.posePosts.size() >= 30);
                Map<String, Object> p1 = asMap(srv.posePosts.get(1));
                Map<String, Object> p2 = asMap(srv.posePosts.get(2));
                double dx =
                        ((Number) p2.get("x")).doubleValue() - ((Number) p1.get("x")).doubleValue();
                double dz =
                        ((Number) p2.get("z")).doubleValue() - ((Number) p1.get("z")).doubleValue();
                double yawRad = Math.toRadians(((Number) p1.get("yaw")).doubleValue());
                double fwdDot = dx * (-Math.sin(yawRad)) + dz * Math.cos(yawRad);
                assertEquals(-7.0, fwdDot, 0.05);
                assertEquals(2, srv.probePosts.size());
            }

            // 2. Real temporal flicker via /api/capture/probe fails strict and passes reportOnly
            try (MockProbeServer srv = new MockProbeServer()) {
                srv.probeReply.set(
                        "{\"ok\":true,\"passed\":false,\"abaFlickerCount\":5,\"rotationalHoleCount\":0,\"flashCount\":1}");
                Object strictOut =
                        runBackwardFlightMethod.invoke(
                                null, http, srv.port(), 1280, 720, false, 0L, 14);
                assertFalse((boolean) outcomePassedMethod.invoke(strictOut));
                Map<String, Object> strictMap = asMap((String) outcomeJsonMethod.invoke(strictOut));
                assertEquals(Boolean.FALSE, strictMap.get("passed"));
                assertEquals(10L, ((Number) strictMap.get("abaFlickerCount")).longValue());
                assertEquals(2L, ((Number) strictMap.get("flashCount")).longValue());
                assertEquals(2L, ((Number) strictMap.get("probeFailures")).longValue());

                Object reportOut =
                        runBackwardFlightMethod.invoke(
                                null, http, srv.port(), 1280, 720, true, 0L, 14);
                assertTrue((boolean) outcomePassedMethod.invoke(reportOut));
                Map<String, Object> reportMap = asMap((String) outcomeJsonMethod.invoke(reportOut));
                assertEquals(Boolean.FALSE, reportMap.get("strictPassed"));
                assertEquals(Boolean.TRUE, reportMap.get("reportOnly"));
            }

            // 3. Abrupt >= 250 drop WITH pressureEvictedDelta > 0 fails strict
            try (MockProbeServer srv = new MockProbeServer()) {
                srv.statusResponder.set(step -> {
                    int res = (step >= 6) ? 2400 : 3000;
                    int evict = (step >= 6) ? 12 : 0;
                    return statusJson(res, 18, evict);
                });
                Object pressureOut =
                        runBackwardFlightMethod.invoke(
                                null, http, srv.port(), 1280, 720, false, 0L, 14);
                assertFalse((boolean) outcomePassedMethod.invoke(pressureOut));
                Map<String, Object> pMap = asMap((String) outcomeJsonMethod.invoke(pressureOut));
                assertEquals(1L, ((Number) pMap.get("abruptDropCount")).longValue());
                assertEquals(12L, ((Number) pMap.get("pressureEvictedDelta")).longValue());
            }

            // 4. Exposed seabed hole at trailing L0->L1 seam fails strict oracle
            try (MockProbeServer srv = new MockProbeServer()) {
                srv.pixelReply.set(
                        "{\"ok\":true,\"isSky\":false,\"clipmapLod\":1,\"tintType\":0,\"worldY\":46.0,"
                                + "\"stages\":{\"2_after_blit_opaque\":[0.12,0.12,0.12],\"4_after_translucent\":[0.12,0.12,0.12]}}");
                Object holeOut =
                        runBackwardFlightMethod.invoke(
                                null, http, srv.port(), 1280, 720, false, 0L, 14);
                assertFalse((boolean) outcomePassedMethod.invoke(holeOut));
                Map<String, Object> holeMap = asMap((String) outcomeJsonMethod.invoke(holeOut));
                assertTrue(((Number) holeMap.get("seabedHolePixels")).longValue() > 0L);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(String json) throws Exception {
        return (Map<String, Object>) miniJsonParse.invoke(null, json);
    }

    private static String statusJson(int residentSections, int poolPct, int pressureEvicted) {
        return "{"
                + "\"ok\":true,\"worldLoaded\":true,\"ready\":true,"
                + "\"viewportWidth\":1280,\"viewportHeight\":720,\"renderDistance\":12,"
                + "\"policyMaxActiveLod\":1,\"terrainPendingCount\":0,\"terrainPendingUploadCount\":0,"
                + "\"vanillaChunksCompiling\":0,\"steadyFrames\":4,"
                + "\"pressureEvictedCount\":"
                + pressureEvicted
                + ","
                + "\"voxelPoolUtilPct\":"
                + poolPct
                + ",\"generalPoolUtilPct\":"
                + poolPct
                + ","
                + "\"hostTelemetry\":{\"residentSections\":"
                + residentSections
                + "}"
                + "}";
    }

    private static final class MockProbeServer implements AutoCloseable {
        private final HttpServer server;
        final List<String> posePosts = new CopyOnWriteArrayList<>();
        final List<String> probePosts = new CopyOnWriteArrayList<>();
        final AtomicInteger statusSeq = new AtomicInteger(0);
        final AtomicReference<Function<Integer, String>> statusResponder =
                new AtomicReference<>(step -> statusJson(3000, 22, 0));
        final AtomicReference<String> pixelReply =
                new AtomicReference<>(
                        "{\"ok\":true,\"isSky\":false,\"clipmapLod\":1,\"tintType\":4,\"worldY\":62.89}");
        final AtomicReference<String> probeReply =
                new AtomicReference<>(
                        "{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0}");

        MockProbeServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/api/automation/status",
                    ex -> {
                        drain(ex);
                        replyJson(
                                ex, 200, statusResponder.get().apply(statusSeq.incrementAndGet()));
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
                    "/api/inspect/frame-audit",
                    ex -> {
                        drain(ex);
                        replyJson(
                                ex,
                                200,
                                "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,"
                                        + "\"seamMoatSkyPixelCount\":0,\"transitionBand\":{\"missingColumns\":0}}");
                    });
            server.createContext(
                    "/api/inspect/pixel",
                    ex -> {
                        drain(ex);
                        replyJson(ex, 200, pixelReply.get());
                    });
            server.createContext(
                    "/api/capture/probe",
                    ex -> {
                        probePosts.add(drain(ex));
                        replyJson(ex, 200, probeReply.get());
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
