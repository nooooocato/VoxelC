package dev.voxelc.core.arena;

import java.util.Arrays;

/**
 * O(1) {@code 2^n} buddy size-class slab allocator for GPU Arena V3 geometry pools (FR-3).
 *
 * <p>Uses intrusive primitive doubly-linked free lists indexed by leaf slab plus a {@code long}
 * {@code nonEmptyClassMask} bitset ({@code Long.numberOfTrailingZeros}) for O(1) allocation,
 * O(1) buddy coalescing on free, zero boxing/GC, and zero external fragmentation across
 * 100,000+ continuous flight churn cycles.
 */
public final class SizeClassSlabAllocator {

    /** Production minimum slab granularity in Stream 0 voxel quads ({@code 64 = 2^6}). */
    public static final int MIN_SLAB_QUADS = 64;
    /** Finer minimum slab granularity for sparse Stream 1 general quads ({@code 16 = 2^4}). */
    public static final int GENERAL_MIN_SLAB_QUADS = 16;
    /** Maximum primary slab tier ({@code 65,536 = 2^16}, 11 tiers {@code 0..10}). */
    public static final int PRIMARY_CLASS_COUNT = 11;

    private static final int NONE = -1;
    private static final byte NOT_FREE = -1;

    private final int capacity;
    private final int minSlab;
    private final int minSlabShift;
    private final int leafCount;
    private final int maxOrder;
    private final int[] headByOrder;
    private final int[] prevFree;
    private final int[] nextFree;
    private final byte[] freeStartOrder;
    private final byte[] freeEndOrder;

    private long nonEmptyClassMask;
    private int usedSlots;
    private int activeBoundLeaves;

    /** Creates a buddy slab allocator using {@link #MIN_SLAB_QUADS} ({@code 64}) when {@code capacity >= 4096}, else {@code 1}. */
    public SizeClassSlabAllocator(int capacity) {
        this(capacity, capacity >= 4_096 ? MIN_SLAB_QUADS : 1);
    }

    /** Creates a buddy slab allocator with an explicit power-of-two {@code minSlabQuads} granularity. */
    public SizeClassSlabAllocator(int capacity, int minSlabQuads) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be > 0, got " + capacity);
        }
        if (minSlabQuads <= 0 || Integer.bitCount(minSlabQuads) != 1) {
            throw new IllegalArgumentException("minSlabQuads must be a power of two, got " + minSlabQuads);
        }
        int effectiveMinSlab = Math.min(minSlabQuads, Integer.highestOneBit(capacity));
        this.minSlab = effectiveMinSlab;
        this.minSlabShift = Integer.numberOfTrailingZeros(effectiveMinSlab);
        this.leafCount = capacity >>> this.minSlabShift;
        this.capacity = this.leafCount << this.minSlabShift;
        this.maxOrder = 31 - Integer.numberOfLeadingZeros(this.leafCount);
        this.headByOrder = new int[this.maxOrder + 1];
        this.prevFree = new int[this.leafCount];
        this.nextFree = new int[this.leafCount];
        this.freeStartOrder = new byte[this.leafCount];
        this.freeEndOrder = new byte[this.leafCount];
        reset();
    }

    /** Allocates a power-of-two slab covering {@code requestedCount} quads in O(1), or {@code -1} if full. */
    public int allocate(int requestedCount) {
        if (requestedCount < 0) {
            throw new IllegalArgumentException("requestedCount must be >= 0, got " + requestedCount);
        }
        if (requestedCount == 0) {
            return 0;
        }
        if (requestedCount > capacity) {
            return -1;
        }
        int targetOrder = orderForCount(requestedCount);
        if (targetOrder > maxOrder) {
            return -1;
        }
        long eligible = nonEmptyClassMask & (-1L << targetOrder);
        if (eligible == 0L) {
            return -1;
        }
        int availOrder = Long.numberOfTrailingZeros(eligible);
        int leaf = popHead(availOrder);
        // 3-tier directional buddy segregation for arenas with minSlab >= 16:
        //   - Tiny slabs (<= 256 quads): always split UPPER buddy -> pack from top down.
        //   - Medium slabs (512..2048 quads): split UPPER buddy out of >= 8192 blocks, LOWER below 8192.
        //   - Huge slabs (>= 4096 quads): always split LOWER buddy -> grow cleanly from 0 up.
        int targetQuads = (1 << targetOrder) << minSlabShift;
        boolean segregate = minSlab >= GENERAL_MIN_SLAB_QUADS;
        while (availOrder > targetOrder) {
            int availQuads = (1 << availOrder) << minSlabShift;
            availOrder--;
            int span = 1 << availOrder;
            boolean takeUpper = segregate && (targetQuads <= 256
                    || (targetQuads <= 2048 && availQuads >= 8_192));
            if (takeUpper) {
                pushHead(leaf, availOrder);
                leaf += span;
            } else {
                pushHead(leaf + span, availOrder);
            }
        }
        int slabLeaves = 1 << targetOrder;
        usedSlots += slabLeaves << minSlabShift;
        int endLeaf = leaf + slabLeaves;
        if (endLeaf > activeBoundLeaves) {
            activeBoundLeaves = endLeaf;
        }
        return leaf << minSlabShift;
    }

    /** Frees the slab allocated for {@code (offset, requestedCount)} and coalesces buddies in O(1). */
    public void free(int offset, int requestedCount) {
        freeAndMergedLength(offset, requestedCount);
    }

    /** Frees {@code (offset, requestedCount)}, coalesces buddies in O(1), and returns merged slab length in quads. */
    public int freeAndMergedLength(int offset, int requestedCount) {
        if (requestedCount < 0) {
            throw new IllegalArgumentException("requestedCount must be >= 0, got " + requestedCount);
        }
        if (requestedCount == 0) {
            return 0;
        }
        int order = orderForCount(requestedCount);
        int slabLeaves = 1 << order;
        int slabQuads = slabLeaves << minSlabShift;
        if (offset < 0 || (offset & (minSlab - 1)) != 0 || offset > capacity - slabQuads) {
            throw new IndexOutOfBoundsException(
                    "Invalid slab free [" + offset + ", " + (offset + slabQuads) + ") for capacity " + capacity);
        }
        int leaf = offset >>> minSlabShift;
        if ((leaf & (slabLeaves - 1)) != 0 || freeStartOrder[leaf] != NOT_FREE) {
            throw new IllegalArgumentException("Invalid or double-free slab at offset " + offset);
        }
        usedSlots -= slabQuads;

        while (order < maxOrder) {
            int span = 1 << order;
            int buddy = leaf ^ span;
            if (buddy < 0 || buddy + span > leafCount || freeStartOrder[buddy] != order) {
                break;
            }
            removeNode(buddy, order);
            leaf = Math.min(leaf, buddy);
            order++;
        }
        pushHead(leaf, order);
        int mergedEnd = leaf + (1 << order);
        if (leaf < activeBoundLeaves && mergedEnd >= activeBoundLeaves) {
            activeBoundLeaves = leaf;
        }
        shrinkActiveBound();
        return (1 << order) << minSlabShift;
    }

    /** Resets the allocator to completely free, decomposing {@code [0, leafCount)} into maximal aligned buddies. */
    public void reset() {
        Arrays.fill(headByOrder, NONE);
        Arrays.fill(prevFree, NONE);
        Arrays.fill(nextFree, NONE);
        Arrays.fill(freeStartOrder, NOT_FREE);
        Arrays.fill(freeEndOrder, NOT_FREE);
        nonEmptyClassMask = 0L;
        usedSlots = 0;
        activeBoundLeaves = 0;

        int cursor = 0;
        int remaining = leafCount;
        while (remaining > 0) {
            int maxAlignBit = cursor == 0 ? Integer.highestOneBit(remaining) : Integer.lowestOneBit(cursor);
            int span = Math.min(maxAlignBit, Integer.highestOneBit(remaining));
            int order = Integer.numberOfTrailingZeros(span);
            pushHead(cursor, order);
            cursor += span;
            remaining -= span;
        }
    }

    /** Returns the rounded slab size in quads for {@code requestedCount}. */
    public int slabSizeFor(int requestedCount) {
        if (requestedCount <= 0) {
            return 0;
        }
        return (1 << orderForCount(requestedCount)) << minSlabShift;
    }

    /** Returns the largest single contiguous free buddy block in quads (equals {@code capacity} at 0% fragmentation). */
    public int largestContiguousFreeBlock() {
        if (nonEmptyClassMask == 0L) {
            return 0;
        }
        int highestOrder = 63 - Long.numberOfLeadingZeros(nonEmptyClassMask);
        return (1 << highestOrder) << minSlabShift;
    }

    /** @return exclusive upper bound of allocated quads (shrinks in O(1) amortized when tail slabs are freed). */
    public int activeBound() {
        return activeBoundLeaves << minSlabShift;
    }

    /** @return minimum power-of-two slab granularity in quads. */
    public int minSlabQuads() {
        return minSlab;
    }

    /** @return total usable quad capacity. */
    public int capacity() {
        return capacity;
    }

    /** @return currently allocated quad slots (rounded to power-of-two slabs). */
    public int usedSlots() {
        return usedSlots;
    }

    /** @return currently free quad slots. */
    public int freeSlots() {
        return capacity - usedSlots;
    }

    private int orderForCount(int requestedCount) {
        int leaves = (requestedCount + minSlab - 1) >>> minSlabShift;
        if (leaves <= 1) {
            return 0;
        }
        return 32 - Integer.numberOfLeadingZeros(leaves - 1);
    }

    private void pushHead(int leaf, int order) {
        int oldHead = headByOrder[order];
        prevFree[leaf] = NONE;
        nextFree[leaf] = oldHead;
        if (oldHead != NONE) {
            prevFree[oldHead] = leaf;
        }
        headByOrder[order] = leaf;
        freeStartOrder[leaf] = (byte) order;
        freeEndOrder[leaf + (1 << order) - 1] = (byte) order;
        nonEmptyClassMask |= (1L << order);
    }

    private int popHead(int order) {
        int leaf = headByOrder[order];
        removeNode(leaf, order);
        return leaf;
    }

    private void removeNode(int leaf, int order) {
        int prev = prevFree[leaf];
        int next = nextFree[leaf];
        if (prev != NONE) {
            nextFree[prev] = next;
        } else {
            headByOrder[order] = next;
        }
        if (next != NONE) {
            prevFree[next] = prev;
        }
        prevFree[leaf] = NONE;
        nextFree[leaf] = NONE;
        freeStartOrder[leaf] = NOT_FREE;
        freeEndOrder[leaf + (1 << order) - 1] = NOT_FREE;
        if (headByOrder[order] == NONE) {
            nonEmptyClassMask &= ~(1L << order);
        }
    }

    private void shrinkActiveBound() {
        while (activeBoundLeaves > 0) {
            byte endOrder = freeEndOrder[activeBoundLeaves - 1];
            if (endOrder == NOT_FREE) {
                break;
            }
            activeBoundLeaves -= (1 << endOrder);
        }
    }
}
