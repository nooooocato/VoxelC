package dev.voxelc.debug.core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pure-Java {@code L0} contract suite for {@link LiveDebugClient} against an ephemeral localhost
 * JDK {@link HttpServer} (port 0, zero port collisions).
 */
final class LiveDebugClientTest {

    @Test
    void poseRequestFactoryDefaultsAndWithHelpers() {
        LiveDebugClient.PoseRequest base =
                LiveDebugClient.PoseRequest.of(12.5, 80.0, -34.25, 45.0f, -12.5f);
        assertEquals(12.5, base.x(), 1e-9);
        assertEquals(80.0, base.y(), 1e-9);
        assertEquals(-34.25, base.z(), 1e-9);
        assertEquals(45.0f, base.yaw(), 1e-6f);
        assertEquals(-12.5f, base.pitch(), 1e-6f);
        assertEquals(70, base.fov());
        assertNull(base.zoomFactor());
        assertEquals(Boolean.TRUE, base.tickFreeze());
        assertEquals(6000L, base.timeOfDay());
        assertEquals("clear", base.weather());

        LiveDebugClient.PoseRequest zoomed = base.withZoom(10.0f);
        assertEquals(10.0f, zoomed.zoomFactor(), 1e-6f);
        assertEquals(70, zoomed.fov());
        assertEquals(base.x(), zoomed.x(), 1e-9);
        assertEquals("clear", zoomed.weather());

        LiveDebugClient.PoseRequest narrow = zoomed.withFov(50);
        assertEquals(50, narrow.fov());
        assertEquals(10.0f, narrow.zoomFactor(), 1e-6f);

        LiveDebugClient.PoseRequest full =
                new LiveDebugClient.PoseRequest(
                        1.0, 2.0, 3.0, 4.0f, 5.0f, 90, 4.5f, false, 18000L, "rain");
        assertEquals(90, full.fov());
        assertEquals(4.5f, full.zoomFactor(), 1e-6f);
        assertEquals(Boolean.FALSE, full.tickFreeze());
        assertEquals(18000L, full.timeOfDay());
        assertEquals("rain", full.weather());
    }

    @Test
    void discoverParsesValidInstanceFileAndRejectsMissingOrInvalidPort(@TempDir Path tempDir)
            throws Exception {
        try (MockInspectorServer server = new MockInspectorServer()) {
            Path validFile = tempDir.resolve("instance.json");
            Files.writeString(
                    validFile,
                    "{\"port\":" + server.port() + ",\"pid\":4242,\"worldLoaded\":true}",
                    StandardCharsets.UTF_8);

            try (LiveDebugClient client = LiveDebugClient.discover(validFile)) {
                Map<String, Object> st = client.status();
                assertTrue(LiveDebugClient.bool(st, "ok", false));
                assertTrue(LiveDebugClient.bool(st, "worldLoaded", false));
            }
        }

        Path missingFile = tempDir.resolve("does-not-exist.json");
        assertThrows(IOException.class, () -> LiveDebugClient.discover(missingFile));

        Path zeroPortFile = tempDir.resolve("zero-port.json");
        Files.writeString(zeroPortFile, "{\"port\":0,\"pid\":1}", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> LiveDebugClient.discover(zeroPortFile));

        Path negPortFile = tempDir.resolve("neg-port.json");
        Files.writeString(negPortFile, "{\"port\":-12,\"pid\":1}", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> LiveDebugClient.discover(negPortFile));

        Path noPortFile = tempDir.resolve("no-port.json");
        Files.writeString(noPortFile, "{\"pid\":1}", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> LiveDebugClient.discover(noPortFile));
    }

    @Test
    void exercisesAllEndpointsWithExpectedHttpMethodsPathsAndPayloads() throws Exception {
        try (MockInspectorServer server = new MockInspectorServer();
                LiveDebugClient client = LiveDebugClient.connect(server.port())) {

            // GET /api/automation/status
            Map<String, Object> status = client.status();
            assertEquals("GET", server.lastRequest("/api/automation/status").method());
            assertTrue(LiveDebugClient.bool(status, "worldLoaded", false));
            assertEquals(12, LiveDebugClient.intVal(status, "renderDistance", -1));
            assertEquals(1.0, LiveDebugClient.doubleVal(status, "lodFocalGain", -1.0), 1e-6);

            // GET /api/config
            Map<String, Object> cfg = client.getConfig();
            assertEquals("GET", server.lastRequest("/api/config").method());
            assertEquals(1, LiveDebugClient.intVal(cfg, "clipmapMaxLod", -1));

            // POST /api/config
            Map<String, Object> patch = new LinkedHashMap<>();
            patch.put("clipmapMaxLod", 2);
            patch.put("renderDistance", 16);
            Map<String, Object> patchRes = client.postConfig(patch);
            assertTrue(LiveDebugClient.bool(patchRes, "ok", false));
            RecordedRequest cfgPost = server.lastRequest("/api/config");
            assertEquals("POST", cfgPost.method());
            assertTrue(cfgPost.body().contains("\"clipmapMaxLod\":2"), cfgPost.body());
            assertTrue(cfgPost.body().contains("\"renderDistance\":16"), cfgPost.body());

            // POST /api/automation/pose (without zoom -> must omit zoomFactor)
            LiveDebugClient.PoseRequest plainPose =
                    LiveDebugClient.PoseRequest.of(10.5, 80.0, 20.25, 15.0f, -5.0f);
            Map<String, Object> poseRes1 = client.setPose(plainPose);
            assertTrue(LiveDebugClient.bool(poseRes1, "ok", false));
            RecordedRequest poseReq1 = server.lastRequest("/api/automation/pose");
            assertEquals("POST", poseReq1.method());
            assertFalse(
                    poseReq1.body().contains("\"zoomFactor\""),
                    "setPose must omit zoomFactor when null: " + poseReq1.body());
            assertTrue(poseReq1.body().contains("\"fov\":70"), poseReq1.body());
            assertTrue(poseReq1.body().contains("\"tickFreeze\":true"), poseReq1.body());
            assertTrue(poseReq1.body().contains("\"timeOfDay\":6000"), poseReq1.body());
            assertTrue(poseReq1.body().contains("\"weather\":\"clear\""), poseReq1.body());

            // POST /api/automation/pose (with zoom -> must include zoomFactor)
            Map<String, Object> poseRes2 = client.setPose(plainPose.withZoom(10.0f));
            assertTrue(LiveDebugClient.bool(poseRes2, "ok", false));
            RecordedRequest poseReq2 = server.lastRequest("/api/automation/pose");
            assertEquals("POST", poseReq2.method());
            assertTrue(
                    poseReq2.body().contains("\"zoomFactor\":"),
                    "setPose must include zoomFactor when non-null: " + poseReq2.body());
            assertTrue(
                    poseReq2.body().matches(".*\"zoomFactor\"\\s*:\\s*10(\\.0+)?[,}].*"),
                    poseReq2.body());

            // POST /api/automation/bookmarks
            Map<String, Object> bmRes = client.gotoBookmark("spawn_hill");
            assertTrue(LiveDebugClient.bool(bmRes, "ok", false));
            RecordedRequest bmReq = server.lastRequest("/api/automation/bookmarks");
            assertEquals("POST", bmReq.method());
            assertTrue(bmReq.body().contains("\"action\":\"goto\""), bmReq.body());
            assertTrue(bmReq.body().contains("\"id\":\"spawn_hill\""), bmReq.body());

            // POST /api/automation/command
            Map<String, Object> cmdRes = client.runCommand("time set day");
            assertTrue(LiveDebugClient.bool(cmdRes, "ok", false));
            RecordedRequest cmdReq = server.lastRequest("/api/automation/command");
            assertEquals("POST", cmdReq.method());
            assertTrue(cmdReq.body().contains("\"command\":\"time set day\""), cmdReq.body());

            // POST /api/automation/await-steady
            Map<String, Object> steadyRes = client.awaitSteady(4);
            assertTrue(LiveDebugClient.bool(steadyRes, "ok", false));
            RecordedRequest steadyReq = server.lastRequest("/api/automation/await-steady");
            assertEquals("POST", steadyReq.method());
            assertTrue(steadyReq.body().contains("\"minSteadyFrames\":4"), steadyReq.body());

            // POST /api/inspect/frame-audit (strict360=false and strict360=true)
            Map<String, Object> auditFalse = client.frameAudit("audit_default", false);
            assertTrue(LiveDebugClient.bool(auditFalse, "passed", false));
            RecordedRequest auditReqFalse = server.lastRequest("/api/inspect/frame-audit");
            assertEquals("POST", auditReqFalse.method());
            assertTrue(
                    auditReqFalse.body().contains("\"label\":\"audit_default\""),
                    auditReqFalse.body());
            assertTrue(auditReqFalse.body().contains("\"strict360\":false"), auditReqFalse.body());

            Map<String, Object> auditTrue = client.frameAudit("audit_360", true);
            assertTrue(LiveDebugClient.bool(auditTrue, "passed", false));
            RecordedRequest auditReqTrue = server.lastRequest("/api/inspect/frame-audit");
            assertTrue(
                    auditReqTrue.body().contains("\"label\":\"audit_360\""), auditReqTrue.body());
            assertTrue(auditReqTrue.body().contains("\"strict360\":true"), auditReqTrue.body());

            // POST /api/inspect/pixel (single)
            Map<String, Object> pxRes = client.xrayPixel(640, 360, 1280, 720, true);
            assertEquals(640, LiveDebugClient.intVal(pxRes, "pixelX", -1));
            RecordedRequest pxReq = server.lastRequest("/api/inspect/pixel");
            assertEquals("POST", pxReq.method());
            assertTrue(pxReq.body().contains("\"x\":640"), pxReq.body());
            assertTrue(pxReq.body().contains("\"y\":360"), pxReq.body());
            assertTrue(pxReq.body().contains("\"viewportWidth\":1280"), pxReq.body());
            assertTrue(pxReq.body().contains("\"viewportHeight\":720"), pxReq.body());
            assertTrue(pxReq.body().contains("\"gpuOnly\":true"), pxReq.body());

            // POST /api/inspect/pixel (batch)
            List<Map<String, Object>> batchRes =
                    client.xrayBatch(
                            List.of(new int[] {100, 200}, new int[] {640, 360}), 1280, 720, false);
            assertEquals(2, batchRes.size());
            assertEquals(100, LiveDebugClient.intVal(batchRes.get(0), "pixelX", -1));
            assertEquals(640, LiveDebugClient.intVal(batchRes.get(1), "pixelX", -1));
            RecordedRequest batchReq = server.lastRequest("/api/inspect/pixel");
            assertEquals("POST", batchReq.method());
            assertTrue(
                    batchReq.body().contains("\"pixels\":[[100,200],[640,360]]"), batchReq.body());
            assertTrue(batchReq.body().contains("\"viewportWidth\":1280"), batchReq.body());
            assertTrue(batchReq.body().contains("\"viewportHeight\":720"), batchReq.body());
            assertTrue(batchReq.body().contains("\"gpuOnly\":false"), batchReq.body());

            // POST /api/capture/run (views)
            Map<String, Object> viewRes = client.captureViews("SHADED,LOD", "zoom_views", true);
            assertTrue(LiveDebugClient.bool(viewRes, "ok", false));
            RecordedRequest viewReq = server.lastRequest("/api/capture/run");
            assertEquals("POST", viewReq.method());
            assertTrue(viewReq.body().contains("\"mode\":\"views\""), viewReq.body());
            assertTrue(viewReq.body().contains("\"SHADED,LOD\""), viewReq.body());
            assertTrue(viewReq.body().contains("\"label\":\"zoom_views\""), viewReq.body());
            assertTrue(viewReq.body().contains("\"ruler\":true"), viewReq.body());

            // GET /api/shader-isa
            Object isa = client.shaderIsa();
            assertNotNull(isa);
            List<?> isaList = assertInstanceOf(List.class, isa);
            assertEquals(1, isaList.size());
            assertEquals("GET", server.lastRequest("/api/shader-isa").method());

            // POST /api/capture/repro
            Map<String, Object> reproRes = client.exportRepro("repro_case", "SCRUBBED_CI");
            assertEquals(
                    "build/repro/repro_case.voxelc-repro",
                    LiveDebugClient.str(reproRes, "outputPath", ""));
            RecordedRequest reproReq = server.lastRequest("/api/capture/repro");
            assertEquals("POST", reproReq.method());
            assertTrue(reproReq.body().contains("\"label\":\"repro_case\""), reproReq.body());
            assertTrue(reproReq.body().contains("\"mode\":\"SCRUBBED_CI\""), reproReq.body());

            // POST /api/automation/rollback
            Map<String, Object> rbRes = client.rollback();
            assertTrue(LiveDebugClient.bool(rbRes, "ok", false));
            assertEquals("POST", server.lastRequest("/api/automation/rollback").method());
        }
    }

    @Test
    void throwsDebugClientExceptionOnNon2xxStatusAndOkFalsePayloads() throws Exception {
        try (MockInspectorServer server = new MockInspectorServer();
                LiveDebugClient client = LiveDebugClient.connect(server.port())) {

            // HTTP 500 on GET
            server.statusHttpCode.set(500);
            server.statusBody.set("{\"error\":\"internal_status_boom\"}");
            LiveDebugClient.DebugClientException ex500 =
                    assertThrows(LiveDebugClient.DebugClientException.class, client::status);
            assertEquals(500, ex500.statusCode());
            assertTrue(ex500.responseBody().contains("internal_status_boom"), ex500.responseBody());

            // HTTP 500 on GET /api/shader-isa
            server.isaHttpCode.set(500);
            server.isaBody.set("{\"error\":\"isa_unavailable\"}");
            LiveDebugClient.DebugClientException exIsa =
                    assertThrows(LiveDebugClient.DebugClientException.class, client::shaderIsa);
            assertEquals(500, exIsa.statusCode());
            assertTrue(exIsa.responseBody().contains("isa_unavailable"), exIsa.responseBody());

            // HTTP 200 with {"ok":false} on POST /api/automation/pose
            server.poseBody.set("{\"ok\":false,\"error\":\"pose_lock_rejected\"}");
            LiveDebugClient.DebugClientException exOkFalse =
                    assertThrows(
                            LiveDebugClient.DebugClientException.class,
                            () ->
                                    client.setPose(
                                            LiveDebugClient.PoseRequest.of(
                                                    0.0, 64.0, 0.0, 0.0f, 0.0f)));
            assertEquals(200, exOkFalse.statusCode());
            assertTrue(exOkFalse.responseBody().contains("\"ok\":false"), exOkFalse.responseBody());
            assertTrue(
                    exOkFalse.responseBody().contains("pose_lock_rejected"),
                    exOkFalse.responseBody());

            // HTTP 200 with {"ok":false} on xrayBatch
            server.pixelBody.set("{\"ok\":false,\"error\":\"viewport_mismatch\"}");
            LiveDebugClient.DebugClientException exBatch =
                    assertThrows(
                            LiveDebugClient.DebugClientException.class,
                            () -> client.xrayBatch(List.of(new int[] {10, 20}), 1280, 720, true));
            assertEquals(200, exBatch.statusCode());
            assertTrue(
                    exBatch.responseBody().contains("viewport_mismatch"), exBatch.responseBody());
        }
    }

    @Test
    void staticTypedExtractorsHandlePresentMissingNullAndTypeMismatches() {
        Map<String, Object> nested = Map.of("inner", "value", "count", 7L);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", "voxelc");
        data.put("flagTrue", Boolean.TRUE);
        data.put("flagFalse", Boolean.FALSE);
        data.put("intAsLong", 42L);
        data.put("longVal", 9_000_000_000L);
        data.put("doubleVal", 3.25);
        data.put("intAsDouble", 12.0);
        data.put("notNum", "abc");
        data.put("notBool", "true");
        data.put("nested", nested);
        data.put("notMap", List.of(1, 2));
        data.put("nullVal", null);

        assertEquals("voxelc", LiveDebugClient.str(data, "name", "fb"));
        assertEquals("fb", LiveDebugClient.str(data, "missing", "fb"));
        assertEquals("fb", LiveDebugClient.str(data, "nullVal", "fb"));
        assertEquals("fb", LiveDebugClient.str(null, "name", "fb"));

        assertTrue(LiveDebugClient.bool(data, "flagTrue", false));
        assertFalse(LiveDebugClient.bool(data, "flagFalse", true));
        assertTrue(LiveDebugClient.bool(data, "missing", true));
        assertFalse(LiveDebugClient.bool(data, "notBool", false));
        assertTrue(LiveDebugClient.bool(null, "flagTrue", true));

        assertEquals(42, LiveDebugClient.intVal(data, "intAsLong", -1));
        assertEquals(12, LiveDebugClient.intVal(data, "intAsDouble", -1));
        assertEquals(-1, LiveDebugClient.intVal(data, "notNum", -1));
        assertEquals(-1, LiveDebugClient.intVal(data, "missing", -1));
        assertEquals(-1, LiveDebugClient.intVal(null, "intAsLong", -1));

        assertEquals(9_000_000_000L, LiveDebugClient.longVal(data, "longVal", -2L));
        assertEquals(42L, LiveDebugClient.longVal(data, "intAsLong", -2L));
        assertEquals(-2L, LiveDebugClient.longVal(data, "notNum", -2L));
        assertEquals(-2L, LiveDebugClient.longVal(data, "missing", -2L));
        assertEquals(-2L, LiveDebugClient.longVal(null, "longVal", -2L));

        assertEquals(3.25, LiveDebugClient.doubleVal(data, "doubleVal", -3.0), 1e-9);
        assertEquals(42.0, LiveDebugClient.doubleVal(data, "intAsLong", -3.0), 1e-9);
        assertEquals(-3.0, LiveDebugClient.doubleVal(data, "notNum", -3.0), 1e-9);
        assertEquals(-3.0, LiveDebugClient.doubleVal(data, "missing", -3.0), 1e-9);
        assertEquals(-3.0, LiveDebugClient.doubleVal(null, "doubleVal", -3.0), 1e-9);

        assertEquals(
                "value", LiveDebugClient.str(LiveDebugClient.obj(data, "nested"), "inner", ""));
        assertTrue(LiveDebugClient.obj(data, "missing").isEmpty());
        assertTrue(LiveDebugClient.obj(data, "notMap").isEmpty());
        assertTrue(LiveDebugClient.obj(data, "nullVal").isEmpty());
        assertTrue(LiveDebugClient.obj(null, "nested").isEmpty());
    }

    @Test
    void enforcesStrictRfc8259JsonParsingControlCharEscapingAndPoseValidation(@TempDir Path tempDir)
            throws Exception {
        // PoseRequest validation: non-positive / non-finite zoomFactor, non-finite coords, invalid
        // fov
        assertThrows(
                IllegalArgumentException.class,
                () -> LiveDebugClient.PoseRequest.of(0, 64, 0, 0, 0).withZoom(0.0f));
        assertThrows(
                IllegalArgumentException.class,
                () -> LiveDebugClient.PoseRequest.of(0, 64, 0, 0, 0).withZoom(-2.0f));
        assertThrows(
                IllegalArgumentException.class,
                () -> LiveDebugClient.PoseRequest.of(0, 64, 0, 0, 0).withZoom(Float.NaN));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        LiveDebugClient.PoseRequest.of(0, 64, 0, 0, 0)
                                .withZoom(Float.POSITIVE_INFINITY));
        assertThrows(
                IllegalArgumentException.class,
                () -> LiveDebugClient.PoseRequest.of(Double.NaN, 64, 0, 0, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> LiveDebugClient.PoseRequest.of(0, 64, 0, 0, 0).withFov(0));
        assertThrows(
                IllegalArgumentException.class,
                () -> LiveDebugClient.PoseRequest.of(0, 64, 0, 0, 0).withFov(180));

        // discover() rejects fractional, overflowing, and non-numeric ports
        for (String badInstance :
                List.of(
                        "{\"port\":26300.5}",
                        "{\"port\":4294967376}",
                        "{\"port\":\"26300\"}",
                        "{\"port\":+8080}",
                        "{\"port\":01}")) {
            Path p = tempDir.resolve("bad_inst_" + Math.abs(badInstance.hashCode()) + ".json");
            Files.writeString(p, badInstance, StandardCharsets.UTF_8);
            assertThrows(
                    IOException.class,
                    () -> LiveDebugClient.discover(p),
                    "discover() must reject malformed/invalid instance JSON: " + badInstance);
        }

        // Strict RFC 8259 JSON parser rejects malformed numbers, control chars, invalid unicode
        // escapes, trailing garbage
        try (MockInspectorServer server = new MockInspectorServer();
                LiveDebugClient client = LiveDebugClient.connect(server.port())) {
            List<String> malformedJsonResponses =
                    List.of(
                            "{\"v\":+5}",
                            "{\"v\":01}",
                            "{\"v\":-01}",
                            "{\"v\":.5}",
                            "{\"v\":1.}",
                            "{\"v\":1e}",
                            "{\"v\":1e+}",
                            "{\"v\":1e400}",
                            "{\"v\":\"a\nb\"}",
                            "{\"v\":\"a\u0000b\"}",
                            "{\"v\":\"\\u+041\"}",
                            "{\"v\":\"\\uZZZZ\"}",
                            "{\"v\":\"\\u12\"}",
                            "{\"v\":\"unterminated",
                            "[1, 2",
                            "{\"ok\":true} trailing");
            for (String badJson : malformedJsonResponses) {
                server.statusBody.set(badJson);
                assertThrows(
                        LiveDebugClient.DebugClientException.class,
                        client::status,
                        "LiveDebugClient must reject malformed RFC 8259 JSON: " + badJson);
            }

            // Serializer escapes control chars < 0x20 cleanly
            server.statusBody.set("{\"ok\":true}");
            client.runCommand("say hi\u0000\u0007\u001f\n\t");
            String sentCmd = server.lastRequest("/api/automation/command").body();
            assertTrue(
                    sentCmd.contains("\\u0000\\u0007\\u001f\\n\\t"),
                    "Control characters < 0x20 must be JSON-escaped: " + sentCmd);

            // xrayBatch rejects non-object entry inside results array
            server.pixelBody.set("{\"ok\":true,\"results\":[123]}");
            assertThrows(
                    LiveDebugClient.DebugClientException.class,
                    () -> client.xrayBatch(List.of(new int[] {10, 20}), 1280, 720, true));
        }
    }

    private record RecordedRequest(String method, String body) {}

    private static final class MockInspectorServer implements AutoCloseable {
        private final HttpServer server;
        private final Map<String, List<RecordedRequest>> requests = new ConcurrentHashMap<>();

        final AtomicInteger statusHttpCode = new AtomicInteger(200);
        final AtomicReference<String> statusBody =
                new AtomicReference<>(
                        "{\"ok\":true,\"worldLoaded\":true,\"renderDistance\":12,\"lodFocalGain\":1.0,\"arenaPaused\":false}");
        final AtomicReference<String> poseBody = new AtomicReference<>("{\"ok\":true}");
        final AtomicInteger isaHttpCode = new AtomicInteger(200);
        final AtomicReference<String> isaBody =
                new AtomicReference<>(
                        "[{\"passName\":\"BLIT_VOXEL\",\"analysis\":{\"vgprs\":48,\"localMemoryBytes\":0}}]");
        final AtomicReference<String> pixelBody = new AtomicReference<>(null);

        MockInspectorServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/api/automation/status",
                    ex -> {
                        record("/api/automation/status", ex);
                        reply(ex, statusHttpCode.get(), statusBody.get());
                    });
            server.createContext(
                    "/api/config",
                    ex -> {
                        String method = ex.getRequestMethod();
                        record("/api/config", ex);
                        if ("GET".equalsIgnoreCase(method)) {
                            reply(
                                    ex,
                                    200,
                                    "{\"ok\":true,\"clipmapMaxLod\":1,\"renderDistance\":12}");
                        } else {
                            reply(ex, 200, "{\"ok\":true}");
                        }
                    });
            server.createContext(
                    "/api/automation/pose",
                    ex -> {
                        record("/api/automation/pose", ex);
                        reply(ex, 200, poseBody.get());
                    });
            server.createContext(
                    "/api/automation/bookmarks",
                    ex -> {
                        record("/api/automation/bookmarks", ex);
                        reply(ex, 200, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/automation/command",
                    ex -> {
                        record("/api/automation/command", ex);
                        reply(ex, 200, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/automation/await-steady",
                    ex -> {
                        record("/api/automation/await-steady", ex);
                        reply(ex, 200, "{\"ok\":true,\"steadyFrames\":4}");
                    });
            server.createContext(
                    "/api/inspect/frame-audit",
                    ex -> {
                        record("/api/inspect/frame-audit", ex);
                        reply(ex, 200, "{\"ok\":true,\"passed\":true,\"terrainPixelCount\":50000}");
                    });
            server.createContext(
                    "/api/inspect/pixel",
                    ex -> {
                        String body = record("/api/inspect/pixel", ex);
                        String override = pixelBody.get();
                        if (override != null) {
                            reply(ex, 200, override);
                        } else if (body.contains("\"pixels\"")) {
                            reply(
                                    ex,
                                    200,
                                    "{\"ok\":true,\"results\":["
                                            + "{\"ok\":true,\"pixelX\":100,\"pixelY\":200,\"gpu\":{\"isSky\":false}},"
                                            + "{\"ok\":true,\"pixelX\":640,\"pixelY\":360,\"gpu\":{\"isSky\":false}}]}");
                        } else {
                            reply(
                                    ex,
                                    200,
                                    "{\"ok\":true,\"pixelX\":640,\"pixelY\":360,\"gpu\":{\"isSky\":false}}");
                        }
                    });
            server.createContext(
                    "/api/capture/run",
                    ex -> {
                        record("/api/capture/run", ex);
                        reply(
                                ex,
                                200,
                                "{\"ok\":true,\"gridPath\":\"build/reports/zoom_views_grid.png\"}");
                    });
            server.createContext(
                    "/api/shader-isa",
                    ex -> {
                        record("/api/shader-isa", ex);
                        reply(ex, isaHttpCode.get(), isaBody.get());
                    });
            server.createContext(
                    "/api/capture/repro",
                    ex -> {
                        record("/api/capture/repro", ex);
                        reply(
                                ex,
                                200,
                                "{\"ok\":true,\"outputPath\":\"build/repro/repro_case.voxelc-repro\"}");
                    });
            server.createContext(
                    "/api/automation/rollback",
                    ex -> {
                        record("/api/automation/rollback", ex);
                        reply(ex, 200, "{\"ok\":true,\"restored\":true}");
                    });
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        RecordedRequest lastRequest(String path) {
            List<RecordedRequest> list = requests.getOrDefault(path, List.of());
            assertFalse(list.isEmpty(), "No recorded request for " + path);
            return list.getLast();
        }

        private String record(String path, HttpExchange ex) throws IOException {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.computeIfAbsent(path, _ -> new CopyOnWriteArrayList<>())
                    .add(new RecordedRequest(ex.getRequestMethod(), body));
            return body;
        }

        private static void reply(HttpExchange ex, int status, String body) throws IOException {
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
