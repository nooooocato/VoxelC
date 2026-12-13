package dev.voxelc.adapter.world;

import dev.voxelc.core.arena.ArenaRegionBuckets;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import dev.voxelc.core.streaming.FocalZoomConeScheduler;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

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
    public static final double COARSEN_HYSTERESIS_METERS = 32.0;
    /** Extra circular unload margin beyond {@code maxHorizonRadiusChunks} ({@code 3} chunks = {@code 48 m}). */
    public static final int UNLOAD_MARGIN_CHUNKS = 3;
    /** Soft Render-Thread frame budget ({@code 0.50 ms}) once at least one swap committed. */
    private static final long SOFT_TIME_BUDGET_NANOS = 500_000L;
    /** Maximum concurrent cold disk loads queued per frame so {@code LoadDeque} stays responsive. */
    private static final int MAX_ASYNC_LOADS_PER_FRAME = 16;
    private static final long[] EMPTY_LONGS = new long[0];
    private static final SectionUploadPayload[] EMPTY_PAYLOADS = new SectionUploadPayload[0];

    private enum TileState {
        UNLOADED,
        RESIDENT_SUPER,
        RESIDENT_LOD1,
        EMPTY,
        SPLIT
    }

    private static final class TileNode {
        final int pageX;
        final int pageZ;
        final int level; // 4, 3, or 2 (level 2 transitions between RESIDENT_SUPER and RESIDENT_LOD1)
        final int tx;
        final int tz;
        TileState state = TileState.UNLOADED;
        long[] residentNodeKeys = EMPTY_LONGS;
        TileNode[] children;
        boolean needsLod1Reconcile;
        boolean usedTierBCardUv;
        boolean needsTierBCardRefresh;
        boolean needsSuperNodeRefresh;
        boolean zoomBoosted;
        short minWorldY = -64;
        short maxWorldY = 320;

        TileNode(int pageX, int pageZ, int level, int tx, int tz) {
            this.pageX = pageX;
            this.pageZ = pageZ;
            this.level = level;
            this.tx = tx;
            this.tz = tz;
        }

        double minWorldX() { return (double) ((tx << level) << 4); }
        double maxWorldX() { return minWorldX() + (double) (16 << level); }
        double minWorldZ() { return (double) ((tz << level) << 4); }
        double maxWorldZ() { return minWorldZ() + (double) (16 << level); }

        double nearestDistSqMeters(double camX, double camZ) {
            double minX = minWorldX();
            double maxX = maxWorldX();
            double minZ = minWorldZ();
            double maxZ = maxWorldZ();
            double dx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
            double dz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
            return dx * dx + dz * dz;
        }
    }

    private record TileCandidate(TileNode tile, double distSq, boolean urgentLod0Overlap, boolean zoomDriven) {
        TileCandidate(TileNode tile, double distSq, boolean urgentLod0Overlap) {
            this(tile, distSq, urgentLod0Overlap, false);
        }
    }

    /** Zero-allocation primitive open-addressed {@code long} set replacing boxed {@code HashSet<Long>}. */
    private static final class LongCoordSet {
        private static final long EMPTY = Long.MIN_VALUE;
        private long[] keys;
        private int mask;
        private int size;
        private int resizeThreshold;

        LongCoordSet(int initialCapacityPow2) {
            int cap = Math.max(16, Integer.highestOneBit(initialCapacityPow2 - 1) << 1);
            this.keys = new long[cap];
            Arrays.fill(this.keys, EMPTY);
            this.mask = cap - 1;
            this.resizeThreshold = (cap * 3) / 4;
        }

        void clear() {
            if (size > 0) {
                Arrays.fill(keys, EMPTY);
                size = 0;
            }
        }

        void add(long rawKey) {
            long k = rawKey == EMPTY ? EMPTY + 1L : rawKey;
            if (size >= resizeThreshold) {
                rehash(keys.length << 1);
            }
            int idx = mix(k) & mask;
            while (true) {
                long cur = keys[idx];
                if (cur == k) {
                    return;
                }
                if (cur == EMPTY) {
                    keys[idx] = k;
                    size++;
                    return;
                }
                idx = (idx + 1) & mask;
            }
        }

        boolean contains(long rawKey) {
            if (size == 0) {
                return false;
            }
            long k = rawKey == EMPTY ? EMPTY + 1L : rawKey;
            int idx = mix(k) & mask;
            while (true) {
                long cur = keys[idx];
                if (cur == k) {
                    return true;
                }
                if (cur == EMPTY) {
                    return false;
                }
                idx = (idx + 1) & mask;
            }
        }

        private void rehash(int newCap) {
            long[] old = keys;
            keys = new long[newCap];
            Arrays.fill(keys, EMPTY);
            mask = newCap - 1;
            resizeThreshold = (newCap * 3) / 4;
            size = 0;
            for (long k : old) {
                if (k != EMPTY) {
                    int idx = mix(k) & mask;
                    while (keys[idx] != EMPTY) {
                        idx = (idx + 1) & mask;
                    }
                    keys[idx] = k;
                    size++;
                }
            }
        }

        private static int mix(long x) {
            x ^= (x >>> 33);
            x *= 0xff51afd7ed558ccdL;
            x ^= (x >>> 33);
            return (int) x;
        }
    }

    private final Map<Long, TileNode> activeRoots = new HashMap<>();
    private final LongCoordSet lod0Page16Set = new LongCoordSet(64);
    private final LongCoordSet lod0Block8Set = new LongCoordSet(256);
    private final LongCoordSet lod0Block4Set = new LongCoordSet(1024);
    private final List<VclodCodec.RegionEntry> columnScratch = new ArrayList<>(24);
    private final List<TileCandidate> phaseACandidates = new ArrayList<>(128);
    private final List<TileCandidate> phaseBCandidates = new ArrayList<>(256);
    private final List<TileCandidate> phaseCCandidates = new ArrayList<>(128);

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

    /** Clears all quadtree tracking on world unload / dimension switch / arena reset. */
    public void onWorldReset() {
        activeRoots.clear();
        lod0Page16Set.clear();
        lod0Block8Set.clear();
        lod0Block4Set.clear();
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
    }

    /** Marks the owning {@code 4×4} tile for {@code LOD 1} reconciliation when a live chunk unloads. */
    public void onLiveChunkUnloaded(int chunkX, int chunkZ) {
        int px = VclodV5Codec.pageCoordFromChunk(chunkX);
        int pz = VclodV5Codec.pageCoordFromChunk(chunkZ);
        TileNode root = activeRoots.get(VclodRegionDiskCache.packRegionKey(px, pz));
        if (root == null) {
            return;
        }
        TileNode cur = root;
        while (cur.state == TileState.SPLIT && cur.children != null) {
            int childLevel = cur.level - 1;
            int qx = ((chunkX >> childLevel) - (cur.tx << 1)) & 1;
            int qz = ((chunkZ >> childLevel) - (cur.tz << 1)) & 1;
            cur = cur.children[(qz << 1) | qx];
        }
        if (cur.level == 2 && cur.state == TileState.RESIDENT_LOD1) {
            cur.needsLod1Reconcile = true;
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

    /** Returns the total number of currently resident leaf tiles (super-nodes + {@code LOD 1} blocks). */
    public int activeResidentTileCount() {
        int count = 0;
        for (TileNode root : activeRoots.values()) {
            count += countResidentLeaves(root);
        }
        return count;
    }

    private static int countResidentLeaves(TileNode tile) {
        if (tile == null) {
            return 0;
        }
        if (tile.state == TileState.SPLIT && tile.children != null) {
            int sum = 0;
            for (TileNode c : tile.children) {
                sum += countResidentLeaves(c);
            }
            return sum;
        }
        return (tile.state == TileState.RESIDENT_SUPER || tile.state == TileState.RESIDENT_LOD1) ? 1 : 0;
    }

    /** Marks resident {@code LOD 1..2} tiles that expanded Tier-B card UVs for Tier-A re-expansion. */
    public void onTierAMaterialsPromoted() {
        for (TileNode root : activeRoots.values()) {
            markTierBCardTilesRecursive(root);
        }
    }

    private static void markTierBCardTilesRecursive(TileNode tile) {
        if (tile == null) {
            return;
        }
        if (tile.state == TileState.SPLIT && tile.children != null) {
            for (TileNode c : tile.children) {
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
        if (arena == null || diskCache == null || clipmapRingRadiiBlocks == null
                || clipmapRingRadiiBlocks.length < 4 || maxHorizonRadiusChunks <= 0) {
            return 0;
        }
        int clampedMaxLod = Math.clamp(maxActiveLod, 1, 4);
        long startNanos = System.nanoTime();
        int camCx = Math.floorDiv((int) Math.floor(camX), 16);
        int camCz = Math.floorDiv((int) Math.floor(camZ), 16);

        syncKnownPages(diskCache);
        long curSuperEvictVer = arena.superNodeEvictionVersion();
        if (lastObservedSuperNodeEvictionVersion >= 0L && curSuperEvictVer != lastObservedSuperNodeEvictionVersion) {
            reconcileExternalEvictions(arena);
        }
        long curArenaMutVer = arena.mutationVersion();
        if (curArenaMutVer != lastLod0ScanMutationVersion) {
            refreshLod0OccupancySets(arena);
            lastLod0ScanMutationVersion = curArenaMutVer;
        }

        double r1 = Math.max(16.0, clipmapRingRadiiBlocks[1]);
        double r2 = Math.max(r1, clipmapRingRadiiBlocks[2]);
        double r3 = Math.max(r2, clipmapRingRadiiBlocks[3]);
        if (lastRingR1 > 0.0 && (r1 < lastRingR1 - 1.0 || r2 < lastRingR2 - 1.0 || r3 < lastRingR3 - 1.0)) {
            resizeCoarsenActive = true;
        }
        lastRingR1 = r1;
        lastRingR2 = r2;
        lastRingR3 = r3;
        FocalZoomConeScheduler activeZoom =
                (zoomScheduler != null && zoomScheduler.isZoomActive()) ? zoomScheduler : null;
        double maxRadiusM = maxHorizonRadiusChunks * 16.0;
        double maxRadiusSq = maxRadiusM * maxRadiusM;
        double unloadRadiusM = (maxHorizonRadiusChunks + UNLOAD_MARGIN_CHUNKS) * 16.0;
        double unloadRadiusSq = unloadRadiusM * unloadRadiusM;

        int transitions = 0;
        long stagingUsed = 0L;
        int asyncLoadsQueued = 0;

        // Proactively warm the 3x3 LOD 1 region ring around camera so spawn/flight handovers stay zero-hole.
        int camRx = camCx >> VclodRegionDiskCache.REGION_SHIFT;
        int camRz = camCz >> VclodRegionDiskCache.REGION_SHIFT;
        if (camRx != lastPrefetchCamRx || camRz != lastPrefetchCamRz) {
            lastPrefetchCamRx = camRx;
            lastPrefetchCamRz = camRz;
            for (int drz = -1; drz <= 1 && asyncLoadsQueued < MAX_ASYNC_LOADS_PER_FRAME; drz++) {
                for (int drx = -1; drx <= 1 && asyncLoadsQueued < MAX_ASYNC_LOADS_PER_FRAME; drx++) {
                    int rx = camRx + drx;
                    int rz = camRz + drz;
                    if (diskCache.hasRegionData(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
                        diskCache.requestAsyncLod1RegionLoad(rx, rz);
                        asyncLoadsQueued++;
                    }
                }
            }
        }

        // Phase 0: Symmetric 360-degree outer-circle unload (zero view-cone bias!).
        transitions += unloadOutsideCircle(arena, camX, camZ, unloadRadiusSq);

        // Phase C: Radial coarsening (furthest-first) reclaiming slots & VRAM with 32 m hysteresis
        // (and 0 m exact snap-back for zoom-boosted or window-shrink tiles).
        if (maxSwapsPerFrame > 0 && clampedMaxLod >= 2) {
            phaseCCandidates.clear();
            for (TileNode root : activeRoots.values()) {
                collectCoarsenCandidates(root, camX, camZ, r1, r2, r3, clampedMaxLod,
                        liveChunkPredicate, diskCache, activeZoom, phaseCCandidates);
            }
            if (phaseCCandidates.isEmpty()) {
                resizeCoarsenActive = false;
            } else {
                phaseCCandidates.sort(Comparator.comparingDouble(TileCandidate::distSq).reversed());
                for (TileCandidate cand : phaseCCandidates) {
                    if (transitions >= maxSwapsPerFrame || stagingUsed >= maxStagingBytesPerFrame) {
                        break;
                    }
                    if (transitions > 0 && (System.nanoTime() - startNanos) >= SOFT_TIME_BUDGET_NANOS) {
                        break;
                    }
                    long resBytes = tryCoarsenTile(
                            arena, diskCache, cand.tile(), camCx, camCz, frameIndex,
                            Math.max(0L, maxStagingBytesPerFrame - stagingUsed),
                            transitions == 0,
                            asyncLoadsQueued < MAX_ASYNC_LOADS_PER_FRAME, liveChunkPredicate);
                    if (resBytes == -2L) {
                        asyncLoadsQueued++;
                    } else if (resBytes >= 0L) {
                        transitions++;
                        stagingUsed += resBytes;
                    }
                }
            }
        }

        if (arena.isHorizonAdmissionPaused() || maxSwapsPerFrame <= 0) {
            lastObservedSuperNodeEvictionVersion = arena.superNodeEvictionVersion();
            return transitions;
        }

        // Phase A: Coarse-first LOD 4 full-radius skeleton fill (sorted center-outward by Euclidean dist^2).
        phaseACandidates.clear();
        for (long coord : cachedKnownPageCoords) {
            int px = (int) (coord >> 32);
            int pz = (int) coord;
            double distSq = pageNearestDistSqMeters(px, pz, camX, camZ);
            if (distSq > maxRadiusSq) {
                continue;
            }
            TileNode root = activeRoots.get(coord);
            if (root == null) {
                root = new TileNode(px, pz, 4, px, pz);
                activeRoots.put(coord, root);
            }
            if (root.state == TileState.UNLOADED) {
                phaseACandidates.add(new TileCandidate(root, distSq, overlapsLod0(root)));
            }
        }
        boolean anyUnfilledSkeleton = !phaseACandidates.isEmpty();
        boolean installedSkeletonThisFrame = false;
        if (anyUnfilledSkeleton) {
            phaseACandidates.sort(Comparator.comparingDouble(TileCandidate::distSq));
            for (TileCandidate cand : phaseACandidates) {
                if (transitions >= maxSwapsPerFrame || stagingUsed >= maxStagingBytesPerFrame) {
                    break;
                }
                if (transitions > 0 && (System.nanoTime() - startNanos) >= SOFT_TIME_BUDGET_NANOS) {
                    break;
                }
                TileNode root = cand.tile();
                if (cand.urgentLod0Overlap() || clampedMaxLod < 4
                        || !diskCache.hasPyramidPage(4, root.pageX, root.pageZ)) {
                    subdivideNode(root, false);
                    continue;
                }
                long resBytes = tryInstallSuperNodeLeaf(
                        arena, diskCache, root, camCx, camCz, frameIndex,
                        Math.max(0L, maxStagingBytesPerFrame - stagingUsed),
                        asyncLoadsQueued < MAX_ASYNC_LOADS_PER_FRAME);
                if (resBytes == -2L) {
                    asyncLoadsQueued++;
                } else if (resBytes >= 0L) {
                    transitions++;
                    stagingUsed += resBytes;
                    installedSkeletonThisFrame = true;
                }
            }
        }

        // Phase B: Concentric center-outward refinement (4 -> 3 -> 2 -> 1), plus Spyglass zoom cone.
        boolean restrictToLiveLod0Only = installedSkeletonThisFrame || hasAnyUncoveredNonOverlappingRoot();
        boolean zoomBudgetAvailable = activeZoom != null
                && countZoomBoostedResidentSlots() < FocalZoomConeScheduler.MAX_EXTRA_ZOOM_SLOTS;

        phaseBCandidates.clear();
        for (TileNode root : activeRoots.values()) {
            collectRefineCandidates(root, camX, camZ, r1, r2, r3, clampedMaxLod,
                    diskCache, restrictToLiveLod0Only, zoomBudgetAvailable ? activeZoom : null, phaseBCandidates);
        }
        if (!phaseBCandidates.isEmpty()) {
            phaseBCandidates.sort((a, b) -> {
                if (a.urgentLod0Overlap() != b.urgentLod0Overlap()) {
                    return a.urgentLod0Overlap() ? -1 : 1;
                }
                if (a.zoomDriven() != b.zoomDriven()) {
                    return a.zoomDriven() ? -1 : 1;
                }
                int cmpDist = Double.compare(a.distSq(), b.distSq());
                if (cmpDist != 0) {
                    return cmpDist;
                }
                return Integer.compare(b.tile().level, a.tile().level);
            });
            for (TileCandidate cand : phaseBCandidates) {
                if (transitions >= maxSwapsPerFrame || stagingUsed >= maxStagingBytesPerFrame) {
                    break;
                }
                if (transitions > 0 && (System.nanoTime() - startNanos) >= SOFT_TIME_BUDGET_NANOS) {
                    break;
                }
                long resBytes = tryRefineTile(
                        arena, diskCache, cand.tile(), camX, camZ, camCx, camCz, r1, r2, r3, clampedMaxLod,
                        zoomBudgetAvailable ? activeZoom : null,
                        liveChunkPredicate,
                        frameIndex, Math.max(0L, maxStagingBytesPerFrame - stagingUsed),
                        transitions == 0, asyncLoadsQueued < MAX_ASYNC_LOADS_PER_FRAME);
                if (resBytes == -2L) {
                    asyncLoadsQueued++;
                } else if (resBytes >= 0L) {
                    transitions++;
                    stagingUsed += resBytes;
                }
            }
        }
        lastPendingNearTileCount = countPendingNearTiles(camX, camZ, r1 * r1, clampedMaxLod, diskCache);
        nearPendingWork = lastPendingNearTileCount > 0 || hasAnyUncoveredNonOverlappingRoot();
        lastObservedSuperNodeEvictionVersion = arena.superNodeEvictionVersion();
        return transitions;
    }

    private int countPendingNearTiles(
            double camX, double camZ, double r1Sq, int maxActiveLod, VclodRegionDiskCache diskCache) {
        int pending = 0;
        for (TileNode root : activeRoots.values()) {
            if (root.nearestDistSqMeters(camX, camZ) <= r1Sq) {
                pending += countPendingNearSubtree(root, camX, camZ, r1Sq, maxActiveLod, diskCache);
            }
        }
        return pending;
    }

    private int countPendingNearSubtree(
            TileNode tile, double camX, double camZ, double r1Sq, int maxActiveLod, VclodRegionDiskCache diskCache) {
        if (tile == null || tile.state == TileState.EMPTY) {
            return 0;
        }
        if (tile.nearestDistSqMeters(camX, camZ) > r1Sq) {
            return 0;
        }
        if (tile.state == TileState.SPLIT && tile.children != null) {
            int sum = 0;
            for (TileNode c : tile.children) {
                sum += countPendingNearSubtree(c, camX, camZ, r1Sq, maxActiveLod, diskCache);
            }
            return sum;
        }
        if (tile.state == TileState.UNLOADED) {
            return 1;
        }
        if (tile.state == TileState.RESIDENT_LOD1) {
            return (tile.needsLod1Reconcile || tile.needsTierBCardRefresh) ? 1 : 0;
        }
        // RESIDENT_SUPER inside R_1: pending if finer LOD 1 or super-node data is available
        if (tile.level > 1 && maxActiveLod >= 1) {
            if (tile.level == 2) {
                return diskCache.hasRegionData(tile.tx >> 1, tile.tz >> 1) ? 1 : 0;
            }
            if (diskCache.hasPyramidPage(tile.level - 1, tile.pageX, tile.pageZ)
                    || (tile.level == 3 && diskCache.hasRegionData(tile.tx, tile.tz))) {
                return 1;
            }
        }
        return (tile.needsSuperNodeRefresh || (tile.needsTierBCardRefresh && tile.level <= 2)) ? 1 : 0;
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
    }

    private void markPageTilesForDataRefresh(long pageCoord) {
        TileNode root = activeRoots.get(pageCoord);
        if (root != null) {
            markSubtreeForDataRefresh(root);
        }
    }

    private static void markSubtreeForDataRefresh(TileNode tile) {
        if (tile == null) {
            return;
        }
        if (tile.state == TileState.SPLIT && tile.children != null) {
            for (TileNode c : tile.children) {
                markSubtreeForDataRefresh(c);
            }
            return;
        }
        if (tile.state == TileState.EMPTY) {
            tile.state = TileState.UNLOADED;
            tile.needsLod1Reconcile = false;
            tile.needsSuperNodeRefresh = false;
        } else if (tile.state == TileState.RESIDENT_LOD1) {
            tile.needsLod1Reconcile = true;
        } else if (tile.state == TileState.RESIDENT_SUPER) {
            tile.needsSuperNodeRefresh = true;
        }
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
        TileNode root = activeRoots.get(VclodRegionDiskCache.packRegionKey(tx4 >> 2, tz4 >> 2));
        if (root == null) {
            return;
        }
        int chunkX = tx4 << 2;
        int chunkZ = tz4 << 2;
        TileNode cur = root;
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

    private boolean hasAnyUncoveredNonOverlappingRoot() {
        for (TileNode root : activeRoots.values()) {
            if (root.state == TileState.UNLOADED && !overlapsLod0(root)) {
                return true;
            }
        }
        return false;
    }

    private void refreshLod0OccupancySets(VmaRegionArena arena) {
        lod0Page16Set.clear();
        lod0Block8Set.clear();
        lod0Block4Set.clear();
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
                    int sz = VmaRegionArena.unpackPackedZ(packed);
                    lod0Block4Set.add(VclodRegionDiskCache.packRegionKey(sx >> 2, sz >> 2));
                    lod0Block8Set.add(VclodRegionDiskCache.packRegionKey(sx >> 3, sz >> 3));
                    lod0Page16Set.add(VclodRegionDiskCache.packRegionKey(sx >> 4, sz >> 4));
                }
            }
        }
    }

    private boolean overlapsLod0(TileNode tile) {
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
        Iterator<Map.Entry<Long, TileNode>> it = activeRoots.entrySet().iterator();
        while (it.hasNext()) {
            TileNode root = it.next().getValue();
            if (root.nearestDistSqMeters(camX, camZ) > unloadRadiusSq) {
                evictSubtree(arena, root);
                it.remove();
                evictedRoots++;
            }
        }
        return evictedRoots;
    }

    private void evictSubtree(VmaRegionArena arena, TileNode tile) {
        if (tile.state == TileState.RESIDENT_SUPER) {
            for (long nk : tile.residentNodeKeys) {
                arena.evictNode(nk);
            }
            tile.residentNodeKeys = EMPTY_LONGS;
        } else if (tile.state == TileState.RESIDENT_LOD1) {
            evictNonLod0InBlock4(arena, tile.tx, tile.tz);
        } else if (tile.state == TileState.SPLIT && tile.children != null) {
            for (TileNode child : tile.children) {
                if (child != null) {
                    evictSubtree(arena, child);
                }
            }
            tile.children = null;
        }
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
        for (TileNode root : activeRoots.values()) {
            reconcileSubtreeLiveness(arena, root);
        }
    }

    private static void reconcileSubtreeLiveness(VmaRegionArena arena, TileNode tile) {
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
                tile.state = TileState.UNLOADED;
                tile.zoomBoosted = false;
            }
        } else if (tile.state == TileState.SPLIT && tile.children != null) {
            for (TileNode c : tile.children) {
                if (c != null) {
                    reconcileSubtreeLiveness(arena, c);
                }
            }
        }
    }

    private int countZoomBoostedResidentSlots() {
        int total = 0;
        for (TileNode root : activeRoots.values()) {
            total += countZoomBoostedSubtree(root);
        }
        return total;
    }

    private static int countZoomBoostedSubtree(TileNode tile) {
        if (tile.state == TileState.RESIDENT_SUPER) {
            return tile.zoomBoosted ? tile.residentNodeKeys.length : 0;
        }
        if (tile.state == TileState.RESIDENT_LOD1) {
            return tile.zoomBoosted ? 16 : 0;
        }
        if (tile.state == TileState.SPLIT && tile.children != null) {
            int sum = 0;
            for (TileNode c : tile.children) {
                if (c != null) {
                    sum += countZoomBoostedSubtree(c);
                }
            }
            return sum;
        }
        return 0;
    }

    private static int computeZoomDesired(
            FocalZoomConeScheduler activeZoom, TileNode tile, int maxActiveLod) {
        if (activeZoom == null) {
            return maxActiveLod;
        }
        int z = activeZoom.desiredZoomLodForTile(
                tile.minWorldX(), tile.minWorldZ(), tile.maxWorldX(), tile.maxWorldZ(),
                tile.minWorldY, tile.maxWorldY, tile.level);
        return Math.min(z, maxActiveLod);
    }

    private void collectCoarsenCandidates(
            TileNode tile,
            double camX,
            double camZ,
            double r1,
            double r2,
            double r3,
            int maxActiveLod,
            LiveChunkLoadedPredicate liveChunkPredicate,
            VclodRegionDiskCache diskCache,
            FocalZoomConeScheduler activeZoom,
            List<TileCandidate> out) {
        if (tile.state == TileState.RESIDENT_LOD1) {
            int zoomDesired = computeZoomDesired(activeZoom, tile, maxActiveLod);
            if (zoomDesired <= 1) {
                return;
            }
            double hyst = (resizeCoarsenActive || tile.zoomBoosted) ? 0.0 : COARSEN_HYSTERESIS_METERS;
            double thresh = r1 + hyst;
            double distSq = tile.nearestDistSqMeters(camX, camZ);
            if (distSq > thresh * thresh
                    && maxActiveLod >= 2
                    && !overlapsLod0(tile)
                    && !hasAnyLiveChunkInBlock4(tile.tx, tile.tz, liveChunkPredicate)
                    && diskCache.hasPyramidPage(2, tile.pageX, tile.pageZ)) {
                out.add(new TileCandidate(tile, distSq, false));
            }
            return;
        }
        if (tile.state != TileState.SPLIT || tile.children == null) {
            return;
        }
        boolean allChildrenMergeableLeaves = true;
        for (TileNode c : tile.children) {
            if (c == null || c.state == TileState.SPLIT || c.state == TileState.RESIDENT_LOD1) {
                allChildrenMergeableLeaves = false;
                break;
            }
        }
        int zoomDesired = computeZoomDesired(activeZoom, tile, maxActiveLod);
        if (allChildrenMergeableLeaves && tile.level <= maxActiveLod && zoomDesired >= tile.level
                && !overlapsLod0(tile)
                && diskCache.hasPyramidPage(tile.level, tile.pageX, tile.pageZ)) {
            double baseR = tile.level == 4 ? r3 : r2;
            double hyst = (resizeCoarsenActive || tile.zoomBoosted) ? 0.0 : COARSEN_HYSTERESIS_METERS;
            double thresh = baseR + hyst;
            double distSq = tile.nearestDistSqMeters(camX, camZ);
            if (distSq > thresh * thresh) {
                out.add(new TileCandidate(tile, distSq, false));
                return;
            }
        }
        for (TileNode c : tile.children) {
            if (c != null) {
                collectCoarsenCandidates(c, camX, camZ, r1, r2, r3, maxActiveLod,
                        liveChunkPredicate, diskCache, activeZoom, out);
            }
        }
    }

    private long tryCoarsenTile(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            TileNode tile,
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
        List<VclodV5Codec.PageNodeEntry> pageEntries =
                diskCache.getSuperNodePageEntries(tile.level, tile.pageX, tile.pageZ);
        List<SectionUploadPayload> parentPayloads = buildSuperNodePayloads(
                pageEntries, tile, diskCache, camCx, camCz, frameIndex);

        long[] retireKeys;
        if (tile.state == TileState.RESIDENT_LOD1) {
            if (overlapsLod0(tile) || hasAnyLiveChunkInBlock4(tile.tx, tile.tz, liveChunkPredicate)) {
                return -1L;
            }
            retireKeys = collectNonLod0KeysInBlock4(arena, tile.tx, tile.tz);
            if (retireKeys == null) {
                return -1L; // Live LOD 0 found during scan -> abort coarsen cleanly!
            }
        } else {
            retireKeys = collectDirectChildResidentKeys(tile);
        }

        SectionUploadPayload[] installArr = parentPayloads.isEmpty()
                ? EMPTY_PAYLOADS : parentPayloads.toArray(SectionUploadPayload[]::new);
        long budgetBytes = firstSwapOfFrame ? Math.max(remainingStagingBytes, 8L * 1024L * 1024L) : remainingStagingBytes;
        VmaRegionArena.SwapBudget budget = new VmaRegionArena.SwapBudget(
                Math.max(64, installArr.length), budgetBytes);
        VmaRegionArena.SwapResult res = arena.commitNodeSwap(frameIndex, retireKeys, installArr, budget);
        if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
            return -1L;
        }
        tile.children = null;
        tile.needsLod1Reconcile = false;
        tile.needsSuperNodeRefresh = false;
        tile.zoomBoosted = false;
        if (installArr.length > 0) {
            tile.state = TileState.RESIDENT_SUPER;
            tile.residentNodeKeys = extractNodeKeys(installArr);
        } else {
            tile.state = TileState.EMPTY;
            tile.residentNodeKeys = EMPTY_LONGS;
        }
        return res.stagingBytesUsed();
    }

    private void collectRefineCandidates(
            TileNode tile,
            double camX,
            double camZ,
            double r1,
            double r2,
            double r3,
            int maxActiveLod,
            VclodRegionDiskCache diskCache,
            boolean restrictToLiveLod0Only,
            FocalZoomConeScheduler activeZoom,
            List<TileCandidate> out) {
        if (tile.state == TileState.EMPTY) {
            return;
        }
        if (tile.state == TileState.SPLIT && tile.children != null) {
            for (TileNode child : tile.children) {
                if (child != null) {
                    collectRefineCandidates(child, camX, camZ, r1, r2, r3, maxActiveLod,
                            diskCache, restrictToLiveLod0Only, activeZoom, out);
                }
            }
            return;
        }
        double distSq = tile.nearestDistSqMeters(camX, camZ);
        boolean lod0Overlap = overlapsLod0(tile);
        if (restrictToLiveLod0Only && !lod0Overlap) {
            return;
        }
        if (tile.state == TileState.UNLOADED) {
            if (tile.level < 4 || lod0Overlap) {
                out.add(new TileCandidate(tile, distSq, lod0Overlap));
            }
            return;
        }
        if (tile.state == TileState.RESIDENT_LOD1) {
            if (tile.needsLod1Reconcile || tile.needsTierBCardRefresh) {
                out.add(new TileCandidate(tile, distSq, lod0Overlap));
            }
            return;
        }
        // tile.state == RESIDENT_SUPER
        int radialDesired = desiredRefineLevel(distSq, r1, r2, r3, maxActiveLod, lod0Overlap);
        int zoomDesired = computeZoomDesired(activeZoom, tile, maxActiveLod);
        int desired = Math.min(radialDesired, zoomDesired);
        boolean zoomDriven = zoomDesired < radialDesired && tile.level <= radialDesired;
        if (tile.level > desired) {
            if (tile.level == 2) {
                int rx = tile.tx >> 1;
                int rz = tile.tz >> 1;
                if (diskCache.hasRegionData(rx, rz)) {
                    out.add(new TileCandidate(tile, distSq, lod0Overlap, zoomDriven));
                }
            } else if (diskCache.hasPyramidPage(tile.level - 1, tile.pageX, tile.pageZ)
                    || (tile.level == 3 && diskCache.hasRegionData(tile.tx, tile.tz))) {
                out.add(new TileCandidate(tile, distSq, lod0Overlap, zoomDriven));
            }
        } else if ((tile.needsSuperNodeRefresh || (tile.needsTierBCardRefresh && tile.level <= 2))
                && diskCache.hasPyramidPage(tile.level, tile.pageX, tile.pageZ)) {
            out.add(new TileCandidate(tile, distSq, lod0Overlap));
        }
    }

    private long tryRefineTile(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            TileNode tile,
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
        int radialDesired = desiredRefineLevel(distSq, r1, r2, r3, maxActiveLod, lod0Overlap);
        int zoomDesired = computeZoomDesired(activeZoom, tile, maxActiveLod);
        int desired = Math.min(radialDesired, zoomDesired);
        boolean zoomDriven = zoomDesired < radialDesired && tile.level <= radialDesired;

        if (tile.state == TileState.RESIDENT_LOD1 && (tile.needsLod1Reconcile || tile.needsTierBCardRefresh)) {
            return tryInstallOrReconcileLod1(
                    arena, diskCache, tile, camCx, camCz, frameIndex,
                    remainingStagingBytes, firstSwapOfFrame, canQueueAsync, EMPTY_LONGS,
                    tile.zoomBoosted, tile.needsTierBCardRefresh, liveChunkPredicate);
        }

        if (tile.state == TileState.UNLOADED) {
            if (tile.level > 2 && (lod0Overlap || tile.level > desired || tile.level > maxActiveLod
                    || !diskCache.hasPyramidPage(tile.level, tile.pageX, tile.pageZ))) {
                subdivideNode(tile, tile.zoomBoosted || zoomDriven);
                return 0L;
            }
            if (tile.level == 2) {
                boolean hasLod1Disk = diskCache.hasRegionData(tile.tx >> 1, tile.tz >> 1);
                boolean hasLod2Disk = diskCache.hasPyramidPage(2, tile.pageX, tile.pageZ);
                if (lod0Overlap || !hasLod2Disk || ((desired <= 1 || maxActiveLod <= 1) && hasLod1Disk)) {
                    return tryInstallOrReconcileLod1(
                            arena, diskCache, tile, camCx, camCz, frameIndex,
                            remainingStagingBytes, firstSwapOfFrame, canQueueAsync, EMPTY_LONGS,
                            tile.zoomBoosted || zoomDriven, false, liveChunkPredicate);
                }
            }
            return tryInstallSuperNodeLeaf(
                    arena, diskCache, tile, camCx, camCz, frameIndex, remainingStagingBytes, canQueueAsync);
        }

        // tile.state == RESIDENT_SUPER
        if ((tile.needsSuperNodeRefresh || tile.needsTierBCardRefresh) && tile.level <= desired) {
            return tryRefreshSuperNodeLeaf(
                    arena, diskCache, tile, camCx, camCz, frameIndex,
                    remainingStagingBytes, firstSwapOfFrame, canQueueAsync, tile.needsSuperNodeRefresh);
        }
        if (tile.level == 2) {
            return tryInstallOrReconcileLod1(
                    arena, diskCache, tile, camCx, camCz, frameIndex,
                    remainingStagingBytes, firstSwapOfFrame, canQueueAsync, tile.residentNodeKeys,
                    tile.zoomBoosted || zoomDriven, false, liveChunkPredicate);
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
            if (canQueueAsync && diskCache.requestAsyncSuperNodePageLoad(childLevel, tile.pageX, tile.pageZ)) {
                return -2L;
            }
            return -1L;
        }
        List<VclodV5Codec.PageNodeEntry> childPageEntries =
                diskCache.getSuperNodePageEntries(childLevel, tile.pageX, tile.pageZ);
        TileNode[] children = new TileNode[4];
        List<SectionUploadPayload> allInstalls = new ArrayList<>(16);
        long[][] childKeys = new long[4][];
        TileState[] childStates = new TileState[4];

        for (int qz = 0; qz < 2; qz++) {
            for (int qx = 0; qx < 2; qx++) {
                int idx = (qz << 1) | qx;
                int ctx = (tile.tx << 1) + qx;
                int ctz = (tile.tz << 1) + qz;
                TileNode childNode = new TileNode(tile.pageX, tile.pageZ, childLevel, ctx, ctz);
                childNode.minWorldY = tile.minWorldY;
                childNode.maxWorldY = tile.maxWorldY;
                childNode.zoomBoosted = childZoomBoosted;
                children[idx] = childNode;
                List<SectionUploadPayload> cPayloads = buildSuperNodePayloads(
                        childPageEntries, childNode, diskCache, camCx, camCz, frameIndex);
                if (cPayloads.isEmpty()) {
                    childStates[idx] = TileState.EMPTY;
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
        }
        tile.children = children;
        tile.residentNodeKeys = EMPTY_LONGS;
        tile.state = TileState.SPLIT;
        tile.zoomBoosted = childZoomBoosted;
        return res.stagingBytesUsed();
    }

    private long tryAtomicSplitOverlappingSuperNode(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            TileNode tile,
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
        TileNode[] builtChildren = buildOverlappingChildrenRecursive(
                arena, diskCache, tile.pageX, tile.pageZ, tile.level, tile.tx, tile.tz,
                tile.minWorldY, tile.maxWorldY, childZoomBoosted,
                camCx, camCz, frameIndex, liveChunkPredicate, allInstalls);

        SectionUploadPayload[] installArr = allInstalls.isEmpty()
                ? EMPTY_PAYLOADS : allInstalls.toArray(SectionUploadPayload[]::new);
        long budgetBytes = firstSwapOfFrame ? Math.max(remainingStagingBytes, 8L * 1024L * 1024L) : remainingStagingBytes;
        VmaRegionArena.SwapBudget budget = new VmaRegionArena.SwapBudget(
                Math.max(512, installArr.length), budgetBytes);
        VmaRegionArena.SwapResult res = arena.commitNodeSwap(frameIndex, tile.residentNodeKeys, installArr, budget);
        if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
            return -1L;
        }
        tile.children = builtChildren;
        tile.residentNodeKeys = EMPTY_LONGS;
        tile.state = TileState.SPLIT;
        tile.zoomBoosted = childZoomBoosted;
        return res.stagingBytesUsed();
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
                        if (canQueueAsync && diskCache.requestAsyncSuperNodePageLoad(childLevel, pageX, pageZ)) {
                            queuedAny = true;
                        } else {
                            missingNonQueueable = true;
                        }
                    }
                } else if (childLevel == 2) {
                    int rx = ctx >> 1;
                    int rz = ctz >> 1;
                    if (diskCache.hasRegionData(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
                        if (canQueueAsync) {
                            diskCache.requestAsyncLod1RegionLoad(rx, rz);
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

    private TileNode[] buildOverlappingChildrenRecursive(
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
            List<SectionUploadPayload> allInstalls) {
        int childLevel = parentLevel - 1;
        List<VclodV5Codec.PageNodeEntry> childPageEntries = diskCache.hasPyramidPage(childLevel, pageX, pageZ)
                ? diskCache.getSuperNodePageEntries(childLevel, pageX, pageZ) : null;
        TileNode[] children = new TileNode[4];
        for (int qz = 0; qz < 2; qz++) {
            for (int qx = 0; qx < 2; qx++) {
                int idx = (qz << 1) | qx;
                int ctx = (parentTx << 1) + qx;
                int ctz = (parentTz << 1) + qz;
                TileNode childNode = new TileNode(pageX, pageZ, childLevel, ctx, ctz);
                childNode.minWorldY = minWorldY;
                childNode.maxWorldY = maxWorldY;
                childNode.zoomBoosted = childZoomBoosted;
                children[idx] = childNode;
                boolean childOverlaps = overlapsLod0(childLevel, ctx, ctz);
                if (!childOverlaps) {
                    List<SectionUploadPayload> cPayloads = buildSuperNodePayloads(
                            childPageEntries, childNode, diskCache, camCx, camCz, frameIndex);
                    if (cPayloads.isEmpty()) {
                        childNode.state = TileState.EMPTY;
                        childNode.residentNodeKeys = EMPTY_LONGS;
                    } else {
                        childNode.state = TileState.RESIDENT_SUPER;
                        long[] ks = new long[cPayloads.size()];
                        for (int k = 0; k < cPayloads.size(); k++) {
                            ks[k] = cPayloads.get(k).nodeKey();
                            allInstalls.add(cPayloads.get(k));
                        }
                        childNode.residentNodeKeys = ks;
                    }
                } else if (childLevel == 2) {
                    boolean[] usedTierB = {false};
                    collectLod1PayloadsForTile(
                            arena, diskCache, childNode, camCx, camCz, frameIndex,
                            false, false, liveChunkPredicate, usedTierB, allInstalls, null);
                    childNode.usedTierBCardUv = usedTierB[0];
                    childNode.state = TileState.RESIDENT_LOD1;
                    childNode.residentNodeKeys = EMPTY_LONGS;
                } else {
                    childNode.children = buildOverlappingChildrenRecursive(
                            arena, diskCache, pageX, pageZ, childLevel, ctx, ctz,
                            minWorldY, maxWorldY, childZoomBoosted,
                            camCx, camCz, frameIndex, liveChunkPredicate, allInstalls);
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
            TileNode tile,
            int camCx,
            int camCz,
            long frameIndex,
            long remainingStagingBytes,
            boolean canQueueAsync) {
        if (!diskCache.isSuperNodePageLoaded(tile.level, tile.pageX, tile.pageZ)) {
            if (canQueueAsync && diskCache.requestAsyncSuperNodePageLoad(tile.level, tile.pageX, tile.pageZ)) {
                return -2L;
            }
            return -1L;
        }
        List<VclodV5Codec.PageNodeEntry> pageEntries =
                diskCache.getSuperNodePageEntries(tile.level, tile.pageX, tile.pageZ);
        List<SectionUploadPayload> payloads = buildSuperNodePayloads(
                pageEntries, tile, diskCache, camCx, camCz, frameIndex);
        if (payloads.isEmpty()) {
            tile.state = TileState.EMPTY;
            tile.residentNodeKeys = EMPTY_LONGS;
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
        return res.stagingBytesUsed();
    }

    private long tryRefreshSuperNodeLeaf(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            TileNode tile,
            int camCx,
            int camCz,
            long frameIndex,
            long remainingStagingBytes,
            boolean firstSwapOfFrame,
            boolean canQueueAsync,
            boolean replaceExistingNodes) {
        if (!diskCache.isSuperNodePageLoaded(tile.level, tile.pageX, tile.pageZ)) {
            if (canQueueAsync && diskCache.requestAsyncSuperNodePageLoad(tile.level, tile.pageX, tile.pageZ)) {
                return -2L;
            }
            return -1L;
        }
        List<VclodV5Codec.PageNodeEntry> pageEntries =
                diskCache.getSuperNodePageEntries(tile.level, tile.pageX, tile.pageZ);
        List<SectionUploadPayload> payloads = buildSuperNodePayloads(
                pageEntries, tile, diskCache, camCx, camCz, frameIndex);
        long[] retireKeys = replaceExistingNodes ? tile.residentNodeKeys : EMPTY_LONGS;
        if (payloads.isEmpty()) {
            if (replaceExistingNodes && retireKeys.length > 0) {
                VmaRegionArena.SwapResult res = arena.commitNodeSwap(
                        frameIndex, retireKeys, EMPTY_PAYLOADS, VmaRegionArena.SwapBudget.UNLIMITED);
                if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
                    return -1L;
                }
                tile.residentNodeKeys = EMPTY_LONGS;
                tile.state = TileState.EMPTY;
            }
            tile.needsTierBCardRefresh = false;
            tile.needsSuperNodeRefresh = false;
            return 0L;
        }
        SectionUploadPayload[] installArr = payloads.toArray(SectionUploadPayload[]::new);
        long budgetBytes = firstSwapOfFrame ? Math.max(remainingStagingBytes, 8L * 1024L * 1024L) : remainingStagingBytes;
        VmaRegionArena.SwapBudget budget = new VmaRegionArena.SwapBudget(Math.max(64, installArr.length), budgetBytes);
        VmaRegionArena.SwapResult res = arena.commitNodeSwap(frameIndex, retireKeys, installArr, budget);
        if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
            return -1L;
        }
        tile.residentNodeKeys = extractNodeKeys(installArr);
        tile.needsTierBCardRefresh = false;
        tile.needsSuperNodeRefresh = false;
        return res.stagingBytesUsed();
    }

    private long tryInstallOrReconcileLod1(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            TileNode tile,
            int camCx,
            int camCz,
            long frameIndex,
            long remainingStagingBytes,
            boolean firstSwapOfFrame,
            boolean canQueueAsync,
            long[] retireSuperKeys,
            boolean zoomBoosted,
            boolean forceRefreshTierBCards,
            LiveChunkLoadedPredicate liveChunkPredicate) {
        int rx = tile.tx >> 1;
        int rz = tile.tz >> 1;
        if (!diskCache.hasRegionData(rx, rz)) {
            if (retireSuperKeys.length > 0) {
                if (!overlapsLod0(tile)) {
                    return -1L;
                }
                VmaRegionArena.SwapResult res = arena.commitNodeSwap(
                        frameIndex, retireSuperKeys, EMPTY_PAYLOADS, VmaRegionArena.SwapBudget.UNLIMITED);
                if (res.status() == VmaRegionArena.SwapStatus.COMMITTED) {
                    tile.residentNodeKeys = EMPTY_LONGS;
                    tile.state = TileState.RESIDENT_LOD1;
                    tile.needsLod1Reconcile = false;
                    tile.needsTierBCardRefresh = false;
                    tile.zoomBoosted = zoomBoosted;
                    return 0L;
                }
                return -1L;
            }
            tile.state = TileState.EMPTY;
            tile.needsLod1Reconcile = false;
            tile.needsTierBCardRefresh = false;
            return 0L;
        }
        if (!diskCache.isRegionLoadedInRam(rx, rz)) {
            if (canQueueAsync) {
                diskCache.requestAsyncLod1RegionLoad(rx, rz);
                return -2L;
            }
            return -1L;
        }
        boolean[] usedTierB = {false};
        List<SectionUploadPayload> lod1Payloads = new ArrayList<>(64);
        boolean isReconcile = tile.state == TileState.RESIDENT_LOD1;
        List<Long> staleUnloadedLod0Keys = (isReconcile && tile.needsLod1Reconcile) ? new ArrayList<>(16) : null;
        collectLod1PayloadsForTile(
                arena, diskCache, tile, camCx, camCz, frameIndex,
                isReconcile, forceRefreshTierBCards, liveChunkPredicate, usedTierB,
                lod1Payloads, staleUnloadedLod0Keys);

        long[] retireArr = retireSuperKeys;
        if (staleUnloadedLod0Keys != null && !staleUnloadedLod0Keys.isEmpty()) {
            retireArr = new long[retireSuperKeys.length + staleUnloadedLod0Keys.size()];
            System.arraycopy(retireSuperKeys, 0, retireArr, 0, retireSuperKeys.length);
            for (int i = 0; i < staleUnloadedLod0Keys.size(); i++) {
                retireArr[retireSuperKeys.length + i] = staleUnloadedLod0Keys.get(i);
            }
        }
        SectionUploadPayload[] installArr = lod1Payloads.isEmpty()
                ? EMPTY_PAYLOADS : lod1Payloads.toArray(SectionUploadPayload[]::new);
        long budgetBytes = firstSwapOfFrame ? Math.max(remainingStagingBytes, 8L * 1024L * 1024L) : remainingStagingBytes;
        VmaRegionArena.SwapBudget budget = new VmaRegionArena.SwapBudget(
                Math.max(512, installArr.length), budgetBytes);
        VmaRegionArena.SwapResult res = arena.commitNodeSwap(frameIndex, retireArr, installArr, budget);
        if (res.status() != VmaRegionArena.SwapStatus.COMMITTED) {
            return -1L;
        }
        tile.residentNodeKeys = EMPTY_LONGS;
        tile.state = TileState.RESIDENT_LOD1;
        tile.needsLod1Reconcile = false;
        tile.usedTierBCardUv = usedTierB[0];
        tile.needsTierBCardRefresh = false;
        tile.zoomBoosted = zoomBoosted;
        return res.stagingBytesUsed();
    }

    private void collectLod1PayloadsForTile(
            VmaRegionArena arena,
            VclodRegionDiskCache diskCache,
            TileNode tile,
            int camCx,
            int camCz,
            long frameIndex,
            boolean isReconcile,
            boolean forceRefreshTierBCards,
            LiveChunkLoadedPredicate liveChunkPredicate,
            boolean[] usedTierB,
            List<SectionUploadPayload> outPayloads,
            List<Long> outStaleUnloadedLod0Keys) {
        dev.voxelc.core.lod.MacroVoxelDownsampler.MaterialUvLookup uvLookup =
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
                        if (!downgradeUnloadedLod0 && !refreshTierB) {
                            continue;
                        }
                    }
                    BackgroundSectionPacker.PackedSectionPayload packed =
                            BackgroundSectionPacker.packVclodEntry(entry, uvLookup);
                    if (packed.voxelQuadCount() <= 0 && packed.generalQuadCount() <= 0) {
                        continue;
                    }
                    outPayloads.add(toUploadPayload(
                            cx, sy, cz, 0, 1, packed, camCx, camCz, frameIndex));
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

    private static dev.voxelc.core.lod.MacroVoxelDownsampler.MaterialUvLookup trackingUvLookup(
            dev.voxelc.core.lod.MacroVoxelDownsampler.MaterialUvLookup raw, boolean[] usedTierBFlag) {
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

    private static List<SectionUploadPayload> buildSuperNodePayloads(
            List<VclodV5Codec.PageNodeEntry> pageEntries,
            TileNode tile,
            VclodRegionDiskCache diskCache,
            int camCx,
            int camCz,
            long frameIndex) {
        if (pageEntries == null || pageEntries.isEmpty()) {
            tile.usedTierBCardUv = false;
            return List.of();
        }
        boolean[] usedTierB = {false};
        dev.voxelc.core.lod.MacroVoxelDownsampler.MaterialUvLookup uvLookup =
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

    private static SectionUploadPayload toUploadPayload(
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

    private static void subdivideNode(TileNode tile, boolean zoomBoosted) {
        int childLevel = tile.level - 1;
        TileNode[] kids = new TileNode[4];
        for (int qz = 0; qz < 2; qz++) {
            for (int qx = 0; qx < 2; qx++) {
                TileNode c = new TileNode(
                        tile.pageX, tile.pageZ, childLevel, (tile.tx << 1) + qx, (tile.tz << 1) + qz);
                c.minWorldY = tile.minWorldY;
                c.maxWorldY = tile.maxWorldY;
                c.zoomBoosted = zoomBoosted;
                kids[(qz << 1) | qx] = c;
            }
        }
        tile.children = kids;
        tile.residentNodeKeys = EMPTY_LONGS;
        tile.state = TileState.SPLIT;
        tile.zoomBoosted = zoomBoosted;
    }

    private static int desiredRefineLevel(
            double distSq, double r1, double r2, double r3, int maxActiveLod, boolean lod0Overlap) {
        if (lod0Overlap) {
            return 1;
        }
        if (distSq <= r1 * r1) {
            return 1;
        }
        if (distSq <= r2 * r2) {
            return Math.min(2, maxActiveLod);
        }
        if (distSq <= r3 * r3) {
            return Math.min(3, maxActiveLod);
        }
        return maxActiveLod;
    }

    private static boolean hasAnyLiveChunkInBlock4(
            int tx4, int tz4, LiveChunkLoadedPredicate predicate) {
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

    private static long[] collectNonLod0KeysInBlock4(VmaRegionArena arena, int tx4, int tz4) {
        int minY = arena.minResidentY();
        int maxY = arena.maxResidentY();
        if (maxY < minY) {
            return EMPTY_LONGS;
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

    private static long[] collectDirectChildResidentKeys(TileNode tile) {
        if (tile.children == null) {
            return EMPTY_LONGS;
        }
        int total = 0;
        for (TileNode c : tile.children) {
            if (c != null && c.state == TileState.RESIDENT_SUPER) {
                total += c.residentNodeKeys.length;
            }
        }
        if (total == 0) {
            return EMPTY_LONGS;
        }
        long[] out = new long[total];
        int w = 0;
        for (TileNode c : tile.children) {
            if (c != null && c.state == TileState.RESIDENT_SUPER && c.residentNodeKeys.length > 0) {
                System.arraycopy(c.residentNodeKeys, 0, out, w, c.residentNodeKeys.length);
                w += c.residentNodeKeys.length;
            }
        }
        return out;
    }

    private static long[] extractNodeKeys(SectionUploadPayload[] payloads) {
        long[] out = new long[payloads.length];
        for (int i = 0; i < payloads.length; i++) {
            out[i] = payloads[i].nodeKey();
        }
        return out;
    }

    private static double pageNearestDistSqMeters(int px, int pz, double camX, double camZ) {
        double minX = (double) (px << 8);
        double maxX = minX + 256.0;
        double minZ = (double) (pz << 8);
        double maxZ = minZ + 256.0;
        double dx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
        double dz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
        return dx * dx + dz * dz;
    }
}
