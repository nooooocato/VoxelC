package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * {@code CutoutAlphaMask} binary layout (64 bytes, 4-byte aligned, {@code std430}) matching Spec Section 2.6.
 *
 * <p>Stores two 256-bit masks ({@code 8 x uint32} each) for a 16x16 sprite grid:
 * <ul>
 *   <li>{@code opaqueBits} ({@code +0}): bit {@code ty * 16 + tx} is {@code 1} iff every source pixel in
 *       cell {@code (tx, ty)} has {@code alpha >= threshold}.</li>
 *   <li>{@code emptyBits} ({@code +32}): bit {@code ty * 16 + tx} is {@code 1} iff every source pixel in
 *       cell {@code (tx, ty)} has {@code alpha < threshold}.</li>
 * </ul>
 * Cells where both bits are {@code 0} classify as {@link MaskClassification#INDETERMINATE} and fall back
 * conservatively to {@code SampleGrad}.
 */
public final class CutoutAlphaMaskLayout {

    /** Size in bytes of one {@code CutoutAlphaMask} struct. */
    public static final int BYTE_SIZE = 64;
    /** Alignment in bytes of {@code CutoutAlphaMask}. */
    public static final int ALIGNMENT = 4;
    /** Maximum cutout alpha masks ({@code 4,096}, 256 KiB total). */
    public static final int MAX_MASKS = 4_096;

    /** Grid dimension along each axis (16x16 = 256 cells). */
    public static final int GRID_SIZE = 16;
    /** Total cells per mask (256). */
    public static final int CELL_COUNT = GRID_SIZE * GRID_SIZE;
    /** Number of 32-bit words per half-mask ({@code opaqueBits} / {@code emptyBits}). */
    public static final int WORD_COUNT = 8;

    /** Offset of {@code uint opaqueBits[8]} (32B). */
    public static final int OFFSET_OPAQUE_BITS = 0;
    /** Offset of {@code uint emptyBits[8]} (32B). */
    public static final int OFFSET_EMPTY_BITS = 32;

    private CutoutAlphaMaskLayout() {
    }

    /** Conservative 3-state classification for a 16x16 cutout cell. */
    public enum MaskClassification {
        /** All source pixels in the cell are below the alpha threshold (0 texture fetches). */
        EMPTY,
        /** All source pixels in the cell are at or above the alpha threshold (0 texture fetches). */
        OPAQUE,
        /** Mixed HD cell or unavailable mask; must fall back to {@code SampleGrad}. */
        INDETERMINATE
    }

    /**
     * Immutable CPU mirror of the 64-byte {@code CutoutAlphaMask} GPU struct.
     *
     * @param opaqueBits 8x {@code uint32} opaque bitmask
     * @param emptyBits  8x {@code uint32} empty bitmask
     */
    public record CutoutAlphaMask(int[] opaqueBits, int[] emptyBits) {
        /** Validates array lengths and disjointness of opaque/empty bits, cloning defensively. */
        public CutoutAlphaMask {
            Objects.requireNonNull(opaqueBits, "opaqueBits");
            Objects.requireNonNull(emptyBits, "emptyBits");
            if (opaqueBits.length != WORD_COUNT || emptyBits.length != WORD_COUNT) {
                throw new IllegalArgumentException(
                        "opaqueBits and emptyBits must each have length " + WORD_COUNT);
            }
            opaqueBits = opaqueBits.clone();
            emptyBits = emptyBits.clone();
            for (int i = 0; i < WORD_COUNT; i++) {
                if ((opaqueBits[i] & emptyBits[i]) != 0) {
                    throw new IllegalArgumentException(
                            "opaqueBits and emptyBits overlap at word " + i);
                }
            }
        }

        @Override
        public int[] opaqueBits() {
            return opaqueBits.clone();
        }

        @Override
        public int[] emptyBits() {
            return emptyBits.clone();
        }

        /**
         * Classifies cell {@code (tx, ty)} in {@code [0, 15] x [0, 15]}.
         *
         * @param tx cell X in {@code [0, 15]}
         * @param ty cell Y in {@code [0, 15]}
         * @return conservative {@link MaskClassification}
         */
        public MaskClassification classifyCell(int tx, int ty) {
            int bit = bitIndex(tx, ty);
            int word = bit >>> 5;
            int mask = 1 << (bit & 31);
            if ((opaqueBits[word] & mask) != 0) {
                return MaskClassification.OPAQUE;
            }
            if ((emptyBits[word] & mask) != 0) {
                return MaskClassification.EMPTY;
            }
            return MaskClassification.INDETERMINATE;
        }

        /**
         * Returns {@code true} if every cell in the 16x16 grid resolves without texture fallback
         * ({@code (opaqueBits[i] | emptyBits[i]) == 0xFFFFFFFF} for all words).
         *
         * @return {@code true} for 100% hit-rate masks (all vanilla 16x16 sprites)
         */
        public boolean isFullHitRate() {
            for (int i = 0; i < WORD_COUNT; i++) {
                if ((opaqueBits[i] | emptyBits[i]) != -1) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Computes the fraction of 16x16 cells classified as {@link MaskClassification#OPAQUE}
         * ({@code popcount(opaqueBits) / 256.0}).
         *
         * @return opaque fill ratio in {@code [0.0, 1.0]}
         */
        public float opaqueRatio() {
            int opaqueCells = 0;
            for (int i = 0; i < WORD_COUNT; i++) {
                opaqueCells += Integer.bitCount(opaqueBits[i]);
            }
            return opaqueCells / (float) CELL_COUNT;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof CutoutAlphaMask other
                    && Arrays.equals(opaqueBits, other.opaqueBits)
                    && Arrays.equals(emptyBits, other.emptyBits);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(opaqueBits) + Arrays.hashCode(emptyBits);
        }
    }

    /**
     * Computes the linear bit index {@code ty * 16 + tx} for a 16x16 cell.
     *
     * @param tx cell X in {@code [0, 15]}
     * @param ty cell Y in {@code [0, 15]}
     * @return bit index in {@code [0, 255]}
     */
    public static int bitIndex(int tx, int ty) {
        LayoutBuffers.requireRange("tx", tx, 0, GRID_SIZE - 1);
        LayoutBuffers.requireRange("ty", ty, 0, GRID_SIZE - 1);
        return (ty << 4) | tx;
    }

    /**
     * Writes a {@link CutoutAlphaMask} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param mask       mask to serialize
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(CutoutAlphaMask mask, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(mask, "mask");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        for (int i = 0; i < WORD_COUNT; i++) {
            buf.putInt(byteOffset + OFFSET_OPAQUE_BITS + i * 4, mask.opaqueBits[i]);
            buf.putInt(byteOffset + OFFSET_EMPTY_BITS + i * 4, mask.emptyBits[i]);
        }
    }

    /**
     * Reads a {@link CutoutAlphaMask} from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link CutoutAlphaMask}
     */
    public static CutoutAlphaMask readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        int[] opaque = new int[WORD_COUNT];
        int[] empty = new int[WORD_COUNT];
        for (int i = 0; i < WORD_COUNT; i++) {
            opaque[i] = buf.getInt(byteOffset + OFFSET_OPAQUE_BITS + i * 4);
            empty[i] = buf.getInt(byteOffset + OFFSET_EMPTY_BITS + i * 4);
        }
        return new CutoutAlphaMask(opaque, empty);
    }
}
