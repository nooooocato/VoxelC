package dev.voxelc.texture.codec;

/**
 * Inspected KTX2 container metadata extracted without transcoding.
 *
 * @param baseWidth              mip 0 width in texels
 * @param baseHeight             mip 0 height in texels
 * @param layerCount             number of array layers ({@code >= 1})
 * @param mipLevels              number of mip levels ({@code >= 1})
 * @param vkFormat               stored Khronos {@code VkFormat} ({@code 0} for Basis Universal)
 * @param supercompressionScheme {@code KTX_SS_*} supercompression scheme
 * @param needsTranscoding       {@code true} when Basis Universal transcoding is required before GPU upload
 */
public record Ktx2HeaderInfo(
        int baseWidth,
        int baseHeight,
        int layerCount,
        int mipLevels,
        int vkFormat,
        int supercompressionScheme,
        boolean needsTranscoding
) {
}
