package dev.voxelc.api;

import java.util.Objects;

/**
 * Immutable per-frame telemetry record emitted from {@code voxelc-core} to an attached {@link TelemetrySink}.
 *
 * @param frameIndex              monotonic rendered frame index
 * @param viewMode                active {@link DebugViewMode} for this frame
 * @param frameIntervalMs         wall-clock interval between frames in milliseconds ({@code 0.0} if unavailable)
 * @param cpuTotalMs              CPU frame preparation and command recording time in milliseconds
 * @param measuredPassesMask      16-bit bitmask of GPU passes with available timestamp measurements
 * @param passTimingsMs           16-element array of per-pass GPU timings in milliseconds
 * @param diagnosticCounters      20-element array of {@code GpuDiagnosticCounters} readback values
 * @param gpuTotalMs              sum of disjoint measured GPU passes in milliseconds ({@code NaN} if unavailable)
 * @param gpuSpanMs               enclosing GPU frame span in milliseconds ({@code NaN} if unavailable)
 * @param viewportWidth           active viewport width in pixels
 * @param viewportHeight          active viewport height in pixels
 * @param residentSections        number of currently resident terrain sections in the arena
 * @param activeSectionSlotBound  upper bound on active section slots
 * @param stagingUploadBytes      bytes staged to GPU buffers on this frame
 * @param rasterCountersAvailable whether occupancy diagnostic counters {@code [15..19]} are valid
 * @param hardwareSnapshot        probed hardware and adaptive solver snapshot (defaults to {@link HardwareSnapshot#UNKNOWN})
 */
public record FrameTelemetryRecord(
        long frameIndex,
        DebugViewMode viewMode,
        double frameIntervalMs,
        double cpuTotalMs,
        int measuredPassesMask,
        double[] passTimingsMs,
        int[] diagnosticCounters,
        double gpuTotalMs,
        double gpuSpanMs,
        int viewportWidth,
        int viewportHeight,
        int residentSections,
        int activeSectionSlotBound,
        long stagingUploadBytes,
        boolean rasterCountersAvailable,
        HardwareSnapshot hardwareSnapshot
) {

    /**
     * Number of tracked GPU profiler pass slots.
     */
    public static final int PASS_COUNT = 16;

    /**
     * Number of 32-bit GPU diagnostic counters (80 bytes total).
     */
    public static final int DIAGNOSTIC_COUNTER_COUNT = GpuDiagnosticsReader.DIAGNOSTIC_COUNTER_COUNT;

    public FrameTelemetryRecord {
        Objects.requireNonNull(viewMode, "viewMode");
        Objects.requireNonNull(passTimingsMs, "passTimingsMs");
        Objects.requireNonNull(diagnosticCounters, "diagnosticCounters");
        if (passTimingsMs.length != PASS_COUNT) {
            throw new IllegalArgumentException(
                    "passTimingsMs must have length " + PASS_COUNT + ", got " + passTimingsMs.length
            );
        }
        if (diagnosticCounters.length != DIAGNOSTIC_COUNTER_COUNT) {
            throw new IllegalArgumentException(
                    "diagnosticCounters must have length " + DIAGNOSTIC_COUNTER_COUNT
                            + ", got " + diagnosticCounters.length
            );
        }
        passTimingsMs = passTimingsMs.clone();
        diagnosticCounters = diagnosticCounters.clone();
        if (hardwareSnapshot == null) {
            hardwareSnapshot = HardwareSnapshot.UNKNOWN;
        }
    }

    /**
     * Returns a defensive copy of the per-pass GPU timings array.
     *
     * @return cloned 16-element timings array
     */
    @Override
    public double[] passTimingsMs() {
        return passTimingsMs.clone();
    }

    /**
     * Returns a defensive copy of the 20-element diagnostic counters array.
     *
     * @return cloned 20-element counters array
     */
    @Override
    public int[] diagnosticCounters() {
        return diagnosticCounters.clone();
    }

    /**
     * Returns whether the given pass ordinal has a measured GPU timestamp for this frame.
     *
     * @param passOrdinal pass ordinal in {@code [0, 15]}
     * @return {@code true} if the corresponding bit in {@link #measuredPassesMask()} is set
     */
    public boolean isPassMeasured(int passOrdinal) {
        if (passOrdinal < 0 || passOrdinal >= PASS_COUNT) {
            return false;
        }
        return (measuredPassesMask & (1 << passOrdinal)) != 0;
    }

    /**
     * Returns the GPU timing in milliseconds for a specific pass ordinal without array cloning.
     *
     * @param passOrdinal pass ordinal in {@code [0, 15]}
     * @return pass timing in milliseconds
     */
    public double passTimingMs(int passOrdinal) {
        return passTimingsMs[passOrdinal];
    }

    /**
     * Returns a single GPU diagnostic counter value without array cloning.
     *
     * @param counterIndex counter index in {@code [0, 19]}
     * @return raw 32-bit counter value
     */
    public int diagnosticCounter(int counterIndex) {
        return diagnosticCounters[counterIndex];
    }
}
