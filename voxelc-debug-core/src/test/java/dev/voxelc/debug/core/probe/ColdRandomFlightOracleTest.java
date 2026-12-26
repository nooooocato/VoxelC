package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@code ColdRandomFlightOracle} route generation, CPU RT p50/p95 gates,
 * high-priority dirty flood detection, and mesher-queue starvation detection.
 */
@Tag("fast")
final class ColdRandomFlightOracleTest {

    @TempDir static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Method generateRouteMethod;
    private static Method runRandomFlightMethod;
    private static Method parseSeedMethod;
    private static Method outcomePassedMethod;
    private static Method outcomeJsonMethod;
    private static Method miniJsonParse;

    @BeforeAll
    static void compileTools() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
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
                        repoRoot.resolve("tools/ColdRandomFlightOracle.java").toString(),
                        repoRoot.resolve("tools/FreeCamExplorerCommand.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString(),
                        repoRoot.resolve("tools/ScenarioRunnerCommand.java").toString());
        assertEquals(0, rc, "tools compilation failed: " + errBuf.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        ColdRandomFlightOracleTest.class.getClassLoader());
        Class<?> oracleClass = Class.forName("ColdRandomFlightOracle", true, toolLoader);
        generateRouteMethod =
                oracleClass.getDeclaredMethod(
                        "generateRoute", long.class, double[].class, double.class, double.class);
        generateRouteMethod.setAccessible(true);
        runRandomFlightMethod =
                oracleClass.getDeclaredMethod(
                        "runColdRandomFlightProbe",
                        HttpClient.class,
                        int.class,
                        long.class,
                        double[].class,
                        double.class,
                        double.class,
                        boolean.class,
                        long.class);
        runRandomFlightMethod.setAccessible(true);
        parseSeedMethod = oracleClass.getDeclaredMethod("parseSeedOpt", List.class, long.class);
        parseSeedMethod.setAccessible(true);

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
    void seededRouteProducesVariedHeadingsCheckpointsAndDistinctSeeds() throws Exception {
        assertEquals(42L, (long) parseSeedMethod.invoke(null, List.of("--seed", "42"), 7L));
        assertEquals(0x1234L, (long) parseSeedMethod.invoke(null, List.of("--seed", "0x1234"), 7L));

        Object r1 = generateRouteMethod.invoke(null, 1001L, null, 50.0, 25.0);
        Object r2 = generateRouteMethod.invoke(null, 2002L, null, 50.0, 25.0);
        Method originM = r1.getClass().getDeclaredMethod("origin");
        Method waypointsM = r1.getClass().getDeclaredMethod("waypoints");
        originM.setAccessible(true);
        waypointsM.setAccessible(true);

        double[] o1 = (double[]) originM.invoke(r1);
        double[] o2 = (double[]) originM.invoke(r2);
        assertTrue(
                Math.abs(o1[0]) >= 48_000.0 && Math.abs(o1[2]) >= 48_000.0,
                "Auto origin must be virgin far field");
        assertNotEquals(o1[0], o2[0], "Different seeds must derive distinct virgin origins");

        List<?> wps = (List<?>) waypointsM.invoke(r1);
        assertTrue(
                wps.size() >= 200,
                "25s flight at 10 Hz must generate >=200 waypoints, got " + wps.size());
        Method cpM = wps.getFirst().getClass().getDeclaredMethod("checkpoint");
        Method yawM = wps.getFirst().getClass().getDeclaredMethod("yaw");
        cpM.setAccessible(true);
        yawM.setAccessible(true);
        int cpCount = 0;
        double minYaw = Double.POSITIVE_INFINITY;
        double maxYaw = Double.NEGATIVE_INFINITY;
        for (Object wp : wps) {
            if ((boolean) cpM.invoke(wp)) {
                cpCount++;
            }
            double y = (double) yawM.invoke(wp);
            minYaw = Math.min(minYaw, y);
            maxYaw = Math.max(maxYaw, y);
        }
        assertEquals(5, cpCount, "Route must schedule exactly 5 random mid-flight checkpoints");
        assertTrue(
                (maxYaw - minYaw) > 45.0,
                "Random multi-leg route must vary heading widely, span=" + (maxYaw - minYaw));
    }

    @Test
    @SuppressWarnings("unchecked")
    void randomFlightGatePassesHealthyRunAndFailsCpuCliffHighPrioFloodOrMesherStarvation()
            throws Exception {
        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MockStressServer srv = new MockStressServer()) {
            // 1. Healthy run: 1.8 ms CPU, 4 high-prio dirty, active mesher queue, 0 visual defects
            // -> PASS!
            Object passOut =
                    runRandomFlightMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            777L,
                            new double[] {50000.0, 180.0, 50000.0},
                            50.0,
                            10.0,
                            false,
                            0L);
            assertTrue(
                    (boolean) outcomePassedMethod.invoke(passOut),
                    "Healthy random flight must pass");
            Map<String, Object> passMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(passOut));
            assertEquals("COLD_RANDOM_FLIGHT", passMap.get("id"));
            assertEquals(5L, ((Number) passMap.get("probesChecked")).longValue());
            assertEquals(5L, ((Number) passMap.get("auditsChecked")).longValue());
            assertTrue(((Number) passMap.get("cpuP50Ms")).doubleValue() < 2.5);

            // 2. O(N^2) CPU cliff (12.8 ms like user's live JFR) -> MUST FAIL!
            srv.cpuMs.set(12.8);
            Object cpuFail =
                    runRandomFlightMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            777L,
                            new double[] {50000.0, 180.0, 50000.0},
                            50.0,
                            10.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(cpuFail),
                    "12.8 ms CPU cliff must fail COLD_RANDOM_FLIGHT");
            srv.cpuMs.set(1.8);

            // 3. High-priority dirty flood (45,000 entries like user's live JFR) -> MUST FAIL!
            srv.highPrioDirty.set(45_000);
            Object floodFail =
                    runRandomFlightMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            777L,
                            new double[] {50000.0, 180.0, 50000.0},
                            50.0,
                            10.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(floodFail),
                    "High-prio dirty flood must fail COLD_RANDOM_FLIGHT");
            srv.highPrioDirty.set(4);

            // 4. Mesher queue starvation (26,789 pending with 0 queued / 0 inFlight) -> MUST FAIL!
            srv.pending.set(26_789);
            srv.queued.set(0);
            srv.inFlight.set(0);
            Object starveFail =
                    runRandomFlightMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            777L,
                            new double[] {50000.0, 180.0, 50000.0},
                            50.0,
                            10.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(starveFail),
                    "Mesher starvation must fail COLD_RANDOM_FLIGHT");
            srv.pending.set(120);
            srv.queued.set(12);
            srv.inFlight.set(3);

            // 5. Natural amplified mountain-arch sky cluster (NO_FAILURE_DETECTED + 0 missing) ->
            // PASS;
            //    real rendering failure (diagnosis != NO_FAILURE_DETECTED) -> MUST FAIL!
            srv.auditJson.set(
                    "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":420,\"seamMoatSkyPixelCount\":0,"
                            + "\"holeClusters\":[{\"centerX\":360,\"centerY\":146,\"pixels\":420,\"seamMoat\":false}],"
                            + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0}}");
            srv.xrayDiagnosis.set("NO_FAILURE_DETECTED");
            Object archPass =
                    runRandomFlightMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            777L,
                            new double[] {50000.0, 180.0, 50000.0},
                            50.0,
                            10.0,
                            false,
                            0L);
            assertTrue(
                    (boolean) outcomePassedMethod.invoke(archPass),
                    "Verified NO_FAILURE_DETECTED natural amplified arch sky must not false-fail");
            Map<String, Object> archMap =
                    (Map<String, Object>)
                            miniJsonParse.invoke(null, outcomeJsonMethod.invoke(archPass));
            assertEquals(420L, ((Number) archMap.get("settledNaturalArchSkyPx")).longValue());
            assertEquals(0L, ((Number) archMap.get("settledHolePx")).longValue());

            srv.xrayDiagnosis.set("MISSING_VRAM_COLUMN");
            Object realHoleFail =
                    runRandomFlightMethod.invoke(
                            null,
                            http,
                            srv.port(),
                            777L,
                            new double[] {50000.0, 180.0, 50000.0},
                            50.0,
                            10.0,
                            false,
                            0L);
            assertFalse(
                    (boolean) outcomePassedMethod.invoke(realHoleFail),
                    "Real sky-ray hole failure must still strictly fail COLD_RANDOM_FLIGHT");
        }
    }

    @Test
    void parseSeedValueSupportsRandomAndPickUncachedOriginAvoidsCachedPages() throws Exception {
        Class<?> oracleClass = Class.forName("ColdRandomFlightOracle", true, toolLoader);
        Method parseSeedVal =
                oracleClass.getDeclaredMethod("parseSeedValue", Object.class, long.class);
        parseSeedVal.setAccessible(true);
        assertEquals(999L, (long) parseSeedVal.invoke(null, 999L, 7L));
        assertEquals(0x2AL, (long) parseSeedVal.invoke(null, "0x2A", 7L));
        long rSeed = (long) parseSeedVal.invoke(null, "random", 7L);
        assertNotEquals(7L, rSeed, "\"random\" seed string must resolve a fresh runtime seed");

        Method pickUncached =
                oracleClass.getDeclaredMethod(
                        "pickUncachedVirginOrigin", long.class, java.util.Set.class);
        pickUncached.setAccessible(true);
        Method deriveOrigin = oracleClass.getDeclaredMethod("deriveVirginOrigin", long.class);
        deriveOrigin.setAccessible(true);

        long seed = 123456L;
        double[] baseOrigin = (double[]) deriveOrigin.invoke(null, seed);
        int basePx = Math.floorDiv((int) Math.floor(baseOrigin[0] / 16.0), 8);
        int basePz = Math.floorDiv((int) Math.floor(baseOrigin[2] / 16.0), 8);
        long cachedPageKey = (((long) basePx) << 32) | (basePz & 0xFFFF_FFFFL);

        double[] uncached =
                (double[]) pickUncached.invoke(null, seed, java.util.Set.of(cachedPageKey));
        int newPx = Math.floorDiv((int) Math.floor(uncached[0] / 16.0), 8);
        int newPz = Math.floorDiv((int) Math.floor(uncached[2] / 16.0), 8);
        assertTrue(
                Math.abs(newPx - basePx) > 3 || Math.abs(newPz - basePz) > 3,
                "pickUncachedVirginOrigin must step away from already-cached L1 pages");
    }

    @Test
    void freeCamExplorerUsesFreezeAndFreeCamAndWritesManifest(@TempDir Path outDir)
            throws Exception {
        Class<?> explorerClass = Class.forName("FreeCamExplorerCommand", true, toolLoader);
        Method runExplore =
                explorerClass.getDeclaredMethod(
                        "runExplore",
                        HttpClient.class,
                        int.class,
                        long.class,
                        int.class,
                        double.class,
                        double.class,
                        List.class,
                        Path.class,
                        long.class);
        runExplore.setAccessible(true);

        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MockStressServer srv = new MockStressServer()) {
            srv.registerFreeCamEndpoints(outDir);
            Object report =
                    runExplore.invoke(
                            null, http, srv.port(), 42L, 2, 60.0, 1.0, List.of(), outDir, 0L);
            assertNotNull(report);
            assertTrue(
                    srv.freezeCalls.get() >= 4, "Must freeze and unfreeze for each FreeCam stop");
            assertTrue(
                    srv.freecamCalls.get() >= 6,
                    "Must move detached FreeCam across 3 vistas per stop");
            assertTrue(
                    srv.captureCalls.get() >= 6,
                    "Must capture shaded screenshot for every FreeCam vista");
            assertTrue(
                    Files.isRegularFile(outDir.resolve("manifest.json")),
                    "FreeCam explorer must emit manifest.json for Visual QA subagent");
            String manifestText =
                    Files.readString(outDir.resolve("manifest.json"), StandardCharsets.UTF_8);
            @SuppressWarnings("unchecked")
            Map<String, Object> manifest =
                    (Map<String, Object>) miniJsonParse.invoke(null, manifestText);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> captures =
                    (List<Map<String, Object>>) manifest.get("captures");
            assertEquals(6, captures.size());
            for (Map<String, Object> cap : captures) {
                String imgPath = String.valueOf(cap.get("imagePath"));
                assertFalse(
                        imgPath.isBlank(),
                        "manifest.json must copy and record non-empty imagePath from outputDir");
                assertTrue(
                        Files.isRegularFile(Path.of(imgPath)),
                        "Copied FreeCam screenshot must exist: " + imgPath);
            }
        }
    }

    @Test
    void planFreeCamVistasAlwaysPlacesUndersideBelowBedrock() throws Exception {
        Class<?> explorerClass = Class.forName("FreeCamExplorerCommand", true, toolLoader);
        Method planVistas =
                explorerClass.getDeclaredMethod(
                        "planFreeCamVistas",
                        double.class,
                        double.class,
                        double.class,
                        double.class,
                        java.util.SplittableRandom.class);
        planVistas.setAccessible(true);
        java.util.SplittableRandom rng = new java.util.SplittableRandom(12345L);
        for (int i = 0; i < 20; i++) {
            List<?> vistas =
                    (List<?>) planVistas.invoke(null, 1000.0, 180.0, 2000.0, i * 18.0, rng);
            Object under = vistas.get(2);
            Method tagM = under.getClass().getDeclaredMethod("tag");
            Method yM = under.getClass().getDeclaredMethod("y");
            Method pitchM = under.getClass().getDeclaredMethod("pitch");
            tagM.setAccessible(true);
            yM.setAccessible(true);
            pitchM.setAccessible(true);
            assertEquals("underside", tagM.invoke(under));
            assertTrue(
                    (double) yM.invoke(under) < -64.0,
                    "Underside vista must always sit beneath y=-64 bedrock, got y="
                            + yM.invoke(under));
            assertTrue(
                    (double) pitchM.invoke(under) < 0.0,
                    "Underside vista must look upward at bedrock, got pitch="
                            + pitchM.invoke(under));
        }
    }

    private static final class MockStressServer implements AutoCloseable {
        private final HttpServer server;
        final AtomicReference<Double> cpuMs = new AtomicReference<>(1.8);
        final AtomicInteger highPrioDirty = new AtomicInteger(4);
        final AtomicInteger pending = new AtomicInteger(120);
        final AtomicInteger queued = new AtomicInteger(12);
        final AtomicInteger inFlight = new AtomicInteger(3);
        final AtomicReference<String> auditJson =
                new AtomicReference<>(
                        "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                                + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,\"unbakedMoatColumns\":0}}");
        final AtomicReference<String> xrayDiagnosis = new AtomicReference<>("NO_FAILURE_DETECTED");
        final AtomicInteger freezeCalls = new AtomicInteger();
        final AtomicInteger freecamCalls = new AtomicInteger();
        final AtomicInteger captureCalls = new AtomicInteger();
        private final AtomicInteger statusCalls = new AtomicInteger();

        MockStressServer() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/automation/pose", ex -> reply(ex, "{\"ok\":true}"));
            server.createContext(
                    "/api/automation/status",
                    ex -> {
                        int n = statusCalls.incrementAndGet();
                        int p = (n <= 2) ? 0 : pending.get();
                        String body =
                                "{\"ok\":true,\"renderDistance\":16,\"camX\":50000.0,\"camZ\":50000.0,"
                                        + "\"residentSections\":32000,\"terrainPendingCount\":"
                                        + p
                                        + ",\"terrainDirtyCount\":"
                                        + p
                                        + ",\"terrainHighPrioDirtyCount\":"
                                        + highPrioDirty.get()
                                        + ",\"terrainQueuedCount\":"
                                        + queued.get()
                                        + ",\"terrainInFlightCount\":"
                                        + inFlight.get()
                                        + ",\"terrainPendingUploadCount\":0,\"vvlVoxelCErrorCount\":0}";
                        reply(ex, body);
                    });
            server.createContext(
                    "/api/metrics",
                    ex ->
                            reply(
                                    ex,
                                    "{\"ok\":true,\"latest\":{\"cpuTotalMs\":"
                                            + cpuMs.get()
                                            + ",\"gpuTotalMs\":3.1}}"));
            server.createContext(
                    "/api/capture/probe",
                    ex ->
                            reply(
                                    ex,
                                    "{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"flashCount\":0,\"rotationalHoleCount\":0}"));
            server.createContext("/api/inspect/frame-audit", ex -> reply(ex, auditJson.get()));
            server.createContext(
                    "/api/inspect/pixel",
                    ex ->
                            reply(
                                    ex,
                                    "{\"ok\":true,\"lodContext\":{\"skyRayDiagnosis\":{\"diagnosis\":\""
                                            + xrayDiagnosis.get()
                                            + "\"}}}"));
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        void registerFreeCamEndpoints(Path outDir) {
            server.createContext(
                    "/api/control/freeze",
                    ex -> {
                        freezeCalls.incrementAndGet();
                        reply(ex, "{\"ok\":true,\"frozen\":true}");
                    });
            server.createContext(
                    "/api/control/freecam",
                    ex -> {
                        freecamCalls.incrementAndGet();
                        reply(ex, "{\"ok\":true,\"enabled\":true}");
                    });
            server.createContext("/api/automation/bookmarks", ex -> reply(ex, "{\"ok\":true}"));
            server.createContext(
                    "/api/capture/run",
                    ex -> {
                        int idx = captureCalls.incrementAndGet();
                        Path capDir = outDir.resolve("mock_cap_" + idx);
                        Files.createDirectories(capDir);
                        Files.write(
                                capDir.resolve("shaded.png"),
                                new byte[] {(byte) 0x89, 'P', 'N', 'G'});
                        reply(
                                ex,
                                "{\"ok\":true,\"outputDir\":"
                                        + "\""
                                        + capDir.toString().replace("\\", "\\\\")
                                        + "\"}");
                    });
        }

        private static void reply(HttpExchange ex, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
