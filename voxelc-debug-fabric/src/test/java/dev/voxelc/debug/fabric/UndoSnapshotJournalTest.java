package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class UndoSnapshotJournalTest {

    @Test
    void preservesEarliestBlockAndNbtClearsFluidsFirstAndRestoresAllStateIdempotently() {
        UndoSnapshotJournal journal = new UndoSnapshotJournal();
        assertFalse(journal.hasPendingUndo());

        // Record initial session player, world environment, and config overrides
        UndoSnapshotJournal.PlayerSnapshot initialPlayer =
                new UndoSnapshotJournal.PlayerSnapshot(
                        10.5,
                        64.0,
                        -5.5,
                        90.0f,
                        15.0f,
                        "SURVIVAL",
                        false,
                        false,
                        false,
                        2,
                        "FIRST_PERSON",
                        70,
                        true,
                        1.0);
        journal.capturePlayerIfAbsent(initialPlayer);
        // Second capture must NOT overwrite the earliest pre-session player state
        journal.capturePlayerIfAbsent(
                new UndoSnapshotJournal.PlayerSnapshot(
                        99.0,
                        100.0,
                        99.0,
                        0.0f,
                        0.0f,
                        "CREATIVE",
                        true,
                        true,
                        true,
                        0,
                        "THIRD_PERSON_BACK",
                        90,
                        false,
                        0.0));

        journal.captureInventorySlotIfAbsent(0, "minecraft:diamond_pickaxe");
        journal.captureInventorySlotIfAbsent(0, "minecraft:stone"); // Must keep diamond_pickaxe!

        UndoSnapshotJournal.WorldEnvSnapshot initialEnv =
                new UndoSnapshotJournal.WorldEnvSnapshot(
                        12_345L, true, false, 0, 600, 0, true, true, true, false);
        journal.captureWorldEnvIfAbsent(initialEnv);
        journal.captureWorldEnvIfAbsent(
                new UndoSnapshotJournal.WorldEnvSnapshot(
                        6_000L, false, false, 1_000_000, 0, 0, false, false, false, true));

        journal.captureConfigOverrideIfAbsent("cutoutLodEnabled", Boolean.TRUE);
        journal.captureConfigOverrideIfAbsent("cutoutLodEnabled", Boolean.FALSE); // Must keep TRUE!

        // Repeated block edits at same coordinate must keep the earliest BlockState + BlockEntity
        // NBT
        journal.captureBlockIfAbsent(
                1,
                64,
                2,
                "minecraft:chest[facing=north]",
                "{Items:[{id:\"minecraft:gold_ingot\"}]}",
                false);
        journal.captureBlockIfAbsent(1, 64, 2, "minecraft:stone", null, false);
        journal.captureBlockIfAbsent(
                2,
                64,
                2,
                "minecraft:air",
                null,
                true); // Replaced with fluid -> must clear fluid first!

        UUID entity1 = UUID.randomUUID();
        UUID entity2 = UUID.randomUUID();
        journal.recordSpawnedEntity(entity1);
        journal.recordSpawnedEntity(entity2);
        journal.recordForcedChunk(0, 0);

        assertTrue(journal.hasPendingUndo());

        List<String> ops = new ArrayList<>();
        Map<String, Object> restoredConfig = new LinkedHashMap<>();
        UndoSnapshotJournal.RollbackApplier applier =
                new UndoSnapshotJournal.RollbackApplier() {
                    @Override
                    public void clearFluidBlock(int x, int y, int z) {
                        ops.add("clearFluid:" + x + "," + y + "," + z);
                    }

                    @Override
                    public void restoreBlock(UndoSnapshotJournal.BlockSnapshot snapshot) {
                        ops.add(
                                "restoreBlock:"
                                        + snapshot.x()
                                        + ","
                                        + snapshot.y()
                                        + ","
                                        + snapshot.z()
                                        + "="
                                        + snapshot.blockStateId()
                                        + (snapshot.blockEntityNbt() != null
                                                ? "|nbt=" + snapshot.blockEntityNbt()
                                                : ""));
                    }

                    @Override
                    public void removeSpawnedEntity(UUID entityUuid) {
                        ops.add("removeEntity:" + entityUuid);
                    }

                    @Override
                    public void restoreInventorySlot(int slot, String itemSpec) {
                        ops.add("restoreSlot:" + slot + "=" + itemSpec);
                    }

                    @Override
                    public void restorePlayer(UndoSnapshotJournal.PlayerSnapshot player) {
                        ops.add(
                                "restorePlayer:"
                                        + player.gameMode()
                                        + "@"
                                        + player.x()
                                        + ","
                                        + player.y()
                                        + ","
                                        + player.z()
                                        + "|slot="
                                        + player.selectedHotbarSlot()
                                        + "|fov="
                                        + player.fov());
                    }

                    @Override
                    public void restoreWorldEnv(UndoSnapshotJournal.WorldEnvSnapshot env) {
                        ops.add(
                                "restoreEnv:time="
                                        + env.dayTime()
                                        + "|rain="
                                        + env.raining()
                                        + "|frozen="
                                        + env.tickFrozen());
                    }

                    @Override
                    public void restoreConfigOverrides(Map<String, Object> originals) {
                        restoredConfig.putAll(originals);
                        ops.add("restoreConfig:" + originals.keySet());
                    }

                    @Override
                    public void unforceChunk(int chunkX, int chunkZ) {
                        ops.add("unforceChunk:" + chunkX + "," + chunkZ);
                    }
                };

        UndoSnapshotJournal.RollbackSummary summary = journal.rollback(applier);
        assertEquals(2, summary.restoredBlocks());
        assertEquals(2, summary.removedEntities());
        assertEquals(1, summary.restoredInventorySlots());
        assertEquals(1, summary.restoredConfigKeys());
        assertTrue(summary.restoredPlayer());
        assertTrue(summary.restoredWorldEnv());
        assertFalse(journal.hasPendingUndo());

        // Verify fluid clearing runs strictly BEFORE block restoration, and block/entity restores
        // run in reverse order
        int clearFluidIdx = ops.indexOf("clearFluid:2,64,2");
        int restoreBlock2Idx = ops.indexOf("restoreBlock:2,64,2=minecraft:air");
        int restoreChestIdx =
                ops.indexOf(
                        "restoreBlock:1,64,2=minecraft:chest[facing=north]|nbt={Items:[{id:\"minecraft:gold_ingot\"}]}");
        assertTrue(
                clearFluidIdx >= 0 && clearFluidIdx < restoreBlock2Idx,
                "Fluid must be cleared before restoring blocks");
        assertTrue(
                restoreBlock2Idx < restoreChestIdx,
                "Blocks must restore in reverse insertion order");

        int removeEntity2Idx = ops.indexOf("removeEntity:" + entity2);
        int removeEntity1Idx = ops.indexOf("removeEntity:" + entity1);
        assertTrue(
                removeEntity2Idx >= 0 && removeEntity2Idx < removeEntity1Idx,
                "Entities must be removed in reverse order");

        assertTrue(ops.contains("restoreSlot:0=minecraft:diamond_pickaxe"));
        assertTrue(ops.contains("restorePlayer:SURVIVAL@10.5,64.0,-5.5|slot=2|fov=70"));
        assertTrue(ops.contains("restoreEnv:time=12345|rain=true|frozen=false"));
        assertEquals(Boolean.TRUE, restoredConfig.get("cutoutLodEnabled"));
        assertTrue(ops.contains("unforceChunk:0,0"));

        // Second rollback must be a 100% idempotent no-op
        ops.clear();
        UndoSnapshotJournal.RollbackSummary second = journal.rollback(applier);
        assertEquals(0, second.restoredBlocks());
        assertEquals(0, second.removedEntities());
        assertFalse(second.restoredPlayer());
        assertTrue(ops.isEmpty());
    }

    @Test
    void preservesDimensionScopedChunksNativeInventoryAndNativeStatusEffects() {
        UndoSnapshotJournal journal = new UndoSnapshotJournal();
        Object fakeNativeStack = new Object();
        Object fakeNativeEffect = new Object();

        journal.captureInventorySlotIfAbsent(
                new UndoSnapshotJournal.InventorySlotSnapshot(
                        3, "minecraft:netherite_sword#1", fakeNativeStack));
        journal.captureStatusEffectsIfAbsent(
                new UndoSnapshotJournal.StatusEffectsSnapshot(
                        List.of("minecraft:haste"), List.of(fakeNativeEffect)));
        journal.recordForcedChunk("minecraft:the_nether", 2, -4);
        journal.recordForcedChunk("minecraft:overworld", 2, -4);

        List<String> unforcedDims = new ArrayList<>();
        Object[] restoredStack = new Object[1];
        List<Object> restoredEffects = new ArrayList<>();

        UndoSnapshotJournal.RollbackApplier applier =
                new UndoSnapshotJournal.RollbackApplier() {
                    @Override
                    public void clearFluidBlock(int x, int y, int z) {}

                    @Override
                    public void restoreBlock(UndoSnapshotJournal.BlockSnapshot snapshot) {}

                    @Override
                    public void removeSpawnedEntity(UUID entityUuid) {}

                    @Override
                    public void restoreInventorySlot(int slot, String itemSpec) {}

                    @Override
                    public void restoreInventorySlot(
                            UndoSnapshotJournal.InventorySlotSnapshot snapshot) {
                        restoredStack[0] = snapshot.nativeStack();
                    }

                    @Override
                    public void restorePlayer(UndoSnapshotJournal.PlayerSnapshot player) {}

                    @Override
                    public void restoreWorldEnv(UndoSnapshotJournal.WorldEnvSnapshot env) {}

                    @Override
                    public void restoreConfigOverrides(Map<String, Object> originals) {}

                    @Override
                    public void unforceChunk(int chunkX, int chunkZ) {}

                    @Override
                    public void unforceChunk(String dimension, int chunkX, int chunkZ) {
                        unforcedDims.add(dimension + ":" + chunkX + "," + chunkZ);
                    }

                    @Override
                    public void restoreStatusEffectsSnapshot(
                            UndoSnapshotJournal.StatusEffectsSnapshot snapshot) {
                        restoredEffects.addAll(snapshot.nativeEffects());
                    }
                };

        UndoSnapshotJournal.RollbackSummary summary = journal.rollback(applier);
        assertEquals(2, summary.unforcedChunks());
        assertEquals(
                List.of("minecraft:the_nether:2,-4", "minecraft:overworld:2,-4"), unforcedDims);
        assertEquals(fakeNativeStack, restoredStack[0]);
        assertEquals(List.of(fakeNativeEffect), restoredEffects);
    }
}
