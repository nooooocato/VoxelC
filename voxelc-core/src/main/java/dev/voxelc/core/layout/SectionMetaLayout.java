package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code SectionMeta} binary layout (48 bytes, 16-byte aligned, {@code std430}) matching Spec Section 2.3.
 */
public final class SectionMetaLayout {

    /** Size in bytes of one {@code SectionMeta} struct. */
    public static final int BYTE_SIZE = 48;
    /** Alignment in bytes of {@code SectionMeta}. */
    public static final int ALIGNMENT = 16;

    /** Offset of {@code int3 sectionCoord} (12B). */
    public static final int OFFSET_SECTION_COORD = 0;
    /** Offset of {@code uint voxelQuadOffset} (4B). */
    public static final int OFFSET_VOXEL_QUAD_OFFSET = 12;
    /** Offset of {@code uint voxelQuadCount} (4B). */
    public static final int OFFSET_VOXEL_QUAD_COUNT = 16;
    /** Offset of {@code uint generalQuadOffset} (4B). */
    public static final int OFFSET_GENERAL_QUAD_OFFSET = 20;
    /** Offset of {@code uint generalQuadCount} (4B). */
    public static final int OFFSET_GENERAL_QUAD_COUNT = 24;
    /** Offset of reserved {@code uint occupancyOffset} (4B, {@code sectionSlot * 64} uint64 words). */
    public static final int OFFSET_OCCUPANCY_OFFSET = 28;
    /** Offset of {@code uint lodAndFlags} (4B: {@code [1:0]} reserved LOD, {@code [2]} active, {@code [3]} hasTranslucent). */
    public static final int OFFSET_LOD_AND_FLAGS = 32;
    /** Offset of {@code uint lightGridSlot} (4B). */
    public static final int OFFSET_LIGHT_GRID_SLOT = 36;
    /** Offset of zero-padded {@code uint2 reserved} (8B). */
    public static final int OFFSET_RESERVED = 40;

    /** Reserved {@code OccupancyBitmap} uint64 word count per section. */
    public static final int OCCUPANCY_WORDS_PER_SECTION = 64;
    /** Reserved {@code OccupancyBitmap} byte size per section (512B). */
    public static final int OCCUPANCY_BYTES_PER_SECTION = 512;
    /** Per-section padded 18x18x18 {@code LightGrid} byte size (5,832B). */
    public static final int LIGHT_GRID_BYTES_PER_SECTION = 5_832;
    /** Per-section 256-entry ARGB {@code BiomePalette} byte size (1,024B). */
    public static final int BIOME_PALETTE_BYTES_PER_SECTION = 1_024;

    /** Bitmask for reserved LOD bits {@code [1:0]}. */
    public static final int LOD_MASK = 0x3;
    /** Flag bit 2: section is active and resident. */
    public static final int FLAG_ACTIVE = 1 << 2;
    /** Flag bit 3: section contains translucent Stream 1 quads. */
    public static final int FLAG_HAS_TRANSLUCENT = 1 << 3;

    private SectionMetaLayout() {
    }

    /**
     * Immutable CPU mirror of the 48-byte {@code SectionMeta} GPU struct.
     *
     * @param sectionX          world section X coordinate
     * @param sectionY          world section Y coordinate
     * @param sectionZ          world section Z coordinate
     * @param voxelQuadOffset   start index in {@code QuadData[]} (Stream 0)
     * @param voxelQuadCount    count of Stream 0 quads
     * @param generalQuadOffset start index in {@code staticGeneralQuads[]} (Stream 1)
     * @param generalQuadCount  count of Stream 1 quads
     * @param occupancyOffset   reserved offset into {@code OccupancyBitmap[]} ({@code sectionSlot * 64})
     * @param lodAndFlags       packed {@code lodAndFlags} word
     * @param lightGridSlot     index into {@code LightGrid[]} (equals {@code sectionSlot})
     */
    public record SectionMeta(
            int sectionX,
            int sectionY,
            int sectionZ,
            int voxelQuadOffset,
            int voxelQuadCount,
            int generalQuadOffset,
            int generalQuadCount,
            int occupancyOffset,
            int lodAndFlags,
            int lightGridSlot
    ) {
    }

    /**
     * Packs {@code lodAndFlags} from reserved LOD bits and section flags.
     *
     * @param lod            reserved LOD level in {@code [0, 3]}
     * @param active         whether section is active
     * @param hasTranslucent whether section has translucent geometry
     * @return packed {@code lodAndFlags} word
     */
    public static int packLodAndFlags(int lod, boolean active, boolean hasTranslucent) {
        LayoutBuffers.requireRange("lod", lod, 0, 3);
        return lod | (active ? FLAG_ACTIVE : 0) | (hasTranslucent ? FLAG_HAS_TRANSLUCENT : 0);
    }

    /** @param lodAndFlags packed word @return reserved LOD level in {@code [0, 3]}. */
    public static int unpackLod(int lodAndFlags) {
        return lodAndFlags & LOD_MASK;
    }

    /** @param lodAndFlags packed word @return {@code true} if active flag is set. */
    public static boolean isActive(int lodAndFlags) {
        return (lodAndFlags & FLAG_ACTIVE) != 0;
    }

    /** @param lodAndFlags packed word @return {@code true} if hasTranslucent flag is set. */
    public static boolean hasTranslucent(int lodAndFlags) {
        return (lodAndFlags & FLAG_HAS_TRANSLUCENT) != 0;
    }

    /**
     * Writes a {@link SectionMeta} struct in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param meta       section metadata to serialize
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(SectionMeta meta, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(meta, "meta");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset + OFFSET_SECTION_COORD, meta.sectionX());
        buf.putInt(byteOffset + OFFSET_SECTION_COORD + 4, meta.sectionY());
        buf.putInt(byteOffset + OFFSET_SECTION_COORD + 8, meta.sectionZ());
        buf.putInt(byteOffset + OFFSET_VOXEL_QUAD_OFFSET, meta.voxelQuadOffset());
        buf.putInt(byteOffset + OFFSET_VOXEL_QUAD_COUNT, meta.voxelQuadCount());
        buf.putInt(byteOffset + OFFSET_GENERAL_QUAD_OFFSET, meta.generalQuadOffset());
        buf.putInt(byteOffset + OFFSET_GENERAL_QUAD_COUNT, meta.generalQuadCount());
        buf.putInt(byteOffset + OFFSET_OCCUPANCY_OFFSET, meta.occupancyOffset());
        buf.putInt(byteOffset + OFFSET_LOD_AND_FLAGS, meta.lodAndFlags());
        buf.putInt(byteOffset + OFFSET_LIGHT_GRID_SLOT, meta.lightGridSlot());
        buf.putInt(byteOffset + OFFSET_RESERVED, 0);
        buf.putInt(byteOffset + OFFSET_RESERVED + 4, 0);
    }

    /**
     * Writes 48 zero bytes (used to clear evicted section slots).
     *
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeZeroed(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        for (int off = 0; off < BYTE_SIZE; off += 4) {
            buf.putInt(byteOffset + off, 0);
        }
    }

    /**
     * Reads a {@link SectionMeta} struct from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link SectionMeta}
     */
    public static SectionMeta readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new SectionMeta(
                buf.getInt(byteOffset + OFFSET_SECTION_COORD),
                buf.getInt(byteOffset + OFFSET_SECTION_COORD + 4),
                buf.getInt(byteOffset + OFFSET_SECTION_COORD + 8),
                buf.getInt(byteOffset + OFFSET_VOXEL_QUAD_OFFSET),
                buf.getInt(byteOffset + OFFSET_VOXEL_QUAD_COUNT),
                buf.getInt(byteOffset + OFFSET_GENERAL_QUAD_OFFSET),
                buf.getInt(byteOffset + OFFSET_GENERAL_QUAD_COUNT),
                buf.getInt(byteOffset + OFFSET_OCCUPANCY_OFFSET),
                buf.getInt(byteOffset + OFFSET_LOD_AND_FLAGS),
                buf.getInt(byteOffset + OFFSET_LIGHT_GRID_SLOT)
        );
    }
}
