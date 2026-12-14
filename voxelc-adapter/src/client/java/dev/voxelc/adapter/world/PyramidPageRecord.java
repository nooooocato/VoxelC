package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.VclodCodec;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single authoritative control block for one {@code 16×16}-chunk ({@code 256 m}) pyramid page
 * {@code (pageX, pageZ)}, unifying persisted disk bitmasks, page-level {@code LOD 1} load state,
 * {@code 4} {@code 8×8} quadrant RAM buckets, and monotonic sequence-fenced flushing.
 *
 * <p>Replaces the legacy split-brain {@code RegionRamState} + scattered concurrent {@code Set}s
 * so at most one {@code encode -> write} pipeline can run per page and out-of-order stale
 * overwrites or phantom sibling states are structurally impossible.
 */
final class PyramidPageRecord {

    static final int QUADRANT_COUNT = 4;

    record SectionLodKey(long sectionKey, byte lodLevel) {
    }

    /** In-memory {@code 8×8}-chunk quadrant storage inside a {@link PyramidPageRecord}. */
    static final class QuadrantData {
        final int quadrantIndex;
        final int regionX;
        final int regionZ;
        final long regionKey;
        final ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> byKey = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry>> byColumn =
                new ConcurrentHashMap<>();
        volatile boolean dirty;
        int dirtyLodMask;
        long firstDirtyNanos;
        long lastDirtyNanos;
        int estimatedDirtyBytes;
        volatile boolean hasPreExistingDiskData;
        volatile long lastFlushedDiskBytes;

        QuadrantData(int quadrantIndex, int regionX, int regionZ) {
            this.quadrantIndex = quadrantIndex;
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.regionKey = VclodRegionDiskCache.packRegionKey(regionX, regionZ);
        }

        void clearRamEntries() {
            byKey.clear();
            byColumn.clear();
            dirty = false;
            dirtyLodMask = 0;
            estimatedDirtyBytes = 0;
            firstDirtyNanos = 0L;
            lastDirtyNanos = 0L;
        }
    }

    /** Immutable snapshot of dirty entries inside one page tagged with its {@link #mutationSeq}. */
    record FlushSnapshot(
            long mutationSeq,
            int dirtyQuadrantMask,
            int dirtyLodMask,
            List<VclodCodec.RegionEntry> entries) {
    }

    final int pageX;
    final int pageZ;
    final long pageCoordKey;
    final Object stateLock = new Object();
    final Object ioMonitor = new Object();
    final AtomicBoolean lod1LoadQueued = new AtomicBoolean(false);
    final AtomicBoolean fullLoadQueued = new AtomicBoolean(false);
    final AtomicBoolean flushInFlight = new AtomicBoolean(false);

    private final QuadrantData[] quadrants = new QuadrantData[QUADRANT_COUNT];

    volatile int persistedLodMask;
    volatile int persistedQuadrantMask;
    volatile int ramQuadrantMask;
    volatile int dirtyQuadrantMask;
    volatile boolean lod1LoadedFromDisk;
    volatile boolean fullLoadedFromDisk;
    volatile boolean rollupBackfillPending;
    volatile boolean rollupBackfillAttempted;
    volatile boolean rollupPendingOverride;
    volatile boolean backpressureQueued;
    volatile boolean needsBackpressureReflush;
    volatile long ramMutationSeq;
    volatile long flushedSeq;

    PyramidPageRecord(int pageX, int pageZ, long pageCoordKey) {
        this.pageX = pageX;
        this.pageZ = pageZ;
        this.pageCoordKey = pageCoordKey;
        int baseRx = pageX << 1;
        int baseRz = pageZ << 1;
        for (int q = 0; q < QUADRANT_COUNT; q++) {
            int rx = baseRx + (q & 1);
            int rz = baseRz + (q >>> 1);
            this.quadrants[q] = new QuadrantData(q, rx, rz);
        }
    }

    static int quadrantIndex(int regionX, int regionZ) {
        return (regionX & 1) | ((regionZ & 1) << 1);
    }

    QuadrantData quadrant(int q) {
        return quadrants[q];
    }

    QuadrantData quadrantForRegion(int regionX, int regionZ) {
        return quadrants[quadrantIndex(regionX, regionZ)];
    }

    boolean hasAnyPersistedPage() {
        return persistedLodMask != 0;
    }

    boolean hasPersistedLod(int lodLevel) {
        return lodLevel >= 1 && lodLevel <= 4 && (persistedLodMask & (1 << lodLevel)) != 0;
    }

    boolean hasRegionData(int q) {
        int bit = 1 << q;
        return ((ramQuadrantMask | dirtyQuadrantMask) & bit) != 0
                || (persistedLodMask != 0 && (persistedQuadrantMask & bit) != 0);
    }

    boolean hasLod1RegionData(int q) {
        int bit = 1 << q;
        if (((ramQuadrantMask | dirtyQuadrantMask) & bit) != 0) {
            return true;
        }
        return (persistedLodMask & (1 << 1)) != 0 && (persistedQuadrantMask & bit) != 0;
    }

    boolean hasPersistedQuadrant(int q) {
        return persistedLodMask != 0 && (persistedQuadrantMask & (1 << q)) != 0;
    }

    boolean isQuadrantDirty(int q) {
        return backpressureQueuedForQuadrant(q) || (dirtyQuadrantMask & (1 << q)) != 0;
    }

    private boolean backpressureQueuedForQuadrant(int q) {
        return backpressureQueued && ((dirtyQuadrantMask & (1 << q)) != 0 || quadrants[q].dirty);
    }

    boolean isAnyDirty() {
        return dirtyQuadrantMask != 0;
    }

    boolean isPageRollupPending() {
        return rollupPendingOverride || rollupBackfillPending || flushInFlight.get() || backpressureQueued;
    }

    boolean isQuadrantLoadedInRam(int q) {
        int bit = 1 << q;
        if (persistedLodMask == 0 || (persistedQuadrantMask & bit) == 0) {
            return true;
        }
        return lod1LoadedFromDisk || fullLoadedFromDisk;
    }

    /** Registers a newly persisted or discovered disk LOD page bit without erasing already-decoded quadrant truth. */
    void recordPersistedLodBit(int lodLevel) {
        synchronized (stateLock) {
            persistedLodMask |= (1 << lodLevel);
            if (lod1LoadedFromDisk || fullLoadedFromDisk) {
                int ramMask = computeNonEmptyRamQuadrantMaskLocked();
                persistedQuadrantMask |= ramMask;
            } else {
                persistedQuadrantMask = 0b1111;
            }
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                if ((persistedQuadrantMask & (1 << q)) != 0) {
                    quadrants[q].hasPreExistingDiskData = true;
                }
            }
        }
    }

    /** Inserts one RAM entry in {@code q} atomically advancing {@link #ramMutationSeq}. */
    int putEntry(int q, long colKey, SectionLodKey subKey, VclodCodec.RegionEntry entry, long nowNanos) {
        QuadrantData qd = quadrants[q];
        int bit = 1 << q;
        synchronized (stateLock) {
            boolean persisted = (persistedLodMask != 0) && ((persistedQuadrantMask & bit) != 0);
            if (!persisted) {
                if ((entry.lodLevel() & 0xFF) == 1) {
                    // Only mark LOD 1 warm if this quadrant has no un-decoded LOD 1 disk data.
                    if ((persistedLodMask & (1 << 1)) == 0) {
                        lod1LoadedFromDisk = true;
                    }
                }
            } else {
                qd.hasPreExistingDiskData = true;
            }
            VclodCodec.RegionEntry prev = qd.byKey.put(subKey, entry);
            qd.byColumn.computeIfAbsent(colKey, _ -> new ConcurrentHashMap<>()).put(subKey, entry);
            int delta = entry.rawByteEstimate() - (prev != null ? prev.rawByteEstimate() : 0);
            qd.estimatedDirtyBytes = Math.max(0, qd.estimatedDirtyBytes + delta);
            if (!qd.dirty) {
                qd.firstDirtyNanos = nowNanos;
                qd.dirty = true;
            }
            qd.lastDirtyNanos = nowNanos;
            qd.dirtyLodMask |= 1 << Math.clamp(entry.lodLevel() & 0xFF, 1, 4);
            ramQuadrantMask |= bit;
            dirtyQuadrantMask |= bit;
            ramMutationSeq++;
            return Integer.bitCount(dirtyQuadrantMask);
        }
    }

    /** Finalizes page-level disk decode and clears phantom empty quadrants cleanly. */
    void finishDiskLoad(boolean fullMultiLod, int decodedQuadrantMask) {
        finishDiskLoad(fullMultiLod, decodedQuadrantMask, true);
    }

    /** Finalizes page-level disk decode without wiping LOD 2..4 presence when no LOD 1 page existed. */
    void finishDiskLoad(boolean fullMultiLod, int decodedQuadrantMask, boolean canClearPhantomQuadrants) {
        synchronized (stateLock) {
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                int bit = 1 << q;
                QuadrantData qd = quadrants[q];
                boolean hasAny = !qd.byKey.isEmpty();
                if (hasAny) {
                    ramQuadrantMask |= bit;
                } else {
                    ramQuadrantMask &= ~bit;
                }
                if ((decodedQuadrantMask & bit) != 0) {
                    persistedQuadrantMask |= bit;
                    qd.hasPreExistingDiskData = true;
                } else if (canClearPhantomQuadrants) {
                    persistedQuadrantMask &= ~bit;
                    qd.hasPreExistingDiskData = false;
                }
            }
            if (canClearPhantomQuadrants) {
                lod1LoadedFromDisk = true;
            }
            if (fullMultiLod) {
                fullLoadedFromDisk = true;
            }
        }
    }

    /** Captures a sorted immutable flush snapshot of all dirty quadrants inside this page. */
    FlushSnapshot captureDirtyFlushSnapshot(Comparator<VclodCodec.RegionEntry> entryOrder) {
        synchronized (stateLock) {
            if (dirtyQuadrantMask == 0) {
                return null;
            }
            List<VclodCodec.RegionEntry> snapshot = new ArrayList<>();
            int combinedDirtyMask = 0;
            int dQuadMask = 0;
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                QuadrantData qd = quadrants[q];
                if (!qd.dirty) {
                    continue;
                }
                dQuadMask |= (1 << q);
                combinedDirtyMask |= qd.dirtyLodMask;
                snapshot.addAll(qd.byKey.values());
            }
            if (dQuadMask == 0) {
                dirtyQuadrantMask = 0;
                return null;
            }
            snapshot.sort(entryOrder);
            return new FlushSnapshot(ramMutationSeq, dQuadMask, combinedDirtyMask, snapshot);
        }
    }

    /** Commits a completed disk write onto this page record; newer mutations stay marked dirty automatically. */
    int commitFlush(
            FlushSnapshot snap,
            int updatedDiskLodMask,
            long writesDelta,
            long bytesDelta,
            boolean rollupComplete) {
        synchronized (stateLock) {
            if (updatedDiskLodMask != 0) {
                persistedLodMask |= updatedDiskLodMask;
            }
            flushedSeq = Math.max(flushedSeq, snap.mutationSeq());
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                if ((snap.dirtyQuadrantMask() & (1 << q)) == 0) {
                    continue;
                }
                QuadrantData qd = quadrants[q];
                if (writesDelta > 0L) {
                    qd.lastFlushedDiskBytes = Math.max(qd.lastFlushedDiskBytes, bytesDelta);
                }
                if (!qd.byKey.isEmpty()) {
                    persistedQuadrantMask |= (1 << q);
                    qd.hasPreExistingDiskData = true;
                }
            }
            if (rollupComplete && (persistedLodMask & 0b11100) != 0) {
                rollupBackfillPending = false;
            }
            if (ramMutationSeq == flushedSeq) {
                for (int q = 0; q < QUADRANT_COUNT; q++) {
                    QuadrantData qd = quadrants[q];
                    qd.dirty = false;
                    qd.dirtyLodMask = 0;
                    qd.estimatedDirtyBytes = 0;
                }
                dirtyQuadrantMask = 0;
                backpressureQueued = false;
                needsBackpressureReflush = false;
            }
            return Integer.bitCount(dirtyQuadrantMask);
        }
    }

    /** Drops dirty RAM entries when closing after failed/aborted shutdown flush. */
    void discardDirtyOnAbort() {
        synchronized (stateLock) {
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                quadrants[q].clearRamEntries();
            }
            ramQuadrantMask = 0;
            dirtyQuadrantMask = 0;
            lod1LoadedFromDisk = false;
            fullLoadedFromDisk = false;
            backpressureQueued = false;
            needsBackpressureReflush = false;
        }
    }

    /** Clears clean RAM entries on LRU eviction while keeping persisted disk flags intact. */
    boolean tryEvictCleanRam() {
        if (dirtyQuadrantMask != 0 || lod1LoadQueued.get() || fullLoadQueued.get() || flushInFlight.get()) {
            return false;
        }
        synchronized (stateLock) {
            if (dirtyQuadrantMask != 0 || lod1LoadQueued.get() || fullLoadQueued.get() || flushInFlight.get()) {
                return false;
            }
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                quadrants[q].clearRamEntries();
            }
            ramQuadrantMask = 0;
            lod1LoadedFromDisk = false;
            fullLoadedFromDisk = false;
            return true;
        }
    }

    int populatedRamQuadrantCount() {
        return Integer.bitCount(ramQuadrantMask);
    }

    int dirtyQuadrantCount() {
        return Integer.bitCount(dirtyQuadrantMask);
    }

    long earliestDirtyNanos() {
        synchronized (stateLock) {
            long min = Long.MAX_VALUE;
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                if (quadrants[q].dirty) {
                    min = Math.min(min, quadrants[q].firstDirtyNanos);
                }
            }
            return min;
        }
    }

    private int computeNonEmptyRamQuadrantMaskLocked() {
        int mask = 0;
        for (int q = 0; q < QUADRANT_COUNT; q++) {
            if (!quadrants[q].byKey.isEmpty()) {
                mask |= (1 << q);
            }
        }
        return mask;
    }
}
