package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.render.ShaderPipelineManager;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for Phase 3.5 Task 3 Multi-Scenario Matrix covering 8 standard presets,
 * cross-dimension teleport, biome override, fluid immersion pocket + rollback ordering, status
 * effects, dayTime restore, transient ReceivingLevelScreen handling, and BookmarkStore round-trip.
 */
final class MultiScenarioAndRollbackTest {

    @Test
    void catalogProvidesAllEightCanonicalScenarios() {
        List<String> ids = ScenarioPresetCatalog.listIds();
        assertEquals(8, ids.size());
        assertTrue(
                ids.containsAll(
                        List.of(
                                "overworld_noon",
                                "overworld_sunset_rain",
                                "overworld_midnight_thunder",
                                "underwater_ocean",
                                "swamp_tint",
                                "snowy_taiga",
                                "nether_fog",
                                "end_sky")));

        ScenarioPresetCatalog.ScenarioPreset underwater =
                ScenarioPresetCatalog.get("underwater_ocean").orElseThrow();
        assertEquals("water", underwater.pose().immersion());
        assertEquals("minecraft:warm_ocean", underwater.pose().biome());
        assertTrue(underwater.pose().isUnderwaterImmersion());

        ScenarioPresetCatalog.ScenarioPreset nether =
                ScenarioPresetCatalog.get("nether_fog").orElseThrow();
        assertEquals("minecraft:the_nether", nether.pose().dimension());

        ScenarioPresetCatalog.ScenarioPreset end =
                ScenarioPresetCatalog.get("end_sky").orElseThrow();
        assertEquals("minecraft:the_end", end.pose().dimension());
    }

    @Test
    void appliesDimensionBiomeImmersionEffectsAndRollsBackLosslessly() {
        RecordingScenarioAuthority authority = new RecordingScenarioAuthority();
        WorldPuppetController puppet = new WorldPuppetController(authority);

        PoseLockState.PoseSpec scenarioPose =
                new PoseLockState.PoseSpec(
                        10.5,
                        65.0,
                        -4.5,
                        45.0f,
                        -10.0f,
                        70,
                        "FIRST_PERSON",
                        18_000L,
                        "thunder",
                        true,
                        0.0f,
                        "minecraft:the_nether",
                        "minecraft:warm_ocean",
                        "water",
                        List.of("minecraft:night_vision", "minecraft:conduit_power"));

        WorldPuppetController.ActionOutcome res = puppet.applyPoseLock(scenarioPose);
        assertTrue(res.ok(), res.message());
        assertTrue(puppet.poseLockState().isUnderwaterLocked());
        assertTrue(authority.events.contains("teleport:minecraft:the_nether:10.5,65.0,-4.5"));
        assertTrue(authority.events.contains("biome:minecraft:warm_ocean"));
        assertTrue(authority.events.contains("weather:18000:thunder:true"));
        assertTrue(
                authority.events.contains(
                        "effects:[minecraft:night_vision, minecraft:conduit_power]"));
        assertTrue(
                authority.placedWaterBlocks > 0,
                "Underwater immersion must place controlled non-spreading water pocket");

        WorldPuppetController.RollbackOutcome rb = puppet.rollbackAll();
        assertTrue(rb.ok(), rb.error());
        assertFalse(puppet.poseLockState().isLocked());
        assertTrue(rb.summary().restoredBlocks() > 0);
        assertEquals(1, rb.summary().restoredBiomes());
        assertTrue(rb.summary().restoredStatusEffects());
        assertTrue(rb.summary().restoredPlayer());
        assertTrue(rb.summary().restoredWorldEnv());

        // Verify fluid blocks cleared before solid blocks, original dimension & dayTime restored
        int firstFluidClear = authority.events.indexOf("clearFluid");
        int firstBlockRestore = authority.events.indexOf("restoreBlock");
        assertTrue(
                firstFluidClear >= 0 && firstBlockRestore > firstFluidClear,
                "Fluid immersion pocket must be cleared before restoring original blocks");
        assertTrue(authority.events.contains("restorePlayer:minecraft:overworld"));
        assertTrue(authority.events.contains("restoreBiome:minecraft:plains"));
        assertTrue(authority.events.contains("restoreEnv:dayTime=2400"));
        assertTrue(authority.events.contains("restoreEffects:[minecraft:speed]"));

        // Second rollback is strictly idempotent
        WorldPuppetController.RollbackOutcome rb2 = puppet.rollbackAll();
        assertTrue(rb2.ok());
        assertEquals(0, rb2.summary().restoredBlocks());
        assertEquals(0, rb2.summary().restoredBiomes());
    }

    @Test
    void switchingFromUnderwaterScenarioToSwampTintClearsFluidPocketAndEffectsImmediately() {
        RecordingScenarioAuthority authority = new RecordingScenarioAuthority();
        WorldPuppetController puppet = new WorldPuppetController(authority);

        ScenarioPresetCatalog.ScenarioPreset underwater =
                ScenarioPresetCatalog.get("underwater_ocean").orElseThrow();
        ScenarioPresetCatalog.ScenarioPreset swamp =
                ScenarioPresetCatalog.get("swamp_tint").orElseThrow();

        assertTrue(puppet.applyScenario(underwater).ok());
        assertTrue(puppet.poseLockState().isUnderwaterLocked());
        assertEquals(27, authority.placedWaterBlocks);
        assertFalse(
                authority.events.contains("clearFluid"),
                "Fluid pocket should remain active during underwater_ocean");

        // Switch directly to swamp_tint WITHOUT calling rollbackAll() first
        assertTrue(puppet.applyScenario(swamp).ok());
        assertFalse(
                puppet.poseLockState().isUnderwaterLocked(),
                "Pose lock must no longer report underwater after switching to swamp_tint");
        assertTrue(
                authority.events.contains("clearFluid"),
                "Switching away from underwater_ocean must immediately clear the temporary water pocket");
        assertTrue(
                authority.events.contains("restoreBlock"),
                "Switching away from underwater_ocean must immediately restore pre-water blocks");
        assertTrue(
                authority.events.contains("effects:[minecraft:speed]"),
                "Switching to a scenario without statusEffects must restore pre-session status effects");
        assertTrue(authority.events.contains("biome:minecraft:swamp"));
    }

    @Test
    void applyScenarioUsesSafeOpenVantageResolverAndCrossDimensionBlockRestore() {
        RecordingScenarioAuthority authority = new RecordingScenarioAuthority();
        authority.safeNetherVantage =
                new PoseLockState.PoseSpec(
                        12.5,
                        66.0,
                        -8.5,
                        -90.0f,
                        0.0f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "clear",
                        true,
                        0.0f,
                        "minecraft:the_nether",
                        "minecraft:nether_wastes",
                        "none",
                        List.of());
        WorldPuppetController puppet = new WorldPuppetController(authority);

        ScenarioPresetCatalog.ScenarioPreset underwater =
                ScenarioPresetCatalog.get("underwater_ocean").orElseThrow();
        ScenarioPresetCatalog.ScenarioPreset nether =
                ScenarioPresetCatalog.get("nether_fog").orElseThrow();

        assertTrue(puppet.applyScenario(underwater).ok());
        assertTrue(puppet.applyScenario(nether).ok());
        assertTrue(
                authority.events.contains("teleport:minecraft:the_nether:12.5,66.0,-8.5"),
                "nether_fog must teleport to safe open-air cavern vantage instead of hardcoded solid rock");
        assertTrue(
                authority.clearedFluidDimensions.contains("minecraft:overworld"),
                "Immersion fluid clear must target the exact dimension where water was placed");
    }

    @Test
    void steadyFrameCoordinatorWaitsOutTransientReceivingLevelScreenDuringDimensionSwitch() {
        SteadyFrameCoordinator coord = new SteadyFrameCoordinator();
        CompletableFuture<SteadyFrameCoordinator.SteadyFrameOutcome> future =
                coord.awaitSteadyFrame(2, false);

        // Transient ReceivingLevelScreen during dimension change must NOT fail the waiter
        coord.onClientStateCheck(
                true, "net.minecraft.client.gui.screens.ReceivingLevelScreen", false);
        assertFalse(
                future.isDone(),
                "ReceivingLevelScreen is transient and must not fail steady-frame wait");

        // Once world finishes loading and 2 steady frames pass, future completes cleanly
        coord.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        10L,
                        true,
                        null,
                        false,
                        ShaderPipelineManager.PipelineState.READY,
                        false,
                        0,
                        0,
                        false));
        assertFalse(future.isDone());
        coord.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        11L,
                        true,
                        null,
                        false,
                        ShaderPipelineManager.PipelineState.READY,
                        false,
                        0,
                        0,
                        false));
        assertTrue(future.isDone());
        assertTrue(future.join().ok());
        assertEquals(11L, future.join().convergedFrameIndex());
    }

    @Test
    void bookmarkStoreRoundTripsExtendedScenarioFields(@TempDir Path gameDir) {
        BookmarkStore store = new BookmarkStore(gameDir);
        PoseLockState.PoseSpec pose =
                new PoseLockState.PoseSpec(
                        1.0,
                        70.0,
                        2.0,
                        90.0f,
                        15.0f,
                        75,
                        "FIRST_PERSON",
                        12_500L,
                        "rain",
                        true,
                        3.5f,
                        "minecraft:the_end",
                        "minecraft:cherry_grove",
                        "lava",
                        List.of("minecraft:night_vision"));
        store.put(
                new BookmarkStore.SceneBookmark(
                        "end_lava_test", "Extended scenario", pose, "minecraft:torch"));

        BookmarkStore reloaded = new BookmarkStore(gameDir);
        BookmarkStore.SceneBookmark loaded = reloaded.get("end_lava_test").orElse(null);
        assertNotNull(loaded);
        assertEquals("minecraft:the_end", loaded.pose().dimension());
        assertEquals("minecraft:cherry_grove", loaded.pose().biome());
        assertEquals("lava", loaded.pose().immersion());
        assertEquals(List.of("minecraft:night_vision"), loaded.pose().statusEffects());
    }

    @Test
    void biomeFillTileSlabNeverExceedsMinecraft32768QuantizedBlockLimit() {
        // Worst-case 4-block quantization expansion adds +4 to each span
        int worstQuantizedX = MinecraftScenarioHelper.BIOME_TILE_XZ + 4;
        int worstQuantizedY = MinecraftScenarioHelper.BIOME_TILE_Y + 4;
        int worstQuantizedZ = MinecraftScenarioHelper.BIOME_TILE_XZ + 4;
        long worstVolume = (long) worstQuantizedX * worstQuantizedY * worstQuantizedZ;
        assertTrue(
                worstVolume <= 32_768L,
                "Each FillBiomeCommand tile must stay strictly within MC 32,768 block limit, got "
                        + worstVolume);
    }

    private static final class RecordingScenarioAuthority
            implements WorldPuppetController.WorldAuthorityAdapter {
        final List<String> events = new ArrayList<>();
        final List<String> clearedFluidDimensions = new ArrayList<>();
        int placedWaterBlocks;
        String currentDimension = "minecraft:overworld";
        PoseLockState.PoseSpec safeNetherVantage;

        @Override
        public boolean hasSingleplayerServer() {
            return true;
        }

        @Override
        public UndoSnapshotJournal.PlayerSnapshot capturePlayerSnapshot() {
            return new UndoSnapshotJournal.PlayerSnapshot(
                    0.0,
                    64.0,
                    0.0,
                    0.0f,
                    0.0f,
                    "CREATIVE",
                    true,
                    true,
                    true,
                    0,
                    "FIRST_PERSON",
                    70,
                    true,
                    1.0,
                    "minecraft:overworld");
        }

        @Override
        public UndoSnapshotJournal.WorldEnvSnapshot captureWorldEnvSnapshot() {
            return new UndoSnapshotJournal.WorldEnvSnapshot(
                    2_400L, false, false, 1000, 0, 0, true, true, true, false);
        }

        @Override
        public UndoSnapshotJournal.BlockSnapshot captureBlockSnapshot(
                int x, int y, int z, boolean willBeFluid) {
            return new UndoSnapshotJournal.BlockSnapshot(
                    x, y, z, "minecraft:air", null, willBeFluid);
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
            if (dimension != null && !dimension.isBlank()) {
                currentDimension = dimension;
            }
            events.add(
                    "teleport:"
                            + (dimension != null ? dimension : "current")
                            + ":"
                            + x
                            + ","
                            + y
                            + ","
                            + z);
        }

        @Override
        public PoseLockState.PoseSpec resolveScenarioPose(
                PoseLockState.PoseSpec presetPose,
                UndoSnapshotJournal.PlayerSnapshot originalPlayer) {
            if ("minecraft:the_nether".equals(presetPose.dimension())
                    && safeNetherVantage != null) {
                return safeNetherVantage;
            }
            return presetPose;
        }

        @Override
        public void applyWorldTimeWeatherAndFreeze(Long timeOfDay, String weather, Boolean freeze) {
            events.add("weather:" + timeOfDay + ":" + weather + ":" + freeze);
        }

        @Override
        public void executeLevel4Command(String command) {
            events.add("cmd:" + command);
        }

        @Override
        public void setBlockAuthoritative(
                int x, int y, int z, String blockStateSpec, boolean updateNeighbors) {
            if (blockStateSpec.contains("water") && !updateNeighbors) {
                placedWaterBlocks++;
            }
        }

        @Override
        public String captureBiomeAt(int x, int y, int z) {
            return "minecraft:plains";
        }

        @Override
        public String activeDimensionId() {
            return currentDimension;
        }

        @Override
        public void applyBiomeOverride(
                int minX, int minY, int minZ, int maxX, int maxY, int maxZ, String biomeId) {
            events.add("biome:" + biomeId);
        }

        @Override
        public List<String> captureStatusEffects() {
            return List.of("minecraft:speed");
        }

        @Override
        public void applyStatusEffects(List<String> effectIds) {
            events.add("effects:" + effectIds);
        }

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
                public void clearFluidBlock(String dimension, int x, int y, int z) {
                    clearedFluidDimensions.add(dimension);
                    clearFluidBlock(x, y, z);
                }

                @Override
                public void clearFluidBlock(int x, int y, int z) {
                    events.add("clearFluid");
                }

                @Override
                public void restoreBlock(UndoSnapshotJournal.BlockSnapshot snapshot) {
                    events.add("restoreBlock");
                }

                @Override
                public void removeSpawnedEntity(UUID entityUuid) {}

                @Override
                public void restoreInventorySlot(int slot, String itemSpec) {}

                @Override
                public void restorePlayer(UndoSnapshotJournal.PlayerSnapshot p) {
                    events.add("restorePlayer:" + p.dimension());
                }

                @Override
                public void restoreWorldEnv(UndoSnapshotJournal.WorldEnvSnapshot env) {
                    events.add("restoreEnv:dayTime=" + env.dayTime());
                }

                @Override
                public void restoreConfigOverrides(Map<String, Object> originals) {}

                @Override
                public void unforceChunk(int chunkX, int chunkZ) {}

                @Override
                public void restoreBiome(UndoSnapshotJournal.BiomeSnapshot biome) {
                    events.add("restoreBiome:" + biome.originalBiomeId());
                }

                @Override
                public void restoreStatusEffects(List<String> originalEffects) {
                    events.add("restoreEffects:" + originalEffects);
                }
            };
        }
    }
}
