package dev.voxelc.agent;

import dev.voxelc.api.FrameTelemetryRecord;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Lock-free 512-frame rolling telemetry history ring buffer (Spec Section 3.1; zero JFR dependency).
 * Sized so 5-10 Hz HTTP polling never drops frames even at high uncapped framerates.
 */
public final class FrameTelemetryRing {

    /** Rolling history capacity in frames. */
    public static final int CAPACITY = 512;

    private final AtomicReferenceArray<FrameTelemetryRecord> slots = new AtomicReferenceArray<>(CAPACITY);
    private final AtomicLong sequence = new AtomicLong(0L);

    /**
     * Records a new immutable {@link FrameTelemetryRecord} into the rolling ring.
     *
     * @param record frame telemetry sample
     */
    public void record(FrameTelemetryRecord record) {
        Objects.requireNonNull(record, "record");
        long seq = sequence.getAndIncrement();
        slots.set((int) Math.floorMod(seq, CAPACITY), record);
    }

    /**
     * Returns the most recently recorded frame sample, if any.
     *
     * @return latest sample
     */
    public Optional<FrameTelemetryRecord> latest() {
        long count = sequence.get();
        if (count <= 0L) {
            return Optional.empty();
        }
        return Optional.ofNullable(slots.get((int) Math.floorMod(count - 1L, CAPACITY)));
    }

    /**
     * Returns up to {@code maxEntries} most recent frames in chronological (oldest-to-newest) order.
     *
     * @param maxEntries maximum number of entries to return
     * @return immutable chronological snapshot
     */
    public List<FrameTelemetryRecord> snapshot(int maxEntries) {
        if (maxEntries <= 0) {
            return List.of();
        }
        long end = sequence.get();
        if (end <= 0L) {
            return List.of();
        }
        int available = (int) Math.min(end, CAPACITY);
        int count = Math.min(available, maxEntries);
        long start = end - count;
        List<FrameTelemetryRecord> out = new ArrayList<>(count);
        for (long seq = start; seq < end; seq++) {
            FrameTelemetryRecord sample = slots.get((int) Math.floorMod(seq, CAPACITY));
            if (sample != null) {
                out.add(sample);
            }
        }
        return List.copyOf(out);
    }

    /**
     * Returns the number of currently retained frames in {@code [0, CAPACITY]}.
     *
     * @return retained frame count
     */
    public int size() {
        return (int) Math.min(sequence.get(), CAPACITY);
    }

    /**
     * Returns the total number of frames recorded since startup or last {@link #clear()}.
     *
     * @return total recorded count
     */
    public long totalRecorded() {
        return sequence.get();
    }

    /**
     * Resets the ring buffer and clears all retained references.
     */
    public void clear() {
        sequence.set(0L);
        for (int i = 0; i < CAPACITY; i++) {
            slots.set(i, null);
        }
    }
}
