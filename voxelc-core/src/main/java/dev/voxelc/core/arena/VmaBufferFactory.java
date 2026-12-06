package dev.voxelc.core.arena;

import dev.voxelc.core.layout.CutoutAlphaMaskLayout;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import org.lwjgl.vulkan.VK10;

import java.util.EnumMap;
import java.util.Map;

/**
 * Computes exact byte capacities and Vulkan usage flags for all 9 VMA Arena storage pools and staging buffers
 * matching Spec Sections 2.8 and 6.2.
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

    private VmaBufferFactory() {
    }

    /**
     * Descriptor of a buffer allocation to be realized by Vulkan/VMA or a test backend.
     *
     * @param pool       pool identifier
     * @param byteSize   exact byte size
     * @param usageFlags Vulkan {@code VkBufferUsageFlags}
     */
    public record PoolSpec(ArenaPoolId pool, long byteSize, int usageFlags) {
    }

    /**
     * Computes the Stream 1 static general quad capacity from Stream 0 quad capacity:
     * {@code max(1024, quadCapacity)} so foliage-dense biomes (e.g. jungle/bamboo) do not
     * saturate Stream 1 and trigger eviction ping-pong.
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
     * @param maxSections  maximum resident sections ({@code [1, 16_384]})
     * @return map of all 9 pool specifications
     */
    public static Map<ArenaPoolId, PoolSpec> createArenaPoolSpecs(int quadCapacity, int maxSections) {
        if (quadCapacity <= 0) {
            throw new IllegalArgumentException("quadCapacity must be > 0, got " + quadCapacity);
        }
        if (maxSections < 1 || maxSections > PrimId.MAX_RESIDENT_SECTIONS) {
            throw new IllegalArgumentException(
                    "maxSections must be in [1, " + PrimId.MAX_RESIDENT_SECTIONS + "], got " + maxSections);
        }
        int generalCap = staticGeneralQuadCapacity(quadCapacity);
        Map<ArenaPoolId, PoolSpec> specs = new EnumMap<>(ArenaPoolId.class);
        specs.put(ArenaPoolId.QUAD_DATA,
                new PoolSpec(ArenaPoolId.QUAD_DATA, (long) quadCapacity * QuadData.BYTE_SIZE, STORAGE_USAGE_FLAGS));
        specs.put(ArenaPoolId.STATIC_GENERAL_QUAD,
                new PoolSpec(ArenaPoolId.STATIC_GENERAL_QUAD,
                        (long) generalCap * GeneralQuadLayout.BYTE_SIZE, STORAGE_USAGE_FLAGS));
        specs.put(ArenaPoolId.STATIC_GENERAL_LOD_SIDECAR,
                new PoolSpec(ArenaPoolId.STATIC_GENERAL_LOD_SIDECAR,
                        (long) generalCap * StaticGeneralLodSidecarLayout.BYTE_SIZE, STORAGE_USAGE_FLAGS));
        specs.put(ArenaPoolId.SECTION_META,
                new PoolSpec(ArenaPoolId.SECTION_META,
                        (long) maxSections * SectionMetaLayout.BYTE_SIZE, STORAGE_USAGE_FLAGS));
        specs.put(ArenaPoolId.OCCUPANCY_BITMAP,
                new PoolSpec(ArenaPoolId.OCCUPANCY_BITMAP,
                        (long) maxSections * SectionMetaLayout.OCCUPANCY_BYTES_PER_SECTION, STORAGE_USAGE_FLAGS));
        specs.put(ArenaPoolId.LIGHT_GRID,
                new PoolSpec(ArenaPoolId.LIGHT_GRID,
                        (long) maxSections * SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION, STORAGE_USAGE_FLAGS));
        specs.put(ArenaPoolId.BIOME_PALETTE,
                new PoolSpec(ArenaPoolId.BIOME_PALETTE,
                        (long) maxSections * SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION, STORAGE_USAGE_FLAGS));
        specs.put(ArenaPoolId.MATERIAL_TABLE,
                new PoolSpec(ArenaPoolId.MATERIAL_TABLE,
                        (long) MaterialEntryLayout.MAX_ENTRIES * MaterialEntryLayout.BYTE_SIZE, STORAGE_USAGE_FLAGS));
        specs.put(ArenaPoolId.MATERIAL_VARIANTS,
                new PoolSpec(ArenaPoolId.MATERIAL_VARIANTS,
                        (long) MaterialVariantLayout.MAX_VARIANTS * MaterialVariantLayout.BYTE_SIZE,
                        STORAGE_USAGE_FLAGS));
        specs.put(ArenaPoolId.CUTOUT_ALPHA_MASK,
                new PoolSpec(ArenaPoolId.CUTOUT_ALPHA_MASK,
                        (long) CutoutAlphaMaskLayout.MAX_MASKS * CutoutAlphaMaskLayout.BYTE_SIZE, STORAGE_USAGE_FLAGS));
        specs.put(ArenaPoolId.DYNAMIC_ANIM_FRAME,
                new PoolSpec(ArenaPoolId.DYNAMIC_ANIM_FRAME,
                        4_096L * DynamicAnimFrameLayout.BYTE_SIZE, STORAGE_USAGE_FLAGS));
        return Map.copyOf(specs);
    }
}
