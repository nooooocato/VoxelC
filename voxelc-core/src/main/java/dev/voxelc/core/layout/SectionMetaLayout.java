package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;
import java.util.function.IntUnaryOperator;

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
    /** Flag bit 4: {@code reserved.xy} holds valid monotonic Stream 1 Cutout LOD prefix bounds. */
    public static final int FLAG_HAS_STREAM1_BOUNDS = 1 << 4;

    /**
     * Packed Stream 1 bucket prefix boundaries stored inside {@code SectionMeta.reserved.xy}
     * ({@code uint16[4]} cumulative counts: {@code [p0, p1, p2, p3]}).
     *
     * @param valid      {@code true} when {@code stream1Quads} is partitioned in survival order
     * @param boundsLow  {@code (p0 & 0xFFFF) | ((p1 & 0xFFFF) << 16)}
     * @param boundsHigh {@code (p2 & 0xFFFF) | ((p3 & 0xFFFF) << 16)}
     */
    public record Stream1Bounds(boolean valid, int boundsLow, int boundsHigh) {
        public static final Stream1Bounds EMPTY = new Stream1Bounds(false, 0, 0);
    }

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
     * @param stream1BoundsLow  packed {@code uint16[2]} Stream 1 survival prefix ends {@code (p0, p1)}
     * @param stream1BoundsHigh packed {@code uint16[2]} Stream 1 survival prefix ends {@code (p2, p3)}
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
            int lightGridSlot,
            int stream1BoundsLow,
            int stream1BoundsHigh
    ) {
        /** Backward-compatible constructor with zeroed {@code reserved} Stream 1 prefix bounds. */
        public SectionMeta(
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
            this(sectionX, sectionY, sectionZ,
                    voxelQuadOffset, voxelQuadCount,
                    generalQuadOffset, generalQuadCount,
                    occupancyOffset, lodAndFlags, lightGridSlot,
                    0, 0);
        }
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
        return packLodAndFlags(lod, active, hasTranslucent, false);
    }

    /**
     * Packs {@code lodAndFlags} including whether {@code reserved.xy} holds Stream 1 prefix bounds.
     */
    public static int packLodAndFlags(
            int lod, boolean active, boolean hasTranslucent, boolean hasStream1Bounds) {
        LayoutBuffers.requireRange("lod", lod, 0, 3);
        return lod
                | (active ? FLAG_ACTIVE : 0)
                | (hasTranslucent ? FLAG_HAS_TRANSLUCENT : 0)
                | (hasStream1Bounds ? FLAG_HAS_STREAM1_BOUNDS : 0);
    }

    /** @param lodAndFlags packed word @return {@code true} if Stream 1 prefix bounds are packed. */
    public static boolean hasStream1Bounds(int lodAndFlags) {
        return (lodAndFlags & FLAG_HAS_STREAM1_BOUNDS) != 0;
    }

    /**
     * Maps a {@code cutoutLodTag} ({@code 0..7}) to its survival-order Stream 1 bucket ({@code 0..4}).
     * Longest-living quads come first so GPU {@code quad_setup} can truncate the tail without
     * loading culled 80-byte {@code GeneralQuad} structs.
     */
    public static int stream1SurvivalBucket(int cutoutLodTag) {
        return switch (cutoutLodTag) {
            case GeneralQuadLayout.CUTOUT_LOD_CLUTTER -> 1;
            case GeneralQuadLayout.CUTOUT_LOD_SHELL_1 -> 2;
            case GeneralQuadLayout.CUTOUT_LOD_SHELL_2 -> 3;
            case GeneralQuadLayout.CUTOUT_LOD_SHELL_3 -> 4;
            default -> 0;
        };
    }

    /**
     * Verifies bucket monotonicity and computes 4 {@code uint16} prefix end bounds
     * {@code [p0=end(bucket0), p1=end(bucket1), p2=end(bucket2), p3=end(bucket3)]}
     * using the default legacy survival bucketing.
     */
    public static Stream1Bounds computeSortedBounds(List<GeneralQuadLayout.GeneralQuad> quads) {
        return computeSortedBounds(quads, SectionMetaLayout::stream1SurvivalBucket);
    }

    /**
     * Verifies bucket monotonicity and computes 4 {@code uint16} prefix end bounds
     * {@code [p0=end(bucket0), p1=end(bucket1), p2=end(bucket2), p3=end(bucket3)]}
     * using the supplied dynamic {@code profileId -> bucket (0..4)} lookup.
     *
     * @param quads              Stream 1 quads partitioned in survival order
     * @param profileIdToBucket  maps 4-bit {@code lodProfileId} ({@code 0..15}) to survival bucket ({@code 0..4})
     * @return monotonic prefix bounds or {@link Stream1Bounds#EMPTY} if unsorted
     */
    public static Stream1Bounds computeSortedBounds(
            List<GeneralQuadLayout.GeneralQuad> quads,
            IntUnaryOperator profileIdToBucket
    ) {
        Objects.requireNonNull(profileIdToBucket, "profileIdToBucket");
        if (quads == null || quads.isEmpty()) {
            return new Stream1Bounds(true, 0, 0);
        }
        int count = quads.size();
        if (count > 0xFFFF) {
            return Stream1Bounds.EMPTY;
        }
        int prevBucket = 0;
        int[] ends = new int[5];
        for (int i = 0; i < count; i++) {
            int bucket = Math.clamp(
                    profileIdToBucket.applyAsInt(GeneralQuadLayout.lodProfileId(quads.get(i).packedMeta())),
                    0, 4);
            if (bucket < prevBucket) {
                return Stream1Bounds.EMPTY;
            }
            while (prevBucket < bucket) {
                ends[prevBucket++] = i;
            }
        }
        while (prevBucket < 5) {
            ends[prevBucket++] = count;
        }
        int low = (ends[0] & 0xFFFF) | ((ends[1] & 0xFFFF) << 16);
        int high = (ends[2] & 0xFFFF) | ((ends[3] & 0xFFFF) << 16);
        return new Stream1Bounds(true, low, high);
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
        buf.putInt(byteOffset + OFFSET_RESERVED, meta.stream1BoundsLow());
        buf.putInt(byteOffset + OFFSET_RESERVED + 4, meta.stream1BoundsHigh());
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
                buf.getInt(byteOffset + OFFSET_LIGHT_GRID_SLOT),
                buf.getInt(byteOffset + OFFSET_RESERVED),
                buf.getInt(byteOffset + OFFSET_RESERVED + 4)
        );
    }
}
