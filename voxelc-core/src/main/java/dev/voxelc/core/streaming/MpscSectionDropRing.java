package dev.voxelc.core.streaming;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Wait-free/lock-free Vyukov bounded MPSC primitive ring with unbounded overflow fallback for
 * cross-thread worker drop and {@code octantFullOpaque8} publication events into
 * {@link WorldSectionResidencyTable}.
 */
public final class MpscSectionDropRing {

    /** Event kind indicating an in-flight worker drop/prune returning the node to {@code DIRTY}. */
    public static final byte EVENT_DROP = 0;
    /** Event kind publishing an extracted 8-bit {@code octantFullOpaque8} mask for face-neighbor dirtying. */
    public static final byte EVENT_OCTANT_OPAQUE = 1;
    /** Event kind indicating an async {@code .vclod} horizon job was dropped before GPU upload. */
    public static final byte EVENT_HORIZON_DROP = 2;

    private static final int CAPACITY = 8192;
    private static final int MASK = CAPACITY - 1;

    /** Zero-allocation consumer for legacy drop-only drains. */
    @FunctionalInterface
    public interface DropConsumer {
        void accept(long nodeKey, long epoch, int restoredFlags);
    }

    /** Zero-allocation unified consumer for drop + octant-opacity worker events. */
    @FunctionalInterface
    public interface EventConsumer {
        void accept(byte kind, long nodeKey, long epoch, long generation, int payload);
    }

    private record OverflowEvent(byte kind, long nodeKey, long epoch, long generation, int payload) {}

    private final AtomicLong tail = new AtomicLong(0L);
    private final AtomicLongArray seq = new AtomicLongArray(CAPACITY);
    private final byte[] kinds = new byte[CAPACITY];
    private final long[] keys = new long[CAPACITY];
    private final long[] epochs = new long[CAPACITY];
    private final long[] generations = new long[CAPACITY];
    private final int[] payloads = new int[CAPACITY];
    private final ConcurrentLinkedQueue<OverflowEvent> overflow = new ConcurrentLinkedQueue<>();
    private volatile boolean hasOverflow;
    private long head;

    public MpscSectionDropRing() {
        for (int i = 0; i < CAPACITY; i++) {
            seq.setPlain(i, i);
        }
    }

    /** Enqueues a worker drop/prune event. */
    public void offer(long nodeKey, long epoch, int restoredFlags) {
        enqueue(EVENT_DROP, nodeKey, epoch, 0L, restoredFlags);
    }

    /** Enqueues an async horizon section drop for the Render Thread to clear and rewind. */
    public void offerHorizonDrop(long colKey, long epoch) {
        enqueue(EVENT_HORIZON_DROP, colKey, epoch, 0L, 0);
    }

    /** Publishes an extracted 8-bit {@code octantFullOpaque8} mask guarded by {@code (epoch, generation)}. */
    public boolean offerOctantOpaque(long nodeKey, long epoch, long generation, byte octantMask8) {
        enqueue(EVENT_OCTANT_OPAQUE, nodeKey, epoch, generation, octantMask8 & 0xFF);
        return true;
    }

    private void enqueue(byte kind, long nodeKey, long epoch, long generation, int payload) {
        for (;;) {
            long s = tail.get();
            int pos = (int) (s & MASK);
            long diff = seq.getAcquire(pos) - s;
            if (diff == 0L) {
                if (tail.compareAndSet(s, s + 1L)) {
                    kinds[pos] = kind;
                    keys[pos] = nodeKey;
                    epochs[pos] = epoch;
                    generations[pos] = generation;
                    payloads[pos] = payload;
                    seq.setRelease(pos, s + 1L);
                    return;
                }
            } else if (diff < 0L) {
                overflow.offer(new OverflowEvent(kind, nodeKey, epoch, generation, payload));
                hasOverflow = true;
                return;
            }
        }
    }

    /** Lock-free single-consumer O(1) empty check so callers skip drain setup when no events exist. */
    public boolean hasPending() {
        long h = head;
        int pos = (int) (h & MASK);
        return hasOverflow || seq.getAcquire(pos) == h + 1L;
    }

    /** Drains pending events to a drop-only consumer (ignoring non-drop events). */
    public int drain(DropConsumer consumer) {
        return drainEvents((kind, nodeKey, epoch, generation, payload) -> {
            if (kind == EVENT_DROP) {
                consumer.accept(nodeKey, epoch, payload);
            }
        });
    }

    /** Drains all queued worker events sequentially on the Render Thread. */
    public int drainEvents(EventConsumer consumer) {
        int drained = 0;
        for (;;) {
            long h = head;
            int pos = (int) (h & MASK);
            if (seq.getAcquire(pos) != h + 1L) {
                break;
            }
            byte kind = kinds[pos];
            long k = keys[pos];
            long ep = epochs[pos];
            long gen = generations[pos];
            int pay = payloads[pos];
            seq.setRelease(pos, h + CAPACITY);
            head = h + 1L;
            consumer.accept(kind, k, ep, gen, pay);
            drained++;
        }
        if (hasOverflow) {
            OverflowEvent event;
            while ((event = overflow.poll()) != null) {
                consumer.accept(
                        event.kind(),
                        event.nodeKey(),
                        event.epoch(),
                        event.generation(),
                        event.payload());
                drained++;
            }
            if (overflow.isEmpty()) {
                hasOverflow = false;
            }
        }
        return drained;
    }
}
