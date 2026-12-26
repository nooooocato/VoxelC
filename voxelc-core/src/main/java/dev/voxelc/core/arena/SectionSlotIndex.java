package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.Arrays;

/**
 * Zero-allocation primitive open-addressing hash map from 55-bit {@link PackedNodeKey} (or {@code
 * LOD 0} section coordinates) to resident {@code sectionSlot} ({@code -1} when absent).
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
        return PackedNodeKey.packLod0(sx, sy, sz);
    }

    int getSlot(long nodeKey) {
        long k = normalizeKey(nodeKey);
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

    int getSlot(int sx, int sy, int sz) {
        return getSlot(PackedNodeKey.packLod0(sx, sy, sz));
    }

    void put(long nodeKey, int slot) {
        if (size >= resizeThreshold) {
            rehash(keys.length << 1);
        }
        long k = normalizeKey(nodeKey);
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

    void put(int sx, int sy, int sz, int slot) {
        put(PackedNodeKey.packLod0(sx, sy, sz), slot);
    }

    void remove(long nodeKey) {
        long k = normalizeKey(nodeKey);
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

    void remove(int sx, int sy, int sz) {
        remove(PackedNodeKey.packLod0(sx, sy, sz));
    }

    private static long normalizeKey(long nodeKey) {
        return nodeKey == EMPTY ? EMPTY + 1L : nodeKey;
    }

    void clear() {
        Arrays.fill(keys, EMPTY);
        Arrays.fill(values, ABSENT);
        size = 0;
    }

    /**
     * Removes entries farther than {@code maxDist} and shrinks backing arrays to prevent
     * long-flight leaks.
     */
    int pruneOutsideChebyshev(VmaRegionArena.SectionCoordToInt distFn, int maxDist) {
        if (size == 0) {
            return 0;
        }
        int removed = 0;
        int i = 0;
        while (i < keys.length) {
            long k = keys[i];
            if (k != EMPTY
                    && PackedNodeKey.nodeShift(k) == 0
                    && distFn.applyAsInt(
                                    PackedNodeKey.nx(k), PackedNodeKey.ny(k), PackedNodeKey.nz(k))
                            > maxDist) {
                shiftDelete(i);
                size--;
                removed++;
                continue; // Re-inspect slot i since shiftDelete may have moved a successor into i.
            }
            i++;
        }
        if (keys.length > 8192 && size < (keys.length >>> 3)) {
            int targetCap = 4096;
            while (targetCap < size * 4) {
                targetCap <<= 1;
            }
            rehash(targetCap);
        }
        return removed;
    }

    void stampValuesIntoWindow(
            int winMinX,
            int winMinY,
            int winMinZ,
            int dimXz,
            int dimY,
            int targetValueMatch,
            int[] outWindow,
            int stampValue) {
        if (size == 0) {
            return;
        }
        int slice = dimXz * dimXz;
        for (int i = 0; i < keys.length; i++) {
            long k = keys[i];
            if (k == EMPTY || values[i] != targetValueMatch || PackedNodeKey.nodeShift(k) != 0) {
                continue;
            }
            int sx = PackedNodeKey.nx(k);
            int sz = PackedNodeKey.nz(k);
            int sy = PackedNodeKey.ny(k);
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
