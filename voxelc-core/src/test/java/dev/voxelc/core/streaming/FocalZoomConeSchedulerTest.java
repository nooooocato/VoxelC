package dev.voxelc.core.streaming;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 tests for {@link FocalZoomConeScheduler}: verifies narrow Spyglass target cone filtering
 * and immediate disabling on {@code zoomAllowed = false} during zoom-out interpolation.
 */
class FocalZoomConeSchedulerTest {

    @Test
    void narrowTargetConeExcludesOffAxisTilesAndZoomAllowedFalseImmediatelyDisablesZoom() {
        FocalZoomConeScheduler scheduler = new FocalZoomConeScheduler();
        double narrowCos = FocalZoomConeScheduler.targetConeCosForProjM11(14.28148f, 16.0 / 9.0);
        assertTrue(narrowCos > 0.98 && narrowCos < 0.995, "16:9 10x Spyglass cone cos should be ~0.988, got " + narrowCos);

        scheduler.updateZoomView(
                0.0, 64.0, 0.0,
                0.0f, 0.0f, -1.0f,
                null,
                1440, 14.28148f, 10.0f, 192.0,
                true, narrowCos);
        assertTrue(scheduler.isZoomActive());

        // Directly ahead along -Z at z=-1024..-768: inside narrow Spyglass cone -> refines!
        int onAxisLod = scheduler.desiredZoomLodForTile(-128.0, -1024.0, 128.0, -768.0, 60, 100, 4);
        assertTrue(onAxisLod <= 2, "On-axis target tile must refine inside Spyglass cone, got LOD " + onAxisLod);

        // Off-axis 45-degree side tile (x=768..1024, z=-1024..-768): MUST stay at LOD 4 (no wide frustum leak!).
        int offAxisLod = scheduler.desiredZoomLodForTile(768.0, -1024.0, 1024.0, -768.0, 60, 100, 4);
        assertEquals(4, offAxisLod, "Off-axis tile outside narrow Spyglass cone must remain untouched at LOD 4");

        // Releasing Spyglass sets zoomAllowed=false even while transient FOV lerp gain is still 4.0x!
        scheduler.updateZoomView(
                0.0, 64.0, 0.0,
                0.0f, 0.0f, -1.0f,
                null,
                1440, 5.7126f, 4.0f, 192.0,
                false, narrowCos);
        assertFalse(scheduler.isZoomActive(), "zoomAllowed=false must disable zoom immediately during zoom-out lerp");
        assertEquals(4, scheduler.desiredZoomLodForTile(-128.0, -1024.0, 128.0, -768.0, 60, 100, 4));
    }
}
