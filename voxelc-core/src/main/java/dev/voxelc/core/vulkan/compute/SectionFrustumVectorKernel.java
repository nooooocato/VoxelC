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

        for (; i < upperBound && out < outLimit; i += LANES) {
            FloatVector vMinX = FloatVector.fromArray(SPECIES, minX, i);
            FloatVector vMinY = FloatVector.fromArray(SPECIES, minY, i);
            FloatVector vMinZ = FloatVector.fromArray(SPECIES, minZ, i);
            FloatVector vMaxX = vMinX.add(SIXTEEN);
            FloatVector vMaxY = vMinY.add(SIXTEEN);
            FloatVector vMaxZ = vMinZ.add(SIXTEEN);

            VectorMask<Float> alive = SPECIES.maskAll(true);
            for (int p = 0; p < 6; p++) {
                int base = p << 2;
                float nx = frustumPlanes[base];
                float ny = frustumPlanes[base + 1];
                float nz = frustumPlanes[base + 2];
                float d = frustumPlanes[base + 3];

                FloatVector px = nx >= 0.0f ? vMaxX : vMinX;
                FloatVector py = ny >= 0.0f ? vMaxY : vMinY;
                FloatVector pz = nz >= 0.0f ? vMaxZ : vMinZ;

                FloatVector dot = px.fma(
                        FloatVector.broadcast(SPECIES, nx),
                        py.fma(FloatVector.broadcast(SPECIES, ny), pz.fma(nz, d)));
                alive = alive.and(dot.compare(VectorOperators.GE, 0.0f));
                if (!alive.anyTrue()) {
                    break;
                }
            }

            long maskBits = alive.toLong();
            while (maskBits != 0L && out < outLimit) {
                int lane = Long.numberOfTrailingZeros(maskBits);
                outSlots[out++] = candidateSlots[i + lane];
                maskBits &= (maskBits - 1L);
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
