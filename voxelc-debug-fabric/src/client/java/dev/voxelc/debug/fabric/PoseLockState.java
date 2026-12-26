package dev.voxelc.debug.fabric;

import java.util.List;
import java.util.Objects;

/**
 * Deterministic camera pose and animation-time lock suppressing view bobbing, FOV effect jitter,
 * {@code partialTick} residual interpolation, mouse camera deltas, and cloud/animation time drift.
 */
public final class PoseLockState {

    /**
     * Target deterministic camera pose and optional environment overrides.
     *
     * @param x world X coordinate
     * @param y world Y coordinate
     * @param z world Z coordinate
     * @param yaw camera Y rotation in degrees
     * @param pitch camera X rotation in degrees
     * @param fov optional FOV override (nullable)
     * @param cameraType optional camera perspective ({@code FIRST_PERSON}, etc., nullable)
     * @param timeOfDay optional world time lock (nullable)
     * @param weather optional weather lock ({@code clear}, {@code rain}, {@code thunder}, nullable)
     * @param tickFreeze optional {@code /tick freeze} toggle (nullable)
     * @param frozenElapsedSeconds optional shader/cloud {@code elapsedSeconds} freeze value
     *     (nullable)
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
            Float frozenElapsedSeconds,
            String dimension,
            String biome,
            String immersion,
            List<String> statusEffects,
            Float zoomFactor,
            Float fovModifier) {
        /** Normalizes {@code statusEffects} to an immutable list. */
        public PoseSpec {
            statusEffects = statusEffects != null ? List.copyOf(statusEffects) : List.of();
        }

        /**
         * Backwards-compatible 16-arg constructor without explicit sprint/custom {@code
         * fovModifier}.
         */
        public PoseSpec(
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
                Float frozenElapsedSeconds,
                String dimension,
                String biome,
                String immersion,
                List<String> statusEffects,
                Float zoomFactor) {
            this(
                    x,
                    y,
                    z,
                    yaw,
                    pitch,
                    fov,
                    cameraType,
                    timeOfDay,
                    weather,
                    tickFreeze,
                    frozenElapsedSeconds,
                    dimension,
                    biome,
                    immersion,
                    statusEffects,
                    zoomFactor,
                    null);
        }

        /** Backwards-compatible 15-arg constructor without optical {@code zoomFactor}. */
        public PoseSpec(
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
                Float frozenElapsedSeconds,
                String dimension,
                String biome,
                String immersion,
                List<String> statusEffects) {
            this(
                    x,
                    y,
                    z,
                    yaw,
                    pitch,
                    fov,
                    cameraType,
                    timeOfDay,
                    weather,
                    tickFreeze,
                    frozenElapsedSeconds,
                    dimension,
                    biome,
                    immersion,
                    statusEffects,
                    null);
        }

        /**
         * Backwards-compatible 11-arg constructor without dimension/biome/immersion/effect/zoom
         * overrides.
         */
        public PoseSpec(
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
                Float frozenElapsedSeconds) {
            this(
                    x,
                    y,
                    z,
                    yaw,
                    pitch,
                    fov,
                    cameraType,
                    timeOfDay,
                    weather,
                    tickFreeze,
                    frozenElapsedSeconds,
                    null,
                    null,
                    null,
                    List.of(),
                    null);
        }

        /**
         * Convenience factory for simple position/angle pose locks with default noon/clear freeze.
         */
        public static PoseSpec simple(double x, double y, double z, float yaw, float pitch) {
            return new PoseSpec(
                    x, y, z, yaw, pitch, 70, "FIRST_PERSON", 6_000L, "clear", true, 0.0f);
        }

        /**
         * Returns the effective Minecraft {@code Camera#fovModifier} in {@code [0.05, 1.0]}
         * matching optical zoom ({@code zoomFactor = 10 -> 0.1f}, identical to vanilla spyglass
         * scoping).
         */
        public float effectiveFovModifier() {
            if (zoomFactor != null && Float.isFinite(zoomFactor) && zoomFactor > 1.0f) {
                float clamped = Math.clamp(zoomFactor, 1.0f, 20.0f);
                return 1.0f / clamped;
            }
            if (fovModifier != null && Float.isFinite(fovModifier) && fovModifier > 0.0f) {
                return Math.clamp(fovModifier, 0.05f, 2.0f);
            }
            return 1.0f;
        }

        /**
         * @return {@code true} when this pose specifies underwater fluid immersion.
         */
        public boolean isUnderwaterImmersion() {
            return immersion != null && "water".equalsIgnoreCase(immersion.trim());
        }
    }

    private volatile boolean locked;
    private volatile PoseSpec activePose;
    private volatile float frozenElapsedSeconds;
    private volatile PoseSpec motionBasePose;
    private volatile float motionYawStep, motionPitchStep, motionDx, motionDy, motionDz;
    private volatile int motionTotalFrames, motionCursor;
    private volatile boolean motionActive;

    /**
     * Engages deterministic pose lock with {@code pose}.
     *
     * @param pose target pose specification
     * @param fallbackElapsedSeconds fallback elapsed seconds if {@code pose.frozenElapsedSeconds()}
     *     is null
     */
    public void lock(PoseSpec pose, float fallbackElapsedSeconds) {
        Objects.requireNonNull(pose, "pose");
        this.activePose = pose;
        this.frozenElapsedSeconds =
                pose.frozenElapsedSeconds() != null
                        ? pose.frozenElapsedSeconds()
                        : fallbackElapsedSeconds;
        this.locked = true;
    }

    /** Releases the active pose lock and stops any active per-frame motion sweep. */
    public void unlock() {
        this.motionActive = false;
        this.motionBasePose = null;
        this.locked = false;
        this.activePose = null;
    }

    /** Starts a deterministic per-render-frame motion program anchored at {@code basePose}. */
    public synchronized void startMotion(
            PoseSpec basePose,
            float yawDegPerFrame,
            float pitchDegPerFrame,
            float dx,
            float dy,
            float dz,
            int totalFrames) {
        Objects.requireNonNull(basePose, "basePose");
        this.motionBasePose = basePose;
        this.motionYawStep = yawDegPerFrame;
        this.motionPitchStep = pitchDegPerFrame;
        this.motionDx = dx;
        this.motionDy = dy;
        this.motionDz = dz;
        this.motionTotalFrames = Math.max(1, totalFrames);
        this.motionCursor = 0;
        this.motionActive = true;
        this.activePose = basePose;
        this.frozenElapsedSeconds = 0.0f;
        this.locked = true;
    }

    /**
     * @return {@code true} while per-render-frame probe motion stepping is active.
     */
    public boolean isMotionActive() {
        return motionActive;
    }

    /**
     * @return current 0-based frame cursor of the active motion program.
     */
    public int motionFrameCursor() {
        return motionCursor;
    }

    /**
     * Advances the active motion program by one render frame and updates deterministic elapsed
     * time.
     */
    public synchronized PoseSpec stepRenderFrame() {
        if (!motionActive || motionBasePose == null) {
            return activePose;
        }
        int k = Math.min(motionCursor, motionTotalFrames - 1);
        motionCursor++;
        PoseSpec b = motionBasePose;
        float pitch = Math.max(-90.0f, Math.min(90.0f, b.pitch() + k * motionPitchStep));
        PoseSpec stepped =
                new PoseSpec(
                        b.x() + k * motionDx,
                        b.y() + k * motionDy,
                        b.z() + k * motionDz,
                        b.yaw() + k * motionYawStep,
                        pitch,
                        b.fov(),
                        b.cameraType(),
                        b.timeOfDay(),
                        b.weather(),
                        b.tickFreeze(),
                        k / 60.0f,
                        b.dimension(),
                        b.biome(),
                        b.immersion(),
                        b.statusEffects(),
                        b.zoomFactor(),
                        b.fovModifier());
        this.activePose = stepped;
        this.frozenElapsedSeconds = k / 60.0f;
        return stepped;
    }

    /**
     * Ends per-render-frame motion stepping and restores {@code activePose} to {@code
     * motionBasePose}.
     */
    public synchronized void stopMotion() {
        this.motionActive = false;
        if (this.motionBasePose != null) {
            this.activePose = this.motionBasePose;
            this.frozenElapsedSeconds =
                    this.motionBasePose.frozenElapsedSeconds() != null
                            ? this.motionBasePose.frozenElapsedSeconds()
                            : 0.0f;
            this.motionBasePose = null;
        }
    }

    /**
     * @return {@code true} when deterministic Pose Lock is currently engaged.
     */
    public boolean isLocked() {
        return locked;
    }

    /**
     * @return effective {@code Camera#fovModifier} for the active locked pose ({@code 1.0f} when
     *     unlocked).
     */
    public float activeFovModifier() {
        PoseSpec p = activePose;
        return (locked && p != null) ? p.effectiveFovModifier() : 1.0f;
    }

    /**
     * @return {@code true} when Pose Lock is engaged with underwater fluid immersion.
     */
    public boolean isUnderwaterLocked() {
        PoseSpec p = activePose;
        return locked && p != null && p.isUnderwaterImmersion();
    }

    /**
     * @return currently locked {@link PoseSpec}, or {@code null} when unlocked.
     */
    public PoseSpec activePose() {
        return activePose;
    }

    /**
     * Returns the frozen shader/cloud {@code elapsedSeconds} while locked, or {@code
     * liveElapsedSeconds} when unlocked (zero allocation on hot path).
     *
     * @param liveElapsedSeconds live monotonic shader elapsed time in seconds
     * @return effective elapsed time in seconds
     */
    public float resolveElapsedSeconds(float liveElapsedSeconds) {
        return locked ? frozenElapsedSeconds : liveElapsedSeconds;
    }
}
