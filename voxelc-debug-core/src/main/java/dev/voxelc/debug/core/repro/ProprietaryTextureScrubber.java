package dev.voxelc.debug.core.repro;

import java.util.Objects;

/**
 * Deterministic proprietary texture scrubber for {@link ReproBundle.TextureMode#SCRUBBED_CI}:
 * replaces 100% of RGB texel channels with a deterministic hash-colored procedural checkerboard
 * keyed only by texel coordinates (zero dependence on input RGB) while preserving every byte of the
 * alpha channel intact so cutout and translucent shading parity remain exact.
 */
public final class ProprietaryTextureScrubber {

    private static final int CHECKER_CELL_SIZE = 4;

    private ProprietaryTextureScrubber() {}

    /**
     * Produces a scrubbed RGBA8 texture where RGB is purely procedural and alpha is bit-exact.
     *
     * @param sourceRgba source RGBA8 bytes ({@code width * height * 4})
     * @param width texture width in pixels
     * @param height texture height in pixels
     * @param seed deterministic hash seed (e.g. bundle label hash)
     * @return scrubbed RGBA8 byte array of identical length
     */
    public static byte[] scrubRgba8(byte[] sourceRgba, int width, int height, int seed) {
        Objects.requireNonNull(sourceRgba, "sourceRgba");
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Texture dimensions must be positive: " + width + "x" + height);
        }
        int expectedLen =
                Math.toIntExact(Math.multiplyExact(Math.multiplyExact((long) width, height), 4L));
        if (sourceRgba.length != expectedLen) {
            throw new IllegalArgumentException(
                    "RGBA8 buffer length "
                            + sourceRgba.length
                            + " does not match "
                            + width
                            + "x"
                            + height);
        }
        byte[] out = new byte[expectedLen];
        for (int y = 0; y < height; y++) {
            int tileY = y / 16;
            int subY = (y / CHECKER_CELL_SIZE) & 1;
            for (int x = 0; x < width; x++) {
                int tileX = x / 16;
                int subX = (x / CHECKER_CELL_SIZE) & 1;
                int h = mixHash(tileX * 73856093 ^ tileY * 19349663 ^ seed);
                boolean dark = ((subX ^ subY) == 1);
                int r = ((h >>> 16) & 0x7F) + (dark ? 40 : 112);
                int g = ((h >>> 8) & 0x7F) + (dark ? 40 : 112);
                int b = (h & 0x7F) + (dark ? 40 : 112);
                int idx = (y * width + x) * 4;
                out[idx] = (byte) Math.min(255, r);
                out[idx + 1] = (byte) Math.min(255, g);
                out[idx + 2] = (byte) Math.min(255, b);
                out[idx + 3] = sourceRgba[idx + 3];
            }
        }
        return out;
    }

    /**
     * Synthesizes a clean procedural RGBA8 checkerboard atlas with opaque alpha when no CPU atlas
     * snapshot is available.
     */
    public static byte[] proceduralOpaqueAtlas(int width, int height, int seed) {
        int w = Math.max(1, width);
        int h = Math.max(1, height);
        int len = Math.toIntExact(Math.multiplyExact(Math.multiplyExact((long) w, h), 4L));
        byte[] opaque = new byte[len];
        for (int i = 3; i < opaque.length; i += 4) {
            opaque[i] = (byte) 0xFF;
        }
        return scrubRgba8(opaque, w, h, seed);
    }

    /**
     * Verifies that {@code scrubbedRgba} preserves every single alpha byte of {@code sourceRgba}.
     */
    public static boolean verifyExactAlphaPreserved(byte[] sourceRgba, byte[] scrubbedRgba) {
        if (sourceRgba == null
                || scrubbedRgba == null
                || sourceRgba.length != scrubbedRgba.length) {
            return false;
        }
        if ((sourceRgba.length & 3) != 0) {
            return false;
        }
        for (int i = 3; i < sourceRgba.length; i += 4) {
            if (sourceRgba[i] != scrubbedRgba[i]) {
                return false;
            }
        }
        return true;
    }

    private static int mixHash(int x) {
        int h = x ^ (x >>> 16);
        h *= 0x7FEB352D;
        h ^= h >>> 15;
        h *= 0x846CA68B;
        return h ^ (h >>> 16);
    }
}
