package dev.voxelc.core.vulkan.runtime;

import org.lwjgl.vulkan.VK10;

import java.util.Objects;

/**
 * Immutable Vulkan image/view target descriptor for VoxelC compute output
 * ({@code blit_voxel}, {@code blit_general}, {@code debug_blit}, and {@code raster_translucent}).
 * Supports both zero-copy direct writes to host storage targets and internal VMA fallback.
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

    /** Creates an internal VMA fallback target from {@link VmaVulkanRuntime.ViewportResources}. */
    public static ComputeOutputTarget fromViewportResources(
            VmaVulkanRuntime.ViewportResources vr,
            boolean imagesInitialized,
            ColorPrecision colorPrecision) {
        Objects.requireNonNull(vr, "vr");
        return internalFallback(
                vr.overlayColor().image(),
                vr.overlayColor().fullView(),
                vr.overlayDepth().image(),
                vr.overlayDepth().fullView(),
                imagesInitialized,
                colorPrecision);
    }

    /** Creates an internal VMA fallback target from raw handles. */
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

    /** Creates a direct-write external target (e.g., Renderpearl's storage-enabled resolve textures). */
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
