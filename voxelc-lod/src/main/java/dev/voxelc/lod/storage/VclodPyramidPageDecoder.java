package dev.voxelc.lod.storage;

import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.PyramidPageRecord.QuadrantData;
import dev.voxelc.lod.PyramidPageRecord.SectionLodKey;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodPaletteIntegrityGuard;
import dev.voxelc.lod.VclodQuadrantFraming;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free concurrent decoder for {@code pyramid_v5} pages into {@link PyramidPageRecord} and
 * {@link VclodSuperNodePageCache}, backed by per-thread off-heap {@link
 * VclodPyramidDiskStore.ReaderScratch}.
 *
 * <p>Decodes {@code 128 m} {@code (1, rx, rz)} {@code LOD 1} quadrants independently without
 * sibling write amplification, and slices {@code 256 m} {@code LOD 2..4} super-node pages
 * atomically.
 */
final class VclodPyramidPageDecoder {

    @FunctionalInterface
    interface StoreProvider {
        VclodPyramidDiskStore ensureStore(VclodRegionScopeState scope, boolean allowWhileClosing);
    }

    private static final class SlicedSectionAcc {
        int[] words = new int[32];
        int size;
        final byte uniLight;
        final short visMask;

        SlicedSectionAcc(byte uniLight, short visMask) {
            this.uniLight = uniLight;
            this.visMask = visMask;
        }

        void addQuad(int w0, int w1) {
            if (size + 2 > words.length) {
                words = Arrays.copyOf(words, words.length << 1);
            }
            words[size++] = w0;
            words[size++] = w1;
        }

        int[] toTrimmedArray() {
            return size == words.length ? words : Arrays.copyOf(words, size);
        }
    }

    private final ThreadLocal<VclodPyramidDiskStore.ReaderScratch> readerScratch =
            ThreadLocal.withInitial(VclodPyramidDiskStore.ReaderScratch::new);
    private final AtomicBoolean closing;
    private final AtomicLong pyramidDataGeneration;
    private final AtomicLong ramLoadGeneration;
    private final AtomicLong lod1PageDecodeCount = new AtomicLong();
    private final VclodEventQueue eventQueue;
    private final StoreProvider storeProvider;

    VclodPyramidPageDecoder(
            AtomicBoolean closing,
            AtomicLong pyramidDataGeneration,
            AtomicLong ramLoadGeneration,
            VclodEventQueue eventQueue,
            StoreProvider storeProvider) {
        this.closing = closing;
        this.pyramidDataGeneration = pyramidDataGeneration;
        this.ramLoadGeneration = ramLoadGeneration;
        this.eventQueue = eventQueue;
        this.storeProvider = storeProvider;
    }

    long lod1PageDecodeCount() {
        return lod1PageDecodeCount.get();
    }

    /**
     * Registers every indexed page from {@code store} into {@code scope} and refreshes warm pages
     * if requested.
     */
    void registerPyramidStoreRegions(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            boolean mergeIntoLoadedRegions) {
        long[] pageKeys = store.knownPageKeysSnapshot();
        if (pageKeys.length == 0) {
            return;
        }
        boolean anyChanged = false;
        Map<Long, PyramidPageRecord> dirtyReloads =
                mergeIntoLoadedRegions ? new LinkedHashMap<>() : null;
        for (long pk : pageKeys) {
            int lod = VclodV5Codec.unpackLodLevel(pk);
            int ux = VclodV5Codec.unpackPageX(pk);
            int uz = VclodV5Codec.unpackPageZ(pk);
            int px = VclodQuadrantFraming.pageXFromUnitKey(pk);
            int pz = VclodQuadrantFraming.pageZFromUnitKey(pk);
            PyramidPageRecord page = scope.getOrCreatePage(px, pz);
            if (lod == 1) {
                int qIdx = PyramidPageRecord.quadrantIndex(ux, uz);
                if (!page.hasPersistedLod(1) || !page.hasPersistedQuadrant(qIdx)) {
                    anyChanged = true;
                }
                page.recordPersistedQuadrant(1, qIdx);
            } else {
                if (!page.hasPersistedLod(lod)) {
                    anyChanged = true;
                }
                page.recordPersistedLodBit(lod);
            }
            if (mergeIntoLoadedRegions) {
                if (lod >= 2) {
                    page.resetNonEmptyNyMask(lod);
                    VclodSuperNodePageCache.CachedSuperNodePage removed =
                            scope.superNodePages.remove(pk);
                    if (removed != null && removed.estimatedBytes() > 0L) {
                        long rb = removed.estimatedBytes();
                        scope.superNodeCacheBytes.updateAndGet(cur -> Math.max(0L, cur - rb));
                    }
                }
                if (page.lod1LoadedFromDisk || page.fullLoadedFromDisk) {
                    dirtyReloads.put(page.pageCoordKey, page);
                }
                eventQueue.recordPyramidPageUpdated(page.pageCoordKey);
            }
        }
        if (dirtyReloads != null && !dirtyReloads.isEmpty()) {
            for (PyramidPageRecord page : dirtyReloads.values()) {
                synchronized (page.ioMonitor) {
                    boolean wantFull = page.fullLoadedFromDisk;
                    page.lod1LoadedFromDisk = false;
                    page.fullLoadedFromDisk = false;
                    loadPageIntoRamLocked(scope, store, page, wantFull);
                }
            }
            anyChanged = true;
        }
        if (anyChanged || mergeIntoLoadedRegions) {
            pyramidDataGeneration.incrementAndGet();
        }
    }

    /**
     * Decodes, pre-packs, and caches canonical {@code LOD 2..4} super-node entries for {@code
     * (pageX, pageZ)}.
     */
    VclodSuperNodePageCache.CachedSuperNodePage loadSuperNodePage(
            VclodRegionScopeState scope,
            int lodLevel,
            int pageX,
            int pageZ,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            long uvEpoch,
            int camChunkX,
            int camChunkZ) {
        if (closing.get()
                || scope == null
                || !scope.isPaletteAdapterPermitted()
                || lodLevel < 2
                || lodLevel > 4) {
            return VclodSuperNodePageCache.CachedSuperNodePage.EMPTY;
        }
        VclodPyramidDiskStore store = resolveStore(scope);
        if (store == null) {
            return VclodSuperNodePageCache.CachedSuperNodePage.EMPTY;
        }
        VclodSuperNodePageCache.CachedSuperNodePage page =
                VclodSuperNodePageCache.loadPage(
                        scope,
                        store,
                        lodLevel,
                        pageX,
                        pageZ,
                        readerScratch.get(),
                        uvLookup,
                        uvEpoch,
                        camChunkX,
                        camChunkZ);
        if (page != null && page != VclodSuperNodePageCache.CachedSuperNodePage.EMPTY) {
            ramLoadGeneration.incrementAndGet();
        }
        eventQueue.recordSuperNodePageLoaded(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ));
        return page;
    }

    /**
     * Atomically refreshes an already-cached {@code LOD 2..4} super-node page in-place after disk
     * rollup.
     */
    void refreshSuperNodePageInPlaceIfCached(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            int lodLevel,
            int pageX,
            int pageZ) {
        if (closing.get() || scope == null || store == null) {
            return;
        }
        VclodSuperNodePageCache.reloadPageInPlaceIfCached(
                scope,
                store,
                lodLevel,
                pageX,
                pageZ,
                readerScratch.get(),
                scope.materialUvLookup,
                scope.materialUvEpoch);
    }

    /**
     * Reads an existing on-disk page into a map keyed by packed node key for RMW merging or parent
     * rollup.
     */
    Map<Long, VclodV5Codec.PageNodeEntry> readExistingPageNodesMap(
            VclodPyramidDiskStore store,
            VclodRegionScopeState scope,
            int lodLevel,
            int pageX,
            int pageZ,
            int initialCapacity) {
        Map<Long, VclodV5Codec.PageNodeEntry> out = new LinkedHashMap<>(initialCapacity);
        if (scope == null || !scope.isPaletteAdapterPermitted()) {
            return out;
        }
        VclodPyramidDiskStore.ReaderScratch scratch = readerScratch.get();
        if (store.loadPageConcurrent(lodLevel, pageX, pageZ, scope.idResolver, null, false, scratch)
                && scratch.outcome().hit()) {
            extractExistingPageNodesFromScratch(scratch.decoded(), out);
        }
        return out;
    }

    /** Atomically decodes an on-disk {@code 256 m} page once into {@link PyramidPageRecord}. */
    void loadPageIntoRam(
            VclodRegionScopeState scope, PyramidPageRecord page, boolean fullMultiLod) {
        if (closing.get() || scope == null || page == null || !scope.isPaletteAdapterPermitted()) {
            return;
        }
        if (fullMultiLod ? page.fullLoadedFromDisk : page.lod1LoadedFromDisk) {
            return;
        }
        synchronized (page.ioMonitor) {
            if (fullMultiLod ? page.fullLoadedFromDisk : page.lod1LoadedFromDisk) {
                return;
            }
            try {
                VclodPyramidDiskStore store = resolveStore(scope);
                if (store == null) {
                    page.finishDiskLoad(fullMultiLod, 0);
                } else {
                    loadPageIntoRamLocked(scope, store, page, fullMultiLod);
                }
            } finally {
                page.lod1LoadQueued.set(false);
                if (fullMultiLod) {
                    page.fullLoadQueued.set(false);
                }
                ramLoadGeneration.incrementAndGet();
                for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
                    eventQueue.recordRegionLoaded(page.quadrant(q).regionKey);
                }
            }
        }
    }

    /**
     * Reads all existing {@code LOD 1} entries across the 4 {@code 128 m} quadrants of {@code
     * (pageX, pageZ)}.
     */
    List<VclodV5Codec.PageNodeEntry> readExistingLod1NodesForPage(
            VclodPyramidDiskStore store, VclodRegionScopeState scope, int pageX, int pageZ) {
        return readExistingLod1NodesAndBeaconsForPage(store, scope, pageX, pageZ, null);
    }

    /**
     * Reads existing {@code LOD 1} entries and collects any persisted sparse beacons across the 4
     * quadrants.
     */
    List<VclodV5Codec.PageNodeEntry> readExistingLod1NodesAndBeaconsForPage(
            VclodPyramidDiskStore store,
            VclodRegionScopeState scope,
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageBeacon> outBeacons) {
        if (scope == null || !scope.isPaletteAdapterPermitted()) {
            return List.of();
        }
        List<VclodV5Codec.PageNodeEntry> all = new ArrayList<>();
        VclodPyramidDiskStore.ReaderScratch scratch = readerScratch.get();
        for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
            int rx = VclodQuadrantFraming.quadrantXFromPage(pageX, q);
            int rz = VclodQuadrantFraming.quadrantZFromPage(pageZ, q);
            if (store.hasPage(1, rx, rz)
                    && store.loadPageConcurrent(1, rx, rz, scope.idResolver, null, false, scratch)
                    && scratch.outcome().hit()) {
                Map<Long, VclodV5Codec.PageNodeEntry> qMap = new LinkedHashMap<>(64);
                extractExistingPageNodesFromScratch(scratch.decoded(), qMap);
                all.addAll(qMap.values());
                if (outBeacons != null && scratch.decoded().decodedBeaconCount() > 0) {
                    for (VclodV5Codec.PageBeacon b : scratch.decoded().copyDecodedBeacons()) {
                        if (outBeacons.size() < 8 && !outBeacons.contains(b)) {
                            outBeacons.add(b);
                        }
                    }
                }
            }
        }
        return all;
    }

    /**
     * Direct read-only decode of a single {@code 8×8} region for explicit {@link
     * VclodRegionDiskCache#loadRegion}.
     */
    List<VclodCodec.RegionEntry> readRegionEntriesDirect(
            VclodRegionScopeState scope, int regionX, int regionZ) {
        if (closing.get() || scope == null || !scope.isPaletteAdapterPermitted()) {
            return List.of();
        }
        VclodPyramidDiskStore store = resolveStore(scope);
        if (store == null) {
            return List.of();
        }
        int pageX = regionX >> 1;
        int pageZ = regionZ >> 1;
        PyramidPageRecord temp =
                new PyramidPageRecord(
                        pageX, pageZ, VclodRegionDiskCache.packRegionKey(pageX, pageZ));
        VclodPyramidDiskStore.ReaderScratch scratch = readerScratch.get();
        int qIdx = PyramidPageRecord.quadrantIndex(regionX, regionZ);
        if (store.hasPage(1, regionX, regionZ)
                && store.loadPageConcurrent(
                        1, regionX, regionZ, scope.idResolver, null, false, scratch)
                && scratch.outcome().hit()) {
            importShift0PageScratchIntoQuadrants(temp, scratch.decoded(), 1);
        }
        for (int lod = 2; lod <= 4; lod++) {
            if (store.hasPage(lod, pageX, pageZ)
                    && store.loadPageConcurrent(
                            lod, pageX, pageZ, scope.idResolver, null, false, scratch)
                    && scratch.outcome().hit()) {
                importSuperNodePageScratchIntoQuadrants(temp, scratch.decoded(), lod);
            }
        }
        QuadrantData qd = temp.quadrant(qIdx);
        if (qd.byKey.isEmpty()) {
            return List.of();
        }
        List<VclodCodec.RegionEntry> out = new ArrayList<>(qd.byKey.values());
        out.sort(VclodPyramidPageFlusher.DETERMINISTIC_ENTRY_ORDER);
        return out;
    }

    private void loadPageIntoRamLocked(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            PyramidPageRecord page,
            boolean fullMultiLod) {
        VclodPyramidDiskStore.ReaderScratch scratch = readerScratch.get();
        int decodedMask = 0;
        long[] decodedDiskLod1ColMasks = new long[PyramidPageRecord.QUADRANT_COUNT];
        boolean hasAnyLod1Quadrant = false;
        for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
            if (closing.get()) {
                return;
            }
            int rx = VclodQuadrantFraming.quadrantXFromPage(page.pageX, q);
            int rz = VclodQuadrantFraming.quadrantZFromPage(page.pageZ, q);
            if (store.hasPage(1, rx, rz)) {
                hasAnyLod1Quadrant = true;
                if (store.loadPageConcurrent(1, rx, rz, scope.idResolver, null, false, scratch)
                        && scratch.outcome().hit()) {
                    lod1PageDecodeCount.incrementAndGet();
                    decodedMask |=
                            importShift0PageScratchIntoQuadrants(
                                    page, scratch.decoded(), 1, decodedDiskLod1ColMasks);
                }
            }
        }
        if (fullMultiLod) {
            for (int lod = 2; lod <= 4; lod++) {
                if (closing.get()) {
                    return;
                }
                if (store.hasPage(lod, page.pageX, page.pageZ)
                        && store.loadPageConcurrent(
                                lod, page.pageX, page.pageZ, scope.idResolver, null, false, scratch)
                        && scratch.outcome().hit()) {
                    page.setNonEmptyNyMask(
                            lod, computeNonEmptyNyMaskFromScratch(scratch.decoded(), lod));
                    decodedMask |=
                            importSuperNodePageScratchIntoQuadrants(page, scratch.decoded(), lod);
                }
            }
        }
        page.finishDiskLoad(
                fullMultiLod,
                decodedMask,
                fullMultiLod || hasAnyLod1Quadrant,
                decodedDiskLod1ColMasks);
    }

    private static int computeNonEmptyNyMaskFromScratch(
            VclodV5Codec.OffHeapPageDecodeScratch scratch, int expectedShift) {
        int entryCount = scratch.decodedEntryCount();
        int mask = 0;
        for (int i = 0; i < entryCount; i++) {
            if (scratch.entryVoxelQuadCount(i) <= 0 && scratch.entryGeneralQuadCount(i) <= 0) {
                continue;
            }
            long ck = PackedNodeKey.stripTier(scratch.entryNodeKey(i));
            if (PackedNodeKey.nodeShift(ck) != expectedShift) {
                continue;
            }
            int ny = PackedNodeKey.ny(ck);
            if (ny >= -16 && ny <= 15) {
                mask |= (1 << (ny + 16));
            }
        }
        return mask;
    }

    private VclodPyramidDiskStore resolveStore(VclodRegionScopeState scope) {
        VclodPyramidDiskStore store = scope.pyramidStore;
        if (store == null && Files.isDirectory(scope.pyramidDir())) {
            store = storeProvider.ensureStore(scope, false);
        }
        return store;
    }

    private static void extractExistingPageNodesFromScratch(
            VclodV5Codec.OffHeapPageDecodeScratch scratch,
            Map<Long, VclodV5Codec.PageNodeEntry> outByNodeKey) {
        int entryCount = scratch.decodedEntryCount();
        if (entryCount <= 0) {
            return;
        }
        int[] sharedPalette = copySharedBiomePalette(scratch);
        ByteBuffer vqBuf = scratch.voxelQuadBuffer();
        ByteBuffer mcBuf = scratch.macroCardBuffer();
        for (int i = 0; i < entryCount; i++) {
            long nk = PackedNodeKey.stripTier(scratch.entryNodeKey(i));
            int vqCount = scratch.entryVoxelQuadCount(i);
            int mcCount = scratch.entryGeneralQuadCount(i);
            int entryLod = scratch.entryLod(i);
            int fullOpaque8 = scratch.entryFullOpaque8(i) & 0xFF;
            // Preserve LOD 1 buried solid stubs (0xFF) and persisted interior air tombstones (0x00)
            // across warm RMW merges so column-atomic continuity is never lost on sibling updates.
            if (vqCount <= 0
                    && mcCount <= 0
                    && (entryLod != 1
                            || PackedNodeKey.nodeShift(nk) != 0
                            || (fullOpaque8 != 0xFF && fullOpaque8 != 0x00))) {
                continue;
            }
            int[] vq = new int[vqCount * 2];
            int vOff = scratch.entryVoxelByteOffset(i);
            for (int q = 0; q < vq.length; q++) {
                vq[q] = vqBuf.getInt(vOff + q * Integer.BYTES);
            }
            if (VclodPaletteIntegrityGuard.isAllZeroMaterialVoxelNode(vq)) {
                continue;
            }
            int[] mc4 = new int[mcCount * MacroCard16.INT_STRIDE];
            int mcOff = scratch.entryMacroCardByteOffset(i);
            for (int c = 0; c < mc4.length; c++) {
                mc4[c] = mcBuf.getInt(mcOff + c * Integer.BYTES);
            }
            byte[] sidecar = copyEntrySidecar(scratch, i);
            outByNodeKey.put(
                    nk,
                    new VclodV5Codec.PageNodeEntry(
                            nk,
                            (byte) entryLod,
                            (byte) fullOpaque8,
                            scratch.entryUniformLight(i),
                            scratch.entryVisibilityMask(i),
                            (short) scratch.entryMinY(i),
                            (short) scratch.entryMaxY(i),
                            vq,
                            mc4,
                            sharedPalette,
                            sidecar,
                            scratch.entryFine1m(i),
                            scratch.entryDeltaXzU8(i),
                            scratch.entryDeltaYU8(i),
                            scratch.entryHasDeltaFields(i)));
        }
    }

    private static byte[] copyEntrySidecar(
            VclodV5Codec.OffHeapPageDecodeScratch scratch, int entryIndex) {
        int len = scratch.entrySidecarByteLength(entryIndex);
        if (len <= 0) {
            return new byte[0];
        }
        byte[] out = new byte[len];
        ByteBuffer scBuf = scratch.volumetricSidecarBuffer();
        int off = scratch.entrySidecarByteOffset(entryIndex);
        for (int s = 0; s < len; s++) {
            out[s] = scBuf.get(off + s);
        }
        return out;
    }

    private static int[] copySharedBiomePalette(VclodV5Codec.OffHeapPageDecodeScratch scratch) {
        int bpCount = scratch.biomePaletteCount();
        if (bpCount <= 0) {
            return new int[] {0xFFFFFFFF};
        }
        int[] pal = new int[bpCount];
        ByteBuffer bpBuf = scratch.biomePaletteBuffer();
        for (int b = 0; b < bpCount; b++) {
            pal[b] = bpBuf.getInt(b * Integer.BYTES);
        }
        return pal;
    }

    private record DecodedShift0Item(
            int qIdx,
            long secKey,
            int sx,
            int sz,
            byte lod,
            VclodCodec.RegionEntry entry,
            VclodCodec.RegionEntry folded2m) {}

    private static int importShift0PageScratchIntoQuadrants(
            PyramidPageRecord page, VclodV5Codec.OffHeapPageDecodeScratch scratch, int targetLod) {
        return importShift0PageScratchIntoQuadrants(page, scratch, targetLod, null);
    }

    private static int importShift0PageScratchIntoQuadrants(
            PyramidPageRecord page,
            VclodV5Codec.OffHeapPageDecodeScratch scratch,
            int targetLod,
            long[] outDiskLod1ColMasks) {
        int entryCount = scratch.decodedEntryCount();
        if (entryCount <= 0) {
            return 0;
        }
        int[] sharedPalette = copySharedBiomePalette(scratch);
        ByteBuffer vqBuf = scratch.voxelQuadBuffer();
        ByteBuffer mcBuf = scratch.macroCardBuffer();
        List<DecodedShift0Item> decodedItems = new ArrayList<>(entryCount);
        int populatedMask = 0;
        // Decode & pre-fold fine1m -> 2m strictly OFF page.stateLock on the background reader
        // thread.
        for (int i = 0; i < entryCount; i++) {
            long nk = scratch.entryNodeKey(i);
            if (PackedNodeKey.nodeShift(nk) != 0) {
                continue;
            }
            int sx = PackedNodeKey.originSectionX(nk);
            int sy = PackedNodeKey.originSectionY(nk);
            int sz = PackedNodeKey.originSectionZ(nk);
            int rx = sx >> VclodRegionDiskCache.REGION_SHIFT;
            int rz = sz >> VclodRegionDiskCache.REGION_SHIFT;
            if ((rx >> 1) != page.pageX || (rz >> 1) != page.pageZ) {
                continue;
            }
            int vqCount = scratch.entryVoxelQuadCount(i);
            int mcCount = scratch.entryGeneralQuadCount(i);
            byte fullOpaque8 = (byte) scratch.entryFullOpaque8(i);
            if (vqCount <= 0 && mcCount <= 0 && (fullOpaque8 & 0xFF) != 0xFF) {
                continue;
            }
            int byteOff = scratch.entryVoxelByteOffset(i);
            int[] vq = new int[vqCount * 2];
            for (int q = 0; q < vq.length; q++) {
                vq[q] = vqBuf.getInt(byteOff + q * Integer.BYTES);
            }
            int[] mc4 = new int[mcCount * MacroCard16.INT_STRIDE];
            if (mcCount > 0) {
                int mcOff = scratch.entryMacroCardByteOffset(i);
                for (int c = 0; c < mc4.length; c++) {
                    mc4[c] = mcBuf.getInt(mcOff + c * Integer.BYTES);
                }
            }
            byte[] sidecar = copyEntrySidecar(scratch, i);
            long secKey = PackedNodeKey.packLod0(sx, sy, sz);
            byte lod =
                    (byte)
                            Math.clamp(
                                    scratch.entryLod(i) > 0 ? scratch.entryLod(i) : targetLod,
                                    1,
                                    4);
            boolean fine1m = scratch.entryFine1m(i) && lod == 1;
            int qIdx = PyramidPageRecord.quadrantIndex(rx, rz);
            populatedMask |= (1 << qIdx);
            if (outDiskLod1ColMasks != null && lod == 1) {
                outDiskLod1ColMasks[qIdx] |= QuadrantData.colMaskBit(sx, sz);
            }
            VclodCodec.RegionEntry entry =
                    new VclodCodec.RegionEntry(
                            secKey,
                            lod,
                            scratch.entryVisibilityMask(i),
                            scratch.entryUniformLight(i),
                            vq,
                            sharedPalette,
                            mc4,
                            fullOpaque8,
                            sidecar,
                            fine1m);
            VclodCodec.RegionEntry folded2m = QuadrantData.prefoldIfFine1m(entry);
            decodedItems.add(new DecodedShift0Item(qIdx, secKey, sx, sz, lod, entry, folded2m));
        }
        List<VclodV5Codec.PageBeacon> beacons =
                scratch.decodedBeaconCount() > 0 ? scratch.copyDecodedBeacons() : null;
        synchronized (page.stateLock) {
            for (int i = 0; i < decodedItems.size(); i++) {
                DecodedShift0Item item = decodedItems.get(i);
                QuadrantData qd = page.quadrant(item.qIdx());
                if (insertQuadrantEntryIfAbsent(
                                qd, item.secKey(), item.sx(), item.sz(), item.lod(), item.entry())
                        && item.folded2m() != null) {
                    qd.folded2mByKey.putIfAbsent(item.secKey(), item.folded2m());
                }
            }
            if (beacons != null) {
                page.setDiskBeacons(beacons);
            }
        }
        return populatedMask;
    }

    private static int importSuperNodePageScratchIntoQuadrants(
            PyramidPageRecord page, VclodV5Codec.OffHeapPageDecodeScratch scratch, int lodLevel) {
        int entryCount = scratch.decodedEntryCount();
        if (entryCount <= 0) {
            return 0;
        }
        boolean hasSuperNodes = false;
        for (int i = 0; i < entryCount; i++) {
            if (PackedNodeKey.nodeShift(scratch.entryNodeKey(i)) > 0) {
                hasSuperNodes = true;
                break;
            }
        }
        if (!hasSuperNodes) {
            return importShift0PageScratchIntoQuadrants(page, scratch, lodLevel);
        }
        if (scratch.decodedBeaconCount() > 0) {
            page.setDiskBeacons(scratch.copyDecodedBeacons());
        }
        int[] sharedPalette = copySharedBiomePalette(scratch);
        ByteBuffer vqBuf = scratch.voxelQuadBuffer();
        int cellsPerSec = Math.max(1, 16 >> lodLevel);
        int minSecX = page.pageX << 4;
        int maxSecX = minSecX + VclodV5Codec.PAGE_SIZE_CHUNKS - 1;
        int minSecZ = page.pageZ << 4;
        int maxSecZ = minSecZ + VclodV5Codec.PAGE_SIZE_CHUNKS - 1;
        Map<Long, SlicedSectionAcc> slicedBySec = new HashMap<>();
        for (int i = 0; i < entryCount; i++) {
            long nk = scratch.entryNodeKey(i);
            int shift = PackedNodeKey.nodeShift(nk);
            if (shift <= 0) {
                continue;
            }
            int spanSec = 1 << shift;
            int ox = PackedNodeKey.originSectionX(nk);
            int oy = PackedNodeKey.originSectionY(nk);
            int oz = PackedNodeKey.originSectionZ(nk);
            if (ox + spanSec - 1 < minSecX
                    || ox > maxSecX
                    || oz + spanSec - 1 < minSecZ
                    || oz > maxSecZ) {
                continue;
            }
            int vqCount = scratch.entryVoxelQuadCount(i);
            if (vqCount <= 0) {
                continue;
            }
            int byteOff = scratch.entryVoxelByteOffset(i);
            byte uniLight = scratch.entryUniformLight(i);
            short visMask = scratch.entryVisibilityMask(i);
            for (int q = 0; q < vqCount; q++) {
                int w0 = vqBuf.getInt(byteOff + q * 8);
                int w1 = vqBuf.getInt(byteOff + q * 8 + 4);
                int cx0 = w0 & 0xF;
                int cy0 = (w0 >>> 4) & 0xF;
                int cz0 = (w0 >>> 8) & 0xF;
                int qw = ((w0 >>> 12) & 0xF) + 1;
                int qh = ((w0 >>> 16) & 0xF) + 1;
                int dir = (w0 >>> 20) & 0x7;
                int spanX = (dir == 0 || dir == 1) ? 1 : qw;
                int spanY = (dir == 2 || dir == 3) ? 1 : qh;
                int spanZ = (dir == 0 || dir == 1) ? qw : ((dir == 2 || dir == 3) ? qh : 1);
                int sxStart = Math.max(minSecX, ox + (cx0 / cellsPerSec));
                int sxEnd = Math.min(maxSecX, ox + ((cx0 + spanX - 1) / cellsPerSec));
                int syStart = oy + (cy0 / cellsPerSec);
                int syEnd = oy + ((cy0 + spanY - 1) / cellsPerSec);
                int szStart = Math.max(minSecZ, oz + (cz0 / cellsPerSec));
                int szEnd = Math.min(maxSecZ, oz + ((cz0 + spanZ - 1) / cellsPerSec));
                for (int sy = syStart; sy <= syEnd; sy++) {
                    int locY0 = Math.max(0, cy0 - (sy - oy) * cellsPerSec);
                    int locY1 = Math.min(cellsPerSec, cy0 + spanY - (sy - oy) * cellsPerSec);
                    for (int sz = szStart; sz <= szEnd; sz++) {
                        int locZ0 = Math.max(0, cz0 - (sz - oz) * cellsPerSec);
                        int locZ1 = Math.min(cellsPerSec, cz0 + spanZ - (sz - oz) * cellsPerSec);
                        for (int sx = sxStart; sx <= sxEnd; sx++) {
                            int locX0 = Math.max(0, cx0 - (sx - ox) * cellsPerSec);
                            int locX1 =
                                    Math.min(cellsPerSec, cx0 + spanX - (sx - ox) * cellsPerSec);
                            int lw = (dir == 0 || dir == 1) ? (locZ1 - locZ0) : (locX1 - locX0);
                            int lh = (dir == 2 || dir == 3) ? (locZ1 - locZ0) : (locY1 - locY0);
                            if (lw <= 0 || lh <= 0) {
                                continue;
                            }
                            int clippedW0 =
                                    (w0 & 0xFFF00000)
                                            | (locX0 & 0xF)
                                            | ((locY0 & 0xF) << 4)
                                            | ((locZ0 & 0xF) << 8)
                                            | (((lw - 1) & 0xF) << 12)
                                            | (((lh - 1) & 0xF) << 16);
                            long secKey = PackedNodeKey.packLod0(sx, sy, sz);
                            SlicedSectionAcc acc = slicedBySec.get(secKey);
                            if (acc == null) {
                                acc = new SlicedSectionAcc(uniLight, visMask);
                                slicedBySec.put(secKey, acc);
                            }
                            acc.addQuad(clippedW0, w1);
                        }
                    }
                }
            }
        }
        if (slicedBySec.isEmpty()) {
            return 0;
        }
        int populatedMask = 0;
        byte lodByte = (byte) lodLevel;
        synchronized (page.stateLock) {
            for (Map.Entry<Long, SlicedSectionAcc> e : slicedBySec.entrySet()) {
                long secKey = e.getKey();
                SlicedSectionAcc acc = e.getValue();
                int sx = PackedNodeKey.nx(secKey);
                int sz = PackedNodeKey.nz(secKey);
                int qIdx =
                        PyramidPageRecord.quadrantIndex(
                                sx >> VclodRegionDiskCache.REGION_SHIFT,
                                sz >> VclodRegionDiskCache.REGION_SHIFT);
                populatedMask |= (1 << qIdx);
                insertQuadrantEntryIfAbsent(
                        page.quadrant(qIdx),
                        secKey,
                        sx,
                        sz,
                        lodByte,
                        new VclodCodec.RegionEntry(
                                secKey,
                                lodByte,
                                acc.visMask,
                                acc.uniLight,
                                acc.toTrimmedArray(),
                                sharedPalette));
            }
        }
        return populatedMask;
    }

    private static boolean insertQuadrantEntryIfAbsent(
            QuadrantData qd, long secKey, int sx, int sz, byte lod, VclodCodec.RegionEntry entry) {
        long strippedKey = PackedNodeKey.stripTier(secKey);
        SectionLodKey subKey = new SectionLodKey(strippedKey, lod);
        if (qd.byKey.putIfAbsent(subKey, entry) == null) {
            long colKey = PackedNodeKey.columnKey(0, sx, sz);
            qd.byColumn
                    .computeIfAbsent(colKey, _ -> new ConcurrentHashMap<>())
                    .putIfAbsent(subKey, entry);
            return true;
        }
        return false;
    }
}
