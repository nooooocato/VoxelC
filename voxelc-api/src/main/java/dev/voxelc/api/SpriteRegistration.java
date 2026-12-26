package dev.voxelc.api;

import java.util.Objects;

/**
 * Immutable mod/resource sprite registration payload accepted by {@link TextureRegistryApi}.
 *
 * @param key unique non-blank sprite identifier (e.g., {@code "mymod:block/copper_lamp"})
 * @param width sprite width in pixels ({@code > 0})
 * @param height sprite height in pixels ({@code > 0})
 * @param rgba8Pixels tightly packed RGBA8 pixel data for all {@code animFrames} stacked vertically
 * @param profileHint optional semantic compression profile hint ({@code null} defers to rule
 *     defaults)
 * @param animFrames number of animation frames ({@code >= 1})
 */
public record SpriteRegistration(
        String key,
        int width,
        int height,
        byte[] rgba8Pixels,
        SpriteCompressionProfile profileHint,
        int animFrames) {

    /** Bytes per RGBA8 pixel. */
    public static final int BYTES_PER_PIXEL = 4;

    public SpriteRegistration {
        Objects.requireNonNull(key, "key");
        if (key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        if (width <= 0) {
            throw new IllegalArgumentException("width must be > 0, got " + width);
        }
        if (height <= 0) {
            throw new IllegalArgumentException("height must be > 0, got " + height);
        }
        if (animFrames < 1) {
            throw new IllegalArgumentException("animFrames must be >= 1, got " + animFrames);
        }
        Objects.requireNonNull(rgba8Pixels, "rgba8Pixels");
        int expectedBytes = expectedByteCount(width, height, animFrames);
        if (rgba8Pixels.length != expectedBytes) {
            throw new IllegalArgumentException(
                    "rgba8Pixels length must equal "
                            + expectedBytes
                            + " ("
                            + width
                            + "x"
                            + height
                            + "x4x"
                            + animFrames
                            + "), got "
                            + rgba8Pixels.length);
        }
        rgba8Pixels = rgba8Pixels.clone();
    }

    /**
     * Convenience constructor for a single-frame sprite with rule-driven compression selection.
     *
     * @param key unique non-blank sprite identifier
     * @param width sprite width in pixels ({@code > 0})
     * @param height sprite height in pixels ({@code > 0})
     * @param rgba8Pixels tightly packed RGBA8 pixel data
     */
    public SpriteRegistration(String key, int width, int height, byte[] rgba8Pixels) {
        this(key, width, height, rgba8Pixels, null, 1);
    }

    /**
     * Computes the exact byte length required for RGBA8 pixel data.
     *
     * @param width sprite width in pixels
     * @param height sprite height in pixels
     * @param animFrames number of animation frames
     * @return total byte count ({@code width * height * 4 * animFrames})
     * @throws ArithmeticException if the byte count overflows {@code int}
     */
    public static int expectedByteCount(int width, int height, int animFrames) {
        return Math.multiplyExact(
                Math.multiplyExact(width, height), Math.multiplyExact(BYTES_PER_PIXEL, animFrames));
    }

    /**
     * Returns the byte count of a single animation frame.
     *
     * @return {@code width * height * 4}
     */
    public int frameByteCount() {
        return Math.multiplyExact(Math.multiplyExact(width, height), BYTES_PER_PIXEL);
    }

    /**
     * Returns a defensive copy of the tightly packed RGBA8 pixel array.
     *
     * @return cloned RGBA8 pixel bytes
     */
    @Override
    public byte[] rgba8Pixels() {
        return rgba8Pixels.clone();
    }
}
