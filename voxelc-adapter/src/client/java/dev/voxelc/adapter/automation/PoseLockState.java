package dev.voxelc.adapter.automation;

import java.util.Objects;

/**
 * Deterministic camera pose and animation-time lock suppressing view bobbing, FOV effect jitter,
 * {@code partialTick} residual interpolation, mouse camera deltas, and cloud/animation time drift.
 */
public final class PoseLockState {

    /**
     * Target deterministic camera pose and optional environment overrides.
     *
     * @param x                    world X coordinate
     * @param y                    world Y coordinate
     * @param z                    world Z coordinate
     * @param yaw                  camera Y rotation in degrees
     * @param pitch                camera X rotation in degrees
     * @param fov                  optional FOV override (nullable)
     * @param cameraType           optional camera perspective ({@code FIRST_PERSON}, etc., nullable)
     * @param timeOfDay            optional world time lock (nullable)
     * @param weather              optional weather lock ({@code clear}, {@code rain}, {@code thunder}, nullable)
     * @param tickFreeze           optional {@code /tick freeze} toggle (nullable)
     * @param frozenElapsedSeconds optional shader/cloud {@code elapsedSeconds} freeze value (nullable)
     */
    public record PoseSpec(
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            Integer fov,
            String cameraType,
            Long timeOfDay,
            String weather,
            Boolean tickFreeze,
            Float frozenElapsedSeconds
    ) {
        /** Convenience factory for simple position/angle pose locks with default noon/clear freeze. */
        public static PoseSpec simple(double x, double y, double z, float yaw, float pitch) {
            return new PoseSpec(x, y, z, yaw, pitch, 70, "FIRST_PERSON", 6_000L, "clear", true, 0.0f);
        }
    }

    private volatile boolean locked;
    private volatile PoseSpec activePose;
    private volatile float frozenElapsedSeconds;

    /**
     * Engages deterministic pose lock with {@code pose}.
     *
     * @param pose                   target pose specification
     * @param fallbackElapsedSeconds fallback elapsed seconds if {@code pose.frozenElapsedSeconds()} is null
     */
    public void lock(PoseSpec pose, float fallbackElapsedSeconds) {
        Objects.requireNonNull(pose, "pose");
        this.activePose = pose;
        this.frozenElapsedSeconds = pose.frozenElapsedSeconds() != null
                ? pose.frozenElapsedSeconds()
                : fallbackElapsedSeconds;
        this.locked = true;
    }

    /** Releases the active pose lock. */
    public void unlock() {
        this.locked = false;
        this.activePose = null;
    }

    /** @return {@code true} when deterministic Pose Lock is currently engaged. */
    public boolean isLocked() {
        return locked;
    }

    /** @return currently locked {@link PoseSpec}, or {@code null} when unlocked. */
    public PoseSpec activePose() {
        return activePose;
    }

    /**
     * Returns the frozen shader/cloud {@code elapsedSeconds} while locked, or {@code liveElapsedSeconds}
     * when unlocked (zero allocation on hot path).
     *
     * @param liveElapsedSeconds live monotonic shader elapsed time in seconds
     * @return effective elapsed time in seconds
     */
    public float resolveElapsedSeconds(float liveElapsedSeconds) {
        return locked ? frozenElapsedSeconds : liveElapsedSeconds;
    }
}
