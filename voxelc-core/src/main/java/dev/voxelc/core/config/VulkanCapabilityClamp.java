package dev.voxelc.core.config;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.layout.FrameUniformsLayout;
import java.util.Objects;

/**
 * Pure in-memory 5-ordinal hardware clamp applied at the end of {@link ConfigResolver} resolution,
 * flagging clamped keys in {@link ConfigTable#clampedMask()}.
 */
public final class VulkanCapabilityClamp {

    public record HardwareLimits(
            int maxSamplerAnisotropy,
            int maxResidentSections,
            int maxSetupQuads,
            int maxQuadArenaCapacitySlots,
            int maxAvailableProcessors) {
        public static final HardwareLimits UNCONSTRAINED =
                new HardwareLimits(
                        16,
                        ConfigKey.MAX_RESIDENT_SECTIONS.maxBits(),
                        FrameUniformsLayout.MAX_RASTER_QUADS,
                        ConfigKey.QUAD_ARENA_CAPACITY_SLOTS.maxBits(),
                        ConfigKey.MESHER_THREADS.maxBits());

        public static HardwareLimits forHostCpu(int availableProcessors) {
            return new HardwareLimits(
                    16,
                    ConfigKey.MAX_RESIDENT_SECTIONS.maxBits(),
                    FrameUniformsLayout.MAX_RASTER_QUADS,
                    ConfigKey.QUAD_ARENA_CAPACITY_SLOTS.maxBits(),
                    Math.max(1, availableProcessors));
        }
    }

    private VulkanCapabilityClamp() {}

    public static void apply(ConfigTable table, HardwareLimits limits) {
        Objects.requireNonNull(table, "table");
        HardwareLimits lim = limits != null ? limits : HardwareLimits.UNCONSTRAINED;
        clampInt(table, ConfigKey.SAMPLER_MAX_ANISOTROPY, Math.max(1, lim.maxSamplerAnisotropy()));
        clampInt(table, ConfigKey.MAX_RESIDENT_SECTIONS, Math.max(1, lim.maxResidentSections()));
        clampInt(table, ConfigKey.MAX_SETUP_QUADS, Math.max(1, lim.maxSetupQuads()));
        clampInt(
                table,
                ConfigKey.QUAD_ARENA_CAPACITY_SLOTS,
                Math.max(1, lim.maxQuadArenaCapacitySlots()));
        int procs = Math.max(1, lim.maxAvailableProcessors());
        clampInt(table, ConfigKey.MESHER_THREADS, procs);
        clampInt(table, ConfigKey.TEXTURE_ENCODE_THREADS, procs);
    }

    private static void clampInt(ConfigTable table, ConfigKey key, int hi) {
        int cur = table.getInt(key);
        int clamped = Math.clamp(cur, 1, hi);
        if (clamped != cur) {
            table.setRawBitsClamped(key, clamped, table.sourceLayer(key), true);
        }
    }
}
