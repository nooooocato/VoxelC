package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.lod.ClipmapLodManager;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.streaming.ChunkResidencyTable;
import dev.voxelc.core.streaming.MpscSectionDropRing;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Retains and progressively streams {@code .vclod} macro-terrain columns beyond Vanilla's live
 * {@code ClientChunkCache} render distance up to {@code maxFrustumDistance} (e.g. {@code 128} chunks),
 * with atomic GPU-commit handoff to live {@code LOD 0} (zero empty loading moat on revisit and {@code /tp}).
 *
 * <p>Uses a flat primitive open-addressed column table + lock-free {@link MpscSectionDropRing}
 * for zero steady-state heap allocations.
 */
public final class VclodHorizonStreamer {

    private static final int MAX_COLUMNS_SCANNED_PER_FRAME = 256;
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

    /** Predicate checking whether section index {@code i} of an unloading chunk is null or all-air. */
    @FunctionalInterface
    interface SectionAirPredicate {
        boolean isAir(int sectionIndex);
    }

    /** Supplier capturing a COW snapshot for section {@code (sy, targetLod)} during chunk unload. */
    @FunctionalInterface
    interface UnloadSnapshotCapture {
        CowSectionSnapshot capture(int sy, byte targetLod);
    }

    private final HorizonColumnTable columns = new HorizonColumnTable(512);
    private final MpscSectionDropRing pendingDrops = new MpscSectionDropRing();
    private final MpscSectionDropRing.DropConsumer dropConsumer = this::applyDroppedColumn;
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

    public boolean hasUnloadCaptureBudgetRemaining() {
        return unloadCaptureUsedNanos < UNLOAD_CAPTURE_BUDGET_NANOS;
    }

    public void recordUnloadCaptureNanos(long elapsedNanos) {
        if (elapsedNanos > 0L) {
            unloadCaptureUsedNanos += elapsedNanos;
        }
    }

    /** Prefetches on-disk {@code .vclod} regions in the {@code [RD-2, RD]} travel-ahead / unload-edge band. */
    public int prefetchTravelAheadRegions(
            int camCx, int camCz, int liveRdChunks, double dirX, double dirZ, VclodRegionDiskCache diskCache) {
        if (diskCache == null || liveRdChunks < 2 || !diskCache.hasAnyKnownRegions()) {
            return 0;
        }
        if (lastPrefetchCx != Integer.MIN_VALUE
                && Math.abs(camCx - lastPrefetchCx) < 2 && Math.abs(camCz - lastPrefetchCz) < 2) {
            return 0;
        }
        lastPrefetchCx = camCx;
        lastPrefetchCz = camCz;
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
        if (directional && Math.abs((cx - camCx) * ux + (cz - camCz) * uz) < 1.0) {
            return 0;
        }
        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT, rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
        if (diskCache.hasRegionData(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
            diskCache.requestAsyncRegionLoad(rx, rz);
            return 1;
        }
        return 0;
    }

    /** Clears all tracked horizon columns and restarts progressive ring scanning. */
    public void onWorldReset() {
        pendingDrops.drain(dropConsumer);
        columns.clear();
        columnScratch.clear();
        scanOriginCx = scanOriginCz = lastPrefetchCx = lastPrefetchCz = Integer.MIN_VALUE;
        scanMaxRadius = scanPerimeterIdx = 0;
        scanRing = 1;
        lastBudgetFrameIndex = Long.MIN_VALUE;
        unloadCaptureUsedNanos = 0L;
    }

    public boolean isNearRingScanPending(VclodRegionDiskCache diskCache) {
        drainPendingDrops();
        return diskCache != null && diskCache.hasAnyKnownRegions()
                && scanMaxRadius > 0 && scanRing <= Math.min(scanMaxRadius, 24);
    }

    /**
     * Records that Vanilla loaded chunk {@code (chunkX, chunkZ)} into {@code ClientChunkCache}.
     * Never evicts or untrack-drops an active {@code .vclod} proxy here; retirement waits
     * strictly for confirmed GPU upload of replacement live {@code LOD 0} section slots.
     */
    public void onLiveChunkLoaded(int chunkX, int chunkZ) {
        drainPendingDrops();
        columns.markLiveLoaded(ChunkResidencyTable.packColumnPos(chunkX, chunkZ));
    }

    /** Clears all horizon tracking when a column is hard-evicted outside the horizon. */
    public void onHorizonColumnHardEvicted(int chunkX, int chunkZ) {
        drainPendingDrops();
        columns.remove(ChunkResidencyTable.packColumnPos(chunkX, chunkZ));
    }

    public void onSectionDropped(int sectionX, int sectionY, int sectionZ) {
        pendingDrops.offer(ChunkResidencyTable.packColumnPos(sectionX, sectionZ), 0L, 0);
    }

    public void onSectionUploadOutcome(
            int sectionX, int sectionY, int sectionZ, byte lodLevel, boolean uploaded, boolean empty) {
        drainPendingDrops();
        long colKey = ChunkResidencyTable.packColumnPos(sectionX, sectionZ);
        long secBit = sectionBit(sectionY);
        if (lodLevel == 0) {
            if (uploaded && !empty) {
                columns.onLiveLod0SectionCommitted(colKey, secBit);
            } else if (empty) {
                columns.onLiveSectionEmpty(colKey, secBit);
            }
            return;
        }

        int slot = columns.findSlot(colKey);
        if (slot < 0) {
            return;
        }
        if ((columns.flags[slot] & HorizonColumnTable.FLAG_LIVE_COMMITTED) != 0) {
            columns.decrementInFlightAtSlot(slot);
            return;
        }
        if ((columns.flags[slot] & HorizonColumnTable.FLAG_RESIDENT) == 0 && columns.inFlight[slot] <= 0) {
            return;
        }
        if (uploaded && !empty) {
            columns.promoteHorizonSectionAtSlot(slot, secBit);
            columns.decrementInFlightAtSlot(slot);
        } else if (empty) {
            columns.decrementInFlightAtSlot(slot);
        } else {
            columns.clearHorizonAtSlot(slot);
            rewindScanForColumn(sectionX, sectionZ);
        }
    }

    public void onArenaSectionEvicted(int sectionX, int sectionZ) {
        drainPendingDrops();
        long colKey = ChunkResidencyTable.packColumnPos(sectionX, sectionZ);
        if (columns.clearHorizonIfTracked(colKey)) {
            rewindScanForColumn(sectionX, sectionZ);
        }
    }

    void markHorizonSectionResidentForTest(int sx, int sy, int sz) {
        long colKey = ChunkResidencyTable.packColumnPos(sx, sz);
        columns.setHorizonResidentMask(colKey, sectionBit(sy));
    }

    public int trackedHorizonColumnCount() {
        drainPendingDrops();
        return columns.residentCount();
    }

    /**
     * Counts confirmed tracked horizon columns that currently have zero GPU-resident sections across
     * {@code [minSecY..maxSecY]} (used by {@code e2a-live} to detect permanent horizon holes).
     */
    public int countEmptyTrackedHorizonColumns(
            ResidentSectionPredicate residentPredicate, int minSecY, int maxSecY) {
        drainPendingDrops();
        if (residentPredicate == null || columns.residentCount() == 0 || maxSecY < minSecY) {
            return 0;
        }
        return columns.countEmptyResidentColumns(residentPredicate, minSecY, maxSecY);
    }

    /**
     * Handles {@code ClientLevel.unload(LevelChunk)} at {@code @At("HEAD")}: preserves existing
     * GPU-resident slots when {@code 0.3 ms/f} unload budget is exhausted and rewinds disk retries
     * so zero permanent horizon holes are stranded.
     */
    public void onLiveChunkUnloading(
            ClientLevel level, LevelChunk chunk, boolean horizonEnabled,
            double camX, double camY, double camZ, int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, CowSectionStreamDriver streamDriver,
            TerrainCoordinator terrainCoordinator, SectionCompileHooks sectionCompileHooks,
            ResidentSectionPredicate residentPredicate, ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache, HardColumnEvictor hardEvictor) {
        if (chunk == null) {
            return;
        }
        int cx = chunk.getPos().x(), cz = chunk.getPos().z();
        if (level == null) {
            drainPendingDrops();
            columns.remove(ChunkResidencyTable.packColumnPos(cx, cz));
            hardEvictor.evict(cx, cz);
            return;
        }
        LevelChunkSection[] sections = chunk.getSections();
        int levelMinSecY = level.getMinSectionY();
        long epoch = terrainCoordinator.worldEpoch();
        onLiveChunkUnloading(
                cx, cz, levelMinSecY, sections.length,
                idx -> sections[idx] == null || sections[idx].hasOnlyAir(),
                (sy, targetLod) -> CowSectionSnapshot.captureForLod(level, chunk, cx, sy, cz, targetLod, epoch, 0L),
                horizonEnabled, camX, camY, camZ, maxFrustumDistance, clipmapMaxLod,
                clipmapLodManager, streamDriver, terrainCoordinator, sectionCompileHooks,
                residentPredicate, assetContext, diskCache, hardEvictor);
    }

    void onLiveChunkUnloading(
            int cx, int cz, int levelMinSecY, int sectionCount,
            SectionAirPredicate isSectionAir, UnloadSnapshotCapture snapshotCapture,
            boolean horizonEnabled, double camX, double camY, double camZ,
            int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, CowSectionStreamDriver streamDriver,
            TerrainCoordinator terrainCoordinator, SectionCompileHooks sectionCompileHooks,
            ResidentSectionPredicate residentPredicate, ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache, HardColumnEvictor hardEvictor) {
        drainPendingDrops();
        long colKey = ChunkResidencyTable.packColumnPos(cx, cz);
        int chebXz = Math.max(Math.abs(cx - Math.floorDiv((int) Math.floor(camX), 16)),
                Math.abs(cz - Math.floorDiv((int) Math.floor(camZ), 16)));
        if (!horizonEnabled || diskCache == null || clipmapMaxLod <= 0 || chebXz > maxFrustumDistance + 2) {
            columns.remove(colKey);
            hardEvictor.evict(cx, cz);
            return;
        }
        terrainCoordinator.onChunkUnload(cx, cz);
        sectionCompileHooks.onChunkColumnUnload(cx, cz);
        columns.clearLiveAndHorizon(colKey);
        ChunkResidencyTable residency = streamDriver.scheduler().residency();
        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT, rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
        boolean hasRegionData = diskCache.hasRegionData(rx, rz);
        if (hasRegionData && !diskCache.isRegionLoadedInRam(rx, rz)) {
            diskCache.requestAsyncRegionLoad(rx, rz);
        }
        int enqueuedNonEmpty = 0;
        long preservedResidentMask = 0L;
        boolean needScanRewind = false;
        for (int i = sectionCount - 1; i >= 0; i--) {
            int sy = levelMinSecY + i;
            boolean hasExistingSlot = residentPredicate.isResident(cx, sy, cz);
            if (isSectionAir.isAir(i)) {
                if (hasExistingSlot) {
                    terrainCoordinator.enqueuePackedSection(cx, sy, cz, false, 0L, () -> EMPTY_HORIZON_PAYLOAD);
                }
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
                preservedResidentMask |= sectionBit(sy);
                continue;
            }
            VclodCodec.RegionEntry ramCached = diskCache.findSectionInRam(sectionKey, targetLod);
            if (ramCached != null) {
                terrainCoordinator.enqueuePackedSection(
                        cx, sy, cz, false, 0L, () -> BackgroundSectionPacker.packVclodEntry(ramCached));
                enqueuedNonEmpty++;
                continue;
            }
            if (!hasUnloadCaptureBudgetRemaining()) {
                if (hasExistingSlot) {
                    preservedResidentMask |= sectionBit(sy);
                } else if (hasRegionData) {
                    needScanRewind = true;
                }
                continue;
            }
            long capStart = System.nanoTime();
            CowSectionSnapshot snapshot = snapshotCapture.capture(sy, targetLod);
            recordUnloadCaptureNanos(System.nanoTime() - capStart);
            if (snapshot != null && !snapshot.centerOnlyAir()) {
                terrainCoordinator.enqueuePackedSection(cx, sy, cz, false, 0L, () -> {
                    VclodCodec.RegionEntry diskHit = diskCache.findSection(sectionKey, targetLod);
                    return diskHit != null ? BackgroundSectionPacker.packVclodEntry(diskHit)
                            : CowSectionStreamDriver.buildAndCacheMacroPayload(
                                    sectionKey, targetLod, snapshot, assetContext, diskCache);
                });
                enqueuedNonEmpty++;
            } else if (hasExistingSlot) {
                if (snapshot == null) {
                    preservedResidentMask |= sectionBit(sy);
                } else {
                    terrainCoordinator.enqueuePackedSection(cx, sy, cz, false, 0L, () -> EMPTY_HORIZON_PAYLOAD);
                }
            }
        }
        if (preservedResidentMask != 0L) {
            columns.setHorizonResidentMask(colKey, preservedResidentMask);
        }
        if (enqueuedNonEmpty > 0) {
            columns.setInFlight(colKey, enqueuedNonEmpty);
        }
        if (needScanRewind) {
            rewindScanForColumn(cx, cz);
        }
        streamDriver.onChunkUnload(cx, cz);
    }

    public int pumpOutOfRdHorizon(
            ClientLevel level, double camX, double camZ, int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache) {
        if (level == null) {
            return 0;
        }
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
        if (liveChunkPredicate == null || diskCache == null || clipmapMaxLod <= 0 || maxFrustumDistance <= 2) {
            return 0;
        }
        if (terrainCoordinator.queuedCount() >= terrainCoordinator.maxQueuedSections() / 2
                || terrainCoordinator.pendingUploadCount() >= TerrainCoordinator.MAX_PENDING_UPLOADS / 2) {
            return 0;
        }
        int camCx = Math.floorDiv((int) Math.floor(camX), 16), camCz = Math.floorDiv((int) Math.floor(camZ), 16);
        if (Math.abs(camCx - scanOriginCx) >= 2 || Math.abs(camCz - scanOriginCz) >= 2 || maxFrustumDistance != scanMaxRadius) {
            columns.pruneOutsideChebyshev(camCx, camCz, maxFrustumDistance + 2);
            scanOriginCx = camCx;
            scanOriginCz = camCz;
            scanMaxRadius = maxFrustumDistance;
            scanRing = 1;
            scanPerimeterIdx = 0;
        }
        int scanned = 0, dispatched = 0;
        boolean ringAwaitingAsyncLoad = false;
        while (scanRing <= scanMaxRadius && scanned < MAX_COLUMNS_SCANNED_PER_FRAME && dispatched < MAX_HORIZON_SECTIONS_PER_FRAME) {
            if (scanPerimeterIdx >= scanRing * 8) {
                if (ringAwaitingAsyncLoad) {
                    scanPerimeterIdx = 0;
                    break;
                }
                scanRing++;
                scanPerimeterIdx = 0;
                continue;
            }
            int idx = scanPerimeterIdx++, sideLen = scanRing * 2;
            scanned++;
            int dx = idx < sideLen ? (-scanRing + idx) : idx < sideLen * 2 ? scanRing
                    : idx < sideLen * 3 ? (scanRing - (idx - sideLen * 2)) : -scanRing;
            int dz = idx < sideLen ? -scanRing : idx < sideLen * 2 ? (-scanRing + (idx - sideLen))
                    : idx < sideLen * 3 ? scanRing : (scanRing - (idx - sideLen * 3));
            int cx = scanOriginCx + dx, cz = scanOriginCz + dz;
            int rx = cx >> VclodRegionDiskCache.REGION_SHIFT, rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
            if (!diskCache.hasRegionData(rx, rz)) {
                continue;
            }
            long colKey = ChunkResidencyTable.packColumnPos(cx, cz);
            int slot = columns.findSlot(colKey);
            if (slot >= 0 && ((columns.flags[slot] & (HorizonColumnTable.FLAG_RESIDENT
                    | HorizonColumnTable.FLAG_LIVE_COMMITTED)) != 0 || columns.inFlight[slot] > 0)) {
                continue;
            }
            if (!diskCache.isRegionLoadedInRam(rx, rz)) {
                diskCache.requestAsyncRegionLoad(rx, rz);
                ringAwaitingAsyncLoad = true;
                continue;
            }
            byte preferredLod = (byte) Math.clamp(clipmapLodManager.selectSectionLod(cx, 4, cz, -1), 1, clipmapMaxLod);
            int entryCount = diskCache.collectLoadedColumnBestLodEntries(cx, cz, preferredLod, columnScratch);
            if (entryCount <= 0) {
                continue;
            }
            boolean liveLoaded = liveChunkPredicate.isLiveChunkLoaded(cx, cz);
            int enqueued = 0;
            boolean alreadyResident = false;
            long residentMask = 0L;
            for (int i = 0; i < entryCount; i++) {
                VclodCodec.RegionEntry entry = columnScratch.get(i);
                int sy = ChunkResidencyTable.unpackY(entry.sectionKey());
                if (residentPredicate.isResident(cx, sy, cz)) {
                    alreadyResident = true;
                    residentMask |= sectionBit(sy);
                    continue;
                }
                terrainCoordinator.enqueuePackedSection(
                        cx, sy, cz, false, 0L, () -> BackgroundSectionPacker.packVclodEntry(entry));
                enqueued++;
                dispatched++;
            }
            if (enqueued > 0) {
                columns.setInFlight(colKey, enqueued);
                if (alreadyResident && !liveLoaded) {
                    columns.setHorizonResidentMask(colKey, residentMask);
                }
            } else if (alreadyResident) {
                if (liveLoaded) {
                    columns.markLiveCommitted(colKey);
                } else {
                    columns.setHorizonResidentMask(colKey, residentMask);
                }
            }
        }
        if (ringAwaitingAsyncLoad && scanPerimeterIdx >= scanRing * 8) {
            scanPerimeterIdx = 0;
        }
        return dispatched;
    }

    private void drainPendingDrops() {
        pendingDrops.drain(dropConsumer);
    }

    private void applyDroppedColumn(long colKey, long unusedEpoch, int unusedFlags) {
        if (columns.clearHorizonIfTracked(colKey)) {
            rewindScanForColumn((int) (colKey >> 32), (int) colKey);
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

    private static long sectionBit(int sy) {
        int shifted = Math.clamp(sy + 32, 0, 63);
        return 1L << shifted;
    }

    /**
     * Zero-boxing open-addressed primitive hash table tracking horizon & live-handoff state per chunk column.
     */
    private static final class HorizonColumnTable {

        private static final byte SLOT_EMPTY = 0;
        private static final byte SLOT_OCCUPIED = 1;
        private static final byte SLOT_TOMBSTONE = 2;

        static final byte FLAG_RESIDENT = 1;
        static final byte FLAG_LIVE_COMMITTED = 1 << 1;
        static final byte FLAG_LIVE_LOADED = 1 << 2;

        private long[] keys;
        private byte[] occupancy;
        private byte[] flags;
        private int[] inFlight;
        private long[] residentSectionMask;
        private int mask;
        private int size;
        private int usedSlots;
        private int residentCount;

        HorizonColumnTable(int initialCapacity) {
            int cap = Integer.highestOneBit(Math.max(16, initialCapacity) - 1) << 1;
            allocate(cap);
        }

        private void allocate(int cap) {
            keys = new long[cap];
            occupancy = new byte[cap];
            flags = new byte[cap];
            inFlight = new int[cap];
            residentSectionMask = new long[cap];
            mask = cap - 1;
        }

        int residentCount() {
            return residentCount;
        }

        void clear() {
            Arrays.fill(occupancy, SLOT_EMPTY);
            size = 0;
            usedSlots = 0;
            residentCount = 0;
        }

        int findSlot(long colKey) {
            int idx = mix64(colKey) & mask;
            while (true) {
                byte occ = occupancy[idx];
                if (occ == SLOT_EMPTY) {
                    return -1;
                }
                if (occ == SLOT_OCCUPIED && keys[idx] == colKey) {
                    return idx;
                }
                idx = (idx + 1) & mask;
            }
        }

        private int findOrInsert(long colKey) {
            if ((usedSlots + 1) * 10 >= keys.length * 7) {
                rehash(size * 2 >= keys.length ? keys.length << 1 : keys.length);
            }
            int idx = mix64(colKey) & mask;
            int firstTombstone = -1;
            while (true) {
                byte occ = occupancy[idx];
                if (occ == SLOT_EMPTY) {
                    int target = firstTombstone >= 0 ? firstTombstone : idx;
                    if (occupancy[target] == SLOT_EMPTY) {
                        usedSlots++;
                    }
                    keys[target] = colKey;
                    occupancy[target] = SLOT_OCCUPIED;
                    flags[target] = 0;
                    inFlight[target] = 0;
                    residentSectionMask[target] = 0L;
                    size++;
                    return target;
                }
                if (occ == SLOT_TOMBSTONE) {
                    if (firstTombstone < 0) {
                        firstTombstone = idx;
                    }
                } else if (keys[idx] == colKey) {
                    return idx;
                }
                idx = (idx + 1) & mask;
            }
        }

        private void rehash(int newCap) {
            long[] oldKeys = keys;
            byte[] oldOcc = occupancy;
            byte[] oldFlags = flags;
            int[] oldInFlight = inFlight;
            long[] oldMask = residentSectionMask;
            allocate(newCap);
            size = 0;
            usedSlots = 0;
            residentCount = 0;
            for (int i = 0; i < oldKeys.length; i++) {
                if (oldOcc[i] != SLOT_OCCUPIED) {
                    continue;
                }
                int idx = mix64(oldKeys[i]) & mask;
                while (occupancy[idx] == SLOT_OCCUPIED) {
                    idx = (idx + 1) & mask;
                }
                keys[idx] = oldKeys[i];
                occupancy[idx] = SLOT_OCCUPIED;
                flags[idx] = oldFlags[i];
                inFlight[idx] = oldInFlight[i];
                residentSectionMask[idx] = oldMask[i];
                size++;
                usedSlots++;
                if ((oldFlags[i] & FLAG_RESIDENT) != 0) {
                    residentCount++;
                }
            }
        }

        void markLiveLoaded(long colKey) {
            int slot = findOrInsert(colKey);
            flags[slot] = (byte) ((flags[slot] | FLAG_LIVE_LOADED) & ~FLAG_LIVE_COMMITTED);
        }

        void markLiveCommitted(long colKey) {
            int slot = findOrInsert(colKey);
            flags[slot] |= FLAG_LIVE_COMMITTED;
        }

        void onLiveLod0SectionCommitted(long colKey, long secBit) {
            int slot = findOrInsert(colKey);
            flags[slot] |= FLAG_LIVE_COMMITTED;
            residentSectionMask[slot] &= ~secBit;
            if (residentSectionMask[slot] == 0L) {
                if ((flags[slot] & FLAG_RESIDENT) != 0) {
                    flags[slot] &= ~FLAG_RESIDENT;
                    residentCount--;
                }
                inFlight[slot] = 0;
            }
        }

        void onLiveSectionEmpty(long colKey, long secBit) {
            int slot = findSlot(colKey);
            if (slot < 0) {
                return;
            }
            residentSectionMask[slot] &= ~secBit;
            if (residentSectionMask[slot] == 0L && (flags[slot] & FLAG_RESIDENT) != 0) {
                flags[slot] &= ~FLAG_RESIDENT;
                residentCount--;
                inFlight[slot] = 0;
            }
        }

        void setInFlight(long colKey, int count) {
            int slot = findOrInsert(colKey);
            inFlight[slot] = Math.max(0, count);
        }

        void setHorizonResidentMask(long colKey, long maskBits) {
            int slot = findOrInsert(colKey);
            if ((flags[slot] & FLAG_RESIDENT) == 0) {
                flags[slot] |= FLAG_RESIDENT;
                residentCount++;
            }
            residentSectionMask[slot] |= maskBits;
        }

        void promoteHorizonSectionAtSlot(int slot, long secBit) {
            if ((flags[slot] & FLAG_RESIDENT) == 0) {
                flags[slot] |= FLAG_RESIDENT;
                residentCount++;
            }
            residentSectionMask[slot] |= secBit;
        }

        void decrementInFlightAtSlot(int slot) {
            if (inFlight[slot] > 0) {
                inFlight[slot]--;
            }
        }

        void clearHorizonAtSlot(int slot) {
            if ((flags[slot] & FLAG_RESIDENT) != 0) {
                flags[slot] &= ~FLAG_RESIDENT;
                residentCount--;
            }
            inFlight[slot] = 0;
            residentSectionMask[slot] = 0L;
        }

        boolean clearHorizonIfTracked(long colKey) {
            int slot = findSlot(colKey);
            if (slot < 0) {
                return false;
            }
            boolean tracked = (flags[slot] & FLAG_RESIDENT) != 0 || inFlight[slot] > 0;
            clearHorizonAtSlot(slot);
            if (flags[slot] == 0) {
                removeAtSlot(slot);
            }
            return tracked;
        }

        void clearLiveAndHorizon(long colKey) {
            int slot = findSlot(colKey);
            if (slot >= 0) {
                if ((flags[slot] & FLAG_RESIDENT) != 0) {
                    residentCount--;
                }
                removeAtSlot(slot);
            }
        }

        void remove(long colKey) {
            int slot = findSlot(colKey);
            if (slot >= 0) {
                if ((flags[slot] & FLAG_RESIDENT) != 0) {
                    residentCount--;
                }
                removeAtSlot(slot);
            }
        }

        private void removeAtSlot(int slot) {
            occupancy[slot] = SLOT_TOMBSTONE;
            flags[slot] = 0;
            inFlight[slot] = 0;
            residentSectionMask[slot] = 0L;
            size--;
        }

        int countEmptyResidentColumns(ResidentSectionPredicate residentPredicate, int minSecY, int maxSecY) {
            int holes = 0;
            for (int i = 0; i < keys.length; i++) {
                if (occupancy[i] != SLOT_OCCUPIED || (flags[i] & FLAG_RESIDENT) == 0) {
                    continue;
                }
                long colKey = keys[i];
                int cx = (int) (colKey >> 32);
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

        void pruneOutsideChebyshev(int camCx, int camCz, int maxChebXz) {
            for (int i = 0; i < keys.length; i++) {
                if (occupancy[i] != SLOT_OCCUPIED) {
                    continue;
                }
                long colKey = keys[i];
                int cx = (int) (colKey >> 32);
                int cz = (int) colKey;
                if (Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz)) > maxChebXz) {
                    if ((flags[i] & FLAG_RESIDENT) != 0) {
                        residentCount--;
                    }
                    removeAtSlot(i);
                }
            }
        }

        private static int mix64(long z) {
            z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
            z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
            return (int) (z ^ (z >>> 33));
        }
    }
}
