package dev.voxelc.core.visibility;

import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import java.util.Objects;

/**
 * Stateless camera frustum and traversal parameters passed into {@link SectionVisibilityTraverser}
 * (FR-4). Decouples visibility traversal from host camera objects and supports orthogonal {@link
 * RenderDebugFilter} masking ({@code LOD 0..4}, {@code LOD 1 fine1m/2m}, and {@code F10} Diff
 * View).
 *
 * @param camX camera world X in blocks
 * @param camY camera world Y in blocks
 * @param camZ camera world Z in blocks
 * @param frustumPlanes 24-float camera-relative Reversed-Z frustum planes
 * @param bfsMaxDistance near-field 16^3 cave-graph BFS radius in sections (clamped to {@code [1,
 *     32]})
 * @param maxFrustumDistance maximum frustum radius in sections (sections beyond {@code
 *     bfsMaxDistance} bypass BFS)
 * @param bypassCaveCulling when {@code true} (camera inside solid block), bypasses 15-bit cave
 *     graph occlusion
 * @param renderFilter orthogonal LOD/sub-mode debug visibility filter (defaults to {@link
 *     RenderDebugFilter#ALL})
 * @param angularVelocityDegPerSec instantaneous camera angular velocity ({@code deg/s})
 */
public record CameraView(
        double camX,
        double camY,
        double camZ,
        float[] frustumPlanes,
        int bfsMaxDistance,
        int maxFrustumDistance,
        boolean bypassCaveCulling,
        RenderDebugFilter renderFilter,
        float angularVelocityDegPerSec,
        boolean cameraUnderSolidRoofHint) {
    public CameraView(
            double camX,
            double camY,
            double camZ,
            float[] frustumPlanes,
            int bfsMaxDistance,
            int maxFrustumDistance,
            boolean bypassCaveCulling,
            RenderDebugFilter renderFilter,
            float angularVelocityDegPerSec) {
        this(
                camX,
                camY,
                camZ,
                frustumPlanes,
                bfsMaxDistance,
                maxFrustumDistance,
                bypassCaveCulling,
                renderFilter,
                angularVelocityDegPerSec,
                false);
    }

    public CameraView(
            double camX,
            double camY,
            double camZ,
            float[] frustumPlanes,
            int bfsMaxDistance,
            int maxFrustumDistance,
            boolean bypassCaveCulling,
            boolean maskFarLodRings) {
        this(
                camX,
                camY,
                camZ,
                frustumPlanes,
                bfsMaxDistance,
                maxFrustumDistance,
                bypassCaveCulling,
                RenderDebugFilter.forDiffCompare(maskFarLodRings),
                0.0f,
                false);
    }

    public CameraView {
        Objects.requireNonNull(frustumPlanes, "frustumPlanes");
        if (frustumPlanes.length < SectionFrustumCuller.FRUSTUM_PLANE_FLOATS) {
            throw new IllegalArgumentException(
                    "frustumPlanes must have at least "
                            + SectionFrustumCuller.FRUSTUM_PLANE_FLOATS
                            + " floats, got "
                            + frustumPlanes.length);
        }
        renderFilter = renderFilter != null ? renderFilter : RenderDebugFilter.ALL;
        angularVelocityDegPerSec =
                Float.isFinite(angularVelocityDegPerSec)
                        ? Math.max(0.0f, angularVelocityDegPerSec)
                        : 0.0f;
    }

    /**
     * Convenience factory for normal camera traversal ({@code bypassCaveCulling=false,
     * renderFilter=ALL}).
     */
    public static CameraView of(
            double camX,
            double camY,
            double camZ,
            float[] frustumPlanes,
            int bfsMaxDistance,
            int maxFrustumDistance) {
        return new CameraView(
                camX,
                camY,
                camZ,
                frustumPlanes,
                bfsMaxDistance,
                maxFrustumDistance,
                false,
                RenderDebugFilter.ALL,
                0.0f);
    }

    /** Convenience factory with explicit cave-cull bypass and far-LOD masking flags. */
    public static CameraView of(
            double camX,
            double camY,
            double camZ,
            float[] frustumPlanes,
            int bfsMaxDistance,
            int maxFrustumDistance,
            boolean bypassCaveCulling,
            boolean maskFarLodRings) {
        return new CameraView(
                camX,
                camY,
                camZ,
                frustumPlanes,
                bfsMaxDistance,
                maxFrustumDistance,
                bypassCaveCulling,
                RenderDebugFilter.forDiffCompare(maskFarLodRings),
                0.0f);
    }

    /**
     * Convenience factory including instantaneous camera angular velocity ({@code deg/s}) for
     * rotational edge guards.
     */
    public static CameraView of(
            double camX,
            double camY,
            double camZ,
            float[] frustumPlanes,
            int bfsMaxDistance,
            int maxFrustumDistance,
            boolean bypassCaveCulling,
            boolean maskFarLodRings,
            float angularVelocityDegPerSec) {
        return new CameraView(
                camX,
                camY,
                camZ,
                frustumPlanes,
                bfsMaxDistance,
                maxFrustumDistance,
                bypassCaveCulling,
                RenderDebugFilter.forDiffCompare(maskFarLodRings),
                angularVelocityDegPerSec);
    }

    /** Convenience factory accepting an explicit {@link RenderDebugFilter} and angular velocity. */
    public static CameraView of(
            double camX,
            double camY,
            double camZ,
            float[] frustumPlanes,
            int bfsMaxDistance,
            int maxFrustumDistance,
            boolean bypassCaveCulling,
            RenderDebugFilter renderFilter,
            float angularVelocityDegPerSec) {
        return new CameraView(
                camX,
                camY,
                camZ,
                frustumPlanes,
                bfsMaxDistance,
                maxFrustumDistance,
                bypassCaveCulling,
                renderFilter,
                angularVelocityDegPerSec,
                false);
    }

    /**
     * Convenience factory accepting an explicit {@code cameraUnderSolidRoofHint} for cave-BFS
     * {@code L1} suppression.
     */
    public static CameraView of(
            double camX,
            double camY,
            double camZ,
            float[] frustumPlanes,
            int bfsMaxDistance,
            int maxFrustumDistance,
            boolean bypassCaveCulling,
            RenderDebugFilter renderFilter,
            float angularVelocityDegPerSec,
            boolean cameraUnderSolidRoofHint) {
        return new CameraView(
                camX,
                camY,
                camZ,
                frustumPlanes,
                bfsMaxDistance,
                maxFrustumDistance,
                bypassCaveCulling,
                renderFilter,
                angularVelocityDegPerSec,
                cameraUnderSolidRoofHint);
    }
}
