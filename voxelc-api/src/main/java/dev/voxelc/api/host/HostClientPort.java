package dev.voxelc.api.host;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Pure JDK 25 host client port providing authoritative viewport dimensions, iconified-window state,
 * game directory path, projection capture hook, and F3 debug overlay lines.
 */
public interface HostClientPort {

    /**
     * @return authoritative main render target viewport width in pixels ({@code 0} when
     *     iconified/unready).
     */
    int viewportWidth();

    /**
     * @return authoritative main render target viewport height in pixels ({@code 0} when
     *     iconified/unready).
     */
    int viewportHeight();

    /**
     * @return {@code true} when the host window is currently minimized / iconified.
     */
    boolean isWindowIconified();

    /**
     * @return {@code true} when the host window is not iconified and viewport dimensions are
     *     strictly positive
     */
    default boolean hasValidViewport() {
        return !isWindowIconified() && viewportWidth() > 0 && viewportHeight() > 0;
    }

    /**
     * @return client game directory path for persistent caches (e.g. shader/texture/LOD caches), if
     *     available
     */
    default Optional<Path> gameDirectory() {
        return Optional.empty();
    }

    /**
     * Captures the final 4x4 column-major level projection matrix for the current frame.
     *
     * @param columnMajor16 16-element column-major projection matrix
     */
    default void onLevelProjectionCaptured(float[] columnMajor16) {}

    /**
     * @return right-hand F3 debug overlay lines to append
     */
    default List<String> buildDebugOverlayLines() {
        return List.of();
    }
}
