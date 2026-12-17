package dev.voxelc.api;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lightweight bytecode-probe runtime hooks hosted in {@code voxelc-api} so instrumented
 * {@code voxelc-core} and {@code voxelc-adapter} classes inside Fabric's {@code KnotClassLoader}
 * never need to resolve {@code voxelc-agent} classes directly.
 */
public final class ProbeHooks {

    private static final ConcurrentHashMap<String, ProbeStats> STATS = new ConcurrentHashMap<>();
    private static final Object SLOT_LOCK = new Object();
    private static volatile ProbeStats[] SLOTS = new ProbeStats[64];
    private static int nextSlot;

    private ProbeHooks() {
    }

    /**
     * Registers (or retrieves) a stable dense integer slot for {@code probeId} at class-transform
     * time so instrumented methods avoid per-call {@link ConcurrentHashMap} lookups on the hot path.
     */
    public static int registerProbe(String probeId) {
        ProbeStats existing = STATS.get(probeId);
        if (existing != null) {
            return existing.slotId;
        }
        synchronized (SLOT_LOCK) {
            existing = STATS.get(probeId);
            if (existing != null) {
                return existing.slotId;
            }
            int id = nextSlot++;
            ProbeStats created = new ProbeStats(id, probeId);
            ProbeStats[] table = SLOTS;
            if (id >= table.length) {
                table = Arrays.copyOf(table, table.length << 1);
                SLOTS = table;
            }
            table[id] = created;
            STATS.put(probeId, created);
            return id;
        }
    }

    /**
     * Zero-lookup probe entry hook for slot-indexed bytecode instrumentation.
     */
    public static long onMethodEnter(int slotId) {
        return System.nanoTime();
    }

    /**
     * Zero-lookup probe exit hook indexed directly into the flat {@link ProbeStats} array.
     */
    public static void onMethodExit(int slotId, long startNanos) {
        long elapsed = Math.max(0L, System.nanoTime() - startNanos);
        ProbeStats[] table = SLOTS;
        ProbeStats stats = (slotId >= 0 && slotId < table.length) ? table[slotId] : null;
        if (stats != null) {
            stats.invocations.increment();
            stats.totalNanos.add(elapsed);
            TelemetrySink sink = DiagnosticsSpi.telemetrySink();
            if (sink != TelemetrySink.NO_OP && sink.isEnabled()) {
                sink.recordProbeExit(slotId, stats.probeId, elapsed);
            }
        }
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
            int id = registerProbe(probeId);
            stats = SLOTS[id];
        }
        stats.invocations.increment();
        stats.totalNanos.add(elapsed);

        TelemetrySink sink = DiagnosticsSpi.telemetrySink();
        if (sink != TelemetrySink.NO_OP && sink.isEnabled()) {
            sink.recordProbeExit(stats.slotId, probeId, elapsed);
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
     * Resets all accumulated probe counters in-place while preserving registered slot indices
     * embedded in already-instrumented bytecode.
     */
    public static void reset() {
        for (ProbeStats stats : STATS.values()) {
            stats.invocations.reset();
            stats.totalNanos.reset();
        }
    }

    private static final class ProbeStats {
        private final int slotId;
        private final String probeId;
        private final LongAdder invocations = new LongAdder();
        private final LongAdder totalNanos = new LongAdder();

        private ProbeStats(int slotId, String probeId) {
            this.slotId = slotId;
            this.probeId = probeId;
        }
    }
}
