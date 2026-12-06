package dev.voxelc.debug.fabric;

import dev.voxelc.adapter.control.VoxelCControlController;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.level.Level;

/**
 * Live Minecraft 26.3 environment &amp; scenario helper consumed by
 * {@link MinecraftWorldAuthorityAdapter} for cross-dimension resolution, instant weather-level
 * sync under {@code /tick freeze}, {@code /fillbiome} overrides, and status effect restoration.
 */
final class MinecraftScenarioHelper {

    private MinecraftScenarioHelper() {
    }

    static ServerLevel resolveDimensionLevel(IntegratedServer server, String dimensionId, ServerLevel fallback) {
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

    static void syncWeatherLevelsImmediately(
            ServerLevel serverLevel, Minecraft mc, boolean raining, boolean thundering) {
        float rain = (raining || thundering) ? 1.0f : 0.0f;
        float thunder = thundering ? 1.0f : 0.0f;
        serverLevel.setRainLevel(rain);
        serverLevel.setThunderLevel(thunder);
        if (mc != null) {
            Runnable applyClient = () -> {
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
            CommandSourceStack ownerStack,
            String dimensionId,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            String biomeId,
            Minecraft mc,
            VoxelCControlController controlController) {
        String fillCmd = "fillbiome " + minX + " " + minY + " " + minZ
                + " " + maxX + " " + maxY + " " + maxZ + " " + biomeId;
        String fullCmd = (dimensionId != null && !dimensionId.isBlank())
                ? "execute in " + dimensionId + " run " + fillCmd
                : fillCmd;
        server.getCommands().performPrefixedCommand(ownerStack, fullCmd);
        if (mc != null) {
            mc.execute(() -> {
                if (mc.level != null) {
                    mc.level.clearTintCaches();
                    mc.level.setSectionRangeDirty(
                            minX >> 4, minY >> 4, minZ >> 4,
                            maxX >> 4, maxY >> 4, maxZ >> 4);
                }
            });
        }
        controlController.rebuildSections();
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
                player.addEffect(new MobEffectInstance(holder, MobEffectInstance.INFINITE_DURATION, 0, false, false, false));
            }
        }
    }
}
