package dev.voxelc.core.layout;

import dev.voxelc.schema.layout.LayoutBuffers;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * {@code MacroMaskHeader} binary layout (16 bytes, 4-byte aligned, {@code std430}) indexing dynamic
 * 2-bit macro-block state grids stored in {@code uMacroMaskWords[]} ({@code Set 0 bindings 9 &
 * 14}).
 */
public final class MacroMaskHeaderLayout {

    /** Size in bytes of one {@code MacroMaskHeader} struct. */
    public static final int BYTE_SIZE = 16;

    /** Alignment in bytes of {@code MacroMaskHeader}. */
    public static final int ALIGNMENT = 4;

    /** Maximum registered macro-block mask headers ({@code 16,384}, 256 KiB total). */
    public static final int MAX_MASKS = 16_384;

    /**
     * Maximum packed {@code uint32} 2-bit state words in {@code uMacroMaskWords[]} ({@code
     * 262,144}, 1 MiB).
     */
    public static final int MAX_WORDS = 262_144;

    /** Default macro-block cell edge length in texels ({@code 8x8}). */
    public static final int DEFAULT_CELL_SIZE = 8;

    /**
     * Default maximum analytic mip level at which macro-block culling applies ({@code Mip 0..1}).
     */
    public static final int DEFAULT_MAX_MIP_THRESHOLD = 1;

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

    private MacroMaskHeaderLayout() {}

    /** Conservative 3-state classification decoded from a 2-bit macro-block cell. */
    public enum MaskClassification {
        /**
         * All source pixels in the macro-block cell are below the alpha cutoff (0 texture fetches).
         */
        EMPTY,
        /**
         * All source pixels in the macro-block cell pass the alpha cutoff (promote to opaque, 0
         * texture fetches).
         */
        OPAQUE,
        /**
         * Mixed boundary cell or unavailable mask; must sample {@code g_AlphaArrays} / fallback
         * texture.
         */
        INDETERMINATE
    }

    /**
     * Immutable CPU mirror of the 16-byte {@code MacroMaskHeader} GPU struct.
     *
     * @param wordOffset starting index in {@code uMacroMaskWords[]}
     * @param gridW number of macro-block columns
     * @param gridH number of macro-block rows
     * @param maxMipThreshold maximum analytic mip level at which macro-block culling applies
     */
    public record MacroMaskHeader(int wordOffset, int gridW, int gridH, int maxMipThreshold) {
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
                throw new IllegalArgumentException(
                        "maxMipThreshold must be >= 0, got " + maxMipThreshold);
            }
        }

        /**
         * Number of packed {@code uint32} words occupied by this header's {@code gridW x gridH}
         * grid.
         */
        public int wordCount() {
            return wordCountForGrid(gridW, gridH);
        }

        /** Decodes the lower 16-bit maximum analytic mip threshold. */
        public int unpackedMaxMipThreshold() {
            return unpackMaxMipThreshold(maxMipThreshold);
        }

        /**
         * Decodes the macro-block cell edge length in texels (defaulting to {@value
         * #DEFAULT_CELL_SIZE}).
         */
        public int cellSize() {
            return unpackCellSize(maxMipThreshold);
        }
    }

    /**
     * Packs {@code maxMipThreshold} (bits {@code [15:0]}) and {@code cellSize} (bits {@code
     * [31:16]}, encoded as {@code 0} when equal to {@value #DEFAULT_CELL_SIZE} for backward
     * compatibility) into the 32-bit {@code MacroMaskHeader.maxMipThreshold} word.
     */
    public static int packMipAndCellSize(int maxMipThreshold, int cellSize) {
        if (maxMipThreshold < 0 || maxMipThreshold > 0xFFFF) {
            throw new IllegalArgumentException(
                    "maxMipThreshold out of [0, 65535]: " + maxMipThreshold);
        }
        if (cellSize <= 0 || cellSize > 0x7FFF) {
            throw new IllegalArgumentException("cellSize out of [1, 32767]: " + cellSize);
        }
        int encodedCell = (cellSize == DEFAULT_CELL_SIZE) ? 0 : cellSize;
        return (encodedCell << 16) | (maxMipThreshold & 0xFFFF);
    }

    /**
     * Unpacks the lower 16-bit {@code maxMipThreshold} from {@code
     * MacroMaskHeader.maxMipThreshold}.
     */
    public static int unpackMaxMipThreshold(int packedMipAndCellSize) {
        return packedMipAndCellSize & 0xFFFF;
    }

    /** Unpacks the macro-block {@code cellSize} from {@code MacroMaskHeader.maxMipThreshold}. */
    public static int unpackCellSize(int packedMipAndCellSize) {
        int raw = packedMipAndCellSize >>> 16;
        return raw != 0 ? raw : DEFAULT_CELL_SIZE;
    }

    /**
     * Self-contained CPU mirror pairing a {@link MacroMaskHeader} with its local packed 2-bit
     * words.
     *
     * @param header header metadata
     * @param words local packed {@code uint32} 2-bit cell state words (0-based for this mask)
     */
    public record MacroMaskEntry(MacroMaskHeader header, int[] words) {

        public MacroMaskEntry {
            Objects.requireNonNull(header, "header");
            Objects.requireNonNull(words, "words");
            int expected = header.wordCount();
            if (words.length != expected) {
                throw new IllegalArgumentException(
                        "Expected "
                                + expected
                                + " packed words for "
                                + header.gridW()
                                + "x"
                                + header.gridH()
                                + " grid, got "
                                + words.length);
            }
            words = words.clone();
        }

        @Override
        public int[] words() {
            return words.clone();
        }

        /** Returns the number of packed {@code uint32} words. */
        public int wordCount() {
            return words.length;
        }

        /** Classifies cell {@code (cx, cy)} into {@link MaskClassification}. */
        public MaskClassification classifyCell(int cx, int cy) {
            int clampedX = Math.clamp(cx, 0, header.gridW() - 1);
            int clampedY = Math.clamp(cy, 0, header.gridH() - 1);
            int cellIdx = clampedY * header.gridW() + clampedX;
            int state = (words[cellIdx >>> 4] >>> ((cellIdx & 0xF) * 2)) & 0x3;
            return switch (state) {
                case STATE_EMPTY -> MaskClassification.EMPTY;
                case STATE_SOLID -> MaskClassification.OPAQUE;
                default -> MaskClassification.INDETERMINATE;
            };
        }

        /** Computes the fraction of cells classified as {@link MaskClassification#OPAQUE}. */
        public float opaqueRatio() {
            int total = header.gridW() * header.gridH();
            int solid = 0;
            for (int cellIdx = 0; cellIdx < total; cellIdx++) {
                int state = (words[cellIdx >>> 4] >>> ((cellIdx & 0xF) * 2)) & 0x3;
                if (state == STATE_SOLID) {
                    solid++;
                }
            }
            return solid / (float) total;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof MacroMaskEntry other
                    && header.equals(other.header)
                    && Arrays.equals(words, other.words);
        }

        @Override
        public int hashCode() {
            return 31 * header.hashCode() + Arrays.hashCode(words);
        }
    }

    /** Computes the number of 32-bit words needed to store {@code gridW * gridH} 2-bit states. */
    public static int wordCountForGrid(int gridW, int gridH) {
        int totalCells = Math.multiplyExact(gridW, gridH);
        return (totalCells + 15) >>> 4;
    }

    /**
     * Writes a {@link MacroMaskHeader} in little-endian {@code std430} layout at {@code
     * byteOffset}.
     *
     * @param header header to serialize
     * @param buf target little-endian buffer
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
     * Reads a {@link MacroMaskHeader} from little-endian {@code std430} layout at {@code
     * byteOffset}.
     *
     * @param buf source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link MacroMaskHeader}
     */
    public static MacroMaskHeader readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new MacroMaskHeader(
                buf.getInt(byteOffset + OFFSET_WORD_OFFSET),
                buf.getInt(byteOffset + OFFSET_GRID_W),
                buf.getInt(byteOffset + OFFSET_GRID_H),
                buf.getInt(byteOffset + OFFSET_MAX_MIP_THRESHOLD));
    }
}
