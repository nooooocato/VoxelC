package dev.voxelc.core.arena;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.IntFunction;

/**
 * Zero-stall triple-buffered async GPU Hi-Z visibility-feedback coordinator ({@code Track U3
 * FR-3}).
 *
 * <p>Reads completed {@code uSectionVisibleBits} ({@code Set 0 [7]}, {@code <= 32 KiB}) ring slots
 * strictly {@link #FRAMES_IN_FLIGHT} frames after GPU submission (aligned with signaled frame
 * fences, zero {@code vkWaitFences} stalls), folds continuation slice bits onto their primary
 * {@code ownerSlot} via {@link VmaRegionArena#markGpuSectionVisible(int, long)}, and suspends
 * occlusion classification during Hi-Z bypass ({@code hiZMode == 0}) or rapid camera rotation
 * ({@code > 45 deg/s}).
 */
public final class GpuVisibilityFeedbackController {

    /** Number of frames in flight matching {@code VmaVulkanRuntime.BAR_RING_SLOTS}. */
    public static final int FRAMES_IN_FLIGHT = 3;

    /**
     * Angular velocity (deg/s) above which GPU occlusion classification is temporarily suspended.
     */
    public static final double FAST_ROTATION_GUARD_DEG_PER_SEC = 45.0;

    private final long[] submittedFrame = new long[FRAMES_IN_FLIGHT];
    private final boolean[] validForOcclusion = new boolean[FRAMES_IN_FLIGHT];
    private long lastReadbackFrame = -1L;
    private long totalVisibleSlotsApplied;
    private boolean feedbackActive;

    public GpuVisibilityFeedbackController() {
        reset();
    }

    /** Resets all ring tracking state on world reload or renderer teardown. */
    public void reset() {
        Arrays.fill(submittedFrame, -1L);
        Arrays.fill(validForOcclusion, false);
        lastReadbackFrame = -1L;
        totalVisibleSlotsApplied = 0L;
        feedbackActive = false;
    }

    /** Returns the ring slot index {@code [0, FRAMES_IN_FLIGHT)} for {@code frameIndex}. */
    public static int ringSlot(long frameIndex) {
        return Math.floorMod(frameIndex, FRAMES_IN_FLIGHT);
    }

    /**
     * Records submission metadata for {@code frameIndex} right after GPU recording. Frames with
     * {@code hiZMode == 0}, rapid rotation ({@code > 45 deg/s}), or inactive mode are marked
     * non-authoritative so occlusion eviction stays safely disabled while they drain.
     */
    public void recordFrameSubmission(
            long frameIndex,
            int hiZMode,
            double angularVelocityDegPerSec,
            boolean activeRenderFrame) {
        if (frameIndex < 0L) {
            return;
        }
        int slot = ringSlot(frameIndex);
        submittedFrame[slot] = frameIndex;
        boolean fastTurn =
                !Double.isFinite(angularVelocityDegPerSec)
                        || angularVelocityDegPerSec > FAST_ROTATION_GUARD_DEG_PER_SEC;
        validForOcclusion[slot] = activeRenderFrame && hiZMode != 0 && !fastTurn;
    }

    /**
     * Polls the completed ring slot for {@code currentFrameIndex - FRAMES_IN_FLIGHT} without
     * blocking, applying visible bits to {@code arena} and updating {@link
     * VmaRegionArena#setGpuVisibilityFeedbackActive(boolean)}.
     *
     * @return number of visible section bits applied from the completed readback slot
     */
    public int pollCompletedReadback(
            long currentFrameIndex,
            IntFunction<ByteBuffer> mappedRingReader,
            VmaRegionArena arena) {
        Objects.requireNonNull(mappedRingReader, "mappedRingReader");
        Objects.requireNonNull(arena, "arena");
        if (currentFrameIndex < FRAMES_IN_FLIGHT) {
            feedbackActive = false;
            arena.setGpuVisibilityFeedbackActive(false);
            return 0;
        }
        int slot = ringSlot(currentFrameIndex);
        long expectedFrame = currentFrameIndex - FRAMES_IN_FLIGHT;
        if (submittedFrame[slot] != expectedFrame || !validForOcclusion[slot]) {
            feedbackActive = false;
            arena.setGpuVisibilityFeedbackActive(false);
            return 0;
        }
        if (expectedFrame <= lastReadbackFrame) {
            return 0;
        }
        ByteBuffer buf = mappedRingReader.apply(slot);
        if (buf == null) {
            feedbackActive = false;
            arena.setGpuVisibilityFeedbackActive(false);
            return 0;
        }
        int maxActiveSlotBound = Math.max(0, arena.activeSectionSlotBound());
        int maxWords = Math.min(buf.remaining() >>> 2, (maxActiveSlotBound + 31) >>> 5);
        int basePos = buf.position();
        int applied = 0;
        int startWord = 0;
        if (buf.order() == ByteOrder.LITTLE_ENDIAN) {
            int pairLimit = maxWords & ~1;
            for (int wordIdx = 0; wordIdx < pairLimit; wordIdx += 2) {
                long bits64 = buf.getLong(basePos + (wordIdx << 2));
                if (bits64 == 0L) {
                    continue;
                }
                int baseSlot = wordIdx << 5;
                while (bits64 != 0L) {
                    int tz = Long.numberOfTrailingZeros(bits64);
                    arena.markGpuSectionVisible(baseSlot | tz, expectedFrame);
                    applied++;
                    bits64 &= (bits64 - 1L);
                }
            }
            startWord = pairLimit;
        }
        for (int wordIdx = startWord; wordIdx < maxWords; wordIdx++) {
            int bits = buf.getInt(basePos + (wordIdx << 2));
            int baseSlot = wordIdx << 5;
            while (bits != 0) {
                int tz = Integer.numberOfTrailingZeros(bits);
                arena.markGpuSectionVisible(baseSlot | tz, expectedFrame);
                applied++;
                bits &= (bits - 1);
            }
        }
        lastReadbackFrame = expectedFrame;
        totalVisibleSlotsApplied += applied;
        feedbackActive = true;
        arena.setGpuVisibilityFeedbackActive(true);
        return applied;
    }

    /**
     * Returns {@code true} if the latest completed readback frame is authoritative for GPU-occluded
     * eviction.
     */
    public boolean isFeedbackActive() {
        return feedbackActive;
    }

    /**
     * Returns the latest completed GPU frame index applied, or {@code -1L} before warmup finishes.
     */
    public long lastReadbackFrame() {
        return lastReadbackFrame;
    }

    /** Returns cumulative visible section bits applied since creation/reset. */
    public long totalVisibleSlotsApplied() {
        return totalVisibleSlotsApplied;
    }
}
