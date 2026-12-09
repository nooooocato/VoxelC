package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.meshing.VoxelCoords;

/**
 * Spatial {@code 18^3} neighborhood helper computing 3-step Manhattan volumetric shell depths,
 * vertical hanging chain metrics, interior glass enclosure, and solid-backed overlay proximity.
 * All profile selection, plane pairing, and survival sorting now live in Core {@code QuadLodBaker}.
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

    /** Returns {@code true} if {@code opaqueRatio} meets the volumetric high-fill canopy threshold ({@code >= 0.55}). */
    public static boolean isVolumetricHighFillRatio(float opaqueRatio) {
        return opaqueRatio >= VOLUMETRIC_OPAQUE_RATIO_THRESHOLD;
    }

    /**
     * Computes a 3-step Manhattan distance field on the {@code 18^3} padded grid from non-volumetric
     * cells into {@code shellDepthOut}.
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

        for (int targetDepth = 0; targetDepth < STATIC_CULL_MIN_DEPTH - 1; targetDepth++) {
            byte nextDepth = (byte) (targetDepth + 1);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int idx = VoxelCoords.paddedIndex(x, y, z);
                        if (shellDepthOut[idx] == STATIC_CULL_MIN_DEPTH
                                && hasNeighborWithDepth(shellDepthOut, x, y, z, targetDepth)) {
                            shellDepthOut[idx] = nextDepth;
                        }
                    }
                }
            }
        }
    }

    /** Computes per-column top-down rank and remaining length below for vertical Y-axis chains inside {@code 16^3}. */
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
     * Resolves a volumetric block face's effective shell depth ({@code 0..3}), or returns {@code -1}
     * if occluded by an adjacent solid opaque cube or buried at interior depth {@code >= 4}.
     */
    public static int volumetricFaceDepth(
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
            return depth >= STATIC_CULL_MIN_DEPTH ? -1 : depth;
        }
        int nIdx = VoxelCoords.paddedIndex(x + dir.normalX(), y + dir.normalY(), z + dir.normalZ());
        if (solidOpaque[nIdx]) {
            return -1;
        }
        if (!volumetricCutout[nIdx]) {
            return 0;
        }
        int faceDepth = Math.min(shellDepth[pIdx] & 0xFF, shellDepth[nIdx] & 0xFF) + 1;
        return faceDepth >= STATIC_CULL_MIN_DEPTH ? -1 : faceDepth;
    }

    /**
     * Resolves per-face glass shell depth assuming all 6 cardinal neighbor chunks are resident.
     */
    public static int glassFaceDepth(
            QuadDirection dir,
            int x,
            int y,
            int z,
            boolean[] glassFullCube,
            boolean[] solidOpaque
    ) {
        return glassFaceDepth(dir, x, y, z, glassFullCube, solidOpaque, 0x3F);
    }

    /**
     * Resolves per-face glass shell depth with neighbor residency deferral: any face on a section
     * border whose adjacent chunk is not yet resident stays outer ({@code 0}, never culled by
     * {@code glass_inner}) until the neighbor chunk loads and re-dirties this section.
     */
    public static int glassFaceDepth(
            QuadDirection dir,
            int x,
            int y,
            int z,
            boolean[] glassFullCube,
            boolean[] solidOpaque,
            int residentNeighborMask
    ) {
        if (isBorderFacingUnloadedNeighbor(dir, x, y, z, residentNeighborMask)) {
            return 0;
        }
        if (dir == null) {
            return isInteriorGlassCell(x, y, z, glassFullCube, solidOpaque) ? 1 : 0;
        }
        int nIdx = VoxelCoords.paddedIndex(x + dir.normalX(), y + dir.normalY(), z + dir.normalZ());
        return (glassFullCube[nIdx] || solidOpaque[nIdx]) ? 1 : 0;
    }

    private static boolean isBorderFacingUnloadedNeighbor(
            QuadDirection dir, int x, int y, int z, int residentNeighborMask) {
        if ((residentNeighborMask & 0x3F) == 0x3F) {
            return false;
        }
        if (dir != null) {
            int nx = x + dir.normalX();
            int ny = y + dir.normalY();
            int nz = z + dir.normalZ();
            boolean crossesBorder = nx < 0 || nx > 15 || ny < 0 || ny > 15 || nz < 0 || nz > 15;
            return crossesBorder && ((residentNeighborMask & (1 << dir.dir())) == 0);
        }
        return (x == 15 && (residentNeighborMask & (1 << QuadDirection.EAST.dir())) == 0)
                || (x == 0 && (residentNeighborMask & (1 << QuadDirection.WEST.dir())) == 0)
                || (z == 15 && (residentNeighborMask & (1 << QuadDirection.SOUTH.dir())) == 0)
                || (z == 0 && (residentNeighborMask & (1 << QuadDirection.NORTH.dir())) == 0);
    }

    /** Returns {@code true} when a full-cube glass block at {@code (x, y, z)} has {@code >= 4} glass/solid neighbors. */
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

    /** Returns {@code true} when {@code mq} sits within {@code 0.125} blocks of an adjacent solid face. */
    public static boolean isSolidBackedOverlay(
            SubchunkExtractor.StaticModelQuad mq,
            int x,
            int y,
            int z,
            boolean[] solidOpaque
    ) {
        return isSolidBackedOverlay(
                mq.cardinalHint(), mq.p0x(), mq.p0y(), mq.p0z(),
                mq.p1x(), mq.p1y(), mq.p1z(), mq.p3x(), mq.p3y(), mq.p3z(),
                x, y, z, solidOpaque);
    }

    /** Zero-allocation primitive overload of {@link #isSolidBackedOverlay}. */
    public static boolean isSolidBackedOverlay(
            QuadDirection cardinalHint,
            float p0x, float p0y, float p0z,
            float p1x, float p1y, float p1z,
            float p3x, float p3y, float p3z,
            int x, int y, int z, boolean[] solidOpaque
    ) {
        float nx;
        float ny;
        float nz;
        if (cardinalHint != null) {
            nx = cardinalHint.normalX();
            ny = cardinalHint.normalY();
            nz = cardinalHint.normalZ();
        } else {
            float euX = p1x - p0x;
            float euY = p1y - p0y;
            float euZ = p1z - p0z;
            float evX = p3x - p0x;
            float evY = p3y - p0y;
            float evZ = p3z - p0z;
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

        float cx = 0.5f * (p1x + p3x) - x;
        float cy = 0.5f * (p1y + p3y) - y;
        float cz = 0.5f * (p1z + p3z) - z;

        for (QuadDirection dir : DIRECTIONS) {
            int dx = dir.normalX();
            int dy = dir.normalY();
            int dz = dir.normalZ();
            if (!solidOpaque[VoxelCoords.paddedIndex(x + dx, y + dy, z + dz)]) {
                continue;
            }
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
            if (!volumetricCutout[VoxelCoords.paddedIndex(x + dir.normalX(), y + dir.normalY(), z + dir.normalZ())]) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNeighborWithDepth(byte[] shellDepth, int x, int y, int z, int targetDepth) {
        for (QuadDirection dir : DIRECTIONS) {
            int nIdx = VoxelCoords.paddedIndex(x + dir.normalX(), y + dir.normalY(), z + dir.normalZ());
            if ((shellDepth[nIdx] & 0xFF) == targetDepth) {
                return true;
            }
        }
        return false;
    }
}
