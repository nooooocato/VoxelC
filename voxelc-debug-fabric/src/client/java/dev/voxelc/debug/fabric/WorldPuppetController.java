package dev.voxelc.debug.fabric;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Server-authoritative singleplayer world/entity/hand puppet controller coordinating {@link
 * PoseLockState} and {@link UndoSnapshotJournal}.
 *
 * <p>All world-mutating actions are strictly hard-blocked whenever {@code IntegratedServer} is
 * absent (multiplayer servers), and singleplayer commands execute with level-4 owner authority even
 * in Survival worlds with {@code allowCommands = false}.
 */
public final class WorldPuppetController {

    /** Error code returned when a world mutation is attempted on a multiplayer server. */
    public static final String ERR_MULTIPLAYER_FORBIDDEN = "MULTIPLAYER_MUTATION_FORBIDDEN";

    /**
     * Result of a single puppet mutation or pose action.
     *
     * @param ok {@code true} on success
     * @param errorCode empty on success, or machine-readable error code
     * @param message diagnostic message or spawned entity UUID
     */
    public record ActionOutcome(boolean ok, String errorCode, String message) {
        /** Normalizes nullable strings. */
        public ActionOutcome {
            errorCode = Objects.requireNonNullElse(errorCode, "");
            message = Objects.requireNonNullElse(message, "");
        }

        /** Creates a success outcome. */
        public static ActionOutcome success(String message) {
            return new ActionOutcome(true, "", message);
        }

        /** Creates an error outcome. */
        public static ActionOutcome error(String code, String message) {
            return new ActionOutcome(false, code, message);
        }
    }

    /**
     * Result of a full-state {@link UndoSnapshotJournal} rollback.
     *
     * @param ok {@code true} on success
     * @param summary restored state counts
     * @param error empty on success, or error description
     */
    public record RollbackOutcome(
            boolean ok, UndoSnapshotJournal.RollbackSummary summary, String error) {
        /** Normalizes {@code error}. */
        public RollbackOutcome {
            error = Objects.requireNonNullElse(error, "");
        }
    }

    /**
     * Host authority adapter bridging pure puppet logic to live {@code IntegratedServer} + {@code
     * Minecraft}.
     */
    public interface WorldAuthorityAdapter {
        /**
         * @return {@code true} only when an authoritative singleplayer {@code IntegratedServer} is
         *     active.
         */
        boolean hasSingleplayerServer();

        /**
         * Captures current player position, gamemode, abilities, hotbar slot, and camera/FOV
         * options.
         */
        UndoSnapshotJournal.PlayerSnapshot capturePlayerSnapshot();

        /** Captures current world time, weather, gamerules, and tick-freeze state. */
        UndoSnapshotJournal.WorldEnvSnapshot captureWorldEnvSnapshot();

        /** Captures pre-mutation block state &amp; BlockEntity NBT at {@code (x, y, z)}. */
        UndoSnapshotJournal.BlockSnapshot captureBlockSnapshot(
                int x, int y, int z, boolean willBeFluid);

        /** Captures the item spec currently stored in player inventory {@code slot}. */
        String captureInventorySlot(int slot);

        /**
         * Captures a full inventory slot snapshot (preserving native {@code ItemStack} data
         * components when live).
         */
        default UndoSnapshotJournal.InventorySlotSnapshot captureInventorySlotSnapshot(int slot) {
            return new UndoSnapshotJournal.InventorySlotSnapshot(
                    slot, captureInventorySlot(slot), null);
        }

        /**
         * @return currently selected player hotbar slot ({@code 0..8}).
         */
        int selectedHotbarSlot();

        /**
         * Applies client-side Pose Lock (disables {@code bobView}, zeroes {@code fovEffectScale},
         * zeroes partialTick motion).
         */
        void applyClientPoseLock(PoseLockState.PoseSpec pose);

        /**
         * Restores pre-Pose-Lock client camera options ({@code fov}, {@code bobView}, {@code
         * fovEffectScale}, {@code cameraType}).
         */
        default void restoreClientCameraOptions(UndoSnapshotJournal.PlayerSnapshot original) {}

        /**
         * Teleports the player authoritatively on the integrated server and zeroes client motion.
         */
        default void teleportPlayerAuthoritative(
                double x, double y, double z, float yaw, float pitch) {
            teleportPlayerAuthoritative(null, x, y, z, yaw, pitch);
        }

        /**
         * Teleports the player authoritatively, optionally switching dimension ({@code
         * minecraft:overworld|the_nether|the_end}).
         */
        default void teleportPlayerAuthoritative(
                String dimension, double x, double y, double z, float yaw, float pitch) {
            teleportPlayerAuthoritative(x, y, z, yaw, pitch);
        }

        /** Returns the active player dimension ID (e.g. {@code "minecraft:overworld"}). */
        default String activeDimensionId() {
            return "minecraft:overworld";
        }

        /** Captures the biome identifier at {@code (x, y, z)}. */
        default String captureBiomeAt(int x, int y, int z) {
            return "minecraft:plains";
        }

        /**
         * Applies a level-4 {@code /fillbiome} override across the inclusive box and refreshes
         * chunk colors.
         */
        default void applyBiomeOverride(
                int minX, int minY, int minZ, int maxX, int maxY, int maxZ, String biomeId) {}

        /** Captures currently active player status effect IDs. */
        default List<String> captureStatusEffects() {
            return List.of();
        }

        /**
         * Captures a full status effects snapshot (preserving native durations/amplifiers when
         * live).
         */
        default UndoSnapshotJournal.StatusEffectsSnapshot captureStatusEffectsSnapshot() {
            return new UndoSnapshotJournal.StatusEffectsSnapshot(captureStatusEffects(), List.of());
        }

        /**
         * Replaces player status effects with infinite particle-hidden effects for deterministic
         * rendering.
         */
        default void applyStatusEffects(List<String> effectIds) {}

        /** Restores player status effects from a previously captured snapshot. */
        default void restoreStatusEffectsSnapshot(
                UndoSnapshotJournal.StatusEffectsSnapshot snapshot) {
            applyStatusEffects(snapshot != null ? snapshot.effectIds() : List.of());
        }

        /**
         * Resolves a safe open-air camera vantage for a scenario preset when the caller did not
         * specify explicit world coordinates (avoids burying the player inside Netherrack or deep
         * underground stone).
         */
        default PoseLockState.PoseSpec resolveScenarioPose(
                PoseLockState.PoseSpec presetPose,
                UndoSnapshotJournal.PlayerSnapshot originalPlayer) {
            return presetPose;
        }

        /**
         * Applies optional world time, weather, and {@code /tick freeze} overrides on the
         * integrated server.
         */
        void applyWorldTimeWeatherAndFreeze(Long timeOfDay, String weather, Boolean freeze);

        /** Executes a prefixed server command using level-4 owner authority. */
        void executeLevel4Command(String command);

        /** Places a block state on the integrated server with or without neighbor updates. */
        void setBlockAuthoritative(
                int x, int y, int z, String blockStateSpec, boolean updateNeighbors);

        /** Sets a player inventory slot item authoritatively. */
        void setInventorySlotAuthoritative(int slot, String itemSpec);

        /** Selects a player hotbar slot ({@code 0..8}). */
        void setSelectedHotbarSlot(int slot);

        /**
         * Spawns a test entity authoritatively (optionally with {@code NoAI=true}) and returns its
         * UUID.
         */
        UUID spawnEntityAuthoritative(String entityId, double x, double y, double z, boolean noAi);

        /** Attacks a target entity by UUID or entity type id. */
        boolean attackEntityAuthoritative(String entityIdOrUuid);

        /** Forces or unforces chunk loading on the integrated server. */
        void setChunkForced(int chunkX, int chunkZ, boolean forced);

        /** Forces or unforces chunk loading in a specific {@code dimension}. */
        default void setChunkForced(String dimension, int chunkX, int chunkZ, boolean forced) {
            setChunkForced(chunkX, chunkZ, forced);
        }

        /**
         * @return rollback applier executing restore primitives on this authority.
         */
        UndoSnapshotJournal.RollbackApplier rollbackApplier();
    }

    private final WorldAuthorityAdapter authority;
    private final UndoSnapshotJournal undoJournal = new UndoSnapshotJournal();
    private final PoseLockState poseLockState = new PoseLockState();
    private final List<UndoSnapshotJournal.BlockSnapshot> activeImmersionOriginals =
            new ArrayList<>();
    private boolean scenarioEffectsOverridden;

    /**
     * Creates a puppet controller backed by {@code authority}.
     *
     * @param authority singleplayer authority adapter
     */
    public WorldPuppetController(WorldAuthorityAdapter authority) {
        this.authority = Objects.requireNonNull(authority, "authority");
    }

    /**
     * @return deterministic pose lock state.
     */
    public PoseLockState poseLockState() {
        return poseLockState;
    }

    /**
     * @return full-state undo snapshot journal.
     */
    public UndoSnapshotJournal undoJournal() {
        return undoJournal;
    }

    /**
     * Applies a built-in {@link ScenarioPresetCatalog.ScenarioPreset} using a safe open-air vantage
     * (keeping the current open-air vantage in the same dimension or finding an open cavern/surface
     * in another dimension), clearing any previous temporary immersion pocket first.
     */
    public synchronized ActionOutcome applyScenario(ScenarioPresetCatalog.ScenarioPreset preset) {
        Objects.requireNonNull(preset, "preset");
        ActionOutcome guard = requireSingleplayer();
        if (guard != null) {
            return guard;
        }
        undoJournal.capturePlayerIfAbsent(authority.capturePlayerSnapshot());
        undoJournal.captureWorldEnvIfAbsent(authority.captureWorldEnvSnapshot());
        clearActiveImmersionPocket();
        PoseLockState.PoseSpec resolved =
                authority.resolveScenarioPose(preset.pose(), undoJournal.originalPlayer());
        return applyPoseLock(resolved != null ? resolved : preset.pose());
    }

    /**
     * Engages deterministic Pose Lock, captures pre-session player &amp; environment snapshots,
     * teleports the player authoritatively, and freezes jitter/time/weather/ticks.
     *
     * @param pose target pose spec
     * @return outcome
     */
    public synchronized ActionOutcome applyPoseLock(PoseLockState.PoseSpec pose) {
        Objects.requireNonNull(pose, "pose");
        ActionOutcome guard = requireSingleplayer();
        if (guard != null) {
            return guard;
        }
        undoJournal.capturePlayerIfAbsent(authority.capturePlayerSnapshot());
        undoJournal.captureWorldEnvIfAbsent(authority.captureWorldEnvSnapshot());
        clearActiveImmersionPocket();

        authority.applyWorldTimeWeatherAndFreeze(
                pose.timeOfDay(), pose.weather(), pose.tickFreeze());
        if (pose.dimension() != null && !pose.dimension().isBlank()) {
            authority.teleportPlayerAuthoritative(
                    pose.dimension(), pose.x(), pose.y(), pose.z(), pose.yaw(), pose.pitch());
        } else {
            authority.teleportPlayerAuthoritative(
                    pose.x(), pose.y(), pose.z(), pose.yaw(), pose.pitch());
        }
        if (pose.biome() != null && !pose.biome().isBlank()) {
            int cx = (int) Math.floor(pose.x());
            int cy = (int) Math.floor(pose.y());
            int cz = (int) Math.floor(pose.z());
            int minX = cx - 24;
            int minY = Math.max(-64, cy - 16);
            int minZ = cz - 24;
            int maxX = cx + 24;
            int maxY = Math.min(319, cy + 16);
            int maxZ = cz + 24;
            String origDim =
                    (pose.dimension() != null && !pose.dimension().isBlank())
                            ? pose.dimension()
                            : authority.activeDimensionId();
            String origBiome = authority.captureBiomeAt(cx, cy, cz);
            undoJournal.recordBiomeOverride(
                    new UndoSnapshotJournal.BiomeSnapshot(
                            origDim, minX, minY, minZ, maxX, maxY, maxZ, origBiome));
            authority.applyBiomeOverride(minX, minY, minZ, maxX, maxY, maxZ, pose.biome().trim());
        }
        if (pose.immersion() != null
                && !pose.immersion().isBlank()
                && !"none".equalsIgnoreCase(pose.immersion().trim())) {
            applyImmersionPocket(pose.x(), pose.y(), pose.z(), pose.immersion().trim());
        }
        if (pose.statusEffects() != null && !pose.statusEffects().isEmpty()) {
            undoJournal.captureStatusEffectsIfAbsent(authority.captureStatusEffectsSnapshot());
            authority.applyStatusEffects(pose.statusEffects());
            scenarioEffectsOverridden = true;
        } else if (scenarioEffectsOverridden) {
            UndoSnapshotJournal.StatusEffectsSnapshot origEffects =
                    undoJournal.originalStatusEffectsSnapshot();
            authority.restoreStatusEffectsSnapshot(origEffects);
            scenarioEffectsOverridden = false;
        }
        poseLockState.lock(
                pose, pose.frozenElapsedSeconds() != null ? pose.frozenElapsedSeconds() : 0.0f);
        authority.applyClientPoseLock(pose);
        return ActionOutcome.success("Pose locked");
    }

    private void clearActiveImmersionPocket() {
        if (activeImmersionOriginals.isEmpty()) {
            return;
        }
        undoJournal.restoreTemporaryFluidPocket(
                List.copyOf(activeImmersionOriginals), authority.rollbackApplier());
        activeImmersionOriginals.clear();
    }

    private void applyImmersionPocket(double x, double y, double z, String immersion) {
        String blockSpec =
                switch (immersion.toLowerCase(Locale.ROOT)) {
                    case "water" -> "minecraft:water[level=0]";
                    case "lava" -> "minecraft:lava[level=0]";
                    case "powder_snow" -> "minecraft:powder_snow";
                    default -> null;
                };
        if (blockSpec == null) {
            return;
        }
        // Freeze ticks first so non-spreading fluid pocket stays strictly contained
        authority.applyWorldTimeWeatherAndFreeze(null, null, true);
        int cx = (int) Math.floor(x);
        int eyeY = (int) Math.floor(y + 1.62);
        int cz = (int) Math.floor(z);
        boolean isFluid = isFluidSpec(blockSpec);
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    int bx = cx + dx;
                    int by = eyeY + dy;
                    int bz = cz + dz;
                    UndoSnapshotJournal.BlockSnapshot pre =
                            authority.captureBlockSnapshot(bx, by, bz, isFluid);
                    activeImmersionOriginals.add(pre);
                    undoJournal.captureBlockIfAbsent(pre);
                    authority.setBlockAuthoritative(bx, by, bz, blockSpec, false);
                }
            }
        }
    }

    /**
     * Releases Pose Lock without rolling back world blocks, restoring pre-lock client camera
     * options.
     */
    public synchronized ActionOutcome unlockPose() {
        boolean wasLocked = poseLockState.isLocked();
        poseLockState.unlock();
        UndoSnapshotJournal.PlayerSnapshot orig = undoJournal.originalPlayer();
        if (wasLocked && orig != null) {
            authority.restoreClientCameraOptions(orig);
        }
        return ActionOutcome.success("Pose unlocked");
    }

    /**
     * Re-applies zero residual {@code partialTick} motion each tick/frame while Pose Lock is
     * engaged.
     */
    public void maintainPoseLockTick() {
        PoseLockState.PoseSpec active = poseLockState.activePose();
        if (poseLockState.isLocked() && active != null) {
            authority.applyClientPoseLock(active);
        }
    }

    /**
     * Executes a singleplayer server command with level-4 authority (hard-blocked on multiplayer).
     *
     * @param command raw command string (with or without leading {@code /})
     * @return outcome
     */
    public synchronized ActionOutcome executeServerCommand(String command) {
        ActionOutcome guard = requireSingleplayer();
        if (guard != null) {
            return guard;
        }
        if (command == null || command.isBlank()) {
            return ActionOutcome.error("INVALID_COMMAND", "Command must not be blank");
        }
        undoJournal.capturePlayerIfAbsent(authority.capturePlayerSnapshot());
        undoJournal.captureWorldEnvIfAbsent(authority.captureWorldEnvSnapshot());
        String normalized = command.trim();
        if (normalized.startsWith("/")) {
            normalized = normalized.substring(1).trim();
        }
        authority.executeLevel4Command(normalized);
        return ActionOutcome.success("Executed: " + normalized);
    }

    /**
     * Records the existing block/BlockEntity NBT into {@link UndoSnapshotJournal} and places {@code
     * blockStateSpec} authoritatively on the integrated server.
     */
    public synchronized ActionOutcome placeBlock(
            int x, int y, int z, String blockStateSpec, boolean updateNeighbors) {
        ActionOutcome guard = requireSingleplayer();
        if (guard != null) {
            return guard;
        }
        boolean isFluid = isFluidSpec(blockStateSpec);
        undoJournal.captureBlockIfAbsent(authority.captureBlockSnapshot(x, y, z, isFluid));
        authority.setBlockAuthoritative(x, y, z, blockStateSpec, updateNeighbors);
        return ActionOutcome.success("Placed " + blockStateSpec + " at " + x + "," + y + "," + z);
    }

    /**
     * Breaks the block at {@code (x, y, z)} (replaces with {@code minecraft:air}) while journaling
     * undo state.
     */
    public ActionOutcome breakBlock(int x, int y, int z) {
        return placeBlock(x, y, z, "minecraft:air", true);
    }

    /**
     * Equips either a hotbar slot index ({@code "0".."8"}) or an item ID (placed into the active
     * hotbar slot while journaling the original slot item).
     */
    public synchronized ActionOutcome equipItem(String itemIdOrSlot) {
        ActionOutcome guard = requireSingleplayer();
        if (guard != null) {
            return guard;
        }
        if (itemIdOrSlot == null || itemIdOrSlot.isBlank()) {
            return ActionOutcome.error("INVALID_ITEM", "itemIdOrSlot must not be blank");
        }
        undoJournal.capturePlayerIfAbsent(authority.capturePlayerSnapshot());
        String trimmed = itemIdOrSlot.trim();
        try {
            int slot = Integer.parseInt(trimmed);
            if (slot >= 0 && slot <= 8) {
                authority.setSelectedHotbarSlot(slot);
                return ActionOutcome.success("Selected hotbar slot " + slot);
            }
        } catch (NumberFormatException _) {
            // Treat as item identifier
        }
        int slot = Math.max(0, Math.min(8, authority.selectedHotbarSlot()));
        undoJournal.captureInventorySlotIfAbsent(authority.captureInventorySlotSnapshot(slot));
        authority.setInventorySlotAuthoritative(slot, trimmed);
        return ActionOutcome.success("Equipped " + trimmed + " in slot " + slot);
    }

    /**
     * Spawns a test entity authoritatively (optionally {@code NoAI}) and journals its UUID for
     * rollback.
     */
    public synchronized ActionOutcome spawnTestEntity(
            String entityId, double x, double y, double z, boolean noAi) {
        ActionOutcome guard = requireSingleplayer();
        if (guard != null) {
            return guard;
        }
        if (entityId == null || entityId.isBlank()) {
            return ActionOutcome.error("INVALID_ENTITY", "entityId must not be blank");
        }
        UUID id = authority.spawnEntityAuthoritative(entityId.trim(), x, y, z, noAi);
        if (id == null) {
            return ActionOutcome.error("SPAWN_FAILED", "Failed to spawn entity: " + entityId);
        }
        undoJournal.recordSpawnedEntity(id);
        return ActionOutcome.success(id.toString());
    }

    /** Triggers an authoritative attack on a matching entity by UUID or type ID. */
    public synchronized ActionOutcome attackEntity(String entityIdOrUuid) {
        ActionOutcome guard = requireSingleplayer();
        if (guard != null) {
            return guard;
        }
        boolean hit = authority.attackEntityAuthoritative(entityIdOrUuid);
        return hit
                ? ActionOutcome.success("Attacked entity " + entityIdOrUuid)
                : ActionOutcome.error(
                        "ENTITY_NOT_FOUND", "No matching entity found: " + entityIdOrUuid);
    }

    /**
     * Forces a chunk to remain loaded on the integrated server and journals it for unforcing on
     * rollback.
     */
    public synchronized ActionOutcome forceLoadChunk(int chunkX, int chunkZ) {
        ActionOutcome guard = requireSingleplayer();
        if (guard != null) {
            return guard;
        }
        String dim = authority.activeDimensionId();
        authority.setChunkForced(dim, chunkX, chunkZ, true);
        undoJournal.recordForcedChunk(dim, chunkX, chunkZ);
        return ActionOutcome.success("Forced chunk " + chunkX + "," + chunkZ);
    }

    /** Engages server tick-freeze while journaling pre-session world environment. */
    public synchronized ActionOutcome setTickFrozen(boolean frozen) {
        ActionOutcome guard = requireSingleplayer();
        if (guard != null) {
            return guard;
        }
        undoJournal.captureWorldEnvIfAbsent(authority.captureWorldEnvSnapshot());
        authority.applyWorldTimeWeatherAndFreeze(null, null, frozen);
        return ActionOutcome.success("Tick frozen=" + frozen);
    }

    /**
     * Records a temporary VoxelC config override key/original value for automatic rollback
     * restoration.
     */
    public void recordConfigOverride(String key, Object originalValue) {
        undoJournal.captureConfigOverrideIfAbsent(key, originalValue);
    }

    /**
     * Releases Pose Lock and rolls back all recorded blocks, BlockEntity NBT, entities, inventory,
     * player pose/options, world environment, forced chunks, and config overrides idempotently.
     */
    public synchronized RollbackOutcome rollbackAll() {
        if (!authority.hasSingleplayerServer()) {
            return new RollbackOutcome(
                    false,
                    new UndoSnapshotJournal.RollbackSummary(0, 0, 0, 0, 0, false, false),
                    "Singleplayer IntegratedServer unavailable for rollback");
        }
        poseLockState.unlock();
        activeImmersionOriginals.clear();
        scenarioEffectsOverridden = false;
        UndoSnapshotJournal.RollbackSummary summary =
                undoJournal.rollback(authority.rollbackApplier());
        return new RollbackOutcome(true, summary, "");
    }

    private ActionOutcome requireSingleplayer() {
        if (!authority.hasSingleplayerServer()) {
            return ActionOutcome.error(
                    ERR_MULTIPLAYER_FORBIDDEN,
                    "World mutations are hard-blocked outside singleplayer IntegratedServer");
        }
        return null;
    }

    private static boolean isFluidSpec(String spec) {
        if (spec == null) {
            return false;
        }
        String lower = spec.toLowerCase(Locale.ROOT);
        return lower.contains("water") || lower.contains("lava");
    }
}
