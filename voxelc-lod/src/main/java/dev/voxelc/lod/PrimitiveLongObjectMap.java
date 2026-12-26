package dev.voxelc.lod;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.LongFunction;

/**
 * Lock-free read, copy-on-write primitive {@code long -> V} open-addressing map for hot
 * Render-Thread lookup tables ({@code pages}, {@code superNodePages}, and quadrant section indexes)
 * with zero {@link Long} autoboxing on reads.
 *
 * <p>Optimized for read-heavy tables (dozens to a few thousand entries) where mutations occur
 * rarely on background I/O or chunk-unload threads while the Render Thread executes thousands of
 * lookups per frame.
 */
public final class PrimitiveLongObjectMap<V> {

    private static final long EMPTY_SLOT = Long.MIN_VALUE;

    @SuppressWarnings("unchecked")
    private static final Table<?> EMPTY_TABLE =
            new Table<>(new long[0], new Object[0], 0, 0, false, null, List.of());

    private static final class Table<V> {
        final long[] keys;
        final Object[] values;
        final int mask;
        final int size;
        final boolean hasSentinel;
        final V sentinelValue;
        final List<V> valuesList;

        Table(
                long[] keys,
                Object[] values,
                int mask,
                int size,
                boolean hasSentinel,
                V sentinelValue,
                List<V> valuesList) {
            this.keys = keys;
            this.values = values;
            this.mask = mask;
            this.size = size;
            this.hasSentinel = hasSentinel;
            this.sentinelValue = sentinelValue;
            this.valuesList = valuesList;
        }

        @SuppressWarnings("unchecked")
        V get(long key) {
            if (size == 0) {
                return null;
            }
            if (key == EMPTY_SLOT) {
                return hasSentinel ? sentinelValue : null;
            }
            long[] ks = keys;
            int m = mask;
            int slot = mix(key) & m;
            while (true) {
                long k = ks[slot];
                if (k == key) {
                    return (V) values[slot];
                }
                if (k == EMPTY_SLOT) {
                    return null;
                }
                slot = (slot + 1) & m;
            }
        }
    }

    private final Object writeLock = new Object();

    @SuppressWarnings("unchecked")
    private volatile Table<V> table = (Table<V>) EMPTY_TABLE;

    /** Wait-free, zero-allocation primitive lookup. */
    public V get(long key) {
        return table.get(key);
    }

    /** Wait-free, zero-allocation primitive containment check. */
    public boolean containsKey(long key) {
        return table.get(key) != null;
    }

    /** Wait-free current entry count. */
    public int size() {
        return table.size;
    }

    /** Wait-free emptiness check. */
    public boolean isEmpty() {
        return table.size == 0;
    }

    /** Wait-free, zero-allocation immutable snapshot of all current values. */
    public List<V> values() {
        return table.valuesList;
    }

    /** Returns a snapshot primitive array of all current keys. */
    public long[] keysSnapshot() {
        Table<V> t = this.table;
        if (t.size == 0) {
            return new long[0];
        }
        long[] out = new long[t.size];
        int idx = 0;
        if (t.hasSentinel) {
            out[idx++] = EMPTY_SLOT;
        }
        long[] ks = t.keys;
        for (int i = 0; i < ks.length; i++) {
            long k = ks[i];
            if (k != EMPTY_SLOT) {
                out[idx++] = k;
            }
        }
        return idx == out.length ? out : Arrays.copyOf(out, idx);
    }

    /** Inserts or replaces {@code key -> value} atomically. */
    public V put(long key, V value) {
        Objects.requireNonNull(value, "value");
        synchronized (writeLock) {
            Table<V> cur = this.table;
            V prev = cur.get(key);
            this.table = buildWithPut(cur, key, value, prev != null);
            return prev;
        }
    }

    /** Returns the existing value for {@code key}, or atomically computes and inserts one. */
    public V computeIfAbsent(long key, LongFunction<V> mappingFunction) {
        V fast = table.get(key);
        if (fast != null) {
            return fast;
        }
        Objects.requireNonNull(mappingFunction, "mappingFunction");
        synchronized (writeLock) {
            Table<V> cur = this.table;
            V existing = cur.get(key);
            if (existing != null) {
                return existing;
            }
            V created = mappingFunction.apply(key);
            if (created == null) {
                return null;
            }
            this.table = buildWithPut(cur, key, created, false);
            return created;
        }
    }

    /** Removes {@code key} atomically if present and returns the previous value. */
    public V remove(long key) {
        if (table.get(key) == null) {
            return null;
        }
        synchronized (writeLock) {
            Table<V> cur = this.table;
            V prev = cur.get(key);
            if (prev == null) {
                return null;
            }
            if (cur.size == 1) {
                clearLocked();
                return prev;
            }
            this.table = buildWithRemove(cur, key);
            return prev;
        }
    }

    /**
     * Removes up to {@code count} keys from {@code keys[0..count)} under a single lock acquisition
     * and a single copy-on-write {@link Table} rebuild (eliminating per-key table clones during
     * cache trims).
     *
     * @return exact number of previously-present keys removed
     */
    public int removeBatch(long[] keys, int count) {
        if (keys == null || count <= 0 || this.table.size == 0) {
            return 0;
        }
        int limit = Math.min(count, keys.length);
        synchronized (writeLock) {
            Table<V> cur = this.table;
            if (cur.size == 0) {
                return 0;
            }
            int killCap = tableCapacityFor(limit);
            long[] killSet = new long[killCap];
            Arrays.fill(killSet, EMPTY_SLOT);
            int killMask = killCap - 1;
            boolean killSent = false;
            int removed = 0;
            for (int i = 0; i < limit; i++) {
                long k = keys[i];
                if (cur.get(k) == null) {
                    continue;
                }
                if (k == EMPTY_SLOT) {
                    if (!killSent) {
                        killSent = true;
                        removed++;
                    }
                } else if (insertKeyIntoSet(killSet, killMask, k)) {
                    removed++;
                }
            }
            if (removed == 0) {
                return 0;
            }
            if (removed >= cur.size) {
                clearLocked();
                return cur.size;
            }
            this.table = buildWithRemoveBatch(cur, killSet, killMask, killSent, removed);
            return removed;
        }
    }

    /** Replaces the entire table contents in a single atomic publication (O(n) batch rebuild). */
    public void replaceAll(long[] batchKeys, Object[] batchValues, int count) {
        synchronized (writeLock) {
            if (count <= 0) {
                clearLocked();
                return;
            }
            int cap = tableCapacityFor(count);
            long[] ks = new long[cap];
            Arrays.fill(ks, EMPTY_SLOT);
            Object[] vs = new Object[cap];
            int mask = cap - 1;
            boolean hasSent = false;
            V sentVal = null;
            int unique = 0;
            for (int i = 0; i < count; i++) {
                long k = batchKeys[i];
                @SuppressWarnings("unchecked")
                V v = (V) batchValues[i];
                if (v == null) {
                    continue;
                }
                if (k == EMPTY_SLOT) {
                    if (!hasSent) {
                        unique++;
                    }
                    hasSent = true;
                    sentVal = v;
                } else {
                    if (insertIntoArrays(ks, vs, mask, k, v)) {
                        unique++;
                    }
                }
            }
            this.table = finalizeTable(ks, vs, mask, unique, hasSent, sentVal);
        }
    }

    /** Clears all entries atomically. */
    public void clear() {
        synchronized (writeLock) {
            clearLocked();
        }
    }

    @SuppressWarnings("unchecked")
    private void clearLocked() {
        this.table = (Table<V>) EMPTY_TABLE;
    }

    private Table<V> buildWithPut(Table<V> cur, long key, V value, boolean replacing) {
        int newSize = replacing ? cur.size : (cur.size + 1);
        int cap = tableCapacityFor(newSize);
        long[] ks = new long[cap];
        Arrays.fill(ks, EMPTY_SLOT);
        Object[] vs = new Object[cap];
        int mask = cap - 1;
        boolean hasSent = cur.hasSentinel;
        V sentVal = cur.sentinelValue;
        long[] oldKeys = cur.keys;
        Object[] oldVals = cur.values;
        for (int i = 0; i < oldKeys.length; i++) {
            long k = oldKeys[i];
            if (k != EMPTY_SLOT) {
                insertIntoArrays(ks, vs, mask, k, oldVals[i]);
            }
        }
        if (key == EMPTY_SLOT) {
            hasSent = true;
            sentVal = value;
        } else {
            insertIntoArrays(ks, vs, mask, key, value);
        }
        return finalizeTable(ks, vs, mask, newSize, hasSent, sentVal);
    }

    private Table<V> buildWithRemove(Table<V> cur, long key) {
        int newSize = cur.size - 1;
        int cap = tableCapacityFor(newSize);
        long[] ks = new long[cap];
        Arrays.fill(ks, EMPTY_SLOT);
        Object[] vs = new Object[cap];
        int mask = cap - 1;
        boolean hasSent = cur.hasSentinel && key != EMPTY_SLOT;
        V sentVal = hasSent ? cur.sentinelValue : null;
        long[] oldKeys = cur.keys;
        Object[] oldVals = cur.values;
        for (int i = 0; i < oldKeys.length; i++) {
            long k = oldKeys[i];
            if (k != EMPTY_SLOT && k != key) {
                insertIntoArrays(ks, vs, mask, k, oldVals[i]);
            }
        }
        return finalizeTable(ks, vs, mask, newSize, hasSent, sentVal);
    }

    private Table<V> buildWithRemoveBatch(
            Table<V> cur, long[] killSet, int killMask, boolean killSent, int removedCount) {
        int newSize = cur.size - removedCount;
        int cap = tableCapacityFor(newSize);
        long[] ks = new long[cap];
        Arrays.fill(ks, EMPTY_SLOT);
        Object[] vs = new Object[cap];
        int mask = cap - 1;
        boolean hasSent = cur.hasSentinel && !killSent;
        V sentVal = hasSent ? cur.sentinelValue : null;
        long[] oldKeys = cur.keys;
        Object[] oldVals = cur.values;
        for (int i = 0; i < oldKeys.length; i++) {
            long k = oldKeys[i];
            if (k != EMPTY_SLOT && !containsKeyInSet(killSet, killMask, k)) {
                insertIntoArrays(ks, vs, mask, k, oldVals[i]);
            }
        }
        return finalizeTable(ks, vs, mask, newSize, hasSent, sentVal);
    }

    private static boolean insertKeyIntoSet(long[] set, int mask, long key) {
        int slot = mix(key) & mask;
        while (true) {
            long existing = set[slot];
            if (existing == EMPTY_SLOT) {
                set[slot] = key;
                return true;
            }
            if (existing == key) {
                return false;
            }
            slot = (slot + 1) & mask;
        }
    }

    private static boolean containsKeyInSet(long[] set, int mask, long key) {
        int slot = mix(key) & mask;
        while (true) {
            long existing = set[slot];
            if (existing == key) {
                return true;
            }
            if (existing == EMPTY_SLOT) {
                return false;
            }
            slot = (slot + 1) & mask;
        }
    }

    @SuppressWarnings("unchecked")
    private Table<V> finalizeTable(
            long[] ks, Object[] vs, int mask, int size, boolean hasSent, V sentVal) {
        List<V> list = new ArrayList<>(size);
        if (hasSent && sentVal != null) {
            list.add(sentVal);
        }
        for (int i = 0; i < ks.length; i++) {
            if (ks[i] != EMPTY_SLOT) {
                list.add((V) vs[i]);
            }
        }
        return new Table<>(ks, vs, mask, size, hasSent, sentVal, List.copyOf(list));
    }

    private static boolean insertIntoArrays(
            long[] ks, Object[] vs, int mask, long key, Object value) {
        int slot = mix(key) & mask;
        while (true) {
            long existing = ks[slot];
            if (existing == EMPTY_SLOT) {
                ks[slot] = key;
                vs[slot] = value;
                return true;
            }
            if (existing == key) {
                vs[slot] = value;
                return false;
            }
            slot = (slot + 1) & mask;
        }
    }

    private static int tableCapacityFor(int size) {
        int needed = Math.max(8, size * 2);
        int cap = Integer.highestOneBit(needed - 1) << 1;
        return Math.max(8, cap);
    }

    private static int mix(long key) {
        long h = key ^ (key >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        return (int) h;
    }
}
