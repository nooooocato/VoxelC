package dev.voxelc.debug.fabric;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Full-state non-destructive rollback journal recording pre-mutation blocks (with BlockEntity NBT),
 * spawned test entity UUIDs, forced chunks, pre-session player state/inventory, world environment,
 * and temporary {@code VoxelCConfig} overrides.
 *
 * <p>Repeated mutations at the same block coordinate, inventory slot, or config key always retain
 * the earliest original pre-session state so {@link #rollback(RollbackApplier)} is 100% idempotent.
 */
public final class UndoSnapshotJournal {

    /**
     * Captured pre-mutation block state and optional BlockEntity NBT at {@code (x, y, z)}.
     *
     * @param x world block X
     * @param y world block Y
     * @param z world block Z
     * @param blockStateId serialized block state string (e.g. {@code
     *     "minecraft:chest[facing=north]"})
     * @param blockEntityNbt serialized BlockEntity SNBT, or {@code null}
     * @param replacedByFluid {@code true} when replaced with fluid so rollback clears fluid first
     * @param nativeState optional live {@code BlockState} object (for lossless runtime restore)
     * @param nativeNbt optional live {@code CompoundTag} object (for lossless runtime restore)
     */
    public record BlockSnapshot(
            int x,
            int y,
            int z,
            String blockStateId,
            String blockEntityNbt,
            boolean replacedByFluid,
            Object nativeState,
            Object nativeNbt,
            String dimension) {
        /** Convenience constructor for pure-Java tests and string-serialized snapshots. */
        public BlockSnapshot(
                int x,
                int y,
                int z,
                String blockStateId,
                String blockEntityNbt,
                boolean replacedByFluid) {
            this(
                    x,
                    y,
                    z,
                    blockStateId,
                    blockEntityNbt,
                    replacedByFluid,
                    null,
                    null,
                    "minecraft:overworld");
        }

        /** Backwards-compatible 8-arg constructor defaulting to {@code minecraft:overworld}. */
        public BlockSnapshot(
                int x,
                int y,
                int z,
                String blockStateId,
                String blockEntityNbt,
                boolean replacedByFluid,
                Object nativeState,
                Object nativeNbt) {
            this(
                    x,
                    y,
                    z,
                    blockStateId,
                    blockEntityNbt,
                    replacedByFluid,
                    nativeState,
                    nativeNbt,
                    "minecraft:overworld");
        }

        /** Normalizes {@code blockStateId} and {@code dimension}. */
        public BlockSnapshot {
            blockStateId = Objects.requireNonNullElse(blockStateId, "minecraft:air");
            dimension =
                    (dimension == null || dimension.isBlank()) ? "minecraft:overworld" : dimension;
        }
    }

    /**
     * Captured pre-session player position, abilities, hotbar selection, and camera/FOV options.
     *
     * @param x player X
     * @param y player Y
     * @param z player Z
     * @param yaw player Y rotation
     * @param pitch player X rotation
     * @param gameMode game mode name ({@code SURVIVAL}, {@code CREATIVE}, etc.)
     * @param mayfly pre-session flight capability
     * @param flying pre-session active flying state
     * @param invulnerable pre-session invulnerability flag
     * @param selectedHotbarSlot pre-session selected hotbar index ({@code 0..8})
     * @param cameraType camera perspective name ({@code FIRST_PERSON}, etc.)
     * @param fov FOV option value
     * @param bobView pre-session view bobbing toggle
     * @param fovEffectScale pre-session FOV effect scale
     */
    public record PlayerSnapshot(
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            String gameMode,
            boolean mayfly,
            boolean flying,
            boolean invulnerable,
            int selectedHotbarSlot,
            String cameraType,
            int fov,
            boolean bobView,
            double fovEffectScale,
            String dimension) {
        /** Normalizes nullable {@code dimension} to {@code minecraft:overworld}. */
        public PlayerSnapshot {
            dimension =
                    (dimension == null || dimension.isBlank()) ? "minecraft:overworld" : dimension;
        }

        /** Backwards-compatible 14-arg constructor defaulting to {@code minecraft:overworld}. */
        public PlayerSnapshot(
                double x,
                double y,
                double z,
                float yaw,
                float pitch,
                String gameMode,
                boolean mayfly,
                boolean flying,
                boolean invulnerable,
                int selectedHotbarSlot,
                String cameraType,
                int fov,
                boolean bobView,
                double fovEffectScale) {
            this(
                    x,
                    y,
                    z,
                    yaw,
                    pitch,
                    gameMode,
                    mayfly,
                    flying,
                    invulnerable,
                    selectedHotbarSlot,
                    cameraType,
                    fov,
                    bobView,
                    fovEffectScale,
                    "minecraft:overworld");
        }
    }

    /** Captured pre-override biome region for {@code /fillbiome} restoration. */
    public record BiomeSnapshot(
            String dimension,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            String originalBiomeId) {
        public BiomeSnapshot {
            dimension =
                    (dimension == null || dimension.isBlank()) ? "minecraft:overworld" : dimension;
            originalBiomeId =
                    (originalBiomeId == null || originalBiomeId.isBlank())
                            ? "minecraft:plains"
                            : originalBiomeId;
        }
    }

    /**
     * Captured pre-mutation inventory slot item with optional live native {@code ItemStack} copy so
     * NBT/data components and enchantments restore losslessly.
     *
     * @param slot inventory slot index
     * @param itemSpec serialized {@code item_id#count} fallback string
     * @param nativeStack optional cloned live {@code ItemStack} (nullable in pure-Java tests)
     */
    public record InventorySlotSnapshot(int slot, String itemSpec, Object nativeStack) {
        /** Normalizes {@code itemSpec}. */
        public InventorySlotSnapshot {
            itemSpec = (itemSpec == null || itemSpec.isBlank()) ? "minecraft:air" : itemSpec;
        }
    }

    /**
     * Captured pre-session active player status effects with optional live native {@code
     * MobEffectInstance} copies so durations, amplifiers, and visibility flags restore losslessly.
     *
     * @param effectIds list of effect identifier strings (fallback for pure-Java tests)
     * @param nativeEffects optional list of cloned live {@code MobEffectInstance} objects
     */
    public record StatusEffectsSnapshot(List<String> effectIds, List<Object> nativeEffects) {
        /** Defensive immutable copies. */
        public StatusEffectsSnapshot {
            effectIds = effectIds != null ? List.copyOf(effectIds) : List.of();
            nativeEffects = nativeEffects != null ? List.copyOf(nativeEffects) : List.of();
        }
    }

    /**
     * Captured pre-session world time, weather, gamerules, and tick-freeze state.
     *
     * @param dayTime overworld day time
     * @param raining whether it was raining
     * @param thundering whether it was thundering
     * @param clearWeatherTime clear weather remaining ticks
     * @param rainTime rain remaining ticks
     * @param thunderTime thunder remaining ticks
     * @param advanceTimeRule {@code ADVANCE_TIME} gamerule
     * @param advanceWeatherRule {@code ADVANCE_WEATHER} gamerule
     * @param spawnMobsRule {@code SPAWN_MOBS} gamerule
     * @param tickFrozen whether {@code /tick freeze} was active
     */
    public record WorldEnvSnapshot(
            long dayTime,
            boolean raining,
            boolean thundering,
            int clearWeatherTime,
            int rainTime,
            int thunderTime,
            boolean advanceTimeRule,
            boolean advanceWeatherRule,
            boolean spawnMobsRule,
            boolean tickFrozen) {}

    /**
     * Summary of state restored by {@link #rollback(RollbackApplier)}.
     *
     * @param restoredBlocks number of block positions restored
     * @param removedEntities number of spawned entities removed
     * @param restoredInventorySlots number of modified inventory slots restored
     * @param restoredConfigKeys number of config keys restored
     * @param unforcedChunks number of forced chunks released
     * @param restoredPlayer whether player state was restored
     * @param restoredWorldEnv whether world environment was restored
     */
    public record RollbackSummary(
            int restoredBlocks,
            int removedEntities,
            int restoredInventorySlots,
            int restoredConfigKeys,
            int unforcedChunks,
            boolean restoredPlayer,
            boolean restoredWorldEnv,
            int restoredBiomes,
            boolean restoredStatusEffects) {
        /** Backwards-compatible 7-arg constructor. */
        public RollbackSummary(
                int restoredBlocks,
                int removedEntities,
                int restoredInventorySlots,
                int restoredConfigKeys,
                int unforcedChunks,
                boolean restoredPlayer,
                boolean restoredWorldEnv) {
            this(
                    restoredBlocks,
                    removedEntities,
                    restoredInventorySlots,
                    restoredConfigKeys,
                    unforcedChunks,
                    restoredPlayer,
                    restoredWorldEnv,
                    0,
                    false);
        }
    }

    /** Backend applier executing rollback operations against live Minecraft or a test double. */
    public interface RollbackApplier {
        /**
         * Clears a fluid block to air without neighbor updates prior to solid block restoration.
         */
        void clearFluidBlock(int x, int y, int z);

        /**
         * Clears a fluid block in a specific {@code dimension} (defaults to {@link
         * #clearFluidBlock(int, int, int)}).
         */
        default void clearFluidBlock(String dimension, int x, int y, int z) {
            clearFluidBlock(x, y, z);
        }

        /** Restores a previously captured block state and optional BlockEntity NBT. */
        void restoreBlock(BlockSnapshot snapshot);

        /** Removes a previously spawned test entity by UUID. */
        void removeSpawnedEntity(UUID entityUuid);

        /** Restores a modified player inventory slot item. */
        void restoreInventorySlot(int slot, String itemSpec);

        /**
         * Restores a modified inventory slot from a full snapshot (defaults to string {@code
         * itemSpec}).
         */
        default void restoreInventorySlot(InventorySlotSnapshot snapshot) {
            restoreInventorySlot(snapshot.slot(), snapshot.itemSpec());
        }

        /**
         * Restores player pose, gamemode, abilities, hotbar slot, camera perspective, and FOV
         * options.
         */
        void restorePlayer(PlayerSnapshot player);

        /** Restores world time, weather, gamerules, and tick-freeze state. */
        void restoreWorldEnv(WorldEnvSnapshot env);

        /** Restores temporary VoxelC runtime configuration overrides. */
        void restoreConfigOverrides(Map<String, Object> originals);

        /** Releases a forced-loaded chunk. */
        void unforceChunk(int chunkX, int chunkZ);

        /**
         * Releases a forced-loaded chunk in a specific {@code dimension} (defaults to {@link
         * #unforceChunk(int, int)}).
         */
        default void unforceChunk(String dimension, int chunkX, int chunkZ) {
            unforceChunk(chunkX, chunkZ);
        }

        /** Restores a previously overridden biome region via {@code /fillbiome}. */
        default void restoreBiome(BiomeSnapshot biome) {}

        /** Restores previously active player status effects. */
        default void restoreStatusEffects(List<String> originalEffects) {}

        /** Restores previously active player status effects from a full snapshot. */
        default void restoreStatusEffectsSnapshot(StatusEffectsSnapshot snapshot) {
            restoreStatusEffects(snapshot.effectIds());
        }
    }

    private record BlockCoord(String dimension, int x, int y, int z) {}

    private record ChunkCoord(String dimension, int cx, int cz) {
        private ChunkCoord {
            dimension =
                    (dimension == null || dimension.isBlank()) ? "minecraft:overworld" : dimension;
        }
    }

    private final Map<BlockCoord, BlockSnapshot> originalBlocks = new LinkedHashMap<>();
    private final Set<BlockCoord> fluidClearPositions = new LinkedHashSet<>();
    private final List<UUID> spawnedEntities = new ArrayList<>();
    private final Map<Integer, InventorySlotSnapshot> originalInventorySlots =
            new LinkedHashMap<>();
    private final Map<String, Object> originalConfigOverrides = new LinkedHashMap<>();
    private final Set<ChunkCoord> forcedChunks = new LinkedHashSet<>();
    private final List<BiomeSnapshot> originalBiomes = new ArrayList<>();
    private StatusEffectsSnapshot originalStatusEffects;
    private PlayerSnapshot originalPlayer;
    private WorldEnvSnapshot originalWorldEnv;

    /**
     * Records the pre-mutation block snapshot if {@code (x, y, z)} has not yet been captured. If
     * {@code replacedByFluid} is {@code true}, marks the coordinate for fluid-first clearing.
     */
    public synchronized void captureBlockIfAbsent(
            int x,
            int y,
            int z,
            String blockStateId,
            String blockEntityNbt,
            boolean replacedByFluid) {
        captureBlockIfAbsent(
                new BlockSnapshot(x, y, z, blockStateId, blockEntityNbt, replacedByFluid));
    }

    /**
     * Records a pre-mutation {@link BlockSnapshot}, keeping the earliest original per coordinate.
     */
    public synchronized void captureBlockIfAbsent(BlockSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        BlockCoord key =
                new BlockCoord(snapshot.dimension(), snapshot.x(), snapshot.y(), snapshot.z());
        originalBlocks.putIfAbsent(key, snapshot);
        if (snapshot.replacedByFluid()) {
            fluidClearPositions.add(key);
        }
    }

    /** Records a spawned test entity UUID for reverse-order removal on rollback. */
    public synchronized void recordSpawnedEntity(UUID entityUuid) {
        if (entityUuid != null) {
            spawnedEntities.add(entityUuid);
        }
    }

    /** Records a forced chunk coordinate in the default overworld to unforce on rollback. */
    public synchronized void recordForcedChunk(int chunkX, int chunkZ) {
        recordForcedChunk("minecraft:overworld", chunkX, chunkZ);
    }

    /** Records a forced chunk coordinate in {@code dimension} to unforce on rollback. */
    public synchronized void recordForcedChunk(String dimension, int chunkX, int chunkZ) {
        forcedChunks.add(new ChunkCoord(dimension, chunkX, chunkZ));
    }

    /** Records the pre-session player snapshot if not already captured. */
    public synchronized void capturePlayerIfAbsent(PlayerSnapshot snapshot) {
        if (this.originalPlayer == null && snapshot != null) {
            this.originalPlayer = snapshot;
        }
    }

    /** Records an original inventory slot item spec if {@code slot} was not yet modified. */
    public synchronized void captureInventorySlotIfAbsent(int slot, String originalItemSpec) {
        captureInventorySlotIfAbsent(new InventorySlotSnapshot(slot, originalItemSpec, null));
    }

    /**
     * Records a full pre-mutation {@link InventorySlotSnapshot} if {@code slot} was not yet
     * modified.
     */
    public synchronized void captureInventorySlotIfAbsent(InventorySlotSnapshot snapshot) {
        if (snapshot != null) {
            originalInventorySlots.putIfAbsent(snapshot.slot(), snapshot);
        }
    }

    /** Records the pre-session world environment snapshot if not already captured. */
    public synchronized void captureWorldEnvIfAbsent(WorldEnvSnapshot snapshot) {
        if (this.originalWorldEnv == null && snapshot != null) {
            this.originalWorldEnv = snapshot;
        }
    }

    /** Records the original value of a temporary {@code VoxelCConfig} key if not yet captured. */
    public synchronized void captureConfigOverrideIfAbsent(String key, Object originalValue) {
        if (key != null && !key.isBlank() && originalValue != null) {
            originalConfigOverrides.putIfAbsent(key, originalValue);
        }
    }

    /** Records a biome region override for reverse-order restoration on rollback. */
    public synchronized void recordBiomeOverride(BiomeSnapshot snapshot) {
        if (snapshot != null) {
            originalBiomes.add(snapshot);
        }
    }

    /** Records pre-session active player status effects if not yet captured. */
    public synchronized void captureStatusEffectsIfAbsent(List<String> effects) {
        if (effects != null) {
            captureStatusEffectsIfAbsent(new StatusEffectsSnapshot(effects, List.of()));
        }
    }

    /** Records full pre-session active player status effects if not yet captured. */
    public synchronized void captureStatusEffectsIfAbsent(StatusEffectsSnapshot snapshot) {
        if (this.originalStatusEffects == null && snapshot != null) {
            this.originalStatusEffects = snapshot;
        }
    }

    /**
     * @return {@code true} if any state is recorded and awaiting rollback.
     */
    public synchronized boolean hasPendingUndo() {
        return !originalBlocks.isEmpty()
                || !spawnedEntities.isEmpty()
                || !originalInventorySlots.isEmpty()
                || !originalConfigOverrides.isEmpty()
                || !forcedChunks.isEmpty()
                || !originalBiomes.isEmpty()
                || originalStatusEffects != null
                || originalPlayer != null
                || originalWorldEnv != null;
    }

    /**
     * @return earliest captured pre-session player snapshot, or {@code null}.
     */
    public synchronized PlayerSnapshot originalPlayer() {
        return originalPlayer;
    }

    /**
     * @return earliest captured pre-session status effect IDs, or {@code null}.
     */
    public synchronized List<String> originalStatusEffects() {
        return originalStatusEffects != null ? originalStatusEffects.effectIds() : null;
    }

    /**
     * @return earliest captured pre-session status effects snapshot, or {@code null}.
     */
    public synchronized StatusEffectsSnapshot originalStatusEffectsSnapshot() {
        return originalStatusEffects;
    }

    /**
     * @return number of spawned entities tracked for rollback removal.
     */
    public synchronized int trackedEntityCount() {
        return spawnedEntities.size();
    }

    /**
     * Immediately clears fluid and restores a temporary subset of blocks (such as a previous
     * scenario's fluid immersion pocket) without clearing the rest of the session undo journal.
     */
    public synchronized void restoreTemporaryFluidPocket(
            List<BlockSnapshot> prePocketSnapshots, RollbackApplier applier) {
        if (prePocketSnapshots == null || prePocketSnapshots.isEmpty()) {
            return;
        }
        Objects.requireNonNull(applier, "applier");
        for (BlockSnapshot snap : prePocketSnapshots) {
            applier.clearFluidBlock(snap.dimension(), snap.x(), snap.y(), snap.z());
            fluidClearPositions.remove(
                    new BlockCoord(snap.dimension(), snap.x(), snap.y(), snap.z()));
        }
        for (int i = prePocketSnapshots.size() - 1; i >= 0; i--) {
            applier.restoreBlock(prePocketSnapshots.get(i));
        }
    }

    /**
     * @return number of distinct block coordinates tracked for rollback.
     */
    public synchronized int trackedBlockCount() {
        return originalBlocks.size();
    }

    /**
     * Executes a reverse-order, fluid-safe, idempotent full-state rollback via {@code applier} and
     * clears the journal.
     *
     * @param applier backend applier
     * @return summary of restored items
     */
    public synchronized RollbackSummary rollback(RollbackApplier applier) {
        Objects.requireNonNull(applier, "applier");
        if (!hasPendingUndo()) {
            return new RollbackSummary(0, 0, 0, 0, 0, false, false, 0, false);
        }

        // 1. Clear fluids FIRST so removing surrounding containment blocks never causes water
        // spread.
        for (BlockCoord fluidPos : fluidClearPositions) {
            applier.clearFluidBlock(fluidPos.dimension(), fluidPos.x(), fluidPos.y(), fluidPos.z());
        }

        // 2. Restore blocks + BlockEntity NBT in reverse insertion order.
        List<BlockSnapshot> blockList = new ArrayList<>(originalBlocks.values());
        for (int i = blockList.size() - 1; i >= 0; i--) {
            applier.restoreBlock(blockList.get(i));
        }

        // 3. Remove spawned test entities in reverse order.
        for (int i = spawnedEntities.size() - 1; i >= 0; i--) {
            applier.removeSpawnedEntity(spawnedEntities.get(i));
        }

        // 4. Restore modified inventory slots.
        for (InventorySlotSnapshot invSnap : originalInventorySlots.values()) {
            applier.restoreInventorySlot(invSnap);
        }

        // 5. Restore player state.
        boolean restoredPlayer = originalPlayer != null;
        if (restoredPlayer) {
            applier.restorePlayer(originalPlayer);
        }

        // 6. Restore world environment.
        boolean restoredEnv = originalWorldEnv != null;
        if (restoredEnv) {
            applier.restoreWorldEnv(originalWorldEnv);
        }

        // 7. Restore config overrides.
        int configCount = originalConfigOverrides.size();
        if (configCount > 0) {
            applier.restoreConfigOverrides(Map.copyOf(originalConfigOverrides));
        }

        // 8. Restore biome overrides in reverse order.
        int biomeCount = originalBiomes.size();
        for (int i = biomeCount - 1; i >= 0; i--) {
            applier.restoreBiome(originalBiomes.get(i));
        }

        // 9. Restore status effects.
        boolean restoredEffects = originalStatusEffects != null;
        if (restoredEffects) {
            applier.restoreStatusEffectsSnapshot(originalStatusEffects);
        }

        // 10. Unforce chunks in their recorded dimensions.
        int chunkCount = forcedChunks.size();
        for (ChunkCoord chunk : forcedChunks) {
            applier.unforceChunk(chunk.dimension(), chunk.cx(), chunk.cz());
        }

        RollbackSummary summary =
                new RollbackSummary(
                        blockList.size(),
                        spawnedEntities.size(),
                        originalInventorySlots.size(),
                        configCount,
                        chunkCount,
                        restoredPlayer,
                        restoredEnv,
                        biomeCount,
                        restoredEffects);

        originalBlocks.clear();
        fluidClearPositions.clear();
        spawnedEntities.clear();
        originalInventorySlots.clear();
        originalConfigOverrides.clear();
        forcedChunks.clear();
        originalBiomes.clear();
        originalStatusEffects = null;
        originalPlayer = null;
        originalWorldEnv = null;
        return summary;
    }
}
