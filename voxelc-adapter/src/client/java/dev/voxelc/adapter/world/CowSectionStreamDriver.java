package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.MacroVoxelDownsampler;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.streaming.NodeKey;
import dev.voxelc.core.streaming.SectionSourceKind;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Util;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Authoritative main-thread COW section streaming driver connecting {@link WorldStreamingScheduler}
 * to {@link TerrainCoordinator} via microsecond {@link CowSectionSnapshot} pushes ({@code FR-4}).
 *
 * <p>Holds zero {@code RenderSectionRegion} references and closes the full residency loop:
 * <ul>
 *   <li>Gates main-thread snapshot polling by {@link TerrainCoordinator} queue headroom;</li>
 *   <li>Re-dirties already-tracked horizontal neighbors on chunk load / biome update and
 *       face-adjacent neighbors on light updates;</li>
 *   <li>Evicts old GPU slots cleanly whenever a previously resident section becomes all-air;</li>
 *   <li>Commits residency solely from real GPU upload outcomes and restores dropped, slab-rejected,
 *       or retention-evicted still-loaded sections back to {@code STATE_DIRTY}.</li>
 * </ul>
 */
public final class CowSectionStreamDriver {

    /** Maximum COW snapshots captured on the main client thread per frame. */
    public static final int DEFAULT_MAX_SNAPSHOTS_PER_FRAME = 48;
    /** Minimum COW snapshots guaranteed per frame before enforcing the main-thread capture time budget. */
    private static final int MIN_SNAPSHOTS_PER_FRAME = 1;
    /** Minimum COW snapshots guaranteed per frame during heavy live LOD 0 backlog bursts. */
    private static final int MIN_BURST_SNAPSHOTS_PER_FRAME = 4;
    /** Soft steady-state main-thread COW snapshot capture time budget ({@code 0.35 ms}). */
    private static final long MAX_SNAPSHOT_CAPTURE_BUDGET_NANOS = 350_000L;
    /** Burst main-thread COW snapshot capture budget ({@code 0.90 ms}) when live dirty backlog exceeds 48 sections. */
    private static final long BURST_SNAPSHOT_CAPTURE_BUDGET_NANOS = 900_000L;
    /** Live in-range dirty backlog threshold activating burst COW snapshot capture. */
    private static final int BURST_DIRTY_BACKLOG_THRESHOLD = 48;

    private static final int[] FACE_DX = {1, -1, 0, 0, 0, 0};
    private static final int[] FACE_DY = {0, 0, 1, -1, 0, 0};
    private static final int[] FACE_DZ = {0, 0, 0, 0, 1, -1};

    private static final SubchunkExtractor.ExtractedSection EMPTY_AIR_SECTION =
            new SubchunkExtractor.ExtractedSection(
                    new SectionSnapshot(
                            new boolean[18 * 18 * 18],
                            new boolean[18 * 18 * 18],
                            new boolean[18 * 18 * 18],
                            new byte[18 * 18 * 18],
                            new int[256],
                            0,
                            (_, _, _, _) -> new SectionSnapshot.FaceMaterial(0, 0, false)),
                    new long[64],
                    dev.voxelc.core.lod.Stream1QuadList.EMPTY,
                    0,
                    0);

    private final WorldStreamingScheduler scheduler;
    private final long[] batchKeys = new long[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final byte[] batchLods = new byte[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final int[] batchFlags = new int[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final long[] batchGens = new long[WorldStreamingScheduler.MAX_POLL_BATCH];

    private int minSecY = -4;
    private int maxSecY = 20;
    private boolean initialWorldSeeded;
    private volatile VclodRegionDiskCache vclodDiskCache;
    private volatile VclodHorizonStreamer.ResidentSectionPredicate residentSectionPredicate;
    private final Set<Long> unlitLoadedColumns = ConcurrentHashMap.newKeySet();
    private final Set<Long> tierBMacroCardSections = ConcurrentHashMap.newKeySet();
    private int lastObservedTierAEpoch;

    public CowSectionStreamDriver() {
        this(new WorldStreamingScheduler());
    }

    public CowSectionStreamDriver(WorldStreamingScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    /** Attaches the {@code .vclod} LZ4 region disk cache for warm {@code LOD >= 1} hits and write-behind persistence. */
    public void setVclodDiskCache(VclodRegionDiskCache cache) {
        this.vclodDiskCache = cache;
    }

    /** Attaches a GPU-residency predicate so air sections can evict prior {@code .vclod} proxy slots. */
    public void setResidentSectionPredicate(VclodHorizonStreamer.ResidentSectionPredicate predicate) {
        this.residentSectionPredicate = predicate;
    }

    public WorldStreamingScheduler scheduler() {
        return scheduler;
    }

    /** Binds {@link WorldStreamingScheduler} as the sole producer into {@code coordinator} for horizon tasks. */
    public static void bindHorizonCoordinator(
            WorldStreamingScheduler scheduler, TerrainCoordinator coordinator) {
        if (scheduler == null || coordinator == null || scheduler.isHorizonCoordinatorBound(coordinator)) {
            return;
        }
        scheduler.setHorizonTaskSink((nodeKey, lodLevel, sourceKind, compileStartNanos, payloadTask) -> {
            if (!(payloadTask instanceof Supplier<?> rawSupplier)) {
                return false;
            }
            @SuppressWarnings("unchecked")
            Supplier<BackgroundSectionPacker.PackedSectionPayload> supplier =
                    (Supplier<BackgroundSectionPacker.PackedSectionPayload>) rawSupplier;
            coordinator.enqueuePackedSection(
                    NodeKey.originSectionX(nodeKey),
                    NodeKey.originSectionY(nodeKey),
                    NodeKey.originSectionZ(nodeKey),
                    false,
                    compileStartNanos,
                    sourceKind,
                    supplier);
            return true;
        }, coordinator);
    }

    /**
     * Authoritative MC 26.3 light-readiness check: {@code ClientPacketListener.handleLevelChunkWithLight}
     * installs {@code LevelChunk} into {@code ClientChunkCache} before {@code ClientLevel.pollLightUpdates()}
     * executes {@code applyLightData} + {@code setLightEnabled(pos, true)} + {@code enableChunkLight}.
     */
    static boolean isColumnLightReady(ClientLevel level, int chunkX, int chunkZ) {
        if (level == null) {
            return true;
        }
        var lightEngine = level.getLightEngine();
        if (lightEngine == null || !lightEngine.lightOnInColumn(SectionPos.getZeroNode(chunkX, chunkZ))) {
            return false;
        }
        if (!level.dimensionType().hasSkyLight()) {
            return true;
        }
        LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk == null) {
            return true;
        }
        int minSectionY = level.getMinSectionY();
        int topNonAirSy = resolveTopNonAirSy(chunk.getSections(), minSectionY);
        int probeSy = topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                ? minSectionY : (topNonAirSy + 1);
        if (probeSy > level.getMaxSectionY()) {
            return true;
        }
        var skyListener = lightEngine.getLayerListener(LightLayer.SKY);
        DataLayer skyAbove = skyListener != null ? skyListener.getDataLayerData(SectionPos.of(chunkX, probeSy, chunkZ)) : null;
        return skyAbove == null || !skyAbove.isDefinitelyFilledWith(0);
    }

    static int resolveTopNonAirSy(LevelChunkSection[] sections, int levelMinSecY) {
        if (sections == null) {
            return WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
        }
        for (int i = sections.length - 1; i >= 0; i--) {
            LevelChunkSection sec = sections[i];
            if (sec != null && !sec.hasOnlyAir()) {
                return levelMinSecY + i;
            }
        }
        return WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
    }

    /**
     * Marks all non-air sections (and any air sections replacing a previously resident GPU slot)
     * of a newly loaded chunk column dirty, and re-dirties already-tracked sections in the 8
     * adjacent horizontal chunk columns so chunk-border faces, AO, fluids, and 18^3 CTM halos heal.
     */
    public void onChunkLoaded(ClientLevel level, int chunkX, int chunkZ) {
        if (level == null) {
            scheduler.onChunkColumnLoaded(chunkX, chunkZ, minSecY, maxSecY);
            dirtyTrackedHorizontalNeighbors(chunkX, chunkZ, minSecY, maxSecY, WorldSectionResidencyTable.DIRTY_GEO);
            return;
        }
        updateVerticalBounds(level);
        LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk == null) {
            return;
        }
        LevelChunkSection[] sections = chunk.getSections();
        int levelMinSecY = level.getMinSectionY();
        int topNonAirSy = WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
        boolean lightReady = isColumnLightReady(level, chunkX, chunkZ);
        // Top-down iteration ensures surface & canopy sections enter residency first and records topNonAirSy.
        for (int i = sections.length - 1; i >= 0; i--) {
            int sy = levelMinSecY + i;
            LevelChunkSection sec = sections[i];
            boolean onlyAir = (sec == null || sec.hasOnlyAir());
            if (!onlyAir) {
                if (topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                    topNonAirSy = sy;
                }
                if (lightReady) {
                    scheduler.onSectionDirty(chunkX, sy, chunkZ, WorldSectionResidencyTable.DIRTY_GEO);
                }
            } else if (lightReady) {
                // If a chunk packet (or prior .vclod proxy) left a GPU slot for an now-air section, re-dirty to evict ghost geometry.
                long key = NodeKey.packLod0(chunkX, sy, chunkZ);
                var gpuPred = this.residentSectionPredicate;
                if (scheduler.residency().hasGpuSlot(key)
                        || scheduler.residency().stateOf(key) == WorldSectionResidencyTable.STATE_IN_FLIGHT
                        || (gpuPred != null && gpuPred.isResident(chunkX, sy, chunkZ))) {
                    scheduler.onSectionDirty(chunkX, sy, chunkZ, WorldSectionResidencyTable.DIRTY_GEO);
                }
            }
        }
        scheduler.setColumnTopSectionY(chunkX, chunkZ, topNonAirSy);
        long colPacked = NodeKey.packLod0(chunkX, 0, chunkZ);
        if (lightReady) {
            unlitLoadedColumns.remove(colPacked);
            dirtyNeighborsWithSharedBoundaryDelta(level, chunkX, chunkZ, sections, levelMinSecY);
        } else {
            unlitLoadedColumns.add(colPacked);
        }
    }

    /** Marks the {@code 3×3} chunk neighborhood biome-dirty upon {@code ClientChunkCache.replaceBiomes}. */
    public void onBiomesReplaced(int chunkX, int chunkZ) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int sy = minSecY; sy <= maxSecY; sy++) {
                    scheduler.onTrackedSectionDirty(chunkX + dx, sy, chunkZ + dz, WorldSectionResidencyTable.DIRTY_BIOME);
                }
            }
        }
    }

    /** Evicts an unloaded chunk column from the authoritative residency table. */
    public void onChunkUnload(int chunkX, int chunkZ) {
        unlitLoadedColumns.remove(NodeKey.packLod0(chunkX, 0, chunkZ));
        scheduler.onChunkColumnUnloaded(chunkX, chunkZ, minSecY, maxSecY);
    }

    /**
     * Marks the containing section (and any {@code ±1} face/edge/corner neighbor sections when the
     * edited block lies on a {@code 0} or {@code 15} section boundary) as high-priority dirty so
     * {@code 18×18×18} halo AO, face culling, and future CTM stay exact on the same frame.
     */
    public void onBlockDirty(BlockPos pos) {
        if (pos == null) return;
        int bx = pos.getX(), by = pos.getY(), bz = pos.getZ();
        int sx = SectionPos.blockToSectionCoord(bx), sy = SectionPos.blockToSectionCoord(by), sz = SectionPos.blockToSectionCoord(bz);
        int lx = bx & 15, ly = by & 15, lz = bz & 15;
        int neighborFlags = WorldSectionResidencyTable.DIRTY_GEO | WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY;
        int syncFlags = neighborFlags | WorldSectionResidencyTable.DIRTY_SYNC_EDIT;
        for (int nsy = sy + (ly == 0 ? -1 : 0); nsy <= sy + (ly == 15 ? 1 : 0); nsy++) {
            for (int nsz = sz + (lz == 0 ? -1 : 0); nsz <= sz + (lz == 15 ? 1 : 0); nsz++) {
                for (int nsx = sx + (lx == 0 ? -1 : 0); nsx <= sx + (lx == 15 ? 1 : 0); nsx++) {
                    scheduler.onSectionDirty(nsx, nsy, nsz, (nsx == sx && nsy == sy && nsz == sz) ? syncFlags : neighborFlags);
                }
            }
        }
    }

    public void onSectionDirtyWithNeighbors(int sx, int sy, int sz) {
        int neighborFlags = WorldSectionResidencyTable.DIRTY_GEO | WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY;
        scheduler.onSectionRangeDirty(sx - 1, sy - 1, sz - 1, sx + 1, sy + 1, sz + 1, neighborFlags);
        scheduler.onSectionDirty(sx, sy, sz, neighborFlags | WorldSectionResidencyTable.DIRTY_SYNC_EDIT);
    }

    public void onSectionRangeDirty(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        scheduler.onSectionRangeDirty(minX, minY, minZ, maxX, maxY, maxZ, WorldSectionResidencyTable.DIRTY_GEO);
    }

    public int unlitLoadedColumnCount() { return unlitLoadedColumns.size(); }
    public boolean isColumnWaitingForLight(int cx, int cz) {
        return unlitLoadedColumns.contains(NodeKey.packLod0(cx, 0, cz));
    }
    public static boolean isColumnSkyAboveZero(ClientLevel level, int chunkX, int chunkZ) {
        if (level == null || !level.dimensionType().hasSkyLight()) return false;
        var lightEngine = level.getLightEngine();
        if (lightEngine == null) return false;
        LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk == null) return false;
        int minSectionY = level.getMinSectionY();
        int topNonAirSy = resolveTopNonAirSy(chunk.getSections(), minSectionY);
        int probeSy = topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y ? minSectionY : (topNonAirSy + 1);
        if (probeSy > level.getMaxSectionY()) return false;
        var skyListener = lightEngine.getLayerListener(LightLayer.SKY);
        DataLayer skyAbove = skyListener != null ? skyListener.getDataLayerData(SectionPos.of(chunkX, probeSy, chunkZ)) : null;
        return skyAbove != null && skyAbove.isDefinitelyFilledWith(0);
    }

    public void onLightUpdate(int sx, int sy, int sz) {
        // Only dirty sections already tracked in residency; vanilla/ScalableLux light packets fire for
        // all 24 vertical sections including 14+ all-air sky sections that must not flood dirtyCount.
        scheduler.onTrackedSectionDirty(sx, sy, sz, WorldSectionResidencyTable.DIRTY_LIGHT);
        for (int d = 0; d < 6; d++) {
            scheduler.onTrackedSectionDirty(sx + FACE_DX[d], sy + FACE_DY[d], sz + FACE_DZ[d], WorldSectionResidencyTable.DIRTY_LIGHT);
        }
    }

    public void requestFullReseed() { initialWorldSeeded = false; }
    public void onWorldReset() {
        initialWorldSeeded = false;
        unlitLoadedColumns.clear();
        tierBMacroCardSections.clear();
        scheduler.onWorldReset();
    }
    public void onSectionDropped(int sx, int sy, int sz) { scheduler.onSectionDropped(sx, sy, sz); }
    public void onSectionUploadOutcome(int sx, int sy, int sz, byte lodLevel, boolean uploaded, boolean empty) {
        scheduler.onSectionUploadOutcome(sx, sy, sz, lodLevel, uploaded, empty);
    }
    public void onSectionUploadOutcome(int sx, int sy, int sz, boolean uploaded, boolean empty) {
        scheduler.onSectionUploadOutcome(sx, sy, sz, (byte) 0, uploaded, empty);
    }
    public void onArenaSectionEvicted(int sx, int sy, int sz) { scheduler.onArenaSectionEvicted(sx, sy, sz); }

    /**
     * Advances velocity prediction, seeds already-loaded spawn chunks once on world entry, polls a
     * bounded batch of dirty coordinates (gated by {@link TerrainCoordinator} queue headroom),
     * captures microsecond COW {@link CowSectionSnapshot}s on the main thread, and submits them to
     * {@link TerrainCoordinator}.
     *
     * @return number of COW snapshots dispatched this frame
     */
    public int pumpMainThreadSnapshots(
            ClientLevel level,
            double camX,
            double camY,
            double camZ,
            double dtSeconds,
            int seedRadiusChunks,
            float[] clipmapRingRadiiBlocks,
            TerrainCoordinator coordinator,
            MacroMaskRegistry cutoutAlphaMaskRegistry,
            ResourcePackAssetContext assetContext,
            int maxSnapshotsPerFrame
    ) {
        if (level == null || coordinator == null || assetContext == null) {
            return 0;
        }
        updateVerticalBounds(level);
        if (!initialWorldSeeded) {
            seedLoadedChunksOnce(level, camX, camZ, Math.clamp(seedRadiusChunks, 4, 64));
            initialWorldSeeded = true;
        }
        drainUnlitLoadedColumns(level, 64);
        int curTierAEpoch = assetContext.blockMaterials().tierAPromotionEpoch();
        if (curTierAEpoch != lastObservedTierAEpoch) {
            lastObservedTierAEpoch = curTierAEpoch;
            if (!tierBMacroCardSections.isEmpty()) {
                for (long sk : java.util.List.copyOf(tierBMacroCardSections)) {
                    tierBMacroCardSections.remove(sk);
                    scheduler.residency().markDirtyIfTracked(
                            VclodCodec.unpackV4X(sk), VclodCodec.unpackV4Y(sk), VclodCodec.unpackV4Z(sk),
                            WorldSectionResidencyTable.DIRTY_GEO);
                }
            }
        }
        scheduler.setMaxStreamingDistanceSections(Math.max(4, seedRadiusChunks) + 1);
        scheduler.updateCamera(camX, camY, camZ, dtSeconds, clipmapRingRadiiBlocks);

        // Keep worker pool saturated during live LOD 0 streaming while bounding main-thread queue depth.
        int workerPacedCap = Math.min(
                coordinator.maxQueuedSections(),
                Math.max(64, coordinator.totalWorkerThreadCount() * 16));
        int queued = coordinator.queuedCount();
        if (!scheduler.residency().hasHighPriorityDirty() && queued > (workerPacedCap * 3) / 4) {
            return 0;
        }
        boolean burstBacklog = scheduler.inRangeDirtyCount() > BURST_DIRTY_BACKLOG_THRESHOLD;
        int minSnapshots = burstBacklog ? MIN_BURST_SNAPSHOTS_PER_FRAME : MIN_SNAPSHOTS_PER_FRAME;
        long captureBudgetNanos = burstBacklog
                ? BURST_SNAPSHOT_CAPTURE_BUDGET_NANOS
                : MAX_SNAPSHOT_CAPTURE_BUDGET_NANOS;
        int queueHeadroom = Math.max(0, workerPacedCap - queued);
        int pendingHeadroom = Math.max(0, TerrainCoordinator.MAX_PENDING_UPLOADS - coordinator.pendingUploadCount());
        int cappedBudget = Math.min(Math.min(maxSnapshotsPerFrame, WorldStreamingScheduler.MAX_POLL_BATCH),
                Math.min(queueHeadroom, pendingHeadroom));
        if (cappedBudget <= 0) {
            return 0;
        }

        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        int levelMinSecY = level.getMinSectionY();
        int levelMaxSecY = level.getMaxSectionY();
        long epoch = scheduler.worldEpoch();
        long compileStartNanos = Util.getNanos();
        VclodRegionDiskCache diskCache = this.vclodDiskCache;
        int dispatched = 0;

        for (int pollRound = 0; pollRound < 4 && dispatched < maxSnapshotsPerFrame; pollRound++) {
            int remQueue = Math.max(0, workerPacedCap - coordinator.queuedCount());
            int remPending = Math.max(0, TerrainCoordinator.MAX_PENDING_UPLOADS - coordinator.pendingUploadCount());
            int roundBudget = Math.min(
                    Math.min(maxSnapshotsPerFrame - dispatched, WorldStreamingScheduler.MAX_POLL_BATCH),
                    Math.min(remQueue, remPending));
            if (roundBudget <= 0) {
                break;
            }
            int polled = scheduler.pollNextBatch(roundBudget, batchKeys, batchLods, batchFlags, batchGens);
            if (polled == 0) {
                break;
            }
            boolean hitBudgetLimit = false;
            for (int i = 0; i < polled; i++) {
                int flags = batchFlags[i];
                boolean highPrio = (flags & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY) != 0;
                if (!highPrio && dispatched >= minSnapshots
                        && (Util.getNanos() - compileStartNanos) >= captureBudgetNanos) {
                    for (int j = i; j < polled; j++) {
                        scheduler.onSectionCancelled(batchKeys[j], epoch, batchGens[j], batchFlags[j]);
                    }
                    hitBudgetLimit = true;
                    break;
                }

            long key = batchKeys[i];
            int sx = NodeKey.originSectionX(key);
            int sy = NodeKey.originSectionY(key);
            int sz = NodeKey.originSectionZ(key);
            long vclodKey = VclodCodec.packV4SectionKey(sx, sy, sz);
            byte targetLod = batchLods[i];
            long gen = batchGens[i];

            LevelChunk centerChunk = level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
            if (centerChunk == null || sy < levelMinSecY || sy > levelMaxSecY) {
                scheduler.residency().removeSection(key);
                continue;
            }
            if (!isColumnLightReady(level, sx, sz)) {
                // Never bounce unlit sections back to STATE_DIRTY (prevents infinite terrainPendingCount > 0!).
                // Existing GPU slots remain settled until enableChunkLight re-dirties; new sections await unlitLoadedColumns.
                if (scheduler.residency().hasGpuSlot(key)) {
                    scheduler.onSectionCompleted(key, epoch, gen, scheduler.residency().residentLodOf(key), false);
                } else {
                    unlitLoadedColumns.add(NodeKey.packLod0(sx, 0, sz));
                    scheduler.residency().removeSection(key);
                }
                continue;
            }
            LevelChunkSection[] chunkSections = centerChunk.getSections();
            int secIdx = level.getSectionIndexFromSectionY(sy);
            LevelChunkSection centerSec = (secIdx >= 0 && secIdx < chunkSections.length) ? chunkSections[secIdx] : null;
            if (centerSec == null || centerSec.hasOnlyAir()) {
                var gpuPred = this.residentSectionPredicate;
                boolean hasGpuSlot = scheduler.residency().hasGpuSlot(key)
                        || (gpuPred != null && gpuPred.isResident(sx, sy, sz));
                if (!hasGpuSlot) {
                    scheduler.onSectionCompleted(key, epoch, gen, targetLod, true);
                    continue;
                }
                coordinator.enqueueSection(sx, sy, sz, true, compileStartNanos, () -> EMPTY_AIR_SECTION);
                dispatched++;
                continue;
            }

            // Fast-path DIRTY_LIGHT: update LightGrid & SectionMeta in place with 0 geometry/GreedyMesher work!
            // Fall through if an in-RAM .vclod LOD 1/2 entry has poisoned 0x00 light so macro horizon refreshes too.
            VclodCodec.RegionEntry existingLod1ForLight = (diskCache != null && targetLod == 0)
                    ? diskCache.findSectionInRam(vclodKey, (byte) 1) : null;
            VclodCodec.RegionEntry existingLod2ForLight = (diskCache != null && targetLod == 0)
                    ? diskCache.findSectionInRam(vclodKey, (byte) 2) : null;
            boolean lightOnlyDirty = targetLod == 0
                    && (flags & WorldSectionResidencyTable.DIRTY_LIGHT) != 0
                    && (flags & (WorldSectionResidencyTable.DIRTY_GEO
                            | WorldSectionResidencyTable.DIRTY_BIOME
                            | WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY)) == 0
                    && scheduler.residency().hasGpuSlot(key)
                    && scheduler.residency().residentLodOf(key) == 0
                    && (existingLod1ForLight == null || existingLod1ForLight.uniformLight() != 0)
                    && (existingLod2ForLight == null || existingLod2ForLight.uniformLight() != 0);
            if (lightOnlyDirty) {
                CowSectionSnapshot lightSnap = CowSectionSnapshot.captureLightOnly(level, sx, sy, sz, epoch, gen);
                if (lightSnap != null) {
                    coordinator.enqueuePackedSection(
                            sx, sy, sz, false, compileStartNanos, SectionSourceKind.LIVE_WORLD,
                            CowSectionSnapshot.wrapReleaseTask(lightSnap,
                                    s -> BackgroundSectionPacker.packLightOnly(s.packLightGrid(), 0)));
                    dispatched++;
                    continue;
                }
            }

            boolean bypassDiskCache = (flags & (WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY
                    | WorldSectionResidencyTable.DIRTY_LIGHT
                    | WorldSectionResidencyTable.DIRTY_BIOME)) != 0;
            if (targetLod > 0 && !bypassDiskCache && diskCache != null) {
                VclodCodec.RegionEntry ramHit = diskCache.findSectionInRam(vclodKey, targetLod);
                if (ramHit != null) {
                    MacroVoxelDownsampler.MaterialUvLookup cachedUv = trackedUvLookup(
                            assetContext.blockMaterials(), vclodKey, tierBMacroCardSections);
                    coordinator.enqueuePackedSection(
                            sx, sy, sz, false, compileStartNanos, SectionSourceKind.VCLOD_CACHE,
                            () -> BackgroundSectionPacker.packVclodEntry(ramHit, cachedUv));
                    dispatched++;
                    continue;
                }
                int rx = sx >> VclodRegionDiskCache.REGION_SHIFT;
                int rz = sz >> VclodRegionDiskCache.REGION_SHIFT;
                if (diskCache.hasRegionData(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
                    if (targetLod == 1) {
                        diskCache.requestAsyncLod1RegionLoad(rx, rz);
                    } else {
                        diskCache.requestAsyncRegionLoad(rx, rz);
                    }
                }
            }

            CowSectionSnapshot snapshot = CowSectionSnapshot.captureForLod(
                    level, centerChunk, sx, sy, sz, targetLod, epoch, gen);
            if (snapshot == null) {
                scheduler.residency().removeSection(key);
                continue;
            }
            populateNeighborOctants(snapshot, scheduler.residency(), sx, sy, sz);
            if (snapshot.centerOnlyAir() && (flags & WorldSectionResidencyTable.DIRTY_SYNC_EDIT) == 0) {
                snapshot.release();
                BackgroundSectionPacker.PackedSectionPayload emptyPayload =
                        BackgroundSectionPacker.emptyAirPayload(targetLod);
                coordinator.enqueuePackedSection(
                        sx, sy, sz, highPrio, compileStartNanos,
                        SectionSourceKind.EMPTY_TOMBSTONE, () -> emptyPayload);
                dispatched++;
                continue;
            }

            if (targetLod > 0) {
                dispatchMacroLodSection(
                        vclodKey, sx, sy, sz, targetLod, highPrio, bypassDiskCache, compileStartNanos,
                        snapshot, coordinator, assetContext);
                dispatched++;
                continue;
            }

            int chebCam = Math.max(Math.abs(sx - camSecX),
                    Math.max(Math.abs(sy - camSecY), Math.abs(sz - camSecZ)));
            SectionPos sectionPos = snapshot.sectionPos();
            if (highPrio) {
                // Fuse extract + GreedyMesher pack inside wrapReleaseTask so CowSectionSnapshot.biomeGrid
                // remains alive during Stream 0 resolveSolidFaceMaterial (prevents gray grass on high-prio updates).
                Supplier<BackgroundSectionPacker.PackedSectionPayload> packer =
                        CowSectionSnapshot.wrapReleaseTask(snapshot, s -> {
                            BackgroundSectionPacker.PackedSectionPayload lod0Packed = extractAndPackFullLod0Section(
                                    sectionPos, s, assetContext, cutoutAlphaMaskRegistry);
                            scheduler.residency().publishOctantFullOpaque8(
                                    key, s.worldEpoch(), s.generation(), s.computedOctantFullOpaque8());
                            if (diskCache != null && !s.centerOnlyAir()) {
                                scheduleLiveLod1Archive(
                                        coordinator, coordinator.worldEpoch(), vclodKey, true,
                                        s, assetContext.blockStateDescriptors(), diskCache);
                            }
                            return lod0Packed;
                        });
                boolean syncEdit = (flags & WorldSectionResidencyTable.DIRTY_SYNC_EDIT) != 0;
                if (syncEdit && chebCam <= WorldStreamingScheduler.IMMEDIATE_EDIT_RADIUS_SECTIONS) {
                    coordinator.enqueuePackedSectionSync(sx, sy, sz, compileStartNanos, packer);
                } else {
                    coordinator.enqueuePackedSection(sx, sy, sz, true, compileStartNanos, packer);
                }
            } else {
                // Route background LOD 0 streaming through CameraSectionPriorityQueue (zero FIFO trail backlog!)
                // and short-circuit to macro LOD 1..3 if the player already flew past R_0 + 32m while queued.
                coordinator.enqueuePackedSection(sx, sy, sz, false, compileStartNanos,
                        CowSectionSnapshot.wrapReleaseTask(snapshot, s -> {
                    byte liveLod = scheduler.currentTargetLodForSection(sx, sy, sz, 0);
                    if (liveLod > 0) {
                        if (!bypassDiskCache && diskCache != null) {
                            VclodCodec.RegionEntry cached = diskCache.findSection(vclodKey, liveLod);
                            if (cached != null) {
                                return BackgroundSectionPacker.packVclodEntry(
                                        cached, trackedUvLookup(assetContext.blockMaterials(), vclodKey, tierBMacroCardSections));
                            }
                        }
                        return buildAndCacheMacroPayload(vclodKey, liveLod, s, assetContext, diskCache);
                    }
                    BackgroundSectionPacker.PackedSectionPayload lod0Packed = extractAndPackFullLod0Section(
                            sectionPos, s, assetContext, cutoutAlphaMaskRegistry);
                    scheduler.residency().publishOctantFullOpaque8(
                            key, s.worldEpoch(), s.generation(), s.computedOctantFullOpaque8());
                    if (diskCache != null && !s.centerOnlyAir()) {
                        int rx = sx >> VclodRegionDiskCache.REGION_SHIFT;
                        int rz = sz >> VclodRegionDiskCache.REGION_SHIFT;
                        boolean regionExistsOnDisk = diskCache.hasRegionData(rx, rz);
                        if (!bypassDiskCache && regionExistsOnDisk && !diskCache.isRegionLoadedInRam(rx, rz)) {
                            // Never re-bake and dirty an already-persisted region on a read-only fly-by;
                            // load LOD 1 only (never slice L2..L4 super-nodes into RegionRamState!).
                            diskCache.requestAsyncLod1RegionLoad(rx, rz);
                        } else {
                            VclodCodec.RegionEntry existingLod1 = diskCache.findSectionInRam(vclodKey, (byte) 1);
                            if (bypassDiskCache || !regionExistsOnDisk || existingLod1 == null) {
                                scheduleLiveLod1Archive(
                                        coordinator, coordinator.worldEpoch(), vclodKey, bypassDiskCache,
                                        s, assetContext.blockStateDescriptors(), diskCache);
                            }
                        }
                    }
                    return lod0Packed;
                }));
            }
                dispatched++;
            }
            if (hitBudgetLimit || dispatched >= maxSnapshotsPerFrame) {
                break;
            }
        }
        return dispatched;
    }

    private void drainUnlitLoadedColumns(ClientLevel level, int maxColumns) {
        if (unlitLoadedColumns.isEmpty()) {
            return;
        }
        int drained = 0;
        var it = unlitLoadedColumns.iterator();
        while (drained < maxColumns && it.hasNext()) {
            long packed = it.next();
            int cx = NodeKey.originSectionX(packed);
            int cz = NodeKey.originSectionZ(packed);
            if (!isColumnLightReady(level, cx, cz)) {
                continue;
            }
            it.remove();
            onChunkLoaded(level, cx, cz);
            drained++;
        }
    }

    private static void populateNeighborOctants(
            CowSectionSnapshot snapshot, WorldSectionResidencyTable residency, int sx, int sy, int sz) {
        for (int d = 0; d < 6; d++) {
            snapshot.setNeighborOctantMask(
                    d, readNeighborOctantMask(residency, sx + FACE_DX[d], sy + FACE_DY[d], sz + FACE_DZ[d]));
        }
    }

    static int readNeighborOctantMask(WorldSectionResidencyTable residency, int nx, int ny, int nz) {
        if (nx < NodeKey.MIN_NXZ || nx > NodeKey.MAX_NXZ || nz < NodeKey.MIN_NXZ || nz > NodeKey.MAX_NXZ) {
            return 0;
        }
        int mask = (ny >= NodeKey.MIN_NY && ny <= NodeKey.MAX_NY)
                ? (residency.readNeighborOctantFullOpaque8(NodeKey.packLod0(nx, ny, nz)) & 0xFF)
                : 0;
        if (mask == 0) {
            int pny = ny >> 1;
            if (pny >= NodeKey.MIN_NY && pny <= NodeKey.MAX_NY) {
                mask = residency.readNeighborOctantFullOpaque8(NodeKey.fromSection(1, nx, ny, nz)) & 0xFF;
            }
        }
        return mask;
    }

    private static BackgroundSectionPacker.PackedSectionPayload extractAndPackFullLod0Section(
            SectionPos sectionPos,
            CowSectionSnapshot snapshot,
            ResourcePackAssetContext assetContext,
            MacroMaskRegistry cutoutAlphaMaskRegistry
    ) {
        BlockModelLighter.enableCaching();
        MinecraftSubchunkSource source = MinecraftSubchunkSource.acquirePooled(
                sectionPos, snapshot, assetContext, cutoutAlphaMaskRegistry);
        try {
            return SubchunkExtractor.extractAndPack(source, source.biomePalette());
        } finally {
            source.releasePooled();
            BlockModelLighter.clearCache();
        }
    }

    private void dispatchMacroLodSection(
            long sectionKey,
            int sx,
            int sy,
            int sz,
            byte targetLod,
            boolean highPrio,
            boolean bypassDiskCache,
            long compileStartNanos,
            CowSectionSnapshot snapshot,
            TerrainCoordinator coordinator,
            ResourcePackAssetContext assetContext
    ) {
        VclodRegionDiskCache diskCache = this.vclodDiskCache;
        Set<Long> tierBTrack = this.tierBMacroCardSections;
        coordinator.enqueuePackedSection(
                sx, sy, sz, highPrio, compileStartNanos, SectionSourceKind.LIVE_WORLD,
                CowSectionSnapshot.wrapReleaseTask(snapshot, s -> {
                    if (!bypassDiskCache && diskCache != null) {
                        VclodCodec.RegionEntry cached = diskCache.findSection(sectionKey, targetLod);
                        if (cached != null) {
                            return BackgroundSectionPacker.packVclodEntry(
                                    cached, trackedUvLookup(assetContext.blockMaterials(), sectionKey, tierBTrack));
                        }
                    }
                    return buildAndCacheMacroPayload(
                            sectionKey, targetLod, false, s, assetContext, diskCache, tierBTrack);
                }));
    }

    private static void scheduleLiveLod1Archive(
            TerrainCoordinator coordinator,
            long coordinatorEpoch,
            long sectionKey,
            boolean forceRefreshCache,
            CowSectionSnapshot snapshot,
            dev.voxelc.core.world.BlockStateDescriptorTable descriptors,
            VclodRegionDiskCache diskCache) {
        if (coordinator == null || snapshot == null || descriptors == null || diskCache == null) {
            return;
        }
        snapshot.retain();
        coordinator.trySubmitCodecTask(
                coordinatorEpoch,
                () -> {
                    try {
                        archiveLod1Section(sectionKey, forceRefreshCache, snapshot, descriptors, diskCache);
                    } finally {
                        snapshot.release();
                    }
                },
                snapshot::release);
    }

    /**
     * Archives canonical {@code LOD 1} geometry and {@code MacroCard16} proxies directly into
     * {@link VclodRegionDiskCache} without expanding wasted Stream-1 {@code GeneralQuad}s or
     * running {@link BackgroundSectionPacker#packMacroSection}.
     */
    static void archiveLod1Section(
            long sectionKey,
            boolean forceRefreshCache,
            CowSectionSnapshot snapshot,
            dev.voxelc.core.world.BlockStateDescriptorTable descriptors,
            VclodRegionDiskCache diskCache) {
        if (snapshot == null || snapshot.centerOnlyAir() || descriptors == null || diskCache == null) {
            return;
        }
        if (!forceRefreshCache && diskCache.findSectionInRam(sectionKey, (byte) 1) != null) {
            return;
        }
        var centerPos = snapshot.sectionPos().origin().offset(8, 8, 8);
        int grassTintArgb = 0xFF000000
                | (snapshot.getBlockTint(centerPos, BiomeColors.GRASS_COLOR_RESOLVER) & 0xFFFFFF);
        int foliageTintArgb = 0xFF000000
                | (snapshot.getBlockTint(centerPos, BiomeColors.FOLIAGE_COLOR_RESOLVER) & 0xFFFFFF);
        int waterTintArgb = 0xFF000000
                | (snapshot.getBlockTint(centerPos, BiomeColors.WATER_COLOR_RESOLVER) & 0xFFFFFF);
        MacroVoxelDownsampler.DownsampledSection lod1 = MacroVoxelDownsampler.downsampleLod1ForArchive(
                snapshot, descriptors, grassTintArgb, foliageTintArgb, waterTintArgb);
        if (lod1.quadCount() > 0 || lod1.macroCards16().length > 0) {
            diskCache.putDownsampledSection(
                    sectionKey, lod1, lod1.visibilityMask(), lod1.uniformLight(), System.nanoTime());
        }
    }

    static BackgroundSectionPacker.PackedSectionPayload buildAndCacheMacroPayload(
            long sectionKey,
            int targetLod,
            CowSectionSnapshot snapshot,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache
    ) {
        return buildAndCacheMacroPayload(sectionKey, targetLod, false, snapshot, assetContext, diskCache, null);
    }

    static BackgroundSectionPacker.PackedSectionPayload buildAndCacheMacroPayload(
            long sectionKey,
            int targetLod,
            boolean forceRefreshCache,
            CowSectionSnapshot snapshot,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache
    ) {
        return buildAndCacheMacroPayload(
                sectionKey, targetLod, forceRefreshCache, snapshot, assetContext, diskCache, null);
    }

    private static BackgroundSectionPacker.PackedSectionPayload buildAndCacheMacroPayload(
            long sectionKey,
            int targetLod,
            boolean forceRefreshCache,
            CowSectionSnapshot snapshot,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache,
            Set<Long> tierBMacroCardSections
    ) {
        var centerPos = snapshot.sectionPos().origin().offset(8, 8, 8);
        int grassTintArgb = 0xFF000000
                | (snapshot.getBlockTint(centerPos, BiomeColors.GRASS_COLOR_RESOLVER) & 0xFFFFFF);
        int foliageTintArgb = 0xFF000000
                | (snapshot.getBlockTint(centerPos, BiomeColors.FOLIAGE_COLOR_RESOLVER) & 0xFFFFFF);
        int waterTintArgb = 0xFF000000
                | (snapshot.getBlockTint(centerPos, BiomeColors.WATER_COLOR_RESOLVER) & 0xFFFFFF);
        boolean[] usedTierB = {false};
        MacroVoxelDownsampler.MaterialUvLookup uvLookup = (matId, outUv4) -> {
            if (assetContext.blockMaterials() != null && matId > 0
                    && !assetContext.blockMaterials().isTierAMaterial(matId)) {
                usedTierB[0] = true;
            }
            return resolveMaterialAtlasUv(assetContext.blockMaterials(), matId, outUv4);
        };
        if (targetLod == 1 || (targetLod == 2 && diskCache != null)) {
            VclodCodec.RegionEntry existingLod1 = diskCache != null
                    ? diskCache.findSectionInRam(sectionKey, (byte) 1) : null;
            boolean needLod1Archive = diskCache != null && (forceRefreshCache || existingLod1 == null);
            boolean needLod2Mesh = targetLod == 2;
            MacroVoxelDownsampler.Lod1WithLod2Fold folded = MacroVoxelDownsampler.downsampleLod1WithLod2Fold(
                    snapshot, assetContext.blockStateDescriptors(),
                    grassTintArgb, foliageTintArgb, waterTintArgb, uvLookup, needLod2Mesh);
            MacroVoxelDownsampler.DownsampledSection lod1 = folded.lod1();
            MacroVoxelDownsampler.DownsampledSection lod2 = folded.lod2();
            MacroVoxelDownsampler.DownsampledSection returned = (targetLod == 2 && lod2 != null) ? lod2 : lod1;
            if (usedTierB[0] && tierBMacroCardSections != null && !returned.generalQuads().isEmpty()) {
                tierBMacroCardSections.add(sectionKey);
            }
            // Archive canonical 16 m LOD 1 only; LOD 2..4 super-nodes are rolled up automatically on flush.
            if (needLod1Archive && lod1.quadCount() > 0) {
                diskCache.putDownsampledSection(
                        sectionKey, lod1, lod1.visibilityMask(), lod1.uniformLight(), System.nanoTime());
            }
            return BackgroundSectionPacker.packMacroSection(
                    returned, returned.visibilityMask(), returned.uniformLight());
        }
        MacroVoxelDownsampler.DownsampledSection downsampled =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snapshot, targetLod, assetContext.blockStateDescriptors(),
                        grassTintArgb, foliageTintArgb, waterTintArgb, uvLookup);
        if (usedTierB[0] && tierBMacroCardSections != null && !downsampled.generalQuads().isEmpty()) {
            tierBMacroCardSections.add(sectionKey);
        }
        byte uniformLight = downsampled.uniformLight();
        short visMask = downsampled.visibilityMask();
        return BackgroundSectionPacker.packMacroSection(downsampled, visMask, uniformLight);
    }

    private static MacroVoxelDownsampler.MaterialUvLookup trackedUvLookup(
            BlockMaterialRegistry materials, long sectionKey, Set<Long> tierBTrack) {
        return (matId, outUv4) -> {
            if (materials != null && matId > 0 && !materials.isTierAMaterial(matId) && tierBTrack != null) {
                tierBTrack.add(sectionKey);
            }
            return resolveMaterialAtlasUv(materials, matId, outUv4);
        };
    }

    public static boolean resolveMaterialAtlasUv(BlockMaterialRegistry materials, int materialId, float[] outUv4) {
        if (materials == null || materialId <= 0) {
            return false;
        }
        if (materials.isTierAMaterial(materialId)) {
            outUv4[0] = 0.0f; outUv4[1] = 0.0f;
            outUv4[2] = 1.0f; outUv4[3] = 1.0f;
            return true;
        }
        var entry = materials.entry(materialId);
        var variant = (entry != null && entry.variantCount() > 0) ? materials.variant(entry.variantOffset()) : null;
        if (variant == null) return false;
        outUv4[0] = variant.uvMinU(); outUv4[1] = variant.uvMinV();
        outUv4[2] = variant.uvMaxU(); outUv4[3] = variant.uvMaxV();
        return true;
    }

    private void dirtyNeighborsWithSharedBoundaryDelta(
            ClientLevel level, int chunkX, int chunkZ, LevelChunkSection[] loadedSections, int levelMinSecY) {
        WorldSectionResidencyTable residency = scheduler.residency();
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                int ncx = chunkX + dx, ncz = chunkZ + dz;
                LevelChunk neighborChunk = level.getChunkSource().getChunk(ncx, ncz, ChunkStatus.FULL, false);
                if (neighborChunk == null) continue;
                LevelChunkSection[] neighborSections = neighborChunk.getSections();
                int count = Math.min(loadedSections.length, neighborSections.length);
                for (int i = 0; i < count; i++) {
                    LevelChunkSection loaded = loadedSections[i], neighbor = neighborSections[i];
                    if (loaded == null || loaded.hasOnlyAir() || neighbor == null || neighbor.hasOnlyAir()) continue;
                    int sy = levelMinSecY + i;
                    long nKey = NodeKey.packLod0(ncx, sy, ncz);
                    byte nState = residency.stateOf(nKey);
                    if ((nState == WorldSectionResidencyTable.STATE_RESIDENT
                            || nState == WorldSectionResidencyTable.STATE_IN_FLIGHT
                            || residency.hasGpuSlot(nKey))
                            && hasSharedBoundaryFaceChange(loaded.getStates(), neighbor.getStates(), dx, dz)) {
                        scheduler.onTrackedSectionDirty(ncx, sy, ncz, WorldSectionResidencyTable.DIRTY_GEO);
                    }
                }
            }
        }
    }

    public static boolean hasSharedBoundaryFaceChange(
            PalettedContainer<BlockState> loadedStates, PalettedContainer<BlockState> neighborStates, int dx, int dz) {
        if (loadedStates == null || neighborStates == null || (dx == 0 && dz == 0)) return false;
        int lx0 = dx > 0 ? 15 : 0, lx1 = dx == 0 ? 15 : lx0;
        int lz0 = dz > 0 ? 15 : 0, lz1 = dz == 0 ? 15 : lz0;
        int nxOff = dx > 0 ? -15 : (dx < 0 ? 15 : 0);
        int nzOff = dz > 0 ? -15 : (dz < 0 ? 15 : 0);
        for (int y = 0; y < 16; y++) {
            for (int z = lz0; z <= lz1; z++) {
                for (int x = lx0; x <= lx1; x++) {
                    if (!loadedStates.get(x, y, z).isAir() && !neighborStates.get(x + nxOff, y, z + nzOff).isAir()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void dirtyTrackedHorizontalNeighbors(int chunkX, int chunkZ, int minY, int maxY, int flags) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                for (int sy = minY; sy <= maxY; sy++) {
                    scheduler.onTrackedSectionDirty(chunkX + dx, sy, chunkZ + dz, flags);
                }
            }
        }
    }

    private void seedLoadedChunksOnce(ClientLevel level, double camX, double camZ, int radiusChunks) {
        int camCx = Math.floorDiv((int) Math.floor(camX), 16);
        int camCz = Math.floorDiv((int) Math.floor(camZ), 16);
        int levelMinSecY = level.getMinSectionY();
        for (int dz = -radiusChunks; dz <= radiusChunks; dz++) {
            for (int dx = -radiusChunks; dx <= radiusChunks; dx++) {
                int cx = camCx + dx;
                int cz = camCz + dz;
                LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null) {
                    continue;
                }
                LevelChunkSection[] sections = chunk.getSections();
                boolean lightReady = isColumnLightReady(level, cx, cz);
                int topNonAirSy = WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
                for (int i = sections.length - 1; i >= 0; i--) {
                    LevelChunkSection sec = sections[i];
                    if (sec != null && !sec.hasOnlyAir()) {
                        int sy = levelMinSecY + i;
                        if (topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                            topNonAirSy = sy;
                        }
                        if (lightReady) {
                            scheduler.onSectionDirty(cx, sy, cz, WorldSectionResidencyTable.DIRTY_GEO);
                        }
                    }
                }
                scheduler.setColumnTopSectionY(cx, cz, topNonAirSy);
                if (!lightReady) {
                    unlitLoadedColumns.add(NodeKey.packLod0(cx, 0, cz));
                }
            }
        }
    }

    private void updateVerticalBounds(ClientLevel level) {
        this.minSecY = Math.min(this.minSecY, level.getMinSectionY());
        this.maxSecY = Math.max(this.maxSecY, level.getMaxSectionY());
    }
}
