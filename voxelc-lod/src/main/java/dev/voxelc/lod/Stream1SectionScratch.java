package dev.voxelc.lod;

import java.util.Arrays;

/**
 * L1-resident zero-allocation scratch workspace for Stream 1 {@code 18^3} SWAR topological
 * classification, Forest 3-Shell erosion, and linear counting-sort bucketing.
 *
 * <p>Core {@code 18^3} SWAR occupancy, canopy, and exterior-air bitsets use {@code 3 x long[92]}
 * ({@code 2,208 B}), keeping hot working set comfortably inside L1 data cache.
 */
public final class Stream1SectionScratch {

    /** Side length of the 1-voxel-padded section neighborhood grid ({@code [-1..16]}). */
    public static final int PADDED_DIM = 18;

    /** Total cells in {@code 18^3} padded grid ({@code 5,832}). */
    public static final int PADDED_VOLUME = PADDED_DIM * PADDED_DIM * PADDED_DIM;

    /** Number of 64-bit words required to pack {@value #PADDED_VOLUME} bits ({@code 92}). */
    public static final int SWAR_WORDS = (PADDED_VOLUME + 63) >>> 6;

    /** Category tag: standard geometry. */
    public static final byte CLASS_DEFAULT = 0;

    /** Category tag: volumetric foliage canopy block eligible for 3-Shell SWAR Early-Z. */
    public static final byte CLASS_CANOPY = 1;

    /** Category tag: interior CUBE_GLASS face culled at M1 while retaining outer shell. */
    public static final byte CLASS_GLASS_INNER = 2;

    /** Category tag: translucent water / fluid surface (M1..M3 survival). */
    public static final byte CLASS_FLUID_TRANSLUCENT = 3;

    /**
     * Category tag: thin sub-block decorative filament subject to &lt;0.35 px cull unless exempt.
     */
    public static final byte CLASS_FILAMENT = 4;

    /**
     * Category tag: STRUCTURAL_LATTICE (bars, panes, chains, grates), exempt from &lt;0.35 px cull.
     */
    public static final byte CLASS_STRUCTURAL_LATTICE = 5;

    /** Category tag: static BlockEntity model eligible for &gt;64 m proxy replacement. */
    public static final byte CLASS_STATIC_BE_PROXY = 6;

    final long[] solidBits = new long[SWAR_WORDS];
    final long[] canopyBits = new long[SWAR_WORDS];
    final long[] exteriorAirBits = new long[SWAR_WORDS];

    final long[] swarBlocked = new long[SWAR_WORDS];
    final long[] swarFrontier = new long[SWAR_WORDS];
    final long[] swarNext = new long[SWAR_WORDS];
    final long[] shell0Bits = new long[SWAR_WORDS];
    final long[] shell1Bits = new long[SWAR_WORDS];
    final long[] shell2Bits = new long[SWAR_WORDS];
    final long[] shell3Bits = new long[SWAR_WORDS];

    /** Creates a reusable {@link Stream1SectionScratch} workspace. */
    public Stream1SectionScratch() {}

    /** Returns the core {@code 3 x long[92]} SWAR bitset footprint in bytes ({@code 2,208 B}). */
    public int coreSwarBitsetBytes() {
        return solidBits.length * Long.BYTES * 3;
    }

    /** Resets all bitsets in preparation for a new section. */
    public void clear() {
        Arrays.fill(solidBits, 0L);
        Arrays.fill(canopyBits, 0L);
        Arrays.fill(exteriorAirBits, 0L);
        Arrays.fill(shell0Bits, 0L);
        Arrays.fill(shell1Bits, 0L);
        Arrays.fill(shell2Bits, 0L);
        Arrays.fill(shell3Bits, 0L);
    }

    /** Marks cell {@code (x, y, z)} in {@code [-1..16]} as solid/occluding. */
    public void setSolid(int x, int y, int z) {
        int idx = paddedIndex(x, y, z);
        if (idx >= 0) {
            solidBits[idx >>> 6] |= 1L << (idx & 63);
        }
    }

    /** Clears solid flag at {@code (x, y, z)} in {@code [-1..16]}. */
    public void clearSolid(int x, int y, int z) {
        int idx = paddedIndex(x, y, z);
        if (idx >= 0) {
            solidBits[idx >>> 6] &= ~(1L << (idx & 63));
        }
    }

    /** Marks cell {@code (x, y, z)} in {@code [-1..16]} as volumetric canopy unless exempt. */
    public void setVolumetricCanopy(int x, int y, int z, boolean exemptVolumetric) {
        if (exemptVolumetric) {
            return;
        }
        int idx = paddedIndex(x, y, z);
        if (idx >= 0) {
            canopyBits[idx >>> 6] |= 1L << (idx & 63);
        }
    }

    static int paddedIndex(int x, int y, int z) {
        int px = x + 1;
        int py = y + 1;
        int pz = z + 1;
        if (px < 0
                || px >= PADDED_DIM
                || py < 0
                || py >= PADDED_DIM
                || pz < 0
                || pz >= PADDED_DIM) {
            return -1;
        }
        return (py * PADDED_DIM + pz) * PADDED_DIM + px;
    }

    static boolean isBitSet(long[] words, int idx) {
        return idx >= 0 && (words[idx >>> 6] & (1L << (idx & 63))) != 0L;
    }
}
