package dev.voxelc.texture.mip;

import java.util.Objects;

/**
 * Immutable tightly packed pixel payload for a single mipmap level.
 *
 * @param width mip width in texels ({@code > 0})
 * @param height mip height in texels ({@code > 0})
 * @param channels channels per texel ({@code 1} for R8 alpha, {@code 4} for RGBA8 color)
 * @param data tightly packed unsigned byte pixel buffer ({@code width * height * channels} bytes)
 */
public record MipLevel(int width, int height, int channels, byte[] data) {

    public MipLevel {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Mip dimensions must be positive: " + width + "x" + height);
        }
        if (channels != 1 && channels != 4) {
            throw new IllegalArgumentException(
                    "Supported channel counts are 1 (R8) or 4 (RGBA8), got " + channels);
        }
        Objects.requireNonNull(data, "data");
        int expected = Math.multiplyExact(Math.multiplyExact(width, height), channels);
        if (data.length != expected) {
            throw new IllegalArgumentException(
                    "Mip data length must equal "
                            + expected
                            + " ("
                            + width
                            + "x"
                            + height
                            + "x"
                            + channels
                            + "), got "
                            + data.length);
        }
        data = data.clone();
    }

    /** Returns a defensive copy of the tightly packed byte buffer. */
    @Override
    public byte[] data() {
        return data.clone();
    }

    /** Package-private direct access avoiding extra array copies inside {@code voxelc-texture}. */
    byte[] rawData() {
        return data;
    }
}
