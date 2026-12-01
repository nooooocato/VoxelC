package dev.voxelc.agent.inspector;

import dev.voxelc.agent.AgentDiagnosticsProvider;
import dev.voxelc.agent.FrameTelemetryRing;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.ExecutableStatistic;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.InternalRepresentation;
import dev.voxelc.api.PipelineExecutableReport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShaderIsaEndpointTest {

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void agentProviderEnablesShaderIsaAndWebInspectorServesJsonAndTextDump() throws Exception {
        ShaderIsaStore store = new ShaderIsaStore();
        AgentDiagnosticsProvider provider = new AgentDiagnosticsProvider(new FrameTelemetryRing(), store);
        DiagnosticsSpi.registerProvider(provider);

        assertTrue(DiagnosticsSpi.isShaderIsaInspectionEnabled());

        DiagnosticsSpi.shaderInspectionSink().publishReport(new PipelineExecutableReport(
                "RASTER_LARRABEE",
                "main",
                "COMPUTE",
                32,
                List.of(new ExecutableStatistic("VGPRs", "Vector GPRs", "UINT64", "40")),
                List.of(new InternalRepresentation("ISA", "Driver assembly", true,
                        "s_mov_b32 s0, 0\ns_endpgm",
                        "s_mov_b32 s0, 0\ns_endpgm".getBytes(StandardCharsets.UTF_8)))));

        WebInspectorServer server = new WebInspectorServer(
                0,
                ControlHostBridge.NO_OP,
                () -> new WebInspectorServer.MetricsSnapshot(null, List.of(), HardwareSnapshot.UNKNOWN),
                Runnable::run,
                Duration.ofSeconds(5),
                store);
        server.start();
        try (server) {
            int port = server.boundPort();
            HttpClient client = HttpClient.newHttpClient();

            HttpResponse<String> jsonResp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/shader-isa"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, jsonResp.statusCode());
            assertTrue(jsonResp.body().contains("RASTER_LARRABEE"));
            assertTrue(jsonResp.body().contains("VGPRs"));
            assertTrue(jsonResp.body().contains("40"));

            HttpResponse<String> textResp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/shader-isa?format=text"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, textResp.statusCode());
            assertTrue(textResp.body().contains("=== RASTER_LARRABEE"));
            assertTrue(textResp.body().contains("s_endpgm"));

            HttpResponse<String> postResp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/shader-isa"))
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(405, postResp.statusCode());
        }
    }
}
