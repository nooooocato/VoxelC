package dev.voxelc.core.vulkan.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-phase tests for lazy internal overlay image allocation (FR-2).
 */
final class LazyOverlayTargetsTest {

    @Test
    void viewportResourcesReportsHasInternalOverlayOnlyWhenBothImagesExist() {
        ViewportSizing sizing = ViewportSizing.compute(1280, 720, 1024, 1024);
        VmaVulkanRuntime.ViewportResources lazy = new VmaVulkanRuntime.ViewportResources(
                sizing,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                null, null, null);
        assertFalse(lazy.hasInternalOverlayImages(),
                "lazy ViewportResources must allow null overlayColor/overlayDepth in direct-write mode");

        VmaVulkanRuntime.GpuImage dummy = new VmaVulkanRuntime.GpuImage(1L, 2L, 3L, new long[] {3L}, 4L, 0, 1280, 720, 1);
        VmaVulkanRuntime.ViewportResources populated = lazy.withOverlayImages(dummy, dummy);
        assertTrue(populated.hasInternalOverlayImages());
    }
}
