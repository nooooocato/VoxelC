package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.HardwareSnapshot;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkSpecializationInfo;
import org.lwjgl.vulkan.VkSpecializationMapEntry;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Tier B Vulkan Specialization Constants for scalar compute-pipeline tuning knobs
 * ({@code [[vk::constant_id(N)]]} in {@code common/config.slang}).
 *
 * <p>Allows driver-level constant folding and dead-branch elimination at {@code vkCreateComputePipelines}
 * time without triggering Slang recompilation or invalidating shader cache keys.
 *
 * @param heavyTileChunkQuads   fallback heavy-tile split threshold ({@code constant_id = 0})
 * @param enableCutoutAlphaMask whether 16x16 cutout alpha bitmask fast-path is enabled ({@code constant_id = 1})
 * @param enableTileLights      whether tile-local light culling is enabled ({@code constant_id = 2})
 * @param enableDiagCounters    whether per-pixel/per-subblock hot-loop diagnostic counters are enabled ({@code constant_id = 3})
 */
public record SpecializationConstants(
        int heavyTileChunkQuads,
        boolean enableCutoutAlphaMask,
        boolean enableTileLights,
        boolean enableDiagCounters
) {

    /** {@code [[vk::constant_id(0)]]} for {@code kHeavyTileChunkQuads}. */
    public static final int ID_HEAVY_TILE_CHUNK_QUADS = 0;

    /** {@code [[vk::constant_id(1)]]} for {@code kEnableCutoutAlphaMask}. */
    public static final int ID_ENABLE_CUTOUT_ALPHA_MASK = 1;

    /** {@code [[vk::constant_id(2)]]} for {@code kEnableTileLights}. */
    public static final int ID_ENABLE_TILE_LIGHTS = 2;

    /** {@code [[vk::constant_id(3)]]} for {@code kEnableDiagCounters}. */
    public static final int ID_ENABLE_DIAG_COUNTERS = 3;

    /** Default specialization constants matching {@code common/config.slang} defaults. */
    public static final SpecializationConstants DEFAULT = new SpecializationConstants(256, true, false, false);

    public SpecializationConstants {
        if (heavyTileChunkQuads <= 0) {
            throw new IllegalArgumentException("heavyTileChunkQuads must be > 0");
        }
    }

    /**
     * Convenience constructor defaulting {@code enableDiagCounters} to {@code false}.
     *
     * @param heavyTileChunkQuads   fallback heavy-tile split threshold ({@code constant_id = 0})
     * @param enableCutoutAlphaMask whether 16x16 cutout alpha bitmask fast-path is enabled ({@code constant_id = 1})
     * @param enableTileLights      whether tile-local light culling is enabled ({@code constant_id = 2})
     */
    public SpecializationConstants(
            int heavyTileChunkQuads,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights) {
        this(heavyTileChunkQuads, enableCutoutAlphaMask, enableTileLights, false);
    }

    /**
     * Derives specialization constants from a {@link HardwareSnapshot} and runtime flags,
     * defaulting {@code enableDiagCounters} to {@code false}.
     *
     * @param snapshot              active hardware snapshot (nullable)
     * @param enableCutoutAlphaMask whether cutout alpha bitmask fast-path is enabled
     * @param enableTileLights      whether tile lights are enabled
     * @return immutable specialization constants
     */
    public static SpecializationConstants from(
            HardwareSnapshot snapshot,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights) {
        return from(snapshot, enableCutoutAlphaMask, enableTileLights, false);
    }

    /**
     * Derives specialization constants from a {@link HardwareSnapshot} and runtime flags.
     *
     * @param snapshot              active hardware snapshot (nullable)
     * @param enableCutoutAlphaMask whether cutout alpha bitmask fast-path is enabled
     * @param enableTileLights      whether tile lights are enabled
     * @param enableDiagCounters    whether hot-loop diagnostic counters are enabled
     * @return immutable specialization constants
     */
    public static SpecializationConstants from(
            HardwareSnapshot snapshot,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights,
            boolean enableDiagCounters) {
        int chunkQuads = snapshot != null && snapshot.heavyTileChunkQuads() > 0
                ? snapshot.heavyTileChunkQuads()
                : 256;
        return new SpecializationConstants(chunkQuads, enableCutoutAlphaMask, enableTileLights, enableDiagCounters);
    }

    /**
     * Allocates and populates a {@link VkSpecializationInfo} on {@code stack} for
     * {@code VkPipelineShaderStageCreateInfo.pSpecializationInfo(...)}.
     *
     * @param stack active LWJGL {@link MemoryStack}
     * @return populated {@link VkSpecializationInfo}
     */
    public VkSpecializationInfo toVkSpecializationInfo(MemoryStack stack) {
        VkSpecializationMapEntry.Buffer entries = VkSpecializationMapEntry.calloc(4, stack);
        entries.get(0)
                .constantID(ID_HEAVY_TILE_CHUNK_QUADS)
                .offset(0)
                .size(Integer.BYTES);
        entries.get(1)
                .constantID(ID_ENABLE_CUTOUT_ALPHA_MASK)
                .offset(Integer.BYTES)
                .size(Integer.BYTES);
        entries.get(2)
                .constantID(ID_ENABLE_TILE_LIGHTS)
                .offset(Integer.BYTES * 2)
                .size(Integer.BYTES);
        entries.get(3)
                .constantID(ID_ENABLE_DIAG_COUNTERS)
                .offset(Integer.BYTES * 3)
                .size(Integer.BYTES);

        ByteBuffer data = stack.malloc(Integer.BYTES * 4).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0, heavyTileChunkQuads);
        data.putInt(Integer.BYTES, enableCutoutAlphaMask ? 1 : 0);
        data.putInt(Integer.BYTES * 2, enableTileLights ? 1 : 0);
        data.putInt(Integer.BYTES * 3, enableDiagCounters ? 1 : 0);

        return VkSpecializationInfo.calloc(stack)
                .pMapEntries(entries)
                .pData(data);
    }
}
