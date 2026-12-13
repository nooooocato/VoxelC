package dev.voxelc.core.streaming;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Front-to-back two-stage Band-2 Spyglass focal zoom cone scheduler ({@code Track U3 FR-3}).
 *
 * <p>Drives Band-2 focal refinement strictly within the narrowed view cone using CPU/disk pyramid
 * tile Y-envelopes ({@code 0} zoom-specific GPU readback buffers) so projected cell size stays
 * {@code <= 3.5 px/cell}, hard-capped at {@value #MAX_EXTRA_ZOOM_SLOTS} extra GPU section slots
 * ({@code <= 8 MiB} Stream-0):
 * <ul>
 *   <li><b>Stage 1</b>: Promotes visible zoomed frustum cone tiles to {@code LOD 2} ({@code 4 m / 64 m},
 *       {@code nodeShift = 2}).</li>
 *   <li><b>Stage 2</b>: Refines the frontmost crosshair ridge patch to {@code LOD 1} ({@code 2 m / 32 m},
 *       {@code nodeShift = 1}) strictly after nearer Stage-1 tiles in the crosshair cone are refined,
 *       preventing CE-3 coarse-in-front-of-fine holes.</li>
 * </ul>
 * Coarse parents stay resident on GPU until replacement children upload and swap atomically via
 * {@link VmaRegionArena#commitNodeSwap}.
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

    /** Cosine half-angle threshold defining the Stage-2 crosshair ridge patch ({@code ~6 deg}). */
    public static final double CROSSHAIR_COS_THRESHOLD = 0.9945;

    /** Default narrow Stage-1 zoom cone cosine threshold ({@code ~9.9 deg} half-angle, covers 16:9/21:9 Spyglass). */
    public static final double STAGE1_DEFAULT_CONE_COS_THRESHOLD = 0.985;

    /** CPU/disk coarse pyramid tile carrying its vertical world Y-envelope (blocks). */
    public record CoarseTileEnvelope(long parentNodeKey, int residentLod, int minWorldY, int maxWorldY) {
        public CoarseTileEnvelope {
            if (residentLod < 0 || residentLod > 4) {
                throw new IllegalArgumentException("residentLod must be in [0..4], got " + residentLod);
            }
            if (maxWorldY < minWorldY) {
                throw new IllegalArgumentException("maxWorldY < minWorldY: " + maxWorldY + " < " + minWorldY);
            }
        }
    }

    /** Non-blocking disk pyramid availability query returning the finest on-disk LOD ({@code 1..4}). */
    @FunctionalInterface
    public interface DiskTierAvailability {
        int finestAvailableLod(long parentNodeKey, int desiredTargetLod);
    }

    /** Planned atomic parent-to-children refinement step strictly ordered front-to-back. */
    public record ZoomRefinementPlan(
            long parentNodeKey,
            int fromLod,
            int targetLod,
            int stage,
            double distanceMeters,
            long[] childNodeKeys,
            int extraSlotsRequired
    ) {
    }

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
    private double stage1ConeCosThreshold = STAGE1_DEFAULT_CONE_COS_THRESHOLD;
    private double liveLod0RadiusBlocks = 192.0;
    private int activeExtraZoomSlots;

    /** Computes narrow target-cone diagonal half-angle cosine for {@code targetAbsProjM11} and viewport aspect. */
    public static double targetConeCosForProjM11(float targetAbsProjM11, double aspectRatio) {
        double p11 = (Float.isFinite(targetAbsProjM11) && targetAbsProjM11 > 1.0f) ? targetAbsProjM11 : 14.28148;
        double clampedAspect = Double.isFinite(aspectRatio) ? Math.clamp(aspectRatio, 1.0, 2.5) : (16.0 / 9.0);
        // Diagonal half-FOV with 1.10x margin prevents edge pop-in while rejecting >95% of wide transition frusta.
        double tanHalfDiag = (Math.hypot(1.0, clampedAspect) * 1.10) / p11;
        return Math.clamp(1.0 / Math.hypot(1.0, tanHalfDiag), 0.90, 0.996);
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
        this.stage1ConeCosThreshold = Double.isFinite(stage1ConeCosThreshold)
                ? Math.clamp(stage1ConeCosThreshold, 0.0, 0.9999)
                : STAGE1_DEFAULT_CONE_COS_THRESHOLD;
        this.liveLod0RadiusBlocks = Math.max(16.0, liveLod0RadiusBlocks);
        if (!isZoomActive()) {
            this.activeExtraZoomSlots = 0;
        }
    }

    /** Resets all zoom state and extra-slot accounting on world reload. */
    public void reset() {
        hasFrustum = false;
        hasForward = false;
        lodFocalGain = 1.0f;
        zoomAllowed = true;
        stage1ConeCosThreshold = STAGE1_DEFAULT_CONE_COS_THRESHOLD;
        activeExtraZoomSlots = 0;
    }

    /** Returns {@code true} when focal zoom is permitted and gain exceeds {@link #ZOOM_ACTIVE_GAIN_THRESHOLD}. */
    public boolean isZoomActive() {
        return zoomAllowed && lodFocalGain > ZOOM_ACTIVE_GAIN_THRESHOLD;
    }

    /** Returns currently committed extra GPU section slots held by Band-2 zoom refinements. */
    public int activeExtraZoomSlots() {
        return activeExtraZoomSlots;
    }

    /** Returns remaining extra GPU section slot budget below {@link #MAX_EXTRA_ZOOM_SLOTS}. */
    public int remainingExtraZoomSlots() {
        return Math.max(0, MAX_EXTRA_ZOOM_SLOTS - activeExtraZoomSlots);
    }

    /** Releases {@code slots} previously accounted to retired zoom refinements. */
    public void releaseExtraZoomSlots(int slots) {
        if (slots > 0) {
            activeExtraZoomSlots = Math.max(0, activeExtraZoomSlots - slots);
        }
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
        if (cosCrosshair >= CROSSHAIR_COS_THRESHOLD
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

    /**
     * Plans front-to-back Stage-1 ({@code LOD 2}) and Stage-2 ({@code LOD 1} crosshair) refinements
     * strictly within {@link #MAX_EXTRA_ZOOM_SLOTS} using CPU/disk Y-envelopes and non-blocking
     * {@code diskAvailability}.
     */
    public List<ZoomRefinementPlan> planRefinements(
            List<CoarseTileEnvelope> visibleCoarseTiles,
            DiskTierAvailability diskAvailability,
            int maxStage1PerFrame,
            int maxStage2PerFrame) {
        Objects.requireNonNull(visibleCoarseTiles, "visibleCoarseTiles");
        Objects.requireNonNull(diskAvailability, "diskAvailability");
        if (!isZoomActive() || visibleCoarseTiles.isEmpty() || remainingExtraZoomSlots() <= 0) {
            return List.of();
        }

        List<Candidate> stage1Candidates = new ArrayList<>();
        List<Candidate> stage2Candidates = new ArrayList<>();
        double nearestPendingStage1InCrosshair = Double.POSITIVE_INFINITY;

        for (CoarseTileEnvelope tile : visibleCoarseTiles) {
            int curLod = tile.residentLod();
            if (curLod <= STAGE2_TARGET_LOD) {
                continue;
            }
            long pk = tile.parentNodeKey();
            int nodeShift = PackedNodeKey.nodeShift(pk);
            int extentMeters = 16 << nodeShift;
            double minX = (PackedNodeKey.originSectionX(pk) << 4);
            double minZ = (PackedNodeKey.originSectionZ(pk) << 4);
            double maxX = minX + extentMeters;
            double maxZ = minZ + extentMeters;
            double minY = tile.minWorldY();
            double maxY = Math.max(tile.maxWorldY(), tile.minWorldY() + 1);

            if (hasFrustum && !SectionFrustumCuller.intersectsRelativeAabb(
                    frustumPlanes,
                    (float) (minX - camX), (float) (minY - camY), (float) (minZ - camZ),
                    (float) (maxX - camX), (float) (maxY - camY), (float) (maxZ - camZ))) {
                continue;
            }

            double closestX = Math.clamp(camX, minX, maxX) - camX;
            double closestY = Math.clamp(camY, minY, maxY) - camY;
            double closestZ = Math.clamp(camZ, minZ, maxZ) - camZ;
            double dist = Math.sqrt(closestX * closestX + closestY * closestY + closestZ * closestZ);
            if (dist <= liveLod0RadiusBlocks) {
                continue;
            }

            double cosCrosshair = computeCosCrosshair(
                    minX, minY, minZ, maxX, maxY, maxZ, closestX, closestY, closestZ);
            if (cosCrosshair <= 0.0) {
                continue;
            }

            if (curLod > STAGE1_TARGET_LOD && projectedPixelsPerCell(curLod, dist) > MAX_PX_PER_CELL) {
                int diskLod = Math.clamp(diskAvailability.finestAvailableLod(pk, STAGE1_TARGET_LOD),
                        STAGE1_TARGET_LOD, curLod);
                if (diskLod < curLod) {
                    stage1Candidates.add(new Candidate(tile, diskLod, 1, dist, cosCrosshair));
                    if (cosCrosshair >= CROSSHAIR_COS_THRESHOLD && dist < nearestPendingStage1InCrosshair) {
                        nearestPendingStage1InCrosshair = dist;
                    }
                }
            } else if (curLod == STAGE1_TARGET_LOD
                    && cosCrosshair >= CROSSHAIR_COS_THRESHOLD
                    && projectedPixelsPerCell(STAGE1_TARGET_LOD, dist) > MAX_PX_PER_CELL) {
                int diskLod = Math.clamp(diskAvailability.finestAvailableLod(pk, STAGE2_TARGET_LOD),
                        STAGE2_TARGET_LOD, curLod);
                if (diskLod < curLod) {
                    stage2Candidates.add(new Candidate(tile, diskLod, 2, dist, cosCrosshair));
                }
            }
        }

        // Strict front-to-back ordering prevents CE-3 coarse-in-front-of-fine holes.
        Comparator<Candidate> frontToBack = Comparator.comparingDouble(Candidate::dist);
        stage1Candidates.sort(frontToBack);
        stage2Candidates.sort(frontToBack);

        List<ZoomRefinementPlan> out = new ArrayList<>(
                Math.min(stage1Candidates.size(), Math.max(0, maxStage1PerFrame))
                        + Math.min(stage2Candidates.size(), Math.max(0, maxStage2PerFrame)));
        int plannedExtra = 0;
        int budget = remainingExtraZoomSlots();

        int s1Limit = Math.max(0, maxStage1PerFrame);
        int s1Emitted = 0;
        double furthestScheduledStage1Crosshair = 0.0;
        boolean hasUnscheduledNearerStage1Crosshair = false;
        double unscheduledStage1CrosshairDist = Double.POSITIVE_INFINITY;

        for (Candidate c : stage1Candidates) {
            long[] children = enumerateChildrenInYEnvelope(c.tile().parentNodeKey(), c.targetLod(),
                    c.tile().minWorldY(), c.tile().maxWorldY());
            if (children.length == 0) {
                continue;
            }
            int extraSlots = Math.max(0, children.length - 1);
            if (s1Emitted < s1Limit && plannedExtra + extraSlots <= budget) {
                out.add(new ZoomRefinementPlan(
                        c.tile().parentNodeKey(), c.tile().residentLod(), c.targetLod(),
                        1, c.dist(), children, extraSlots));
                plannedExtra += extraSlots;
                s1Emitted++;
                if (c.cosCrosshair() >= CROSSHAIR_COS_THRESHOLD) {
                    furthestScheduledStage1Crosshair = Math.max(furthestScheduledStage1Crosshair, c.dist());
                }
            } else if (c.cosCrosshair() >= CROSSHAIR_COS_THRESHOLD) {
                hasUnscheduledNearerStage1Crosshair = true;
                unscheduledStage1CrosshairDist = Math.min(unscheduledStage1CrosshairDist, c.dist());
            }
        }

        // Stage-2 crosshair patch obeys front-to-back CE-3 barrier: never refine a distant LOD 2 tile
        // to LOD 1 while a nearer coarse LOD 3/4 tile in the crosshair cone is still unpromoted.
        double stage2BarrierDist = hasUnscheduledNearerStage1Crosshair
                ? unscheduledStage1CrosshairDist
                : nearestPendingStage1InCrosshair;
        int s2Limit = Math.max(0, maxStage2PerFrame);
        int s2Emitted = 0;
        for (Candidate c : stage2Candidates) {
            if (s2Emitted >= s2Limit) {
                break;
            }
            if (c.dist() >= stage2BarrierDist) {
                break;
            }
            long[] children = enumerateChildrenInYEnvelope(c.tile().parentNodeKey(), c.targetLod(),
                    c.tile().minWorldY(), c.tile().maxWorldY());
            if (children.length == 0) {
                continue;
            }
            int extraSlots = Math.max(0, children.length - 1);
            if (plannedExtra + extraSlots > budget) {
                continue;
            }
            out.add(new ZoomRefinementPlan(
                    c.tile().parentNodeKey(), c.tile().residentLod(), c.targetLod(),
                    2, c.dist(), children, extraSlots));
            plannedExtra += extraSlots;
            s2Emitted++;
        }
        return out;
    }

    /**
     * Atomically swaps a planned coarse parent out and its finer replacement children in via
     * {@link VmaRegionArena#commitNodeSwap}, keeping the coarse parent resident on GPU if any child
     * upload or pool reservation fails ({@code 0} zoom holes).
     */
    public VmaRegionArena.SwapResult commitRefinementSwap(
            VmaRegionArena arena,
            ZoomRefinementPlan plan,
            SectionUploadPayload[] childUploads,
            long frameIndex) {
        Objects.requireNonNull(arena, "arena");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(childUploads, "childUploads");
        if (childUploads.length == 0) {
            return new VmaRegionArena.SwapResult(
                    VmaRegionArena.SwapStatus.DEFERRED_BUDGET, 0, 0, 0L, new VmaRegionArena.ResidentSection[0]);
        }
        int deltaSlots = Math.max(0, childUploads.length - 1);
        if (activeExtraZoomSlots + deltaSlots > MAX_EXTRA_ZOOM_SLOTS) {
            return new VmaRegionArena.SwapResult(
                    VmaRegionArena.SwapStatus.DEFERRED_BUDGET, 0, 0, 0L, new VmaRegionArena.ResidentSection[0]);
        }
        VmaRegionArena.SwapResult result = arena.commitNodeSwap(
                frameIndex,
                new long[]{plan.parentNodeKey()},
                childUploads,
                VmaRegionArena.SwapBudget.UNLIMITED);
        if (result.status() == VmaRegionArena.SwapStatus.COMMITTED) {
            activeExtraZoomSlots += deltaSlots;
        }
        return result;
    }

    /** Enumerates aligned child {@link PackedNodeKey}s at {@code targetShift} intersecting {@code [minWorldY..maxWorldY]}. */
    static long[] enumerateChildrenInYEnvelope(long parentKey, int targetShift, int minWorldY, int maxWorldY) {
        int parentShift = PackedNodeKey.nodeShift(parentKey);
        if (targetShift < 0 || targetShift >= parentShift) {
            return new long[0];
        }
        int parentOriginSecX = PackedNodeKey.originSectionX(parentKey);
        int parentOriginSecY = PackedNodeKey.originSectionY(parentKey);
        int parentOriginSecZ = PackedNodeKey.originSectionZ(parentKey);
        int subPerAxis = 1 << (parentShift - targetShift);
        int childSpanSec = 1 << targetShift;
        int childSpanBlocks = childSpanSec << 4;

        int minChildIdxY = Integer.MAX_VALUE;
        int maxChildIdxY = Integer.MIN_VALUE;
        for (int iy = 0; iy < subPerAxis; iy++) {
            int cyMinBlock = (parentOriginSecY + iy * childSpanSec) << 4;
            int cyMaxBlock = cyMinBlock + childSpanBlocks - 1;
            if (cyMaxBlock >= minWorldY && cyMinBlock <= maxWorldY) {
                minChildIdxY = Math.min(minChildIdxY, iy);
                maxChildIdxY = Math.max(maxChildIdxY, iy);
            }
        }
        if (minChildIdxY > maxChildIdxY) {
            return new long[0];
        }
        int ySlices = maxChildIdxY - minChildIdxY + 1;
        long[] keys = new long[subPerAxis * subPerAxis * ySlices];
        int out = 0;
        for (int iy = minChildIdxY; iy <= maxChildIdxY; iy++) {
            int childNy = (parentOriginSecY >> targetShift) + iy;
            for (int iz = 0; iz < subPerAxis; iz++) {
                int childNz = (parentOriginSecZ >> targetShift) + iz;
                for (int ix = 0; ix < subPerAxis; ix++) {
                    int childNx = (parentOriginSecX >> targetShift) + ix;
                    keys[out++] = PackedNodeKey.pack(targetShift, childNx, childNz, childNy);
                }
            }
        }
        return keys;
    }

    private record Candidate(
            CoarseTileEnvelope tile, int targetLod, int stage, double dist, double cosCrosshair) {
    }
}
