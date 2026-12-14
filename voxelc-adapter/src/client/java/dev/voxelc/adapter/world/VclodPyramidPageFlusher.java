package dev.voxelc.adapter.world;

import dev.voxelc.adapter.world.VclodRegionScopeState.RegionRamState;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Coalesced {@code 16×16} {@code pyramid_v5} page flusher, RMW merger, preemptive {@code LOD 2..4}
 * parent rollup backfill scheduler, and idle segment compaction driver extracted from
 * {@link VclodRegionDiskCache}.
 */
final class VclodPyramidPageFlusher {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");
    private static final int WARM_QUIESCENT_MIN_DIRTY_BYTES = 128 * 1024;
    static final Comparator<VclodCodec.RegionEntry> DETERMINISTIC_ENTRY_ORDER =
            Comparator.comparingLong(VclodCodec.RegionEntry::sectionKey)
                    .thenComparingInt(e -> e.lodLevel() & 0xFF);

    @FunctionalInterface
    interface CameraBoundsView {
        int liveRenderDistanceChunks();
    }

    @FunctionalInterface
    interface TrimCleanRegionsCallback {
        void trimClean(VclodRegionScopeState scope, RegionRamState keep);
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
    private final TrimCleanRegionsCallback trimCallback;

    private volatile int camChunkX;
    private volatile int camChunkZ;
    private volatile int liveRenderDistanceChunks = -1;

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
            TrimCleanRegionsCallback trimCallback) {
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
    }

    void updateCameraBounds(int camChunkX, int camChunkZ, int liveRenderDistanceChunks) {
        this.camChunkX = camChunkX;
        this.camChunkZ = camChunkZ;
        this.liveRenderDistanceChunks = liveRenderDistanceChunks;
    }

    int camChunkX() { return camChunkX; }
    int camChunkZ() { return camChunkZ; }

    /** Schedules background {@code LOD 2..4} parent rollup for any {@code LOD 1}-only persisted pages. */
    void schedulePendingParentRollupBackfill(VclodRegionScopeState scope, VclodPyramidDiskStore store) {
        if (closing.get() || scope == null || store == null) {
            return;
        }
        long[] missingPages = store.findLod1PagesMissingParentRollup();
        if (missingPages.length == 0) {
            return;
        }
        for (long coord : missingPages) {
            scope.pendingParentRollupPages.add(coord);
        }
        enqueueNextParentRollupBackfill(scope, store, missingPages, 0);
    }

    void enqueueNextParentRollupBackfill(
            VclodRegionScopeState scope, VclodPyramidDiskStore store, long[] missingPages, int index) {
        if (closing.get() || index >= missingPages.length || scope.pyramidStore != store) {
            return;
        }
        ioWorker.submitFlush(() -> {
            if (closing.get() || scope.pyramidStore != store) {
                return;
            }
            long coord = missingPages[index];
            if (!scope.rollupBackfillAttemptedPages.contains(coord)) {
                int px = VclodRegionDiskCache.unpackRegionX(coord);
                int pz = VclodRegionDiskCache.unpackRegionZ(coord);
                boolean completed = rollupMissingParentsForPageOnIoThread(scope, store, px, pz);
                if (!completed) {
                    if (!closing.get() && scope.pyramidStore == store) {
                        enqueueNextParentRollupBackfill(scope, store, missingPages, index);
                    }
                    return;
                }
                scope.rollupBackfillAttemptedPages.add(coord);
                scope.pendingParentRollupPages.remove(coord);
            } else {
                scope.pendingParentRollupPages.remove(coord);
            }
            enqueueNextParentRollupBackfill(scope, store, missingPages, index + 1);
        });
    }

    private boolean rollupMissingParentsForPageOnIoThread(
            VclodRegionScopeState scope, VclodPyramidDiskStore store, int pageX, int pageZ) {
        if (closing.get() || !store.hasPage(1, pageX, pageZ)) {
            return true;
        }
        Map<Long, VclodV5Codec.PageNodeEntry> existingMap =
                pageDecoder.readExistingPageNodesMap(store, scope, 1, pageX, pageZ, 64);
        if (existingMap.isEmpty()) {
            return true;
        }
        List<VclodV5Codec.PageNodeEntry> lod1Nodes = new ArrayList<>(existingMap.values());
        lod1Nodes.sort(Comparator.comparingLong(VclodV5Codec.PageNodeEntry::nodeKey));
        try {
            int levelsWritten = store.rollupParentsFromLod1Unbounded(
                    pageX, pageZ, lod1Nodes, scope.keyLookup, closing::get);
            if (levelsWritten > 0) {
                for (int lod = 2; lod <= 4; lod++) {
                    if (store.hasPage(lod, pageX, pageZ)) {
                        long pk = VclodV5Codec.packPageKey(lod, pageX, pageZ);
                        scope.knownPageKeys.add(pk);
                        scope.superNodePages.remove(pk);
                    }
                }
                pyramidDataGeneration.incrementAndGet();
                eventQueue.recordPyramidPageUpdated(VclodRegionDiskCache.packRegionKey(pageX, pageZ));
            }
            return !closing.get();
        } catch (IOException ex) {
            LOGGER.warn("VoxelC failed background LOD 2..4 parent rollup for page ({}, {}): {}",
                    pageX, pageZ, ex.getMessage());
            return true;
        }
    }

    void tryCompactStoreOnIoThread(VclodPyramidDiskStore store) {
        if (store == null || closing.get() || ioWorker.hasQueuedLoads() || pendingAsyncLoads.get() > 0) {
            return;
        }
        try {
            int retired = store.compactIfFragmented();
            if (retired > 0) {
                LOGGER.info("VoxelC compacted {} fragmented pyramid_v5 segment(s) (live={} KiB).",
                        retired, store.liveIndexedRecordBytes() / 1024L);
            }
        } catch (IOException ex) {
            LOGGER.warn("VoxelC pyramid_v5 compaction skipped: {}", ex.getMessage());
        }
    }

    static Map<Long, List<RegionRamState>> groupDirtyRegionsByPage(VclodRegionScopeState scope) {
        Map<Long, List<RegionRamState>> byPage = new LinkedHashMap<>();
        collectDirtyKeySetIntoPageMap(scope, scope.dirtyRegionKeys, byPage);
        collectDirtyKeySetIntoPageMap(scope, scope.backpressureQueuedRegionKeys, byPage);
        for (List<RegionRamState> list : byPage.values()) {
            if (list.size() > 1) {
                list.sort(Comparator.comparingInt((RegionRamState r) -> r.regionX)
                        .thenComparingInt(r -> r.regionZ));
            }
        }
        return byPage;
    }

    private static void collectDirtyKeySetIntoPageMap(
            VclodRegionScopeState scope,
            java.util.Set<Long> keySet,
            Map<Long, List<RegionRamState>> byPage) {
        for (Long rKey : keySet) {
            RegionRamState reg = scope.regions.get(rKey);
            if (reg == null || !reg.dirty) {
                keySet.remove(rKey);
                continue;
            }
            long pageCoordKey = VclodRegionDiskCache.packRegionKey(reg.regionX >> 1, reg.regionZ >> 1);
            List<RegionRamState> list = byPage.computeIfAbsent(pageCoordKey, _ -> new ArrayList<>(4));
            if (!list.contains(reg)) {
                list.add(reg);
            }
        }
    }

    boolean hasAnyDuePage(VclodRegionScopeState scope, long nowNanos, long asyncPartialQuietSettleNanos) {
        if (scope.dirtyRegionKeys.isEmpty()) {
            return false;
        }
        Map<Long, List<RegionRamState>> byPage = groupDirtyRegionsByPage(scope);
        for (Map.Entry<Long, List<RegionRamState>> e : byPage.entrySet()) {
            if (scope.asyncEncodePagesInFlight.contains(e.getKey())) {
                continue;
            }
            if (isPageGroupDue(scope,
                    VclodRegionDiskCache.unpackRegionX(e.getKey()),
                    VclodRegionDiskCache.unpackRegionZ(e.getKey()),
                    e.getValue(), nowNanos, asyncPartialQuietSettleNanos)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Dispatches up to {@code maxPages} due dirty pages onto the parallel rollup/LZ4 encode pool,
     * committing pre-encoded bytes onto the single FFM writer thread.
     */
    int scheduleDuePagesParallel(
            VclodRegionScopeState scope,
            long nowNanos,
            int maxPages,
            long asyncPartialQuietSettleNanos) {
        if (scope.dirtyRegionKeys.isEmpty() || closing.get()) {
            return 0;
        }
        Map<Long, List<RegionRamState>> byPage = groupDirtyRegionsByPage(scope);
        int scheduled = 0;
        for (Map.Entry<Long, List<RegionRamState>> e : byPage.entrySet()) {
            if (scheduled >= maxPages || closing.get()) {
                break;
            }
            long pageCoord = e.getKey();
            if (scope.asyncEncodePagesInFlight.contains(pageCoord)) {
                continue;
            }
            int pageX = VclodRegionDiskCache.unpackRegionX(pageCoord);
            int pageZ = VclodRegionDiskCache.unpackRegionZ(pageCoord);
            List<RegionRamState> siblings = e.getValue();
            if (!isPageGroupDue(scope, pageX, pageZ, siblings, nowNanos, asyncPartialQuietSettleNanos)) {
                continue;
            }
            if (schedulePageGroupParallelEncodeAndWrite(scope, pageX, pageZ, siblings, null)) {
                scheduled++;
            }
        }
        return scheduled;
    }

    /**
     * Runs RMW merging, {@code LOD 1 -> 2 -> 3 -> 4} rollup, and LZ4-fast compression on the
     * parallel encode pool, then submits ONLY the lightweight FFM append + metadata commit onto
     * the single writer thread.
     */
    boolean schedulePageGroupParallelEncodeAndWrite(
            VclodRegionScopeState scope,
            int pageX,
            int pageZ,
            List<RegionRamState> siblings,
            Runnable onComplete) {
        if (closing.get() || siblings == null || siblings.isEmpty()) {
            return false;
        }
        long pageCoord = VclodRegionDiskCache.packRegionKey(pageX, pageZ);
        if (!scope.asyncEncodePagesInFlight.add(pageCoord)) {
            return false;
        }
        scope.pendingParentRollupPages.add(pageCoord);
        boolean submitted = ioWorker.submitEncode(() -> {
            boolean handedOffToWriter = false;
            try {
                handedOffToWriter = runParallelEncodeAndSubmitAppend(scope, pageX, pageZ, pageCoord, siblings, onComplete);
            } finally {
                if (!handedOffToWriter) {
                    scope.asyncEncodePagesInFlight.remove(pageCoord);
                    if (!scope.backpressureReflushPages.contains(pageCoord)) {
                        scope.pendingParentRollupPages.remove(pageCoord);
                    }
                    if (onComplete != null) {
                        onComplete.run();
                    }
                }
            }
        });
        if (!submitted) {
            scope.asyncEncodePagesInFlight.remove(pageCoord);
            if (!scope.backpressureReflushPages.contains(pageCoord)) {
                scope.pendingParentRollupPages.remove(pageCoord);
            }
        }
        return submitted;
    }

    private boolean runParallelEncodeAndSubmitAppend(
            VclodRegionScopeState scope,
            int pageX,
            int pageZ,
            long pageCoord,
            List<RegionRamState> siblings,
            Runnable onComplete) {
        if (closing.get()) {
            return false;
        }
        List<RegionRamState> activeSiblings = new ArrayList<>(siblings.size());
        long[] activeVersions = new long[siblings.size()];
        int[] combinedDirtyMaskBox = {0};
        List<VclodCodec.RegionEntry> combinedSnapshot = new ArrayList<>();
        withOrderedIoMonitors(siblings, 0, () -> {
            for (RegionRamState reg : siblings) {
                synchronized (reg.stateLock) {
                    if (!reg.dirty) {
                        scope.dirtyRegionKeys.remove(reg.regionKey);
                        scope.backpressureQueuedRegionKeys.remove(reg.regionKey);
                        continue;
                    }
                    activeVersions[activeSiblings.size()] = reg.writeVersion;
                    activeSiblings.add(reg);
                    combinedDirtyMaskBox[0] |= reg.dirtyLodMask;
                    combinedSnapshot.addAll(reg.byKey.values());
                }
            }
            return activeSiblings.size();
        });
        if (activeSiblings.isEmpty()) {
            return false;
        }
        if (combinedSnapshot.isEmpty()) {
            for (int i = 0; i < activeSiblings.size(); i++) {
                markFlushedIfVersionMatches(scope, activeSiblings.get(i), activeVersions[i]);
            }
            return false;
        }
        combinedSnapshot.sort(DETERMINISTIC_ENTRY_ORDER);

        VclodPyramidDiskStore store = storeProvider.ensureStore(scope, false);
        if (store == null || closing.get()) {
            return false;
        }
        List<VclodPyramidDiskStore.PreEncodedPage> preEncoded = preEncodeGroupedEntries(
                scope, store, pageX, pageZ, combinedDirtyMaskBox[0], combinedSnapshot);
        if (closing.get()) {
            return false;
        }
        return ioWorker.submitFlush(() -> {
            try {
                commitPreEncodedPageOnWriter(
                        scope, store, pageX, pageZ, activeSiblings, activeVersions, preEncoded);
            } finally {
                scope.asyncEncodePagesInFlight.remove(pageCoord);
                if (onComplete != null) {
                    onComplete.run();
                }
            }
        });
    }

    private List<VclodPyramidDiskStore.PreEncodedPage> preEncodeGroupedEntries(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            int pageX,
            int pageZ,
            int snapshotDirtyMask,
            List<VclodCodec.RegionEntry> snapshot) {
        List<VclodV5Codec.PageNodeEntry>[] byLod = partitionSnapshotByLod(snapshot);
        boolean flushedLod1 = (snapshotDirtyMask & (1 << 1)) != 0
                && byLod[1] != null && !byLod[1].isEmpty();
        if (flushedLod1) {
            List<VclodV5Codec.PageNodeEntry> mergedLod1 =
                    mergeWithExistingOnDiskPage(store, scope, 1, pageX, pageZ, byLod[1]);
            return store.preEncodeLod1AndRollupParents(pageX, pageZ, mergedLod1, scope.keyLookup, closing::get);
        }
        List<VclodPyramidDiskStore.PreEncodedPage> out = new ArrayList<>(3);
        for (int lod = 2; lod <= 4; lod++) {
            if ((snapshotDirtyMask & (1 << lod)) == 0 || byLod[lod] == null || byLod[lod].isEmpty()) {
                continue;
            }
            List<VclodV5Codec.PageNodeEntry> merged =
                    mergeWithExistingOnDiskPage(store, scope, lod, pageX, pageZ, byLod[lod]);
            VclodPyramidDiskStore.PreEncodedPage encoded =
                    store.preEncodePage(lod, pageX, pageZ, merged, scope.keyLookup);
            if (encoded != null) {
                out.add(encoded);
            }
        }
        return out;
    }

    private void commitPreEncodedPageOnWriter(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            int pageX,
            int pageZ,
            List<RegionRamState> activeSiblings,
            long[] activeVersions,
            List<VclodPyramidDiskStore.PreEncodedPage> preEncoded) {
        if (closing.get() || scope.pyramidStore != store) {
            return;
        }
        long writesBefore = store.totalPagesWritten();
        long skippedBefore = store.totalPagesSkippedUnchanged();
        long bytesBefore = store.totalBytesWritten();
        try {
            for (VclodPyramidDiskStore.PreEncodedPage page : preEncoded) {
                if (closing.get()) {
                    return;
                }
                store.appendPreEncodedPage(
                        page.lodLevel(), page.pageX(), page.pageZ(), page.v5HeaderAndCompressedPayload());
            }
        } catch (IOException ex) {
            if (ex instanceof ClosedByInterruptException) {
                Thread.currentThread().interrupt();
            }
            LOGGER.warn("VoxelC failed to commit pre-encoded pyramid_v5 page ({}, {}): {}",
                    pageX, pageZ, ex.getMessage());
            return;
        }
        boolean clearPendingRollup = !closing.get();
        recordPageFlushMetadata(scope, store, pageX, pageZ, activeSiblings, activeVersions,
                store.totalPagesWritten() - writesBefore,
                store.totalPagesSkippedUnchanged() - skippedBefore,
                store.totalBytesWritten() - bytesBefore,
                clearPendingRollup);
        trimCallback.trimClean(scope, null);
    }

    @SuppressWarnings("unchecked")
    private static List<VclodV5Codec.PageNodeEntry>[] partitionSnapshotByLod(List<VclodCodec.RegionEntry> snapshot) {
        List<VclodV5Codec.PageNodeEntry>[] byLod = new List[5];
        for (VclodCodec.RegionEntry e : snapshot) {
            int lod = Math.clamp(e.lodLevel() & 0xFF, 1, 4);
            if (byLod[lod] == null) {
                byLod[lod] = new ArrayList<>();
            }
            int sx = VclodCodec.unpackV4X(e.sectionKey());
            int sy = VclodCodec.unpackV4Y(e.sectionKey());
            int sz = VclodCodec.unpackV4Z(e.sectionKey());
            long nk = PackedNodeKey.fromSection(0, sx, sy, sz);
            byLod[lod].add(new VclodV5Codec.PageNodeEntry(
                    nk, (byte) lod, (byte) 0, e.uniformLight(), e.visibilityMask(),
                    (short) (sy << 4), (short) ((sy << 4) + 15),
                    e.packedVoxelQuads(), e.macroCards16(), e.biomePalette()));
        }
        return byLod;
    }

    int flushDueRegionsInternal(
            VclodRegionScopeState scope,
            long nowNanos,
            int maxPages,
            boolean yieldToLoads,
            long asyncPartialQuietSettleNanos) {
        if (scope.dirtyRegionKeys.isEmpty()) {
            return 0;
        }
        Map<Long, List<RegionRamState>> byPage = groupDirtyRegionsByPage(scope);
        int flushedRegions = 0;
        int flushedPages = 0;
        for (Map.Entry<Long, List<RegionRamState>> e : byPage.entrySet()) {
            if (flushedPages >= maxPages || closing.get() || Thread.currentThread().isInterrupted()) {
                break;
            }
            int pageX = VclodRegionDiskCache.unpackRegionX(e.getKey());
            int pageZ = VclodRegionDiskCache.unpackRegionZ(e.getKey());
            List<RegionRamState> siblings = e.getValue();
            if (!isPageGroupDue(scope, pageX, pageZ, siblings, nowNanos, asyncPartialQuietSettleNanos)) {
                continue;
            }
            int count = flushPageGroupToPyramid(scope, pageX, pageZ, siblings, false, false);
            if (count > 0) {
                flushedRegions += count;
                flushedPages++;
            }
        }
        return flushedRegions;
    }

    int flushScopeAll(VclodRegionScopeState scope, boolean allowWhileClosing) {
        if (scope.dirtyRegionKeys.isEmpty()) {
            return 0;
        }
        Map<Long, List<RegionRamState>> byPage = groupDirtyRegionsByPage(scope);
        int flushed = 0;
        for (Map.Entry<Long, List<RegionRamState>> e : byPage.entrySet()) {
            if ((!allowWhileClosing && closing.get()) || Thread.currentThread().isInterrupted()) {
                break;
            }
            int pageX = VclodRegionDiskCache.unpackRegionX(e.getKey());
            int pageZ = VclodRegionDiskCache.unpackRegionZ(e.getKey());
            int count = flushPageGroupToPyramid(scope, pageX, pageZ, e.getValue(), allowWhileClosing, false, false);
            if (count > 0) {
                flushed += count;
            }
        }
        if (!allowWhileClosing && flushed > 0) {
            tryCompactStoreOnIoThread(scope.pyramidStore);
        }
        return flushed;
    }

    int flushPageGroupToPyramid(
            VclodRegionScopeState scope, int pageX, int pageZ,
            List<RegionRamState> siblings, boolean allowWhileClosing, boolean lod1OnlyExitMode) {
        return flushPageGroupToPyramid(scope, pageX, pageZ, siblings, allowWhileClosing, lod1OnlyExitMode, false);
    }

    int flushPageGroupToPyramid(
            VclodRegionScopeState scope, int pageX, int pageZ,
            List<RegionRamState> siblings, boolean allowWhileClosing, boolean lod1OnlyExitMode,
            boolean yieldRollupToLoads) {
        if (siblings == null || siblings.isEmpty()) {
            return 0;
        }
        return withOrderedIoMonitors(siblings, 0,
                () -> flushPageGroupLocked(
                        scope, pageX, pageZ, siblings, allowWhileClosing, lod1OnlyExitMode, yieldRollupToLoads));
    }

    private boolean isPageQuiescentOutsideRdPlus2(int pageX, int pageZ) {
        int liveRd = this.liveRenderDistanceChunks;
        if (liveRd < 0) {
            return false;
        }
        int camCx = this.camChunkX;
        int camCz = this.camChunkZ;
        int minCx = pageX << 4;
        int maxCx = minCx + VclodV5Codec.PAGE_SIZE_CHUNKS - 1;
        int minCz = pageZ << 4;
        int maxCz = minCz + VclodV5Codec.PAGE_SIZE_CHUNKS - 1;
        int dx = camCx < minCx ? (minCx - camCx) : (camCx > maxCx ? (camCx - maxCx) : 0);
        int dz = camCz < minCz ? (minCz - camCz) : (camCz > maxCz ? (camCz - maxCz) : 0);
        return Math.max(dx, dz) > (liveRd + 2);
    }

    private boolean isPageGroupDue(
            VclodRegionScopeState scope,
            int pageX,
            int pageZ,
            List<RegionRamState> siblings,
            long nowNanos,
            long asyncPartialQuietSettleNanos) {
        boolean anyPreExisting = false;
        long maxPrevDiskBytes = 0L;
        long totalDirtyBytes = 0L;
        long earliestDirtyNanos = Long.MAX_VALUE;
        long latestDirtyNanos = Long.MIN_VALUE;
        for (RegionRamState reg : siblings) {
            if (reg.hasPreExistingDiskData) {
                anyPreExisting = true;
                maxPrevDiskBytes = Math.max(maxPrevDiskBytes, reg.lastFlushedDiskBytes);
            }
            synchronized (reg.stateLock) {
                totalDirtyBytes += reg.estimatedDirtyBytes;
                earliestDirtyNanos = Math.min(earliestDirtyNanos, reg.firstDirtyNanos);
                latestDirtyNanos = Math.max(latestDirtyNanos, reg.lastDirtyNanos);
            }
        }
        long minWarmDirty = WARM_QUIESCENT_MIN_DIRTY_BYTES;
        if (anyPreExisting) {
            if (maxPrevDiskBytes <= 0L) {
                VclodPyramidDiskStore store = scope.pyramidStore;
                if (store != null) {
                    maxPrevDiskBytes = Math.max(
                            store.pageCompressedBytes(1, pageX, pageZ),
                            store.pageCompressedBytes(2, pageX, pageZ));
                    for (RegionRamState reg : siblings) {
                        if (reg.hasPreExistingDiskData) {
                            reg.lastFlushedDiskBytes = maxPrevDiskBytes;
                        }
                    }
                }
            }
            minWarmDirty = Math.max(WARM_QUIESCENT_MIN_DIRTY_BYTES, maxPrevDiskBytes);
        }
        boolean partialSettled = asyncPartialQuietSettleNanos <= 0L
                || siblings.size() >= 4
                || latestDirtyNanos == Long.MIN_VALUE
                || (nowNanos - latestDirtyNanos) >= asyncPartialQuietSettleNanos;
        boolean quiescentOutsideRd = isPageQuiescentOutsideRdPlus2(pageX, pageZ)
                && partialSettled
                && (!anyPreExisting || totalDirtyBytes >= minWarmDirty);
        boolean ageDue = earliestDirtyNanos != Long.MAX_VALUE && (nowNanos - earliestDirtyNanos) >= flushAgeNanos;
        boolean sizeDue = liveRenderDistanceChunks < 0 && totalDirtyBytes >= flushThresholdBytes;
        return quiescentOutsideRd || ageDue || sizeDue;
    }

    private int withOrderedIoMonitors(List<RegionRamState> siblings, int idx, IntSupplier body) {
        if (idx >= siblings.size()) {
            return body.getAsInt();
        }
        synchronized (siblings.get(idx).ioMonitor) {
            return withOrderedIoMonitors(siblings, idx + 1, body);
        }
    }

    private int flushPageGroupLocked(
            VclodRegionScopeState scope, int pageX, int pageZ,
            List<RegionRamState> siblings, boolean allowWhileClosing, boolean lod1OnlyExitMode,
            boolean yieldRollupToLoads) {
        List<RegionRamState> activeSiblings = new ArrayList<>(siblings.size());
        long[] activeVersions = new long[siblings.size()];
        int combinedDirtyMask = 0;
        List<VclodCodec.RegionEntry> combinedSnapshot = new ArrayList<>();
        for (RegionRamState reg : siblings) {
            synchronized (reg.stateLock) {
                if (!reg.dirty) {
                    scope.dirtyRegionKeys.remove(reg.regionKey);
                    continue;
                }
                activeVersions[activeSiblings.size()] = reg.writeVersion;
                activeSiblings.add(reg);
                combinedDirtyMask |= reg.dirtyLodMask;
                combinedSnapshot.addAll(reg.byKey.values());
            }
        }
        if (activeSiblings.isEmpty()) {
            return 0;
        }
        if (combinedSnapshot.isEmpty()) {
            for (int i = 0; i < activeSiblings.size(); i++) {
                markFlushedIfVersionMatches(scope, activeSiblings.get(i), activeVersions[i]);
            }
            return activeSiblings.size();
        }
        combinedSnapshot.sort(DETERMINISTIC_ENTRY_ORDER);

        VclodPyramidDiskStore store = storeProvider.ensureStore(scope, allowWhileClosing);
        if (store == null) {
            return 0;
        }
        long writesBefore = store.totalPagesWritten();
        long skippedBefore = store.totalPagesSkippedUnchanged();
        long bytesBefore = store.totalBytesWritten();
        if (!writeGroupedEntriesToPyramidStore(
                scope, store, pageX, pageZ, combinedDirtyMask, combinedSnapshot, lod1OnlyExitMode)) {
            return 0;
        }
        boolean clearPendingRollup = !lod1OnlyExitMode && !closing.get();
        recordPageFlushMetadata(scope, store, pageX, pageZ, activeSiblings, activeVersions,
                store.totalPagesWritten() - writesBefore,
                store.totalPagesSkippedUnchanged() - skippedBefore,
                store.totalBytesWritten() - bytesBefore,
                clearPendingRollup);
        if (!allowWhileClosing) {
            trimCallback.trimClean(scope, null);
        }
        return activeSiblings.size();
    }

    private boolean writeGroupedEntriesToPyramidStore(
            VclodRegionScopeState scope, VclodPyramidDiskStore store, int pageX, int pageZ,
            int snapshotDirtyMask, List<VclodCodec.RegionEntry> snapshot, boolean lod1OnlyExitMode) {
        List<VclodV5Codec.PageNodeEntry>[] byLod = partitionSnapshotByLod(snapshot);
        try {
            boolean flushedLod1 = (snapshotDirtyMask & (1 << 1)) != 0
                    && byLod[1] != null && !byLod[1].isEmpty();
            if (flushedLod1) {
                long pageCoord = VclodRegionDiskCache.packRegionKey(pageX, pageZ);
                scope.pendingParentRollupPages.add(pageCoord);
                List<VclodV5Codec.PageNodeEntry> mergedLod1 =
                        mergeWithExistingOnDiskPage(store, scope, 1, pageX, pageZ, byLod[1]);
                if (lod1OnlyExitMode) {
                    store.writeLod1OnlyUnbounded(pageX, pageZ, mergedLod1, scope.keyLookup);
                } else {
                    // Readers run lock-free on dedicated decoder threads; never abort parent rollup
                    // mid-page on normal flight loads (eliminates stale LOD 2..4 vs fresh LOD 1 holes).
                    store.seedLod1PageAndRollupParentsUnbounded(
                            pageX, pageZ, mergedLod1, scope.keyLookup, closing::get);
                }
            } else {
                for (int lod = 2; lod <= 4; lod++) {
                    if ((snapshotDirtyMask & (1 << lod)) == 0
                            || byLod[lod] == null || byLod[lod].isEmpty()) {
                        continue;
                    }
                    List<VclodV5Codec.PageNodeEntry> merged =
                            mergeWithExistingOnDiskPage(store, scope, lod, pageX, pageZ, byLod[lod]);
                    store.writePageUnbounded(lod, pageX, pageZ, merged, scope.keyLookup);
                }
            }
            return true;
        } catch (IOException ex) {
            if (ex instanceof ClosedByInterruptException) {
                Thread.currentThread().interrupt();
            }
            LOGGER.warn("VoxelC failed to flush pyramid_v5 page ({}, {}): {}", pageX, pageZ, ex.getMessage());
            return false;
        }
    }

    private List<VclodV5Codec.PageNodeEntry> mergeWithExistingOnDiskPage(
            VclodPyramidDiskStore store, VclodRegionScopeState scope,
            int lodLevel, int pageX, int pageZ, List<VclodV5Codec.PageNodeEntry> deltaNodes) {
        if (!store.hasPage(lodLevel, pageX, pageZ)) {
            List<VclodV5Codec.PageNodeEntry> sorted = new ArrayList<>(deltaNodes);
            sorted.sort(Comparator.comparingLong(VclodV5Codec.PageNodeEntry::nodeKey));
            return sorted;
        }
        Map<Long, VclodV5Codec.PageNodeEntry> merged = pageDecoder.readExistingPageNodesMap(
                store, scope, lodLevel, pageX, pageZ, Math.max(64, deltaNodes.size() * 2));
        for (VclodV5Codec.PageNodeEntry delta : deltaNodes) {
            merged.put(delta.nodeKey(), delta);
        }
        List<VclodV5Codec.PageNodeEntry> sorted = new ArrayList<>(merged.values());
        sorted.sort(Comparator.comparingLong(VclodV5Codec.PageNodeEntry::nodeKey));
        return sorted;
    }

    private void recordPageFlushMetadata(
            VclodRegionScopeState scope, VclodPyramidDiskStore store, int pageX, int pageZ,
            List<RegionRamState> activeSiblings, long[] activeVersions,
            long writesDelta, long skippedDelta, long bytesDelta, boolean clearPendingRollup) {
        long pageCoord = VclodRegionDiskCache.packRegionKey(pageX, pageZ);
        if (writesDelta > 0L) {
            totalDiskWrites.incrementAndGet();
            totalBytesWritten.addAndGet(bytesDelta);
            scope.knownPyramidPageCoords.add(pageCoord);
            for (int lod = 1; lod <= 4; lod++) {
                long pk = VclodV5Codec.packPageKey(lod, pageX, pageZ);
                if (store.hasPage(lod, pageX, pageZ)) {
                    scope.knownPageKeys.add(pk);
                }
                if (lod >= 2) {
                    scope.superNodePages.remove(pk);
                }
            }
            pyramidDataGeneration.incrementAndGet();
            eventQueue.recordPyramidPageUpdated(pageCoord);
        } else if (skippedDelta > 0L) {
            skippedUnchangedWrites.incrementAndGet();
        }
        if (clearPendingRollup && !scope.backpressureReflushPages.contains(pageCoord)) {
            scope.pendingParentRollupPages.remove(pageCoord);
        }
        for (int i = 0; i < activeSiblings.size(); i++) {
            RegionRamState reg = activeSiblings.get(i);
            if (writesDelta > 0L) {
                reg.lastFlushedDiskBytes = Math.max(reg.lastFlushedDiskBytes, bytesDelta);
            }
            reg.hasPreExistingDiskData = true;
            scope.knownPersistedRegionKeys.add(reg.regionKey);
            scope.knownRegionKeys.add(reg.regionKey);
            markFlushedIfVersionMatches(scope, reg, activeVersions[i]);
        }
    }

    private static void markFlushedIfVersionMatches(VclodRegionScopeState scope, RegionRamState reg, long snapshotVer) {
        synchronized (reg.stateLock) {
            if (reg.writeVersion == snapshotVer) {
                reg.dirty = false;
                reg.dirtyLodMask = 0;
                reg.estimatedDirtyBytes = 0;
                scope.dirtyRegionKeys.remove(reg.regionKey);
                scope.backpressureQueuedRegionKeys.remove(reg.regionKey);
            }
        }
    }
}
