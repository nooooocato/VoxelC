package dev.voxelc.core.visibility;

import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import java.util.Objects;

/**
 * Stateless camera frustum and traversal parameters passed into {@link SectionVisibilityTraverser}
 * (FR-4). Decouples visibility traversal from host camera objects and supports {@code F10} Diff
 * View masking of far Clipmap rings ({@code LOD >= 1}).
 *
 * @param camX               camera world X in blocks
 * @param camY               camera world Y in blocks
 * @param camZ               camera world Z in blocks
 * @param frustumPlanes      24-float camera-relative Reversed-Z frustum planes
 * @param bfsMaxDistance     near-field 16^3 cave-graph BFS radius in sections (clamped to {@code [1, 32]})
 * @param maxFrustumDistance maximum frustum radius in sections (sections beyond {@code bfsMaxDistance} bypass BFS)
 * @param bypassCaveCulling  when {@code true} (camera inside solid block), bypasses 15-bit cave graph occlusion
 * @param maskFarLodRings    when {@code true} ({@code F10} Diff View), excludes resident sections with {@code LOD >= 1}
 */
public record CameraView(
        double camX,
        double camY,
        double camZ,
        float[] frustumPlanes,
        int bfsMaxDistance,
        int maxFrustumDistance,
        boolean bypassCaveCulling,
        boolean maskFarLodRings,
        float angularVelocityDegPerSec
) {
    public CameraView(
            double camX, double camY, double camZ, float[] frustumPlanes,
            int bfsMaxDistance, int maxFrustumDistance,
            boolean bypassCaveCulling, boolean maskFarLodRings) {
        this(camX, camY, camZ, frustumPlanes, bfsMaxDistance, maxFrustumDistance,
                bypassCaveCulling, maskFarLodRings, 0.0f);
    }

    public CameraView {
        Objects.requireNonNull(frustumPlanes, "frustumPlanes");
        if (frustumPlanes.length < SectionFrustumCuller.FRUSTUM_PLANE_FLOATS) {
            throw new IllegalArgumentException(
                    "frustumPlanes must have at least " + SectionFrustumCuller.FRUSTUM_PLANE_FLOATS
                            + " floats, got " + frustumPlanes.length);
        }
        angularVelocityDegPerSec = Float.isFinite(angularVelocityDegPerSec) ? Math.max(0.0f, angularVelocityDegPerSec) : 0.0f;
    }

    /** Convenience factory for normal camera traversal ({@code bypassCaveCulling=false, maskFarLodRings=false}). */
    public static CameraView of(
            double camX,
            double camY,
            double camZ,
            float[] frustumPlanes,
            int bfsMaxDistance,
            int maxFrustumDistance
    ) {
        return new CameraView(camX, camY, camZ, frustumPlanes, bfsMaxDistance, maxFrustumDistance, false, false, 0.0f);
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
            boolean maskFarLodRings
    ) {
        return new CameraView(
                camX, camY, camZ, frustumPlanes,
                bfsMaxDistance, maxFrustumDistance, bypassCaveCulling, maskFarLodRings, 0.0f);
    }

    /** Convenience factory including instantaneous camera angular velocity ({@code deg/s}) for rotational edge guards. */
    public static CameraView of(
            double camX,
            double camY,
            double camZ,
            float[] frustumPlanes,
            int bfsMaxDistance,
            int maxFrustumDistance,
            boolean bypassCaveCulling,
            boolean maskFarLodRings,
            float angularVelocityDegPerSec
    ) {
        return new CameraView(
                camX, camY, camZ, frustumPlanes,
                bfsMaxDistance, maxFrustumDistance, bypassCaveCulling, maskFarLodRings, angularVelocityDegPerSec);
    }
}
