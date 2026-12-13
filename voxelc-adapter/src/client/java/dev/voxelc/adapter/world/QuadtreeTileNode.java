package dev.voxelc.adapter.world;

import dev.voxelc.core.arena.SectionUploadPayload;

/**
 * Quadtree tile node, residency state, scheduling candidate, and pure geometric helpers used by
 * {@link RadialHorizonQuadtreeStreamer}.
 */
final class QuadtreeTileNode {

    static final long[] EMPTY_LONGS = new long[0];

    enum TileState {
        UNLOADED,
        RESIDENT_SUPER,
        RESIDENT_LOD1,
        EMPTY,
        SPLIT
    }

    record TileCandidate(QuadtreeTileNode tile, double distSq, boolean urgentLod0Overlap, boolean zoomDriven) {
        TileCandidate(QuadtreeTileNode tile, double distSq, boolean urgentLod0Overlap) {
            this(tile, distSq, urgentLod0Overlap, false);
        }
    }

    final int pageX;
    final int pageZ;
    final int level; // 4, 3, or 2 (level 2 transitions between RESIDENT_SUPER and RESIDENT_LOD1)
    final int tx;
    final int tz;
    TileState state = TileState.UNLOADED;
    long[] residentNodeKeys = EMPTY_LONGS;
    QuadtreeTileNode[] children;
    boolean needsLod1Reconcile;
    boolean usedTierBCardUv;
    boolean needsTierBCardRefresh;
    boolean needsSuperNodeRefresh;
    boolean zoomBoosted;
    short minWorldY = -64;
    short maxWorldY = 320;

    QuadtreeTileNode(int pageX, int pageZ, int level, int tx, int tz) {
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
    double centerWorldX() { return minWorldX() + (double) (8 << level); }
    double centerWorldZ() { return minWorldZ() + (double) (8 << level); }

    double forwardBiasedDistSq(
            double rawDistSq, double camX, double camZ, double velDirX, double velDirZ, boolean applyBias) {
        if (!applyBias || rawDistSq <= 1.0) {
            return rawDistSq;
        }
        double dx = centerWorldX() - camX;
        double dz = centerWorldZ() - camZ;
        double lenSq = dx * dx + dz * dz;
        if (lenSq <= 1.0) {
            return rawDistSq;
        }
        double dot = (dx * velDirX + dz * velDirZ) / Math.sqrt(lenSq);
        return dot >= 0.5 ? rawDistSq * 0.55 : rawDistSq;
    }

    double nearestDistSqMeters(double camX, double camZ) {
        double minX = minWorldX();
        double maxX = maxWorldX();
        double minZ = minWorldZ();
        double maxZ = maxWorldZ();
        double dx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
        double dz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
        return dx * dx + dz * dz;
    }

    void subdivide(boolean zoomBoostedFlag) {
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
        this.state = TileState.SPLIT;
        this.zoomBoosted = zoomBoostedFlag;
    }

    static int desiredRefineLevel(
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

    static long[] collectDirectChildResidentKeys(QuadtreeTileNode tile) {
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

    static long[] extractNodeKeys(SectionUploadPayload[] payloads) {
        long[] out = new long[payloads.length];
        for (int i = 0; i < payloads.length; i++) {
            out[i] = payloads[i].nodeKey();
        }
        return out;
    }

    static double pageNearestDistSqMeters(int px, int pz, double camX, double camZ) {
        double minX = (double) (px << 8);
        double maxX = minX + 256.0;
        double minZ = (double) (pz << 8);
        double maxZ = minZ + 256.0;
        double dx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
        double dz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
        return dx * dx + dz * dz;
    }
}
