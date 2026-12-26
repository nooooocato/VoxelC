package dev.voxelc.texture.mask;

import java.util.Objects;

/**
 * Bakes dynamic 2-bit macro-block cutout state grids matching GPU {@code MacroMaskHeader} and
 * {@code g_MacroMaskWords[]} ({@code Set 0 bindings 9 & 14}).
 */
public final class MacroBlockMaskBaker {

    /** 2-bit state: every texel in cell is below alpha cutoff ({@code 0b00}). */
    public static final int STATE_EMPTY = 0;

    /** 2-bit state: every texel in cell passes alpha cutoff ({@code 0b01}). */
    public static final int STATE_SOLID = 1;

    /** 2-bit state: cell contains both passing and failing texels ({@code 0b10}). */
    public static final int STATE_MIXED = 2;

    private MacroBlockMaskBaker() {}

    /**
     * Bakes a 2-bit macro-block mask from tightly packed RGBA8 sprite pixels across all animation
     * frames.
     *
     * <p>For animated sprites ({@code animFrames > 1}), each cell's state is conservatively merged
     * across all frames so a cell is marked {@link #STATE_EMPTY} only if empty in every frame and
     * {@link #STATE_SOLID} only if solid in every frame.
     *
     * @param width sprite width in texels ({@code > 0})
     * @param height sprite height in texels ({@code > 0})
     * @param rgba8Pixels tightly packed RGBA8 pixel buffer ({@code width * height * 4 * animFrames}
     *     bytes)
     * @param animFrames number of vertically stacked animation frames ({@code >= 1})
     * @param cellSize macro-block cell edge length in texels ({@code >= 1})
     * @param maxMipThreshold maximum analytic mip level at which macro-block culling applies
     *     ({@code >= 0})
     * @param alphaCutoff cutout alpha cutoff in {@code (0, 1]}
     * @return immutable {@link BakedMacroMask}
     */
    public static BakedMacroMask bakeRgba(
            int width,
            int height,
            byte[] rgba8Pixels,
            int animFrames,
            int cellSize,
            int maxMipThreshold,
            float alphaCutoff) {
        validateInputs(width, height, animFrames, cellSize, maxMipThreshold, alphaCutoff);
        Objects.requireNonNull(rgba8Pixels, "rgba8Pixels");
        int frameBytes = Math.multiplyExact(Math.multiplyExact(width, height), 4);
        int expectedBytes = Math.multiplyExact(frameBytes, animFrames);
        if (rgba8Pixels.length != expectedBytes) {
            throw new IllegalArgumentException(
                    "rgba8Pixels length must equal "
                            + expectedBytes
                            + ", got "
                            + rgba8Pixels.length);
        }
        return bakeInternal(
                width,
                height,
                rgba8Pixels,
                4,
                3,
                animFrames,
                cellSize,
                maxMipThreshold,
                alphaCutoff);
    }

    /**
     * Bakes a 2-bit macro-block mask from tightly packed single-channel {@code R8} alpha bytes.
     *
     * @param width sprite width in texels ({@code > 0})
     * @param height sprite height in texels ({@code > 0})
     * @param r8AlphaPixels tightly packed R8 alpha bytes ({@code width * height * animFrames}
     *     bytes)
     * @param animFrames number of animation frames ({@code >= 1})
     * @param cellSize macro-block cell edge length in texels ({@code >= 1})
     * @param maxMipThreshold maximum analytic mip level ({@code >= 0})
     * @param alphaCutoff cutout alpha cutoff in {@code (0, 1]}
     * @return immutable {@link BakedMacroMask}
     */
    public static BakedMacroMask bakeAlphaR8(
            int width,
            int height,
            byte[] r8AlphaPixels,
            int animFrames,
            int cellSize,
            int maxMipThreshold,
            float alphaCutoff) {
        validateInputs(width, height, animFrames, cellSize, maxMipThreshold, alphaCutoff);
        Objects.requireNonNull(r8AlphaPixels, "r8AlphaPixels");
        int expectedBytes = Math.multiplyExact(Math.multiplyExact(width, height), animFrames);
        if (r8AlphaPixels.length != expectedBytes) {
            throw new IllegalArgumentException(
                    "r8AlphaPixels length must equal "
                            + expectedBytes
                            + ", got "
                            + r8AlphaPixels.length);
        }
        return bakeInternal(
                width,
                height,
                r8AlphaPixels,
                1,
                0,
                animFrames,
                cellSize,
                maxMipThreshold,
                alphaCutoff);
    }

    private static BakedMacroMask bakeInternal(
            int width,
            int height,
            byte[] pixels,
            int stride,
            int alphaOffset,
            int animFrames,
            int cellSize,
            int maxMipThreshold,
            float alphaCutoff) {
        int gridW = (width + cellSize - 1) / cellSize;
        int gridH = (height + cellSize - 1) / cellSize;
        int[] words = new int[BakedMacroMask.wordCountForGrid(gridW, gridH)];
        int frameStride = width * height * stride;
        int cutoffThreshold = (int) Math.ceil(alphaCutoff * 255.0f);

        for (int cy = 0; cy < gridH; cy++) {
            int y0 = cy * cellSize;
            int y1 = Math.min(height, y0 + cellSize);
            for (int cx = 0; cx < gridW; cx++) {
                int x0 = cx * cellSize;
                int x1 = Math.min(width, x0 + cellSize);
                int state =
                        classifyCell(
                                pixels,
                                width,
                                stride,
                                alphaOffset,
                                frameStride,
                                animFrames,
                                x0,
                                y0,
                                x1,
                                y1,
                                cutoffThreshold);
                int cellIdx = cy * gridW + cx;
                words[cellIdx >>> 4] |= (state & 0x3) << ((cellIdx & 0xF) * 2);
            }
        }

        return new BakedMacroMask(gridW, gridH, cellSize, maxMipThreshold, words);
    }

    private static int classifyCell(
            byte[] pixels,
            int width,
            int stride,
            int alphaOffset,
            int frameStride,
            int animFrames,
            int x0,
            int y0,
            int x1,
            int y1,
            int cutoffThreshold) {
        boolean sawOpaque = false;
        boolean sawEmpty = false;
        for (int frame = 0; frame < animFrames; frame++) {
            int frameBase = frame * frameStride;
            for (int y = y0; y < y1; y++) {
                int rowBase = frameBase + y * width * stride;
                for (int x = x0; x < x1; x++) {
                    int a = pixels[rowBase + x * stride + alphaOffset] & 0xFF;
                    if (a >= cutoffThreshold) {
                        sawOpaque = true;
                    } else {
                        sawEmpty = true;
                    }
                    if (sawOpaque && sawEmpty) {
                        return STATE_MIXED;
                    }
                }
            }
        }
        return sawOpaque ? STATE_SOLID : STATE_EMPTY;
    }

    private static void validateInputs(
            int width,
            int height,
            int animFrames,
            int cellSize,
            int maxMipThreshold,
            float alphaCutoff) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Texture dimensions must be positive: " + width + "x" + height);
        }
        if (animFrames < 1) {
            throw new IllegalArgumentException("animFrames must be >= 1, got " + animFrames);
        }
        if (cellSize <= 0) {
            throw new IllegalArgumentException("cellSize must be > 0, got " + cellSize);
        }
        if (maxMipThreshold < 0) {
            throw new IllegalArgumentException(
                    "maxMipThreshold must be >= 0, got " + maxMipThreshold);
        }
        if (!Float.isFinite(alphaCutoff) || alphaCutoff <= 0.0f || alphaCutoff > 1.0f) {
            throw new IllegalArgumentException("alphaCutoff must be in (0, 1], got " + alphaCutoff);
        }
    }
}
