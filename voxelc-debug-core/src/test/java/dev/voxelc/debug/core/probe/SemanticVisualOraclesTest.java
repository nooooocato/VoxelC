package dev.voxelc.debug.core.probe;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure-Java L0 unit tests for {@link SemanticVisualOracles} ({@code B1–B3}) ensuring baseline
 * defects fail RED and fixed optical/geometric values pass GREEN.
 */
final class SemanticVisualOraclesTest {

    @Test
    void b1OceanFailsOnHeightStepOrColorDiscontinuityAndPassesWhenAligned() {
        // Baseline defect: LOD 1/2 ocean quad sits at 64.0m (1.125m above 62.875m) -> RED
        var baseline = List.of(
                new SemanticVisualOracles.OceanRingSample(0, 1, 52.0, 62.875, new float[]{0.18f, 0.57f, 0.64f}),
                new SemanticVisualOracles.OceanRingSample(1, 0, 64.0, 62.875, new float[]{0.21f, 0.67f, 0.75f}),
                new SemanticVisualOracles.OceanRingSample(2, 0, 64.0, 62.875, new float[]{0.18f, 0.57f, 0.64f}));
        SemanticVisualOracles.Verdict bad = SemanticVisualOracles.evaluateB1Ocean(baseline);
        assertFalse(bad.passed(), bad.detail());
        assertTrue(bad.primaryMetric() > 1.0, bad.detail());

        // Fixed: LOD 1 translucent + LOD 2 topDrop4 at 62.875m with matching Beer-Lambert tint -> GREEN
        var fixed = List.of(
                new SemanticVisualOracles.OceanRingSample(0, 1, 52.0, 62.875, new float[]{0.18f, 0.56f, 0.63f}),
                new SemanticVisualOracles.OceanRingSample(1, 1, 52.0, 62.875, new float[]{0.18f, 0.57f, 0.64f}),
                new SemanticVisualOracles.OceanRingSample(2, 0, 62.875, 62.875, new float[]{0.19f, 0.58f, 0.65f}));
        SemanticVisualOracles.Verdict ok = SemanticVisualOracles.evaluateB1Ocean(fixed);
        assertTrue(ok.passed(), ok.detail());
    }

    @Test
    void b2CanopyFailsOnGrayWaterSpriteOrLumaPatchworkAndPassesWhenGreenStatic() {
        // Baseline defect: gray waterlogged leaf (0.525,0.525,0.525) mapped to water_still UV -> RED
        var grayWaterLeaf = List.of(
                new SemanticVisualOracles.CanopySample(2, 0.980f, 0.266f, new float[]{0.525f, 0.525f, 0.525f}),
                new SemanticVisualOracles.CanopySample(2, 0.980f, 0.268f, new float[]{0.525f, 0.525f, 0.525f}));
        SemanticVisualOracles.Verdict bad = SemanticVisualOracles.evaluateB2Canopy(
                grayWaterLeaf, 0.982f, 0.267f, new float[]{0.30f, 0.55f, 0.20f}, new float[]{0.60f, 0.85f, 0.45f});
        assertFalse(bad.passed(), bad.detail());

        // Fixed: green jungle leaf sprite distinct from water_still, zero UV animation jump, matched +Y luma -> GREEN
        var greenLeaf = List.of(
                new SemanticVisualOracles.CanopySample(2, 0.412f, 0.125f, new float[]{0.18f, 0.52f, 0.11f}),
                new SemanticVisualOracles.CanopySample(2, 0.412f, 0.125f, new float[]{0.18f, 0.52f, 0.11f}));
        SemanticVisualOracles.Verdict ok = SemanticVisualOracles.evaluateB2Canopy(
                greenLeaf, 0.982f, 0.267f, new float[]{0.32f, 0.54f, 0.21f}, new float[]{0.34f, 0.56f, 0.22f});
        assertTrue(ok.passed(), ok.detail());
    }

    @Test
    void b3StainedGlassFailsOnSolidifyPopOrColorJumpAndPassesWhenContinuous() {
        // Baseline defect: stained_glass_outer pops to opaque solidifyPreblend + brightSkyBase across 140m -> RED
        var near = new SemanticVisualOracles.GlassDistanceSample(130.0, 0, false, new float[]{0.35f, 0.08f, 0.08f});
        var farPop = new SemanticVisualOracles.GlassDistanceSample(150.0, 1, true, new float[]{0.68f, 0.32f, 0.35f});
        SemanticVisualOracles.Verdict bad = SemanticVisualOracles.evaluateB3StainedGlass(near, farPop);
        assertFalse(bad.passed(), bad.detail());

        // Fixed: remains translucent across 130m -> 150m with continuous color -> GREEN
        var farSmooth = new SemanticVisualOracles.GlassDistanceSample(150.0, 0, false, new float[]{0.36f, 0.09f, 0.09f});
        SemanticVisualOracles.Verdict ok = SemanticVisualOracles.evaluateB3StainedGlass(near, farSmooth);
        assertTrue(ok.passed(), ok.detail());
    }
}
