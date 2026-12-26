package dev.voxelc.adapter.render;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.lod.LodParameterSolver;
import dev.voxelc.lod.control.LodDesiredField;

/**
 * Zero-allocation Spyglass &amp; FOV-zoom state tracker feeding directly into {@link
 * LodDesiredField}: immediately targets the final narrow Spyglass focal cone while {@code
 * isScoping()} is active, and immediately suppresses zoom on release so zoom-out FOV lerp
 * animations never waste LOD swaps on intermediate focal lengths.
 */
final class SpyglassZoomTracker {

    static final float ZOOM_ACTIVE_GAIN_THRESHOLD = 1.25f;
    static final double STAGE1_DEFAULT_CONE_COS_THRESHOLD = Math.cos(Math.toRadians(12.0));
    static final double CROSSHAIR_COS_THRESHOLD = Math.cos(Math.toRadians(6.0));
    private static final float SPYGLASS_TARGET_MULTIPLIER = 10.0f;
    private static final float COOLDOWN_CLEAR_REL_ZOOM = 1.15f;
    private static final float MOD_ZOOM_OUT_DROP_RATIO = 0.90f;
    private static final float STAGE1_PAN_MAX_DEG_PER_SEC = 35.0f;
    private static final float STAGE2_PAN_MAX_DEG_PER_SEC = 15.0f;
    private static final long STAGE1_DWELL_NANOS = 60_000_000L;
    private static final long STAGE2_DWELL_NANOS = 120_000_000L;
    private static final long PAN_OUT_DEBOUNCE_NANOS = 150_000_000L;

    private boolean wasScoping;
    private boolean zoomOutCooldown;
    private float peakRelZoom = 1.0f;
    private boolean zoomAllowed;
    private boolean stage2Allowed;
    private boolean panSuppressionActive;
    private long stage1DwellStartNanos = -1L;
    private long stage2DwellStartNanos = -1L;
    private long stage1PanOutStartNanos = -1L;
    private long stage2PanOutStartNanos = -1L;
    private float targetAbsProjM11 = FrameUniformsLayout.REFERENCE_FOCAL_P11;
    private float effectiveZoomGain = 1.0f;
    private double stage1ConeCosThreshold = STAGE1_DEFAULT_CONE_COS_THRESHOLD;
    private double stage2ConeCosThreshold = CROSSHAIR_COS_THRESHOLD;

    /**
     * Computes static baseline {@code |P_11| = 1 / tan(fov / 2)} from player's configured FOV
     * (immune to Spyglass).
     */
    static float baselineRingAbsProjM11(int configuredFovDeg) {
        double clamped = Math.clamp(configuredFovDeg, 30, 110);
        return (float) (1.0 / Math.tan(Math.toRadians(clamped * 0.5)));
    }

    static double targetConeCosForProjM11(float absProjM11, double aspect) {
        double safeP11 = Math.max(0.5, absProjM11);
        double safeAspect = Math.clamp(aspect, 1.0, 2.5);
        double halfDiagTan = Math.hypot(safeAspect, 1.0) / safeP11;
        double halfAngleRad = Math.min(Math.toRadians(20.0), Math.atan(halfDiagTan) * 1.15);
        return Math.cos(Math.max(Math.toRadians(2.0), halfAngleRad));
    }

    static double crosshairConeCosForProjM11(float absProjM11, double aspect) {
        double safeP11 = Math.max(0.5, absProjM11);
        double safeAspect = Math.clamp(aspect, 1.0, 2.5);
        double halfDiagTan = Math.hypot(safeAspect, 1.0) / safeP11;
        double halfAngleRad = Math.min(Math.toRadians(12.0), Math.atan(halfDiagTan) * 0.65);
        return Math.cos(Math.max(Math.toRadians(1.2), halfAngleRad));
    }

    void reset() {
        wasScoping = false;
        zoomOutCooldown = false;
        peakRelZoom = 1.0f;
        zoomAllowed = false;
        stage2Allowed = false;
        panSuppressionActive = false;
        stage1DwellStartNanos = -1L;
        stage2DwellStartNanos = -1L;
        stage1PanOutStartNanos = -1L;
        stage2PanOutStartNanos = -1L;
        targetAbsProjM11 = FrameUniformsLayout.REFERENCE_FOCAL_P11;
        effectiveZoomGain = 1.0f;
        stage1ConeCosThreshold = STAGE1_DEFAULT_CONE_COS_THRESHOLD;
        stage2ConeCosThreshold = CROSSHAIR_COS_THRESHOLD;
    }

    void update(
            boolean scoping,
            float baseProjM11,
            float liveLodFocalGain,
            int viewportWidth,
            int viewportHeight) {
        updateInternal(
                scoping,
                baseProjM11,
                liveLodFocalGain,
                viewportWidth,
                viewportHeight,
                0.0f,
                0L,
                false);
    }

    void update(
            boolean scoping,
            float baseProjM11,
            float liveLodFocalGain,
            int viewportWidth,
            int viewportHeight,
            float omegaDegPerSec,
            long nowNanos) {
        updateInternal(
                scoping,
                baseProjM11,
                liveLodFocalGain,
                viewportWidth,
                viewportHeight,
                omegaDegPerSec,
                nowNanos,
                true);
    }

    private void updateInternal(
            boolean scoping,
            float baseProjM11,
            float liveLodFocalGain,
            int viewportWidth,
            int viewportHeight,
            float omegaDegPerSec,
            long nowNanos,
            boolean enforcePanGate) {
        float safeBaseP11 =
                (Float.isFinite(baseProjM11) && baseProjM11 > 0.1f)
                        ? baseProjM11
                        : FrameUniformsLayout.REFERENCE_FOCAL_P11;
        float baseGain = FrameUniformsLayout.computeLodFocalGain(safeBaseP11);
        float liveP11 = LodParameterSolver.absProjM11FromFocalGain(liveLodFocalGain);
        float relZoom = liveLodFocalGain / Math.max(0.1f, baseGain);
        double aspect =
                viewportHeight > 0
                        ? Math.clamp((double) viewportWidth / viewportHeight, 1.0, 2.5)
                        : (16.0 / 9.0);
        float safeOmega = Float.isFinite(omegaDegPerSec) ? Math.max(0.0f, omegaDegPerSec) : 0.0f;

        if (scoping) {
            wasScoping = true;
            zoomOutCooldown = false;
            peakRelZoom = Math.max(peakRelZoom, relZoom);
            if (!enforcePanGate) {
                zoomAllowed = true;
                stage2Allowed = true;
                panSuppressionActive = false;
            } else {
                updatePanGates(safeOmega, nowNanos);
            }
            if (zoomAllowed) {
                targetAbsProjM11 = Math.max(liveP11, safeBaseP11 * SPYGLASS_TARGET_MULTIPLIER);
                effectiveZoomGain = Math.max(relZoom, SPYGLASS_TARGET_MULTIPLIER);
                stage1ConeCosThreshold = targetConeCosForProjM11(targetAbsProjM11, aspect);
                stage2ConeCosThreshold = crosshairConeCosForProjM11(targetAbsProjM11, aspect);
            } else {
                targetAbsProjM11 = safeBaseP11;
                effectiveZoomGain = 1.0f;
                stage1ConeCosThreshold = STAGE1_DEFAULT_CONE_COS_THRESHOLD;
                stage2ConeCosThreshold = CROSSHAIR_COS_THRESHOLD;
            }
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
        if (relZoom > ZOOM_ACTIVE_GAIN_THRESHOLD) {
            if (peakRelZoom > 1.35f && relZoom < peakRelZoom * MOD_ZOOM_OUT_DROP_RATIO) {
                zoomOutCooldown = true;
                peakRelZoom = 1.0f;
                deactivate(safeBaseP11);
                return;
            }
            peakRelZoom = Math.max(peakRelZoom, relZoom);
            if (!enforcePanGate) {
                zoomAllowed = true;
                stage2Allowed = true;
                panSuppressionActive = false;
            } else {
                updatePanGates(safeOmega, nowNanos);
            }
            if (zoomAllowed) {
                targetAbsProjM11 = liveP11;
                effectiveZoomGain = relZoom;
                stage1ConeCosThreshold = targetConeCosForProjM11(targetAbsProjM11, aspect);
                stage2ConeCosThreshold = crosshairConeCosForProjM11(targetAbsProjM11, aspect);
            } else {
                targetAbsProjM11 = safeBaseP11;
                effectiveZoomGain = 1.0f;
                stage1ConeCosThreshold = STAGE1_DEFAULT_CONE_COS_THRESHOLD;
                stage2ConeCosThreshold = CROSSHAIR_COS_THRESHOLD;
            }
        } else {
            peakRelZoom = 1.0f;
            deactivate(safeBaseP11);
        }
    }

    private void updatePanGates(float omegaDegPerSec, long nowNanos) {
        panSuppressionActive = omegaDegPerSec > STAGE1_PAN_MAX_DEG_PER_SEC;
        if (omegaDegPerSec <= STAGE1_PAN_MAX_DEG_PER_SEC) {
            stage1PanOutStartNanos = -1L;
            if (!zoomAllowed) {
                if (stage1DwellStartNanos < 0L) {
                    stage1DwellStartNanos = nowNanos;
                } else if (nowNanos - stage1DwellStartNanos >= STAGE1_DWELL_NANOS) {
                    zoomAllowed = true;
                }
            }
        } else {
            stage1DwellStartNanos = -1L;
            if (zoomAllowed) {
                if (stage1PanOutStartNanos < 0L) {
                    stage1PanOutStartNanos = nowNanos;
                } else if (nowNanos - stage1PanOutStartNanos >= PAN_OUT_DEBOUNCE_NANOS) {
                    zoomAllowed = false;
                    stage2Allowed = false;
                }
            }
        }

        if (omegaDegPerSec <= STAGE2_PAN_MAX_DEG_PER_SEC) {
            stage2PanOutStartNanos = -1L;
            if (stage2DwellStartNanos < 0L) {
                stage2DwellStartNanos = nowNanos;
            }
            if (zoomAllowed
                    && !stage2Allowed
                    && nowNanos - stage2DwellStartNanos >= STAGE2_DWELL_NANOS) {
                stage2Allowed = true;
            }
        } else {
            stage2DwellStartNanos = -1L;
            if (stage2Allowed) {
                if (!zoomAllowed) {
                    stage2Allowed = false;
                    stage2PanOutStartNanos = -1L;
                } else if (stage2PanOutStartNanos < 0L) {
                    stage2PanOutStartNanos = nowNanos;
                } else if (nowNanos - stage2PanOutStartNanos >= PAN_OUT_DEBOUNCE_NANOS) {
                    stage2Allowed = false;
                }
            }
        }
    }

    private void deactivate(float baseProjM11) {
        zoomAllowed = false;
        stage2Allowed = false;
        panSuppressionActive = false;
        stage1DwellStartNanos = -1L;
        stage2DwellStartNanos = -1L;
        stage1PanOutStartNanos = -1L;
        stage2PanOutStartNanos = -1L;
        targetAbsProjM11 = baseProjM11;
        effectiveZoomGain = 1.0f;
        stage1ConeCosThreshold = STAGE1_DEFAULT_CONE_COS_THRESHOLD;
        stage2ConeCosThreshold = CROSSHAIR_COS_THRESHOLD;
    }

    boolean zoomAllowed() {
        return zoomAllowed;
    }

    boolean stage2Allowed() {
        return stage2Allowed;
    }

    boolean panSuppressionActive() {
        return panSuppressionActive;
    }

    float targetAbsProjM11() {
        return targetAbsProjM11;
    }

    float effectiveZoomGain() {
        return effectiveZoomGain;
    }

    double stage1ConeCosThreshold() {
        return stage1ConeCosThreshold;
    }

    double stage2ConeCosThreshold() {
        return stage2ConeCosThreshold;
    }

    /**
     * Returns effective narrow zoom cone half-angle in degrees for {@link
     * LodDesiredField.CameraFieldInput}.
     */
    float zoomHalfAngleDeg() {
        double cos = Math.clamp(stage1ConeCosThreshold, -1.0, 1.0);
        return (float) Math.clamp(Math.toDegrees(Math.acos(cos)), 2.0, 20.0);
    }
}
