package dev.voxelc.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.VoxelCApi;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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
        HttpRequest req =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/metrics"))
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

    @Test
    void appendJarToBootstrapRegistersJarFileForKnotClassLoaderVisibility() throws Exception {
        Path tempJar = Files.createTempFile("voxelc-agent-boot-test-", ".jar");
        try {
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(tempJar))) {
                jos.putNextEntry(new ZipEntry("dev/voxelc/agent/ProbeRuntime.class"));
                jos.write(new byte[] {1, 2, 3, 4});
                jos.closeEntry();
            }
            List<String> appended = new ArrayList<>();
            Instrumentation proxy =
                    (Instrumentation)
                            Proxy.newProxyInstance(
                                    getClass().getClassLoader(),
                                    new Class<?>[] {Instrumentation.class},
                                    (_, method, args) -> {
                                        if ("appendToBootstrapClassLoaderSearch"
                                                        .equals(method.getName())
                                                && args != null) {
                                            JarFile jf = (JarFile) args[0];
                                            appended.add(jf.getName());
                                            jf.close();
                                        }
                                        return null;
                                    });
            assertTrue(VoxelCAgent.appendJarToBootstrap(proxy, tempJar));
            assertEquals(1, appended.size());
            assertFalse(VoxelCAgent.appendJarToBootstrap(proxy, tempJar.getParent()));
        } finally {
            Files.deleteIfExists(tempJar);
        }
    }

    @Test
    void agentRuntimeIsPublicForCrossLoaderBootstrapInvocation() {
        assertTrue(
                Modifier.isPublic(AgentRuntime.class.getModifiers()),
                "AgentRuntime must be public so VoxelCAgent (AppClassLoader) can call it when agent JAR is on BootstrapClassLoader");
    }
}
