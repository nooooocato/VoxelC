package dev.voxelc.debug.fabric;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.safeMinecraft;

import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.DebugViewMode;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.saveddata.WeatherData;
import net.minecraft.world.level.storage.TagValueInput;

/**
 * Singleplayer server/client {@link UndoSnapshotJournal.RollbackApplier} restoring blocks,
 * entities, inventory, player state, dimension, biome overrides, status effects, world environment,
 * and config overrides recorded by {@link MinecraftWorldAuthorityAdapter}.
 */
final class MinecraftRollbackApplier implements UndoSnapshotJournal.RollbackApplier {

    private final MinecraftWorldAuthorityAdapter host;
    private final VoxelCControlController controlController;

    MinecraftRollbackApplier(
            MinecraftWorldAuthorityAdapter host, VoxelCControlController controlController) {
        this.host = Objects.requireNonNull(host, "host");
        this.controlController = Objects.requireNonNull(controlController, "controlController");
    }

    @Override
    public void clearFluidBlock(int x, int y, int z) {
        clearFluidBlock(null, x, y, z);
    }

    @Override
    public void clearFluidBlock(String dimension, int x, int y, int z) {
        IntegratedServer server = MinecraftWorldAuthorityAdapter.requireServer();
        MinecraftWorldAuthorityAdapter.runOnServerSync(
                server,
                () -> {
                    ServerLevel level =
                            MinecraftScenarioHelper.resolveDimensionLevel(
                                    server,
                                    dimension,
                                    MinecraftWorldAuthorityAdapter.activeServerLevel(server));
                    level.setBlock(
                            new BlockPos(x, y, z),
                            Blocks.AIR.defaultBlockState(),
                            Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    return null;
                });
    }

    @Override
    public void restoreBlock(UndoSnapshotJournal.BlockSnapshot snapshot) {
        IntegratedServer server = MinecraftWorldAuthorityAdapter.requireServer();
        MinecraftWorldAuthorityAdapter.runOnServerSync(
                server,
                () -> {
                    ServerLevel level =
                            MinecraftScenarioHelper.resolveDimensionLevel(
                                    server,
                                    snapshot.dimension(),
                                    MinecraftWorldAuthorityAdapter.activeServerLevel(server));
                    BlockPos pos = new BlockPos(snapshot.x(), snapshot.y(), snapshot.z());
                    BlockState state =
                            snapshot.nativeState() instanceof BlockState bs
                                    ? bs
                                    : MinecraftWorldAuthorityAdapter.parseBlockState(
                                            level, snapshot.blockStateId());
                    level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    if (snapshot.nativeNbt() instanceof CompoundTag tag) {
                        BlockEntity be = level.getBlockEntity(pos);
                        if (be != null) {
                            be.loadWithComponents(
                                    TagValueInput.create(
                                            ProblemReporter.DISCARDING,
                                            level.registryAccess(),
                                            tag));
                            be.setChanged();
                        }
                    }
                    return null;
                });
    }

    @Override
    public void removeSpawnedEntity(UUID entityUuid) {
        IntegratedServer server = MinecraftWorldAuthorityAdapter.requireServer();
        MinecraftWorldAuthorityAdapter.runOnServerSync(
                server,
                () -> {
                    Entity entity =
                            MinecraftWorldAuthorityAdapter.activeServerLevel(server)
                                    .getEntityInAnyDimension(entityUuid);
                    if (entity != null) {
                        entity.discard();
                    }
                    return null;
                });
    }

    @Override
    public void restoreInventorySlot(int slot, String itemSpec) {
        host.setInventorySlotAuthoritative(slot, itemSpec);
    }

    @Override
    public void restoreInventorySlot(UndoSnapshotJournal.InventorySlotSnapshot snapshot) {
        host.restoreInventorySlotSnapshotAuthoritative(snapshot);
    }

    @Override
    public void restorePlayer(UndoSnapshotJournal.PlayerSnapshot p) {
        IntegratedServer server = MinecraftWorldAuthorityAdapter.requireServer();
        MinecraftWorldAuthorityAdapter.runOnServerSync(
                server,
                () -> {
                    ServerPlayer sp = MinecraftWorldAuthorityAdapter.primaryServerPlayer(server);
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
                        ServerLevel targetLevel =
                                MinecraftScenarioHelper.resolveDimensionLevel(
                                        server,
                                        p.dimension(),
                                        MinecraftWorldAuthorityAdapter.activeServerLevel(server));
                        sp.teleportTo(
                                targetLevel,
                                p.x(),
                                p.y(),
                                p.z(),
                                Set.of(),
                                p.yaw(),
                                p.pitch(),
                                true);
                        sp.getInventory()
                                .setSelectedSlot(Math.max(0, Math.min(8, p.selectedHotbarSlot())));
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
                    mc.player
                            .getInventory()
                            .setSelectedSlot(Math.max(0, Math.min(8, p.selectedHotbarSlot())));
                }
            });
        }
    }

    @Override
    public void restoreWorldEnv(UndoSnapshotJournal.WorldEnvSnapshot env) {
        IntegratedServer server = MinecraftWorldAuthorityAdapter.requireServer();
        MinecraftWorldAuthorityAdapter.runOnServerSync(
                server,
                () -> {
                    ServerLevel level = MinecraftWorldAuthorityAdapter.activeServerLevel(server);
                    server.getCommands()
                            .performPrefixedCommand(
                                    MinecraftWorldAuthorityAdapter.ownerCommandStack(server),
                                    "time set " + Math.max(0L, env.dayTime()));
                    WeatherData weather = level.getWeatherData();
                    weather.setClearWeatherTime(env.clearWeatherTime());
                    weather.setRainTime(env.rainTime());
                    weather.setThunderTime(env.thunderTime());
                    weather.setRaining(env.raining());
                    weather.setThundering(env.thundering());
                    MinecraftScenarioHelper.syncWeatherLevelsImmediately(
                            level, safeMinecraft(), env.raining(), env.thundering());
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
        if (originals == null || originals.isEmpty()) {
            return;
        }
        int[] bits = new int[ConfigKey.COUNT];
        long mask = 0L;
        for (Map.Entry<String, Object> entry : originals.entrySet()) {
            ConfigKey key = ConfigKey.byApiKey(entry.getKey());
            Object val = entry.getValue();
            if (key == null || val == null || !key.isSessionMutable()) {
                continue;
            }
            int raw =
                    switch (key.kind()) {
                        case INT -> ((Number) val).intValue();
                        case FLOAT -> Float.floatToRawIntBits(((Number) val).floatValue());
                        case BOOL -> Boolean.TRUE.equals(val) ? 1 : 0;
                        case ENUM ->
                                val instanceof DebugViewMode m
                                        ? m.ordinal()
                                        : DebugViewMode.fromNameIgnoreCase(String.valueOf(val))
                                                .orElse(DebugViewMode.SHADED)
                                                .ordinal();
                    };
            bits[key.ordinal()] = raw;
            mask |= key.bit();
        }
        if (mask != 0L) {
            controlController.applyConfigRawPatch(bits, mask);
        }
    }

    @Override
    public void unforceChunk(int chunkX, int chunkZ) {
        host.setChunkForced(chunkX, chunkZ, false);
    }

    @Override
    public void unforceChunk(String dimension, int chunkX, int chunkZ) {
        host.setChunkForced(dimension, chunkX, chunkZ, false);
    }

    @Override
    public void restoreBiome(UndoSnapshotJournal.BiomeSnapshot biome) {
        IntegratedServer server = MinecraftWorldAuthorityAdapter.requireServer();
        MinecraftWorldAuthorityAdapter.runOnServerSync(
                server,
                () -> {
                    MinecraftScenarioHelper.applyBiomeFillAndRefresh(
                            server,
                            biome.dimension(),
                            biome.minX(),
                            biome.minY(),
                            biome.minZ(),
                            biome.maxX(),
                            biome.maxY(),
                            biome.maxZ(),
                            biome.originalBiomeId(),
                            safeMinecraft());
                    return null;
                });
    }

    @Override
    public void restoreStatusEffects(List<String> originalEffects) {
        host.applyStatusEffects(originalEffects);
    }

    @Override
    public void restoreStatusEffectsSnapshot(UndoSnapshotJournal.StatusEffectsSnapshot snapshot) {
        host.restoreStatusEffectsSnapshot(snapshot);
    }
}
