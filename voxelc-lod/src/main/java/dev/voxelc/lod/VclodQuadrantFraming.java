package dev.voxelc.lod;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure stateless framing helpers mapping {@code LOD 1} storage records to {@code 128 m} ({@code
 * 8×8}-chunk) {@code (1, rx, rz)} quadrants while preserving {@code 256 m} ({@code 16×16}-chunk)
 * {@code (2..4, pageX, pageZ)} super-node pages inside standard {@code "V5RC"}/{@code "VCLD"} pack
 * segments (Track {@code U3.1} {@code FR-2.1}).
 */
public final class VclodQuadrantFraming {

    /** Width in chunks of one {@code LOD 1} storage quadrant ({@code 128 m}). */
    public static final int LOD1_QUADRANT_CHUNKS = 8;

    private VclodQuadrantFraming() {}

    /**
     * Returns {@code true} when {@code lodLevel} is framed per {@code 128 m} quadrant instead of
     * {@code 256 m} page.
     */
    public static boolean isQuadrantFramed(int lodLevel) {
        return lodLevel == 1;
    }

    /**
     * Returns storage unit width in chunks ({@code 8} for {@code LOD 1}, {@code 16} for {@code LOD
     * 2..4}).
     */
    public static int unitChunksForLod(int lodLevel) {
        return lodLevel == 1 ? LOD1_QUADRANT_CHUNKS : VclodV5Codec.PAGE_SIZE_CHUNKS;
    }

    /** Computes child quadrant X coordinate {@code rx} inside {@code 256 m} page {@code pageX}. */
    public static int quadrantXFromPage(int pageX, int quadrantIndex) {
        return (pageX << 1) + (quadrantIndex & 1);
    }

    /** Computes child quadrant Z coordinate {@code rz} inside {@code 256 m} page {@code pageZ}. */
    public static int quadrantZFromPage(int pageZ, int quadrantIndex) {
        return (pageZ << 1) + ((quadrantIndex >>> 1) & 1);
    }

    /**
     * Packs the canonical storage key ({@code (1, rx, rz)} for {@code LOD 1}, {@code (lod, px, pz)}
     * for {@code LOD 2..4}).
     */
    public static long unitPageKey(int lodLevel, int pageX, int pageZ, int quadrantIndex) {
        if (lodLevel == 1) {
            return VclodV5Codec.packPageKey(
                    1,
                    quadrantXFromPage(pageX, quadrantIndex),
                    quadrantZFromPage(pageZ, quadrantIndex));
        }
        return VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
    }

    /**
     * Unpacks the parent {@code 256 m} page X coordinate from any {@code VclodV5Codec.packPageKey}
     * key.
     */
    public static int pageXFromUnitKey(long pageKey) {
        int lod = VclodV5Codec.unpackLodLevel(pageKey);
        int x = VclodV5Codec.unpackPageX(pageKey);
        return lod == 1 ? (x >> 1) : x;
    }

    /**
     * Unpacks the parent {@code 256 m} page Z coordinate from any {@code VclodV5Codec.packPageKey}
     * key.
     */
    public static int pageZFromUnitKey(long pageKey) {
        int lod = VclodV5Codec.unpackLodLevel(pageKey);
        int z = VclodV5Codec.unpackPageZ(pageKey);
        return lod == 1 ? (z >> 1) : z;
    }

    /**
     * Computes center chunk coordinate for radius gating on either {@code 128 m} quadrants or
     * {@code 256 m} pages.
     */
    public static int unitCenterChunk(int lodLevel, int unitCoord) {
        int chunks = unitChunksForLod(lodLevel);
        return unitCoord * chunks + (chunks >>> 1);
    }

    /**
     * Returns {@code true} iff a {@code nodeShift=0} {@link PackedNodeKey} sits inside {@code (rx,
     * rz)}.
     */
    public static boolean belongsToQuadrant(int rx, int rz, long nodeKey) {
        return (PackedNodeKey.originSectionX(nodeKey) >> 3) == rx
                && (PackedNodeKey.originSectionZ(nodeKey) >> 3) == rz;
    }

    /**
     * Splits {@code LOD 1} {@link VclodV5Codec.PageNodeEntry} nodes by {@code 2×2} quadrant index
     * {@code [0..3]}.
     */
    @SuppressWarnings("unchecked")
    public static List<VclodV5Codec.PageNodeEntry>[] splitPageNodesByQuadrant(
            List<VclodV5Codec.PageNodeEntry> pageNodes) {
        List<VclodV5Codec.PageNodeEntry>[] byQuadrant = new List[PyramidPageRecord.QUADRANT_COUNT];
        for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
            byQuadrant[q] = new ArrayList<>();
        }
        if (pageNodes == null || pageNodes.isEmpty()) {
            return byQuadrant;
        }
        for (VclodV5Codec.PageNodeEntry entry : pageNodes) {
            if (entry == null) {
                continue;
            }
            int rx = PackedNodeKey.originSectionX(entry.nodeKey()) >> 3;
            int rz = PackedNodeKey.originSectionZ(entry.nodeKey()) >> 3;
            byQuadrant[PyramidPageRecord.quadrantIndex(rx, rz)].add(entry);
        }
        return byQuadrant;
    }
}
