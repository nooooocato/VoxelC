package dev.voxelc.core.streaming;

import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single-writer (Render Thread) / lock-free multi-reader primitive open-addressed hash table
 * mapping 64-bit keys ({@link PackedNodeKey} or column keys) to 32-bit primitive values via a
 * seqlock.
 *
 * <p>Shared by both {@code columnTopTable} and {@code octantOpaqueTable} inside {@link
 * WorldSectionResidencyTable} so lock-free worker neighbor reads never duplicate seqlock logic.
 */
final class SeqlockedPrimitiveMap {

    private static final byte SLOT_EMPTY = 0;
    private static final byte SLOT_OCCUPIED = 1;
    private static final byte SLOT_TOMBSTONE = 2;

    private static final class BucketArrays {
        final long[] keys;
        final byte[] occupancy;
        final int[] values;
        final int mask;

        BucketArrays(int capacity) {
            this.keys = new long[capacity];
            this.occupancy = new byte[capacity];
            this.values = new int[capacity];
            this.mask = capacity - 1;
        }
    }

    private final AtomicLong writeSeq = new AtomicLong(0L);
    private final int defaultValue;
    private volatile BucketArrays table;
    private int size;
    private int usedSlots;

    SeqlockedPrimitiveMap(int initialCapacity, int defaultValue) {
        int cap = Integer.highestOneBit(Math.max(16, initialCapacity) - 1) << 1;
        this.table = new BucketArrays(cap);
        this.defaultValue = defaultValue;
    }

    void put(long key, int value) {
        long s = writeSeq.getPlain();
        writeSeq.setRelease(s + 1L);
        VarHandle.storeStoreFence();
        try {
            int idx = findOrInsertSlot(key);
            table.values[idx] = value;
        } finally {
            writeSeq.setRelease(s + 2L);
        }
    }

    int get(long key) {
        for (int attempt = 0; attempt < 64; attempt++) {
            long s1 = writeSeq.getAcquire();
            if ((s1 & 1L) != 0L) {
                Thread.onSpinWait();
                continue;
            }
            BucketArrays t = table;
            int slot = findSlot(t, key);
            int res = slot >= 0 ? t.values[slot] : defaultValue;
            VarHandle.loadLoadFence();
            if (s1 == writeSeq.getOpaque()) {
                return res;
            }
        }
        return defaultValue;
    }

    void remove(long key) {
        long s = writeSeq.getPlain();
        writeSeq.setRelease(s + 1L);
        VarHandle.storeStoreFence();
        try {
            BucketArrays t = table;
            int idx = findSlot(t, key);
            if (idx >= 0) {
                t.occupancy[idx] = SLOT_TOMBSTONE;
                t.keys[idx] = 0L;
                t.values[idx] = defaultValue;
                size--;
            }
        } finally {
            writeSeq.setRelease(s + 2L);
        }
    }

    void clear() {
        long s = writeSeq.getPlain();
        writeSeq.setRelease(s + 1L);
        VarHandle.storeStoreFence();
        try {
            BucketArrays t = table;
            Arrays.fill(t.occupancy, SLOT_EMPTY);
            Arrays.fill(t.keys, 0L);
            Arrays.fill(t.values, defaultValue);
            size = 0;
            usedSlots = 0;
        } finally {
            writeSeq.setRelease(s + 2L);
        }
    }

    private static int findSlot(BucketArrays t, long key) {
        byte[] occArr = t.occupancy;
        long[] keyArr = t.keys;
        int m = t.mask;
        int slot = WorldSectionResidencyTable.mixHash(key) & m;
        for (int probes = 0; probes <= m; probes++) {
            byte occ = occArr[slot];
            if (occ == SLOT_EMPTY) {
                return -1;
            }
            if (occ == SLOT_OCCUPIED && keyArr[slot] == key) {
                return slot;
            }
            slot = (slot + 1) & m;
        }
        return -1;
    }

    private int findOrInsertSlot(long key) {
        BucketArrays t = table;
        if ((usedSlots + 1) * 2 >= t.keys.length) {
            t = rehash(size * 3 >= t.keys.length ? t.keys.length * 2 : t.keys.length);
        }
        int m = t.mask;
        int slot = WorldSectionResidencyTable.mixHash(key) & m;
        int firstTombstone = -1;
        while (true) {
            byte occ = t.occupancy[slot];
            if (occ == SLOT_OCCUPIED && t.keys[slot] == key) {
                return slot;
            }
            if (occ == SLOT_TOMBSTONE && firstTombstone < 0) {
                firstTombstone = slot;
            } else if (occ == SLOT_EMPTY) {
                int target = firstTombstone >= 0 ? firstTombstone : slot;
                if (firstTombstone < 0) {
                    usedSlots++;
                }
                t.occupancy[target] = SLOT_OCCUPIED;
                t.keys[target] = key;
                t.values[target] = defaultValue;
                size++;
                return target;
            }
            slot = (slot + 1) & m;
        }
    }

    private BucketArrays rehash(int newCap) {
        BucketArrays old = table;
        BucketArrays next = new BucketArrays(newCap);
        int newSize = 0;
        for (int i = 0; i < old.keys.length; i++) {
            if (old.occupancy[i] != SLOT_OCCUPIED) {
                continue;
            }
            int slot = WorldSectionResidencyTable.mixHash(old.keys[i]) & next.mask;
            while (next.occupancy[slot] != SLOT_EMPTY) {
                slot = (slot + 1) & next.mask;
            }
            next.occupancy[slot] = SLOT_OCCUPIED;
            next.keys[slot] = old.keys[i];
            next.values[slot] = old.values[i];
            newSize++;
        }
        this.table = next;
        this.size = newSize;
        this.usedSlots = newSize;
        return next;
    }
}
