package dev.voxelc.core.lod;

/**
 * Quadtree tile node, residency state, scheduling candidate, and pure geometric helpers used by
 * {@link QuadtreeCutSetSolver} and the adapter-side quadtree streamer.
 */
public final class QuadtreeTileNode {

    public static final long[] EMPTY_LONGS = new long[0];

    public enum TileState {
        UNLOADED,
        RESIDENT_SUPER,
        RESIDENT_LOD1,
        COARSEN_DRAINING,
        EMPTY,
        SPLIT
    }

    public record TileCandidate(QuadtreeTileNode tile, double distSq, boolean urgentLod0Overlap, boolean zoomDriven) {
        public TileCandidate(QuadtreeTileNode tile, double distSq, boolean urgentLod0Overlap) {
            this(tile, distSq, urgentLod0Overlap, false);
        }
    }

    public final int pageX;
    public final int pageZ;
    public final int level; // 4, 3, or 2 (level 2 transitions between RESIDENT_SUPER and RESIDENT_LOD1)
    public final int tx;
    public final int tz;
    public TileState state = TileState.UNLOADED;
    public long[] residentNodeKeys = EMPTY_LONGS;
    public int residentSlotCount;
    public QuadtreeTileNode[] children;
    public boolean needsLod1Reconcile;
    public boolean usedTierBCardUv;
    public boolean needsTierBCardRefresh;
    public boolean needsStream1Rehydrate;
    public boolean needsSuperNodeRefresh;
    public boolean zoomBoosted;
    public long coarsenDrainReadyFrame = -1L;
    public short minWorldY = -64;
    public short maxWorldY = 320;

    public QuadtreeTileNode(int pageX, int pageZ, int level, int tx, int tz) {
        this.pageX = pageX;
        this.pageZ = pageZ;
        this.level = level;
        this.tx = tx;
        this.tz = tz;
    }

    public double minWorldX() { return (double) ((tx << level) << 4); }
    public double maxWorldX() { return minWorldX() + (double) (16 << level); }
    public double minWorldZ() { return (double) ((tz << level) << 4); }
    public double maxWorldZ() { return minWorldZ() + (double) (16 << level); }
    public double centerWorldX() { return minWorldX() + (double) (8 << level); }
    public double centerWorldZ() { return minWorldZ() + (double) (8 << level); }

    public double nearestDistSqMeters(double camX, double camZ) {
        double minX = minWorldX();
        double maxX = maxWorldX();
        double minZ = minWorldZ();
        double maxZ = maxWorldZ();
        double dx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
        double dz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
        return dx * dx + dz * dz;
    }

    public double centerDistSqMeters(double camX, double camZ) {
        double dx = centerWorldX() - camX;
        double dz = centerWorldZ() - camZ;
        return dx * dx + dz * dz;
    }

    public void subdivide(boolean zoomBoostedFlag) {
        int childLevel = level - 1;
        QuadtreeTileNode[] kids = new QuadtreeTileNode[4];
        for (int qz = 0; qz < 2; qz++) {
            for (int qx = 0; qx < 2; qx++) {
                QuadtreeTileNode c = new QuadtreeTileNode(
                        pageX, pageZ, childLevel, (tx << 1) + qx, (tz << 1) + qz);
                c.minWorldY = minWorldY;
                c.maxWorldY = maxWorldY;
                c.zoomBoosted = zoomBoostedFlag;
                kids[(qz << 1) | qx] = c;
            }
        }
        this.children = kids;
        this.residentNodeKeys = EMPTY_LONGS;
        this.residentSlotCount = 0;
        this.state = TileState.SPLIT;
        this.zoomBoosted = zoomBoostedFlag;
    }

    public static int desiredRefineLevel(
            double distSq, double r1, double r2, double r3, int maxActiveLod, boolean lod0Overlap) {
        if (lod0Overlap || distSq <= r1 * r1) {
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

    public static long[] collectDirectChildResidentKeys(QuadtreeTileNode tile) {
        if (tile.children == null) {
            return EMPTY_LONGS;
        }
        int total = 0;
        for (QuadtreeTileNode c : tile.children) {
            if (c != null && c.state == TileState.RESIDENT_SUPER) {
                total += c.residentNodeKeys.length;
            }
        }
        if (total == 0) {
            return EMPTY_LONGS;
        }
        long[] out = new long[total];
        int w = 0;
        for (QuadtreeTileNode c : tile.children) {
            if (c != null && c.state == TileState.RESIDENT_SUPER && c.residentNodeKeys.length > 0) {
                System.arraycopy(c.residentNodeKeys, 0, out, w, c.residentNodeKeys.length);
                w += c.residentNodeKeys.length;
            }
        }
        return out;
    }

    public static double pageNearestDistSqMeters(int px, int pz, double camX, double camZ) {
        double minX = (double) (px << 8);
        double maxX = minX + 256.0;
        double minZ = (double) (pz << 8);
        double maxZ = minZ + 256.0;
        double dx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
        double dz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
        return dx * dx + dz * dz;
    }
}
