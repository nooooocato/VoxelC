package dev.voxelc.lod.control;

import java.util.Arrays;

/**
 * Pure-JDK open-addressing primitive {@code long -> long} hash map for zero-autoboxing quarantine
 * expiry tracking inside {@link PyramidResidencyCache}.
 */
final class PrimitiveLongLongMap {

    private static final long EMPTY = Long.MIN_VALUE;

    private long[] keys;
    private long[] values;
    private int mask;
    private int size;
    private boolean hasEmptySentinel;
    private long sentinelValue;

    PrimitiveLongLongMap(int expectedElements) {
        int cap = capacityFor(expectedElements);
        this.keys = new long[cap];
        this.values = new long[cap];
        Arrays.fill(this.keys, EMPTY);
        this.mask = cap - 1;
    }

    int size() {
        return size;
    }

    boolean isEmpty() {
        return size == 0;
    }

    boolean containsKey(long key) {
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

    long getOrDefault(long key, long defaultValue) {
        if (size == 0) {
            return defaultValue;
        }
        if (key == EMPTY) {
            return hasEmptySentinel ? sentinelValue : defaultValue;
        }
        long[] ks = keys;
        int m = mask;
        int slot = mix(key) & m;
        while (true) {
            long k = ks[slot];
            if (k == key) {
                return values[slot];
            }
            if (k == EMPTY) {
                return defaultValue;
            }
            slot = (slot + 1) & m;
        }
    }

    void put(long key, long value) {
        if (key == EMPTY) {
            if (!hasEmptySentinel) {
                hasEmptySentinel = true;
                size++;
            }
            sentinelValue = value;
            return;
        }
        if ((size + 1) * 2 >= keys.length) {
            rehash(keys.length * 2);
        }
        long[] ks = keys;
        long[] vs = values;
        int m = mask;
        int slot = mix(key) & m;
        while (true) {
            long k = ks[slot];
            if (k == key) {
                vs[slot] = value;
                return;
            }
            if (k == EMPTY) {
                ks[slot] = key;
                vs[slot] = value;
                size++;
                return;
            }
            slot = (slot + 1) & m;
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
            if (k == key) {
                deleteAtSlot(slot, ks, values, m);
                size--;
                return true;
            }
            if (k == EMPTY) {
                return false;
            }
            slot = (slot + 1) & m;
        }
    }

    /** Removes all entries whose value is {@code <= threshold} and returns the count removed. */
    int removeValuesAtMost(long threshold) {
        if (size == 0) {
            return 0;
        }
        int removed = 0;
        if (hasEmptySentinel && sentinelValue <= threshold) {
            hasEmptySentinel = false;
            size--;
            removed++;
        }
        long[] ks = keys;
        long[] vs = values;
        int m = mask;
        int i = 0;
        while (i < ks.length) {
            long k = ks[i];
            if (k != EMPTY && vs[i] <= threshold) {
                deleteAtSlot(i, ks, vs, m);
                size--;
                removed++;
                // Re-check same slot because backward shift may have moved another entry here.
                continue;
            }
            i++;
        }
        return removed;
    }

    void clear() {
        if (size == 0) {
            return;
        }
        Arrays.fill(keys, EMPTY);
        hasEmptySentinel = false;
        size = 0;
    }

    private static void deleteAtSlot(int startSlot, long[] ks, long[] vs, int m) {
        int cur = startSlot;
        int next = (cur + 1) & m;
        while (ks[next] != EMPTY) {
            int home = mix(ks[next]) & m;
            if (((next - home) & m) >= ((next - cur) & m)) {
                ks[cur] = ks[next];
                vs[cur] = vs[next];
                cur = next;
            }
            next = (next + 1) & m;
        }
        ks[cur] = EMPTY;
    }

    private void rehash(int newCap) {
        long[] oldK = keys;
        long[] oldV = values;
        long[] nextK = new long[newCap];
        long[] nextV = new long[newCap];
        Arrays.fill(nextK, EMPTY);
        int m = newCap - 1;
        for (int i = 0; i < oldK.length; i++) {
            long k = oldK[i];
            if (k != EMPTY) {
                int slot = mix(k) & m;
                while (nextK[slot] != EMPTY) {
                    slot = (slot + 1) & m;
                }
                nextK[slot] = k;
                nextV[slot] = oldV[i];
            }
        }
        this.keys = nextK;
        this.values = nextV;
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
