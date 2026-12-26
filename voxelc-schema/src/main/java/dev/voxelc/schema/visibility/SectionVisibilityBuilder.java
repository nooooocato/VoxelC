package dev.voxelc.schema.visibility;

import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.VoxelCoords;
import dev.voxelc.schema.simd.VectorApiSupport;
import java.util.Arrays;
import java.util.Objects;

/**
 * Pure {@code voxelc-core} 15-bit 6-face section visibility graph builder (FR-4.1).
 *
 * <p>Computes the symmetric {@code C(6, 2) = 15}-bit face-to-face connectivity mask from a
 * section's {@code solidOpaque[18^3]} array using a zero-allocation {@link ThreadLocal} flood-fill
 * scratch buffer (~5–15 us on complex cave sections, O(1) on empty or solid-filled sections).
 *
 * <p>Face indices follow {@link QuadDirection}: {@code 0=EAST (+X), 1=WEST (-X), 2=UP (+Y), 3=DOWN
 * (-Y), 4=SOUTH (+Z), 5=NORTH (-Z)}.
 */
public final class SectionVisibilityBuilder {

    /** All 15 unordered face pairs mutually visible. */
    public static final short ALL_VISIBLE = 0x7FFF;

    /** No face pair mutually visible (fully occluded section). */
    public static final short NONE_VISIBLE = 0;

    private static final int FACE_COUNT = 6;
    private static final int SIZE = VoxelCoords.SECTION_SIZE;
    private static final int CORE_VOLUME = VoxelCoords.CORE_VOLUME;
    private static final int WORDS =
            CORE_VOLUME >>> 6; // 64 longs = 512 bytes (4 Z-rows of 16 X-bits per word)

    /** Minimum solid-block vertex cut required to separate any two faces of a 16x16x16 cube. */
    private static final int MIN_CUT_SOLID_VOXELS = SIZE * SIZE;

    private static final long EAST_MASK = 0x8000_8000_8000_8000L;
    private static final long WEST_MASK = 0x0001_0001_0001_0001L;
    private static final long SOUTH_ROW_MASK = 0xFFFF_0000_0000_0000L;
    private static final long NORTH_ROW_MASK = 0x0000_0000_0000_FFFFL;

    private static final int[][] PAIR_BIT = buildPairBitTable();
    private static final long[] BOUNDARY_MASK = buildBoundaryMask();

    /** Compact 1 KB (16 cache-line) L1-resident SWAR flood-fill scratch buffer. */
    private static final class FloodScratch {
        final long[] open = new long[WORDS];
        final long[] comp = new long[WORDS];
    }

    private static final ThreadLocal<FloodScratch> SCRATCH =
            ThreadLocal.withInitial(FloodScratch::new);

    private SectionVisibilityBuilder() {}

    private static int[][] buildPairBitTable() {
        int[][] table = new int[FACE_COUNT][FACE_COUNT];
        int bit = 0;
        for (int a = 0; a < FACE_COUNT; a++) {
            for (int b = a + 1; b < FACE_COUNT; b++) {
                int mask = 1 << bit++;
                table[a][b] = mask;
                table[b][a] = mask;
            }
        }
        return table;
    }

    private static long[] buildBoundaryMask() {
        long[] mask = new long[WORDS];
        for (int w = 0; w < WORDS; w++) {
            int y = w >>> 2;
            int zGroup = w & 3;
            long m = EAST_MASK | WEST_MASK;
            if (y == 0 || y == 15) {
                m = -1L;
            } else {
                if (zGroup == 0) {
                    m |= NORTH_ROW_MASK;
                }
                if (zGroup == 3) {
                    m |= SOUTH_ROW_MASK;
                }
            }
            mask[w] = m;
        }
        return mask;
    }

    /**
     * Returns the canonical opposite face index ({@code 0<->1, 2<->3, 4<->5}).
     *
     * @param face direction index in {@code [0, 5]}
     * @return opposite direction index
     */
    public static int oppositeFace(int face) {
        return face ^ 1;
    }

    /**
     * Returns whether a ray entering through {@code fromFace} can exit through {@code toFace}
     * according to the 15-bit symmetric {@code visibilityMask}.
     *
     * @param visibilityMask 15-bit section visibility mask
     * @param fromFace entry face index in {@code [0, 5]}
     * @param toFace exit face index in {@code [0, 5]}
     * @return {@code true} if {@code fromFace == toFace} or the pair bit is set
     */
    public static boolean canSeeThrough(short visibilityMask, int fromFace, int toFace) {
        if (fromFace == toFace) {
            return true;
        }
        return (visibilityMask & PAIR_BIT[fromFace][toFace]) != 0;
    }

    /**
     * Computes the 15-bit 6-face visibility mask from a padded {@code 18^3} {@code solidOpaque}
     * array.
     *
     * @param solidOpaque18x18x18 padded solid-opaque voxel flags ({@code length >= 5,832})
     * @return 15-bit symmetric visibility mask
     */
    public static short build(boolean[] solidOpaque18x18x18) {
        Objects.requireNonNull(solidOpaque18x18x18, "solidOpaque18x18x18");
        int solidCount = 0;
        for (int y = 0; y < SIZE; y++) {
            int py = (y + 1) * VoxelCoords.PADDED_SIZE;
            for (int z = 0; z < SIZE; z++) {
                int row = (py + (z + 1)) * VoxelCoords.PADDED_SIZE + 1;
                for (int x = 0; x < SIZE; x++) {
                    if (solidOpaque18x18x18[row + x]) {
                        solidCount++;
                    }
                }
            }
        }
        return build(solidOpaque18x18x18, solidCount);
    }

    /**
     * Computes the 15-bit 6-face visibility mask from {@code solidOpaque18x18x18} using a
     * pre-counted {@code solidVoxelCount} to enable O(1) fast paths for empty/sparse and completely
     * solid sections.
     *
     * @param solidOpaque18x18x18 padded solid-opaque voxel flags ({@code length >= 5,832})
     * @param solidVoxelCount number of solid opaque voxels in the {@code 16^3} core
     * @return 15-bit symmetric visibility mask
     */
    public static short build(boolean[] solidOpaque18x18x18, int solidVoxelCount) {
        Objects.requireNonNull(solidOpaque18x18x18, "solidOpaque18x18x18");
        if (solidOpaque18x18x18.length < VoxelCoords.PADDED_VOLUME) {
            throw new IllegalArgumentException(
                    "solidOpaque length must be >= "
                            + VoxelCoords.PADDED_VOLUME
                            + ", got "
                            + solidOpaque18x18x18.length);
        }
        if (solidVoxelCount < MIN_CUT_SOLID_VOXELS) {
            return ALL_VISIBLE;
        }
        if (solidVoxelCount >= CORE_VOLUME) {
            return NONE_VISIBLE;
        }

        FloodScratch scratch = SCRATCH.get();
        long[] open = scratch.open;

        // Pack 16x16x16 non-solid voxels into 64 longs (512 bytes, 4 Z-rows of 16 X-bits per word).
        for (int y = 0; y < SIZE; y++) {
            int py = (y + 1) * VoxelCoords.PADDED_SIZE;
            int wBase = y << 2;
            for (int zg = 0; zg < 4; zg++) {
                long word = 0L;
                int z0 = zg << 2;
                for (int dz = 0; dz < 4; dz++) {
                    int row = (py + (z0 + dz + 1)) * VoxelCoords.PADDED_SIZE + 1;
                    int bits16 = 0;
                    for (int x = 0; x < SIZE; x++) {
                        if (!solidOpaque18x18x18[row + x]) {
                            bits16 |= (1 << x);
                        }
                    }
                    word |= ((long) bits16) << (dz << 4);
                }
                open[wBase + zg] = word;
            }
        }

        return floodOpenBitset(open, scratch.comp, true);
    }

    /**
     * Computes the unified {@code C(6,2)} 15-bit visibility mask for a coarse macro cell grid
     * ({@code cellsPerAxis ∈ {2, 4, 8, 16}}, e.g. {@code 8^3} for {@code LOD 1}) using the shared
     * 512-byte SWAR flood-fill kernel.
     */
    public static short buildFromCellOpaque(int cellsPerAxis, boolean[] cellOpaque) {
        Objects.requireNonNull(cellOpaque, "cellOpaque");
        if (cellsPerAxis <= 0 || (16 % cellsPerAxis) != 0) {
            throw new IllegalArgumentException("Unsupported cellsPerAxis=" + cellsPerAxis);
        }
        int cellDim = 16 / cellsPerAxis;
        int totalCells = cellsPerAxis * cellsPerAxis * cellsPerAxis;
        int opaqueCount = 0;
        for (int i = 0; i < totalCells; i++) {
            if (cellOpaque[i]) {
                opaqueCount++;
            }
        }
        if (opaqueCount == 0) {
            return ALL_VISIBLE;
        }
        if (opaqueCount >= totalCells) {
            return NONE_VISIBLE;
        }

        FloodScratch scratch = SCRATCH.get();
        long[] open = scratch.open;
        Arrays.fill(open, 0L);
        int cellXMask = (1 << cellDim) - 1;
        for (int my = 0; my < cellsPerAxis; my++) {
            int y0 = my * cellDim;
            for (int mz = 0; mz < cellsPerAxis; mz++) {
                int z0 = mz * cellDim;
                int rowBase = (my * cellsPerAxis + mz) * cellsPerAxis;
                for (int mx = 0; mx < cellsPerAxis; mx++) {
                    if (cellOpaque[rowBase + mx]) {
                        continue;
                    }
                    int xBits = cellXMask << (mx * cellDim);
                    for (int dy = 0; dy < cellDim; dy++) {
                        int yBase = (y0 + dy) << 2;
                        for (int dz = 0; dz < cellDim; dz++) {
                            int z = z0 + dz;
                            open[yBase + (z >>> 2)] |= ((long) xBits) << ((z & 3) << 4);
                        }
                    }
                }
            }
        }
        return floodOpenBitset(open, scratch.comp, false);
    }

    private static short floodOpenBitset(long[] open, long[] comp, boolean allowVectorKernel) {
        int resultMask = 0;
        boolean useVectorApi = allowVectorKernel && VectorApiSupport.isAvailable();
        for (int w = 0; w < WORDS; w++) {
            long boundaryOpen = open[w] & BOUNDARY_MASK[w];
            while (boundaryOpen != 0L) {
                long seedBit = boundaryOpen & -boundaryOpen;
                int touchedFaces =
                        useVectorApi
                                ? SectionVisibilityVectorKernel.floodComponent(
                                        w, seedBit, open, comp)
                                : floodComponentSwar(w, seedBit, open, comp);
                resultMask |= faceMaskToPairMask(touchedFaces);
                if (resultMask == ALL_VISIBLE) {
                    return ALL_VISIBLE;
                }
                boundaryOpen = open[w] & BOUNDARY_MASK[w];
            }
        }
        return (short) resultMask;
    }

    /**
     * 64-voxel-wide SWAR bit-parallel flood fill inside the 512-byte {@code comp[64]} bitmap.
     * Alternates forward and backward sweeps across {@code 0..63} so propagation converges in a
     * handful of branchless cache-resident passes.
     */
    private static int floodComponentSwar(int seedWord, long seedBit, long[] open, long[] comp) {
        Arrays.fill(comp, 0L);
        comp[seedWord] = seedBit;

        boolean changed = true;
        while (changed) {
            changed = false;
            for (int w = 0; w < WORDS; w++) {
                long o = open[w];
                if (o == 0L) {
                    continue;
                }
                long next = dilateWord(w, comp) & o;
                if (next != comp[w]) {
                    comp[w] = next;
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
            changed = false;
            for (int w = WORDS - 1; w >= 0; w--) {
                long o = open[w];
                if (o == 0L) {
                    continue;
                }
                long next = dilateWord(w, comp) & o;
                if (next != comp[w]) {
                    comp[w] = next;
                    changed = true;
                }
            }
        }

        long anyEast = 0L;
        long anyWest = 0L;
        long anyUp = 0L;
        long anyDown = 0L;
        long anySouth = 0L;
        long anyNorth = 0L;

        for (int w = 0; w < WORDS; w++) {
            long c = comp[w];
            if (c == 0L) {
                continue;
            }
            open[w] &= ~c;
            anyEast |= c & EAST_MASK;
            anyWest |= c & WEST_MASK;
            if (w >= 60) {
                anyUp |= c;
            }
            if (w < 4) {
                anyDown |= c;
            }
            int zGroup = w & 3;
            if (zGroup == 3) {
                anySouth |= c & SOUTH_ROW_MASK;
            }
            if (zGroup == 0) {
                anyNorth |= c & NORTH_ROW_MASK;
            }
        }

        int touched = 0;
        if (anyEast != 0L) {
            touched |= (1 << 0);
        }
        if (anyWest != 0L) {
            touched |= (1 << 1);
        }
        if (anyUp != 0L) {
            touched |= (1 << 2);
        }
        if (anyDown != 0L) {
            touched |= (1 << 3);
        }
        if (anySouth != 0L) {
            touched |= (1 << 4);
        }
        if (anyNorth != 0L) {
            touched |= (1 << 5);
        }
        return touched;
    }

    private static long dilateWord(int w, long[] comp) {
        long v = comp[w];
        // Intra-word X (±1 within each 16-bit lane) and Z (±16 bits across the 4 Z-rows)
        long spread =
                v | ((v & ~EAST_MASK) << 1) | ((v & ~WEST_MASK) >>> 1) | (v << 16) | (v >>> 16);
        int zGroup = w & 3;
        if (zGroup > 0) {
            spread |= comp[w - 1] >>> 48;
        }
        if (zGroup < 3) {
            spread |= comp[w + 1] << 48;
        }
        if (w >= 4) {
            spread |= comp[w - 4];
        }
        if (w < WORDS - 4) {
            spread |= comp[w + 4];
        }
        return spread;
    }

    private static int faceMaskToPairMask(int touchedFaces) {
        if (Integer.bitCount(touchedFaces) < 2) {
            return 0;
        }
        int pairMask = 0;
        for (int a = 0; a < FACE_COUNT; a++) {
            if ((touchedFaces & (1 << a)) == 0) {
                continue;
            }
            for (int b = a + 1; b < FACE_COUNT; b++) {
                if ((touchedFaces & (1 << b)) != 0) {
                    pairMask |= PAIR_BIT[a][b];
                }
            }
        }
        return pairMask;
    }
}
