package dev.voxelc.debug.core.probe;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure-Java semantic visual &amp; material verification oracles ({@code B1–B3}) complementing
 * {@link TemporalOscilloscope} ({@code [DEC-20261209-01]}).
 *
 * <ul>
 *   <li>{@code B1}: Ocean cross-ring ({@code 0 <-> 1 <-> 2}) surface height parity ({@code |ΔY| <= 0.01m})
 *       and CIE76 color continuity ({@code ΔE <= 12.0}).</li>
 *   <li>{@code B2}: Forest canopy LOD leaf saturation ({@code S >= 0.25}, green-dominant), zero
 *       animated water-sprite UV collision/frame jump, and {@code +Y} bare vs. flora-splat top-face
 *       luma parity ({@code |ΔL| <= 0.15}).</li>
 *   <li>{@code B3}: Stained glass {@code 130–150m} cross-distance CIE76 color continuity
 *       ({@code ΔE <= 8.0}) and zero opaque-solidify visibility pop.</li>
 * </ul>
 */
public final class SemanticVisualOracles {

    /** Maximum permitted vertical step (meters) between ocean LOD rings and true water surface ({@code 62.875m}). */
    public static final double B1_MAX_DELTA_Y_METERS = 0.01;
    /** Maximum permitted CIE76 {@code ΔE} across ocean LOD rings {@code 0 <-> 1 <-> 2}. */
    public static final double B1_MAX_DELTA_E = 12.0;
    /** Canonical still-water surface Y in overworld sea-level blocks ({@code 62 + 14/16 = 62.875m}). */
    public static final double CANONICAL_WATER_SURFACE_Y = 62.875;

    /** Minimum required HSV saturation for biome-tinted forest canopy LOD leaves. */
    public static final double B2_MIN_CANOPY_SATURATION = 0.25;
    /** Minimum atlas UV L1 separation from {@code water_still} sprite to rule out waterlogged-leaf poisoning. */
    public static final double B2_MIN_WATER_UV_SEPARATION = 0.008;
    /** Maximum permitted stationary canopy UV jump across animation ticks (detects water animation leak). */
    public static final double B2_MAX_UV_FRAME_JUMP = 1e-4;
    /** Maximum permitted relative luma difference between bare {@code +Y} and flora-splat {@code +Y} top faces. */
    public static final double B2_MAX_TOP_LUMA_DELTA = 0.15;

    /** Maximum permitted CIE76 {@code ΔE} for stained glass across the {@code 130–150m} distance band. */
    public static final double B3_MAX_DELTA_E = 8.0;

    private SemanticVisualOracles() {
    }

    /** Single ocean pixel observation at a specific Clipmap ring ({@code 0..3}). */
    public record OceanRingSample(
            int clipmapLod,
            int streamType,
            double gpuWorldY,
            double referenceSurfaceY,
            float[] finalRgb
    ) {
        public OceanRingSample {
            finalRgb = validateRgb(finalRgb);
        }
    }

    /** Single forest canopy observation across frames/ticks for {@code B2}. */
    public record CanopySample(
            int clipmapLod,
            float texU,
            float texV,
            float[] finalRgb
    ) {
        public CanopySample {
            finalRgb = validateRgb(finalRgb);
        }
    }

    /** Single stained-glass observation at a measured camera distance ({@code B3}). */
    public record GlassDistanceSample(
            double distanceMeters,
            int streamType,
            boolean opaqueHitOnGlass,
            float[] finalRgb
    ) {
        public GlassDistanceSample {
            finalRgb = validateRgb(finalRgb);
        }
    }

    /** Structured evaluation outcome for a semantic oracle ({@code B1}, {@code B2}, or {@code B3}). */
    public record Verdict(
            String oracleId,
            boolean passed,
            double primaryMetric,
            double secondaryMetric,
            double tertiaryMetric,
            String detail
    ) {
    }

    /**
     * Evaluates {@code B1} ocean cross-ring height alignment ({@code ΔY <= 0.01m}) and CIE76 color
     * continuity ({@code ΔE <= 12.0}) across rings {@code 0 <-> 1 <-> 2}.
     */
    public static Verdict evaluateB1Ocean(List<OceanRingSample> samples) {
        Objects.requireNonNull(samples, "samples");
        if (samples.size() < 2) {
            return new Verdict("B1", false, Double.NaN, Double.NaN, 0.0,
                    "Insufficient ocean ring samples: " + samples.size());
        }
        double maxDeltaY = 0.0;
        for (OceanRingSample s : samples) {
            // Stream-0 opaque LOD water quads directly expose rendered surface height via gpuWorldY.
            // Stream-1 translucent water does not overwrite opaque VIS_BUFFER (hits seabed), so only
            // opaque Stream-0 water surfaces are height-checked against referenceSurfaceY (62.875m).
            if (s.streamType() == 0 && Double.isFinite(s.gpuWorldY()) && Double.isFinite(s.referenceSurfaceY())) {
                maxDeltaY = Math.max(maxDeltaY, Math.abs(s.gpuWorldY() - s.referenceSurfaceY()));
            }
        }
        double maxDeltaE = 0.0;
        for (int i = 0; i < samples.size() - 1; i++) {
            maxDeltaE = Math.max(maxDeltaE, deltaE76(samples.get(i).finalRgb(), samples.get(i + 1).finalRgb()));
        }
        boolean passed = maxDeltaY <= B1_MAX_DELTA_Y_METERS && maxDeltaE <= B1_MAX_DELTA_E;
        String detail = String.format(Locale.ROOT,
                "rings=%d maxDeltaY=%.4fm (<=%.2fm) maxDeltaE=%.2f (<=%.1f)",
                samples.size(), maxDeltaY, B1_MAX_DELTA_Y_METERS, maxDeltaE, B1_MAX_DELTA_E);
        return new Verdict("B1", passed, maxDeltaY, maxDeltaE, samples.size(), detail);
    }

    /**
     * Evaluates {@code B2} forest canopy saturation, water-sprite UV collision / animation jump,
     * and {@code +Y} bare vs. flora-splat top-face luma parity.
     *
     * @param canopyFrames   one or more stationary canopy samples taken across distinct animation ticks
     * @param waterRefTexU   reference {@code water_still} atlas U ({@code NaN} if unavailable)
     * @param waterRefTexV   reference {@code water_still} atlas V ({@code NaN} if unavailable)
     * @param bareTopRgb     optional {@code +Y} bare grass top-face RGB ({@code null} to skip luma check)
     * @param floraTopRgb    optional {@code +Y} flora-splat top-face RGB ({@code null} to skip luma check)
     */
    public static Verdict evaluateB2Canopy(
            List<CanopySample> canopyFrames,
            float waterRefTexU,
            float waterRefTexV,
            float[] bareTopRgb,
            float[] floraTopRgb) {
        Objects.requireNonNull(canopyFrames, "canopyFrames");
        if (canopyFrames.isEmpty()) {
            return new Verdict("B2", false, 0.0, Double.NaN, Double.NaN, "No canopy samples provided");
        }
        double satSum = 0.0;
        boolean allGreenDominant = true;
        boolean waterSpriteCollision = false;
        double maxUvJump = 0.0;
        CanopySample first = canopyFrames.getFirst();
        for (CanopySample s : canopyFrames) {
            satSum += hsvSaturation(s.finalRgb());
            if (!(s.finalRgb()[1] > s.finalRgb()[0] && s.finalRgb()[1] > s.finalRgb()[2])) {
                allGreenDominant = false;
            }
            if (Float.isFinite(waterRefTexU) && Float.isFinite(waterRefTexV)) {
                double uvSep = Math.abs(s.texU() - waterRefTexU) + Math.abs(s.texV() - waterRefTexV);
                if (uvSep < B2_MIN_WATER_UV_SEPARATION) {
                    waterSpriteCollision = true;
                }
            }
            double jump = Math.hypot(s.texU() - first.texU(), s.texV() - first.texV());
            maxUvJump = Math.max(maxUvJump, jump);
        }
        double meanSat = satSum / canopyFrames.size();
        double topLumaDelta = 0.0;
        if (bareTopRgb != null && floraTopRgb != null) {
            topLumaDelta = Math.abs(relativeLuma(validateRgb(bareTopRgb)) - relativeLuma(validateRgb(floraTopRgb)));
        }
        boolean passed = meanSat >= B2_MIN_CANOPY_SATURATION
                && allGreenDominant
                && !waterSpriteCollision
                && maxUvJump <= B2_MAX_UV_FRAME_JUMP
                && topLumaDelta <= B2_MAX_TOP_LUMA_DELTA;
        String detail = String.format(Locale.ROOT,
                "meanSat=%.3f (>=%.2f) greenDom=%s waterUvHit=%s maxUvJump=%.5f (<=%.4f) topLumaDelta=%.3f (<=%.2f)",
                meanSat, B2_MIN_CANOPY_SATURATION, allGreenDominant, waterSpriteCollision,
                maxUvJump, B2_MAX_UV_FRAME_JUMP, topLumaDelta, B2_MAX_TOP_LUMA_DELTA);
        return new Verdict("B2", passed, meanSat, maxUvJump, topLumaDelta, detail);
    }

    /**
     * Evaluates {@code B3} stained glass {@code 130–150m} cross-distance CIE76 {@code ΔE}
     * continuity and ensures no sudden {@code translucent_to_opaque} solidify pop occurs.
     */
    public static Verdict evaluateB3StainedGlass(GlassDistanceSample nearSample, GlassDistanceSample farSample) {
        Objects.requireNonNull(nearSample, "nearSample");
        Objects.requireNonNull(farSample, "farSample");
        double deltaE = deltaE76(nearSample.finalRgb(), farSample.finalRgb());
        boolean solidifyPop = !nearSample.opaqueHitOnGlass() && farSample.opaqueHitOnGlass();
        boolean passed = deltaE <= B3_MAX_DELTA_E && !solidifyPop;
        String detail = String.format(Locale.ROOT,
                "dist=%.1fm->%.1fm deltaE=%.2f (<=%.1f) opaqueHit=%s->%s solidifyPop=%s",
                nearSample.distanceMeters(), farSample.distanceMeters(), deltaE, B3_MAX_DELTA_E,
                nearSample.opaqueHitOnGlass(), farSample.opaqueHitOnGlass(), solidifyPop);
        return new Verdict("B3", passed, deltaE, solidifyPop ? 1.0 : 0.0,
                Math.abs(farSample.distanceMeters() - nearSample.distanceMeters()), detail);
    }

    /** Computes perceptual CIE76 {@code ΔE} between two sRGB {@code [0..1]} triplets (D65). */
    public static double deltaE76(float[] srgbA, float[] srgbB) {
        double[] labA = sRgbToCieLab(srgbA[0], srgbA[1], srgbA[2]);
        double[] labB = sRgbToCieLab(srgbB[0], srgbB[1], srgbB[2]);
        double dL = labA[0] - labB[0];
        double da = labA[1] - labB[1];
        double db = labA[2] - labB[2];
        return Math.sqrt(dL * dL + da * da + db * db);
    }

    /** Computes HSV saturation {@code (max - min) / max} for an sRGB {@code [0..1]} triplet. */
    public static double hsvSaturation(float[] rgb) {
        double r = Math.clamp(rgb[0], 0.0, 1.0);
        double g = Math.clamp(rgb[1], 0.0, 1.0);
        double b = Math.clamp(rgb[2], 0.0, 1.0);
        double max = Math.max(r, Math.max(g, b));
        double min = Math.min(r, Math.min(g, b));
        return max <= 1e-6 ? 0.0 : (max - min) / max;
    }

    /** Computes Rec. 709 relative luma for an sRGB {@code [0..1]} triplet. */
    public static double relativeLuma(float[] rgb) {
        return 0.2126 * Math.clamp(rgb[0], 0.0, 1.0)
                + 0.7152 * Math.clamp(rgb[1], 0.0, 1.0)
                + 0.0722 * Math.clamp(rgb[2], 0.0, 1.0);
    }

    /** Converts sRGB {@code [0..1]} to CIE L*a*b* (D65 illuminant). */
    static double[] sRgbToCieLab(double r, double g, double b) {
        double rl = srgbToLinear(Math.clamp(r, 0.0, 1.0));
        double gl = srgbToLinear(Math.clamp(g, 0.0, 1.0));
        double bl = srgbToLinear(Math.clamp(b, 0.0, 1.0));
        double x = (0.4124564 * rl + 0.3575761 * gl + 0.1804375 * bl) / 0.95047;
        double y = (0.2126729 * rl + 0.7151522 * gl + 0.0721750 * bl) / 1.00000;
        double z = (0.0193339 * rl + 0.1191920 * gl + 0.9503041 * bl) / 1.08883;
        double fx = labF(x);
        double fy = labF(y);
        double fz = labF(z);
        return new double[]{116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz)};
    }

    private static double srgbToLinear(double c) {
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    private static double labF(double t) {
        return t > 0.008856 ? Math.cbrt(t) : (7.787 * t) + (16.0 / 116.0);
    }

    private static float[] validateRgb(float[] rgb) {
        Objects.requireNonNull(rgb, "rgb");
        if (rgb.length < 3) {
            throw new IllegalArgumentException("RGB array must have at least 3 components");
        }
        return new float[]{rgb[0], rgb[1], rgb[2]};
    }
}
