package dev.voxelc.debug.fabric;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.adapter.VoxelCClientRuntime;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.automation.AutomationHostBridge;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.visibility.RenderDebugFilter;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests verifying {@code /api/control/freeze}, {@code /api/control/freecam}, and
 * {@code /api/control/render-filter} dispatching, validation, and FreeCam/Freeze coordination.
 */
class ControlRoutesAndFreeCamTest {

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void controlFreezeFreecamAndRenderFilterValidatePayloadsAndMutateState(@TempDir Path gameDir)
            throws Exception {
        HostGraphicsPort fakeGraphics = new HostGraphicsPort() {
            @Override public boolean isVulkanBackendActive() { return true; }
            @Override public long physicalDeviceHandle() { return 0x100L; }
            @Override public long deviceHandle() { return 0x200L; }
            @Override public long currentCommandBufferHandle() { return 0L; }
            @Override public Set<String> enabledFeatures() { return Set.of(); }
            @Override public boolean isBufferInt64AtomicsEnabled() { return true; }
            @Override public boolean isSharedInt64AtomicsEnabled() { return false; }
            @Override public boolean isBindlessTexturesEnabled() { return false; }
            @Override public boolean isSubgroupSizeControlEnabled() { return false; }
        };
        try (VoxelCClientRuntime runtime = VoxelCClientRuntime.createForTesting(
                ConfigTable.defaults(),
                fakeGraphics,
                StubShaderCompilerBackend::new,
                System::nanoTime);
             ClientAutomationController controller = new ClientAutomationController(
                     AutomationBootConfig.fromProperties(new Properties()),
                     gameDir,
                     runtime.controller(),
                     new TerrainCoordinator(runtime.config()),
                     runtime.framePipeline().shaderPipelineManager(),
                     runtime.framePipeline(),
                     runtime.hostClientPort())) {

            // 1. Freeze + FreeCam
            JsonObject freezeRes = exec(controller, AutomationHostBridge.ACTION_CONTROL_FREEZE,
                    "{\"frozen\":true,\"withFreecam\":true,\"x\":12.5,\"y\":70.0,\"z\":-30.0}");
            assertTrue(freezeRes.get("ok").getAsBoolean());
            assertTrue(freezeRes.get("frozen").getAsBoolean());
            assertTrue(runtime.controller().streamingFreezeState().isFrozen());
            assertTrue(controller.freeCamController().isActive());
            assertEquals(12.5, controller.freeCamController().state().x(), 1e-6);

            // 2. Teleport FreeCam + speed clamp + returnToOrigin
            JsonObject camMove = exec(controller, AutomationHostBridge.ACTION_CONTROL_FREECAM,
                    "{\"x\":250.0,\"y\":120.0,\"z\":-400.0,\"yaw\":90.0,\"pitch\":35.0,\"speed\":128.0}");
            assertTrue(camMove.get("ok").getAsBoolean());
            assertTrue(camMove.get("enabled").getAsBoolean());
            assertEquals(250.0, camMove.get("x").getAsDouble(), 1e-6);
            assertEquals(128.0, camMove.get("speed").getAsDouble(), 1e-6);

            JsonObject returned = exec(controller, AutomationHostBridge.ACTION_CONTROL_FREECAM,
                    "{\"returnToOrigin\":true}");
            assertEquals(12.5, returned.get("x").getAsDouble(), 1e-6);

            // 3. Render-filter presets, sub-filters, and validation
            JsonObject pairRes = exec(controller, AutomationHostBridge.ACTION_CONTROL_RENDER_FILTER,
                    "{\"preset\":\"L1|L2\",\"allowLod1Fine1m\":false,\"allowStream1General\":false}");
            assertTrue(pairRes.get("ok").getAsBoolean());
            assertEquals(0b00110, pairRes.get("lodMask5").getAsInt());
            assertFalse(pairRes.get("allowLod1Fine1m").getAsBoolean());
            assertFalse(pairRes.get("allowStream1General").getAsBoolean());
            assertEquals(
                    new RenderDebugFilter(0b00110, false, true, true, false),
                    runtime.controller().renderDebugFilter());

            JsonObject resetRes = exec(controller, AutomationHostBridge.ACTION_CONTROL_RENDER_FILTER,
                    "{\"reset\":true}");
            assertTrue(resetRes.get("isAll").getAsBoolean());
            assertEquals(RenderDebugFilter.ALL, runtime.controller().renderDebugFilter());

            // Invalid mask rejected cleanly
            JsonObject badMask = exec(controller, AutomationHostBridge.ACTION_CONTROL_RENDER_FILTER,
                    "{\"lodMask5\":99}");
            assertFalse(badMask.get("ok").getAsBoolean());
            assertEquals("INVALID_REQUEST", badMask.get("errorCode").getAsString());
            assertTrue(badMask.get("error").getAsString().contains("lodMask5"));

            // Unfreeze
            JsonObject unfreezeRes = exec(controller, AutomationHostBridge.ACTION_CONTROL_FREEZE,
                    "{\"frozen\":false,\"withFreecam\":true}");
            assertTrue(unfreezeRes.get("ok").getAsBoolean());
            assertFalse(unfreezeRes.get("frozen").getAsBoolean());
            assertFalse(controller.freeCamController().isActive());

            // 4. Live 4-layer inspect routes (column, lod-map, xray-latest) without crashing in headless test runtime
            JsonObject colRes = exec(controller, AutomationHostBridge.ACTION_INSPECT_COLUMN, "{\"cx\":2,\"cz\":-3}");
            assertTrue(colRes.get("ok").getAsBoolean());
            assertEquals(2, colRes.get("cx").getAsInt());
            assertEquals(-3, colRes.get("cz").getAsInt());
            assertTrue(colRes.has("quadtreePath"));
            assertTrue(colRes.has("verticalStack"));

            JsonObject mapRes = exec(controller, AutomationHostBridge.ACTION_INSPECT_LOD_MAP,
                    "{\"centerCx\":0,\"centerCz\":0,\"radius\":2}");
            assertTrue(mapRes.get("ok").getAsBoolean());
            assertEquals(25, mapRes.getAsJsonArray("columns").size());

            JsonObject latestRes = exec(controller, AutomationHostBridge.ACTION_INSPECT_XRAY_LATEST, "{}");
            assertTrue(latestRes.get("ok").getAsBoolean());
            assertFalse(latestRes.get("hasLatest").getAsBoolean());
        }
    }

    private static JsonObject exec(ClientAutomationController controller, String action, String body)
            throws Exception {
        String raw = controller.executeAsync(action, body, 2_000L).get(2, TimeUnit.SECONDS);
        return JsonParser.parseString(raw).getAsJsonObject();
    }
}
