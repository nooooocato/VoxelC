package dev.voxelc.texture.codec;

import org.lwjgl.util.ktx.KTX;

/**
 * Hardware-native GPU upload target format produced by transcoding a GPU-agnostic KTX2 payload.
 *
 * <p>Stores canonical Khronos {@code VkFormat} integer values without depending on {@code
 * org.lwjgl.vulkan}.
 */
public enum TextureTranscodeTarget {
    /** Desktop BC7 sRGB color ({@code VK_FORMAT_BC7_SRGB_BLOCK = 146}, 16B per 4x4 block). */
    BC7_SRGB(146, KTX.KTX_TTF_BC7_RGBA, 4, 16, false),
    /**
     * Desktop BC4 unorm single-channel alpha ({@code VK_FORMAT_BC4_UNORM_BLOCK = 139}, 8B per 4x4
     * block).
     */
    BC4_UNORM(139, KTX.KTX_TTF_BC4_R, 4, 8, true),
    /**
     * Mobile TBDR ASTC 4x4 sRGB color ({@code VK_FORMAT_ASTC_4x4_SRGB_BLOCK = 158}, 16B per 4x4
     * block).
     */
    ASTC_4x4_SRGB(158, KTX.KTX_TTF_ASTC_LDR_4x4_RGBA, 4, 16, false),
    /**
     * Mobile TBDR ASTC 4x4 unorm alpha ({@code VK_FORMAT_ASTC_4x4_UNORM_BLOCK = 157}, 16B per 4x4
     * block).
     */
    ASTC_4x4_UNORM(157, KTX.KTX_TTF_ASTC_LDR_4x4_RGBA, 4, 16, true),
    /**
     * ETC2 RGBA8 sRGB color fallback ({@code VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK = 152}, 16B per 4x4
     * block).
     */
    ETC2_RGBA_SRGB(152, KTX.KTX_TTF_ETC2_RGBA, 4, 16, false),
    /**
     * Mobile TBDR EAC R11 unorm alpha ({@code VK_FORMAT_EAC_R11_UNORM_BLOCK = 153}, 8B per 4x4
     * block).
     */
    EAC_R11_UNORM(153, KTX.KTX_TTF_ETC2_EAC_R11, 4, 8, true),
    /** Uncompressed RGBA8 sRGB color ({@code VK_FORMAT_R8G8B8A8_SRGB = 43}, 4B per pixel). */
    RGBA8_SRGB(43, KTX.KTX_TTF_RGBA32, 1, 4, false),
    /** Uncompressed R8 unorm alpha ({@code VK_FORMAT_R8_UNORM = 9}, 1B per pixel). */
    R8_UNORM(9, KTX.KTX_TTF_RGBA32, 1, 1, true);

    private final int vkFormat;
    private final int ktxTranscodeFormat;
    private final int blockDim;
    private final int bytesPerBlock;
    private final boolean singleChannelAlpha;

    TextureTranscodeTarget(
            int vkFormat,
            int ktxTranscodeFormat,
            int blockDim,
            int bytesPerBlock,
            boolean singleChannelAlpha) {
        this.vkFormat = vkFormat;
        this.ktxTranscodeFormat = ktxTranscodeFormat;
        this.blockDim = blockDim;
        this.bytesPerBlock = bytesPerBlock;
        this.singleChannelAlpha = singleChannelAlpha;
    }

    /** Returns the Khronos Vulkan {@code VkFormat} integer value. */
    public int vkFormat() {
        return vkFormat;
    }

    /** Returns the {@code libktx} {@code KTX_TTF_*} transcode format constant. */
    public int ktxTranscodeFormat() {
        return ktxTranscodeFormat;
    }

    /**
     * Returns the texel block dimension ({@code 4} for block-compressed, {@code 1} for
     * uncompressed).
     */
    public int blockDim() {
        return blockDim;
    }

    /** Returns bytes per block (or bytes per pixel when {@link #blockDim()} is {@code 1}). */
    public int bytesPerBlock() {
        return bytesPerBlock;
    }

    /** Returns {@code true} if this target is used for standalone cutout alpha pools. */
    public boolean isSingleChannelAlpha() {
        return singleChannelAlpha;
    }

    /** Computes the exact transcoded byte size for a single {@code width x height} mip level. */
    public int expectedMipByteSize(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Mip dimensions must be positive: " + width + "x" + height);
        }
        int blocksX = (width + blockDim - 1) / blockDim;
        int blocksY = (height + blockDim - 1) / blockDim;
        return Math.multiplyExact(Math.multiplyExact(blocksX, blocksY), bytesPerBlock);
    }

    /**
     * Maps a Khronos {@code VkFormat} integer constant to its corresponding {@link
     * TextureTranscodeTarget}.
     *
     * @param vkFormat Vulkan format integer code
     * @return matching transcode target
     * @throws IllegalArgumentException if {@code vkFormat} is not a supported Tier A target format
     */
    public static TextureTranscodeTarget fromVkFormat(int vkFormat) {
        for (TextureTranscodeTarget target : values()) {
            if (target.vkFormat == vkFormat) {
                return target;
            }
        }
        throw new IllegalArgumentException("Unsupported Tier A VkFormat code: " + vkFormat);
    }
}
