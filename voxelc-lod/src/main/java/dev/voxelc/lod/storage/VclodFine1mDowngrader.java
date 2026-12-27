package dev.voxelc.lod.storage;

import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;

/**
 * Cohesive {@code 1 m} ({@code fine1m}) write-gate, mount recovery, and in-place {@code 1 m -> 2 m}
 * LRU downgrade helper extracted from {@link VclodPyramidDiskStore} ({@code Track L-4 / Carbon
 * §3.2}).
 *
 * <p>When {@link VclodStatic1mDiskLru} evicts an {@code 8×8}-chunk {@code LOD 1} quadrant over the
 * configured {@code 1 m} disk budget, this downgrader reads &amp; decodes the quadrant record while
 * losslessly capturing its original {@link VclodCodec.MaterialKey} palette, folds ONLY entries
 * where {@code node.fine1m() == true} via {@link VclodV5Codec#foldSingleFine1mPageNodeTo2m},
 * preserves all remaining {@code 2 m} terrain nodes and beacons untouched, and atomically appends a
 * pure-{@code 2 m} ({@code containsFine1m = false}) replacement record. Only if CRC/decode fails
 * does it remove the corrupt directory entry and notify {@code onQuadrantEvicted} so upper-layer
 * {@code PyramidPageRecord} quadrant masks stay 100% consistent (zero split-brain, zero collateral
 * 63-chunk wipes).
 */
final class VclodFine1mDowngrader {

    private static final int RECORD_PREFIX_BYTES = VclodV5SegmentFormat.RECORD_PREFIX_BYTES;

    record GateResult(List<VclodV5Codec.PageNodeEntry> nodes, boolean hasFine1m) {}

    private VclodFine1mDowngrader() {}

    /** Enforces the {@code fine1m} write gate when budget is zero or disabled. */
    static GateResult applyFine1mWriteGate(
            int lodLevel,
            List<VclodV5Codec.PageNodeEntry> nodes,
            long fine1mBudgetBytes,
            long fine1mBytesWritten) {
        if (lodLevel != 1 || nodes == null || nodes.isEmpty()) {
            return new GateResult(nodes, false);
        }
        boolean anyFine = false;
        for (int i = 0; i < nodes.size(); i++) {
            if (nodes.get(i).fine1m()) {
                anyFine = true;
                break;
            }
        }
        if (!anyFine) {
            return new GateResult(nodes, false);
        }
        if (fine1mBudgetBytes > 0L
                && (fine1mBudgetBytes >= 512L || fine1mBytesWritten < fine1mBudgetBytes)) {
            return new GateResult(nodes, true);
        }
        List<VclodV5Codec.PageNodeEntry> downgraded = new ArrayList<>(nodes.size());
        for (int i = 0; i < nodes.size(); i++) {
            VclodV5Codec.PageNodeEntry n = nodes.get(i);
            downgraded.add(n.fine1m() ? VclodV5Codec.foldSingleFine1mPageNodeTo2m(n) : n);
        }
        return new GateResult(downgraded, false);
    }

    /**
     * Drains overflow victims from {@code static1mLru} (excluding {@code keepPageKey}) and folds
     * each victim quadrant in-place to pure {@code 2 m} {@code LOD 1} (preserving all non-{@code
     * fine1m} chunks).
     */
    static void evictOverflow1mVictimsLocked(
            VclodPyramidDiskStore store,
            VclodStatic1mDiskLru static1mLru,
            long keepPageKey,
            LongConsumer onQuadrantEvicted,
            boolean flushStateImmediately) {
        long[] victims = static1mLru.drainVictimsOverCap(keepPageKey);
        if (victims.length == 0) {
            return;
        }
        for (long victimKey : victims) {
            downgradeOrEvictVictimLocked(store, victimKey, onQuadrantEvicted);
        }
        int wmSeg = store.currentWatermarkSegmentIdLocked();
        long wmCursor = store.currentWatermarkWriteCursorLocked();
        if (flushStateImmediately) {
            static1mLru.saveState(store.storeDir(), wmSeg, wmCursor);
        } else {
            static1mLru.saveStateIfBatchDue(store.storeDir(), wmSeg, wmCursor);
        }
    }

    /**
     * Restores {@link VclodStatic1mDiskLru} entries during segment mount, using the v2 clean-append
     * watermark to skip redundant mmap/LZ4 probing across pure-{@code 2 m} quadrants ({@code 0}
     * read-amp on clean reopen) while still probing crash-appended records and folding overflow
     * victims cleanly.
     */
    static void restoreMounted1mDiskLruLocked(
            VclodPyramidDiskStore store,
            VclodStatic1mDiskLru static1mLru,
            Map<Long, long[]> lruHint,
            VclodStatic1mDiskLru.LoadedHint hint,
            boolean recoveredTornTail,
            LongConsumer onQuadrantEvicted) {
        boolean trustWatermark = hint.valid() && hint.hasWatermark() && !recoveredTornTail;
        boolean stateUpgradedOrRepaired =
                !trustWatermark && store.currentWatermarkSegmentIdLocked() >= 0;
        long[] allKeys = store.knownPageKeysSnapshot();
        for (long pageKey : allKeys) {
            if (VclodV5Codec.unpackLodLevel(pageKey) != 1) {
                continue;
            }
            VclodPyramidDiskStore.PageLocation loc = store.getLocationLocked(pageKey);
            if (loc == null) {
                continue;
            }
            long[] saved = lruHint.get(pageKey);
            if (saved != null) {
                static1mLru.restoreEntry(
                        pageKey,
                        VclodV5SegmentFormat.totalRecordBytes(loc.compressedLen()),
                        saved[1]);
                continue;
            }
            if (trustWatermark && isBeforeWatermark(loc, hint)) {
                // Record existed at clean v2 state save and was absent from 1m LRU -> guaranteed
                // pure 2m.
                continue;
            }
            if (probeLocationHasFine1mLocked(store, loc)) {
                if (hint.valid() && !hint.hasWatermark() && !recoveredTornTail) {
                    // Legacy v1 state: previously evicted from 1m LRU prior to clean save -> fold
                    // in-place to 2m.
                    downgradeOrEvictVictimLocked(store, pageKey, onQuadrantEvicted);
                } else {
                    static1mLru.restoreEntry(
                            pageKey,
                            VclodV5SegmentFormat.totalRecordBytes(loc.compressedLen()),
                            0L);
                    static1mLru.markDirty();
                }
                stateUpgradedOrRepaired = true;
            } else if (trustWatermark) {
                // Crash-appended pure-2m record newer than watermark: advance saved watermark once.
                stateUpgradedOrRepaired = true;
            }
        }
        evictOverflow1mVictimsLocked(store, static1mLru, -1L, onQuadrantEvicted, true);
        if (stateUpgradedOrRepaired) {
            static1mLru.saveState(
                    store.storeDir(),
                    store.currentWatermarkSegmentIdLocked(),
                    store.currentWatermarkWriteCursorLocked());
        }
    }

    private static boolean isBeforeWatermark(
            VclodPyramidDiskStore.PageLocation loc, VclodStatic1mDiskLru.LoadedHint hint) {
        VclodPyramidDiskStore.MappedSegment seg = loc.segment();
        if (seg == null) {
            return false;
        }
        if (seg.segmentId != hint.watermarkSegmentId()) {
            return seg.segmentId < hint.watermarkSegmentId();
        }
        return loc.recordOffset() < hint.watermarkWriteCursor();
    }

    /**
     * Decodes {@code victimKey}, folds only {@code fine1m} nodes to {@code 2 m} while keeping all
     * other {@code 2 m} terrain nodes &amp; beacons intact, and appends the pure-{@code 2 m}
     * record. Falls back to directory removal + {@code onQuadrantEvicted} ONLY when CRC/decode
     * fails.
     */
    static void downgradeOrEvictVictimLocked(
            VclodPyramidDiskStore store, long victimKey, LongConsumer onQuadrantEvicted) {
        VclodPyramidDiskStore.PageLocation victimLoc = store.getLocationLocked(victimKey);
        if (victimLoc == null) {
            return;
        }
        VclodPyramidDiskStore.MappedSegment seg = victimLoc.segment();
        if (seg == null || !seg.arena.scope().isAlive()) {
            evictCorruptVictimLocked(store, victimKey, victimLoc, onQuadrantEvicted);
            return;
        }
        try {
            int hdrOff = (int) (victimLoc.recordOffset() + RECORD_PREFIX_BYTES);
            VclodV5Codec.OffHeapPageDecodeScratch decodedScratch =
                    store.ensureDecodedOffHeapScratchLocked();
            VclodV5Codec.MutablePageHeader header = decodedScratch.reusableHeader();
            VclodV5Codec.parseAndValidateHeaderInto(
                    seg.wholeView,
                    hdrOff,
                    store.expectedGeometryEpoch(),
                    store.expectedOpticalPolicyHash(),
                    header);
            if (!header.isUsable() || header.rawLen() <= 0) {
                evictCorruptVictimLocked(store, victimKey, victimLoc, onQuadrantEvicted);
                return;
            }
            ByteBuffer decomp =
                    store.decompressRawLocked(
                            seg.wholeView,
                            hdrOff + VclodV5Codec.HEADER_BYTES,
                            victimLoc.compressedLen(),
                            header.rawLen());
            if (decomp == null) {
                evictCorruptVictimLocked(store, victimKey, victimLoc, onQuadrantEvicted);
                return;
            }
            int actualCrc =
                    VclodV5Codec.computeCrc32(
                            decomp, 0, header.rawLen(), decodedScratch.reusableCrc32());
            if (actualCrc != header.crc32()) {
                evictCorruptVictimLocked(store, victimKey, victimLoc, onQuadrantEvicted);
                return;
            }
            List<VclodCodec.MaterialKey> capturedKeys = new ArrayList<>(64);
            capturedKeys.add(VclodCodec.MaterialKey.SENTINEL);
            VclodCodec.MaterialIdResolver captureResolver =
                    key -> {
                        int id = capturedKeys.size();
                        capturedKeys.add(key);
                        return id;
                    };
            VclodV5Codec.DecodedPage decoded =
                    VclodV5Codec.decodeRawPage(
                            decomp, 0, header.rawLen(), header.entryCount(), captureResolver);
            List<VclodV5Codec.PageNodeEntry> srcNodes = decoded.nodes();
            List<VclodV5Codec.PageNodeEntry> downgraded = new ArrayList<>(srcNodes.size());
            for (int i = 0; i < srcNodes.size(); i++) {
                VclodV5Codec.PageNodeEntry node = srcNodes.get(i);
                downgraded.add(
                        node.fine1m() ? VclodV5Codec.foldSingleFine1mPageNodeTo2m(node) : node);
            }
            VclodCodec.MaterialKeyLookup replayLookup =
                    matId ->
                            (matId > 0 && matId < capturedKeys.size())
                                    ? capturedKeys.get(matId)
                                    : VclodCodec.MaterialKey.SENTINEL;
            store.appendDowngraded2mPageLocked(
                    victimKey,
                    downgraded,
                    decoded.beacons(),
                    replayLookup,
                    header.geometryEpoch(),
                    header.opticalPolicyHash());
        } catch (IllegalArgumentException | IOException _) {
            evictCorruptVictimLocked(store, victimKey, victimLoc, onQuadrantEvicted);
        }
    }

    private static void evictCorruptVictimLocked(
            VclodPyramidDiskStore store,
            long victimKey,
            VclodPyramidDiskStore.PageLocation victimLoc,
            LongConsumer onQuadrantEvicted) {
        if (store.indexRemoveIfMatchLocked(victimKey, victimLoc) && onQuadrantEvicted != null) {
            onQuadrantEvicted.accept(victimKey);
        }
    }

    private static boolean probeLocationHasFine1mLocked(
            VclodPyramidDiskStore store, VclodPyramidDiskStore.PageLocation loc) {
        store.recordMountFine1mProbeLocked();
        VclodPyramidDiskStore.MappedSegment seg = loc.segment();
        if (seg == null || !seg.arena.scope().isAlive()) {
            return false;
        }
        int hdrOff = (int) (loc.recordOffset() + RECORD_PREFIX_BYTES);
        VclodV5Codec.OffHeapPageDecodeScratch decoded = store.ensureDecodedOffHeapScratchLocked();
        VclodV5Codec.MutablePageHeader header = decoded.reusableHeader();
        VclodV5Codec.parseAndValidateHeaderInto(
                seg.wholeView,
                hdrOff,
                store.expectedGeometryEpoch(),
                store.expectedOpticalPolicyHash(),
                header);
        if (!header.isUsable() || header.rawLen() <= 0) {
            return false;
        }
        ByteBuffer decomp =
                store.decompressRawLocked(
                        seg.wholeView,
                        hdrOff + VclodV5Codec.HEADER_BYTES,
                        loc.compressedLen(),
                        header.rawLen());
        if (decomp == null) {
            return false;
        }
        int actualCrc =
                VclodV5Codec.computeCrc32(decomp, 0, header.rawLen(), decoded.reusableCrc32());
        if (actualCrc != header.crc32()) {
            return false;
        }
        try {
            VclodV5Codec.decodeRawPageIntoOffHeap(
                    decomp,
                    0,
                    header.rawLen(),
                    header.entryCount(),
                    VclodCodec.IDENTITY_ID_RESOLVER,
                    null,
                    decoded,
                    false);
        } catch (IllegalArgumentException _) {
            return false;
        }
        int count = decoded.decodedEntryCount();
        for (int i = 0; i < count; i++) {
            if (decoded.entryFine1m(i)) {
                return true;
            }
        }
        return false;
    }
}
