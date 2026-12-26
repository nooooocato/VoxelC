package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WorldPuppetAuthorityAndLockTest {

    @Test
    void hardRejectsAllWorldMutationsOnMultiplayerServer() {
        FakeWorldAuthority authority = new FakeWorldAuthority(false);
        WorldPuppetController puppet = new WorldPuppetController(authority);

        WorldPuppetController.ActionOutcome cmdRes =
                puppet.executeServerCommand("setblock 0 64 0 minecraft:stone");
        assertFalse(cmdRes.ok());
        assertEquals("MULTIPLAYER_MUTATION_FORBIDDEN", cmdRes.errorCode());
        assertTrue(authority.executedCommands.isEmpty());

        WorldPuppetController.ActionOutcome placeRes =
                puppet.placeBlock(0, 64, 0, "minecraft:stone", false);
        assertFalse(placeRes.ok());
        assertEquals("MULTIPLAYER_MUTATION_FORBIDDEN", placeRes.errorCode());

        WorldPuppetController.ActionOutcome spawnRes =
                puppet.spawnTestEntity("minecraft:cow", 0, 65, 0, true);
        assertFalse(spawnRes.ok());
        assertEquals("MULTIPLAYER_MUTATION_FORBIDDEN", spawnRes.errorCode());

        WorldPuppetController.ActionOutcome poseRes =
                puppet.applyPoseLock(
                        new PoseLockState.PoseSpec(
                                0.5,
                                65.0,
                                0.5,
                                180.0f,
                                0.0f,
                                70,
                                "FIRST_PERSON",
                                6000L,
                                "clear",
                                true,
                                12.5f));
        assertFalse(poseRes.ok());
        assertEquals("MULTIPLAYER_MUTATION_FORBIDDEN", poseRes.errorCode());
        assertFalse(puppet.poseLockState().isLocked());
    }

    @Test
    void enforcesLevel4AuthorityFreezesPoseJitterAndRollsBackCleanly() {
        FakeWorldAuthority authority = new FakeWorldAuthority(true);
        WorldPuppetController puppet = new WorldPuppetController(authority);

        // Apply deterministic Pose Lock
        PoseLockState.PoseSpec pose =
                new PoseLockState.PoseSpec(
                        4.5,
                        66.0,
                        -3.5,
                        45.0f,
                        12.0f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "clear",
                        true,
                        25.0f);
        WorldPuppetController.ActionOutcome lockRes = puppet.applyPoseLock(pose);
        assertTrue(lockRes.ok());
        assertTrue(puppet.poseLockState().isLocked());
        assertEquals(25.0f, puppet.poseLockState().resolveElapsedSeconds(999.0f), 1e-6f);
        assertFalse(authority.bobViewEnabled, "Pose Lock must disable bobView in memory");
        assertEquals(
                0.0, authority.fovEffectScale, 1e-6, "Pose Lock must freeze fovEffectScale to 0");
        assertTrue(authority.tickFrozen, "Pose Lock with tickFreeze=true must freeze server ticks");
        assertTrue(
                authority.zeroedPartialTickMotionCount > 0,
                "Pose Lock must zero residual partialTick motion");

        // Server command executes with level-4 owner authority even when allowCommands=false
        WorldPuppetController.ActionOutcome cmdRes = puppet.executeServerCommand("time set noon");
        assertTrue(cmdRes.ok());
        assertTrue(authority.usedLevel4Permission);
        assertTrue(authority.executedCommands.contains("time set noon"));

        // Block placement, entity spawn, and item equip all record pre-mutation state into
        // UndoSnapshotJournal
        assertTrue(puppet.placeBlock(1, 64, 1, "minecraft:glass", false).ok());
        assertTrue(puppet.equipItem("minecraft:torch").ok());
        WorldPuppetController.ActionOutcome spawnRes =
                puppet.spawnTestEntity("minecraft:villager", 2.5, 64.0, 2.5, true);
        assertTrue(spawnRes.ok());
        assertEquals(1, authority.spawnedEntities.size());
        assertTrue(authority.spawnedNoAiFlags.getFirst());

        // Full rollback releases Pose Lock and restores player, blocks, entities, inventory, and
        // environment
        WorldPuppetController.RollbackOutcome rollback = puppet.rollbackAll();
        assertTrue(rollback.ok());
        assertFalse(puppet.poseLockState().isLocked());
        assertEquals(100.0f, puppet.poseLockState().resolveElapsedSeconds(100.0f), 1e-6f);
        assertTrue(authority.bobViewEnabled, "Rollback must restore original bobView");
        assertEquals(
                1.0,
                authority.fovEffectScale,
                1e-6,
                "Rollback must restore original fovEffectScale");
        assertFalse(authority.tickFrozen, "Rollback must restore original tick-freeze state");
        assertTrue(
                authority.spawnedEntities.isEmpty(), "Rollback must remove spawned test entities");
        assertEquals("minecraft:grass_block", authority.blocks.get("1,64,1"));
        assertEquals("minecraft:air", authority.hotbarSlots.get(0));
    }

    @Test
    void unlockPoseRestoresClientBobViewAndFovEffectScaleWithoutFullRollback() {
        FakeWorldAuthority authority = new FakeWorldAuthority(true);
        WorldPuppetController puppet = new WorldPuppetController(authority);

        PoseLockState.PoseSpec pose =
                new PoseLockState.PoseSpec(
                        0.5,
                        65.0,
                        0.5,
                        90.0f,
                        0.0f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "clear",
                        true,
                        5.0f);
        assertTrue(puppet.applyPoseLock(pose).ok());
        assertFalse(authority.bobViewEnabled);
        assertEquals(0.0, authority.fovEffectScale, 1e-6);

        assertTrue(puppet.unlockPose().ok());
        assertFalse(puppet.poseLockState().isLocked());
        assertTrue(
                authority.bobViewEnabled, "unlockPose must immediately restore pre-lock bobView");
        assertEquals(
                1.0,
                authority.fovEffectScale,
                1e-6,
                "unlockPose must immediately restore pre-lock fovEffectScale");
    }

    private static final class FakeWorldAuthority
            implements WorldPuppetController.WorldAuthorityAdapter {
        private final boolean singleplayer;
        final List<String> executedCommands = new ArrayList<>();
        final Map<String, String> blocks = new HashMap<>(Map.of("1,64,1", "minecraft:grass_block"));
        final Map<Integer, String> hotbarSlots = new HashMap<>(Map.of(0, "minecraft:air"));
        final List<UUID> spawnedEntities = new ArrayList<>();
        final List<Boolean> spawnedNoAiFlags = new ArrayList<>();
        boolean usedLevel4Permission;
        boolean bobViewEnabled = true;
        double fovEffectScale = 1.0;
        boolean tickFrozen;
        int zeroedPartialTickMotionCount;

        private FakeWorldAuthority(boolean singleplayer) {
            this.singleplayer = singleplayer;
        }

        @Override
        public boolean hasSingleplayerServer() {
            return singleplayer;
        }

        @Override
        public UndoSnapshotJournal.PlayerSnapshot capturePlayerSnapshot() {
            return new UndoSnapshotJournal.PlayerSnapshot(
                    0.0,
                    64.0,
                    0.0,
                    0.0f,
                    0.0f,
                    "SURVIVAL",
                    false,
                    false,
                    false,
                    0,
                    "FIRST_PERSON",
                    70,
                    bobViewEnabled,
                    fovEffectScale);
        }

        @Override
        public UndoSnapshotJournal.WorldEnvSnapshot captureWorldEnvSnapshot() {
            return new UndoSnapshotJournal.WorldEnvSnapshot(
                    1_000L, false, false, 0, 0, 0, true, true, true, tickFrozen);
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
            return hotbarSlots.getOrDefault(slot, "minecraft:air");
        }

        @Override
        public int selectedHotbarSlot() {
            return 0;
        }

        @Override
        public void applyClientPoseLock(PoseLockState.PoseSpec pose) {
            this.bobViewEnabled = false;
            this.fovEffectScale = 0.0;
            this.zeroedPartialTickMotionCount++;
        }

        @Override
        public void restoreClientCameraOptions(UndoSnapshotJournal.PlayerSnapshot original) {
            if (original != null) {
                this.bobViewEnabled = original.bobView();
                this.fovEffectScale = original.fovEffectScale();
            }
        }

        @Override
        public void teleportPlayerAuthoritative(
                double x, double y, double z, float yaw, float pitch) {
            this.zeroedPartialTickMotionCount++;
        }

        @Override
        public void applyWorldTimeWeatherAndFreeze(Long timeOfDay, String weather, Boolean freeze) {
            if (freeze != null) {
                this.tickFrozen = freeze;
            }
        }

        @Override
        public void executeLevel4Command(String command) {
            this.usedLevel4Permission = true;
            this.executedCommands.add(command);
        }

        @Override
        public void setBlockAuthoritative(
                int x, int y, int z, String blockStateSpec, boolean updateNeighbors) {
            blocks.put(x + "," + y + "," + z, blockStateSpec);
        }

        @Override
        public void setInventorySlotAuthoritative(int slot, String itemSpec) {
            hotbarSlots.put(slot, itemSpec);
        }

        @Override
        public void setSelectedHotbarSlot(int slot) {}

        @Override
        public UUID spawnEntityAuthoritative(
                String entityId, double x, double y, double z, boolean noAi) {
            UUID id = UUID.randomUUID();
            spawnedEntities.add(id);
            spawnedNoAiFlags.add(noAi);
            return id;
        }

        @Override
        public boolean attackEntityAuthoritative(String entityIdOrUuid) {
            return !spawnedEntities.isEmpty();
        }

        @Override
        public void setChunkForced(int chunkX, int chunkZ, boolean forced) {}

        @Override
        public UndoSnapshotJournal.RollbackApplier rollbackApplier() {
            return new UndoSnapshotJournal.RollbackApplier() {
                @Override
                public void clearFluidBlock(int x, int y, int z) {
                    blocks.put(x + "," + y + "," + z, "minecraft:air");
                }

                @Override
                public void restoreBlock(UndoSnapshotJournal.BlockSnapshot snapshot) {
                    blocks.put(
                            snapshot.x() + "," + snapshot.y() + "," + snapshot.z(),
                            snapshot.blockStateId());
                }

                @Override
                public void removeSpawnedEntity(UUID entityUuid) {
                    spawnedEntities.remove(entityUuid);
                }

                @Override
                public void restoreInventorySlot(int slot, String itemSpec) {
                    hotbarSlots.put(slot, itemSpec);
                }

                @Override
                public void restorePlayer(UndoSnapshotJournal.PlayerSnapshot player) {
                    bobViewEnabled = player.bobView();
                    fovEffectScale = player.fovEffectScale();
                }

                @Override
                public void restoreWorldEnv(UndoSnapshotJournal.WorldEnvSnapshot env) {
                    tickFrozen = env.tickFrozen();
                }

                @Override
                public void restoreConfigOverrides(Map<String, Object> originals) {}

                @Override
                public void unforceChunk(int chunkX, int chunkZ) {}
            };
        }
    }
}
