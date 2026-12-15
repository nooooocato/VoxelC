package dev.voxelc.adapter.lod;

import dev.voxelc.adapter.storage.VclodRegionDiskCache;
import dev.voxelc.adapter.storage.VclodSuperNodePageCache;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.core.lod.MacroCard16;
import dev.voxelc.core.lod.MacroVoxelDownsampler;
import dev.voxelc.core.lod.PackedSectionPayload;
import dev.voxelc.core.lod.QuadtreeTileNode;
import dev.voxelc.core.lod.SectionPayloadPacker;
import dev.voxelc.core.lod.ThinShellStructureDetector;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import dev.voxelc.core.streaming.FocalZoomConeScheduler;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Stateless/scratch-backed GPU {@link SectionUploadPayload} assembler and {@code 4×4}-block
 * occupancy helper extracted from {@link RadialHorizonQuadtreeStreamer}.
 */
public final class QuadtreeSectionPayloadBuilder {

    private final List<VclodCodec.RegionEntry> columnScratch = new ArrayList<>(24);

    boolean hasLod1ColumnData(VclodRegionDiskCache diskCache, int cx, int cz) {
        return diskCache.collectLoadedColumnBestLodEntries(cx, cz, (byte) 1, 1, columnScratch) > 0;
    }

    static void collectStaleUnloadedLod0KeysOutsideRd(
            VmaRegionArena arena,
            QuadtreeTileNode tile,
            int camCx,
            int camCz,
            int liveRdChunks,
            RadialHorizonQuadtreeStreamer.LiveChunkLoadedPredicate liveChunkPredicate,
            List<Long> outKeys) {
        if (liveChunkPredicate == null || outKeys == null) {
            return;
        }
        int minY = arena.minResidentY();
        int maxY = arena.maxResidentY();
        if (maxY < minY) {
            return;
        }
        int baseCx = tile.tx << 2;
        int baseCz = tile.tz << 2;
        for (int dz = 0; dz < 4; dz++) {
            for (int dx = 0; dx < 4; dx++) {
                int cx = baseCx + dx;
                int cz = baseCz + dz;
                int cheb = Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz));
                if (cheb < liveRdChunks + 3 || liveChunkPredicate.isLiveChunkLoaded(cx, cz)) {
                    continue;
                }
                for (int sy = minY; sy <= maxY; sy++) {
                    int slot = arena.findSectionSlot(cx, sy, cz);
                    if (slot >= 0 && arena.sectionLodAtSlot(slot) == 0) {
                        outKeys.add(PackedNodeKey.packLod0(cx, sy, cz));
                    }
                }
            }
        }
    }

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
        collectLod1PayloadsForTile(
                arena, diskCache, tile, camCx, camCz, frameIndex,
                isReconcile, forceRefreshTierBCards, forceRehydrateStream1, liveChunkPredicate,
                usedTierB, outPayloads, outStaleUnloadedLod0Keys,
                camCx * 16.0 + 8.0, 64.0, camCz * 16.0 + 8.0,
                192.0, 320.0, null, true, false);
    }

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
            List<Long> outStaleUnloadedLod0Keys,
            double camX,
            double camY,
            double camZ,
            double rLiveBlocks,
            double r1Blocks,
            FocalZoomConeScheduler activeZoom,
            boolean fine1mEnabled,
            boolean fine1mVoxelQuadPaused) {
        MacroVoxelDownsampler.MaterialUvLookup uvLookup =
                SectionPayloadPacker.trackingUvLookup(diskCache.materialUvLookup(), usedTierB);
        int baseCx = tile.tx << 2;
        int baseCz = tile.tz << 2;
        int minY = arena.minResidentY();
        int maxY = arena.maxResidentY();
        int projectedFine1mSlots = arena.residentFine1mSlots();
        boolean tileAllowFine1m = fine1mEnabled && !fine1mVoxelQuadPaused
                && projectedFine1mSlots < ThinShellStructureDetector.MAX_RESIDENT_FINE_1M_SLOTS
                && isTileEligibleForFine1m(tile, camX, camZ, rLiveBlocks, r1Blocks, activeZoom);
        for (int dz = 0; dz < 4; dz++) {
            for (int dx = 0; dx < 4; dx++) {
                int cx = baseCx + dx;
                int cz = baseCz + dz;
                boolean liveChunk = liveChunkPredicate != null && liveChunkPredicate.isLiveChunkLoaded(cx, cz);
                int highestResidentLod0Sy = Integer.MIN_VALUE;
                if (liveChunk && maxY >= minY) {
                    for (int sy = maxY; sy >= minY; sy--) {
                        int slot = arena.findSectionSlot(cx, sy, cz);
                        if (slot >= 0 && arena.sectionLodAtSlot(slot) == 0) {
                            highestResidentLod0Sy = sy;
                            break;
                        }
                    }
                }
                int count = diskCache.collectLoadedColumnBestLodEntries(cx, cz, (byte) 1, 1, columnScratch);
                long replacedSyMask = 0L;
                for (int i = 0; i < count; i++) {
                    VclodCodec.RegionEntry entry = columnScratch.get(i);
                    int sy = PackedNodeKey.ny(entry.sectionKey());
                    if (liveChunk && highestResidentLod0Sy != Integer.MIN_VALUE && sy <= highestResidentLod0Sy) {
                        continue; // Never upload underground/covered LOD 1 boxes under an already-resident live LOD 0 column!
                    }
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
                    boolean fallbackStream0Glass = entry.macroCards16().length > 0
                            && (arena.generalPoolUtilizationPct() >= 85
                                    || (existingSlot >= 0 && arena.isSlotNeedingP0Stream0Fallback(existingSlot)));
                    VclodCodec.RegionEntry uploadEntry = fallbackStream0Glass
                            ? withStream0GlassFallback(entry)
                            : entry;
                    boolean allowFine1m = tileAllowFine1m
                            && uploadEntry.fine1m()
                            && projectedFine1mSlots < ThinShellStructureDetector.MAX_RESIDENT_FINE_1M_SLOTS;
                    PackedSectionPayload packed =
                            BackgroundSectionPacker.packVclodEntry(uploadEntry, uvLookup, allowFine1m);
                    if (packed.voxelQuadCount() <= 0 && packed.generalQuadCount() <= 0) {
                        continue;
                    }
                    if (packed.fine1mCells()) {
                        projectedFine1mSlots++;
                    }
                    outPayloads.add(toUploadPayload(cx, sy, cz, 0, 1, packed, camCx, camCz, frameIndex));
                    if (sy >= -32 && sy < 32) {
                        replacedSyMask |= (1L << (sy + 32));
                    }
                }
                if (liveChunk && highestResidentLod0Sy != Integer.MIN_VALUE
                        && outStaleUnloadedLod0Keys != null && maxY >= minY) {
                    for (int sy = minY; sy <= highestResidentLod0Sy; sy++) {
                        int slot = arena.findSectionSlot(cx, sy, cz);
                        if (slot >= 0 && arena.sectionLodAtSlot(slot) == 1) {
                            outStaleUnloadedLod0Keys.add(PackedNodeKey.packLod0(cx, sy, cz));
                        }
                    }
                }
                int liveRdChunks = Math.max(2, (int) Math.round(rLiveBlocks / 16.0));
                int colCheb = Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz));
                int rx = cx >> 3;
                int rz = cz >> 3;
                boolean regionDirty = diskCache.isRegionDirty(rx, rz);
                boolean allowStalePastRdRetire = colCheb >= liveRdChunks + 3
                        && (!diskCache.hasLod1RegionData(rx, rz)
                                || (diskCache.isRegionLoadedInRam(rx, rz) && !regionDirty));
                // While a dirty region is still receiving LANE_CODEC sections within RD+2, only
                // overwrite sections whose LOD 1 actually arrived; never prematurely wipe sibling
                // un-replaced LOD 0 sections into fragmented holes.
                boolean canRetireUnreplacedLod0 = allowStalePastRdRetire || (count > 0 && !regionDirty);
                if (canRetireUnreplacedLod0
                        && outStaleUnloadedLod0Keys != null && !liveChunk && maxY >= minY) {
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

    private static boolean isTileEligibleForFine1m(
            QuadtreeTileNode tile,
            double camX,
            double camZ,
            double rLiveBlocks,
            double r1Blocks,
            FocalZoomConeScheduler activeZoom) {
        double distM = Math.sqrt(tile.nearestDistSqMeters(camX, camZ));
        double innerMax = Math.min(rLiveBlocks + ThinShellStructureDetector.FINE_1M_BUFFER_ABOVE_LIVE_METERS, r1Blocks);
        if (distM <= innerMax && distM < r1Blocks) {
            return true;
        }
        if (activeZoom != null) {
            return activeZoom.isTileInsideFine1mSpyglassCone(
                    tile.minWorldX(), tile.minWorldZ(), tile.maxWorldX(), tile.maxWorldZ(),
                    tile.minWorldY, tile.maxWorldY);
        }
        return false;
    }

    private static VclodCodec.RegionEntry withStream0GlassFallback(VclodCodec.RegionEntry entry) {
        int[] glassQuads = MacroCard16.synthesizeStream0GlassQuadsFromP0Cards(
                entry.macroCards16(), entry.lodLevel() & 0xFF, entry.packedVoxelQuads());
        return new VclodCodec.RegionEntry(
                entry.sectionKey(), entry.lodLevel(), entry.visibilityMask(), entry.uniformLight(),
                glassQuads, entry.biomePalette(), new int[0], entry.octantFullOpaque8(),
                entry.volumetricSidecar(), entry.fine1m());
    }

    public static List<SectionUploadPayload> buildSuperNodePayloads(
            VclodSuperNodePageCache.CachedSuperNodePage cachedPage,
            QuadtreeTileNode tile,
            VclodRegionDiskCache diskCache,
            int camCx,
            int camCz,
            long frameIndex) {
        return buildSuperNodePayloads(cachedPage, tile, diskCache, camCx, camCz, frameIndex, true);
    }

    public static List<SectionUploadPayload> buildSuperNodePayloads(
            VclodSuperNodePageCache.CachedSuperNodePage cachedPage,
            QuadtreeTileNode tile,
            VclodRegionDiskCache diskCache,
            int camCx,
            int camCz,
            long frameIndex,
            boolean allowLod2P3) {
        if (cachedPage == null || cachedPage.entries().isEmpty()) {
            tile.usedTierBCardUv = false;
            return List.of();
        }
        if (allowLod2P3 && cachedPage.uvEpoch() == diskCache.materialUvEpoch() && !tile.needsTierBCardRefresh) {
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
        return buildSuperNodePayloads(cachedPage.entries(), tile, diskCache, camCx, camCz, frameIndex, allowLod2P3);
    }

    static List<SectionUploadPayload> buildSuperNodePayloads(
            List<VclodV5Codec.PageNodeEntry> pageEntries,
            QuadtreeTileNode tile,
            VclodRegionDiskCache diskCache,
            int camCx,
            int camCz,
            long frameIndex,
            boolean allowLod2P3) {
        if (pageEntries == null || pageEntries.isEmpty()) {
            tile.usedTierBCardUv = false;
            return List.of();
        }
        boolean[] usedTierB = {false};
        MacroVoxelDownsampler.MaterialUvLookup uvLookup =
                SectionPayloadPacker.trackingUvLookup(diskCache.materialUvLookup(), usedTierB);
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
            PackedSectionPayload packed =
                    BackgroundSectionPacker.packSuperNodeEntry(entry, uvLookup, allowLod2P3);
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

    static SectionUploadPayload toUploadPayload(
            int sx,
            int sy,
            int sz,
            int nodeShift,
            int lodLevel,
            PackedSectionPayload packed,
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
                .fine1mCells(packed.fine1mCells())
                .p0GeneralQuadCount(packed.p0GeneralQuadCount())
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

    static boolean isTileInFrustum(
            QuadtreeTileNode tile, float[] frustumPlanes, double camX, double camY, double camZ) {
        if (frustumPlanes == null || frustumPlanes.length < SectionFrustumCuller.FRUSTUM_PLANE_FLOATS) {
            return true;
        }
        return SectionFrustumCuller.intersectsRelativeAabb(
                frustumPlanes,
                (float) (tile.minWorldX() - camX),
                (float) (tile.minWorldY - camY),
                (float) (tile.minWorldZ() - camZ),
                (float) (tile.maxWorldX() - camX),
                (float) (tile.maxWorldY - camY),
                (float) (tile.maxWorldZ() - camZ));
    }
}
