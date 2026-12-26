package dev.voxelc.adapter.world;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Lock-free, zero-node-allocation bounded MPMC array pool (Vyukov sequence ring) replacing {@code
 * ConcurrentLinkedDeque + AtomicInteger} for pooled COW snapshot and palette buffers.
 *
 * <p>Eliminates per-return {@code Node} allocations and head/tail CAS contention between
 * Render-Thread {@link #poll()} consumers and background-worker {@link #offer(Object)} producers.
 */
final class BoundedArrayPool<T> {

    private final int mask;
    private final int capacity;
    private final AtomicLongArray sequence;
    private final Object[] buffer;
    private final AtomicLong enqueuePos = new AtomicLong();
    private final AtomicLong dequeuePos = new AtomicLong();

    BoundedArrayPool(int capacityPowerOfTwo) {
        if (capacityPowerOfTwo <= 0 || (capacityPowerOfTwo & (capacityPowerOfTwo - 1)) != 0) {
            throw new IllegalArgumentException(
                    "capacityPowerOfTwo must be a positive power of two: " + capacityPowerOfTwo);
        }
        this.capacity = capacityPowerOfTwo;
        this.mask = capacityPowerOfTwo - 1;
        this.sequence = new AtomicLongArray(capacityPowerOfTwo);
        this.buffer = new Object[capacityPowerOfTwo];
        for (int i = 0; i < capacityPowerOfTwo; i++) {
            this.sequence.set(i, i);
        }
    }

    boolean isFull() {
        return (enqueuePos.get() - dequeuePos.get()) >= capacity;
    }

    int size() {
        long diff = enqueuePos.get() - dequeuePos.get();
        return (int) Math.clamp(diff, 0L, capacity);
    }

    boolean offer(T item) {
        if (item == null) {
            return false;
        }
        long pos = enqueuePos.get();
        while (true) {
            int idx = (int) (pos & mask);
            long seq = sequence.get(idx);
            long diff = seq - pos;
            if (diff == 0L) {
                if (enqueuePos.compareAndSet(pos, pos + 1L)) {
                    buffer[idx] = item;
                    sequence.set(idx, pos + 1L);
                    return true;
                }
            } else if (diff < 0L) {
                return false;
            } else {
                pos = enqueuePos.get();
            }
        }
    }

    @SuppressWarnings("unchecked")
    T poll() {
        long pos = dequeuePos.get();
        while (true) {
            int idx = (int) (pos & mask);
            long seq = sequence.get(idx);
            long diff = seq - (pos + 1L);
            if (diff == 0L) {
                if (dequeuePos.compareAndSet(pos, pos + 1L)) {
                    T item = (T) buffer[idx];
                    buffer[idx] = null;
                    sequence.set(idx, pos + capacity);
                    return item;
                }
            } else if (diff < 0L) {
                return null;
            } else {
                pos = dequeuePos.get();
            }
        }
    }

    int clear() {
        int removed = 0;
        while (poll() != null) {
            removed++;
        }
        return removed;
    }
}
