package dev.voxelc.adapter.automation;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Creates and stabilizes the built-in zero-dependency pure-ASCII superflat test world
 * ({@value AutomationBootConfig#AUTOTEST_WORLD_NAME}) when {@code -Dvoxelc.automation=true} boots
 * in auto-world mode and {@code saves/voxelc_autotest} does not yet exist.
 */
public final class AutoTestWorldCreator {

    private static final Logger LOGGER = LoggerFactory.getLogger("VoxelC-Automation");

    private AutoTestWorldCreator() {
    }

    /**
     * Intercepts {@code QuickPlay.joinSingleplayerWorld}: when {@code worldId} is
     * {@value AutomationBootConfig#AUTOTEST_WORLD_NAME}, auto-world mode is enabled, and the save
     * folder does not yet exist, creates and enters a fresh Creative Peaceful superflat world.
     *
     * @param mc      active Minecraft client
     * @param config  automation boot configuration
     * @param worldId target QuickPlay singleplayer save folder name
     * @return {@code true} if fresh world creation was initiated (caller should cancel default open)
     */
    public static boolean tryCreateIfMissing(
            Minecraft mc,
            AutomationBootConfig config,
            String worldId) {
        if (mc == null || config == null || !config.automationEnabled() || !config.autoWorldEnabled()) {
            return false;
        }
        if (!AutomationBootConfig.AUTOTEST_WORLD_NAME.equals(worldId)) {
            return false;
        }
        if (mc.getLevelSource().levelExists(worldId)) {
            return false;
        }
        LOGGER.info("VoxelC automation creating fresh deterministic superflat world '{}'.", worldId);
        LevelSettings settings = new LevelSettings(
                AutomationBootConfig.AUTOTEST_WORLD_NAME,
                GameType.CREATIVE,
                new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false),
                true,
                WorldDataConfiguration.DEFAULT);
        WorldOptions options = new WorldOptions(0L, false, false);
        mc.createWorldOpenFlows().createFreshLevel(
                AutomationBootConfig.AUTOTEST_WORLD_NAME,
                settings,
                options,
                registries -> registries.lookupOrThrow(Registries.WORLD_PRESET)
                        .getOrThrow(WorldPresets.FLAT)
                        .value()
                        .createWorldDimensions(),
                new TitleScreen());
        return true;
    }

    /**
     * Enforces deterministic environment rules ({@code SPAWN_MOBS=false}, {@code ADVANCE_TIME=false},
     * {@code ADVANCE_WEATHER=false}, noon {@code 6000}, clear weather) once {@code server} loads
     * {@value AutomationBootConfig#AUTOTEST_WORLD_NAME}.
     *
     * @param server integrated singleplayer server
     */
    public static void stabilizeServerEnvironment(IntegratedServer server) {
        if (server == null) {
            return;
        }
        server.execute(() -> {
            GameRules rules = server.getGameRules();
            rules.set(GameRules.SPAWN_MOBS, false, server);
            rules.set(GameRules.ADVANCE_TIME, false, server);
            rules.set(GameRules.ADVANCE_WEATHER, false, server);
            CommandSourceStack silentStack = server.createCommandSourceStack().withSuppressedOutput();
            server.getCommands().performPrefixedCommand(silentStack, "time set noon");
            server.getCommands().performPrefixedCommand(silentStack, "weather clear 1000000");
        });
    }
}
