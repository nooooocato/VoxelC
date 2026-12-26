package dev.voxelc.agent.inspector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WebInspectorTest {

    private static final class FakeControlHost implements ControlHostBridge {
        DebugViewMode mode = DebugViewMode.OFF;
        boolean suppressManual;
        boolean actionOk = true;
        final AtomicInteger rebuildCount = new AtomicInteger();
        final AtomicInteger reloadCount = new AtomicInteger();
        final AtomicInteger resetCount = new AtomicInteger();
        final ConfigTable table = ConfigTable.defaults();

        FakeControlHost() {
            table.setViewMode(DebugViewMode.OFF, ConfigKey.LAYER_SESSION);
        }

        @Override
        public DebugViewMode viewMode() {
            return mode;
        }

        @Override
        public void setViewMode(DebugViewMode mode) {
            this.mode = mode;
            table.setViewMode(mode, ConfigKey.LAYER_SESSION);
        }

        @Override
        public boolean isVanillaSuppressionEffective() {
            return mode.autoSuppressesVanilla() || (mode.isEnabled() && suppressManual);
        }

        @Override
        public boolean rebuildSections() {
            rebuildCount.incrementAndGet();
            return actionOk;
        }

        @Override
        public boolean reloadShaders() {
            reloadCount.incrementAndGet();
            return actionOk;
        }

        @Override
        public boolean resetDefaults() {
            resetCount.incrementAndGet();
            return actionOk;
        }

        @Override
        public int[] configRawBits() {
            return table.snapshotRawBits();
        }

        @Override
        public int[] configDefaultBits() {
            return ConfigTable.defaults().snapshotRawBits();
        }

        @Override
        public boolean applyConfigRawPatch(int[] rawBits, long presentMask) {
            boolean beforeSuppressed = isVanillaSuppressionEffective();
            table.applyRawPatch(rawBits, presentMask, ConfigKey.LAYER_SESSION);
            suppressManual = table.getBool(ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS);
            mode = table.getViewMode();
            if (isVanillaSuppressionEffective() != beforeSuppressed) {
                rebuildSections();
            }
            return true;
        }
    }

    private record RawResponse(int status, Map<String, String> headers, String body) {}

    @Test
    void servesStaticAssetsMetricsConfigActionsAndEnforcesSecurityAndErrors() throws Exception {
        FakeControlHost host = new FakeControlHost();
        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        int[] counters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
        FrameTelemetryRecord sample =
                new FrameTelemetryRecord(
                        1L,
                        DebugViewMode.SHADED,
                        16.0,
                        1.0,
                        1,
                        timings,
                        counters,
                        0.5,
                        0.8,
                        1920,
                        1080,
                        12,
                        16,
                        0L,
                        true,
                        HardwareSnapshot.UNKNOWN);
        WebInspectorServer.MetricsSnapshot snapshot =
                new WebInspectorServer.MetricsSnapshot(
                        sample, List.of(sample), HardwareSnapshot.UNKNOWN);

        try (WebInspectorServer server =
                new WebInspectorServer(
                        0, host, () -> snapshot, Runnable::run, Duration.ofSeconds(10))) {
            server.start();
            int port = server.boundPort();
            String validHost = "127.0.0.1:" + port;

            // Static assets + Cache-Control: no-store
            RawResponse html = sendRaw(port, "GET", "/", validHost, null, null, "");
            assertEquals(200, html.status());
            assertTrue(html.headers().getOrDefault("content-type", "").contains("text/html"));
            assertEquals("no-store", html.headers().get("cache-control"));
            assertTrue(html.body().contains("VoxelC"));
            assertTrue(html.body().contains("hw-compile-config"));
            assertTrue(html.body().contains("raster-avail-label"));

            RawResponse css = sendRaw(port, "GET", "/styles.css", validHost, null, null, "");
            assertEquals(200, css.status());
            assertTrue(css.headers().getOrDefault("content-type", "").contains("text/css"));

            RawResponse js = sendRaw(port, "GET", "/app.js", validHost, null, null, "");
            assertEquals(200, js.status());
            assertTrue(js.headers().getOrDefault("content-type", "").contains("text/javascript"));
            assertTrue(js.body().contains("Sampler Filter Minmax"));
            assertTrue(js.body().contains("Dynamic / Hand Quads"));
            assertTrue(js.body().contains("Raster Counters: OK"));
            assertTrue(js.body().contains("HandSub:"));

            // Security checks: bad Host -> 403, bad Origin -> 403
            assertEquals(
                    403,
                    sendRaw(port, "GET", "/api/metrics", "evil.example:" + port, null, null, "")
                            .status());
            assertEquals(
                    403,
                    sendRaw(port, "GET", "/api/metrics", validHost, "http://evil.example", null, "")
                            .status());

            // Metrics & config GET
            RawResponse metrics =
                    sendRaw(
                            port,
                            "GET",
                            "/api/metrics",
                            validHost,
                            "http://" + validHost,
                            null,
                            "");
            assertEquals(200, metrics.status());
            assertTrue(metrics.body().contains("\"latest\":"));
            assertTrue(metrics.body().contains("\"hardware\":"));
            assertTrue(metrics.body().contains("\"passOrdinals\":{"));

            // Method not allowed -> 405
            assertEquals(
                    405,
                    sendRaw(port, "POST", "/api/metrics", validHost, null, "application/json", "{}")
                            .status());

            // Unsupported media type -> 415
            assertEquals(
                    415,
                    sendRaw(port, "POST", "/api/config", validHost, null, "text/plain", "{}")
                            .status());

            // Payload too large (> 4096 B) -> 413
            String bigBody = "{\"viewMode\":\"" + "a".repeat(4100) + "\"}";
            assertEquals(
                    413,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/config",
                                    validHost,
                                    null,
                                    "application/json",
                                    bigBody)
                            .status());

            // Invalid JSON -> 400
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/config",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{\"bad\":1}")
                            .status());

            // Valid POST /api/config flipping effective vanilla suppression triggers
            // rebuildSections()
            RawResponse cfgPost =
                    sendRaw(
                            port,
                            "POST",
                            "/api/config",
                            validHost,
                            null,
                            "application/json",
                            "{\"viewMode\":\"SHADED\",\"maxFrustumDistance\":48}");
            assertEquals(200, cfgPost.status());
            assertEquals(1, host.rebuildCount.get());

            // POST /api/actions -> 200 when ok, 409 when ok == false
            RawResponse actOk =
                    sendRaw(
                            port,
                            "POST",
                            "/api/actions",
                            validHost,
                            null,
                            "application/json",
                            "{\"action\":\"reloadShaders\"}");
            assertEquals(200, actOk.status());
            assertTrue(actOk.body().contains("\"ok\":true"));

            host.actionOk = false;
            RawResponse actFail =
                    sendRaw(
                            port,
                            "POST",
                            "/api/actions",
                            validHost,
                            null,
                            "application/json",
                            "{\"action\":\"rebuildSections\"}");
            assertEquals(409, actFail.status());
            assertTrue(actFail.body().contains("\"ok\":false"));
        }
    }

    @Test
    void returns503WhenClientThreadTimesOut() throws Exception {
        FakeControlHost host = new FakeControlHost();
        CountDownLatch release = new CountDownLatch(1);
        Executor stalledExecutor =
                task ->
                        Thread.ofVirtual()
                                .start(() -> {
                                    try {
                                        release.await();
                                    } catch (InterruptedException _) {
                                        Thread.currentThread().interrupt();
                                    }
                                });
        WebInspectorServer.MetricsSnapshot empty =
                new WebInspectorServer.MetricsSnapshot(null, List.of(), HardwareSnapshot.UNKNOWN);

        try (WebInspectorServer server =
                new WebInspectorServer(
                        0, host, () -> empty, stalledExecutor, Duration.ofMillis(100))) {
            server.start();
            int port = server.boundPort();
            RawResponse res =
                    sendRaw(
                            port,
                            "POST",
                            "/api/actions",
                            "127.0.0.1:" + port,
                            null,
                            "application/json",
                            "{\"action\":\"reloadShaders\"}");
            assertEquals(503, res.status());
        } finally {
            release.countDown();
        }
    }

    private static RawResponse sendRaw(
            int port,
            String method,
            String path,
            String hostHeader,
            String originHeader,
            String contentType,
            String body)
            throws Exception {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        StringBuilder req = new StringBuilder();
        req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(hostHeader).append("\r\n");
        if (originHeader != null) {
            req.append("Origin: ").append(originHeader).append("\r\n");
        }
        if (contentType != null) {
            req.append("Content-Type: ").append(contentType).append("\r\n");
        }
        if ("POST".equals(method)) {
            req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        }
        req.append("Connection: close\r\n\r\n");

        try (Socket socket = new Socket("127.0.0.1", port)) {
            OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.UTF_8));
            if (bodyBytes.length > 0) {
                out.write(bodyBytes);
            }
            out.flush();

            BufferedReader in =
                    new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String statusLine = in.readLine();
            int status = Integer.parseInt(statusLine.split(" ")[1]);
            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(
                            line.substring(0, idx).trim().toLowerCase(),
                            line.substring(idx + 1).trim());
                }
            }
            StringBuilder bodyOut = new StringBuilder();
            int ch;
            while ((ch = in.read()) != -1) {
                bodyOut.append((char) ch);
            }
            return new RawResponse(status, headers, bodyOut.toString());
        }
    }
}
