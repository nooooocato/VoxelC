package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code TileWorkItem} binary layout (16 bytes, 16-byte aligned, {@code std430}) matching Spec Section 2.5.
 *
 * <p>Emitted by {@code tile_prefix_sum} for Bin 0 (with heavy-tile splitting) and Bin 1.
 * Bit 0 of {@code flags} ({@link #FLAG_IS_SPLIT}) controls whether {@code raster_larrabee}
 * writes out with plain non-atomic stores ({@code 0}) or Read-Before-Atomic 64-bit
 * {@code InterlockedMax} ({@code 1}).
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

    private TileWorkItemLayout() {
    }

    /**
     * Immutable CPU mirror of the 16-byte {@code TileWorkItem} GPU struct.
     *
     * @param tileId     linear 32x32 tile index
     * @param quadOffset start index in {@code tileQuadIndices}
     * @param quadCount  number of quads in this work item
     * @param flags      bit 0 = {@code isSplit}
     */
    public record TileWorkItem(int tileId, int quadOffset, int quadCount, int flags) {
        /**
         * Creates a normal (unsplit) work item using plain non-atomic writeout.
         *
         * @param tileId     tile index
         * @param quadOffset start index in {@code tileQuadIndices}
         * @param quadCount  quad count
         * @return normal {@link TileWorkItem}
         */
        public static TileWorkItem ofNormal(int tileId, int quadOffset, int quadCount) {
            return new TileWorkItem(tileId, quadOffset, quadCount, 0);
        }

        /**
         * Creates a split heavy-tile chunk work item requiring atomic 64-bit merge writeout.
         *
         * @param tileId     tile index
         * @param quadOffset chunk start index in {@code tileQuadIndices}
         * @param quadCount  chunk quad count
         * @return split {@link TileWorkItem}
         */
        public static TileWorkItem ofSplit(int tileId, int quadOffset, int quadCount) {
            return new TileWorkItem(tileId, quadOffset, quadCount, FLAG_IS_SPLIT);
        }

        /** @return {@code true} if {@code flags[0]} ({@code isSplit}) is set. */
        public boolean isSplit() {
            return (flags & FLAG_IS_SPLIT) != 0;
        }
    }

    /**
     * Writes a {@link TileWorkItem} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param item       work item to serialize
     * @param buf        target little-endian buffer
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
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link TileWorkItem}
     */
    public static TileWorkItem readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new TileWorkItem(
                buf.getInt(byteOffset + OFFSET_TILE_ID),
                buf.getInt(byteOffset + OFFSET_QUAD_OFFSET),
                buf.getInt(byteOffset + OFFSET_QUAD_COUNT),
                buf.getInt(byteOffset + OFFSET_FLAGS)
        );
    }
}
