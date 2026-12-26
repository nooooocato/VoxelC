package dev.voxelc.texture.mip;

import java.util.List;
import java.util.Objects;

/**
 * Immutable full mipmap pyramid down to {@code 1x1} for a single sprite frame.
 *
 * @param baseWidth mip 0 width in texels
 * @param baseHeight mip 0 height in texels
 * @param channels channels per texel ({@code 1} for R8, {@code 4} for RGBA8)
 * @param levels ordered list of mip levels starting at level 0 ({@code baseWidth x baseHeight})
 */
public record MipChain(int baseWidth, int baseHeight, int channels, List<MipLevel> levels) {

    public MipChain {
        Objects.requireNonNull(levels, "levels");
        if (levels.isEmpty()) {
            throw new IllegalArgumentException("MipChain must contain at least one mip level");
        }
        levels = List.copyOf(levels);
        MipLevel base = levels.getFirst();
        if (base.width() != baseWidth
                || base.height() != baseHeight
                || base.channels() != channels) {
            throw new IllegalArgumentException(
                    "Mip 0 does not match MipChain header dimensions/channels");
        }
    }

    /** Returns the total number of mip levels in this chain. */
    public int levelCount() {
        return levels.size();
    }

    /** Returns the mip level at {@code mipIndex}. */
    public MipLevel level(int mipIndex) {
        return levels.get(mipIndex);
    }

    /** Computes the full mip-chain count down to {@code 1x1} for {@code width x height}. */
    public static int mipCountFor(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Texture dimensions must be positive: " + width + "x" + height);
        }
        return 32 - Integer.numberOfLeadingZeros(Math.max(width, height));
    }
}
