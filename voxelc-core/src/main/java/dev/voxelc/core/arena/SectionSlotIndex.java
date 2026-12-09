package dev.voxelc.core.arena;

import java.util.Arrays;

/**
 * Zero-allocation primitive open-addressing hash map from packed section coordinates {@code (sx, sy, sz)}
 * to resident {@code sectionSlot} ({@code -1} when absent).
 */
final class SectionSlotIndex {

    private static final long EMPTY = Long.MIN_VALUE;
    private static final int ABSENT = -1;

    private long[] keys;
    private int[] values;
    private int mask;
    private int size;
    private int resizeThreshold;

    SectionSlotIndex(int initialCapacity) {
        int cap = Integer.highestOneBit(Math.max(16, initialCapacity) - 1) << 1;
        this.keys = new long[cap];
        this.values = new int[cap];
        Arrays.fill(this.keys, EMPTY);
        Arrays.fill(this.values, ABSENT);
        this.mask = cap - 1;
        this.resizeThreshold = (cap * 3) / 4;
    }

    static long pack(int sx, int sy, int sz) {
        long px = ((long) sx & 0x3FFFFFL) << 42;
        long pz = ((long) sz & 0x3FFFFFL) << 20;
        long py = (long) sy & 0xFFFFFL;
        long packed = px | pz | py;
        return packed == EMPTY ? EMPTY + 1L : packed;
    }

    int getSlot(int sx, int sy, int sz) {
        long k = pack(sx, sy, sz);
        int idx = mix(k) & mask;
        while (true) {
            long cur = keys[idx];
            if (cur == k) {
                return values[idx];
            }
            if (cur == EMPTY) {
                return ABSENT;
            }
            idx = (idx + 1) & mask;
        }
    }

    void put(int sx, int sy, int sz, int slot) {
        if (size >= resizeThreshold) {
            rehash(keys.length << 1);
        }
        long k = pack(sx, sy, sz);
        int idx = mix(k) & mask;
        while (true) {
            long cur = keys[idx];
            if (cur == EMPTY) {
                keys[idx] = k;
                values[idx] = slot;
                size++;
                return;
            }
            if (cur == k) {
                values[idx] = slot;
                return;
            }
            idx = (idx + 1) & mask;
        }
    }

    void remove(int sx, int sy, int sz) {
        long k = pack(sx, sy, sz);
        int idx = mix(k) & mask;
        while (true) {
            long cur = keys[idx];
            if (cur == EMPTY) {
                return;
            }
            if (cur == k) {
                shiftDelete(idx);
                size--;
                return;
            }
            idx = (idx + 1) & mask;
        }
    }

    void clear() {
        Arrays.fill(keys, EMPTY);
        Arrays.fill(values, ABSENT);
        size = 0;
    }

    void stampValuesIntoWindow(
            int winMinX, int winMinY, int winMinZ, int dimXz, int dimY,
            int targetValueMatch, int[] outWindow, int stampValue) {
        if (size == 0) {
            return;
        }
        int slice = dimXz * dimXz;
        for (int i = 0; i < keys.length; i++) {
            long k = keys[i];
            if (k == EMPTY || values[i] != targetValueMatch) {
                continue;
            }
            int sx = (int) (k >> 42);
            int sz = (int) ((k << 22) >> 42);
            int sy = (int) ((k << 44) >> 44);
            int lx = sx - winMinX;
            int ly = sy - winMinY;
            int lz = sz - winMinZ;
            if ((lx | ly | lz) >= 0 && lx < dimXz && ly < dimY && lz < dimXz) {
                int idx = ly * slice + lz * dimXz + lx;
                if (outWindow[idx] == ABSENT) {
                    outWindow[idx] = stampValue;
                }
            }
        }
    }

    private void shiftDelete(int pos) {
        int last = pos;
        int cur = (pos + 1) & mask;
        while (keys[cur] != EMPTY) {
            int home = mix(keys[cur]) & mask;
            if ((cur > last && (home <= last || home > cur))
                    || (cur < last && (home <= last && home > cur))) {
                keys[last] = keys[cur];
                values[last] = values[cur];
                last = cur;
            }
            cur = (cur + 1) & mask;
        }
        keys[last] = EMPTY;
        values[last] = ABSENT;
    }

    private void rehash(int newCap) {
        long[] oldKeys = keys;
        int[] oldValues = values;
        keys = new long[newCap];
        values = new int[newCap];
        Arrays.fill(keys, EMPTY);
        Arrays.fill(values, ABSENT);
        mask = newCap - 1;
        resizeThreshold = (newCap * 3) / 4;
        size = 0;
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldKeys[i] != EMPTY) {
                long k = oldKeys[i];
                int idx = mix(k) & mask;
                while (keys[idx] != EMPTY) {
                    idx = (idx + 1) & mask;
                }
                keys[idx] = k;
                values[idx] = oldValues[i];
                size++;
            }
        }
    }

    int size() {
        return size;
    }

    private static int mix(long k) {
        k ^= (k >>> 33);
        k *= 0xff51afd7ed558ccdL;
        k ^= (k >>> 33);
        return (int) k;
    }
}
