package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.Arrays;

/**
 * Primitive {@code 8×8}-chunk spatial region buckets maintained in {@code O(1)} alongside
 * {@link ArenaResidentTracker} for hierarchical coarse frustum culling in
 * {@code SectionVisibilityTraverser}.
 *
 * <p>Eliminates per-frame scanning of {@code 75–80%} of the {@code 128}-chunk Clipmap horizon
 * whose {@code 128m × height × 128m} region boxes lie completely outside the camera frustum.
 */
public final class ArenaRegionBuckets {

    /** Shift converting section XZ coordinates to {@code 8×8} chunk region coordinates. */
    public static final int REGION_SHIFT = 3;
    /** Width of one region in sections ({@code 8} sections = {@code 128} blocks). */
    public static final int REGION_SECTIONS = 1 << REGION_SHIFT;

    /** Contiguous primitive bucket storing all resident primary slots in one {@code 8×8} chunk region. */
    public static final class RegionBucket {
        public final int rx;
        public final int rz;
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

        private void resetBounds() {
            this.minSy = Integer.MAX_VALUE;
            this.maxSy = Integer.MIN_VALUE;
            this.minOriginSx = Integer.MAX_VALUE;
            this.maxEndSx = Integer.MIN_VALUE;
            this.maxEndSy = Integer.MIN_VALUE;
            this.minOriginSz = Integer.MAX_VALUE;
            this.maxEndSz = Integer.MIN_VALUE;
            this.maxNodeShift = 0;
        }

        /** Returns node extent in meters ({@code 16 << nodeShift}) for bucket slot index {@code idx}. */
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
            if (shift > maxNodeShift) maxNodeShift = shift;
        }

        void recomputeBounds() {
            resetBounds();
            for (int i = 0; i < count; i++) {
                long nk = nodeKeys[i];
                expandBounds(PackedNodeKey.originSectionX(nk), PackedNodeKey.originSectionY(nk),
                        PackedNodeKey.originSectionZ(nk), PackedNodeKey.nodeShift(nk));
            }
        }
    }

    private static final byte EMPTY = 0;
    private static final byte OCCUPIED = 1;
    private static final byte TOMBSTONE = 2;

    private RegionBucket[] activeBuckets = new RegionBucket[256];
    private int activeCount;

    private long[] tableKeys;
    private RegionBucket[] tableBuckets;
    private byte[] tableStates;
    private int tableMask;
    private int tableUsed;

    private final RegionBucket[] slotToBucket;
    private final int[] slotInBucketPos;

    ArenaRegionBuckets(int maxSections) {
        this.slotToBucket = new RegionBucket[maxSections];
        this.slotInBucketPos = new int[maxSections];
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

    /** Backing array of active {@link RegionBucket}s (valid indices {@code [0 .. activeBucketCount() - 1]}). */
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

    void addPrimarySlot(int slot, long packed, long nodeKey, int sx, int sy, int sz, boolean hasContinuations) {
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

    void removePrimarySlot(int slot) {
        removePrimarySlot(slot, false);
    }

    void removePrimarySlot(int slot, boolean hadContinuations) {
        RegionBucket bucket = slotToBucket[slot];
        if (bucket == null) {
            return;
        }
        if (hadContinuations && bucket.continuationOwnerCount > 0) {
            bucket.continuationOwnerCount--;
        }
        int pos = slotInBucketPos[slot];
        long removedNk = pos >= 0 ? bucket.nodeKeys[pos] : 0L;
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
        if (bucket.count == 0) {
            removeBucket(bucket);
        } else if (PackedNodeKey.nodeShift(removedNk) == bucket.maxNodeShift && bucket.count <= 64) {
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
            activeBuckets[i] = null;
        }
        activeCount = 0;
        Arrays.fill(tableStates, EMPTY);
        Arrays.fill(tableBuckets, null);
        tableUsed = 0;
    }

    private RegionBucket getOrCreateBucket(int rx, int rz) {
        if ((tableUsed + 1) * 10 >= tableKeys.length * 7) {
            int nextCap = (activeCount + 1) * 2 >= tableKeys.length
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
                RegionBucket created = new RegionBucket(rx, rz, activeCount);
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
