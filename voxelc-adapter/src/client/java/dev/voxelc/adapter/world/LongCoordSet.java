package dev.voxelc.adapter.world;

import java.util.Arrays;

/** Zero-allocation primitive open-addressed {@code long} set replacing boxed {@code HashSet<Long>}. */
final class LongCoordSet {

    private static final long EMPTY = Long.MIN_VALUE;
    private long[] keys;
    private int mask;
    private int size;
    private int resizeThreshold;

    LongCoordSet(int initialCapacityPow2) {
        int cap = Math.max(16, Integer.highestOneBit(Math.max(1, initialCapacityPow2 - 1)) << 1);
        this.keys = new long[cap];
        Arrays.fill(this.keys, EMPTY);
        this.mask = cap - 1;
        this.resizeThreshold = (cap * 3) / 4;
    }

    int size() {
        return size;
    }

    int slotCount() {
        return keys.length;
    }

    boolean isSlotOccupied(int slot) {
        return keys[slot] != EMPTY;
    }

    long slotKey(int slot) {
        return keys[slot];
    }

    void clear() {
        if (size > 0) {
            Arrays.fill(keys, EMPTY);
            size = 0;
        }
    }

    void add(long rawKey) {
        long k = rawKey == EMPTY ? EMPTY + 1L : rawKey;
        if (size >= resizeThreshold) {
            rehash(keys.length << 1);
        }
        int idx = mix(k) & mask;
        while (true) {
            long cur = keys[idx];
            if (cur == k) {
                return;
            }
            if (cur == EMPTY) {
                keys[idx] = k;
                size++;
                return;
            }
            idx = (idx + 1) & mask;
        }
    }

    boolean contains(long rawKey) {
        if (size == 0) {
            return false;
        }
        long k = rawKey == EMPTY ? EMPTY + 1L : rawKey;
        int idx = mix(k) & mask;
        while (true) {
            long cur = keys[idx];
            if (cur == k) {
                return true;
            }
            if (cur == EMPTY) {
                return false;
            }
            idx = (idx + 1) & mask;
        }
    }

    private void rehash(int newCap) {
        long[] old = keys;
        keys = new long[newCap];
        Arrays.fill(keys, EMPTY);
        mask = newCap - 1;
        resizeThreshold = (newCap * 3) / 4;
        size = 0;
        for (long k : old) {
            if (k != EMPTY) {
                int idx = mix(k) & mask;
                while (keys[idx] != EMPTY) {
                    idx = (idx + 1) & mask;
                }
                keys[idx] = k;
                size++;
            }
        }
    }

    private static int mix(long x) {
        x ^= (x >>> 33);
        x *= 0xff51afd7ed558ccdL;
        x ^= (x >>> 33);
        return (int) x;
    }
}
