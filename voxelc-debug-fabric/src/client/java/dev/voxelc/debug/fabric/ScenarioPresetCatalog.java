package dev.voxelc.debug.fabric;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Built-in catalog of 8 deterministic rendering environment scenarios spanning time of day, weather
 * (clear/rain/thunder/snow), biome tinting, underwater immersion, and all 3 dimensions (Overworld,
 * The Nether, The End).
 */
public final class ScenarioPresetCatalog {

    /** Named scenario preset binding a deterministic {@link PoseLockState.PoseSpec}. */
    public record ScenarioPreset(String id, String description, PoseLockState.PoseSpec pose) {}

    private static final Map<String, ScenarioPreset> PRESETS = buildPresets();

    private ScenarioPresetCatalog() {}

    private static Map<String, ScenarioPreset> buildPresets() {
        Map<String, ScenarioPreset> map = new LinkedHashMap<>();
        register(
                map,
                "overworld_noon",
                "Overworld clear noon sunlight",
                new PoseLockState.PoseSpec(
                        0.5,
                        -58.0,
                        0.5,
                        0.0f,
                        5.0f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "clear",
                        true,
                        0.0f,
                        "minecraft:overworld",
                        "minecraft:plains",
                        "none",
                        List.of()));
        register(
                map,
                "overworld_sunset_rain",
                "Overworld sunset sky with deterministic steady rain",
                new PoseLockState.PoseSpec(
                        0.5,
                        -58.0,
                        0.5,
                        90.0f,
                        -5.0f,
                        70,
                        "FIRST_PERSON",
                        12_500L,
                        "rain",
                        true,
                        0.0f,
                        "minecraft:overworld",
                        "minecraft:plains",
                        "none",
                        List.of()));
        register(
                map,
                "overworld_midnight_thunder",
                "Overworld midnight sky with thunder storm darkening",
                new PoseLockState.PoseSpec(
                        0.5,
                        -58.0,
                        0.5,
                        180.0f,
                        -10.0f,
                        70,
                        "FIRST_PERSON",
                        18_000L,
                        "thunder",
                        true,
                        0.0f,
                        "minecraft:overworld",
                        "minecraft:plains",
                        "none",
                        List.of()));
        register(
                map,
                "underwater_ocean",
                "Warm-ocean biome underwater immersion with locked water vision",
                new PoseLockState.PoseSpec(
                        0.5,
                        -57.0,
                        0.5,
                        0.0f,
                        0.0f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "clear",
                        true,
                        0.0f,
                        "minecraft:overworld",
                        "minecraft:warm_ocean",
                        "water",
                        List.of("minecraft:conduit_power")));
        register(
                map,
                "swamp_tint",
                "Swamp biome foliage/grass/water tint and atmospheric fog",
                new PoseLockState.PoseSpec(
                        0.5,
                        -58.0,
                        0.5,
                        0.0f,
                        10.0f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "clear",
                        true,
                        0.0f,
                        "minecraft:overworld",
                        "minecraft:swamp",
                        "none",
                        List.of()));
        register(
                map,
                "snowy_taiga",
                "Snowy taiga biome with active snowfall precipitation",
                new PoseLockState.PoseSpec(
                        0.5,
                        -58.0,
                        0.5,
                        0.0f,
                        5.0f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "rain",
                        true,
                        0.0f,
                        "minecraft:overworld",
                        "minecraft:snowy_taiga",
                        "none",
                        List.of()));
        register(
                map,
                "nether_fog",
                "The Nether dimension fog, ambient light, and crimson sky",
                new PoseLockState.PoseSpec(
                        0.5,
                        72.0,
                        0.5,
                        0.0f,
                        0.0f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "clear",
                        true,
                        0.0f,
                        "minecraft:the_nether",
                        "minecraft:nether_wastes",
                        "none",
                        List.of()));
        register(
                map,
                "end_sky",
                "The End dimension void skybox and ambient lighting",
                new PoseLockState.PoseSpec(
                        0.5,
                        72.0,
                        0.5,
                        0.0f,
                        -10.0f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "clear",
                        true,
                        0.0f,
                        "minecraft:the_end",
                        "minecraft:the_end",
                        "none",
                        List.of()));
        return Map.copyOf(map);
    }

    private static void register(
            Map<String, ScenarioPreset> map, String id, String desc, PoseLockState.PoseSpec pose) {
        map.put(id, new ScenarioPreset(id, desc, pose));
    }

    /** Returns an ordered list of all built-in scenario preset IDs. */
    public static List<String> listIds() {
        return List.copyOf(PRESETS.keySet());
    }

    /** Looks up a built-in scenario preset by ID (case-insensitive). */
    public static Optional<ScenarioPreset> get(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(PRESETS.get(id.trim().toLowerCase(Locale.ROOT)));
    }

    /**
     * Returns a pose overriding coordinates onto {@code preset} while preserving environment
     * settings.
     */
    public static PoseLockState.PoseSpec withCoordinates(
            ScenarioPreset preset, double x, double y, double z, float yaw, float pitch) {
        PoseLockState.PoseSpec p = preset.pose();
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
                p.dimension(),
                p.biome(),
                p.immersion(),
                p.statusEffects());
    }
}
