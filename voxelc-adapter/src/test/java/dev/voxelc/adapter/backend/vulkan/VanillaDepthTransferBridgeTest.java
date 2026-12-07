package dev.voxelc.adapter.backend.vulkan;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for {@link VanillaDepthTransferBridge}. */
final class VanillaDepthTransferBridgeTest {

    @Test
    void nullMainTargetDegradesGracefullyWithReason() {
        VanillaDepthTransferBridge.DepthTransferAvailability avail =
                VanillaDepthTransferBridge.probeMainTarget(null);
        assertFalse(avail.available());
        assertTrue(avail.fallbackReason().contains("null"));
        assertFalse(avail.seedInput().isActive());

        VanillaDepthTransferBridge.DepthTransferAvailability custom =
                VanillaDepthTransferBridge.DepthTransferAvailability.unavailable("no binding");
        assertFalse(custom.available());
        assertEquals("no binding", custom.fallbackReason());
    }
}
