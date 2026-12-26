package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RenderTestbenchBlueprintTest {

    @Test
    void buildsFiveNonOverlappingStationsWithDarkroomCeilingFrozenFluidsAndPresetBookmarks() {
        RenderTestbenchBuilder.Blueprint blueprint =
                RenderTestbenchBuilder.createDefaultBlueprint();

        assertEquals(
                5,
                blueprint.stations().size(),
                "Blueprint must contain exactly 5 deterministic stations");
        List<String> bookmarkIds =
                blueprint.stations().stream()
                        .map(RenderTestbenchBuilder.StationSpec::bookmarkId)
                        .toList();
        assertEquals(
                List.of(
                        "bench_stream0_ao_light",
                        "bench_stream1_cutout_lod",
                        "bench_translucent_layers",
                        "bench_hiz_occlusion",
                        "bench_stream2_dynamic_hand"),
                bookmarkIds);

        // Verify zero bounding-box overlaps across the 5 stations
        List<RenderTestbenchBuilder.StationSpec> stations = blueprint.stations();
        for (int i = 0; i < stations.size(); i++) {
            for (int j = i + 1; j < stations.size(); j++) {
                assertFalse(
                        stations.get(i).bounds().intersects(stations.get(j).bounds()),
                        "Stations must not overlap: "
                                + stations.get(i).bookmarkId()
                                + " vs "
                                + stations.get(j).bookmarkId());
            }
        }

        // Station 1 must include an enclosed darkroom ceiling covering the light ramp interior
        RenderTestbenchBuilder.StationSpec s1 = stations.get(0);
        boolean hasCeiling =
                s1.blocks().stream().anyMatch(b -> b.dy() >= 5 && b.blockSpec().contains("stone"));
        boolean hasLightSource =
                s1.blocks().stream()
                        .anyMatch(b ->
                                b.blockSpec().contains("glowstone")
                                        || b.blockSpec().contains("sea_lantern")
                                        || b.blockSpec().contains("torch"));
        assertTrue(hasCeiling, "Station 1 must include an enclosed darkroom ceiling");
        assertTrue(
                hasLightSource,
                "Station 1 must include a 0..15 light source inside the darkroom ramp");

        // Station 3 fluids must be marked updateNeighbors=false to prevent escape outside undo box
        RenderTestbenchBuilder.StationSpec s3 = stations.get(2);
        List<RenderTestbenchBuilder.BlockPlacement> fluids =
                s3.blocks().stream().filter(b -> b.blockSpec().contains("water")).toList();
        assertFalse(fluids.isEmpty(), "Station 3 must include water columns");
        assertTrue(
                fluids.stream().noneMatch(RenderTestbenchBuilder.BlockPlacement::updateNeighbors),
                "Station 3 fluids must be placed with updateNeighbors=false (Block.UPDATE_CLIENTS only)");

        // Station 5 must include NoAI entities and held-item equip spec
        RenderTestbenchBuilder.StationSpec s5 = stations.get(4);
        assertFalse(s5.entities().isEmpty());
        assertTrue(s5.entities().stream().allMatch(RenderTestbenchBuilder.EntityPlacement::noAi));
        assertFalse(s5.heldItemSpec().isBlank());
    }

    @Test
    void executesBuildWithForcedChunksTickFreezeBeforeFluidsAndCleanFluidFirstRollback() {
        RecordingAuthority authority = new RecordingAuthority();
        WorldPuppetController puppet = new WorldPuppetController(authority);
        RenderTestbenchBuilder builder = new RenderTestbenchBuilder(puppet);

        RenderTestbenchBuilder.BuildResult result = builder.buildAt(0, -60, 0);
        assertTrue(result.ok());
        assertEquals(5, result.bookmarks().size());
        assertFalse(
                authority.forcedChunks.isEmpty(),
                "Target chunks must be force-loaded before building");
        assertTrue(authority.tickFreezeOrderIdx >= 0, "Tick freeze must be engaged");
        assertTrue(
                authority.firstFluidPlaceOrderIdx > authority.tickFreezeOrderIdx,
                "Tick freeze must be engaged strictly BEFORE placing Station 3 fluids");
        assertTrue(
                puppet.undoJournal().trackedBlockCount() > 50,
                "All testbench placements must be tracked inside UndoSnapshotJournal");

        // Rollback must clear fluids FIRST before restoring surrounding blocks and unforce all
        // chunks
        WorldPuppetController.RollbackOutcome rollback = puppet.rollbackAll();
        assertTrue(rollback.ok());
        assertFalse(authority.rollbackOps.isEmpty());
        int firstFluidClear = authority.rollbackOps.indexOf("clearFluid");
        int firstBlockRestore = authority.rollbackOps.indexOf("restoreBlock");
        assertTrue(
                firstFluidClear >= 0 && firstFluidClear < firstBlockRestore,
                "Rollback must clear fluids strictly before restoring surrounding solid blocks");
        assertTrue(
                authority.forcedChunks.isEmpty(),
                "Rollback must unforce all force-loaded testbench chunks");
        assertTrue(
                authority.spawnedEntities.isEmpty(),
                "Rollback must remove all spawned Station 5 entities");
    }

    private static final class RecordingAuthority
            implements WorldPuppetController.WorldAuthorityAdapter {
        final Set<String> forcedChunks = new HashSet<>();
        final Map<String, String> blocks = new HashMap<>();
        final List<UUID> spawnedEntities = new ArrayList<>();
        final List<String> rollbackOps = new ArrayList<>();
        int eventCounter;
        int tickFreezeOrderIdx = -1;
        int firstFluidPlaceOrderIdx = -1;

        @Override
        public boolean hasSingleplayerServer() {
            return true;
        }

        @Override
        public UndoSnapshotJournal.PlayerSnapshot capturePlayerSnapshot() {
            return new UndoSnapshotJournal.PlayerSnapshot(
                    0,
                    -60,
                    0,
                    0,
                    0,
                    "CREATIVE",
                    true,
                    true,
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
                    6000L, false, false, 1_000_000, 0, 0, false, false, false, false);
        }

        @Override
        public UndoSnapshotJournal.BlockSnapshot captureBlockSnapshot(
                int x, int y, int z, boolean willBeFluid) {
            return new UndoSnapshotJournal.BlockSnapshot(
                    x,
                    y,
                    z,
                    blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air"),
                    null,
                    willBeFluid);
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
                double x, double y, double z, float yaw, float pitch) {}

        @Override
        public void applyWorldTimeWeatherAndFreeze(Long timeOfDay, String weather, Boolean freeze) {
            if (Boolean.TRUE.equals(freeze) && tickFreezeOrderIdx < 0) {
                tickFreezeOrderIdx = eventCounter++;
            }
        }

        @Override
        public void executeLevel4Command(String command) {}

        @Override
        public void setBlockAuthoritative(
                int x, int y, int z, String blockStateSpec, boolean updateNeighbors) {
            int seq = eventCounter++;
            if (blockStateSpec.contains("water") && firstFluidPlaceOrderIdx < 0) {
                firstFluidPlaceOrderIdx = seq;
            }
            blocks.put(x + "," + y + "," + z, blockStateSpec);
        }

        @Override
        public void setInventorySlotAuthoritative(int slot, String itemSpec) {}

        @Override
        public void setSelectedHotbarSlot(int slot) {}

        @Override
        public UUID spawnEntityAuthoritative(
                String entityId, double x, double y, double z, boolean noAi) {
            UUID id = UUID.randomUUID();
            spawnedEntities.add(id);
            return id;
        }

        @Override
        public boolean attackEntityAuthoritative(String entityIdOrUuid) {
            return false;
        }

        @Override
        public void setChunkForced(int chunkX, int chunkZ, boolean forced) {
            String key = chunkX + "," + chunkZ;
            if (forced) {
                forcedChunks.add(key);
            } else {
                forcedChunks.remove(key);
            }
        }

        @Override
        public UndoSnapshotJournal.RollbackApplier rollbackApplier() {
            return new UndoSnapshotJournal.RollbackApplier() {
                @Override
                public void clearFluidBlock(int x, int y, int z) {
                    rollbackOps.add("clearFluid");
                }

                @Override
                public void restoreBlock(UndoSnapshotJournal.BlockSnapshot snapshot) {
                    rollbackOps.add("restoreBlock");
                }

                @Override
                public void removeSpawnedEntity(UUID entityUuid) {
                    spawnedEntities.remove(entityUuid);
                }

                @Override
                public void restoreInventorySlot(int slot, String itemSpec) {}

                @Override
                public void restorePlayer(UndoSnapshotJournal.PlayerSnapshot player) {}

                @Override
                public void restoreWorldEnv(UndoSnapshotJournal.WorldEnvSnapshot env) {}

                @Override
                public void restoreConfigOverrides(Map<String, Object> originals) {}

                @Override
                public void unforceChunk(int chunkX, int chunkZ) {
                    forcedChunks.remove(chunkX + "," + chunkZ);
                }
            };
        }
    }
}
