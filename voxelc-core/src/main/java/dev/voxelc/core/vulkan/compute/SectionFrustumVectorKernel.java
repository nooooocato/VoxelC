package dev.voxelc.core.vulkan.compute;

import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Explicit JDK 25 Vector API batch frustum-AABB culling kernel (4/8/16-wide hardware SIMD FMA).
 *
 * <p>Evaluates 6 camera-relative frustum planes across {@link FloatVector#SPECIES_PREFERRED}
 * sections simultaneously using branchless plane-normal p-vertex selection and hardware FMA ({@code
 * vfmadd231ps} on AVX2/AVX-512, {@code fmla} on ARM NEON).
 */
final class SectionFrustumVectorKernel {

    private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_PREFERRED;
    private static final int LANES = SPECIES.length();

    private SectionFrustumVectorKernel() {}

    /**
     * Filters {@code count} camera-relative section AABBs ({@code [min, min+16]}) against the 6
     * frustum planes and appends intersecting {@code candidateSlots} into {@code outSlots} starting
     * at {@code outOffset}.
     *
     * @return updated output write cursor ({@code <= outSlots.length})
     */
    static int filterIntersectingBatch(
            float[] frustumPlanes,
            float[] minX,
            float[] minY,
            float[] minZ,
            int[] candidateSlots,
            int count,
            int[] outSlots,
            int outOffset) {
        int out = outOffset;
        int outLimit = outSlots.length;
        int i = 0;
        int upperBound = SPECIES.loopBound(count);

        if (upperBound > 0 && out < outLimit) {
            // Fold +16m p-vertex extent into plane d once so the inner loop has zero FloatVector
            // phi-nodes
            // and stays strictly within x86-64 YMM register budget (preventing C2 FloatVector heap
            // boxing).
            float nx0 = frustumPlanes[0], ny0 = frustumPlanes[1], nz0 = frustumPlanes[2];
            float d0 =
                    frustumPlanes[3]
                            + (nx0 > 0.0f ? nx0 * 16.0f : 0.0f)
                            + (ny0 > 0.0f ? ny0 * 16.0f : 0.0f)
                            + (nz0 > 0.0f ? nz0 * 16.0f : 0.0f);
            float nx1 = frustumPlanes[4], ny1 = frustumPlanes[5], nz1 = frustumPlanes[6];
            float d1 =
                    frustumPlanes[7]
                            + (nx1 > 0.0f ? nx1 * 16.0f : 0.0f)
                            + (ny1 > 0.0f ? ny1 * 16.0f : 0.0f)
                            + (nz1 > 0.0f ? nz1 * 16.0f : 0.0f);
            float nx2 = frustumPlanes[8], ny2 = frustumPlanes[9], nz2 = frustumPlanes[10];
            float d2 =
                    frustumPlanes[11]
                            + (nx2 > 0.0f ? nx2 * 16.0f : 0.0f)
                            + (ny2 > 0.0f ? ny2 * 16.0f : 0.0f)
                            + (nz2 > 0.0f ? nz2 * 16.0f : 0.0f);
            float nx3 = frustumPlanes[12], ny3 = frustumPlanes[13], nz3 = frustumPlanes[14];
            float d3 =
                    frustumPlanes[15]
                            + (nx3 > 0.0f ? nx3 * 16.0f : 0.0f)
                            + (ny3 > 0.0f ? ny3 * 16.0f : 0.0f)
                            + (nz3 > 0.0f ? nz3 * 16.0f : 0.0f);
            float nx4 = frustumPlanes[16], ny4 = frustumPlanes[17], nz4 = frustumPlanes[18];
            float d4 =
                    frustumPlanes[19]
                            + (nx4 > 0.0f ? nx4 * 16.0f : 0.0f)
                            + (ny4 > 0.0f ? ny4 * 16.0f : 0.0f)
                            + (nz4 > 0.0f ? nz4 * 16.0f : 0.0f);
            float nx5 = frustumPlanes[20], ny5 = frustumPlanes[21], nz5 = frustumPlanes[22];
            float d5 =
                    frustumPlanes[23]
                            + (nx5 > 0.0f ? nx5 * 16.0f : 0.0f)
                            + (ny5 > 0.0f ? ny5 * 16.0f : 0.0f)
                            + (nz5 > 0.0f ? nz5 * 16.0f : 0.0f);

            for (; i < upperBound && out < outLimit; i += LANES) {
                FloatVector vx = FloatVector.fromArray(SPECIES, minX, i);
                FloatVector vy = FloatVector.fromArray(SPECIES, minY, i);
                FloatVector vz = FloatVector.fromArray(SPECIES, minZ, i);

                VectorMask<Float> alive =
                        vx.mul(nx0)
                                .add(vy.mul(ny0))
                                .add(vz.fma(nz0, d0))
                                .compare(VectorOperators.GE, 0.0f);
                alive =
                        alive.and(
                                vx.mul(nx1)
                                        .add(vy.mul(ny1))
                                        .add(vz.fma(nz1, d1))
                                        .compare(VectorOperators.GE, 0.0f));
                alive =
                        alive.and(
                                vx.mul(nx2)
                                        .add(vy.mul(ny2))
                                        .add(vz.fma(nz2, d2))
                                        .compare(VectorOperators.GE, 0.0f));
                alive =
                        alive.and(
                                vx.mul(nx3)
                                        .add(vy.mul(ny3))
                                        .add(vz.fma(nz3, d3))
                                        .compare(VectorOperators.GE, 0.0f));
                alive =
                        alive.and(
                                vx.mul(nx4)
                                        .add(vy.mul(ny4))
                                        .add(vz.fma(nz4, d4))
                                        .compare(VectorOperators.GE, 0.0f));
                alive =
                        alive.and(
                                vx.mul(nx5)
                                        .add(vy.mul(ny5))
                                        .add(vz.fma(nz5, d5))
                                        .compare(VectorOperators.GE, 0.0f));

                long maskBits = alive.toLong();
                while (maskBits != 0L && out < outLimit) {
                    int lane = Long.numberOfTrailingZeros(maskBits);
                    outSlots[out++] = candidateSlots[i + lane];
                    maskBits &= (maskBits - 1L);
                }
            }
        }

        // Scalar tail for remaining < LANES candidates.
        for (; i < count && out < outLimit; i++) {
            if (SectionFrustumCuller.intersectsRelativeBox(
                    frustumPlanes, minX[i], minY[i], minZ[i])) {
                outSlots[out++] = candidateSlots[i];
            }
        }
        return out;
    }
}
