package dev.voxelc.core.streaming;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single-writer (Render Thread) / lock-free multi-reader primitive open-addressed column table
 * mapping packed {@code (chunkX, chunkZ)} to {@code topNonAirSecY} via a seqlock.
 */
final class SeqlockedColumnTopTable {

    private static final byte SLOT_EMPTY = 0;
    private static final byte SLOT_OCCUPIED = 1;
    private static final byte SLOT_TOMBSTONE = 2;

    private static final class BucketArrays {
        final long[] keys;
        final byte[] occupancy;
        final short[] topSy;
        final int mask;

        BucketArrays(int capacity) {
            this.keys = new long[capacity];
            this.occupancy = new byte[capacity];
            this.topSy = new short[capacity];
            this.mask = capacity - 1;
        }
    }

    private final AtomicLong writeSeq = new AtomicLong(0L);
    private volatile BucketArrays table;
    private int size;
    private int usedSlots;

    SeqlockedColumnTopTable(int initialCapacity) {
        this.table = new BucketArrays(initialCapacity);
    }

    void put(long colKey, int topSecY) {
        long s = writeSeq.getPlain();
        writeSeq.setRelease(s + 1L);
        try {
            int idx = findOrInsertSlot(colKey);
            table.topSy[idx] = (short) Math.clamp(topSecY, Short.MIN_VALUE, Short.MAX_VALUE);
        } finally {
            writeSeq.setRelease(s + 2L);
        }
    }

    int get(long colKey) {
        for (int attempt = 0; attempt < 64; attempt++) {
            long s1 = writeSeq.getAcquire();
            if ((s1 & 1L) != 0L) {
                Thread.onSpinWait();
                continue;
            }
            BucketArrays t = table;
            int slot = findSlot(t, colKey);
            int res = slot >= 0 ? t.topSy[slot] : ChunkResidencyTable.UNKNOWN_TOP_SECTION_Y;
            if (s1 == writeSeq.getAcquire()) {
                return res;
            }
        }
        BucketArrays t = table;
        int slot = findSlot(t, colKey);
        return slot >= 0 ? t.topSy[slot] : ChunkResidencyTable.UNKNOWN_TOP_SECTION_Y;
    }

    void remove(long colKey) {
        long s = writeSeq.getPlain();
        writeSeq.setRelease(s + 1L);
        try {
            BucketArrays t = table;
            int idx = findSlot(t, colKey);
            if (idx >= 0) {
                t.occupancy[idx] = SLOT_TOMBSTONE;
                t.keys[idx] = 0L;
                t.topSy[idx] = 0;
                size--;
            }
        } finally {
            writeSeq.setRelease(s + 2L);
        }
    }

    void clear() {
        long s = writeSeq.getPlain();
        writeSeq.setRelease(s + 1L);
        try {
            BucketArrays t = table;
            Arrays.fill(t.occupancy, SLOT_EMPTY);
            Arrays.fill(t.keys, 0L);
            Arrays.fill(t.topSy, (short) 0);
            size = 0;
            usedSlots = 0;
        } finally {
            writeSeq.setRelease(s + 2L);
        }
    }

    private static int findSlot(BucketArrays t, long colKey) {
        int m = t.mask;
        int slot = ChunkResidencyTable.mixHash(colKey) & m;
        for (int probes = 0; probes <= m; probes++) {
            byte occ = t.occupancy[slot];
            if (occ == SLOT_EMPTY) {
                return -1;
            }
            if (occ == SLOT_OCCUPIED && t.keys[slot] == colKey) {
                return slot;
            }
            slot = (slot + 1) & m;
        }
        return -1;
    }

    private int findOrInsertSlot(long colKey) {
        BucketArrays t = table;
        if ((usedSlots + 1) * 10 >= t.keys.length * 7) {
            t = rehash(size * 2 >= t.keys.length ? t.keys.length * 2 : t.keys.length);
        }
        int m = t.mask;
        int slot = ChunkResidencyTable.mixHash(colKey) & m;
        int firstTombstone = -1;
        while (true) {
            byte occ = t.occupancy[slot];
            if (occ == SLOT_OCCUPIED && t.keys[slot] == colKey) {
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
                t.keys[target] = colKey;
                t.topSy[target] = 0;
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
            int slot = ChunkResidencyTable.mixHash(old.keys[i]) & next.mask;
            while (next.occupancy[slot] != SLOT_EMPTY) {
                slot = (slot + 1) & next.mask;
            }
            next.occupancy[slot] = SLOT_OCCUPIED;
            next.keys[slot] = old.keys[i];
            next.topSy[slot] = old.topSy[i];
            newSize++;
        }
        this.table = next;
        this.size = newSize;
        this.usedSlots = newSize;
        return next;
    }
}
