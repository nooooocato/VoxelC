package dev.voxelc.lod;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.LodPreset;
import dev.voxelc.schema.layout.LodFocalConstants;

/**
 * Stateless, zero-allocation 3-domain optical LOD solver coupling texture mipmap sampling, Stream-1
 * Micro-LOD, and Clipmap Voxel LOD ({@code 0..3}) to screen-space focal pixels {@code f_y = 0.5 * H
 * * |P_11|} and master perceptual error {@code quality.errorPx}.
 */
public final class LodParameterSolver {

    /**
     * Reference screen-space focal length in pixels (1440p at 70 deg vertical FOV: 0.5 * 1440 /
     * tan(35 deg)).
     */
    public static final float REFERENCE_FOCAL_PX = 1028.3f;

    /**
     * Reference perceptual error threshold in pixels matching {@link ConfigKey#QUALITY_ERROR_PX}
     * default.
     */
    public static final float REFERENCE_ERROR_PX = 1.5f;

    /**
     * Reference physical focal scale {@code S_micro = REFERENCE_FOCAL_PX / REFERENCE_ERROR_PX}
     * (~685.5333).
     */
    public static final float REFERENCE_MICRO_SCALE = REFERENCE_FOCAL_PX / REFERENCE_ERROR_PX;

    /**
     * Number of Clipmap Voxel LOD cascades ({@code LOD 0..3}, single source from {@link
     * ConfigKey#CLIPMAP_MAX_LOD}).
     */
    public static final int CLIPMAP_CASCADE_COUNT = ConfigKey.CLIPMAP_MAX_LOD.maxBits() + 1;

    private LodParameterSolver() {}

    /** Computes screen-space vertical focal length in pixels ({@code 0.5 * H * |P_11|}). */
    public static float focalPixelsY(int viewportHeight, float absProjM11) {
        if (viewportHeight <= 0 || !Float.isFinite(absProjM11) || Math.abs(absProjM11) <= 1e-4f) {
            return REFERENCE_FOCAL_PX;
        }
        return 0.5f * viewportHeight * Math.abs(absProjM11);
    }

    /** Recovers {@code |P_11|} from a normalized LOD focal gain. */
    public static float absProjM11FromFocalGain(float lodFocalGain) {
        if (!Float.isFinite(lodFocalGain) || lodFocalGain <= 0.0f) {
            return LodFocalConstants.REFERENCE_FOCAL_P11;
        }
        return lodFocalGain * LodFocalConstants.REFERENCE_FOCAL_P11;
    }

    /**
     * Computes physical Micro-LOD focal scale {@code S_micro = (f_y * k_micro) / eps_px} written
     * into {@code FrameUniforms.tuningParams.z} (~{@value #REFERENCE_MICRO_SCALE} at 1440p, 70 deg
     * FOV). Strictly monotonic across presets: {@code Perf (0.5625x) < Bal (1.0x) < Epic (1.50x) <
     * Vista (1.875x)}.
     */
    public static float solveMicroFocalScale(
            ConfigTable config, int viewportHeight, float absProjM11) {
        float fy = focalPixelsY(viewportHeight, absProjM11);
        float epsPx = Math.max(0.25f, config.getFloat(ConfigKey.QUALITY_ERROR_PX));
        int microLayer = config.sourceLayer(ConfigKey.MICRO_LOD_SCALE);
        int vegLayer = config.sourceLayer(ConfigKey.VEGETATION_QUALITY);
        float kMicroRaw =
                (microLayer > ConfigKey.LAYER_BUILTIN && microLayer >= vegLayer)
                        ? config.getFloat(ConfigKey.MICRO_LOD_SCALE)
                        : LodPresetSolver.microLodScaleForVegetationQuality(
                                config.getInt(ConfigKey.VEGETATION_QUALITY));
        float kMicro = Math.max(0.25f, kMicroRaw);
        float scale = (fy * kMicro) / epsPx;
        return Math.clamp(
                scale,
                LodFocalConstants.MIN_LOD_FOCAL_GAIN * REFERENCE_MICRO_SCALE,
                LodFocalConstants.MAX_LOD_FOCAL_GAIN * REFERENCE_MICRO_SCALE);
    }

    /**
     * Computes normalized Micro-LOD distance gain {@code S_micro / REFERENCE_MICRO_SCALE} (equals
     * {@code 1.0} at default 1440p 70 deg).
     */
    public static float solveMicroLodGain(
            ConfigTable config, int viewportHeight, float absProjM11) {
        return Math.clamp(
                solveMicroFocalScale(config, viewportHeight, absProjM11) / REFERENCE_MICRO_SCALE,
                LodFocalConstants.MIN_LOD_FOCAL_GAIN,
                LodFocalConstants.MAX_LOD_FOCAL_GAIN);
    }

    /**
     * Resolves effective live {@code LOD 0} radius in chunks ({@code R_live}). {@code K3c}: {@code
     * liveLod0MaxRadius = 16c} is strictly opt-in under {@link LodPreset#PERFORMANCE} ONLY.
     */
    public static int solveEffectiveLiveLod0RadiusChunks(ConfigTable config, int vanillaRdChunks) {
        int clampedRd = Math.max(2, vanillaRdChunks);
        if (config != null) {
            int maxCap =
                    LodPreset.fromOrdinal(config.getInt(ConfigKey.LOD_PRESET))
                            .liveLod0MaxRadiusChunks();
            if (maxCap > 0) {
                return Math.min(clampedRd, maxCap);
            }
        }
        return clampedRd;
    }

    /** Resolves effective live {@code LOD 0} radius in blocks ({@code R_live = chunks * 16}). */
    public static int solveEffectiveLiveLod0RadiusBlocks(ConfigTable config, int vanillaRdChunks) {
        return solveEffectiveLiveLod0RadiusChunks(config, vanillaRdChunks) * 16;
    }

    /** Returns clamped Tier A {@code VkSamplerCreateInfo.mipLodBias} from {@code config}. */
    public static float solveSamplerMipLodBias(ConfigTable config) {
        return Math.clamp(config.getFloat(ConfigKey.SAMPLER_MIP_LOD_BIAS), -2.0f, 2.0f);
    }

    /**
     * Resolves the effective Clipmap horizon radius in chunks, honoring {@link
     * ConfigKey#HORIZON_MAX_DISTANCE} whenever explicitly configured (or at defaults) while
     * preserving backward compatibility when callers override only {@link
     * ConfigKey#MAX_FRUSTUM_DISTANCE}.
     */
    public static int effectiveHorizonDistanceChunks(ConfigTable config) {
        if (config.sourceLayer(ConfigKey.HORIZON_MAX_DISTANCE) > ConfigKey.LAYER_BUILTIN) {
            return config.getInt(ConfigKey.HORIZON_MAX_DISTANCE);
        }
        if (config.sourceLayer(ConfigKey.MAX_FRUSTUM_DISTANCE) > ConfigKey.LAYER_BUILTIN) {
            return config.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE);
        }
        return config.getInt(ConfigKey.HORIZON_MAX_DISTANCE);
    }

    /**
     * Returns clamped Tier A {@code VkSamplerCreateInfo.maxAnisotropy} ({@code 1..16}) from {@code
     * config}.
     */
    public static int solveSamplerMaxAnisotropy(ConfigTable config) {
        return Math.clamp(config.getInt(ConfigKey.SAMPLER_MAX_ANISOTROPY), 1, 16);
    }

    /**
     * Minimum hysteresis band in blocks ({@code 2} chunks = {@code 32} blocks) preventing ring
     * thrashing.
     */
    public static final float HYSTERESIS_BLOCKS = 32.0f;

    /**
     * Returns {@code true} when the camera has no direct sky access and lies at least {@code 16 m}
     * beneath the column's solid roof heightmap (preventing false triggers under open
     * canopies/awnings).
     */
    public static boolean isCameraUnderSolidRoof(
            boolean hasDirectSkyAbove, int camBlockY, int solidRoofTopY) {
        return !hasDirectSkyAbove
                && solidRoofTopY != Integer.MIN_VALUE
                && solidRoofTopY >= camBlockY + 16;
    }

    /** Stateless base Clipmap ring selection ({@code [0..maxActiveLod]}) without hysteresis. */
    public static int selectBaseLod(double ringDist, float[] ringRadiiBlocks, int maxActiveLod) {
        int cap = Math.clamp(maxActiveLod, 0, CLIPMAP_CASCADE_COUNT - 1);
        if (cap <= 0 || ringRadiiBlocks == null || ringRadiiBlocks.length == 0) {
            return 0;
        }
        int limit = Math.min(cap, ringRadiiBlocks.length);
        for (int lod = 0; lod < limit; lod++) {
            if (ringDist <= ringRadiiBlocks[lod]) {
                return lod;
            }
        }
        return limit;
    }
}
