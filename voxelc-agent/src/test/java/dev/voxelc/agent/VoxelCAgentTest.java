package dev.voxelc.agent;

import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.VoxelCApi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoxelCAgentTest {

    @BeforeEach
    void setUp() {
        VoxelCAgent.detach();
    }

    @AfterEach
    void tearDown() {
        VoxelCAgent.detach();
    }

    @Test
    void defaultsToDetachedState() {
        assertFalse(VoxelCAgent.isAttached());
        assertFalse(DiagnosticsSpi.isAgentAttached());
        assertEquals(-1, VoxelCAgent.inspectorPort());
        assertEquals(VoxelCApi.MOD_ID, VoxelCAgent.targetModId());
    }

    @Test
    void premainRegistersProviderStartsWebInspectorAndDetachStopsIt() throws Exception {
        VoxelCAgent.premain("port=0", null);

        assertTrue(VoxelCAgent.isAttached());
        assertTrue(DiagnosticsSpi.isAgentAttached());
        assertEquals("voxelc-agent", DiagnosticsSpi.activeProviderId().orElseThrow());
        assertTrue(DiagnosticsSpi.telemetrySink().isEnabled());
        assertTrue(DiagnosticsSpi.detailedHudProvider().isAvailable());
        assertTrue(DiagnosticsSpi.gpuDiagnosticsReader().isAvailable());

        int port = VoxelCAgent.inspectorPort();
        assertTrue(port > 0, "Expected WebInspectorServer to bind an ephemeral port, got " + port);

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/metrics"))
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("\"latest\":null"));

        VoxelCAgent.detach();
        assertFalse(VoxelCAgent.isAttached());
        assertFalse(DiagnosticsSpi.isAgentAttached());
        assertEquals(-1, VoxelCAgent.inspectorPort());
    }

    @Test
    void parsesAgentPortAndDisableArguments() {
        assertEquals(26_300, VoxelCAgent.parseRequestedPort(null));
        assertEquals(26_300, VoxelCAgent.parseRequestedPort(""));
        assertEquals(0, VoxelCAgent.parseRequestedPort("port=0"));
        assertEquals(26_400, VoxelCAgent.parseRequestedPort("foo=bar, port=26400"));
        assertEquals(-1, VoxelCAgent.parseRequestedPort("noInspector"));
    }
}
