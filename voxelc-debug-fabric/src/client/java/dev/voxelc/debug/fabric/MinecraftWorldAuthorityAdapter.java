package dev.voxelc.debug.fabric;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.safeMinecraft;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.voxelc.adapter.control.VoxelCControlController;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.saveddata.WeatherData;
import net.minecraft.world.phys.Vec3;

/**
 * Live Minecraft 26.3 {@link WorldPuppetController.WorldAuthorityAdapter} executing all world,
 * block, BlockEntity NBT, entity, player, and environment mutations strictly through the local
 * {@link IntegratedServer} with level-4 owner authority (never mutating {@code options.txt}).
 */
public final class MinecraftWorldAuthorityAdapter
        implements WorldPuppetController.WorldAuthorityAdapter {

    private static final long SERVER_DISPATCH_TIMEOUT_SECONDS = 15L;
    private final VoxelCControlController controlController;

    /**
     * Creates a live singleplayer authority adapter.
     *
     * @param controlController VoxelC runtime control controller for config override rollback
     */
    public MinecraftWorldAuthorityAdapter(VoxelCControlController controlController) {
        this.controlController = Objects.requireNonNull(controlController, "controlController");
    }

    @Override
    public boolean hasSingleplayerServer() {
        Minecraft mc = safeMinecraft();
        return mc != null && mc.getSingleplayerServer() != null;
    }

    private record ClientCameraSnapshot(
            String cameraType,
            int fov,
            boolean bobView,
            double fovEffectScale,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            int selectedSlot,
            String dimension) {}

    private record ServerPlayerSnapshot(
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            String gameMode,
            boolean mayfly,
            boolean flying,
            boolean invuln,
            int selectedSlot,
            String dimension) {}

    @Override
    public UndoSnapshotJournal.PlayerSnapshot capturePlayerSnapshot() {
        Minecraft mc = safeMinecraft();
        if (mc == null) {
            return new UndoSnapshotJournal.PlayerSnapshot(
                    0,
                    64,
                    0,
                    0,
                    0,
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
        ClientCameraSnapshot clientSnap =
                runOnClientSync(
                        mc,
                        () -> {
                            LocalPlayer cp = mc.player;
                            String camType =
                                    mc.options != null
                                            ? mc.options.getCameraType().name()
                                            : "FIRST_PERSON";
                            int fov = mc.options != null ? mc.options.fov().get() : 70;
                            boolean bob = mc.options == null || mc.options.bobView().get();
                            double fovScale =
                                    mc.options != null ? mc.options.fovEffectScale().get() : 1.0;
                            String dim =
                                    mc.level != null
                                            ? mc.level.dimension().identifier().toString()
                                            : "minecraft:overworld";
                            if (cp == null) {
                                return new ClientCameraSnapshot(
                                        camType, fov, bob, fovScale, 0, 64, 0, 0, 0, 0, dim);
                            }
                            return new ClientCameraSnapshot(
                                    camType,
                                    fov,
                                    bob,
                                    fovScale,
                                    cp.getX(),
                                    cp.getY(),
                                    cp.getZ(),
                                    cp.getYRot(),
                                    cp.getXRot(),
                                    cp.getInventory().getSelectedSlot(),
                                    dim);
                        });
        IntegratedServer server = mc.getSingleplayerServer();
        ServerPlayerSnapshot serverSnap = null;
        if (server != null) {
            serverSnap =
                    runOnServerSync(
                            server,
                            () -> {
                                ServerPlayer sp = primaryServerPlayer(server);
                                if (sp == null) {
                                    return null;
                                }
                                Abilities ab = sp.getAbilities();
                                String dim = sp.level().dimension().identifier().toString();
                                return new ServerPlayerSnapshot(
                                        sp.getX(),
                                        sp.getY(),
                                        sp.getZ(),
                                        sp.getYRot(),
                                        sp.getXRot(),
                                        sp.gameMode.getGameModeForPlayer().name(),
                                        ab.mayfly,
                                        ab.flying,
                                        ab.invulnerable,
                                        sp.getInventory().getSelectedSlot(),
                                        dim);
                            });
        }
        if (serverSnap != null) {
            return new UndoSnapshotJournal.PlayerSnapshot(
                    serverSnap.x(),
                    serverSnap.y(),
                    serverSnap.z(),
                    serverSnap.yaw(),
                    serverSnap.pitch(),
                    serverSnap.gameMode(),
                    serverSnap.mayfly(),
                    serverSnap.flying(),
                    serverSnap.invuln(),
                    serverSnap.selectedSlot(),
                    clientSnap.cameraType(),
                    clientSnap.fov(),
                    clientSnap.bobView(),
                    clientSnap.fovEffectScale(),
                    serverSnap.dimension());
        }
        return new UndoSnapshotJournal.PlayerSnapshot(
                clientSnap.x(),
                clientSnap.y(),
                clientSnap.z(),
                clientSnap.yaw(),
                clientSnap.pitch(),
                "CREATIVE",
                true,
                false,
                true,
                clientSnap.selectedSlot(),
                clientSnap.cameraType(),
                clientSnap.fov(),
                clientSnap.bobView(),
                clientSnap.fovEffectScale(),
                clientSnap.dimension());
    }

    @Override
    public UndoSnapshotJournal.WorldEnvSnapshot captureWorldEnvSnapshot() {
        IntegratedServer server = requireServer();
        return runOnServerSync(
                server,
                () -> {
                    ServerLevel level = activeServerLevel(server);
                    WeatherData weather = level.getWeatherData();
                    GameRules rules = server.getGameRules();
                    long dayTime = level.getDefaultClockTime();
                    return new UndoSnapshotJournal.WorldEnvSnapshot(
                            dayTime,
                            weather.isRaining(),
                            weather.isThundering(),
                            weather.getClearWeatherTime(),
                            weather.getRainTime(),
                            weather.getThunderTime(),
                            Boolean.TRUE.equals(rules.get(GameRules.ADVANCE_TIME)),
                            Boolean.TRUE.equals(rules.get(GameRules.ADVANCE_WEATHER)),
                            Boolean.TRUE.equals(rules.get(GameRules.SPAWN_MOBS)),
                            server.tickRateManager().isFrozen());
                });
    }

    @Override
    public UndoSnapshotJournal.BlockSnapshot captureBlockSnapshot(
            int x, int y, int z, boolean willBeFluid) {
        IntegratedServer server = requireServer();
        return runOnServerSync(
                server,
                () -> {
                    ServerLevel level = activeServerLevel(server);
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    BlockEntity be = level.getBlockEntity(pos);
                    CompoundTag nbt =
                            be != null ? be.saveWithFullMetadata(level.registryAccess()) : null;
                    return new UndoSnapshotJournal.BlockSnapshot(
                            x,
                            y,
                            z,
                            BlockStateParser.serialize(state),
                            nbt != null ? nbt.toString() : null,
                            willBeFluid,
                            state,
                            nbt,
                            level.dimension().identifier().toString());
                });
    }

    @Override
    public String captureInventorySlot(int slot) {
        return captureInventorySlotSnapshot(slot).itemSpec();
    }

    @Override
    public UndoSnapshotJournal.InventorySlotSnapshot captureInventorySlotSnapshot(int slot) {
        IntegratedServer server = requireServer();
        return runOnServerSync(
                server,
                () -> {
                    ServerPlayer sp = primaryServerPlayer(server);
                    if (sp == null || slot < 0 || slot >= sp.getInventory().getContainerSize()) {
                        return new UndoSnapshotJournal.InventorySlotSnapshot(
                                slot, "minecraft:air", ItemStack.EMPTY);
                    }
                    ItemStack stack = sp.getInventory().getItem(slot);
                    if (stack.isEmpty()) {
                        return new UndoSnapshotJournal.InventorySlotSnapshot(
                                slot, "minecraft:air", ItemStack.EMPTY);
                    }
                    Identifier key = BuiltInRegistries.ITEM.getKey(stack.getItem());
                    return new UndoSnapshotJournal.InventorySlotSnapshot(
                            slot, key + "#" + stack.getCount(), stack.copy());
                });
    }

    void restoreInventorySlotSnapshotAuthoritative(
            UndoSnapshotJournal.InventorySlotSnapshot snapshot) {
        IntegratedServer server = requireServer();
        runOnServerSync(
                server,
                () -> {
                    ServerPlayer sp = primaryServerPlayer(server);
                    int slot = snapshot.slot();
                    if (sp != null && slot >= 0 && slot < sp.getInventory().getContainerSize()) {
                        ItemStack toRestore =
                                snapshot.nativeStack() instanceof ItemStack nativeCopy
                                        ? nativeCopy.copy()
                                        : parseItemStack(snapshot.itemSpec());
                        sp.getInventory().setItem(slot, toRestore);
                        sp.inventoryMenu.broadcastChanges();
                    }
                    return null;
                });
    }

    @Override
    public int selectedHotbarSlot() {
        Minecraft mc = safeMinecraft();
        if (mc == null) {
            return 0;
        }
        return runOnClientSync(
                mc, () -> mc.player != null ? mc.player.getInventory().getSelectedSlot() : 0);
    }

    @Override
    public void applyClientPoseLock(PoseLockState.PoseSpec pose) {
        Minecraft mc = safeMinecraft();
        if (mc == null) {
            return;
        }
        Runnable apply =
                () -> {
                    mc.options.bobView().set(false);
                    mc.options.fovEffectScale().set(0.0);
                    if (pose.fov() != null) {
                        mc.options.fov().set(Math.max(30, Math.min(110, pose.fov())));
                    }
                    if (pose.cameraType() != null && !pose.cameraType().isBlank()) {
                        try {
                            mc.options.setCameraType(
                                    CameraType.valueOf(
                                            pose.cameraType().trim().toUpperCase(Locale.ROOT)));
                        } catch (IllegalArgumentException _) {
                            // Ignore invalid perspective name
                        }
                    }
                    LocalPlayer player = mc.player;
                    if (player != null) {
                        player.setPos(pose.x(), pose.y(), pose.z());
                        player.xo = pose.x();
                        player.yo = pose.y();
                        player.zo = pose.z();
                        player.setYRot(pose.yaw());
                        player.setXRot(pose.pitch());
                        player.yRotO = pose.yaw();
                        player.xRotO = pose.pitch();
                        player.yHeadRot = pose.yaw();
                        player.yHeadRotO = pose.yaw();
                        player.setDeltaMovement(Vec3.ZERO);
                    }
                };
        if (mc.isSameThread()) {
            apply.run();
        } else {
            mc.execute(apply);
        }
    }

    @Override
    public void restoreClientCameraOptions(UndoSnapshotJournal.PlayerSnapshot original) {
        if (original == null) {
            return;
        }
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.options == null) {
            return;
        }
        Runnable restore =
                () -> {
                    mc.options.fov().set(Math.max(30, Math.min(110, original.fov())));
                    mc.options.bobView().set(original.bobView());
                    mc.options.fovEffectScale().set(original.fovEffectScale());
                    if (original.cameraType() != null && !original.cameraType().isBlank()) {
                        try {
                            mc.options.setCameraType(CameraType.valueOf(original.cameraType()));
                        } catch (IllegalArgumentException _) {
                            // Keep current perspective
                        }
                    }
                };
        if (mc.isSameThread()) {
            restore.run();
        } else {
            mc.execute(restore);
        }
    }

    @Override
    public void teleportPlayerAuthoritative(
            String dimension, double x, double y, double z, float yaw, float pitch) {
        IntegratedServer server = requireServer();
        runOnServerSync(
                server,
                () -> {
                    ServerPlayer sp = primaryServerPlayer(server);
                    if (sp != null) {
                        ServerLevel level =
                                MinecraftScenarioHelper.resolveDimensionLevel(
                                        server, dimension, activeServerLevel(server));
                        sp.teleportTo(level, x, y, z, Set.of(), yaw, pitch, true);
                        sp.setDeltaMovement(Vec3.ZERO);
                        sp.getAbilities().mayfly = true;
                        sp.getAbilities().flying = true;
                        sp.getAbilities().invulnerable = true;
                        sp.onUpdateAbilities();
                    }
                    return null;
                });
    }

    @Override
    public PoseLockState.PoseSpec resolveScenarioPose(
            PoseLockState.PoseSpec presetPose, UndoSnapshotJournal.PlayerSnapshot originalPlayer) {
        IntegratedServer server = requireServer();
        return runOnServerSync(
                server,
                () ->
                        MinecraftScenarioHelper.findSafeOpenAirPose(
                                server, primaryServerPlayer(server), presetPose, originalPlayer));
    }

    @Override
    public String activeDimensionId() {
        IntegratedServer server = requireServer();
        return runOnServerSync(
                server, () -> activeServerLevel(server).dimension().identifier().toString());
    }

    @Override
    public String captureBiomeAt(int x, int y, int z) {
        IntegratedServer server = requireServer();
        return runOnServerSync(
                server,
                () -> MinecraftScenarioHelper.captureBiomeAt(activeServerLevel(server), x, y, z));
    }

    @Override
    public void applyBiomeOverride(
            int minX, int minY, int minZ, int maxX, int maxY, int maxZ, String biomeId) {
        IntegratedServer server = requireServer();
        runOnServerSync(
                server,
                () -> {
                    String dim = activeServerLevel(server).dimension().identifier().toString();
                    MinecraftScenarioHelper.applyBiomeFillAndRefresh(
                            server,
                            dim,
                            minX,
                            minY,
                            minZ,
                            maxX,
                            maxY,
                            maxZ,
                            biomeId,
                            safeMinecraft());
                    return null;
                });
    }

    @Override
    public List<String> captureStatusEffects() {
        IntegratedServer server = requireServer();
        return runOnServerSync(
                server,
                () -> MinecraftScenarioHelper.captureActiveEffectIds(primaryServerPlayer(server)));
    }

    @Override
    public UndoSnapshotJournal.StatusEffectsSnapshot captureStatusEffectsSnapshot() {
        IntegratedServer server = requireServer();
        return runOnServerSync(
                server,
                () -> {
                    ServerPlayer sp = primaryServerPlayer(server);
                    return new UndoSnapshotJournal.StatusEffectsSnapshot(
                            MinecraftScenarioHelper.captureActiveEffectIds(sp),
                            MinecraftScenarioHelper.captureActiveEffectInstances(sp));
                });
    }

    @Override
    public void applyStatusEffects(List<String> effectIds) {
        IntegratedServer server = requireServer();
        runOnServerSync(
                server,
                () -> {
                    MinecraftScenarioHelper.replaceStatusEffects(
                            primaryServerPlayer(server), effectIds);
                    return null;
                });
    }

    @Override
    public void restoreStatusEffectsSnapshot(UndoSnapshotJournal.StatusEffectsSnapshot snapshot) {
        IntegratedServer server = requireServer();
        runOnServerSync(
                server,
                () -> {
                    MinecraftScenarioHelper.restoreStatusEffectSnapshot(
                            primaryServerPlayer(server), snapshot);
                    return null;
                });
    }

    @Override
    public void applyWorldTimeWeatherAndFreeze(Long timeOfDay, String weather, Boolean freeze) {
        IntegratedServer server = requireServer();
        runOnServerSync(
                server,
                () -> {
                    CommandSourceStack stack = ownerCommandStack(server);
                    ServerLevel level = activeServerLevel(server);
                    if (timeOfDay != null) {
                        server.getGameRules().set(GameRules.ADVANCE_TIME, false, server);
                        server.getCommands()
                                .performPrefixedCommand(
                                        stack, "time set " + Math.max(0L, timeOfDay));
                    }
                    if (weather != null && !weather.isBlank()) {
                        server.getGameRules().set(GameRules.ADVANCE_WEATHER, false, server);
                        String w = weather.trim().toLowerCase(Locale.ROOT);
                        if ("clear".equals(w) || "rain".equals(w) || "thunder".equals(w)) {
                            server.getCommands()
                                    .performPrefixedCommand(stack, "weather " + w + " 1000000");
                            MinecraftScenarioHelper.syncWeatherLevelsImmediately(
                                    level,
                                    safeMinecraft(),
                                    !"clear".equals(w),
                                    "thunder".equals(w));
                        }
                    }
                    if (freeze != null) {
                        server.tickRateManager().setFrozen(freeze);
                    }
                    return null;
                });
    }

    @Override
    public void executeLevel4Command(String command) {
        IntegratedServer server = requireServer();
        runOnServerSync(
                server,
                () -> {
                    server.getCommands().performPrefixedCommand(ownerCommandStack(server), command);
                    return null;
                });
    }

    @Override
    public void setBlockAuthoritative(
            int x, int y, int z, String blockStateSpec, boolean updateNeighbors) {
        IntegratedServer server = requireServer();
        runOnServerSync(
                server,
                () -> {
                    ServerLevel level = activeServerLevel(server);
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState parsed = parseBlockState(level, blockStateSpec);
                    int flags =
                            updateNeighbors
                                    ? Block.UPDATE_ALL
                                    : (Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    level.setBlock(pos, parsed, flags);
                    return null;
                });
    }

    @Override
    public void setInventorySlotAuthoritative(int slot, String itemSpec) {
        IntegratedServer server = requireServer();
        runOnServerSync(
                server,
                () -> {
                    ServerPlayer sp = primaryServerPlayer(server);
                    if (sp != null && slot >= 0 && slot < sp.getInventory().getContainerSize()) {
                        sp.getInventory().setItem(slot, parseItemStack(itemSpec));
                        sp.inventoryMenu.broadcastChanges();
                    }
                    return null;
                });
    }

    @Override
    public void setSelectedHotbarSlot(int slot) {
        Minecraft mc = safeMinecraft();
        if (mc != null && mc.player != null) {
            mc.execute(() -> {
                if (mc.player != null) {
                    mc.player.getInventory().setSelectedSlot(Math.max(0, Math.min(8, slot)));
                }
            });
        }
    }

    @Override
    public UUID spawnEntityAuthoritative(
            String entityId, double x, double y, double z, boolean noAi) {
        IntegratedServer server = requireServer();
        return runOnServerSync(
                server,
                () -> {
                    ServerLevel level = activeServerLevel(server);
                    Identifier id = Identifier.tryParse(entityId);
                    if (id == null) {
                        return null;
                    }
                    Optional<EntityType<?>> optType = BuiltInRegistries.ENTITY_TYPE.getOptional(id);
                    if (optType.isEmpty()) {
                        return null;
                    }
                    Entity entity = optType.get().create(level, EntitySpawnReason.COMMAND);
                    if (entity == null) {
                        return null;
                    }
                    entity.setPos(x, y, z);
                    if (noAi && entity instanceof Mob mob) {
                        mob.setNoAi(true);
                        mob.setPersistenceRequired();
                    }
                    return level.addFreshEntity(entity) ? entity.getUUID() : null;
                });
    }

    @Override
    public boolean attackEntityAuthoritative(String entityIdOrUuid) {
        IntegratedServer server = requireServer();
        return runOnServerSync(
                server,
                () -> {
                    ServerLevel level = activeServerLevel(server);
                    ServerPlayer sp = primaryServerPlayer(server);
                    if (sp == null || entityIdOrUuid == null || entityIdOrUuid.isBlank()) {
                        return false;
                    }
                    Entity target = null;
                    try {
                        target =
                                level.getEntityInAnyDimension(
                                        UUID.fromString(entityIdOrUuid.trim()));
                    } catch (IllegalArgumentException _) {
                        // Fallback to type identifier match
                    }
                    if (target == null) {
                        Identifier wanted = Identifier.tryParse(entityIdOrUuid.trim());
                        if (wanted != null) {
                            for (Entity candidate : level.getAllEntities()) {
                                if (candidate != sp
                                        && wanted.equals(
                                                BuiltInRegistries.ENTITY_TYPE.getKey(
                                                        candidate.getType()))) {
                                    target = candidate;
                                    break;
                                }
                            }
                        }
                    }
                    if (target == null) {
                        return false;
                    }
                    sp.attack(target);
                    return true;
                });
    }

    @Override
    public void setChunkForced(int chunkX, int chunkZ, boolean forced) {
        setChunkForced(null, chunkX, chunkZ, forced);
    }

    @Override
    public void setChunkForced(String dimension, int chunkX, int chunkZ, boolean forced) {
        IntegratedServer server = requireServer();
        runOnServerSync(
                server,
                () -> {
                    ServerLevel level =
                            MinecraftScenarioHelper.resolveDimensionLevel(
                                    server, dimension, activeServerLevel(server));
                    level.setChunkForced(chunkX, chunkZ, forced);
                    return null;
                });
    }

    @Override
    public UndoSnapshotJournal.RollbackApplier rollbackApplier() {
        return new MinecraftRollbackApplier(this, controlController);
    }

    static CommandSourceStack ownerCommandStack(IntegratedServer server) {
        return server.createCommandSourceStack()
                .withPermission(LevelBasedPermissionSet.OWNER)
                .withSuppressedOutput();
    }

    static BlockState parseBlockState(ServerLevel level, String spec) {
        if (spec == null || spec.isBlank()) {
            return Blocks.AIR.defaultBlockState();
        }
        try {
            var blockLookup = level.registryAccess().lookupOrThrow(Registries.BLOCK);
            return BlockStateParser.parseForBlock(blockLookup, spec.trim(), false).blockState();
        } catch (CommandSyntaxException | RuntimeException _) {
            Identifier id = Identifier.tryParse(spec.trim());
            if (id != null) {
                return BuiltInRegistries.BLOCK
                        .getOptional(id)
                        .map(Block::defaultBlockState)
                        .orElse(Blocks.AIR.defaultBlockState());
            }
            return Blocks.AIR.defaultBlockState();
        }
    }

    private static ItemStack parseItemStack(String itemSpec) {
        if (itemSpec == null || itemSpec.isBlank() || "minecraft:air".equals(itemSpec)) {
            return ItemStack.EMPTY;
        }
        String idPart = itemSpec.trim();
        int count = 1;
        int hash = idPart.indexOf('#');
        if (hash > 0) {
            try {
                count = Math.max(1, Integer.parseInt(idPart.substring(hash + 1).trim()));
            } catch (NumberFormatException _) {
                count = 1;
            }
            idPart = idPart.substring(0, hash).trim();
        }
        Identifier id = Identifier.tryParse(idPart);
        if (id == null) {
            return ItemStack.EMPTY;
        }
        final int finalCount = count;
        Optional<Item> opt = BuiltInRegistries.ITEM.getOptional(id);
        return opt.map(item -> new ItemStack(item, finalCount)).orElse(ItemStack.EMPTY);
    }

    static ServerLevel activeServerLevel(IntegratedServer server) {
        ServerPlayer sp = primaryServerPlayer(server);
        if (sp != null && sp.level() instanceof ServerLevel sl) {
            return sl;
        }
        return server.overworld();
    }

    static ServerPlayer primaryServerPlayer(IntegratedServer server) {
        var players = server.getPlayerList().getPlayers();
        return players.isEmpty() ? null : players.getFirst();
    }

    static IntegratedServer requireServer() {
        Minecraft mc = safeMinecraft();
        IntegratedServer server = mc != null ? mc.getSingleplayerServer() : null;
        if (server == null) {
            throw new IllegalStateException("Singleplayer IntegratedServer is not running");
        }
        return server;
    }

    static <T> T runOnClientSync(Minecraft mc, Supplier<T> task) {
        if (mc.isSameThread()) {
            return task.get();
        }
        try {
            return mc.submit(task).get(SERVER_DISPATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Client-thread puppet task failed", e);
        }
    }

    static <T> T runOnServerSync(IntegratedServer server, Supplier<T> task) {
        if (server.isSameThread()) {
            return task.get();
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        server.execute(() -> {
            try {
                future.complete(task.get());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        try {
            return future.get(SERVER_DISPATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Server-thread puppet task failed", e);
        }
    }
}
