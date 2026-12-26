package dev.voxelc.schema.streaming;

/**
 * Zero-copy read view of an {@code 18×18×18} section + halo consumed by macro downsampling and
 * meshing without intermediate {@code int[5832]} state-ID array materialization ({@code FR-2}).
 */
public interface VoxelSectionView {

    /** Returns the palette/registry block-state ID at {@code (lx, ly, lz) ∈ [-1, 16]^3}. */
    int blockStateId(int lx, int ly, int lz);

    /**
     * Returns packed {@code (sky << 4) | block} light in {@code [0, 255]} at {@code (lx, ly, lz) ∈
     * [-1, 16]^3}.
     */
    int packedLight(int lx, int ly, int lz);

    /**
     * Returns 6-bit mask of resident cardinal neighbor chunks indexed by {@code
     * QuadDirection.dir()}.
     */
    int residentCardinalMask();

    /**
     * Returns {@code true} when light data holds authoritative sky light from a sky-lit dimension.
     */
    boolean hasAuthoritativeSkyLight();

    /**
     * Returns the maximum sky light nibble {@code [0..15]} across interior {@code [0..15]^3} plus
     * {@code +Y} ceiling {@code ly=16}.
     */
    int maxSkyLightWithTopHalo();

    /**
     * Returns the cached neighbor {@code octantFullOpaque8} bitmask ({@code 0..255}) along
     * canonical direction {@code dir ∈ [0..5]}, or {@code -1} when explicit neighbor octants are
     * unavailable.
     */
    default int neighborOctantFullOpaque8(int dir) {
        return -1;
    }

    /**
     * Copies core {@code [0..15]^3} and the 6 cardinal face borders ({@code x=-1/16, y=-1/16,
     * z=-1/16}) into {@code outHalo5832} indexed by {@link VoxelSectionSnapshot#index(int, int,
     * int)}. Implementations backed by chunk palettes can override this to avoid per-voxel registry
     * lookups.
     */
    default void copyCoreAndCardinalBlockStateIds(int[] outHalo5832) {
        for (int y = 0; y < 16; y++) {
            int yBase = (y + 1) * VoxelSectionSnapshot.HALO_SLICE;
            for (int z = 0; z < 16; z++) {
                int row = yBase + (z + 1) * VoxelSectionSnapshot.HALO_DIM + 1;
                for (int x = 0; x < 16; x++) {
                    outHalo5832[row + x] = blockStateId(x, y, z);
                }
            }
        }
        for (int a = 0; a < 16; a++) {
            int yBase = (a + 1) * VoxelSectionSnapshot.HALO_SLICE;
            for (int b = 0; b < 16; b++) {
                int row = yBase + (b + 1) * VoxelSectionSnapshot.HALO_DIM;
                outHalo5832[row] = blockStateId(-1, a, b);
                outHalo5832[row + 17] = blockStateId(16, a, b);
                outHalo5832[yBase + (b + 1)] = blockStateId(b, a, -1);
                outHalo5832[yBase + 17 * VoxelSectionSnapshot.HALO_DIM + (b + 1)] =
                        blockStateId(b, a, 16);
                int zRow = (a + 1) * VoxelSectionSnapshot.HALO_DIM + (b + 1);
                outHalo5832[zRow] = blockStateId(b, -1, a);
                outHalo5832[17 * VoxelSectionSnapshot.HALO_SLICE + zRow] = blockStateId(b, 16, a);
            }
        }
    }
}
