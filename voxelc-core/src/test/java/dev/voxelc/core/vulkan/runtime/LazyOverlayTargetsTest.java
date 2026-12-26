package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for indexed {@link ViewportResourceSet} and lazy internal overlay image allocation
 * (FR-2).
 */
final class LazyOverlayTargetsTest {

    @Test
    void viewportResourcesReportsHasInternalOverlayOnlyWhenBothImagesExist() {
        ViewportSizing sizing = ViewportSizing.compute(1280, 720, 1024, 1024);
        ViewportResourceSet lazy = ViewportResourceSet.empty(sizing);
        assertFalse(
                lazy.hasInternalOverlayImages(),
                "lazy ViewportResources must allow null overlayColor/overlayDepth in direct-write mode");

        VmaVulkanRuntime.GpuImage dummy =
                new VmaVulkanRuntime.GpuImage(1L, 2L, 3L, new long[] {3L}, 4L, 0, 1280, 720, 1);
        ViewportResourceSet populated = lazy.withOverlayImages(dummy, dummy);
        assertTrue(populated.hasInternalOverlayImages());
        assertSame(dummy, populated.overlayColor());
        assertSame(dummy, populated.overlayDepth());
        assertEquals(sizing, populated.sizing());
    }
}
