package dev.voxelc.lod.control;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.LodFocalConstants;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.Objects;

/**
 * Pure stateless desired-LOD field evaluator ({@code Track L-1a FR-2}):
 *
 * <ul>
 *   <li>Computes optical ring radii and screen-space error strictly from <b>baseline (non-sprint)
 *       vertical FOV</b> so sprint/speed FOV toggling ({@code 70 deg <-> 80.5 deg}) causes {@code
 *       0%} ring-tile churn.
 *   <li>Weights node SSE using {@code 1B}'s 2-byte {@code (delta_xz, delta_y)} geometric error
 *       passed through a strictly concave sublinear clamp ({@code cap * d / (d + knee)}) so steep
 *       cliffs refine cleanly while extreme lone spires cannot cause runaway slot blowup.
 *   <li>Folds narrow view-cone Spyglass zoom directly into the desired field (capped at {@link
 *       #MAX_EXTRA_ZOOM_SLOTS} extra zoom slots) while preserving strict {@code 360 deg} rotational
 *       invariance outside the zoom cone.
 * </ul>
 */
public final class LodDesiredField {

    /** Hard ceiling on extra slots admitted solely due to narrow view-cone Spyglass zoom. */
    public static final int MAX_EXTRA_ZOOM_SLOTS = 4096;

    /** Default baseline vertical FOV in degrees (vanilla 70 deg). */
    public static final float DEFAULT_BASELINE_FOV_DEG = 70.0f;

    /** Default perceptual screen-space error threshold in pixels. */
    public static final float DEFAULT_ERROR_PX = 1.5f;

    /**
     * Default half-saturation knee (in meters) for the concave {@code (delta_xz, delta_y)} clamp.
     */
    public static final float DEFAULT_CONCAVE_KNEE_METERS = 2.0f;

    /** Default asymptotic ceiling (in meters) for the concave {@code (delta_xz, delta_y)} clamp. */
    public static final float DEFAULT_CONCAVE_CAP_METERS = 4.0f;

    /** Default narrow Spyglass zoom cone half-angle in degrees. */
    public static final float DEFAULT_ZOOM_HALF_ANGLE_DEG = 12.0f;

    /**
     * Minimum effective viewport height ({@code 720 px}) so small dev windows keep realistic
     * concentric LOD rings.
     */
    public static final int MIN_EFFECTIVE_VIEWPORT_HEIGHT = 720;

    /** Bounded radial refinement gain per clamped error meter ({@code max +25% at 4 m cap}). */
    private static final double DELTA_DISTANCE_BOOST_PER_METER = 0.0625;

    private LodDesiredField() {}

    /**
     * Immutable per-frame camera and policy inputs for {@link LodDesiredField}.
     *
     * <p>{@code liveFovDeg} is carried strictly for diagnostics/telemetry and is NEVER used by
     * baseline ring/SSE calculations (eliminating sprint-FOV churn).
     */
    public record CameraFieldInput(
            double camX,
            double camY,
            double camZ,
            double lookDirX,
            double lookDirY,
            double lookDirZ,
            float baselineFovDeg,
            float liveFovDeg,
            int viewportHeight,
            float errorPx,
            int vanillaRdChunks,
            int horizonRadiusChunks,
            boolean zoomActive,
            float zoomFactor,
            float zoomHalfAngleDeg,
            int maxActiveLod,
            int minSecY,
            int maxSecY,
            boolean allowFine1m,
            float clipmapLodScale) {
        public CameraFieldInput {
            if (!Float.isFinite(baselineFovDeg)
                    || baselineFovDeg <= 1.0f
                    || baselineFovDeg >= 179.0f) {
                throw new IllegalArgumentException(
                        "baselineFovDeg out of (1, 179): " + baselineFovDeg);
            }
            if (viewportHeight <= 0) {
                throw new IllegalArgumentException("viewportHeight must be > 0: " + viewportHeight);
            }
            if (!Float.isFinite(errorPx) || errorPx <= 0.0f) {
                throw new IllegalArgumentException("errorPx must be finite > 0: " + errorPx);
            }
            if (vanillaRdChunks < 1) {
                throw new IllegalArgumentException(
                        "vanillaRdChunks must be >= 1: " + vanillaRdChunks);
            }
            if (horizonRadiusChunks < 1) {
                throw new IllegalArgumentException(
                        "horizonRadiusChunks must be >= 1: " + horizonRadiusChunks);
            }
            if (maxActiveLod < 1 || maxActiveLod > 4) {
                throw new IllegalArgumentException("maxActiveLod out of [1..4]: " + maxActiveLod);
            }
            if (maxSecY < minSecY) {
                throw new IllegalArgumentException(
                        "maxSecY < minSecY: " + maxSecY + " < " + minSecY);
            }
            clipmapLodScale = clampClipmapLodScale(clipmapLodScale);
        }

        /** Back-compatible 19-arg constructor defaulting {@code clipmapLodScale = 1.0f}. */
        public CameraFieldInput(
                double camX,
                double camY,
                double camZ,
                double lookDirX,
                double lookDirY,
                double lookDirZ,
                float baselineFovDeg,
                float liveFovDeg,
                int viewportHeight,
                float errorPx,
                int vanillaRdChunks,
                int horizonRadiusChunks,
                boolean zoomActive,
                float zoomFactor,
                float zoomHalfAngleDeg,
                int maxActiveLod,
                int minSecY,
                int maxSecY,
                boolean allowFine1m) {
            this(
                    camX,
                    camY,
                    camZ,
                    lookDirX,
                    lookDirY,
                    lookDirZ,
                    baselineFovDeg,
                    liveFovDeg,
                    viewportHeight,
                    errorPx,
                    vanillaRdChunks,
                    horizonRadiusChunks,
                    zoomActive,
                    zoomFactor,
                    zoomHalfAngleDeg,
                    maxActiveLod,
                    minSecY,
                    maxSecY,
                    allowFine1m,
                    1.0f);
        }

        /** Returns a copy with {@code clipmapLodScale} clamped into {@code [0.25, 4.0]}. */
        public CameraFieldInput withClipmapLodScale(float scale) {
            return new CameraFieldInput(
                    camX,
                    camY,
                    camZ,
                    lookDirX,
                    lookDirY,
                    lookDirZ,
                    baselineFovDeg,
                    liveFovDeg,
                    viewportHeight,
                    errorPx,
                    vanillaRdChunks,
                    horizonRadiusChunks,
                    zoomActive,
                    zoomFactor,
                    zoomHalfAngleDeg,
                    maxActiveLod,
                    minSecY,
                    maxSecY,
                    allowFine1m,
                    scale);
        }

        /**
         * Standard factory with Overworld default Y bounds ({@code [-4..19]}), {@code 1.5 px}
         * error, {@code 12 deg} zoom cone, and {@code clipmapLodScale = 1.0f}.
         */
        public static CameraFieldInput standard(
                double camX,
                double camY,
                double camZ,
                double lookDirX,
                double lookDirY,
                double lookDirZ,
                float baselineFovDeg,
                float liveFovDeg,
                int viewportHeight,
                int vanillaRdChunks,
                int horizonRadiusChunks,
                boolean zoomActive,
                float zoomFactor,
                int maxActiveLod) {
            return new CameraFieldInput(
                    camX,
                    camY,
                    camZ,
                    lookDirX,
                    lookDirY,
                    lookDirZ,
                    baselineFovDeg,
                    liveFovDeg,
                    viewportHeight,
                    DEFAULT_ERROR_PX,
                    vanillaRdChunks,
                    horizonRadiusChunks,
                    zoomActive,
                    zoomFactor,
                    DEFAULT_ZOOM_HALF_ANGLE_DEG,
                    maxActiveLod,
                    -4,
                    19,
                    true,
                    1.0f);
        }
    }

    /** Monotone baseline-FOV ring outer radii in blocks (strictly sprint-FOV invariant). */
    public record BaselineRingRadii(
            double r0Blocks,
            double r1Fine1mBlocks,
            double r1Blocks,
            double r2Blocks,
            double r3Blocks,
            double rMaxBlocks,
            double baselineFocalPixelsY) {
        public BaselineRingRadii(
                double r0Blocks,
                double r1Fine1mBlocks,
                double r1Blocks,
                double r2Blocks,
                double r3Blocks,
                double rMaxBlocks) {
            this(r0Blocks, r1Fine1mBlocks, r1Blocks, r2Blocks, r3Blocks, rMaxBlocks, 1028.3);
        }
    }

    /** Per-node desired LOD evaluation outcome. */
    public record DesiredNodeResult(
            int desiredLod,
            boolean fine1mDesired,
            boolean zoomBoosted,
            double effectiveDeltaMeters,
            double ssePx,
            double nearestDistMeters,
            double viewRayCosAngle) {}

    /** Zero-allocation reusable holder for hot-loop {@link #evaluateNodeMetersInto} evaluations. */
    public static final class MutableDesiredNodeResult {
        public int desiredLod;
        public boolean fine1mDesired;
        public boolean zoomBoosted;
        public double effectiveDeltaMeters;
        public double ssePx;
        public double nearestDistMeters;
        public double viewRayCosAngle;

        /**
         * Materializes an immutable {@link DesiredNodeResult} snapshot only for accepted
         * candidates.
         */
        public DesiredNodeResult toImmutable() {
            return new DesiredNodeResult(
                    desiredLod,
                    fine1mDesired,
                    zoomBoosted,
                    effectiveDeltaMeters,
                    ssePx,
                    nearestDistMeters,
                    viewRayCosAngle);
        }
    }

    /**
     * Computes screen-space vertical focal length in pixels strictly from {@code baselineFovDeg}
     * with a {@code 720p} floor.
     */
    public static float baselineFocalPixelsY(int viewportHeight, float baselineFovDeg) {
        if (viewportHeight <= 0
                || !Float.isFinite(baselineFovDeg)
                || baselineFovDeg <= 1.0f
                || baselineFovDeg >= 179.0f) {
            return 1028.3f;
        }
        int effectiveHeight = Math.max(viewportHeight, MIN_EFFECTIVE_VIEWPORT_HEIGHT);
        double halfRad = Math.toRadians(baselineFovDeg) * 0.5;
        double p11 = 1.0 / Math.tan(halfRad);
        return (float) (0.5 * effectiveHeight * p11);
    }

    /**
     * Passes {@code (deltaXzMeters, deltaYMeters)} through a strictly concave, sublinear saturating
     * clamp {@code cap * d / (d + knee)} bounded by {@link #DEFAULT_CONCAVE_CAP_METERS}.
     */
    public static double concaveClampDeltaMeters(float deltaXzMeters, float deltaYMeters) {
        double dxz = Float.isFinite(deltaXzMeters) ? Math.max(0.0, deltaXzMeters) : 0.0;
        double dy = Float.isFinite(deltaYMeters) ? Math.max(0.0, deltaYMeters) : 0.0;
        double raw = Math.max(dxz, dy);
        if (raw <= 0.0) {
            return 0.0;
        }
        return DEFAULT_CONCAVE_CAP_METERS * (raw / (raw + DEFAULT_CONCAVE_KNEE_METERS));
    }

    /**
     * Decodes {@code 1B} 2-byte {@code (deltaXzU8, deltaYU8)} via {@link
     * VclodV5Codec#decodeDeltaMeters(int)} and applies the concave clamp.
     */
    public static double concaveClampDeltaU8(int deltaXzU8, int deltaYU8) {
        return concaveClampDeltaMeters(
                VclodV5Codec.decodeDeltaMeters(deltaXzU8),
                VclodV5Codec.decodeDeltaMeters(deltaYU8));
    }

    /**
     * Clamps {@code clipmapLodScale} into {@code [0.25, 4.0]} (defaulting non-finite inputs to
     * {@code 1.0}).
     */
    public static float clampClipmapLodScale(float scale) {
        return Float.isFinite(scale) ? Math.clamp(scale, 0.25f, 4.0f) : 1.0f;
    }

    /**
     * Computes effective pixel error threshold {@code max(0.25, errorPx) / clamp(clipmapLodScale,
     * 0.25, 4.0)}. Larger {@code clipmapLodScale} lowers effective pixel error and expands optical
     * detail rings outward.
     */
    public static double effectiveErrorPx(float errorPx, float clipmapLodScale) {
        return Math.max(0.25, errorPx) / clampClipmapLodScale(clipmapLodScale);
    }

    /**
     * Solves monotone baseline ring outer radii in blocks using strictly {@code baselineFovDeg}.
     */
    public static BaselineRingRadii solveBaselineRingRadii(CameraFieldInput input) {
        Objects.requireNonNull(input, "input");
        float fy = baselineFocalPixelsY(input.viewportHeight(), input.baselineFovDeg());
        double eps = effectiveErrorPx(input.errorPx(), input.clipmapLodScale());
        double rMax = Math.max(32.0, input.horizonRadiusChunks() * 16.0);
        double rdBlocks = input.vanillaRdChunks() * 16.0;
        double r0 = Math.clamp(rdBlocks + 16.0, Math.min(48.0, rMax), rMax);

        double fineStep = Math.max(48.0, Math.min(160.0, rdBlocks * 0.5));
        double r1Fine = input.allowFine1m() ? Math.min(rMax, r0 + fineStep) : r0;

        double r1Min = Math.min(rMax, r0 + Math.max(64.0, Math.min(256.0, rdBlocks * 0.5)));
        double r1 = Math.clamp(fy / eps, r1Min, rMax);
        if (r1Fine > r1) {
            r1Fine = r1;
        }

        double r2Min = Math.min(rMax, r1 + Math.max(128.0, Math.min(512.0, rdBlocks)));
        double r2 = Math.clamp((fy * 2.0) / eps, r2Min, rMax);

        double r3Min = Math.min(rMax, r2 + Math.max(256.0, Math.min(1024.0, rdBlocks * 2.0)));
        double r3 = Math.clamp((fy * 4.0) / eps, r3Min, rMax);

        return new BaselineRingRadii(r0, r1Fine, r1, r2, r3, rMax, fy);
    }

    /**
     * Evaluates desired LOD and SSE for a node using quantized {@code (deltaXzU8, deltaYU8)} from
     * {@link VclodV5Codec}.
     */
    public static DesiredNodeResult evaluateNode(
            CameraFieldInput input, long canonicalNodeKey, int deltaXzU8, int deltaYU8) {
        return evaluateNodeMeters(
                input,
                canonicalNodeKey,
                VclodV5Codec.decodeDeltaMeters(deltaXzU8),
                VclodV5Codec.decodeDeltaMeters(deltaYU8));
    }

    /**
     * Evaluates desired LOD and SSE for a node using raw geometric error meters {@code
     * (deltaXzMeters, deltaYMeters)}.
     */
    public static DesiredNodeResult evaluateNodeMeters(
            CameraFieldInput input,
            long canonicalNodeKey,
            float deltaXzMeters,
            float deltaYMeters) {
        Objects.requireNonNull(input, "input");
        BaselineRingRadii radii = solveBaselineRingRadii(input);
        return evaluateNodeMeters(input, radii, canonicalNodeKey, deltaXzMeters, deltaYMeters);
    }

    /** Zero-recomputation overload accepting pre-solved {@link BaselineRingRadii}. */
    public static DesiredNodeResult evaluateNodeMeters(
            CameraFieldInput input,
            BaselineRingRadii radii,
            long canonicalNodeKey,
            float deltaXzMeters,
            float deltaYMeters) {
        MutableDesiredNodeResult out = new MutableDesiredNodeResult();
        evaluateNodeMetersInto(input, radii, canonicalNodeKey, deltaXzMeters, deltaYMeters, out);
        return out.toImmutable();
    }

    /**
     * Zero-allocation overload populating caller-owned {@code out} with pre-solved {@link
     * BaselineRingRadii}.
     */
    public static void evaluateNodeMetersInto(
            CameraFieldInput input,
            BaselineRingRadii radii,
            long canonicalNodeKey,
            float deltaXzMeters,
            float deltaYMeters,
            MutableDesiredNodeResult out) {
        long canonical = PackedNodeKey.stripTier(canonicalNodeKey);
        int shift = PackedNodeKey.nodeShift(canonical);
        double extent = PackedNodeKey.extentMeters(canonical);
        double minX = PackedNodeKey.originSectionX(canonical) * 16.0;
        double minY = PackedNodeKey.originSectionY(canonical) * 16.0;
        double minZ = PackedNodeKey.originSectionZ(canonical) * 16.0;
        double maxX = minX + extent;
        double maxY = minY + extent;
        double maxZ = minZ + extent;

        double dx =
                input.camX() < minX
                        ? (minX - input.camX())
                        : (input.camX() > maxX ? (input.camX() - maxX) : 0.0);
        double dz =
                input.camZ() < minZ
                        ? (minZ - input.camZ())
                        : (input.camZ() > maxZ ? (input.camZ() - maxZ) : 0.0);
        double nearestHoriz = Math.sqrt(dx * dx + dz * dz);

        double clampedDelta = concaveClampDeltaMeters(deltaXzMeters, deltaYMeters);
        double deltaGain = 1.0 + (clampedDelta * DELTA_DISTANCE_BOOST_PER_METER);

        boolean zoomBoosted = false;
        double viewRayCos = 0.0;
        double zoomGain = 1.0;
        if (input.zoomActive() && Float.isFinite(input.zoomFactor()) && input.zoomFactor() > 1.0f) {
            double lookLen =
                    Math.sqrt(
                            input.lookDirX() * input.lookDirX()
                                    + input.lookDirY() * input.lookDirY()
                                    + input.lookDirZ() * input.lookDirZ());
            if (lookLen > 1e-6) {
                double lx = input.lookDirX() / lookLen;
                double ly = input.lookDirY() / lookLen;
                double lz = input.lookDirZ() / lookLen;
                double cx = (minX + maxX) * 0.5 - input.camX();
                double cy = (minY + maxY) * 0.5 - input.camY();
                double cz = (minZ + maxZ) * 0.5 - input.camZ();
                double centerDist = Math.sqrt(cx * cx + cy * cy + cz * cz);
                if (centerDist > 1e-4) {
                    viewRayCos = (cx * lx + cy * ly + cz * lz) / centerDist;
                    double halfAngleRad =
                            Math.toRadians(Math.clamp(input.zoomHalfAngleDeg(), 1.0f, 30.0f));
                    double boundRadius = extent * 0.8660254037844386; // sqrt(3)/2 * extent
                    double angRadius =
                            centerDist <= boundRadius
                                    ? Math.PI
                                    : Math.asin(boundRadius / centerDist);
                    double angle = Math.acos(Math.clamp(viewRayCos, -1.0, 1.0));
                    if (angle - angRadius <= halfAngleRad) {
                        zoomBoosted = true;
                        zoomGain =
                                Math.min(input.zoomFactor(), LodFocalConstants.MAX_LOD_FOCAL_GAIN);
                    }
                }
            }
        }

        double fy = radii.baselineFocalPixelsY();
        double baseCellMeters = (double) (1 << Math.max(1, shift));
        double effectiveErrorMeters = baseCellMeters + (0.5 * clampedDelta);
        double ssePx = (fy * zoomGain * effectiveErrorMeters) / Math.max(1.0, nearestHoriz);

        double effectiveDist = nearestHoriz / (zoomGain * deltaGain);
        int maxLod = input.maxActiveLod();
        int desiredLod;
        if (effectiveDist <= radii.r1Blocks()) {
            desiredLod = 1;
        } else if (effectiveDist <= radii.r2Blocks()) {
            desiredLod = Math.min(2, maxLod);
        } else if (effectiveDist <= radii.r3Blocks()) {
            desiredLod = Math.min(3, maxLod);
        } else {
            desiredLod = maxLod;
        }

        boolean fine1mDesired =
                input.allowFine1m() && desiredLod == 1 && effectiveDist <= radii.r1Fine1mBlocks();

        out.desiredLod = desiredLod;
        out.fine1mDesired = fine1mDesired;
        out.zoomBoosted = zoomBoosted;
        out.effectiveDeltaMeters = clampedDelta;
        out.ssePx = ssePx;
        out.nearestDistMeters = nearestHoriz;
        out.viewRayCosAngle = viewRayCos;
    }
}
