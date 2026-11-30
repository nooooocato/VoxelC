package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.layout.FrameUniformsLayout;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * Conservative stationary-camera skip policy for Two-Phase Hi-Z Phase-2 resurrection.
 *
 * <p>Phase 2 is skipped only after at least two consecutive frames with {@code hiZMode == 1},
 * identical camera/frustum/viewport state ({@code FrameUniforms} bytes {@code [0, 208)}),
 * zero pending staging uploads, and zero dynamic quads. Any camera movement, rotation,
 * section count change, staging upload, or dynamic quad immediately resets the counter
 * and conservatively executes Phase 2 to preserve 100% Zero-Hole correctness.
 */
public final class Phase2SkipPolicy {

    /** Bytes [0, 208): camRelViewProj, frustumPlanes, camSectionAndSlots, camFracAndMaxDist, viewportAndTiles. */
    private static final int CAMERA_STATE_BYTES = FrameUniformsLayout.OFFSET_BIN_AND_DEBUG;
    private static final int CONVERGENCE_FRAMES = 2;

    private final byte[] prevCameraState = new byte[CAMERA_STATE_BYTES];
    private final byte[] currCameraState = new byte[CAMERA_STATE_BYTES];
    private boolean hasPrevState;
    private int steadyFrames;

    /**
     * Evaluates whether Phase 2 Hi-Z resurrection must execute for the current frame.
     *
     * @param hiZMode           active Hi-Z mode from {@code FrameUniforms.hiZParams.x}
     * @param frameUniforms     256-byte {@code FrameUniforms} buffer (position preserved)
     * @param hadPendingUploads {@code true} if any staging buffer uploads were flushed this frame
     * @param dynamicQuadCount  active Stream 2 dynamic quad count
     * @return {@code true} if Phase 2 must execute; {@code false} if it can be safely skipped
     */
    public synchronized boolean shouldExecutePhase2(
            int hiZMode,
            ByteBuffer frameUniforms,
            boolean hadPendingUploads,
            int dynamicQuadCount
    ) {
        Objects.requireNonNull(frameUniforms, "frameUniforms");
        if (hiZMode != 1) {
            reset();
            return false;
        }
        if (frameUniforms.remaining() < CAMERA_STATE_BYTES) {
            reset();
            return true;
        }

        int pos = frameUniforms.position();
        frameUniforms.get(pos, currCameraState, 0, CAMERA_STATE_BYTES);

        boolean cameraUnchanged = hasPrevState && Arrays.equals(prevCameraState, currCameraState);
        if (!cameraUnchanged || hadPendingUploads || dynamicQuadCount > 0) {
            System.arraycopy(currCameraState, 0, prevCameraState, 0, CAMERA_STATE_BYTES);
            hasPrevState = true;
            steadyFrames = 0;
            return true;
        }

        steadyFrames = Math.min(steadyFrames + 1, CONVERGENCE_FRAMES);
        return steadyFrames < CONVERGENCE_FRAMES;
    }

    /** Resets tracked stationary state so the next {@code hiZMode == 1} frame executes Phase 2. */
    public synchronized void reset() {
        hasPrevState = false;
        steadyFrames = 0;
    }
}
