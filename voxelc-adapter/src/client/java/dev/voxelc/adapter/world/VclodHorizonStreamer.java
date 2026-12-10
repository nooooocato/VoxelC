package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.lod.ClipmapLodManager;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.streaming.ChunkResidencyTable;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Retains and progressively streams {@code .vclod} macro-terrain columns beyond Vanilla's live
 * {@code ClientChunkCache} render distance up to {@code maxFrustumDistance} (e.g. {@code 128} chunks).
 *
 * <p>Column residency ({@code residentHorizonColumns}) is committed strictly inside real GPU upload
 * callbacks ({@link #onSectionUploadOutcome}), while dropped, arena-rejected, or evicted columns are
 * cleared and rewind the outward ring scanner so zero permanent horizon holes can ever be stranded.
 */
public final class VclodHorizonStreamer {

    /** Maximum column coordinates inspected per frame during progressive outward ring scanning. */
    private static final int MAX_COLUMNS_SCANNED_PER_FRAME = 256;

    /** Maximum cached {@code .vclod} sections queued for background packing per frame. */
    private static final int MAX_HORIZON_SECTIONS_PER_FRAME = 24;

    /** Maximum Render-Thread fallback {@code captureForLod} budget per frame on unload cache misses ({@code 0.3 ms/f}). */
    public static final long UNLOAD_CAPTURE_BUDGET_NANOS = 300_000L;

    private static final BackgroundSectionPacker.PackedSectionPayload EMPTY_HORIZON_PAYLOAD =
            new BackgroundSectionPacker.PackedSectionPayload(
                    new byte[0], 0,
                    new byte[0], new byte[0], 0,
                    new byte[0],
                    new byte[0], 0,
                    false,
                    SectionVisibilityBuilder.ALL_VISIBLE,
                    SectionMetaLayout.Stream1Bounds.EMPTY,
                    SectionMetaLayout.Stream0LayoutHints.EMPTY,
                    2);

    /** Callback used when a chunk unloads completely outside the active Clipmap horizon. */
    @FunctionalInterface
    public interface HardColumnEvictor {
        void evict(int chunkX, int chunkZ);
    }

    /** Zero-allocation predicate querying whether {@code (sx, sy, sz)} already owns a GPU section slot. */
    @FunctionalInterface
    public interface ResidentSectionPredicate {
        boolean isResident(int sx, int sy, int sz);
    }

    /** Predicate checking whether Vanilla currently has {@code (chunkX, chunkZ)} loaded as a live chunk. */
    @FunctionalInterface
    public interface LiveChunkLoadedPredicate {
        boolean isLiveChunkLoaded(int chunkX, int chunkZ);
    }

    private final Set<Long> residentHorizonColumns = new HashSet<>();
    private final Map<Long, Integer> inFlightHorizonColumns = new HashMap<>();
    private final ConcurrentLinkedQueue<Long> pendingDroppedColumns = new ConcurrentLinkedQueue<>();
    private final List<VclodCodec.RegionEntry> columnScratch = new ArrayList<>(24);

    private int scanOriginCx = Integer.MIN_VALUE;
    private int scanOriginCz = Integer.MIN_VALUE;
    private int scanMaxRadius;
    private int scanRing = 1;
    private int scanPerimeterIdx;
    private long lastBudgetFrameIndex = Long.MIN_VALUE;
    private long unloadCaptureUsedNanos;
    private int lastPrefetchCx = Integer.MIN_VALUE;
    private int lastPrefetchCz = Integer.MIN_VALUE;

    /** Resets the per-frame {@code <= 0.3 ms/f} fallback {@code captureForLod} unload budget. */
    public void beginFrame(long frameIndex) {
        if (frameIndex != lastBudgetFrameIndex) {
            lastBudgetFrameIndex = frameIndex;
            unloadCaptureUsedNanos = 0L;
        }
    }

    public boolean hasUnloadCaptureBudgetRemaining() { return unloadCaptureUsedNanos < UNLOAD_CAPTURE_BUDGET_NANOS; }
    public void recordUnloadCaptureNanos(long elapsedNanos) { if (elapsedNanos > 0L) unloadCaptureUsedNanos += elapsedNanos; }

    /** Prefetches on-disk {@code .vclod} regions in the {@code [RD-2, RD]} travel-ahead / unload-edge band. */
    public int prefetchTravelAheadRegions(
            int camCx, int camCz, int liveRdChunks, double dirX, double dirZ, VclodRegionDiskCache diskCache) {
        if (diskCache == null || liveRdChunks < 2 || !diskCache.hasAnyKnownRegions()) return 0;
        if (lastPrefetchCx != Integer.MIN_VALUE
                && Math.abs(camCx - lastPrefetchCx) < 2 && Math.abs(camCz - lastPrefetchCz) < 2) return 0;
        lastPrefetchCx = camCx; lastPrefetchCz = camCz;
        int minBand = Math.max(1, liveRdChunks - 2), maxBand = liveRdChunks + 1;
        double dirLen = Math.sqrt(dirX * dirX + dirZ * dirZ);
        double ux = dirLen > 1e-4 ? (dirX / dirLen) : 0.0, uz = dirLen > 1e-4 ? (dirZ / dirLen) : 0.0;
        int requested = 0, step = Math.max(2, VclodRegionDiskCache.REGION_SIZE_CHUNKS / 2);
        for (int r = minBand; r <= maxBand && requested < 8; r += 2) {
            for (int off = -r; off <= r && requested < 8; off += step) {
                requested += tryPrefetchRegion(camCx + r, camCz + off, ux, uz, dirLen > 1e-4, camCx, camCz, diskCache);
                requested += tryPrefetchRegion(camCx - r, camCz + off, ux, uz, dirLen > 1e-4, camCx, camCz, diskCache);
                requested += tryPrefetchRegion(camCx + off, camCz + r, ux, uz, dirLen > 1e-4, camCx, camCz, diskCache);
                requested += tryPrefetchRegion(camCx + off, camCz - r, ux, uz, dirLen > 1e-4, camCx, camCz, diskCache);
            }
        }
        return requested;
    }

    private static int tryPrefetchRegion(
            int cx, int cz, double ux, double uz, boolean directional,
            int camCx, int camCz, VclodRegionDiskCache diskCache) {
        if (directional && Math.abs((cx - camCx) * ux + (cz - camCz) * uz) < 1.0) return 0;
        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT, rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
        if (diskCache.hasRegionData(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
            diskCache.requestAsyncRegionLoad(rx, rz);
            return 1;
        }
        return 0;
    }

    /** Clears all tracked out-of-RD horizon columns and restarts progressive ring scanning. */
    public void onWorldReset() {
        pendingDroppedColumns.clear(); residentHorizonColumns.clear();
        inFlightHorizonColumns.clear(); columnScratch.clear();
        scanOriginCx = scanOriginCz = lastPrefetchCx = lastPrefetchCz = Integer.MIN_VALUE;
        scanMaxRadius = scanPerimeterIdx = 0; scanRing = 1;
        lastBudgetFrameIndex = Long.MIN_VALUE; unloadCaptureUsedNanos = 0L;
    }

    public boolean isNearRingScanPending(VclodRegionDiskCache diskCache) {
        drainPendingDrops();
        return diskCache != null && diskCache.hasAnyKnownRegions()
                && scanMaxRadius > 0 && scanRing <= Math.min(scanMaxRadius, 24);
    }

    public void onLiveChunkLoaded(int chunkX, int chunkZ) {
        drainPendingDrops();
        long colKey = ChunkResidencyTable.packColumnPos(chunkX, chunkZ);
        residentHorizonColumns.remove(colKey);
        inFlightHorizonColumns.remove(colKey);
    }

    public void onSectionDropped(int sectionX, int sectionY, int sectionZ) {
        pendingDroppedColumns.offer(ChunkResidencyTable.packColumnPos(sectionX, sectionZ));
    }

    public void onSectionUploadOutcome(
            int sectionX, int sectionY, int sectionZ, byte lodLevel, boolean uploaded, boolean empty) {
        drainPendingDrops();
        long colKey = ChunkResidencyTable.packColumnPos(sectionX, sectionZ);
        Integer inFlight = inFlightHorizonColumns.get(colKey);
        if (inFlight == null && !residentHorizonColumns.contains(colKey)) return;
        if (uploaded && !empty) {
            residentHorizonColumns.add(colKey);
            decrementInFlight(colKey, inFlight);
        } else if (empty) {
            decrementInFlight(colKey, inFlight);
        } else {
            inFlightHorizonColumns.remove(colKey);
            residentHorizonColumns.remove(colKey);
            rewindScanForColumn(sectionX, sectionZ);
        }
    }

    public void onArenaSectionEvicted(int sectionX, int sectionZ) {
        drainPendingDrops();
        long colKey = ChunkResidencyTable.packColumnPos(sectionX, sectionZ);
        if (residentHorizonColumns.remove(colKey) | (inFlightHorizonColumns.remove(colKey) != null)) {
            rewindScanForColumn(sectionX, sectionZ);
        }
    }

    public int trackedHorizonColumnCount() {
        drainPendingDrops();
        return residentHorizonColumns.size();
    }

    /**
     * Counts confirmed tracked horizon columns that currently have zero GPU-resident sections across
     * {@code [minSecY..maxSecY]} (used by {@code e2a-live} to detect permanent horizon holes).
     */
    public int countEmptyTrackedHorizonColumns(
            ResidentSectionPredicate residentPredicate, int minSecY, int maxSecY) {
        drainPendingDrops();
        if (residentPredicate == null || residentHorizonColumns.isEmpty() || maxSecY < minSecY) {
            return 0;
        }
        int holes = 0;
        for (long colKey : residentHorizonColumns) {
            int cx = (int) (colKey >>> 32);
            int cz = (int) colKey;
            boolean anyResident = false;
            for (int sy = minSecY; sy <= maxSecY; sy++) {
                if (residentPredicate.isResident(cx, sy, cz)) {
                    anyResident = true;
                    break;
                }
            }
            if (!anyResident) {
                holes++;
            }
        }
        return holes;
    }

    /**
     * Handles {@code ClientLevel.unload(LevelChunk)} at {@code @At("HEAD")}: if the unloading chunk
     * still lies inside the Clipmap horizon, retains its GPU visibility by transitioning non-air
     * sections top-down to {@code .vclod} macro {@code LOD 2..3} without pre-marking the column
     * resident until GPU upload confirms.
     */
    public void onLiveChunkUnloading(
            ClientLevel level, LevelChunk chunk, boolean horizonEnabled,
            double camX, double camY, double camZ, int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, CowSectionStreamDriver streamDriver,
            TerrainCoordinator terrainCoordinator, SectionCompileHooks sectionCompileHooks,
            ResidentSectionPredicate residentPredicate, ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache, HardColumnEvictor hardEvictor) {
        drainPendingDrops();
        int cx = chunk.getPos().x(), cz = chunk.getPos().z();
        long colKey = ChunkResidencyTable.packColumnPos(cx, cz);
        int chebXz = Math.max(Math.abs(cx - Math.floorDiv((int) Math.floor(camX), 16)),
                Math.abs(cz - Math.floorDiv((int) Math.floor(camZ), 16)));
        if (!horizonEnabled || level == null || diskCache == null || clipmapMaxLod <= 0 || chebXz > maxFrustumDistance + 2) {
            residentHorizonColumns.remove(colKey); inFlightHorizonColumns.remove(colKey);
            hardEvictor.evict(cx, cz);
            return;
        }
        terrainCoordinator.onChunkUnload(cx, cz);
        sectionCompileHooks.onChunkColumnUnload(cx, cz);
        residentHorizonColumns.remove(colKey); inFlightHorizonColumns.remove(colKey);
        ChunkResidencyTable residency = streamDriver.scheduler().residency();
        int levelMinSecY = level.getMinSectionY();
        long epoch = terrainCoordinator.worldEpoch();
        LevelChunkSection[] sections = chunk.getSections();
        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT, rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
        if (diskCache.hasRegionData(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
            diskCache.requestAsyncRegionLoad(rx, rz);
        }
        int enqueuedNonEmpty = 0;
        boolean hasResidentMacroSlot = false;
        for (int i = sections.length - 1; i >= 0; i--) {
            int sy = levelMinSecY + i;
            LevelChunkSection sec = sections[i];
            boolean hasExistingSlot = residentPredicate.isResident(cx, sy, cz);
            if (sec == null || sec.hasOnlyAir()) {
                if (hasExistingSlot) terrainCoordinator.enqueuePackedSection(cx, sy, cz, false, 0L, () -> EMPTY_HORIZON_PAYLOAD);
                continue;
            }
            long sectionKey = ChunkResidencyTable.packSectionPos(cx, sy, cz);
            double dx = (cx << 4) + 8.0 - camX, dy = (sy << 4) + 8.0 - camY, dz = (cz << 4) + 8.0 - camZ;
            byte targetLod = (byte) Math.clamp(
                    clipmapLodManager.selectLodWithHysteresis(
                            Math.hypot(dx, dz), Math.sqrt(dx * dx + dy * dy + dz * dz), -1),
                    1, clipmapMaxLod);
            int prevLod = residency.hasGpuSlot(sectionKey) ? (residency.residentLodOf(sectionKey) & 0xFF) : -1;
            if (hasExistingSlot && prevLod >= 1 && diskCache.findSectionInRam(sectionKey, (byte) prevLod) != null) {
                hasResidentMacroSlot = true; continue;
            }
            VclodCodec.RegionEntry ramCached = diskCache.findSectionInRam(sectionKey, targetLod);
            if (ramCached != null) {
                terrainCoordinator.enqueuePackedSection(cx, sy, cz, false, 0L, () -> BackgroundSectionPacker.packVclodEntry(ramCached));
                enqueuedNonEmpty++; continue;
            }
            if (!hasUnloadCaptureBudgetRemaining()) continue;
            long capStart = System.nanoTime();
            CowSectionSnapshot snapshot = CowSectionSnapshot.captureForLod(level, chunk, cx, sy, cz, targetLod, epoch, 0L);
            recordUnloadCaptureNanos(System.nanoTime() - capStart);
            if (snapshot != null && !snapshot.centerOnlyAir()) {
                terrainCoordinator.enqueuePackedSection(cx, sy, cz, false, 0L, () -> {
                    VclodCodec.RegionEntry diskHit = diskCache.findSection(sectionKey, targetLod);
                    return diskHit != null ? BackgroundSectionPacker.packVclodEntry(diskHit)
                            : CowSectionStreamDriver.buildAndCacheMacroPayload(sectionKey, targetLod, snapshot, assetContext, diskCache);
                });
                enqueuedNonEmpty++;
            } else if (hasExistingSlot) {
                terrainCoordinator.enqueuePackedSection(cx, sy, cz, false, 0L, () -> EMPTY_HORIZON_PAYLOAD);
            }
        }
        if (hasResidentMacroSlot) residentHorizonColumns.add(colKey);
        if (enqueuedNonEmpty > 0) inFlightHorizonColumns.put(colKey, enqueuedNonEmpty);
        streamDriver.onChunkUnload(cx, cz);
    }

    public int pumpOutOfRdHorizon(
            ClientLevel level, double camX, double camZ, int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache) {
        if (level == null) return 0;
        return pumpOutOfRdHorizon(level.dimensionType().hasSkyLight(),
                (cx, cz) -> level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null,
                camX, camZ, maxFrustumDistance, clipmapMaxLod, clipmapLodManager,
                terrainCoordinator, residentPredicate, diskCache);
    }

    int pumpOutOfRdHorizon(
            boolean hasSkyLight, LiveChunkLoadedPredicate liveChunkPredicate,
            double camX, double camZ, int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache) {
        drainPendingDrops();
        if (liveChunkPredicate == null || diskCache == null || clipmapMaxLod <= 0 || maxFrustumDistance <= 2) return 0;
        if (terrainCoordinator.queuedCount() >= terrainCoordinator.maxQueuedSections() / 2
                || terrainCoordinator.pendingUploadCount() >= TerrainCoordinator.MAX_PENDING_UPLOADS / 2) return 0;
        int camCx = Math.floorDiv((int) Math.floor(camX), 16), camCz = Math.floorDiv((int) Math.floor(camZ), 16);
        if (Math.abs(camCx - scanOriginCx) >= 2 || Math.abs(camCz - scanOriginCz) >= 2 || maxFrustumDistance != scanMaxRadius) {
            pruneFarHorizonColumns(camCx, camCz, maxFrustumDistance + 2);
            scanOriginCx = camCx; scanOriginCz = camCz; scanMaxRadius = maxFrustumDistance;
            scanRing = 1; scanPerimeterIdx = 0;
        }
        int scanned = 0, dispatched = 0;
        boolean ringAwaitingAsyncLoad = false;
        while (scanRing <= scanMaxRadius && scanned < MAX_COLUMNS_SCANNED_PER_FRAME && dispatched < MAX_HORIZON_SECTIONS_PER_FRAME) {
            if (scanPerimeterIdx >= scanRing * 8) {
                if (ringAwaitingAsyncLoad) { scanPerimeterIdx = 0; break; }
                scanRing++; scanPerimeterIdx = 0; continue;
            }
            int idx = scanPerimeterIdx++, sideLen = scanRing * 2;
            scanned++;
            int dx = idx < sideLen ? (-scanRing + idx) : idx < sideLen * 2 ? scanRing
                    : idx < sideLen * 3 ? (scanRing - (idx - sideLen * 2)) : -scanRing;
            int dz = idx < sideLen ? -scanRing : idx < sideLen * 2 ? (-scanRing + (idx - sideLen))
                    : idx < sideLen * 3 ? scanRing : (scanRing - (idx - sideLen * 3));
            int cx = scanOriginCx + dx, cz = scanOriginCz + dz;
            int rx = cx >> VclodRegionDiskCache.REGION_SHIFT, rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
            if (!diskCache.hasRegionData(rx, rz)) continue;
            long colKey = ChunkResidencyTable.packColumnPos(cx, cz);
            if (residentHorizonColumns.contains(colKey) || inFlightHorizonColumns.containsKey(colKey)) continue;
            if (!diskCache.isRegionLoadedInRam(rx, rz)) {
                diskCache.requestAsyncRegionLoad(rx, rz); ringAwaitingAsyncLoad = true; continue;
            }
            if (liveChunkPredicate.isLiveChunkLoaded(cx, cz)) continue;
            byte preferredLod = (byte) Math.clamp(clipmapLodManager.selectSectionLod(cx, 4, cz, -1), 1, clipmapMaxLod);
            int entryCount = diskCache.collectLoadedColumnBestLodEntries(cx, cz, preferredLod, columnScratch);
            if (entryCount <= 0 || (hasSkyLight && (columnScratch.getFirst().uniformLight() & 0xF0) == 0)) continue;
            int enqueued = 0;
            boolean alreadyResident = false;
            for (int i = 0; i < entryCount; i++) {
                VclodCodec.RegionEntry entry = columnScratch.get(i);
                int sy = ChunkResidencyTable.unpackY(entry.sectionKey());
                if (residentPredicate.isResident(cx, sy, cz)) { alreadyResident = true; continue; }
                terrainCoordinator.enqueuePackedSection(cx, sy, cz, false, 0L, () -> BackgroundSectionPacker.packVclodEntry(entry));
                enqueued++; dispatched++;
            }
            if (enqueued > 0) inFlightHorizonColumns.put(colKey, enqueued);
            else if (alreadyResident) residentHorizonColumns.add(colKey);
        }
        if (ringAwaitingAsyncLoad && scanPerimeterIdx >= scanRing * 8) scanPerimeterIdx = 0;
        return dispatched;
    }

    private void drainPendingDrops() {
        Long dropped;
        while ((dropped = pendingDroppedColumns.poll()) != null) {
            long colKey = dropped;
            boolean wasTracked = residentHorizonColumns.remove(colKey)
                    | (inFlightHorizonColumns.remove(colKey) != null);
            if (wasTracked) {
                rewindScanForColumn((int) (colKey >> 32), (int) colKey);
            }
        }
    }

    private void decrementInFlight(long colKey, Integer inFlight) {
        if (inFlight == null) {
            return;
        }
        int remaining = inFlight - 1;
        if (remaining <= 0) {
            inFlightHorizonColumns.remove(colKey);
        } else {
            inFlightHorizonColumns.put(colKey, remaining);
        }
    }

    private void rewindScanForColumn(int cx, int cz) {
        if (scanOriginCx == Integer.MIN_VALUE || scanMaxRadius <= 0) {
            return;
        }
        int ring = Math.max(Math.abs(cx - scanOriginCx), Math.abs(cz - scanOriginCz));
        if (ring >= 1 && ring <= scanMaxRadius && ring <= scanRing) {
            scanRing = ring;
            scanPerimeterIdx = 0;
        }
    }

    private void pruneFarHorizonColumns(int camCx, int camCz, int maxChebXz) {
        pruneColumnSet(residentHorizonColumns.iterator(), camCx, camCz, maxChebXz);
        pruneColumnSet(inFlightHorizonColumns.keySet().iterator(), camCx, camCz, maxChebXz);
    }

    private static void pruneColumnSet(Iterator<Long> it, int camCx, int camCz, int maxChebXz) {
        while (it.hasNext()) {
            long colKey = it.next();
            int cx = (int) (colKey >> 32);
            int cz = (int) colKey;
            if (Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz)) > maxChebXz) {
                it.remove();
            }
        }
    }
}
