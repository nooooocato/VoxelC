package dev.voxelc.lod.storage;

import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.PrimitiveLongObjectMap;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.control.ClipDerivedChildBuilder;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Tier-separated off-heap-to-RAM decoder, background GPU payload pre-packer, and bounded cache
 * manager for canonical {@code nodeShift > 0} {@code LOD 2..4} super-node pages ({@code 64 m / 128 m / 256 m}).
 *
 * <p>Decodes and pre-packs a single {@code (lod, pageX, pageZ)} page directly on the read-only
 * decoder thread so the Render Thread consumes ready-to-upload {@link PackedSectionPayload}
 * arrays and O(1) indexed lookup metadata without touching {@code LOD 1} or scanning quads on the frame thread.
 */
public final class VclodSuperNodePageCache {

    /** Maximum cached {@code LOD 2..4} super-node pages per scope (~20-35 MiB cap during long flight). */
    public static final int MAX_CACHED_PAGES = 512;

    /** Single canonical super-node entry paired with its background-packed GPU payload. */
    public record PrepackedSuperNode(
            VclodV5Codec.PageNodeEntry entry,
            PackedSectionPayload packed,
            boolean usedTierBCardUv) {
    }

    /** Pre-indexed immutable entry slot inside {@link CachedSuperNodePage} for O(1) zero-alloc queries. */
    public record IndexedSuperNode(
            VclodV5Codec.PageNodeEntry entry,
            PrepackedSuperNode prepacked,
            long subCellMask64,
            long[] exactCellMask4096) {
        public IndexedSuperNode(
                VclodV5Codec.PageNodeEntry entry,
                PrepackedSuperNode prepacked,
                long subCellMask64) {
            this(entry, prepacked, subCellMask64, null);
        }
    }

    /** Cached {@code LOD 2..4} page holding raw entries, pre-packed payloads, sparse beacons, and O(1) indexes. */
    public static final class CachedSuperNodePage {
        public static final CachedSuperNodePage EMPTY =
                new CachedSuperNodePage(List.of(), List.of(), 0L, List.of());

        private final List<VclodV5Codec.PageNodeEntry> entries;
        private final List<PrepackedSuperNode> prepacked;
        private final long uvEpoch;
        private final List<VclodV5Codec.PageBeacon> beacons;
        private final PrimitiveLongObjectMap<IndexedSuperNode> byCanonicalKey;
        private final PrimitiveLongObjectMap<Integer> columnMaxDeltaPacked;

        public CachedSuperNodePage(
                List<VclodV5Codec.PageNodeEntry> entries,
                List<PrepackedSuperNode> prepacked,
                long uvEpoch,
                List<VclodV5Codec.PageBeacon> beacons) {
            this.entries = entries != null ? List.copyOf(entries) : List.of();
            this.prepacked = prepacked != null ? List.copyOf(prepacked) : List.of();
            this.uvEpoch = uvEpoch;
            this.beacons = beacons != null ? List.copyOf(beacons) : List.of();
            this.byCanonicalKey = new PrimitiveLongObjectMap<>();
            this.columnMaxDeltaPacked = new PrimitiveLongObjectMap<>();
            buildIndexes();
        }

        public CachedSuperNodePage(
                List<VclodV5Codec.PageNodeEntry> entries,
                List<PrepackedSuperNode> prepacked,
                long uvEpoch) {
            this(entries, prepacked, uvEpoch, List.of());
        }

        private void buildIndexes() {
            if (entries.isEmpty()) {
                return;
            }
            PrimitiveLongObjectMap<PrepackedSuperNode> preMap = new PrimitiveLongObjectMap<>();
            if (!prepacked.isEmpty()) {
                long[] pKeys = new long[prepacked.size()];
                Object[] pVals = new Object[prepacked.size()];
                for (int i = 0; i < prepacked.size(); i++) {
                    PrepackedSuperNode p = prepacked.get(i);
                    pKeys[i] = PackedNodeKey.stripTier(p.entry().nodeKey());
                    pVals[i] = p;
                }
                preMap.replaceAll(pKeys, pVals, prepacked.size());
            }
            int n = entries.size();
            long[] eKeys = new long[n];
            Object[] eVals = new Object[n];
            long[] colKeys = new long[n];
            int[] colMaxXz = new int[n];
            int[] colMaxY = new int[n];
            int colCount = 0;
            for (int i = 0; i < n; i++) {
                VclodV5Codec.PageNodeEntry e = entries.get(i);
                long ck = PackedNodeKey.stripTier(e.nodeKey());
                long mask64 = ClipDerivedChildBuilder.computeSubCellMask64(e);
                long[] exactMask = ClipDerivedChildBuilder.computeExactCellMask4096(e);
                eKeys[i] = ck;
                eVals[i] = new IndexedSuperNode(e, preMap.get(ck), mask64, exactMask);
                if (e.hasDeltaFields()) {
                    long colKey = packColKey(PackedNodeKey.nx(ck), PackedNodeKey.nz(ck));
                    int dxz = e.deltaXzU8() & 0xFF;
                    int dy = e.deltaYU8() & 0xFF;
                    int found = -1;
                    for (int j = 0; j < colCount; j++) {
                        if (colKeys[j] == colKey) {
                            found = j;
                            break;
                        }
                    }
                    if (found >= 0) {
                        if (dxz > colMaxXz[found]) {
                            colMaxXz[found] = dxz;
                        }
                        if (dy > colMaxY[found]) {
                            colMaxY[found] = dy;
                        }
                    } else {
                        colKeys[colCount] = colKey;
                        colMaxXz[colCount] = dxz;
                        colMaxY[colCount] = dy;
                        colCount++;
                    }
                }
            }
            byCanonicalKey.replaceAll(eKeys, eVals, n);
            if (colCount > 0) {
                Object[] packedDeltas = new Object[colCount];
                for (int i = 0; i < colCount; i++) {
                    packedDeltas[i] = (colMaxXz[i] & 0xFF) | ((colMaxY[i] & 0xFF) << 8);
                }
                columnMaxDeltaPacked.replaceAll(colKeys, packedDeltas, colCount);
            }
        }

        private static long packColKey(int nx, int nz) {
            return (((long) nx) << 32) | (nz & 0xFFFF_FFFFL);
        }

        public List<VclodV5Codec.PageNodeEntry> entries() {
            return entries;
        }

        public List<PrepackedSuperNode> prepacked() {
            return prepacked;
        }

        public long uvEpoch() {
            return uvEpoch;
        }

        public List<VclodV5Codec.PageBeacon> beacons() {
            return beacons;
        }

        /** O(1) wait-free, zero-allocation lookup by canonical (tier-stripped) node key. */
        public IndexedSuperNode findIndexed(long canonicalKey) {
            return byCanonicalKey.get(canonicalKey);
        }

        /** O(1) wait-free, zero-allocation lookup of the {@link VclodV5Codec.PageNodeEntry}. */
        public VclodV5Codec.PageNodeEntry findEntry(long canonicalKey) {
            IndexedSuperNode idx = byCanonicalKey.get(canonicalKey);
            return idx != null ? idx.entry() : null;
        }

        /** O(1) wait-free, zero-allocation lookup of the pre-packed payload. */
        public PrepackedSuperNode findPrepacked(long canonicalKey) {
            IndexedSuperNode idx = byCanonicalKey.get(canonicalKey);
            return idx != null ? idx.prepacked() : null;
        }

        /** O(1) wait-free, zero-allocation max column delta lookup across all vertical {@code ny} slices. */
        public int maxColumnDelta(int nx, int nz, boolean horizontal) {
            Integer packed = columnMaxDeltaPacked.get(packColKey(nx, nz));
            if (packed == null) {
                return 0;
            }
            int v = packed;
            return horizontal ? (v & 0xFF) : ((v >>> 8) & 0xFF);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof CachedSuperNodePage that)) {
                return false;
            }
            return uvEpoch == that.uvEpoch
                    && Objects.equals(entries, that.entries)
                    && Objects.equals(prepacked, that.prepacked)
                    && Objects.equals(beacons, that.beacons);
        }

        @Override
        public int hashCode() {
            return Objects.hash(entries, prepacked, uvEpoch, beacons);
        }
    }

    private VclodSuperNodePageCache() {
    }

    /** Atomically replaces an already-cached {@code LOD 2..4} page in-place after disk rollup (never leaves a null gap). */
    static void reloadPageInPlaceIfCached(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            int lodLevel,
            int pageX,
            int pageZ,
            VclodPyramidDiskStore.ReaderScratch scratch,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            long uvEpoch) {
        if (scope == null || store == null || scratch == null || lodLevel < 2 || lodLevel > 4) {
            return;
        }
        long pageKey = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        if (!scope.superNodePages.containsKey(pageKey)) {
            return;
        }
        List<VclodV5Codec.PageNodeEntry> decoded = List.of();
        List<VclodV5Codec.PageBeacon> beacons = List.of();
        if (store.hasPage(lodLevel, pageX, pageZ)
                && store.loadPageConcurrent(lodLevel, pageX, pageZ, scope.idResolver, null, false, scratch)
                && scratch.outcome().hit()) {
            decoded = extractCanonicalSuperNodes(scratch.decoded(), lodLevel);
            beacons = scratch.decoded().copyDecodedBeacons();
        }
        CachedSuperNodePage published = decoded.isEmpty()
                ? CachedSuperNodePage.EMPTY
                : buildPrepackedPage(decoded, beacons, uvLookup, uvEpoch);
        scope.superNodePages.put(pageKey, published);
    }

    static CachedSuperNodePage loadPage(
            VclodRegionScopeState scope,
            VclodPyramidDiskStore store,
            int lodLevel,
            int pageX,
            int pageZ,
            VclodPyramidDiskStore.ReaderScratch scratch,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            long uvEpoch,
            int camChunkX,
            int camChunkZ) {
        if (scope == null || store == null || scratch == null || lodLevel < 2 || lodLevel > 4) {
            return CachedSuperNodePage.EMPTY;
        }
        long pageKey = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        CachedSuperNodePage existing = scope.superNodePages.get(pageKey);
        if (existing != null) {
            return existing;
        }
        List<VclodV5Codec.PageNodeEntry> decoded = List.of();
        List<VclodV5Codec.PageBeacon> beacons = List.of();
        if (store.hasPage(lodLevel, pageX, pageZ)
                && store.loadPageConcurrent(lodLevel, pageX, pageZ, scope.idResolver, null, false, scratch)
                && scratch.outcome().hit()) {
            decoded = extractCanonicalSuperNodes(scratch.decoded(), lodLevel);
            beacons = scratch.decoded().copyDecodedBeacons();
        }
        CachedSuperNodePage published = decoded.isEmpty()
                ? CachedSuperNodePage.EMPTY
                : buildPrepackedPage(decoded, beacons, uvLookup, uvEpoch);
        scope.superNodePages.put(pageKey, published);
        trimIfNeeded(scope, pageKey, camChunkX, camChunkZ);
        return published;
    }

    private static CachedSuperNodePage buildPrepackedPage(
            List<VclodV5Codec.PageNodeEntry> decoded,
            List<VclodV5Codec.PageBeacon> beacons,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            long uvEpoch) {
        List<PrepackedSuperNode> prepacked = new ArrayList<>(decoded.size());
        boolean[] usedTierB = {false};
        MacroVoxelDownsampler.MaterialUvLookup trackedUv =
                SectionPayloadPacker.trackingUvLookup(uvLookup, usedTierB);
        for (VclodV5Codec.PageNodeEntry entry : decoded) {
            usedTierB[0] = false;
            PackedSectionPayload packed =
                    SectionPayloadPacker.packSuperNodeEntry(entry, trackedUv);
            if (packed.voxelQuadCount() <= 0 && packed.generalQuadCount() <= 0) {
                continue;
            }
            prepacked.add(new PrepackedSuperNode(entry, packed, usedTierB[0]));
        }
        return new CachedSuperNodePage(List.copyOf(decoded), List.copyOf(prepacked), uvEpoch, beacons);
    }

    private static List<VclodV5Codec.PageNodeEntry> extractCanonicalSuperNodes(
            VclodV5Codec.OffHeapPageDecodeScratch scratch, int targetLod) {
        int entryCount = scratch.decodedEntryCount();
        if (entryCount <= 0) {
            return List.of();
        }
        int bpCount = scratch.biomePaletteCount();
        int[] sharedPalette;
        if (bpCount <= 0) {
            sharedPalette = new int[]{0xFFFFFFFF};
        } else {
            sharedPalette = new int[bpCount];
            ByteBuffer bpBuf = scratch.biomePaletteBuffer();
            for (int b = 0; b < bpCount; b++) {
                sharedPalette[b] = bpBuf.getInt(b * Integer.BYTES);
            }
        }
        ByteBuffer vqBuf = scratch.voxelQuadBuffer();
        ByteBuffer mcBuf = scratch.macroCardBuffer();
        List<VclodV5Codec.PageNodeEntry> out = new ArrayList<>(entryCount);
        for (int i = 0; i < entryCount; i++) {
            long nk = PackedNodeKey.stripTier(scratch.entryNodeKey(i));
            if (PackedNodeKey.nodeShift(nk) <= 0) {
                continue;
            }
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
            int[] mc4 = mcCount > 0 ? new int[mcCount * MacroCard16.INT_STRIDE] : new int[0];
            if (mcCount > 0) {
                int mcOff = scratch.entryMacroCardByteOffset(i);
                for (int c = 0; c < mc4.length; c++) {
                    mc4[c] = mcBuf.getInt(mcOff + c * Integer.BYTES);
                }
            }
            byte lod = (byte) Math.clamp(scratch.entryLod(i) > 0 ? scratch.entryLod(i) : targetLod, 2, 4);
            out.add(new VclodV5Codec.PageNodeEntry(
                    nk,
                    lod,
                    (byte) scratch.entryFullOpaque8(i),
                    scratch.entryUniformLight(i),
                    scratch.entryVisibilityMask(i),
                    (short) scratch.entryMinY(i),
                    (short) scratch.entryMaxY(i),
                    vq,
                    mc4,
                    sharedPalette,
                    new byte[0],
                    false,
                    scratch.entryDeltaXzU8(i),
                    scratch.entryDeltaYU8(i),
                    scratch.entryHasDeltaFields(i)));
        }
        return out;
    }

    private static void trimIfNeeded(VclodRegionScopeState scope, long keepPageKey, int camChunkX, int camChunkZ) {
        int excess = scope.superNodePages.size() - MAX_CACHED_PAGES;
        if (excess <= 0) {
            return;
        }
        int camPx = VclodV5Codec.pageCoordFromChunk(camChunkX);
        int camPz = VclodV5Codec.pageCoordFromChunk(camChunkZ);
        long[] keysArr = scope.superNodePages.keysSnapshot();
        Long[] keys = new Long[keysArr.length];
        for (int i = 0; i < keysArr.length; i++) {
            keys[i] = keysArr[i];
        }
        Arrays.sort(keys, (a, b) -> {
            int da = Math.max(
                    Math.abs(VclodV5Codec.unpackPageX(a) - camPx),
                    Math.abs(VclodV5Codec.unpackPageZ(a) - camPz));
            int db = Math.max(
                    Math.abs(VclodV5Codec.unpackPageX(b) - camPx),
                    Math.abs(VclodV5Codec.unpackPageZ(b) - camPz));
            return Integer.compare(db, da);
        });
        int toEvict = Math.min(keys.length, Math.max(excess, 64));
        for (int i = 0; i < toEvict && scope.superNodePages.size() > MAX_CACHED_PAGES; i++) {
            long victim = keys[i];
            if (victim != keepPageKey) {
                scope.superNodePages.remove(victim);
            }
        }
    }
}
