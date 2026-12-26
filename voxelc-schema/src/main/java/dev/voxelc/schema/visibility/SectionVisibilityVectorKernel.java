package dev.voxelc.schema.visibility;

import java.util.Arrays;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorShuffle;
import jdk.incubator.vector.VectorSpecies;

/**
 * Explicit JDK 25 Vector API 256-bit SIMD flood-fill kernel for {@link SectionVisibilityBuilder}.
 *
 * <p>Each 16×16 Y-layer of a section is packed into 4 consecutive {@code long} words (256 bits = 1
 * {@link LongVector#SPECIES_256} AVX2 YMM register). Vertical Y±1 propagation, intra-word X±1 /
 * Z±16 propagation, cross-lane Z±1 boundary shuffles ({@code vpermq}), and face-mask accumulation
 * execute 256 voxels at a time with zero scalar inner loops.
 */
final class SectionVisibilityVectorKernel {

    private static final VectorSpecies<Long> SPECIES = LongVector.SPECIES_256;
    private static final int LAYERS = 16;

    private static final long EAST_MASK = 0x8000_8000_8000_8000L;
    private static final long WEST_MASK = 0x0001_0001_0001_0001L;
    private static final long SOUTH_ROW_MASK = 0xFFFF_0000_0000_0000L;
    private static final long NORTH_ROW_MASK = 0x0000_0000_0000_FFFFL;

    private static final LongVector NOT_EAST = LongVector.broadcast(SPECIES, ~EAST_MASK);
    private static final LongVector NOT_WEST = LongVector.broadcast(SPECIES, ~WEST_MASK);
    private static final LongVector ZERO = LongVector.zero(SPECIES);

    // Cross-lane Z propagation within a 256-bit Y-layer (4 lanes = Z-groups 0..3):
    // lane k receives lane (k-1) >>> 48 (z=3->4, 7->8, 11->12); lane 0 is zeroed.
    private static final VectorShuffle<Long> SHIFT_UP_LANE =
            VectorShuffle.fromValues(SPECIES, 0, 0, 1, 2);
    private static final VectorMask<Long> MASK_UPPER_THREE =
            VectorMask.fromValues(SPECIES, false, true, true, true);
    // lane k receives lane (k+1) << 48 (z=4->3, 8->7, 12->11); lane 3 is zeroed.
    private static final VectorShuffle<Long> SHIFT_DOWN_LANE =
            VectorShuffle.fromValues(SPECIES, 1, 2, 3, 3);
    private static final VectorMask<Long> MASK_LOWER_THREE =
            VectorMask.fromValues(SPECIES, true, true, true, false);

    private SectionVisibilityVectorKernel() {}

    /**
     * Runs 256-voxel-wide SIMD flood fill for one connected component starting at {@code (seedWord,
     * seedBit)}, clears visited bits from {@code open[64]}, and returns the 6-bit touched face
     * mask.
     */
    static int floodComponent(int seedWord, long seedBit, long[] open, long[] comp) {
        Arrays.fill(comp, 0L);
        comp[seedWord] = seedBit;

        boolean changed = true;
        while (changed) {
            changed = false;
            for (int y = 0; y < LAYERS; y++) {
                int base = y << 2;
                LongVector o = LongVector.fromArray(SPECIES, open, base);
                if (o.eq(ZERO).allTrue()) {
                    continue;
                }
                LongVector cur = LongVector.fromArray(SPECIES, comp, base);
                LongVector next = dilateLayer(y, cur, comp).and(o);
                if (!next.eq(cur).allTrue()) {
                    next.intoArray(comp, base);
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
            changed = false;
            for (int y = LAYERS - 1; y >= 0; y--) {
                int base = y << 2;
                LongVector o = LongVector.fromArray(SPECIES, open, base);
                if (o.eq(ZERO).allTrue()) {
                    continue;
                }
                LongVector cur = LongVector.fromArray(SPECIES, comp, base);
                LongVector next = dilateLayer(y, cur, comp).and(o);
                if (!next.eq(cur).allTrue()) {
                    next.intoArray(comp, base);
                    changed = true;
                }
            }
        }

        LongVector anyAcc = ZERO;
        for (int y = 0; y < LAYERS; y++) {
            int base = y << 2;
            LongVector c = LongVector.fromArray(SPECIES, comp, base);
            if (c.eq(ZERO).allTrue()) {
                continue;
            }
            LongVector o = LongVector.fromArray(SPECIES, open, base);
            o.and(c.not()).intoArray(open, base);
            anyAcc = anyAcc.or(c);
        }

        long allLanesOr = anyAcc.reduceLanes(VectorOperators.OR);
        int touched = 0;
        if ((allLanesOr & EAST_MASK) != 0L) {
            touched |= (1 << 0);
        }
        if ((allLanesOr & WEST_MASK) != 0L) {
            touched |= (1 << 1);
        }
        if (!LongVector.fromArray(SPECIES, comp, 60).eq(ZERO).allTrue()) {
            touched |= (1 << 2);
        }
        if (!LongVector.fromArray(SPECIES, comp, 0).eq(ZERO).allTrue()) {
            touched |= (1 << 3);
        }
        if ((anyAcc.lane(3) & SOUTH_ROW_MASK) != 0L) {
            touched |= (1 << 4);
        }
        if ((anyAcc.lane(0) & NORTH_ROW_MASK) != 0L) {
            touched |= (1 << 5);
        }
        return touched;
    }

    private static LongVector dilateLayer(int y, LongVector v, long[] comp) {
        // 256 voxels in parallel: X±1 within 16-bit lanes, Z±1 within 64-bit lanes, Z±1 across lane
        // boundaries.
        LongVector spread =
                v.or(v.and(NOT_EAST).lanewise(VectorOperators.LSHL, 1))
                        .or(v.and(NOT_WEST).lanewise(VectorOperators.LSHR, 1))
                        .or(v.lanewise(VectorOperators.LSHL, 16))
                        .or(v.lanewise(VectorOperators.LSHR, 16))
                        .or(
                                v.lanewise(VectorOperators.LSHR, 48)
                                        .rearrange(SHIFT_UP_LANE, MASK_UPPER_THREE))
                        .or(
                                v.lanewise(VectorOperators.LSHL, 48)
                                        .rearrange(SHIFT_DOWN_LANE, MASK_LOWER_THREE));
        if (y > 0) {
            spread = spread.or(LongVector.fromArray(SPECIES, comp, (y - 1) << 2));
        }
        if (y < LAYERS - 1) {
            spread = spread.or(LongVector.fromArray(SPECIES, comp, (y + 1) << 2));
        }
        return spread;
    }
}
