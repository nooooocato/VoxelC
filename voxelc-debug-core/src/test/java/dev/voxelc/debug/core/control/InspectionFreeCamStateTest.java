package dev.voxelc.debug.core.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for pure-Java {@link InspectionFreeCamState} kinematics, pitch/speed bounds,
 * anchor-origin preservation, and pose validation.
 */
class InspectionFreeCamStateTest {

    @Test
    void enablesAtAnchorDetachesPoseAndReturnsCleanlyToOrigin() {
        InspectionFreeCamState cam = new InspectionFreeCamState();
        assertFalse(cam.isActive());

        cam.enable(100.5, 72.0, -240.25, 100.5, 73.62, -240.25, 45.0f, -15.0f);
        assertTrue(cam.isActive());
        assertEquals(100.5, cam.anchorX(), 1e-6);
        assertEquals(72.0, cam.anchorY(), 1e-6);
        assertEquals(-240.25, cam.anchorZ(), 1e-6);
        assertEquals(73.62, cam.x() == 100.5 ? cam.y() : Double.NaN, 1e-6);

        // Move away via WASD forward (yaw=0 -> +Z in MC, pitch=0)
        cam.setPose(10.0, 80.0, 20.0, 0.0f, 0.0f);
        cam.setSpeed(32.0);
        cam.stepMovement(1.0f, 0.0f, 0.0f, 0.5);
        // MC yaw=0 looks toward +Z: (-sin(0), 0, cos(0)) = (0, 0, 1)
        assertEquals(10.0, cam.x(), 1e-4);
        assertEquals(80.0, cam.y(), 1e-4);
        assertEquals(36.0, cam.z(), 1e-4);
        // Player anchor never moves!
        assertEquals(100.5, cam.anchorX(), 1e-6);
        assertEquals(72.0, cam.anchorY(), 1e-6);
        assertEquals(-240.25, cam.anchorZ(), 1e-6);

        cam.returnToOrigin();
        assertEquals(100.5, cam.x(), 1e-6);
        assertEquals(73.62, cam.y(), 1e-6);
        assertEquals(-240.25, cam.z(), 1e-6);

        cam.disable();
        assertFalse(cam.isActive());
    }

    @Test
    void clampsPitchScrollSpeedAndRejectsNonFiniteInputs() {
        InspectionFreeCamState cam = new InspectionFreeCamState();
        cam.enable(0.0, 64.0, 0.0, 0.0, 65.62, 0.0, 0.0f, 0.0f);

        cam.applyLookDelta(370.0f, 180.0f);
        assertEquals(89.9f, cam.pitch(), 1e-4f);
        cam.applyLookDelta(0.0f, -500.0f);
        assertEquals(-89.9f, cam.pitch(), 1e-4f);

        // Scroll up increases speed up to MAX_SPEED, scroll down decreases down to MIN_SPEED
        for (int i = 0; i < 40; i++) {
            cam.adjustSpeedByScroll(1.0);
        }
        assertEquals(InspectionFreeCamState.MAX_SPEED_BLOCKS_PER_SEC, cam.speed(), 1e-6);

        for (int i = 0; i < 80; i++) {
            cam.adjustSpeedByScroll(-1.0);
        }
        assertEquals(InspectionFreeCamState.MIN_SPEED_BLOCKS_PER_SEC, cam.speed(), 1e-6);

        assertThrows(
                IllegalArgumentException.class,
                () -> cam.setPose(Double.NaN, 0.0, 0.0, 0.0f, 0.0f));
        assertThrows(IllegalArgumentException.class, () -> cam.setSpeed(Double.POSITIVE_INFINITY));
    }
}
