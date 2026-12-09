package dev.voxelc.core.vulkan.compute;

import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Explicit JDK 25 Vector API batch frustum-AABB culling kernel (4/8/16-wide hardware SIMD FMA).
 *
 * <p>Evaluates 6 camera-relative frustum planes across {@link FloatVector#SPECIES_PREFERRED}
 * sections simultaneously using branchless plane-normal p-vertex selection and hardware FMA
 * ({@code vfmadd231ps} on AVX2/AVX-512, {@code fmla} on ARM NEON).
 */
final class SectionFrustumVectorKernel {

    private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_PREFERRED;
    private static final int LANES = SPECIES.length();
    private static final FloatVector SIXTEEN = FloatVector.broadcast(SPECIES, 16.0f);

    private SectionFrustumVectorKernel() {
    }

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
            int outOffset
    ) {
        int out = outOffset;
        int outLimit = outSlots.length;
        int i = 0;
        int upperBound = SPECIES.loopBound(count);

        if (upperBound > 0 && out < outLimit) {
            float nx0 = frustumPlanes[0], ny0 = frustumPlanes[1], nz0 = frustumPlanes[2], d0 = frustumPlanes[3];
            float nx1 = frustumPlanes[4], ny1 = frustumPlanes[5], nz1 = frustumPlanes[6], d1 = frustumPlanes[7];
            float nx2 = frustumPlanes[8], ny2 = frustumPlanes[9], nz2 = frustumPlanes[10], d2 = frustumPlanes[11];
            float nx3 = frustumPlanes[12], ny3 = frustumPlanes[13], nz3 = frustumPlanes[14], d3 = frustumPlanes[15];
            float nx4 = frustumPlanes[16], ny4 = frustumPlanes[17], nz4 = frustumPlanes[18], d4 = frustumPlanes[19];
            float nx5 = frustumPlanes[20], ny5 = frustumPlanes[21], nz5 = frustumPlanes[22], d5 = frustumPlanes[23];

            FloatVector vNx0 = FloatVector.broadcast(SPECIES, nx0), vNy0 = FloatVector.broadcast(SPECIES, ny0),
                    vNz0 = FloatVector.broadcast(SPECIES, nz0), vD0 = FloatVector.broadcast(SPECIES, d0);
            FloatVector vNx1 = FloatVector.broadcast(SPECIES, nx1), vNy1 = FloatVector.broadcast(SPECIES, ny1),
                    vNz1 = FloatVector.broadcast(SPECIES, nz1), vD1 = FloatVector.broadcast(SPECIES, d1);
            FloatVector vNx2 = FloatVector.broadcast(SPECIES, nx2), vNy2 = FloatVector.broadcast(SPECIES, ny2),
                    vNz2 = FloatVector.broadcast(SPECIES, nz2), vD2 = FloatVector.broadcast(SPECIES, d2);
            FloatVector vNx3 = FloatVector.broadcast(SPECIES, nx3), vNy3 = FloatVector.broadcast(SPECIES, ny3),
                    vNz3 = FloatVector.broadcast(SPECIES, nz3), vD3 = FloatVector.broadcast(SPECIES, d3);
            FloatVector vNx4 = FloatVector.broadcast(SPECIES, nx4), vNy4 = FloatVector.broadcast(SPECIES, ny4),
                    vNz4 = FloatVector.broadcast(SPECIES, nz4), vD4 = FloatVector.broadcast(SPECIES, d4);
            FloatVector vNx5 = FloatVector.broadcast(SPECIES, nx5), vNy5 = FloatVector.broadcast(SPECIES, ny5),
                    vNz5 = FloatVector.broadcast(SPECIES, nz5), vD5 = FloatVector.broadcast(SPECIES, d5);

            boolean px0 = nx0 >= 0.0f, py0 = ny0 >= 0.0f, pz0 = nz0 >= 0.0f;
            boolean px1 = nx1 >= 0.0f, py1 = ny1 >= 0.0f, pz1 = nz1 >= 0.0f;
            boolean px2 = nx2 >= 0.0f, py2 = ny2 >= 0.0f, pz2 = nz2 >= 0.0f;
            boolean px3 = nx3 >= 0.0f, py3 = ny3 >= 0.0f, pz3 = nz3 >= 0.0f;
            boolean px4 = nx4 >= 0.0f, py4 = ny4 >= 0.0f, pz4 = nz4 >= 0.0f;
            boolean px5 = nx5 >= 0.0f, py5 = ny5 >= 0.0f, pz5 = nz5 >= 0.0f;

            for (; i < upperBound && out < outLimit; i += LANES) {
                FloatVector vMinX = FloatVector.fromArray(SPECIES, minX, i);
                FloatVector vMinY = FloatVector.fromArray(SPECIES, minY, i);
                FloatVector vMinZ = FloatVector.fromArray(SPECIES, minZ, i);
                FloatVector vMaxX = vMinX.add(SIXTEEN);
                FloatVector vMaxY = vMinY.add(SIXTEEN);
                FloatVector vMaxZ = vMinZ.add(SIXTEEN);

                VectorMask<Float> alive = (px0 ? vMaxX : vMinX).fma(vNx0,
                        (py0 ? vMaxY : vMinY).fma(vNy0, (pz0 ? vMaxZ : vMinZ).fma(vNz0, vD0)))
                        .compare(VectorOperators.GE, 0.0f);
                if (!alive.anyTrue()) continue;

                alive = alive.and((px1 ? vMaxX : vMinX).fma(vNx1,
                        (py1 ? vMaxY : vMinY).fma(vNy1, (pz1 ? vMaxZ : vMinZ).fma(vNz1, vD1)))
                        .compare(VectorOperators.GE, 0.0f));
                if (!alive.anyTrue()) continue;

                alive = alive.and((px2 ? vMaxX : vMinX).fma(vNx2,
                        (py2 ? vMaxY : vMinY).fma(vNy2, (pz2 ? vMaxZ : vMinZ).fma(vNz2, vD2)))
                        .compare(VectorOperators.GE, 0.0f));
                if (!alive.anyTrue()) continue;

                alive = alive.and((px3 ? vMaxX : vMinX).fma(vNx3,
                        (py3 ? vMaxY : vMinY).fma(vNy3, (pz3 ? vMaxZ : vMinZ).fma(vNz3, vD3)))
                        .compare(VectorOperators.GE, 0.0f));
                if (!alive.anyTrue()) continue;

                alive = alive.and((px4 ? vMaxX : vMinX).fma(vNx4,
                        (py4 ? vMaxY : vMinY).fma(vNy4, (pz4 ? vMaxZ : vMinZ).fma(vNz4, vD4)))
                        .compare(VectorOperators.GE, 0.0f));
                if (!alive.anyTrue()) continue;

                alive = alive.and((px5 ? vMaxX : vMinX).fma(vNx5,
                        (py5 ? vMaxY : vMinY).fma(vNy5, (pz5 ? vMaxZ : vMinZ).fma(vNz5, vD5)))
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
            if (SectionFrustumCuller.intersectsRelativeBox(frustumPlanes, minX[i], minY[i], minZ[i])) {
                outSlots[out++] = candidateSlots[i];
            }
        }
        return out;
    }
}
