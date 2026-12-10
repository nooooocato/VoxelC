package dev.voxelc.core.streaming;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Wait-free/lock-free Vyukov bounded MPSC primitive ring with unbounded overflow fallback for
 * cross-thread worker section-drop notifications into {@link ChunkResidencyTable}.
 */
public final class MpscSectionDropRing {

    private static final int CAPACITY = 8192;
    private static final int MASK = CAPACITY - 1;

    @FunctionalInterface
    public interface DropConsumer {
        void accept(long sectionKey, long epoch, int restoredFlags);
    }

    private record OverflowDrop(long sectionKey, long epoch, int restoredFlags) {}

    private final AtomicLong tail = new AtomicLong(0L);
    private final AtomicLongArray seq = new AtomicLongArray(CAPACITY);
    private final long[] keys = new long[CAPACITY];
    private final long[] epochs = new long[CAPACITY];
    private final int[] flags = new int[CAPACITY];
    private final ConcurrentLinkedQueue<OverflowDrop> overflow = new ConcurrentLinkedQueue<>();
    private volatile boolean hasOverflow;
    private long head;

    public MpscSectionDropRing() {
        for (int i = 0; i < CAPACITY; i++) {
            seq.setPlain(i, i);
        }
    }

    public void offer(long sectionKey, long epoch, int restoredFlags) {
        for (;;) {
            long s = tail.get();
            int pos = (int) (s & MASK);
            long diff = seq.getAcquire(pos) - s;
            if (diff == 0L) {
                if (tail.compareAndSet(s, s + 1L)) {
                    keys[pos] = sectionKey;
                    epochs[pos] = epoch;
                    flags[pos] = restoredFlags;
                    seq.setRelease(pos, s + 1L);
                    return;
                }
            } else if (diff < 0L) {
                overflow.offer(new OverflowDrop(sectionKey, epoch, restoredFlags));
                hasOverflow = true;
                return;
            }
        }
    }

    public int drain(DropConsumer consumer) {
        int drained = 0;
        for (;;) {
            long h = head;
            int pos = (int) (h & MASK);
            if (seq.getAcquire(pos) != h + 1L) {
                break;
            }
            long k = keys[pos];
            long ep = epochs[pos];
            int fl = flags[pos];
            seq.setRelease(pos, h + CAPACITY);
            head = h + 1L;
            consumer.accept(k, ep, fl);
            drained++;
        }
        if (hasOverflow) {
            OverflowDrop drop;
            while ((drop = overflow.poll()) != null) {
                consumer.accept(drop.sectionKey(), drop.epoch(), drop.restoredFlags());
                drained++;
            }
            if (overflow.isEmpty()) {
                hasOverflow = false;
            }
        }
        return drained;
    }
}
