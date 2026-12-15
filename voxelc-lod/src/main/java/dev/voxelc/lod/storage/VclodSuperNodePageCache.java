package dev.voxelc.lod.storage;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.lod.VclodV5Codec;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Tier-separated off-heap-to-RAM decoder, background GPU payload pre-packer, and bounded cache
 * manager for canonical {@code nodeShift > 0} {@code LOD 2..4} super-node pages ({@code 64 m / 128 m / 256 m}).
 *
 * <p>Decodes and pre-packs a single {@code (lod, pageX, pageZ)} page directly on the read-only
 * decoder thread so the Render Thread consumes ready-to-upload {@link PackedSectionPayload}
 * arrays in O(1) without touching {@code LOD 1} or expanding {@code MacroCard16} on the frame thread.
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

    /** Cached {@code LOD 2..4} page holding raw entries, pre-packed payloads, and sparse horizon beacons. */
    public record CachedSuperNodePage(
            List<VclodV5Codec.PageNodeEntry> entries,
            List<PrepackedSuperNode> prepacked,
            long uvEpoch,
            List<VclodV5Codec.PageBeacon> beacons) {
        public CachedSuperNodePage {
            beacons = beacons != null ? List.copyOf(beacons) : List.of();
        }

        public CachedSuperNodePage(
                List<VclodV5Codec.PageNodeEntry> entries,
                List<PrepackedSuperNode> prepacked,
                long uvEpoch) {
            this(entries, prepacked, uvEpoch, List.of());
        }

        public static final CachedSuperNodePage EMPTY = new CachedSuperNodePage(List.of(), List.of(), 0L, List.of());
    }

    private VclodSuperNodePageCache() {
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
        List<Long> keys = new ArrayList<>(scope.superNodePages.keySet());
        keys.sort((a, b) -> {
            int da = Math.max(
                    Math.abs(VclodV5Codec.unpackPageX(a) - camPx),
                    Math.abs(VclodV5Codec.unpackPageZ(a) - camPz));
            int db = Math.max(
                    Math.abs(VclodV5Codec.unpackPageX(b) - camPx),
                    Math.abs(VclodV5Codec.unpackPageZ(b) - camPz));
            return Integer.compare(db, da);
        });
        int toEvict = Math.min(keys.size(), Math.max(excess, 64));
        for (int i = 0; i < toEvict && scope.superNodePages.size() > MAX_CACHED_PAGES; i++) {
            long victim = keys.get(i);
            if (victim != keepPageKey) {
                scope.superNodePages.remove(victim);
            }
        }
    }
}
