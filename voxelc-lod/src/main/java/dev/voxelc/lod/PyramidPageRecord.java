package dev.voxelc.lod;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Single authoritative control block for one {@code 16×16}-chunk ({@code 256 m}) pyramid page
 * {@code (pageX, pageZ)}, unifying persisted disk bitmasks, page-level {@code LOD 1} load state,
 * {@code 4} {@code 8×8} quadrant RAM buckets, and monotonic sequence-fenced flushing.
 */
public final class PyramidPageRecord {

    public static final int QUADRANT_COUNT = 4;

    /**
     * Initial unknown 32-bit vertical {@code ny in [-16..+15]} occupancy mask for {@code LOD 2..4}
     * pages.
     */
    public static final int UNKNOWN_NON_EMPTY_NY_MASK = 0xFFFF_FFFF;

    private static final int[] INITIAL_NON_EMPTY_NY_MASKS =
            new int[] {
                UNKNOWN_NON_EMPTY_NY_MASK, UNKNOWN_NON_EMPTY_NY_MASK, UNKNOWN_NON_EMPTY_NY_MASK
            };

    public record SectionLodKey(long sectionKey, byte lodLevel) {
        public SectionLodKey {
            sectionKey = PackedNodeKey.stripTier(sectionKey);
        }
    }

    /** In-memory {@code 8×8}-chunk quadrant storage inside a {@link PyramidPageRecord}. */
    public static final class QuadrantData {
        public final int quadrantIndex;
        public final int regionX;
        public final int regionZ;
        public final long regionKey;
        public final ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> byKey =
                new ConcurrentHashMap<>();
        public final ConcurrentHashMap<
                        Long, ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry>>
                byColumn = new ConcurrentHashMap<>();
        public final ConcurrentHashMap<Long, VclodCodec.RegionEntry> folded2mByKey =
                new ConcurrentHashMap<>();
        public final PrimitiveLongObjectMap<VclodCodec.RegionEntry> fastByPackedKey =
                new PrimitiveLongObjectMap<>();
        public final PrimitiveLongObjectMap<VclodCodec.RegionEntry> fastFolded2mByKey =
                new PrimitiveLongObjectMap<>();

        /**
         * Exact per-column 64-bit occupancy mask of renderable {@code LOD 1} sections for {@code sy
         * in [-4..59]}.
         */
        public final AtomicLongArray columnNonEmptyLod1SyMask = new AtomicLongArray(64);

        public volatile boolean hasOutOfRangeSyLod1;
        public volatile long populatedColMask64;
        public volatile long populatedLod1ColMask64;

        /**
         * Exact 64-bit mask of columns containing >= 1 renderable {@code fine1m} ({@code L1_1M})
         * section in RAM.
         */
        public volatile long populatedFine1mColMask64;

        /**
         * Exact 64-bit mask of non-tombstone {@code LOD 1} columns persisted on disk (survives
         * clean-RAM eviction).
         */
        public volatile long persistedLod1ColMask64;

        public volatile boolean persistedLod1ColMaskKnown;
        public volatile boolean dirty;
        public int dirtyLodMask;
        public long firstDirtyNanos;
        public long lastDirtyNanos;
        public long postSnapFirstDirtyNanos;
        public int estimatedDirtyBytes;
        public long lastMutationSeq;
        public long lastSyncEditSeq;
        public volatile boolean hasPreExistingDiskData;
        public volatile boolean fullLod1InRam;
        public volatile boolean hasSyncEdit;
        public volatile long lastFlushedDiskBytes;

        /**
         * Highest {@code ramMutationSeq} at which a brand-new unpersisted quadrant or column was
         * staged.
         */
        public volatile long newUnpersistedSeq;

        public QuadrantData(int quadrantIndex, int regionX, int regionZ) {
            this.quadrantIndex = quadrantIndex;
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.regionKey = packRegionKey(regionX, regionZ);
        }

        public void clearRamEntries() {
            byKey.clear();
            byColumn.clear();
            folded2mByKey.clear();
            clearFastIndex();
            dirty = false;
            dirtyLodMask = 0;
            estimatedDirtyBytes = 0;
            firstDirtyNanos = 0L;
            lastDirtyNanos = 0L;
            postSnapFirstDirtyNanos = 0L;
            lastMutationSeq = 0L;
            lastSyncEditSeq = 0L;
            fullLod1InRam = false;
            hasSyncEdit = false;
            newUnpersistedSeq = 0L;
        }

        private void clearFastIndex() {
            fastByPackedKey.clear();
            fastFolded2mByKey.clear();
            for (int c = 0; c < 64; c++) {
                columnNonEmptyLod1SyMask.setRelease(c, 0L);
            }
            hasOutOfRangeSyLod1 = false;
            populatedColMask64 = 0L;
            populatedLod1ColMask64 = 0L;
            populatedFine1mColMask64 = 0L;
        }

        /**
         * Packs canonical 55-bit section key and 3-bit LOD level into one collision-free primitive
         * {@code long}.
         */
        public static long packSectionLodKey(long canonicalSectionKey, byte lodLevel) {
            return (PackedNodeKey.stripTier(canonicalSectionKey) & 0x007F_FFFF_FFFF_FFFFL)
                    | (((long) (lodLevel & 0x7)) << 56);
        }

        /**
         * Returns the 1-bit mask inside {@link #populatedColMask64} for chunk {@code (chunkX,
         * chunkZ)}.
         */
        public static long colMaskBit(int chunkX, int chunkZ) {
            return 1L << (((chunkZ & 7) << 3) | (chunkX & 7));
        }

        /** Wait-free, zero-allocation O(1) column occupancy test. */
        public boolean hasColumnData(int chunkX, int chunkZ) {
            return (populatedColMask64 & colMaskBit(chunkX, chunkZ)) != 0L;
        }

        /** Wait-free, zero-allocation O(1) non-tombstone {@code LOD 1} column occupancy test. */
        public boolean hasColumnLod1Data(int chunkX, int chunkZ) {
            return (populatedLod1ColMask64 & colMaskBit(chunkX, chunkZ)) != 0L;
        }

        /**
         * Wait-free O(1) check whether column {@code (chunkX, chunkZ)} is known persisted on disk
         * (survives clean-RAM trim).
         */
        public boolean isKnownPersistedLod1Column(int chunkX, int chunkZ) {
            return persistedLod1ColMaskKnown
                    && (persistedLod1ColMask64 & colMaskBit(chunkX, chunkZ)) != 0L;
        }

        /**
         * Wait-free, zero-allocation O(1) exact renderable {@code fine1m} ({@code L1_1M}) presence
         * test in RAM.
         */
        public boolean hasRenderableFine1mSection(
                int chunkX, int chunkZ, long canonicalSectionKey) {
            return (populatedFine1mColMask64 & colMaskBit(chunkX, chunkZ)) != 0L
                    && findFolded2mFast(canonicalSectionKey) != null;
        }

        /** Wait-free, zero-allocation O(1) per-section renderable {@code LOD 1} presence test. */
        public boolean mayHaveRenderableLod1Section(int chunkX, int sy, int chunkZ) {
            if ((populatedLod1ColMask64 & colMaskBit(chunkX, chunkZ)) == 0L) {
                return false;
            }
            int syIdx = sy + 4;
            if (syIdx < 0 || syIdx >= 64) {
                return hasOutOfRangeSyLod1;
            }
            int colIdx = ((chunkZ & 7) << 3) | (chunkX & 7);
            return (columnNonEmptyLod1SyMask.getAcquire(colIdx) & (1L << syIdx)) != 0L;
        }

        /**
         * Wait-free O(1) vertical-slice {@code [minSyInclusive, maxSyExclusive)} renderable {@code
         * LOD 1} test.
         */
        public boolean mayHaveRenderableLod1InYRange(
                int chunkX, int chunkZ, int minSyInclusive, int maxSyExclusive) {
            if (minSyInclusive >= maxSyExclusive
                    || (populatedLod1ColMask64 & colMaskBit(chunkX, chunkZ)) == 0L) {
                return false;
            }
            int lo = minSyInclusive + 4;
            int hi = maxSyExclusive + 4;
            if (lo < 0 || hi > 64) {
                if (hasOutOfRangeSyLod1) {
                    return true;
                }
                lo = Math.max(0, lo);
                hi = Math.min(64, hi);
                if (lo >= hi) {
                    return false;
                }
            }
            int len = hi - lo;
            long rangeMask = len >= 64 ? -1L : (((1L << len) - 1L) << lo);
            int colIdx = ((chunkZ & 7) << 3) | (chunkX & 7);
            return (columnNonEmptyLod1SyMask.getAcquire(colIdx) & rangeMask) != 0L;
        }

        /** Returns {@code true} iff {@code entry} carries renderable Stream-0 or Stream-1 quads. */
        public static boolean hasRenderableGeometry(VclodCodec.RegionEntry entry) {
            return entry != null
                    && !entry.isTombstone()
                    && (entry.packedVoxelQuads().length > 0 || entry.macroCards16().length > 0);
        }

        /**
         * Off-thread pre-fold helper: folds a renderable {@code fine1m} {@code LOD 1} entry to
         * {@code 2m}.
         */
        public static VclodCodec.RegionEntry prefoldIfFine1m(VclodCodec.RegionEntry entry) {
            if (entry != null
                    && entry.fine1m()
                    && (entry.lodLevel() & 0xFF) == 1
                    && hasRenderableGeometry(entry)) {
                return VclodV5Codec.foldSingleFine1mTo2m(entry);
            }
            return null;
        }

        /** Wait-free, zero-allocation primitive section lookup by canonical key and LOD level. */
        public VclodCodec.RegionEntry findFast(long canonicalSectionKey, byte lodLevel) {
            return fastByPackedKey.get(packSectionLodKey(canonicalSectionKey, lodLevel));
        }

        /**
         * Wait-free, zero-allocation lookup of the background pre-folded {@code 2m} {@code LOD 1}
         * entry.
         */
        public VclodCodec.RegionEntry findFolded2mFast(long canonicalSectionKey) {
            return fastFolded2mByKey.get(PackedNodeKey.stripTier(canonicalSectionKey));
        }

        /**
         * Publishes a fresh lock-free primitive lookup snapshot and 64-bit column masks from {@link
         * #byKey}.
         */
        public void rebuildFastIndexFromByKey() {
            int n = byKey.size();
            if (n == 0) {
                clearFastIndex();
                return;
            }
            long[] ks = new long[n];
            Object[] vs = new Object[n];
            int idx = 0;
            long colMask = 0L;
            long lod1Mask = 0L;
            long[] syMasks = new long[64];
            boolean outOfRange = false;
            for (Map.Entry<SectionLodKey, VclodCodec.RegionEntry> me : byKey.entrySet()) {
                SectionLodKey sk = me.getKey();
                VclodCodec.RegionEntry e = me.getValue();
                if (idx == ks.length) {
                    ks = Arrays.copyOf(ks, ks.length * 2);
                    vs = Arrays.copyOf(vs, vs.length * 2);
                }
                ks[idx] = packSectionLodKey(sk.sectionKey(), sk.lodLevel());
                vs[idx] = e;
                idx++;
                int sx = PackedNodeKey.nx(sk.sectionKey());
                int sz = PackedNodeKey.nz(sk.sectionKey());
                long bit = colMaskBit(sx, sz);
                colMask |= bit;
                if ((e.lodLevel() & 0xFF) == 1 && !e.isTombstone()) {
                    lod1Mask |= bit;
                    if (hasRenderableGeometry(e)) {
                        int syIdx = PackedNodeKey.ny(sk.sectionKey()) + 4;
                        if (syIdx >= 0 && syIdx < 64) {
                            syMasks[((sz & 7) << 3) | (sx & 7)] |= 1L << syIdx;
                        } else {
                            outOfRange = true;
                        }
                    }
                }
            }
            fastByPackedKey.replaceAll(ks, vs, idx);
            int fn = folded2mByKey.size();
            long fine1mMask = 0L;
            if (fn == 0) {
                fastFolded2mByKey.clear();
            } else {
                long[] fks = new long[fn];
                Object[] fvs = new Object[fn];
                int fIdx = 0;
                for (Map.Entry<Long, VclodCodec.RegionEntry> fe : folded2mByKey.entrySet()) {
                    if (fIdx == fks.length) {
                        fks = Arrays.copyOf(fks, fks.length * 2);
                        fvs = Arrays.copyOf(fvs, fvs.length * 2);
                    }
                    long fk = fe.getKey();
                    fks[fIdx] = fk;
                    fvs[fIdx] = fe.getValue();
                    fIdx++;
                    fine1mMask |= colMaskBit(PackedNodeKey.nx(fk), PackedNodeKey.nz(fk));
                }
                fastFolded2mByKey.replaceAll(fks, fvs, fIdx);
            }
            for (int c = 0; c < 64; c++) {
                columnNonEmptyLod1SyMask.setRelease(c, syMasks[c]);
            }
            hasOutOfRangeSyLod1 = outOfRange;
            populatedColMask64 = colMask;
            populatedLod1ColMask64 = lod1Mask;
            populatedFine1mColMask64 = fine1mMask;
        }
    }

    /** Immutable snapshot of dirty entries inside one page tagged with its {@link #mutationSeq}. */
    public record FlushSnapshot(
            long mutationSeq,
            int dirtyQuadrantMask,
            int dirtyLodMask,
            List<VclodCodec.RegionEntry> entries,
            int[] quadrantDirtyBytes) {
        public FlushSnapshot(
                long mutationSeq,
                int dirtyQuadrantMask,
                int dirtyLodMask,
                List<VclodCodec.RegionEntry> entries) {
            this(mutationSeq, dirtyQuadrantMask, dirtyLodMask, entries, new int[QUADRANT_COUNT]);
        }

        public int quadrantDirtyBytesAt(int q) {
            return (quadrantDirtyBytes != null && q >= 0 && q < quadrantDirtyBytes.length)
                    ? quadrantDirtyBytes[q]
                    : 0;
        }
    }

    public final int pageX;
    public final int pageZ;
    public final long pageCoordKey;
    public final Object stateLock = new Object();
    public final Object ioMonitor = new Object();
    public final AtomicBoolean lod1LoadQueued = new AtomicBoolean(false);
    public final AtomicBoolean fullLoadQueued = new AtomicBoolean(false);
    public final AtomicBoolean flushInFlight = new AtomicBoolean(false);

    private final QuadrantData[] quadrants = new QuadrantData[QUADRANT_COUNT];
    private final ConcurrentHashMap<Long, List<VclodV5Codec.PageBeacon>> sectionBeacons =
            new ConcurrentHashMap<>();
    private volatile List<VclodV5Codec.PageBeacon> diskBeacons = List.of();

    public volatile int persistedLodMask;
    public volatile int persistedQuadrantMask;

    /** Exact 4-bit quadrant mask of {@code (1, rx, rz)} {@code LOD 1} records present on disk. */
    public volatile int persistedLod1QuadrantMask;

    /**
     * Per-{@code LOD 2..4} ({@code index = lod - 2}) 32-bit occupancy bitmask mapping signed {@code
     * ny in [-16..+15]} to {@code 1 << (ny + 16)}, initialized to {@link
     * #UNKNOWN_NON_EMPTY_NY_MASK} until the super-node page is decoded from disk or freshly
     * flushed.
     */
    public volatile int[] nonEmptyNyMaskByLod = INITIAL_NON_EMPTY_NY_MASKS;

    public volatile int ramQuadrantMask;
    public volatile int dirtyQuadrantMask;
    public volatile boolean lod1LoadedFromDisk;
    public volatile boolean fullLoadedFromDisk;
    public volatile boolean rollupBackfillPending;
    public volatile boolean rollupBackfillAttempted;
    public volatile boolean rollupPendingOverride;
    public volatile boolean backpressureQueued;
    public volatile boolean needsBackpressureReflush;
    public volatile boolean hasSyncEdit;
    private volatile boolean coarsenBlockingDirty;
    public volatile long ramMutationSeq;
    public volatile long flushedSeq;
    public volatile long lastAccessSeq;

    public PyramidPageRecord(int pageX, int pageZ, long pageCoordKey) {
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

    /** Packs 2D region/page/tile coordinates into a collision-free {@code long} key. */
    public static long packRegionKey(int rx, int rz) {
        return (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
    }

    /** Unpacks the signed X coordinate from {@link #packRegionKey(int, int)}. */
    public static int unpackRegionX(long key) {
        return (int) (key >> 32);
    }

    /** Unpacks the signed Z coordinate from {@link #packRegionKey(int, int)}. */
    public static int unpackRegionZ(long key) {
        return (int) key;
    }

    public static int quadrantIndex(int regionX, int regionZ) {
        return (regionX & 1) | ((regionZ & 1) << 1);
    }

    public QuadrantData quadrant(int q) {
        return quadrants[q];
    }

    public QuadrantData quadrantForRegion(int regionX, int regionZ) {
        return quadrants[quadrantIndex(regionX, regionZ)];
    }

    /** Wait-free LRU recency stamp updated on RAM cache hits and mutations. */
    public void touchAccess(long accessSeq) {
        this.lastAccessSeq = accessSeq;
    }

    /** Returns the latest RAM access sequence used for deterministic LRU eviction. */
    public long lastAccessSeq() {
        return this.lastAccessSeq;
    }

    public boolean hasAnyPersistedPage() {
        return persistedLodMask != 0;
    }

    public boolean hasPersistedLod(int lodLevel) {
        return lodLevel >= 1 && lodLevel <= 4 && (persistedLodMask & (1 << lodLevel)) != 0;
    }

    public boolean hasRegionData(int q) {
        int bit = 1 << q;
        return ((ramQuadrantMask | dirtyQuadrantMask) & bit) != 0
                || (persistedLodMask != 0 && (persistedQuadrantMask & bit) != 0);
    }

    public boolean hasLod1RegionData(int q) {
        int bit = 1 << q;
        if (((ramQuadrantMask | dirtyQuadrantMask) & bit) != 0) {
            return true;
        }
        return (persistedLodMask & (1 << 1)) != 0 && (persistedLod1QuadrantMask & bit) != 0;
    }

    public boolean hasPersistedQuadrant(int q) {
        return persistedLodMask != 0 && (persistedQuadrantMask & (1 << q)) != 0;
    }

    public boolean hasPersistedLod1Quadrant(int q) {
        return (persistedLodMask & (1 << 1)) != 0 && (persistedLod1QuadrantMask & (1 << q)) != 0;
    }

    /**
     * Wait-free O(1) vertical slice presence test for {@code LOD 2..4} ({@code shift in [2..4]}).
     * Returns {@code false} only when a prior disk decode or flush proved {@code ny in [-16..+15]}
     * contains zero renderable nodes in this page; returns {@code true} conservatively while
     * unknown or outside {@code [-16..+15]}.
     */
    public boolean mightHaveNonEmptyNy(int shift, int ny) {
        if (shift < 2 || shift > 4 || ny < -16 || ny > 15) {
            return true;
        }
        return (nonEmptyNyMaskByLod[shift - 2] & (1 << (ny + 16))) != 0;
    }

    /**
     * Atomically records the exact 32-bit non-empty {@code ny} mask for {@code shift in [2..4]}.
     */
    public void setNonEmptyNyMask(int shift, int nyMask) {
        if (shift < 2 || shift > 4) {
            return;
        }
        int idx = shift - 2;
        if (nonEmptyNyMaskByLod[idx] == nyMask) {
            return;
        }
        synchronized (stateLock) {
            int[] cur = nonEmptyNyMaskByLod;
            if (cur[idx] == nyMask) {
                return;
            }
            int[] next = cur.clone();
            next[idx] = nyMask;
            nonEmptyNyMaskByLod = next;
        }
    }

    /**
     * Resets the {@code nonEmptyNyMaskByLod} entry for {@code shift in [2..4]} back to unknown
     * ({@code 0xFFFF_FFFF}).
     */
    public void resetNonEmptyNyMask(int shift) {
        setNonEmptyNyMask(shift, UNKNOWN_NON_EMPTY_NY_MASK);
    }

    /** Computes the 32-bit {@code ny in [-16..+15]} bitmask of renderable super-node entries. */
    public static int computeNonEmptyNyMask(
            List<VclodV5Codec.PageNodeEntry> entries, int expectedShift) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        int mask = 0;
        for (int i = 0; i < entries.size(); i++) {
            VclodV5Codec.PageNodeEntry e = entries.get(i);
            if (e == null || (e.packedVoxelQuads().length == 0 && e.macroCards16().length == 0)) {
                continue;
            }
            long ck = PackedNodeKey.stripTier(e.nodeKey());
            if (expectedShift >= 2 && PackedNodeKey.nodeShift(ck) != expectedShift) {
                continue;
            }
            int ny = PackedNodeKey.ny(ck);
            if (ny >= -16 && ny <= 15) {
                mask |= (1 << (ny + 16));
            }
        }
        return mask;
    }

    /** Computes the 64-bit column occupancy mask of non-tombstone {@code LOD 1} quadrant nodes. */
    public static long computeLod1ColMask(List<VclodV5Codec.PageNodeEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return 0L;
        }
        long mask = 0L;
        for (int i = 0, n = entries.size(); i < n; i++) {
            VclodV5Codec.PageNodeEntry e = entries.get(i);
            if (e != null
                    && (e.lodLevel() & 0x7F) == 1
                    && !CanonicalColumnSectionCarrier.isTombstone(e)) {
                long nk = PackedNodeKey.stripTier(e.nodeKey());
                mask |= QuadrantData.colMaskBit(PackedNodeKey.nx(nk), PackedNodeKey.nz(nk));
            }
        }
        return mask;
    }

    /**
     * Clears one persisted {@code LOD 1} quadrant bit when a corrupt record is removed from the
     * disk directory.
     */
    public void clearPersistedLod1Quadrant(int quadrantIndex) {
        if (quadrantIndex < 0 || quadrantIndex >= QUADRANT_COUNT) {
            return;
        }
        int bit = 1 << quadrantIndex;
        synchronized (stateLock) {
            persistedLod1QuadrantMask &= ~bit;
            if (persistedLod1QuadrantMask == 0) {
                persistedLodMask &= ~(1 << 1);
            }
            if ((persistedLodMask & 0b11100) == 0) {
                persistedQuadrantMask &= ~bit;
            }
            quadrants[quadrantIndex].hasPreExistingDiskData = false;
            refreshCoarsenBlockingDirtyLocked();
        }
    }

    public boolean isQuadrantDirty(int q) {
        return backpressureQueuedForQuadrant(q) || (dirtyQuadrantMask & (1 << q)) != 0;
    }

    private boolean backpressureQueuedForQuadrant(int q) {
        return backpressureQueued && ((dirtyQuadrantMask & (1 << q)) != 0 || quadrants[q].dirty);
    }

    public boolean isAnyDirty() {
        return dirtyQuadrantMask != 0;
    }

    /**
     * Wait-free O(1) Render-Thread check whether this page holds unpersisted dirty data, a sync
     * edit, or pending parent rollup that must block coarse {@code L2..L4} cut-set transitions.
     */
    public boolean hasCoarsenBlockingDirty() {
        return rollupBackfillPending || (dirtyQuadrantMask != 0 && coarsenBlockingDirty);
    }

    /**
     * Single source of truth for whether dirty quadrant {@code qd} still has unpersisted or
     * unproven data (caller must hold {@link #stateLock}).
     */
    private boolean hasUnpersistedQuadrantDataLocked(QuadrantData qd) {
        return !qd.hasPreExistingDiskData
                || !qd.persistedLod1ColMaskKnown
                || qd.newUnpersistedSeq > flushedSeq;
    }

    /**
     * Returns {@code true} iff this page has not been loaded from disk yet and holds a dirty warm
     * quadrant whose on-disk {@code LOD 1} column mask is still unknown.
     */
    public boolean hasUnprovenWarmDirtyQuadrant() {
        if (lod1LoadedFromDisk || fullLoadedFromDisk || dirtyQuadrantMask == 0) {
            return false;
        }
        for (int q = 0; q < QUADRANT_COUNT; q++) {
            QuadrantData qd = quadrants[q];
            if (qd.dirty && qd.hasPreExistingDiskData && !qd.persistedLod1ColMaskKnown) {
                return true;
            }
        }
        return false;
    }

    private void refreshCoarsenBlockingDirtyLocked() {
        boolean blocking = hasSyncEdit && dirtyQuadrantMask != 0;
        if (!blocking && dirtyQuadrantMask != 0) {
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                QuadrantData qd = quadrants[q];
                if (qd.dirty && hasUnpersistedQuadrantDataLocked(qd)) {
                    blocking = true;
                    break;
                }
            }
        }
        this.coarsenBlockingDirty = blocking;
    }

    public boolean isPageRollupPending() {
        return rollupPendingOverride
                || rollupBackfillPending
                || flushInFlight.get()
                || backpressureQueued;
    }

    public boolean isQuadrantLoadedInRam(int q) {
        int bit = 1 << q;
        if (persistedLodMask == 0 || (persistedQuadrantMask & bit) == 0) {
            return true;
        }
        return lod1LoadedFromDisk || fullLoadedFromDisk;
    }

    /**
     * Wait-free check whether quadrant {@code q}'s persisted {@code LOD 1} record (if any) is
     * already in RAM.
     */
    public boolean isLod1QuadrantLoadedInRam(int q) {
        int bit = 1 << q;
        if ((persistedLodMask & (1 << 1)) == 0 || (persistedLod1QuadrantMask & bit) == 0) {
            return true;
        }
        return lod1LoadedFromDisk || fullLoadedFromDisk;
    }

    /**
     * Registers one exact persisted {@code 128 m} {@code (lodLevel, q)} quadrant discovered or
     * committed on disk.
     */
    public void recordPersistedQuadrant(int lodLevel, int quadrantIndex) {
        synchronized (stateLock) {
            persistedLodMask |= (1 << lodLevel);
            int bit = 1 << quadrantIndex;
            persistedQuadrantMask |= bit;
            if (lodLevel == 1) {
                persistedLod1QuadrantMask |= bit;
                quadrants[quadrantIndex].hasPreExistingDiskData = true;
            }
        }
    }

    /**
     * Registers a newly persisted or discovered disk LOD page bit without erasing already-decoded
     * quadrant truth.
     */
    public void recordPersistedLodBit(int lodLevel) {
        synchronized (stateLock) {
            persistedLodMask |= (1 << lodLevel);
            if (lodLevel == 1) {
                persistedLod1QuadrantMask = 0b1111;
            }
            if (lod1LoadedFromDisk || fullLoadedFromDisk) {
                int ramMask = computeNonEmptyRamQuadrantMaskLocked();
                persistedQuadrantMask |= ramMask;
                if (lodLevel == 1) {
                    persistedLod1QuadrantMask |= ramMask;
                }
            } else {
                persistedQuadrantMask = 0b1111;
            }
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                if ((persistedLod1QuadrantMask & (1 << q)) != 0) {
                    quadrants[q].hasPreExistingDiskData = true;
                }
            }
        }
    }

    /** Inserts one RAM entry in {@code q} atomically advancing {@link #ramMutationSeq}. */
    public int putEntry(
            int q, long colKey, SectionLodKey subKey, VclodCodec.RegionEntry entry, long nowNanos) {
        return putEntry(q, colKey, subKey, entry, nowNanos, false);
    }

    /**
     * Inserts one RAM entry in {@code q}, recording {@code syncEdit} for exit flush prioritization.
     */
    public int putEntry(
            int q,
            long colKey,
            SectionLodKey subKey,
            VclodCodec.RegionEntry entry,
            long nowNanos,
            boolean syncEdit) {
        QuadrantData qd = quadrants[q];
        int bit = 1 << q;
        long canonicalColKey = PackedNodeKey.stripTier(colKey);
        long canonicalSecKey = PackedNodeKey.stripTier(entry.sectionKey());
        VclodCodec.RegionEntry canonicalEntry =
                canonicalSecKey == entry.sectionKey()
                        ? entry
                        : new VclodCodec.RegionEntry(
                                canonicalSecKey,
                                entry.lodLevel(),
                                entry.visibilityMask(),
                                entry.uniformLight(),
                                entry.packedVoxelQuads(),
                                entry.biomePalette(),
                                entry.macroCards16(),
                                entry.octantFullOpaque8(),
                                entry.volumetricSidecar(),
                                entry.fine1m());
        SectionLodKey canonicalSubKey = new SectionLodKey(canonicalSecKey, subKey.lodLevel());
        VclodCodec.RegionEntry folded2m = QuadrantData.prefoldIfFine1m(canonicalEntry);
        synchronized (stateLock) {
            boolean isLod1 = (canonicalEntry.lodLevel() & 0xFF) == 1;
            int relevantMask = isLod1 ? persistedLod1QuadrantMask : persistedQuadrantMask;
            boolean persisted = (persistedLodMask != 0) && ((relevantMask & bit) != 0);
            if (!persisted) {
                if (isLod1 && (persistedLodMask & (1 << 1)) == 0) {
                    lod1LoadedFromDisk = true;
                }
                if (isLod1) {
                    qd.fullLod1InRam = true;
                }
            } else {
                qd.hasPreExistingDiskData = true;
            }
            VclodCodec.RegionEntry prev = qd.byKey.put(canonicalSubKey, canonicalEntry);
            ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> colMap =
                    qd.byColumn.computeIfAbsent(canonicalColKey, _ -> new ConcurrentHashMap<>());
            colMap.put(canonicalSubKey, canonicalEntry);
            qd.fastByPackedKey.put(
                    QuadrantData.packSectionLodKey(canonicalSecKey, canonicalSubKey.lodLevel()),
                    canonicalEntry);
            int sx = PackedNodeKey.nx(canonicalSecKey);
            int sy = PackedNodeKey.ny(canonicalSecKey);
            int sz = PackedNodeKey.nz(canonicalSecKey);
            long colBit = QuadrantData.colMaskBit(sx, sz);
            boolean hadLod1ColBefore = (qd.populatedLod1ColMask64 & colBit) != 0L;
            qd.populatedColMask64 |= colBit;
            if ((canonicalEntry.lodLevel() & 0xFF) == 1) {
                if (folded2m != null) {
                    qd.folded2mByKey.put(canonicalSecKey, folded2m);
                    qd.fastFolded2mByKey.put(canonicalSecKey, folded2m);
                    qd.populatedFine1mColMask64 |= colBit;
                } else if (qd.folded2mByKey.remove(canonicalSecKey) != null) {
                    qd.fastFolded2mByKey.remove(canonicalSecKey);
                    boolean anyFine1mLeft = false;
                    for (VclodCodec.RegionEntry ce : colMap.values()) {
                        if (ce.fine1m()
                                && (ce.lodLevel() & 0xFF) == 1
                                && QuadrantData.hasRenderableGeometry(ce)) {
                            anyFine1mLeft = true;
                            break;
                        }
                    }
                    if (!anyFine1mLeft) {
                        qd.populatedFine1mColMask64 &= ~colBit;
                    }
                }
                int syIdx = sy + 4;
                int colIdx = ((sz & 7) << 3) | (sx & 7);
                if (QuadrantData.hasRenderableGeometry(canonicalEntry)) {
                    if (syIdx >= 0 && syIdx < 64) {
                        qd.columnNonEmptyLod1SyMask.setRelease(
                                colIdx,
                                qd.columnNonEmptyLod1SyMask.getOpaque(colIdx) | (1L << syIdx));
                    } else {
                        qd.hasOutOfRangeSyLod1 = true;
                    }
                } else if (syIdx >= 0 && syIdx < 64) {
                    qd.columnNonEmptyLod1SyMask.setRelease(
                            colIdx, qd.columnNonEmptyLod1SyMask.getOpaque(colIdx) & ~(1L << syIdx));
                }
                if (!canonicalEntry.isTombstone()) {
                    qd.populatedLod1ColMask64 |= colBit;
                } else {
                    boolean anyLod1Left = false;
                    for (VclodCodec.RegionEntry ce : colMap.values()) {
                        if ((ce.lodLevel() & 0xFF) == 1 && !ce.isTombstone()) {
                            anyLod1Left = true;
                            break;
                        }
                    }
                    if (!anyLod1Left) {
                        qd.populatedLod1ColMask64 &= ~colBit;
                    }
                }
            }
            int delta =
                    canonicalEntry.rawByteEstimate() - (prev != null ? prev.rawByteEstimate() : 0);
            qd.estimatedDirtyBytes = Math.max(0, qd.estimatedDirtyBytes + delta);
            int lodBit = 1 << Math.clamp(canonicalEntry.lodLevel() & 0xFF, 1, 4);
            boolean hasUnpersistedLod1 =
                    (canonicalEntry.lodLevel() & 0xFF) == 1 && !canonicalEntry.isTombstone();
            return markQuadrantDirty(
                    qd,
                    bit,
                    lodBit,
                    nowNanos,
                    syncEdit,
                    persisted,
                    colBit,
                    hadLod1ColBefore,
                    hasUnpersistedLod1);
        }
    }

    /**
     * Atomically stages an entire chunk column {@code (chunkX, chunkZ)} over {@code
     * [minSecY..maxSecY]} under {@link #stateLock}, emitting explicit empty-section tombstones for
     * absent/demolished strata inside the span and for any prior stale {@code LOD 1} strata in the
     * column.
     */
    public int putColumnAtomic(
            int q,
            int chunkX,
            int chunkZ,
            int minSecY,
            int maxSecY,
            List<VclodCodec.RegionEntry> occupiedEntries,
            long nowNanos,
            boolean syncEdit) {
        if (minSecY > maxSecY) {
            throw new IllegalArgumentException(
                    "minSecY (" + minSecY + ") > maxSecY (" + maxSecY + ")");
        }
        QuadrantData qd = quadrants[q];
        int bit = 1 << q;
        long canonicalColKey = PackedNodeKey.columnKey(0, chunkX, chunkZ);
        Map<Integer, VclodCodec.RegionEntry> bySy = new HashMap<>();
        Map<Integer, VclodCodec.RegionEntry> foldedBySy = null;
        if (occupiedEntries != null) {
            for (VclodCodec.RegionEntry e : occupiedEntries) {
                if (e == null || e.isTombstone()) {
                    continue;
                }
                long secKey = PackedNodeKey.stripTier(e.sectionKey());
                VclodCodec.RegionEntry canonical =
                        secKey == e.sectionKey()
                                ? e
                                : new VclodCodec.RegionEntry(
                                        secKey,
                                        e.lodLevel(),
                                        e.visibilityMask(),
                                        e.uniformLight(),
                                        e.packedVoxelQuads(),
                                        e.biomePalette(),
                                        e.macroCards16(),
                                        e.octantFullOpaque8(),
                                        e.volumetricSidecar(),
                                        e.fine1m());
                int sy = PackedNodeKey.ny(secKey);
                bySy.put(sy, canonical);
                VclodCodec.RegionEntry folded2m = QuadrantData.prefoldIfFine1m(canonical);
                if (folded2m != null) {
                    if (foldedBySy == null) {
                        foldedBySy = new HashMap<>();
                    }
                    foldedBySy.put(sy, folded2m);
                }
            }
        }
        synchronized (stateLock) {
            boolean persisted = (persistedLodMask != 0) && ((persistedLod1QuadrantMask & bit) != 0);
            if (!persisted) {
                if ((persistedLodMask & (1 << 1)) == 0) {
                    lod1LoadedFromDisk = true;
                }
                qd.fullLod1InRam = true;
            } else {
                qd.hasPreExistingDiskData = true;
            }
            ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> colMap =
                    qd.byColumn.computeIfAbsent(canonicalColKey, _ -> new ConcurrentHashMap<>());
            long colBit = QuadrantData.colMaskBit(chunkX, chunkZ);
            boolean hadLod1ColBefore = (qd.populatedLod1ColMask64 & colBit) != 0L;
            // Demolish any previously cached LOD 1 strata outside the newly committed span or
            // missing from bySy.
            for (SectionLodKey existingKey : List.copyOf(colMap.keySet())) {
                if ((existingKey.lodLevel() & 0xFF) == 1) {
                    int sy = PackedNodeKey.ny(existingKey.sectionKey());
                    if (sy < minSecY || sy > maxSecY) {
                        VclodCodec.RegionEntry tomb =
                                CanonicalColumnSectionCarrier.tombstoneRegionEntry(
                                        existingKey.sectionKey());
                        VclodCodec.RegionEntry prev = qd.byKey.put(existingKey, tomb);
                        colMap.put(existingKey, tomb);
                        qd.folded2mByKey.remove(existingKey.sectionKey());
                        int delta =
                                tomb.rawByteEstimate()
                                        - (prev != null ? prev.rawByteEstimate() : 0);
                        qd.estimatedDirtyBytes = Math.max(0, qd.estimatedDirtyBytes + delta);
                    }
                }
            }
            for (int sy = minSecY; sy <= maxSecY; sy++) {
                long secKey = PackedNodeKey.packLod0(chunkX, sy, chunkZ);
                SectionLodKey subKey = new SectionLodKey(secKey, (byte) 1);
                VclodCodec.RegionEntry target = bySy.get(sy);
                if (target == null) {
                    target = CanonicalColumnSectionCarrier.tombstoneRegionEntry(secKey);
                }
                VclodCodec.RegionEntry prev = qd.byKey.put(subKey, target);
                colMap.put(subKey, target);
                VclodCodec.RegionEntry folded2m = foldedBySy != null ? foldedBySy.get(sy) : null;
                if (folded2m != null) {
                    qd.folded2mByKey.put(secKey, folded2m);
                } else {
                    qd.folded2mByKey.remove(secKey);
                }
                int delta = target.rawByteEstimate() - (prev != null ? prev.rawByteEstimate() : 0);
                qd.estimatedDirtyBytes = Math.max(0, qd.estimatedDirtyBytes + delta);
            }
            qd.rebuildFastIndexFromByKey();
            return markQuadrantDirty(
                    qd,
                    bit,
                    1 << 1,
                    nowNanos,
                    syncEdit,
                    persisted,
                    colBit,
                    hadLod1ColBefore,
                    !bySy.isEmpty());
        }
    }

    private int markQuadrantDirty(
            QuadrantData qd,
            int bit,
            int lodBit,
            long nowNanos,
            boolean syncEdit,
            boolean persisted,
            long colBit,
            boolean hadLod1ColBefore,
            boolean hasNonEmptyLod1Payload) {
        if (!qd.dirty) {
            qd.firstDirtyNanos = nowNanos;
            qd.postSnapFirstDirtyNanos = 0L;
            qd.dirty = true;
        } else if (qd.postSnapFirstDirtyNanos == 0L) {
            qd.postSnapFirstDirtyNanos = nowNanos;
        }
        if (syncEdit) {
            qd.hasSyncEdit = true;
            this.hasSyncEdit = true;
        }
        qd.lastDirtyNanos = nowNanos;
        qd.dirtyLodMask |= lodBit;
        ramQuadrantMask |= bit;
        dirtyQuadrantMask |= bit;
        rollupBackfillAttempted = false;
        ramMutationSeq++;
        qd.lastMutationSeq = ramMutationSeq;
        if (syncEdit) {
            qd.lastSyncEditSeq = ramMutationSeq;
        }
        boolean knownMissingOnDisk =
                !persisted
                        || (qd.persistedLod1ColMaskKnown
                                && (qd.persistedLod1ColMask64 & colBit) == 0L)
                        || (qd.fullLod1InRam && !hadLod1ColBefore);
        if (hasNonEmptyLod1Payload && knownMissingOnDisk) {
            qd.newUnpersistedSeq = ramMutationSeq;
        }
        refreshCoarsenBlockingDirtyLocked();
        return Integer.bitCount(dirtyQuadrantMask);
    }

    /** Marks quadrant {@code q} as carrying at least one unpersisted {@code LOD 1} column. */
    public void markQuadrantUnpersisted(int q) {
        if (q < 0 || q >= QUADRANT_COUNT) {
            return;
        }
        synchronized (stateLock) {
            QuadrantData qd = quadrants[q];
            if (qd.dirty) {
                qd.newUnpersistedSeq = Math.max(qd.newUnpersistedSeq, ramMutationSeq);
                refreshCoarsenBlockingDirtyLocked();
            }
        }
    }

    /** Finalizes page-level disk decode and clears phantom empty quadrants cleanly. */
    public void finishDiskLoad(boolean fullMultiLod, int decodedQuadrantMask) {
        finishDiskLoad(fullMultiLod, decodedQuadrantMask, true, null);
    }

    /**
     * Finalizes page-level disk decode without wiping LOD 2..4 presence when no LOD 1 page existed.
     */
    public void finishDiskLoad(
            boolean fullMultiLod, int decodedQuadrantMask, boolean canClearPhantomQuadrants) {
        finishDiskLoad(fullMultiLod, decodedQuadrantMask, canClearPhantomQuadrants, null);
    }

    /**
     * Finalizes page-level disk decode, preserving exact on-disk {@code LOD 1} column masks even
     * when live dirty writes raced ahead of disk decode so unpersisted columns flush promptly.
     */
    public void finishDiskLoad(
            boolean fullMultiLod,
            int decodedQuadrantMask,
            boolean canClearPhantomQuadrants,
            long[] decodedDiskLod1ColMasks) {
        synchronized (stateLock) {
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                int bit = 1 << q;
                QuadrantData qd = quadrants[q];
                boolean hasAny = !qd.byKey.isEmpty();
                qd.rebuildFastIndexFromByKey();
                if (hasAny) {
                    ramQuadrantMask |= bit;
                } else {
                    ramQuadrantMask &= ~bit;
                }
                if ((decodedQuadrantMask & bit) != 0) {
                    persistedQuadrantMask |= bit;
                    persistedLod1QuadrantMask |= bit;
                    qd.hasPreExistingDiskData = true;
                    qd.fullLod1InRam = true;
                    if (decodedDiskLod1ColMasks != null) {
                        qd.persistedLod1ColMask64 = decodedDiskLod1ColMasks[q];
                        qd.persistedLod1ColMaskKnown = true;
                        if (qd.dirty) {
                            if ((qd.populatedLod1ColMask64 & ~qd.persistedLod1ColMask64) != 0L) {
                                qd.newUnpersistedSeq =
                                        Math.max(qd.newUnpersistedSeq, ramMutationSeq);
                            } else {
                                qd.newUnpersistedSeq = 0L;
                            }
                        }
                    } else if (!qd.dirty) {
                        qd.persistedLod1ColMask64 = qd.populatedLod1ColMask64;
                        qd.persistedLod1ColMaskKnown = true;
                    }
                } else {
                    persistedLod1QuadrantMask &= ~bit;
                    if (canClearPhantomQuadrants) {
                        persistedQuadrantMask &= ~bit;
                        qd.hasPreExistingDiskData = false;
                        qd.persistedLod1ColMask64 = 0L;
                        qd.persistedLod1ColMaskKnown = true;
                    }
                }
            }
            lod1LoadedFromDisk = true;
            if (fullMultiLod) {
                fullLoadedFromDisk = true;
            }
            refreshCoarsenBlockingDirtyLocked();
        }
    }

    /** Captures a sorted immutable flush snapshot of all dirty quadrants inside this page. */
    public FlushSnapshot captureDirtyFlushSnapshot(Comparator<VclodCodec.RegionEntry> entryOrder) {
        synchronized (stateLock) {
            if (dirtyQuadrantMask == 0) {
                return null;
            }
            List<VclodCodec.RegionEntry> snapshot = new ArrayList<>();
            int combinedDirtyMask = 0;
            int dQuadMask = 0;
            int[] snapDirtyBytes = new int[QUADRANT_COUNT];
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                QuadrantData qd = quadrants[q];
                if (!qd.dirty) {
                    continue;
                }
                dQuadMask |= (1 << q);
                combinedDirtyMask |= qd.dirtyLodMask;
                snapDirtyBytes[q] = qd.estimatedDirtyBytes;
                qd.postSnapFirstDirtyNanos = 0L;
                snapshot.addAll(qd.byKey.values());
            }
            if (dQuadMask == 0) {
                dirtyQuadrantMask = 0;
                coarsenBlockingDirty = false;
                return null;
            }
            snapshot.sort(entryOrder);
            return new FlushSnapshot(
                    ramMutationSeq, dQuadMask, combinedDirtyMask, snapshot, snapDirtyBytes);
        }
    }

    /**
     * Commits a completed disk write onto this page record; newer mutations stay marked dirty
     * automatically.
     */
    public int commitFlush(
            FlushSnapshot snap,
            int updatedDiskLodMask,
            long writesDelta,
            long bytesDelta,
            boolean rollupComplete) {
        return commitFlush(snap, updatedDiskLodMask, 0, writesDelta, bytesDelta, rollupComplete);
    }

    /**
     * Commits a completed disk write onto this page record while excluding any quadrants in {@code
     * rejectedQuadMask} from persisted metadata and dropping their rejected RAM state cleanly if no
     * newer post-snapshot mutation arrived.
     */
    public int commitFlush(
            FlushSnapshot snap,
            int updatedDiskLodMask,
            int rejectedQuadMask,
            long writesDelta,
            long bytesDelta,
            boolean rollupComplete) {
        return commitFlush(
                snap,
                updatedDiskLodMask,
                rejectedQuadMask,
                writesDelta,
                bytesDelta,
                rollupComplete,
                null,
                0);
    }

    /**
     * Commits a completed disk write onto this page record while publishing exact RMW-merged {@code
     * LOD 1} column masks for every quadrant bit set in {@code knownLod1ColMaskBits}.
     */
    public int commitFlush(
            FlushSnapshot snap,
            int updatedDiskLodMask,
            int rejectedQuadMask,
            long writesDelta,
            long bytesDelta,
            boolean rollupComplete,
            long[] mergedLod1ColMasks,
            int knownLod1ColMaskBits) {
        synchronized (stateLock) {
            if (updatedDiskLodMask != 0) {
                persistedLodMask |= updatedDiskLodMask;
            }
            flushedSeq = Math.max(flushedSeq, snap.mutationSeq());
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                int bit = 1 << q;
                if ((snap.dirtyQuadrantMask() & bit) == 0 || (rejectedQuadMask & bit) != 0) {
                    continue;
                }
                QuadrantData qd = quadrants[q];
                if (writesDelta > 0L) {
                    qd.lastFlushedDiskBytes = Math.max(qd.lastFlushedDiskBytes, bytesDelta);
                }
                if (!qd.byKey.isEmpty()) {
                    boolean wasPersistedLod1 = (persistedLod1QuadrantMask & bit) != 0;
                    persistedQuadrantMask |= bit;
                    if ((updatedDiskLodMask & (1 << 1)) != 0) {
                        persistedLod1QuadrantMask |= bit;
                        if (mergedLod1ColMasks != null && (knownLod1ColMaskBits & bit) != 0) {
                            qd.persistedLod1ColMask64 = mergedLod1ColMasks[q];
                            qd.persistedLod1ColMaskKnown = true;
                        } else if (!wasPersistedLod1 || qd.fullLod1InRam) {
                            qd.persistedLod1ColMask64 = qd.populatedLod1ColMask64;
                            qd.persistedLod1ColMaskKnown = true;
                        } else {
                            qd.persistedLod1ColMask64 |= qd.populatedLod1ColMask64;
                        }
                    }
                    qd.hasPreExistingDiskData = true;
                }
            }
            if (rollupComplete && (persistedLodMask & 0b11100) != 0) {
                rollupBackfillPending = false;
            }
            int remainingDirtyMask = dirtyQuadrantMask;
            boolean anySyncEdit = false;
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                int bit = 1 << q;
                QuadrantData qd = quadrants[q];
                if ((snap.dirtyQuadrantMask() & bit) != 0) {
                    if (qd.lastMutationSeq <= snap.mutationSeq()) {
                        if ((rejectedQuadMask & bit) != 0) {
                            qd.clearRamEntries();
                            ramQuadrantMask &= ~bit;
                            if (qd.hasPreExistingDiskData) {
                                lod1LoadedFromDisk = false;
                                fullLoadedFromDisk = false;
                            }
                        } else {
                            qd.dirty = false;
                            qd.dirtyLodMask = 0;
                            qd.estimatedDirtyBytes = 0;
                            qd.firstDirtyNanos = 0L;
                            qd.postSnapFirstDirtyNanos = 0L;
                            qd.hasSyncEdit = false;
                            qd.newUnpersistedSeq = 0L;
                        }
                        remainingDirtyMask &= ~bit;
                    } else {
                        qd.estimatedDirtyBytes =
                                Math.max(0, qd.estimatedDirtyBytes - snap.quadrantDirtyBytesAt(q));
                        qd.firstDirtyNanos =
                                qd.postSnapFirstDirtyNanos != 0L
                                        ? qd.postSnapFirstDirtyNanos
                                        : qd.lastDirtyNanos;
                        qd.postSnapFirstDirtyNanos = 0L;
                        qd.hasSyncEdit = qd.lastSyncEditSeq > snap.mutationSeq();
                        if (qd.persistedLod1ColMaskKnown
                                && (qd.populatedLod1ColMask64 & ~qd.persistedLod1ColMask64) != 0L) {
                            qd.newUnpersistedSeq = Math.max(qd.newUnpersistedSeq, ramMutationSeq);
                        } else if (qd.newUnpersistedSeq <= snap.mutationSeq()) {
                            qd.newUnpersistedSeq = 0L;
                        }
                        remainingDirtyMask |= bit;
                    }
                }
                if (qd.dirty && qd.hasSyncEdit) {
                    anySyncEdit = true;
                }
            }
            dirtyQuadrantMask = remainingDirtyMask;
            hasSyncEdit = anySyncEdit;
            backpressureQueued = false;
            if (remainingDirtyMask == 0) {
                needsBackpressureReflush = false;
            }
            refreshCoarsenBlockingDirtyLocked();
            return Integer.bitCount(dirtyQuadrantMask);
        }
    }

    /** Drops dirty RAM entries when closing after failed/aborted shutdown flush. */
    public void discardDirtyOnAbort() {
        synchronized (stateLock) {
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                quadrants[q].clearRamEntries();
            }
            sectionBeacons.clear();
            diskBeacons = List.of();
            ramQuadrantMask = 0;
            dirtyQuadrantMask = 0;
            lod1LoadedFromDisk = false;
            fullLoadedFromDisk = false;
            backpressureQueued = false;
            needsBackpressureReflush = false;
            hasSyncEdit = false;
            coarsenBlockingDirty = false;
        }
    }

    /** Clears clean RAM entries on LRU eviction while keeping persisted disk flags intact. */
    public boolean tryEvictCleanRam() {
        if (dirtyQuadrantMask != 0
                || lod1LoadQueued.get()
                || fullLoadQueued.get()
                || flushInFlight.get()) {
            return false;
        }
        synchronized (stateLock) {
            if (dirtyQuadrantMask != 0
                    || lod1LoadQueued.get()
                    || fullLoadQueued.get()
                    || flushInFlight.get()) {
                return false;
            }
            for (int q = 0; q < QUADRANT_COUNT; q++) {
                quadrants[q].clearRamEntries();
            }
            ramQuadrantMask = 0;
            lod1LoadedFromDisk = false;
            fullLoadedFromDisk = false;
            hasSyncEdit = false;
            coarsenBlockingDirty = false;
            return true;
        }
    }

    public int populatedRamQuadrantCount() {
        return Integer.bitCount(ramQuadrantMask);
    }

    public int dirtyQuadrantCount() {
        return Integer.bitCount(dirtyQuadrantMask);
    }

    public long earliestDirtyNanos() {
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

    /** Updates live section-local sparse sky-unobstructed beacons inside this page record. */
    public void setSectionBeacons(long sectionKey, List<VclodV5Codec.PageBeacon> beacons) {
        long canonicalKey = PackedNodeKey.stripTier(sectionKey);
        if (beacons == null || beacons.isEmpty()) {
            sectionBeacons.remove(canonicalKey);
        } else {
            sectionBeacons.put(canonicalKey, beacons);
        }
    }

    /** Replaces disk-decoded beacons attached to this page (capped {@code <= 8}). */
    public void setDiskBeacons(List<VclodV5Codec.PageBeacon> beacons) {
        this.diskBeacons =
                (beacons == null || beacons.isEmpty())
                        ? List.of()
                        : HorizonBeaconStream2Emitter.deduplicateAndCapBeacons(
                                beacons, VclodV5Codec.MAX_PAGE_BEACONS);
    }

    /**
     * Returns deduplicated beacons falling inside {@code 128 m} quadrant {@code (regionX,
     * regionZ)}.
     */
    public List<VclodV5Codec.PageBeacon> collectQuadrantBeacons(int regionX, int regionZ) {
        List<VclodV5Codec.PageBeacon> all = collectPageBeacons();
        if (all.isEmpty()) {
            return List.of();
        }
        ArrayList<VclodV5Codec.PageBeacon> out = new ArrayList<>(all.size());
        for (VclodV5Codec.PageBeacon b : all) {
            int brx = b.worldX() >> 7;
            int brz = b.worldZ() >> 7;
            if (brx == regionX && brz == regionZ) {
                out.add(b);
                if (out.size() >= VclodV5Codec.MAX_PAGE_BEACONS) {
                    break;
                }
            }
        }
        return out.isEmpty() ? List.of() : List.copyOf(out);
    }

    /**
     * Returns up to {@link VclodV5Codec#MAX_PAGE_BEACONS} deduplicated page beacons across live
     * &amp; disk entries.
     */
    public List<VclodV5Codec.PageBeacon> collectPageBeacons() {
        List<VclodV5Codec.PageBeacon> disk = this.diskBeacons;
        if (sectionBeacons.isEmpty() && disk.isEmpty()) {
            return List.of();
        }
        ArrayList<VclodV5Codec.PageBeacon> merged = new ArrayList<>(VclodV5Codec.MAX_PAGE_BEACONS);
        for (List<VclodV5Codec.PageBeacon> list : sectionBeacons.values()) {
            if (list != null) {
                merged.addAll(list);
            }
        }
        if (!disk.isEmpty()) {
            merged.addAll(disk);
        }
        return HorizonBeaconStream2Emitter.deduplicateAndCapBeacons(
                merged, VclodV5Codec.MAX_PAGE_BEACONS);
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
