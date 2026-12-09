package dev.voxelc.debug.fabric;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("fast")
class PoseMotionAndProbeTest {

    @Test
    void poseLockStateStepsPerRenderFrameMotionAndDeterministicElapsedSeed() {
        PoseLockState state = new PoseLockState();
        PoseLockState.PoseSpec base = PoseLockState.PoseSpec.simple(10.0, 80.0, -5.0, 30.0f, 10.0f);
        state.startMotion(base, 6.0f, -1.5f, 0.5f, 0.0f, -0.25f, 5);
        assertTrue(state.isLocked());
        assertTrue(state.isMotionActive());

        PoseLockState.PoseSpec p0 = state.stepRenderFrame();
        assertEquals(30.0f, p0.yaw(), 1e-4f);
        assertEquals(10.0f, p0.pitch(), 1e-4f);
        assertEquals(10.0, p0.x(), 1e-6);
        assertEquals(0.0f, state.resolveElapsedSeconds(99.0f), 1e-5f);

        PoseLockState.PoseSpec p1 = state.stepRenderFrame();
        assertEquals(36.0f, p1.yaw(), 1e-4f);
        assertEquals(8.5f, p1.pitch(), 1e-4f);
        assertEquals(10.5, p1.x(), 1e-6);
        assertEquals(-5.25, p1.z(), 1e-6);
        assertEquals(1.0f / 60.0f, state.resolveElapsedSeconds(99.0f), 1e-5f);

        PoseLockState.PoseSpec p2 = state.stepRenderFrame();
        assertEquals(42.0f, p2.yaw(), 1e-4f);
        assertEquals(2.0f / 60.0f, state.resolveElapsedSeconds(99.0f), 1e-5f);

        state.stopMotion();
        assertFalse(state.isMotionActive());
        assertEquals(30.0f, state.activePose().yaw(), 1e-4f);
    }
}
