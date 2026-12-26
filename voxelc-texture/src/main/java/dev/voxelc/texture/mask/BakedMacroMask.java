package dev.voxelc.texture.mask;

import java.util.Objects;

/**
 * Immutable 2-bit macro-block cutout mask baked for a single sprite.
 *
 * <p>Cells are stored in row-major order ({@code cellIdx = cy * gridW + cx}), packed 16 cells per
 * {@code uint32} word at bit offset {@code (cellIdx & 0xF) * 2}: {@code 0b00 = EMPTY}, {@code 0b01
 * = SOLID}, {@code 0b10 = MIXED}.
 *
 * @param gridW number of macro-block columns
 * @param gridH number of macro-block rows
 * @param cellSize texels per macro-block cell edge
 * @param maxMipThreshold maximum analytic mip level at which macro-block culling applies
 * @param words packed {@code uint32} 2-bit state words
 */
public record BakedMacroMask(int gridW, int gridH, int cellSize, int maxMipThreshold, int[] words) {

    public BakedMacroMask {
        if (gridW <= 0 || gridH <= 0) {
            throw new IllegalArgumentException(
                    "Macro grid dimensions must be positive: " + gridW + "x" + gridH);
        }
        if (cellSize <= 0) {
            throw new IllegalArgumentException("cellSize must be > 0, got " + cellSize);
        }
        if (maxMipThreshold < 0) {
            throw new IllegalArgumentException(
                    "maxMipThreshold must be >= 0, got " + maxMipThreshold);
        }
        Objects.requireNonNull(words, "words");
        int expectedWords = wordCountForGrid(gridW, gridH);
        if (words.length != expectedWords) {
            throw new IllegalArgumentException(
                    "Expected "
                            + expectedWords
                            + " packed words for "
                            + gridW
                            + "x"
                            + gridH
                            + " grid, got "
                            + words.length);
        }
        words = words.clone();
    }

    /** Computes the number of 32-bit words needed for {@code gridW * gridH} 2-bit states. */
    public static int wordCountForGrid(int gridW, int gridH) {
        int totalCells = Math.multiplyExact(gridW, gridH);
        return (totalCells + 15) >>> 4;
    }

    /** Returns the number of packed {@code uint32} words. */
    public int wordCount() {
        return words.length;
    }

    /** Returns a defensive copy of the packed {@code uint32} words. */
    @Override
    public int[] words() {
        return words.clone();
    }

    /**
     * Decodes the 2-bit state ({@code STATE_EMPTY}, {@code STATE_SOLID}, {@code STATE_MIXED}) for
     * cell {@code (cx, cy)}.
     */
    public int stateAt(int cx, int cy) {
        if (cx < 0 || cx >= gridW || cy < 0 || cy >= gridH) {
            throw new IndexOutOfBoundsException(
                    "Cell (" + cx + ", " + cy + ") outside " + gridW + "x" + gridH);
        }
        int cellIdx = cy * gridW + cx;
        int word = words[cellIdx >>> 4];
        return (word >>> ((cellIdx & 0xF) * 2)) & 0x3;
    }

    int[] rawWords() {
        return words;
    }
}
