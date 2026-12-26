package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VanillaVisibilityBridge} dirty-check skipping when camera, frustum planes,
 * max distance, and arena mutation version are unchanged (FR-4.3).
 */
final class VanillaVisibilityBridgeDirtySkipTest {

    @Test
    void skipsRedundantUploadWhenCameraFrustumAndArenaVersionAreUnchanged() {
        VanillaVisibilityBridge bridge = new VanillaVisibilityBridge();
        float[] planes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
        planes[0] = 1.0f;

        assertTrue(
                bridge.isDispatchDirty(planes, 16, 10.0, 64.0, 20.0, 5L),
                "first frame must be dirty");
        bridge.markDispatchClean(planes, 16, 10.0, 64.0, 20.0, 5L);

        assertFalse(
                bridge.isDispatchDirty(planes, 16, 10.0, 64.0, 20.0, 5L),
                "identical camera + frustum + maxDist + arena mutation must skip upload");

        // Camera moved -> dirty again.
        assertTrue(bridge.isDispatchDirty(planes, 16, 10.5, 64.0, 20.0, 5L));
        // Arena mutated -> dirty again.
        assertTrue(bridge.isDispatchDirty(planes, 16, 10.0, 64.0, 20.0, 6L));
        // Max frustum distance changed -> dirty again.
        assertTrue(bridge.isDispatchDirty(planes, 24, 10.0, 64.0, 20.0, 5L));
        // Frustum rotated -> dirty again.
        float[] rotated = planes.clone();
        rotated[0] = 0.5f;
        assertTrue(bridge.isDispatchDirty(rotated, 16, 10.0, 64.0, 20.0, 5L));
    }
}
