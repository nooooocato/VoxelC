package dev.voxelc.lod.storage;

import dev.voxelc.lod.CanonicalColumnSectionCarrier;
import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.PyramidPageRecord.FlushSnapshot;
import dev.voxelc.lod.PyramidPageRecord.QuadrantData;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodPaletteIntegrityGuard;
import dev.voxelc.lod.VclodQuadrantFraming;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified {@code 16×16} ({@code 256 m}) page flusher, RMW merger, {@code LOD 2..4} parent rollup
 * backfill scheduler, and idle compaction driver.
 */
final class VclodPyramidPageFlusher {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");
    private static final int WARM_QUIESCENT_MIN_DIRTY_BYTES = 128 * 1024;
    private static final int WARM_CLOSE_DEFER_MIN_DISK_BYTES = 64 * 1024;
    private static final int LIVE_WARM_DEFER_MIN_DISK_BYTES = 24 * 1024;
    private static final long WARM_PASSIVE_MAX_AGE_NANOS = 180_000_000_000L;
    private static final long WARM_SYNC_EDIT_LIVE_MAX_AGE_NANOS = 60_000_000_000L;
    private static final long MIN_COMPACTION_INTERVAL_NANOS =
            VclodSegmentCompactionPolicy.DEFAULT_COMPACTION_COOLDOWN_NANOS;

    /** Minimum dead bytes ({@code 96 MiB}) for 0-write read-only live-copy compaction. */
    private static final long READONLY_LIVE_COMPACT_MIN_DEAD_BYTES = 96L * 1024L * 1024L;

    static final Comparator<VclodCodec.RegionEntry> DETERMINISTIC_ENTRY_ORDER =
            Comparator.comparingLong(VclodCodec.RegionEntry::sectionKey)
                    .thenComparingInt(e -> e.lodLevel() & 0xFF);

    @FunctionalInterface
    interface TrimCleanPagesCallback {
        void trimClean(VclodRegionScopeState scope, PyramidPageRecord keep);
    }

    private record PreEncodeBatch(
            List<VclodPyramidDiskStore.PreEncodedPage> pages,
            int[] nonEmptyNyMasksByLod,
            int validLodBits,
            int rejectedQuadMask,
            long[] mergedLod1ColMasks,
            int knownLod1ColMaskBits) {
        static final PreEncodeBatch EMPTY =
                new PreEncodeBatch(List.of(), new int[0], 0, 0, null, 0);
    }

    private final long flushAgeNanos;
    private final int flushThresholdBytes;
    private final VclodAsyncIoWorker ioWorker;
    private final AtomicBoolean closing;
    private final AtomicInteger pendingAsyncLoads;
    private final AtomicLong pyramidDataGeneration;
    private final AtomicLong totalDiskWrites;
    private final AtomicLong totalBytesWritten;
    private final AtomicLong skippedUnchangedWrites;
    private final VclodEventQueue eventQueue;
    private final VclodPyramidPageDecoder pageDecoder;
    private final VclodPyramidPageDecoder.StoreProvider storeProvider;
    private final TrimCleanPagesCallback trimCallback;
    private final Supplier<VclodRegionScopeState> activeScopeSupplier;

    private volatile int camChunkX;
    private volatile int camChunkZ;
    private volatile int liveRenderDistanceChunks = -1;
    private volatile long lastCompactionNanos = System.nanoTime();
    private final AtomicLong latestAsyncSweepNowNanos = new AtomicLong(Long.MIN_VALUE);

    VclodPyramidPageFlusher(
            long flushAgeNanos,
            int flushThresholdBytes,
            VclodAsyncIoWorker ioWorker,
            AtomicBoolean closing,
            AtomicInteger pendingAsyncLoads,
            AtomicLong pyramidDataGeneration,
            AtomicLong totalDiskWrites,
            AtomicLong totalBytesWritten,
            AtomicLong skippedUnchangedWrites,
            VclodEventQueue eventQueue,
            VclodPyramidPageDecoder pageDecoder,
            VclodPyramidPageDecoder.StoreProvider storeProvider,
            TrimCleanPagesCallback trimCallback) {
        this(
                flushAgeNanos,
                flushThresholdBytes,
                ioWorker,
                closing,
                pendingAsyncLoads,
                pyramidDataGeneration,
                totalDiskWrites,
                totalBytesWritten,
                skippedUnchangedWrites,
                eventQueue,
                pageDecoder,
                storeProvider,
                trimCallback,
                null);
    }

    VclodPyramidPageFlusher(
            long flushAgeNanos,
            int flushThresholdBytes,
            VclodAsyncIoWorker ioWorker,
            AtomicBoolean closing,
            AtomicInteger pendingAsyncLoads,
            AtomicLong pyramidDataGeneration,
            AtomicLong totalDiskWrites,
            AtomicLong totalBytesWritten,
            AtomicLong skippedUnchangedWrites,
            VclodEventQueue eventQueue,
            VclodPyramidPageDecoder pageDecoder,
            VclodPyramidPageDecoder.StoreProvider storeProvider,
            TrimCleanPagesCallback trimCallback,
            Supplier<VclodRegionScopeState> activeScopeSupplier) {
        this.flushAgeNanos = flushAgeNanos;
        this.flushThresholdBytes = flushThresholdBytes;
        this.ioWorker = ioWorker;
        this.closing = closing;
        this.pendingAsyncLoads = pendingAsyncLoads;
        this.pyramidDataGeneration = pyramidDataGeneration;
        this.totalDiskWrites = totalDiskWrites;
        this.totalBytesWritten = totalBytesWritten;
        this.skippedUnchangedWrites = skippedUnchangedWrites;
        this.eventQueue = eventQueue;
        this.pageDecoder = pageDecoder;
        this.storeProvider = storeProvider;
        this.trimCallback = trimCallback;
        this.activeScopeSupplier = activeScopeSupplier;
    }

    private boolean isActiveScope(VclodRegionScopeState scope) {
        return activeScopeSupplier == null || activeScopeSupplier.get() == scope;
    }

    void updateCameraBounds(int camChunkX, int camChunkZ, int liveRenderDistanceChunks) {
        this.camChunkX = camChunkX;
        this.camChunkZ = camChunkZ;
        this.liveRenderDistanceChunks = liveRenderDistanceChunks;
    }

    int camChunkX() {
        return camChunkX;
    }

    int camChunkZ() {
        return camChunkZ;
    }

    /** Schedules background {@code LOD 2..4} parent rollup for {@code LOD 1}-only pages. */
    void schedulePendingParentRollupBackfill(
            VclodRegionScopeState scope, VclodPyramidDiskStore store) {
        if (closing.get() || scope == null || store == null || !scope.isPaletteAdapterPermitted()) {
            return;
        }
        long[] missingPages = store.findLod1PagesMissingParentRollup();
        if (missingPages.length == 0) {
            return;
        }
        for (long coord : missingPages) {
            int px = VclodRegionDiskCache.unpackRegionX(coord);
            int pz = VclodRegionDiskCache.unpackRegionZ(coord);
            scope.getOrCreatePage(px, pz).rollupBackfillPending = true;
        }
        enqueueNextParentRollupBackfill(scope, store, missingPages, 0);
    }

    /** Queues one deduplicated off-thread parent rollup repair for a page missing LOD 2 tiles. */
    boolean requestAsyncParentRollupRepair(VclodRegionScopeState scope, int pageX, int pageZ) {
        if (closing.get() || scope == null || !scope.isPaletteAdapterPermitted()) {
            return false;
        }
        VclodPyramidDiskStore store = scope.pyramidStore;
        if (store == null || !store.hasAnyLod1QuadrantInPage(pageX, pageZ)) {
            return false;
        }
        PyramidPageRecord page = scope.getOrCreatePage(pageX, pageZ);
        synchronized (page.stateLock) {
            if (page.rollupBackfillPending
                    || page.rollupBackfillAttempted
                    || page.flushInFlight.get()
                    || page.isAnyDirty()) {
                return false;
            }
            page.rollupBackfillPending = true;
        }
        if (!ioWorker.submitFlush(
                () -> {
                    try {
                        if (!closing.get() && scope.pyramidStore == store) {
                            rollupMissingParentsForPageOnIoThread(scope, store, page);
                            page.rollupBackfillAttempted = true;
                        }
                    } finally {
                        page.rollupBackfillPending = false;
                    }
                })) {
            page.rollupBackfillPending = false;
            return false;
        }
        return true;
    }

    private void enqueueNextParentRollupBackfill(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            long[] missingPages,
            int index) {
        if (closing.get() || index >= missingPages.length || scope.pyramidStore != store) {
            return;
        }
        ioWorker.submitFlush(() -> {
            if (closing.get() || scope.pyramidStore != store) {
                return;
            }
            long coord = missingPages[index];
            int px = VclodRegionDiskCache.unpackRegionX(coord);
            int pz = VclodRegionDiskCache.unpackRegionZ(coord);
            PyramidPageRecord page = scope.getOrCreatePage(px, pz);
            if (!page.rollupBackfillAttempted) {
                boolean completed = rollupMissingParentsForPageOnIoThread(scope, store, page);
                if (!completed) {
                    if (!closing.get() && scope.pyramidStore == store) {
                        enqueueNextParentRollupBackfill(scope, store, missingPages, index);
                    }
                    return;
                }
                page.rollupBackfillAttempted = true;
            }
            page.rollupBackfillPending = false;
            enqueueNextParentRollupBackfill(scope, store, missingPages, index + 1);
        });
    }

    private boolean rollupMissingParentsForPageOnIoThread(
            VclodRegionScopeState scope, VclodPyramidDiskStore store, PyramidPageRecord page) {
        if (closing.get()
                || !scope.isPaletteAdapterPermitted()
                || !store.hasAnyLod1QuadrantInPage(page.pageX, page.pageZ)) {
            return true;
        }
        List<VclodV5Codec.PageBeacon> preservedBeacons = new ArrayList<>(8);
        List<VclodV5Codec.PageNodeEntry> lod1Nodes =
                pageDecoder.readExistingLod1NodesAndBeaconsForPage(
                        store, scope, page.pageX, page.pageZ, preservedBeacons);
        if (lod1Nodes.isEmpty()) {
            store.markParentRollupSatisfied(page.pageX, page.pageZ);
            return true;
        }
        lod1Nodes.sort(Comparator.comparingLong(VclodV5Codec.PageNodeEntry::nodeKey));
        try {
            int levelsWritten =
                    rollupAndWriteParentsSync(
                            store, page, lod1Nodes, preservedBeacons, scope.keyLookup);
            if (!closing.get()) {
                store.markParentRollupSatisfied(page.pageX, page.pageZ);
            }
            if (levelsWritten > 0) {
                for (int lod = 2; lod <= 4; lod++) {
                    if (store.hasPage(lod, page.pageX, page.pageZ)) {
                        page.recordPersistedLodBit(lod);
                        pageDecoder.refreshSuperNodePageInPlaceIfCached(
                                scope, store, lod, page.pageX, page.pageZ);
                    }
                }
                pyramidDataGeneration.incrementAndGet();
                eventQueue.recordPyramidPageUpdated(page.pageCoordKey);
            }
            return !closing.get();
        } catch (IOException ex) {
            LOGGER.warn(
                    "VoxelC failed background LOD 2..4 parent rollup for page ({}, {}): {}",
                    page.pageX,
                    page.pageZ,
                    ex.getMessage());
            return true;
        }
    }

    void tryCompactIfDueOnIoThread(VclodPyramidDiskStore store, long nowNanos, boolean fastPoll) {
        if (store == null || closing.get()) {
            return;
        }
        if (fastPoll ? store.isCompactionLikelyDue(nowNanos) : store.isCompactionDue()) {
            tryCompactStoreOnIoThread(store);
        }
    }

    void tryCompactStoreOnIoThread(VclodPyramidDiskStore store) {
        if (store == null
                || closing.get()
                || ioWorker.hasQueuedLoads()
                || pendingAsyncLoads.get() > 0) {
            return;
        }
        boolean hasZeroLive = store.hasZeroLiveSegments();
        if (!hasZeroLive
                && store.totalPagesWritten() == 0L
                && (store.totalWrittenRecordBytes() - store.liveIndexedRecordBytes())
                        < READONLY_LIVE_COMPACT_MIN_DEAD_BYTES) {
            return;
        }
        long now = System.nanoTime();
        long prev = lastCompactionNanos;
        if (!hasZeroLive && prev != 0L && (now - prev) < MIN_COMPACTION_INTERVAL_NANOS) {
            return;
        }
        try {
            long copiedBefore = store.totalCompactionBytesCopied();
            int retired = store.compactIfFragmented();
            long copiedDelta = store.totalCompactionBytesCopied() - copiedBefore;
            if (copiedDelta > 0L) {
                totalBytesWritten.addAndGet(copiedDelta);
                lastCompactionNanos = System.nanoTime();
            }
            if (retired > 0) {
                LOGGER.info(
                        "VoxelC compacted {} pyramid_v5 segment(s) (copied={} KiB, live={} KiB).",
                        retired,
                        copiedDelta / 1024L,
                        store.liveIndexedRecordBytes() / 1024L);
            }
        } catch (IOException ex) {
            LOGGER.warn("VoxelC pyramid_v5 compaction skipped: {}", ex.getMessage());
        }
    }

    boolean hasAnyDuePage(
            VclodRegionScopeState scope, long nowNanos, long asyncPartialQuietSettleNanos) {
        if (scope.dirtyPages.isEmpty()) {
            return false;
        }
        for (PyramidPageRecord page : scope.dirtyPages.values()) {
            if (!page.flushInFlight.get()
                    && isPageDue(scope, page, nowNanos, asyncPartialQuietSettleNanos)) {
                return true;
            }
        }
        return false;
    }

    /** Dispatches up to {@code maxPages} due dirty pages and bounded unproven warm probes. */
    int scheduleDuePagesParallel(
            VclodRegionScopeState scope,
            long nowNanos,
            int maxPages,
            long asyncPartialQuietSettleNanos) {
        if (scope == null
                || !scope.isPaletteAdapterPermitted()
                || scope.dirtyPages.isEmpty()
                || closing.get()) {
            return 0;
        }
        latestAsyncSweepNowNanos.accumulateAndGet(nowNanos, Math::max);
        int scheduled = 0;
        int probesScheduled = 0;
        for (PyramidPageRecord page : scope.dirtyPages.values()) {
            if (scheduled >= maxPages || closing.get()) {
                break;
            }
            if (page.flushInFlight.get()) {
                continue;
            }
            if (isPageDue(scope, page, nowNanos, asyncPartialQuietSettleNanos)) {
                if (schedulePageParallelEncodeAndWrite(scope, page, false)) {
                    scheduled++;
                }
            } else if (probesScheduled < maxPages
                    && page.hasUnprovenWarmDirtyQuadrant()
                    && scheduleUnprovenWarmProbe(
                            scope, page, nowNanos, asyncPartialQuietSettleNanos)) {
                probesScheduled++;
            }
        }
        return scheduled;
    }

    private boolean scheduleUnprovenWarmProbe(
            VclodRegionScopeState scope,
            PyramidPageRecord page,
            long nowNanos,
            long asyncPartialQuietSettleNanos) {
        if (closing.get()
                || !isActiveScope(scope)
                || !page.lod1LoadQueued.compareAndSet(false, true)) {
            return false;
        }
        pendingAsyncLoads.incrementAndGet();
        Runnable release =
                () -> {
                    page.lod1LoadQueued.set(false);
                    pendingAsyncLoads.decrementAndGet();
                };
        boolean submitted =
                ioWorker.submitPrioritizedLoad(
                        VclodAsyncIoWorker.BAND_HORIZON_LOD1,
                        (page.pageX << 4) + 8,
                        (page.pageZ << 4) + 8,
                        () ->
                                closing.get()
                                        || !isActiveScope(scope)
                                        || page.lod1LoadedFromDisk
                                        || !page.hasUnprovenWarmDirtyQuadrant(),
                        () -> {
                            try {
                                runUnprovenWarmProbe(
                                        scope, page, nowNanos, asyncPartialQuietSettleNanos);
                            } finally {
                                release.run();
                            }
                        },
                        release);
        if (!submitted) {
            release.run();
        }
        return submitted;
    }

    private void runUnprovenWarmProbe(
            VclodRegionScopeState scope,
            PyramidPageRecord page,
            long nowNanos,
            long asyncPartialQuietSettleNanos) {
        if (closing.get() || !isActiveScope(scope)) {
            return;
        }
        pageDecoder.loadPageIntoRam(scope, page, false);
        if (!closing.get()
                && isActiveScope(scope)
                && page.hasCoarsenBlockingDirty()
                && !page.flushInFlight.get()
                && isPageDue(
                        scope,
                        page,
                        Math.max(nowNanos, latestAsyncSweepNowNanos.get()),
                        asyncPartialQuietSettleNanos)) {
            schedulePageParallelEncodeAndWrite(scope, page, false);
        }
    }

    /** Non-blocking world-unload flush skipping deferred warm passive deltas and compaction. */
    void scheduleScopeUnloadFlushParallel(VclodRegionScopeState scope) {
        if (scope == null
                || !scope.isPaletteAdapterPermitted()
                || scope.dirtyPages.isEmpty()
                || closing.get()) {
            return;
        }
        for (PyramidPageRecord page : scope.dirtyPages.values()) {
            if (closing.get()) {
                break;
            }
            if (!page.hasSyncEdit && isWarmRewriteDeferred(scope, page)) {
                continue;
            }
            if (!page.flushInFlight.get()) {
                schedulePageParallelEncodeAndWrite(scope, page, false);
            }
        }
    }

    /** Queues or coalesces a backpressure flush on the page's single encode->write pipeline. */
    boolean scheduleBackpressurePageFlush(VclodRegionScopeState scope, PyramidPageRecord page) {
        if (closing.get() || page == null) {
            return false;
        }
        return schedulePageParallelEncodeAndWrite(scope, page, true);
    }

    private boolean schedulePageParallelEncodeAndWrite(
            VclodRegionScopeState scope, PyramidPageRecord page, boolean isBackpressure) {
        if (scope == null || !scope.isPaletteAdapterPermitted()) {
            return false;
        }
        synchronized (page.stateLock) {
            if (closing.get() || !page.isAnyDirty()) {
                return false;
            }
            if (isBackpressure) {
                page.backpressureQueued = true;
            }
            if (!page.flushInFlight.compareAndSet(false, true)) {
                if (isBackpressure) {
                    page.needsBackpressureReflush = true;
                }
                return isBackpressure;
            }
            page.needsBackpressureReflush = false;
        }
        boolean submitted =
                ioWorker.submitEncode(() -> {
                    boolean handedOffToWriter = false;
                    try {
                        handedOffToWriter = runParallelEncodeAndSubmitAppend(scope, page);
                    } finally {
                        if (!handedOffToWriter) {
                            finishPipelineWithoutCommit(scope, page);
                        }
                    }
                });
        if (!submitted) {
            synchronized (page.stateLock) {
                if (isBackpressure) {
                    page.backpressureQueued = false;
                    page.needsBackpressureReflush = false;
                }
                page.flushInFlight.set(false);
            }
        }
        return submitted;
    }

    private void finishPipelineWithoutCommit(VclodRegionScopeState scope, PyramidPageRecord page) {
        boolean rerun;
        synchronized (page.stateLock) {
            boolean dirty = page.isAnyDirty();
            rerun =
                    !closing.get()
                            && page.needsBackpressureReflush
                            && dirty
                            && scope.dirtyPages.containsKey(page.pageCoordKey);
            page.needsBackpressureReflush = false;
            if (!dirty) {
                page.backpressureQueued = false;
                scope.dirtyPages.remove(page.pageCoordKey, page);
            } else if (!rerun) {
                page.backpressureQueued = false;
            }
            page.flushInFlight.set(false);
        }
        if (rerun) {
            schedulePageParallelEncodeAndWrite(scope, page, true);
        }
    }

    private boolean runParallelEncodeAndSubmitAppend(
            VclodRegionScopeState scope, PyramidPageRecord page) {
        if (closing.get()) {
            return false;
        }
        FlushSnapshot snap = page.captureDirtyFlushSnapshot(DETERMINISTIC_ENTRY_ORDER);
        if (snap == null) {
            return false;
        }
        if (snap.entries().isEmpty()) {
            int rem = page.commitFlush(snap, 0, 0L, 0L, false);
            if (rem == 0) {
                scope.dirtyPages.remove(page.pageCoordKey, page);
            }
            return false;
        }
        VclodPyramidDiskStore store = storeProvider.ensureStore(scope, false);
        if (store == null || closing.get()) {
            return false;
        }
        PreEncodeBatch batch = preEncodeSnapshotEntries(scope, store, page, snap);
        if (batch == null || closing.get()) {
            return false;
        }
        return ioWorker.submitFlush(() -> {
            boolean willRerun = false;
            try {
                commitPreEncodedPageOnWriter(scope, store, page, snap, batch);
                willRerun = !closing.get() && page.isAnyDirty() && page.needsBackpressureReflush;
                page.needsBackpressureReflush = false;
            } finally {
                page.flushInFlight.set(false);
            }
            if (willRerun) {
                schedulePageParallelEncodeAndWrite(scope, page, true);
            }
        });
    }

    private PreEncodeBatch preEncodeSnapshotEntries(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            PyramidPageRecord page,
            FlushSnapshot snap) {
        int pageX = page.pageX;
        int pageZ = page.pageZ;
        int[] nyMasks = new int[3];
        int[] validBits = {0};
        List<VclodV5Codec.PageNodeEntry>[] byLod = partitionSnapshotByLod(snap.entries());
        boolean flushedLod1 =
                (snap.dirtyLodMask() & (1 << 1)) != 0 && byLod[1] != null && !byLod[1].isEmpty();
        if (flushedLod1) {
            List<VclodV5Codec.PageNodeEntry>[] deltaByQuad =
                    VclodQuadrantFraming.splitPageNodesByQuadrant(byLod[1]);
            List<VclodPyramidDiskStore.PreEncodedPage> out = new ArrayList<>(7);
            @SuppressWarnings("unchecked")
            List<VclodV5Codec.PageNodeEntry>[] resolvedQuads =
                    new List[PyramidPageRecord.QUADRANT_COUNT];
            long[] mergedLod1ColMasks = new long[PyramidPageRecord.QUADRANT_COUNT];
            int knownLod1ColMaskBits = 0;
            int rejectedQuadMask = 0;
            boolean anyValidQuad = false;
            for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
                if (closing.get()) {
                    return PreEncodeBatch.EMPTY;
                }
                if ((snap.dirtyQuadrantMask() & (1 << q)) == 0 || deltaByQuad[q].isEmpty()) {
                    continue;
                }
                int rx = VclodQuadrantFraming.quadrantXFromPage(pageX, q);
                int rz = VclodQuadrantFraming.quadrantZFromPage(pageZ, q);
                List<VclodV5Codec.PageNodeEntry> qMerged =
                        resolveQuadrantLod1ForFlush(
                                store, scope, page.quadrant(q), rx, rz, deltaByQuad[q]);
                if (closing.get()) {
                    return PreEncodeBatch.EMPTY;
                }
                if (VclodPaletteIntegrityGuard.isAllSentinelVoxelPage(qMerged, scope.keyLookup)) {
                    rejectedQuadMask |= (1 << q);
                    continue;
                }
                anyValidQuad = true;
                resolvedQuads[q] = qMerged;
                mergedLod1ColMasks[q] = PyramidPageRecord.computeLod1ColMask(qMerged);
                knownLod1ColMaskBits |= (1 << q);
                if (!qMerged.isEmpty() || store.hasPage(1, rx, rz)) {
                    List<VclodV5Codec.PageBeacon> qBeacons =
                            qMerged.isEmpty() ? List.of() : page.collectQuadrantBeacons(rx, rz);
                    VclodPyramidDiskStore.PreEncodedPage encodedQ =
                            store.preEncodePage(1, rx, rz, qMerged, qBeacons, scope.keyLookup);
                    if (encodedQ != null) {
                        out.add(encodedQ);
                    }
                }
            }
            if (!anyValidQuad && rejectedQuadMask != 0) {
                discardRejectedQuadrants(scope, page, snap, rejectedQuadMask);
                return null;
            }
            if (!closing.get()) {
                List<VclodV5Codec.PageNodeEntry> pageLod1 =
                        collectAllPageLod1ForRollup(
                                store, scope, page, resolvedQuads, rejectedQuadMask);
                if (pageLod1.isEmpty()) {
                    if (rejectedQuadMask == 0) {
                        preEncodeEmptySuperNodePages(
                                store, pageX, pageZ, scope.keyLookup, out, nyMasks, validBits);
                    }
                } else {
                    rollUpParentPages(
                            store,
                            pageX,
                            pageZ,
                            pageLod1,
                            page.collectPageBeacons(),
                            scope.keyLookup,
                            out,
                            nyMasks,
                            validBits);
                }
            }
            return new PreEncodeBatch(
                    out,
                    nyMasks,
                    validBits[0],
                    rejectedQuadMask,
                    mergedLod1ColMasks,
                    knownLod1ColMaskBits);
        }
        List<VclodPyramidDiskStore.PreEncodedPage> out = new ArrayList<>(3);
        boolean anyRejected = false;
        boolean anyValid = false;
        for (int lod = 2; lod <= 4; lod++) {
            if (closing.get()) {
                return PreEncodeBatch.EMPTY;
            }
            if ((snap.dirtyLodMask() & (1 << lod)) == 0
                    || byLod[lod] == null
                    || byLod[lod].isEmpty()) {
                continue;
            }
            List<VclodV5Codec.PageNodeEntry> merged =
                    mergeWithExistingOnDiskPage(store, scope, lod, pageX, pageZ, byLod[lod]);
            if (VclodPaletteIntegrityGuard.isAllSentinelVoxelPage(merged, scope.keyLookup)) {
                anyRejected = true;
                continue;
            }
            anyValid = true;
            nyMasks[lod - 2] = PyramidPageRecord.computeNonEmptyNyMask(merged, lod);
            validBits[0] |= (1 << lod);
            VclodPyramidDiskStore.PreEncodedPage encoded =
                    store.preEncodePage(
                            lod, pageX, pageZ, merged, page.collectPageBeacons(), scope.keyLookup);
            if (encoded != null) {
                out.add(encoded);
            }
        }
        if (anyRejected && !anyValid) {
            discardRejectedQuadrants(scope, page, snap, snap.dirtyQuadrantMask());
            return null;
        }
        return new PreEncodeBatch(out, nyMasks, validBits[0], 0, null, 0);
    }

    private void rollUpParentPages(
            VclodPyramidDiskStore store,
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> lod1Nodes,
            List<VclodV5Codec.PageBeacon> pageBeacons,
            VclodCodec.MaterialKeyLookup keyLookup,
            List<VclodPyramidDiskStore.PreEncodedPage> out,
            int[] nyMasks,
            int[] validBits) {
        List<VclodV5Codec.PageNodeEntry> currentNodes = lod1Nodes;
        for (int parentLod = 2; parentLod <= 4 && !currentNodes.isEmpty(); parentLod++) {
            if (closing.get()) {
                break;
            }
            List<VclodV5Codec.PageNodeEntry> parentNodes =
                    VclodV5Codec.rollupLodLevel(currentNodes, parentLod, closing::get);
            if (parentNodes.isEmpty()
                    || closing.get()
                    || VclodPaletteIntegrityGuard.isAllSentinelVoxelPage(parentNodes, keyLookup)) {
                break;
            }
            nyMasks[parentLod - 2] =
                    PyramidPageRecord.computeNonEmptyNyMask(parentNodes, parentLod);
            validBits[0] |= (1 << parentLod);
            VclodPyramidDiskStore.PreEncodedPage enc =
                    store.preEncodePage(
                            parentLod, pageX, pageZ, parentNodes, pageBeacons, keyLookup);
            if (enc != null) {
                out.add(enc);
            }
            currentNodes = parentNodes;
        }
    }

    private void commitPreEncodedPageOnWriter(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            PyramidPageRecord page,
            FlushSnapshot snap,
            PreEncodeBatch batch) {
        if (scope.pyramidStore != store || store.isClosed()) {
            return;
        }
        long writesBefore = store.totalPagesWritten();
        long skippedBefore = store.totalPagesSkippedUnchanged();
        long bytesBefore = store.totalBytesWritten();
        try {
            for (VclodPyramidDiskStore.PreEncodedPage enc : batch.pages()) {
                if (store.isClosed()) {
                    return;
                }
                store.appendPreEncodedPage(enc);
            }
        } catch (IOException ex) {
            if (ex instanceof ClosedByInterruptException) {
                Thread.currentThread().interrupt();
            }
            LOGGER.warn(
                    "VoxelC failed to commit pre-encoded pyramid_v5 page ({}, {}): {}",
                    page.pageX,
                    page.pageZ,
                    ex.getMessage());
            return;
        }
        for (int lod = 2; lod <= 4; lod++) {
            if ((batch.validLodBits() & (1 << lod)) != 0) {
                page.setNonEmptyNyMask(lod, batch.nonEmptyNyMasksByLod()[lod - 2]);
            }
        }
        if (!closing.get() && (batch.validLodBits() & (1 << 2)) != 0) {
            store.markParentRollupSatisfied(page.pageX, page.pageZ);
        }
        recordPageFlushMetadata(
                scope,
                store,
                page,
                snap,
                batch.rejectedQuadMask(),
                batch.mergedLod1ColMasks(),
                batch.knownLod1ColMaskBits(),
                store.totalPagesWritten() - writesBefore,
                store.totalPagesSkippedUnchanged() - skippedBefore,
                store.totalBytesWritten() - bytesBefore,
                !closing.get());
        trimCallback.trimClean(scope, null);
    }

    @SuppressWarnings("unchecked")
    private static List<VclodV5Codec.PageNodeEntry>[] partitionSnapshotByLod(
            List<VclodCodec.RegionEntry> snapshot) {
        List<VclodV5Codec.PageNodeEntry>[] byLod = new List[5];
        for (VclodCodec.RegionEntry e : snapshot) {
            int lod = Math.clamp(e.lodLevel() & 0xFF, 1, 4);
            if (byLod[lod] == null) {
                byLod[lod] = new ArrayList<>();
            }
            byLod[lod].add(toPageNodeEntry(e, lod));
        }
        return byLod;
    }

    private static VclodV5Codec.PageNodeEntry toPageNodeEntry(VclodCodec.RegionEntry e, int lod) {
        int sy = PackedNodeKey.ny(e.sectionKey());
        return new VclodV5Codec.PageNodeEntry(
                PackedNodeKey.stripTier(e.sectionKey()),
                (byte) lod,
                e.octantFullOpaque8(),
                e.uniformLight(),
                e.visibilityMask(),
                (short) (sy << 4),
                (short) ((sy << 4) + 15),
                e.packedVoxelQuads(),
                e.macroCards16(),
                e.biomePalette(),
                e.volumetricSidecar(),
                e.fine1m());
    }

    int flushDueRegionsInternal(
            VclodRegionScopeState scope,
            long nowNanos,
            int maxPages,
            long asyncPartialQuietSettleNanos) {
        if (scope == null || !scope.isPaletteAdapterPermitted() || scope.dirtyPages.isEmpty()) {
            return 0;
        }
        int flushedRegions = 0;
        int flushedPages = 0;
        for (PyramidPageRecord page : scope.dirtyPages.values()) {
            if (flushedPages >= maxPages
                    || closing.get()
                    || Thread.currentThread().isInterrupted()) {
                break;
            }
            if (!isPageDue(scope, page, nowNanos, asyncPartialQuietSettleNanos)) {
                continue;
            }
            int count = flushPageSync(scope, page, false, false);
            if (count > 0) {
                flushedRegions += count;
                flushedPages++;
            }
        }
        return flushedRegions;
    }

    int flushScopeAll(VclodRegionScopeState scope, boolean allowWhileClosing) {
        if (scope == null || !scope.isPaletteAdapterPermitted() || scope.dirtyPages.isEmpty()) {
            return 0;
        }
        int flushed = 0;
        for (PyramidPageRecord page : scope.dirtyPages.values()) {
            if ((!allowWhileClosing && closing.get()) || Thread.currentThread().isInterrupted()) {
                break;
            }
            int count = flushPageSync(scope, page, allowWhileClosing, false);
            if (count > 0) {
                flushed += count;
            }
        }
        if (!allowWhileClosing && flushed > 0) {
            tryCompactStoreOnIoThread(scope.pyramidStore);
        }
        return flushed;
    }

    /** Close-time LOD 1 sync flush bounded by {@code flushDeadlineNs}; returns dropped quads. */
    int flushScopeOnClose(VclodRegionScopeState scope, long flushDeadlineNs) {
        if (scope == null || !scope.isPaletteAdapterPermitted() || scope.dirtyPages.isEmpty()) {
            return 0;
        }
        List<PyramidPageRecord> prioritized = new ArrayList<>(scope.dirtyPages.values());
        prioritized.sort((a, b) -> {
            int syncCmp = Boolean.compare(b.hasSyncEdit, a.hasSyncEdit);
            return syncCmp != 0
                    ? syncCmp
                    : Long.compare(a.earliestDirtyNanos(), b.earliestDirtyNanos());
        });
        int droppedTail = 0;
        for (PyramidPageRecord page : prioritized) {
            if (!page.hasSyncEdit && isWarmRewriteDeferred(scope, page)) {
                continue;
            }
            if (System.nanoTime() >= flushDeadlineNs) {
                droppedTail += page.dirtyQuadrantCount();
                continue;
            }
            flushPageSyncWithinDeadline(scope, page, true, true, flushDeadlineNs);
            if (page.isAnyDirty()) {
                droppedTail += page.dirtyQuadrantCount();
            }
        }
        return droppedTail;
    }

    int flushPageSync(
            VclodRegionScopeState scope,
            PyramidPageRecord page,
            boolean allowWhileClosing,
            boolean lod1OnlyExitMode) {
        return flushPageSyncWithinDeadline(scope, page, allowWhileClosing, lod1OnlyExitMode, 0L);
    }

    int flushPageSyncWithinDeadline(
            VclodRegionScopeState scope,
            PyramidPageRecord page,
            boolean allowWhileClosing,
            boolean lod1OnlyExitMode,
            long deadlineNanos) {
        if (scope == null
                || !scope.isPaletteAdapterPermitted()
                || page == null
                || !page.isAnyDirty()
                || (deadlineNanos > 0L && System.nanoTime() >= deadlineNanos)) {
            return 0;
        }
        if (!allowWhileClosing && !page.flushInFlight.compareAndSet(false, true)) {
            return 0;
        }
        try {
            synchronized (page.ioMonitor) {
                if (deadlineNanos > 0L && System.nanoTime() >= deadlineNanos) {
                    return 0;
                }
                FlushSnapshot snap = page.captureDirtyFlushSnapshot(DETERMINISTIC_ENTRY_ORDER);
                if (snap == null) {
                    scope.dirtyPages.remove(page.pageCoordKey, page);
                    return 0;
                }
                int regionCount = Integer.bitCount(snap.dirtyQuadrantMask());
                if (snap.entries().isEmpty()) {
                    int rem =
                            page.commitFlush(snap, 0, 0L, 0L, !lod1OnlyExitMode && !closing.get());
                    if (rem == 0) {
                        scope.dirtyPages.remove(page.pageCoordKey, page);
                    }
                    return regionCount;
                }
                VclodPyramidDiskStore store = storeProvider.ensureStore(scope, allowWhileClosing);
                if (store == null) {
                    return 0;
                }
                long writesBefore = store.totalPagesWritten();
                long skippedBefore = store.totalPagesSkippedUnchanged();
                long bytesBefore = store.totalBytesWritten();
                int[] flushMetaOut = new int[2];
                long[] mergedLod1ColMasks = new long[PyramidPageRecord.QUADRANT_COUNT];
                if (!writeSnapshotToStore(
                        scope,
                        store,
                        page,
                        snap,
                        lod1OnlyExitMode,
                        deadlineNanos,
                        flushMetaOut,
                        mergedLod1ColMasks)) {
                    long partialWrites = store.totalPagesWritten() - writesBefore;
                    long partialBytes = store.totalBytesWritten() - bytesBefore;
                    if (partialWrites > 0L) {
                        totalDiskWrites.addAndGet(partialWrites);
                        totalBytesWritten.addAndGet(partialBytes);
                    }
                    return 0;
                }
                boolean rollupComplete = !lod1OnlyExitMode && (allowWhileClosing || !closing.get());
                recordPageFlushMetadata(
                        scope,
                        store,
                        page,
                        snap,
                        flushMetaOut[0],
                        mergedLod1ColMasks,
                        flushMetaOut[1],
                        store.totalPagesWritten() - writesBefore,
                        store.totalPagesSkippedUnchanged() - skippedBefore,
                        store.totalBytesWritten() - bytesBefore,
                        rollupComplete);
                if (!allowWhileClosing) {
                    trimCallback.trimClean(scope, null);
                }
                return regionCount;
            }
        } finally {
            if (!allowWhileClosing) {
                page.flushInFlight.set(false);
            }
        }
    }

    private boolean isDirtyQuadrantsOutsideRdPlus2(PyramidPageRecord page) {
        if (this.liveRenderDistanceChunks < 0) {
            return false;
        }
        synchronized (page.stateLock) {
            int mask = page.dirtyQuadrantMask;
            if (mask == 0) {
                return isBoxOutsideRdPlus2(
                        page.pageX << 4, page.pageZ << 4, VclodV5Codec.PAGE_SIZE_CHUNKS - 1);
            }
            for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
                if ((mask & (1 << q)) == 0) {
                    continue;
                }
                int minCx = ((page.pageX << 1) + (q & 1)) << VclodRegionDiskCache.REGION_SHIFT;
                int minCz =
                        ((page.pageZ << 1) + ((q >>> 1) & 1)) << VclodRegionDiskCache.REGION_SHIFT;
                if (!isBoxOutsideRdPlus2(
                        minCx, minCz, VclodRegionDiskCache.REGION_SIZE_CHUNKS - 1)) {
                    return false;
                }
            }
            return true;
        }
    }

    private boolean isBoxOutsideRdPlus2(int minCx, int minCz, int span) {
        int dx = camChunkX < minCx ? minCx - camChunkX : Math.max(0, camChunkX - (minCx + span));
        int dz = camChunkZ < minCz ? minCz - camChunkZ : Math.max(0, camChunkZ - (minCz + span));
        return Math.max(dx, dz) > liveRenderDistanceChunks + 2;
    }

    private record DirtyPageStats(
            boolean anyPreExisting,
            boolean hasUnpersistedNewData,
            long maxPrevDiskBytes,
            long totalDirtyBytes,
            long earliestDirtyNanos,
            long latestDirtyNanos,
            int dirtyQuadCount) {}

    private static DirtyPageStats scanDirtyStats(PyramidPageRecord page) {
        boolean anyPreExisting = false;
        boolean hasUnpersistedNewData = false;
        long maxPrevDiskBytes = 0L;
        long totalDirtyBytes = 0L;
        long earliestDirtyNanos = Long.MAX_VALUE;
        long latestDirtyNanos = Long.MIN_VALUE;
        int dirtyQuadCount = 0;
        synchronized (page.stateLock) {
            if (page.dirtyQuadrantMask == 0) {
                return null;
            }
            for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
                QuadrantData qd = page.quadrant(q);
                if (!qd.dirty) {
                    continue;
                }
                if (!qd.hasPreExistingDiskData || qd.newUnpersistedSeq > page.flushedSeq) {
                    hasUnpersistedNewData = true;
                }
                if (qd.hasPreExistingDiskData) {
                    anyPreExisting = true;
                    maxPrevDiskBytes = Math.max(maxPrevDiskBytes, qd.lastFlushedDiskBytes);
                }
                dirtyQuadCount++;
                totalDirtyBytes += qd.estimatedDirtyBytes;
                earliestDirtyNanos = Math.min(earliestDirtyNanos, qd.firstDirtyNanos);
                latestDirtyNanos = Math.max(latestDirtyNanos, qd.lastDirtyNanos);
            }
        }
        return dirtyQuadCount == 0
                ? null
                : new DirtyPageStats(
                        anyPreExisting,
                        hasUnpersistedNewData,
                        maxPrevDiskBytes,
                        totalDirtyBytes,
                        earliestDirtyNanos,
                        latestDirtyNanos,
                        dirtyQuadCount);
    }

    static boolean isWarmRewriteDeferred(VclodRegionScopeState scope, PyramidPageRecord page) {
        if (page == null || !page.isAnyDirty() || page.backpressureQueued) {
            return false;
        }
        DirtyPageStats s = scanDirtyStats(page);
        if (s == null
                || s.hasUnpersistedNewData()
                || (!s.anyPreExisting() && !page.hasAnyPersistedPage())) {
            return false;
        }
        long maxPrevDiskBytes = resolveExistingDiskBytes(scope, page, s.maxPrevDiskBytes());
        long minWarmDirty = Math.max(WARM_CLOSE_DEFER_MIN_DISK_BYTES, maxPrevDiskBytes * 3L);
        return maxPrevDiskBytes >= LIVE_WARM_DEFER_MIN_DISK_BYTES
                && s.totalDirtyBytes() < minWarmDirty;
    }

    private static long resolveExistingDiskBytes(
            VclodRegionScopeState scope, PyramidPageRecord page, long cachedMaxPrevBytes) {
        VclodPyramidDiskStore store = scope != null ? scope.pyramidStore : null;
        long storeBytes = 0L;
        if (store != null) {
            storeBytes =
                    (long) store.sumLod1CompressedBytesForPage(page.pageX, page.pageZ)
                            + store.pageCompressedBytes(2, page.pageX, page.pageZ)
                            + store.pageCompressedBytes(3, page.pageX, page.pageZ)
                            + store.pageCompressedBytes(4, page.pageX, page.pageZ);
        }
        long resolved = Math.max(cachedMaxPrevBytes, storeBytes);
        if (resolved > cachedMaxPrevBytes) {
            for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
                QuadrantData qd = page.quadrant(q);
                if (qd.hasPreExistingDiskData) {
                    qd.lastFlushedDiskBytes = resolved;
                }
            }
        }
        return resolved;
    }

    private boolean isPageDue(
            VclodRegionScopeState scope,
            PyramidPageRecord page,
            long nowNanos,
            long asyncPartialQuietSettleNanos) {
        DirtyPageStats s = scanDirtyStats(page);
        if (s == null) {
            return false;
        }
        long maxPrevDiskBytes = s.maxPrevDiskBytes();
        boolean pagePersisted = s.anyPreExisting() || page.hasAnyPersistedPage();
        boolean liveAsyncMode = asyncPartialQuietSettleNanos > 0L;
        long warmDeferDiskFloor =
                liveAsyncMode ? LIVE_WARM_DEFER_MIN_DISK_BYTES : WARM_QUIESCENT_MIN_DIRTY_BYTES;
        long minWarmDirty = warmDeferDiskFloor;
        if (pagePersisted) {
            maxPrevDiskBytes = resolveExistingDiskBytes(scope, page, maxPrevDiskBytes);
            long minDirtyFloor =
                    liveAsyncMode
                            ? WARM_CLOSE_DEFER_MIN_DISK_BYTES
                            : WARM_QUIESCENT_MIN_DIRTY_BYTES;
            minWarmDirty = Math.max(minDirtyFloor, maxPrevDiskBytes * 3L);
        }
        long warmMaxAgeNanos =
                page.hasSyncEdit ? WARM_SYNC_EDIT_LIVE_MAX_AGE_NANOS : WARM_PASSIVE_MAX_AGE_NANOS;
        boolean warmAgeUnderCap =
                s.earliestDirtyNanos() == Long.MAX_VALUE
                        || (nowNanos - s.earliestDirtyNanos()) < warmMaxAgeNanos;
        boolean warmDeltaDeferred =
                pagePersisted
                        && !s.hasUnpersistedNewData()
                        && (liveAsyncMode || !page.hasSyncEdit)
                        && maxPrevDiskBytes >= warmDeferDiskFloor
                        && s.totalDirtyBytes() < minWarmDirty
                        && (!liveAsyncMode || warmAgeUnderCap);
        boolean partialSettled =
                !liveAsyncMode
                        || (!pagePersisted && s.dirtyQuadCount() >= 4)
                        || s.latestDirtyNanos() == Long.MIN_VALUE
                        || (nowNanos - s.latestDirtyNanos()) >= asyncPartialQuietSettleNanos;
        boolean warmSmallArchiveOutsideRd =
                maxPrevDiskBytes < warmDeferDiskFloor
                        && liveAsyncMode
                        && s.latestDirtyNanos() != Long.MIN_VALUE
                        && (nowNanos - s.latestDirtyNanos()) >= (asyncPartialQuietSettleNanos * 3L);
        boolean dirtyOutsideRd = isDirtyQuadrantsOutsideRdPlus2(page);
        boolean quiescentOutsideRd =
                dirtyOutsideRd
                        && partialSettled
                        && !warmDeltaDeferred
                        && (!pagePersisted
                                || s.hasUnpersistedNewData()
                                || s.totalDirtyBytes() >= minWarmDirty
                                || warmSmallArchiveOutsideRd);
        // Defer small warm rewrites (>= 24 KiB) while draining new frontiers/expansions promptly.
        boolean virginFrontierPage = !pagePersisted || s.hasUnpersistedNewData();
        boolean persistedInRdExpanding =
                pagePersisted && s.hasUnpersistedNewData() && !dirtyOutsideRd && !page.hasSyncEdit;
        // Geometric-doubling amortized write-amp bound for in-RD hole/frontier expansion.
        boolean geometricGrowthMet =
                s.totalDirtyBytes() >= Math.max(128L * 1024L, maxPrevDiskBytes);
        long inRdExpandingQuietAge = geometricGrowthMet ? 2_500_000_000L : 8_000_000_000L;
        long inRdExpandingMaxAge = geometricGrowthMet ? 8_000_000_000L : 30_000_000_000L;
        long virginQuietAge =
                Math.min(flushAgeNanos, Math.max(asyncPartialQuietSettleNanos, 1_500_000_000L));
        boolean inRdAsyncQuietSettled =
                liveAsyncMode
                        && liveRenderDistanceChunks >= 0
                        && !dirtyOutsideRd
                        && s.latestDirtyNanos() != Long.MIN_VALUE
                        && !warmDeltaDeferred
                        && (!pagePersisted
                                || s.hasUnpersistedNewData()
                                || s.totalDirtyBytes() >= minWarmDirty
                                || !warmAgeUnderCap)
                        && (nowNanos - s.latestDirtyNanos())
                                >= (persistedInRdExpanding
                                        ? inRdExpandingQuietAge
                                        : (virginFrontierPage
                                                ? virginQuietAge
                                                : Math.max(
                                                        flushAgeNanos,
                                                        asyncPartialQuietSettleNanos * 2L)));
        boolean ageDue;
        if (liveRenderDistanceChunks >= 0) {
            boolean holdInRdLonger = liveAsyncMode && !dirtyOutsideRd && !page.hasSyncEdit;
            long effectiveQuietAge =
                    persistedInRdExpanding
                            ? inRdExpandingQuietAge
                            : ((liveAsyncMode && virginFrontierPage)
                                    ? virginQuietAge
                                    : flushAgeNanos);
            long maxAgeNanos =
                    holdInRdLonger
                            ? (persistedInRdExpanding
                                    ? inRdExpandingMaxAge
                                    : (virginFrontierPage
                                            ? Math.min(
                                                    Math.max(flushAgeNanos, 3_500_000_000L),
                                                    4_000_000_000L)
                                            : Math.max(flushAgeNanos * 2L, 5_000_000_000L)))
                            : Math.max(flushAgeNanos, flushAgeNanos * 4L);
            boolean quietAgeDue =
                    s.latestDirtyNanos() != Long.MIN_VALUE
                            && !warmDeltaDeferred
                            && (nowNanos - s.latestDirtyNanos()) >= effectiveQuietAge;
            boolean maxAgeDue =
                    s.earliestDirtyNanos() != Long.MAX_VALUE
                            && !warmDeltaDeferred
                            && (nowNanos - s.earliestDirtyNanos()) >= maxAgeNanos;
            ageDue = quietAgeDue || maxAgeDue;
        } else {
            ageDue =
                    s.earliestDirtyNanos() != Long.MAX_VALUE
                            && !warmDeltaDeferred
                            && (nowNanos - s.earliestDirtyNanos()) >= flushAgeNanos;
        }
        boolean sizeDue =
                liveRenderDistanceChunks < 0 && s.totalDirtyBytes() >= flushThresholdBytes;
        return quiescentOutsideRd || inRdAsyncQuietSettled || ageDue || sizeDue;
    }

    private boolean writeSnapshotToStore(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            PyramidPageRecord page,
            FlushSnapshot snap,
            boolean lod1OnlyExitMode,
            long deadlineNanos,
            int[] outFlushMeta,
            long[] outMergedLod1ColMasks) {
        List<VclodV5Codec.PageNodeEntry>[] byLod = partitionSnapshotByLod(snap.entries());
        try {
            boolean flushedLod1 =
                    (snap.dirtyLodMask() & (1 << 1)) != 0
                            && byLod[1] != null
                            && !byLod[1].isEmpty();
            if (flushedLod1) {
                List<VclodV5Codec.PageNodeEntry>[] deltaByQuad =
                        VclodQuadrantFraming.splitPageNodesByQuadrant(byLod[1]);
                @SuppressWarnings("unchecked")
                List<VclodV5Codec.PageNodeEntry>[] resolvedQuads =
                        new List[PyramidPageRecord.QUADRANT_COUNT];
                int rejectedQuadMask = 0;
                int knownLod1ColMaskBits = 0;
                boolean anyValidQuad = false;
                for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
                    if ((snap.dirtyQuadrantMask() & (1 << q)) == 0 || deltaByQuad[q].isEmpty()) {
                        continue;
                    }
                    if (deadlineNanos > 0L && System.nanoTime() >= deadlineNanos) {
                        return false;
                    }
                    int rx = VclodQuadrantFraming.quadrantXFromPage(page.pageX, q);
                    int rz = VclodQuadrantFraming.quadrantZFromPage(page.pageZ, q);
                    List<VclodV5Codec.PageNodeEntry> qMerged =
                            resolveQuadrantLod1ForFlush(
                                    store, scope, page.quadrant(q), rx, rz, deltaByQuad[q]);
                    if (deadlineNanos > 0L && System.nanoTime() >= deadlineNanos) {
                        return false;
                    }
                    if (VclodPaletteIntegrityGuard.isAllSentinelVoxelPage(
                            qMerged, scope.keyLookup)) {
                        rejectedQuadMask |= (1 << q);
                        continue;
                    }
                    anyValidQuad = true;
                    resolvedQuads[q] = qMerged;
                    outMergedLod1ColMasks[q] = PyramidPageRecord.computeLod1ColMask(qMerged);
                    knownLod1ColMaskBits |= (1 << q);
                    if (!qMerged.isEmpty() || store.hasPage(1, rx, rz)) {
                        List<VclodV5Codec.PageBeacon> qBeacons =
                                qMerged.isEmpty() ? List.of() : page.collectQuadrantBeacons(rx, rz);
                        store.writeLod1QuadrantUnbounded(
                                rx, rz, qMerged, qBeacons, scope.keyLookup);
                    }
                }
                outFlushMeta[0] = rejectedQuadMask;
                outFlushMeta[1] = knownLod1ColMaskBits;
                if (!anyValidQuad && rejectedQuadMask != 0) {
                    discardRejectedQuadrants(scope, page, snap, rejectedQuadMask);
                    return false;
                }
                if (!lod1OnlyExitMode) {
                    List<VclodV5Codec.PageNodeEntry> pageLod1 =
                            collectAllPageLod1ForRollup(
                                    store, scope, page, resolvedQuads, rejectedQuadMask);
                    if (pageLod1.isEmpty()) {
                        if (rejectedQuadMask == 0) {
                            clearEmptySuperNodePagesSync(store, page, scope.keyLookup);
                        }
                    } else {
                        rollupAndWriteParentsSync(
                                store, page, pageLod1, page.collectPageBeacons(), scope.keyLookup);
                    }
                }
            } else {
                boolean anyRejected = false;
                boolean anyValid = false;
                for (int lod = 2; lod <= 4; lod++) {
                    if ((snap.dirtyLodMask() & (1 << lod)) == 0
                            || byLod[lod] == null
                            || byLod[lod].isEmpty()) {
                        continue;
                    }
                    if (deadlineNanos > 0L && System.nanoTime() >= deadlineNanos) {
                        return false;
                    }
                    List<VclodV5Codec.PageNodeEntry> merged =
                            mergeWithExistingOnDiskPage(
                                    store, scope, lod, page.pageX, page.pageZ, byLod[lod]);
                    if (deadlineNanos > 0L && System.nanoTime() >= deadlineNanos) {
                        return false;
                    }
                    if (VclodPaletteIntegrityGuard.isAllSentinelVoxelPage(
                            merged, scope.keyLookup)) {
                        anyRejected = true;
                        continue;
                    }
                    anyValid = true;
                    store.writePageUnbounded(
                            lod,
                            page.pageX,
                            page.pageZ,
                            merged,
                            page.collectPageBeacons(),
                            scope.keyLookup);
                    page.setNonEmptyNyMask(
                            lod, PyramidPageRecord.computeNonEmptyNyMask(merged, lod));
                }
                if (anyRejected && !anyValid) {
                    discardRejectedQuadrants(scope, page, snap, snap.dirtyQuadrantMask());
                    return false;
                }
            }
            return true;
        } catch (IOException ex) {
            if (ex instanceof ClosedByInterruptException) {
                Thread.currentThread().interrupt();
            }
            LOGGER.warn(
                    "VoxelC failed to flush pyramid_v5 page ({}, {}): {}",
                    page.pageX,
                    page.pageZ,
                    ex.getMessage());
            return false;
        }
    }

    private List<VclodV5Codec.PageNodeEntry> resolveQuadrantLod1ForFlush(
            VclodPyramidDiskStore store,
            VclodRegionScopeState scope,
            QuadrantData qd,
            int rx,
            int rz,
            List<VclodV5Codec.PageNodeEntry> deltaNodes) {
        if (qd.hasPreExistingDiskData && !qd.fullLod1InRam) {
            return mergeWithExistingOnDiskPage(store, scope, 1, rx, rz, deltaNodes);
        }
        List<VclodV5Codec.PageNodeEntry> base =
                qd.fullLod1InRam && !qd.byKey.isEmpty() ? collectRamLod1(qd, false) : deltaNodes;
        return retainOccupiedAndInteriorTombstones(base);
    }

    private static List<VclodV5Codec.PageNodeEntry> collectRamLod1(
            QuadrantData qd, boolean skipTombstones) {
        List<VclodV5Codec.PageNodeEntry> out = new ArrayList<>(qd.byKey.size());
        for (VclodCodec.RegionEntry e : qd.byKey.values()) {
            if ((e.lodLevel() & 0xFF) != 1 || (skipTombstones && e.isTombstone())) {
                continue;
            }
            out.add(toPageNodeEntry(e, 1));
        }
        return out;
    }

    /**
     * Retains occupied {@code LOD 1} sections plus interior tombstones between each column's lowest
     * and highest occupied sections, stripping sky/bedrock tombstones and demolished columns.
     */
    private static List<VclodV5Codec.PageNodeEntry> retainOccupiedAndInteriorTombstones(
            Iterable<VclodV5Codec.PageNodeEntry> candidates) {
        List<VclodV5Codec.PageNodeEntry> all = new ArrayList<>();
        int cap = 128;
        long[] colKeys = new long[cap];
        long[] syBounds = new long[cap];
        Arrays.fill(colKeys, Long.MIN_VALUE);
        int colMask = cap - 1;
        int colCount = 0;
        for (VclodV5Codec.PageNodeEntry n : candidates) {
            if (n == null) {
                continue;
            }
            all.add(n);
            if (CanonicalColumnSectionCarrier.isTombstone(n)) {
                continue;
            }
            long nk = PackedNodeKey.stripTier(n.nodeKey());
            long colKey = PackedNodeKey.columnKey(0, PackedNodeKey.nx(nk), PackedNodeKey.nz(nk));
            int sy = PackedNodeKey.ny(nk);
            if ((colCount + 1) * 2 >= cap) {
                int nextCap = cap << 1;
                long[] nextKeys = new long[nextCap];
                long[] nextBounds = new long[nextCap];
                Arrays.fill(nextKeys, Long.MIN_VALUE);
                int nextMask = nextCap - 1;
                for (int i = 0; i < cap; i++) {
                    if (colKeys[i] != Long.MIN_VALUE) {
                        int s = findColSlot(nextKeys, nextMask, colKeys[i]);
                        nextKeys[s] = colKeys[i];
                        nextBounds[s] = syBounds[i];
                    }
                }
                colKeys = nextKeys;
                syBounds = nextBounds;
                cap = nextCap;
                colMask = nextMask;
            }
            int slot = findColSlot(colKeys, colMask, colKey);
            if (colKeys[slot] == Long.MIN_VALUE) {
                colKeys[slot] = colKey;
                syBounds[slot] = ((long) sy << 32) | (sy & 0xFFFFFFFFL);
                colCount++;
            } else {
                int minSy = Math.min((int) (syBounds[slot] >> 32), sy);
                int maxSy = Math.max((int) syBounds[slot], sy);
                syBounds[slot] = ((long) minSy << 32) | (maxSy & 0xFFFFFFFFL);
            }
        }
        if (colCount == 0) {
            return List.of();
        }
        List<VclodV5Codec.PageNodeEntry> kept = new ArrayList<>(all.size());
        for (VclodV5Codec.PageNodeEntry n : all) {
            if (!CanonicalColumnSectionCarrier.isTombstone(n)) {
                kept.add(n);
                continue;
            }
            long nk = PackedNodeKey.stripTier(n.nodeKey());
            if (PackedNodeKey.nodeShift(nk) != 0) {
                continue;
            }
            long colKey = PackedNodeKey.columnKey(0, PackedNodeKey.nx(nk), PackedNodeKey.nz(nk));
            int slot = findColSlot(colKeys, colMask, colKey);
            if (colKeys[slot] == colKey) {
                int sy = PackedNodeKey.ny(nk);
                if (sy > (int) (syBounds[slot] >> 32) && sy < (int) syBounds[slot]) {
                    kept.add(n);
                }
            }
        }
        kept.sort(Comparator.comparingLong(VclodV5Codec.PageNodeEntry::nodeKey));
        return kept;
    }

    private static int findColSlot(long[] keys, int mask, long key) {
        long h = (key ^ (key >>> 33)) * 0xFF51AFD7ED558CCDL;
        int slot = (int) (h ^ (h >>> 33)) & mask;
        while (keys[slot] != Long.MIN_VALUE && keys[slot] != key) {
            slot = (slot + 1) & mask;
        }
        return slot;
    }

    private List<VclodV5Codec.PageNodeEntry> collectAllPageLod1ForRollup(
            VclodPyramidDiskStore store,
            VclodRegionScopeState scope,
            PyramidPageRecord page,
            List<VclodV5Codec.PageNodeEntry>[] alreadyResolved,
            int rejectedQuadMask) {
        List<VclodV5Codec.PageNodeEntry> all = new ArrayList<>();
        for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
            if (closing.get()) {
                return List.of();
            }
            if (alreadyResolved[q] != null) {
                for (VclodV5Codec.PageNodeEntry n : alreadyResolved[q]) {
                    if (!CanonicalColumnSectionCarrier.isTombstone(n)) {
                        all.add(n);
                    }
                }
                continue;
            }
            QuadrantData qd = page.quadrant(q);
            if ((rejectedQuadMask & (1 << q)) == 0 && qd.fullLod1InRam && !qd.byKey.isEmpty()) {
                all.addAll(collectRamLod1(qd, true));
                continue;
            }
            int rx = VclodQuadrantFraming.quadrantXFromPage(page.pageX, q);
            int rz = VclodQuadrantFraming.quadrantZFromPage(page.pageZ, q);
            if (store.hasPage(1, rx, rz)) {
                for (VclodV5Codec.PageNodeEntry n :
                        pageDecoder
                                .readExistingPageNodesMap(store, scope, 1, rx, rz, 64)
                                .values()) {
                    if (!CanonicalColumnSectionCarrier.isTombstone(n)) {
                        all.add(n);
                    }
                }
            }
        }
        all.sort(Comparator.comparingLong(VclodV5Codec.PageNodeEntry::nodeKey));
        return all;
    }

    private List<VclodV5Codec.PageNodeEntry> mergeWithExistingOnDiskPage(
            VclodPyramidDiskStore store,
            VclodRegionScopeState scope,
            int lodLevel,
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> deltaNodes) {
        if (!store.hasPage(lodLevel, pageX, pageZ)) {
            if (lodLevel == 1) {
                return retainOccupiedAndInteriorTombstones(deltaNodes);
            }
            List<VclodV5Codec.PageNodeEntry> sorted = new ArrayList<>(deltaNodes.size());
            for (VclodV5Codec.PageNodeEntry delta : deltaNodes) {
                if (!CanonicalColumnSectionCarrier.isTombstone(delta)) {
                    sorted.add(delta);
                }
            }
            sorted.sort(Comparator.comparingLong(VclodV5Codec.PageNodeEntry::nodeKey));
            return sorted;
        }
        Map<Long, VclodV5Codec.PageNodeEntry> merged =
                pageDecoder.readExistingPageNodesMap(
                        store, scope, lodLevel, pageX, pageZ, Math.max(64, deltaNodes.size() * 2));
        for (VclodV5Codec.PageNodeEntry delta : deltaNodes) {
            long strippedKey = PackedNodeKey.stripTier(delta.nodeKey());
            if (lodLevel != 1 && CanonicalColumnSectionCarrier.isTombstone(delta)) {
                merged.remove(strippedKey);
            } else {
                merged.put(strippedKey, delta);
            }
        }
        if (lodLevel == 1) {
            return retainOccupiedAndInteriorTombstones(merged.values());
        }
        List<VclodV5Codec.PageNodeEntry> sorted = new ArrayList<>(merged.values());
        sorted.sort(Comparator.comparingLong(VclodV5Codec.PageNodeEntry::nodeKey));
        return sorted;
    }

    private int rollupAndWriteParentsSync(
            VclodPyramidDiskStore store,
            PyramidPageRecord page,
            List<VclodV5Codec.PageNodeEntry> lod1Nodes,
            List<VclodV5Codec.PageBeacon> beacons,
            VclodCodec.MaterialKeyLookup keyLookup)
            throws IOException {
        if (lod1Nodes == null || lod1Nodes.isEmpty()) {
            return 0;
        }
        int levelsWritten = 0;
        List<VclodV5Codec.PageNodeEntry> currentNodes = lod1Nodes;
        for (int parentLod = 2; parentLod <= 4 && !currentNodes.isEmpty(); parentLod++) {
            if (closing.get()) {
                break;
            }
            List<VclodV5Codec.PageNodeEntry> parentNodes =
                    VclodV5Codec.rollupLodLevel(currentNodes, parentLod, closing::get);
            if (parentNodes.isEmpty()
                    || closing.get()
                    || VclodPaletteIntegrityGuard.isAllSentinelVoxelPage(parentNodes, keyLookup)) {
                break;
            }
            if (store.writePageUnbounded(
                            parentLod, page.pageX, page.pageZ, parentNodes, beacons, keyLookup)
                    > 0) {
                levelsWritten++;
            }
            page.setNonEmptyNyMask(
                    parentLod, PyramidPageRecord.computeNonEmptyNyMask(parentNodes, parentLod));
            currentNodes = parentNodes;
        }
        return levelsWritten;
    }

    private static void preEncodeEmptySuperNodePages(
            VclodPyramidDiskStore store,
            int pageX,
            int pageZ,
            VclodCodec.MaterialKeyLookup keyLookup,
            List<VclodPyramidDiskStore.PreEncodedPage> out,
            int[] nyMasks,
            int[] validBits) {
        for (int lod = 2; lod <= 4; lod++) {
            if (store.hasPage(lod, pageX, pageZ)) {
                nyMasks[lod - 2] = 0;
                validBits[0] |= (1 << lod);
                VclodPyramidDiskStore.PreEncodedPage enc =
                        store.preEncodePage(lod, pageX, pageZ, List.of(), keyLookup);
                if (enc != null) {
                    out.add(enc);
                }
            }
        }
    }

    private static void clearEmptySuperNodePagesSync(
            VclodPyramidDiskStore store,
            PyramidPageRecord page,
            VclodCodec.MaterialKeyLookup keyLookup)
            throws IOException {
        for (int lod = 2; lod <= 4; lod++) {
            if (store.hasPage(lod, page.pageX, page.pageZ)) {
                store.writePageUnbounded(lod, page.pageX, page.pageZ, List.of(), keyLookup);
                page.setNonEmptyNyMask(lod, 0);
            }
        }
    }

    private static void discardRejectedQuadrants(
            VclodRegionScopeState scope,
            PyramidPageRecord page,
            FlushSnapshot snap,
            int rejectedQuadMask) {
        if (rejectedQuadMask == 0) {
            return;
        }
        int remaining = page.commitFlush(snap, 0, rejectedQuadMask, 0L, 0L, false);
        if (remaining == 0) {
            scope.dirtyPages.remove(page.pageCoordKey, page);
        }
    }

    private void recordPageFlushMetadata(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            PyramidPageRecord page,
            FlushSnapshot snap,
            int rejectedQuadMask,
            long[] mergedLod1ColMasks,
            int knownLod1ColMaskBits,
            long writesDelta,
            long skippedDelta,
            long bytesDelta,
            boolean rollupComplete) {
        int updatedDiskLodMask =
                store.hasAnyLod1QuadrantInPage(page.pageX, page.pageZ) ? (1 << 1) : 0;
        for (int lod = 2; lod <= 4; lod++) {
            if (store.hasPage(lod, page.pageX, page.pageZ)) {
                updatedDiskLodMask |= (1 << lod);
                if (writesDelta > 0L) {
                    pageDecoder.refreshSuperNodePageInPlaceIfCached(
                            scope, store, lod, page.pageX, page.pageZ);
                }
            }
        }
        if (writesDelta > 0L) {
            totalDiskWrites.incrementAndGet();
            totalBytesWritten.addAndGet(bytesDelta);
        } else if (skippedDelta > 0L) {
            skippedUnchangedWrites.incrementAndGet();
        }
        int remainingDirtyQuads =
                page.commitFlush(
                        snap,
                        updatedDiskLodMask,
                        rejectedQuadMask,
                        writesDelta,
                        bytesDelta,
                        rollupComplete,
                        mergedLod1ColMasks,
                        knownLod1ColMaskBits);
        if (remainingDirtyQuads == 0) {
            scope.dirtyPages.remove(page.pageCoordKey, page);
        }
        if (writesDelta > 0L) {
            pyramidDataGeneration.incrementAndGet();
            eventQueue.recordPyramidPageUpdated(page.pageCoordKey);
        }
    }
}
