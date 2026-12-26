package dev.voxelc.core.config;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.layout.FrameUniformsLayout;
import java.util.Objects;

/**
 * Pure in-memory 7-layer configuration resolver ({@code BUILTIN < SOLVER < PACK < CURATOR < USER <
 * JVM < SESSION}) enforcing {@link ConfigKey#layerMask()} permissions and trailing {@link
 * VulkanCapabilityClamp} hardware clamping. Zero disk I/O.
 */
public final class ConfigResolver {

    private ConfigResolver() {}

    public static ConfigTable resolve(
            ConfigTable[] layers, VulkanCapabilityClamp.HardwareLimits limits) {
        ConfigTable out = ConfigTable.defaults();
        if (layers != null) {
            for (int layer = ConfigKey.LAYER_SOLVER;
                    layer < Math.min(layers.length, ConfigKey.LAYER_COUNT);
                    layer++) {
                ConfigTable src = layers[layer];
                if (src == null) {
                    continue;
                }
                for (long m = src.presentMask(); m != 0L; m &= m - 1L) {
                    int ord = Long.numberOfTrailingZeros(m);
                    if (ord < ConfigKey.COUNT) {
                        ConfigKey k = ConfigKey.byOrdinal(ord);
                        if (k.isAllowedInLayer(layer)) {
                            out.setRawBitsClamped(k, src.rawBits(k), layer, false);
                        }
                    }
                }
            }
        }
        VulkanCapabilityClamp.apply(out, limits);
        return out;
    }

    public static void applyAutoBaseline(
            ConfigTable solver, AdaptiveParameterSolver.SolvedParameters solved) {
        Objects.requireNonNull(solver, "solver");
        Objects.requireNonNull(solved, "solved");
        setClamped(solver, ConfigKey.MAX_FRUSTUM_DISTANCE, solved.maxFrustumDistance());
        int solvedHorizon =
                solved.maxFrustumDistance() >= 128
                        ? Math.max(
                                solved.maxFrustumDistance(),
                                ConfigKey.HORIZON_MAX_DISTANCE.defaultInt())
                        : solved.maxFrustumDistance();
        setClamped(solver, ConfigKey.HORIZON_MAX_DISTANCE, solvedHorizon);
        setClamped(
                solver,
                ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE,
                solved.outOfFrustumRetentionDistance());
        setClamped(solver, ConfigKey.MAX_SETUP_QUADS, solved.maxSetupQuads());
        setClamped(solver, ConfigKey.QUAD_ARENA_CAPACITY_SLOTS, solved.quadArenaCapacitySlots());
        setClamped(solver, ConfigKey.MAX_RESIDENT_SECTIONS, solved.maxResidentSections());
    }

    /**
     * Ensures {@code LAYER_SOLVER}'s Clipmap horizon and retention radii cover at least the host
     * client's live chunk render distance without shrinking the hardware-solved Clipmap horizon
     * (e.g. {@code 128} chunks on 8 GB GPUs when Vanilla Render Distance is {@code 16} or {@code
     * 32}).
     */
    public static void applyAutoRenderDistance(ConfigTable solver, int chunkRenderDistance) {
        Objects.requireNonNull(solver, "solver");
        int currentFrustum =
                solver.isPresent(ConfigKey.MAX_FRUSTUM_DISTANCE)
                        ? solver.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE)
                        : ConfigKey.MAX_FRUSTUM_DISTANCE.defaultInt();
        int currentRetention =
                solver.isPresent(ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE)
                        ? solver.getInt(ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE)
                        : ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE.defaultInt();
        int currentHorizon =
                solver.isPresent(ConfigKey.HORIZON_MAX_DISTANCE)
                        ? solver.getInt(ConfigKey.HORIZON_MAX_DISTANCE)
                        : ConfigKey.HORIZON_MAX_DISTANCE.defaultInt();
        setClamped(
                solver,
                ConfigKey.MAX_FRUSTUM_DISTANCE,
                Math.max(currentFrustum, chunkRenderDistance));
        setClamped(
                solver,
                ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE,
                Math.max(currentRetention, chunkRenderDistance));
        setClamped(
                solver,
                ConfigKey.HORIZON_MAX_DISTANCE,
                Math.max(currentHorizon, chunkRenderDistance));
    }

    public static int packCutoutLodParams(ConfigTable config) {
        return packCutoutLodParams(config, 0, FrameUniformsLayout.DEFAULT_SOLIDIFY_FAR_METERS);
    }

    /** Packs {@code liveLod0RadiusBlocks[15:0] | solidifyFarM[23:16] | cutoutLodFlags[31:24]}. */
    public static int packCutoutLodParams(ConfigTable config, int liveLod0RadiusBlocks) {
        return packCutoutLodParams(
                config, liveLod0RadiusBlocks, FrameUniformsLayout.DEFAULT_SOLIDIFY_FAR_METERS);
    }

    /** Packs {@code liveLod0RadiusBlocks[15:0] | solidifyFarM[23:16] | cutoutLodFlags[31:24]}. */
    public static int packCutoutLodParams(
            ConfigTable config, int liveLod0RadiusBlocks, int solidifyFarMeters) {
        Objects.requireNonNull(config, "config");
        int flags =
                config.getBool(ConfigKey.CUTOUT_LOD_ENABLED)
                        ? FrameUniformsLayout.CUTOUT_LOD_FLAG_ENABLE_ALL
                        : 0;
        int liveRadiusBlocks =
                liveLod0RadiusBlocks > 0 ? Math.clamp(liveLod0RadiusBlocks, 1, 0xFFFF) : 0;
        int clampedSolidifyFar = Math.clamp(solidifyFarMeters, 16, 255);
        return (liveRadiusBlocks & 0xFFFF)
                | ((clampedSolidifyFar & 0xFF) << 16)
                | ((flags & 0xFF) << 24);
    }

    private static void setClamped(ConfigTable solver, ConfigKey k, int v) {
        solver.setInt(k, Math.clamp(v, k.minBits(), k.maxBits()), ConfigKey.LAYER_SOLVER);
    }
}
