package dev.voxelc.lod;

/**
 * Pure-Java O(n) zero-allocation topological Stream 1 classifier backed by {@code 18^3} {@code
 * long[92]} SWAR bit-parallel exterior-air flood-fill and conservative 2-shell canopy erosion
 * ({@code [DEC-20261212-01]}).
 */
public final class TopologicalQuadClassifier {

    /** Minimum light emission level exempt from filament/sub-pixel culling and cavity culling. */
    public static final int EMISSIVE_PROTECT_MIN_LIGHT = 4;

    private static final long[] VALID_MASK = new long[Stream1SectionScratch.SWAR_WORDS];
    private static final long[] RIM_MASK = new long[Stream1SectionScratch.SWAR_WORDS];
    private static final long[] EXCLUDE_MIN_X = new long[Stream1SectionScratch.SWAR_WORDS];
    private static final long[] EXCLUDE_MAX_X = new long[Stream1SectionScratch.SWAR_WORDS];
    private static final long[] EXCLUDE_MIN_Z = new long[Stream1SectionScratch.SWAR_WORDS];
    private static final long[] EXCLUDE_MAX_Z = new long[Stream1SectionScratch.SWAR_WORDS];

    static {
        for (int i = 0; i < Stream1SectionScratch.SWAR_WORDS; i++) {
            EXCLUDE_MIN_X[i] = -1L;
            EXCLUDE_MAX_X[i] = -1L;
            EXCLUDE_MIN_Z[i] = -1L;
            EXCLUDE_MAX_Z[i] = -1L;
        }
        int dim = Stream1SectionScratch.PADDED_DIM;
        for (int py = 0; py < dim; py++) {
            for (int pz = 0; pz < dim; pz++) {
                for (int px = 0; px < dim; px++) {
                    int idx = (py * dim + pz) * dim + px;
                    int w = idx >>> 6;
                    long bit = 1L << (idx & 63);
                    VALID_MASK[w] |= bit;
                    if (px == 0
                            || px == dim - 1
                            || py == 0
                            || py == dim - 1
                            || pz == 0
                            || pz == dim - 1) {
                        RIM_MASK[w] |= bit;
                    }
                    if (px == 0) {
                        EXCLUDE_MIN_X[w] &= ~bit;
                    }
                    if (px == dim - 1) {
                        EXCLUDE_MAX_X[w] &= ~bit;
                    }
                    if (pz == 0) {
                        EXCLUDE_MIN_Z[w] &= ~bit;
                    }
                    if (pz == dim - 1) {
                        EXCLUDE_MAX_Z[w] &= ~bit;
                    }
                }
            }
        }
    }

    private TopologicalQuadClassifier() {}

    /** Runs {@code 18^3} 6-connected SWAR exterior-air flood-fill on {@code scratch.solidBits}. */
    public static void floodFillExteriorAir(Stream1SectionScratch scratch) {
        long[] solid = scratch.solidBits;
        long[] ext = scratch.exteriorAirBits;
        long[] blocked = scratch.swarBlocked;
        long[] frontier = scratch.swarFrontier;
        long[] next = scratch.swarNext;

        for (int w = 0; w < Stream1SectionScratch.SWAR_WORDS; w++) {
            long s = solid[w] | ~VALID_MASK[w];
            long seed = RIM_MASK[w] & ~s;
            ext[w] = seed;
            frontier[w] = seed;
            blocked[w] = s | seed;
        }
        while (dilateStep(frontier, blocked, next)) {
            for (int w = 0; w < Stream1SectionScratch.SWAR_WORDS; w++) {
                long f = next[w];
                ext[w] |= f;
                blocked[w] |= f;
                frontier[w] = f;
            }
        }
    }

    /**
     * Returns {@code true} if cell {@code (x, y, z)} in {@code [-1..16]} is exterior-air reachable.
     */
    public static boolean isExteriorReachable(Stream1SectionScratch scratch, int x, int y, int z) {
        return Stream1SectionScratch.isBitSet(
                scratch.exteriorAirBits, Stream1SectionScratch.paddedIndex(x, y, z));
    }

    /**
     * Returns {@code true} if non-solid cell {@code (x, y, z)} is sealed away from exterior air.
     */
    public static boolean isSealedCavityCell(Stream1SectionScratch scratch, int x, int y, int z) {
        int idx = Stream1SectionScratch.paddedIndex(x, y, z);
        if (idx < 0) {
            return false;
        }
        return !Stream1SectionScratch.isBitSet(scratch.solidBits, idx)
                && !Stream1SectionScratch.isBitSet(scratch.exteriorAirBits, idx);
    }

    /**
     * Runs conservative 2-shell {@code 18^3} SWAR canopy erosion ({@code [DEC-20261212-01]}):
     *
     * <ul>
     *   <li>{@code Shell 0}: core canopy voxels adjacent to true non-canopy air ({@code FalseS0 ==
     *       0}).
     *   <li>{@code Shell 1}: core canopy voxels adjacent to {@code Shell 0} OR rim canopy voxels
     *       ({@code RIM_MASK & canopy}, whose unseen neighbor outside {@code 18^3} may be air ->
     *       {@code VoidHoles == 0}).
     *   <li>{@code Shell >= 2}: deep interior canopy statically culled at {@code 0 m}.
     * </ul>
     */
    public static void erodeCanopyTwoShells(Stream1SectionScratch scratch) {
        long[] solid = scratch.solidBits;
        long[] canopy = scratch.canopyBits;
        long[] nonCanopyAir = scratch.swarFrontier;
        long[] invertMask = scratch.swarBlocked;
        for (int w = 0; w < Stream1SectionScratch.SWAR_WORDS; w++) {
            nonCanopyAir[w] = VALID_MASK[w] & ~(solid[w] | canopy[w]);
            invertMask[w] = ~canopy[w] | RIM_MASK[w] | ~VALID_MASK[w];
        }
        dilateStep(nonCanopyAir, invertMask, scratch.shell0Bits);

        long[] shell1Seeds = scratch.swarFrontier;
        for (int w = 0; w < Stream1SectionScratch.SWAR_WORDS; w++) {
            shell1Seeds[w] = scratch.shell0Bits[w] | (RIM_MASK[w] & canopy[w]);
            invertMask[w] = ~canopy[w] | scratch.shell0Bits[w] | RIM_MASK[w] | ~VALID_MASK[w];
        }
        dilateStep(shell1Seeds, invertMask, scratch.shell1Bits);
    }

    /**
     * Runs conservative 4-shell {@code 18^3} SWAR canopy erosion ({@code Shell 0..3}, static cull
     * strictly at {@code depth >= 4}) enabling inside-out solidification ({@code Shell 1} at {@code
     * 44 m} before {@code Shell 0} at {@code 84 m}) while preserving 4-layer close-up volume.
     */
    public static void erodeCanopyFourShells(Stream1SectionScratch scratch) {
        erodeCanopyTwoShells(scratch);
        long[] canopy = scratch.canopyBits;
        long[] invertMask = scratch.swarBlocked;
        for (int w = 0; w < Stream1SectionScratch.SWAR_WORDS; w++) {
            invertMask[w] =
                    ~canopy[w]
                            | scratch.shell0Bits[w]
                            | scratch.shell1Bits[w]
                            | RIM_MASK[w]
                            | ~VALID_MASK[w];
        }
        dilateStep(scratch.shell1Bits, invertMask, scratch.shell2Bits);

        for (int w = 0; w < Stream1SectionScratch.SWAR_WORDS; w++) {
            invertMask[w] =
                    ~canopy[w]
                            | scratch.shell0Bits[w]
                            | scratch.shell1Bits[w]
                            | scratch.shell2Bits[w]
                            | RIM_MASK[w]
                            | ~VALID_MASK[w];
        }
        dilateStep(scratch.shell2Bits, invertMask, scratch.shell3Bits);
    }

    /**
     * Returns SWAR conservative 4-shell canopy depth: {@code 0..3} (active shells) or {@code 4}
     * (deep interior core statically culled at {@code 0 m}).
     */
    public static int canopyFourShellDepth(Stream1SectionScratch scratch, int x, int y, int z) {
        int idx = Stream1SectionScratch.paddedIndex(x, y, z);
        if (idx < 0) {
            return 0;
        }
        if (Stream1SectionScratch.isBitSet(scratch.shell0Bits, idx)) {
            return 0;
        }
        if (Stream1SectionScratch.isBitSet(scratch.shell1Bits, idx)) {
            return 1;
        }
        if (Stream1SectionScratch.isBitSet(scratch.shell2Bits, idx)) {
            return 2;
        }
        if (Stream1SectionScratch.isBitSet(scratch.shell3Bits, idx)) {
            return 3;
        }
        return Stream1SectionScratch.isBitSet(scratch.canopyBits, idx) ? 4 : 0;
    }

    /**
     * Returns {@code true} if cell {@code (x, y, z)} is on the {@code 18^3} halo rim and holds
     * canopy.
     */
    public static boolean isRimCanopy(Stream1SectionScratch scratch, int x, int y, int z) {
        int idx = Stream1SectionScratch.paddedIndex(x, y, z);
        return idx >= 0
                && Stream1SectionScratch.isBitSet(RIM_MASK, idx)
                && Stream1SectionScratch.isBitSet(scratch.canopyBits, idx);
    }

    /** Returns {@code true} if cell {@code (x, y, z)} is a core {@code Shell 0} canopy voxel. */
    public static boolean isCanopyShell0(Stream1SectionScratch scratch, int x, int y, int z) {
        return Stream1SectionScratch.isBitSet(
                scratch.shell0Bits, Stream1SectionScratch.paddedIndex(x, y, z));
    }

    /**
     * Returns {@code true} if cell {@code (x, y, z)} is a core {@code Shell 1} canopy backplate
     * voxel.
     */
    public static boolean isCanopyShell1(Stream1SectionScratch scratch, int x, int y, int z) {
        return Stream1SectionScratch.isBitSet(
                scratch.shell1Bits, Stream1SectionScratch.paddedIndex(x, y, z));
    }

    /**
     * Returns {@code true} if cell {@code (x, y, z)} is a solid opaque occluder in {@code scratch}.
     */
    public static boolean isSolidCell(Stream1SectionScratch scratch, int x, int y, int z) {
        return Stream1SectionScratch.isBitSet(
                scratch.solidBits, Stream1SectionScratch.paddedIndex(x, y, z));
    }

    /**
     * Returns {@code true} if cell {@code (x, y, z)} is a volumetric canopy cell in {@code
     * scratch}.
     */
    public static boolean isCanopyCell(Stream1SectionScratch scratch, int x, int y, int z) {
        return Stream1SectionScratch.isBitSet(
                scratch.canopyBits, Stream1SectionScratch.paddedIndex(x, y, z));
    }

    private static boolean dilateStep(long[] frontier, long[] blocked, long[] nextOut) {
        boolean anyChanged = false;
        int n = Stream1SectionScratch.SWAR_WORDS;
        for (int w = 0; w < n; w++) {
            long curr = frontier[w];
            long prev = w > 0 ? frontier[w - 1] : 0L;
            long nextW = w + 1 < n ? frontier[w + 1] : 0L;
            long xPlus = ((curr << 1) | (prev >>> 63)) & EXCLUDE_MIN_X[w];
            long xMinus = ((curr >>> 1) | (nextW << 63)) & EXCLUDE_MAX_X[w];
            long zPlus = ((curr << 18) | (prev >>> 46)) & EXCLUDE_MIN_Z[w];
            long zMinus = ((curr >>> 18) | (nextW << 46)) & EXCLUDE_MAX_Z[w];
            long yPlus =
                    (w >= 5 ? (frontier[w - 5] << 4) : 0L)
                            | (w >= 6 ? (frontier[w - 6] >>> 60) : 0L);
            long yMinus =
                    (w + 5 < n ? (frontier[w + 5] >>> 4) : 0L)
                            | (w + 6 < n ? (frontier[w + 6] << 60) : 0L);
            long grown =
                    (xPlus | xMinus | zPlus | zMinus | yPlus | yMinus)
                            & VALID_MASK[w]
                            & ~blocked[w];
            nextOut[w] = grown;
            if (grown != 0L) {
                anyChanged = true;
            }
        }
        return anyChanged;
    }
}
