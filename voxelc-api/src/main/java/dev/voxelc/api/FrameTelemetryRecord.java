package dev.voxelc.api;

import java.util.Objects;

/**
 * Immutable per-frame telemetry record emitted from {@code voxelc-core} to an attached {@link
 * TelemetrySink}.
 *
 * @param frameIndex monotonic rendered frame index
 * @param viewMode active {@link DebugViewMode} for this frame
 * @param frameIntervalMs wall-clock interval between frames in milliseconds ({@code 0.0} if
 *     unavailable)
 * @param cpuTotalMs CPU frame preparation and command recording time in milliseconds
 * @param measuredPassesMask bitmask of GPU passes with available timestamp measurements
 * @param passTimingsMs {@link #PASS_COUNT}-element array of per-pass GPU timings in milliseconds
 * @param diagnosticCounters 20-element array of {@code GpuDiagnosticCounters} readback values
 * @param gpuTotalMs sum of disjoint measured GPU passes in milliseconds ({@code NaN} if
 *     unavailable)
 * @param gpuSpanMs enclosing GPU frame span in milliseconds ({@code NaN} if unavailable)
 * @param viewportWidth active viewport width in pixels
 * @param viewportHeight active viewport height in pixels
 * @param residentSections number of currently resident terrain sections in the arena
 * @param activeSectionSlotBound upper bound of section slots actually dispatched to {@code
 *     quad_setup} on this frame
 * @param stagingUploadBytes bytes staged to GPU buffers on this frame
 * @param pcieCopyCount host-to-device {@code vkCmdCopyBuffer}/{@code vkCmdUpdateBuffer} submissions
 *     this frame
 * @param pcieReadbackCopyCount device-to-host readback copy submissions this frame
 * @param pcieReadbackBytes bytes read back from GPU to host this frame
 * @param rasterCountersAvailable whether occupancy diagnostic counters {@code [15..19]} are valid
 * @param hardwareSnapshot probed hardware and adaptive solver snapshot (defaults to {@link
 *     HardwareSnapshot#UNKNOWN})
 * @param dynamicQuadCount number of Stream 2 world dynamic quads uploaded this frame
 * @param handQuadCount number of Stream 2 first-person hand quads rasterized in the hand sub-frame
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
        int pcieCopyCount,
        int pcieReadbackCopyCount,
        long pcieReadbackBytes,
        boolean rasterCountersAvailable,
        HardwareSnapshot hardwareSnapshot,
        int dynamicQuadCount,
        int handQuadCount) {

    /**
     * Number of tracked GPU profiler pass slots.
     *
     * <p>21-pass schema: ordinals {@code 0..16} (existing world/transfer/post-process passes),
     * ordinal {@code 17} ({@code ENV_SKY_CLOUDS}, included in {@code gpuTotalMs}), ordinal {@code
     * 18} ({@code HAND_SUBFRAME}, excluded from {@code gpuTotalMs} since {@code FRAME_SPAN} ends
     * before {@code render3dHud}), ordinal {@code 19} ({@code SEED_VANILLA_SOLID}, included in
     * {@code gpuTotalMs}), and ordinal {@code 20} ({@code TILE_CLASSIFY}, included in {@code
     * gpuTotalMs}).
     */
    public static final int PASS_COUNT = GpuPassId.COUNT;

    /** Number of 32-bit GPU diagnostic counters (80 bytes total). */
    public static final int DIAGNOSTIC_COUNTER_COUNT =
            GpuDiagnosticsReader.DIAGNOSTIC_COUNTER_COUNT;

    public FrameTelemetryRecord {
        Objects.requireNonNull(viewMode, "viewMode");
        Objects.requireNonNull(passTimingsMs, "passTimingsMs");
        Objects.requireNonNull(diagnosticCounters, "diagnosticCounters");
        if (passTimingsMs.length != PASS_COUNT) {
            throw new IllegalArgumentException(
                    "passTimingsMs must have length "
                            + PASS_COUNT
                            + ", got "
                            + passTimingsMs.length);
        }
        if (diagnosticCounters.length != DIAGNOSTIC_COUNTER_COUNT) {
            throw new IllegalArgumentException(
                    "diagnosticCounters must have length "
                            + DIAGNOSTIC_COUNTER_COUNT
                            + ", got "
                            + diagnosticCounters.length);
        }
        passTimingsMs = passTimingsMs.clone();
        diagnosticCounters = diagnosticCounters.clone();
        if (hardwareSnapshot == null) {
            hardwareSnapshot = HardwareSnapshot.UNKNOWN;
        }
        if (pcieCopyCount < 0) {
            throw new IllegalArgumentException("pcieCopyCount must be >= 0, got " + pcieCopyCount);
        }
        if (pcieReadbackCopyCount < 0) {
            throw new IllegalArgumentException(
                    "pcieReadbackCopyCount must be >= 0, got " + pcieReadbackCopyCount);
        }
        if (pcieReadbackBytes < 0L) {
            throw new IllegalArgumentException(
                    "pcieReadbackBytes must be >= 0, got " + pcieReadbackBytes);
        }
        if (stagingUploadBytes < 0L) {
            throw new IllegalArgumentException(
                    "stagingUploadBytes must be >= 0, got " + stagingUploadBytes);
        }
        if (dynamicQuadCount < 0) {
            throw new IllegalArgumentException(
                    "dynamicQuadCount must be >= 0, got " + dynamicQuadCount);
        }
        if (handQuadCount < 0) {
            throw new IllegalArgumentException("handQuadCount must be >= 0, got " + handQuadCount);
        }
    }

    /**
     * Backward-compatible 19-argument constructor defaulting {@code dynamicQuadCount} and {@code
     * handQuadCount} to {@code 0}.
     */
    public FrameTelemetryRecord(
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
            int pcieCopyCount,
            int pcieReadbackCopyCount,
            long pcieReadbackBytes,
            boolean rasterCountersAvailable,
            HardwareSnapshot hardwareSnapshot) {
        this(
                frameIndex,
                viewMode,
                frameIntervalMs,
                cpuTotalMs,
                measuredPassesMask,
                passTimingsMs,
                diagnosticCounters,
                gpuTotalMs,
                gpuSpanMs,
                viewportWidth,
                viewportHeight,
                residentSections,
                activeSectionSlotBound,
                stagingUploadBytes,
                pcieCopyCount,
                pcieReadbackCopyCount,
                pcieReadbackBytes,
                rasterCountersAvailable,
                hardwareSnapshot,
                0,
                0);
    }

    /**
     * Backward-compatible constructor for callers that predate FR-5 PCIe counters.
     *
     * <p>Equivalent to passing {@code pcieCopyCount = 0}, {@code pcieReadbackCopyCount = 0} and
     * {@code pcieReadbackBytes = 0}.
     *
     * @param frameIndex monotonic rendered frame index
     * @param viewMode active {@link DebugViewMode} for this frame
     * @param frameIntervalMs wall-clock interval between frames in milliseconds
     * @param cpuTotalMs CPU frame preparation and command recording time in milliseconds
     * @param measuredPassesMask bitmask of GPU passes with available timestamp measurements
     * @param passTimingsMs per-pass GPU timings in milliseconds
     * @param diagnosticCounters {@code GpuDiagnosticCounters} readback values
     * @param gpuTotalMs sum of disjoint measured GPU passes in milliseconds
     * @param gpuSpanMs enclosing GPU frame span in milliseconds
     * @param viewportWidth active viewport width in pixels
     * @param viewportHeight active viewport height in pixels
     * @param residentSections number of currently resident terrain sections in the arena
     * @param activeSectionSlotBound upper bound of section slots actually dispatched on this frame
     * @param stagingUploadBytes bytes staged to GPU buffers on this frame
     * @param rasterCountersAvailable whether occupancy diagnostic counters {@code [15..19]} are
     *     valid
     * @param hardwareSnapshot probed hardware and adaptive solver snapshot
     */
    public FrameTelemetryRecord(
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
            HardwareSnapshot hardwareSnapshot) {
        this(
                frameIndex,
                viewMode,
                frameIntervalMs,
                cpuTotalMs,
                measuredPassesMask,
                passTimingsMs,
                diagnosticCounters,
                gpuTotalMs,
                gpuSpanMs,
                viewportWidth,
                viewportHeight,
                residentSections,
                activeSectionSlotBound,
                stagingUploadBytes,
                0,
                0,
                0L,
                rasterCountersAvailable,
                hardwareSnapshot);
    }

    /**
     * Returns the total PCIe bytes moved this frame: uploads plus host readback.
     *
     * @return {@code stagingUploadBytes + pcieReadbackBytes}
     */
    public long totalPcieBytes() {
        return stagingUploadBytes + pcieReadbackBytes;
    }

    /**
     * Returns all copy/update submissions this frame, host-to-device uploads plus device-to-host
     * readbacks.
     *
     * @return total copy submissions
     */
    public int totalPcieCopyCount() {
        return pcieCopyCount + pcieReadbackCopyCount;
    }

    /**
     * Returns a defensive copy of the per-pass GPU timings array.
     *
     * @return cloned {@link #PASS_COUNT}-element timings array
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
     * @param passOrdinal pass ordinal in {@code [0, PASS_COUNT - 1]}
     * @return {@code true} if the corresponding bit in {@link #measuredPassesMask()} is set
     */
    public boolean isPassMeasured(int passOrdinal) {
        if (passOrdinal < 0 || passOrdinal >= PASS_COUNT) {
            return false;
        }
        return (measuredPassesMask & (1 << passOrdinal)) != 0;
    }

    /**
     * Returns whether the given pass has a measured GPU timestamp for this frame.
     *
     * @param pass target {@link GpuPassId}
     * @return {@code true} if the corresponding bit in {@link #measuredPassesMask()} is set
     */
    public boolean isPassMeasured(GpuPassId pass) {
        Objects.requireNonNull(pass, "pass");
        return isPassMeasured(pass.ordinal());
    }

    /**
     * Returns the GPU timing in milliseconds for a specific pass ordinal without array cloning.
     *
     * @param passOrdinal pass ordinal in {@code [0, PASS_COUNT - 1]}
     * @return pass timing in milliseconds
     */
    public double passTimingMs(int passOrdinal) {
        return passTimingsMs[passOrdinal];
    }

    /**
     * Returns the GPU timing in milliseconds for {@code pass} without array cloning.
     *
     * @param pass target {@link GpuPassId}
     * @return pass timing in milliseconds
     */
    public double passTimingMs(GpuPassId pass) {
        Objects.requireNonNull(pass, "pass");
        return passTimingsMs[pass.ordinal()];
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
