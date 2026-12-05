package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.HardwareSnapshot;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkSpecializationInfo;
import org.lwjgl.vulkan.VkSpecializationMapEntry;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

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
 * @param enableTierATextures   whether Tier A {@code Sampler2DArray} sampling paths are active ({@code constant_id = 4})
 * @param enableStaticBindless  whether static terrain bindless {@code g_Textures} fallback is active ({@code constant_id = 5})
 */
public record SpecializationConstants(
        int heavyTileChunkQuads,
        boolean enableCutoutAlphaMask,
        boolean enableTileLights,
        boolean enableDiagCounters,
        boolean enableTierATextures,
        boolean enableStaticBindless
) {

    /** {@code [[vk::constant_id(0)]]} for {@code kHeavyTileChunkQuads}. */
    public static final int ID_HEAVY_TILE_CHUNK_QUADS = 0;

    /** {@code [[vk::constant_id(1)]]} for {@code kEnableCutoutAlphaMask}. */
    public static final int ID_ENABLE_CUTOUT_ALPHA_MASK = 1;

    /** {@code [[vk::constant_id(2)]]} for {@code kEnableTileLights}. */
    public static final int ID_ENABLE_TILE_LIGHTS = 2;

    /** {@code [[vk::constant_id(3)]]} for {@code kEnableDiagCounters}. */
    public static final int ID_ENABLE_DIAG_COUNTERS = 3;

    /** {@code [[vk::constant_id(4)]]} for {@code kEnableTierATextures}. */
    public static final int ID_ENABLE_TIER_A_TEXTURES = 4;

    /** {@code [[vk::constant_id(5)]]} for {@code kEnableStaticBindless}. */
    public static final int ID_ENABLE_STATIC_BINDLESS = 5;

    /** Default specialization constants matching {@code common/config.slang} defaults. */
    public static final SpecializationConstants DEFAULT =
            new SpecializationConstants(256, true, false, false, false, false);

    public SpecializationConstants {
        if (heavyTileChunkQuads <= 0) {
            throw new IllegalArgumentException("heavyTileChunkQuads must be > 0");
        }
    }

    /**
     * Convenience constructor defaulting {@code enableDiagCounters}, {@code enableTierATextures},
     * and {@code enableStaticBindless} to {@code false}.
     */
    public SpecializationConstants(
            int heavyTileChunkQuads,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights) {
        this(heavyTileChunkQuads, enableCutoutAlphaMask, enableTileLights, false, false, false);
    }

    /**
     * Convenience constructor defaulting {@code enableTierATextures} and {@code enableStaticBindless}
     * to {@code false}.
     */
    public SpecializationConstants(
            int heavyTileChunkQuads,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights,
            boolean enableDiagCounters) {
        this(heavyTileChunkQuads, enableCutoutAlphaMask, enableTileLights, enableDiagCounters, false, false);
    }

    /**
     * Derives specialization constants from a {@link HardwareSnapshot} and runtime flags,
     * defaulting {@code enableDiagCounters}, {@code enableTierATextures}, and {@code enableStaticBindless}
     * to {@code false}.
     */
    public static SpecializationConstants from(
            HardwareSnapshot snapshot,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights) {
        return from(snapshot, enableCutoutAlphaMask, enableTileLights, false, false, false);
    }

    /**
     * Derives specialization constants from a {@link HardwareSnapshot} and runtime flags,
     * defaulting {@code enableTierATextures} and {@code enableStaticBindless} to {@code false}.
     */
    public static SpecializationConstants from(
            HardwareSnapshot snapshot,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights,
            boolean enableDiagCounters) {
        return from(snapshot, enableCutoutAlphaMask, enableTileLights, enableDiagCounters, false, false);
    }

    /**
     * Derives specialization constants from a {@link HardwareSnapshot} and full Tier B toggles.
     */
    public static SpecializationConstants from(
            HardwareSnapshot snapshot,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights,
            boolean enableDiagCounters,
            boolean enableTierATextures,
            boolean enableStaticBindless) {
        int chunkQuads = snapshot != null && snapshot.heavyTileChunkQuads() > 0
                ? snapshot.heavyTileChunkQuads()
                : 256;
        return new SpecializationConstants(
                chunkQuads,
                enableCutoutAlphaMask,
                enableTileLights,
                enableDiagCounters,
                enableTierATextures,
                enableStaticBindless);
    }

    /**
     * Allocates and populates a {@link VkSpecializationInfo} on {@code stack} for
     * {@code VkPipelineShaderStageCreateInfo.pSpecializationInfo(...)}.
     *
     * @param stack active LWJGL {@link MemoryStack}
     * @return populated {@link VkSpecializationInfo}
     */
    public VkSpecializationInfo toVkSpecializationInfo(MemoryStack stack) {
        VkSpecializationMapEntry.Buffer entries = VkSpecializationMapEntry.calloc(6, stack);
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
        entries.get(4)
                .constantID(ID_ENABLE_TIER_A_TEXTURES)
                .offset(Integer.BYTES * 4)
                .size(Integer.BYTES);
        entries.get(5)
                .constantID(ID_ENABLE_STATIC_BINDLESS)
                .offset(Integer.BYTES * 5)
                .size(Integer.BYTES);

        ByteBuffer data = stack.malloc(Integer.BYTES * 6).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0, heavyTileChunkQuads);
        data.putInt(Integer.BYTES, enableCutoutAlphaMask ? 1 : 0);
        data.putInt(Integer.BYTES * 2, enableTileLights ? 1 : 0);
        data.putInt(Integer.BYTES * 3, enableDiagCounters ? 1 : 0);
        data.putInt(Integer.BYTES * 4, enableTierATextures ? 1 : 0);
        data.putInt(Integer.BYTES * 5, enableStaticBindless ? 1 : 0);

        return VkSpecializationInfo.calloc(stack)
                .pMapEntries(entries)
                .pData(data);
    }

    /**
     * Returns an immutable key-value metadata map reflecting all Tier B specialization constants.
     *
     * @return immutable metadata map
     */
    public Map<String, String> toMetadataMap() {
        Map<String, String> meta = new LinkedHashMap<>(6);
        meta.put("kHeavyTileChunkQuads", Integer.toString(heavyTileChunkQuads));
        meta.put("kEnableCutoutAlphaMask", enableCutoutAlphaMask ? "1" : "0");
        meta.put("kEnableTileLights", enableTileLights ? "1" : "0");
        meta.put("kEnableDiagCounters", enableDiagCounters ? "1" : "0");
        meta.put("kEnableTierATextures", enableTierATextures ? "1" : "0");
        meta.put("kEnableStaticBindless", enableStaticBindless ? "1" : "0");
        return Collections.unmodifiableMap(meta);
    }
}
