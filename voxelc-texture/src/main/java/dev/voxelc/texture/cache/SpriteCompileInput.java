package dev.voxelc.texture.cache;

import dev.voxelc.api.SpriteCompressionProfile;
import dev.voxelc.api.SpriteRegistration;

import java.util.Objects;

/**
 * Immutable input descriptor for compiling a single sprite (1 or more animation frames) into a
 * GPU-agnostic KTX2 + macro-block artifact.
 *
 * @param spriteKey   canonical sprite identifier (e.g. {@code "minecraft:block/oak_leaves"})
 * @param width       single-frame width in texels ({@code > 0})
 * @param height      single-frame height in texels ({@code > 0})
 * @param animFrames  number of vertically stacked animation frames ({@code >= 1})
 * @param rgba8Pixels tightly packed RGBA8 pixel bytes ({@code width * height * 4 * animFrames})
 * @param mcmetaBytes optional raw {@code .mcmeta} bytes for content-hash invalidation (nullable)
 * @param isCutout    whether the sprite requires cutout alpha testing / standalone alpha pool
 * @param profileHint optional mod compression profile hint (nullable)
 */
public record SpriteCompileInput(
        String spriteKey,
        int width,
        int height,
        int animFrames,
        byte[] rgba8Pixels,
        byte[] mcmetaBytes,
        boolean isCutout,
        SpriteCompressionProfile profileHint
) {

    public SpriteCompileInput {
        Objects.requireNonNull(spriteKey, "spriteKey");
        if (spriteKey.isBlank()) {
            throw new IllegalArgumentException("spriteKey must not be blank");
        }
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Sprite dimensions must be positive: " + width + "x" + height);
        }
        if (animFrames < 1) {
            throw new IllegalArgumentException("animFrames must be >= 1, got " + animFrames);
        }
        Objects.requireNonNull(rgba8Pixels, "rgba8Pixels");
        int expected = SpriteRegistration.expectedByteCount(width, height, animFrames);
        if (rgba8Pixels.length != expected) {
            throw new IllegalArgumentException(
                    "rgba8Pixels length must equal " + expected + ", got " + rgba8Pixels.length);
        }
        rgba8Pixels = rgba8Pixels.clone();
        mcmetaBytes = (mcmetaBytes == null) ? new byte[0] : mcmetaBytes.clone();
    }

    /** Creates a {@link SpriteCompileInput} directly from a {@link SpriteRegistration}. */
    public static SpriteCompileInput fromRegistration(
            SpriteRegistration registration,
            boolean isCutout,
            byte[] mcmetaBytes
    ) {
        Objects.requireNonNull(registration, "registration");
        return new SpriteCompileInput(
                registration.key(),
                registration.width(),
                registration.height(),
                registration.animFrames(),
                registration.rgba8Pixels(),
                mcmetaBytes,
                isCutout,
                registration.profileHint()
        );
    }

    /** Returns a defensive copy of the RGBA8 pixel array. */
    @Override
    public byte[] rgba8Pixels() {
        return rgba8Pixels.clone();
    }

    /** Returns a defensive copy of the {@code .mcmeta} bytes (empty array if absent). */
    @Override
    public byte[] mcmetaBytes() {
        return mcmetaBytes.clone();
    }

    byte[] rawPixels() {
        return rgba8Pixels;
    }

    byte[] rawMcmeta() {
        return mcmetaBytes;
    }
}
