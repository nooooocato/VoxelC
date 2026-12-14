package dev.voxelc.core.streaming;

import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;

/**
 * Front-to-back Band-2 Spyglass focal zoom cone scheduler ({@code Track U3 FR-3}).
 *
 * <p>Drives Band-2 focal refinement strictly within the narrowed view cone using CPU/disk pyramid
 * tile Y-envelopes ({@code 0} zoom-specific GPU readback buffers) so projected cell size stays
 * {@code <= 3.5 px/cell}, hard-capped at {@value #MAX_EXTRA_ZOOM_SLOTS} extra GPU section slots
 * ({@code <= 8 MiB} Stream-0).
 */
public final class FocalZoomConeScheduler {

    /** Target optical resolution ceiling in projected pixels per voxel cell. */
    public static final double MAX_PX_PER_CELL = 3.5;

    /** Hard cap on extra GPU section slots allocated for Band-2 Spyglass focal refinement ({@code <= 8 MiB} Stream-0). */
    public static final int MAX_EXTRA_ZOOM_SLOTS = 4_096;

    /** Stage-1 target LOD ({@code 4 m / 64 m}, {@code nodeShift = 2}). */
    public static final int STAGE1_TARGET_LOD = 2;

    /** Stage-2 crosshair target LOD ({@code 2 m / 32 m}, {@code nodeShift = 1}). */
    public static final int STAGE2_TARGET_LOD = 1;

    /** Minimum {@code lodFocalGain} above which Band-2 Spyglass focal zoom refinement activates. */
    public static final float ZOOM_ACTIVE_GAIN_THRESHOLD = 1.25f;

    /** Canonical 16:9 full-lens {@code 7.25 deg} Spyglass crosshair cone cosine threshold. */
    public static final double CROSSHAIR_COS_THRESHOLD = 0.9920;

    /** Default narrow Stage-1 zoom cone cosine threshold ({@code ~9.9 deg} half-angle, covers 16:9/21:9 Spyglass). */
    public static final double STAGE1_DEFAULT_CONE_COS_THRESHOLD = 0.985;

    private final float[] frustumPlanes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private boolean hasFrustum;
    private double camX;
    private double camY;
    private double camZ;
    private double fwdX;
    private double fwdY;
    private double fwdZ = -1.0;
    private boolean hasForward;
    private int viewportHeightPx = 1440;
    private float absProjM11 = 1.428148f;
    private float lodFocalGain = 1.0f;
    private boolean zoomAllowed = true;
    private boolean stage2Allowed = true;
    private double stage1ConeCosThreshold = STAGE1_DEFAULT_CONE_COS_THRESHOLD;
    private double stage2ConeCosThreshold = CROSSHAIR_COS_THRESHOLD;
    private double liveLod0RadiusBlocks = 192.0;

    /** Computes narrow Stage-1 diagonal cone cosine for {@code targetAbsProjM11} and viewport aspect ({@code 1.02x} margin). */
    public static double targetConeCosForProjM11(float targetAbsProjM11, double aspectRatio) {
        double p11 = (Float.isFinite(targetAbsProjM11) && targetAbsProjM11 > 1.0f) ? targetAbsProjM11 : 14.28148;
        double clampedAspect = Double.isFinite(aspectRatio) ? Math.clamp(aspectRatio, 1.0, 2.5) : (16.0 / 9.0);
        // Diagonal half-FOV with 1.02x margin covers the Spyglass viewport while rejecting peripheral horizon tiles.
        double tanHalfDiag = (Math.hypot(1.0, clampedAspect) * 1.02) / p11;
        return Math.clamp(1.0 / Math.hypot(1.0, tanHalfDiag), 0.90, 0.996);
    }

    /**
     * Computes full-lens Stage-2 crosshair cone cosine ({@code 1.02x} horizontal FOV margin:
     * {@code ~0.9920 / 7.25 deg} at 16:9, auto-scaling wider on 21:9 ultrawide viewports).
     */
    public static double crosshairConeCosForProjM11(float targetAbsProjM11, double aspectRatio) {
        double p11 = (Float.isFinite(targetAbsProjM11) && targetAbsProjM11 > 1.0f) ? targetAbsProjM11 : 14.28148;
        double clampedAspect = Double.isFinite(aspectRatio) ? Math.clamp(aspectRatio, 1.0, 2.5) : (16.0 / 9.0);
        double tanHalfHorizontal = (clampedAspect * 1.02) / p11;
        return Math.clamp(1.0 / Math.hypot(1.0, tanHalfHorizontal), 0.96, 0.9945);
    }

    /** Updates camera, frustum, focal zoom gain, and optical projection state for the current frame. */
    public void updateZoomView(
            double camX,
            double camY,
            double camZ,
            float fwdX,
            float fwdY,
            float fwdZ,
            float[] frustumPlanes,
            int viewportHeightPx,
            float absProjM11,
            float lodFocalGain,
            double liveLod0RadiusBlocks) {
        updateZoomView(camX, camY, camZ, fwdX, fwdY, fwdZ, frustumPlanes,
                viewportHeightPx, absProjM11, lodFocalGain, liveLod0RadiusBlocks,
                true, STAGE1_DEFAULT_CONE_COS_THRESHOLD);
    }

    /** Updates camera, frustum, explicit zoom gate, narrow target-cone cosine, and optical projection state. */
    public void updateZoomView(
            double camX,
            double camY,
            double camZ,
            float fwdX,
            float fwdY,
            float fwdZ,
            float[] frustumPlanes,
            int viewportHeightPx,
            float absProjM11,
            float lodFocalGain,
            double liveLod0RadiusBlocks,
            boolean zoomAllowed,
            double stage1ConeCosThreshold) {
        updateZoomView(
                camX, camY, camZ, fwdX, fwdY, fwdZ, frustumPlanes,
                viewportHeightPx, absProjM11, lodFocalGain, liveLod0RadiusBlocks,
                zoomAllowed, true, stage1ConeCosThreshold, CROSSHAIR_COS_THRESHOLD);
    }

    /** Updates camera, frustum, explicit Stage-1/Stage-2 pan gates, aspect-aware cone cosines, and optics. */
    public void updateZoomView(
            double camX,
            double camY,
            double camZ,
            float fwdX,
            float fwdY,
            float fwdZ,
            float[] frustumPlanes,
            int viewportHeightPx,
            float absProjM11,
            float lodFocalGain,
            double liveLod0RadiusBlocks,
            boolean zoomAllowed,
            boolean stage2Allowed,
            double stage1ConeCosThreshold,
            double stage2ConeCosThreshold) {
        this.camX = camX;
        this.camY = camY;
        this.camZ = camZ;
        double len = Math.sqrt((double) fwdX * fwdX + (double) fwdY * fwdY + (double) fwdZ * fwdZ);
        if (len > 1e-6) {
            this.fwdX = fwdX / len;
            this.fwdY = fwdY / len;
            this.fwdZ = fwdZ / len;
            this.hasForward = true;
        } else {
            this.hasForward = false;
        }
        if (frustumPlanes != null && frustumPlanes.length >= SectionFrustumCuller.FRUSTUM_PLANE_FLOATS) {
            System.arraycopy(frustumPlanes, 0, this.frustumPlanes, 0, SectionFrustumCuller.FRUSTUM_PLANE_FLOATS);
            this.hasFrustum = true;
        } else {
            this.hasFrustum = false;
        }
        this.viewportHeightPx = Math.max(1, viewportHeightPx);
        this.absProjM11 = (Float.isFinite(absProjM11) && absProjM11 > 1e-4f) ? absProjM11 : 1.428148f;
        this.lodFocalGain = (Float.isFinite(lodFocalGain) && lodFocalGain > 0.0f) ? lodFocalGain : 1.0f;
        this.zoomAllowed = zoomAllowed;
        this.stage2Allowed = stage2Allowed;
        this.stage1ConeCosThreshold = Double.isFinite(stage1ConeCosThreshold)
                ? Math.clamp(stage1ConeCosThreshold, 0.0, 0.9999)
                : STAGE1_DEFAULT_CONE_COS_THRESHOLD;
        this.stage2ConeCosThreshold = Double.isFinite(stage2ConeCosThreshold)
                ? Math.clamp(stage2ConeCosThreshold, this.stage1ConeCosThreshold, 0.9999)
                : CROSSHAIR_COS_THRESHOLD;
        this.liveLod0RadiusBlocks = Math.max(16.0, liveLod0RadiusBlocks);
    }

    /** Resets all zoom state and extra-slot accounting on world reload. */
    public void reset() {
        hasFrustum = false;
        hasForward = false;
        lodFocalGain = 1.0f;
        zoomAllowed = true;
        stage2Allowed = true;
        stage1ConeCosThreshold = STAGE1_DEFAULT_CONE_COS_THRESHOLD;
        stage2ConeCosThreshold = CROSSHAIR_COS_THRESHOLD;
    }

    /** Returns {@code true} when focal zoom is permitted and gain exceeds {@link #ZOOM_ACTIVE_GAIN_THRESHOLD}. */
    public boolean isZoomActive() {
        return zoomAllowed && lodFocalGain > ZOOM_ACTIVE_GAIN_THRESHOLD;
    }

    /** Computes projected screen pixels per voxel cell at {@code distanceMeters} for {@code lodLevel}. */
    public double projectedPixelsPerCell(int lodLevel, double distanceMeters) {
        double cellMeters = 1 << Math.clamp(lodLevel, 0, 4);
        double focalPx = 0.5 * viewportHeightPx * absProjM11;
        return (focalPx * cellMeters) / Math.max(distanceMeters, 1.0);
    }

    /**
     * Zero-allocation Band-2 focal zoom target LOD query for a horizontal quadtree tile footprint
     * {@code [minX, maxX] × [minZ, maxZ]} and vertical envelope {@code [minWorldY, maxWorldY]}.
     *
     * <p>Returns {@code 1} (Stage-2 crosshair), {@code 2} (Stage-1 zoomed cone), or {@code 4}
     * (outside zoom cone / zoom inactive / already within {@value #MAX_PX_PER_CELL} px/cell).
     */
    public int desiredZoomLodForTile(
            double minX, double minZ, double maxX, double maxZ,
            int minWorldY, int maxWorldY, int currentLevel) {
        if (!isZoomActive()) {
            return 4;
        }
        double minY = minWorldY;
        double maxY = Math.max(maxWorldY, minWorldY + 1);
        if (hasFrustum && !SectionFrustumCuller.intersectsRelativeAabb(
                frustumPlanes,
                (float) (minX - camX), (float) (minY - camY), (float) (minZ - camZ),
                (float) (maxX - camX), (float) (maxY - camY), (float) (maxZ - camZ))) {
            return 4;
        }
        double closestX = Math.clamp(camX, minX, maxX) - camX;
        double closestY = Math.clamp(camY, minY, maxY) - camY;
        double closestZ = Math.clamp(camZ, minZ, maxZ) - camZ;
        double dist = Math.sqrt(closestX * closestX + closestY * closestY + closestZ * closestZ);
        if (dist <= liveLod0RadiusBlocks) {
            return 4;
        }
        double cosCrosshair = computeCosCrosshair(minX, minY, minZ, maxX, maxY, maxZ, closestX, closestY, closestZ);
        if (cosCrosshair < stage1ConeCosThreshold) {
            return 4;
        }
        if (stage2Allowed && cosCrosshair >= stage2ConeCosThreshold
                && projectedPixelsPerCell(STAGE1_TARGET_LOD, dist) > MAX_PX_PER_CELL) {
            return STAGE2_TARGET_LOD;
        }
        int clampedLevel = Math.clamp(currentLevel, 1, 4);
        if (clampedLevel > STAGE1_TARGET_LOD
                && projectedPixelsPerCell(clampedLevel, dist) > MAX_PX_PER_CELL) {
            return STAGE1_TARGET_LOD;
        }
        return 4;
    }

    /** Returns {@code true} when a tile lies inside the full-lens Spyglass cone within {@code 640 m}. */
    public boolean isTileInsideFine1mSpyglassCone(
            double minX, double minZ, double maxX, double maxZ, int minWorldY, int maxWorldY) {
        if (!isZoomActive() || !stage2Allowed) {
            return false;
        }
        double minY = minWorldY;
        double maxY = Math.max(maxWorldY, minWorldY + 1);
        if (hasFrustum && !SectionFrustumCuller.intersectsRelativeAabb(
                frustumPlanes,
                (float) (minX - camX), (float) (minY - camY), (float) (minZ - camZ),
                (float) (maxX - camX), (float) (maxY - camY), (float) (maxZ - camZ))) {
            return false;
        }
        double closestX = Math.clamp(camX, minX, maxX) - camX;
        double closestY = Math.clamp(camY, minY, maxY) - camY;
        double closestZ = Math.clamp(camZ, minZ, maxZ) - camZ;
        double dist = Math.sqrt(closestX * closestX + closestY * closestY + closestZ * closestZ);
        if (dist > 640.0) {
            return false;
        }
        return computeCosCrosshair(minX, minY, minZ, maxX, maxY, maxZ, closestX, closestY, closestZ)
                >= stage2ConeCosThreshold;
    }

    private double computeCosCrosshair(
            double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
            double closestX, double closestY, double closestZ) {
        if (!hasForward) {
            return 1.0;
        }
        double centerX = (minX + maxX) * 0.5 - camX;
        double centerY = (minY + maxY) * 0.5 - camY;
        double centerZ = (minZ + maxZ) * 0.5 - camZ;
        double rayT = centerX * fwdX + centerY * fwdY + centerZ * fwdZ;
        if (rayT <= 0.0 && (closestX * fwdX + closestY * fwdY + closestZ * fwdZ) <= 0.0) {
            return -1.0;
        }
        double clampedT = Math.max(1.0, rayT);
        double nearRayX = Math.clamp(camX + fwdX * clampedT, minX, maxX) - camX;
        double nearRayY = Math.clamp(camY + fwdY * clampedT, minY, maxY) - camY;
        double nearRayZ = Math.clamp(camZ + fwdZ * clampedT, minZ, maxZ) - camZ;
        double nearRayLen = Math.sqrt(nearRayX * nearRayX + nearRayY * nearRayY + nearRayZ * nearRayZ);
        return nearRayLen > 1e-4
                ? ((nearRayX * fwdX + nearRayY * fwdY + nearRayZ * fwdZ) / nearRayLen)
                : 1.0;
    }
}
