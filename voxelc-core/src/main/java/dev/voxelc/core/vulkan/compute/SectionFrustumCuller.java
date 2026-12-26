package dev.voxelc.core.vulkan.compute;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.simd.VectorApiSupport;
import java.util.Objects;

/**
 * Pure-Java 6-plane frustum-AABB intersection helper matching {@code
 * quad_math.slang:intersectsFrustumAabb}. Evaluates camera-relative section bounding boxes {@code
 * [sx*16 - camX, sx*16 + 16 - camX]} against the 6 Reversed-Z frustum planes stored in {@code
 * FrameUniforms.frustumPlanes} (24 floats).
 */
public final class SectionFrustumCuller {

    /** Expected length of the flattened 6-plane array ({@code 6 * 4 = 24} floats). */
    public static final int FRUSTUM_PLANE_FLOATS = 24;

    private SectionFrustumCuller() {}

    /**
     * Returns {@code true} if the 16×16×16 world section {@code (sx, sy, sz)} intersects the
     * frustum defined by {@code frustumPlanes} around {@code (camBlockX, camBlockY, camBlockZ)}.
     *
     * @param frustumPlanes 24-float array {@code [nx, ny, nz, d] * 6}
     * @param sx section X coordinate
     * @param sy section Y coordinate
     * @param sz section Z coordinate
     * @param camBlockX camera world X in blocks
     * @param camBlockY camera world Y in blocks
     * @param camBlockZ camera world Z in blocks
     * @return {@code true} if the section AABB is inside or intersects all 6 frustum half-spaces
     */
    public static boolean intersectsSection(
            float[] frustumPlanes,
            int sx,
            int sy,
            int sz,
            double camBlockX,
            double camBlockY,
            double camBlockZ) {
        Objects.requireNonNull(frustumPlanes, "frustumPlanes");
        if (frustumPlanes.length < FRUSTUM_PLANE_FLOATS) {
            throw new IllegalArgumentException(
                    "frustumPlanes must have at least "
                            + FRUSTUM_PLANE_FLOATS
                            + " floats, got "
                            + frustumPlanes.length);
        }

        double minX = (sx << 4) - camBlockX;
        double minY = (sy << 4) - camBlockY;
        double minZ = (sz << 4) - camBlockZ;
        double maxX = minX + 16.0;
        double maxY = minY + 16.0;
        double maxZ = minZ + 16.0;

        for (int i = 0; i < 6; i++) {
            int base = i * 4;
            float nx = frustumPlanes[base];
            float ny = frustumPlanes[base + 1];
            float nz = frustumPlanes[base + 2];
            float d = frustumPlanes[base + 3];

            double px = nx >= 0.0f ? maxX : minX;
            double py = ny >= 0.0f ? maxY : minY;
            double pz = nz >= 0.0f ? maxZ : minZ;
            if (nx * px + ny * py + nz * pz + d < 0.0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns {@code true} if the node AABB {@code [origin*16, origin*16 + (16 << nodeShift)]}
     * intersects the 6 frustum planes around {@code (camBlockX, camBlockY, camBlockZ)}.
     */
    public static boolean intersectsNode(
            float[] frustumPlanes,
            long nodeKey,
            double camBlockX,
            double camBlockY,
            double camBlockZ) {
        int nodeShift = PackedNodeKey.nodeShift(nodeKey);
        float extent = (float) (16 << nodeShift);
        float minX = (float) (((long) PackedNodeKey.originSectionX(nodeKey) << 4) - camBlockX);
        float minY = (float) (((long) PackedNodeKey.originSectionY(nodeKey) << 4) - camBlockY);
        float minZ = (float) (((long) PackedNodeKey.originSectionZ(nodeKey) << 4) - camBlockZ);
        float skirtMeters = nodeShift > 0 ? (2.0f * (1 << nodeShift)) : 0.0f;
        return intersectsRelativeAabb(
                frustumPlanes,
                minX,
                minY - skirtMeters,
                minZ,
                minX + extent,
                minY + extent,
                minZ + extent);
    }

    /**
     * Evaluates section AABB lowering {@code bmin.y} by {@code 2.0 * cellScale} when {@code
     * sectionLod > 0}.
     */
    public static boolean intersectsSectionForLod(
            float[] frustumPlanes,
            int sx,
            int sy,
            int sz,
            int sectionLod,
            boolean fine1m,
            double camBlockX,
            double camBlockY,
            double camBlockZ) {
        float minX = (float) (((long) sx << 4) - camBlockX);
        float minY = (float) (((long) sy << 4) - camBlockY);
        float minZ = (float) (((long) sz << 4) - camBlockZ);
        float skirt = sectionLod > 0 ? (2.0f * (1 << (fine1m ? 0 : sectionLod))) : 0.0f;
        return intersectsRelativeAabb(
                frustumPlanes, minX, minY - skirt, minZ, minX + 16.0f, minY + 16.0f, minZ + 16.0f);
    }

    /**
     * Evaluates a single camera-relative 16×16×16 section AABB {@code [min, min + 16]} against the
     * 6 frustum planes in single-precision float.
     */
    public static boolean intersectsRelativeBox(
            float[] frustumPlanes, float minX, float minY, float minZ) {
        return intersectsRelativeBox(frustumPlanes, minX, minY, minZ, 16.0f);
    }

    /**
     * Evaluates a single camera-relative cubic AABB {@code [min, min + extent]} (e.g. {@code 16 <<
     * lod} for Clipmap LOD sections) against the 6 frustum planes in single-precision float.
     */
    public static boolean intersectsRelativeBox(
            float[] frustumPlanes, float minX, float minY, float minZ, float extent) {
        return intersectsRelativeAabb(
                frustumPlanes, minX, minY, minZ, minX + extent, minY + extent, minZ + extent);
    }

    /**
     * Evaluates an arbitrary camera-relative axis-aligned bounding box {@code [min, max]} (such as
     * a CPU/disk pyramid tile Y-envelope) against the 6 frustum planes.
     */
    public static boolean intersectsRelativeAabb(
            float[] frustumPlanes,
            float minX,
            float minY,
            float minZ,
            float maxX,
            float maxY,
            float maxZ) {
        for (int i = 0; i < 6; i++) {
            int base = i << 2;
            float nx = frustumPlanes[base];
            float ny = frustumPlanes[base + 1];
            float nz = frustumPlanes[base + 2];
            float d = frustumPlanes[base + 3];
            float px = nx >= 0.0f ? maxX : minX;
            float py = ny >= 0.0f ? maxY : minY;
            float pz = nz >= 0.0f ? maxZ : minZ;
            if (Math.fma(nx, px, Math.fma(ny, py, Math.fma(nz, pz, d))) < 0.0f) {
                return false;
            }
        }
        return true;
    }

    /**
     * Batch-filters {@code count} camera-relative 16×16×16 section AABBs against the 6 frustum
     * planes, dispatching to explicit JDK 25 Vector API SIMD FMA when {@code jdk.incubator.vector}
     * is available and falling back seamlessly to scalar FMA otherwise.
     *
     * @return updated output write cursor in {@code outSlots}
     */
    public static int filterIntersectingBatch(
            float[] frustumPlanes,
            float[] minX,
            float[] minY,
            float[] minZ,
            int[] candidateSlots,
            int count,
            int[] outSlots,
            int outOffset) {
        if (count <= 0 || outOffset >= outSlots.length) {
            return outOffset;
        }
        if (VectorApiSupport.isAvailable()) {
            return SectionFrustumVectorKernel.filterIntersectingBatch(
                    frustumPlanes, minX, minY, minZ, candidateSlots, count, outSlots, outOffset);
        }
        int out = outOffset;
        int outLimit = outSlots.length;
        for (int i = 0; i < count && out < outLimit; i++) {
            if (intersectsRelativeBox(frustumPlanes, minX[i], minY[i], minZ[i])) {
                outSlots[out++] = candidateSlots[i];
            }
        }
        return out;
    }
}
