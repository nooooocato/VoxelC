package dev.voxelc.lod;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.LodPreset;
import java.util.Objects;

/**
 * Hardware-aware 4-preset + 3-knob solver coupling {@link LodPreset} to {@link
 * ConfigKey#HORIZON_MAX_DISTANCE}, {@link ConfigKey#QUALITY_ERROR_PX}, and {@link
 * ConfigKey#VEGETATION_QUALITY} (Track U2 FR-4).
 */
public final class LodPresetSolver {

    private static final long VRAM_4_GIB = 4L << 30;
    private static final long VRAM_7_GIB = 7L << 30;

    private LodPresetSolver() {}

    /** Resolves maximum VRAM-safe horizon distance in chunks for {@code hw}. */
    public static int maxSafeHorizonChunks(HardwareSnapshot hw) {
        if (hw == null || hw == HardwareSnapshot.UNKNOWN) {
            return 2048;
        }
        long vram = hw.dedicatedVramBytes();
        if ("TBDR".equalsIgnoreCase(hw.architectureTier()) || (vram > 0L && vram < VRAM_4_GIB)) {
            return 256;
        }
        if (vram > 0L && vram < VRAM_7_GIB) {
            return 1024;
        }
        return 2048;
    }

    /**
     * Maps discrete {@link ConfigKey#VEGETATION_QUALITY} ({@code 0..2}) to {@link
     * ConfigKey#MICRO_LOD_SCALE}.
     */
    public static float microLodScaleForVegetationQuality(int vegetationQuality) {
        return switch (Math.clamp(vegetationQuality, 0, 2)) {
            case 0 -> 0.75f;
            case 2 -> 1.25f;
            default -> 1.0f;
        };
    }

    /** Populates {@code targetLayer} with hardware-clamped knobs for {@code preset}. */
    public static void applyPreset(
            ConfigTable targetLayer,
            LodPreset preset,
            HardwareSnapshot hw,
            int vanillaRdChunks,
            int sourceLayer) {
        Objects.requireNonNull(targetLayer, "targetLayer");
        Objects.requireNonNull(preset, "preset");
        if (preset == LodPreset.CUSTOM) {
            targetLayer.setInt(ConfigKey.LOD_PRESET, LodPreset.CUSTOM.configOrdinal(), sourceLayer);
            return;
        }
        int safeCap = maxSafeHorizonChunks(hw);
        int minRd = Math.max(2, vanillaRdChunks);
        int horizon =
                Math.clamp(
                        Math.max(
                                Math.min(preset.horizonDistanceChunks(), safeCap),
                                Math.min(minRd, safeCap)),
                        ConfigKey.HORIZON_MAX_DISTANCE.minBits(),
                        ConfigKey.HORIZON_MAX_DISTANCE.maxBits());
        int vegQuality = preset.vegetationQuality();
        targetLayer.setInt(ConfigKey.LOD_PRESET, preset.configOrdinal(), sourceLayer);
        targetLayer.setInt(ConfigKey.HORIZON_MAX_DISTANCE, horizon, sourceLayer);
        targetLayer.setFloat(ConfigKey.QUALITY_ERROR_PX, preset.qualityErrorPx(), sourceLayer);
        targetLayer.setInt(ConfigKey.VEGETATION_QUALITY, vegQuality, sourceLayer);
        if (ConfigKey.MICRO_LOD_SCALE.isAllowedInLayer(sourceLayer)) {
            targetLayer.setFloat(
                    ConfigKey.MICRO_LOD_SCALE,
                    microLodScaleForVegetationQuality(vegQuality),
                    sourceLayer);
        }
        if (ConfigKey.CUTOUT_LOD_ENABLED.isAllowedInLayer(sourceLayer)) {
            targetLayer.setBool(ConfigKey.CUTOUT_LOD_ENABLED, true, sourceLayer);
        }
    }

    /**
     * Auto-seeds a fresh {@code LAYER_SOLVER} {@link ConfigTable} for {@code preset} bounded by
     * {@code hw}.
     */
    public static ConfigTable seedPresetLayer(
            HardwareSnapshot hw, LodPreset preset, int vanillaRdChunks) {
        ConfigTable layer = ConfigTable.emptyLayer();
        applyPreset(layer, preset, hw, vanillaRdChunks, ConfigKey.LAYER_SOLVER);
        return layer;
    }

    /**
     * Infers matching curated preset or returns {@link LodPreset#CUSTOM} when any knob diverges.
     */
    public static LodPreset inferEffectivePreset(ConfigTable config) {
        Objects.requireNonNull(config, "config");
        LodPreset selected = LodPreset.fromOrdinal(config.getInt(ConfigKey.LOD_PRESET));
        if (selected == LodPreset.CUSTOM) {
            return LodPreset.CUSTOM;
        }
        int horizon = config.getInt(ConfigKey.HORIZON_MAX_DISTANCE);
        float errPx = config.getFloat(ConfigKey.QUALITY_ERROR_PX);
        int veg = config.getInt(ConfigKey.VEGETATION_QUALITY);
        if (horizon == selected.horizonDistanceChunks()
                && Math.abs(errPx - selected.qualityErrorPx()) <= 1e-4f
                && veg == selected.vegetationQuality()) {
            return selected;
        }
        for (LodPreset p : LodPreset.values()) {
            if (p != LodPreset.CUSTOM
                    && horizon == p.horizonDistanceChunks()
                    && Math.abs(errPx - p.qualityErrorPx()) <= 1e-4f
                    && veg == p.vegetationQuality()) {
                return p;
            }
        }
        return LodPreset.CUSTOM;
    }
}
