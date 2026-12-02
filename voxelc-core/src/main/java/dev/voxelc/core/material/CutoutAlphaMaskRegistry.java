package dev.voxelc.core.material;

import dev.voxelc.core.layout.CutoutAlphaMaskLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Registry that bakes 16x16 conservative {@code CutoutAlphaMask} bitmasks (64B each) from sprite
 * alpha channels per {@code (spriteKey, alphaCutoffMode)} (Spec Sections 2.6 and 4.2).
 */
public final class CutoutAlphaMaskRegistry {

    private record SpriteMaskKey(String spriteKey, int alphaCutoffMode) {
    }

    private final ConcurrentHashMap<SpriteMaskKey, Integer> keyToId = new ConcurrentHashMap<>();
    private final List<CutoutAlphaMaskLayout.CutoutAlphaMask> masks = new ArrayList<>();
    private final float[] opaqueRatios = new float[CutoutAlphaMaskLayout.MAX_MASKS];
    private final AtomicInteger maskCount = new AtomicInteger(0);
    private int dirtyStartIndex;
    private int lastWrittenEndIndex;

    /**
     * Registers or returns an existing 1-based {@code cutoutMaskId} for a cutout sprite.
     *
     * <p>Returns {@code 0} (fallback to {@code SampleGrad}) if {@code animated} is true,
     * {@code alphaBytes} is null, dimensions are below 16x16, or capacity is exhausted.
     *
     * @param spriteKey       unique sprite identifier
     * @param alphaCutoffMode {@link GeneralQuadLayout#ALPHA_CUTOFF_0_1} or {@link GeneralQuadLayout#ALPHA_CUTOFF_0_5}
     * @param width           source sprite pixel width
     * @param height          source sprite pixel height
     * @param alphaBytes      row-major unsigned alpha bytes ({@code width * height})
     * @param animated        whether the sprite is animated (animated sprites return {@code 0})
     * @return 1-based {@code cutoutMaskId}, or {@code 0} when unavailable
     */
    public int registerOrGet(
            String spriteKey,
            int alphaCutoffMode,
            int width,
            int height,
            byte[] alphaBytes,
            boolean animated
    ) {
        Objects.requireNonNull(spriteKey, "spriteKey");
        if (animated || alphaBytes == null
                || width < CutoutAlphaMaskLayout.GRID_SIZE
                || height < CutoutAlphaMaskLayout.GRID_SIZE
                || alphaBytes.length < width * height) {
            return 0;
        }
        SpriteMaskKey key = new SpriteMaskKey(spriteKey, alphaCutoffMode);
        Integer existing = keyToId.get(key);
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            existing = keyToId.get(key);
            if (existing != null) {
                return existing;
            }
            if (masks.size() >= CutoutAlphaMaskLayout.MAX_MASKS) {
                return 0;
            }
            float threshold = thresholdForMode(alphaCutoffMode);
            CutoutAlphaMaskLayout.CutoutAlphaMask mask = bakeMask(width, height, alphaBytes, threshold);
            masks.add(mask);
            int id = masks.size(); // 1-based
            opaqueRatios[id - 1] = mask.opaqueRatio();
            maskCount.set(id);
            keyToId.put(key, id);
            return id;
        }
    }

    private static float thresholdForMode(int alphaCutoffMode) {
        return switch (alphaCutoffMode) {
            case GeneralQuadLayout.ALPHA_CUTOFF_0_1 -> 0.1f;
            case GeneralQuadLayout.ALPHA_CUTOFF_0_5 -> 0.5f;
            default -> 0.5f;
        };
    }

    private static CutoutAlphaMaskLayout.CutoutAlphaMask bakeMask(
            int width, int height, byte[] alphaBytes, float threshold
    ) {
        int[] opaqueBits = new int[CutoutAlphaMaskLayout.WORD_COUNT];
        int[] emptyBits = new int[CutoutAlphaMaskLayout.WORD_COUNT];
        int grid = CutoutAlphaMaskLayout.GRID_SIZE;

        for (int ty = 0; ty < grid; ty++) {
            int y0 = (ty * height) / grid;
            int y1 = ((ty + 1) * height) / grid;
            for (int tx = 0; tx < grid; tx++) {
                int x0 = (tx * width) / grid;
                int x1 = ((tx + 1) * width) / grid;
                boolean allOpaque = true;
                boolean allEmpty = true;
                for (int py = y0; py < y1; py++) {
                    int row = py * width;
                    for (int px = x0; px < x1; px++) {
                        float alpha = (alphaBytes[row + px] & 0xFF) / 255.0f;
                        if (alpha >= threshold) {
                            allEmpty = false;
                        } else {
                            allOpaque = false;
                        }
                    }
                }
                int bit = CutoutAlphaMaskLayout.bitIndex(tx, ty);
                int word = bit >>> 5;
                int bitMask = 1 << (bit & 31);
                if (allOpaque) {
                    opaqueBits[word] |= bitMask;
                } else if (allEmpty) {
                    emptyBits[word] |= bitMask;
                }
            }
        }
        return new CutoutAlphaMaskLayout.CutoutAlphaMask(opaqueBits, emptyBits);
    }

    /**
     * Retrieves a baked mask by its 1-based {@code cutoutMaskId}.
     *
     * @param cutoutMaskId 1-based mask ID
     * @return baked {@link CutoutAlphaMaskLayout.CutoutAlphaMask}
     */
    public synchronized CutoutAlphaMaskLayout.CutoutAlphaMask getMask(int cutoutMaskId) {
        if (cutoutMaskId < 1 || cutoutMaskId > masks.size()) {
            throw new IllegalArgumentException("Invalid cutoutMaskId: " + cutoutMaskId);
        }
        return masks.get(cutoutMaskId - 1);
    }

    /**
     * Writes dirty masks since the last {@link #markClean()} into {@code buf} and returns the count written.
     *
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     * @return number of newly written masks
     */
    public synchronized int writeDirtyTo(ByteBuffer buf, int byteOffset) {
        int count = masks.size() - dirtyStartIndex;
        for (int i = 0; i < count; i++) {
            CutoutAlphaMaskLayout.writeTo(
                    masks.get(dirtyStartIndex + i),
                    buf,
                    byteOffset + i * CutoutAlphaMaskLayout.BYTE_SIZE);
        }
        lastWrittenEndIndex = dirtyStartIndex + count;
        return count;
    }

    /** Marks all currently uploaded masks as clean without dropping masks registered concurrently. */
    public synchronized void markClean() {
        dirtyStartIndex = lastWrittenEndIndex > dirtyStartIndex ? lastWrittenEndIndex : masks.size();
    }

    /**
     * Returns the precomputed O(1) opaque cell fill ratio ({@code popcount(opaqueBits) / 256.0})
     * for a 1-based {@code cutoutMaskId}, or {@code 0.0f} when {@code cutoutMaskId <= 0} or unknown.
     *
     * @param cutoutMaskId 1-based mask ID ({@code 0 = none})
     * @return opaque fill ratio in {@code [0.0, 1.0]}
     */
    public float opaqueRatio(int cutoutMaskId) {
        int count = maskCount.get();
        if (cutoutMaskId < 1 || cutoutMaskId > count) {
            return 0.0f;
        }
        return opaqueRatios[cutoutMaskId - 1];
    }

    /** @return number of registered masks (lock-free read). */
    public int size() {
        return maskCount.get();
    }

    /** Clears all masks on resource-pack reload. */
    public synchronized void clear() {
        keyToId.clear();
        masks.clear();
        maskCount.set(0);
        dirtyStartIndex = 0;
        lastWrittenEndIndex = 0;
    }
}
