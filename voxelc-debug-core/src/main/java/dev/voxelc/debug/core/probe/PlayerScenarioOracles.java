package dev.voxelc.debug.core.probe;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure-Java L0/L2 evaluation oracles for the 6 {@code FR-6} ({@code P3.3}) player-scenario
 * visual &amp; continuity invariants (strictly dev-only in {@code voxelc-debug-core}, {@code 0 B}
 * in release {@code voxelc.jar}).
 */
public final class PlayerScenarioOracles {

    /** Maximum allowed fraction of sky-moat samples between {@code LOD 0} rim and horizon. */
    public static final double MAX_MOAT_GAP_RATIO = 0.01;
    /** Minimum footprint (meters) below which an object counts as an isolated thin column (bamboo). */
    public static final double THIN_COLUMN_THRESHOLD_M = 0.75;
    /** Maximum allowed macro-LOD width (meters) before an isolated thin column counts as bloated. */
    public static final double MAX_THIN_COLUMN_MACRO_WIDTH_M = 2.5;
    /** Maximum allowed CIE76 {@code ΔE} between {@code LOD 0} and {@code LOD >= 1} biome surfaces. */
    public static final double MAX_BIOME_DELTA_E = 12.0;
    /** Minimum required Rec. 709 relative luma contrast across lit vs. shaded macro surfaces. */
    public static final double MIN_LIGHT_CONTRAST_LUMA = 0.08;

    private PlayerScenarioOracles() {
    }

    /** Pixel/section sample testing the 2D XZ Vanilla-RD cylindrical {@code LOD 0} floor. */
    public record RdBoundarySample(
            double horizDistMeters,
            double dist3dMeters,
            int clipmapLod,
            double cameraY
    ) {
    }

    /** Sweep sample checking revisit / {@code /tp} horizon handoff for air moats or holes. */
    public record MoatSweepSample(
            String scenario,
            int horizonHoleCount,
            double emptyMoatGapRatio
    ) {
    }

    /** Cross-LOD presence and horizontal footprint observation ordered {@code LOD 0 -> 1 -> 2 -> 3}. */
    public record CrossLodPresenceSample(
            String targetName,
            boolean[] presentByLod,
            double[] footprintMetersByLod
    ) {
        public CrossLodPresenceSample {
            presentByLod = Objects.requireNonNull(presentByLod, "presentByLod").clone();
            footprintMetersByLod = Objects.requireNonNull(footprintMetersByLod, "footprintMetersByLod").clone();
            if (presentByLod.length != 4 || footprintMetersByLod.length != 4) {
                throw new IllegalArgumentException("Expected length-4 LOD arrays (LOD 0..3)");
            }
        }
    }

    /** Ray/3x3 neighborhood probe checking slope, cave, and shoreline watertightness. */
    public record WatertightProbeSample(
            String roiName,
            int clipmapLod,
            boolean centerIsSky,
            int neighborSkyPinholes
    ) {
    }

    /** Pair of {@code LOD 0} reference RGB and {@code LOD >= 1} macro RGB for biome fidelity. */
    public record BiomeColorPair(
            String biomeSurface,
            boolean greenVegetation,
            float[] lod0Rgb,
            float[] macroRgb
    ) {
        public BiomeColorPair {
            lod0Rgb = validateRgb3(lod0Rgb);
            macroRgb = validateRgb3(macroRgb);
        }
    }

    /** Pair of lit (sunlit/torch) and shaded (underside/cave/night) macro RGB samples at {@code LOD >= 1}. */
    public record MacroLightContrastSample(
            String sceneName,
            int clipmapLod,
            float[] litRgb,
            float[] shadedRgb
    ) {
        public MacroLightContrastSample {
            litRgb = validateRgb3(litRgb);
            shadedRgb = validateRgb3(shadedRgb);
        }
    }

    /** Evaluates {@code P33_VANILLA_RD_BOUNDARY}: 0 samples with {@code horizDist <= vanillaRdBlocks} at {@code LOD >= 1}. */
    public static SemanticVisualOracles.Verdict evaluateVanillaRdCylindrical(
            double vanillaRdBlocks, List<RdBoundarySample> samples) {
        Objects.requireNonNull(samples, "samples");
        if (samples.isEmpty()) {
            return new SemanticVisualOracles.Verdict(
                    "P33_VANILLA_RD_BOUNDARY", false, 0.0, Double.NaN, 0.0, "No samples");
        }
        int violations = 0;
        int maxLodInsideRd = 0;
        for (RdBoundarySample s : samples) {
            if (s.horizDistMeters() <= vanillaRdBlocks && s.clipmapLod() >= 1) {
                violations++;
                maxLodInsideRd = Math.max(maxLodInsideRd, s.clipmapLod());
            }
        }
        boolean passed = violations == 0;
        String detail = String.format(Locale.ROOT,
                "vanillaRd=%.1fm samples=%d insideRdViolations=%d maxLodInsideRd=%d",
                vanillaRdBlocks, samples.size(), violations, maxLodInsideRd);
        return new SemanticVisualOracles.Verdict(
                "P33_VANILLA_RD_BOUNDARY", passed, violations, maxLodInsideRd, samples.size(), detail);
    }

    /** Evaluates {@code P33_ZERO_MOAT_HANDOFF}: 0 horizon holes and {@code emptyMoatGapRatio <= 0.01}. */
    public static SemanticVisualOracles.Verdict evaluateZeroMoatHandoff(List<MoatSweepSample> samples) {
        Objects.requireNonNull(samples, "samples");
        if (samples.isEmpty()) {
            return new SemanticVisualOracles.Verdict(
                    "P33_ZERO_MOAT_HANDOFF", false, 0.0, Double.NaN, 0.0, "No samples");
        }
        int totalHoles = 0;
        double maxGap = 0.0;
        for (MoatSweepSample s : samples) {
            totalHoles += Math.max(0, s.horizonHoleCount());
            maxGap = Math.max(maxGap, s.emptyMoatGapRatio());
        }
        boolean passed = totalHoles == 0 && maxGap <= MAX_MOAT_GAP_RATIO;
        double score = totalHoles + (maxGap > MAX_MOAT_GAP_RATIO ? maxGap * 100.0 : 0.0);
        String detail = String.format(Locale.ROOT,
                "scenarios=%d horizonHoles=%d maxMoatGapRatio=%.4f (<=%.3f)",
                samples.size(), totalHoles, maxGap, MAX_MOAT_GAP_RATIO);
        return new SemanticVisualOracles.Verdict(
                "P33_ZERO_MOAT_HANDOFF", passed, score, totalHoles, maxGap, detail);
    }

    /** Evaluates {@code P33_CROSS_LOD_MONOTONICITY}: 0 ON->OFF->ON flips and 0 isolated column bloats. */
    public static SemanticVisualOracles.Verdict evaluateCrossLodMonotonicity(
            List<CrossLodPresenceSample> samples) {
        Objects.requireNonNull(samples, "samples");
        if (samples.isEmpty()) {
            return new SemanticVisualOracles.Verdict(
                    "P33_CROSS_LOD_MONOTONICITY", false, 0.0, Double.NaN, 0.0, "No samples");
        }
        int flipViolations = 0;
        int bloatViolations = 0;
        for (CrossLodPresenceSample s : samples) {
            boolean[] p = s.presentByLod();
            double[] w = s.footprintMetersByLod();
            boolean dropped = false;
            for (int lod = 0; lod < 4; lod++) {
                if (lod > 0 && p[lod - 1] && !p[lod]) {
                    dropped = true;
                } else if (dropped && p[lod]) {
                    flipViolations++;
                    break;
                }
            }
            if (w[0] > 0.0 && w[0] < THIN_COLUMN_THRESHOLD_M) {
                for (int lod = 1; lod < 4; lod++) {
                    if (w[lod] > MAX_THIN_COLUMN_MACRO_WIDTH_M) {
                        bloatViolations++;
                        break;
                    }
                }
            }
        }
        int totalViolations = flipViolations + bloatViolations;
        boolean passed = totalViolations == 0;
        String detail = String.format(Locale.ROOT,
                "targets=%d flipViolations=%d bloatViolations=%d",
                samples.size(), flipViolations, bloatViolations);
        return new SemanticVisualOracles.Verdict(
                "P33_CROSS_LOD_MONOTONICITY", passed, totalViolations, flipViolations, bloatViolations, detail);
    }

    /** Evaluates {@code P33_WATERTIGHT_TERRAIN}: 0 interior sky holes or 3x3 pinholes on slopes/caves/shores. */
    public static SemanticVisualOracles.Verdict evaluateWatertightTerrain(
            List<WatertightProbeSample> samples) {
        Objects.requireNonNull(samples, "samples");
        if (samples.isEmpty()) {
            return new SemanticVisualOracles.Verdict(
                    "P33_WATERTIGHT_TERRAIN", false, 0.0, Double.NaN, 0.0, "No samples");
        }
        int skyHits = 0;
        int pinholes = 0;
        for (WatertightProbeSample s : samples) {
            if (s.centerIsSky()) {
                skyHits++;
            }
            pinholes += Math.max(0, s.neighborSkyPinholes());
        }
        int total = skyHits + pinholes;
        boolean passed = total == 0;
        String detail = String.format(Locale.ROOT,
                "rois=%d centerSkyHits=%d neighborPinholes=%d", samples.size(), skyHits, pinholes);
        return new SemanticVisualOracles.Verdict(
                "P33_WATERTIGHT_TERRAIN", passed, total, skyHits, pinholes, detail);
    }

    /** Evaluates {@code P33_BIOME_COLOR_FIDELITY}: CIE76 {@code ΔE <= 12.0} and green-dominant grass/forest. */
    public static SemanticVisualOracles.Verdict evaluateBiomeColorFidelity(List<BiomeColorPair> pairs) {
        Objects.requireNonNull(pairs, "pairs");
        if (pairs.isEmpty()) {
            return new SemanticVisualOracles.Verdict(
                    "P33_BIOME_COLOR_FIDELITY", false, 0.0, Double.NaN, 0.0, "No samples");
        }
        double maxDeltaE = 0.0;
        int greenFails = 0;
        for (BiomeColorPair p : pairs) {
            double dE = SemanticVisualOracles.deltaE76(p.lod0Rgb(), p.macroRgb());
            maxDeltaE = Math.max(maxDeltaE, dE);
            if (p.greenVegetation() && !(p.macroRgb()[1] > p.macroRgb()[0] && p.macroRgb()[1] >= p.macroRgb()[2])) {
                greenFails++;
            }
        }
        boolean passed = greenFails == 0 && maxDeltaE <= MAX_BIOME_DELTA_E;
        String detail = String.format(Locale.ROOT,
                "pairs=%d maxDeltaE=%.2f (<=%.1f) greenFails=%d",
                pairs.size(), maxDeltaE, MAX_BIOME_DELTA_E, greenFails);
        return new SemanticVisualOracles.Verdict(
                "P33_BIOME_COLOR_FIDELITY", passed, maxDeltaE, greenFails, pairs.size(), detail);
    }

    /** Evaluates {@code P33_MACRO_LIGHT_CONTRAST}: lit vs. shaded Rec. 709 luma contrast {@code >= 0.08}. */
    public static SemanticVisualOracles.Verdict evaluateMacroLightContrast(
            List<MacroLightContrastSample> samples) {
        Objects.requireNonNull(samples, "samples");
        if (samples.isEmpty()) {
            return new SemanticVisualOracles.Verdict(
                    "P33_MACRO_LIGHT_CONTRAST", false, 0.0, Double.NaN, 0.0, "No samples");
        }
        double minContrast = Double.POSITIVE_INFINITY;
        double maxContrast = 0.0;
        for (MacroLightContrastSample s : samples) {
            double contrast = SemanticVisualOracles.relativeLuma(s.litRgb())
                    - SemanticVisualOracles.relativeLuma(s.shadedRgb());
            minContrast = Math.min(minContrast, contrast);
            maxContrast = Math.max(maxContrast, contrast);
        }
        boolean passed = minContrast >= MIN_LIGHT_CONTRAST_LUMA;
        String detail = String.format(Locale.ROOT,
                "scenes=%d minLumaContrast=%.3f (>=%.2f) maxLumaContrast=%.3f",
                samples.size(), minContrast, MIN_LIGHT_CONTRAST_LUMA, maxContrast);
        return new SemanticVisualOracles.Verdict(
                "P33_MACRO_LIGHT_CONTRAST", passed, minContrast, maxContrast, samples.size(), detail);
    }

    private static float[] validateRgb3(float[] rgb) {
        Objects.requireNonNull(rgb, "rgb");
        if (rgb.length < 3) {
            throw new IllegalArgumentException("Expected at least 3 RGB channels");
        }
        return new float[]{rgb[0], rgb[1], rgb[2]};
    }
}
