package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.meshing.VoxelCoords;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure physical-property Cutout LOD classifier and {@code 18^3} 3-step Manhattan shell-depth solver
 * (Spec FR-2).
 *
 * <p>Classifies static Stream 1 {@code LAYER_CUTOUT} quads without hardcoded block IDs or mod
 * whitelists using three objective physical signals:
 * <ol>
 *   <li>{@code CutoutAlphaMask} opaque fill ratio ({@code >= 0.55} for volumetric canopies).</li>
 *   <li>{@code 18^3} padded neighborhood topology and Manhattan shell depth ({@code 0..3}, static CPU
 *       cull for depth {@code >= 4}).</li>
 *   <li>Block collision ({@code blocksMotion}) and emission flags to protect glass, bars, ladders,
 *       rails, and emissive cutouts while tagging solid-backed overlays ({@code 7}) and non-solid
 *       clutter ({@code 5}).</li>
 * </ol>
 */
public final class PhysicalCutoutLodClassifier {

    /** Minimum {@code CutoutAlphaMask} opaque cell ratio required for volumetric canopy classification. */
    public static final float VOLUMETRIC_OPAQUE_RATIO_THRESHOLD = 0.55f;

    /** Maximum distance (in blocks) from an adjacent {@code solidOpaque} face for Solid-Backed Overlays. */
    public static final float OVERLAY_MAX_OFFSET_BLOCKS = 0.125f;

    /** Minimum interior shell depth statically culled on the CPU during meshing. */
    public static final int STATIC_CULL_MIN_DEPTH = 4;

    private static final float OVERLAY_MIN_OFFSET_TOLERANCE = -0.001f;
    private static final float OVERLAY_NORMAL_DOT_THRESHOLD = 0.9f;
    private static final QuadDirection[] DIRECTIONS = QuadDirection.values();

    private PhysicalCutoutLodClassifier() {
    }

    /**
     * Returns {@code true} if {@code opaqueRatio} meets the volumetric high-fill canopy threshold
     * ({@code >= 0.55}).
     */
    public static boolean isVolumetricHighFillRatio(float opaqueRatio) {
        return opaqueRatio >= VOLUMETRIC_OPAQUE_RATIO_THRESHOLD;
    }

    /**
     * Computes a 3-step Manhattan distance field on the {@code 18^3} padded grid from non-volumetric
     * cells into {@code shellDepthOut}.
     *
     * <p>Cells on the outer {@code 18^3} rim ({@code -1} or {@code 16}) that are volumetric are treated
     * conservatively as depth {@code 0} so chunk-border canopies never suffer false interior culling.
     *
     * @param volumetricCutout {@code 18^3} volumetric high-fill cutout occupancy flags
     * @param shellDepthOut    {@code 18^3} output depth array ({@code 0..4})
     */
    public static void computeShellDepthField(boolean[] volumetricCutout, byte[] shellDepthOut) {
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelCoords.paddedIndex(x, y, z);
                    if (!volumetricCutout[idx]) {
                        shellDepthOut[idx] = 0;
                        continue;
                    }
                    boolean onRim = x == -1 || x == 16 || y == -1 || y == 16 || z == -1 || z == 16;
                    if (onRim || hasNonVolumetricNeighbor(volumetricCutout, x, y, z)) {
                        shellDepthOut[idx] = 0;
                    } else {
                        shellDepthOut[idx] = STATIC_CULL_MIN_DEPTH;
                    }
                }
            }
        }

        // 3 breadth-first relaxation steps propagate exact Manhattan depths 1, 2, 3 across [0..15]^3.
        for (int targetDepth = 0; targetDepth < STATIC_CULL_MIN_DEPTH - 1; targetDepth++) {
            byte nextDepth = (byte) (targetDepth + 1);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int idx = VoxelCoords.paddedIndex(x, y, z);
                        if (shellDepthOut[idx] != STATIC_CULL_MIN_DEPTH) {
                            continue;
                        }
                        if (hasNeighborWithDepth(shellDepthOut, x, y, z, targetDepth)) {
                            shellDepthOut[idx] = nextDepth;
                        }
                    }
                }
            }
        }
    }

    /**
     * Computes per-column top-down rank ({@code 0 = top of strand}) and remaining length below
     * ({@code 0 = bottom tip}) for vertical hanging vine chains inside the {@code 16^3} core.
     */
    public static void computeVineChainMetrics(
            boolean[] vineCore,
            byte[] rankFromTopOut,
            byte[] belowCountOut
    ) {
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int rank = 0;
                for (int y = 15; y >= 0; y--) {
                    int idx = VoxelCoords.coreIndex(x, y, z);
                    if (vineCore[idx]) {
                        rankFromTopOut[idx] = (byte) rank;
                        rank++;
                    } else {
                        rankFromTopOut[idx] = 0;
                        rank = 0;
                    }
                }
                int below = 0;
                for (int y = 0; y < 16; y++) {
                    int idx = VoxelCoords.coreIndex(x, y, z);
                    if (vineCore[idx]) {
                        belowCountOut[idx] = (byte) below;
                        below++;
                    } else {
                        belowCountOut[idx] = 0;
                        below = 0;
                    }
                }
            }
        }
    }

    /**
     * Partitions Stream 1 quads in-place by Cutout LOD survival order
     * ({@code [PROTECTED/SHELL_0/VINE/OVERLAY | CLUTTER | SHELL_1 | SHELL_2 | SHELL_3]}) in O(N)
     * so GPU {@code quad_setup} can truncate culled suffixes without reading 80B structs.
     */
    @SuppressWarnings("unchecked")
    public static void sortStream1BySurvivalOrder(List<GeneralQuadLayout.GeneralQuad> quads) {
        if (quads == null || quads.size() < 2) {
            return;
        }
        int n = quads.size();
        List<GeneralQuadLayout.GeneralQuad>[] buckets = new List[5];
        for (int i = 0; i < n; i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            int bucket = SectionMetaLayout.stream1SurvivalBucket(
                    GeneralQuadLayout.cutoutLodTag(q.packedMeta()));
            List<GeneralQuadLayout.GeneralQuad> list = buckets[bucket];
            if (list == null) {
                list = new ArrayList<>();
                buckets[bucket] = list;
            }
            list.add(q);
        }
        int nonEmpty = 0;
        for (List<GeneralQuadLayout.GeneralQuad> list : buckets) {
            if (list != null) {
                nonEmpty++;
            }
        }
        if (nonEmpty <= 1) {
            return;
        }
        quads.clear();
        for (List<GeneralQuadLayout.GeneralQuad> list : buckets) {
            if (list != null) {
                quads.addAll(list);
            }
        }
    }

    /**
     * Classifies a Stream 1 {@link SubchunkExtractor.StaticModelQuad} into a 3-bit
     * {@code cutoutLodTag} ({@code 0..7}), or returns {@code -1} when statically culled on CPU.
     */
    public static int classifyStaticQuad(
            SubchunkExtractor.StaticModelQuad mq, SubchunkExtractor.BlockClassification bc,
            int x, int y, int z,
            boolean[] volumetricCutout, byte[] shellDepth, boolean[] solidOpaque) {
        return classifyStaticQuad(mq, bc, x, y, z, volumetricCutout, shellDepth, solidOpaque, 0, 0);
    }

    /**
     * Classifies a Stream 1 {@link SubchunkExtractor.StaticModelQuad} into a 3-bit
     * {@code cutoutLodTag} ({@code 0..7}) using vertical chain metrics for pure physical hanging-vine
     * detection, or returns {@code -1} when statically culled on CPU.
     */
    public static int classifyStaticQuad(
            SubchunkExtractor.StaticModelQuad mq,
            SubchunkExtractor.BlockClassification bc,
            int x,
            int y,
            int z,
            boolean[] volumetricCutout,
            byte[] shellDepth,
            boolean[] solidOpaque,
            int vineRankFromTop,
            int vineBelowCount
    ) {
        if (mq.renderLayer() != GeneralQuadLayout.LAYER_CUTOUT || mq.emissive()) {
            return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        }
        if (bc.cutoutLodOverride() >= 0) {
            return bc.cutoutLodOverride();
        }
        int pIdx = VoxelCoords.paddedIndex(x, y, z);
        if (bc.volumetricCutout()) {
            return classifyVolumetricFace(
                    mq.cardinalHint(), x, y, z, pIdx, volumetricCutout, shellDepth, solidOpaque);
        }
        if (bc.blocksMotion()) {
            return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        }
        if (isVerticalHangingSheet(mq, x, y, z)) {
            if (vineRankFromTop > 0 || vineBelowCount > 0) {
                return GeneralQuadLayout.CUTOUT_LOD_VINE;
            }
            if (isSolidBackedOverlay(mq, x, y, z, solidOpaque)) {
                return GeneralQuadLayout.CUTOUT_LOD_OVERLAY;
            }
            return GeneralQuadLayout.CUTOUT_LOD_VINE;
        }
        if (isSolidBackedOverlay(mq, x, y, z, solidOpaque)) {
            return GeneralQuadLayout.CUTOUT_LOD_OVERLAY;
        }
        return GeneralQuadLayout.CUTOUT_LOD_CLUTTER;
    }

    /**
     * Resolves a horizontal cardinal {@link QuadDirection} ({@code EAST/WEST/NORTH/SOUTH}) for a
     * vertical axis-aligned sheet quad, or {@code null} for diagonal/horizontal/degenerate quads.
     */
    public static QuadDirection resolveVerticalCardinalDir(
            float euX, float euY, float euZ,
            float evX, float evY, float evZ,
            QuadDirection cardinalHint
    ) {
        if (cardinalHint != null) {
            return (cardinalHint == QuadDirection.UP || cardinalHint == QuadDirection.DOWN)
                    ? null
                    : cardinalHint;
        }
        float rx = euY * evZ - euZ * evY;
        float ry = euZ * evX - euX * evZ;
        float rz = euX * evY - euY * evX;
        float lenSq = rx * rx + ry * ry + rz * rz;
        if (lenSq < 1e-10f) {
            return null;
        }
        float invLen = (float) (1.0 / Math.sqrt(lenSq));
        float nx = rx * invLen;
        float nz = rz * invLen;
        if (Math.abs(nx) >= OVERLAY_NORMAL_DOT_THRESHOLD) {
            return nx > 0.0f ? QuadDirection.EAST : QuadDirection.WEST;
        }
        if (Math.abs(nz) >= OVERLAY_NORMAL_DOT_THRESHOLD) {
            return nz > 0.0f ? QuadDirection.SOUTH : QuadDirection.NORTH;
        }
        return null;
    }

    /**
     * Pure physical detector for {@code #}-shaped 4-plane crop grids (wheat, carrots, potatoes,
     * beetroot, modded crops): returns {@code true} when {@code quads} contains at least 2 interior
     * X-normal vertical planes and at least 2 interior Z-normal vertical planes inside cell
     * {@code (x, y, z)}.
     */
    public static boolean isCropGridCell(
            List<SubchunkExtractor.StaticModelQuad> quads, int x, int y, int z
    ) {
        if (quads == null || quads.size() < 4) {
            return false;
        }
        int xPlanes = 0;
        int zPlanes = 0;
        for (SubchunkExtractor.StaticModelQuad mq : quads) {
            if (mq.renderLayer() != GeneralQuadLayout.LAYER_CUTOUT || mq.emissive()) {
                continue;
            }
            float euX = mq.p1x() - mq.p0x();
            float euY = mq.p1y() - mq.p0y();
            float euZ = mq.p1z() - mq.p0z();
            float evX = mq.p3x() - mq.p0x();
            float evY = mq.p3y() - mq.p0y();
            float evZ = mq.p3z() - mq.p0z();
            if (Math.abs(euY) <= 0.25f && Math.abs(evY) <= 0.25f) {
                continue;
            }
            QuadDirection dir = resolveVerticalCardinalDir(
                    euX, euY, euZ, evX, evY, evZ, mq.cardinalHint());
            if (dir == null) {
                continue;
            }
            float cx = 0.5f * (mq.p1x() + mq.p3x()) - x;
            float cz = 0.5f * (mq.p1z() + mq.p3z()) - z;
            if ((dir == QuadDirection.EAST || dir == QuadDirection.WEST) && cx > 0.15f && cx < 0.85f) {
                xPlanes++;
            } else if ((dir == QuadDirection.NORTH || dir == QuadDirection.SOUTH) && cz > 0.15f && cz < 0.85f) {
                zPlanes++;
            }
        }
        return xPlanes >= 2 && zPlanes >= 2;
    }

    /**
     * Pure physical detector for diagonal cross/X plant cells (sugar cane, weeping/twisting vines,
     * tall grass, flowers): returns {@code true} when {@code quads} contains at least one non-cardinal
     * diagonal vertical plane spanning {@code > 0.25} along Y and both horizontal axes.
     */
    public static boolean isCrossPlantCell(List<SubchunkExtractor.StaticModelQuad> quads) {
        if (quads == null || quads.isEmpty()) {
            return false;
        }
        for (SubchunkExtractor.StaticModelQuad mq : quads) {
            if (mq.renderLayer() != GeneralQuadLayout.LAYER_CUTOUT || mq.emissive() || mq.cardinalHint() != null) {
                continue;
            }
            float euX = mq.p1x() - mq.p0x();
            float euY = mq.p1y() - mq.p0y();
            float euZ = mq.p1z() - mq.p0z();
            float evX = mq.p3x() - mq.p0x();
            float evY = mq.p3y() - mq.p0y();
            float evZ = mq.p3z() - mq.p0z();
            boolean uMoreHoriz = Math.abs(euY) < Math.abs(evY);
            float hx = uMoreHoriz ? euX : evX;
            float hz = uMoreHoriz ? euZ : evZ;
            float vertSpan = uMoreHoriz ? Math.abs(evY) : Math.abs(euY);
            if (vertSpan > 0.25f && Math.abs(hx) > 0.25f && Math.abs(hz) > 0.25f) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pure physical detector for emissive multi-plane blocks (fire / soul fire): returns {@code true}
     * when {@code quads} has at least 2 wide emissive {@code LAYER_CUTOUT} planes ({@code span >= 0.5}),
     * excluding small single-stick emitters like torches.
     */
    public static boolean isEmissiveMultiPlaneCell(List<SubchunkExtractor.StaticModelQuad> quads) {
        if (quads == null || quads.size() < 2) {
            return false;
        }
        int wideEmissivePlanes = 0;
        for (SubchunkExtractor.StaticModelQuad mq : quads) {
            if (mq.renderLayer() != GeneralQuadLayout.LAYER_CUTOUT || !mq.emissive()) {
                continue;
            }
            float euLenSq = sq(mq.p1x() - mq.p0x()) + sq(mq.p1y() - mq.p0y()) + sq(mq.p1z() - mq.p0z());
            float evLenSq = sq(mq.p3x() - mq.p0x()) + sq(mq.p3y() - mq.p0y()) + sq(mq.p3z() - mq.p0z());
            if (euLenSq >= 0.25f && evLenSq >= 0.25f) {
                wideEmissivePlanes++;
            }
        }
        return wideEmissivePlanes >= 2;
    }

    /**
     * Returns {@code true} when a full-cube glass block at {@code (x, y, z)} sits inside a
     * multi-layer glass volume (at least 4 of its 6 neighbors are glass or solid opaque blocks).
     */
    public static boolean isInteriorGlassCell(
            int x, int y, int z, boolean[] glassFullCube, boolean[] solidOpaque
    ) {
        int enclosedNeighbors = 0;
        for (QuadDirection dir : DIRECTIONS) {
            int nIdx = VoxelCoords.paddedIndex(x + dir.normalX(), y + dir.normalY(), z + dir.normalZ());
            if (glassFullCube[nIdx] || solidOpaque[nIdx]) {
                enclosedNeighbors++;
            }
        }
        return enclosedNeighbors >= 4;
    }

    private static float sq(float v) {
        return v * v;
    }

    private static boolean isVerticalHangingSheet(
            SubchunkExtractor.StaticModelQuad mq, int x, int y, int z
    ) {
        float euX = mq.p1x() - mq.p0x();
        float euY = mq.p1y() - mq.p0y();
        float euZ = mq.p1z() - mq.p0z();
        float evX = mq.p3x() - mq.p0x();
        float evY = mq.p3y() - mq.p0y();
        float evZ = mq.p3z() - mq.p0z();
        if (Math.abs(euY) <= 0.5f && Math.abs(evY) <= 0.5f) {
            return false;
        }
        QuadDirection outwardDir = resolveVerticalCardinalDir(
                euX, euY, euZ, evX, evY, evZ, mq.cardinalHint());
        if (outwardDir == null) {
            return false;
        }
        float cx = 0.5f * (mq.p1x() + mq.p3x()) - x;
        float cy = 0.5f * (mq.p1y() + mq.p3y()) - y;
        float cz = 0.5f * (mq.p1z() + mq.p3z()) - z;
        float distFromWall = distanceToNeighborBoundary(oppositeHorizontalDir(outwardDir), cx, cy, cz);
        return distFromWall >= OVERLAY_MIN_OFFSET_TOLERANCE
                && distFromWall <= OVERLAY_MAX_OFFSET_BLOCKS;
    }

    private static QuadDirection oppositeHorizontalDir(QuadDirection dir) {
        return switch (dir) {
            case EAST -> QuadDirection.WEST;
            case WEST -> QuadDirection.EAST;
            case NORTH -> QuadDirection.SOUTH;
            case SOUTH -> QuadDirection.NORTH;
            case UP -> QuadDirection.DOWN;
            case DOWN -> QuadDirection.UP;
        };
    }

    private static int classifyVolumetricFace(
            QuadDirection dir,
            int x,
            int y,
            int z,
            int pIdx,
            boolean[] volumetricCutout,
            byte[] shellDepth,
            boolean[] solidOpaque
    ) {
        if (dir == null) {
            int depth = shellDepth[pIdx] & 0xFF;
            return depth >= STATIC_CULL_MIN_DEPTH ? -1 : GeneralQuadLayout.CUTOUT_LOD_SHELL_0 + depth;
        }
        int nIdx = VoxelCoords.paddedIndex(
                x + dir.normalX(), y + dir.normalY(), z + dir.normalZ());
        if (solidOpaque[nIdx]) {
            return -1;
        }
        if (!volumetricCutout[nIdx]) {
            return GeneralQuadLayout.CUTOUT_LOD_SHELL_0;
        }
        int faceDepth = Math.min(shellDepth[pIdx] & 0xFF, shellDepth[nIdx] & 0xFF) + 1;
        if (faceDepth >= STATIC_CULL_MIN_DEPTH) {
            return -1;
        }
        return GeneralQuadLayout.CUTOUT_LOD_SHELL_0 + faceDepth;
    }

    private static boolean isSolidBackedOverlay(
            SubchunkExtractor.StaticModelQuad mq,
            int x,
            int y,
            int z,
            boolean[] solidOpaque
    ) {
        float nx;
        float ny;
        float nz;
        if (mq.cardinalHint() != null) {
            nx = mq.cardinalHint().normalX();
            ny = mq.cardinalHint().normalY();
            nz = mq.cardinalHint().normalZ();
        } else {
            float euX = mq.p1x() - mq.p0x();
            float euY = mq.p1y() - mq.p0y();
            float euZ = mq.p1z() - mq.p0z();
            float evX = mq.p3x() - mq.p0x();
            float evY = mq.p3y() - mq.p0y();
            float evZ = mq.p3z() - mq.p0z();
            float rx = euY * evZ - euZ * evY;
            float ry = euZ * evX - euX * evZ;
            float rz = euX * evY - euY * evX;
            float lenSq = rx * rx + ry * ry + rz * rz;
            if (lenSq < 1e-10f) {
                return false;
            }
            float invLen = (float) (1.0 / Math.sqrt(lenSq));
            nx = rx * invLen;
            ny = ry * invLen;
            nz = rz * invLen;
        }

        float cx = 0.5f * (mq.p1x() + mq.p3x()) - x;
        float cy = 0.5f * (mq.p1y() + mq.p3y()) - y;
        float cz = 0.5f * (mq.p1z() + mq.p3z()) - z;

        for (QuadDirection dir : DIRECTIONS) {
            int dx = dir.normalX();
            int dy = dir.normalY();
            int dz = dir.normalZ();
            if (!solidOpaque[VoxelCoords.paddedIndex(x + dx, y + dy, z + dz)]) {
                continue;
            }
            // Outward normal must point away from the adjacent solidOpaque block.
            float outwardDot = -(dx * nx + dy * ny + dz * nz);
            if (outwardDot < OVERLAY_NORMAL_DOT_THRESHOLD) {
                continue;
            }
            float dist = distanceToNeighborBoundary(dir, cx, cy, cz);
            if (dist >= OVERLAY_MIN_OFFSET_TOLERANCE && dist <= OVERLAY_MAX_OFFSET_BLOCKS) {
                return true;
            }
        }
        return false;
    }

    private static float distanceToNeighborBoundary(QuadDirection dir, float cx, float cy, float cz) {
        return switch (dir) {
            case WEST -> cx;
            case EAST -> 1.0f - cx;
            case DOWN -> cy;
            case UP -> 1.0f - cy;
            case NORTH -> cz;
            case SOUTH -> 1.0f - cz;
        };
    }

    private static boolean hasNonVolumetricNeighbor(boolean[] volumetricCutout, int x, int y, int z) {
        for (QuadDirection dir : DIRECTIONS) {
            int nIdx = VoxelCoords.paddedIndex(
                    x + dir.normalX(), y + dir.normalY(), z + dir.normalZ());
            if (!volumetricCutout[nIdx]) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNeighborWithDepth(
            byte[] shellDepth, int x, int y, int z, int targetDepth
    ) {
        for (QuadDirection dir : DIRECTIONS) {
            int nIdx = VoxelCoords.paddedIndex(
                    x + dir.normalX(), y + dir.normalY(), z + dir.normalZ());
            if ((shellDepth[nIdx] & 0xFF) == targetDepth) {
                return true;
            }
        }
        return false;
    }
}
