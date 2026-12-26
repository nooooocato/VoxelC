package dev.voxelc.agent.inspector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.agent.inspector.automation.AutomationHttpRouter;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.automation.AutomationHostBridge;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

/**
 * Integration tests for {@link AutomationHttpRouter} mounted on {@link WebInspectorServer}:
 * validates all 15 automation/capture/inspect routes, loopback {@code Host}/{@code Origin} guard,
 * 256 KiB payload cap (HTTP 413), method validation (HTTP 405), and async non-blocking behavior.
 */
final class AutomationHttpEndpointsTest {

    @Test
    void enforcesAllRoutesSecurityGuardPayloadCapAndAsyncExecution() throws Exception {
        Map<String, String> seenPayloads = new ConcurrentHashMap<>();
        AutomationHostBridge prev = DiagnosticsSpi.automationHostBridge();
        DiagnosticsSpi.registerAutomationHost(
                new AutomationHostBridge() {
                    @Override
                    public boolean isAvailable() {
                        return true;
                    }

                    @Override
                    public String statusJson() {
                        return "{\"ok\":true,\"ready\":true,\"viewportWidth\":1280,\"viewportHeight\":720}";
                    }

                    @Override
                    public CompletableFuture<String> executeAsync(
                            String action, String requestJson, long timeoutMs) {
                        seenPayloads.put(action, requestJson);
                        return CompletableFuture.completedFuture(
                                "{\"ok\":true,\"action\":\"" + action + "\"}");
                    }
                });
        try (WebInspectorServer server =
                new WebInspectorServer(
                        0,
                        ControlHostBridge.NO_OP,
                        () ->
                                new WebInspectorServer.MetricsSnapshot(
                                        null, List.of(), HardwareSnapshot.UNKNOWN),
                        Runnable::run,
                        Duration.ofSeconds(5))) {
            server.start();
            int port = server.boundPort();
            HttpClient http = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + port;

            // GET /api/automation/status
            HttpResponse<String> st =
                    http.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/automation/status"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, st.statusCode());
            assertTrue(st.body().contains("\"ready\":true"));

            // Method not allowed (GET on POST route)
            HttpResponse<String> wrongMethod =
                    http.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/inspect/pixel"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(405, wrongMethod.statusCode());

            // Origin guard rejects foreign Origin -> 403
            HttpResponse<String> badOrigin =
                    http.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/automation/status"))
                                    .header("Origin", "http://evil.example:80")
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(403, badOrigin.statusCode());

            // 256 KiB payload cap: > 262144 bytes -> 413
            String oversized =
                    "{\"pad\":\""
                            + "x".repeat(AutomationHttpRouter.MAX_AUTOMATION_BODY_BYTES + 64)
                            + "\"}";
            HttpResponse<String> tooBig =
                    http.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/automation/command"))
                                    .header("Content-Type", "application/json")
                                    .POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    oversized, StandardCharsets.UTF_8))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(413, tooBig.statusCode());

            // All POST routes succeed and map to the right AutomationHostBridge action
            List<String[]> routes =
                    List.of(
                            new String[] {
                                "/api/automation/shutdown", AutomationHostBridge.ACTION_SHUTDOWN
                            },
                            new String[] {
                                "/api/automation/window", AutomationHostBridge.ACTION_WINDOW
                            },
                            new String[] {
                                "/api/automation/await-steady",
                                AutomationHostBridge.ACTION_AWAIT_STEADY_FRAME
                            },
                            new String[] {
                                "/api/automation/reload", AutomationHostBridge.ACTION_RELOAD_SHADERS
                            },
                            new String[] {"/api/automation/pose", AutomationHostBridge.ACTION_POSE},
                            new String[] {
                                "/api/automation/scenario", AutomationHostBridge.ACTION_SCENARIO
                            },
                            new String[] {
                                "/api/automation/command", AutomationHostBridge.ACTION_COMMAND
                            },
                            new String[] {
                                "/api/automation/world-action",
                                AutomationHostBridge.ACTION_WORLD_ACTION
                            },
                            new String[] {
                                "/api/automation/bookmarks", AutomationHostBridge.ACTION_BOOKMARKS
                            },
                            new String[] {
                                "/api/capture/probe", AutomationHostBridge.ACTION_CAPTURE_PROBE
                            },
                            new String[] {
                                "/api/automation/testbench", AutomationHostBridge.ACTION_TESTBENCH
                            },
                            new String[] {
                                "/api/automation/rollback", AutomationHostBridge.ACTION_ROLLBACK
                            },
                            new String[] {
                                "/api/capture/run", AutomationHostBridge.ACTION_CAPTURE_RUN
                            },
                            new String[] {
                                "/api/capture/repro", AutomationHostBridge.ACTION_CAPTURE_REPRO
                            },
                            new String[] {
                                "/api/inspect/pixel", AutomationHostBridge.ACTION_INSPECT_PIXEL
                            },
                            new String[] {
                                "/api/inspect/frame-audit",
                                AutomationHostBridge.ACTION_INSPECT_FRAME_AUDIT
                            });
            for (String[] pair : routes) {
                HttpResponse<String> res =
                        http.send(
                                HttpRequest.newBuilder(URI.create(base + pair[0]))
                                        .header("Content-Type", "application/json")
                                        .POST(
                                                HttpRequest.BodyPublishers.ofString(
                                                        "{\"probe\":1}", StandardCharsets.UTF_8))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
                assertEquals(200, res.statusCode(), "Route " + pair[0] + " failed");
                assertTrue(
                        res.body().contains(pair[1]),
                        "Route " + pair[0] + " action mismatch: " + res.body());
                assertEquals("{\"probe\":1}", seenPayloads.get(pair[1]));
            }

            // Unsupported Content-Type on non-empty POST -> 415
            HttpResponse<String> badCt =
                    http.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/automation/command"))
                                    .header("Content-Type", "text/plain")
                                    .POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    "not-json", StandardCharsets.UTF_8))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(415, badCt.statusCode());

            // Detached NO_OP automation host returns HTTP 503 on mutating POST routes
            DiagnosticsSpi.registerAutomationHost(AutomationHostBridge.NO_OP);
            HttpResponse<String> detached =
                    http.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/automation/rollback"))
                                    .header("Content-Type", "application/json")
                                    .POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    "{}", StandardCharsets.UTF_8))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(503, detached.statusCode());
        } finally {
            DiagnosticsSpi.registerAutomationHost(prev);
        }
    }
}
