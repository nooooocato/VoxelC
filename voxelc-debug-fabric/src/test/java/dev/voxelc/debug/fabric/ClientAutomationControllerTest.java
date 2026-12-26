package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.adapter.VoxelCClientRuntime;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.automation.AutomationHostBridge;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.debug.fabric.repro.ClientReproExportService;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientAutomationControllerTest {

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void exposesStatusJsonWritesInstanceOnPortChangeAndExecutesActions(@TempDir Path gameDir)
            throws Exception {
        Path logsDir = gameDir.resolve("logs");
        Files.createDirectories(logsDir);
        Path latestLog = logsDir.resolve("latest.log");
        Files.writeString(latestLog, "[INFO] Booting test\n", StandardCharsets.UTF_8);

        Properties props = new Properties();
        props.setProperty(AutomationBootConfig.PROP_AUTOMATION, "true");
        props.setProperty(AutomationBootConfig.PROP_JAVA_BUILD_STAMP, "123456789");
        AutomationBootConfig bootCfg = AutomationBootConfig.fromProperties(props);

        HostGraphicsPort fakeGraphics =
                new HostGraphicsPort() {
                    @Override
                    public boolean isVulkanBackendActive() {
                        return true;
                    }

                    @Override
                    public long physicalDeviceHandle() {
                        return 0x100L;
                    }

                    @Override
                    public long deviceHandle() {
                        return 0x200L;
                    }

                    @Override
                    public long currentCommandBufferHandle() {
                        return 0L;
                    }

                    @Override
                    public Set<String> enabledFeatures() {
                        return Set.of("bufferInt64Atomics");
                    }

                    @Override
                    public boolean isBufferInt64AtomicsEnabled() {
                        return true;
                    }

                    @Override
                    public boolean isSharedInt64AtomicsEnabled() {
                        return false;
                    }

                    @Override
                    public boolean isBindlessTexturesEnabled() {
                        return false;
                    }

                    @Override
                    public boolean isSubgroupSizeControlEnabled() {
                        return false;
                    }
                };

        try (VoxelCClientRuntime runtime =
                VoxelCClientRuntime.createForTesting(
                        ConfigTable.defaults(),
                        fakeGraphics,
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {

            ClientAutomationController controller =
                    new ClientAutomationController(
                            bootCfg,
                            gameDir,
                            runtime.controller(),
                            new TerrainCoordinator(runtime.config()),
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
            String unknown =
                    controller.executeAsync("unknownOp", "{}", 1_000L).get(1, TimeUnit.SECONDS);
            assertFalse(JsonParser.parseString(unknown).getAsJsonObject().get("ok").getAsBoolean());

            // testbench status must report status WITHOUT building a testbench
            String tbStatusRaw =
                    controller
                            .executeAsync(
                                    AutomationHostBridge.ACTION_TESTBENCH,
                                    "{\"action\":\"status\"}",
                                    1_000L)
                            .get(1, TimeUnit.SECONDS);
            JsonObject tbStatus = JsonParser.parseString(tbStatusRaw).getAsJsonObject();
            assertTrue(tbStatus.get("ok").getAsBoolean());
            assertEquals("status", tbStatus.get("action").getAsString());
            assertEquals(0, tbStatus.get("trackedBlocks").getAsInt());

            // Unknown testbench action must fail instead of falling through to build
            String tbUnknownRaw =
                    controller
                            .executeAsync(
                                    AutomationHostBridge.ACTION_TESTBENCH,
                                    "{\"action\":\"explode\"}",
                                    1_000L)
                            .get(1, TimeUnit.SECONDS);
            JsonObject tbUnknown = JsonParser.parseString(tbUnknownRaw).getAsJsonObject();
            assertFalse(tbUnknown.get("ok").getAsBoolean());
            assertEquals("UNKNOWN_TESTBENCH_ACTION", tbUnknown.get("errorCode").getAsString());

            // Malformed world-action missing required keys returns INVALID_REQUEST instead of NPE
            String badWorldRaw =
                    controller
                            .executeAsync(
                                    AutomationHostBridge.ACTION_WORLD_ACTION,
                                    "{\"type\":\"placeBlock\",\"x\":1}",
                                    1_000L)
                            .get(1, TimeUnit.SECONDS);
            JsonObject badWorld = JsonParser.parseString(badWorldRaw).getAsJsonObject();
            assertFalse(badWorld.get("ok").getAsBoolean());
            assertEquals("INVALID_REQUEST", badWorld.get("errorCode").getAsString());

            // Malformed JSON body returns INVALID_REQUEST
            String badJsonRaw =
                    controller
                            .executeAsync(
                                    AutomationHostBridge.ACTION_POSE, "{not-valid-json", 1_000L)
                            .get(1, TimeUnit.SECONDS);
            JsonObject badJson = JsonParser.parseString(badJsonRaw).getAsJsonObject();
            assertFalse(badJson.get("ok").getAsBoolean());
            assertEquals("INVALID_REQUEST", badJson.get("errorCode").getAsString());

            // Repro outputPath confinement rejects traversal and non-.voxelc-repro files
            Path allowedReproDir =
                    gameDir.resolve("build/repro-bundles").toAbsolutePath().normalize();
            Path validOut =
                    ClientReproExportService.resolveSafeOutputPath(
                            allowedReproDir, "sub/case1.voxelc-repro", "case1");
            assertTrue(validOut.startsWith(allowedReproDir));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            ClientReproExportService.resolveSafeOutputPath(
                                    allowedReproDir, "../escape.voxelc-repro", "escape"));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            ClientReproExportService.resolveSafeOutputPath(
                                    allowedReproDir, "bad.txt", "bad"));

            // AutoTestWorldCreator returns false safely on null Minecraft instance
            assertFalse(
                    AutoTestWorldCreator.tryCreateIfMissing(
                            null, bootCfg, "voxelc_autotest_terrain"));
            AutoTestWorldCreator.stabilizeServerEnvironment(null);

            // Shutdown action keeps instance.json intact until JVM close() to prevent orphan PIDs
            CompletableFuture<String> shutdown =
                    controller.executeAsync(AutomationHostBridge.ACTION_SHUTDOWN, "{}", 1_000L);
            JsonObject shutdownObj =
                    JsonParser.parseString(shutdown.get(1, TimeUnit.SECONDS)).getAsJsonObject();
            assertTrue(shutdownObj.get("ok").getAsBoolean());
            assertTrue(shutdownObj.get("pid").getAsLong() > 0L);
            assertTrue(shutdownObj.get("startedAtEpochMs").getAsLong() > 0L);
            assertTrue(Files.exists(InstanceDiscoveryManager.instanceFilePath(gameDir)));
            JsonObject shuttingDownInst =
                    JsonParser.parseString(
                                    Files.readString(
                                            InstanceDiscoveryManager.instanceFilePath(gameDir)))
                            .getAsJsonObject();
            assertEquals(
                    shutdownObj.get("pid").getAsLong(), shuttingDownInst.get("pid").getAsLong());
            assertEquals(
                    shutdownObj.get("startedAtEpochMs").getAsLong(),
                    shuttingDownInst.get("startedAtEpochMs").getAsLong());

            controller.close();
            assertFalse(Files.exists(InstanceDiscoveryManager.instanceFilePath(gameDir)));
            assertFalse(controller.isAvailable());
        }
    }
}
