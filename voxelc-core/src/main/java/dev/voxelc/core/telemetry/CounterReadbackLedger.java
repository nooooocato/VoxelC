package dev.voxelc.core.telemetry;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.layout.GpuDiagnosticCountersLayout;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * Triple-buffered readback ledger for the 80-byte {@code GpuDiagnosticCounters} SSBO ring.
 *
 * <p>Guarantees strict isolation of {@link DebugViewMode#OFF} frames (never leaking 3-frame-old
 * counters) and unmeasured occupancy counters {@code [15..19]} when Larrabee rasterization did not
 * execute (Spec Sections 3.3, 3.6 &amp; 5.3).
 */
public final class CounterReadbackLedger {

    /** Number of host-visible readback ring slots ({@code FRAMES_IN_FLIGHT = 3}). */
    public static final int FRAMES_IN_FLIGHT = 3;

    /**
     * Maximum wall-clock frame interval in ms before clamping pauses to {@code 0.0} (Spec Section
     * 5.3).
     */
    public static final double MAX_VALID_FRAME_INTERVAL_MS = 2_000.0;

    private static final double NANOS_PER_MS = 1_000_000.0;

    /** Readback source reading the 80-byte host-visible diagnostic buffer for a ring slot. */
    @FunctionalInterface
    public interface CounterSlotReader {
        /**
         * Reads the raw 80-byte little-endian diagnostic counter buffer for {@code slotIndex}.
         *
         * @param slotIndex ring slot in {@code [0, 2]}
         * @return little-endian {@link ByteBuffer} positioned at offset 0 with at least 80 bytes
         *     remaining, or {@code null} if unavailable
         */
        ByteBuffer readSlot(int slotIndex);
    }

    /**
     * Immutable decoded readback outcome for a completed ring slot.
     *
     * @param readbackFrameIndex frame index read back ({@code -1} if unavailable)
     * @param activeFrame {@code true} if the readback frame was rendered with an active {@link
     *     DebugViewMode}
     * @param rasterCountersAvailable {@code true} if occupancy counters {@code [15..19]} were
     *     measured
     * @param counters decoded 20-counter snapshot ({@code null} when {@code !activeFrame})
     */
    public record ReadbackResult(
            long readbackFrameIndex,
            boolean activeFrame,
            boolean rasterCountersAvailable,
            GpuDiagnosticCountersLayout.GpuDiagnosticCounters counters) {
        /**
         * Empty result returned before {@code frameIndex >= 3} or for {@link DebugViewMode#OFF}
         * frames.
         */
        public static final ReadbackResult UNAVAILABLE =
                new ReadbackResult(-1L, false, false, null);
    }

    private final long[] slotFrameIndex = new long[FRAMES_IN_FLIGHT];
    private final boolean[] slotActive = new boolean[FRAMES_IN_FLIGHT];
    private final boolean[] slotRasterDispatched = new boolean[FRAMES_IN_FLIGHT];
    private long lastFrameTimestampNanos = -1L;

    /** Creates a new counter readback ledger with all ring slots initialized to empty. */
    public CounterReadbackLedger() {
        Arrays.fill(slotFrameIndex, -1L);
    }

    /**
     * Samples the wall-clock frame interval in milliseconds before any {@link DebugViewMode#OFF}
     * early return, clamping pauses {@code > 2000 ms} (and first-frame / non-monotonic deltas) to
     * {@code 0.0} (Spec Section 5.3).
     *
     * @param nowNanos monotonic {@link System#nanoTime()} timestamp
     * @return wall-clock interval in milliseconds, or {@code 0.0} if clamped/unavailable
     */
    public double sampleFrameIntervalMs(long nowNanos) {
        if (lastFrameTimestampNanos < 0L) {
            lastFrameTimestampNanos = nowNanos;
            return 0.0;
        }
        long deltaNanos = nowNanos - lastFrameTimestampNanos;
        lastFrameTimestampNanos = nowNanos;
        if (deltaNanos <= 0L) {
            return 0.0;
        }
        double intervalMs = deltaNanos / NANOS_PER_MS;
        return intervalMs > MAX_VALID_FRAME_INTERVAL_MS ? 0.0 : intervalMs;
    }

    /**
     * Records submission metadata for {@code frameIndex}'s ring slot.
     *
     * <p>When {@code viewMode == DebugViewMode.OFF}, marks the slot inactive so readback 3 frames
     * later returns {@link ReadbackResult#UNAVAILABLE} instead of stale GPU data.
     *
     * @param frameIndex monotonic frame index ({@code >= 0})
     * @param viewMode active {@link DebugViewMode}
     * @param rasterDispatched whether Larrabee rasterization dispatched on this frame (must be
     *     {@code false} if OFF)
     */
    public void recordFrameSubmission(
            long frameIndex, DebugViewMode viewMode, boolean rasterDispatched) {
        Objects.requireNonNull(viewMode, "viewMode");
        int slot = slotIndex(frameIndex);
        boolean active = viewMode.isEnabled();
        slotFrameIndex[slot] = frameIndex;
        slotActive[slot] = active;
        slotRasterDispatched[slot] = active && rasterDispatched;
    }

    /**
     * Reads back the diagnostic counters for {@code currentFrameIndex - 3} if available and active.
     *
     * @param currentFrameIndex current monotonic frame index ({@code >= 0})
     * @param reader host-visible readback buffer reader
     * @return readback result isolating {@code OFF} frames and unmeasured occupancy counters {@code
     *     [15..19]}
     */
    public ReadbackResult readback(long currentFrameIndex, CounterSlotReader reader) {
        Objects.requireNonNull(reader, "reader");
        if (currentFrameIndex < FRAMES_IN_FLIGHT) {
            return ReadbackResult.UNAVAILABLE;
        }
        long targetFrame = currentFrameIndex - FRAMES_IN_FLIGHT;
        int slot = slotIndex(targetFrame);
        if (slotFrameIndex[slot] != targetFrame || !slotActive[slot]) {
            return ReadbackResult.UNAVAILABLE;
        }
        ByteBuffer buf = reader.readSlot(slot);
        if (buf == null) {
            return ReadbackResult.UNAVAILABLE;
        }
        GpuDiagnosticCountersLayout.GpuDiagnosticCounters decoded =
                GpuDiagnosticCountersLayout.readFrom(buf, buf.position());
        boolean rasterAvailable = slotRasterDispatched[slot];
        return new ReadbackResult(targetFrame, true, rasterAvailable, decoded);
    }

    /**
     * Returns the ring slot index in {@code [0, 2]} for {@code frameIndex}.
     *
     * @param frameIndex monotonic frame index ({@code >= 0})
     * @return ring slot index
     */
    public static int slotIndex(long frameIndex) {
        if (frameIndex < 0L) {
            throw new IllegalArgumentException("frameIndex must be >= 0, got " + frameIndex);
        }
        return (int) (frameIndex % FRAMES_IN_FLIGHT);
    }

    /** Resets all ring slots and frame interval timing state. */
    public void reset() {
        Arrays.fill(slotFrameIndex, -1L);
        Arrays.fill(slotActive, false);
        Arrays.fill(slotRasterDispatched, false);
        lastFrameTimestampNanos = -1L;
    }
}
