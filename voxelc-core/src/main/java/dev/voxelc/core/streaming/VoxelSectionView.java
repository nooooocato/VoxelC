package dev.voxelc.core.streaming;

/**
 * Zero-copy read view of an {@code 18×18×18} section + halo consumed by macro downsampling and
 * meshing without intermediate {@code int[5832]} state-ID array materialization ({@code FR-2}).
 */
public interface VoxelSectionView {

    /** Returns the palette/registry block-state ID at {@code (lx, ly, lz) ∈ [-1, 16]^3}. */
    int blockStateId(int lx, int ly, int lz);

    /** Returns packed {@code (sky << 4) | block} light in {@code [0, 255]} at {@code (lx, ly, lz) ∈ [-1, 16]^3}. */
    int packedLight(int lx, int ly, int lz);

    /** Returns 6-bit mask of resident cardinal neighbor chunks indexed by {@code QuadDirection.dir()}. */
    int residentCardinalMask();

    /** Returns {@code true} when light data holds authoritative sky light from a sky-lit dimension. */
    boolean hasAuthoritativeSkyLight();

    /** Returns the maximum sky light nibble {@code [0..15]} across interior {@code [0..15]^3} plus {@code +Y} ceiling {@code ly=16}. */
    int maxSkyLightWithTopHalo();

    /**
     * Returns the cached neighbor {@code octantFullOpaque8} bitmask ({@code 0..255}) along canonical
     * direction {@code dir ∈ [0..5]}, or {@code -1} when explicit neighbor octants are unavailable.
     */
    default int neighborOctantFullOpaque8(int dir) {
        return -1;
    }
}
