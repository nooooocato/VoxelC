package dev.voxelc.texture.codec;

import java.util.Objects;

/**
 * Immutable GPU-ready transcoded byte payload for one {@code (layerIndex, mipLevel)} subresource.
 *
 * @param layerIndex array layer index (animation frame index, {@code >= 0})
 * @param mipLevel mip level ({@code 0 = base})
 * @param width mip width in texels
 * @param height mip height in texels
 * @param bytes transcoded GPU-format bytes ready for staging upload
 */
public record TranscodedMip(int layerIndex, int mipLevel, int width, int height, byte[] bytes) {

    public TranscodedMip {
        if (layerIndex < 0 || mipLevel < 0 || width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Invalid transcoded mip descriptor: layer="
                            + layerIndex
                            + ", mip="
                            + mipLevel
                            + ", extent="
                            + width
                            + "x"
                            + height);
        }
        Objects.requireNonNull(bytes, "bytes");
        bytes = bytes.clone();
    }

    /** Returns a defensive copy of the GPU-ready bytes. */
    @Override
    public byte[] bytes() {
        return bytes.clone();
    }
}
