package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.Arrays;

/**
 * Primitive {@code 8×8}-chunk spatial region buckets maintained in {@code O(1)} alongside {@link
 * ArenaResidentTracker} for hierarchical coarse frustum culling in {@code
 * SectionVisibilityTraverser}.
 *
 * <p>Eliminates per-frame scanning of {@code 75–80%} of the {@code 128}-chunk Clipmap horizon whose
 * {@code 128m × height × 128m} region boxes lie completely outside the camera frustum.
 */
public final class ArenaRegionBuckets {

    /** Shift converting section XZ coordinates to {@code 8×8} chunk region coordinates. */
    public static final int REGION_SHIFT = 3;

    /** Width of one region in sections ({@code 8} sections = {@code 128} blocks). */
    public static final int REGION_SECTIONS = 1 << REGION_SHIFT;

    /**
     * Contiguous primitive bucket storing all resident primary slots in one {@code 8×8} chunk
     * region.
     */
    public static final class RegionBucket {
        public int rx;
        public int rz;
        public int[] slots;
        public long[] packedPosLod;
        public long[] nodeKeys;
        public int count;
        public int minSy;
        public int maxSy;
        public int minOriginSx;
        public int maxEndSx;
        public int maxEndSy;
        public int minOriginSz;
        public int maxEndSz;
        public int maxNodeShift;
        public int shiftGt0Count;
        public int lod0Count;
        public int continuationOwnerCount;
        int activeIndex;

        RegionBucket(int rx, int rz, int activeIndex) {
            this.rx = rx;
            this.rz = rz;
            this.slots = new int[32];
            this.packedPosLod = new long[32];
            this.nodeKeys = new long[32];
            resetBounds();
            this.activeIndex = activeIndex;
        }

        void reinit(int rx, int rz, int activeIndex) {
            this.rx = rx;
            this.rz = rz;
            this.count = 0;
            this.lod0Count = 0;
            this.continuationOwnerCount = 0;
            resetBounds();
            this.activeIndex = activeIndex;
        }

        private void resetBounds() {
            this.minSy = Integer.MAX_VALUE;
            this.maxSy = Integer.MIN_VALUE;
            this.minOriginSx = Integer.MAX_VALUE;
            this.maxEndSx = Integer.MIN_VALUE;
            this.maxEndSy = Integer.MIN_VALUE;
            this.minOriginSz = Integer.MAX_VALUE;
            this.maxEndSz = Integer.MIN_VALUE;
            this.maxNodeShift = 0;
            this.shiftGt0Count = 0;
        }

        /**
         * Returns node extent in meters ({@code 16 << nodeShift}) for bucket slot index {@code
         * idx}.
         */
        public int nodeExtentMeters(int idx) {
            return PackedNodeKey.extentMeters(nodeKeys[idx]);
        }

        int add(int slot, long packed, long nodeKey, int sx, int sy, int sz) {
            int pos = count;
            if (pos >= slots.length) {
                int newCap = slots.length * 2;
                slots = Arrays.copyOf(slots, newCap);
                packedPosLod = Arrays.copyOf(packedPosLod, newCap);
                nodeKeys = Arrays.copyOf(nodeKeys, newCap);
            }
            slots[pos] = slot;
            packedPosLod[pos] = packed;
            nodeKeys[pos] = nodeKey;
            count = pos + 1;
            if (ArenaResidentTracker.unpackLod(packed) == 0) {
                lod0Count++;
            }
            expandBounds(sx, sy, sz, PackedNodeKey.nodeShift(nodeKey));
            return pos;
        }

        private void expandBounds(int sx, int sy, int sz, int shift) {
            int extSec = 1 << shift;
            if (sy < minSy) minSy = sy;
            if (sy > maxSy) maxSy = sy;
            if (sx < minOriginSx) minOriginSx = sx;
            if (sx + extSec > maxEndSx) maxEndSx = sx + extSec;
            if (sy + extSec > maxEndSy) maxEndSy = sy + extSec;
            if (sz < minOriginSz) minOriginSz = sz;
            if (sz + extSec > maxEndSz) maxEndSz = sz + extSec;
            if (shift > 0) shiftGt0Count++;
            if (shift > maxNodeShift) maxNodeShift = shift;
        }

        void resetShift0XzBounds() {
            this.maxNodeShift = 0;
            int baseX = rx << REGION_SHIFT;
            int baseZ = rz << REGION_SHIFT;
            this.minOriginSx = baseX;
            this.maxEndSx = baseX + REGION_SECTIONS;
            this.minOriginSz = baseZ;
            this.maxEndSz = baseZ + REGION_SECTIONS;
        }

        void recomputeBounds() {
            resetBounds();
            for (int i = 0; i < count; i++) {
                long nk = nodeKeys[i];
                expandBounds(
                        PackedNodeKey.originSectionX(nk),
                        PackedNodeKey.originSectionY(nk),
                        PackedNodeKey.originSectionZ(nk),
                        PackedNodeKey.nodeShift(nk));
            }
        }
    }

    private static final byte EMPTY = 0;
    private static final byte OCCUPIED = 1;
    private static final byte TOMBSTONE = 2;

    private static final byte SLOT_ABSENT = 0;
    private static final byte SLOT_VISIBLE = 1;
    private static final byte SLOT_HIDDEN = 2;

    private RegionBucket[] activeBuckets = new RegionBucket[256];
    private int activeCount;
    private final RegionBucket[] freeBucketPool = new RegionBucket[256];
    private int freeBucketTop;

    private long[] tableKeys;
    private RegionBucket[] tableBuckets;
    private byte[] tableStates;
    private int tableMask;
    private int tableUsed;

    private final RegionBucket[] slotToBucket;
    private final int[] slotInBucketPos;
    private final byte[] slotState;
    private final boolean[] slotHasContinuations;
    private final long[] slotPackedPosLod;
    private final long[] slotNodeKeys;
    private int hiddenCount;

    ArenaRegionBuckets(int maxSections) {
        this.slotToBucket = new RegionBucket[maxSections];
        this.slotInBucketPos = new int[maxSections];
        this.slotState = new byte[maxSections];
        this.slotHasContinuations = new boolean[maxSections];
        this.slotPackedPosLod = new long[maxSections];
        this.slotNodeKeys = new long[maxSections];
        Arrays.fill(this.slotInBucketPos, -1);
        allocateTable(512);
    }

    private void allocateTable(int capacity) {
        tableKeys = new long[capacity];
        tableBuckets = new RegionBucket[capacity];
        tableStates = new byte[capacity];
        tableMask = capacity - 1;
        tableUsed = 0;
    }

    private static long packRegionKey(int rx, int rz) {
        return (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
    }

    private static int mixKey(long k) {
        long h = k * 0x9E3779B97F4A7C15L;
        return (int) (h ^ (h >>> 32));
    }

    /** Number of non-empty {@code 8×8} region buckets currently resident. */
    public int activeBucketCount() {
        return activeCount;
    }

    int tableCapacityForTest() {
        return tableKeys.length;
    }

    /**
     * Backing array of active {@link RegionBucket}s (valid indices {@code [0 .. activeBucketCount()
     * - 1]}).
     */
    public RegionBucket[] activeBucketsArray() {
        return activeBuckets;
    }

    RegionBucket bucketForSlot(int slot) {
        return (slot >= 0 && slot < slotToBucket.length) ? slotToBucket[slot] : null;
    }

    void addPrimarySlot(int slot, long packed, int sx, int sy, int sz) {
        addPrimarySlot(slot, packed, PackedNodeKey.packLod0(sx, sy, sz), sx, sy, sz);
    }

    void addPrimarySlot(int slot, long packed, long nodeKey, int sx, int sy, int sz) {
        addPrimarySlot(slot, packed, nodeKey, sx, sy, sz, false);
    }

    void addPrimarySlot(
            int slot, long packed, long nodeKey, int sx, int sy, int sz, boolean hasContinuations) {
        if (slotState[slot] == SLOT_VISIBLE) {
            detachFromActiveBucket(slot, slotHasContinuations[slot]);
        } else if (slotState[slot] == SLOT_HIDDEN) {
            hiddenCount = Math.max(0, hiddenCount - 1);
        }
        slotState[slot] = SLOT_VISIBLE;
        slotHasContinuations[slot] = hasContinuations;
        slotPackedPosLod[slot] = packed;
        slotNodeKeys[slot] = nodeKey;
        attachToActiveBucket(slot, packed, nodeKey, sx, sy, sz, hasContinuations);
    }

    /**
     * Idempotently detaches a resident primary {@code slot} from active traversal buckets without
     * freeing VRAM slabs (dormant nested parent). Returns {@code true} iff state changed ({@code
     * VISIBLE -> HIDDEN}).
     */
    public boolean hideSlot(int slot) {
        if (slot < 0 || slot >= slotState.length || slotState[slot] != SLOT_VISIBLE) {
            return false;
        }
        detachFromActiveBucket(slot, slotHasContinuations[slot]);
        slotState[slot] = SLOT_HIDDEN;
        hiddenCount++;
        return true;
    }

    /**
     * Idempotently re-attaches a dormant hidden primary {@code slot} to its active traversal bucket
     * with {@code 0 B} VRAM allocation. Returns {@code true} iff state changed ({@code HIDDEN ->
     * VISIBLE}).
     */
    public boolean unhideSlot(int slot) {
        if (slot < 0 || slot >= slotState.length || slotState[slot] != SLOT_HIDDEN) {
            return false;
        }
        long packed = slotPackedPosLod[slot];
        long nodeKey = slotNodeKeys[slot];
        int sx = ArenaResidentTracker.unpackX(packed);
        int sy = ArenaResidentTracker.unpackY(packed);
        int sz = ArenaResidentTracker.unpackZ(packed);
        attachToActiveBucket(slot, packed, nodeKey, sx, sy, sz, slotHasContinuations[slot]);
        slotState[slot] = SLOT_VISIBLE;
        hiddenCount = Math.max(0, hiddenCount - 1);
        return true;
    }

    /** Returns {@code true} iff {@code slot} is currently resident in dormant hidden state. */
    public boolean isSlotHidden(int slot) {
        return slot >= 0 && slot < slotState.length && slotState[slot] == SLOT_HIDDEN;
    }

    /** Returns the number of resident primary slots currently detached in dormant hidden state. */
    public int hiddenSlotCount() {
        return hiddenCount;
    }

    void removePrimarySlot(int slot) {
        removePrimarySlot(slot, false);
    }

    void removePrimarySlot(int slot, boolean hadContinuations) {
        if (slot < 0 || slot >= slotState.length) {
            return;
        }
        byte st = slotState[slot];
        if (st == SLOT_VISIBLE) {
            detachFromActiveBucket(slot, hadContinuations || slotHasContinuations[slot]);
        } else if (st == SLOT_HIDDEN) {
            hiddenCount = Math.max(0, hiddenCount - 1);
        }
        slotState[slot] = SLOT_ABSENT;
        slotHasContinuations[slot] = false;
        slotPackedPosLod[slot] = 0L;
        slotNodeKeys[slot] = 0L;
    }

    private void attachToActiveBucket(
            int slot, long packed, long nodeKey, int sx, int sy, int sz, boolean hasContinuations) {
        int rx = sx >> REGION_SHIFT;
        int rz = sz >> REGION_SHIFT;
        RegionBucket bucket = getOrCreateBucket(rx, rz);
        int pos = bucket.add(slot, packed, nodeKey, sx, sy, sz);
        if (hasContinuations) {
            bucket.continuationOwnerCount++;
        }
        slotToBucket[slot] = bucket;
        slotInBucketPos[slot] = pos;
    }

    private void detachFromActiveBucket(int slot, boolean hadContinuations) {
        RegionBucket bucket = slotToBucket[slot];
        if (bucket == null) {
            return;
        }
        if (hadContinuations && bucket.continuationOwnerCount > 0) {
            bucket.continuationOwnerCount--;
        }
        int pos = slotInBucketPos[slot];
        long removedNk = pos >= 0 ? bucket.nodeKeys[pos] : 0L;
        long removedPacked = pos >= 0 ? bucket.packedPosLod[pos] : 1L;
        slotToBucket[slot] = null;
        slotInBucketPos[slot] = -1;
        int lastPos = --bucket.count;
        if (pos >= 0 && pos < lastPos) {
            int movedSlot = bucket.slots[lastPos];
            bucket.slots[pos] = movedSlot;
            bucket.packedPosLod[pos] = bucket.packedPosLod[lastPos];
            bucket.nodeKeys[pos] = bucket.nodeKeys[lastPos];
            slotInBucketPos[movedSlot] = pos;
        }
        if (pos >= 0
                && ArenaResidentTracker.unpackLod(removedPacked) == 0
                && bucket.lod0Count > 0) {
            bucket.lod0Count--;
        }
        int removedShift = PackedNodeKey.nodeShift(removedNk);
        if (removedShift > 0 && bucket.shiftGt0Count > 0) {
            bucket.shiftGt0Count--;
        }
        if (bucket.count == 0) {
            removeBucket(bucket);
        } else if (bucket.shiftGt0Count == 0 && bucket.maxNodeShift > 0) {
            if (bucket.count <= 64) {
                bucket.recomputeBounds();
            } else {
                bucket.resetShift0XzBounds();
            }
        } else if (removedShift == bucket.maxNodeShift && bucket.count <= 64) {
            bucket.recomputeBounds();
        }
    }

    void clear() {
        for (int i = 0; i < activeCount; i++) {
            RegionBucket b = activeBuckets[i];
            for (int j = 0; j < b.count; j++) {
                int s = b.slots[j];
                slotToBucket[s] = null;
                slotInBucketPos[s] = -1;
            }
            if (freeBucketTop < freeBucketPool.length) {
                freeBucketPool[freeBucketTop++] = b;
            }
            activeBuckets[i] = null;
        }
        activeCount = 0;
        Arrays.fill(slotState, SLOT_ABSENT);
        Arrays.fill(slotHasContinuations, false);
        hiddenCount = 0;
        Arrays.fill(tableStates, EMPTY);
        Arrays.fill(tableBuckets, null);
        tableUsed = 0;
    }

    private RegionBucket getOrCreateBucket(int rx, int rz) {
        if ((tableUsed + 1) * 10 >= tableKeys.length * 7) {
            int nextCap =
                    (activeCount + 1) * 2 >= tableKeys.length
                            ? tableKeys.length * 2
                            : tableKeys.length;
            rehash(nextCap);
        }
        long key = packRegionKey(rx, rz);
        int idx = mixKey(key) & tableMask;
        int firstTomb = -1;
        while (true) {
            byte st = tableStates[idx];
            if (st == EMPTY) {
                int target = firstTomb >= 0 ? firstTomb : idx;
                if (firstTomb < 0) tableUsed++;
                if (activeCount >= activeBuckets.length) {
                    activeBuckets = Arrays.copyOf(activeBuckets, activeBuckets.length * 2);
                }
                RegionBucket created;
                if (freeBucketTop > 0) {
                    created = freeBucketPool[--freeBucketTop];
                    created.reinit(rx, rz, activeCount);
                } else {
                    created = new RegionBucket(rx, rz, activeCount);
                }
                activeBuckets[activeCount++] = created;
                tableKeys[target] = key;
                tableBuckets[target] = created;
                tableStates[target] = OCCUPIED;
                return created;
            }
            if (st == OCCUPIED && tableKeys[idx] == key) {
                return tableBuckets[idx];
            }
            if (st == TOMBSTONE && firstTomb < 0) {
                firstTomb = idx;
            }
            idx = (idx + 1) & tableMask;
        }
    }

    private void removeBucket(RegionBucket bucket) {
        int aIdx = bucket.activeIndex;
        int lastAIdx = --activeCount;
        if (aIdx != lastAIdx) {
            RegionBucket moved = activeBuckets[lastAIdx];
            activeBuckets[aIdx] = moved;
            moved.activeIndex = aIdx;
        }
        activeBuckets[lastAIdx] = null;

        long key = packRegionKey(bucket.rx, bucket.rz);
        int idx = mixKey(key) & tableMask;
        while (true) {
            byte st = tableStates[idx];
            if (st == EMPTY) {
                return;
            }
            if (st == OCCUPIED && tableKeys[idx] == key) {
                tableStates[idx] = TOMBSTONE;
                tableBuckets[idx] = null;
                if (freeBucketTop < freeBucketPool.length) {
                    freeBucketPool[freeBucketTop++] = bucket;
                }
                return;
            }
            idx = (idx + 1) & tableMask;
        }
    }

    private void rehash(int newCapacity) {
        long[] oldKeys = tableKeys;
        RegionBucket[] oldBuckets = tableBuckets;
        byte[] oldStates = tableStates;
        allocateTable(newCapacity);
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldStates[i] == OCCUPIED) {
                long k = oldKeys[i];
                int idx = mixKey(k) & tableMask;
                while (tableStates[idx] == OCCUPIED) {
                    idx = (idx + 1) & tableMask;
                }
                tableKeys[idx] = k;
                tableBuckets[idx] = oldBuckets[i];
                tableStates[idx] = OCCUPIED;
                tableUsed++;
            }
        }
    }
}
