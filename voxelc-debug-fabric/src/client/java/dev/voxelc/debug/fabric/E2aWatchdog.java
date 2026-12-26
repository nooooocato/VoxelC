package dev.voxelc.debug.fabric;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;

/**
 * In-client E2A anti-zombie watchdog armed strictly when {@code -Dvoxelc.e2a.nonce} is set.
 * Enforces hard TTL, HTTP idle timeout, and parent-launcher liveness with graceful stop + {@code
 * Runtime.halt(2)}.
 */
public final class E2aWatchdog implements AutoCloseable {

    public static final long MAX_PROCESS_START_SKEW_MS = 5_000L;
    public static final int DEFAULT_TTL_SECONDS = 600;
    public static final int DEFAULT_IDLE_SECONDS = 120;
    public static final long DEFAULT_HALT_GRACE_MS = 10_000L;

    private final boolean armed;
    private final long ttlMs, idleMs, haltGraceMs, startMs;
    private final LongSupplier clockMs;
    private final BooleanSupplier parentAlive;
    private final Runnable gracefulStop;
    private final IntConsumer forceHalt;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile long lastActivityMs;
    private volatile long shutdownInitiatedMs = -1L;
    private Thread monitorThread;

    /** Creates an E2A watchdog configured from {@link AutomationBootConfig}. */
    public static E2aWatchdog fromBootConfig(AutomationBootConfig cfg, Runnable gracefulStop) {
        Objects.requireNonNull(cfg, "cfg");
        long parentPid = cfg.e2aParentPid();
        BooleanSupplier parentCheck =
                parentPid > 0L
                        ? () ->
                                ProcessHandle.of(parentPid)
                                        .map(ProcessHandle::isAlive)
                                        .orElse(false)
                        : () -> true;
        return new E2aWatchdog(
                cfg.e2aNonce(),
                Math.max(10, cfg.e2aTtlSeconds()) * 1_000L,
                Math.max(10, cfg.e2aIdleSeconds()) * 1_000L,
                DEFAULT_HALT_GRACE_MS,
                System::currentTimeMillis,
                parentCheck,
                gracefulStop,
                code -> Runtime.getRuntime().halt(code));
    }

    E2aWatchdog(
            String nonce,
            long ttlMs,
            long idleMs,
            long haltGraceMs,
            LongSupplier clockMs,
            BooleanSupplier parentAlive,
            Runnable gracefulStop,
            IntConsumer forceHalt) {
        this.armed = nonce != null && !nonce.isBlank();
        this.ttlMs = Math.max(1_000L, ttlMs);
        this.idleMs = Math.max(1_000L, idleMs);
        this.haltGraceMs = Math.max(100L, haltGraceMs);
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.parentAlive = Objects.requireNonNull(parentAlive, "parentAlive");
        this.gracefulStop = Objects.requireNonNull(gracefulStop, "gracefulStop");
        this.forceHalt = Objects.requireNonNull(forceHalt, "forceHalt");
        this.startMs = this.lastActivityMs = clockMs.getAsLong();
    }

    /**
     * @return {@code true} when {@code -Dvoxelc.e2a.nonce} armed this watchdog.
     */
    public boolean isArmed() {
        return armed;
    }

    /** Resets the idle timeout clock on HTTP/CLI activity. */
    public void touchActivity() {
        if (armed) {
            lastActivityMs = clockMs.getAsLong();
        }
    }

    /** Starts the background daemon polling thread when armed. */
    public synchronized void start() {
        if (!armed || closed.get() || monitorThread != null) {
            return;
        }
        monitorThread =
                Thread.ofPlatform()
                        .daemon(true)
                        .name("voxelc-e2a-watchdog")
                        .start(() -> {
                            while (!closed.get()) {
                                try {
                                    pollOnce();
                                    Thread.sleep(1_000L);
                                } catch (InterruptedException _) {
                                    Thread.currentThread().interrupt();
                                    return;
                                } catch (RuntimeException _) {
                                    // Keep armed watchdog alive across transient exceptions
                                }
                            }
                        });
    }

    void pollOnce() {
        if (!armed || closed.get()) {
            return;
        }
        long now = clockMs.getAsLong();
        if (shutdownInitiatedMs >= 0L) {
            if (now - shutdownInitiatedMs >= haltGraceMs) {
                forceHalt.accept(2);
            }
            return;
        }
        if ((now - startMs) >= ttlMs
                || (now - lastActivityMs) >= idleMs
                || !parentAlive.getAsBoolean()) {
            shutdownInitiatedMs = now;
            gracefulStop.run();
        }
    }

    /**
     * Verifies OS process start timestamp matches recorded {@code startedAtEpochMs} within ±5 s.
     */
    public static boolean matchesProcessStartInstant(long recordedEpochMs, long osStartEpochMs) {
        return recordedEpochMs > 0L
                && osStartEpochMs > 0L
                && Math.abs(osStartEpochMs - recordedEpochMs) <= MAX_PROCESS_START_SKEW_MS;
    }

    @Override
    public synchronized void close() {
        closed.set(true);
        if (monitorThread != null) {
            monitorThread.interrupt();
            monitorThread = null;
        }
    }
}
