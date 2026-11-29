package dev.voxelc.core.vulkan.compute;

import java.util.Objects;

/**
 * Pure-Java 6-plane frustum-AABB intersection helper matching {@code quad_math.slang:intersectsFrustumAabb}.
 * Evaluates camera-relative section bounding boxes {@code [sx*16 - camX, sx*16 + 16 - camX]} against the
 * 6 Reversed-Z frustum planes stored in {@code FrameUniforms.frustumPlanes} (24 floats).
 */
public final class SectionFrustumCuller {

    /** Expected length of the flattened 6-plane array ({@code 6 * 4 = 24} floats). */
    public static final int FRUSTUM_PLANE_FLOATS = 24;

    private SectionFrustumCuller() {
    }

    /**
     * Returns {@code true} if the 16×16×16 world section {@code (sx, sy, sz)} intersects the frustum
     * defined by {@code frustumPlanes} around {@code (camBlockX, camBlockY, camBlockZ)}.
     *
     * @param frustumPlanes 24-float array {@code [nx, ny, nz, d] * 6}
     * @param sx            section X coordinate
     * @param sy            section Y coordinate
     * @param sz            section Z coordinate
     * @param camBlockX     camera world X in blocks
     * @param camBlockY     camera world Y in blocks
     * @param camBlockZ     camera world Z in blocks
     * @return {@code true} if the section AABB is inside or intersects all 6 frustum half-spaces
     */
    public static boolean intersectsSection(
            float[] frustumPlanes,
            int sx,
            int sy,
            int sz,
            double camBlockX,
            double camBlockY,
            double camBlockZ
    ) {
        Objects.requireNonNull(frustumPlanes, "frustumPlanes");
        if (frustumPlanes.length < FRUSTUM_PLANE_FLOATS) {
            throw new IllegalArgumentException(
                    "frustumPlanes must have at least " + FRUSTUM_PLANE_FLOATS + " floats, got " + frustumPlanes.length
            );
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
}
