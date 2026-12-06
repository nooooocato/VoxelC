package dev.voxelc.adapter.automation;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.voxelc.adapter.control.VoxelCControlController;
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
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.saveddata.WeatherData;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.Vec3;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Live Minecraft 26.3 {@link WorldPuppetController.WorldAuthorityAdapter} executing all world,
 * block, BlockEntity NBT, entity, player, and environment mutations strictly through the local
 * {@link IntegratedServer} with level-4 owner authority (never mutating {@code options.txt}).
 */
public final class MinecraftWorldAuthorityAdapter implements WorldPuppetController.WorldAuthorityAdapter {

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

    @Override
    public UndoSnapshotJournal.PlayerSnapshot capturePlayerSnapshot() {
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.player == null) {
            return new UndoSnapshotJournal.PlayerSnapshot(
                    0, 64, 0, 0, 0, "CREATIVE", true, false, true, 0, "FIRST_PERSON", 70, true, 1.0);
        }
        LocalPlayer clientPlayer = mc.player;
        String gameMode = "CREATIVE";
        boolean mayfly = clientPlayer.getAbilities().mayfly;
        boolean flying = clientPlayer.getAbilities().flying;
        boolean invuln = clientPlayer.getAbilities().invulnerable;
        int selectedSlot = clientPlayer.getInventory().getSelectedSlot();
        IntegratedServer server = mc.getSingleplayerServer();
        if (server != null) {
            ServerPlayer sp = primaryServerPlayer(server);
            if (sp != null) {
                gameMode = sp.gameMode.getGameModeForPlayer().name();
                Abilities ab = sp.getAbilities();
                mayfly = ab.mayfly;
                flying = ab.flying;
                invuln = ab.invulnerable;
                selectedSlot = sp.getInventory().getSelectedSlot();
            }
        }
        return new UndoSnapshotJournal.PlayerSnapshot(
                clientPlayer.getX(),
                clientPlayer.getY(),
                clientPlayer.getZ(),
                clientPlayer.getYRot(),
                clientPlayer.getXRot(),
                gameMode,
                mayfly,
                flying,
                invuln,
                selectedSlot,
                mc.options.getCameraType().name(),
                mc.options.fov().get(),
                mc.options.bobView().get(),
                mc.options.fovEffectScale().get());
    }

    @Override
    public UndoSnapshotJournal.WorldEnvSnapshot captureWorldEnvSnapshot() {
        IntegratedServer server = requireServer();
        return runOnServerSync(server, () -> {
            ServerLevel level = activeServerLevel(server);
            WeatherData weather = level.getWeatherData();
            GameRules rules = server.getGameRules();
            long dayTime = level.getLevelData().getGameTime();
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
    public UndoSnapshotJournal.BlockSnapshot captureBlockSnapshot(int x, int y, int z, boolean willBeFluid) {
        IntegratedServer server = requireServer();
        return runOnServerSync(server, () -> {
            ServerLevel level = activeServerLevel(server);
            BlockPos pos = new BlockPos(x, y, z);
            BlockState state = level.getBlockState(pos);
            BlockEntity be = level.getBlockEntity(pos);
            CompoundTag nbt = be != null ? be.saveWithFullMetadata(level.registryAccess()) : null;
            return new UndoSnapshotJournal.BlockSnapshot(
                    x, y, z,
                    BlockStateParser.serialize(state),
                    nbt != null ? nbt.toString() : null,
                    willBeFluid,
                    state,
                    nbt);
        });
    }

    @Override
    public String captureInventorySlot(int slot) {
        IntegratedServer server = requireServer();
        return runOnServerSync(server, () -> {
            ServerPlayer sp = primaryServerPlayer(server);
            if (sp == null) {
                return "minecraft:air";
            }
            ItemStack stack = sp.getInventory().getItem(slot);
            if (stack.isEmpty()) {
                return "minecraft:air";
            }
            Identifier key = BuiltInRegistries.ITEM.getKey(stack.getItem());
            return key + "#" + stack.getCount();
        });
    }

    @Override
    public int selectedHotbarSlot() {
        Minecraft mc = safeMinecraft();
        return mc != null && mc.player != null ? mc.player.getInventory().getSelectedSlot() : 0;
    }

    @Override
    public void applyClientPoseLock(PoseLockState.PoseSpec pose) {
        Minecraft mc = safeMinecraft();
        if (mc == null) {
            return;
        }
        Runnable apply = () -> {
            mc.options.bobView().set(false);
            mc.options.fovEffectScale().set(0.0);
            if (pose.fov() != null) {
                mc.options.fov().set(Math.max(30, Math.min(110, pose.fov())));
            }
            if (pose.cameraType() != null && !pose.cameraType().isBlank()) {
                try {
                    mc.options.setCameraType(CameraType.valueOf(pose.cameraType().trim().toUpperCase()));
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
    public void teleportPlayerAuthoritative(double x, double y, double z, float yaw, float pitch) {
        IntegratedServer server = requireServer();
        runOnServerSync(server, () -> {
            ServerPlayer sp = primaryServerPlayer(server);
            if (sp != null) {
                ServerLevel level = activeServerLevel(server);
                sp.teleportTo(level, x, y, z, Set.of(), yaw, pitch, true);
                sp.setDeltaMovement(Vec3.ZERO);
                sp.getAbilities().mayfly = true;
                sp.getAbilities().flying = true;
                sp.onUpdateAbilities();
            }
            return null;
        });
    }

    @Override
    public void applyWorldTimeWeatherAndFreeze(Long timeOfDay, String weather, Boolean freeze) {
        IntegratedServer server = requireServer();
        runOnServerSync(server, () -> {
            CommandSourceStack stack = ownerCommandStack(server);
            if (timeOfDay != null) {
                server.getGameRules().set(GameRules.ADVANCE_TIME, false, server);
                server.getCommands().performPrefixedCommand(stack, "time set " + Math.max(0L, timeOfDay));
            }
            if (weather != null && !weather.isBlank()) {
                server.getGameRules().set(GameRules.ADVANCE_WEATHER, false, server);
                String w = weather.trim().toLowerCase();
                if ("clear".equals(w) || "rain".equals(w) || "thunder".equals(w)) {
                    server.getCommands().performPrefixedCommand(stack, "weather " + w + " 1000000");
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
        runOnServerSync(server, () -> {
            server.getCommands().performPrefixedCommand(ownerCommandStack(server), command);
            return null;
        });
    }

    @Override
    public void setBlockAuthoritative(int x, int y, int z, String blockStateSpec, boolean updateNeighbors) {
        IntegratedServer server = requireServer();
        runOnServerSync(server, () -> {
            ServerLevel level = activeServerLevel(server);
            BlockPos pos = new BlockPos(x, y, z);
            BlockState parsed = parseBlockState(level, blockStateSpec);
            int flags = updateNeighbors
                    ? Block.UPDATE_ALL
                    : (Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            level.setBlock(pos, parsed, flags);
            return null;
        });
    }

    @Override
    public void setInventorySlotAuthoritative(int slot, String itemSpec) {
        IntegratedServer server = requireServer();
        runOnServerSync(server, () -> {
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
    public UUID spawnEntityAuthoritative(String entityId, double x, double y, double z, boolean noAi) {
        IntegratedServer server = requireServer();
        return runOnServerSync(server, () -> {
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
        return runOnServerSync(server, () -> {
            ServerLevel level = activeServerLevel(server);
            ServerPlayer sp = primaryServerPlayer(server);
            if (sp == null || entityIdOrUuid == null || entityIdOrUuid.isBlank()) {
                return false;
            }
            Entity target = null;
            try {
                target = level.getEntityInAnyDimension(UUID.fromString(entityIdOrUuid.trim()));
            } catch (IllegalArgumentException _) {
                // Fallback to type identifier match
            }
            if (target == null) {
                Identifier wanted = Identifier.tryParse(entityIdOrUuid.trim());
                if (wanted != null) {
                    for (Entity candidate : level.getAllEntities()) {
                        if (candidate != sp && wanted.equals(BuiltInRegistries.ENTITY_TYPE.getKey(candidate.getType()))) {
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
        IntegratedServer server = requireServer();
        runOnServerSync(server, () -> {
            activeServerLevel(server).setChunkForced(chunkX, chunkZ, forced);
            return null;
        });
    }

    @Override
    public UndoSnapshotJournal.RollbackApplier rollbackApplier() {
        return new UndoSnapshotJournal.RollbackApplier() {
            @Override
            public void clearFluidBlock(int x, int y, int z) {
                IntegratedServer server = requireServer();
                runOnServerSync(server, () -> {
                    ServerLevel level = activeServerLevel(server);
                    level.setBlock(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState(),
                            Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    return null;
                });
            }

            @Override
            public void restoreBlock(UndoSnapshotJournal.BlockSnapshot snapshot) {
                IntegratedServer server = requireServer();
                runOnServerSync(server, () -> {
                    ServerLevel level = activeServerLevel(server);
                    BlockPos pos = new BlockPos(snapshot.x(), snapshot.y(), snapshot.z());
                    BlockState state = snapshot.nativeState() instanceof BlockState bs
                            ? bs
                            : parseBlockState(level, snapshot.blockStateId());
                    level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    if (snapshot.nativeNbt() instanceof CompoundTag tag) {
                        BlockEntity be = level.getBlockEntity(pos);
                        if (be != null) {
                            be.loadWithComponents(TagValueInput.create(
                                    ProblemReporter.DISCARDING, level.registryAccess(), tag));
                            be.setChanged();
                        }
                    }
                    return null;
                });
            }

            @Override
            public void removeSpawnedEntity(UUID entityUuid) {
                IntegratedServer server = requireServer();
                runOnServerSync(server, () -> {
                    Entity entity = activeServerLevel(server).getEntityInAnyDimension(entityUuid);
                    if (entity != null) {
                        entity.discard();
                    }
                    return null;
                });
            }

            @Override
            public void restoreInventorySlot(int slot, String itemSpec) {
                setInventorySlotAuthoritative(slot, itemSpec);
            }

            @Override
            public void restorePlayer(UndoSnapshotJournal.PlayerSnapshot p) {
                IntegratedServer server = requireServer();
                runOnServerSync(server, () -> {
                    ServerPlayer sp = primaryServerPlayer(server);
                    if (sp != null) {
                        try {
                            sp.setGameMode(GameType.valueOf(p.gameMode()));
                        } catch (IllegalArgumentException _) {
                            // Keep current mode
                        }
                        sp.getAbilities().mayfly = p.mayfly();
                        sp.getAbilities().flying = p.flying();
                        sp.getAbilities().invulnerable = p.invulnerable();
                        sp.onUpdateAbilities();
                        sp.teleportTo(activeServerLevel(server), p.x(), p.y(), p.z(), Set.of(), p.yaw(), p.pitch(), true);
                        sp.getInventory().setSelectedSlot(Math.max(0, Math.min(8, p.selectedHotbarSlot())));
                    }
                    return null;
                });
                Minecraft mc = safeMinecraft();
                if (mc != null) {
                    mc.execute(() -> {
                        mc.options.fov().set(p.fov());
                        mc.options.bobView().set(p.bobView());
                        mc.options.fovEffectScale().set(p.fovEffectScale());
                        try {
                            mc.options.setCameraType(CameraType.valueOf(p.cameraType()));
                        } catch (IllegalArgumentException _) {
                            // Ignore
                        }
                        if (mc.player != null) {
                            mc.player.getInventory().setSelectedSlot(Math.max(0, Math.min(8, p.selectedHotbarSlot())));
                        }
                    });
                }
            }

            @Override
            public void restoreWorldEnv(UndoSnapshotJournal.WorldEnvSnapshot env) {
                IntegratedServer server = requireServer();
                runOnServerSync(server, () -> {
                    ServerLevel level = activeServerLevel(server);
                    WeatherData weather = level.getWeatherData();
                    weather.setClearWeatherTime(env.clearWeatherTime());
                    weather.setRainTime(env.rainTime());
                    weather.setThunderTime(env.thunderTime());
                    weather.setRaining(env.raining());
                    weather.setThundering(env.thundering());
                    GameRules rules = server.getGameRules();
                    rules.set(GameRules.ADVANCE_TIME, env.advanceTimeRule(), server);
                    rules.set(GameRules.ADVANCE_WEATHER, env.advanceWeatherRule(), server);
                    rules.set(GameRules.SPAWN_MOBS, env.spawnMobsRule(), server);
                    server.tickRateManager().setFrozen(env.tickFrozen());
                    return null;
                });
            }

            @Override
            public void restoreConfigOverrides(Map<String, Object> originals) {
                controlController.applyConfigPatch(originals);
            }

            @Override
            public void unforceChunk(int chunkX, int chunkZ) {
                setChunkForced(chunkX, chunkZ, false);
            }
        };
    }

    private static CommandSourceStack ownerCommandStack(IntegratedServer server) {
        return server.createCommandSourceStack()
                .withPermission(LevelBasedPermissionSet.OWNER)
                .withSuppressedOutput();
    }

    private static BlockState parseBlockState(ServerLevel level, String spec) {
        if (spec == null || spec.isBlank()) {
            return Blocks.AIR.defaultBlockState();
        }
        try {
            var blockLookup = level.registryAccess().lookupOrThrow(Registries.BLOCK);
            return BlockStateParser.parseForBlock(blockLookup, spec.trim(), false).blockState();
        } catch (CommandSyntaxException | RuntimeException _) {
            Identifier id = Identifier.tryParse(spec.trim());
            if (id != null) {
                return BuiltInRegistries.BLOCK.getOptional(id)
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

    private static ServerLevel activeServerLevel(IntegratedServer server) {
        ServerPlayer sp = primaryServerPlayer(server);
        if (sp != null && sp.level() instanceof ServerLevel sl) {
            return sl;
        }
        return server.overworld();
    }

    private static ServerPlayer primaryServerPlayer(IntegratedServer server) {
        var players = server.getPlayerList().getPlayers();
        return players.isEmpty() ? null : players.getFirst();
    }

    private static IntegratedServer requireServer() {
        Minecraft mc = safeMinecraft();
        IntegratedServer server = mc != null ? mc.getSingleplayerServer() : null;
        if (server == null) {
            throw new IllegalStateException("Singleplayer IntegratedServer is not running");
        }
        return server;
    }

    private static <T> T runOnServerSync(IntegratedServer server, Supplier<T> task) {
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

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }
}
