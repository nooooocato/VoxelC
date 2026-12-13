package dev.voxelc.adapter.world;

import dev.voxelc.adapter.world.VclodRegionScopeState.RegionRamState;
import dev.voxelc.adapter.world.VclodRegionScopeState.SectionLodKey;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.lod.MacroCard16;
import dev.voxelc.core.lod.MacroVoxelDownsampler;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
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
 * Lock-free concurrent decoder for {@code pyramid_v5} pages into {@link RegionRamState} and
 * {@link VclodSuperNodePageCache}, backed by per-thread off-heap {@link VclodPyramidDiskStore.ReaderScratch}.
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
    private final VclodEventQueue eventQueue;
    private final StoreProvider storeProvider;

    VclodPyramidPageDecoder(
            AtomicBoolean closing,
            AtomicLong pyramidDataGeneration,
            VclodEventQueue eventQueue,
            StoreProvider storeProvider) {
        this.closing = closing;
        this.pyramidDataGeneration = pyramidDataGeneration;
        this.eventQueue = eventQueue;
        this.storeProvider = storeProvider;
    }

    /** Registers every indexed page from {@code store} into {@code scope} and refreshes warm regions if requested. */
    void registerPyramidStoreRegions(
            VclodRegionScopeState scope, VclodPyramidDiskStore store, boolean mergeIntoLoadedRegions) {
        long[] pageKeys = store.knownPageKeysSnapshot();
        if (pageKeys.length == 0) {
            return;
        }
        boolean anyChanged = false;
        for (long pk : pageKeys) {
            if (scope.knownPageKeys.add(pk)) {
                anyChanged = true;
            }
            int px = VclodV5Codec.unpackPageX(pk);
            int pz = VclodV5Codec.unpackPageZ(pk);
            long pageCoord = VclodRegionDiskCache.packRegionKey(px, pz);
            scope.knownPyramidPageCoords.add(pageCoord);
            if (mergeIntoLoadedRegions) {
                eventQueue.recordPyramidPageUpdated(pageCoord);
            }
            if (mergeIntoLoadedRegions && VclodV5Codec.unpackLodLevel(pk) >= 2) {
                scope.superNodePages.remove(pk);
            }
            int baseRx = px << 1;
            int baseRz = pz << 1;
            for (int dz = 0; dz < 2; dz++) {
                for (int dx = 0; dx < 2; dx++) {
                    long rKey = VclodRegionDiskCache.packRegionKey(baseRx + dx, baseRz + dz);
                    scope.knownPersistedRegionKeys.add(rKey);
                    if (scope.knownRegionKeys.add(rKey)) {
                        anyChanged = true;
                    }
                    if (mergeIntoLoadedRegions) {
                        RegionRamState existing = scope.regions.get(rKey);
                        if (existing != null && existing.loadedFromDisk) {
                            synchronized (existing.ioMonitor) {
                                loadPyramidPagesIntoRegionRam(scope, existing, false, false);
                            }
                            anyChanged = true;
                        }
                    }
                }
            }
        }
        if (anyChanged || mergeIntoLoadedRegions) {
            pyramidDataGeneration.incrementAndGet();
        }
    }

    /** Decodes, pre-packs, and caches canonical {@code LOD 2..4} super-node entries for {@code (pageX, pageZ)}. */
    VclodSuperNodePageCache.CachedSuperNodePage loadSuperNodePage(
            VclodRegionScopeState scope,
            int lodLevel,
            int pageX,
            int pageZ,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            long uvEpoch,
            int camChunkX,
            int camChunkZ) {
        if (closing.get() || scope == null || lodLevel < 2 || lodLevel > 4) {
            return VclodSuperNodePageCache.CachedSuperNodePage.EMPTY;
        }
        VclodPyramidDiskStore store = scope.pyramidStore;
        if (store == null && Files.isDirectory(scope.pyramidDir())) {
            store = storeProvider.ensureStore(scope, false);
        }
        if (store == null) {
            return VclodSuperNodePageCache.CachedSuperNodePage.EMPTY;
        }
        VclodSuperNodePageCache.CachedSuperNodePage page = VclodSuperNodePageCache.loadPage(
                scope, store, lodLevel, pageX, pageZ, readerScratch.get(), uvLookup, uvEpoch, camChunkX, camChunkZ);
        eventQueue.recordSuperNodePageLoaded(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ));
        return page;
    }

    /** Reads an existing on-disk page into a map keyed by packed node key for RMW merging or parent rollup. */
    Map<Long, VclodV5Codec.PageNodeEntry> readExistingPageNodesMap(
            VclodPyramidDiskStore store, VclodRegionScopeState scope,
            int lodLevel, int pageX, int pageZ, int initialCapacity) {
        Map<Long, VclodV5Codec.PageNodeEntry> out = new LinkedHashMap<>(initialCapacity);
        VclodPyramidDiskStore.ReaderScratch scratch = readerScratch.get();
        if (store.loadPageConcurrent(
                lodLevel, pageX, pageZ, scope.idResolver, null, false, scratch)
                && scratch.outcome().hit()) {
            extractExistingPageNodesFromScratch(scratch.decoded(), out);
        }
        return out;
    }

    /** Loads persisted {@code pyramid_v5} pages covering {@code reg} (and optional unloaded sibling quadrants). */
    void loadPyramidPagesIntoRegionRam(
            VclodRegionScopeState scope, RegionRamState reg, boolean populateSiblings, boolean lod1Only) {
        if (closing.get()) {
            return;
        }
        VclodPyramidDiskStore store = scope.pyramidStore;
        if (store == null && Files.isDirectory(scope.pyramidDir())) {
            store = storeProvider.ensureStore(scope, false);
        }
        if (store == null) {
            return;
        }
        int pageX = reg.regionX >> 1;
        int pageZ = reg.regionZ >> 1;
        RegionRamState[] targets;
        if (populateSiblings) {
            int baseRx = pageX << 1;
            int baseRz = pageZ << 1;
            List<RegionRamState> list = new ArrayList<>(4);
            list.add(reg);
            for (int dz = 0; dz < 2; dz++) {
                for (int dx = 0; dx < 2; dx++) {
                    int srx = baseRx + dx;
                    int srz = baseRz + dz;
                    if (srx == reg.regionX && srz == reg.regionZ) {
                        continue;
                    }
                    long sKey = VclodRegionDiskCache.packRegionKey(srx, srz);
                    if (!scope.knownRegionKeys.contains(sKey)) {
                        continue;
                    }
                    RegionRamState sib = scope.getOrCreateRegion(srx, srz, sKey);
                    if (!sib.loadedFromDisk) {
                        list.add(sib);
                    }
                }
            }
            targets = list.toArray(RegionRamState[]::new);
        } else {
            targets = new RegionRamState[]{reg};
        }
        VclodPyramidDiskStore.ReaderScratch scratch = readerScratch.get();
        if (store.hasPage(1, pageX, pageZ)
                && store.loadPageConcurrent(1, pageX, pageZ, scope.idResolver, null, false, scratch)
                && scratch.outcome().hit()) {
            for (RegionRamState t : targets) {
                importShift0PyramidScratchIntoRegion(t, scratch.decoded(), 1);
            }
        }
        // Also load rolled-up or direct LOD 2..4 pages only when callers request full multi-tier RAM import.
        if (!lod1Only) {
            for (int lod = 2; lod <= 4; lod++) {
                if (store.hasPage(lod, pageX, pageZ)
                        && store.loadPageConcurrent(lod, pageX, pageZ, scope.idResolver, null, false, scratch)
                        && scratch.outcome().hit()) {
                    for (RegionRamState t : targets) {
                        importSuperNodePyramidScratchIntoRegion(t, scratch.decoded(), lod);
                    }
                }
            }
        }
        if (populateSiblings && targets.length > 1) {
            for (int i = 1; i < targets.length; i++) {
                RegionRamState sib = targets[i];
                synchronized (sib.stateLock) {
                    if (!sib.dirty && sib.byKey.isEmpty()) {
                        scope.knownRegionKeys.remove(sib.regionKey);
                        scope.knownPersistedRegionKeys.remove(sib.regionKey);
                    }
                }
                sib.loadedFromDisk = true;
                sib.loadQueued.set(false);
                eventQueue.recordRegionLoaded(sib.regionKey);
            }
        }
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
            int vqCount = scratch.entryVoxelQuadCount(i);
            int mcCount = scratch.entryGeneralQuadCount(i);
            if (vqCount <= 0 && mcCount <= 0) {
                continue;
            }
            int[] vq = new int[vqCount * 2];
            int vOff = scratch.entryVoxelByteOffset(i);
            for (int q = 0; q < vq.length; q++) {
                vq[q] = vqBuf.getInt(vOff + q * Integer.BYTES);
            }
            int[] mc4 = new int[mcCount * MacroCard16.INT_STRIDE];
            int mcOff = scratch.entryMacroCardByteOffset(i);
            for (int c = 0; c < mc4.length; c++) {
                mc4[c] = mcBuf.getInt(mcOff + c * Integer.BYTES);
            }
            long nk = scratch.entryNodeKey(i);
            outByNodeKey.put(nk, new VclodV5Codec.PageNodeEntry(
                    nk,
                    (byte) scratch.entryLod(i),
                    (byte) scratch.entryFullOpaque8(i),
                    scratch.entryUniformLight(i),
                    scratch.entryVisibilityMask(i),
                    (short) scratch.entryMinY(i),
                    (short) scratch.entryMaxY(i),
                    vq, mc4, sharedPalette));
        }
    }

    private static int[] copySharedBiomePalette(VclodV5Codec.OffHeapPageDecodeScratch scratch) {
        int bpCount = scratch.biomePaletteCount();
        if (bpCount <= 0) {
            return new int[]{0xFFFFFFFF};
        }
        int[] pal = new int[bpCount];
        ByteBuffer bpBuf = scratch.biomePaletteBuffer();
        for (int b = 0; b < bpCount; b++) {
            pal[b] = bpBuf.getInt(b * Integer.BYTES);
        }
        return pal;
    }

    private static void importShift0PyramidScratchIntoRegion(
            RegionRamState reg, VclodV5Codec.OffHeapPageDecodeScratch scratch, int targetLod) {
        int entryCount = scratch.decodedEntryCount();
        if (entryCount <= 0) {
            return;
        }
        int[] sharedPalette = copySharedBiomePalette(scratch);
        ByteBuffer vqBuf = scratch.voxelQuadBuffer();
        ByteBuffer mcBuf = scratch.macroCardBuffer();
        synchronized (reg.stateLock) {
            for (int i = 0; i < entryCount; i++) {
                long nk = scratch.entryNodeKey(i);
                if (PackedNodeKey.nodeShift(nk) != 0) {
                    continue;
                }
                int sx = PackedNodeKey.originSectionX(nk);
                int sy = PackedNodeKey.originSectionY(nk);
                int sz = PackedNodeKey.originSectionZ(nk);
                if ((sx >> VclodRegionDiskCache.REGION_SHIFT) != reg.regionX
                        || (sz >> VclodRegionDiskCache.REGION_SHIFT) != reg.regionZ) {
                    continue;
                }
                int vqCount = scratch.entryVoxelQuadCount(i);
                int mcCount = scratch.entryGeneralQuadCount(i);
                if (vqCount <= 0 && mcCount <= 0) {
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
                long secKey = VclodCodec.packV4SectionKey(sx, sy, sz);
                byte lod = (byte) Math.clamp(scratch.entryLod(i) > 0 ? scratch.entryLod(i) : targetLod, 1, 4);
                VclodCodec.RegionEntry entry = new VclodCodec.RegionEntry(
                        secKey, lod, scratch.entryVisibilityMask(i), scratch.entryUniformLight(i),
                        vq, sharedPalette, mc4);
                insertRegionEntryIfAbsent(reg, secKey, sx, sz, lod, entry);
            }
        }
    }

    private static void importSuperNodePyramidScratchIntoRegion(
            RegionRamState reg, VclodV5Codec.OffHeapPageDecodeScratch scratch, int lodLevel) {
        int entryCount = scratch.decodedEntryCount();
        if (entryCount <= 0) {
            return;
        }
        boolean hasSuperNodes = false;
        for (int i = 0; i < entryCount; i++) {
            if (PackedNodeKey.nodeShift(scratch.entryNodeKey(i)) > 0) {
                hasSuperNodes = true;
                break;
            }
        }
        if (!hasSuperNodes) {
            importShift0PyramidScratchIntoRegion(reg, scratch, lodLevel);
            return;
        }
        int[] sharedPalette = copySharedBiomePalette(scratch);
        ByteBuffer vqBuf = scratch.voxelQuadBuffer();
        int cellsPerSec = Math.max(1, 16 >> lodLevel);
        int minSecX = reg.regionX << VclodRegionDiskCache.REGION_SHIFT;
        int maxSecX = minSecX + VclodRegionDiskCache.REGION_SIZE_CHUNKS - 1;
        int minSecZ = reg.regionZ << VclodRegionDiskCache.REGION_SHIFT;
        int maxSecZ = minSecZ + VclodRegionDiskCache.REGION_SIZE_CHUNKS - 1;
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
            if (ox + spanSec - 1 < minSecX || ox > maxSecX || oz + spanSec - 1 < minSecZ || oz > maxSecZ) {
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
                            int locX1 = Math.min(cellsPerSec, cx0 + spanX - (sx - ox) * cellsPerSec);
                            int lw = (dir == 0 || dir == 1) ? (locZ1 - locZ0) : (locX1 - locX0);
                            int lh = (dir == 2 || dir == 3) ? (locZ1 - locZ0) : (locY1 - locY0);
                            if (lw <= 0 || lh <= 0) {
                                continue;
                            }
                            int clippedW0 = (w0 & 0xFFF00000)
                                    | (locX0 & 0xF)
                                    | ((locY0 & 0xF) << 4)
                                    | ((locZ0 & 0xF) << 8)
                                    | (((lw - 1) & 0xF) << 12)
                                    | (((lh - 1) & 0xF) << 16);
                            long secKey = VclodCodec.packV4SectionKey(sx, sy, sz);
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
            return;
        }
        byte lodByte = (byte) lodLevel;
        synchronized (reg.stateLock) {
            for (Map.Entry<Long, SlicedSectionAcc> e : slicedBySec.entrySet()) {
                long secKey = e.getKey();
                SlicedSectionAcc acc = e.getValue();
                int sx = VclodCodec.unpackV4X(secKey);
                int sz = VclodCodec.unpackV4Z(secKey);
                VclodCodec.RegionEntry entry = new VclodCodec.RegionEntry(
                        secKey, lodByte, acc.visMask, acc.uniLight, acc.toTrimmedArray(), sharedPalette);
                insertRegionEntryIfAbsent(reg, secKey, sx, sz, lodByte, entry);
            }
        }
    }

    private static void insertRegionEntryIfAbsent(
            RegionRamState reg, long secKey, int sx, int sz, byte lod, VclodCodec.RegionEntry entry) {
        SectionLodKey subKey = new SectionLodKey(secKey, lod);
        if (reg.byKey.putIfAbsent(subKey, entry) == null) {
            long colKey = VclodCodec.packV4ColumnKey(sx, sz);
            reg.byColumn.computeIfAbsent(colKey, _ -> new ConcurrentHashMap<>()).putIfAbsent(subKey, entry);
        }
    }
}
