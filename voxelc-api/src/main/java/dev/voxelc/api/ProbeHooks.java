package dev.voxelc.api;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lightweight bytecode-probe runtime hooks hosted in {@code voxelc-api} so instrumented
 * {@code voxelc-core} and {@code voxelc-adapter} classes inside Fabric's {@code KnotClassLoader}
 * never need to resolve {@code voxelc-agent} classes directly.
 */
public final class ProbeHooks {

    private static final ConcurrentHashMap<String, ProbeStats> STATS = new ConcurrentHashMap<>();

    private ProbeHooks() {
    }

    /**
     * Probe entry hook capturing the start timestamp in nanoseconds.
     *
     * @param probeId logical probe identifier ({@code ClassName#methodName})
     * @return monotonic start timestamp in nanoseconds
     */
    public static long onMethodEnter(String probeId) {
        return System.nanoTime();
    }

    /**
     * Probe exit hook recording elapsed duration and invocation count into the active {@link TelemetrySink}.
     *
     * @param probeId    logical probe identifier
     * @param startNanos timestamp returned by {@link #onMethodEnter(String)}
     */
    public static void onMethodExit(String probeId, long startNanos) {
        long elapsed = Math.max(0L, System.nanoTime() - startNanos);
        ProbeStats stats = STATS.get(probeId);
        if (stats == null) {
            stats = STATS.computeIfAbsent(probeId, _ -> new ProbeStats());
        }
        stats.invocations.increment();
        stats.totalNanos.add(elapsed);

        TelemetrySink sink = DiagnosticsSpi.telemetrySink();
        if (sink != TelemetrySink.NO_OP && sink.isEnabled()) {
            sink.recordSpan(probeId, elapsed);
            sink.recordCounter(probeId, 1L);
        }
    }

    /**
     * Returns total recorded invocations for a given probe identifier.
     *
     * @param probeId probe identifier
     * @return invocation count
     */
    public static long invocationCount(String probeId) {
        ProbeStats stats = STATS.get(probeId);
        return stats == null ? 0L : stats.invocations.sum();
    }

    /**
     * Returns cumulative recorded nanoseconds for a given probe identifier.
     *
     * @param probeId probe identifier
     * @return cumulative nanoseconds
     */
    public static long totalNanos(String probeId) {
        ProbeStats stats = STATS.get(probeId);
        return stats == null ? 0L : stats.totalNanos.sum();
    }

    /**
     * Clears all accumulated probe counters.
     */
    public static void reset() {
        STATS.clear();
    }

    private static final class ProbeStats {
        private final LongAdder invocations = new LongAdder();
        private final LongAdder totalNanos = new LongAdder();
    }
}
