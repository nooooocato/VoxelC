package dev.voxelc.texture.mask;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Packs multiple {@link BakedMacroMask} entries into a contiguous {@code uint32} word table
 * ({@code g_MacroMaskWords[]}) and 1-based {@link HeaderRecord} table ({@code MacroMaskHeader[]}),
 * reserving {@code macroMaskId == 0} as "no macro mask".
 */
public final class MacroMaskAtlasBuffer {

    /**
     * Pure-Java mirror of GPU {@code MacroMaskHeader} (16 bytes: {@code wordOffset, gridW, gridH, maxMipThreshold}).
     *
     * @param wordOffset      starting {@code uint32} index in {@code g_MacroMaskWords[]}
     * @param gridW           number of macro-block columns
     * @param gridH           number of macro-block rows
     * @param maxMipThreshold maximum analytic mip level for macro-block culling
     */
    public record HeaderRecord(int wordOffset, int gridW, int gridH, int maxMipThreshold) {
    }

    private final List<HeaderRecord> headers = new ArrayList<>();
    private int[] words = new int[64];
    private int wordCount;

    /**
     * Appends {@code mask} into the global word buffer and returns its 1-based {@code macroMaskId}.
     *
     * @param mask baked 2-bit macro-block mask
     * @return 1-based {@code macroMaskId} in {@code [1, 65535]}
     */
    public int append(BakedMacroMask mask) {
        Objects.requireNonNull(mask, "mask");
        int nextId = headers.size() + 1;
        if (nextId > 0xFFFF) {
            throw new IllegalStateException("Exceeded 16-bit macroMaskId capacity (65535)");
        }
        int[] srcWords = mask.rawWords();
        int offset = wordCount;
        ensureWordCapacity(wordCount + srcWords.length);
        System.arraycopy(srcWords, 0, words, offset, srcWords.length);
        wordCount += srcWords.length;

        headers.add(new HeaderRecord(offset, mask.gridW(), mask.gridH(), mask.maxMipThreshold()));
        return nextId;
    }

    /** Returns the number of registered macro masks (excluding sentinel ID {@code 0}). */
    public int maskCount() {
        return headers.size();
    }

    /** Returns the total packed {@code uint32} word count across all masks. */
    public int totalWordCount() {
        return wordCount;
    }

    /** Returns the {@link HeaderRecord} for 1-based {@code macroMaskId}. */
    public HeaderRecord header(int macroMaskId) {
        if (macroMaskId < 1 || macroMaskId > headers.size()) {
            throw new IndexOutOfBoundsException("macroMaskId must be in [1, " + headers.size() + "], got " + macroMaskId);
        }
        return headers.get(macroMaskId - 1);
    }

    /** Returns an immutable snapshot of all headers in 1-based ID order. */
    public List<HeaderRecord> headers() {
        return List.copyOf(headers);
    }

    /** Returns a compact copy of the packed {@code g_MacroMaskWords[]} array. */
    public int[] toWordArray() {
        return Arrays.copyOf(words, wordCount);
    }

    private void ensureWordCapacity(int required) {
        if (required <= words.length) {
            return;
        }
        int newCap = Math.max(required, words.length * 2);
        words = Arrays.copyOf(words, newCap);
    }
}
