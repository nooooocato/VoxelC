package dev.voxelc.debug.core.control;

/**
 * Pure-Java thread-safe kinematics and bounds state machine for the Dev-Only Detached Inspection
 * FreeCam ({@code FR-2}, {@code 0 B} in release {@code voxelc.jar}).
 */
public final class InspectionFreeCamState {

    /** Minimum FreeCam flight speed ({@code blocks/s}). */
    public static final double MIN_SPEED_BLOCKS_PER_SEC = 1.0;

    /** Maximum FreeCam flight speed ({@code blocks/s}). */
    public static final double MAX_SPEED_BLOCKS_PER_SEC = 512.0;

    /** Default FreeCam flight speed ({@code blocks/s}). */
    public static final double DEFAULT_SPEED_BLOCKS_PER_SEC = 24.0;

    /** Multiplicative speed step per scroll-wheel notch. */
    public static final double SCROLL_SPEED_FACTOR = 1.25;

    /** Maximum absolute pitch angle preventing gimbal flip. */
    public static final float MAX_PITCH_DEG = 89.9f;

    private volatile boolean active;
    private double anchorX;
    private double anchorY;
    private double anchorZ;
    private double spawnEyeX;
    private double spawnEyeY;
    private double spawnEyeZ;
    private double x;
    private double y;
    private double z;
    private float yaw;
    private float pitch;
    private double speed = DEFAULT_SPEED_BLOCKS_PER_SEC;

    /** Returns {@code true} when detached Inspection FreeCam is active. */
    public boolean isActive() {
        return active;
    }

    public synchronized double anchorX() {
        return anchorX;
    }

    public synchronized double anchorY() {
        return anchorY;
    }

    public synchronized double anchorZ() {
        return anchorZ;
    }

    public synchronized double x() {
        return x;
    }

    public synchronized double y() {
        return y;
    }

    public synchronized double z() {
        return z;
    }

    public synchronized float yaw() {
        return yaw;
    }

    public synchronized float pitch() {
        return pitch;
    }

    public synchronized double speed() {
        return speed;
    }

    /**
     * Enables FreeCam, anchoring the player entity at {@code (anchorX, anchorY, anchorZ)} and
     * placing the detached camera at {@code (eyeX, eyeY, eyeZ, yaw, pitch)}.
     */
    public synchronized void enable(
            double anchorX,
            double anchorY,
            double anchorZ,
            double eyeX,
            double eyeY,
            double eyeZ,
            float yaw,
            float pitch) {
        requireFinite("anchorX", anchorX);
        requireFinite("anchorY", anchorY);
        requireFinite("anchorZ", anchorZ);
        requireFinite("eyeX", eyeX);
        requireFinite("eyeY", eyeY);
        requireFinite("eyeZ", eyeZ);
        this.anchorX = anchorX;
        this.anchorY = anchorY;
        this.anchorZ = anchorZ;
        this.spawnEyeX = eyeX;
        this.spawnEyeY = eyeY;
        this.spawnEyeZ = eyeZ;
        this.x = eyeX;
        this.y = eyeY;
        this.z = eyeZ;
        this.yaw = normalizeYaw(yaw);
        this.pitch = clampPitch(pitch);
        this.active = true;
    }

    /** Disables detached FreeCam cleanly. */
    public synchronized void disable() {
        this.active = false;
    }

    /** Returns the detached camera to the player anchor eye origin without disabling FreeCam. */
    public synchronized void returnToOrigin() {
        this.x = spawnEyeX;
        this.y = spawnEyeY;
        this.z = spawnEyeZ;
    }

    /** Teleports the detached FreeCam pose (validates finite coordinates and clamps pitch). */
    public synchronized void setPose(double x, double y, double z, float yaw, float pitch) {
        requireFinite("x", x);
        requireFinite("y", y);
        requireFinite("z", z);
        if (!Float.isFinite(yaw) || !Float.isFinite(pitch)) {
            throw new IllegalArgumentException("yaw and pitch must be finite");
        }
        this.x = x;
        this.y = y;
        this.z = z;
        this.yaw = normalizeYaw(yaw);
        this.pitch = clampPitch(pitch);
    }

    /** Updates FreeCam flight speed in {@code blocks/s}, clamped to {@code [1.0, 512.0]}. */
    public synchronized void setSpeed(double speedBlocksPerSec) {
        requireFinite("speed", speedBlocksPerSec);
        this.speed =
                Math.clamp(speedBlocksPerSec, MIN_SPEED_BLOCKS_PER_SEC, MAX_SPEED_BLOCKS_PER_SEC);
    }

    /** Adjusts FreeCam flight speed multiplicatively from mouse wheel scroll delta. */
    public synchronized double adjustSpeedByScroll(double scrollDeltaY) {
        if (!Double.isFinite(scrollDeltaY) || scrollDeltaY == 0.0) {
            return speed;
        }
        double factor = Math.pow(SCROLL_SPEED_FACTOR, Math.clamp(scrollDeltaY, -10.0, 10.0));
        this.speed =
                Math.clamp(this.speed * factor, MIN_SPEED_BLOCKS_PER_SEC, MAX_SPEED_BLOCKS_PER_SEC);
        return this.speed;
    }

    /** Applies mouse look deltas in degrees, clamping pitch strictly to {@code [-89.9, 89.9]}. */
    public synchronized void applyLookDelta(float dYawDeg, float dPitchDeg) {
        if (!active || !Float.isFinite(dYawDeg) || !Float.isFinite(dPitchDeg)) {
            return;
        }
        this.yaw = normalizeYaw(this.yaw + dYawDeg);
        this.pitch = clampPitch(this.pitch + dPitchDeg);
    }

    /**
     * Steps FreeCam translation for {@code dtSeconds} using unitless inputs: {@code forward > 0} =
     * W (along view direction), {@code strafe > 0} = D (camera right), {@code vertical > 0} = Space
     * (world +Y).
     */
    public synchronized void stepMovement(
            float forward, float strafe, float vertical, double dtSeconds) {
        if (!active || !Double.isFinite(dtSeconds) || dtSeconds <= 0.0) {
            return;
        }
        if (forward == 0.0f && strafe == 0.0f && vertical == 0.0f) {
            return;
        }
        double yawRad = Math.toRadians(this.yaw);
        double pitchRad = Math.toRadians(this.pitch);
        double cosPitch = Math.cos(pitchRad);

        // Minecraft camera forward vector: (-sin(yaw)*cos(pitch), -sin(pitch), cos(yaw)*cos(pitch))
        double fwdX = -Math.sin(yawRad) * cosPitch;
        double fwdY = -Math.sin(pitchRad);
        double fwdZ = Math.cos(yawRad) * cosPitch;

        // Camera right vector perpendicular to forward in XZ plane: (-cos(yaw), 0, -sin(yaw))
        double rightX = -Math.cos(yawRad);
        double rightZ = -Math.sin(yawRad);

        double dx = fwdX * forward + rightX * strafe;
        double dy = fwdY * forward + vertical;
        double dz = fwdZ * forward + rightZ * strafe;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len > 1e-6) {
            double step = (this.speed * dtSeconds) / len;
            this.x += dx * step;
            this.y += dy * step;
            this.z += dz * step;
        }
    }

    private static void requireFinite(String name, double val) {
        if (!Double.isFinite(val)) {
            throw new IllegalArgumentException(name + " must be finite, got " + val);
        }
    }

    private static float clampPitch(float pitch) {
        return Float.isFinite(pitch) ? Math.clamp(pitch, -MAX_PITCH_DEG, MAX_PITCH_DEG) : 0.0f;
    }

    private static float normalizeYaw(float yaw) {
        if (!Float.isFinite(yaw)) {
            return 0.0f;
        }
        float wrapped = yaw % 360.0f;
        if (wrapped >= 180.0f) {
            wrapped -= 360.0f;
        } else if (wrapped < -180.0f) {
            wrapped += 360.0f;
        }
        return wrapped;
    }
}
