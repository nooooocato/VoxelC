package dev.voxelc.debug.fabric;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.commands.FillBiomeCommand;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Live Minecraft 26.3 environment &amp; scenario helper consumed by {@link
 * MinecraftWorldAuthorityAdapter} for cross-dimension resolution, safe open-air vantage discovery,
 * instant weather-level sync under {@code /tick freeze}, {@code /fillbiome} overrides, and status
 * effect restoration.
 */
final class MinecraftScenarioHelper {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc-debug");

    /**
     * Max per-tile X/Z span for {@link FillBiomeCommand#fill}; keeps quantized volume <= 15,680 (<
     * 32,768 cap).
     */
    static final int BIOME_TILE_XZ = 24;

    /** Max per-tile Y span for {@link FillBiomeCommand#fill}. */
    static final int BIOME_TILE_Y = 16;

    private static final int[][] CARDINAL_DIRS = {
        {0, 1, 0}, // South (+Z): yaw 0
        {-1, 0, 90}, // West (-X): yaw 90
        {0, -1, 180}, // North (-Z): yaw 180
        {1, 0, -90} // East (+X): yaw -90
    };

    private MinecraftScenarioHelper() {}

    static ServerLevel resolveDimensionLevel(
            IntegratedServer server, String dimensionId, ServerLevel fallback) {
        if (dimensionId == null || dimensionId.isBlank()) {
            return fallback;
        }
        Identifier id = Identifier.tryParse(dimensionId.trim());
        if (id == null) {
            return fallback;
        }
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        ServerLevel target = server.getLevel(key);
        return target != null ? target : fallback;
    }

    /**
     * Resolves a safe open-air camera pose for a scenario preset so the player is never buried
     * inside solid Netherrack or underground stone in non-superflat worlds.
     */
    static PoseLockState.PoseSpec findSafeOpenAirPose(
            IntegratedServer server,
            ServerPlayer player,
            PoseLockState.PoseSpec preset,
            UndoSnapshotJournal.PlayerSnapshot originalPlayer) {
        ServerLevel currentLevel =
                (player != null && player.level() instanceof ServerLevel sl)
                        ? sl
                        : server.overworld();
        ServerLevel targetLevel = resolveDimensionLevel(server, preset.dimension(), currentLevel);
        String targetDim = targetLevel.dimension().identifier().toString();

        // Staying in the same dimension: preserve the player's current vantage if open air,
        // otherwise lift cleanly above surface terrain.
        if (player != null && targetLevel == currentLevel) {
            int px = (int) Math.floor(player.getX());
            int py = (int) Math.floor(player.getY());
            int pz = (int) Math.floor(player.getZ());
            if (isOpenHeadroom(targetLevel, px, py, pz)) {
                return withCoords(
                        preset,
                        targetDim,
                        player.getX(),
                        player.getY(),
                        player.getZ(),
                        player.getYRot(),
                        player.getXRot());
            }
            double safeY = findOpenYAbove(targetLevel, px, pz, py);
            return withCoords(
                    preset,
                    targetDim,
                    px + 0.5,
                    safeY,
                    pz + 0.5,
                    player.getYRot(),
                    player.getXRot());
        }

        if (Level.NETHER.equals(targetLevel.dimension())) {
            return findNetherCavernVantage(targetLevel, preset, targetDim);
        }
        if (Level.END.equals(targetLevel.dimension())) {
            return findEndIslandVantage(targetLevel, preset, targetDim);
        }

        // Returning to Overworld from another dimension: prefer original player position if open
        // air.
        if (originalPlayer != null && targetDim.equals(originalPlayer.dimension())) {
            int ox = (int) Math.floor(originalPlayer.x());
            int oy = (int) Math.floor(originalPlayer.y());
            int oz = (int) Math.floor(originalPlayer.z());
            targetLevel.getChunk(ox >> 4, oz >> 4);
            if (isOpenHeadroom(targetLevel, ox, oy, oz)) {
                return withCoords(
                        preset,
                        targetDim,
                        originalPlayer.x(),
                        originalPlayer.y(),
                        originalPlayer.z(),
                        originalPlayer.yaw(),
                        originalPlayer.pitch());
            }
        }
        targetLevel.getChunk(0, 0);
        int surfaceY = targetLevel.getHeight(Heightmap.Types.MOTION_BLOCKING, 0, 0);
        double safeY = Math.max(targetLevel.getMinY() + 2, surfaceY + 2);
        return withCoords(preset, targetDim, 0.5, safeY, 0.5, preset.yaw(), preset.pitch());
    }

    private static PoseLockState.PoseSpec findNetherCavernVantage(
            ServerLevel nether, PoseLockState.PoseSpec preset, String dimId) {
        double bestX = 0.5;
        double bestY = 72.0;
        double bestZ = 0.5;
        float bestYaw = preset.yaw();
        int bestSightline = -1;

        for (int radius = 0; radius <= 64; radius += 4) {
            for (int dx = -radius; dx <= radius; dx += 4) {
                for (int dz = -radius; dz <= radius; dz += 4) {
                    if (radius > 0 && Math.abs(dx) != radius && Math.abs(dz) != radius) {
                        continue;
                    }
                    nether.getChunk(dx >> 4, dz >> 4);
                    for (int y = 42; y <= 104; y += 2) {
                        if (!is3x3x3OpenAir(nether, dx, y, dz)) {
                            continue;
                        }
                        for (int[] dir : CARDINAL_DIRS) {
                            int sight =
                                    measureAirSightline(nether, dx, y + 1, dz, dir[0], dir[1], 24);
                            if (sight > bestSightline) {
                                bestSightline = sight;
                                bestX = dx + 0.5;
                                bestY = y;
                                bestZ = dz + 0.5;
                                bestYaw = dir[2];
                                if (bestSightline >= 18) {
                                    return withCoords(
                                            preset, dimId, bestX, bestY, bestZ, bestYaw, 0.0f);
                                }
                            }
                        }
                    }
                }
            }
        }
        return withCoords(preset, dimId, bestX, bestY, bestZ, bestYaw, 0.0f);
    }

    private static PoseLockState.PoseSpec findEndIslandVantage(
            ServerLevel endLevel, PoseLockState.PoseSpec preset, String dimId) {
        int[][] probes = {{24, 0}, {0, 24}, {-24, 0}, {0, 0}, {100, 0}};
        for (int[] probe : probes) {
            int px = probe[0];
            int pz = probe[1];
            endLevel.getChunk(px >> 4, pz >> 4);
            int surfaceY = endLevel.getHeight(Heightmap.Types.MOTION_BLOCKING, px, pz);
            if (surfaceY > endLevel.getMinY() + 10) {
                float yawToCenter =
                        (px == 0 && pz == 0)
                                ? preset.yaw()
                                : (float) (Math.toDegrees(Math.atan2(-pz, -px)) - 90.0);
                return withCoords(
                        preset, dimId, px + 0.5, surfaceY + 4.0, pz + 0.5, yawToCenter, -8.0f);
            }
        }
        return withCoords(preset, dimId, 0.5, 72.0, 0.5, preset.yaw(), -10.0f);
    }

    private static boolean isOpenHeadroom(ServerLevel level, int x, int y, int z) {
        return isPassableAir(level.getBlockState(new BlockPos(x, y, z)))
                && isPassableAir(level.getBlockState(new BlockPos(x, y + 1, z)))
                && isPassableAir(level.getBlockState(new BlockPos(x, y + 2, z)));
    }

    private static boolean is3x3x3OpenAir(ServerLevel level, int cx, int feetY, int cz) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy <= 2; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    pos.set(cx + dx, feetY + dy, cz + dz);
                    if (!isPassableAir(level.getBlockState(pos))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static int measureAirSightline(
            ServerLevel level,
            int startX,
            int eyeY,
            int startZ,
            int stepX,
            int stepZ,
            int maxSteps) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int clear = 0;
        for (int i = 1; i <= maxSteps; i++) {
            int x = startX + stepX * i;
            int z = startZ + stepZ * i;
            pos.set(x, eyeY, z);
            if (!isPassableAir(level.getBlockState(pos))) {
                break;
            }
            pos.set(x, eyeY + 1, z);
            if (!isPassableAir(level.getBlockState(pos))) {
                break;
            }
            clear = i;
        }
        return clear;
    }

    private static double findOpenYAbove(ServerLevel level, int x, int z, int fallbackY) {
        level.getChunk(x >> 4, z >> 4);
        int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
        if (surface > level.getMinY() + 2 && surface < level.getMaxY() - 3) {
            return surface + 2.0;
        }
        return Math.max(fallbackY, level.getMinY() + 4);
    }

    private static boolean isPassableAir(BlockState state) {
        return state.isAir() && state.getFluidState().isEmpty();
    }

    private static PoseLockState.PoseSpec withCoords(
            PoseLockState.PoseSpec p,
            String dimId,
            double x,
            double y,
            double z,
            float yaw,
            float pitch) {
        return new PoseLockState.PoseSpec(
                x,
                y,
                z,
                yaw,
                pitch,
                p.fov(),
                p.cameraType(),
                p.timeOfDay(),
                p.weather(),
                p.tickFreeze(),
                p.frozenElapsedSeconds(),
                dimId,
                p.biome(),
                p.immersion(),
                p.statusEffects());
    }

    static void syncWeatherLevelsImmediately(
            ServerLevel serverLevel, Minecraft mc, boolean raining, boolean thundering) {
        float rain = (raining || thundering) ? 1.0f : 0.0f;
        float thunder = thundering ? 1.0f : 0.0f;
        serverLevel.setRainLevel(rain);
        serverLevel.setThunderLevel(thunder);
        if (mc != null) {
            Runnable applyClient =
                    () -> {
                        if (mc.level != null) {
                            mc.level.setRainLevel(rain);
                            mc.level.setThunderLevel(thunder);
                        }
                    };
            if (mc.isSameThread()) {
                applyClient.run();
            } else {
                mc.execute(applyClient);
            }
        }
    }

    static String captureBiomeAt(ServerLevel level, int x, int y, int z) {
        return level.getBiome(new BlockPos(x, y, z))
                .unwrapKey()
                .map(k -> k.identifier().toString())
                .orElse("minecraft:plains");
    }

    static void applyBiomeFillAndRefresh(
            IntegratedServer server,
            String dimensionId,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            String biomeId,
            Minecraft mc) {
        ServerLevel level = resolveDimensionLevel(server, dimensionId, server.overworld());
        int clampedMinY = Math.max(level.getMinY(), minY);
        int clampedMaxY = Math.min(level.getMaxY() - 1, maxY);
        if (clampedMinY > clampedMaxY) {
            return;
        }
        Identifier id = biomeId != null ? Identifier.tryParse(biomeId.trim()) : null;
        if (id == null) {
            LOGGER.warn("VoxelC debug: invalid biome identifier '{}'", biomeId);
            return;
        }
        var biomeLookup = level.registryAccess().lookupOrThrow(Registries.BIOME);
        Holder<Biome> holder =
                biomeLookup.get(ResourceKey.create(Registries.BIOME, id)).orElse(null);
        if (holder == null) {
            LOGGER.warn("VoxelC debug: unknown biome '{}'", biomeId);
            return;
        }
        for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                level.getChunk(cx, cz);
            }
        }
        // Tile into <= 24x16x24 slabs so quantized volume never exceeds Minecraft's 32,768
        // GameRules.MAX_BLOCK_MODIFICATIONS cap (which previously caused /fillbiome to abort
        // silently).
        for (int x0 = minX; x0 <= maxX; x0 += BIOME_TILE_XZ) {
            int x1 = Math.min(maxX, x0 + BIOME_TILE_XZ - 1);
            for (int z0 = minZ; z0 <= maxZ; z0 += BIOME_TILE_XZ) {
                int z1 = Math.min(maxZ, z0 + BIOME_TILE_XZ - 1);
                for (int y0 = clampedMinY; y0 <= clampedMaxY; y0 += BIOME_TILE_Y) {
                    int y1 = Math.min(clampedMaxY, y0 + BIOME_TILE_Y - 1);
                    BlockPos from = new BlockPos(x0, y0, z0);
                    BlockPos to = new BlockPos(x1, y1, z1);
                    var res = FillBiomeCommand.fill(level, from, to, holder);
                    res.ifRight(err ->
                            LOGGER.warn(
                                    "VoxelC debug: FillBiomeCommand failed for tile {}->{}: {}",
                                    from,
                                    to,
                                    err.getMessage()));
                }
            }
        }
        if (mc != null) {
            mc.execute(() -> {
                if (mc.level != null) {
                    mc.level.clearTintCaches();
                }
            });
        }
    }

    static List<String> captureActiveEffectIds(ServerPlayer player) {
        if (player == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (MobEffectInstance inst : player.getActiveEffects()) {
            inst.getEffect().unwrapKey().ifPresent(k -> out.add(k.identifier().toString()));
        }
        return List.copyOf(out);
    }

    static List<Object> captureActiveEffectInstances(ServerPlayer player) {
        if (player == null) {
            return List.of();
        }
        List<Object> copies = new ArrayList<>();
        for (MobEffectInstance inst : player.getActiveEffects()) {
            copies.add(new MobEffectInstance(inst));
        }
        return List.copyOf(copies);
    }

    static void restoreStatusEffectSnapshot(
            ServerPlayer player, UndoSnapshotJournal.StatusEffectsSnapshot snapshot) {
        if (player == null) {
            return;
        }
        if (snapshot != null && !snapshot.nativeEffects().isEmpty()) {
            player.removeAllEffects();
            for (Object obj : snapshot.nativeEffects()) {
                if (obj instanceof MobEffectInstance inst) {
                    player.addEffect(new MobEffectInstance(inst));
                }
            }
            return;
        }
        replaceStatusEffects(player, snapshot != null ? snapshot.effectIds() : List.of());
    }

    static void replaceStatusEffects(ServerPlayer player, List<String> effectIds) {
        if (player == null) {
            return;
        }
        player.removeAllEffects();
        if (effectIds == null || effectIds.isEmpty()) {
            return;
        }
        for (String raw : effectIds) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            Identifier id = Identifier.tryParse(raw.trim());
            if (id == null) {
                continue;
            }
            Holder.Reference<MobEffect> holder = BuiltInRegistries.MOB_EFFECT.get(id).orElse(null);
            if (holder != null) {
                player.addEffect(
                        new MobEffectInstance(
                                holder,
                                MobEffectInstance.INFINITE_DURATION,
                                0,
                                false,
                                false,
                                false));
            }
        }
    }
}
