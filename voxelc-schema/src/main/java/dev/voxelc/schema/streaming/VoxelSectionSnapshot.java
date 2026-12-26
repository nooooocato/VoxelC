package dev.voxelc.schema.streaming;

import java.util.Objects;

/**
 * Pure-Java immutable {@code 18×18×18} ({@code [-1..16]^3}) voxel section snapshot capturing the
 * center {@code 16×16×16} section plus its complete {@code ±1} 3D neighborhood halo (all 6 face
 * slabs, 12 edges, and 8 diagonal corners), packed sky/block light, and biome IDs ({@code FR-4},
 * {@code [DEC-20261208-02]}).
 *
 * <p>Guarantees zero world-chunk or {@code RenderSectionRegion} retention on background workers and
 * provides a lock-free foundation for both {@code LOD 0..5} downsampling and {@code P3.5}
 * Continuity diagonal CTM rules.
 */
public final class VoxelSectionSnapshot implements VoxelSectionView {

    /** Section interior dimension in blocks ({@code 16}). */
    public static final int SECTION_DIM = 16;

    /** Halo-padded dimension in blocks ({@code 18 = 1 + 16 + 1}). */
    public static final int HALO_DIM = 18;

    /** Single horizontal Y-slice size ({@code 18 * 18 = 324}). */
    public static final int HALO_SLICE = HALO_DIM * HALO_DIM;

    /** Total voxel count across {@code [-1..16]^3} ({@code 18 * 18 * 18 = 5,832}). */
    public static final int HALO_VOLUME = HALO_DIM * HALO_DIM * HALO_DIM;

    private final int sectionX;
    private final int sectionY;
    private final int sectionZ;
    private final long worldEpoch;
    private final long generation;
    private final boolean centerOnlyAir;
    private final int residentCardinalMask;
    private final boolean authoritativeSkyLight;
    private final int[] blockStateIds;
    private final byte[] packedLight;
    private final int[] biomeIds;
    private final int[] neighborOctantMasks;

    public VoxelSectionSnapshot(
            int sectionX,
            int sectionY,
            int sectionZ,
            long worldEpoch,
            long generation,
            boolean centerOnlyAir,
            int[] blockStateIds,
            byte[] packedLight,
            int[] biomeIds) {
        this(
                sectionX,
                sectionY,
                sectionZ,
                worldEpoch,
                generation,
                centerOnlyAir,
                0x3F,
                false,
                blockStateIds,
                packedLight,
                biomeIds);
    }

    public VoxelSectionSnapshot(
            int sectionX,
            int sectionY,
            int sectionZ,
            long worldEpoch,
            long generation,
            boolean centerOnlyAir,
            int residentCardinalMask,
            boolean authoritativeSkyLight,
            int[] blockStateIds,
            byte[] packedLight,
            int[] biomeIds) {
        this(
                sectionX,
                sectionY,
                sectionZ,
                worldEpoch,
                generation,
                centerOnlyAir,
                residentCardinalMask,
                authoritativeSkyLight,
                blockStateIds,
                packedLight,
                biomeIds,
                null);
    }

    /**
     * Creates a {@link VoxelSectionSnapshot} with explicit 6-face neighbor {@code
     * octantFullOpaque8} certificates.
     */
    public static VoxelSectionSnapshot withNeighborOctants(
            int sectionX,
            int sectionY,
            int sectionZ,
            long worldEpoch,
            long generation,
            boolean centerOnlyAir,
            int residentCardinalMask,
            boolean authoritativeSkyLight,
            int[] blockStateIds,
            byte[] packedLight,
            int[] biomeIds,
            int[] neighborOctantMasks) {
        return new VoxelSectionSnapshot(
                sectionX,
                sectionY,
                sectionZ,
                worldEpoch,
                generation,
                centerOnlyAir,
                residentCardinalMask,
                authoritativeSkyLight,
                blockStateIds,
                packedLight,
                biomeIds,
                neighborOctantMasks != null ? neighborOctantMasks.clone() : new int[6]);
    }

    private VoxelSectionSnapshot(
            int sectionX,
            int sectionY,
            int sectionZ,
            long worldEpoch,
            long generation,
            boolean centerOnlyAir,
            int residentCardinalMask,
            boolean authoritativeSkyLight,
            int[] blockStateIds,
            byte[] packedLight,
            int[] biomeIds,
            int[] neighborOctantMasks) {
        Objects.requireNonNull(blockStateIds, "blockStateIds");
        Objects.requireNonNull(packedLight, "packedLight");
        Objects.requireNonNull(biomeIds, "biomeIds");
        if (blockStateIds.length != HALO_VOLUME) {
            throw new IllegalArgumentException(
                    "blockStateIds length must be "
                            + HALO_VOLUME
                            + ", got "
                            + blockStateIds.length);
        }
        if (packedLight.length != HALO_VOLUME) {
            throw new IllegalArgumentException(
                    "packedLight length must be " + HALO_VOLUME + ", got " + packedLight.length);
        }
        if (biomeIds.length != HALO_VOLUME) {
            throw new IllegalArgumentException(
                    "biomeIds length must be " + HALO_VOLUME + ", got " + biomeIds.length);
        }
        this.sectionX = sectionX;
        this.sectionY = sectionY;
        this.sectionZ = sectionZ;
        this.worldEpoch = worldEpoch;
        this.generation = generation;
        this.centerOnlyAir = centerOnlyAir;
        this.residentCardinalMask = residentCardinalMask & 0x3F;
        this.authoritativeSkyLight = authoritativeSkyLight;
        this.blockStateIds = blockStateIds;
        this.packedLight = packedLight;
        this.biomeIds = biomeIds;
        if (neighborOctantMasks != null && neighborOctantMasks.length < 6) {
            throw new IllegalArgumentException("neighborOctantMasks must have >= 6 entries");
        }
        this.neighborOctantMasks = neighborOctantMasks;
    }

    /**
     * Maps local halo coordinates {@code lx, ly, lz ∈ [-1, 16]} into flat {@code [0, 5832)} index.
     */
    public static int index(int lx, int ly, int lz) {
        if (lx < -1 || lx > 16 || ly < -1 || ly > 16 || lz < -1 || lz > 16) {
            throw new IndexOutOfBoundsException(
                    "Halo coordinates out of [-1, 16]: (" + lx + ", " + ly + ", " + lz + ")");
        }
        return (ly + 1) * HALO_SLICE + (lz + 1) * HALO_DIM + (lx + 1);
    }

    public int sectionX() {
        return sectionX;
    }

    public int sectionY() {
        return sectionY;
    }

    public int sectionZ() {
        return sectionZ;
    }

    public long worldEpoch() {
        return worldEpoch;
    }

    public long generation() {
        return generation;
    }

    public boolean centerOnlyAir() {
        return centerOnlyAir;
    }

    /** Returns the palette/registry block-state ID at {@code (lx, ly, lz) ∈ [-1, 16]^3}. */
    @Override
    public int blockStateId(int lx, int ly, int lz) {
        return blockStateIds[index(lx, ly, lz)];
    }

    @Override
    public void copyCoreAndCardinalBlockStateIds(int[] outHalo5832) {
        System.arraycopy(blockStateIds, 0, outHalo5832, 0, HALO_VOLUME);
    }

    /**
     * Returns packed {@code (sky << 4) | block} light in {@code [0, 255]} at {@code (lx, ly, lz) ∈
     * [-1, 16]^3}.
     */
    @Override
    public int packedLight(int lx, int ly, int lz) {
        return packedLight[index(lx, ly, lz)] & 0xFF;
    }

    /** Returns sky light {@code [0, 15]} at {@code (lx, ly, lz) ∈ [-1, 16]^3}. */
    public int skyLight(int lx, int ly, int lz) {
        return (packedLight[index(lx, ly, lz)] >>> 4) & 0xF;
    }

    /** Returns block light {@code [0, 15]} at {@code (lx, ly, lz) ∈ [-1, 16]^3}. */
    public int blockLight(int lx, int ly, int lz) {
        return packedLight[index(lx, ly, lz)] & 0xF;
    }

    /** Returns biome ID at {@code (lx, ly, lz) ∈ [-1, 16]^3}. */
    public int biomeId(int lx, int ly, int lz) {
        return biomeIds[index(lx, ly, lz)];
    }

    /**
     * Returns 6-bit mask of resident cardinal neighbor chunks indexed by {@code
     * QuadDirection.dir()}.
     */
    @Override
    public int residentCardinalMask() {
        return residentCardinalMask;
    }

    @Override
    public int neighborOctantFullOpaque8(int dir) {
        if (neighborOctantMasks == null || dir < 0 || dir >= 6) {
            return -1;
        }
        return neighborOctantMasks[dir] & 0xFF;
    }

    /**
     * Returns {@code true} when {@link #packedLight} holds authoritative sky light from a sky-lit
     * dimension.
     */
    @Override
    public boolean hasAuthoritativeSkyLight() {
        return authoritativeSkyLight;
    }

    /**
     * Returns the maximum sky light nibble {@code [0..15]} across interior {@code [0..15]^3} plus
     * {@code +Y} ceiling {@code ly=16}.
     */
    @Override
    public int maxSkyLightWithTopHalo() {
        int maxSky = 0;
        for (int ly = 0; ly <= 16; ly++) {
            int yBase = (ly + 1) * HALO_SLICE;
            for (int lz = 0; lz < 16; lz++) {
                int rowBase = yBase + (lz + 1) * HALO_DIM + 1;
                for (int lx = 0; lx < 16; lx++) {
                    int sky = (packedLight[rowBase + lx] >>> 4) & 0xF;
                    if (sky > maxSky) {
                        maxSky = sky;
                        if (maxSky == 15) {
                            return 15;
                        }
                    }
                }
            }
        }
        return maxSky;
    }
}
