package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests verifying {@code /api/control/freeze}, {@code /api/control/freecam}, and {@code
 * /api/control/render-filter} dispatching, validation, and FreeCam/Freeze coordination.
 */
class ControlRoutesAndFreeCamTest {

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void controlFreezeFreecamAndRenderFilterValidatePayloadsAndMutateState(@TempDir Path gameDir)
            throws Exception {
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
                        return Set.of();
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
                                System::nanoTime);
                ClientAutomationController controller =
                        new ClientAutomationController(
                                AutomationBootConfig.fromProperties(new Properties()),
                                gameDir,
                                runtime.controller(),
                                new TerrainCoordinator(runtime.config()),
                                runtime.framePipeline().shaderPipelineManager(),
                                runtime.framePipeline(),
                                runtime.hostClientPort())) {

            // 1. Freeze + FreeCam
            JsonObject freezeRes =
                    exec(
                            controller,
                            AutomationHostBridge.ACTION_CONTROL_FREEZE,
                            "{\"frozen\":true,\"withFreecam\":true,\"x\":12.5,\"y\":70.0,\"z\":-30.0}");
            assertTrue(freezeRes.get("ok").getAsBoolean());
            assertTrue(freezeRes.get("frozen").getAsBoolean());
            assertTrue(runtime.controller().streamingFreezeState().isFrozen());
            assertTrue(controller.freeCamController().isActive());
            assertEquals(12.5, controller.freeCamController().state().x(), 1e-6);

            // 2. Teleport FreeCam + speed clamp + returnToOrigin
            JsonObject camMove =
                    exec(
                            controller,
                            AutomationHostBridge.ACTION_CONTROL_FREECAM,
                            "{\"x\":250.0,\"y\":120.0,\"z\":-400.0,\"yaw\":90.0,\"pitch\":35.0,\"speed\":128.0}");
            assertTrue(camMove.get("ok").getAsBoolean());
            assertTrue(camMove.get("enabled").getAsBoolean());
            assertEquals(250.0, camMove.get("x").getAsDouble(), 1e-6);
            assertEquals(128.0, camMove.get("speed").getAsDouble(), 1e-6);

            JsonObject returned =
                    exec(
                            controller,
                            AutomationHostBridge.ACTION_CONTROL_FREECAM,
                            "{\"returnToOrigin\":true}");
            assertEquals(12.5, returned.get("x").getAsDouble(), 1e-6);

            // 3. Render-filter presets, sub-filters, and validation
            JsonObject pairRes =
                    exec(
                            controller,
                            AutomationHostBridge.ACTION_CONTROL_RENDER_FILTER,
                            "{\"preset\":\"L1|L2\",\"allowLod1Fine1m\":false,\"allowStream1General\":false}");
            assertTrue(pairRes.get("ok").getAsBoolean());
            assertEquals(0b00110, pairRes.get("lodMask5").getAsInt());
            assertFalse(pairRes.get("allowLod1Fine1m").getAsBoolean());
            assertFalse(pairRes.get("allowStream1General").getAsBoolean());
            assertEquals(
                    new RenderDebugFilter(0b00110, false, true, true, false),
                    runtime.controller().renderDebugFilter());

            JsonObject resetRes =
                    exec(
                            controller,
                            AutomationHostBridge.ACTION_CONTROL_RENDER_FILTER,
                            "{\"reset\":true}");
            assertTrue(resetRes.get("isAll").getAsBoolean());
            assertEquals(RenderDebugFilter.ALL, runtime.controller().renderDebugFilter());

            // Invalid mask rejected cleanly
            JsonObject badMask =
                    exec(
                            controller,
                            AutomationHostBridge.ACTION_CONTROL_RENDER_FILTER,
                            "{\"lodMask5\":99}");
            assertFalse(badMask.get("ok").getAsBoolean());
            assertEquals("INVALID_REQUEST", badMask.get("errorCode").getAsString());
            assertTrue(badMask.get("error").getAsString().contains("lodMask5"));

            // Unfreeze
            JsonObject unfreezeRes =
                    exec(
                            controller,
                            AutomationHostBridge.ACTION_CONTROL_FREEZE,
                            "{\"frozen\":false,\"withFreecam\":true}");
            assertTrue(unfreezeRes.get("ok").getAsBoolean());
            assertFalse(unfreezeRes.get("frozen").getAsBoolean());
            assertFalse(controller.freeCamController().isActive());

            // 4. Live 4-layer inspect routes (column, lod-map, xray-latest) without crashing in
            // headless test runtime
            JsonObject colRes =
                    exec(
                            controller,
                            AutomationHostBridge.ACTION_INSPECT_COLUMN,
                            "{\"cx\":2,\"cz\":-3}");
            assertTrue(colRes.get("ok").getAsBoolean());
            assertEquals(2, colRes.get("cx").getAsInt());
            assertEquals(-3, colRes.get("cz").getAsInt());
            assertTrue(colRes.has("quadtreePath"));
            assertTrue(colRes.has("verticalStack"));

            JsonObject mapRes =
                    exec(
                            controller,
                            AutomationHostBridge.ACTION_INSPECT_LOD_MAP,
                            "{\"centerCx\":0,\"centerCz\":0,\"radius\":2}");
            assertTrue(mapRes.get("ok").getAsBoolean());
            assertEquals(25, mapRes.getAsJsonArray("columns").size());

            JsonObject latestRes =
                    exec(controller, AutomationHostBridge.ACTION_INSPECT_XRAY_LATEST, "{}");
            assertTrue(latestRes.get("ok").getAsBoolean());
            assertFalse(latestRes.get("hasLatest").getAsBoolean());
        }
    }

    private static JsonObject exec(
            ClientAutomationController controller, String action, String body) throws Exception {
        String raw = controller.executeAsync(action, body, 2_000L).get(2, TimeUnit.SECONDS);
        return JsonParser.parseString(raw).getAsJsonObject();
    }

    @Test
    void bookmarkSaveAndGotoRestoresPlayerAnchorFreezeFreeCamFilterAndHandSuppression(
            @TempDir Path gameDir) throws Exception {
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
                        return Set.of();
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
        RecordingAuthority authority = new RecordingAuthority();
        try (VoxelCClientRuntime runtime =
                        VoxelCClientRuntime.createForTesting(
                                ConfigTable.defaults(),
                                fakeGraphics,
                                StubShaderCompilerBackend::new,
                                System::nanoTime);
                ClientAutomationController controller =
                        new ClientAutomationController(
                                AutomationBootConfig.fromProperties(new Properties()),
                                gameDir,
                                runtime.controller(),
                                new TerrainCoordinator(runtime.config()),
                                runtime.framePipeline().shaderPipelineManager(),
                                runtime.framePipeline(),
                                runtime.hostClientPort(),
                                authority)) {

            DebugAutomationMixinBridge.bind(controller);
            assertFalse(DebugAutomationMixinBridge.shouldSuppressFirstPersonHand());

            // 1. Engage Freeze + FreeCam anchored at (0.5, 118.0, 0.5), fly FreeCam into void
            // Y=-235.4,
            //    and set render filter to L2|L3 without Stream 1.
            exec(
                    controller,
                    AutomationHostBridge.ACTION_CONTROL_FREEZE,
                    "{\"frozen\":true,\"withFreecam\":true,\"x\":0.5,\"y\":118.0,\"z\":0.5}");
            exec(
                    controller,
                    AutomationHostBridge.ACTION_CONTROL_FREECAM,
                    "{\"x\":448.1,\"y\":-235.4,\"z\":66.1,\"yaw\":-120.5,\"pitch\":-45.1,\"speed\":96.0}");
            exec(
                    controller,
                    AutomationHostBridge.ACTION_CONTROL_RENDER_FILTER,
                    "{\"preset\":\"L2|L3\",\"allowStream1General\":false}");
            assertTrue(DebugAutomationMixinBridge.shouldSuppressFirstPersonHand());

            String saveMsg =
                    controller.saveBookmarkWithPlayerPose(
                            "void_freecam", 0.5, 118.0, 0.5, 15.0f, 5.0f, 1.62, "minecraft:air");
            assertTrue(saveMsg.contains("[Frozen]") && saveMsg.contains("[FreeCam]"), saveMsg);

            // 2. Scramble active state (different freeze origin, FreeCam off, ALL filter) then goto
            // bookmark.
            exec(
                    controller,
                    AutomationHostBridge.ACTION_CONTROL_FREEZE,
                    "{\"frozen\":false,\"withFreecam\":true}");
            exec(
                    controller,
                    AutomationHostBridge.ACTION_CONTROL_FREEZE,
                    "{\"frozen\":true,\"withFreecam\":false,\"x\":999.0,\"y\":200.0,\"z\":999.0}");
            exec(controller, AutomationHostBridge.ACTION_CONTROL_RENDER_FILTER, "{\"reset\":true}");
            assertFalse(DebugAutomationMixinBridge.shouldSuppressFirstPersonHand());

            authority.teleportedYs.clear();
            String gotoMsg = controller.gotoBookmark("void_freecam");
            assertTrue(gotoMsg.startsWith("Locked pose to bookmark 'void_freecam'"), gotoMsg);

            // Player MUST be teleported strictly to safe anchor Y=118.0, NEVER Y=-235.4 void!
            assertEquals(List.of(118.0), authority.teleportedYs);
            assertTrue(runtime.controller().streamingFreezeState().isFrozen());
            assertEquals(0.5, runtime.controller().streamingFreezeState().originX(), 1e-6);
            assertEquals(118.0, runtime.controller().streamingFreezeState().originY(), 1e-6);
            assertEquals(0.5, runtime.controller().streamingFreezeState().originZ(), 1e-6);
            assertTrue(controller.freeCamController().isActive());
            assertEquals(448.1, controller.freeCamController().state().x(), 1e-6);
            assertEquals(-235.4, controller.freeCamController().state().y(), 1e-6);
            assertEquals(66.1, controller.freeCamController().state().z(), 1e-6);
            assertEquals(96.0, controller.freeCamController().state().speed(), 1e-6);
            assertEquals(
                    new RenderDebugFilter(0b01100, true, true, true, false),
                    runtime.controller().renderDebugFilter());
            assertTrue(DebugAutomationMixinBridge.shouldSuppressFirstPersonHand());

            // 3. Goto a legacy bookmark without inspectionState -> disables FreeCam, unfreezes,
            // resets filter.
            controller
                    .bookmarkStore()
                    .put(
                            new BookmarkStore.SceneBookmark(
                                    "legacy_hill",
                                    "Legacy",
                                    PoseLockState.PoseSpec.simple(10.0, 90.0, -20.0, 0.0f, 0.0f),
                                    ""));
            String legacyMsg = controller.gotoBookmark("legacy_hill");
            assertTrue(legacyMsg.startsWith("Locked pose to bookmark 'legacy_hill'"), legacyMsg);
            assertFalse(controller.freeCamController().isActive());
            assertFalse(runtime.controller().streamingFreezeState().isFrozen());
            assertEquals(RenderDebugFilter.ALL, runtime.controller().renderDebugFilter());
            assertFalse(DebugAutomationMixinBridge.shouldSuppressFirstPersonHand());
            assertEquals(List.of(118.0, 90.0), authority.teleportedYs);

            DebugAutomationMixinBridge.unbind(controller);
        }
    }

    private static final class RecordingAuthority
            implements WorldPuppetController.WorldAuthorityAdapter {
        final List<Double> teleportedYs = new ArrayList<>();

        @Override
        public boolean hasSingleplayerServer() {
            return true;
        }

        @Override
        public UndoSnapshotJournal.PlayerSnapshot capturePlayerSnapshot() {
            return new UndoSnapshotJournal.PlayerSnapshot(
                    0.5,
                    118.0,
                    0.5,
                    0.0f,
                    0.0f,
                    "CREATIVE",
                    true,
                    false,
                    true,
                    0,
                    "FIRST_PERSON",
                    70,
                    true,
                    1.0);
        }

        @Override
        public UndoSnapshotJournal.WorldEnvSnapshot captureWorldEnvSnapshot() {
            return new UndoSnapshotJournal.WorldEnvSnapshot(
                    6000L, false, false, 0, 0, 0, false, false, false, true);
        }

        @Override
        public UndoSnapshotJournal.BlockSnapshot captureBlockSnapshot(
                int x, int y, int z, boolean f) {
            return new UndoSnapshotJournal.BlockSnapshot(x, y, z, "minecraft:air", null, f);
        }

        @Override
        public String captureInventorySlot(int slot) {
            return "minecraft:air";
        }

        @Override
        public int selectedHotbarSlot() {
            return 0;
        }

        @Override
        public void applyClientPoseLock(PoseLockState.PoseSpec pose) {}

        @Override
        public void teleportPlayerAuthoritative(
                String dimension, double x, double y, double z, float yaw, float pitch) {
            teleportedYs.add(y);
        }

        @Override
        public void applyWorldTimeWeatherAndFreeze(
                Long timeOfDay, String weather, Boolean freeze) {}

        @Override
        public void executeLevel4Command(String command) {}

        @Override
        public void setBlockAuthoritative(
                int x, int y, int z, String spec, boolean updateNeighbors) {}

        @Override
        public void setInventorySlotAuthoritative(int slot, String itemSpec) {}

        @Override
        public void setSelectedHotbarSlot(int slot) {}

        @Override
        public UUID spawnEntityAuthoritative(
                String entityId, double x, double y, double z, boolean noAi) {
            return UUID.randomUUID();
        }

        @Override
        public boolean attackEntityAuthoritative(String entityIdOrUuid) {
            return false;
        }

        @Override
        public void setChunkForced(int chunkX, int chunkZ, boolean forced) {}

        @Override
        public UndoSnapshotJournal.RollbackApplier rollbackApplier() {
            return new UndoSnapshotJournal.RollbackApplier() {
                @Override
                public void clearFluidBlock(int x, int y, int z) {}

                @Override
                public void restoreBlock(UndoSnapshotJournal.BlockSnapshot snapshot) {}

                @Override
                public void removeSpawnedEntity(UUID entityUuid) {}

                @Override
                public void restoreInventorySlot(int slot, String itemSpec) {}

                @Override
                public void restorePlayer(UndoSnapshotJournal.PlayerSnapshot player) {}

                @Override
                public void restoreWorldEnv(UndoSnapshotJournal.WorldEnvSnapshot env) {}

                @Override
                public void restoreConfigOverrides(Map<String, Object> originals) {}

                @Override
                public void unforceChunk(int chunkX, int chunkZ) {}
            };
        }
    }
}
