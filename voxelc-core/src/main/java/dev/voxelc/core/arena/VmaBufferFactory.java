package dev.voxelc.core.arena;

import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.util.EnumMap;
import java.util.Map;
import org.lwjgl.vulkan.VK10;

/**
 * Computes exact byte capacities and Vulkan usage flags for all 9 VMA Arena storage pools and
 * staging buffers matching Spec Sections 2.8 and 6.2.
 */
public final class VmaBufferFactory {

    /** Device-local storage + transfer destination/source usage flags for arena pools. */
    public static final int STORAGE_USAGE_FLAGS =
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                    | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
                    | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;

    /** Host-visible transfer source usage flags for staging rings. */
    public static final int STAGING_USAGE_FLAGS = VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;

    /** Minimum Stream 1 static general quad capacity (1,024 quads). */
    public static final int MIN_STATIC_GENERAL_QUADS = 1_024;

    /**
     * Dedicated toroidal 6-cascade {@code uClipmapVolume3D} VRAM footprint ({@code 6 * 128*64*128 *
     * 4B = 24 MiB}).
     */
    public static final long CLIPMAP_VOLUME_3D_BYTES = 24L * 1024L * 1024L;

    /**
     * Hard 8 GB GPU VRAM ceiling for total Arena V3 pools + {@code ClipmapVolume3D} ({@code 2.45
     * GiB = 2,508.8 MiB}).
     */
    public static final long VRAM_8GB_ARENA_AND_VOLUME_CAP_BYTES = 2_630_667_468L;

    /**
     * Decoupled Arena V3 pool capacities allowing Clipmap horizons within an 8 GB VRAM envelope.
     */
    public record ArenaCapacityConfig(
            int voxelQuadCapacity,
            int generalQuadCapacity,
            int maxSectionSlots,
            int maxLightGridSlots,
            int maxBiomePaletteSlots) {
        public ArenaCapacityConfig {
            if (voxelQuadCapacity <= 0) {
                throw new IllegalArgumentException(
                        "voxelQuadCapacity must be > 0, got " + voxelQuadCapacity);
            }
            if (generalQuadCapacity <= 0) {
                throw new IllegalArgumentException(
                        "generalQuadCapacity must be > 0, got " + generalQuadCapacity);
            }
            if (maxSectionSlots < 1 || maxSectionSlots > PrimId.ABI_MAX_OWNER_SLOTS) {
                throw new IllegalArgumentException(
                        "maxSectionSlots out of range: " + maxSectionSlots);
            }
            if (maxLightGridSlots < 1 || maxLightGridSlots > maxSectionSlots) {
                throw new IllegalArgumentException(
                        "maxLightGridSlots out of range: " + maxLightGridSlots);
            }
            if (maxBiomePaletteSlots < 1 || maxBiomePaletteSlots > maxSectionSlots) {
                throw new IllegalArgumentException(
                        "maxBiomePaletteSlots out of range: " + maxBiomePaletteSlots);
            }
        }
    }

    private VmaBufferFactory() {}

    /**
     * Descriptor of a buffer allocation to be realized by Vulkan/VMA or a test backend.
     *
     * @param pool pool identifier
     * @param byteSize exact byte size
     * @param usageFlags Vulkan {@code VkBufferUsageFlags}
     */
    public record PoolSpec(ArenaPoolId pool, long byteSize, int usageFlags) {}

    /**
     * Computes the Stream 1 static general quad capacity from Stream 0 quad capacity: {@code
     * max(1024, quadCapacity)} so foliage-dense biomes (e.g. jungle/bamboo) do not saturate Stream
     * 1 and trigger eviction ping-pong.
     *
     * @param quadCapacity Stream 0 quad slot capacity
     * @return Stream 1 static general quad slot capacity
     */
    public static int staticGeneralQuadCapacity(int quadCapacity) {
        if (quadCapacity <= 0) {
            throw new IllegalArgumentException("quadCapacity must be > 0, got " + quadCapacity);
        }
        return Math.max(MIN_STATIC_GENERAL_QUADS, quadCapacity);
    }

    /**
     * Builds the exact byte-size specifications for all 9 VMA Arena pools.
     *
     * @param quadCapacity Stream 0 quad slot capacity ({@code > 0})
     * @param maxSections maximum resident sections ({@code [1, 16_384]})
     * @return map of all 9 pool specifications
     */
    public static Map<ArenaPoolId, PoolSpec> createArenaPoolSpecs(
            int quadCapacity, int maxSections) {
        if (quadCapacity <= 0) {
            throw new IllegalArgumentException("quadCapacity must be > 0, got " + quadCapacity);
        }
        if (maxSections < 1 || maxSections > PrimId.MAX_RESIDENT_SECTIONS) {
            throw new IllegalArgumentException(
                    "maxSections must be in [1, "
                            + PrimId.MAX_RESIDENT_SECTIONS
                            + "], got "
                            + maxSections);
        }
        int generalCap = staticGeneralQuadCapacity(quadCapacity);
        return createDecoupledArenaPoolSpecs(
                new ArenaCapacityConfig(
                        quadCapacity, generalCap, maxSections, maxSections, maxSections));
    }

    /** Builds exact byte-size specifications for decoupled Arena V3 pools. */
    public static Map<ArenaPoolId, PoolSpec> createDecoupledArenaPoolSpecs(
            ArenaCapacityConfig cfg) {
        if (cfg == null) {
            throw new IllegalArgumentException("cfg must not be null");
        }
        Map<ArenaPoolId, PoolSpec> specs = new EnumMap<>(ArenaPoolId.class);
        specs.put(
                ArenaPoolId.QUAD_DATA,
                new PoolSpec(
                        ArenaPoolId.QUAD_DATA,
                        (long) cfg.voxelQuadCapacity() * QuadData.BYTE_SIZE,
                        STORAGE_USAGE_FLAGS));
        specs.put(
                ArenaPoolId.STATIC_GENERAL_QUAD,
                new PoolSpec(
                        ArenaPoolId.STATIC_GENERAL_QUAD,
                        (long) cfg.generalQuadCapacity() * GeneralQuadLayout.BYTE_SIZE,
                        STORAGE_USAGE_FLAGS));
        specs.put(
                ArenaPoolId.SECTION_META,
                new PoolSpec(
                        ArenaPoolId.SECTION_META,
                        (long) cfg.maxSectionSlots() * SectionMetaLayout.BYTE_SIZE,
                        STORAGE_USAGE_FLAGS));
        specs.put(
                ArenaPoolId.MACRO_MASK_WORD,
                new PoolSpec(
                        ArenaPoolId.MACRO_MASK_WORD,
                        (long) MacroMaskHeaderLayout.MAX_WORDS * Integer.BYTES,
                        STORAGE_USAGE_FLAGS));
        specs.put(
                ArenaPoolId.LIGHT_GRID,
                new PoolSpec(
                        ArenaPoolId.LIGHT_GRID,
                        (long) cfg.maxLightGridSlots()
                                * SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION,
                        STORAGE_USAGE_FLAGS));
        specs.put(
                ArenaPoolId.BIOME_PALETTE,
                new PoolSpec(
                        ArenaPoolId.BIOME_PALETTE,
                        (long) cfg.maxBiomePaletteSlots()
                                * SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION,
                        STORAGE_USAGE_FLAGS));
        specs.put(
                ArenaPoolId.MATERIAL_TABLE,
                new PoolSpec(
                        ArenaPoolId.MATERIAL_TABLE,
                        (long) MaterialEntryLayout.MAX_ENTRIES * MaterialEntryLayout.BYTE_SIZE,
                        STORAGE_USAGE_FLAGS));
        specs.put(
                ArenaPoolId.MATERIAL_VARIANTS,
                new PoolSpec(
                        ArenaPoolId.MATERIAL_VARIANTS,
                        (long) MaterialVariantLayout.MAX_VARIANTS * MaterialVariantLayout.BYTE_SIZE,
                        STORAGE_USAGE_FLAGS));
        specs.put(
                ArenaPoolId.MACRO_MASK_HEADER,
                new PoolSpec(
                        ArenaPoolId.MACRO_MASK_HEADER,
                        (long) MacroMaskHeaderLayout.MAX_MASKS * MacroMaskHeaderLayout.BYTE_SIZE,
                        STORAGE_USAGE_FLAGS));
        specs.put(
                ArenaPoolId.DYNAMIC_ANIM_FRAME,
                new PoolSpec(
                        ArenaPoolId.DYNAMIC_ANIM_FRAME,
                        4_096L * DynamicAnimFrameLayout.BYTE_SIZE,
                        STORAGE_USAGE_FLAGS));
        return Map.copyOf(specs);
    }

    /** Returns the sum of allocated byte sizes across all Arena pool specifications. */
    public static long totalPoolBytes(Map<ArenaPoolId, PoolSpec> specs) {
        long total = 0L;
        for (PoolSpec spec : specs.values()) {
            total += spec.byteSize();
        }
        return total;
    }
}
