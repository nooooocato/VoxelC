package dev.voxelc.debug.fabric;

import java.util.Objects;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;

/**
 * Pure-Java idle FPS throttle state machine for warm background automation clients.
 *
 * <p>Drops Minecraft's in-memory framerate cap to {@value #DEFAULT_IDLE_FPS} FPS after {@value
 * #DEFAULT_IDLE_DELAY_SECONDS} seconds of HTTP/action/world-load inactivity so an idle warm client
 * stops burning GPU/CPU cycles while remaining 0-ms ready to resume uncapped ({@value
 * #ACTIVE_UNLIMITED_FPS} FPS) on the next incoming request or active workload.
 */
public final class IdleFpsThrottle {

    /** Default inactivity window before entering idle FPS cap (10 seconds). */
    public static final int DEFAULT_IDLE_DELAY_SECONDS = 10;

    /** Maximum configurable inactivity delay before throttling (24 hours). */
    public static final int MAX_IDLE_DELAY_SECONDS = 86_400;

    /** Default idle FPS cap (legal Minecraft {@code Options.framerateLimit()} minimum: 10 FPS). */
    public static final int DEFAULT_IDLE_FPS = 10;

    /** Minimum legal Minecraft {@code Options.framerateLimit()} step. */
    public static final int MIN_IDLE_FPS = 10;

    /** Maximum configurable idle FPS cap. */
    public static final int MAX_IDLE_FPS = 60;

    /** Default active framerate cap for debug/VVL automation runs ({@code 120} FPS). */
    public static final int DEFAULT_ACTIVE_FPS = 120;

    /**
     * Uncapped framerate constant matching {@code
     * net.minecraft.client.Options.UNLIMITED_FRAMERATE_CUTOFF}.
     */
    public static final int ACTIVE_UNLIMITED_FPS = 260;

    private final Object lock = new Object();
    private final boolean enabled;
    private final long idleDelayMs;
    private final int idleFps;
    private final int activeFps;
    private final LongSupplier clockMs;
    private final IntConsumer onFpsTargetChanged;

    private volatile long lastActivityMs;
    private volatile boolean throttled;

    public IdleFpsThrottle(
            boolean enabled,
            long idleDelayMs,
            int idleFps,
            int activeFps,
            LongSupplier clockMs,
            IntConsumer onFpsTargetChanged) {
        this.enabled = enabled && idleDelayMs > 0L;
        this.idleDelayMs = Math.max(0L, idleDelayMs);
        this.idleFps = normalizeIdleFps(idleFps);
        this.activeFps = Math.max(this.idleFps, activeFps);
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.onFpsTargetChanged = Objects.requireNonNull(onFpsTargetChanged, "onFpsTargetChanged");
        this.lastActivityMs = clockMs.getAsLong();
    }

    /** Creates an {@link IdleFpsThrottle} configured from {@link AutomationBootConfig}. */
    public static IdleFpsThrottle fromBootConfig(
            AutomationBootConfig cfg, IntConsumer onFpsTargetChanged) {
        return fromBootConfig(cfg, () -> System.nanoTime() / 1_000_000L, onFpsTargetChanged);
    }

    static IdleFpsThrottle fromBootConfig(
            AutomationBootConfig cfg, LongSupplier clockMs, IntConsumer onFpsTargetChanged) {
        Objects.requireNonNull(cfg, "cfg");
        long delayMs = cfg.isIdleThrottleEnabled() ? cfg.idleThrottleSeconds() * 1_000L : 0L;
        return new IdleFpsThrottle(
                cfg.isIdleThrottleEnabled(),
                delayMs,
                cfg.idleThrottleFps(),
                cfg.activeFpsTarget(),
                clockMs,
                onFpsTargetChanged);
    }

    /**
     * Clamps {@code raw} to {@code [10, 60]} and rounds to the nearest 10-FPS multiple accepted by
     * Minecraft's {@code Options.framerateLimit()} discrete slider.
     */
    public static int normalizeIdleFps(int raw) {
        int clamped = Math.clamp(raw, MIN_IDLE_FPS, MAX_IDLE_FPS);
        int rounded = ((clamped + 5) / 10) * 10;
        return Math.clamp(rounded, MIN_IDLE_FPS, MAX_IDLE_FPS);
    }

    /**
     * @return {@code true} when idle throttling is armed.
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * @return {@code true} while the framerate cap is currently lowered to {@link #idleFps()}.
     */
    public boolean isThrottled() {
        return throttled;
    }

    /**
     * @return normalized idle FPS cap.
     */
    public int idleFps() {
        return idleFps;
    }

    /**
     * @return active uncapped FPS target restored upon wakeup.
     */
    public int activeFps() {
        return activeFps;
    }

    /**
     * @return idle delay threshold in milliseconds ({@code 0} when disabled).
     */
    public long idleDelayMs() {
        return idleDelayMs;
    }

    /**
     * @return non-negative elapsed milliseconds since last recorded activity.
     */
    public long idleElapsedMs() {
        return Math.max(0L, clockMs.getAsLong() - lastActivityMs);
    }

    /**
     * @return currently effective framerate target ({@link #idleFps()} if throttled, else {@link
     *     #activeFps()}).
     */
    public int currentTargetFps() {
        return throttled ? idleFps : activeFps;
    }

    /**
     * Records automation/HTTP activity and immediately wakes the client to {@link #activeFps()} if
     * currently throttled.
     *
     * @return {@code true} if this call transitioned from throttled back to active
     */
    public boolean touchActivity() {
        synchronized (lock) {
            lastActivityMs = clockMs.getAsLong();
            if (!throttled) {
                return false;
            }
            throttled = false;
            onFpsTargetChanged.accept(activeFps);
            return true;
        }
    }

    /**
     * Advances idle evaluation on each client tick.
     *
     * @param canThrottle {@code true} only when the client is settled and idle (world loaded, zero
     *     in-flight actions/motions/chunk uploads/shader reloads)
     * @return {@code true} if this tick transitioned from active into idle throttle
     */
    public boolean evaluateTick(boolean canThrottle) {
        if (!enabled) {
            return false;
        }
        synchronized (lock) {
            long now = clockMs.getAsLong();
            if (!canThrottle) {
                lastActivityMs = now;
                if (throttled) {
                    throttled = false;
                    onFpsTargetChanged.accept(activeFps);
                }
                return false;
            }
            if (throttled) {
                return false;
            }
            if ((now - lastActivityMs) >= idleDelayMs) {
                throttled = true;
                onFpsTargetChanged.accept(idleFps);
                return true;
            }
            return false;
        }
    }

    /** Clears throttled state during teardown without invoking the FPS callback. */
    public void reset() {
        synchronized (lock) {
            throttled = false;
            lastActivityMs = clockMs.getAsLong();
        }
    }
}
