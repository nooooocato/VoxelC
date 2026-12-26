package dev.voxelc.texture.codec;

import java.util.List;
import java.util.Objects;

/**
 * Complete GPU-ready transcoded texture payload across all array layers and mip levels.
 *
 * @param baseWidth mip 0 width in texels
 * @param baseHeight mip 0 height in texels
 * @param layerCount number of array layers (animation frames)
 * @param mipLevels number of mip levels down to {@code 1x1}
 * @param target native GPU upload format
 * @param mips flat list ordered by {@code layerIndex * mipLevels + mipLevel}
 */
public record TranscodedTexture(
        int baseWidth,
        int baseHeight,
        int layerCount,
        int mipLevels,
        TextureTranscodeTarget target,
        List<TranscodedMip> mips) {

    public TranscodedTexture {
        if (baseWidth <= 0 || baseHeight <= 0 || layerCount <= 0 || mipLevels <= 0) {
            throw new IllegalArgumentException("Invalid TranscodedTexture dimensions");
        }
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(mips, "mips");
        if (mips.size() != Math.multiplyExact(layerCount, mipLevels)) {
            throw new IllegalArgumentException(
                    "Expected " + (layerCount * mipLevels) + " subresources, got " + mips.size());
        }
        mips = List.copyOf(mips);
    }

    /** Returns the transcoded subresource at {@code (layerIndex, mipLevel)}. */
    public TranscodedMip mip(int layerIndex, int mipLevel) {
        if (layerIndex < 0 || layerIndex >= layerCount || mipLevel < 0 || mipLevel >= mipLevels) {
            throw new IndexOutOfBoundsException(
                    "Subresource ("
                            + layerIndex
                            + ", "
                            + mipLevel
                            + ") out of bounds for "
                            + layerCount
                            + "x"
                            + mipLevels);
        }
        return mips.get(layerIndex * mipLevels + mipLevel);
    }
}
