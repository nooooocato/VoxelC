package dev.voxelc.core.arena;

import java.util.Map;
import java.util.TreeMap;

/**
 * Best-fit coalescing slot allocator for GPU arena pools (Spec Sections 4.2 and 5.3).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Zero-slot requests ({@code count == 0}) return {@code 0} without consuming capacity.</li>
 *   <li>Freed spans coalesce with adjacent free spans in O(log F) time.</li>
 *   <li>{@link #activeBound()} automatically shrinks when tail allocations are freed.</li>
 * </ul>
 */
public final class RegionArenaAllocator {

    private final int capacity;
    private final TreeMap<Integer, Integer> freeByOffset = new TreeMap<>();
    private int usedSlots;

    /**
     * Creates an empty allocator with the given slot capacity.
     *
     * @param capacity total number of slots ({@code > 0})
     */
    public RegionArenaAllocator(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be > 0, got " + capacity);
        }
        this.capacity = capacity;
        reset();
    }

    /**
     * Allocates {@code count} contiguous slots using best-fit selection (tie-break: lowest offset).
     *
     * @param count number of slots to allocate ({@code >= 0})
     * @return starting slot offset, {@code 0} when {@code count == 0}, or {@code -1} if insufficient space
     */
    public int allocate(int count) {
        if (count < 0) {
            throw new IllegalArgumentException("count must be >= 0, got " + count);
        }
        if (count == 0) {
            return 0;
        }
        int bestOffset = -1;
        int bestLength = Integer.MAX_VALUE;
        for (Map.Entry<Integer, Integer> entry : freeByOffset.entrySet()) {
            int len = entry.getValue();
            if (len >= count && len < bestLength) {
                bestOffset = entry.getKey();
                bestLength = len;
                if (len == count) {
                    break;
                }
            }
        }
        if (bestOffset < 0) {
            return -1;
        }
        freeByOffset.remove(bestOffset);
        int remainder = bestLength - count;
        if (remainder > 0) {
            freeByOffset.put(bestOffset + count, remainder);
        }
        usedSlots += count;
        return bestOffset;
    }

    /**
     * Frees {@code count} contiguous slots starting at {@code offset} and coalesces neighbors.
     *
     * @param offset starting slot offset
     * @param count  number of slots ({@code 0} is a no-op)
     */
    public void free(int offset, int count) {
        freeAndMergedLength(offset, count);
    }

    /**
     * Frees {@code count} contiguous slots starting at {@code offset}, coalesces adjacent free
     * spans, and returns the resulting contiguous merged free-span length (or {@code 0} if {@code count == 0}).
     *
     * @param offset starting slot offset
     * @param count  number of slots ({@code 0} is a no-op)
     * @return length of the coalesced free span containing {@code offset}
     */
    public int freeAndMergedLength(int offset, int count) {
        if (count < 0) {
            throw new IllegalArgumentException("count must be >= 0, got " + count);
        }
        if (count == 0) {
            return 0;
        }
        if (offset < 0 || offset > capacity - count) {
            throw new IndexOutOfBoundsException(
                    "Invalid free span [" + offset + ", " + (offset + count) + ") for capacity " + capacity);
        }

        int mergedStart = offset;
        int mergedLen = count;

        Map.Entry<Integer, Integer> prev = freeByOffset.floorEntry(mergedStart);
        if (prev != null) {
            int prevEnd = prev.getKey() + prev.getValue();
            if (prevEnd > mergedStart) {
                throw new IllegalArgumentException("Double-free detected overlapping offset " + mergedStart);
            }
            if (prevEnd == mergedStart) {
                mergedStart = prev.getKey();
                mergedLen += prev.getValue();
                freeByOffset.remove(prev.getKey());
            }
        }

        Map.Entry<Integer, Integer> next = freeByOffset.ceilingEntry(offset);
        if (next != null) {
            int mergedEnd = mergedStart + mergedLen;
            if (next.getKey() < mergedEnd) {
                throw new IllegalArgumentException("Double-free detected overlapping offset " + next.getKey());
            }
            if (next.getKey() == mergedEnd) {
                mergedLen += next.getValue();
                freeByOffset.remove(next.getKey());
            }
        }

        freeByOffset.put(mergedStart, mergedLen);
        usedSlots -= count;
        return mergedLen;
    }

    /**
     * Returns the exclusive upper bound of allocated slots (shrinks when tail slots are freed).
     *
     * @return exclusive active slot bound in {@code [0, capacity]}
     */
    public int activeBound() {
        if (usedSlots == 0) {
            return 0;
        }
        Map.Entry<Integer, Integer> last = freeByOffset.lastEntry();
        if (last != null && last.getKey() + last.getValue() == capacity) {
            return last.getKey();
        }
        return capacity;
    }

    /** @return total slot capacity. */
    public int capacity() {
        return capacity;
    }

    /** @return number of currently allocated slots. */
    public int usedSlots() {
        return usedSlots;
    }

    /** @return number of currently free slots. */
    public int freeSlots() {
        return capacity - usedSlots;
    }

    /** @return number of coalesced free spans. */
    public int freeBlockCount() {
        return freeByOffset.size();
    }

    /** Resets the allocator to completely empty. */
    public void reset() {
        freeByOffset.clear();
        freeByOffset.put(0, capacity);
        usedSlots = 0;
    }
}
