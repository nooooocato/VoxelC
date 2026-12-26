package dev.voxelc.api;

/**
 * SPI sink for receiving per-frame telemetry records, profiling spans, and lightweight counters.
 */
public interface TelemetrySink {

    /** Zero-allocation no-op sink used when no {@code voxelc-agent} is attached. */
    TelemetrySink NO_OP =
            new TelemetrySink() {
                @Override
                public boolean isEnabled() {
                    return false;
                }

                @Override
                public void recordFrame(FrameTelemetryRecord record) {}

                @Override
                public void recordSpan(String spanName, long durationNanos) {}

                @Override
                public void recordCounter(String counterName, long delta) {}

                @Override
                public void recordProbeExit(int slotId, String probeId, long durationNanos) {}
            };

    /**
     * Returns whether telemetry recording is actively enabled. Callers should check this before
     * constructing {@link FrameTelemetryRecord} instances to uphold the zero-allocation guarantee
     * when detached.
     *
     * @return {@code true} if an active consumer is attached
     */
    boolean isEnabled();

    /**
     * Records an immutable per-frame telemetry snapshot.
     *
     * @param record frame telemetry payload
     */
    void recordFrame(FrameTelemetryRecord record);

    /**
     * Records a named CPU timing span in nanoseconds.
     *
     * @param spanName logical span name
     * @param durationNanos elapsed duration in nanoseconds
     */
    void recordSpan(String spanName, long durationNanos);

    /**
     * Records a signed counter delta.
     *
     * @param counterName logical counter name
     * @param delta increment or decrement amount
     */
    void recordCounter(String counterName, long delta);

    /**
     * Fast-path combined span + counter exit hook indexed by constant probe {@code slotId}
     * registered at class-transform time, avoiding hot-path {@code String} hash lookups.
     */
    default void recordProbeExit(int slotId, String probeId, long durationNanos) {
        recordSpan(probeId, durationNanos);
        recordCounter(probeId, 1L);
    }
}
