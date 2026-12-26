package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.VoxelCClientRuntime;
import dev.voxelc.adapter.render.ShaderPipelineManager;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.visibility.RenderDebugFilter;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red/Green L0 tests for Deliverable 2: - Trap A: frozen-bookmark {@code goto} defers streaming
 * freeze until anchor chunks arrive when far/cold, while freezing immediately when already loaded
 * nearby. - Trap B: frozen {@link DebugViewMode} switching / steady-frame capture settles on render
 * frames without waiting on frozen terrain queues (no HTTP 504 hang).
 */
final class FrozenBookmarkAndCaptureTest {

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void frozenBookmarkGotoFreezesImmediatelyWhenAlreadyLoadedNearby(@TempDir Path gameDir)
            throws Exception {
        try (VoxelCClientRuntime runtime =
                        VoxelCClientRuntime.createForTesting(
                                ConfigTable.defaults(),
                                fakeGraphicsPort(),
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
                                new StubAuthority(10.0, 100.0, 10.0))) {

            // Save a frozen bookmark right next to current position (within 32m)
            controller
                    .freeCamController()
                    .state()
                    .enable(10.0, 100.0, 10.0, 12.0, 102.0, 12.0, 0f, 0f);
            runtime.controller().streamingFreezeState().freeze(10.0, 100.0, 10.0, 1L);
            controller.saveBookmarkWithPlayerPose(
                    "near_frozen", 10.0, 100.0, 10.0, 0f, 0f, 1.62, "minecraft:air");
            runtime.controller().streamingFreezeState().unfreeze(2L);
            controller.freeCamController().disable();

            // Simulate nearby chunks already resident and zero pending at (10, 100, 10)
            controller
                    .puppetController()
                    .applyPoseLock(PoseLockState.PoseSpec.simple(10.0, 100.0, 10.0, 0f, 0f));
            String msg =
                    controller
                            .gotoBookmarkAsync(
                                    "near_frozen", () -> true, () -> 0, () -> 128, 10L, 500L)
                            .get(1, TimeUnit.SECONDS);
            assertTrue(msg.startsWith("Locked pose to bookmark 'near_frozen'"), msg);
            assertTrue(
                    runtime.controller().streamingFreezeState().isFrozen(),
                    "Already-loaded nearby frozen bookmark must freeze immediately without waiting");
            assertTrue(controller.freeCamController().isActive());
        }
    }

    @Test
    void frozenBookmarkGotoWaitsForChunksBeforeFreezingWhenFarOrCold(@TempDir Path gameDir)
            throws Exception {
        AtomicInteger resident = new AtomicInteger(0);
        AtomicInteger pending = new AtomicInteger(256);
        try (VoxelCClientRuntime runtime =
                        VoxelCClientRuntime.createForTesting(
                                ConfigTable.defaults(),
                                fakeGraphicsPort(),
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
                                new StubAuthority(0.0, 100.0, 0.0))) {

            // Save a frozen bookmark far away at (2400, 140, 2400)
            runtime.controller().streamingFreezeState().freeze(2400.0, 140.0, 2400.0, 1L);
            controller
                    .freeCamController()
                    .state()
                    .enable(2400.0, 140.0, 2400.0, 2410.0, 145.0, 2410.0, 45f, 10f);
            controller.saveBookmarkWithPlayerPose(
                    "far_frozen", 2400.0, 140.0, 2400.0, 45f, 10f, 1.62, "minecraft:air");
            runtime.controller().streamingFreezeState().unfreeze(2L);
            controller.freeCamController().disable();

            CompletableFuture<String> gotoFuture =
                    controller.gotoBookmarkAsync(
                            "far_frozen",
                            () -> true,
                            () -> pending.get(),
                            () -> resident.get(),
                            10L,
                            2_000L);

            // While resident == 0 or pending > 0, streaming MUST remain unfrozen so chunks can
            // load!
            Thread.sleep(40L);
            assertFalse(
                    gotoFuture.isDone(),
                    "goto must wait for far/cold anchor chunks before freezing");
            assertFalse(
                    runtime.controller().streamingFreezeState().isFrozen(),
                    "Streaming must NOT freeze while anchor chunks have not arrived");

            // Now chunks arrive and drain
            resident.set(240);
            pending.set(0);
            String msg = gotoFuture.get(2, TimeUnit.SECONDS);
            assertTrue(msg.startsWith("Locked pose to bookmark 'far_frozen'"), msg);
            assertTrue(
                    runtime.controller().streamingFreezeState().isFrozen(),
                    "Streaming must freeze once anchor chunks arrive");
            assertTrue(controller.freeCamController().isActive());
            assertEquals(RenderDebugFilter.ALL, runtime.controller().renderDebugFilter());
        }
    }

    @Test
    void frozenDebugViewSwitchSettlesOnRenderFramesWithoutWaitingOnPendingTerrain(
            @TempDir Path tempDir) throws Exception {
        try (VoxelCClientRuntime runtime =
                VoxelCClientRuntime.createForTesting(
                        ConfigTable.defaults(),
                        fakeGraphicsPort(),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            SteadyFrameCoordinator steady = new SteadyFrameCoordinator();
            VvlErrorTracker vvl = new VvlErrorTracker(null);
            ClientDebugViewExporter exporter =
                    new ClientDebugViewExporter(
                            runtime.controller(),
                            steady,
                            new CaptureDirectoryManager(tempDir),
                            vvl,
                            () -> null);

            runtime.controller().setViewMode(DebugViewMode.SHADED);
            runtime.controller().streamingFreezeState().freeze(0.0, 100.0, 0.0, 1L);

            AtomicBoolean switched = new AtomicBoolean(false);
            CompletableFuture<Void> settleFuture =
                    exporter.switchModeAndSettleAsync(
                            DebugViewMode.GEOMETRY_LOD,
                            r -> {
                                r.run();
                                switched.set(true);
                            });

            assertTrue(switched.get());
            assertEquals(DebugViewMode.GEOMETRY_LOD, runtime.controller().viewMode());
            assertFalse(settleFuture.isDone());

            // Simulate 2 completed render frames while terrainPendingCount is still huge (frozen!)
            steady.onWorldFrameCompleted(
                    new SteadyFrameCoordinator.FrameConvergenceSample(
                            10L,
                            true,
                            null,
                            false,
                            ShaderPipelineManager.PipelineState.READY,
                            false,
                            22_415,
                            42,
                            true));
            assertFalse(settleFuture.isDone());

            steady.onWorldFrameCompleted(
                    new SteadyFrameCoordinator.FrameConvergenceSample(
                            11L,
                            true,
                            null,
                            false,
                            ShaderPipelineManager.PipelineState.READY,
                            false,
                            22_415,
                            42,
                            true));
            settleFuture.get(1, TimeUnit.SECONDS);
            assertTrue(settleFuture.isDone());
        }
    }

    private static HostGraphicsPort fakeGraphicsPort() {
        return new HostGraphicsPort() {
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
    }

    private static final class StubAuthority
            implements WorldPuppetController.WorldAuthorityAdapter {
        private double x;
        private double y;
        private double z;

        private StubAuthority(double x, double y, double z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public boolean hasSingleplayerServer() {
            return true;
        }

        @Override
        public UndoSnapshotJournal.PlayerSnapshot capturePlayerSnapshot() {
            return new UndoSnapshotJournal.PlayerSnapshot(
                    x,
                    y,
                    z,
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
                int bx, int by, int bz, boolean f) {
            return new UndoSnapshotJournal.BlockSnapshot(bx, by, bz, "minecraft:air", null, f);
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
                String dimension, double tx, double ty, double tz, float yaw, float pitch) {
            this.x = tx;
            this.y = ty;
            this.z = tz;
        }

        @Override
        public void applyWorldTimeWeatherAndFreeze(
                Long timeOfDay, String weather, Boolean freeze) {}

        @Override
        public void executeLevel4Command(String command) {}

        @Override
        public void setBlockAuthoritative(
                int bx, int by, int bz, String spec, boolean updateNeighbors) {}

        @Override
        public void setInventorySlotAuthoritative(int slot, String itemSpec) {}

        @Override
        public void setSelectedHotbarSlot(int slot) {}

        @Override
        public UUID spawnEntityAuthoritative(
                String entityId, double ex, double ey, double ez, boolean noAi) {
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
                public void clearFluidBlock(int bx, int by, int bz) {}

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
