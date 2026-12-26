package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.FrameUniformsLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for Route A Phase 3: {@link Phase2SkipPolicy} stationary-camera Phase-2 skip and
 * conservative motion/upload/dynamic-quad fallback.
 */
final class Phase2SkipPolicyTest {

    @Test
    void skipsPhase2AfterTwoConsecutiveStationaryFramesWithNoUploadsOrDynamicQuads() {
        Phase2SkipPolicy policy = new Phase2SkipPolicy();
        ByteBuffer uniforms = makeUniforms(1, 0.0f, 0.0f, 1920, 1009, 100);

        assertTrue(
                policy.shouldExecutePhase2(1, uniforms, false, 0),
                "First frame must execute Phase 2");
        assertTrue(
                policy.shouldExecutePhase2(1, uniforms, false, 0),
                "Second stationary frame must execute Phase 2 to guarantee Hi-Z convergence");
        assertFalse(
                policy.shouldExecutePhase2(1, uniforms, false, 0),
                "Third consecutive stationary frame with no uploads or dynamic quads must skip Phase 2");
        assertFalse(
                policy.shouldExecutePhase2(1, uniforms, false, 0),
                "Subsequent stationary frames must remain skipped");
    }

    @Test
    void conservativelyExecutesPhase2OnCameraTranslationOrRotation() {
        Phase2SkipPolicy policy = new Phase2SkipPolicy();
        ByteBuffer base = makeUniforms(1, 1.0f, 4.5f, 1920, 1009, 100);
        assertTrue(policy.shouldExecutePhase2(1, base, false, 0));
        assertTrue(policy.shouldExecutePhase2(1, base, false, 0));
        assertFalse(policy.shouldExecutePhase2(1, base, false, 0));

        // Camera rotation (camRelViewProj change)
        ByteBuffer rotated = makeUniforms(1, 1.01f, 4.5f, 1920, 1009, 100);
        assertTrue(
                policy.shouldExecutePhase2(1, rotated, false, 0),
                "Camera rotation must conservatively execute Phase 2");
        assertTrue(policy.shouldExecutePhase2(1, rotated, false, 0));
        assertFalse(policy.shouldExecutePhase2(1, rotated, false, 0));

        // Camera translation (camFracAndMaxDist change)
        ByteBuffer moved = makeUniforms(1, 1.01f, 4.6f, 1920, 1009, 100);
        assertTrue(
                policy.shouldExecutePhase2(1, moved, false, 0),
                "Camera translation must conservatively execute Phase 2");
    }

    @Test
    void conservativelyExecutesPhase2OnChunkUploadOrDynamicQuadsOrViewportChange() {
        Phase2SkipPolicy policy = new Phase2SkipPolicy();
        ByteBuffer base = makeUniforms(1, 1.0f, 4.5f, 1920, 1009, 100);
        assertTrue(policy.shouldExecutePhase2(1, base, false, 0));
        assertTrue(policy.shouldExecutePhase2(1, base, false, 0));
        assertFalse(policy.shouldExecutePhase2(1, base, false, 0));

        // Pending chunk/material upload
        assertTrue(
                policy.shouldExecutePhase2(1, base, true, 0),
                "Pending staging uploads must conservatively execute Phase 2");
        assertTrue(policy.shouldExecutePhase2(1, base, false, 0));
        assertFalse(policy.shouldExecutePhase2(1, base, false, 0));

        // Dynamic quads present on a stationary camera must still allow Phase 2 convergence (FR-6),
        // because Stream 2 dynamic quads are never Hi-Z occluded/resurrected in Phase 2.
        assertFalse(
                policy.shouldExecutePhase2(1, base, false, 12),
                "Stationary camera with dynamic quads must remain skipped once converged");
        assertFalse(policy.shouldExecutePhase2(1, base, false, 24));

        // Active section slots changed
        ByteBuffer slotsChanged = makeUniforms(1, 1.0f, 4.5f, 1920, 1009, 101);
        assertTrue(
                policy.shouldExecutePhase2(1, slotsChanged, false, 0),
                "Active section slot count change must conservatively execute Phase 2");
    }

    @Test
    void alwaysSkipsPhase2WhenHiZModeIsNotOne() {
        Phase2SkipPolicy policy = new Phase2SkipPolicy();
        ByteBuffer base = makeUniforms(0, 1.0f, 4.5f, 1920, 1009, 100);
        assertFalse(policy.shouldExecutePhase2(0, base, false, 0));
        assertFalse(policy.shouldExecutePhase2(2, base, true, 5));
    }

    private static ByteBuffer makeUniforms(
            int hiZMode, float m00, float camFracX, int width, int height, int activeSlots) {
        ByteBuffer buf =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        buf.putFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ, m00);
        buf.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, activeSlots);
        buf.putFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST, camFracX);
        buf.putInt(FrameUniformsLayout.OFFSET_VIEWPORT_AND_TILES, width);
        buf.putInt(FrameUniformsLayout.OFFSET_VIEWPORT_AND_TILES + 4, height);
        buf.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS, hiZMode);
        return buf;
    }
}
