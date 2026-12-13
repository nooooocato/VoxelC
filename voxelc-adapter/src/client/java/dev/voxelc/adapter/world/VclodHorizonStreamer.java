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
    /** Minimum flight speed (blocks/s) to activate velocity look-ahead for forward {@code LOD 2 -> LOD 1} upgrades. */
    private static final double VELOCITY_LEAD_MIN_SPEED = 6.0;
    /** Forward velocity look-ahead horizon ({@code 2.0 s}, capped at {@code 160 m} = 10 chunks). */
    private static final double VELOCITY_LEAD_SECONDS = 2.0;
    private static final double VELOCITY_LEAD_MAX_BLOCKS = 160.0;
    /** Chunk-delta threshold treated as a teleport (hard-resets outer 360/forward scan pointers). */
    private static final int TELEPORT_RESET_CHUNKS = 16;
    private static final int LANE_INTERIOR = 0;
    private static final int LANE_FORWARD_NEAR = 1;
    private static final int LANE_FORWARD_OUTER = 2;
    private static final int LANE_BACKFILL_360 = 3;
    private static final int LANE_NEAR_360 = 4;
    /** Maximum Render-Thread fallback {@code captureForLod} budget per frame on unload cache misses ({@code 0.3 ms/f}). */
    public static final long UNLOAD_CAPTURE_BUDGET_NANOS = 300_000L;

    private static final BackgroundSectionPacker.PackedSectionPayload EMPTY_HORIZON_PAYLOAD =
            new BackgroundSectionPacker.PackedSectionPayload(
                    new byte[0], 0,
                    new byte[0], 0,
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
    private final java.util.function.LongConsumer loadedRegionRewinder = this::rewindScanForLoadedRegion;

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
    private int scan360OriginCx = Integer.MIN_VALUE;
    private int scan360OriginCz = Integer.MIN_VALUE;
    private int scanMaxRadius;
    private int scanMinRing = 1;
    private int scanRing = 1;
    private int scanPerimeterIdx;
    private int interiorPreSeedRing;
    private int interiorPreSeedPerimIdx;
    private int forwardNearRing = 1;
    private int forwardNearPerimIdx;
    private int near360Ring = 1;
    private int near360PerimIdx;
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
    private long lastObservedPyramidGeneration = -1L;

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
        scanOriginCx = scanOriginCz = scan360OriginCx = scan360OriginCz = lastPrefetchCx = lastPrefetchCz = Integer.MIN_VALUE;
        scanMaxRadius = scanPerimeterIdx = interiorPreSeedPerimIdx = forwardNearPerimIdx = near360PerimIdx = forwardScanPerimeterIdx = 0;
        interiorPreSeedRing = 0;
        scanMinRing = scanRing = forwardNearRing = near360Ring = forwardScanRing = 1;
        hasLastForwardDir = false;
        pendingAsyncRetryRing = Integer.MAX_VALUE;
        lastBudgetFrameIndex = Long.MIN_VALUE;
        unloadCaptureUsedNanos = 0L;
    }

    public boolean isNearRingScanPending(VclodRegionDiskCache diskCache) {
        boundScheduler.residency().drainPendingWorkerEvents();
        if (diskCache == null || !diskCache.hasAnyKnownRegions() || scanMaxRadius <= 0) {
            return false;
        }
        int nearCap = Math.min(scanMaxRadius, Math.max(64, scanMinRing + 24));
        return scanRing <= nearCap
                || (hasLastForwardDir && forwardScanRing <= nearCap)
                || pendingAsyncRetryRing <= nearCap
                || diskCache.hasPendingAsyncLoads();
    }

    public boolean isForwardNearRingScanPending(VclodRegionDiskCache diskCache) {
        boundScheduler.residency().drainPendingWorkerEvents();
        if (diskCache == null || !diskCache.hasAnyKnownRegions() || scanMaxRadius <= 0) {
            return false;
        }
        int nearCap = Math.min(scanMaxRadius, Math.max(64, scanMinRing + 24));
        return (hasLastForwardDir && forwardScanRing <= nearCap)
                || pendingAsyncRetryRing <= nearCap
                || diskCache.hasPendingAsyncLoads();
    }

    /** Returns {@code true} while Pass 0 ({@code [0 .. scanMinRing - 1]}) still has unseeded cached interior rings. */
    public boolean isInteriorPreSeedPending(VclodRegionDiskCache diskCache) {
        if (diskCache == null || !diskCache.hasAnyKnownRegions()) {
            return false;
        }
        return scanOriginCx == Integer.MIN_VALUE || (scanMinRing > 1 && interiorPreSeedRing < scanMinRing);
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
        // Pick ONE uniform fallback LOD for the entire column when budget is exhausted and targetLod misses,
        // preventing mixed-LOD patchwork within the same (cx, cz) column.
        byte columnLookupLod = targetLod;
        if (!hasUnloadCaptureBudgetRemaining() && clampedMaxLod > 1) {
            int ramCount = diskCache.collectLoadedColumnBestLodEntries(cx, cz, targetLod, clampedMaxLod, columnScratch);
            if (ramCount > 0) {
                columnLookupLod = columnScratch.getFirst().lodLevel();
            }
        }
        for (int i = sectionCount - 1; i >= 0; i--) {
            int sy = levelMinSecY + i;
            boolean hasExistingSlot = residentPredicate.isResident(cx, sy, cz);
            long nodeKey = NodeKey.packLod0(cx, sy, cz);
            if (isSectionAir.isAir(i)) {
                if (hasExistingSlot) {
                    java.util.function.Supplier<BackgroundSectionPacker.PackedSectionPayload> emptySup =
                            () -> EMPTY_HORIZON_PAYLOAD;
                    boundScheduler.submitHorizonJob(
                            nodeKey, targetLod, SectionSourceKind.EMPTY_TOMBSTONE, 0L, emptySup);
                }
                continue;
            }
            long vclodKey = VclodCodec.packV4SectionKey(cx, sy, cz);
            int prevLod = hasExistingSlot ? residentPredicate.residentLod(cx, sy, cz) : -1;
            if (hasExistingSlot && prevLod == (targetLod & 0xFF)
                    && diskCache.findSectionInRam(vclodKey, (byte) prevLod) != null) {
                preservedResidentMask |= sectionBit(sy);
                continue;
            }
            // Enforce strict column-uniform LOD on unload (never mix per-section fallback LODs in one column).
            VclodCodec.RegionEntry ramCached = diskCache.findSectionInRam(vclodKey, columnLookupLod);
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
                        () -> BackgroundSectionPacker.packVclodEntry(entryToPack, diskCache.materialUvLookup());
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
                    return diskHit != null ? BackgroundSectionPacker.packVclodEntry(diskHit, diskCache.materialUvLookup())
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
                    boolean knownMissingInVclod = !hasRegionData || diskCache.isRegionLoadedInRam(rx, rz);
                    if (snapshot == null && !(prevLod == 0 && knownMissingInVclod)) {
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
                cx, cz, enqueuedMask, needsMacroReconcile, preservedResidentMask, columnLookupLod);
        if (needScanRewind || columnLookupLod != targetLod) {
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
        return pumpOutOfRdHorizon(level, camX, camZ, fwdX, fwdZ, 0.0, 0.0, liveRdChunks,
                maxFrustumDistance, clipmapMaxLod, clipmapLodManager, terrainCoordinator,
                residentPredicate, diskCache, maxSectionsPerFrame, allowBackfill360, nearForwardOnly);
    }

    public int pumpOutOfRdHorizon(
            ClientLevel level, double camX, double camZ,
            double fwdX, double fwdZ, double velX, double velZ, int liveRdChunks,
            int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache,
            int maxSectionsPerFrame, boolean allowBackfill360, boolean nearForwardOnly) {
        if (level == null || maxSectionsPerFrame <= 0) {
            return 0;
        }
        return pumpOutOfRdHorizon(level.dimensionType().hasSkyLight(),
                (cx, cz) -> level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null,
                camX, camZ, fwdX, fwdZ, velX, velZ, liveRdChunks, maxFrustumDistance, clipmapMaxLod,
                clipmapLodManager, terrainCoordinator, residentPredicate, diskCache,
                maxSectionsPerFrame, allowBackfill360, nearForwardOnly);
    }

    int pumpOutOfRdHorizon(
            boolean hasSkyLight, LiveChunkLoadedPredicate liveChunkPredicate,
            double camX, double camZ, int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache) {
        return pumpOutOfRdHorizon(hasSkyLight, liveChunkPredicate, camX, camZ, 0.0, 0.0, 0.0, 0.0, 0,
                maxFrustumDistance, clipmapMaxLod, clipmapLodManager, terrainCoordinator, residentPredicate, diskCache,
                MAX_HORIZON_SECTIONS_PER_FRAME, true, false);
    }

    int pumpOutOfRdHorizon(
            boolean hasSkyLight, LiveChunkLoadedPredicate liveChunkPredicate,
            double camX, double camZ, double fwdX, double fwdZ, int liveRdChunks,
            int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache) {
        return pumpOutOfRdHorizon(hasSkyLight, liveChunkPredicate, camX, camZ, fwdX, fwdZ, 0.0, 0.0, liveRdChunks,
                maxFrustumDistance, clipmapMaxLod, clipmapLodManager, terrainCoordinator, residentPredicate, diskCache,
                MAX_HORIZON_SECTIONS_PER_FRAME, true, false);
    }

    int pumpOutOfRdHorizon(
            boolean hasSkyLight, LiveChunkLoadedPredicate liveChunkPredicate,
            double camX, double camZ, double fwdX, double fwdZ, double velX, double velZ, int liveRdChunks,
            int maxFrustumDistance, int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager, TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate, VclodRegionDiskCache diskCache) {
        return pumpOutOfRdHorizon(hasSkyLight, liveChunkPredicate, camX, camZ, fwdX, fwdZ, velX, velZ, liveRdChunks,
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
        return pumpOutOfRdHorizon(hasSkyLight, liveChunkPredicate, camX, camZ, fwdX, fwdZ, 0.0, 0.0, liveRdChunks,
                maxFrustumDistance, clipmapMaxLod, clipmapLodManager, terrainCoordinator, residentPredicate, diskCache,
                maxSectionsPerFrame, allowBackfill360, nearForwardOnly);
    }

    int pumpOutOfRdHorizon(
            boolean hasSkyLight, LiveChunkLoadedPredicate liveChunkPredicate,
            double camX, double camZ, double fwdX, double fwdZ, double velX, double velZ, int liveRdChunks,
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
        double velSpeed = Math.hypot(velX, velZ);
        boolean hasVelLead = Double.isFinite(velSpeed) && velSpeed >= VELOCITY_LEAD_MIN_SPEED;
        double leadScale = hasVelLead ? Math.min(VELOCITY_LEAD_MAX_BLOCKS, velSpeed * VELOCITY_LEAD_SECONDS) / velSpeed : 0.0;
        double leadCamX = hasVelLead ? (camX + velX * leadScale) : camX;
        double leadCamZ = hasVelLead ? (camZ + velZ * leadScale) : camZ;

        long pyramidGen = diskCache.pyramidDataGeneration();
        boolean pyramidRefreshed = lastObservedPyramidGeneration >= 0L && pyramidGen != lastObservedPyramidGeneration;
        lastObservedPyramidGeneration = pyramidGen;

        boolean firstOrConfigChanged = scanOriginCx == Integer.MIN_VALUE
                || maxFrustumDistance != scanMaxRadius
                || desiredMinRing != scanMinRing
                || pyramidRefreshed;
        int moveDelta = firstOrConfigChanged ? Integer.MAX_VALUE
                : Math.max(Math.abs(camCx - scanOriginCx), Math.abs(camCz - scanOriginCz));
        boolean teleported = firstOrConfigChanged || moveDelta >= TELEPORT_RESET_CHUNKS;
        if (teleported) {
            residency.pruneHorizonColumnsOutsideChebyshev(camCx, camCz, maxFrustumDistance + 2);
            scanOriginCx = camCx;
            scanOriginCz = camCz;
            scan360OriginCx = camCx;
            scan360OriginCz = camCz;
            scanMaxRadius = maxFrustumDistance;
            scanMinRing = desiredMinRing;
            interiorPreSeedRing = 0;
            interiorPreSeedPerimIdx = 0;
            forwardNearRing = desiredMinRing;
            forwardNearPerimIdx = 0;
            near360Ring = desiredMinRing;
            near360PerimIdx = 0;
            forwardScanRing = desiredMinRing;
            forwardScanPerimeterIdx = 0;
            scanRing = desiredMinRing;
            scanPerimeterIdx = 0;
            hasLastForwardDir = hasFwd;
            lastForwardUnitX = ufX;
            lastForwardUnitZ = ufZ;
            pendingAsyncRetryRing = Integer.MAX_VALUE;
        } else if (moveDelta >= 2) {
            residency.pruneHorizonColumnsOutsideChebyshev(camCx, camCz, maxFrustumDistance + 2);
            scanOriginCx = camCx;
            scanOriginCz = camCz;
            boolean turned = hasFwd && (!hasLastForwardDir
                    || (ufX * lastForwardUnitX + ufZ * lastForwardUnitZ) < FORWARD_TURN_RESET_COS);
            // Reset near pointers on continuous flight; also reset outer scan pointers when the camera
            // turns >25 deg or performs a mid-range teleport (>= 6 chunks) so newly faced cached regions
            // stream immediately instead of waiting for a full radius sweep.
            interiorPreSeedRing = 0;
            interiorPreSeedPerimIdx = 0;
            forwardNearRing = desiredMinRing;
            forwardNearPerimIdx = 0;
            if (turned || moveDelta >= 4 || near360Ring > scanMaxRadius) {
                near360Ring = desiredMinRing;
                near360PerimIdx = 0;
            }
            if (turned || moveDelta >= 6 || forwardScanRing > maxFrustumDistance) {
                forwardScanRing = desiredMinRing;
                forwardScanPerimeterIdx = 0;
            }
            int drift360 = (scan360OriginCx == Integer.MIN_VALUE)
                    ? Integer.MAX_VALUE
                    : Math.max(Math.abs(camCx - scan360OriginCx), Math.abs(camCz - scan360OriginCz));
            if (drift360 >= 6 || scanRing > maxFrustumDistance) {
                scanRing = desiredMinRing;
                scanPerimeterIdx = 0;
                scan360OriginCx = camCx;
                scan360OriginCz = camCz;
            }
            hasLastForwardDir = hasFwd;
            lastForwardUnitX = ufX;
            lastForwardUnitZ = ufZ;
        } else if (hasFwd && (!hasLastForwardDir
                || (ufX * lastForwardUnitX + ufZ * lastForwardUnitZ) < FORWARD_TURN_RESET_COS)) {
            forwardNearRing = scanMinRing;
            forwardNearPerimIdx = 0;
            forwardScanRing = scanMinRing;
            forwardScanPerimeterIdx = 0;
            hasLastForwardDir = true;
            lastForwardUnitX = ufX;
            lastForwardUnitZ = ufZ;
        }
        // Drain ALL regions that completed async IO (including 4-way sibling page loads) and rewind
        // every lane whose ring pointer already passed them — prevents stranded 8x8 gaps during fast flight.
        diskCache.drainRecentlyLoadedRegions(loadedRegionRewinder);
        int furthestScanRing = Math.max(scanRing, Math.max(forwardScanRing, forwardNearRing));
        if (pendingAsyncRetryRing <= Math.max(furthestScanRing, interiorPreSeedRing)
                && diskCache.isRegionLoadedInRam(pendingAsyncRetryRx, pendingAsyncRetryRz)) {
            int retryTarget = Math.max(scanMinRing, pendingAsyncRetryRing);
            if (retryTarget <= scanRing) {
                scanRing = retryTarget;
                scanPerimeterIdx = 0;
            }
            if (retryTarget <= forwardNearRing) {
                forwardNearRing = retryTarget;
                forwardNearPerimIdx = 0;
            }
            if (retryTarget <= near360Ring) {
                near360Ring = retryTarget;
                near360PerimIdx = 0;
            }
            if (retryTarget <= forwardScanRing) {
                forwardScanRing = retryTarget;
                forwardScanPerimeterIdx = 0;
            }
            if (pendingAsyncRetryRing < scanMinRing && pendingAsyncRetryRing < interiorPreSeedRing) {
                interiorPreSeedRing = pendingAsyncRetryRing;
                interiorPreSeedPerimIdx = 0;
            }
            pendingAsyncRetryRing = Integer.MAX_VALUE;
        }
        long startNanos = System.nanoTime();
        int dispatched = 0;
        int forwardMaxRing = nearForwardOnly
                ? Math.min(scanMaxRadius, Math.max(48, scanMinRing + 24))
                : scanMaxRadius;
        int r1Chunks = Math.max(scanMinRing, (int) Math.ceil(clipmapLodManager.ringOuterRadiusBlocks(1) / 16.0));
        int leadChunks = hasVelLead ? (int) Math.ceil(Math.hypot(leadCamX - camX, leadCamZ - camZ) / 16.0) : 0;
        int nearTransitionCap = Math.min(forwardMaxRing, r1Chunks + leadChunks + 6);
        int backfillReserve = allowBackfill360 ? Math.min(Math.max(2, effectiveBudget / 4), effectiveBudget) : 0;

        // Pass 0: Near interior [0 .. scanMinRing - 1] .vclod pre-seed for world join / teleport / fast flight.
        // Give Pass 0 the full effectiveBudget so cached LOD placeholders inside live RD paint immediately
        // before outer horizon rings and get seamlessly replaced as LOD 0 sections finish compiling.
        if (scanMinRing > 1 && interiorPreSeedRing < scanMinRing && diskCache.hasAnyKnownRegions()) {
            dispatched += scanHorizonRings(
                    LANE_INTERIOR, ufX, ufZ, effectiveBudget, scanMinRing - 1, startNanos,
                    camX, camZ, leadCamX, leadCamZ, hasVelLead,
                    liveChunkPredicate, clipmapMaxLod, clipmapLodManager,
                    terrainCoordinator, residentPredicate, diskCache, residency);
        }
        // Pass 1: Near-forward [scanMinRing .. R1 + velLead + 6] proactive LOD 2 -> LOD 1 transition cone.
        int frontBudget = Math.max(0, effectiveBudget - backfillReserve - dispatched);
        if (hasFwd && frontBudget > 0 && forwardNearRing <= nearTransitionCap
                && (dispatched == 0 || (System.nanoTime() - startNanos) < PUMP_TIME_BUDGET_NANOS)) {
            dispatched += scanHorizonRings(
                    LANE_FORWARD_NEAR, ufX, ufZ, frontBudget, nearTransitionCap, startNanos,
                    camX, camZ, leadCamX, leadCamZ, hasVelLead,
                    liveChunkPredicate, clipmapMaxLod, clipmapLodManager,
                    terrainCoordinator, residentPredicate, diskCache, residency);
        }
        // Pass 2: Outer forward horizon [scanMinRing .. forwardMaxRing] (continuous march during flight).
        frontBudget = Math.max(0, effectiveBudget - backfillReserve - dispatched);
        if (hasFwd && frontBudget > 0 && forwardScanRing <= forwardMaxRing
                && (dispatched == 0 || (System.nanoTime() - startNanos) < PUMP_TIME_BUDGET_NANOS)) {
            dispatched += scanHorizonRings(
                    LANE_FORWARD_OUTER, ufX, ufZ, frontBudget, forwardMaxRing, startNanos,
                    camX, camZ, leadCamX, leadCamZ, hasVelLead,
                    liveChunkPredicate, clipmapMaxLod, clipmapLodManager,
                    terrainCoordinator, residentPredicate, diskCache, residency);
        }
        // Pass 2.5: Concentric 360-deg near transition [scanMinRing .. R1 + velLead + 6] so side/rear
        // LOD 2 <-> LOD 1 columns form strictly concentric rings during smooth travel.
        int remainingDispatch = effectiveBudget - dispatched;
        if (allowBackfill360 && remainingDispatch > 0 && near360Ring <= nearTransitionCap
                && (dispatched == 0 || (System.nanoTime() - startNanos) < PUMP_TIME_BUDGET_NANOS)) {
            dispatched += scanHorizonRings(
                    LANE_NEAR_360, ufX, ufZ, remainingDispatch, nearTransitionCap, startNanos,
                    camX, camZ, leadCamX, leadCamZ, hasVelLead,
                    liveChunkPredicate, clipmapMaxLod, clipmapLodManager,
                    terrainCoordinator, residentPredicate, diskCache, residency);
        }
        // Pass 3: 360-deg backfill & behind-you LOD 1 -> LOD 2 tail downgrade (continuous march during flight).
        remainingDispatch = effectiveBudget - dispatched;
        if (allowBackfill360 && remainingDispatch > 0 && scanRing <= scanMaxRadius
                && (dispatched == 0 || (System.nanoTime() - startNanos) < PUMP_TIME_BUDGET_NANOS)) {
            dispatched += scanHorizonRings(
                    LANE_BACKFILL_360, ufX, ufZ, remainingDispatch, scanMaxRadius, startNanos,
                    camX, camZ, leadCamX, leadCamZ, hasVelLead,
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
            int lane,
            double ufX,
            double ufZ,
            int maxDispatch,
            int maxRingLimit,
            long startNanos,
            double camX,
            double camZ,
            double leadCamX,
            double leadCamZ,
            boolean hasVelLead,
            LiveChunkLoadedPredicate liveChunkPredicate,
            int clipmapMaxLod,
            ClipmapLodManager clipmapLodManager,
            TerrainCoordinator terrainCoordinator,
            ResidentSectionPredicate residentPredicate,
            VclodRegionDiskCache diskCache,
            WorldSectionResidencyTable residency) {
        boolean forwardOnly = (lane == LANE_FORWARD_NEAR || lane == LANE_FORWARD_OUTER);
        int ring = switch (lane) {
            case LANE_INTERIOR -> interiorPreSeedRing;
            case LANE_FORWARD_NEAR -> forwardNearRing;
            case LANE_NEAR_360 -> near360Ring;
            case LANE_FORWARD_OUTER -> forwardScanRing;
            default -> scanRing;
        };
        int perimIdx = switch (lane) {
            case LANE_INTERIOR -> interiorPreSeedPerimIdx;
            case LANE_FORWARD_NEAR -> forwardNearPerimIdx;
            case LANE_NEAR_360 -> near360PerimIdx;
            case LANE_FORWARD_OUTER -> forwardScanPerimeterIdx;
            default -> scanPerimeterIdx;
        };
        int scanned = 0;
        int rawSteps = 0;
        int maxRawSteps = MAX_COLUMNS_SCANNED_PER_FRAME * 4;
        int dispatched = 0;
        int clampedMaxLod = Math.clamp(clipmapMaxLod, 1, ClipmapLodManager.CASCADE_COUNT - 1);
        while (ring <= maxRingLimit
                && scanned < MAX_COLUMNS_SCANNED_PER_FRAME
                && rawSteps < maxRawSteps
                && dispatched < maxDispatch) {
            if ((rawSteps & 31) == 31 && dispatched > 0
                    && (System.nanoTime() - startNanos) >= PUMP_TIME_BUDGET_NANOS) {
                break;
            }
            int perimCount = (ring == 0) ? 1 : (ring * 8);
            if (perimIdx >= perimCount) {
                ring++;
                perimIdx = 0;
                continue;
            }
            int idx = perimIdx++;
            rawSteps++;
            int dx;
            int dz;
            if (ring == 0) {
                dx = 0;
                dz = 0;
            } else {
                int sideLen = ring * 2;
                dx = idx < sideLen ? (-ring + idx) : idx < sideLen * 2 ? ring
                        : idx < sideLen * 3 ? (ring - (idx - sideLen * 2)) : -ring;
                dz = idx < sideLen ? -ring : idx < sideLen * 2 ? (-ring + (idx - sideLen))
                        : idx < sideLen * 3 ? ring : (ring - (idx - sideLen * 3));
            }
            if (forwardOnly && ring > 0 && (dx * ufX + dz * ufZ) < FORWARD_CONE_COS_THRESHOLD * ring) {
                continue;
            }
            scanned++;
            int cx = scanOriginCx + dx, cz = scanOriginCz + dz;
            int rx = cx >> VclodRegionDiskCache.REGION_SHIFT, rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
            if (!diskCache.hasRegionData(rx, rz)) {
                continue;
            }
            boolean liveLoaded = liveChunkPredicate.isLiveChunkLoaded(cx, cz);
            int prevHorizonLod = liveLoaded ? 0 : residency.horizonResidentLod(cx, cz);
            byte preferredLod = 0;
            if (!liveLoaded) {
                preferredLod = selectHorizonTargetLod(
                        cx, cz, prevHorizonLod >= 1 ? prevHorizonLod : -1,
                        clipmapLodManager, clampedMaxLod,
                        camX, camZ, leadCamX, leadCamZ, hasVelLead);
                if (residency.isHorizonColumnReadyOrInFlight(cx, cz, false, preferredLod)) {
                    continue;
                }
            } else if (lane == LANE_INTERIOR
                    ? residency.isHorizonColumnInFlightOrResident(cx, cz)
                    : residency.isHorizonColumnReadyOrInFlight(cx, cz, true, 0)) {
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
                preferredLod = liveLoaded ? (byte) 1 : selectHorizonTargetLod(
                        cx, cz, -1, clipmapLodManager, clampedMaxLod,
                        camX, camZ, leadCamX, leadCamZ, hasVelLead);
            }
            int entryCount = diskCache.collectLoadedColumnBestLodEntries(
                    cx, cz, preferredLod, clampedMaxLod, columnScratch);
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
                    // Allow .vclod pre-seeding for STATE_DIRTY live sections awaiting LOD 0 (resLod < 0),
                    // while never competing with STATE_IN_FLIGHT / PRESSURE_EVICTED / EMPTY sections.
                    if (liveState == WorldSectionResidencyTable.STATE_IN_FLIGHT
                            || liveState == WorldSectionResidencyTable.STATE_PRESSURE_EVICTED
                            || liveState == WorldSectionResidencyTable.STATE_EMPTY) {
                        continue;
                    }
                }
                if (!liveLoaded && resLod == 0) {
                    replacedStaleLod0 = true;
                }
                java.util.function.Supplier<BackgroundSectionPacker.PackedSectionPayload> packSup =
                        () -> BackgroundSectionPacker.packVclodEntry(entry, diskCache.materialUvLookup());
                boundScheduler.submitHorizonJob(
                        liveKey, entry.lodLevel(), sourceKind, 0L, packSup);
                enqueued++;
                enqueuedMask |= sectionBit(sy);
                dispatched++;
            }
            if (!liveLoaded) {
                long keepMask = enqueuedMask | residentMask;
                long staleMask = residency.horizonResidentMask(cx, cz) & ~keepMask;
                // When transitioning LODs or replacing a column whose horizon mask was cleared by
                // partial eviction, also sweep [-4..20] for any mismatching GPU LOD >= 1 sections so
                // zero orphan LOD 3/4 caps can survive above finer LOD 1/2 terrain.
                if (enqueued > 0) {
                    int targetEntryLod = columnScratch.getFirst().lodLevel() & 0xFF;
                    for (int sy = -4; sy <= 20; sy++) {
                        long bit = sectionBit(sy);
                        if ((keepMask & bit) == 0L) {
                            int curGpuLod = residentPredicate.residentLod(cx, sy, cz);
                            if (curGpuLod >= 0 && curGpuLod != targetEntryLod) {
                                staleMask |= bit;
                            }
                        }
                    }
                }
                while (staleMask != 0L) {
                    int bit = Long.numberOfTrailingZeros(staleMask);
                    staleMask &= (staleMask - 1L);
                    int sy = bit - 16;
                    if (residentPredicate.residentLod(cx, sy, cz) >= 0) {
                        java.util.function.Supplier<BackgroundSectionPacker.PackedSectionPayload> emptySup =
                                () -> EMPTY_HORIZON_PAYLOAD;
                        boundScheduler.submitHorizonJob(
                                NodeKey.packLod0(cx, sy, cz), preferredLod,
                                SectionSourceKind.EMPTY_TOMBSTONE, 0L, emptySup);
                        enqueued++;
                        enqueuedMask |= (1L << bit);
                        dispatched++;
                    }
                }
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
        switch (lane) {
            case LANE_INTERIOR -> {
                interiorPreSeedRing = ring;
                interiorPreSeedPerimIdx = perimIdx;
            }
            case LANE_FORWARD_NEAR -> {
                forwardNearRing = ring;
                forwardNearPerimIdx = perimIdx;
            }
            case LANE_NEAR_360 -> {
                near360Ring = ring;
                near360PerimIdx = perimIdx;
            }
            case LANE_FORWARD_OUTER -> {
                forwardScanRing = ring;
                forwardScanPerimeterIdx = perimIdx;
            }
            default -> {
                scanRing = ring;
                scanPerimeterIdx = perimIdx;
            }
        }
        return dispatched;
    }

    private static byte selectHorizonTargetLod(
            int cx, int cz, int prevHorizonLod,
            ClipmapLodManager clipmapLodManager, int clampedMaxLod,
            double camX, double camZ, double leadCamX, double leadCamZ, boolean hasVelLead) {
        double centerX = (cx << 4) + 8.0;
        double centerZ = (cz << 4) + 8.0;
        double curHoriz = Math.hypot(centerX - camX, centerZ - camZ);
        double effHoriz = curHoriz;
        if (hasVelLead) {
            double leadHoriz = Math.hypot(centerX - leadCamX, centerZ - leadCamZ);
            if (leadHoriz < curHoriz) {
                effHoriz = leadHoriz;
            }
        }
        int currentForHysteresis = prevHorizonLod >= 1 ? prevHorizonLod : -1;
        return (byte) Math.clamp(
                clipmapLodManager.selectLodWithHysteresis(effHoriz, effHoriz, currentForHysteresis),
                1, clampedMaxLod);
    }

    private void rewindScanForLoadedRegion(long rKey) {
        if (scanOriginCx == Integer.MIN_VALUE || scanMaxRadius <= 0) {
            return;
        }
        int rx = (int) (rKey >> 32);
        int rz = (int) rKey;
        int minCx = rx << VclodRegionDiskCache.REGION_SHIFT;
        int maxCx = minCx + VclodRegionDiskCache.REGION_SIZE_CHUNKS - 1;
        int minCz = rz << VclodRegionDiskCache.REGION_SHIFT;
        int maxCz = minCz + VclodRegionDiskCache.REGION_SIZE_CHUNKS - 1;
        int dx = scanOriginCx < minCx ? (minCx - scanOriginCx) : (scanOriginCx > maxCx ? (scanOriginCx - maxCx) : 0);
        int dz = scanOriginCz < minCz ? (minCz - scanOriginCz) : (scanOriginCz > maxCz ? (scanOriginCz - maxCz) : 0);
        int regionMinRing = Math.max(dx, dz);
        if (regionMinRing <= scanMaxRadius) {
            int retryTarget = Math.max(scanMinRing, regionMinRing);
            if (retryTarget <= scanRing) {
                scanRing = retryTarget;
                scanPerimeterIdx = 0;
            }
            if (retryTarget <= forwardNearRing) {
                forwardNearRing = retryTarget;
                forwardNearPerimIdx = 0;
            }
            if (retryTarget <= near360Ring) {
                near360Ring = retryTarget;
                near360PerimIdx = 0;
            }
            if (retryTarget <= forwardScanRing) {
                forwardScanRing = retryTarget;
                forwardScanPerimeterIdx = 0;
            }
            if (regionMinRing < scanMinRing && regionMinRing <= interiorPreSeedRing) {
                interiorPreSeedRing = regionMinRing;
                interiorPreSeedPerimIdx = 0;
            }
        }
    }

    private void rewindScanForColumn(int cx, int cz) {
        if (scanOriginCx == Integer.MIN_VALUE || scanMaxRadius <= 0) {
            return;
        }
        int dx = cx - scanOriginCx;
        int dz = cz - scanOriginCz;
        int ring = Math.max(Math.abs(dx), Math.abs(dz));
        if (ring < scanMinRing && ring <= interiorPreSeedRing) {
            interiorPreSeedRing = ring;
            interiorPreSeedPerimIdx = 0;
        }
        if (ring >= 1 && ring <= scanMaxRadius) {
            if (ring <= scanRing) {
                scanRing = ring;
                scanPerimeterIdx = 0;
            }
            boolean inFwd = !hasLastForwardDir
                    || (dx * lastForwardUnitX + dz * lastForwardUnitZ) >= FORWARD_CONE_COS_THRESHOLD * ring;
            if (inFwd) {
                if (ring <= forwardNearRing) {
                    forwardNearRing = ring;
                    forwardNearPerimIdx = 0;
                }
                if (ring <= forwardScanRing) {
                    forwardScanRing = ring;
                    forwardScanPerimeterIdx = 0;
                }
            }
        }
    }

    private static long sectionBit(int sy) {
        return WorldSectionResidencyTable.horizonSectionBit(sy);
    }
}
