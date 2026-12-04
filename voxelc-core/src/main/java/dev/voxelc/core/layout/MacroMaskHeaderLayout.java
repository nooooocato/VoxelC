package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code MacroMaskHeader} binary layout (16 bytes, 4-byte aligned, {@code std430}) indexing
 * dynamic 2-bit macro-block state grids stored in {@code g_MacroMaskWords[]}.
 */
public final class MacroMaskHeaderLayout {

    /** Size in bytes of one {@code MacroMaskHeader} struct. */
    public static final int BYTE_SIZE = 16;
    /** Alignment in bytes of {@code MacroMaskHeader}. */
    public static final int ALIGNMENT = 4;

    /** Offset of {@code uint wordOffset} (4B). */
    public static final int OFFSET_WORD_OFFSET = 0;
    /** Offset of {@code uint gridW} (4B). */
    public static final int OFFSET_GRID_W = 4;
    /** Offset of {@code uint gridH} (4B). */
    public static final int OFFSET_GRID_H = 8;
    /** Offset of {@code uint maxMipThreshold} (4B). */
    public static final int OFFSET_MAX_MIP_THRESHOLD = 12;

    /** 2-bit macro-block state: all texels in cell are below alpha threshold ({@code 0b00}). */
    public static final int STATE_EMPTY = 0;
    /** 2-bit macro-block state: all texels in cell pass alpha threshold ({@code 0b01}). */
    public static final int STATE_SOLID = 1;
    /** 2-bit macro-block state: cell contains mixed alpha texels ({@code 0b10} / {@code 0b11}). */
    public static final int STATE_MIXED = 2;

    private MacroMaskHeaderLayout() {
    }

    /**
     * Immutable CPU mirror of the 16-byte {@code MacroMaskHeader} GPU struct.
     *
     * @param wordOffset      starting index in {@code g_MacroMaskWords[]}
     * @param gridW           number of macro-block columns
     * @param gridH           number of macro-block rows
     * @param maxMipThreshold maximum analytic mip level at which macro-block culling applies
     */
    public record MacroMaskHeader(
            int wordOffset,
            int gridW,
            int gridH,
            int maxMipThreshold
    ) {
        public MacroMaskHeader {
            if (wordOffset < 0) {
                throw new IllegalArgumentException("wordOffset must be >= 0, got " + wordOffset);
            }
            if (gridW <= 0) {
                throw new IllegalArgumentException("gridW must be > 0, got " + gridW);
            }
            if (gridH <= 0) {
                throw new IllegalArgumentException("gridH must be > 0, got " + gridH);
            }
            if (maxMipThreshold < 0) {
                throw new IllegalArgumentException("maxMipThreshold must be >= 0, got " + maxMipThreshold);
            }
        }
    }

    /**
     * Writes a {@link MacroMaskHeader} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param header     header to serialize
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(MacroMaskHeader header, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(header, "header");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset + OFFSET_WORD_OFFSET, header.wordOffset());
        buf.putInt(byteOffset + OFFSET_GRID_W, header.gridW());
        buf.putInt(byteOffset + OFFSET_GRID_H, header.gridH());
        buf.putInt(byteOffset + OFFSET_MAX_MIP_THRESHOLD, header.maxMipThreshold());
    }

    /**
     * Reads a {@link MacroMaskHeader} from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link MacroMaskHeader}
     */
    public static MacroMaskHeader readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new MacroMaskHeader(
                buf.getInt(byteOffset + OFFSET_WORD_OFFSET),
                buf.getInt(byteOffset + OFFSET_GRID_W),
                buf.getInt(byteOffset + OFFSET_GRID_H),
                buf.getInt(byteOffset + OFFSET_MAX_MIP_THRESHOLD)
        );
    }
}
