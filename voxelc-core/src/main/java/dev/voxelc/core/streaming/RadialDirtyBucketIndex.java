package dev.voxelc.core.streaming;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.Arrays;

/**
 * Dual-tier camera-relative Chebyshev XZ radial bucket index for {@link
 * WorldSectionResidencyTable}.
 *
 * <p>Partitions {@code STATE_DIRTY} slots into:
 *
 * <ul>
 *   <li>{@link #TIER_SURFACE}: visible surface/unclassified geometry and high-priority edits;
 *   <li>{@link #TIER_SUBSURFACE}: deep subsurface caves ({@code sy < colTopSy - 2}) and light-only
 *       tweaks on already-resident GPU sections.
 * </ul>
 *
 * Also maintains an exact O(1) {@link #unrenderedSurfaceDirtyCount()} counter and per-ring
 * unrendered-surface counts so Stage-1 regime selection and outer-ring surface polling never drown
 * behind thousands of underground cave or light-update entries.
 */
final class RadialDirtyBucketIndex {

    static final int BUCKET_COUNT = WorldSectionResidencyTable.RADIAL_RING_BUCKET_COUNT;
    static final int OVERFLOW_BUCKET = WorldSectionResidencyTable.RADIAL_OVERFLOW_BUCKET;
    static final int STRICT_INNER_RINGS = WorldSectionResidencyTable.STRICT_INNER_RADIAL_RINGS;

    static final int TIER_SURFACE = 0;
    static final int TIER_SUBSURFACE = 1;
    static final int TIER_ALL = 2;

    static final byte CLASS_DIRTY = 1;
    static final byte CLASS_TIER_SUBSURFACE = 1 << 1;
    static final byte CLASS_UNRENDERED_SURFACE = 1 << 2;
    static final byte CLASS_UNKNOWN_TOP = 1 << 3;

    private static final int INITIAL_NEAR_CAPACITY = 32;
    private static final int INITIAL_FAR_CAPACITY = 64;

    private final int[][] surfaceBuckets = new int[BUCKET_COUNT][];
    private final int[] surfaceCounts = new int[BUCKET_COUNT];
    private final int[] surfaceCursors = new int[BUCKET_COUNT];
    private final int[] surfaceUnrenderedCounts = new int[BUCKET_COUNT];

    private final int[][] subsurfaceBuckets = new int[BUCKET_COUNT][];
    private final int[] subsurfaceCounts = new int[BUCKET_COUNT];
    private final int[] subsurfaceCursors = new int[BUCKET_COUNT];

    private byte[] slotRingBucket;
    private int[] slotToRingIdx;
    private byte[] slotDirtyClass;

    private int anchorCamX;
    private int anchorCamZ;
    private boolean initialized;
    private int totalUnrenderedSurfaceCount;
    private int unknownTopDirtyCount;
    private int minDirtySy = Integer.MAX_VALUE;
    private int maxDirtySy = Integer.MIN_VALUE;

    RadialDirtyBucketIndex(int initialCapacity) {
        for (int r = 0; r < BUCKET_COUNT; r++) {
            int cap = r < STRICT_INNER_RINGS ? INITIAL_NEAR_CAPACITY : INITIAL_FAR_CAPACITY;
            surfaceBuckets[r] = new int[cap];
            subsurfaceBuckets[r] = new int[cap];
        }
        allocateSlotArrays(initialCapacity);
    }

    static byte classify(long key, int dirtyFlags, boolean hasGpuSlot, int colTopSy) {
        int cls = CLASS_DIRTY;
        boolean unknownTop = colTopSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
        if (unknownTop) {
            cls |= CLASS_UNKNOWN_TOP;
        }
        int sy = PackedNodeKey.originSectionY(key);
        boolean deepSubsurface = !unknownTop && sy < colTopSy - 2;
        boolean lightOnlyResident =
                hasGpuSlot && (dirtyFlags & ~WorldSectionResidencyTable.DIRTY_LIGHT) == 0;
        boolean highPrio = (dirtyFlags & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY) != 0;
        if (!highPrio && (deepSubsurface || lightOnlyResident)) {
            cls |= CLASS_TIER_SUBSURFACE;
        }
        if (!hasGpuSlot && !deepSubsurface) {
            cls |= CLASS_UNRENDERED_SURFACE;
        }
        return (byte) cls;
    }

    void allocateSlotArrays(int capacity) {
        slotRingBucket = new byte[capacity];
        Arrays.fill(slotRingBucket, (byte) -1);
        slotToRingIdx = new int[capacity];
        Arrays.fill(slotToRingIdx, -1);
        slotDirtyClass = new byte[capacity];
        Arrays.fill(surfaceCounts, 0);
        Arrays.fill(surfaceCursors, 0);
        Arrays.fill(surfaceUnrenderedCounts, 0);
        Arrays.fill(subsurfaceCounts, 0);
        Arrays.fill(subsurfaceCursors, 0);
        totalUnrenderedSurfaceCount = 0;
        unknownTopDirtyCount = 0;
        minDirtySy = Integer.MAX_VALUE;
        maxDirtySy = Integer.MIN_VALUE;
    }

    void reset() {
        Arrays.fill(slotRingBucket, (byte) -1);
        Arrays.fill(slotToRingIdx, -1);
        Arrays.fill(slotDirtyClass, (byte) 0);
        Arrays.fill(surfaceCounts, 0);
        Arrays.fill(surfaceCursors, 0);
        Arrays.fill(surfaceUnrenderedCounts, 0);
        Arrays.fill(subsurfaceCounts, 0);
        Arrays.fill(subsurfaceCursors, 0);
        initialized = false;
        totalUnrenderedSurfaceCount = 0;
        unknownTopDirtyCount = 0;
        minDirtySy = Integer.MAX_VALUE;
        maxDirtySy = Integer.MIN_VALUE;
    }

    void clearSlotMetadata(int idx) {
        slotRingBucket[idx] = -1;
        slotToRingIdx[idx] = -1;
        slotDirtyClass[idx] = 0;
    }

    int unrenderedSurfaceDirtyCount() {
        return totalUnrenderedSurfaceCount;
    }

    int unknownTopDirtyCount() {
        return unknownTopDirtyCount;
    }

    int minDirtySy() {
        return minDirtySy;
    }

    int maxDirtySy() {
        return maxDirtySy;
    }

    void onDirtyAdded(int idx, long key, byte cls) {
        byte prev = slotDirtyClass[idx];
        if (prev != 0) {
            reclassifySlot(idx, cls);
            return;
        }
        slotDirtyClass[idx] = cls;
        if ((cls & CLASS_UNRENDERED_SURFACE) != 0) {
            totalUnrenderedSurfaceCount++;
        }
        if ((cls & CLASS_UNKNOWN_TOP) != 0) {
            unknownTopDirtyCount++;
        }
        if (PackedNodeKey.nodeShift(key) == 0) {
            int sy = PackedNodeKey.originSectionY(key);
            if (sy < minDirtySy) {
                minDirtySy = sy;
            }
            if (sy > maxDirtySy) {
                maxDirtySy = sy;
            }
        }
        if (initialized && slotRingBucket[idx] < 0) {
            int b = computeBucket(key, anchorCamX, anchorCamZ);
            insertIntoBucket(idx, b, cls);
        }
    }

    void onDirtyRemoved(int idx, int remainingDirtyCount) {
        byte prev = slotDirtyClass[idx];
        if (prev == 0) {
            return;
        }
        if ((prev & CLASS_UNRENDERED_SURFACE) != 0) {
            totalUnrenderedSurfaceCount--;
        }
        if ((prev & CLASS_UNKNOWN_TOP) != 0) {
            unknownTopDirtyCount--;
        }
        if (slotRingBucket[idx] >= 0) {
            removeFromBucket(idx, prev);
        }
        slotDirtyClass[idx] = 0;
        if (remainingDirtyCount == 0) {
            minDirtySy = Integer.MAX_VALUE;
            maxDirtySy = Integer.MIN_VALUE;
        }
    }

    boolean reclassifySlot(int idx, byte newCls) {
        byte oldCls = slotDirtyClass[idx];
        if (oldCls == 0 || oldCls == newCls) {
            return false;
        }
        boolean oldUnrendered = (oldCls & CLASS_UNRENDERED_SURFACE) != 0;
        boolean newUnrendered = (newCls & CLASS_UNRENDERED_SURFACE) != 0;
        if (oldUnrendered != newUnrendered) {
            totalUnrenderedSurfaceCount += newUnrendered ? 1 : -1;
        }
        boolean oldUnknown = (oldCls & CLASS_UNKNOWN_TOP) != 0;
        boolean newUnknown = (newCls & CLASS_UNKNOWN_TOP) != 0;
        if (oldUnknown != newUnknown) {
            unknownTopDirtyCount += newUnknown ? 1 : -1;
        }
        int b = slotRingBucket[idx];
        if (b >= 0) {
            boolean oldSub = (oldCls & CLASS_TIER_SUBSURFACE) != 0;
            boolean newSub = (newCls & CLASS_TIER_SUBSURFACE) != 0;
            if (oldSub != newSub) {
                removeFromBucket(idx, oldCls);
                insertIntoBucket(idx, b, newCls);
            } else if (oldUnrendered != newUnrendered) {
                surfaceUnrenderedCounts[b] += newUnrendered ? 1 : -1;
            }
        }
        slotDirtyClass[idx] = newCls;
        return true;
    }

    void ensureAnchor(int camSecX, int camSecZ, int dirtyCount, int[] dirtySlotList, long[] keys) {
        if (initialized) {
            int drift = Math.max(Math.abs(camSecX - anchorCamX), Math.abs(camSecZ - anchorCamZ));
            if (drift == 0 || (dirtyCount > 256 && drift <= 2)) {
                return;
            }
        }
        Arrays.fill(surfaceCounts, 0);
        Arrays.fill(surfaceCursors, 0);
        Arrays.fill(surfaceUnrenderedCounts, 0);
        Arrays.fill(subsurfaceCounts, 0);
        Arrays.fill(subsurfaceCursors, 0);
        anchorCamX = camSecX;
        anchorCamZ = camSecZ;
        initialized = true;
        byte[] clsArr = slotDirtyClass;
        for (int i = 0; i < dirtyCount; i++) {
            int idx = dirtySlotList[i];
            int b = computeBucket(keys[idx], camSecX, camSecZ);
            insertIntoBucket(idx, b, clsArr[idx]);
        }
    }

    int anchorDrift(int camSecX, int camSecZ) {
        return Math.max(Math.abs(camSecX - anchorCamX), Math.abs(camSecZ - anchorCamZ));
    }

    void visitRadial(
            int tier,
            int camSecX,
            int camSecZ,
            int maxChebDist,
            WorldSectionResidencyTable.RingStopPredicate stopPredicate,
            WorldSectionResidencyTable.OuterRingEntryStopPredicate outerEntryStop,
            int maxEntriesPerOuterRing,
            int maxTotalOuterVisits,
            long[] keyArr,
            byte[] flagArr,
            long[] genArr,
            byte[] lodArr,
            byte[] gpuArr,
            WorldSectionResidencyTable.DirtyEntryVisitor visitor,
            WorldStreamingScheduler directScheduler) {
        int anchorDrift = anchorDrift(camSecX, camSecZ);
        int maxDistWithDrift =
                maxChebDist >= OVERFLOW_BUCKET - anchorDrift
                        ? OVERFLOW_BUCKET
                        : Math.max(0, maxChebDist + anchorDrift);
        int strictInnerLimit = STRICT_INNER_RINGS + anchorDrift;
        boolean unboundedOuter =
                outerEntryStop == null && maxEntriesPerOuterRing <= 0 && maxTotalOuterVisits <= 0;
        int totalOuterVisited = 0;
        for (int r = 0; r <= maxDistWithDrift; r++) {
            if (stopPredicate != null
                    && stopPredicate.canStopBeforeRing(Math.max(0, r - anchorDrift))) {
                break;
            }
            if (tier == TIER_SURFACE || tier == TIER_ALL) {
                int delta =
                        visitRingBucket(
                                r,
                                strictInnerLimit,
                                unboundedOuter,
                                surfaceBuckets[r],
                                surfaceCounts[r],
                                surfaceCursors,
                                maxEntriesPerOuterRing,
                                maxTotalOuterVisits,
                                totalOuterVisited,
                                keyArr,
                                flagArr,
                                genArr,
                                lodArr,
                                gpuArr,
                                outerEntryStop,
                                visitor,
                                directScheduler);
                if (delta < 0) {
                    return;
                }
                if (r > strictInnerLimit && !unboundedOuter) {
                    totalOuterVisited += delta;
                }
            }
            if (tier == TIER_SUBSURFACE || tier == TIER_ALL) {
                int delta =
                        visitRingBucket(
                                r,
                                strictInnerLimit,
                                unboundedOuter,
                                subsurfaceBuckets[r],
                                subsurfaceCounts[r],
                                subsurfaceCursors,
                                maxEntriesPerOuterRing,
                                maxTotalOuterVisits,
                                totalOuterVisited,
                                keyArr,
                                flagArr,
                                genArr,
                                lodArr,
                                gpuArr,
                                outerEntryStop,
                                visitor,
                                directScheduler);
                if (delta < 0) {
                    return;
                }
                if (r > strictInnerLimit && !unboundedOuter) {
                    totalOuterVisited += delta;
                }
            }
        }
    }

    int countDirtyWithinChebyshevXzCapped(
            int camSecX,
            int camSecZ,
            int maxChebDist,
            int stopAt,
            boolean unrenderedSurfaceOnly,
            int dirtyCount,
            int[] dirtySlotList,
            long[] keyArr) {
        int totalAvailable = unrenderedSurfaceOnly ? totalUnrenderedSurfaceCount : dirtyCount;
        if (totalAvailable == 0 || maxChebDist < 0) {
            return 0;
        }
        if (stopAt != Integer.MAX_VALUE && totalAvailable < stopAt) {
            return 0;
        }
        if (initialized) {
            int drift = anchorDrift(camSecX, camSecZ);
            int matched = 0;
            int guaranteedMax = Math.min(maxChebDist - drift, OVERFLOW_BUCKET - 1);
            for (int r = 0; r <= guaranteedMax; r++) {
                matched +=
                        unrenderedSurfaceOnly
                                ? surfaceUnrenderedCounts[r]
                                : (surfaceCounts[r] + subsurfaceCounts[r]);
                if (matched >= stopAt) {
                    return matched;
                }
            }
            int bandStart = Math.max(0, guaranteedMax + 1);
            int bandEnd =
                    maxChebDist >= OVERFLOW_BUCKET - drift
                            ? OVERFLOW_BUCKET
                            : Math.min(OVERFLOW_BUCKET, maxChebDist + drift);
            for (int r = bandStart; r <= bandEnd; r++) {
                matched =
                        countBucketMatches(
                                surfaceBuckets[r],
                                surfaceCounts[r],
                                camSecX,
                                camSecZ,
                                maxChebDist,
                                stopAt,
                                unrenderedSurfaceOnly,
                                keyArr,
                                matched);
                if (matched >= stopAt) {
                    return matched;
                }
                if (!unrenderedSurfaceOnly) {
                    matched =
                            countBucketMatches(
                                    subsurfaceBuckets[r],
                                    subsurfaceCounts[r],
                                    camSecX,
                                    camSecZ,
                                    maxChebDist,
                                    stopAt,
                                    false,
                                    keyArr,
                                    matched);
                    if (matched >= stopAt) {
                        return matched;
                    }
                }
            }
            return matched;
        }
        int matched = 0;
        byte[] clsArr = slotDirtyClass;
        for (int i = 0; i < dirtyCount; i++) {
            int idx = dirtySlotList[i];
            if (unrenderedSurfaceOnly && (clsArr[idx] & CLASS_UNRENDERED_SURFACE) == 0) {
                continue;
            }
            long key = keyArr[idx];
            int sx = PackedNodeKey.originSectionX(key);
            int sz = PackedNodeKey.originSectionZ(key);
            if (Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)) <= maxChebDist
                    && ++matched >= stopAt) {
                return matched;
            }
        }
        return matched;
    }

    private int countBucketMatches(
            int[] bucket,
            int rCount,
            int camSecX,
            int camSecZ,
            int maxChebDist,
            int stopAt,
            boolean unrenderedSurfaceOnly,
            long[] keyArr,
            int matched) {
        if (rCount == 0) {
            return matched;
        }
        byte[] clsArr = slotDirtyClass;
        for (int i = 0; i < rCount; i++) {
            int idx = bucket[i];
            if (unrenderedSurfaceOnly && (clsArr[idx] & CLASS_UNRENDERED_SURFACE) == 0) {
                continue;
            }
            long key = keyArr[idx];
            int sx = PackedNodeKey.originSectionX(key);
            int sz = PackedNodeKey.originSectionZ(key);
            if (Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)) <= maxChebDist
                    && ++matched >= stopAt) {
                return matched;
            }
        }
        return matched;
    }

    private int visitRingBucket(
            int r,
            int strictInnerLimit,
            boolean unboundedOuter,
            int[] bucket,
            int rCount,
            int[] cursors,
            int maxEntriesPerOuterRing,
            int maxTotalOuterVisits,
            int totalOuterVisited,
            long[] keyArr,
            byte[] flagArr,
            long[] genArr,
            byte[] lodArr,
            byte[] gpuArr,
            WorldSectionResidencyTable.OuterRingEntryStopPredicate outerEntryStop,
            WorldSectionResidencyTable.DirtyEntryVisitor visitor,
            WorldStreamingScheduler directScheduler) {
        if (rCount == 0) {
            return 0;
        }
        if (r <= strictInnerLimit || unboundedOuter) {
            if (directScheduler != null) {
                for (int i = 0; i < rCount; i++) {
                    int idx = bucket[i];
                    int flags = flagArr[idx] & 0xFF;
                    if ((flags & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY) != 0) {
                        continue;
                    }
                    directScheduler.visitDirtyFromTable(
                            idx, keyArr[idx], flags, lodArr[idx], gpuArr[idx] != 0);
                }
            } else {
                for (int i = 0; i < rCount; i++) {
                    int idx = bucket[i];
                    int flags = flagArr[idx] & 0xFF;
                    if ((flags & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY) != 0) {
                        continue;
                    }
                    visitor.accept(keyArr[idx], flags, genArr[idx], lodArr[idx]);
                }
            }
            return 0;
        }
        if (maxTotalOuterVisits > 0 && totalOuterVisited >= maxTotalOuterVisits) {
            return -1;
        }
        int remTotal = maxTotalOuterVisits - totalOuterVisited;
        boolean hasTotalCap = maxTotalOuterVisits > 0;
        return (maxEntriesPerOuterRing > 0 && rCount > maxEntriesPerOuterRing)
                ? visitOuterRingStrided(
                        r,
                        bucket,
                        rCount,
                        cursors,
                        keyArr,
                        flagArr,
                        genArr,
                        lodArr,
                        gpuArr,
                        maxEntriesPerOuterRing,
                        remTotal,
                        hasTotalCap,
                        outerEntryStop,
                        visitor,
                        directScheduler)
                : visitOuterRingSequential(
                        r,
                        bucket,
                        rCount,
                        cursors,
                        keyArr,
                        flagArr,
                        genArr,
                        lodArr,
                        gpuArr,
                        maxEntriesPerOuterRing,
                        remTotal,
                        hasTotalCap,
                        outerEntryStop,
                        visitor,
                        directScheduler);
    }

    private static int visitOuterRingStrided(
            int ring,
            int[] bucket,
            int rCount,
            int[] cursors,
            long[] keyArr,
            byte[] flagArr,
            long[] genArr,
            byte[] lodArr,
            byte[] gpuArr,
            int maxPerRing,
            int remTotal,
            boolean hasTotalCap,
            WorldSectionResidencyTable.OuterRingEntryStopPredicate outerEntryStop,
            WorldSectionResidencyTable.DirtyEntryVisitor visitor,
            WorldStreamingScheduler directScheduler) {
        int stride = Math.max(1, rCount / maxPerRing);
        int phase = cursors[ring];
        if (phase < 0 || phase >= stride) {
            phase = 0;
        }
        int nextPhase = (phase + 1 < stride) ? (phase + 1) : 0;
        int visited = 0;
        for (int pos = phase; pos < rCount && visited < maxPerRing; pos += stride) {
            int idx = bucket[pos];
            int flags = flagArr[idx] & 0xFF;
            if ((flags & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY) != 0) {
                continue;
            }
            if (directScheduler != null) {
                directScheduler.visitDirtyFromTable(
                        idx, keyArr[idx], flags, lodArr[idx], gpuArr[idx] != 0);
            } else {
                visitor.accept(keyArr[idx], flags, genArr[idx], lodArr[idx]);
            }
            visited++;
            if ((outerEntryStop != null && (visited & 15) == 0 && outerEntryStop.shouldStopNow())
                    || (hasTotalCap && visited >= remTotal)) {
                cursors[ring] = nextPhase;
                return -1;
            }
        }
        cursors[ring] = nextPhase;
        return visited;
    }

    private static int visitOuterRingSequential(
            int ring,
            int[] bucket,
            int rCount,
            int[] cursors,
            long[] keyArr,
            byte[] flagArr,
            long[] genArr,
            byte[] lodArr,
            byte[] gpuArr,
            int maxPerRing,
            int remTotal,
            boolean hasTotalCap,
            WorldSectionResidencyTable.OuterRingEntryStopPredicate outerEntryStop,
            WorldSectionResidencyTable.DirtyEntryVisitor visitor,
            WorldStreamingScheduler directScheduler) {
        int cursor = cursors[ring];
        if (cursor < 0 || cursor >= rCount) {
            cursor = 0;
        }
        int visited = 0;
        boolean sliceAdvanced = false;
        for (int k = 0; k < rCount; k++) {
            int pos = cursor + k;
            if (pos >= rCount) {
                pos -= rCount;
            }
            int idx = bucket[pos];
            int flags = flagArr[idx] & 0xFF;
            if ((flags & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY) != 0) {
                continue;
            }
            if (directScheduler != null) {
                directScheduler.visitDirtyFromTable(
                        idx, keyArr[idx], flags, lodArr[idx], gpuArr[idx] != 0);
            } else {
                visitor.accept(keyArr[idx], flags, genArr[idx], lodArr[idx]);
            }
            visited++;
            if ((outerEntryStop != null && (visited & 15) == 0 && outerEntryStop.shouldStopNow())
                    || (hasTotalCap && visited >= remTotal)) {
                int nextCursor = pos + 1;
                cursors[ring] = nextCursor >= rCount ? 0 : nextCursor;
                return -1;
            }
            if (maxPerRing > 0 && visited >= maxPerRing && k + 1 < rCount) {
                int nextCursor = pos + 1;
                cursors[ring] = nextCursor >= rCount ? 0 : nextCursor;
                sliceAdvanced = true;
                break;
            }
        }
        if (!sliceAdvanced) {
            cursors[ring] = 0;
        }
        return visited;
    }

    private void insertIntoBucket(int idx, int b, byte cls) {
        boolean subsurface = (cls & CLASS_TIER_SUBSURFACE) != 0;
        int[][] buckets = subsurface ? subsurfaceBuckets : surfaceBuckets;
        int[] counts = subsurface ? subsurfaceCounts : surfaceCounts;
        int[] bucket = buckets[b];
        int pos = counts[b];
        if (pos == bucket.length) {
            bucket = Arrays.copyOf(bucket, bucket.length << 1);
            buckets[b] = bucket;
        }
        bucket[pos] = idx;
        counts[b] = pos + 1;
        slotRingBucket[idx] = (byte) b;
        slotToRingIdx[idx] = pos;
        if ((cls & CLASS_UNRENDERED_SURFACE) != 0) {
            surfaceUnrenderedCounts[b]++;
        }
    }

    private void removeFromBucket(int idx, byte cls) {
        int b = slotRingBucket[idx];
        if (b < 0) {
            return;
        }
        boolean subsurface = (cls & CLASS_TIER_SUBSURFACE) != 0;
        int[][] buckets = subsurface ? subsurfaceBuckets : surfaceBuckets;
        int[] counts = subsurface ? subsurfaceCounts : surfaceCounts;
        int pos = slotToRingIdx[idx];
        int lastPos = --counts[b];
        int[] bucket = buckets[b];
        if (pos != lastPos) {
            int movedSlot = bucket[lastPos];
            bucket[pos] = movedSlot;
            slotToRingIdx[movedSlot] = pos;
        }
        if ((cls & CLASS_UNRENDERED_SURFACE) != 0) {
            surfaceUnrenderedCounts[b]--;
        }
        slotRingBucket[idx] = -1;
        slotToRingIdx[idx] = -1;
    }

    private static int computeBucket(long key, int camX, int camZ) {
        long dx = Math.abs((long) PackedNodeKey.originSectionX(key) - camX);
        long dz = Math.abs((long) PackedNodeKey.originSectionZ(key) - camZ);
        long cheb = Math.max(dx, dz);
        return cheb >= OVERFLOW_BUCKET ? OVERFLOW_BUCKET : (int) cheb;
    }
}
