package dev.voxelc.core.arena;

import java.util.Arrays;

/**
 * O(1) {@code TLSF(16, SL=8)} Two-Level Segregated Fit allocator for GPU Arena V3 geometry pools
 * ({@code U2 FR-3.3}).
 *
 * <p>Uses 16-quad minimum block granularity, 8 linear second-level bins per power-of-two
 * first-level tier ({@code <= 12.5%} rounding overhead above the minimum block), intrusive
 * doubly-linked free block nodes, and immediate boundary-tag coalescing on free — achieving O(1)
 * worst-case {@code allocate}/{@code free}, {@code 0 B} steady-state Java heap allocation, bounded
 * host metadata ({@code <= 16 MiB} combined across {@code VOXEL_QUADS} and {@code GENERAL_QUADS}),
 * and {@code 100%} full-free coalescing back to {@code capacity}.
 */
public final class SizeClassSlabAllocator {

    /** Production minimum block granularity in quads ({@code 16 = 2^4}). */
    public static final int MIN_SLAB_QUADS = 16;

    /** Alias for Stream 1 minimum block granularity in quads ({@code 16}). */
    public static final int GENERAL_MIN_SLAB_QUADS = MIN_SLAB_QUADS;

    /** Logarithmic second-level subdivision ({@code 8 = 2^3} linear bins per FL tier). */
    public static final int TLSF_SL_LOG2 = 3;

    /** Number of linear second-level bins per first-level class ({@code 8}). */
    public static final int TLSF_SL_COUNT = 1 << TLSF_SL_LOG2;

    private static final int NONE = -1;
    private static final int TAG_ALLOC_START = 1 << 31;
    private static final int TAG_FREE_START = 1 << 30;
    private static final int TAG_FREE_END = 1 << 29;
    private static final int VALUE_MASK = 0x1FFFFFFF;

    private final int capacity;
    private final int minSlab;
    private final int minSlabShift;
    private final int leafCount;
    private final int flCount;
    private final int maxNodeCap;

    private final int[] leafTag;
    private final int[] binHead;
    private final byte[] slBitmap;
    private int flBitmap;

    private int[] nodeStart;
    private int[] nodeLen;
    private int[] nodePrev;
    private int[] nodeNext;
    private int nodeBump;
    private int freeNodeHead;

    private int usedSlots;
    private int activeBoundLeaves;

    /**
     * Creates a {@code TLSF(16, SL=8)} allocator using {@link #MIN_SLAB_QUADS} ({@code 16}) when
     * {@code capacity >= 4096}, else {@code 1}.
     */
    public SizeClassSlabAllocator(int capacity) {
        this(capacity, capacity >= 4_096 ? MIN_SLAB_QUADS : 1);
    }

    /**
     * Creates a {@code TLSF(minSlabQuads, SL=8)} allocator with an explicit power-of-two minimum
     * block size.
     */
    public SizeClassSlabAllocator(int capacity, int minSlabQuads) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be > 0, got " + capacity);
        }
        if (minSlabQuads <= 0 || Integer.bitCount(minSlabQuads) != 1) {
            throw new IllegalArgumentException(
                    "minSlabQuads must be a power of two, got " + minSlabQuads);
        }
        int effectiveMinSlab = Math.min(minSlabQuads, Integer.highestOneBit(capacity));
        this.minSlab = effectiveMinSlab;
        this.minSlabShift = Integer.numberOfTrailingZeros(effectiveMinSlab);
        this.leafCount = capacity >>> this.minSlabShift;
        this.capacity = this.leafCount << this.minSlabShift;
        if (this.leafCount > VALUE_MASK) {
            throw new IllegalArgumentException(
                    "leafCount exceeds 29-bit tag limit: " + this.leafCount);
        }
        int maxMsb = 31 - Integer.numberOfLeadingZeros(this.leafCount);
        this.flCount = maxMsb < TLSF_SL_LOG2 ? 1 : (maxMsb - TLSF_SL_LOG2 + 2);
        this.maxNodeCap = Math.max(1, (this.leafCount + 1) >>> 1);
        int initialNodes = computeInitialNodeCapacity(this.leafCount, this.maxNodeCap);

        this.leafTag = new int[this.leafCount];
        this.binHead = new int[this.flCount * TLSF_SL_COUNT];
        this.slBitmap = new byte[this.flCount];
        this.nodeStart = new int[initialNodes];
        this.nodeLen = new int[initialNodes];
        this.nodePrev = new int[initialNodes];
        this.nodeNext = new int[initialNodes];
        reset();
    }

    private static int computeInitialNodeCapacity(int leafCount, int maxNodes) {
        int target = leafCount >= 1_048_576 ? 131_072 : 65_536;
        return Math.max(16, Math.min(maxNodes, target));
    }

    /**
     * Allocates a contiguous block covering {@code requestedCount} quads in O(1), or {@code -1} if
     * unavailable.
     */
    public int allocate(int requestedCount) {
        if (requestedCount < 0) {
            throw new IllegalArgumentException(
                    "requestedCount must be >= 0, got " + requestedCount);
        }
        if (requestedCount == 0) {
            return 0;
        }
        if (requestedCount > capacity) {
            return -1;
        }
        int leaves = (requestedCount + minSlab - 1) >>> minSlabShift;
        if (leaves <= 0 || leaves > leafCount) {
            return -1;
        }
        int nodeId = findSuitableNode(leaves);
        if (nodeId == NONE) {
            return -1;
        }

        int blockStart = nodeStart[nodeId];
        int blockLen = nodeLen[nodeId];
        removeFreeNode(nodeId);
        clearFreeLeafTags(blockStart, blockLen);

        int remLen = blockLen - leaves;
        if (remLen > 0) {
            reuseNodeForFreeBlock(nodeId, blockStart + leaves, remLen);
        } else {
            releaseNodeId(nodeId);
        }

        leafTag[blockStart] = TAG_ALLOC_START | leaves;
        usedSlots += leaves << minSlabShift;
        int endLeaf = blockStart + leaves;
        if (endLeaf > activeBoundLeaves) {
            activeBoundLeaves = endLeaf;
        }
        return blockStart << minSlabShift;
    }

    /**
     * Frees the block allocated for {@code (offset, requestedCount)} and coalesces neighbors in
     * O(1).
     */
    public void free(int offset, int requestedCount) {
        freeAndMergedLength(offset, requestedCount);
    }

    /**
     * Frees {@code (offset, requestedCount)}, coalesces neighbors in O(1), and returns merged block
     * length in quads.
     */
    public int freeAndMergedLength(int offset, int requestedCount) {
        if (requestedCount < 0) {
            throw new IllegalArgumentException(
                    "requestedCount must be >= 0, got " + requestedCount);
        }
        if (requestedCount == 0) {
            return 0;
        }
        long rawLeaves = ((long) requestedCount + minSlab - 1L) >>> minSlabShift;
        if (rawLeaves > leafCount) {
            throw new IndexOutOfBoundsException(
                    "Invalid slab free ["
                            + offset
                            + ", + "
                            + rawLeaves
                            + ") for capacity "
                            + capacity);
        }
        int leaves = (int) rawLeaves;
        int blockQuads = leaves << minSlabShift;
        if (offset < 0 || (offset & (minSlab - 1)) != 0 || offset > capacity - blockQuads) {
            throw new IndexOutOfBoundsException(
                    "Invalid slab free ["
                            + offset
                            + ", "
                            + (offset + blockQuads)
                            + ") for capacity "
                            + capacity);
        }
        int leaf = offset >>> minSlabShift;
        if (leafTag[leaf] != (TAG_ALLOC_START | leaves)) {
            throw new IllegalArgumentException("Invalid or double-free slab at offset " + offset);
        }
        leafTag[leaf] = 0;
        usedSlots -= blockQuads;

        int mergedStart = leaf;
        int mergedLen = leaves;
        if (leaf > 0 && (leafTag[leaf - 1] & TAG_FREE_END) != 0) {
            int leftNode = leafTag[leaf - 1] & VALUE_MASK;
            int leftStart = nodeStart[leftNode];
            int leftLen = nodeLen[leftNode];
            removeFreeNode(leftNode);
            clearFreeLeafTags(leftStart, leftLen);
            releaseNodeId(leftNode);
            mergedStart = leftStart;
            mergedLen += leftLen;
        }
        int rightLeaf = leaf + leaves;
        if (rightLeaf < leafCount && (leafTag[rightLeaf] & TAG_FREE_START) != 0) {
            int rightNode = leafTag[rightLeaf] & VALUE_MASK;
            int rightLen = nodeLen[rightNode];
            removeFreeNode(rightNode);
            clearFreeLeafTags(rightLeaf, rightLen);
            releaseNodeId(rightNode);
            mergedLen += rightLen;
        }

        int mergedNode = acquireNodeId();
        reuseNodeForFreeBlock(mergedNode, mergedStart, mergedLen);

        int mergedEnd = mergedStart + mergedLen;
        if (leaf < activeBoundLeaves && mergedEnd >= activeBoundLeaves) {
            activeBoundLeaves = mergedStart;
        }
        shrinkActiveBound();
        return mergedLen << minSlabShift;
    }

    /**
     * Resets the allocator to completely free as a single contiguous {@code [0, leafCount)} block.
     */
    public void reset() {
        Arrays.fill(leafTag, 0);
        Arrays.fill(binHead, NONE);
        Arrays.fill(slBitmap, (byte) 0);
        flBitmap = 0;
        nodeBump = 0;
        freeNodeHead = NONE;
        usedSlots = 0;
        activeBoundLeaves = 0;
        int rootNode = acquireNodeId();
        reuseNodeForFreeBlock(rootNode, 0, leafCount);
    }

    /** Returns the aligned block size in quads for {@code requestedCount}. */
    public int slabSizeFor(int requestedCount) {
        if (requestedCount <= 0) {
            return 0;
        }
        long leaves = ((long) requestedCount + minSlab - 1L) >>> minSlabShift;
        long aligned = leaves << minSlabShift;
        return aligned > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) aligned;
    }

    /**
     * Returns the largest contiguous free block in quads (equals {@code capacity} at 0%
     * fragmentation).
     */
    public int largestContiguousFreeBlock() {
        if (flBitmap == 0) {
            return 0;
        }
        int highestFl = 31 - Integer.numberOfLeadingZeros(flBitmap);
        int highestSl = 31 - Integer.numberOfLeadingZeros(slBitmap[highestFl] & 0xFF);
        int cur = binHead[binIndex(highestFl, highestSl)];
        int maxLeaves = 0;
        while (cur != NONE) {
            if (nodeLen[cur] > maxLeaves) {
                maxLeaves = nodeLen[cur];
            }
            cur = nodeNext[cur];
        }
        return maxLeaves << minSlabShift;
    }

    /** Returns estimated heap bytes occupied by this allocator's primitive metadata arrays. */
    public long estimatedHostMetadataBytes() {
        return (long) leafTag.length * Integer.BYTES
                + (long) binHead.length * Integer.BYTES
                + slBitmap.length
                + (long) nodeStart.length * Integer.BYTES * 4L;
    }

    /**
     * @return exclusive upper bound of allocated quads (shrinks in O(1) when tail blocks are
     *     freed).
     */
    public int activeBound() {
        return activeBoundLeaves << minSlabShift;
    }

    /**
     * @return minimum block granularity in quads.
     */
    public int minSlabQuads() {
        return minSlab;
    }

    /**
     * @return total usable quad capacity.
     */
    public int capacity() {
        return capacity;
    }

    /**
     * @return currently allocated quad slots (aligned to {@link #minSlabQuads()}).
     */
    public int usedSlots() {
        return usedSlots;
    }

    /**
     * @return currently free quad slots.
     */
    public int freeSlots() {
        return capacity - usedSlots;
    }

    private int findSuitableNode(int leaves) {
        int fl;
        int sl;
        int origFl;
        int origSl;
        int stepMask;
        if (leaves < TLSF_SL_COUNT) {
            origFl = 0;
            origSl = leaves;
            fl = 0;
            sl = leaves;
            stepMask = 0;
        } else {
            int origMsb = 31 - Integer.numberOfLeadingZeros(leaves);
            origFl = origMsb - TLSF_SL_LOG2 + 1;
            origSl = (leaves >>> (origMsb - TLSF_SL_LOG2)) & (TLSF_SL_COUNT - 1);
            stepMask = (1 << (origMsb - TLSF_SL_LOG2)) - 1;
            int searchLeaves = (leaves & stepMask) == 0 ? leaves : leaves + stepMask;
            int searchMsb = 31 - Integer.numberOfLeadingZeros(searchLeaves);
            fl = searchMsb - TLSF_SL_LOG2 + 1;
            sl = (searchLeaves >>> (searchMsb - TLSF_SL_LOG2)) & (TLSF_SL_COUNT - 1);
        }

        if (fl < flCount) {
            int slMap = (slBitmap[fl] & 0xFF) & ((~0 << sl) & 0xFF);
            if (slMap != 0) {
                return binHead[binIndex(fl, Integer.numberOfTrailingZeros(slMap))];
            }
            int nextFl = fl + 1;
            int flMap = nextFl < flCount ? (flBitmap & (-1 << nextFl)) : 0;
            if (flMap != 0) {
                int foundFl = Integer.numberOfTrailingZeros(flMap);
                int foundSl = Integer.numberOfTrailingZeros(slBitmap[foundFl] & 0xFF);
                return binHead[binIndex(foundFl, foundSl)];
            }
        }
        if (stepMask != 0) {
            int head = binHead[binIndex(origFl, origSl)];
            if (head != NONE && nodeLen[head] >= leaves) {
                return head;
            }
        }
        return NONE;
    }

    private void reuseNodeForFreeBlock(int nodeId, int startLeaf, int lenLeaves) {
        nodeStart[nodeId] = startLeaf;
        nodeLen[nodeId] = lenLeaves;
        if (lenLeaves == 1) {
            leafTag[startLeaf] = TAG_FREE_START | TAG_FREE_END | nodeId;
        } else {
            leafTag[startLeaf] = TAG_FREE_START | nodeId;
            leafTag[startLeaf + lenLeaves - 1] = TAG_FREE_END | nodeId;
        }
        insertFreeNode(nodeId, lenLeaves);
    }

    private void clearFreeLeafTags(int startLeaf, int lenLeaves) {
        leafTag[startLeaf] = 0;
        if (lenLeaves > 1) {
            leafTag[startLeaf + lenLeaves - 1] = 0;
        }
    }

    private void insertFreeNode(int nodeId, int lenLeaves) {
        int fl;
        int sl;
        if (lenLeaves < TLSF_SL_COUNT) {
            fl = 0;
            sl = lenLeaves;
        } else {
            int msb = 31 - Integer.numberOfLeadingZeros(lenLeaves);
            fl = msb - TLSF_SL_LOG2 + 1;
            sl = (lenLeaves >>> (msb - TLSF_SL_LOG2)) & (TLSF_SL_COUNT - 1);
        }
        int bIdx = binIndex(fl, sl);
        int oldHead = binHead[bIdx];
        nodePrev[nodeId] = NONE;
        nodeNext[nodeId] = oldHead;
        if (oldHead != NONE) {
            nodePrev[oldHead] = nodeId;
        }
        binHead[bIdx] = nodeId;
        slBitmap[fl] = (byte) ((slBitmap[fl] & 0xFF) | (1 << sl));
        flBitmap |= (1 << fl);
    }

    private void removeFreeNode(int nodeId) {
        int lenLeaves = nodeLen[nodeId];
        int fl;
        int sl;
        if (lenLeaves < TLSF_SL_COUNT) {
            fl = 0;
            sl = lenLeaves;
        } else {
            int msb = 31 - Integer.numberOfLeadingZeros(lenLeaves);
            fl = msb - TLSF_SL_LOG2 + 1;
            sl = (lenLeaves >>> (msb - TLSF_SL_LOG2)) & (TLSF_SL_COUNT - 1);
        }
        int bIdx = binIndex(fl, sl);
        int prev = nodePrev[nodeId];
        int next = nodeNext[nodeId];
        if (prev != NONE) {
            nodeNext[prev] = next;
        } else {
            binHead[bIdx] = next;
        }
        if (next != NONE) {
            nodePrev[next] = prev;
        }
        nodePrev[nodeId] = NONE;
        nodeNext[nodeId] = NONE;
        if (binHead[bIdx] == NONE) {
            int nextSl = (slBitmap[fl] & 0xFF) & ~(1 << sl);
            slBitmap[fl] = (byte) nextSl;
            if (nextSl == 0) {
                flBitmap &= ~(1 << fl);
            }
        }
    }

    private int acquireNodeId() {
        if (freeNodeHead != NONE) {
            int id = freeNodeHead;
            freeNodeHead = nodeNext[id];
            return id;
        }
        if (nodeBump == nodeStart.length) {
            int nextCap = Math.min(maxNodeCap, nodeStart.length * 2);
            if (nextCap <= nodeStart.length) {
                throw new IllegalStateException(
                        "TLSF node pool exhausted at maxNodeCap=" + maxNodeCap);
            }
            nodeStart = Arrays.copyOf(nodeStart, nextCap);
            nodeLen = Arrays.copyOf(nodeLen, nextCap);
            nodePrev = Arrays.copyOf(nodePrev, nextCap);
            nodeNext = Arrays.copyOf(nodeNext, nextCap);
        }
        return nodeBump++;
    }

    private void releaseNodeId(int nodeId) {
        nodeNext[nodeId] = freeNodeHead;
        freeNodeHead = nodeId;
    }

    private void shrinkActiveBound() {
        while (activeBoundLeaves > 0) {
            int tag = leafTag[activeBoundLeaves - 1];
            if ((tag & TAG_FREE_END) == 0) {
                break;
            }
            int node = tag & VALUE_MASK;
            activeBoundLeaves -= nodeLen[node];
        }
    }

    private static int binIndex(int fl, int sl) {
        return (fl << TLSF_SL_LOG2) | sl;
    }
}
