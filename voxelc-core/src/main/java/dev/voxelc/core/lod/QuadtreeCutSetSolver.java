package dev.voxelc.core.lod;

import java.util.Comparator;
import java.util.List;

/**
 * Pure-Java quadtree cut-set refinement, coarsening, hysteresis, and subtree accounting solver
 * decoupled from Vulkan/Fabric runtime state.
 */
public final class QuadtreeCutSetSolver {

    public static final double COARSEN_HYSTERESIS_METERS = 32.0;

    /** Read-only view of persistent pyramid disk/RAM state for cut-set decisions. */
    public interface HorizonDiskState {
        boolean hasPyramidPage(int lodLevel, int pageX, int pageZ);
        boolean hasLod1RegionData(int regionX, int regionZ);
        boolean hasDirtyRegionInPage(int pageX, int pageZ);
        boolean isPageRollupPending(int pageX, int pageZ);
        boolean isQuadrantRolledUpOnDisk(int regionX, int regionZ);
        boolean isRegionDirty(int regionX, int regionZ);
    }

    /** Predicate checking whether a tile at {@code (level, tx, tz)} overlaps live LOD 0 residency. */
    @FunctionalInterface
    public interface TileOverlapPredicate {
        boolean overlapsLod0(int level, int tx, int tz);
    }

    /** Predicate checking whether any live MC chunk occupies the 4x4 chunk block {@code (tx4, tz4)}. */
    @FunctionalInterface
    public interface LiveChunkColumnPredicate {
        boolean hasAnyLiveChunkInBlock4(int tx4, int tz4);
    }

    /** Oracle returning desired zoomed LOD level for a tile's world-space bounding box. */
    @FunctionalInterface
    public interface ZoomLodOracle {
        int desiredZoomLodForTile(
                double minX, double minZ, double maxX, double maxZ, int minY, int maxY, int currentLevel);
    }

    private QuadtreeCutSetSolver() {
    }

    public static int computeZoomDesired(ZoomLodOracle activeZoom, QuadtreeTileNode tile, int maxActiveLod) {
        if (activeZoom == null) {
            return maxActiveLod;
        }
        int z = activeZoom.desiredZoomLodForTile(
                tile.minWorldX(), tile.minWorldZ(), tile.maxWorldX(), tile.maxWorldZ(),
                tile.minWorldY, tile.maxWorldY, tile.level);
        return Math.min(z, maxActiveLod);
    }

    public static void collectUrgentLod0OverlapCandidates(
            QuadtreeTileNode tile,
            double camX,
            double camZ,
            TileOverlapPredicate overlapPredicate,
            List<QuadtreeTileNode.TileCandidate> out) {
        if (tile == null || tile.state == QuadtreeTileNode.TileState.EMPTY) {
            return;
        }
        if (tile.state == QuadtreeTileNode.TileState.SPLIT && tile.children != null) {
            for (QuadtreeTileNode child : tile.children) {
                if (child != null && overlapPredicate.overlapsLod0(child.level, child.tx, child.tz)) {
                    collectUrgentLod0OverlapCandidates(child, camX, camZ, overlapPredicate, out);
                }
            }
            return;
        }
        if (!overlapPredicate.overlapsLod0(tile.level, tile.tx, tile.tz)) {
            return;
        }
        if (tile.state == QuadtreeTileNode.TileState.RESIDENT_SUPER
                || tile.state == QuadtreeTileNode.TileState.UNLOADED) {
            out.add(new QuadtreeTileNode.TileCandidate(tile, tile.nearestDistSqMeters(camX, camZ), true));
        }
    }

    public static void collectCoarsenCandidates(
            QuadtreeTileNode tile,
            double camX,
            double camZ,
            double r1,
            double r2,
            double r3,
            int maxActiveLod,
            boolean resizeCoarsenActive,
            LiveChunkColumnPredicate liveChunkPredicate,
            HorizonDiskState diskState,
            ZoomLodOracle activeZoom,
            TileOverlapPredicate overlapPredicate,
            List<QuadtreeTileNode.TileCandidate> out) {
        if (tile.state == QuadtreeTileNode.TileState.COARSEN_DRAINING) {
            out.add(new QuadtreeTileNode.TileCandidate(tile, tile.centerDistSqMeters(camX, camZ), false));
            return;
        }
        if (tile.state == QuadtreeTileNode.TileState.RESIDENT_LOD1) {
            int zoomDesired = computeZoomDesired(activeZoom, tile, maxActiveLod);
            if (zoomDesired <= 1) {
                return;
            }
            double hyst = (resizeCoarsenActive || tile.zoomBoosted)
                    ? 0.0
                    : Math.min(COARSEN_HYSTERESIS_METERS, 12.0);
            double thresh = r1 + hyst;
            // Measure 64m tile center against R1 + 12m so all 4x4 interior 16m sections stay within
            // LodIntegrityAuditor's R1 + 48m bound (12 + 24*sqrt(2) = 45.94m < 48m).
            double distSq = tile.centerDistSqMeters(camX, camZ);
            if (distSq > thresh * thresh
                    && maxActiveLod >= 2
                    && !overlapPredicate.overlapsLod0(tile.level, tile.tx, tile.tz)
                    && !liveChunkPredicate.hasAnyLiveChunkInBlock4(tile.tx, tile.tz)
                    && diskState.isQuadrantRolledUpOnDisk(tile.tx >> 1, tile.tz >> 1)
                    && diskState.hasPyramidPage(2, tile.pageX, tile.pageZ)) {
                out.add(new QuadtreeTileNode.TileCandidate(tile, distSq, false));
            }
            return;
        }
        if (tile.state != QuadtreeTileNode.TileState.SPLIT || tile.children == null) {
            return;
        }
        boolean allChildrenMergeableLeaves = true;
        for (QuadtreeTileNode c : tile.children) {
            if (c == null || c.state == QuadtreeTileNode.TileState.SPLIT
                    || c.state == QuadtreeTileNode.TileState.RESIDENT_LOD1
                    || c.state == QuadtreeTileNode.TileState.UNLOADED) {
                allChildrenMergeableLeaves = false;
                break;
            }
        }
        int zoomDesired = computeZoomDesired(activeZoom, tile, maxActiveLod);
        if (allChildrenMergeableLeaves && tile.level <= maxActiveLod && zoomDesired >= tile.level
                && !overlapPredicate.overlapsLod0(tile.level, tile.tx, tile.tz)
                && !diskState.hasDirtyRegionInPage(tile.pageX, tile.pageZ)
                && !diskState.isPageRollupPending(tile.pageX, tile.pageZ)
                && hasAllResidentChildQuadrantsRolledUp(tile, diskState)
                && diskState.hasPyramidPage(tile.level, tile.pageX, tile.pageZ)) {
            double baseR = tile.level == 4 ? r3 : r2;
            double hyst = (resizeCoarsenActive || tile.zoomBoosted)
                    ? 0.0
                    : (tile.level <= 3 ? Math.min(COARSEN_HYSTERESIS_METERS, 12.0) : COARSEN_HYSTERESIS_METERS);
            double thresh = baseR + hyst;
            double distSq = tile.level <= 3
                    ? tile.centerDistSqMeters(camX, camZ)
                    : tile.nearestDistSqMeters(camX, camZ);
            if (distSq > thresh * thresh) {
                out.add(new QuadtreeTileNode.TileCandidate(tile, distSq, false));
                return;
            }
        }
        for (QuadtreeTileNode c : tile.children) {
            if (c != null) {
                collectCoarsenCandidates(c, camX, camZ, r1, r2, r3, maxActiveLod, resizeCoarsenActive,
                        liveChunkPredicate, diskState, activeZoom, overlapPredicate, out);
            }
        }
    }

    public static void sortCoarsenCandidates(List<QuadtreeTileNode.TileCandidate> candidates) {
        candidates.sort(Comparator.comparingDouble(QuadtreeTileNode.TileCandidate::distSq).reversed());
    }

    public static void collectRefineCandidates(
            QuadtreeTileNode tile,
            double camX,
            double camZ,
            double r1,
            double r2,
            double r3,
            int maxActiveLod,
            HorizonDiskState diskState,
            boolean restrictToLiveLod0Only,
            ZoomLodOracle activeZoom,
            TileOverlapPredicate overlapPredicate,
            List<QuadtreeTileNode.TileCandidate> out) {
        if (tile.state == QuadtreeTileNode.TileState.EMPTY
                || tile.state == QuadtreeTileNode.TileState.COARSEN_DRAINING) {
            return;
        }
        if (tile.state == QuadtreeTileNode.TileState.SPLIT && tile.children != null) {
            for (QuadtreeTileNode child : tile.children) {
                if (child != null) {
                    collectRefineCandidates(child, camX, camZ, r1, r2, r3, maxActiveLod,
                            diskState, restrictToLiveLod0Only, activeZoom, overlapPredicate, out);
                }
            }
            return;
        }
        double distSq = tile.nearestDistSqMeters(camX, camZ);
        boolean lod0Overlap = overlapPredicate.overlapsLod0(tile.level, tile.tx, tile.tz);
        if (restrictToLiveLod0Only && !lod0Overlap && !tile.needsLod1Reconcile) {
            return;
        }
        if (tile.state == QuadtreeTileNode.TileState.UNLOADED) {
            if (tile.level < 4 || lod0Overlap) {
                out.add(new QuadtreeTileNode.TileCandidate(tile, distSq, lod0Overlap));
            }
            return;
        }
        if (tile.state == QuadtreeTileNode.TileState.RESIDENT_LOD1) {
            if (tile.needsLod1Reconcile || tile.needsTierBCardRefresh || tile.needsStream1Rehydrate) {
                out.add(new QuadtreeTileNode.TileCandidate(tile, distSq, lod0Overlap));
            }
            return;
        }
        // tile.state == RESIDENT_SUPER
        double transitionDistSq = tile.level <= 3 ? tile.centerDistSqMeters(camX, camZ) : distSq;
        int radialDesired = QuadtreeTileNode.desiredRefineLevel(transitionDistSq, r1, r2, r3, maxActiveLod, lod0Overlap);
        int zoomDesired = computeZoomDesired(activeZoom, tile, maxActiveLod);
        int desired = Math.min(radialDesired, zoomDesired);
        boolean zoomDriven = zoomDesired < radialDesired && tile.level <= radialDesired;
        if (tile.level > desired) {
            if (tile.level == 2) {
                int rx = tile.tx >> 1;
                int rz = tile.tz >> 1;
                if (diskState.hasLod1RegionData(rx, rz)) {
                    out.add(new QuadtreeTileNode.TileCandidate(tile, distSq, lod0Overlap, zoomDriven));
                }
            } else if (diskState.hasPyramidPage(tile.level - 1, tile.pageX, tile.pageZ)
                    || (tile.level == 3 && diskState.hasLod1RegionData(tile.tx, tile.tz))) {
                out.add(new QuadtreeTileNode.TileCandidate(tile, distSq, lod0Overlap, zoomDriven));
            }
        } else if ((tile.needsSuperNodeRefresh
                || ((tile.needsTierBCardRefresh || tile.needsStream1Rehydrate) && tile.level <= 2))
                && diskState.hasPyramidPage(tile.level, tile.pageX, tile.pageZ)) {
            out.add(new QuadtreeTileNode.TileCandidate(tile, distSq, lod0Overlap));
        }
    }

    public static void sortRefineCandidates(List<QuadtreeTileNode.TileCandidate> candidates) {
        candidates.sort((a, b) -> {
            if (a.urgentLod0Overlap() != b.urgentLod0Overlap()) {
                return a.urgentLod0Overlap() ? -1 : 1;
            }
            if (a.tile().needsLod1Reconcile != b.tile().needsLod1Reconcile) {
                return a.tile().needsLod1Reconcile ? -1 : 1;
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
    }

    public static boolean hasAllResidentChildQuadrantsRolledUp(
            QuadtreeTileNode tile, HorizonDiskState diskState) {
        if (tile.level == 2) {
            return diskState.isQuadrantRolledUpOnDisk(tile.tx >> 1, tile.tz >> 1);
        }
        if (tile.level == 3) {
            return diskState.isQuadrantRolledUpOnDisk(tile.tx, tile.tz);
        }
        if (tile.level == 4 && tile.children != null) {
            for (QuadtreeTileNode c : tile.children) {
                if (c != null && c.state == QuadtreeTileNode.TileState.RESIDENT_SUPER
                        && c.residentNodeKeys.length > 0
                        && !diskState.isQuadrantRolledUpOnDisk(c.tx, c.tz)) {
                    return false;
                }
            }
        }
        return true;
    }

    public static int countPendingNearSubtree(
            QuadtreeTileNode tile,
            double camX,
            double camZ,
            double r1Sq,
            int maxActiveLod,
            HorizonDiskState diskState,
            TileOverlapPredicate overlapPredicate) {
        if (tile == null || tile.state == QuadtreeTileNode.TileState.EMPTY) {
            return 0;
        }
        if (tile.nearestDistSqMeters(camX, camZ) > r1Sq
                && !(tile.level == 2 && tile.centerDistSqMeters(camX, camZ) <= r1Sq)
                && !overlapPredicate.overlapsLod0(tile.level, tile.tx, tile.tz)) {
            return 0;
        }
        if (tile.state == QuadtreeTileNode.TileState.SPLIT && tile.children != null) {
            int sum = 0;
            for (QuadtreeTileNode c : tile.children) {
                sum += countPendingNearSubtree(
                        c, camX, camZ, r1Sq, maxActiveLod, diskState, overlapPredicate);
            }
            return sum;
        }
        if (tile.state == QuadtreeTileNode.TileState.UNLOADED) {
            return 1;
        }
        if (tile.state == QuadtreeTileNode.TileState.RESIDENT_LOD1) {
            return (tile.needsLod1Reconcile || tile.needsTierBCardRefresh) ? 1 : 0;
        }
        if (tile.level > 1 && maxActiveLod >= 1) {
            if (tile.level == 2) {
                if (tile.centerDistSqMeters(camX, camZ) > r1Sq
                        && !overlapPredicate.overlapsLod0(tile.level, tile.tx, tile.tz)) {
                    return 0;
                }
                return diskState.hasLod1RegionData(tile.tx >> 1, tile.tz >> 1) ? 1 : 0;
            }
            if (diskState.hasPyramidPage(tile.level - 1, tile.pageX, tile.pageZ)
                    || (tile.level == 3 && diskState.hasLod1RegionData(tile.tx, tile.tz))) {
                return 1;
            }
        }
        return (tile.needsSuperNodeRefresh || (tile.needsTierBCardRefresh && tile.level <= 2)) ? 1 : 0;
    }

    public static int countOverdueLod1Subtree(
            QuadtreeTileNode tile,
            double camX,
            double camZ,
            double r1,
            int maxActiveLod,
            boolean resizeCoarsenActive,
            LiveChunkColumnPredicate liveChunkPredicate,
            HorizonDiskState diskState,
            ZoomLodOracle activeZoom,
            TileOverlapPredicate overlapPredicate) {
        if (tile == null || tile.state == QuadtreeTileNode.TileState.EMPTY
                || tile.state == QuadtreeTileNode.TileState.UNLOADED) {
            return 0;
        }
        if (tile.state == QuadtreeTileNode.TileState.SPLIT && tile.children != null) {
            int sum = 0;
            for (QuadtreeTileNode c : tile.children) {
                sum += countOverdueLod1Subtree(
                        c, camX, camZ, r1, maxActiveLod, resizeCoarsenActive,
                        liveChunkPredicate, diskState, activeZoom, overlapPredicate);
            }
            return sum;
        }
        if (tile.state != QuadtreeTileNode.TileState.RESIDENT_LOD1) {
            return 0;
        }
        if (computeZoomDesired(activeZoom, tile, maxActiveLod) <= 1
                || overlapPredicate.overlapsLod0(tile.level, tile.tx, tile.tz)
                || liveChunkPredicate.hasAnyLiveChunkInBlock4(tile.tx, tile.tz)) {
            return 0;
        }
        double hyst = (resizeCoarsenActive || tile.zoomBoosted)
                ? 0.0
                : Math.min(COARSEN_HYSTERESIS_METERS, 12.0);
        double thresh = r1 + hyst;
        if (tile.centerDistSqMeters(camX, camZ) <= thresh * thresh) {
            return 0;
        }
        if (diskState.isQuadrantRolledUpOnDisk(tile.tx >> 1, tile.tz >> 1)
                && diskState.hasPyramidPage(2, tile.pageX, tile.pageZ)) {
            return 1;
        }
        if (diskState.isPageRollupPending(tile.pageX, tile.pageZ)
                || diskState.isRegionDirty(tile.tx >> 1, tile.tz >> 1)) {
            return 1;
        }
        return 0;
    }

    public static int countZoomBoostedSubtree(QuadtreeTileNode tile) {
        if (tile.state == QuadtreeTileNode.TileState.RESIDENT_SUPER) {
            return tile.zoomBoosted ? tile.residentNodeKeys.length : 0;
        }
        if (tile.state == QuadtreeTileNode.TileState.RESIDENT_LOD1) {
            return tile.zoomBoosted ? Math.max(1, tile.residentSlotCount) : 0;
        }
        if (tile.state == QuadtreeTileNode.TileState.SPLIT && tile.children != null) {
            int sum = 0;
            for (QuadtreeTileNode c : tile.children) {
                if (c != null) {
                    sum += countZoomBoostedSubtree(c);
                }
            }
            return sum;
        }
        return 0;
    }

    public static void markSubtreeForDataRefresh(QuadtreeTileNode tile) {
        if (tile == null) {
            return;
        }
        if (tile.state == QuadtreeTileNode.TileState.SPLIT && tile.children != null) {
            for (QuadtreeTileNode c : tile.children) {
                markSubtreeForDataRefresh(c);
            }
            return;
        }
        if (tile.state == QuadtreeTileNode.TileState.EMPTY) {
            tile.state = QuadtreeTileNode.TileState.UNLOADED;
            tile.needsLod1Reconcile = false;
            tile.needsStream1Rehydrate = false;
            tile.needsSuperNodeRefresh = false;
        } else if (tile.state == QuadtreeTileNode.TileState.RESIDENT_LOD1) {
            tile.needsLod1Reconcile = true;
        } else if (tile.state == QuadtreeTileNode.TileState.RESIDENT_SUPER) {
            tile.needsSuperNodeRefresh = true;
        }
    }

    public static void subdivideNode(QuadtreeTileNode tile, boolean zoomBoosted) {
        tile.subdivide(zoomBoosted);
    }
}
