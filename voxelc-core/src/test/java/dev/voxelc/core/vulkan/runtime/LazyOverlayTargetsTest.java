package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.rendergraph.ViewportSizing;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for nested {@link ViewportResourceSet} sub-records and lazy internal overlay image allocation (FR-2).
 */
final class LazyOverlayTargetsTest {

    @Test
    void viewportResourcesReportsHasInternalOverlayOnlyWhenBothImagesExist() {
        ViewportSizing sizing = ViewportSizing.compute(1280, 720, 1024, 1024);
        ViewportResourceSet lazy = new ViewportResourceSet(
                sizing,
                ViewportResourceSet.WorldComputeBuffers.EMPTY,
                ViewportResourceSet.FrameRings.EMPTY,
                ViewportResourceSet.SkyAndHandRings.EMPTY,
                new ViewportResourceSet.ViewportImages(null, null, null, null));
        assertFalse(lazy.hasInternalOverlayImages(),
                "lazy ViewportResources must allow null overlayColor/overlayDepth in direct-write mode");

        VmaVulkanRuntime.GpuImage dummy = new VmaVulkanRuntime.GpuImage(1L, 2L, 3L, new long[] {3L}, 4L, 0, 1280, 720, 1);
        ViewportResourceSet populated = lazy.withOverlayImages(dummy, dummy);
        assertTrue(populated.hasInternalOverlayImages());
        assertSame(dummy, populated.images().overlayColor());
        assertSame(dummy, populated.images().overlayDepth());
        assertEquals(sizing, populated.sizing());
    }
}
