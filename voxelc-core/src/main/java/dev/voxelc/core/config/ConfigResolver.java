package dev.voxelc.core.config;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.layout.FrameUniformsLayout;
import java.util.Objects;

/**
 * Pure in-memory 7-layer configuration resolver ({@code BUILTIN < SOLVER < PACK < CURATOR < USER
 * < JVM < SESSION}) enforcing {@link ConfigKey#layerMask()} permissions and trailing
 * {@link VulkanCapabilityClamp} hardware clamping. Zero disk I/O.
 */
public final class ConfigResolver {

    private ConfigResolver() { }

    public static ConfigTable resolve(ConfigTable[] layers, VulkanCapabilityClamp.HardwareLimits limits) {
        ConfigTable out = ConfigTable.defaults();
        if (layers != null) {
            for (int layer = ConfigKey.LAYER_SOLVER; layer < Math.min(layers.length, ConfigKey.LAYER_COUNT); layer++) {
                ConfigTable src = layers[layer];
                if (src == null) { continue; }
                for (long m = src.presentMask(); m != 0L; m &= m - 1L) {
                    int ord = Long.numberOfTrailingZeros(m);
                    if (ord < ConfigKey.COUNT) {
                        ConfigKey k = ConfigKey.byOrdinal(ord);
                        if (k.isAllowedInLayer(layer)) { out.setRawBitsClamped(k, src.rawBits(k), layer, false); }
                    }
                }
            }
        }
        VulkanCapabilityClamp.apply(out, limits);
        return out;
    }

    public static void applyAutoBaseline(ConfigTable solver, AdaptiveParameterSolver.SolvedParameters solved) {
        Objects.requireNonNull(solver, "solver");
        Objects.requireNonNull(solved, "solved");
        setClamped(solver, ConfigKey.MAX_FRUSTUM_DISTANCE, solved.maxFrustumDistance());
        setClamped(solver, ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE, solved.outOfFrustumRetentionDistance());
        setClamped(solver, ConfigKey.MAX_SETUP_QUADS, solved.maxSetupQuads());
        setClamped(solver, ConfigKey.QUAD_ARENA_CAPACITY_SLOTS, solved.quadArenaCapacitySlots());
        setClamped(solver, ConfigKey.MAX_RESIDENT_SECTIONS, solved.maxResidentSections());
    }

    public static void applyAutoRenderDistance(ConfigTable solver, int chunkRenderDistance) {
        setClamped(Objects.requireNonNull(solver, "solver"), ConfigKey.MAX_FRUSTUM_DISTANCE, chunkRenderDistance);
    }

    public static int packCutoutLodParams(ConfigTable config) {
        int flags = Objects.requireNonNull(config, "config").getBool(ConfigKey.CUTOUT_LOD_ENABLED)
                ? FrameUniformsLayout.CUTOUT_LOD_FLAG_ENABLE_ALL : 0;
        return ((FrameUniformsLayout.DEFAULT_DITHER_HALF_BAND_METERS & 0xFF) << 16)
                | ((flags & 0xFF) << 24);
    }

    private static void setClamped(ConfigTable solver, ConfigKey k, int v) {
        solver.setInt(k, Math.clamp(v, k.minBits(), k.maxBits()), ConfigKey.LAYER_SOLVER);
    }
}
