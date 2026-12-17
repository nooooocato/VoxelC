package dev.voxelc.lod.control;

import java.util.Arrays;
import java.util.List;
import java.util.function.LongConsumer;

/**
 * Pure-JDK open-addressing primitive {@code long} hash set for zero-autoboxing hot paths inside
 * {@link CutSetMaskSolver} and {@link PyramidResidencyCache}.
 */
final class PrimitiveLongHashSet {

    private static final long EMPTY = Long.MIN_VALUE;
    private static final long[] EMPTY_ARRAY = new long[0];

    private long[] keys;
    private int mask;
    private int size;
    private boolean hasEmptySentinel;

    PrimitiveLongHashSet() {
        this(16);
    }

    PrimitiveLongHashSet(int expectedElements) {
        int cap = capacityFor(expectedElements);
        this.keys = new long[cap];
        Arrays.fill(this.keys, EMPTY);
        this.mask = cap - 1;
    }

    boolean isEmpty() {
        return size == 0;
    }

    int size() {
        return size;
    }

    boolean contains(long key) {
        if (size == 0) {
            return false;
        }
        if (key == EMPTY) {
            return hasEmptySentinel;
        }
        long[] ks = keys;
        int m = mask;
        int slot = mix(key) & m;
        while (true) {
            long k = ks[slot];
            if (k == key) {
                return true;
            }
            if (k == EMPTY) {
                return false;
            }
            slot = (slot + 1) & m;
        }
    }

    boolean add(long key) {
        if (key == EMPTY) {
            if (hasEmptySentinel) {
                return false;
            }
            hasEmptySentinel = true;
            size++;
            return true;
        }
        if ((size + 1) * 2 >= keys.length) {
            rehash(keys.length * 2);
        }
        long[] ks = keys;
        int m = mask;
        int slot = mix(key) & m;
        while (true) {
            long k = ks[slot];
            if (k == key) {
                return false;
            }
            if (k == EMPTY) {
                ks[slot] = key;
                size++;
                return true;
            }
            slot = (slot + 1) & m;
        }
    }

    void addAll(List<Long> boxedList) {
        for (int i = 0; i < boxedList.size(); i++) {
            add(boxedList.get(i));
        }
    }

    boolean remove(long key) {
        if (size == 0) {
            return false;
        }
        if (key == EMPTY) {
            if (!hasEmptySentinel) {
                return false;
            }
            hasEmptySentinel = false;
            size--;
            return true;
        }
        long[] ks = keys;
        int m = mask;
        int slot = mix(key) & m;
        while (true) {
            long k = ks[slot];
            if (k == EMPTY) {
                return false;
            }
            if (k == key) {
                int cur = slot;
                int next = (cur + 1) & m;
                while (ks[next] != EMPTY) {
                    int home = mix(ks[next]) & m;
                    if (((next - home) & m) >= ((next - cur) & m)) {
                        ks[cur] = ks[next];
                        cur = next;
                    }
                    next = (next + 1) & m;
                }
                ks[cur] = EMPTY;
                size--;
                return true;
            }
            slot = (slot + 1) & m;
        }
    }

    void removeAll(PrimitiveLongHashSet other) {
        if (other == null || other.isEmpty() || this.isEmpty()) {
            return;
        }
        if (other.hasEmptySentinel) {
            remove(EMPTY);
        }
        long[] ok = other.keys;
        for (int i = 0; i < ok.length; i++) {
            long k = ok[i];
            if (k != EMPTY) {
                remove(k);
            }
        }
    }

    void clear() {
        if (size == 0) {
            return;
        }
        Arrays.fill(keys, EMPTY);
        hasEmptySentinel = false;
        size = 0;
    }

    /** Clears all entries and shrinks back to {@code maxRetainedCapacity} if a spike previously grew the table. */
    void clearAndTrim(int maxRetainedCapacity) {
        int targetCap = capacityFor(Math.max(4, maxRetainedCapacity >>> 1));
        if (keys.length > targetCap) {
            this.keys = new long[targetCap];
            Arrays.fill(this.keys, EMPTY);
            this.mask = targetCap - 1;
            this.hasEmptySentinel = false;
            this.size = 0;
        } else {
            clear();
        }
    }

    void forEach(LongConsumer consumer) {
        if (size == 0) {
            return;
        }
        if (hasEmptySentinel) {
            consumer.accept(EMPTY);
        }
        long[] ks = keys;
        for (int i = 0; i < ks.length; i++) {
            long k = ks[i];
            if (k != EMPTY) {
                consumer.accept(k);
            }
        }
    }

    long[] toArray() {
        if (size == 0) {
            return EMPTY_ARRAY;
        }
        long[] out = new long[size];
        int idx = 0;
        if (hasEmptySentinel) {
            out[idx++] = EMPTY;
        }
        long[] ks = keys;
        for (int i = 0; i < ks.length; i++) {
            long k = ks[i];
            if (k != EMPTY) {
                out[idx++] = k;
            }
        }
        return idx == out.length ? out : Arrays.copyOf(out, idx);
    }

    private void rehash(int newCap) {
        long[] old = keys;
        long[] next = new long[newCap];
        Arrays.fill(next, EMPTY);
        int m = newCap - 1;
        for (int i = 0; i < old.length; i++) {
            long k = old[i];
            if (k != EMPTY) {
                int slot = mix(k) & m;
                while (next[slot] != EMPTY) {
                    slot = (slot + 1) & m;
                }
                next[slot] = k;
            }
        }
        this.keys = next;
        this.mask = m;
    }

    private static int capacityFor(int expected) {
        int needed = Math.max(8, expected * 2);
        return Math.max(8, Integer.highestOneBit(needed - 1) << 1);
    }

    private static int mix(long key) {
        long h = key ^ (key >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        return (int) h;
    }
}
