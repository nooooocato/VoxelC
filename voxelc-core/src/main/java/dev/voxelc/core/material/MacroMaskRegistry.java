package dev.voxelc.core.material;

import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Registry owning dynamic 2-bit macro-block cutout masks ({@code MacroMaskHeader[]} at Set 0 slot
 * 14 and packed {@code uMacroMaskWords[]} at Set 0 slot 9), replacing the legacy fixed 16x16 {@code
 * CutoutAlphaMask} table.
 *
 * <p>Supports both direct CPU baking from raw sprite alpha bytes and zero-rework registration of
 * pre-baked macro masks produced offline/asynchronously by {@code voxelc-texture}.
 */
public final class MacroMaskRegistry {

    private record SpriteMaskKey(String spriteKey, int alphaCutoffMode, boolean transposed) {}

    private final ConcurrentHashMap<SpriteMaskKey, Integer> keyToId = new ConcurrentHashMap<>();
    private final List<MacroMaskHeaderLayout.MacroMaskEntry> entries = new ArrayList<>();
    private final float[] opaqueRatios = new float[MacroMaskHeaderLayout.MAX_MASKS];
    private final AtomicInteger maskCount = new AtomicInteger(0);
    private int[] words = new int[256];
    private int wordCount;
    private int dirtyHeaderStart;
    private int lastWrittenHeaderEnd;
    private int dirtyWordStart;
    private int lastWrittenWordEnd;

    /** Suffix appended to transposed ({@code U <-> V}) macro-mask registry keys. */
    public static final String TRANSPOSED_KEY_SUFFIX = "#T";

    /**
     * Returns an already-registered 1-based {@code macroMaskId} for {@code (spriteKey,
     * alphaCutoffMode)}, or {@code 0}.
     */
    public int findMaskId(String spriteKey, int alphaCutoffMode) {
        if (spriteKey == null || spriteKey.isEmpty()) {
            return 0;
        }
        Integer existing = keyToId.get(new SpriteMaskKey(spriteKey, alphaCutoffMode, false));
        return existing != null ? existing : 0;
    }

    /**
     * Returns a 1-based transposed ({@code (cx, cy) -> (cy, cx)}) {@code macroMaskId} for a {@code
     * TRANSPOSED}-UV quad whose {@code quadUv.x} advances along sprite {@code V} and {@code
     * quadUv.y} advances along sprite {@code U}, lazily deriving it from the registered standard
     * mask if present (or returning {@code 0} if absent).
     */
    public int findOrCreateTransposedMaskId(String spriteKey, int alphaCutoffMode) {
        if (spriteKey == null || spriteKey.isEmpty()) {
            return 0;
        }
        SpriteMaskKey transposedKey = new SpriteMaskKey(spriteKey, alphaCutoffMode, true);
        Integer existing = keyToId.get(transposedKey);
        if (existing != null) {
            return existing;
        }
        Integer baseIdObj = keyToId.get(new SpriteMaskKey(spriteKey, alphaCutoffMode, false));
        if (baseIdObj == null || baseIdObj <= 0) {
            return 0;
        }
        synchronized (this) {
            existing = keyToId.get(transposedKey);
            if (existing != null) {
                return existing;
            }
            int baseId = baseIdObj;
            if (baseId < 1 || baseId > entries.size()) {
                return 0;
            }
            MacroMaskHeaderLayout.MacroMaskEntry baseEntry = entries.get(baseId - 1);
            MacroMaskHeaderLayout.MacroMaskHeader hdr = baseEntry.header();
            int[] transposedWords =
                    transposeTwoBitGrid(hdr.gridW(), hdr.gridH(), baseEntry.words());
            return appendLocked(
                    transposedKey,
                    hdr.gridH(),
                    hdr.gridW(),
                    hdr.maxMipThreshold(),
                    transposedWords,
                    opaqueRatios[baseId - 1]);
        }
    }

    static int[] transposeTwoBitGrid(int gridW, int gridH, int[] srcWords) {
        int[] dst = new int[MacroMaskHeaderLayout.wordCountForGrid(gridH, gridW)];
        for (int cy = 0; cy < gridH; cy++) {
            int srcRow = cy * gridW;
            for (int cx = 0; cx < gridW; cx++) {
                int srcIdx = srcRow + cx;
                int state = (srcWords[srcIdx >>> 4] >>> ((srcIdx & 0xF) * 2)) & 0x3;
                int dstIdx = cx * gridH + cy;
                dst[dstIdx >>> 4] |= state << ((dstIdx & 0xF) * 2);
            }
        }
        return dst;
    }

    /**
     * Registers or returns an existing 1-based {@code macroMaskId} using the default {@code 8x8}
     * cell size and {@code maxMipThreshold = 1}.
     */
    public int registerOrGet(
            String spriteKey,
            int alphaCutoffMode,
            int width,
            int height,
            byte[] alphaBytes,
            boolean animated) {
        return registerOrGet(
                spriteKey,
                alphaCutoffMode,
                width,
                height,
                alphaBytes,
                animated,
                MacroMaskHeaderLayout.DEFAULT_CELL_SIZE,
                MacroMaskHeaderLayout.DEFAULT_MAX_MIP_THRESHOLD);
    }

    /**
     * Registers or returns an existing 1-based {@code macroMaskId} baked from sprite alpha bytes.
     *
     * <p>Returns {@code 0} (fallback to direct analytic texture alpha sampling) if {@code animated}
     * is true, {@code alphaBytes} is missing/short, or pool capacities are exhausted.
     */
    public int registerOrGet(
            String spriteKey,
            int alphaCutoffMode,
            int width,
            int height,
            byte[] alphaBytes,
            boolean animated,
            int cellSize,
            int maxMipThreshold) {
        Objects.requireNonNull(spriteKey, "spriteKey");
        if (animated
                || alphaBytes == null
                || width <= 0
                || height <= 0
                || cellSize <= 0
                || maxMipThreshold < 0
                || alphaBytes.length < width * height) {
            return 0;
        }
        SpriteMaskKey key = new SpriteMaskKey(spriteKey, alphaCutoffMode, false);
        Integer existing = keyToId.get(key);
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            existing = keyToId.get(key);
            if (existing != null) {
                return existing;
            }
            int gridW = (width + cellSize - 1) / cellSize;
            int gridH = (height + cellSize - 1) / cellSize;
            float threshold = thresholdForMode(alphaCutoffMode);
            int[] packed =
                    bakeTwoBitGrid(width, height, alphaBytes, threshold, cellSize, gridW, gridH);
            float pixelOpaqueRatio = computePixelOpaqueRatio(width, height, alphaBytes, threshold);
            int packedMipAndCell =
                    MacroMaskHeaderLayout.packMipAndCellSize(maxMipThreshold, cellSize);
            return appendLocked(key, gridW, gridH, packedMipAndCell, packed, pixelOpaqueRatio);
        }
    }

    /**
     * Registers or returns a 1-based {@code macroMaskId} from a pre-baked 2-bit macro-block grid
     * (e.g. loaded from {@code PackTextureDiskCache} / {@code MacroBlockMaskBaker}).
     */
    public int registerPrebaked(
            String spriteKey,
            int alphaCutoffMode,
            int gridW,
            int gridH,
            int maxMipThreshold,
            int[] packedWords) {
        return registerPrebaked(
                spriteKey, alphaCutoffMode, gridW, gridH, maxMipThreshold, packedWords, -1.0f);
    }

    /**
     * Registers or returns a 1-based {@code macroMaskId} from a pre-baked 2-bit macro-block grid
     * with an explicit pixel-level {@code opaqueRatio} ({@code < 0} falls back to macro-cell
     * ratio).
     */
    public int registerPrebaked(
            String spriteKey,
            int alphaCutoffMode,
            int gridW,
            int gridH,
            int maxMipThreshold,
            int[] packedWords,
            float opaqueRatio) {
        return registerPrebaked(
                spriteKey,
                alphaCutoffMode,
                gridW,
                gridH,
                maxMipThreshold,
                MacroMaskHeaderLayout.DEFAULT_CELL_SIZE,
                packedWords,
                opaqueRatio);
    }

    /**
     * Registers or returns a 1-based {@code macroMaskId} from a pre-baked 2-bit macro-block grid
     * with an explicit {@code cellSize} and pixel-level {@code opaqueRatio}.
     */
    public int registerPrebaked(
            String spriteKey,
            int alphaCutoffMode,
            int gridW,
            int gridH,
            int maxMipThreshold,
            int cellSize,
            int[] packedWords,
            float opaqueRatio) {
        Objects.requireNonNull(spriteKey, "spriteKey");
        Objects.requireNonNull(packedWords, "packedWords");
        if (gridW <= 0 || gridH <= 0 || maxMipThreshold < 0 || cellSize <= 0) {
            return 0;
        }
        SpriteMaskKey key = new SpriteMaskKey(spriteKey, alphaCutoffMode, false);
        Integer existing = keyToId.get(key);
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            existing = keyToId.get(key);
            if (existing != null) {
                return existing;
            }
            int packedMipAndCell =
                    MacroMaskHeaderLayout.packMipAndCellSize(maxMipThreshold, cellSize);
            return appendLocked(key, gridW, gridH, packedMipAndCell, packedWords, opaqueRatio);
        }
    }

    private int appendLocked(
            SpriteMaskKey key,
            int gridW,
            int gridH,
            int maxMipThreshold,
            int[] packedWords,
            float explicitOpaqueRatio) {
        int neededWords = MacroMaskHeaderLayout.wordCountForGrid(gridW, gridH);
        if (packedWords.length != neededWords) {
            throw new IllegalArgumentException(
                    "Expected "
                            + neededWords
                            + " words for "
                            + gridW
                            + "x"
                            + gridH
                            + ", got "
                            + packedWords.length);
        }
        if (entries.size() >= MacroMaskHeaderLayout.MAX_MASKS
                || wordCount + neededWords > MacroMaskHeaderLayout.MAX_WORDS) {
            return 0;
        }
        int offset = wordCount;
        ensureWordCapacity(wordCount + neededWords);
        System.arraycopy(packedWords, 0, words, offset, neededWords);
        wordCount += neededWords;

        MacroMaskHeaderLayout.MacroMaskHeader header =
                new MacroMaskHeaderLayout.MacroMaskHeader(offset, gridW, gridH, maxMipThreshold);
        MacroMaskHeaderLayout.MacroMaskEntry entry =
                new MacroMaskHeaderLayout.MacroMaskEntry(header, packedWords);
        entries.add(entry);
        int id = entries.size();
        opaqueRatios[id - 1] =
                explicitOpaqueRatio >= 0.0f
                        ? Math.clamp(explicitOpaqueRatio, 0.0f, 1.0f)
                        : entry.opaqueRatio();
        maskCount.set(id);
        keyToId.put(key, id);
        return id;
    }

    private static float computePixelOpaqueRatio(
            int width, int height, byte[] alphaBytes, float threshold) {
        int total = width * height;
        int cutoffByte = (int) Math.ceil(threshold * 255.0f);
        int opaque = 0;
        for (int i = 0; i < total; i++) {
            if ((alphaBytes[i] & 0xFF) >= cutoffByte) {
                opaque++;
            }
        }
        return opaque / (float) total;
    }

    private static float thresholdForMode(int alphaCutoffMode) {
        return switch (alphaCutoffMode) {
            case GeneralQuadLayout.ALPHA_CUTOFF_0_1 -> 0.1f;
            case GeneralQuadLayout.ALPHA_CUTOFF_0_5 -> 0.5f;
            default -> 0.5f;
        };
    }

    private static int[] bakeTwoBitGrid(
            int width,
            int height,
            byte[] alphaBytes,
            float threshold,
            int cellSize,
            int gridW,
            int gridH) {
        int[] packed = new int[MacroMaskHeaderLayout.wordCountForGrid(gridW, gridH)];
        int cutoffByte = (int) Math.ceil(threshold * 255.0f);
        for (int cy = 0; cy < gridH; cy++) {
            int y0 = cy * cellSize;
            int y1 = Math.min(height, y0 + cellSize);
            for (int cx = 0; cx < gridW; cx++) {
                int x0 = cx * cellSize;
                int x1 = Math.min(width, x0 + cellSize);
                int state = classifyCell(width, alphaBytes, x0, y0, x1, y1, cutoffByte);
                int cellIdx = cy * gridW + cx;
                packed[cellIdx >>> 4] |= (state & 0x3) << ((cellIdx & 0xF) * 2);
            }
        }
        return packed;
    }

    private static int classifyCell(
            int width, byte[] alphaBytes, int x0, int y0, int x1, int y1, int cutoffByte) {
        boolean sawOpaque = false;
        boolean sawEmpty = false;
        for (int py = y0; py < y1; py++) {
            int row = py * width;
            for (int px = x0; px < x1; px++) {
                int a = alphaBytes[row + px] & 0xFF;
                if (a >= cutoffByte) {
                    sawOpaque = true;
                } else {
                    sawEmpty = true;
                }
                if (sawOpaque && sawEmpty) {
                    return MacroMaskHeaderLayout.STATE_MIXED;
                }
            }
        }
        return sawOpaque ? MacroMaskHeaderLayout.STATE_SOLID : MacroMaskHeaderLayout.STATE_EMPTY;
    }

    /**
     * Retrieves the {@link MacroMaskHeaderLayout.MacroMaskEntry} for 1-based {@code macroMaskId}.
     */
    public synchronized MacroMaskHeaderLayout.MacroMaskEntry getEntry(int macroMaskId) {
        if (macroMaskId < 1 || macroMaskId > entries.size()) {
            throw new IllegalArgumentException("Invalid macroMaskId: " + macroMaskId);
        }
        return entries.get(macroMaskId - 1);
    }

    /**
     * Retrieves the {@link MacroMaskHeaderLayout.MacroMaskHeader} for 1-based {@code macroMaskId}.
     */
    public synchronized MacroMaskHeaderLayout.MacroMaskHeader getHeader(int macroMaskId) {
        return getEntry(macroMaskId).header();
    }

    /**
     * @return number of headers added since the last {@link #markClean()}.
     */
    public synchronized int dirtyHeaderCount() {
        return entries.size() - dirtyHeaderStart;
    }

    /**
     * @return number of {@code uint32} words added since the last {@link #markClean()}.
     */
    public synchronized int dirtyWordCount() {
        return wordCount - dirtyWordStart;
    }

    /**
     * Writes dirty {@link MacroMaskHeaderLayout.MacroMaskHeader} records into {@code buf} and
     * returns count.
     */
    public synchronized int writeDirtyHeadersTo(ByteBuffer buf, int byteOffset) {
        int count = entries.size() - dirtyHeaderStart;
        for (int i = 0; i < count; i++) {
            MacroMaskHeaderLayout.writeTo(
                    entries.get(dirtyHeaderStart + i).header(),
                    buf,
                    byteOffset + i * MacroMaskHeaderLayout.BYTE_SIZE);
        }
        lastWrittenHeaderEnd = dirtyHeaderStart + count;
        return count;
    }

    /**
     * Writes dirty {@code uint32} macro-mask words into {@code buf} and returns word count written.
     */
    public synchronized int writeDirtyWordsTo(ByteBuffer buf, int byteOffset) {
        int count = wordCount - dirtyWordStart;
        for (int i = 0; i < count; i++) {
            buf.putInt(byteOffset + i * Integer.BYTES, words[dirtyWordStart + i]);
        }
        lastWrittenWordEnd = dirtyWordStart + count;
        return count;
    }

    /**
     * Marks all uploaded headers and words as clean without dropping concurrently registered masks.
     */
    public synchronized void markClean() {
        dirtyHeaderStart =
                lastWrittenHeaderEnd > dirtyHeaderStart ? lastWrittenHeaderEnd : entries.size();
        dirtyWordStart = lastWrittenWordEnd > dirtyWordStart ? lastWrittenWordEnd : wordCount;
    }

    /**
     * Returns the precomputed O(1) opaque cell fill ratio in {@code [0, 1]} for 1-based {@code
     * macroMaskId}.
     */
    public float opaqueRatio(int macroMaskId) {
        int count = maskCount.get();
        if (macroMaskId < 1 || macroMaskId > count) {
            return 0.0f;
        }
        return opaqueRatios[macroMaskId - 1];
    }

    /**
     * @return number of registered macro-block masks (lock-free read).
     */
    public int size() {
        return maskCount.get();
    }

    /**
     * @return total packed {@code uint32} words across all registered macro-block masks.
     */
    public synchronized int totalWordCount() {
        return wordCount;
    }

    /** Clears all masks and words on resource-pack reload. */
    public synchronized void clear() {
        keyToId.clear();
        entries.clear();
        maskCount.set(0);
        wordCount = 0;
        dirtyHeaderStart = 0;
        lastWrittenHeaderEnd = 0;
        dirtyWordStart = 0;
        lastWrittenWordEnd = 0;
    }

    private void ensureWordCapacity(int required) {
        if (required <= words.length) {
            return;
        }
        int newCap =
                Math.min(MacroMaskHeaderLayout.MAX_WORDS, Math.max(required, words.length * 2));
        words = Arrays.copyOf(words, newCap);
    }
}
