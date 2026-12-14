package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.QuadtreeTileNode;

import java.util.Arrays;
import java.util.Objects;

/**
 * Zero-boxing primitive {@code long -> QuadtreeTileNode} open-addressed map replacing
 * {@code HashMap<Long, QuadtreeTileNode>} on the Render Thread.
 *
 * <p>Supports all {@code 2^64} {@code long} keys (handling {@code Long.MIN_VALUE} in a dedicated
 * side slot), tombstone-safe removal during slot scans, and strictly {@code 0 B} allocation on
 * lookup and iteration.
 */
final class LongTileNodeMap {

    private static final long EMPTY = Long.MIN_VALUE;

    private long[] keys;
    private QuadtreeTileNode[] values;
    private int mask;
    private int size;
    private int usedSlots;
    private int resizeThreshold;
    private boolean hasMinKey;
    private QuadtreeTileNode minKeyValue;

    LongTileNodeMap(int initialCapacityPow2) {
        int cap = Math.max(16, Integer.highestOneBit(Math.max(1, initialCapacityPow2 - 1)) << 1);
        this.keys = new long[cap];
        Arrays.fill(this.keys, EMPTY);
        this.values = new QuadtreeTileNode[cap];
        this.mask = cap - 1;
        this.resizeThreshold = (cap * 3) / 4;
    }

    int size() {
        return size;
    }

    /** Total scannable slot count ({@code [0 .. slotCount() - 1]}), including the {@code Long.MIN_VALUE} slot. */
    int slotCount() {
        return values.length + 1;
    }

    /** Returns the resident node at scan {@code slot}, or {@code null} if empty/tombstoned. */
    QuadtreeTileNode valueAt(int slot) {
        return slot < values.length ? values[slot] : minKeyValue;
    }

    /** Removes the entry at scan {@code slot} safely during an index loop (0 iterator allocation). */
    void removeAt(int slot) {
        if (slot < values.length) {
            if (values[slot] != null) {
                values[slot] = null;
                size--;
            }
        } else if (hasMinKey) {
            hasMinKey = false;
            minKeyValue = null;
            size--;
        }
    }

    QuadtreeTileNode get(long key) {
        if (size == 0) {
            return null;
        }
        if (key == EMPTY) {
            return hasMinKey ? minKeyValue : null;
        }
        long[] ks = this.keys;
        int m = this.mask;
        int idx = mix(key) & m;
        while (true) {
            long k = ks[idx];
            if (k == key) {
                return values[idx];
            }
            if (k == EMPTY) {
                return null;
            }
            idx = (idx + 1) & m;
        }
    }

    QuadtreeTileNode put(long key, QuadtreeTileNode value) {
        Objects.requireNonNull(value, "value");
        if (key == EMPTY) {
            QuadtreeTileNode prev = minKeyValue;
            if (!hasMinKey) {
                hasMinKey = true;
                size++;
            }
            minKeyValue = value;
            return prev;
        }
        if (usedSlots >= resizeThreshold) {
            int nextCap = (size + 1) * 2 >= keys.length ? (keys.length << 1) : keys.length;
            rehash(nextCap);
        }
        int idx = mix(key) & mask;
        while (true) {
            long k = keys[idx];
            if (k == EMPTY) {
                keys[idx] = key;
                values[idx] = value;
                usedSlots++;
                size++;
                return null;
            }
            if (k == key) {
                QuadtreeTileNode prev = values[idx];
                values[idx] = value;
                if (prev == null) {
                    size++;
                }
                return prev;
            }
            idx = (idx + 1) & mask;
        }
    }

    void clear() {
        if (usedSlots > 0) {
            Arrays.fill(keys, EMPTY);
            Arrays.fill(values, null);
            usedSlots = 0;
        }
        hasMinKey = false;
        minKeyValue = null;
        size = 0;
    }

    private void rehash(int newCap) {
        long[] oldK = keys;
        QuadtreeTileNode[] oldV = values;
        keys = new long[newCap];
        Arrays.fill(keys, EMPTY);
        values = new QuadtreeTileNode[newCap];
        mask = newCap - 1;
        resizeThreshold = (newCap * 3) / 4;
        int live = 0;
        for (int i = 0; i < oldK.length; i++) {
            long k = oldK[i];
            QuadtreeTileNode v = oldV[i];
            if (k != EMPTY && v != null) {
                int idx = mix(k) & mask;
                while (keys[idx] != EMPTY) {
                    idx = (idx + 1) & mask;
                }
                keys[idx] = k;
                values[idx] = v;
                live++;
            }
        }
        usedSlots = live;
        size = live + (hasMinKey ? 1 : 0);
    }

    private static int mix(long x) {
        x ^= (x >>> 33);
        x *= 0xff51afd7ed558ccdL;
        x ^= (x >>> 33);
        return (int) x;
    }
}
