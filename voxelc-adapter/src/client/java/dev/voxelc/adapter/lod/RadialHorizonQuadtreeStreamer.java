package dev.voxelc.adapter.lod;

import dev.voxelc.adapter.storage.VclodRegionDiskCache;
import dev.voxelc.adapter.storage.VclodSuperNodePageCache;
import dev.voxelc.core.arena.ArenaRegionBuckets;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.lod.PyramidPageRecord;
import dev.voxelc.core.lod.QuadtreeCutSetSolver;
import dev.voxelc.core.lod.QuadtreeTileNode;
import dev.voxelc.core.lod.QuadtreeTileNode.TileCandidate;
import dev.voxelc.core.lod.QuadtreeTileNode.TileState;
import dev.voxelc.core.lod.ThinShellStructureDetector;
import dev.voxelc.core.lod.VclodV5Codec;
import dev.voxelc.core.streaming.FocalZoomConeScheduler;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 360-degree Euclidean center-outward quadtree horizon streamer backed by true GPU super-nodes
 * ({@code nodeShift = 2..4} for {@code LOD 2..4}) and {@code 1×1}-chunk {@code LOD 1} columns
 * ({@code nodeShift = 0}).
 *
 * <p>Lifecycle per frame:
 * <ol>
 *   <li><b>Phase 0 (Symmetric Outer Unload)</b>: retires any {@code 256 m} root page whose nearest
 *       Euclidean distance exceeds {@code R_max + 3 chunks} (zero view-cone bias, turning head
 *       unloads 0 tiles);</li>
 *   <li><b>Phase C (Radial Coarsening)</b>: merges outer tiles past {@code R_{k-1} + 32 m} back
 *       into coarser super-nodes via atomic {@link VmaRegionArena#commitNodeSwap} (never coarsening
 *       over live Vanilla chunks or resident {@code LOD 0} sections);</li>
 *   <li><b>Phase A (Coarse-First Skeleton Fill)</b>: populates uncovered known {@code 256 m} pages
 *       within {@code R_max} center-outward at {@code LOD 4} first so the full circular horizon
 *       appears immediately;</li>
 *   <li><b>Phase B (Center-Outward Concentric Refinement)</b>: refines {@code LOD 4 -> 3 -> 2 -> 1}
 *       strictly by ascending Euclidean distance via atomic {@code commitNodeSwap}, guaranteeing
 *       zero spatial double-coverage and zero {@code LOD 0}/super-node Z-fighting.</li>
 * </ol>
 */
public final class RadialHorizonQuadtreeStreamer {

    /** Predicate checking whether Vanilla currently has {@code (chunkX, chunkZ)} loaded as a live chunk. */
    @FunctionalInterface
    public interface LiveChunkLoadedPredicate {
        boolean isLiveChunkLoaded(int chunkX, int chunkZ);
    }

    /** Symmetric ring coarsening hysteresis ({@code 32 m = 2} chunks) preventing boundary ping-pong. */
    public static final double COARSEN_HYSTERESIS_METERS = QuadtreeCutSetSolver.COARSEN_HYSTERESIS_METERS;
    /** Extra circular unload margin beyond {@code maxHorizonRadiusChunks} ({@code 3} chunks = {@code 48 m}). */
    public static final int UNLOAD_MARGIN_CHUNKS = 3;
    /** Soft Render-Thread frame budget ({@code 0.40 ms}) at rest / moderate cruise. */
    private static final long SOFT_TIME_BUDGET_NANOS = 400_000L;
    /** Elevated soft Render-Thread budget ({@code 0.75 ms}) during high-speed sprint flight ({@code >= 45 m/s}). */
    private static final long FAST_FLIGHT_SOFT_TIME_BUDGET_NANOS = 750_000L;
    /** Maximum concurrent cold disk loads queued per frame so {@code LoadDeque} stays responsive. */
    private static final int MAX_ASYNC_LOADS_PER_FRAME = 24;
    /** Maximum stripped {@code LOD 1..2} tiles queued for progressive Stream-1 rehydration per frame. */
    private static final int MAX_STREAM1_REHYDRATE_TILES_PER_FRAME = 4;
    private static final long[] EMPTY_LONGS = QuadtreeTileNode.EMPTY_LONGS;
    private static final SectionUploadPayload[] EMPTY_PAYLOADS = new SectionUploadPayload[0];

    private final LongTileNodeMap activeRoots = new LongTileNodeMap(256);
    private final LongCoordSet lod0Page16Set = new LongCoordSet(64);
    private final LongCoordSet lod0Block8Set = new LongCoordSet(256);
    private final LongCoordSet lod0Block4Set = new LongCoordSet(1024);
    private final LongCoordSet lod0ColsSet = new LongCoordSet(512);
    private final LongCoordSet dirtyUndergroundTileScratch = new LongCoordSet(64);
    private long[] lod0ColMaxSyKeys = new long[1024];
    private int[] lod0ColMaxSyVals = new int[1024];
    private boolean[] lod0ColMaxSyUsed = new boolean[1024];
    private int lod0ColMaxSyCount;
    private final QuadtreeSectionPayloadBuilder payloadBuilder = new QuadtreeSectionPayloadBuilder();
    private final List<TileCandidate> phaseACandidates = new ArrayList<>(128);
    private final List<TileCandidate> phaseBCandidates = new ArrayList<>(256);
    private final List<TileCandidate> phaseCCandidates = new ArrayList<>(128);
    private final int[] rehydrateSlotScratch = new int[32];
    private final long[] zoomPinnedKeysScratch = new long[128];
    private int zoomPinnedCount;
    private final QuadtreeCutSetSolver.TileOverlapPredicate lod0OverlapPredicate = this::overlapsLod0;
    private final QuadtreeCutSetSolver.RootTileLookup rootTileLookup =
            (px, pz) -> activeRoots.get(PyramidPageRecord.packRegionKey(px, pz));

    private DiskStateView diskStateView;

    private long[] cachedKnownPageCoords = EMPTY_LONGS;
    private long lastObservedPyramidGen = -1L;
    private long lastLod0ScanMutationVersion = -1L;
    private long lastObservedSuperNodeEvictionVersion = -1L;
    private int lastPrefetchCamRx = Integer.MIN_VALUE;
    private int lastPrefetchCamRz = Integer.MIN_VALUE;
    private double lastRingR1 = -1.0;
    private double lastRingR2 = -1.0;
    private double lastRingR3 = -1.0;
    private boolean resizeCoarsenActive;
    private boolean nearPendingWork;
    private int lastPendingNearTileCount;
    private int lastPendingNearOnlyCount;
    private int lastOverdueLod1OnlyCount;
    private double lastFlightSampleX = Double.NaN;
    private double lastFlightSampleZ = Double.NaN;
    private long lastFlightSampleNanos;
    private long lastFastMoveNanos;
    private long lastSprintMoveNanos;
    private int consecutiveDeferredPhaseBFrames;
    private boolean insideQuadtreeEvict;
    private int stepTransitions;
    private long stepStagingUsed;
    private int stepAsyncLoads;
    private Predicate<QuadtreeTileNode> tileInFrustumPredicate;
    private float[] currentFrustumPlanes;
    private double currentCamX;
    private double currentCamY;
    private double currentCamZ;
    private double currentVelDirX;
    private double currentVelDirZ;
    private double currentLiveRdBlocks = 192.0;
    private int currentLiveRdChunks = 12;
    private FocalZoomConeScheduler currentActiveZoom;
    private boolean fine1mEnabled = true;
    private boolean fine1mVoxelQuadPaused;

    /** Isolated runtime kill-switch toggling adaptive {@code fine1m} GPU admission. */
    public void setFine1mEnabled(boolean enabled) {
        this.fine1mEnabled = enabled;
    }

    /** @return {@code true} when adaptive {@code fine1m} admission is enabled (default). */
    public boolean isFine1mEnabled() {
        return fine1mEnabled;
    }

    /** Updates {@code VOXEL_QUADS >= 65% / <= 58%} hysteresis pause state for {@code fine1m}. */
    public void updateFine1mVoxelQuadPauseState(double voxelQuadUtilization) {
        if (voxelQuadUtilization >= ThinShellStructureDetector.VOXEL_QUAD_PAUSE_RATIO) {
            this.fine1mVoxelQuadPaused = true;
        } else if (voxelQuadUtilization <= ThinShellStructureDetector.VOXEL_QUAD_RESUME_RATIO) {
            this.fine1mVoxelQuadPaused = false;
        }
    }

    /** @return {@code true} when {@code VOXEL_QUADS} high-water hysteresis temporarily pauses {@code fine1m}. */
    public boolean isFine1mVoxelQuadPaused() {
        return fine1mVoxelQuadPaused;
    }

    /** Optional frustum oracle (primarily for headless tests without GPU camera planes). */
    public void setTileInFrustumPredicate(Predicate<QuadtreeTileNode> predicate) {
        this.tileInFrustumPredicate = predicate;
    }

    /** Supplies the current camera frustum planes &amp; Y coordinate for out-of-frustum {@code COARSEN_DRAINING} safety. */
    public void setCameraFrustum(float[] frustumPlanes, double camY) {
        this.currentFrustumPlanes = frustumPlanes;
        this.currentCamY = camY;
    }

    /** Clears all quadtree tracking on world unload / dimension switch / arena reset. */
    public void onWorldReset() {
        activeRoots.clear();
        lod0Page16Set.clear();
        lod0Block8Set.clear();
        lod0Block4Set.clear();
        lod0ColsSet.clear();
        cachedKnownPageCoords = EMPTY_LONGS;
        lastObservedPyramidGen = -1L;
        lastLod0ScanMutationVersion = -1L;
        lastObservedSuperNodeEvictionVersion = -1L;
        lastPrefetchCamRx = Integer.MIN_VALUE;
        lastPrefetchCamRz = Integer.MIN_VALUE;
        lastRingR1 = -1.0;
        lastRingR2 = -1.0;
        lastRingR3 = -1.0;
        resizeCoarsenActive = false;
        nearPendingWork = false;
        lastPendingNearTileCount = 0;
        lastPendingNearOnlyCount = 0;
        lastOverdueLod1OnlyCount = 0;
        lastFlightSampleX = Double.NaN;
        lastFlightSampleZ = Double.NaN;
        lastFlightSampleNanos = 0L;
        lastFastMoveNanos = 0L;
        lastSprintMoveNanos = 0L;
        consecutiveDeferredPhaseBFrames = 0;
        currentFrustumPlanes = null;
    }

    /** Marks the owning {@code 4×4} tile for {@code LOD 1} reconciliation when a live chunk unloads. */
    public void onLiveChunkUnloaded(int chunkX, int chunkZ) {
        markTileForLod1Backfill(chunkX, chunkZ, false);
    }

    /**
     * Synchronizes any external {@code nodeShift == 0} GPU eviction (periodic retention sweep,
     * pressure eviction, or explicit eviction outside quadtree-owned swaps) so {@code RESIDENT_LOD1}
     * tiles immediately backfill missing surface sections instead of stranding dark pits or holes.
     */
    public void onExternalSectionEvicted(int chunkX, int chunkZ) {
        if (insideQuadtreeEvict) {
            return;
        }
        markTileForLod1Backfill(chunkX, chunkZ, true);
    }

    private void markTileForLod1Backfill(int chunkX, int chunkZ, boolean reviveEmpty) {
        int px = VclodV5Codec.pageCoordFromChunk(chunkX);
        int pz = VclodV5Codec.pageCoordFromChunk(chunkZ);
        QuadtreeTileNode root = activeRoots.get(PyramidPageRecord.packRegionKey(px, pz));
        if (root == null) {
            return;
        }
        QuadtreeTileNode cur = root;
        while (cur.state == TileState.SPLIT && cur.children != null) {
            int childLevel = cur.level - 1;
            int qx = ((chunkX >> childLevel) - (cur.tx << 1)) & 1;
            int qz = ((chunkZ >> childLevel) - (cur.tz << 1)) & 1;
            cur = cur.children[(qz << 1) | qx];
            if (cur == null) {
                return;
            }
        }
        if (cur.level == 2 && cur.state == TileState.RESIDENT_LOD1) {
            cur.needsLod1Reconcile = true;
        } else if (reviveEmpty && cur.state == TileState.EMPTY) {
            cur.state = TileState.UNLOADED;
            cur.needsLod1Reconcile = false;
        }
    }

    /** Returns the number of active {@code 256 m} quadtree roots currently tracked within the horizon. */
    public int activeRootCount() {
        return activeRoots.size();
    }

    /** Returns whether the quadtree still has unsettled near-ring ({@code <= R_1}) horizon work. */
    public boolean hasNearPendingWork() {
        return nearPendingWork;
    }

    /** Returns the number of unsettled near-ring tiles observed on the most recent {@link #pump} step. */
    public int pendingNearTileCount() {
        return lastPendingNearTileCount;
    }

    /** Returns only near-ring pending tiles (excluding overdue outer {@code LOD 1} coarsens). */
    public int pendingNearOnlyCount() {
        return lastPendingNearOnlyCount;
    }

    /** Returns only overdue outer {@code LOD 1} coarsens awaiting rollup/flush. */
    public int overdueLod1OnlyCount() {
        return lastOverdueLod1OnlyCount;
    }

    /** Returns the total number of currently resident leaf tiles (super-nodes + {@code LOD 1} blocks). */
    public int activeResidentTileCount() {
        int count = 0;
        for (int i = 0, n = activeRoots.slotCount(); i < n; i++) {
            QuadtreeTileNode root = activeRoots.valueAt(i);
            if (root != null) {
                count += countResidentLeaves(root);
            }
        }
        return count;
    }

    private static int countResidentLeaves(QuadtreeTileNode tile) {
        if (tile == null) {
            return 0;
        }
        if (tile.state == TileState.SPLIT && tile.children != null) {
            int sum = 0;
            for (QuadtreeTileNode c : tile.children) {
                sum += countResidentLeaves(c);
            }
            return sum;
        }
        return (tile.state == TileState.RESIDENT_SUPER || tile.state == TileState.RESIDENT_LOD1) ? 1 : 0;
    }

    /** Marks resident {@code LOD 1..2} tiles that expanded Tier-B card UVs for Tier-A re-expansion. */
    public void onTierAMaterialsPromoted() {
        for (int i = 0, n = activeRoots.slotCount(); i < n; i++) {
            QuadtreeTileNode root = activeRoots.valueAt(i);
            if (root != null) {
                markTierBCardTilesRecursive(root);
            }
        }
    }

    private static void markTierBCardTilesRecursive(QuadtreeTileNode tile) {
        if (tile == null) {
            return;
        }
        if (tile.state == TileState.SPLIT && tile.children != null) {
            for (QuadtreeTileNode c : tile.children) {
                markTierBCardTilesRecursive(c);
            }
            return;
        }
        if (tile.usedTierBCardUv && (tile.state == TileState.RESIDENT_LOD1
                || (tile.state == TileState.RESIDENT_SUPER && tile.level <= 2))) {
            tile.needsTierBCardRefresh = true;
        }
    }

    /**
     * Executes one bounded radial quadtree streaming step on the Render Thread.
     *
     * @param clipmapRingRadiiBlocks 5-element array {@code [R_0, R_1, R_2, R_3, R_4]} in blocks/meters
     * @return number of GPU transitions (swaps + unloads) committed this frame
     */
    public int pump(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            float[] clipmapRingRadiiBlocks,
            LiveChunkLoadedPredicate liveChunkPredicate,
            double camX,
            double camZ,
            int liveRdChunks,
            int maxHorizonRadiusChunks,
            int maxActiveLod,
            long frameIndex,
            int maxSwapsPerFrame,
            long maxStagingBytesPerFrame) {
        return pump(arena, diskCache, clipmapRingRadiiBlocks, liveChunkPredicate,
                camX, camZ, liveRdChunks, maxHorizonRadiusChunks, maxActiveLod,
                frameIndex, maxSwapsPerFrame, maxStagingBytesPerFrame, null);
    }

    /**
     * Executes one bounded radial quadtree streaming step on the Render Thread, optionally driving
     * Band-2 Spyglass focal zoom cone refinement inside the same single-owner quadtree so releasing
     * zoom always restores exact concentric rings with zero orphaned nodes or Z-fighting.
     */
    public int pump(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            float[] clipmapRingRadiiBlocks,
            LiveChunkLoadedPredicate liveChunkPredicate,
            double camX,
            double camZ,
            int liveRdChunks,
            int maxHorizonRadiusChunks,
            int maxActiveLod,
            long frameIndex,
            int maxSwapsPerFrame,
            long maxStagingBytesPerFrame,
            FocalZoomConeScheduler zoomScheduler) {
        return pump(arena, diskCache, clipmapRingRadiiBlocks, liveChunkPredicate,
                camX, camZ, liveRdChunks, maxHorizonRadiusChunks, maxActiveLod,
                frameIndex, maxSwapsPerFrame, maxStagingBytesPerFrame, zoomScheduler,
                0.0, 0.0, 0.0, 0);
    }

    /**
     * Executes one bounded radial quadtree streaming step with optional velocity-driven RAM corridor
     * prefetch ({@code prefetchLookAheadChunks} chunks ahead) and restrained forward GPU upload bias.
     */
    public int pump(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            float[] clipmapRingRadiiBlocks,
            LiveChunkLoadedPredicate liveChunkPredicate,
            double camX,
            double camZ,
            int liveRdChunks,
            int maxHorizonRadiusChunks,
            int maxActiveLod,
            long frameIndex,
            int maxSwapsPerFrame,
            long maxStagingBytesPerFrame,
            FocalZoomConeScheduler zoomScheduler,
            double velDirX,
            double velDirZ,
            double speedBlocksPerSec,
            int prefetchLookAheadChunks) {
        if (arena == null || diskCache == null || clipmapRingRadiiBlocks == null
                || clipmapRingRadiiBlocks.length < 4 || maxHorizonRadiusChunks <= 0) {
            return 0;
        }
        int clampedMaxLod = Math.clamp(maxActiveLod, 1, 4);
        long startNanos = System.nanoTime();
        int camCx = Math.floorDiv((int) Math.floor(camX), 16);
        int camCz = Math.floorDiv((int) Math.floor(camZ), 16);

        double r1 = Math.max(16.0, clipmapRingRadiiBlocks[1]);
        double r2 = Math.max(r1, clipmapRingRadiiBlocks[2]);
        double r3 = Math.max(r2, clipmapRingRadiiBlocks[3]);

        boolean fastFlight = speedBlocksPerSec >= 16.0;
        if (fastFlight) {
            lastFastMoveNanos = startNanos;
            if (speedBlocksPerSec >= 45.0) {
                lastSprintMoveNanos = startNanos;
            }
        }
        if (Double.isNaN(lastFlightSampleX)) {
            lastFlightSampleX = camX;
            lastFlightSampleZ = camZ;
            lastFlightSampleNanos = startNanos;
        } else {
            long dtNanos = startNanos - lastFlightSampleNanos;
            if (dtNanos >= 200_000_000L) {
                double disp = Math.hypot(camX - lastFlightSampleX, camZ - lastFlightSampleZ);
                double avgSpeed = disp * 1_000_000_000.0 / dtNanos;
                if (avgSpeed >= 16.0) {
                    lastFastMoveNanos = startNanos;
                }
                if (avgSpeed >= 45.0) {
                    lastSprintMoveNanos = startNanos;
                }
                lastFlightSampleX = camX;
                lastFlightSampleZ = camZ;
                lastFlightSampleNanos = startNanos;
            } else if (dtNanos > 0L) {
                double disp = Math.hypot(camX - lastFlightSampleX, camZ - lastFlightSampleZ);
                if (disp >= 6.0) {
                    lastFastMoveNanos = startNanos;
                    if (disp >= 8.0) {
                        lastSprintMoveNanos = startNanos;
                    }
                }
            }
        }
        boolean concentricBacklogActive = fastFlight
                || (lastFastMoveNanos > 0L && (startNanos - lastFastMoveNanos) <= 350_000_000L);
        boolean sprintFlightActive = speedBlocksPerSec >= 45.0
                || (lastSprintMoveNanos > 0L && (startNanos - lastSprintMoveNanos) <= 350_000_000L);
        long softTimeBudgetNanos = sprintFlightActive ? FAST_FLIGHT_SOFT_TIME_BUDGET_NANOS : SOFT_TIME_BUDGET_NANOS;
        // Velocity corridor prefetch triggers ONLY at real flight speeds (>= 16 b/s, never normal walking).
        double lookAheadBlocks = (prefetchLookAheadChunks > 0 && fastFlight)
                ? Math.min(prefetchLookAheadChunks * 16.0, speedBlocksPerSec * 1.5)
                : 0.0;
        int anchorCx = lookAheadBlocks > 0.0
                ? Math.floorDiv((int) Math.floor(camX + velDirX * lookAheadBlocks * 0.5), 16)
                : camCx;
        int anchorCz = lookAheadBlocks > 0.0
                ? Math.floorDiv((int) Math.floor(camZ + velDirZ * lookAheadBlocks * 0.5), 16)
                : camCz;
        int maxReadRadiusChunks = maxHorizonRadiusChunks + Math.max(0, prefetchLookAheadChunks) + 48;
        int urgentNearRadiusChunks = Math.max(liveRdChunks, (int) Math.ceil(r1 / 16.0)) + 4;
        if (concentricBacklogActive) {
            // During fast flight or active near-ring backlog, promote approaching LOD 1..2 rings (<= R_2 + 2c)
            // ahead of outer-rim LOD 4 reads so concentric rings never wait for the player to stop.
            urgentNearRadiusChunks = Math.max(urgentNearRadiusChunks, (int) Math.ceil(r2 / 16.0) + 2);
        }
        diskCache.updateReadPriorityAnchor(
                camCx, camCz, anchorCx, anchorCz, maxReadRadiusChunks, urgentNearRadiusChunks);

        syncKnownPages(diskCache);
        long curSuperEvictVer = arena.superNodeEvictionVersion();
        if (lastObservedSuperNodeEvictionVersion >= 0L && curSuperEvictVer != lastObservedSuperNodeEvictionVersion) {
            reconcileExternalEvictions(arena);
        }
        long curArenaMutVer = arena.mutationVersion();
        if (curArenaMutVer != lastLod0ScanMutationVersion) {
            refreshLod0OccupancySets(arena, liveChunkPredicate);
            lastLod0ScanMutationVersion = curArenaMutVer;
        }
        if (lastRingR1 > 0.0 && (r1 < lastRingR1 - 1.0 || r2 < lastRingR2 - 1.0 || r3 < lastRingR3 - 1.0)) {
            resizeCoarsenActive = true;
        }
        lastRingR1 = r1;
        lastRingR2 = r2;
        lastRingR3 = r3;
        FocalZoomConeScheduler activeZoom =
                (zoomScheduler != null && zoomScheduler.isZoomActive()) ? zoomScheduler : null;
        this.currentLiveRdBlocks = Math.max(16.0, liveRdChunks * 16.0);
        this.currentLiveRdChunks = Math.max(2, liveRdChunks);
        this.currentActiveZoom = activeZoom;
        reconcileStaleUnloadedLod0Cols(diskCache, liveChunkPredicate, camCx, camCz, this.currentLiveRdChunks);
        updateFine1mVoxelQuadPauseState(arena.voxelQuadUtilization());
        double maxRadiusM = maxHorizonRadiusChunks * 16.0;
        double maxRadiusSq = maxRadiusM * maxRadiusM;
        double unloadRadiusM = (maxHorizonRadiusChunks + UNLOAD_MARGIN_CHUNKS) * 16.0;
        double unloadRadiusSq = unloadRadiusM * unloadRadiusM;

        stepTransitions = 0;
        stepStagingUsed = 0L;
        stepAsyncLoads = 0;
        this.currentCamX = camX;
        this.currentCamZ = camZ;
        this.currentVelDirX = velDirX;
        this.currentVelDirZ = velDirZ;

        warmNearLod1Regions(diskCache, camCx, camCz, liveRdChunks);

        // Phase 0: Symmetric 360-degree outer-circle unload (zero view-cone bias!).
        stepTransitions += unloadOutsideCircle(arena, camX, camZ, unloadRadiusSq);

        // Phase 0.5: Urgent Zero-Overlap Pass — resolve any resident super-nodes overlapping live LOD 0
        // BEFORE Phase C/Phase A consume frame swap or async read budgets (unblocked even during >= 85% pause!).
        if (maxSwapsPerFrame > 0 && lod0Page16Set.size() > 0) {
            runUrgentLod0OverlapPass(
                    arena, diskCache, liveChunkPredicate, camX, camZ, camCx, camCz,
                    r1, r2, r3, clampedMaxLod, frameIndex, maxSwapsPerFrame, maxStagingBytesPerFrame, activeZoom);
        }

        // Phase C: Radial coarsening (furthest-first) reclaiming slots & VRAM with 32 m hysteresis
        // (and 0 m exact snap-back for zoom-boosted or window-shrink tiles).
        if (maxSwapsPerFrame > 0 && clampedMaxLod >= 2) {
            runPhaseC(
                    arena, diskCache, liveChunkPredicate, camX, camZ, camCx, camCz,
                    r1, r2, r3, clampedMaxLod, frameIndex, maxSwapsPerFrame, maxStagingBytesPerFrame,
                    startNanos, softTimeBudgetNanos, concentricBacklogActive, activeZoom);
        }

        if (arena.isHorizonAdmissionPaused() || maxSwapsPerFrame <= 0) {
            lastObservedSuperNodeEvictionVersion = arena.superNodeEvictionVersion();
            return stepTransitions;
        }

        // Phase A: Coarse-first LOD 4 full-radius skeleton fill (strictly center-outward by Euclidean dist^2).
        boolean installedSkeletonThisFrame = runPhaseA(
                arena, diskCache, camX, camZ, camCx, camCz,
                maxRadiusSq, clampedMaxLod, frameIndex, maxSwapsPerFrame, maxStagingBytesPerFrame,
                startNanos, softTimeBudgetNanos, concentricBacklogActive);

        // Progressive Stream-1 rehydration: below 62% normally, or 62..72% during Spyglass zoom borrow.
        boolean spyglassActive = activeZoom != null && activeZoom.isZoomActive();
        refreshActiveZoomPinnedKeys(spyglassActive ? activeZoom : null);
        if (arena.strippedStream1SectionCount() > 0 && arena.isStream1RehydrateEligible(spyglassActive)) {
            scheduleStrippedStream1Rehydration(arena, MAX_STREAM1_REHYDRATE_TILES_PER_FRAME, spyglassActive ? activeZoom : null);
        }

        // Phase B: Concentric center-outward refinement (4 -> 3 -> 2 -> 1), plus Spyglass zoom cone.
        // Never suppress concentric L1..L3 refinement during active flight or backlog; at rest, defer at most 1 frame.
        runPhaseB(
                arena, diskCache, liveChunkPredicate, camX, camZ, camCx, camCz,
                r1, r2, r3, clampedMaxLod, frameIndex, maxSwapsPerFrame, maxStagingBytesPerFrame,
                startNanos, softTimeBudgetNanos, concentricBacklogActive, activeZoom, installedSkeletonThisFrame);

        if (lookAheadBlocks > 0.0) {
            prefetchVelocityCorridorToRam(
                    diskCache, camX, camZ, velDirX, velDirZ, lookAheadBlocks,
                    r1, r2, r3, maxRadiusM, clampedMaxLod, stepAsyncLoads);
        }
        int pendingNearOnly = countPendingNearTiles(camX, camZ, r1 * r1, clampedMaxLod, diskCache);
        int overdueLod1Only = countPendingOverdueLod1Coarsens(
                camX, camZ, r1, clampedMaxLod, liveChunkPredicate, diskCache, activeZoom);
        lastPendingNearOnlyCount = pendingNearOnly;
        lastOverdueLod1OnlyCount = overdueLod1Only;
        lastPendingNearTileCount = pendingNearOnly + overdueLod1Only;
        nearPendingWork = lastPendingNearTileCount > 0;
        lastObservedSuperNodeEvictionVersion = arena.superNodeEvictionVersion();
        return stepTransitions;
    }

    private void warmNearLod1Regions(VclodRegionDiskCache diskCache, int camCx, int camCz, int liveRdChunks) {
        int camRx = camCx >> VclodRegionDiskCache.REGION_SHIFT;
        int camRz = camCz >> VclodRegionDiskCache.REGION_SHIFT;
        if (camRx == lastPrefetchCamRx && camRz == lastPrefetchCamRz) {
            return;
        }
        lastPrefetchCamRx = camRx;
        lastPrefetchCamRz = camRz;
        int prefetchRing = Math.clamp((liveRdChunks + 7) >> 3, 1, 2);
        for (int ring = 0; ring <= prefetchRing && stepAsyncLoads < MAX_ASYNC_LOADS_PER_FRAME; ring++) {
            for (int drz = -ring; drz <= ring && stepAsyncLoads < MAX_ASYNC_LOADS_PER_FRAME; drz++) {
                for (int drx = -ring; drx <= ring && stepAsyncLoads < MAX_ASYNC_LOADS_PER_FRAME; drx++) {
                    if (Math.max(Math.abs(drx), Math.abs(drz)) != ring) {
                        continue;
                    }
                    int rx = camRx + drx;
                    int rz = camRz + drz;
                    if (diskCache.hasLod1RegionData(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
                        diskCache.requestAsyncLod1RegionLoad(rx, rz);
                        stepAsyncLoads++;
                    }
                }
            }
        }
    }

    private void runUrgentLod0OverlapPass(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            LiveChunkLoadedPredicate liveChunkPredicate,
            double camX,
            double camZ,
            int camCx,
            int camCz,
            double r1,
            double r2,
            double r3,
            int clampedMaxLod,
            long frameIndex,
            int maxSwapsPerFrame,
            long maxStagingBytesPerFrame,
            FocalZoomConeScheduler activeZoom) {
        phaseBCandidates.clear();
        for (int s = 0, n = lod0Page16Set.slotCount(); s < n; s++) {
            if (!lod0Page16Set.isSlotOccupied(s)) {
                continue;
            }
            QuadtreeTileNode root = activeRoots.get(lod0Page16Set.slotKey(s));
            if (root != null) {
                QuadtreeCutSetSolver.collectUrgentLod0OverlapCandidates(
                        root, camX, camZ, lod0OverlapPredicate, phaseBCandidates);
            }
        }
        if (phaseBCandidates.isEmpty()) {
            return;
        }
        phaseBCandidates.sort(Comparator.comparingDouble(TileCandidate::distSq));
        int urgentBudget = Math.max(maxSwapsPerFrame, 4);
        for (TileCandidate cand : phaseBCandidates) {
            if (stepTransitions >= urgentBudget || (stepTransitions > 0 && stepStagingUsed >= maxStagingBytesPerFrame)) {
                break;
            }
            long resBytes = tryRefineTile(
                    arena, diskCache, cand.tile(), camX, camZ, camCx, camCz, r1, r2, r3, clampedMaxLod,
                    activeZoom, liveChunkPredicate, frameIndex,
                    Math.max(0L, maxStagingBytesPerFrame - stepStagingUsed),
                    stepTransitions == 0, stepAsyncLoads < MAX_ASYNC_LOADS_PER_FRAME);
            recordStepOutcome(resBytes);
        }
    }

    private void runPhaseC(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            LiveChunkLoadedPredicate liveChunkPredicate,
            double camX,
            double camZ,
            int camCx,
            int camCz,
            double r1,
            double r2,
            double r3,
            int clampedMaxLod,
            long frameIndex,
            int maxSwapsPerFrame,
            long maxStagingBytesPerFrame,
            long startNanos,
            long softTimeBudgetNanos,
            boolean fastFlight,
            FocalZoomConeScheduler activeZoom) {
        phaseCCandidates.clear();
        QuadtreeCutSetSolver.HorizonDiskState ds = diskState(diskCache);
        QuadtreeCutSetSolver.LiveChunkColumnPredicate liveColPred =
                (tx4, tz4) -> QuadtreeSectionPayloadBuilder.hasAnyLiveChunkInBlock4(tx4, tz4, liveChunkPredicate);
        QuadtreeCutSetSolver.ZoomLodOracle zoomOracle = activeZoom != null ? activeZoom::desiredZoomLodForTile : null;
        for (int i = 0, n = activeRoots.slotCount(); i < n; i++) {
            QuadtreeTileNode root = activeRoots.valueAt(i);
            if (root != null) {
                QuadtreeCutSetSolver.collectCoarsenCandidates(
                        root, camX, camZ, r1, r2, r3, clampedMaxLod, resizeCoarsenActive,
                        liveColPred, ds, zoomOracle, lod0OverlapPredicate, rootTileLookup, phaseCCandidates);
            }
        }
        if (phaseCCandidates.isEmpty()) {
            resizeCoarsenActive = false;
            return;
        }
        int phaseCSwapCap = arena.isHorizonAdmissionPaused()
                ? maxSwapsPerFrame
                : (fastFlight ? Math.max(2, maxSwapsPerFrame / 3) : Math.max(1, maxSwapsPerFrame / 2));
        long phaseCTimeBudget = arena.isHorizonAdmissionPaused()
                ? softTimeBudgetNanos
                : (fastFlight ? (softTimeBudgetNanos / 2L) : softTimeBudgetNanos);
        int phaseCSwaps = 0;
        QuadtreeCutSetSolver.sortCoarsenCandidates(phaseCCandidates);
        for (TileCandidate cand : phaseCCandidates) {
            if (stepTransitions >= maxSwapsPerFrame || phaseCSwaps >= phaseCSwapCap
                    || (stepTransitions > 0 && stepStagingUsed >= maxStagingBytesPerFrame)) {
                break;
            }
            if (stepTransitions > 0 && (System.nanoTime() - startNanos) >= phaseCTimeBudget) {
                break;
            }
            QuadtreeTileNode tile = cand.tile();
            long resBytes = tile.state == TileState.COARSEN_DRAINING
                    ? tryCompleteCoarsenDraining(
                            arena, diskCache, tile, camCx, camCz, frameIndex,
                            Math.max(0L, maxStagingBytesPerFrame - stepStagingUsed),
                            stepTransitions == 0,
                            stepAsyncLoads < MAX_ASYNC_LOADS_PER_FRAME, liveChunkPredicate)
                    : tryCoarsenTile(
                            arena, diskCache, tile, camCx, camCz, frameIndex,
                            Math.max(0L, maxStagingBytesPerFrame - stepStagingUsed),
                            stepTransitions == 0,
                            stepAsyncLoads < MAX_ASYNC_LOADS_PER_FRAME, liveChunkPredicate);
            if (resBytes >= 0L) {
                phaseCSwaps++;
            }
            recordStepOutcome(resBytes);
        }
    }

    private boolean runPhaseA(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            double camX,
            double camZ,
            int camCx,
            int camCz,
            double maxRadiusSq,
            int clampedMaxLod,
            long frameIndex,
            int maxSwapsPerFrame,
            long maxStagingBytesPerFrame,
            long startNanos,
            long softTimeBudgetNanos,
            boolean fastFlight) {
        phaseACandidates.clear();
        for (long coord : cachedKnownPageCoords) {
            int px = (int) (coord >> 32);
            int pz = (int) coord;
            double distSq = QuadtreeTileNode.pageNearestDistSqMeters(px, pz, camX, camZ);
            if (distSq > maxRadiusSq) {
                continue;
            }
            QuadtreeTileNode root = activeRoots.get(coord);
            if (root == null) {
                root = new QuadtreeTileNode(px, pz, 4, px, pz);
                activeRoots.put(coord, root);
            }
            if (root.state == TileState.UNLOADED) {
                phaseACandidates.add(new TileCandidate(root, distSq, overlapsLod0(root)));
            }
        }
        if (phaseACandidates.isEmpty()) {
            return false;
        }
        boolean installedSkeletonThisFrame = false;
        int phaseASwapCap = fastFlight ? Math.max(2, maxSwapsPerFrame / 3) : maxSwapsPerFrame;
        long phaseATimeBudget = fastFlight ? (softTimeBudgetNanos / 2L) : softTimeBudgetNanos;
        int phaseASwaps = 0;
        phaseACandidates.sort(Comparator.comparingDouble(TileCandidate::distSq));
        for (TileCandidate cand : phaseACandidates) {
            if (stepTransitions >= maxSwapsPerFrame || phaseASwaps >= phaseASwapCap
                    || (stepTransitions > 0 && stepStagingUsed >= maxStagingBytesPerFrame)) {
                break;
            }
            if (stepTransitions > 0 && (System.nanoTime() - startNanos) >= phaseATimeBudget) {
                break;
            }
            QuadtreeTileNode root = cand.tile();
            if (cand.urgentLod0Overlap() || clampedMaxLod < 4
                    || !diskCache.hasPyramidPage(4, root.pageX, root.pageZ)) {
                subdivideNode(root, false);
                continue;
            }
            long resBytes = tryInstallSuperNodeLeaf(
                    arena, diskCache, root, camCx, camCz, frameIndex,
                    Math.max(0L, maxStagingBytesPerFrame - stepStagingUsed),
                    stepAsyncLoads < MAX_ASYNC_LOADS_PER_FRAME);
            if (resBytes >= 0L) {
                installedSkeletonThisFrame = true;
                phaseASwaps++;
            }
            recordStepOutcome(resBytes);
        }
        return installedSkeletonThisFrame;
    }

    private void runPhaseB(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            LiveChunkLoadedPredicate liveChunkPredicate,
            double camX,
            double camZ,
            int camCx,
            int camCz,
            double r1,
            double r2,
            double r3,
            int clampedMaxLod,
            long frameIndex,
            int maxSwapsPerFrame,
            long maxStagingBytesPerFrame,
            long startNanos,
            long softTimeBudgetNanos,
            boolean fastFlight,
            FocalZoomConeScheduler activeZoom,
            boolean installedSkeletonThisFrame) {
        boolean restrictToLiveLod0Only = !fastFlight && installedSkeletonThisFrame && consecutiveDeferredPhaseBFrames < 1;
        if (restrictToLiveLod0Only && stepTransitions < maxSwapsPerFrame) {
            consecutiveDeferredPhaseBFrames++;
        } else if (!installedSkeletonThisFrame || fastFlight) {
            consecutiveDeferredPhaseBFrames = 0;
        }
        int currentZoomSlots = activeZoom != null ? countZoomBoostedResidentSlots() : 0;
        boolean zoomBudgetAvailable = activeZoom != null
                && currentZoomSlots < FocalZoomConeScheduler.MAX_EXTRA_ZOOM_SLOTS;

        phaseBCandidates.clear();
        QuadtreeCutSetSolver.HorizonDiskState ds = diskState(diskCache);
        QuadtreeCutSetSolver.ZoomLodOracle zoomOracle =
                (zoomBudgetAvailable && activeZoom != null) ? activeZoom::desiredZoomLodForTile : null;
        for (int i = 0, n = activeRoots.slotCount(); i < n; i++) {
            QuadtreeTileNode root = activeRoots.valueAt(i);
            if (root != null) {
                QuadtreeCutSetSolver.collectRefineCandidates(
                        root, camX, camZ, r1, r2, r3, clampedMaxLod,
                        ds, restrictToLiveLod0Only, zoomOracle, lod0OverlapPredicate, rootTileLookup, phaseBCandidates);
            }
        }
        if (phaseBCandidates.isEmpty()) {
            return;
        }
        QuadtreeCutSetSolver.sortRefineCandidates(phaseBCandidates);
        boolean hasNonZoomCandidate = false;
        boolean hasConcentricRingCandidate = false;
        for (TileCandidate cand : phaseBCandidates) {
            if (!cand.zoomDriven()) {
                hasNonZoomCandidate = true;
            }
            if (!cand.urgentLod0Overlap() && !cand.tile().needsLod1Reconcile && !cand.zoomDriven()) {
                hasConcentricRingCandidate = true;
            }
        }
        int maxRestrictedZoomSwaps = (restrictToLiveLod0Only && hasNonZoomCandidate)
                ? Math.max(1, (maxSwapsPerFrame - stepTransitions) / 2)
                : Integer.MAX_VALUE;
        // During fast flight, prevent trailing behind-camera needsLod1Reconcile bursts from consuming 100%
        // of Phase B swaps before approaching concentric L4->L3->L2->L1 rings refine.
        int remainingSwapsForPhaseB = Math.max(1, maxSwapsPerFrame - stepTransitions);
        int maxReconcileSwapsBeforeRing = (fastFlight && hasConcentricRingCandidate)
                ? Math.max(2, remainingSwapsForPhaseB / 2)
                : Integer.MAX_VALUE;
        int reconcileOnlySwaps = 0;
        int restrictedZoomSwaps = 0;
        int urgentPhaseBCommits = 0;
        int phaseBCommits = 0;
        for (TileCandidate cand : phaseBCandidates) {
            if (stepTransitions >= maxSwapsPerFrame
                    || (phaseBCommits > 0 && stepStagingUsed >= maxStagingBytesPerFrame)) {
                break;
            }
            if (cand.zoomDriven()) {
                if (!zoomBudgetAvailable || restrictedZoomSwaps >= maxRestrictedZoomSwaps) {
                    continue;
                }
            }
            boolean isReconcileOnly = !cand.urgentLod0Overlap() && cand.tile().needsLod1Reconcile;
            if (isReconcileOnly && reconcileOnlySwaps >= maxReconcileSwapsBeforeRing) {
                continue;
            }
            boolean urgentHoleHeal = cand.urgentLod0Overlap() || cand.tile().needsLod1Reconcile;
            boolean concentricProgress = fastFlight && !urgentHoleHeal && !cand.zoomDriven() && phaseBCommits == 0;
            if (stepTransitions > 0 && (System.nanoTime() - startNanos) >= softTimeBudgetNanos) {
                // Never allow Phase C/A to starve active LOD 1 hole-healing or approaching L1..L3 ring progression,
                // while capping over-budget Phase B commits to 1/frame to keep Render-Thread P99 <= 1.5 ms.
                if ((!urgentHoleHeal || urgentPhaseBCommits > 0) && !concentricProgress) {
                    break;
                }
            }
            long resBytes = tryRefineTile(
                    arena, diskCache, cand.tile(), camX, camZ, camCx, camCz, r1, r2, r3, clampedMaxLod,
                    zoomBudgetAvailable ? activeZoom : null,
                    liveChunkPredicate,
                    frameIndex, Math.max(0L, maxStagingBytesPerFrame - stepStagingUsed),
                    stepTransitions == 0 || phaseBCommits == 0, stepAsyncLoads < MAX_ASYNC_LOADS_PER_FRAME);
            if (resBytes >= 0L) {
                phaseBCommits++;
                if (urgentHoleHeal) {
                    urgentPhaseBCommits++;
                }
                if (isReconcileOnly) {
                    reconcileOnlySwaps++;
                }
            }
            if (cand.zoomDriven() && resBytes >= 0L) {
                restrictedZoomSwaps++;
                currentZoomSlots = countZoomBoostedResidentSlots();
                zoomBudgetAvailable = currentZoomSlots < FocalZoomConeScheduler.MAX_EXTRA_ZOOM_SLOTS;
            }
            recordStepOutcome(resBytes);
        }
    }

    private void recordStepOutcome(long resBytes) {
        if (resBytes == -2L) {
            stepAsyncLoads++;
        } else if (resBytes >= 0L) {
            stepTransitions++;
            stepStagingUsed += resBytes;
        }
    }

    /**
     * Tier-1 RAM Corridor Prefetch: proactively warms & pre-packs on-disk {@code LOD 4..2} super-node
     * pages and near-segment {@code LOD 1} regions along the player's velocity vector so high-speed
     * flight hits pre-decoded RAM payloads instead of stalling on cold disk I/O (zero VRAM inflation).
     */
    private static void prefetchVelocityCorridorToRam(
            VclodRegionDiskCache diskCache,
            double camX,
            double camZ,
            double velDirX,
            double velDirZ,
            double lookAheadBlocks,
            double r1,
            double r2,
            double r3,
            double maxRadiusM,
            int maxActiveLod,
            int alreadyQueued) {
        int maxCorridorTotal = MAX_ASYNC_LOADS_PER_FRAME + 8;
        int queued = alreadyQueued;
        if (queued >= maxCorridorTotal) {
            return;
        }
        double perpX = -velDirZ;
        double perpZ = velDirX;
        double corridorLen = Math.min(lookAheadBlocks, maxRadiusM + lookAheadBlocks);

        // 1) Super-node corridor (LOD 4 -> LOD 3 -> LOD 2), stepping 128 m ahead with +-1 page lateral width.
        for (double dist = 128.0; dist <= corridorLen && queued < maxCorridorTotal; dist += 128.0) {
            double sampleX = camX + velDirX * dist;
            double sampleZ = camZ + velDirZ * dist;
            for (int lat = -1; lat <= 1 && queued < maxCorridorTotal; lat++) {
                double wx = sampleX + perpX * (lat * 256.0);
                double wz = sampleZ + perpZ * (lat * 256.0);
                int px = Math.floorDiv((int) Math.floor(wx), 256);
                int pz = Math.floorDiv((int) Math.floor(wz), 256);
                if (maxActiveLod >= 4
                        && diskCache.hasPyramidPage(4, px, pz)
                        && !diskCache.isSuperNodePageLoaded(4, px, pz)
                        && diskCache.requestAsyncSuperNodePagePrefetch(4, px, pz)) {
                    queued++;
                }
                if (queued < maxCorridorTotal && maxActiveLod >= 3 && dist <= r3 + lookAheadBlocks
                        && diskCache.hasPyramidPage(3, px, pz)
                        && !diskCache.isSuperNodePageLoaded(3, px, pz)
                        && diskCache.requestAsyncSuperNodePagePrefetch(3, px, pz)) {
                    queued++;
                }
                if (queued < maxCorridorTotal && maxActiveLod >= 2 && dist <= r2 + lookAheadBlocks
                        && diskCache.hasPyramidPage(2, px, pz)
                        && !diskCache.isSuperNodePageLoaded(2, px, pz)
                        && diskCache.requestAsyncSuperNodePagePrefetch(2, px, pz)) {
                    queued++;
                }
            }
        }

        // 2) Near forward LOD 1 corridor (0 .. min(lookAheadBlocks, r1 + 128 m), +-1 region lateral width).
        double lod1Reach = Math.min(lookAheadBlocks, r1 + 128.0);
        for (double dist = 64.0; dist <= lod1Reach && queued < maxCorridorTotal; dist += 64.0) {
            double sampleX = camX + velDirX * dist;
            double sampleZ = camZ + velDirZ * dist;
            for (int lat = -1; lat <= 1 && queued < maxCorridorTotal; lat++) {
                double wx = sampleX + perpX * (lat * 128.0);
                double wz = sampleZ + perpZ * (lat * 128.0);
                int rx = Math.floorDiv((int) Math.floor(wx), 128);
                int rz = Math.floorDiv((int) Math.floor(wz), 128);
                if (diskCache.hasLod1RegionData(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
                    diskCache.requestAsyncLod1RegionPrefetch(rx, rz);
                    queued++;
                }
            }
        }
    }

    private int countPendingNearTiles(
            double camX, double camZ, double r1Sq, int maxActiveLod, VclodRegionDiskCache diskCache) {
        int pending = 0;
        QuadtreeCutSetSolver.HorizonDiskState ds = diskState(diskCache);
        for (int i = 0, n = activeRoots.slotCount(); i < n; i++) {
            QuadtreeTileNode root = activeRoots.valueAt(i);
            if (root != null && root.nearestDistSqMeters(camX, camZ) <= r1Sq) {
                pending += QuadtreeCutSetSolver.countPendingNearSubtree(
                        root, camX, camZ, r1Sq, maxActiveLod, ds, lod0OverlapPredicate);
            }
        }
        return pending;
    }

    private int countPendingOverdueLod1Coarsens(
            double camX,
            double camZ,
            double r1,
            int maxActiveLod,
            LiveChunkLoadedPredicate liveChunkPredicate,
            VclodRegionDiskCache diskCache,
            FocalZoomConeScheduler activeZoom) {
        if (maxActiveLod < 2) {
            return 0;
        }
        int pending = 0;
        QuadtreeCutSetSolver.HorizonDiskState ds = diskState(diskCache);
        QuadtreeCutSetSolver.LiveChunkColumnPredicate liveColPred =
                (tx4, tz4) -> QuadtreeSectionPayloadBuilder.hasAnyLiveChunkInBlock4(tx4, tz4, liveChunkPredicate);
        QuadtreeCutSetSolver.ZoomLodOracle zoomOracle = activeZoom != null ? activeZoom::desiredZoomLodForTile : null;
        for (int i = 0, n = activeRoots.slotCount(); i < n; i++) {
            QuadtreeTileNode root = activeRoots.valueAt(i);
            if (root != null) {
                pending += QuadtreeCutSetSolver.countOverdueLod1Subtree(
                        root, camX, camZ, r1, maxActiveLod, resizeCoarsenActive,
                        liveColPred, ds, zoomOracle, lod0OverlapPredicate);
            }
        }
        return pending;
    }

    private void syncKnownPages(VclodRegionDiskCache diskCache) {
        long gen = diskCache.pyramidDataGeneration();
        if (gen != lastObservedPyramidGen) {
            lastObservedPyramidGen = gen;
            cachedKnownPageCoords = diskCache.knownHorizonPageCoordsSnapshot();
        }
        diskCache.drainRecentlyUpdatedPyramidPages(this::markPageTilesForDataRefresh);
        diskCache.drainRecentlyArchivedLod1Tiles(this::markBlock4TileForLod1Refresh);
        diskCache.drainRecentlyLoadedRegions(this::markRegionTilesForLod1Refresh);
        diskCache.drainRecentlyLoadedSuperNodePages(_ -> {});
        if (diskCache.consumeEventQueueOverflowed()) {
            for (int i = 0, n = activeRoots.slotCount(); i < n; i++) {
                QuadtreeTileNode root = activeRoots.valueAt(i);
                if (root != null) {
                    QuadtreeCutSetSolver.markSubtreeForDataRefresh(root);
                }
            }
        }
    }

    private void markPageTilesForDataRefresh(long pageCoord) {
        QuadtreeTileNode root = activeRoots.get(pageCoord);
        if (root != null) {
            QuadtreeCutSetSolver.markSubtreeForDataRefresh(root);
        }
    }

    /**
     * Marks up to {@code maxTiles} distinct resident {@code LOD 1..2} tiles owning Stream-1-stripped
     * slots for progressive rehydration once {@code GENERAL_QUADS} utilization allows it.
     */
    int scheduleStrippedStream1Rehydration(VmaRegionArena arena, int maxTiles) {
        return scheduleStrippedStream1Rehydration(arena, maxTiles, null);
    }

    int scheduleStrippedStream1Rehydration(
            VmaRegionArena arena, int maxTiles, FocalZoomConeScheduler activeZoom) {
        boolean spyglassActive = activeZoom != null && activeZoom.isZoomActive();
        if (arena == null || maxTiles <= 0 || arena.strippedStream1SectionCount() <= 0
                || !arena.isStream1RehydrateEligible(spyglassActive)) {
            return 0;
        }
        int collected = arena.collectRehydratableStrippedSlots(rehydrateSlotScratch, spyglassActive);
        if (collected <= 0) {
            return 0;
        }
        int marked = 0;
        for (int pass = 0; pass < (spyglassActive ? 2 : 1) && marked < maxTiles; pass++) {
            boolean wantConeOnly = spyglassActive && pass == 0;
            for (int i = 0; i < collected && marked < maxTiles; i++) {
                int slot = rehydrateSlotScratch[i];
                long nk = arena.nodeKeyAtSlot(slot);
                if (nk == 0L) {
                    arena.clearStream1StrippedFlag(slot);
                    continue;
                }
                int shift = PackedNodeKey.nodeShift(nk);
                if (shift != 0 && shift != 2) {
                    arena.clearStream1StrippedFlag(slot);
                    continue;
                }
                int ox = PackedNodeKey.originSectionX(nk);
                int oz = PackedNodeKey.originSectionZ(nk);
                int px = VclodV5Codec.pageCoordFromChunk(ox);
                int pz = VclodV5Codec.pageCoordFromChunk(oz);
                QuadtreeTileNode cur = activeRoots.get(VclodRegionDiskCache.packRegionKey(px, pz));
                if (cur == null) {
                    arena.clearStream1StrippedFlag(slot);
                    continue;
                }
                while (cur.state == TileState.SPLIT && cur.children != null) {
                    int childLevel = cur.level - 1;
                    int qx = ((ox >> childLevel) - (cur.tx << 1)) & 1;
                    int qz = ((oz >> childLevel) - (cur.tz << 1)) & 1;
                    cur = cur.children[(qz << 1) | qx];
                    if (cur == null) {
                        break;
                    }
                }
                if (cur == null || cur.level != 2) {
                    arena.clearStream1StrippedFlag(slot);
                    continue;
                }
                if (cur.needsStream1Rehydrate) {
                    continue;
                }
                if (wantConeOnly && !isTileInZoomCone(activeZoom, cur)) {
                    continue;
                }
                if ((shift == 0 && cur.state == TileState.RESIDENT_LOD1)
                        || (shift == 2 && cur.state == TileState.RESIDENT_SUPER)) {
                    cur.needsStream1Rehydrate = true;
                    marked++;
                } else {
                    arena.clearStream1StrippedFlag(slot);
                }
            }
        }
        return marked;
    }

    private void refreshActiveZoomPinnedKeys(FocalZoomConeScheduler activeZoom) {
        zoomPinnedCount = 0;
        if (activeZoom == null) {
            return;
        }
        for (int i = 0, n = activeRoots.slotCount(); i < n && zoomPinnedCount < zoomPinnedKeysScratch.length; i++) {
            QuadtreeTileNode root = activeRoots.valueAt(i);
            if (root != null) {
                collectActiveZoomPinnedSubtree(activeZoom, root);
            }
        }
    }

    private void collectActiveZoomPinnedSubtree(FocalZoomConeScheduler activeZoom, QuadtreeTileNode tile) {
        if (tile == null || zoomPinnedCount >= zoomPinnedKeysScratch.length) {
            return;
        }
        if (tile.state == TileState.SPLIT && tile.children != null) {
            for (QuadtreeTileNode c : tile.children) {
                if (c != null) {
                    collectActiveZoomPinnedSubtree(activeZoom, c);
                }
            }
            return;
        }
        if (tile.state == TileState.RESIDENT_SUPER && tile.residentNodeKeys.length > 0 && isTileInZoomCone(activeZoom, tile)) {
            for (long nk : tile.residentNodeKeys) {
                if (zoomPinnedCount >= zoomPinnedKeysScratch.length) {
                    break;
                }
                zoomPinnedKeysScratch[zoomPinnedCount++] = nk;
            }
        }
    }

    private static boolean isTileInZoomCone(FocalZoomConeScheduler zoom, QuadtreeTileNode tile) {
        return zoom != null && zoom.desiredZoomLodForTile(
                tile.minWorldX(), tile.minWorldZ(), tile.maxWorldX(), tile.maxWorldZ(),
                tile.minWorldY, tile.maxWorldY, tile.level) < tile.level;
    }

    private void markRegionTilesForLod1Refresh(long regionKey) {
        int rx = VclodRegionDiskCache.unpackRegionX(regionKey);
        int rz = VclodRegionDiskCache.unpackRegionZ(regionKey);
        int baseTx4 = rx << 1;
        int baseTz4 = rz << 1;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                markBlock4TileForLod1Refresh(VclodRegionDiskCache.packRegionKey(baseTx4 + dx, baseTz4 + dz));
            }
        }
    }

    private void markBlock4TileForLod1Refresh(long tile4Key) {
        int tx4 = VclodRegionDiskCache.unpackRegionX(tile4Key);
        int tz4 = VclodRegionDiskCache.unpackRegionZ(tile4Key);
        QuadtreeTileNode root = activeRoots.get(VclodRegionDiskCache.packRegionKey(tx4 >> 2, tz4 >> 2));
        if (root == null) {
            return;
        }
        int chunkX = tx4 << 2;
        int chunkZ = tz4 << 2;
        QuadtreeTileNode cur = root;
        while (cur.state == TileState.SPLIT && cur.children != null) {
            int childLevel = cur.level - 1;
            int qx = ((chunkX >> childLevel) - (cur.tx << 1)) & 1;
            int qz = ((chunkZ >> childLevel) - (cur.tz << 1)) & 1;
            cur = cur.children[(qz << 1) | qx];
            if (cur == null) {
                return;
            }
        }
        if (cur.state == TileState.EMPTY) {
            cur.state = TileState.UNLOADED;
            cur.needsLod1Reconcile = false;
        } else if (cur.level == 2 && cur.state == TileState.RESIDENT_LOD1) {
            cur.needsLod1Reconcile = true;
        }
    }

    private void reconcileStaleUnloadedLod0Cols(
            VclodRegionDiskCache diskCache,
            LiveChunkLoadedPredicate liveChunkPredicate,
            int camCx,
            int camCz,
            int liveRdChunks) {
        if (liveChunkPredicate == null || lod0ColsSet.size() == 0) {
            return;
        }
        int staleMinCheb = liveRdChunks + 3;
        for (int s = 0, n = lod0ColsSet.slotCount(); s < n; s++) {
            if (!lod0ColsSet.isSlotOccupied(s)) {
                continue;
            }
            long colKey = lod0ColsSet.slotKey(s);
            int cx = VclodRegionDiskCache.unpackRegionX(colKey);
            int cz = VclodRegionDiskCache.unpackRegionZ(colKey);
            if (liveChunkPredicate.isLiveChunkLoaded(cx, cz)) {
                continue;
            }
            int rx = cx >> 3;
            int rz = cz >> 3;
            int cheb = Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz));
            boolean stalePastRd = cheb >= staleMinCheb;
            boolean regionInRam = diskCache.isRegionLoadedInRam(rx, rz);
            boolean hasActionableLod1 = regionInRam
                    ? (payloadBuilder.hasLod1ColumnData(diskCache, cx, cz)
                            || (stalePastRd && !diskCache.isRegionDirty(rx, rz)))
                    : (diskCache.hasLod1RegionData(rx, rz) || stalePastRd);
            if (hasActionableLod1) {
                markTileForLod1Backfill(cx, cz, true);
            }
        }
    }

    private void clearLod0ColMaxSy() {
        if (lod0ColMaxSyCount > 0) {
            java.util.Arrays.fill(lod0ColMaxSyUsed, false);
            lod0ColMaxSyCount = 0;
        }
    }

    private void recordLod0ColMaxSy(long colKey, int sy) {
        if ((lod0ColMaxSyCount + 1) * 2 >= lod0ColMaxSyKeys.length) {
            growLod0ColMaxSy();
        }
        int mask = lod0ColMaxSyKeys.length - 1;
        int slot = ((int) (colKey ^ (colKey >>> 32)) * 0x9E3779B9) & mask;
        while (lod0ColMaxSyUsed[slot]) {
            if (lod0ColMaxSyKeys[slot] == colKey) {
                if (sy > lod0ColMaxSyVals[slot]) {
                    lod0ColMaxSyVals[slot] = sy;
                }
                return;
            }
            slot = (slot + 1) & mask;
        }
        lod0ColMaxSyUsed[slot] = true;
        lod0ColMaxSyKeys[slot] = colKey;
        lod0ColMaxSyVals[slot] = sy;
        lod0ColMaxSyCount++;
    }

    private void growLod0ColMaxSy() {
        long[] oldK = lod0ColMaxSyKeys;
        int[] oldV = lod0ColMaxSyVals;
        boolean[] oldU = lod0ColMaxSyUsed;
        int nextCap = oldK.length << 1;
        lod0ColMaxSyKeys = new long[nextCap];
        lod0ColMaxSyVals = new int[nextCap];
        lod0ColMaxSyUsed = new boolean[nextCap];
        lod0ColMaxSyCount = 0;
        for (int i = 0; i < oldK.length; i++) {
            if (oldU[i]) {
                recordLod0ColMaxSy(oldK[i], oldV[i]);
            }
        }
    }

    private int lookupLod0ColMaxSy(long colKey) {
        int mask = lod0ColMaxSyKeys.length - 1;
        int slot = ((int) (colKey ^ (colKey >>> 32)) * 0x9E3779B9) & mask;
        while (lod0ColMaxSyUsed[slot]) {
            if (lod0ColMaxSyKeys[slot] == colKey) {
                return lod0ColMaxSyVals[slot];
            }
            slot = (slot + 1) & mask;
        }
        return Integer.MIN_VALUE;
    }

    private void refreshLod0OccupancySets(VmaRegionArena arena, LiveChunkLoadedPredicate liveChunkPredicate) {
        lod0Page16Set.clear();
        lod0Block8Set.clear();
        lod0Block4Set.clear();
        lod0ColsSet.clear();
        clearLod0ColMaxSy();
        int bucketCount = arena.regionBucketCount();
        ArenaRegionBuckets.RegionBucket[] buckets = arena.regionBucketsArray();
        for (int b = 0; b < bucketCount; b++) {
            ArenaRegionBuckets.RegionBucket bucket = buckets[b];
            int count = bucket.count;
            if (count <= 0) {
                continue;
            }
            long[] packedArr = bucket.packedPosLod;
            for (int i = 0; i < count; i++) {
                long packed = packedArr[i];
                if (VmaRegionArena.unpackPackedLod(packed) == 0) {
                    int sx = VmaRegionArena.unpackPackedX(packed);
                    int sy = VmaRegionArena.unpackPackedY(packed);
                    int sz = VmaRegionArena.unpackPackedZ(packed);
                    long colKey = VclodRegionDiskCache.packRegionKey(sx, sz);
                    lod0Block4Set.add(VclodRegionDiskCache.packRegionKey(sx >> 2, sz >> 2));
                    lod0Block8Set.add(VclodRegionDiskCache.packRegionKey(sx >> 3, sz >> 3));
                    lod0Page16Set.add(VclodRegionDiskCache.packRegionKey(sx >> 4, sz >> 4));
                    lod0ColsSet.add(colKey);
                    recordLod0ColMaxSy(colKey, sy);
                }
            }
        }
        if (lod0ColMaxSyCount == 0 || liveChunkPredicate == null) {
            return;
        }
        dirtyUndergroundTileScratch.clear();
        for (int b = 0; b < bucketCount; b++) {
            ArenaRegionBuckets.RegionBucket bucket = buckets[b];
            int count = bucket.count;
            if (count <= 0) {
                continue;
            }
            long[] packedArr = bucket.packedPosLod;
            for (int i = 0; i < count; i++) {
                long packed = packedArr[i];
                if (VmaRegionArena.unpackPackedLod(packed) != 1) {
                    continue;
                }
                int sx = VmaRegionArena.unpackPackedX(packed);
                int sz = VmaRegionArena.unpackPackedZ(packed);
                long colKey = VclodRegionDiskCache.packRegionKey(sx, sz);
                int maxLod0Sy = lookupLod0ColMaxSy(colKey);
                if (maxLod0Sy == Integer.MIN_VALUE) {
                    continue;
                }
                int sy = VmaRegionArena.unpackPackedY(packed);
                if (sy > maxLod0Sy) {
                    continue;
                }
                long tile4Key = VclodRegionDiskCache.packRegionKey(sx >> 2, sz >> 2);
                if (!dirtyUndergroundTileScratch.contains(tile4Key)
                        && liveChunkPredicate.isLiveChunkLoaded(sx, sz)) {
                    dirtyUndergroundTileScratch.add(tile4Key);
                    markBlock4TileForLod1Refresh(tile4Key);
                }
            }
        }
    }

    private boolean overlapsLod0(QuadtreeTileNode tile) {
        long key = VclodRegionDiskCache.packRegionKey(tile.tx, tile.tz);
        return switch (tile.level) {
            case 4 -> lod0Page16Set.contains(key);
            case 3 -> lod0Block8Set.contains(key);
            default -> lod0Block4Set.contains(key);
        };
    }

    private boolean overlapsLod0(int level, int tx, int tz) {
        long key = VclodRegionDiskCache.packRegionKey(tx, tz);
        return switch (level) {
            case 4 -> lod0Page16Set.contains(key);
            case 3 -> lod0Block8Set.contains(key);
            default -> lod0Block4Set.contains(key);
        };
    }

    private int unloadOutsideCircle(VmaRegionArena arena, double camX, double camZ, double unloadRadiusSq) {
        int evictedRoots = 0;
        for (int i = 0, n = activeRoots.slotCount(); i < n; i++) {
            QuadtreeTileNode root = activeRoots.valueAt(i);
            if (root != null && root.nearestDistSqMeters(camX, camZ) > unloadRadiusSq) {
                evictSubtree(arena, root);
                activeRoots.removeAt(i);
                evictedRoots++;
            }
        }
        return evictedRoots;
    }

    private void evictSubtree(VmaRegionArena arena, QuadtreeTileNode tile) {
        boolean prev = insideQuadtreeEvict;
        insideQuadtreeEvict = true;
        try {
            evictSubtreeInternal(arena, tile);
        } finally {
            insideQuadtreeEvict = prev;
        }
    }

    private void evictSubtreeInternal(VmaRegionArena arena, QuadtreeTileNode tile) {
        if (tile.state == TileState.RESIDENT_SUPER) {
            for (long nk : tile.residentNodeKeys) {
                arena.evictNode(nk);
            }
            tile.residentNodeKeys = EMPTY_LONGS;
        } else if (tile.state == TileState.RESIDENT_LOD1) {
            evictNonLod0InBlock4(arena, tile.tx, tile.tz);
        } else if (tile.state == TileState.SPLIT && tile.children != null) {
            for (QuadtreeTileNode child : tile.children) {
                if (child != null) {
                    evictSubtreeInternal(arena, child);
                }
            }
            tile.children = null;
        }
        tile.coarsenDrainReadyFrame = -1L;
        tile.state = TileState.UNLOADED;
    }

    private static void evictNonLod0InBlock4(VmaRegionArena arena, int tx4, int tz4) {
        int minY = arena.minResidentY();
        int maxY = arena.maxResidentY();
        if (maxY < minY) {
            return;
        }
        int baseCx = tx4 << 2;
        int baseCz = tz4 << 2;
        for (int dz = 0; dz < 4; dz++) {
            for (int dx = 0; dx < 4; dx++) {
                int cx = baseCx + dx;
                int cz = baseCz + dz;
                for (int sy = minY; sy <= maxY; sy++) {
                    int slot = arena.findSectionSlot(cx, sy, cz);
                    if (slot >= 0 && arena.sectionLodAtSlot(slot) > 0) {
                        arena.evictNode(PackedNodeKey.packLod0(cx, sy, cz));
                    }
                }
            }
        }
    }

    private void reconcileExternalEvictions(VmaRegionArena arena) {
        for (int i = 0, n = activeRoots.slotCount(); i < n; i++) {
            QuadtreeTileNode root = activeRoots.valueAt(i);
            if (root != null) {
                reconcileSubtreeLiveness(arena, root);
            }
        }
    }

    private static void reconcileSubtreeLiveness(VmaRegionArena arena, QuadtreeTileNode tile) {
        if (tile.state == TileState.RESIDENT_SUPER) {
            boolean missingAny = false;
            for (long nk : tile.residentNodeKeys) {
                if (arena.findNodeSlot(nk) < 0) {
                    missingAny = true;
                    break;
                }
            }
            if (missingAny) {
                for (long nk : tile.residentNodeKeys) {
                    arena.evictNode(nk);
                }
                tile.residentNodeKeys = EMPTY_LONGS;
                tile.residentSlotCount = 0;
                tile.state = TileState.UNLOADED;
                tile.zoomBoosted = false;
            }
        } else if (tile.state == TileState.SPLIT && tile.children != null) {
            for (QuadtreeTileNode c : tile.children) {
                if (c != null) {
                    reconcileSubtreeLiveness(arena, c);
                }
            }
        }
    }

    private int countZoomBoostedResidentSlots() {
        int total = 0;
        for (int i = 0, n = activeRoots.slotCount(); i < n; i++) {
            QuadtreeTileNode root = activeRoots.valueAt(i);
            if (root != null) {
                total += QuadtreeCutSetSolver.countZoomBoostedSubtree(root);
            }
        }
        return total;
    }

    private long tryCoarsenTile(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            QuadtreeTileNode tile,
            int camCx,
            int camCz,
            long frameIndex,
            long remainingStagingBytes,
            boolean firstSwapOfFrame,
            boolean canQueueAsync,
            LiveChunkLoadedPredicate liveChunkPredicate) {
        if (!diskCache.isSuperNodePageLoaded(tile.level, tile.pageX, tile.pageZ)) {
            if (canQueueAsync && diskCache.requestAsyncSuperNodePageLoad(tile.level, tile.pageX, tile.pageZ)) {
                return -2L;
            }
            return -1L;
        }
        VclodSuperNodePageCache.CachedSuperNodePage cachedPage =
                diskCache.getCachedSuperNodePage(tile.level, tile.pageX, tile.pageZ);
        List<SectionUploadPayload> parentPayloads = QuadtreeSectionPayloadBuilder.buildSuperNodePayloads(
                cachedPage, tile, diskCache, camCx, camCz, frameIndex,
                BackgroundSectionPacker.shouldAllowLod2P3(arena.generalPoolUtilizationPct(), 0L));

        long[] retireKeys;
        if (tile.state == TileState.RESIDENT_LOD1) {
            if (overlapsLod0(tile) || QuadtreeSectionPayloadBuilder.hasAnyLiveChunkInBlock4(tile.tx, tile.tz, liveChunkPredicate)) {
                return -1L;
            }
            retireKeys = QuadtreeSectionPayloadBuilder.collectNonLod0KeysInBlock4(arena, tile.tx, tile.tz);
            if (retireKeys == null) {
                return -1L; // Live LOD 0 found during scan -> abort coarsen cleanly!
            }
        } else {
            retireKeys = QuadtreeTileNode.collectDirectChildResidentKeys(tile);
        }

        // Coverage Conservation Invariant: never wipe resident finer terrain into an empty hole when the
        // on-disk parent super-node page is stale/partial or lacks any resident child quadrant's rolled-up geometry.
        if (tile.state == TileState.RESIDENT_LOD1
                && retireKeys.length > 0
                && parentPayloads.isEmpty()
                && QuadtreeCutSetSolver.hasAllResidentChildQuadrantsRolledUp(tile, diskState(diskCache))
                && diskCache.requestAsyncParentRollupRepair(tile.pageX, tile.pageZ)) {
            return -2L;
        }
        if (retireKeys.length > 0 && (parentPayloads.isEmpty()
                || !QuadtreeCutSetSolver.hasAllResidentChildQuadrantsRolledUp(tile, diskState(diskCache)))) {
            return -1L;
        }

        SectionUploadPayload[] installArr = parentPayloads.isEmpty()
                ? EMPTY_PAYLOADS : parentPayloads.toArray(SectionUploadPayload[]::new);
        long budgetBytes = firstSwapOfFrame ? Math.max(remainingStagingBytes, 8L * 1024L * 1024L) : remainingStagingBytes;
        VmaRegionArena.SwapBudget budget = new VmaRegionArena.SwapBudget(
                Math.max(64, installArr.length), budgetBytes);
        VmaRegionArena.SwapResult res = arena.commitNodeSwap(frameIndex, retireKeys, installArr, budget);
        if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
            if (res.status() == VmaRegionArena.SwapStatus.FAILED_CAPACITY
                    && retireKeys.length > 0
                    && !overlapsLod0(tile)
                    && !isTilePotentiallyVisible(tile)) {
                VmaRegionArena.SwapResult drainRetire = arena.commitNodeSwap(
                        frameIndex, retireKeys, EMPTY_PAYLOADS, VmaRegionArena.SwapBudget.UNLIMITED);
                if (drainRetire.status() == VmaRegionArena.SwapStatus.COMMITTED) {
                    tile.children = null;
                    tile.residentNodeKeys = EMPTY_LONGS;
                    tile.residentSlotCount = 0;
                    tile.state = TileState.COARSEN_DRAINING;
                    tile.coarsenDrainReadyFrame = frameIndex + 3L;
                    tile.needsLod1Reconcile = false;
                    tile.needsStream1Rehydrate = false;
                    tile.needsSuperNodeRefresh = false;
                    tile.zoomBoosted = false;
                    return 0L;
                }
            }
            return -1L;
        }
        tile.children = null;
        tile.needsLod1Reconcile = false;
        tile.needsStream1Rehydrate = false;
        tile.needsSuperNodeRefresh = false;
        tile.zoomBoosted = false;
        tile.coarsenDrainReadyFrame = -1L;
        if (installArr.length > 0) {
            tile.state = TileState.RESIDENT_SUPER;
            tile.residentNodeKeys = extractNodeKeys(installArr);
            tile.residentSlotCount = installArr.length;
        } else {
            tile.state = TileState.EMPTY;
            tile.residentNodeKeys = EMPTY_LONGS;
            tile.residentSlotCount = 0;
        }
        return res.stagingBytesUsed();
    }

    private long tryCompleteCoarsenDraining(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            QuadtreeTileNode tile,
            int camCx,
            int camCz,
            long frameIndex,
            long remainingStagingBytes,
            boolean firstSwapOfFrame,
            boolean canQueueAsync,
            LiveChunkLoadedPredicate liveChunkPredicate) {
        if (frameIndex < tile.coarsenDrainReadyFrame) {
            return -1L;
        }
        if (overlapsLod0(tile)
                || QuadtreeSectionPayloadBuilder.hasAnyLiveChunkInBlock4(tile.tx, tile.tz, liveChunkPredicate)) {
            tile.coarsenDrainReadyFrame = -1L;
            tile.state = TileState.UNLOADED;
            return 0L;
        }
        if (!diskCache.isSuperNodePageLoaded(tile.level, tile.pageX, tile.pageZ)) {
            if (canQueueAsync && diskCache.requestAsyncSuperNodePageLoad(tile.level, tile.pageX, tile.pageZ)) {
                return -2L;
            }
            return -1L;
        }
        VclodSuperNodePageCache.CachedSuperNodePage cachedPage =
                diskCache.getCachedSuperNodePage(tile.level, tile.pageX, tile.pageZ);
        List<SectionUploadPayload> parentPayloads = QuadtreeSectionPayloadBuilder.buildSuperNodePayloads(
                cachedPage, tile, diskCache, camCx, camCz, frameIndex,
                BackgroundSectionPacker.shouldAllowLod2P3(arena.generalPoolUtilizationPct(), 0L));
        SectionUploadPayload[] installArr = parentPayloads.isEmpty()
                ? EMPTY_PAYLOADS : parentPayloads.toArray(SectionUploadPayload[]::new);
        long budgetBytes = firstSwapOfFrame ? Math.max(remainingStagingBytes, 8L * 1024L * 1024L) : remainingStagingBytes;
        VmaRegionArena.SwapBudget budget = new VmaRegionArena.SwapBudget(
                Math.max(64, installArr.length), budgetBytes);
        VmaRegionArena.SwapResult res = arena.commitNodeSwap(frameIndex, EMPTY_LONGS, installArr, budget);
        if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
            return -1L;
        }
        tile.coarsenDrainReadyFrame = -1L;
        tile.children = null;
        tile.needsLod1Reconcile = false;
        tile.needsStream1Rehydrate = false;
        tile.needsSuperNodeRefresh = false;
        tile.zoomBoosted = false;
        if (installArr.length > 0) {
            tile.state = TileState.RESIDENT_SUPER;
            tile.residentNodeKeys = extractNodeKeys(installArr);
            tile.residentSlotCount = installArr.length;
        } else {
            tile.state = TileState.EMPTY;
            tile.residentNodeKeys = EMPTY_LONGS;
            tile.residentSlotCount = 0;
        }
        return res.stagingBytesUsed();
    }

    private boolean isTilePotentiallyVisible(QuadtreeTileNode tile) {
        if (tileInFrustumPredicate != null) {
            return tileInFrustumPredicate.test(tile);
        }
        if (currentFrustumPlanes != null) {
            return QuadtreeSectionPayloadBuilder.isTileInFrustum(
                    tile, currentFrustumPlanes, currentCamX, currentCamY, currentCamZ);
        }
        if (currentVelDirX != 0.0 || currentVelDirZ != 0.0) {
            double dx = tile.centerWorldX() - currentCamX;
            double dz = tile.centerWorldZ() - currentCamZ;
            return (dx * currentVelDirX + dz * currentVelDirZ) >= 0.0;
        }
        return true;
    }

    private long tryRefineTile(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            QuadtreeTileNode tile,
            double camX,
            double camZ,
            int camCx,
            int camCz,
            double r1,
            double r2,
            double r3,
            int maxActiveLod,
            FocalZoomConeScheduler activeZoom,
            LiveChunkLoadedPredicate liveChunkPredicate,
            long frameIndex,
            long remainingStagingBytes,
            boolean firstSwapOfFrame,
            boolean canQueueAsync) {
        boolean lod0Overlap = overlapsLod0(tile);
        double distSq = tile.nearestDistSqMeters(camX, camZ);
        double transitionDistSq = tile.level <= 3 ? tile.centerDistSqMeters(camX, camZ) : distSq;
        int radialDesired = QuadtreeTileNode.desiredRefineLevel(transitionDistSq, r1, r2, r3, maxActiveLod, lod0Overlap);
        int zoomDesired = QuadtreeCutSetSolver.computeZoomDesired(
                activeZoom != null ? activeZoom::desiredZoomLodForTile : null, tile, maxActiveLod);
        int desired = Math.min(radialDesired, zoomDesired);
        boolean zoomDriven = (zoomDesired < radialDesired && tile.level <= radialDesired)
                || (activeZoom != null && activeZoom.isZoomActive() && tile.level <= radialDesired
                        && QuadtreeCutSetSolver.hasZoomBoostedNeighbor(rootTileLookup, tile));

        if (tile.state == TileState.RESIDENT_LOD1
                && (tile.needsLod1Reconcile || tile.needsTierBCardRefresh || tile.needsStream1Rehydrate)) {
            return tryInstallOrReconcileLod1(
                    arena, diskCache, tile, camCx, camCz, frameIndex,
                    remainingStagingBytes, firstSwapOfFrame, canQueueAsync, EMPTY_LONGS,
                    tile.zoomBoosted, tile.needsTierBCardRefresh, tile.needsStream1Rehydrate, liveChunkPredicate);
        }

        if (tile.state == TileState.UNLOADED) {
            if (tile.level > 2 && (lod0Overlap || tile.level > desired || tile.level > maxActiveLod
                    || !diskCache.hasPyramidPage(tile.level, tile.pageX, tile.pageZ))) {
                subdivideNode(tile, tile.zoomBoosted || zoomDriven);
                return 0L;
            }
            if (tile.level == 2) {
                boolean hasLod1Disk = diskCache.hasLod1RegionData(tile.tx >> 1, tile.tz >> 1);
                boolean hasLod2Disk = diskCache.hasPyramidPage(2, tile.pageX, tile.pageZ);
                boolean dirtyLod1 = diskCache.isRegionDirty(tile.tx >> 1, tile.tz >> 1);
                boolean rollupPending = diskCache.isPageRollupPending(tile.pageX, tile.pageZ);
                if (lod0Overlap || !hasLod2Disk || dirtyLod1 || rollupPending
                        || ((desired <= 1 || maxActiveLod <= 1) && hasLod1Disk)) {
                    return tryInstallOrReconcileLod1(
                            arena, diskCache, tile, camCx, camCz, frameIndex,
                            remainingStagingBytes, firstSwapOfFrame, canQueueAsync, EMPTY_LONGS,
                            tile.zoomBoosted || zoomDriven, false, false, liveChunkPredicate);
                }
            }
            long leafRes = tryInstallSuperNodeLeaf(
                    arena, diskCache, tile, camCx, camCz, frameIndex, remainingStagingBytes, canQueueAsync);
            if (leafRes == -3L && tile.level == 2) {
                return tryInstallOrReconcileLod1(
                        arena, diskCache, tile, camCx, camCz, frameIndex,
                        remainingStagingBytes, firstSwapOfFrame, canQueueAsync, EMPTY_LONGS,
                        tile.zoomBoosted || zoomDriven, false, false, liveChunkPredicate);
            }
            return leafRes;
        }

        // tile.state == RESIDENT_SUPER
        if ((tile.needsSuperNodeRefresh || tile.needsTierBCardRefresh || tile.needsStream1Rehydrate)
                && tile.level <= desired) {
            return tryRefreshSuperNodeLeaf(
                    arena, diskCache, tile, camCx, camCz, frameIndex,
                    remainingStagingBytes, firstSwapOfFrame, canQueueAsync, tile.needsSuperNodeRefresh);
        }
        if (tile.level == 2) {
            return tryInstallOrReconcileLod1(
                    arena, diskCache, tile, camCx, camCz, frameIndex,
                    remainingStagingBytes, firstSwapOfFrame, canQueueAsync, tile.residentNodeKeys,
                    tile.zoomBoosted || zoomDriven, false, false, liveChunkPredicate);
        }

        // Atomic super-node split: 4 -> 3 or 3 -> 2. When any child overlaps live LOD 0, keep the parent
        // payload alive until ALL replacement sibling super-nodes AND overlapping LOD 1 regions are warm
        // in RAM, then swap the entire subtree atomically in ONE commitNodeSwap (zero blank frames!).
        int childLevel = tile.level - 1;
        boolean childZoomBoosted = tile.zoomBoosted || zoomDriven;
        if (lod0Overlap) {
            return tryAtomicSplitOverlappingSuperNode(
                    arena, diskCache, tile, camCx, camCz, frameIndex,
                    remainingStagingBytes, firstSwapOfFrame, canQueueAsync,
                    childZoomBoosted, liveChunkPredicate);
        }
        if (!diskCache.hasPyramidPage(childLevel, tile.pageX, tile.pageZ)) {
            return -1L;
        }
        if (!diskCache.isSuperNodePageLoaded(childLevel, tile.pageX, tile.pageZ)) {
            boolean queued = canQueueAsync && (childZoomBoosted
                    ? diskCache.requestAsyncSuperNodePageLoadSpyglass(childLevel, tile.pageX, tile.pageZ)
                    : diskCache.requestAsyncSuperNodePageLoad(childLevel, tile.pageX, tile.pageZ));
            if (queued) {
                return -2L;
            }
            return -1L;
        }
        VclodSuperNodePageCache.CachedSuperNodePage childPage =
                diskCache.getCachedSuperNodePage(childLevel, tile.pageX, tile.pageZ);
        QuadtreeTileNode[] children = new QuadtreeTileNode[4];
        List<SectionUploadPayload> allInstalls = new ArrayList<>(16);
        long[][] childKeys = new long[4][];
        TileState[] childStates = new TileState[4];

        for (int qz = 0; qz < 2; qz++) {
            for (int qx = 0; qx < 2; qx++) {
                int idx = (qz << 1) | qx;
                int ctx = (tile.tx << 1) + qx;
                int ctz = (tile.tz << 1) + qz;
                QuadtreeTileNode childNode = new QuadtreeTileNode(tile.pageX, tile.pageZ, childLevel, ctx, ctz);
                childNode.minWorldY = tile.minWorldY;
                childNode.maxWorldY = tile.maxWorldY;
                childNode.zoomBoosted = childZoomBoosted;
                children[idx] = childNode;
                List<SectionUploadPayload> cPayloads = QuadtreeSectionPayloadBuilder.buildSuperNodePayloads(
                        childPage, childNode, diskCache, camCx, camCz, frameIndex,
                        BackgroundSectionPacker.shouldAllowLod2P3(arena.generalPoolUtilizationPct(), 0L));
                if (cPayloads.isEmpty()) {
                    // Never lock a child into EMPTY when stale on-disk super-nodes are missing a newly
                    // archived pure-RAM LOD 1 region beneath it — keep UNLOADED so Phase B descends to LOD 1!
                    childStates[idx] = hasUnderlyingLod1Data(childLevel, ctx, ctz, diskCache)
                            ? TileState.UNLOADED : TileState.EMPTY;
                    childKeys[idx] = EMPTY_LONGS;
                } else {
                    childStates[idx] = TileState.RESIDENT_SUPER;
                    long[] ks = new long[cPayloads.size()];
                    for (int k = 0; k < cPayloads.size(); k++) {
                        ks[k] = cPayloads.get(k).nodeKey();
                        allInstalls.add(cPayloads.get(k));
                    }
                    childKeys[idx] = ks;
                }
            }
        }

        // Coverage Conservation Invariant: never retire a resident super-node into an empty non-overlapping split.
        if (tile.residentNodeKeys.length > 0 && allInstalls.isEmpty()) {
            return -1L;
        }

        SectionUploadPayload[] installArr = allInstalls.isEmpty()
                ? EMPTY_PAYLOADS : allInstalls.toArray(SectionUploadPayload[]::new);
        long budgetBytes = firstSwapOfFrame ? Math.max(remainingStagingBytes, 8L * 1024L * 1024L) : remainingStagingBytes;
        VmaRegionArena.SwapBudget budget = new VmaRegionArena.SwapBudget(Math.max(64, installArr.length), budgetBytes);
        VmaRegionArena.SwapResult res = arena.commitNodeSwap(frameIndex, tile.residentNodeKeys, installArr, budget);
        if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
            return -1L;
        }
        for (int i = 0; i < 4; i++) {
            children[i].state = childStates[i];
            children[i].residentNodeKeys = childKeys[i];
            children[i].residentSlotCount = childKeys[i].length;
        }
        tile.children = children;
        tile.residentNodeKeys = EMPTY_LONGS;
        tile.residentSlotCount = 0;
        tile.state = TileState.SPLIT;
        tile.zoomBoosted = childZoomBoosted;
        return res.stagingBytesUsed();
    }

    private long tryAtomicSplitOverlappingSuperNode(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            QuadtreeTileNode tile,
            int camCx,
            int camCz,
            long frameIndex,
            long remainingStagingBytes,
            boolean firstSwapOfFrame,
            boolean canQueueAsync,
            boolean childZoomBoosted,
            LiveChunkLoadedPredicate liveChunkPredicate) {
        // Phase 1: Verify every required sibling super-node page AND overlapping LOD 1 region is warm
        // in RAM BEFORE retiring the parent super-node (prevents blank holes on world join!).
        int readyCheck = ensureOverlappingSubtreeReadyInRam(
                diskCache, tile.pageX, tile.pageZ, tile.level, tile.tx, tile.tz, canQueueAsync);
        if (readyCheck < 0) {
            return readyCheck;
        }
        // Phase 2: Build the full replacement child subtree + ALL sibling super-node and LOD 1 payloads.
        List<SectionUploadPayload> allInstalls = new ArrayList<>(128);
        List<Long> staleUnloadedLod0Keys = new ArrayList<>(16);
        QuadtreeTileNode[] builtChildren = buildOverlappingChildrenRecursive(
                arena, diskCache, tile.pageX, tile.pageZ, tile.level, tile.tx, tile.tz,
                tile.minWorldY, tile.maxWorldY, childZoomBoosted,
                camCx, camCz, frameIndex, liveChunkPredicate, allInstalls, staleUnloadedLod0Keys);

        SectionUploadPayload[] installArr = allInstalls.isEmpty()
                ? EMPTY_PAYLOADS : allInstalls.toArray(SectionUploadPayload[]::new);
        long[] retireKeys = mergeKeyLists(tile.residentNodeKeys, staleUnloadedLod0Keys);
        long budgetBytes = firstSwapOfFrame ? Math.max(remainingStagingBytes, 8L * 1024L * 1024L) : remainingStagingBytes;
        VmaRegionArena.SwapBudget budget = new VmaRegionArena.SwapBudget(
                Math.max(512, installArr.length), budgetBytes);
        VmaRegionArena.SwapResult res = arena.commitNodeSwap(frameIndex, retireKeys, installArr, budget);
        if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
            if (res.status() == VmaRegionArena.SwapStatus.FAILED_CAPACITY
                    && tile.residentNodeKeys.length > 0
                    && overlapsLod0(tile)) {
                VmaRegionArena.SwapResult retireOnly = arena.commitNodeSwap(
                        frameIndex, tile.residentNodeKeys, EMPTY_PAYLOADS, VmaRegionArena.SwapBudget.UNLIMITED);
                if (retireOnly.status() == VmaRegionArena.SwapStatus.COMMITTED) {
                    resetOverlapFallbackSubtreeUnloaded(builtChildren);
                    tile.children = builtChildren;
                    tile.residentNodeKeys = EMPTY_LONGS;
                    tile.state = TileState.SPLIT;
                    tile.zoomBoosted = childZoomBoosted;
                    return 0L;
                }
            }
            return -1L;
        }
        tile.children = builtChildren;
        tile.residentNodeKeys = EMPTY_LONGS;
        tile.residentSlotCount = 0;
        tile.state = TileState.SPLIT;
        tile.zoomBoosted = childZoomBoosted;
        recountLod1ChildrenSlots(arena, builtChildren);
        return res.stagingBytesUsed();
    }

    private static void recountLod1ChildrenSlots(VmaRegionArena arena, QuadtreeTileNode[] children) {
        if (children == null) {
            return;
        }
        for (QuadtreeTileNode c : children) {
            if (c == null) {
                continue;
            }
            if (c.state == TileState.RESIDENT_LOD1) {
                c.residentSlotCount = countResidentLod1SlotsInTile(arena, c);
            } else if (c.state == TileState.SPLIT && c.children != null) {
                recountLod1ChildrenSlots(arena, c.children);
            }
        }
    }

    private static void resetOverlapFallbackSubtreeUnloaded(QuadtreeTileNode[] children) {
        if (children == null) {
            return;
        }
        for (QuadtreeTileNode c : children) {
            if (c == null) {
                continue;
            }
            c.residentNodeKeys = EMPTY_LONGS;
            c.residentSlotCount = 0;
            c.needsLod1Reconcile = false;
            c.needsTierBCardRefresh = false;
            c.needsStream1Rehydrate = false;
            c.needsSuperNodeRefresh = false;
            c.coarsenDrainReadyFrame = -1L;
            if (c.state == TileState.SPLIT && c.children != null) {
                resetOverlapFallbackSubtreeUnloaded(c.children);
            } else {
                c.children = null;
                c.state = TileState.UNLOADED;
            }
        }
    }

    private int ensureOverlappingSubtreeReadyInRam(
            VclodRegionDiskCache diskCache,
            int pageX,
            int pageZ,
            int parentLevel,
            int parentTx,
            int parentTz,
            boolean canQueueAsync) {
        int childLevel = parentLevel - 1;
        boolean queuedAny = false;
        boolean missingNonQueueable = false;
        for (int qz = 0; qz < 2; qz++) {
            for (int qx = 0; qx < 2; qx++) {
                int ctx = (parentTx << 1) + qx;
                int ctz = (parentTz << 1) + qz;
                boolean childOverlaps = overlapsLod0(childLevel, ctx, ctz);
                if (!childOverlaps) {
                    if (diskCache.hasPyramidPage(childLevel, pageX, pageZ)
                            && !diskCache.isSuperNodePageLoaded(childLevel, pageX, pageZ)) {
                        if (canQueueAsync && diskCache.requestAsyncSuperNodePageLoadUrgent(childLevel, pageX, pageZ)) {
                            queuedAny = true;
                        } else {
                            missingNonQueueable = true;
                        }
                    }
                } else if (childLevel == 2) {
                    int rx = ctx >> 1;
                    int rz = ctz >> 1;
                    if (diskCache.hasLod1RegionData(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
                        if (canQueueAsync) {
                            diskCache.requestAsyncLod1RegionLoadUrgent(rx, rz);
                            queuedAny = true;
                        } else {
                            missingNonQueueable = true;
                        }
                    }
                } else {
                    int sub = ensureOverlappingSubtreeReadyInRam(
                            diskCache, pageX, pageZ, childLevel, ctx, ctz, canQueueAsync);
                    if (sub == -2) {
                        queuedAny = true;
                    } else if (sub < 0) {
                        missingNonQueueable = true;
                    }
                }
            }
        }
        if (queuedAny) {
            return -2;
        }
        return missingNonQueueable ? -1 : 0;
    }

    private QuadtreeTileNode[] buildOverlappingChildrenRecursive(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            int pageX,
            int pageZ,
            int parentLevel,
            int parentTx,
            int parentTz,
            short minWorldY,
            short maxWorldY,
            boolean childZoomBoosted,
            int camCx,
            int camCz,
            long frameIndex,
            LiveChunkLoadedPredicate liveChunkPredicate,
            List<SectionUploadPayload> allInstalls,
            List<Long> staleUnloadedLod0Keys) {
        int childLevel = parentLevel - 1;
        VclodSuperNodePageCache.CachedSuperNodePage childPage = diskCache.hasPyramidPage(childLevel, pageX, pageZ)
                ? diskCache.getCachedSuperNodePage(childLevel, pageX, pageZ) : null;
        QuadtreeTileNode[] children = new QuadtreeTileNode[4];
        for (int qz = 0; qz < 2; qz++) {
            for (int qx = 0; qx < 2; qx++) {
                int idx = (qz << 1) | qx;
                int ctx = (parentTx << 1) + qx;
                int ctz = (parentTz << 1) + qz;
                QuadtreeTileNode childNode = new QuadtreeTileNode(pageX, pageZ, childLevel, ctx, ctz);
                childNode.minWorldY = minWorldY;
                childNode.maxWorldY = maxWorldY;
                childNode.zoomBoosted = childZoomBoosted;
                children[idx] = childNode;
                boolean childOverlaps = overlapsLod0(childLevel, ctx, ctz);
                if (!childOverlaps) {
                    List<SectionUploadPayload> cPayloads = QuadtreeSectionPayloadBuilder.buildSuperNodePayloads(
                            childPage, childNode, diskCache, camCx, camCz, frameIndex,
                            BackgroundSectionPacker.shouldAllowLod2P3(arena.generalPoolUtilizationPct(), 0L));
                    if (cPayloads.isEmpty()) {
                        childNode.state = hasUnderlyingLod1Data(childLevel, ctx, ctz, diskCache)
                                ? TileState.UNLOADED : TileState.EMPTY;
                        childNode.residentNodeKeys = EMPTY_LONGS;
                    } else {
                        childNode.state = TileState.RESIDENT_SUPER;
                        long[] ks = new long[cPayloads.size()];
                        for (int k = 0; k < cPayloads.size(); k++) {
                            ks[k] = cPayloads.get(k).nodeKey();
                            allInstalls.add(cPayloads.get(k));
                        }
                        childNode.residentNodeKeys = ks;
                        childNode.residentSlotCount = ks.length;
                    }
                } else if (childLevel == 2) {
                    boolean[] usedTierB = {false};
                    payloadBuilder.collectLod1PayloadsForTile(
                            arena, diskCache, childNode, camCx, camCz, frameIndex,
                            false, false, false, liveChunkPredicate, usedTierB, allInstalls, staleUnloadedLod0Keys,
                            currentCamX, currentCamY, currentCamZ,
                            currentLiveRdBlocks, lastRingR1 > 0.0 ? lastRingR1 : 320.0,
                            currentActiveZoom, fine1mEnabled, fine1mVoxelQuadPaused);
                    childNode.usedTierBCardUv = usedTierB[0];
                    childNode.state = TileState.RESIDENT_LOD1;
                    childNode.residentNodeKeys = EMPTY_LONGS;
                } else {
                    childNode.children = buildOverlappingChildrenRecursive(
                            arena, diskCache, pageX, pageZ, childLevel, ctx, ctz,
                            minWorldY, maxWorldY, childZoomBoosted,
                            camCx, camCz, frameIndex, liveChunkPredicate, allInstalls, staleUnloadedLod0Keys);
                    childNode.state = TileState.SPLIT;
                    childNode.residentNodeKeys = EMPTY_LONGS;
                }
            }
        }
        return children;
    }

    private long tryInstallSuperNodeLeaf(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            QuadtreeTileNode tile,
            int camCx,
            int camCz,
            long frameIndex,
            long remainingStagingBytes,
            boolean canQueueAsync) {
        if (!diskCache.isSuperNodePageLoaded(tile.level, tile.pageX, tile.pageZ)) {
            boolean queued = canQueueAsync && ((tile.zoomBoosted && !overlapsLod0(tile))
                    ? diskCache.requestAsyncSuperNodePageLoadSpyglass(tile.level, tile.pageX, tile.pageZ)
                    : diskCache.requestAsyncSuperNodePageLoad(tile.level, tile.pageX, tile.pageZ));
            if (queued) {
                return -2L;
            }
            return -1L;
        }
        VclodSuperNodePageCache.CachedSuperNodePage cachedPage =
                diskCache.getCachedSuperNodePage(tile.level, tile.pageX, tile.pageZ);
        List<SectionUploadPayload> payloads = QuadtreeSectionPayloadBuilder.buildSuperNodePayloads(
                cachedPage, tile, diskCache, camCx, camCz, frameIndex,
                BackgroundSectionPacker.shouldAllowLod2P3(arena.generalPoolUtilizationPct(), 0L));
        if (payloads.isEmpty()) {
            if (hasUnderlyingLod1Data(tile.level, tile.tx, tile.tz, diskCache)) {
                if (tile.level > 2) {
                    subdivideNode(tile, tile.zoomBoosted);
                    return 0L;
                }
                return -3L; // Signal caller to fall back directly to underlying LOD 1 (zero UNLOADED spin).
            }
            tile.state = TileState.EMPTY;
            tile.residentNodeKeys = EMPTY_LONGS;
            tile.residentSlotCount = 0;
            return 0L;
        }
        SectionUploadPayload[] installArr = payloads.toArray(SectionUploadPayload[]::new);
        VmaRegionArena.SwapBudget budget = new VmaRegionArena.SwapBudget(
                Math.max(64, installArr.length), Math.max(remainingStagingBytes, 2L * 1024L * 1024L));
        VmaRegionArena.SwapResult res = arena.commitNodeSwap(frameIndex, EMPTY_LONGS, installArr, budget);
        if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
            return -1L;
        }
        tile.state = TileState.RESIDENT_SUPER;
        tile.residentNodeKeys = extractNodeKeys(installArr);
        tile.residentSlotCount = installArr.length;
        return res.stagingBytesUsed();
    }

    private long tryRefreshSuperNodeLeaf(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            QuadtreeTileNode tile,
            int camCx,
            int camCz,
            long frameIndex,
            long remainingStagingBytes,
            boolean firstSwapOfFrame,
            boolean canQueueAsync,
            boolean replaceExistingNodes) {
        if (!diskCache.isSuperNodePageLoaded(tile.level, tile.pageX, tile.pageZ)) {
            boolean queued = canQueueAsync && ((tile.zoomBoosted && !overlapsLod0(tile))
                    ? diskCache.requestAsyncSuperNodePageLoadSpyglass(tile.level, tile.pageX, tile.pageZ)
                    : diskCache.requestAsyncSuperNodePageLoad(tile.level, tile.pageX, tile.pageZ));
            if (queued) {
                return -2L;
            }
            return -1L;
        }
        VclodSuperNodePageCache.CachedSuperNodePage cachedPage =
                diskCache.getCachedSuperNodePage(tile.level, tile.pageX, tile.pageZ);
        List<SectionUploadPayload> payloads = QuadtreeSectionPayloadBuilder.buildSuperNodePayloads(
                cachedPage, tile, diskCache, camCx, camCz, frameIndex,
                BackgroundSectionPacker.shouldAllowLod2P3(arena.generalPoolUtilizationPct(), 0L));
        if (payloads.isEmpty()) {
            // Coverage Conservation Invariant: never wipe a resident super-node to EMPTY on refresh.
            tile.needsTierBCardRefresh = false;
            tile.needsStream1Rehydrate = false;
            tile.needsSuperNodeRefresh = false;
            return 0L;
        }
        SectionUploadPayload[] installArr = payloads.toArray(SectionUploadPayload[]::new);
        long[] retireKeys = replaceExistingNodes
                ? tile.residentNodeKeys
                : computeRemovedSuperNodeKeys(tile.residentNodeKeys, installArr);
        long budgetBytes = firstSwapOfFrame ? Math.max(remainingStagingBytes, 8L * 1024L * 1024L) : remainingStagingBytes;
        VmaRegionArena.SwapBudget budget = new VmaRegionArena.SwapBudget(Math.max(64, installArr.length), budgetBytes);
        boolean spyglassBorrow = tile.needsStream1Rehydrate && currentActiveZoom != null && currentActiveZoom.isZoomActive();
        VmaRegionArena.SwapResult res = arena.commitNodeSwap(
                frameIndex, retireKeys, installArr, budget, zoomPinnedKeysScratch, zoomPinnedCount, spyglassBorrow);
        if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
            return -1L;
        }
        tile.residentNodeKeys = extractNodeKeys(installArr);
        tile.residentSlotCount = installArr.length;
        tile.needsTierBCardRefresh = false;
        tile.needsStream1Rehydrate = false;
        tile.needsSuperNodeRefresh = false;
        return res.stagingBytesUsed();
    }

    private static long[] computeRemovedSuperNodeKeys(long[] prevKeys, SectionUploadPayload[] nextPayloads) {
        if (prevKeys == null || prevKeys.length == 0) {
            return EMPTY_LONGS;
        }
        int removed = 0;
        for (long pk : prevKeys) {
            boolean kept = false;
            for (SectionUploadPayload p : nextPayloads) {
                if (p.nodeKey() == pk) {
                    kept = true;
                    break;
                }
            }
            if (!kept) {
                removed++;
            }
        }
        if (removed == 0) {
            return EMPTY_LONGS;
        }
        long[] out = new long[removed];
        int w = 0;
        for (long pk : prevKeys) {
            boolean kept = false;
            for (SectionUploadPayload p : nextPayloads) {
                if (p.nodeKey() == pk) {
                    kept = true;
                    break;
                }
            }
            if (!kept) {
                out[w++] = pk;
            }
        }
        return out;
    }

    private long tryInstallOrReconcileLod1(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            QuadtreeTileNode tile,
            int camCx,
            int camCz,
            long frameIndex,
            long remainingStagingBytes,
            boolean firstSwapOfFrame,
            boolean canQueueAsync,
            long[] retireSuperKeys,
            boolean zoomBoosted,
            boolean forceRefreshTierBCards,
            boolean forceRehydrateStream1,
            LiveChunkLoadedPredicate liveChunkPredicate) {
        int rx = tile.tx >> 1;
        int rz = tile.tz >> 1;
        if (!diskCache.hasLod1RegionData(rx, rz)) {
            List<Long> staleAirKeys = null;
            if (overlapsLod0(tile)) {
                staleAirKeys = new ArrayList<>(16);
                QuadtreeSectionPayloadBuilder.collectStaleUnloadedLod0KeysOutsideRd(
                        arena, tile, camCx, camCz, currentLiveRdChunks, liveChunkPredicate, staleAirKeys);
            }
            if (retireSuperKeys.length > 0 || (staleAirKeys != null && !staleAirKeys.isEmpty())) {
                long[] retireOnlyKeys = mergeKeyLists(retireSuperKeys, staleAirKeys);
                if (retireSuperKeys.length > 0 && !overlapsLod0(tile)) {
                    return -1L;
                }
                VmaRegionArena.SwapResult res = arena.commitNodeSwap(
                        frameIndex, retireOnlyKeys, EMPTY_PAYLOADS, VmaRegionArena.SwapBudget.UNLIMITED);
                if (res.status() == VmaRegionArena.SwapStatus.COMMITTED) {
                    tile.residentNodeKeys = EMPTY_LONGS;
                    tile.residentSlotCount = countResidentLod1SlotsInTile(arena, tile);
                    tile.state = QuadtreeSectionPayloadBuilder.hasAnyLiveChunkInBlock4(
                            tile.tx, tile.tz, liveChunkPredicate)
                            ? TileState.RESIDENT_LOD1
                            : TileState.EMPTY;
                    tile.needsLod1Reconcile = false;
                    tile.needsTierBCardRefresh = false;
                    tile.needsStream1Rehydrate = false;
                    tile.zoomBoosted = zoomBoosted;
                    return 0L;
                }
                return -1L;
            }
            tile.residentNodeKeys = EMPTY_LONGS;
            tile.residentSlotCount = 0;
            tile.state = TileState.EMPTY;
            tile.needsLod1Reconcile = false;
            tile.needsTierBCardRefresh = false;
            tile.needsStream1Rehydrate = false;
            return 0L;
        }
        if (!diskCache.isRegionLoadedInRam(rx, rz)) {
            if (canQueueAsync) {
                if (overlapsLod0(tile)) {
                    diskCache.requestAsyncLod1RegionLoadUrgent(rx, rz);
                    return -2L;
                }
                boolean queued = zoomBoosted
                        ? diskCache.requestAsyncLod1RegionLoadSpyglass(rx, rz)
                        : requestNormalLod1Load(diskCache, rx, rz);
                return queued ? -2L : -1L;
            }
            return -1L;
        }
        boolean[] usedTierB = {false};
        List<SectionUploadPayload> lod1Payloads = new ArrayList<>(64);
        boolean isReconcile = tile.state == TileState.RESIDENT_LOD1;
        List<Long> staleUnloadedLod0Keys = ((isReconcile && tile.needsLod1Reconcile) || overlapsLod0(tile))
                ? new ArrayList<>(16) : null;
        payloadBuilder.collectLod1PayloadsForTile(
                arena, diskCache, tile, camCx, camCz, frameIndex,
                isReconcile, forceRefreshTierBCards, forceRehydrateStream1, liveChunkPredicate, usedTierB,
                lod1Payloads, staleUnloadedLod0Keys,
                currentCamX, currentCamY, currentCamZ,
                currentLiveRdBlocks, lastRingR1 > 0.0 ? lastRingR1 : 320.0,
                currentActiveZoom, fine1mEnabled, fine1mVoxelQuadPaused);

        long[] retireArr = mergeKeyLists(retireSuperKeys, staleUnloadedLod0Keys);
        // Coverage Conservation Invariant: never retire a resident LOD 2 super-node into EMPTY when no
        // LOD 1 replacement payloads exist and no live LOD 0 overlaps this tile.
        if (retireSuperKeys.length > 0 && lod1Payloads.isEmpty() && !overlapsLod0(tile)) {
            return -1L;
        }
        // No-op reconcile guard: when a RESIDENT_LOD1 tile has zero installs and zero retires (e.g. a dirty
        // region preserving an un-replaced unloaded LOD 0 slot while LANE_CODEC is in flight), never emit a
        // phantom transition that dirties uSectionOrder or blocks SteadyFrameCoordinator convergence.
        if (isReconcile && retireArr.length == 0 && lod1Payloads.isEmpty()) {
            tile.needsLod1Reconcile = false;
            tile.needsTierBCardRefresh = false;
            tile.needsStream1Rehydrate = false;
            tile.zoomBoosted = zoomBoosted;
            if (forceRehydrateStream1) {
                clearRemainingStrippedFlagsInTile(arena, tile);
            }
            return -1L;
        }

        SectionUploadPayload[] installArr = lod1Payloads.isEmpty()
                ? EMPTY_PAYLOADS : lod1Payloads.toArray(SectionUploadPayload[]::new);
        long budgetBytes = firstSwapOfFrame ? Math.max(remainingStagingBytes, 8L * 1024L * 1024L) : remainingStagingBytes;
        VmaRegionArena.SwapBudget budget = new VmaRegionArena.SwapBudget(
                Math.max(512, installArr.length), budgetBytes);
        boolean spyglassBorrow = forceRehydrateStream1 && currentActiveZoom != null && currentActiveZoom.isZoomActive();
        VmaRegionArena.SwapResult res = arena.commitNodeSwap(
                frameIndex, retireArr, installArr, budget, zoomPinnedKeysScratch, zoomPinnedCount, spyglassBorrow);
        if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
            if (res.status() == VmaRegionArena.SwapStatus.FAILED_CAPACITY
                    && retireSuperKeys.length > 0
                    && overlapsLod0(tile)) {
                VmaRegionArena.SwapResult retireOnly = arena.commitNodeSwap(
                        frameIndex, retireSuperKeys, EMPTY_PAYLOADS, VmaRegionArena.SwapBudget.UNLIMITED);
                if (retireOnly.status() == VmaRegionArena.SwapStatus.COMMITTED) {
                    tile.residentNodeKeys = EMPTY_LONGS;
                    tile.residentSlotCount = 0;
                    tile.state = TileState.UNLOADED;
                    tile.needsLod1Reconcile = false;
                    tile.needsTierBCardRefresh = false;
                    tile.needsStream1Rehydrate = false;
                    tile.needsSuperNodeRefresh = false;
                    tile.zoomBoosted = zoomBoosted;
                    return 0L;
                }
            }
            return -1L;
        }
        tile.residentNodeKeys = EMPTY_LONGS;
        tile.residentSlotCount = countResidentLod1SlotsInTile(arena, tile);
        tile.state = TileState.RESIDENT_LOD1;
        tile.needsLod1Reconcile = false;
        tile.usedTierBCardUv = usedTierB[0];
        tile.needsTierBCardRefresh = false;
        tile.needsStream1Rehydrate = false;
        tile.zoomBoosted = zoomBoosted;
        if (forceRehydrateStream1) {
            clearRemainingStrippedFlagsInTile(arena, tile);
        }
        return res.stagingBytesUsed();
    }

    private static long[] mergeKeyLists(long[] baseKeys, List<Long> extraKeys) {
        if (extraKeys == null || extraKeys.isEmpty()) {
            return baseKeys;
        }
        long[] merged = new long[baseKeys.length + extraKeys.size()];
        System.arraycopy(baseKeys, 0, merged, 0, baseKeys.length);
        for (int i = 0; i < extraKeys.size(); i++) {
            merged[baseKeys.length + i] = extraKeys.get(i);
        }
        return merged;
    }

    private static int countResidentLod1SlotsInTile(VmaRegionArena arena, QuadtreeTileNode tile) {
        int baseCx = tile.tx << 2;
        int baseCz = tile.tz << 2;
        int count = 0;
        int[] primarySlots = arena.activePrimarySlotsArray();
        long[] packedPosLod = arena.activePrimaryPackedPosLodArray();
        int active = arena.activePrimaryCount();
        for (int i = 0; i < active; i++) {
            long nk = arena.nodeKeyAtSlot(primarySlots[i]);
            if (PackedNodeKey.nodeShift(nk) != 0) {
                continue;
            }
            int lod = (int) (packedPosLod[i] & 0x7L);
            if (lod != 1) {
                continue;
            }
            int ox = PackedNodeKey.originSectionX(nk);
            int oz = PackedNodeKey.originSectionZ(nk);
            if (ox >= baseCx && ox < baseCx + 4 && oz >= baseCz && oz < baseCz + 4) {
                count++;
            }
        }
        return count;
    }

    private static boolean requestNormalLod1Load(VclodRegionDiskCache diskCache, int rx, int rz) {
        diskCache.requestAsyncLod1RegionLoad(rx, rz);
        return true;
    }

    QuadtreeTileNode activeRootForTest(int pageX, int pageZ) {
        return rootTileAtPage(pageX, pageZ);
    }

    /** Read-only lookup of the active {@code L4} root tile at {@code (pageX, pageZ)}, or {@code null}. */
    public QuadtreeTileNode rootTileAtPage(int pageX, int pageZ) {
        return activeRoots.get(PyramidPageRecord.packRegionKey(pageX, pageZ));
    }

    /** Read-only iteration over all active {@code L4} root tiles for live inspection tools. */
    public void forEachRootTile(Consumer<QuadtreeTileNode> consumer) {
        for (int i = 0, n = activeRoots.slotCount(); i < n; i++) {
            QuadtreeTileNode root = activeRoots.valueAt(i);
            if (root != null) {
                consumer.accept(root);
            }
        }
    }

    /** Read-only check whether chunk column {@code (cx, cz)} overlaps resident {@code LOD 0}. */
    public boolean overlapsLod0Column(int cx, int cz) {
        return lod0ColsSet.contains(VclodRegionDiskCache.packRegionKey(cx, cz));
    }

    private static void clearRemainingStrippedFlagsInTile(VmaRegionArena arena, QuadtreeTileNode tile) {
        int baseCx = tile.tx << 2;
        int baseCz = tile.tz << 2;
        int[] primarySlots = arena.activePrimarySlotsArray();
        int active = arena.activePrimaryCount();
        for (int i = 0; i < active; i++) {
            int slot = primarySlots[i];
            long nk = arena.nodeKeyAtSlot(slot);
            if (PackedNodeKey.nodeShift(nk) != 0) {
                continue;
            }
            int ox = PackedNodeKey.originSectionX(nk);
            int oz = PackedNodeKey.originSectionZ(nk);
            if (ox >= baseCx && ox < baseCx + 4 && oz >= baseCz && oz < baseCz + 4) {
                arena.clearStream1StrippedFlag(slot);
            }
        }
    }

    private static boolean hasUnderlyingLod1Data(int level, int tx, int tz, VclodRegionDiskCache diskCache) {
        if (level == 2) {
            return diskCache.hasLod1RegionData(tx >> 1, tz >> 1);
        }
        if (level == 3) {
            return diskCache.hasLod1RegionData(tx, tz);
        }
        int baseRx = tx << 1;
        int baseRz = tz << 1;
        return diskCache.hasLod1RegionData(baseRx, baseRz)
                || diskCache.hasLod1RegionData(baseRx + 1, baseRz)
                || diskCache.hasLod1RegionData(baseRx, baseRz + 1)
                || diskCache.hasLod1RegionData(baseRx + 1, baseRz + 1);
    }

    private static void subdivideNode(QuadtreeTileNode tile, boolean zoomBoosted) {
        QuadtreeCutSetSolver.subdivideNode(tile, zoomBoosted);
    }

    private QuadtreeCutSetSolver.HorizonDiskState diskState(VclodRegionDiskCache diskCache) {
        DiskStateView view = diskStateView;
        if (view == null || view.diskCache() != diskCache) {
            view = new DiskStateView(diskCache);
            diskStateView = view;
        }
        return view;
    }

    private static long[] extractNodeKeys(SectionUploadPayload[] payloads) {
        long[] out = new long[payloads.length];
        for (int i = 0; i < payloads.length; i++) {
            out[i] = payloads[i].nodeKey();
        }
        return out;
    }

    private record DiskStateView(VclodRegionDiskCache diskCache) implements QuadtreeCutSetSolver.HorizonDiskState {
        @Override public boolean hasPyramidPage(int lodLevel, int pageX, int pageZ) {
            return diskCache.hasPyramidPage(lodLevel, pageX, pageZ);
        }
        @Override public boolean hasLod1RegionData(int regionX, int regionZ) {
            return diskCache.hasLod1RegionData(regionX, regionZ);
        }
        @Override public boolean hasDirtyRegionInPage(int pageX, int pageZ) {
            return diskCache.hasCoarseningBlockedByDirtyPage(pageX, pageZ);
        }
        @Override public boolean isPageRollupPending(int pageX, int pageZ) {
            return diskCache.isPageRollupPending(pageX, pageZ);
        }
        @Override public boolean isQuadrantRolledUpOnDisk(int regionX, int regionZ) {
            return diskCache.isQuadrantCoarsenableOnDisk(regionX, regionZ);
        }
        @Override public boolean isRegionDirty(int regionX, int regionZ) {
            return diskCache.isRegionDirty(regionX, regionZ);
        }
    }
}
