package dev.voxelc.core.streaming;

/**
 * Zero-allocation exponentially smoothed camera velocity predictor for high-speed elytra flight
 * look-ahead prioritization ({@code FR-4}).
 */
public final class VelocityPredictor {

    /**
     * Maximum clamped flight speed in blocks/sec (covers rocket elytra, spectator scroll, and
     * flight mods).
     */
    public static final double MAX_TRACKED_SPEED_BLOCKS_PER_SEC = 320.0;

    /** Default look-ahead horizon in seconds when predicting forward flight anchor. */
    public static final double DEFAULT_LOOK_AHEAD_SECONDS = 0.75;

    /**
     * Horizon RAM corridor look-ahead horizon in seconds (capped by user-configured look-ahead
     * chunks).
     */
    public static final double HORIZON_PREFETCH_LOOK_AHEAD_SECONDS = 1.5;

    /** Minimum horizontal flight speed (blocks/sec) before directional look-ahead engages. */
    public static final double MIN_LOOK_AHEAD_SPEED_BLOCKS_PER_SEC = 4.0;

    /** Exponential smoothing factor for steady acceleration/cruise updates. */
    private static final double EMA_ALPHA = 0.25;

    /**
     * Faster damping factor on sharp turns or hard braking to prevent stale-direction overshoot.
     */
    private static final double DAMPED_TURN_BRAKE_ALPHA = 0.60;

    /** Teleport displacement threshold (blocks) that resets velocity history cleanly. */
    private static final double TELEPORT_RESET_BLOCKS = 64.0;

    private boolean initialized;
    private double lastX;
    private double lastY;
    private double lastZ;
    private double velX;
    private double velY;
    private double velZ;
    private double speed;
    private double dirX;
    private double dirY;
    private double dirZ;

    /** Updates camera position and frame delta time (in seconds). */
    public void update(double camX, double camY, double camZ, double dtSeconds) {
        if (!initialized) {
            initialized = true;
            lastX = camX;
            lastY = camY;
            lastZ = camZ;
            zeroVelocity();
            return;
        }
        double dx = camX - lastX;
        double dy = camY - lastY;
        double dz = camZ - lastZ;
        lastX = camX;
        lastY = camY;
        lastZ = camZ;

        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq >= TELEPORT_RESET_BLOCKS * TELEPORT_RESET_BLOCKS
                || dtSeconds <= 1e-5
                || dtSeconds > 1.0) {
            zeroVelocity();
            return;
        }

        double invDt = 1.0 / dtSeconds;
        double instVx = dx * invDt;
        double instVy = dy * invDt;
        double instVz = dz * invDt;
        double instSpeed = Math.sqrt(instVx * instVx + instVy * instVy + instVz * instVz);
        if (instSpeed > MAX_TRACKED_SPEED_BLOCKS_PER_SEC) {
            double scale = MAX_TRACKED_SPEED_BLOCKS_PER_SEC / instSpeed;
            instVx *= scale;
            instVy *= scale;
            instVz *= scale;
            instSpeed = MAX_TRACKED_SPEED_BLOCKS_PER_SEC;
        }

        double alpha = EMA_ALPHA;
        double prevHorizSpeed = Math.hypot(velX, velZ);
        if (speed > MIN_LOOK_AHEAD_SPEED_BLOCKS_PER_SEC && instSpeed < speed * 0.5) {
            alpha = DAMPED_TURN_BRAKE_ALPHA;
        } else if (prevHorizSpeed > MIN_LOOK_AHEAD_SPEED_BLOCKS_PER_SEC) {
            double instHorizSpeed = Math.hypot(instVx, instVz);
            if (instHorizSpeed > 1.0) {
                double horizDot =
                        (velX * instVx + velZ * instVz) / (prevHorizSpeed * instHorizSpeed);
                if (horizDot < 0.7) {
                    alpha = DAMPED_TURN_BRAKE_ALPHA;
                }
            }
        }

        velX += (instVx - velX) * alpha;
        velY += (instVy - velY) * alpha;
        velZ += (instVz - velZ) * alpha;
        speed = Math.sqrt(velX * velX + velY * velY + velZ * velZ);
        if (speed > 1e-3) {
            double invS = 1.0 / speed;
            dirX = velX * invS;
            dirY = velY * invS;
            dirZ = velZ * invS;
        } else {
            dirX = 0.0;
            dirY = 0.0;
            dirZ = 0.0;
        }
    }

    /** Resets predictor history on world/dimension switch. */
    public void reset() {
        initialized = false;
        zeroVelocity();
    }

    public double velocityX() {
        return velX;
    }

    public double velocityY() {
        return velY;
    }

    public double velocityZ() {
        return velZ;
    }

    public double speedBlocksPerSec() {
        return speed;
    }

    public double dirX() {
        return dirX;
    }

    public double dirY() {
        return dirY;
    }

    public double dirZ() {
        return dirZ;
    }

    /** Horizontal XZ flight speed in blocks/sec. */
    public double horizontalSpeedBlocksPerSec() {
        return Math.hypot(velX, velZ);
    }

    /** Normalized horizontal X flight direction ({@code 0.0} when horizontally stationary). */
    public double horizontalDirX() {
        double hs = Math.hypot(velX, velZ);
        return hs > 1e-3 ? velX / hs : 0.0;
    }

    /** Normalized horizontal Z flight direction ({@code 0.0} when horizontally stationary). */
    public double horizontalDirZ() {
        double hs = Math.hypot(velX, velZ);
        return hs > 1e-3 ? velZ / hs : 0.0;
    }

    /**
     * Computes damped forward look-ahead distance in blocks, capped strictly at {@code
     * maxLookAheadChunks * 16} (returns {@code 0.0} when disabled or stationary).
     */
    public double lookAheadBlocks(int maxLookAheadChunks) {
        if (maxLookAheadChunks <= 0) {
            return 0.0;
        }
        double hs = horizontalSpeedBlocksPerSec();
        if (hs < MIN_LOOK_AHEAD_SPEED_BLOCKS_PER_SEC) {
            return 0.0;
        }
        return Math.min(maxLookAheadChunks * 16.0, hs * HORIZON_PREFETCH_LOOK_AHEAD_SECONDS);
    }

    /** Predicted world X coordinate {@code lookAheadSeconds} ahead along current flight vector. */
    public double predictedX(double camX, double lookAheadSeconds) {
        return camX + velX * Math.max(0.0, lookAheadSeconds);
    }

    /** Predicted world Y coordinate {@code lookAheadSeconds} ahead along current flight vector. */
    public double predictedY(double camY, double lookAheadSeconds) {
        return camY + velY * Math.max(0.0, lookAheadSeconds);
    }

    /** Predicted world Z coordinate {@code lookAheadSeconds} ahead along current flight vector. */
    public double predictedZ(double camZ, double lookAheadSeconds) {
        return camZ + velZ * Math.max(0.0, lookAheadSeconds);
    }

    private void zeroVelocity() {
        velX = 0.0;
        velY = 0.0;
        velZ = 0.0;
        speed = 0.0;
        dirX = 0.0;
        dirY = 0.0;
        dirZ = 0.0;
    }
}
