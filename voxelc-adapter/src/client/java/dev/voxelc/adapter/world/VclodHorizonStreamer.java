package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.lod.ClipmapLodManager;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.streaming.NodeKey;
import dev.voxelc.core.streaming.SectionSourceKind;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Stateless cache I/O feeder streaming {@code .vclod} macro-terrain columns beyond Vanilla's live
 * {@code ClientChunkCache} render distance up to {@code maxFrustumDistance}, routing all job
 * submissions through {@link WorldStreamingScheduler} and reading/updating horizon column state
 * directly in {@link WorldSectionResidencyTable}.
 */
public final class VclodHorizonStreamer {

    private static final int MAX_COLUMNS_SCANNED_PER_FRAME = 1024;
    private static final int MAX_HORIZON_SECTIONS_PER_FRAME = 96;
    /** Soft Render-Thread time cap for {@link #pumpOutOfRdHorizon} ({@code 0.35 ms/f}) once progress is made. */
    private static final long PUMP_TIME_BUDGET_NANOS = 350_000L;
    /** Cosine half-angle threshold for forward-cone priority scanning ({@code cos(75.5 deg) = 0.25}). */
    private static final double FORWARD_CONE_COS_THRESHOLD = 0.25;
    /** Re-trigger forward-cone scan when horizontal look direction rotates more than {@code ~25 deg}. */
    private static final double FORWARD_TURN_RESET_COS = 0.90;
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

        /** Returns the currently uploaded GPU LOD ({@code 0..3}) or {@code -1} when absent. */
        default int residentLod(int sx, int sy, int sz) {
            return isResident(sx, sy, sz) ? 1 : -1;
        }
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

    private WorldStreamingScheduler boundScheduler;
    private final List<VclodCodec.RegionEntry> columnScratch = new ArrayList<>(24);
    private ResidentSectionPredicate lastResidentPredicate;
    private WorldSectionResidencyTable.HorizonSectionPresencePredicate cachedPresencePredicate;

    public VclodHorizonStreamer() {
        this(new WorldStreamingScheduler());
    }

    public VclodHorizonStreamer(WorldStreamingScheduler scheduler) {
        bindScheduler(scheduler);
    }

    /** Binds this stateless feeder to the authoritative {@link WorldStreamingScheduler}. */
    public void bindScheduler(WorldStreamingScheduler scheduler) {
        this.boundScheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.boundScheduler.residency().setHorizonRewindCallback(
                colKey -> rewindScanForColumn(NodeKey.nx(colKey), NodeKey.nz(colKey)));
    }

    private int scanOriginCx = Integer.MIN_VALUE;
    private int scanOriginCz = Integer.MIN_VALUE;
    private int scanMaxRadius;
    private int scanMinRing = 1;
    private int scanRing = 1;
    private int scanPerimeterIdx;
    private int forwardScanRing = 1;
    private int forwardScanPerimeterIdx;
    private double lastForwardUnitX;
    private double lastForwardUnitZ;
    private boolean hasLastForwardDir;
    private int pendingAsyncRetryRing = Integer.MAX_VALUE;
    private int pendingAsyncRetryRx;
    private int pendingAsyncRetryRz;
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

    /** Restarts progressive ring scanning and resets per-frame unload budget. */
    public void onWorldReset() {
        boundScheduler.residency().drainPendingWorkerEvents();
        columnScratch.clear();
        scanOriginCx = scanOriginCz = lastPrefetchCx = lastPrefetchCz = Integer.MIN_VALUE;
        scanMaxRadius = scanPerimeterIdx = forwardScanPerimeterIdx = 0;
        scanMinRing = scanRing = forwardScanRing = 1;
        hasLastForwardDir = false;
        pendingAsyncRetryRing = Integer.MAX_VALUE;
        lastBudgetFrameIndex = Long.MIN_VALUE;
        unloadCaptureUsedNanos = 0L;
    }

    public boolean isNearRingScanPending(VclodRegionDiskCache diskCache) {
        boundScheduler.residency().drainPendingWorkerEvents();
        int effectiveRing = Math.min(Math.min(scanRing, forwardScanRing), pendingAsyncRetryRing);
        int nearCap = Math.min(scanMaxRadius, Math.max(48, scanMinRing + 24));
        return diskCache != null && diskCache.hasAnyKnownRegions()
                && scanMaxRadius > 0 && effectiveRing <= nearCap;
    }

    public boolean isForwardNearRingScanPending(VclodRegionDiskCache diskCache) {
        boundScheduler.residency().drainPendingWorkerEvents();
        int effectiveRing = Math.min(forwardScanRing, pendingAsyncRetryRing);
        int nearCap = Math.min(scanMaxRadius, Math.max(48, scanMinRing + 24));
        return diskCache != null && diskCache.hasAnyKnownRegions()
                && scanMaxRadius > 0 && effectiveRing <= nearCap;
    }

    /** Records that Vanilla loaded live chunk {@code (chunkX, chunkZ)}. */
    public void onLiveChunkLoaded(int chunkX, int chunkZ) {
        boundScheduler.residency().onHorizonLiveChunkLoaded(chunkX, chunkZ);
    }

    /** Clears all horizon tracking when a column is hard-evicted outside the horizon. */
    public void onHorizonColumnHardEvicted(int chunkX, int chunkZ) {
        boundScheduler.residency().removeHorizonColumn(chunkX, chunkZ);
    }

    public void onSectionDropped(int sectionX, int sectionY, int sectionZ) {
        boundScheduler.residency().markHorizonSectionDropped(sectionX, sectionY, sectionZ);
    }

    String debugColumnStateForTest(int cx, int cz) {
        return boundScheduler.residency().debugHorizonColumnState(cx, cz);
    }

    public void onSectionUploadOutcome(
            int sectionX, int sectionY, int sectionZ, byte lodLevel, boolean uploaded, boolean empty) {
        onSectionUploadOutcome(sectionX, sectionY, sectionZ, lodLevel, uploaded, empty, true);
    }

    public void onSectionUploadOutcome(
            int sectionX, int sectionY, int sectionZ, byte lodLevel,
            boolean uploaded, boolean empty, boolean liveChunkLoaded) {
        if (lodLevel == 0 && !liveChunkLoaded) {
            boundScheduler.residency().clearHorizonLiveFlags(sectionX, sectionZ);
            if (uploaded && !empty) {
                boundScheduler.residency().markHorizonColumnNeedsReconcile(sectionX, sectionZ);
                rewindScanForColumn(sectionX, sectionZ);
            }
            return;
        }
        if (boundScheduler.residency().onHorizonUploadOutcome(
                sectionX, sectionY, sectionZ, lodLevel, uploaded, empty)) {
            rewindScanForColumn(sectionX, sectionZ);
        }
    }

    public void onArenaSectionEvicted(int sectionX, int sectionZ) {
        if (boundScheduler.residency().onHorizonArenaEvicted(sectionX, sectionZ)) {
            rewindScanForColumn(sectionX, sectionZ);
        }
    }

    void markHorizonSectionResidentForTest(int sx, int sy, int sz) {
        boundScheduler.residency().markHorizonSectionResidentForTest(sx, sy, sz);
    }

    public int trackedHorizonColumnCount() {
        return boundScheduler.residency().trackedHorizonColumnCount();
    }

    /**
     * Counts confirmed tracked horizon columns that currently have zero GPU-resident sections across
     * {@code [minSecY..maxSecY]} (used by {@code e2a-live} to detect permanent horizon holes).
     */
    public int countEmptyTrackedHorizonColumns(
            ResidentSectionPredicate residentPredicate, int minSecY, int maxSecY) {
        if (residentPredicate == null) {
            return 0;
        }
        WorldSectionResidencyTable.HorizonSectionPresencePredicate adapted = cachedPresencePredicate;
        if (lastResidentPredicate != residentPredicate || adapted == null) {
            lastResidentPredicate = residentPredicate;
            adapted = residentPredicate::isResident;
            cachedPresencePredicate = adapted;
        }
        return boundScheduler.residency().countEmptyTrackedHorizonColumns(adapted, minSecY, maxSecY);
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
            boundScheduler.residency().removeHorizonColumn(cx, cz);
            hardEvictor.evict(cx, cz);
            return;
        }
        LevelChunkSection[] sections = chunk.getSections();
        int levelMinSecY = level.getMinSectionY();
        long epoch = terrainCoordinator.worldEpoch();
        boolean lightReady = CowSectionStreamDriver.isColumnLightReady(level, cx, cz);
        onLiveChunkUnloading(
                cx, cz, levelMinSecY, sections.length,
                idx -> sections[idx] == null || sections[idx].hasOnlyAir(),
                (sy, targetLod) -> lightReady
                        ? CowSectionSnapshot.captureForLod(level, chunk, cx, sy, cz, targetLod, epoch, 0L)
                        : null,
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
        if (streamDriver != null && this.boundScheduler != streamDriver.scheduler()) {
            bindScheduler(streamDriver.scheduler());
        }
        CowSectionStreamDriver.bindHorizonCoordinator(boundScheduler, terrainCoordinator);
        WorldSectionResidencyTable residency = boundScheduler.residency();
        residency.drainPendingWorkerEvents();
        int chebXz = Math.max(Math.abs(cx - Math.floorDiv((int) Math.floor(camX), 16)),
                Math.abs(cz - Math.floorDiv((int) Math.floor(camZ), 16)));
        if (!horizonEnabled || diskCache == null || clipmapMaxLod <= 0 || chebXz > maxFrustumDistance + 2) {
            residency.removeHorizonColumn(cx, cz);
            hardEvictor.evict(cx, cz);
            return;
        }
        terrainCoordinator.onChunkUnload(cx, cz);
        sectionCompileHooks.onChunkColumnUnload(cx, cz);
        residency.clearHorizonColumnLiveAndProxy(cx, cz);
        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT, rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
        boolean hasRegionData = diskCache.hasRegionData(rx, rz);
        if (hasRegionData && !diskCache.isRegionLoadedInRam(rx, rz)) {
            diskCache.requestAsyncRegionLoad(rx, rz);
        }
        long enqueuedMask = 0L;
        long preservedResidentMask = 0L;
        boolean needScanRewind = false;
        boolean needsMacroReconcile = false;
        int colTopSy = 4;
        for (int i = sectionCount - 1; i >= 0; i--) {
            if (!isSectionAir.isAir(i)) {
                colTopSy = levelMinSecY + i;
                break;
            }
        }
        int clampedMaxLod = Math.clamp(clipmapMaxLod, 1, ClipmapLodManager.CASCADE_COUNT - 1);
        byte targetLod = (byte) Math.clamp(
                clipmapLodManager.selectSectionLod(cx, colTopSy, cz, -1),
                1, clampedMaxLod);
        for (int i = sectionCount - 1; i >= 0; i--) {
            int sy = levelMinSecY + i;
            boolean hasExistingSlot = residentPredicate.isResident(cx, sy, cz);
            long nodeKey = NodeKey.packLod0(cx, sy, cz);
            if (isSectionAir.isAir(i)) {
                if (hasExistingSlot) {
                    java.util.function.Supplier<BackgroundSectionPacker.PackedSectionPayload> emptySup =
                            () -> EMPTY_HORIZON_PAYLOAD;
                    boundScheduler.submitHorizonJob(
                            nodeKey, (byte) 2, SectionSourceKind.EMPTY_TOMBSTONE, 0L, emptySup);
                }
                continue;
            }
            long vclodKey = VclodCodec.packV4SectionKey(cx, sy, cz);
            int prevLod = residency.hasGpuSlot(nodeKey) ? (residency.residentLodOf(nodeKey) & 0xFF) : -1;
            if (hasExistingSlot && prevLod == (targetLod & 0xFF)
                    && diskCache.findSectionInRam(vclodKey, (byte) prevLod) != null) {
                preservedResidentMask |= sectionBit(sy);
                continue;
            }
            VclodCodec.RegionEntry ramCached = diskCache.findSectionInRam(vclodKey, targetLod);
            if (ramCached == null) {
                ramCached = diskCache.findNearestLodSection(vclodKey, targetLod);
            }
            if (ramCached != null) {
                if (terrainCoordinator.queuedCount() >= terrainCoordinator.maxQueuedSections() - 8) {
                    if (hasExistingSlot) {
                        preservedResidentMask |= sectionBit(sy);
                    }
                    needScanRewind = true;
                    needsMacroReconcile = true;
                    continue;
                }
                VclodCodec.RegionEntry entryToPack = ramCached;
                java.util.function.Supplier<BackgroundSectionPacker.PackedSectionPayload> packSup =
                        () -> BackgroundSectionPacker.packVclodEntry(entryToPack);
                boundScheduler.submitHorizonJob(
                        nodeKey, entryToPack.lodLevel(), SectionSourceKind.VCLOD_CACHE, 0L, packSup);
                enqueuedMask |= sectionBit(sy);
                if (hasExistingSlot && prevLod == 0) {
                    needsMacroReconcile = true;
                }
                continue;
            }
            if (!hasUnloadCaptureBudgetRemaining()
                    || terrainCoordinator.queuedCount() >= terrainCoordinator.maxQueuedSections() - 8) {
                if (hasExistingSlot) {
                    preservedResidentMask |= sectionBit(sy);
                }
                needScanRewind = true;
                needsMacroReconcile = true;
                continue;
            }
            long capStart = System.nanoTime();
            CowSectionSnapshot snapshot = snapshotCapture.capture(sy, targetLod);
            recordUnloadCaptureNanos(System.nanoTime() - capStart);
            if (snapshot != null && !snapshot.centerOnlyAir()) {
                java.util.function.Supplier<BackgroundSectionPacker.PackedSectionPayload> macroSup =
                        CowSectionSnapshot.wrapReleaseTask(snapshot, s -> {
                    VclodCodec.RegionEntry diskHit = diskCache.findSection(vclodKey, targetLod);
                    return diskHit != null ? BackgroundSectionPacker.packVclodEntry(diskHit)
                            : CowSectionStreamDriver.buildAndCacheMacroPayload(
                                    vclodKey, targetLod, s, assetContext, diskCache);
                });
                boundScheduler.submitHorizonJob(
                        nodeKey, targetLod, SectionSourceKind.VCLOD_CACHE, 0L, macroSup);
                enqueuedMask |= sectionBit(sy);
                if (hasExistingSlot && prevLod == 0) {
                    needsMacroReconcile = true;
                }
            } else {
                if (snapshot != null) {
                    snapshot.release();
                }
                if (hasExistingSlot) {
                    if (snapshot == null) {
                        preservedResidentMask |= sectionBit(sy);
                        needScanRewind = true;
                        needsMacroReconcile = true;
                    } else {
                        java.util.function.Supplier<BackgroundSectionPacker.PackedSectionPayload> emptySup =
                                () -> EMPTY_HORIZON_PAYLOAD;
                        boundScheduler.submitHorizonJob(
                                nodeKey, targetLod, SectionSourceKind.EMPTY_TOMBSTONE, 0L, emptySup);
                    }
                }
            }
        }
        residency.setHorizonColumnInFlight(
                cx, cz, enqueuedMask, needsMacroReconcile, preservedResidentMask, targetLod);
        if (needScanRewind) {
            rewindScanForColumn(cx, cz);
        }
        streamDriver.onChunkUnload(cx, cz);
    }

    public int pumpOutOfRdHorizon(
            ClientLevel level, double camX, double camZ, int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache) {
        return pumpOutOfRdHorizon(level, camX, camZ, 0.0, 0.0, 0, maxFrustumDistance, clipmapMaxLod,
                clipmapLodManager, terrainCoordinator, residentPredicate, diskCache);
    }

    /**
     * Feeds out-of-RD {@code .vclod} horizon columns with forward-cone priority first, starting at
     * {@code max(1, liveRdChunks - 1)} so interior live chunks are skipped and the player's look arc
     * populates immediately under a {@code 0.35 ms/f} Render-Thread budget.
     */
    public int pumpOutOfRdHorizon(
            ClientLevel level, double camX, double camZ,
            double fwdX, double fwdZ, int liveRdChunks,
            int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache) {
        return pumpOutOfRdHorizon(level, camX, camZ, fwdX, fwdZ, liveRdChunks, maxFrustumDistance, clipmapMaxLod,
                clipmapLodManager, terrainCoordinator, residentPredicate, diskCache,
                MAX_HORIZON_SECTIONS_PER_FRAME, true, false);
    }

    public int pumpOutOfRdHorizon(
            ClientLevel level, double camX, double camZ,
            double fwdX, double fwdZ, int liveRdChunks,
            int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache,
            int maxSectionsPerFrame, boolean allowBackfill360, boolean nearForwardOnly) {
        if (level == null || maxSectionsPerFrame <= 0) {
            return 0;
        }
        return pumpOutOfRdHorizon(level.dimensionType().hasSkyLight(),
                (cx, cz) -> level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null,
                camX, camZ, fwdX, fwdZ, liveRdChunks, maxFrustumDistance, clipmapMaxLod, clipmapLodManager,
                terrainCoordinator, residentPredicate, diskCache,
                maxSectionsPerFrame, allowBackfill360, nearForwardOnly);
    }

    int pumpOutOfRdHorizon(
            boolean hasSkyLight, LiveChunkLoadedPredicate liveChunkPredicate,
            double camX, double camZ, int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache) {
        return pumpOutOfRdHorizon(hasSkyLight, liveChunkPredicate, camX, camZ, 0.0, 0.0, 0,
                maxFrustumDistance, clipmapMaxLod, clipmapLodManager, terrainCoordinator, residentPredicate, diskCache,
                MAX_HORIZON_SECTIONS_PER_FRAME, true, false);
    }

    int pumpOutOfRdHorizon(
            boolean hasSkyLight, LiveChunkLoadedPredicate liveChunkPredicate,
            double camX, double camZ, double fwdX, double fwdZ, int liveRdChunks,
            int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache) {
        return pumpOutOfRdHorizon(hasSkyLight, liveChunkPredicate, camX, camZ, fwdX, fwdZ, liveRdChunks,
                maxFrustumDistance, clipmapMaxLod, clipmapLodManager, terrainCoordinator, residentPredicate, diskCache,
                MAX_HORIZON_SECTIONS_PER_FRAME, true, false);
    }

    int pumpOutOfRdHorizon(
            boolean hasSkyLight, LiveChunkLoadedPredicate liveChunkPredicate,
            double camX, double camZ, double fwdX, double fwdZ, int liveRdChunks,
            int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache,
            int maxSectionsPerFrame, boolean allowBackfill360, boolean nearForwardOnly) {
        CowSectionStreamDriver.bindHorizonCoordinator(boundScheduler, terrainCoordinator);
        WorldSectionResidencyTable residency = boundScheduler.residency();
        residency.drainPendingWorkerEvents();
        int effectiveBudget = Math.clamp(maxSectionsPerFrame, 0, MAX_HORIZON_SECTIONS_PER_FRAME);
        if (effectiveBudget <= 0 || liveChunkPredicate == null || diskCache == null
                || clipmapMaxLod <= 0 || maxFrustumDistance <= 2) {
            return 0;
        }
        int queueSlack = Math.max(4, Math.min(8, terrainCoordinator.maxQueuedSections() / 4));
        int uploadSlack = Math.min(8, TerrainCoordinator.MAX_PENDING_UPLOADS / 4);
        if (terrainCoordinator.queuedCount() >= terrainCoordinator.maxQueuedSections() - queueSlack
                || terrainCoordinator.pendingUploadCount() >= TerrainCoordinator.MAX_PENDING_UPLOADS - uploadSlack) {
            return 0;
        }
        int camCx = Math.floorDiv((int) Math.floor(camX), 16), camCz = Math.floorDiv((int) Math.floor(camZ), 16);
        int desiredMinRing = Math.clamp(liveRdChunks > 2 ? (liveRdChunks - 1) : 1, 1, maxFrustumDistance);
        double fwdLen = Math.hypot(fwdX, fwdZ);
        boolean hasFwd = fwdLen > 1e-4;
        double ufX = hasFwd ? (fwdX / fwdLen) : 0.0;
        double ufZ = hasFwd ? (fwdZ / fwdLen) : 0.0;

        if (Math.abs(camCx - scanOriginCx) >= 2
                || Math.abs(camCz - scanOriginCz) >= 2
                || maxFrustumDistance != scanMaxRadius
                || desiredMinRing != scanMinRing) {
            residency.pruneHorizonColumnsOutsideChebyshev(camCx, camCz, maxFrustumDistance + 2);
            scanOriginCx = camCx;
            scanOriginCz = camCz;
            scanMaxRadius = maxFrustumDistance;
            scanMinRing = desiredMinRing;
            scanRing = desiredMinRing;
            scanPerimeterIdx = 0;
            forwardScanRing = desiredMinRing;
            forwardScanPerimeterIdx = 0;
            hasLastForwardDir = hasFwd;
            lastForwardUnitX = ufX;
            lastForwardUnitZ = ufZ;
            pendingAsyncRetryRing = Integer.MAX_VALUE;
        } else if (hasFwd && (!hasLastForwardDir
                || (ufX * lastForwardUnitX + ufZ * lastForwardUnitZ) < FORWARD_TURN_RESET_COS)) {
            forwardScanRing = scanMinRing;
            forwardScanPerimeterIdx = 0;
            hasLastForwardDir = true;
            lastForwardUnitX = ufX;
            lastForwardUnitZ = ufZ;
        }
        if (pendingAsyncRetryRing < scanRing
                && diskCache.isRegionLoadedInRam(pendingAsyncRetryRx, pendingAsyncRetryRz)) {
            scanRing = Math.max(scanMinRing, pendingAsyncRetryRing);
            scanPerimeterIdx = 0;
            if (pendingAsyncRetryRing < forwardScanRing) {
                forwardScanRing = Math.max(scanMinRing, pendingAsyncRetryRing);
                forwardScanPerimeterIdx = 0;
            }
            pendingAsyncRetryRing = Integer.MAX_VALUE;
        }
        long startNanos = System.nanoTime();
        int dispatched = 0;
        int forwardMaxRing = nearForwardOnly
                ? Math.min(scanMaxRadius, Math.max(48, scanMinRing + 24))
                : scanMaxRadius;
        if (hasFwd && forwardScanRing <= forwardMaxRing) {
            int forwardBudget = allowBackfill360
                    ? Math.max(1, (effectiveBudget * 3) / 4)
                    : effectiveBudget;
            dispatched += scanHorizonRings(
                    true, ufX, ufZ, forwardBudget, forwardMaxRing, startNanos,
                    liveChunkPredicate, clipmapMaxLod, clipmapLodManager,
                    terrainCoordinator, residentPredicate, diskCache, residency);
        }
        int remainingDispatch = effectiveBudget - dispatched;
        if (allowBackfill360 && remainingDispatch > 0 && scanRing <= scanMaxRadius
                && (dispatched == 0 || (System.nanoTime() - startNanos) < PUMP_TIME_BUDGET_NANOS)) {
            dispatched += scanHorizonRings(
                    false, ufX, ufZ, remainingDispatch, scanMaxRadius, startNanos,
                    liveChunkPredicate, clipmapMaxLod, clipmapLodManager,
                    terrainCoordinator, residentPredicate, diskCache, residency);
        }
        if (scanRing > scanMaxRadius && pendingAsyncRetryRing <= scanMaxRadius) {
            scanRing = Math.max(scanMinRing, pendingAsyncRetryRing);
            scanPerimeterIdx = 0;
            forwardScanRing = Math.min(forwardScanRing, scanRing);
            forwardScanPerimeterIdx = 0;
            pendingAsyncRetryRing = Integer.MAX_VALUE;
        }
        return dispatched;
    }

    private int scanHorizonRings(
            boolean forwardOnly,
            double ufX,
            double ufZ,
            int maxDispatch,
            int maxRingLimit,
            long startNanos,
            LiveChunkLoadedPredicate liveChunkPredicate,
            int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager,
            TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate,
            VclodRegionDiskCache diskCache,
            WorldSectionResidencyTable residency) {
        int ring = forwardOnly ? forwardScanRing : scanRing;
        int perimIdx = forwardOnly ? forwardScanPerimeterIdx : scanPerimeterIdx;
        int scanned = 0;
        int rawSteps = 0;
        int maxRawSteps = MAX_COLUMNS_SCANNED_PER_FRAME * 4;
        int dispatched = 0;
        while (ring <= maxRingLimit
                && scanned < MAX_COLUMNS_SCANNED_PER_FRAME
                && rawSteps < maxRawSteps
                && dispatched < maxDispatch) {
            if ((rawSteps & 31) == 31 && dispatched > 0
                    && (System.nanoTime() - startNanos) >= PUMP_TIME_BUDGET_NANOS) {
                break;
            }
            if (perimIdx >= ring * 8) {
                ring++;
                perimIdx = 0;
                continue;
            }
            int idx = perimIdx++;
            int sideLen = ring * 2;
            rawSteps++;
            int dx = idx < sideLen ? (-ring + idx) : idx < sideLen * 2 ? ring
                    : idx < sideLen * 3 ? (ring - (idx - sideLen * 2)) : -ring;
            int dz = idx < sideLen ? -ring : idx < sideLen * 2 ? (-ring + (idx - sideLen))
                    : idx < sideLen * 3 ? ring : (ring - (idx - sideLen * 3));
            if (forwardOnly && (dx * ufX + dz * ufZ) < FORWARD_CONE_COS_THRESHOLD * ring) {
                continue;
            }
            scanned++;
            int cx = scanOriginCx + dx, cz = scanOriginCz + dz;
            int rx = cx >> VclodRegionDiskCache.REGION_SHIFT, rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
            if (!diskCache.hasRegionData(rx, rz)) {
                continue;
            }
            boolean liveLoaded = liveChunkPredicate.isLiveChunkLoaded(cx, cz);
            int clampedMaxLod = Math.clamp(clipmapMaxLod, 1, ClipmapLodManager.CASCADE_COUNT - 1);
            int prevHorizonLod = liveLoaded ? 0 : residency.horizonResidentLod(cx, cz);
            byte preferredLod = 0;
            if (prevHorizonLod >= 1) {
                preferredLod = (byte) Math.clamp(
                        clipmapLodManager.selectSectionLod(cx, 4, cz, prevHorizonLod),
                        1, clampedMaxLod);
                if (residency.isHorizonColumnReadyOrInFlight(cx, cz, false, preferredLod)) {
                    continue;
                }
            } else if (residency.isHorizonColumnReadyOrInFlight(cx, cz, liveLoaded, 0)) {
                continue;
            }
            if (!diskCache.isRegionLoadedInRam(rx, rz)) {
                diskCache.requestAsyncRegionLoad(rx, rz);
                if (ring < pendingAsyncRetryRing) {
                    pendingAsyncRetryRing = ring;
                    pendingAsyncRetryRx = rx;
                    pendingAsyncRetryRz = rz;
                }
                continue;
            }
            if (!diskCache.hasLoadedColumnData(cx, cz)) {
                continue;
            }
            if (preferredLod == 0) {
                preferredLod = (byte) Math.clamp(
                        clipmapLodManager.selectSectionLod(cx, 4, cz, -1),
                        1, clampedMaxLod);
            }
            int entryCount = diskCache.collectLoadedColumnBestLodEntries(cx, cz, preferredLod, columnScratch);
            if (entryCount <= 0) {
                continue;
            }
            SectionSourceKind sourceKind = SectionSourceKind.VCLOD_CACHE;
            int enqueued = 0;
            long enqueuedMask = 0L;
            boolean alreadyResident = false;
            boolean replacedStaleLod0 = false;
            long residentMask = 0L;
            int matchedResidentLod = 0;
            for (int i = 0; i < entryCount; i++) {
                VclodCodec.RegionEntry entry = columnScratch.get(i);
                int sy = VclodCodec.unpackV4Y(entry.sectionKey());
                int entryLod = entry.lodLevel() & 0xFF;
                int resLod = residentPredicate.residentLod(cx, sy, cz);
                if (liveLoaded ? (resLod >= 0) : (resLod == entryLod)) {
                    alreadyResident = true;
                    residentMask |= sectionBit(sy);
                    if (matchedResidentLod == 0 && resLod >= 1) {
                        matchedResidentLod = resLod;
                    }
                    continue;
                }
                long liveKey = NodeKey.packLod0(cx, sy, cz);
                if (liveLoaded) {
                    if (terrainCoordinator.isSectionTracked(cx, sy, cz)) {
                        continue;
                    }
                    byte liveState = residency.stateOf(liveKey);
                    if (liveState == WorldSectionResidencyTable.STATE_DIRTY
                            || liveState == WorldSectionResidencyTable.STATE_IN_FLIGHT
                            || liveState == WorldSectionResidencyTable.STATE_PRESSURE_EVICTED
                            || liveState == WorldSectionResidencyTable.STATE_EMPTY) {
                        continue;
                    }
                }
                if (!liveLoaded && resLod == 0) {
                    replacedStaleLod0 = true;
                }
                java.util.function.Supplier<BackgroundSectionPacker.PackedSectionPayload> packSup =
                        () -> BackgroundSectionPacker.packVclodEntry(entry);
                boundScheduler.submitHorizonJob(
                        liveKey, entry.lodLevel(), sourceKind, 0L, packSup);
                enqueued++;
                enqueuedMask |= sectionBit(sy);
                dispatched++;
            }
            if (enqueued > 0) {
                residency.setHorizonColumnInFlight(
                        cx, cz, enqueuedMask, !liveLoaded && replacedStaleLod0,
                        !liveLoaded && alreadyResident ? residentMask : 0L,
                        preferredLod);
            } else if (alreadyResident) {
                residency.setHorizonColumnAlreadyResident(
                        cx, cz, liveLoaded, residentMask, matchedResidentLod, preferredLod);
            }
        }
        if (forwardOnly) {
            forwardScanRing = ring;
            forwardScanPerimeterIdx = perimIdx;
        } else {
            scanRing = ring;
            scanPerimeterIdx = perimIdx;
        }
        return dispatched;
    }

    private void rewindScanForColumn(int cx, int cz) {
        if (scanOriginCx == Integer.MIN_VALUE || scanMaxRadius <= 0) {
            return;
        }
        int dx = cx - scanOriginCx;
        int dz = cz - scanOriginCz;
        int ring = Math.max(Math.abs(dx), Math.abs(dz));
        if (ring >= 1 && ring <= scanMaxRadius) {
            if (ring <= scanRing) {
                scanRing = ring;
                scanPerimeterIdx = 0;
            }
            if (ring <= forwardScanRing
                    && (!hasLastForwardDir
                            || (dx * lastForwardUnitX + dz * lastForwardUnitZ) >= FORWARD_CONE_COS_THRESHOLD * ring)) {
                forwardScanRing = ring;
                forwardScanPerimeterIdx = 0;
            }
        }
    }

    private static long sectionBit(int sy) {
        return WorldSectionResidencyTable.horizonSectionBit(sy);
    }
}
