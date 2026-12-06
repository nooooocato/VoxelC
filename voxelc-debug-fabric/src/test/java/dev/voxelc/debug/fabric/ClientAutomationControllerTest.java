package dev.voxelc.debug.fabric;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.adapter.VoxelCClientRuntime;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.automation.AutomationHostBridge;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientAutomationControllerTest {

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void exposesStatusJsonWritesInstanceOnPortChangeAndExecutesActions(@TempDir Path gameDir) throws Exception {
        Path logsDir = gameDir.resolve("logs");
        Files.createDirectories(logsDir);
        Path latestLog = logsDir.resolve("latest.log");
        Files.writeString(latestLog, "[INFO] Booting test\n", StandardCharsets.UTF_8);

        Properties props = new Properties();
        props.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        props.setProperty(AutomationBootConfig.PROP_JAVA_BUILD_STAMP, "123456789");
        AutomationBootConfig bootCfg = AutomationBootConfig.fromProperties(props);

        HostGraphicsPort fakeGraphics = new HostGraphicsPort() {
            @Override public boolean isVulkanBackendActive() { return true; }
            @Override public long physicalDeviceHandle() { return 0x100L; }
            @Override public long deviceHandle() { return 0x200L; }
            @Override public long currentCommandBufferHandle() { return 0L; }
            @Override public java.util.Set<String> enabledFeatures() { return java.util.Set.of("bufferInt64Atomics"); }
            @Override public boolean isBufferInt64AtomicsEnabled() { return true; }
            @Override public boolean isSharedInt64AtomicsEnabled() { return false; }
            @Override public boolean isBindlessTexturesEnabled() { return false; }
            @Override public boolean isSubgroupSizeControlEnabled() { return false; }
        };

        try (VoxelCClientRuntime runtime = VoxelCClientRuntime.createForTesting(
                new TerrainConfig(),
                fakeGraphics,
                StubShaderCompilerBackend::new,
                System::nanoTime)) {

            ClientAutomationController controller = new ClientAutomationController(
                    bootCfg,
                    gameDir,
                    runtime.controller(),
                    new dev.voxelc.adapter.world.TerrainCoordinator(
                            dev.voxelc.adapter.config.VoxelCOptions.loadOrCreate(gameDir)),
                    runtime.framePipeline().shaderPipelineManager(),
                    runtime.framePipeline(),
                    runtime.hostClientPort());

            DiagnosticsSpi.registerAutomationHost(controller);
            DiagnosticsSpi.publishInspectorPort(26_355);

            assertTrue(Files.isRegularFile(InstanceDiscoveryManager.instanceFilePath(gameDir)));

            String rawStatus = DiagnosticsSpi.automationHostBridge().statusJson();
            JsonObject status = JsonParser.parseString(rawStatus).getAsJsonObject();
            assertTrue(status.get("available").getAsBoolean());
            assertEquals(26_355, status.get("boundPort").getAsInt());
            assertEquals(123456789L, status.get("javaBuildStamp").getAsLong());
            assertEquals(0, status.get("vvlErrorCount").getAsInt());
            assertNotNull(status.get("pipelineState").getAsString());

            // Unknown action returns structured error JSON
            String unknown = controller.executeAsync("unknownOp", "{}", 1_000L).get(1, TimeUnit.SECONDS);
            assertFalse(JsonParser.parseString(unknown).getAsJsonObject().get("ok").getAsBoolean());

            // AutoTestWorldCreator returns false safely on null Minecraft instance
            assertFalse(AutoTestWorldCreator.tryCreateIfMissing(null, bootCfg, "voxelc_autotest"));
            AutoTestWorldCreator.stabilizeServerEnvironment(null);

            // Shutdown action cleans up instance.json and returns ok=true
            CompletableFuture<String> shutdown =
                    controller.executeAsync(AutomationHostBridge.ACTION_SHUTDOWN, "{}", 1_000L);
            JsonObject shutdownObj = JsonParser.parseString(shutdown.get(1, TimeUnit.SECONDS)).getAsJsonObject();
            assertTrue(shutdownObj.get("ok").getAsBoolean());
            assertFalse(Files.exists(InstanceDiscoveryManager.instanceFilePath(gameDir)));

            controller.close();
            assertFalse(controller.isAvailable());
        }
    }
}
