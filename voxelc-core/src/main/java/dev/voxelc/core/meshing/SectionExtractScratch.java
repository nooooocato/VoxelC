package dev.voxelc.core.meshing;

import dev.voxelc.core.layout.QuadDirection;
import java.util.Arrays;

/**
 * Worker-local {@code ~26.8 KB} L2-resident intermediate representation ({@code FR-2}):
 * <ul>
 *   <li>{@code short[5832]} {@link #cellTokens} ({@code 11.7 KB}): packed cell classification / palette tokens;</li>
 *   <li>{@code byte[5832]} {@link #lightGrid} ({@code 5.8 KB}): packed {@code (sky << 4) | block} light halo;</li>
 *   <li>{@code 6 × int[324]} {@link #exposedFaceRows} ({@code 7.8 KB}): {@code 18^3} row-major SWAR exposed-face bitplanes;</li>
 *   <li>{@code long[64]} {@link #brickSolid64} ({@code 512 B}): brick-major {@code 4×4×4} 64-tree solid occupancy;</li>
 *   <li>{@code int[324]} {@link #sliceScratch} ({@code ~1.3 KB}): temporary SWAR row mask + {@code 16×16} greedy slice scratch.</li>
 * </ul>
 */
public final class SectionExtractScratch {

    /** Halo dimension along each axis ({@code [-1..16]} -> {@code 18}). */
    public static final int HALO_DIM = VoxelCoords.PADDED_SIZE;
    /** Number of X-rows per direction ({@code 18 * 18 = 324}). */
    public static final int HALO_SLICE = HALO_DIM * HALO_DIM;
    /** Total padded halo voxels ({@code 18^3 = 5,832}). */
    public static final int HALO_VOLUME = VoxelCoords.PADDED_VOLUME;
    /** Six canonical directions matching {@link QuadDirection#dir()}. */
    public static final int DIR_COUNT = 6;
    /** Bit mask covering interior core X coordinates {@code [0..15]} at bits {@code [1..16]}. */
    public static final int CORE_ROW_MASK = 0x1FFFE;

    // 16-bit packed token flags stored inside cellTokens[idx] (read via & 0xFFFF):
    public static final int FLAG_SOLID_OPAQUE    = 1 << 15;
    public static final int FLAG_AO_SOLID        = 1 << 14;
    public static final int FLAG_LIGHT_BLOCKING  = 1 << 13;
    public static final int FLAG_EMISSIVE_RENDER = 1 << 12;
    public static final int FLAG_STATIC_MODEL    = 1 << 11;
    public static final int FLAG_VOLUMETRIC      = 1 << 10;
    public static final int FLAG_GLASS_FULL_CUBE = 1 << 9;
    public static final int FLAG_BLOCKS_MOTION   = 1 << 8;
    public static final int FLAG_BLOCK_ENTITY    = 1 << 7;
    public static final int FLAG_LIGHT_EMITTING  = 1 << 6;
    public static final int FLAG_FLUID_SOLID_OCC = 1 << 5;
    public static final int FLUID_KIND_SHIFT     = 3;
    public static final int FLUID_KIND_MASK      = 0x3 << FLUID_KIND_SHIFT;
    public static final int CUTOUT_OVR_MASK      = 0x7;

    /** Eight constant 64-bit masks selecting the {@code 2×2×2} {@code 4×4×4} bricks of each {@code 8×8×8} octant. */
    private static final long[] OCTANT_BRICK_MASKS = new long[8];

    static {
        for (int oy = 0; oy < 2; oy++) {
            for (int oz = 0; oz < 2; oz++) {
                for (int ox = 0; ox < 2; ox++) {
                    int oct = (oy << 2) | (oz << 1) | ox;
                    OCTANT_BRICK_MASKS[oct] = 0x0000_0000_0033_0033L << ((oy << 5) | (oz << 3) | (ox << 1));
                }
            }
        }
    }

    /** 11.7 KB: packed per-cell classification flags/tokens over {@code [-1..16]^3}. */
    public final short[] cellTokens = new short[HALO_VOLUME];
    /** 5.8 KB: packed {@code (sky << 4) | block} light halo over {@code [-1..16]^3}. */
    public final byte[] lightGrid = new byte[HALO_VOLUME];
    /** 7.8 KB: {@code 6 × int[324]} SWAR 18-bit X-row exposed-face bitmasks indexed by {@code dir * 324 + row}. */
    public final int[] exposedFaceRows = new int[DIR_COUNT * HALO_SLICE];
    /** 512 B: {@code 4×4×4} brick-major 64-tree of solid opaque voxels inside {@code [0..15]^3}. */
    public final long[] brickSolid64 = new long[64];
    /** 1.3 KB: solid X-row SWAR bitmask during Pass 1, reused as {@code 16×16} greedy slice scratch. */
    public final int[] sliceScratch = new int[HALO_SLICE];

    /** Bit {@code b} is 1 iff brick {@code b} contains at least 1 solid opaque voxel. */
    public long nonEmptyBricks64;
    /** Bit {@code b} is 1 iff all 64 voxels in brick {@code b} are solid opaque. */
    public long fullSolidBricks64;
    /** 8-bit octant opacity certificate derived from {@link #fullSolidBricks64} in 8 constant masks. */
    public byte octantFullOpaque8;
    /** Count of solid opaque voxels inside core {@code [0..15]^3}. */
    public int solidVoxelCount;
    /** Count of core solid opaque voxels buried on all 6 cardinal sides. */
    public int buriedSkippedCount;

    /** Resets all scratch arrays and brick summary scalars with zero heap allocation. */
    public void reset() {
        Arrays.fill(cellTokens, (short) 0);
        Arrays.fill(lightGrid, (byte) 0);
        Arrays.fill(exposedFaceRows, 0);
        Arrays.fill(brickSolid64, 0L);
        Arrays.fill(sliceScratch, 0);
        nonEmptyBricks64 = 0L;
        fullSolidBricks64 = 0L;
        octantFullOpaque8 = 0;
        solidVoxelCount = 0;
        buriedSkippedCount = 0;
    }

    /** Row index in {@code [0, 324)} for {@code y, z ∈ [-1, 16]}. */
    public static int rowIndex(int y, int z) {
        return (y + 1) * HALO_DIM + (z + 1);
    }

    /** Brick index in {@code [0, 64)} for brick coordinates {@code bx, by, bz ∈ [0, 3]}. */
    public static int brickIndex(int bx, int by, int bz) {
        return (by << 4) | (bz << 2) | bx;
    }

    /** Records a solid opaque voxel at {@code (x, y, z) ∈ [-1, 16]^3} into the SWAR row bitmask. */
    public void markSolidInRow(int x, int y, int z) {
        sliceScratch[rowIndex(y, z)] |= 1 << (x + 1);
    }

    /** Convenience adapter populating {@link #sliceScratch} from a {@code boolean[5832]} array and running SWAR + brick packing. */
    public void packFromSolidBooleans(boolean[] solidOpaque) {
        Arrays.fill(sliceScratch, 0);
        for (int y = -1; y <= 16; y++) {
            int yBase = (y + 1) * HALO_SLICE;
            int rowBase = (y + 1) * HALO_DIM;
            for (int z = -1; z <= 16; z++) {
                int cellBase = yBase + (z + 1) * HALO_DIM;
                int mask = 0;
                for (int b = 0; b < HALO_DIM; b++) {
                    if (solidOpaque[cellBase + b]) {
                        mask |= (1 << b);
                    }
                }
                sliceScratch[rowBase + (z + 1)] = mask;
            }
        }
        computeSwarAndBricks();
    }

    /**
     * Derives all {@code 6 × int[324]} SWAR exposed-face masks, {@code brickSolid64},
     * {@link #nonEmptyBricks64}, {@link #fullSolidBricks64}, {@link #octantFullOpaque8},
     * {@link #solidVoxelCount}, and {@link #buriedSkippedCount} from {@link #sliceScratch} X-rows.
     */
    public void computeSwarAndBricks() {
        Arrays.fill(brickSolid64, 0L);
        int solidCount = 0;
        int buriedCount = 0;
        int[] solidRows = this.sliceScratch;

        for (int y = 0; y < 16; y++) {
            int by = y >>> 2;
            int lyShift = (y & 3) << 4;
            int rowY = (y + 1) * HALO_DIM;
            for (int z = 0; z < 16; z++) {
                int row = rowY + (z + 1);
                int center = solidRows[row];
                int core = center & CORE_ROW_MASK;
                if (core == 0) {
                    exposedFaceRows[row] = 0;
                    exposedFaceRows[HALO_SLICE + row] = 0;
                    exposedFaceRows[2 * HALO_SLICE + row] = 0;
                    exposedFaceRows[3 * HALO_SLICE + row] = 0;
                    exposedFaceRows[4 * HALO_SLICE + row] = 0;
                    exposedFaceRows[5 * HALO_SLICE + row] = 0;
                    continue;
                }
                int upY = solidRows[row + HALO_DIM];
                int downY = solidRows[row - HALO_DIM];
                int southZ = solidRows[row + 1];
                int northZ = solidRows[row - 1];

                exposedFaceRows[row] = core & ~(center >>> 1);                  // dir 0: +X (EAST)
                exposedFaceRows[HALO_SLICE + row] = core & ~(center << 1);      // dir 1: -X (WEST)
                exposedFaceRows[2 * HALO_SLICE + row] = core & ~upY;            // dir 2: +Y (UP)
                exposedFaceRows[3 * HALO_SLICE + row] = core & ~downY;          // dir 3: -Y (DOWN)
                exposedFaceRows[4 * HALO_SLICE + row] = core & ~southZ;         // dir 4: +Z (SOUTH)
                exposedFaceRows[5 * HALO_SLICE + row] = core & ~northZ;         // dir 5: -Z (NORTH)

                int nibbles = core >>> 1;
                solidCount += Integer.bitCount(nibbles);
                int buriedRow = core & (center >>> 1) & (center << 1) & upY & downY & southZ & northZ;
                buriedCount += Integer.bitCount(buriedRow);

                int brickBase = (by << 4) | ((z >>> 2) << 2);
                int inBrickShift = lyShift | ((z & 3) << 2);
                for (int bx = 0; bx < 4; bx++) {
                    long nib = (nibbles >>> (bx << 2)) & 0xFL;
                    if (nib != 0L) {
                        brickSolid64[brickBase | bx] |= (nib << inBrickShift);
                    }
                }
            }
        }

        long nonEmpty = 0L;
        long fullSolid = 0L;
        for (int b = 0; b < 64; b++) {
            long bits = brickSolid64[b];
            long bit = 1L << b;
            if (bits != 0L) {
                nonEmpty |= bit;
                if (bits == -1L) {
                    fullSolid |= bit;
                }
            }
        }
        this.nonEmptyBricks64 = nonEmpty;
        this.fullSolidBricks64 = fullSolid;
        this.octantFullOpaque8 = deriveOctantFullOpaque8(fullSolid);
        this.solidVoxelCount = solidCount;
        this.buriedSkippedCount = buriedCount;
    }

    /** Derives the 8-bit {@code octantFullOpaque8} certificate in 8 constant masks from {@link #fullSolidBricks64}. */
    public static byte deriveOctantFullOpaque8(long fullSolidBricks64) {
        int mask = 0;
        for (int oct = 0; oct < 8; oct++) {
            long om = OCTANT_BRICK_MASKS[oct];
            if ((fullSolidBricks64 & om) == om) {
                mask |= (1 << oct);
            }
        }
        return (byte) mask;
    }

    /** Returns {@code true} iff core voxel {@code (x, y, z)} has an exposed solid face toward {@code dir ∈ [0..5]}. */
    public boolean isFaceExposed(int dir, int x, int y, int z) {
        return (exposedFaceRows[dir * HALO_SLICE + rowIndex(y, z)] & (1 << (x + 1))) != 0;
    }

    /** Returns the 16-bit exposed-face X-row mask ({@code bit x ∈ [0..15]}) for {@code dir}, {@code y}, {@code z}. */
    public int exposedRowMask16(int dir, int y, int z) {
        return (exposedFaceRows[dir * HALO_SLICE + rowIndex(y, z)] >>> 1) & 0xFFFF;
    }

    /** Returns {@code true} iff brick {@code brickIdx ∈ [0, 64)} contains zero solid opaque voxels. */
    public boolean isBrickEmpty(int brickIdx) {
        return (nonEmptyBricks64 & (1L << brickIdx)) == 0L;
    }

    /** Returns {@code true} iff all 64 voxels in brick {@code brickIdx ∈ [0, 64)} are solid opaque. */
    public boolean isBrickFullSolid(int brickIdx) {
        return (fullSolidBricks64 & (1L << brickIdx)) != 0L;
    }

    /** Packs {@link #brickSolid64} into a {@code 64}-word {@code uint2} / {@code long[64]} {@code SectionMeta} / {@code P6} occupancy bitmap. */
    public void copyBricksInto(long[] outBitmap64) {
        System.arraycopy(brickSolid64, 0, outBitmap64, 0, 64);
    }

    /** Total heap footprint of this scratch object's primitive buffers in bytes (~27 KB L2-resident). */
    public int residentByteFootprint() {
        return cellTokens.length * Short.BYTES
                + lightGrid.length * Byte.BYTES
                + exposedFaceRows.length * Integer.BYTES
                + brickSolid64.length * Long.BYTES
                + sliceScratch.length * Integer.BYTES;
    }
}
