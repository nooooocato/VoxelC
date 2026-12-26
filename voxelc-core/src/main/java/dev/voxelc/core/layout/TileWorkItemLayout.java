package dev.voxelc.core.layout;

import dev.voxelc.schema.layout.LayoutBuffers;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code TileWorkItem} binary layout (16 bytes, 16-byte aligned, {@code std430}) matching Spec
 * Section 2.5.
 *
 * <p>Emitted by {@code tile_prefix_sum} for Bin 0 (with heavy-tile splitting) and Bin 1. Bit 0 of
 * {@code flags} ({@link #FLAG_IS_SPLIT}) controls whether {@code raster_larrabee} writes out with
 * plain non-atomic stores ({@code 0}) or Read-Before-Atomic 64-bit {@code InterlockedMax} ({@code
 * 1}).
 */
public final class TileWorkItemLayout {

    /** Size in bytes of one {@code TileWorkItem} struct ({@code uint4}). */
    public static final int BYTE_SIZE = 16;

    /** Alignment in bytes of {@code TileWorkItem}. */
    public static final int ALIGNMENT = 16;

    /** Offset of {@code uint tileId} (4B). */
    public static final int OFFSET_TILE_ID = 0;

    /** Offset of {@code uint quadOffset} (4B). */
    public static final int OFFSET_QUAD_OFFSET = 4;

    /** Offset of {@code uint quadCount} (4B). */
    public static final int OFFSET_QUAD_COUNT = 8;

    /** Offset of {@code uint flags} (4B). */
    public static final int OFFSET_FLAGS = 12;

    /** {@code flags[0]}: set when this work item is a split chunk of a heavy tile. */
    public static final int FLAG_IS_SPLIT = 1;

    /**
     * Low 4-bit mask for control flags ({@code flags[0] = isSplit}, {@code flags[2:1] =
     * quarterPass}, {@code flags[3]} reserved).
     */
    public static final int FLAG_BITS_MASK = 0xF;

    /** 14-bit mask for packed 32x32 tile coordinate components ({@code 0..16383}). */
    public static final int COORD_BIT_MASK = 0x3FFF;

    /** Bit shift of 14-bit {@code tx} inside {@code flags[17:4]}. */
    public static final int SHIFT_TILE_X = 4;

    /** Bit shift of 14-bit {@code ty} inside {@code flags[31:18]}. */
    public static final int SHIFT_TILE_Y = 18;

    private TileWorkItemLayout() {}

    /**
     * Packs low 4-bit control flags with 14-bit tile coordinates {@code (tx, ty)} into {@code
     * flags[31:4]}.
     *
     * @param baseFlags control flags in bits {@code [3:0]}
     * @param tx 32x32 tile X coordinate ({@code 0..16383})
     * @param ty 32x32 tile Y coordinate ({@code 0..16383})
     * @return packed 32-bit {@code TileWorkItem.flags}
     */
    public static int packFlags(int baseFlags, int tx, int ty) {
        return (baseFlags & FLAG_BITS_MASK)
                | ((tx & COORD_BIT_MASK) << SHIFT_TILE_X)
                | ((ty & COORD_BIT_MASK) << SHIFT_TILE_Y);
    }

    /**
     * Unpacks the 14-bit tile X coordinate from {@code flags[17:4]}.
     *
     * @param flags packed {@code TileWorkItem.flags}
     * @return 32x32 tile X coordinate
     */
    public static int unpackTileX(int flags) {
        return (flags >>> SHIFT_TILE_X) & COORD_BIT_MASK;
    }

    /**
     * Unpacks the 14-bit tile Y coordinate from {@code flags[31:18]}.
     *
     * @param flags packed {@code TileWorkItem.flags}
     * @return 32x32 tile Y coordinate
     */
    public static int unpackTileY(int flags) {
        return (flags >>> SHIFT_TILE_Y) & COORD_BIT_MASK;
    }

    /**
     * Immutable CPU mirror of the 16-byte {@code TileWorkItem} GPU struct.
     *
     * @param tileId linear 32x32 tile index
     * @param quadOffset start index in {@code tileQuadIndices}
     * @param quadCount number of quads in this work item
     * @param flags bits {@code [0]} = {@code isSplit}, {@code [2:1]} = {@code quarterPass}, {@code
     *     [17:4]} = {@code tx14}, {@code [31:18]} = {@code ty14}
     */
    public record TileWorkItem(int tileId, int quadOffset, int quadCount, int flags) {
        /**
         * Creates a normal (unsplit) work item using plain non-atomic writeout.
         *
         * @param tileId tile index
         * @param quadOffset start index in {@code tileQuadIndices}
         * @param quadCount quad count
         * @return normal {@link TileWorkItem}
         */
        public static TileWorkItem ofNormal(int tileId, int quadOffset, int quadCount) {
            return new TileWorkItem(tileId, quadOffset, quadCount, 0);
        }

        /**
         * Creates a normal (unsplit) work item with packed {@code (tx, ty)} tile coordinates.
         *
         * @param tileId linear tile index
         * @param tx tile X coordinate
         * @param ty tile Y coordinate
         * @param quadOffset start index in {@code tileQuadIndices}
         * @param quadCount quad count
         * @return normal {@link TileWorkItem}
         */
        public static TileWorkItem ofNormal(
                int tileId, int tx, int ty, int quadOffset, int quadCount) {
            return new TileWorkItem(tileId, quadOffset, quadCount, packFlags(0, tx, ty));
        }

        /**
         * Creates a split heavy-tile chunk work item requiring atomic 64-bit merge writeout.
         *
         * @param tileId tile index
         * @param quadOffset chunk start index in {@code tileQuadIndices}
         * @param quadCount chunk quad count
         * @return split {@link TileWorkItem}
         */
        public static TileWorkItem ofSplit(int tileId, int quadOffset, int quadCount) {
            return new TileWorkItem(tileId, quadOffset, quadCount, FLAG_IS_SPLIT);
        }

        /**
         * Creates a split heavy-tile chunk work item with packed {@code (tx, ty)} tile coordinates.
         *
         * @param tileId linear tile index
         * @param tx tile X coordinate
         * @param ty tile Y coordinate
         * @param quadOffset chunk start index in {@code tileQuadIndices}
         * @param quadCount chunk quad count
         * @return split {@link TileWorkItem}
         */
        public static TileWorkItem ofSplit(
                int tileId, int tx, int ty, int quadOffset, int quadCount) {
            return new TileWorkItem(
                    tileId, quadOffset, quadCount, packFlags(FLAG_IS_SPLIT, tx, ty));
        }

        /**
         * @return {@code true} if {@code flags[0]} ({@code isSplit}) is set.
         */
        public boolean isSplit() {
            return (flags & FLAG_IS_SPLIT) != 0;
        }

        /**
         * @return unpacked 14-bit tile X coordinate from {@code flags[17:4]}.
         */
        public int tileX() {
            return unpackTileX(flags);
        }

        /**
         * @return unpacked 14-bit tile Y coordinate from {@code flags[31:18]}.
         */
        public int tileY() {
            return unpackTileY(flags);
        }
    }

    /**
     * Writes a {@link TileWorkItem} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param item work item to serialize
     * @param buf target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(TileWorkItem item, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(item, "item");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset + OFFSET_TILE_ID, item.tileId());
        buf.putInt(byteOffset + OFFSET_QUAD_OFFSET, item.quadOffset());
        buf.putInt(byteOffset + OFFSET_QUAD_COUNT, item.quadCount());
        buf.putInt(byteOffset + OFFSET_FLAGS, item.flags());
    }

    /**
     * Reads a {@link TileWorkItem} from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link TileWorkItem}
     */
    public static TileWorkItem readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new TileWorkItem(
                buf.getInt(byteOffset + OFFSET_TILE_ID),
                buf.getInt(byteOffset + OFFSET_QUAD_OFFSET),
                buf.getInt(byteOffset + OFFSET_QUAD_COUNT),
                buf.getInt(byteOffset + OFFSET_FLAGS));
    }
}
