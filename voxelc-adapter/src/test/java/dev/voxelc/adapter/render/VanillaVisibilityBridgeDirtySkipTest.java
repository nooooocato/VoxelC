package dev.voxelc.adapter.render;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-phase tests for FR-4: {@link VanillaVisibilityBridge} dirty-check skipping when camera,
 * visible section set, and arena mutation version are unchanged.
 */
final class VanillaVisibilityBridgeDirtySkipTest {

    @Test
    void skipsRedundantUploadWhenCameraAndVisibleNodesAreUnchanged() {
        VanillaVisibilityBridge bridge = new VanillaVisibilityBridge();
        long[] nodes = new long[] {100L, 200L, 300L};

        assertTrue(bridge.isDispatchDirty(nodes, 3, 10.0, 64.0, 20.0, 5L),
                "first frame must be dirty");
        bridge.markDispatchClean(nodes, 3, 10.0, 64.0, 20.0, 5L);

        assertFalse(bridge.isDispatchDirty(nodes, 3, 10.0, 64.0, 20.0, 5L),
                "identical camera + visible nodes + arena mutation must skip upload");

        // Camera moved -> dirty again.
        assertTrue(bridge.isDispatchDirty(nodes, 3, 10.5, 64.0, 20.0, 5L));
        // Arena mutated -> dirty again.
        assertTrue(bridge.isDispatchDirty(nodes, 3, 10.0, 64.0, 20.0, 6L));
        // Visible node changed -> dirty again.
        long[] changed = new long[] {100L, 201L, 300L};
        assertTrue(bridge.isDispatchDirty(changed, 3, 10.0, 64.0, 20.0, 5L));
    }
}
