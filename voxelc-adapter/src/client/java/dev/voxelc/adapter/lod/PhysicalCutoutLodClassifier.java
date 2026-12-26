package dev.voxelc.adapter.lod;

import dev.voxelc.schema.meshing.VoxelCoords;

/**
 * Spatial {@code 16^3} neighborhood helper computing vertical hanging chain metrics and volumetric
 * canopy fill thresholds ({@code [DEC-20261212-01]}).
 */
public final class PhysicalCutoutLodClassifier {

    /**
     * Minimum {@code CutoutAlphaMask} opaque cell ratio required for volumetric canopy
     * classification.
     */
    public static final float VOLUMETRIC_OPAQUE_RATIO_THRESHOLD = 0.55f;

    private PhysicalCutoutLodClassifier() {}

    /**
     * Returns {@code true} if {@code opaqueRatio} meets the volumetric high-fill canopy threshold
     * ({@code >= 0.55}).
     */
    public static boolean isVolumetricHighFillRatio(float opaqueRatio) {
        return opaqueRatio >= VOLUMETRIC_OPAQUE_RATIO_THRESHOLD;
    }

    /**
     * Computes per-column top-down rank and remaining length below for vertical Y-axis chains
     * inside {@code 16^3}.
     */
    public static void computeVineChainMetrics(
            boolean[] vineCore, byte[] rankFromTopOut, byte[] belowCountOut) {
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
}
