package dev.voxelc.core.arena;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Copy-on-write (COW) N+3 deferred retirement ring for {@link VmaRegionArena} section slots,
 * geometry slabs, {@code LightGrid}, and {@code BiomePalette} allocations.
 *
 * <p>Retiring old slots at {@code frameIndex + 3} guarantees that in-flight GPU frames
 * ({@code N-1}, {@code N-2}) referencing the previous {@code ownerSlot} in their triple-buffered
 * {@code SECTION_ORDER} and {@code VisBuffer64} continue reading intact {@code SectionMeta} and
 * geometry buffers with zero write-after-read tearing or single-frame flicker.
 */
final class DeferredArenaFreeRing {

    /** Number of frames retired section resources remain immutable on GPU before reclamation. */
    static final long DEFAULT_RETIRE_DELAY_FRAMES = 3L;

    private static final int[] EMPTY_SLOTS = new int[0];

    record RetiredBundle(
            int primarySlot,
            int[] continuationSlots,
            int voxelOffset,
            int voxelCount,
            int generalOffset,
            int generalCount,
            int lightGridSlot,
            int biomePaletteSlot,
            long retireAfterFrame
    ) {
        RetiredBundle {
            continuationSlots = (continuationSlots != null && continuationSlots.length > 0)
                    ? continuationSlots.clone()
                    : EMPTY_SLOTS;
        }
    }

    private final long retireDelayFrames;
    private final ArrayDeque<RetiredBundle> pending = new ArrayDeque<>();

    DeferredArenaFreeRing() {
        this(DEFAULT_RETIRE_DELAY_FRAMES);
    }

    DeferredArenaFreeRing(long retireDelayFrames) {
        if (retireDelayFrames < 0L) {
            throw new IllegalArgumentException("retireDelayFrames must be >= 0, got " + retireDelayFrames);
        }
        this.retireDelayFrames = retireDelayFrames;
    }

    void enqueue(
            int primarySlot,
            int[] continuationSlots,
            int voxelOffset,
            int voxelCount,
            int generalOffset,
            int generalCount,
            int lightGridSlot,
            int biomePaletteSlot,
            long currentFrame
    ) {
        long retireAt = currentFrame + retireDelayFrames;
        pending.addLast(new RetiredBundle(
                primarySlot, continuationSlots,
                voxelOffset, voxelCount,
                generalOffset, generalCount,
                lightGridSlot, biomePaletteSlot,
                retireAt));
    }

    int drainExpired(long currentFrame, Consumer<RetiredBundle> releaser) {
        Objects.requireNonNull(releaser, "releaser");
        int drained = 0;
        while (!pending.isEmpty() && currentFrame >= pending.peekFirst().retireAfterFrame()) {
            releaser.accept(pending.removeFirst());
            drained++;
        }
        return drained;
    }

    int drainAll(Consumer<RetiredBundle> releaser) {
        Objects.requireNonNull(releaser, "releaser");
        int drained = 0;
        while (!pending.isEmpty()) {
            releaser.accept(pending.removeFirst());
            drained++;
        }
        return drained;
    }

    int pendingCount() {
        return pending.size();
    }

    boolean isEmpty() {
        return pending.isEmpty();
    }
}
