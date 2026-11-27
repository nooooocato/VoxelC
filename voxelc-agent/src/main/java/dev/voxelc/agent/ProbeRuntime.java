package dev.voxelc.agent;

import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.TelemetrySink;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Runtime target invoked by bytecode probes injected via {@link VoxelCBytecodeProbeTransformer}.
 */
public final class ProbeRuntime {

    private static final ConcurrentHashMap<String, ProbeStats> STATS = new ConcurrentHashMap<>();

    private ProbeRuntime() {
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
        ProbeStats stats = STATS.computeIfAbsent(probeId, _ -> new ProbeStats());
        stats.invocations.increment();
        stats.totalNanos.add(elapsed);

        TelemetrySink sink = DiagnosticsSpi.telemetrySink();
        if (sink.isEnabled()) {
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
