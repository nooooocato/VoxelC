package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.Stream1BskRules;
import dev.voxelc.core.meshing.VoxelCoords;

/**
 * Spatial {@code 18^3} neighborhood helper computing vertical hanging chain metrics and strict
 * interior glass enclosure ({@code [DEC-20261212-01]}).
 */
public final class PhysicalCutoutLodClassifier {

    /** Minimum {@code CutoutAlphaMask} opaque cell ratio required for volumetric canopy classification. */
    public static final float VOLUMETRIC_OPAQUE_RATIO_THRESHOLD = 0.55f;

    private static final QuadDirection[] DIRECTIONS = QuadDirection.values();

    private PhysicalCutoutLodClassifier() {
    }

    /** Returns {@code true} if {@code opaqueRatio} meets the volumetric high-fill canopy threshold ({@code >= 0.55}). */
    public static boolean isVolumetricHighFillRatio(float opaqueRatio) {
        return opaqueRatio >= VOLUMETRIC_OPAQUE_RATIO_THRESHOLD;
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
     * border whose adjacent chunk is not yet resident stays outer ({@code 0}, never culled) until
     * the neighbor chunk loads and re-dirties this section.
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
        if (Stream1BskRules.isBorderFacingUnloadedNeighbor(dir, x, y, z, residentNeighborMask)) {
            return 0;
        }
        if (dir == null) {
            return isInteriorGlassCell(x, y, z, glassFullCube, solidOpaque) ? 1 : 0;
        }
        int nIdx = VoxelCoords.paddedIndex(x + dir.normalX(), y + dir.normalY(), z + dir.normalZ());
        return (glassFullCube[nIdx] || solidOpaque[nIdx]) ? 1 : 0;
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
}
