package dev.voxelc.debug.fabric;

import java.util.List;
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
 * Creates and stabilizes the built-in zero-dependency pure-ASCII superflat test world ({@value
 * AutomationBootConfig#AUTOTEST_WORLD_NAME}) when {@code -Dvoxelc.automation=true} boots in
 * auto-world mode and {@code saves/voxelc_autotest} does not yet exist.
 */
public final class AutoTestWorldCreator {

    /** Fixed deterministic seed for persisted 3D {@code voxelc_autotest_terrain}. */
    public static final long TERRAIN_WORLD_SEED = 20260326L;

    /** Sky-Deck Y origin for the 5-station testbench on normal 3D terrain worlds. */
    public static final int SKY_DECK_ORIGIN_Y = 260;

    /** Ground-level Y origin for the 5-station testbench on opt-in superflat worlds. */
    public static final int FLAT_ORIGIN_Y = -60;

    private static final Logger LOGGER = LoggerFactory.getLogger("VoxelC-Automation");

    private AutoTestWorldCreator() {}

    /** Returns {@code true} if {@code worldId} is one of VoxelC's built-in automation worlds. */
    public static boolean isAutoTestWorldName(String worldId) {
        return AutomationBootConfig.AUTOTEST_TERRAIN_WORLD_NAME.equals(worldId)
                || AutomationBootConfig.AUTOTEST_AMPLIFIED_WORLD_NAME.equals(worldId)
                || AutomationBootConfig.AUTOTEST_FLAT_WORLD_NAME.equals(worldId);
    }

    /**
     * Returns the default 5-station testbench {@code originY} ({@code 260} Sky-Deck for non-flat
     * worlds).
     */
    public static int defaultTestbenchOriginY(boolean isFlat) {
        return isFlat ? FLAT_ORIGIN_Y : SKY_DECK_ORIGIN_Y;
    }

    /**
     * Returns the 4 deterministic 3D gameplay bookmarks auto-seeded on {@code
     * voxelc_autotest_terrain}.
     */
    public static List<BookmarkStore.SceneBookmark> defaultTerrainBookmarks() {
        return List.of(
                new BookmarkStore.SceneBookmark(
                        "terrain_overlook",
                        "3D ridge, water & Clipmap rings 0..5 overlook",
                        PoseLockState.PoseSpec.simple(0.5, 118.0, 0.5, 35.0f, 14.0f),
                        ""),
                new BookmarkStore.SceneBookmark(
                        "terrain_canopy",
                        "Forest canopy foliage cutout & Micro-LOD stress view",
                        PoseLockState.PoseSpec.simple(48.5, 86.0, 32.5, -50.0f, 12.0f),
                        ""),
                new BookmarkStore.SceneBookmark(
                        "terrain_cave",
                        "Subterranean cave occlusion, Hi-Z & light-leak stress view",
                        PoseLockState.PoseSpec.simple(16.5, 24.0, -32.5, 120.0f, 8.0f),
                        ""),
                new BookmarkStore.SceneBookmark(
                        "terrain_aerial_y320",
                        "High-altitude Y=320 3D Euclidean Clipmap & revZ24 check",
                        PoseLockState.PoseSpec.simple(0.5, 320.0, 0.5, 0.0f, 45.0f),
                        ""));
    }

    /**
     * Intercepts {@code QuickPlay.joinSingleplayerWorld}: when {@code worldId} is {@value
     * AutomationBootConfig#AUTOTEST_WORLD_NAME}, auto-world mode is enabled, and the save folder
     * does not yet exist, creates and enters a fresh Creative Peaceful superflat world.
     *
     * @param mc active Minecraft client
     * @param config automation boot configuration
     * @param worldId target QuickPlay singleplayer save folder name
     * @return {@code true} if fresh world creation was initiated (caller should cancel default
     *     open)
     */
    public static boolean tryCreateIfMissing(
            Minecraft mc, AutomationBootConfig config, String worldId) {
        if (mc == null
                || config == null
                || !config.automationEnabled()
                || !config.autoWorldEnabled()) {
            return false;
        }
        String targetWorld = config.targetWorldName();
        if (!isAutoTestWorldName(worldId) || !targetWorld.equals(worldId)) {
            return false;
        }
        if (mc.getLevelSource().levelExists(worldId)) {
            return false;
        }
        boolean flat = config.isFlatPreset();
        boolean amplified = config.isAmplifiedPreset();
        String presetLabel =
                flat ? "superflat" : (amplified ? "Amplified 3D terrain" : "3D terrain");
        LOGGER.info(
                "VoxelC automation creating fresh deterministic {} world '{}' (seed={}).",
                presetLabel,
                worldId,
                flat ? 0L : TERRAIN_WORLD_SEED);
        LevelSettings settings =
                new LevelSettings(
                        worldId,
                        GameType.CREATIVE,
                        new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false),
                        true,
                        WorldDataConfiguration.DEFAULT);
        WorldOptions options =
                flat
                        ? new WorldOptions(0L, false, false)
                        : new WorldOptions(TERRAIN_WORLD_SEED, true, false);
        var presetKey =
                flat
                        ? WorldPresets.FLAT
                        : (amplified ? WorldPresets.AMPLIFIED : WorldPresets.NORMAL);
        mc.createWorldOpenFlows()
                .createFreshLevel(
                        worldId,
                        settings,
                        options,
                        registries ->
                                registries
                                        .lookupOrThrow(Registries.WORLD_PRESET)
                                        .getOrThrow(presetKey)
                                        .value()
                                        .createWorldDimensions(),
                        new TitleScreen());
        return true;
    }

    /**
     * Enforces deterministic environment rules ({@code SPAWN_MOBS=false}, {@code
     * ADVANCE_TIME=false}, {@code ADVANCE_WEATHER=false}, noon {@code 6000}, clear weather) once
     * {@code server} loads {@value AutomationBootConfig#AUTOTEST_WORLD_NAME}.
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
            CommandSourceStack silentStack =
                    server.createCommandSourceStack().withSuppressedOutput();
            server.getCommands().performPrefixedCommand(silentStack, "time set noon");
            server.getCommands().performPrefixedCommand(silentStack, "weather clear 1000000");
        });
    }
}
