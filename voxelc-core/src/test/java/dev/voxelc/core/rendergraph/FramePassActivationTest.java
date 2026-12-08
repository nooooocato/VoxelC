package dev.voxelc.core.rendergraph;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link FramePassActivation}: exhaustive {@link ComputePassId} bitmask
 * evaluation across {@link DebugViewMode}, Phase 2 skip, Sky/Cloud toggle, Stream 1/2 residency,
 * {@code VanillaSolidSeed}, and First-Person Hand isolation.
 */
class FramePassActivationTest {

    @Test
    void offModeDisablesAllComputePassesAndPhase2() {
        long mask = FramePassActivation.worldMask(DebugViewMode.OFF, true, 10, true, true, true);
        assertEquals(0L, mask);
        assertFalse(FramePassActivation.isPhase2Active(mask));
        for (ComputePassId pass : ComputePassId.values()) {
            assertFalse(FramePassActivation.isActive(mask, pass));
        }
    }

    @Test
    void worldShadedFullMaskActivatesExpectedPassesAndSkipsDebugBlit() {
        long mask = FramePassActivation.worldMask(DebugViewMode.SHADED, true, 5, true, true, true);
        assertTrue(FramePassActivation.isPhase2Active(mask));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.CLEAR));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.QUAD_SETUP));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.QUAD_SETUP_GENERAL));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.QUAD_SETUP_DYNAMIC));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.HIZ_BUILD_PASS_A));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.HIZ_BUILD_PASS_B));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.TILE_CLASSIFY));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.SEED_VANILLA_SOLID));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.BLIT_VOXEL));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.BLIT_GENERAL));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.ENV_SKY_CLOUDS));
        assertTrue(FramePassActivation.isActive(mask, ComputePassId.RASTER_TRANSLUCENT));
        assertFalse(FramePassActivation.isActive(mask, ComputePassId.DEBUG_BLIT));
    }

    @Test
    void worldMinimalAndOverlayModesToggleResidencyPhase2SkyVanillaSeedAndDebugBlit() {
        long minimal = FramePassActivation.worldMask(DebugViewMode.SHADED, false, 0, false, false, false);
        assertFalse(FramePassActivation.isPhase2Active(minimal));
        assertFalse(FramePassActivation.isActive(minimal, ComputePassId.QUAD_SETUP_GENERAL));
        assertFalse(FramePassActivation.isActive(minimal, ComputePassId.QUAD_SETUP_DYNAMIC));
        assertFalse(FramePassActivation.isActive(minimal, ComputePassId.BLIT_GENERAL));
        assertFalse(FramePassActivation.isActive(minimal, ComputePassId.ENV_SKY_CLOUDS));
        assertFalse(FramePassActivation.isActive(minimal, ComputePassId.SEED_VANILLA_SOLID));
        assertTrue(FramePassActivation.isActive(minimal, ComputePassId.BLIT_VOXEL));

        long overlay = FramePassActivation.worldMask(DebugViewMode.TILE_HEATMAP, false, 0, false, true, true);
        assertTrue(FramePassActivation.isActive(overlay, ComputePassId.DEBUG_BLIT));
        assertFalse(FramePassActivation.isActive(overlay, ComputePassId.TILE_CLASSIFY));
        assertFalse(FramePassActivation.isActive(overlay, ComputePassId.BLIT_VOXEL));
        assertFalse(FramePassActivation.isActive(overlay, ComputePassId.BLIT_GENERAL));
        assertFalse(FramePassActivation.isActive(overlay, ComputePassId.ENV_SKY_CLOUDS));
        assertFalse(FramePassActivation.isActive(overlay, ComputePassId.SEED_VANILLA_SOLID));
        assertFalse(FramePassActivation.isActive(overlay, ComputePassId.RASTER_TRANSLUCENT));
    }

    @Test
    void handMaskIsolatesHandPassesEvenInShadedOrDebugModes() {
        long handShaded = FramePassActivation.handMask(DebugViewMode.SHADED, 4);
        assertFalse(FramePassActivation.isPhase2Active(handShaded));
        assertTrue(FramePassActivation.isActive(handShaded, ComputePassId.CLEAR));
        assertTrue(FramePassActivation.isActive(handShaded, ComputePassId.QUAD_SETUP_DYNAMIC));
        assertTrue(FramePassActivation.isActive(handShaded, ComputePassId.BLIT_GENERAL));
        assertTrue(FramePassActivation.isActive(handShaded, ComputePassId.RASTER_TRANSLUCENT));
        assertFalse(FramePassActivation.isActive(handShaded, ComputePassId.QUAD_SETUP));
        assertFalse(FramePassActivation.isActive(handShaded, ComputePassId.QUAD_SETUP_GENERAL));
        assertFalse(FramePassActivation.isActive(handShaded, ComputePassId.HIZ_BUILD_PASS_A));
        assertFalse(FramePassActivation.isActive(handShaded, ComputePassId.TILE_CLASSIFY));
        assertFalse(FramePassActivation.isActive(handShaded, ComputePassId.BLIT_VOXEL));
        assertFalse(FramePassActivation.isActive(handShaded, ComputePassId.ENV_SKY_CLOUDS));
        assertFalse(FramePassActivation.isActive(handShaded, ComputePassId.DEBUG_BLIT));

        long handDebug = FramePassActivation.handMask(DebugViewMode.TILE_HEATMAP, 2);
        assertTrue(FramePassActivation.isActive(handDebug, ComputePassId.DEBUG_BLIT));
        assertFalse(FramePassActivation.isActive(handDebug, ComputePassId.BLIT_GENERAL));
        assertFalse(FramePassActivation.isActive(handDebug, ComputePassId.RASTER_TRANSLUCENT));
    }
}
