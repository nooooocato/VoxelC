package dev.voxelc.core.arena;

import java.util.Arrays;

/**
 * O(1) lowest-index primitive {@code long[]} bitset allocator for single-slot Arena V3 tables
 * ({@code SectionMeta}, {@code LightGrid}, {@code BiomePalette}), keeping {@link #activeBound()}
 * tightly packed with zero {@code TreeMap} or boxing overhead.
 */
final class BitsetSlotAllocator {

    private final int capacity;
    private final long[] freeWords;
    private int usedSlots;
    private int activeBound;

    BitsetSlotAllocator(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be > 0, got " + capacity);
        }
        this.capacity = capacity;
        this.freeWords = new long[(capacity + 63) >>> 6];
        reset();
    }

    int allocateOne() {
        for (int w = 0; w < freeWords.length; w++) {
            long word = freeWords[w];
            if (word != 0L) {
                int bit = Long.numberOfTrailingZeros(word);
                int slot = (w << 6) | bit;
                if (slot >= capacity) {
                    return -1;
                }
                freeWords[w] = word & ~(1L << bit);
                usedSlots++;
                if (slot + 1 > activeBound) {
                    activeBound = slot + 1;
                }
                return slot;
            }
        }
        return -1;
    }

    int freeOne(int slot) {
        if (slot < 0 || slot >= capacity) {
            throw new IndexOutOfBoundsException(
                    "Invalid slot " + slot + " for capacity " + capacity);
        }
        int w = slot >>> 6;
        long mask = 1L << (slot & 63);
        if ((freeWords[w] & mask) != 0L) {
            throw new IllegalArgumentException("Double-free detected for slot " + slot);
        }
        freeWords[w] |= mask;
        usedSlots--;
        if (slot + 1 == activeBound) {
            shrinkActiveBound();
        }
        return 1;
    }

    void reset() {
        Arrays.fill(freeWords, -1L);
        int tailBits = capacity & 63;
        if (tailBits != 0) {
            freeWords[freeWords.length - 1] = (1L << tailBits) - 1L;
        }
        usedSlots = 0;
        activeBound = 0;
    }

    int capacity() {
        return capacity;
    }

    int usedSlots() {
        return usedSlots;
    }

    int freeSlots() {
        return capacity - usedSlots;
    }

    int activeBound() {
        return activeBound;
    }

    private void shrinkActiveBound() {
        int slot = activeBound - 1;
        while (slot >= 0) {
            int w = slot >>> 6;
            long mask = 1L << (slot & 63);
            if ((freeWords[w] & mask) == 0L) {
                activeBound = slot + 1;
                return;
            }
            slot--;
        }
        activeBound = 0;
    }
}
