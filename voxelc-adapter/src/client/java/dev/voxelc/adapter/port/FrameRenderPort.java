package dev.voxelc.adapter.port;

import java.util.List;

/**
 * Adapter port consolidating {@code LevelRenderer}, {@code GameRenderer}, and
 * {@code DebugScreenOverlay} Mixin hooks (Spec Section 3.7).
 *
 * <p>Captures the final per-frame level projection matrix (including {@code bobView},
 * {@code bobHurt}, and distortion), brackets 3D world dynamic collection, executes compute and
 * resolve passes before vanilla {@code executeSolid}, and formats compact/detailed F3 HUD lines.
 */
public interface FrameRenderPort {

    /**
     * Captures the final 4x4 column-major level projection matrix for the current frame.
     *
     * @param columnMajor16 16-element column-major projection matrix
     */
    void onLevelProjectionCaptured(float[] columnMajor16);

    /**
     * Opens the 3D world dynamic geometry collection window for {@code frameIndex}.
     *
     * @param frameIndex monotonic frame index
     */
    void beginWorld3D(long frameIndex);

    /**
     * Closes the 3D world dynamic collection window and uploads recorded dynamic quads.
     *
     * @param commandEncoderHandle active command encoder / command buffer handle
     */
    void endWorld3DAndUpload(long commandEncoderHandle);

    /**
     * Executes VoxelC compute passes and hardware resolve before vanilla {@code executeSolid}.
     *
     * @param frameIndex monotonic frame index
     */
    void executeComputeAndResolve(long frameIndex);

    /**
     * Returns the right-hand F3 debug overlay lines to append (compact or F7 detailed).
     *
     * @return immutable list of F3 lines
     */
    List<String> buildDebugOverlayLines();
}
