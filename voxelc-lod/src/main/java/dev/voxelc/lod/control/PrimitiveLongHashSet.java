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

    private final int initialTableCap;
    private long k0;
    private long k1;
    private long k2;
    private long k3;
    private long[] keys;
    private int mask;
    private int threshold;
    private int size;
    private boolean tableActive;
    private boolean hasEmptySentinel;

    PrimitiveLongHashSet() {
        this(16);
    }

    PrimitiveLongHashSet(int expectedElements) {
        this.initialTableCap = Math.min(64, capacityFor(Math.max(4, expectedElements)));
    }

    boolean isEmpty() {
        return size == 0;
    }

    int size() {
        return size;
    }

    boolean contains(long key) {
        int n = size;
        if (n == 0) {
            return false;
        }
        if (!tableActive) {
            return key == k0
                    || (n > 1 && (key == k1 || (n > 2 && (key == k2 || (n > 3 && key == k3)))));
        }
        if (key == EMPTY) {
            return hasEmptySentinel;
        }
        long[] ks = keys;
        int m = mask;
        int slot = mix(key) & m;
        long k = ks[slot];
        if (k == key) {
            return true;
        }
        if (k == EMPTY) {
            return false;
        }
        return containsCollision(ks, m, slot, key);
    }

    private static boolean containsCollision(long[] ks, int m, int slot, long key) {
        while (true) {
            slot = (slot + 1) & m;
            long k = ks[slot];
            if (k == key) {
                return true;
            }
            if (k == EMPTY) {
                return false;
            }
        }
    }

    boolean add(long key) {
        if (!tableActive) {
            int n = size;
            if (n > 0
                    && (key == k0
                            || (n > 1
                                    && (key == k1
                                            || (n > 2 && (key == k2 || (n > 3 && key == k3))))))) {
                return false;
            }
            if (n < 4) {
                switch (n) {
                    case 0 -> k0 = key;
                    case 1 -> k1 = key;
                    case 2 -> k2 = key;
                    default -> k3 = key;
                }
                size = n + 1;
                return true;
            }
            promoteToTableAndAdd(key);
            return true;
        }
        return addToTable(key);
    }

    private void promoteToTableAndAdd(long key) {
        if (keys == null) {
            keys = new long[initialTableCap];
            Arrays.fill(keys, EMPTY);
            mask = initialTableCap - 1;
            threshold = initialTableCap >>> 1;
        }
        long s0 = k0, s1 = k1, s2 = k2, s3 = k3;
        size = 0;
        hasEmptySentinel = false;
        tableActive = true;
        addToTable(s0);
        addToTable(s1);
        addToTable(s2);
        addToTable(s3);
        addToTable(key);
    }

    private boolean addToTable(long key) {
        if (key == EMPTY) {
            if (hasEmptySentinel) {
                return false;
            }
            hasEmptySentinel = true;
            size++;
            return true;
        }
        if (size >= threshold) {
            rehash(keys.length << 1);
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
        int n = size;
        if (n == 0) {
            return false;
        }
        if (!tableActive) {
            int found = -1;
            if (key == k0) found = 0;
            else if (n > 1 && key == k1) found = 1;
            else if (n > 2 && key == k2) found = 2;
            else if (n > 3 && key == k3) found = 3;
            if (found < 0) {
                return false;
            }
            int lastIdx = n - 1;
            long lastVal =
                    switch (lastIdx) {
                        case 0 -> k0;
                        case 1 -> k1;
                        case 2 -> k2;
                        default -> k3;
                    };
            if (found != lastIdx) {
                switch (found) {
                    case 0 -> k0 = lastVal;
                    case 1 -> k1 = lastVal;
                    default -> k2 = lastVal;
                }
            }
            size = lastIdx;
            return true;
        }
        if (key == EMPTY) {
            if (!hasEmptySentinel) {
                return false;
            }
            hasEmptySentinel = false;
            if (--size == 0) {
                tableActive = false;
            }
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
                if (--size == 0) {
                    tableActive = false;
                }
                return true;
            }
            slot = (slot + 1) & m;
        }
    }

    void removeAll(PrimitiveLongHashSet other) {
        if (other == null || other.isEmpty() || this.isEmpty()) {
            return;
        }
        if (!other.tableActive) {
            int n = other.size;
            remove(other.k0);
            if (n > 1) remove(other.k1);
            if (n > 2) remove(other.k2);
            if (n > 3) remove(other.k3);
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
        if (tableActive) {
            Arrays.fill(keys, EMPTY);
            tableActive = false;
        }
        hasEmptySentinel = false;
        size = 0;
    }

    /**
     * Clears all entries and drops oversized backing tables if a spike previously grew the table.
     */
    void clearAndTrim(int maxRetainedCapacity) {
        int targetCap = capacityFor(Math.max(4, maxRetainedCapacity >>> 1));
        if (keys != null && keys.length > targetCap) {
            this.keys = null;
            this.mask = 0;
            this.threshold = 0;
            this.tableActive = false;
            this.hasEmptySentinel = false;
            this.size = 0;
        } else {
            clear();
        }
    }

    void forEach(LongConsumer consumer) {
        int n = size;
        if (n == 0) {
            return;
        }
        if (!tableActive) {
            consumer.accept(k0);
            if (n > 1) consumer.accept(k1);
            if (n > 2) consumer.accept(k2);
            if (n > 3) consumer.accept(k3);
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
        int n = size;
        if (n == 0) {
            return EMPTY_ARRAY;
        }
        long[] out = new long[n];
        if (!tableActive) {
            out[0] = k0;
            if (n > 1) out[1] = k1;
            if (n > 2) out[2] = k2;
            if (n > 3) out[3] = k3;
            return out;
        }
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
        this.threshold = newCap >>> 1;
    }

    /**
     * Package-private diagnostic returning worst-case linear-probe displacement in the active hash
     * table.
     */
    int maxProbeDistance() {
        if (!tableActive || keys == null) {
            return 0;
        }
        int m = mask;
        int worst = 0;
        for (int i = 0; i < keys.length; i++) {
            long k = keys[i];
            if (k != EMPTY) {
                int dist = (i - (mix(k) & m)) & m;
                if (dist > worst) {
                    worst = dist;
                }
            }
        }
        return worst;
    }

    private static int capacityFor(int expected) {
        int needed = Math.max(8, expected * 2);
        return Math.max(8, Integer.highestOneBit(needed - 1) << 1);
    }

    /**
     * Bijective SplitMix64 finalizer eliminating linear-probe clustering on packed spatial keys.
     */
    static int mix(long key) {
        long h = key;
        h ^= (h >>> 30);
        h *= 0xbf58476d1ce4e5b9L;
        h ^= (h >>> 27);
        h *= 0x94d049bb133111ebL;
        h ^= (h >>> 31);
        return (int) h;
    }
}
