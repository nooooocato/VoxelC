package dev.voxelc.adapter.world;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.lod.MacroVoxelDownsampler;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Stateless/scratch-backed GPU {@link SectionUploadPayload} assembler and {@code 4×4}-block
 * occupancy helper extracted from {@link RadialHorizonQuadtreeStreamer}.
 */
final class QuadtreeSectionPayloadBuilder {

    private final List<VclodCodec.RegionEntry> columnScratch = new ArrayList<>(24);

    void collectLod1PayloadsForTile(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            QuadtreeTileNode tile,
            int camCx,
            int camCz,
            long frameIndex,
            boolean isReconcile,
            boolean forceRefreshTierBCards,
            boolean forceRehydrateStream1,
            RadialHorizonQuadtreeStreamer.LiveChunkLoadedPredicate liveChunkPredicate,
            boolean[] usedTierB,
            List<SectionUploadPayload> outPayloads,
            List<Long> outStaleUnloadedLod0Keys) {
        MacroVoxelDownsampler.MaterialUvLookup uvLookup =
                trackingUvLookup(diskCache.materialUvLookup(), usedTierB);
        int baseCx = tile.tx << 2;
        int baseCz = tile.tz << 2;
        int minY = arena.minResidentY();
        int maxY = arena.maxResidentY();
        for (int dz = 0; dz < 4; dz++) {
            for (int dx = 0; dx < 4; dx++) {
                int cx = baseCx + dx;
                int cz = baseCz + dz;
                boolean liveChunk = liveChunkPredicate != null && liveChunkPredicate.isLiveChunkLoaded(cx, cz);
                int count = diskCache.collectLoadedColumnBestLodEntries(cx, cz, (byte) 1, 1, columnScratch);
                long replacedSyMask = 0L;
                for (int i = 0; i < count; i++) {
                    VclodCodec.RegionEntry entry = columnScratch.get(i);
                    int sy = VclodCodec.unpackV4Y(entry.sectionKey());
                    int existingSlot = arena.findSectionSlot(cx, sy, cz);
                    if (existingSlot >= 0 && arena.sectionLodAtSlot(existingSlot) == 0 && liveChunk) {
                        continue; // Never overwrite a currently live-loaded Vanilla LOD 0 section!
                    }
                    if (isReconcile && existingSlot >= 0) {
                        boolean downgradeUnloadedLod0 = !liveChunk && arena.sectionLodAtSlot(existingSlot) == 0;
                        boolean refreshTierB = forceRefreshTierBCards && entry.macroCards16().length > 0;
                        boolean rehydrateStream1 = forceRehydrateStream1 && arena.isStream1Stripped(existingSlot);
                        if (!downgradeUnloadedLod0 && !refreshTierB && !rehydrateStream1) {
                            continue;
                        }
                    }
                    BackgroundSectionPacker.PackedSectionPayload packed =
                            BackgroundSectionPacker.packVclodEntry(entry, uvLookup);
                    if (packed.voxelQuadCount() <= 0 && packed.generalQuadCount() <= 0) {
                        continue;
                    }
                    outPayloads.add(toUploadPayload(cx, sy, cz, 0, 1, packed, camCx, camCz, frameIndex));
                    if (sy >= -32 && sy < 32) {
                        replacedSyMask |= (1L << (sy + 32));
                    }
                }
                if (count > 0 && outStaleUnloadedLod0Keys != null && !liveChunk && maxY >= minY) {
                    for (int sy = minY; sy <= maxY; sy++) {
                        if (sy >= -32 && sy < 32 && ((replacedSyMask >>> (sy + 32)) & 1L) != 0L) {
                            continue;
                        }
                        int slot = arena.findSectionSlot(cx, sy, cz);
                        if (slot >= 0 && arena.sectionLodAtSlot(slot) == 0) {
                            outStaleUnloadedLod0Keys.add(PackedNodeKey.packLod0(cx, sy, cz));
                        }
                    }
                }
            }
        }
    }

    static List<SectionUploadPayload> buildSuperNodePayloads(
            VclodSuperNodePageCache.CachedSuperNodePage cachedPage,
            QuadtreeTileNode tile,
            VclodRegionDiskCache diskCache,
            int camCx,
            int camCz,
            long frameIndex) {
        if (cachedPage == null || cachedPage.entries().isEmpty()) {
            tile.usedTierBCardUv = false;
            return List.of();
        }
        if (cachedPage.uvEpoch() == diskCache.materialUvEpoch() && !tile.needsTierBCardRefresh) {
            List<SectionUploadPayload> out = new ArrayList<>(4);
            boolean usedTierB = false;
            int minY = Short.MAX_VALUE;
            int maxY = Short.MIN_VALUE;
            for (VclodSuperNodePageCache.PrepackedSuperNode pre : cachedPage.prepacked()) {
                VclodV5Codec.PageNodeEntry entry = pre.entry();
                long nk = entry.nodeKey();
                int shift = PackedNodeKey.nodeShift(nk);
                if (shift != tile.level) {
                    continue;
                }
                int ox = PackedNodeKey.originSectionX(nk);
                int oz = PackedNodeKey.originSectionZ(nk);
                if ((ox >> tile.level) != tile.tx || (oz >> tile.level) != tile.tz) {
                    continue;
                }
                usedTierB |= pre.usedTierBCardUv();
                minY = Math.min(minY, entry.minWorldY());
                maxY = Math.max(maxY, entry.maxWorldY());
                out.add(toUploadPayload(
                        ox, PackedNodeKey.originSectionY(nk), oz, shift, tile.level, pre.packed(),
                        camCx, camCz, frameIndex));
            }
            tile.usedTierBCardUv = usedTierB;
            if (minY <= maxY) {
                tile.minWorldY = (short) minY;
                tile.maxWorldY = (short) maxY;
            }
            return out;
        }
        return buildSuperNodePayloads(cachedPage.entries(), tile, diskCache, camCx, camCz, frameIndex);
    }

    static List<SectionUploadPayload> buildSuperNodePayloads(
            List<VclodV5Codec.PageNodeEntry> pageEntries,
            QuadtreeTileNode tile,
            VclodRegionDiskCache diskCache,
            int camCx,
            int camCz,
            long frameIndex) {
        if (pageEntries == null || pageEntries.isEmpty()) {
            tile.usedTierBCardUv = false;
            return List.of();
        }
        boolean[] usedTierB = {false};
        MacroVoxelDownsampler.MaterialUvLookup uvLookup =
                trackingUvLookup(diskCache.materialUvLookup(), usedTierB);
        List<SectionUploadPayload> out = new ArrayList<>(4);
        int minY = Short.MAX_VALUE;
        int maxY = Short.MIN_VALUE;
        for (VclodV5Codec.PageNodeEntry entry : pageEntries) {
            long nk = entry.nodeKey();
            int shift = PackedNodeKey.nodeShift(nk);
            if (shift != tile.level) {
                continue;
            }
            int ox = PackedNodeKey.originSectionX(nk);
            int oz = PackedNodeKey.originSectionZ(nk);
            if ((ox >> tile.level) != tile.tx || (oz >> tile.level) != tile.tz) {
                continue;
            }
            BackgroundSectionPacker.PackedSectionPayload packed =
                    BackgroundSectionPacker.packSuperNodeEntry(entry, uvLookup);
            if (packed.voxelQuadCount() <= 0 && packed.generalQuadCount() <= 0) {
                continue;
            }
            minY = Math.min(minY, entry.minWorldY());
            maxY = Math.max(maxY, entry.maxWorldY());
            out.add(toUploadPayload(
                    ox, PackedNodeKey.originSectionY(nk), oz, shift, tile.level, packed, camCx, camCz, frameIndex));
        }
        tile.usedTierBCardUv = usedTierB[0];
        if (minY <= maxY) {
            tile.minWorldY = (short) minY;
            tile.maxWorldY = (short) maxY;
        }
        return out;
    }

    static MacroVoxelDownsampler.MaterialUvLookup trackingUvLookup(
            MacroVoxelDownsampler.MaterialUvLookup raw, boolean[] usedTierBFlag) {
        if (raw == null) {
            return null;
        }
        return (matId, outUv4) -> {
            boolean ok = raw.resolveAtlasUv(matId, outUv4);
            if (ok && (outUv4[0] != 0.0f || outUv4[1] != 0.0f || outUv4[2] != 1.0f || outUv4[3] != 1.0f)) {
                usedTierBFlag[0] = true;
            }
            return ok;
        };
    }

    static SectionUploadPayload toUploadPayload(
            int sx,
            int sy,
            int sz,
            int nodeShift,
            int lodLevel,
            BackgroundSectionPacker.PackedSectionPayload packed,
            int camCx,
            int camCz,
            long frameIndex) {
        ByteBuffer vqBuf = ByteBuffer.wrap(packed.voxelQuads()).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer gqBuf = ByteBuffer.wrap(packed.generalQuads()).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer bpBuf = packed.biomePaletteBytes() > 0
                ? ByteBuffer.wrap(packed.biomePalette(), 0, packed.biomePaletteBytes()).order(ByteOrder.LITTLE_ENDIAN)
                : null;
        return SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(sx, sy, sz),
                        frameIndex,
                        _ -> true,
                        k -> Math.max(Math.abs(k.sx() - camCx), Math.abs(k.sz() - camCz)))
                .nodeShift(nodeShift)
                .lodLevel(lodLevel)
                .voxelQuads(vqBuf, packed.voxelQuadCount())
                .generalQuads(gqBuf, packed.generalQuadCount())
                .biomePalette(bpBuf)
                .hasTranslucent(packed.hasTranslucent())
                .visibilityMask(packed.visibilityMask())
                .stream1Bounds(packed.stream1Bounds())
                .stream0Hints(packed.stream0Hints())
                .build();
    }

    static boolean hasAnyLiveChunkInBlock4(
            int tx4, int tz4, RadialHorizonQuadtreeStreamer.LiveChunkLoadedPredicate predicate) {
        if (predicate == null) {
            return false;
        }
        int baseCx = tx4 << 2;
        int baseCz = tz4 << 2;
        for (int dz = 0; dz < 4; dz++) {
            for (int dx = 0; dx < 4; dx++) {
                if (predicate.isLiveChunkLoaded(baseCx + dx, baseCz + dz)) {
                    return true;
                }
            }
        }
        return false;
    }

    static long[] collectNonLod0KeysInBlock4(VmaRegionArena arena, int tx4, int tz4) {
        int minY = arena.minResidentY();
        int maxY = arena.maxResidentY();
        if (maxY < minY) {
            return QuadtreeTileNode.EMPTY_LONGS;
        }
        List<Long> keys = new ArrayList<>(32);
        int baseCx = tx4 << 2;
        int baseCz = tz4 << 2;
        for (int dz = 0; dz < 4; dz++) {
            for (int dx = 0; dx < 4; dx++) {
                int cx = baseCx + dx;
                int cz = baseCz + dz;
                for (int sy = minY; sy <= maxY; sy++) {
                    int slot = arena.findSectionSlot(cx, sy, cz);
                    if (slot >= 0) {
                        if (arena.sectionLodAtSlot(slot) == 0) {
                            return null; // Live LOD 0 present -> abort coarsening!
                        }
                        keys.add(PackedNodeKey.packLod0(cx, sy, cz));
                    }
                }
            }
        }
        long[] arr = new long[keys.size()];
        for (int i = 0; i < keys.size(); i++) {
            arr[i] = keys.get(i);
        }
        return arr;
    }
}
