package dev.voxelc.core.vulkan.runtime;

import org.lwjgl.vulkan.VK10;

import java.util.Objects;

/**
 * Immutable Vulkan image/view target descriptor for VoxelC compute output
 * ({@code blit_voxel}, {@code blit_general}, {@code debug_blit}, and {@code raster_translucent}).
 * Supports both zero-copy direct writes to host storage targets and internal VMA fallback.
 *
 * @param colorImage         Vulkan {@code VkImage} handle for color output (non-zero)
 * @param colorView          Vulkan {@code VkImageView} handle for color output (non-zero)
 * @param depthImage         Vulkan {@code VkImage} handle for depth output (non-zero)
 * @param depthView          Vulkan {@code VkImageView} handle for depth output (non-zero)
 * @param initialColorLayout image layout of {@code colorImage} at frame start
 * @param initialDepthLayout image layout of {@code depthImage} at frame start
 * @param finalColorLayout   target layout of {@code colorImage} after compute passes
 * @param finalDepthLayout   target layout of {@code depthImage} after compute passes
 * @param directWrite        {@code true} when writing directly to host resolve targets without a copy
 * @param colorPrecision     color format precision ({@link ColorPrecision#LDR_RGBA8} or {@link ColorPrecision#HDR_RGBA16F})
 */
public record ComputeOutputTarget(
        long colorImage,
        long colorView,
        long depthImage,
        long depthView,
        int initialColorLayout,
        int initialDepthLayout,
        int finalColorLayout,
        int finalDepthLayout,
        boolean directWrite,
        ColorPrecision colorPrecision
) {
    /** Color precision of the compute output target. */
    public enum ColorPrecision {
        LDR_RGBA8,
        HDR_RGBA16F
    }

    public ComputeOutputTarget {
        if (colorImage == 0L || colorView == 0L || depthImage == 0L || depthView == 0L) {
            throw new IllegalArgumentException("ComputeOutputTarget image and view handles must be non-zero");
        }
        Objects.requireNonNull(colorPrecision, "colorPrecision");
    }

    /**
     * Creates an internal VMA fallback target from {@link ViewportResourceSet}.
     *
     * @param vr                allocated viewport resources
     * @param imagesInitialized whether internal viewport images have already been initialized
     * @param colorPrecision    color precision of the internal target
     * @return internal fallback {@link ComputeOutputTarget}
     */
    public static ComputeOutputTarget fromViewportResources(
            ViewportResourceSet vr,
            boolean imagesInitialized,
            ColorPrecision colorPrecision) {
        Objects.requireNonNull(vr, "vr");
        return internalFallback(
                vr.images().overlayColor().image(),
                vr.images().overlayColor().fullView(),
                vr.images().overlayDepth().image(),
                vr.images().overlayDepth().fullView(),
                imagesInitialized,
                colorPrecision);
    }

    /**
     * Creates an internal VMA fallback target from raw handles.
     *
     * @param colorImage        internal color {@code VkImage} handle
     * @param colorView         internal color {@code VkImageView} handle
     * @param depthImage        internal depth {@code VkImage} handle
     * @param depthView         internal depth {@code VkImageView} handle
     * @param imagesInitialized whether the images have already been initialized
     * @param colorPrecision    color precision of the internal target
     * @return internal fallback {@link ComputeOutputTarget}
     */
    public static ComputeOutputTarget internalFallback(
            long colorImage,
            long colorView,
            long depthImage,
            long depthView,
            boolean imagesInitialized,
            ColorPrecision colorPrecision) {
        int initialLayout = imagesInitialized
                ? VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
                : VK10.VK_IMAGE_LAYOUT_UNDEFINED;
        return new ComputeOutputTarget(
                colorImage, colorView, depthImage, depthView,
                initialLayout, initialLayout,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                false,
                colorPrecision);
    }

    /**
     * Creates a direct-write external target (e.g., Renderpearl's storage-enabled resolve textures).
     *
     * @param colorImage         external color {@code VkImage} handle
     * @param colorView          external color {@code VkImageView} handle
     * @param depthImage         external depth {@code VkImage} handle
     * @param depthView          external depth {@code VkImageView} handle
     * @param initialColorLayout initial layout of {@code colorImage}
     * @param initialDepthLayout initial layout of {@code depthImage}
     * @param finalColorLayout   final layout of {@code colorImage}
     * @param finalDepthLayout   final layout of {@code depthImage}
     * @param colorPrecision     color precision of the external target
     * @return direct-write {@link ComputeOutputTarget}
     */
    public static ComputeOutputTarget externalDirect(
            long colorImage,
            long colorView,
            long depthImage,
            long depthView,
            int initialColorLayout,
            int initialDepthLayout,
            int finalColorLayout,
            int finalDepthLayout,
            ColorPrecision colorPrecision) {
        return new ComputeOutputTarget(
                colorImage, colorView, depthImage, depthView,
                initialColorLayout, initialDepthLayout,
                finalColorLayout, finalDepthLayout,
                true,
                colorPrecision);
    }
}
