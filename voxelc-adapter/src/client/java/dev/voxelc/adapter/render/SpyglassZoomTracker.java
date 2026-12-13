package dev.voxelc.adapter.render;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.lod.LodParameterSolver;
import dev.voxelc.core.streaming.FocalZoomConeScheduler;

/**
 * Zero-allocation Spyglass &amp; FOV-zoom state tracker: immediately targets the final narrow
 * Spyglass focal cone while {@code isScoping()} is active, and immediately suppresses zoom on
 * release so zoom-out FOV lerp animations never waste LOD swaps on intermediate focal lengths.
 */
final class SpyglassZoomTracker {

    private static final float SPYGLASS_TARGET_MULTIPLIER = 10.0f;
    private static final float COOLDOWN_CLEAR_REL_ZOOM = 1.15f;
    private static final float MOD_ZOOM_OUT_DROP_RATIO = 0.90f;

    private boolean wasScoping;
    private boolean zoomOutCooldown;
    private float peakRelZoom = 1.0f;
    private boolean zoomAllowed;
    private float targetAbsProjM11 = FrameUniformsLayout.REFERENCE_FOCAL_P11;
    private float effectiveZoomGain = 1.0f;
    private double stage1ConeCosThreshold = FocalZoomConeScheduler.STAGE1_DEFAULT_CONE_COS_THRESHOLD;

    /** Computes static baseline {@code |P_11| = 1 / tan(fov / 2)} from player's configured FOV (immune to Spyglass). */
    static float baselineRingAbsProjM11(int configuredFovDeg) {
        double clamped = Math.clamp(configuredFovDeg, 30, 110);
        return (float) (1.0 / Math.tan(Math.toRadians(clamped * 0.5)));
    }

    void reset() {
        wasScoping = false;
        zoomOutCooldown = false;
        peakRelZoom = 1.0f;
        zoomAllowed = false;
        targetAbsProjM11 = FrameUniformsLayout.REFERENCE_FOCAL_P11;
        effectiveZoomGain = 1.0f;
        stage1ConeCosThreshold = FocalZoomConeScheduler.STAGE1_DEFAULT_CONE_COS_THRESHOLD;
    }

    void update(
            boolean scoping,
            float baseProjM11,
            float liveLodFocalGain,
            int viewportWidth,
            int viewportHeight) {
        float safeBaseP11 = (Float.isFinite(baseProjM11) && baseProjM11 > 0.1f)
                ? baseProjM11 : FrameUniformsLayout.REFERENCE_FOCAL_P11;
        float baseGain = FrameUniformsLayout.computeLodFocalGain(safeBaseP11);
        float liveP11 = LodParameterSolver.absProjM11FromFocalGain(liveLodFocalGain);
        float relZoom = liveLodFocalGain / Math.max(0.1f, baseGain);
        double aspect = viewportHeight > 0
                ? Math.clamp((double) viewportWidth / viewportHeight, 1.0, 2.5)
                : (16.0 / 9.0);

        if (scoping) {
            wasScoping = true;
            zoomOutCooldown = false;
            peakRelZoom = Math.max(peakRelZoom, relZoom);
            zoomAllowed = true;
            targetAbsProjM11 = Math.max(liveP11, safeBaseP11 * SPYGLASS_TARGET_MULTIPLIER);
            effectiveZoomGain = Math.max(relZoom, SPYGLASS_TARGET_MULTIPLIER);
            stage1ConeCosThreshold = FocalZoomConeScheduler.targetConeCosForProjM11(targetAbsProjM11, aspect);
            return;
        }
        if (wasScoping) {
            wasScoping = false;
            zoomOutCooldown = true;
            peakRelZoom = 1.0f;
            deactivate(safeBaseP11);
            return;
        }
        if (zoomOutCooldown) {
            deactivate(safeBaseP11);
            if (relZoom <= COOLDOWN_CLEAR_REL_ZOOM) {
                zoomOutCooldown = false;
                peakRelZoom = 1.0f;
            }
            return;
        }
        if (relZoom > FocalZoomConeScheduler.ZOOM_ACTIVE_GAIN_THRESHOLD) {
            if (peakRelZoom > 1.35f && relZoom < peakRelZoom * MOD_ZOOM_OUT_DROP_RATIO) {
                zoomOutCooldown = true;
                peakRelZoom = 1.0f;
                deactivate(safeBaseP11);
                return;
            }
            peakRelZoom = Math.max(peakRelZoom, relZoom);
            zoomAllowed = true;
            targetAbsProjM11 = liveP11;
            effectiveZoomGain = relZoom;
            stage1ConeCosThreshold = FocalZoomConeScheduler.targetConeCosForProjM11(targetAbsProjM11, aspect);
        } else {
            peakRelZoom = 1.0f;
            deactivate(safeBaseP11);
        }
    }

    private void deactivate(float baseProjM11) {
        zoomAllowed = false;
        targetAbsProjM11 = baseProjM11;
        effectiveZoomGain = 1.0f;
        stage1ConeCosThreshold = FocalZoomConeScheduler.STAGE1_DEFAULT_CONE_COS_THRESHOLD;
    }

    boolean zoomAllowed() { return zoomAllowed; }
    float targetAbsProjM11() { return targetAbsProjM11; }
    float effectiveZoomGain() { return effectiveZoomGain; }
    double stage1ConeCosThreshold() { return stage1ConeCosThreshold; }
}
