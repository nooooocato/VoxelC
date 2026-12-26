package dev.voxelc.agent.inspector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.automation.AutomationHostBridge;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class WebInspectorAutomationRoutesTest {

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void servesAutomationStatusAndShutdownRoutesViaAutomationHostBridge() throws Exception {
        AtomicBoolean shutdownCalled = new AtomicBoolean();
        DiagnosticsSpi.registerAutomationHost(
                new AutomationHostBridge() {
                    @Override
                    public boolean isAvailable() {
                        return true;
                    }

                    @Override
                    public String statusJson() {
                        return "{\"available\":true,\"ready\":true,\"activeWorldName\":\"voxelc_autotest\"}";
                    }

                    @Override
                    public CompletableFuture<String> executeAsync(
                            String action, String requestJson, long timeoutMs) {
                        if (ACTION_SHUTDOWN.equals(action)) {
                            shutdownCalled.set(true);
                            return CompletableFuture.completedFuture(
                                    "{\"ok\":true,\"shuttingDown\":true}");
                        }
                        if (ACTION_SCENARIO.equals(action)) {
                            return CompletableFuture.completedFuture(
                                    "{\"ok\":true,\"scenarios\":[\"overworld_noon\"]}");
                        }
                        if (ACTION_INSPECT_PIXEL.equals(action)) {
                            return CompletableFuture.completedFuture(
                                    "{\"ok\":true,\"pixelX\":640,\"pixelY\":360}");
                        }
                        if (ACTION_CONTROL_FREEZE.equals(action)
                                || ACTION_CONTROL_FREECAM.equals(action)
                                || ACTION_CONTROL_RENDER_FILTER.equals(action)
                                || ACTION_INSPECT_COLUMN.equals(action)
                                || ACTION_INSPECT_LOD_MAP.equals(action)
                                || ACTION_INSPECT_XRAY_LATEST.equals(action)
                                || ACTION_OFFLINE_INSPECT.equals(action)) {
                            return CompletableFuture.completedFuture(
                                    "{\"ok\":true,\"action\":\""
                                            + action
                                            + "\",\"body\":"
                                            + requestJson
                                            + "}");
                        }
                        return CompletableFuture.completedFuture("{\"ok\":false}");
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
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.boundPort();

            HttpResponse<String> statusResp =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/automation/status"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, statusResp.statusCode());
            assertTrue(statusResp.body().contains("\"voxelc_autotest\""));

            HttpResponse<String> shutdownResp =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/automation/shutdown"))
                                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, shutdownResp.statusCode());
            assertTrue(shutdownCalled.get());
            assertTrue(shutdownResp.body().contains("\"shuttingDown\":true"));

            HttpResponse<String> scenarioResp =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/automation/scenario"))
                                    .POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    "{\"action\":\"list\"}"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, scenarioResp.statusCode());
            assertTrue(scenarioResp.body().contains("\"overworld_noon\""));

            HttpResponse<String> xrayResp =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/inspect/pixel"))
                                    .POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    "{\"x\":640,\"y\":360}"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, xrayResp.statusCode());
            assertTrue(xrayResp.body().contains("\"pixelX\":640"));

            HttpResponse<String> colResp =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(base + "/api/inspect/column?cx=4&cz=-2"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, colResp.statusCode());
            assertTrue(
                    colResp.body().contains("\"cx\":4") && colResp.body().contains("\"cz\":-2"),
                    colResp.body());

            HttpResponse<String> mapResp =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(base + "/api/inspect/lod-map?radius=8"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, mapResp.statusCode());
            assertTrue(mapResp.body().contains("\"radius\":8"), mapResp.body());

            HttpResponse<String> offlineResp =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/offline/summary"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, offlineResp.statusCode());
            assertTrue(offlineResp.body().contains("\"op\":\"summary\""), offlineResp.body());

            HttpResponse<String> freezeResp =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/control/freeze"))
                                    .POST(HttpRequest.BodyPublishers.ofString("{\"frozen\":true}"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, freezeResp.statusCode());
            assertTrue(freezeResp.body().contains(AutomationHostBridge.ACTION_CONTROL_FREEZE));

            HttpResponse<String> wbJs =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/lod_workbench.js"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, wbJs.statusCode());
            assertTrue(wbJs.body().contains("initLodWorkbench"));
        }
    }
}
