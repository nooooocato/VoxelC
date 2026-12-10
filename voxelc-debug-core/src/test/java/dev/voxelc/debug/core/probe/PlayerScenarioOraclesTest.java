package dev.voxelc.debug.core.probe;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure-Java L0 TDD tests for the 6 {@code FR-6} / {@code P3.3} player-scenario continuity &amp; visual
 * oracles in {@link PlayerScenarioOracles}.
 */
final class PlayerScenarioOraclesTest {

    @Test
    void vanillaRdCylindricalOracleDetectsLod1InsideRdIncludingHighAltitudeAndPassesAtLod0() {
        double vanillaRdBlocks = 192.0; // RD=12 -> 12 * 16 = 192m
        // Red: player at Y=400 looking straight down (horizDist=24m <= 192m, dist3d=336m) sees LOD 2 -> FAIL!
        var leaky = List.of(
                new PlayerScenarioOracles.RdBoundarySample(24.0, 336.0, 2, 400.0),
                new PlayerScenarioOracles.RdBoundarySample(160.0, 370.0, 1, 400.0),
                new PlayerScenarioOracles.RdBoundarySample(240.0, 412.0, 1, 400.0));
        var bad = PlayerScenarioOracles.evaluateVanillaRdCylindrical(vanillaRdBlocks, leaky);
        assertEquals("P33_VANILLA_RD_BOUNDARY", bad.oracleId());
        assertFalse(bad.passed(), bad.detail());
        assertEquals(2.0, bad.primaryMetric(), 1e-6);

        // Green: all samples with horizDist <= 192m are strictly LOD 0; outside RD transitions to LOD 1..3
        var clean = List.of(
                new PlayerScenarioOracles.RdBoundarySample(24.0, 336.0, 0, 400.0),
                new PlayerScenarioOracles.RdBoundarySample(160.0, 165.0, 0, 64.0),
                new PlayerScenarioOracles.RdBoundarySample(188.0, 290.0, 0, 200.0),
                new PlayerScenarioOracles.RdBoundarySample(240.0, 412.0, 1, 400.0));
        var ok = PlayerScenarioOracles.evaluateVanillaRdCylindrical(vanillaRdBlocks, clean);
        assertTrue(ok.passed(), ok.detail());
        assertEquals(0.0, ok.primaryMetric(), 1e-6);
    }

    @Test
    void zeroMoatHandoffOracleDetectsRevisitOrTpSkyBandMoatAndPassesOnAtomicHandoff() {
        // Red: horizonHoleCount > 0 or empty sky moat ring around horizon -> FAIL!
        var moatSamples = List.of(
                new PlayerScenarioOracles.MoatSweepSample("revisit", 2, 0.14),
                new PlayerScenarioOracles.MoatSweepSample("tp_return", 0, 0.08));
        var bad = PlayerScenarioOracles.evaluateZeroMoatHandoff(moatSamples);
        assertFalse(bad.passed(), bad.detail());
        assertTrue(bad.primaryMetric() >= 2.0, bad.detail());

        // Green: 0 horizon holes and 0.0 empty moat ratio on revisit and /tp return
        var atomicSamples = List.of(
                new PlayerScenarioOracles.MoatSweepSample("revisit", 0, 0.0),
                new PlayerScenarioOracles.MoatSweepSample("tp_return", 0, 0.0));
        var ok = PlayerScenarioOracles.evaluateZeroMoatHandoff(atomicSamples);
        assertTrue(ok.passed(), ok.detail());
    }

    @Test
    void crossLodMonotonicityOracleDetectsFlipFlopOrBloatAndPassesWhenMonotonic() {
        // Red: ON -> OFF -> ON flip across LOD 0..3 (present at LOD 0, missing at LOD 1, reappears at LOD 2)
        var flipFlop = List.of(
                new PlayerScenarioOracles.CrossLodPresenceSample("bamboo_stand",
                        new boolean[]{true, false, true, false}, new double[]{0.3, 0.0, 4.0, 0.0}));
        var badFlip = PlayerScenarioOracles.evaluateCrossLodMonotonicity(flipFlop);
        assertFalse(badFlip.passed(), badFlip.detail());

        // Red: isolated 1-block thin bamboo stalk inflates to full 8m width at LOD 3
        var bloated = List.of(
                new PlayerScenarioOracles.CrossLodPresenceSample("single_bamboo",
                        new boolean[]{true, false, false, false}, new double[]{0.2, 4.0, 0.0, 0.0}));
        var badBloat = PlayerScenarioOracles.evaluateCrossLodMonotonicity(bloated);
        assertFalse(badBloat.passed(), badBloat.detail());

        // Green: monotonic dense grove (LOD 0 -> 1 -> 2 -> 3 or LOD 0 -> 1 -> off) with bounded footprint
        var monotonic = List.of(
                new PlayerScenarioOracles.CrossLodPresenceSample("bamboo_grove",
                        new boolean[]{true, true, true, false}, new double[]{2.0, 2.0, 4.0, 0.0}),
                new PlayerScenarioOracles.CrossLodPresenceSample("oak_tree",
                        new boolean[]{true, true, true, true}, new double[]{5.0, 5.0, 6.0, 8.0}));
        var ok = PlayerScenarioOracles.evaluateCrossLodMonotonicity(monotonic);
        assertTrue(ok.passed(), ok.detail());
    }

    @Test
    void watertightTerrainOracleDetectsSlopeCaveAndShorelineHolesAndPassesWhenSealed() {
        // Red: cave mouth & 45-degree cliff slope expose sky pinholes inside geometry ROI
        var leaky = List.of(
                new PlayerScenarioOracles.WatertightProbeSample("slope_45", 1, false, 1),
                new PlayerScenarioOracles.WatertightProbeSample("cave_interior", 2, true, 0),
                new PlayerScenarioOracles.WatertightProbeSample("shoreline", 2, false, 0));
        var bad = PlayerScenarioOracles.evaluateWatertightTerrain(leaky);
        assertFalse(bad.passed(), bad.detail());
        assertEquals(2.0, bad.primaryMetric(), 1e-6);

        // Green: zero sky center hits and zero neighbor pinholes across slope, cave, shoreline
        var sealed = List.of(
                new PlayerScenarioOracles.WatertightProbeSample("slope_45", 1, false, 0),
                new PlayerScenarioOracles.WatertightProbeSample("cave_interior", 2, false, 0),
                new PlayerScenarioOracles.WatertightProbeSample("shoreline", 2, false, 0));
        var ok = PlayerScenarioOracles.evaluateWatertightTerrain(sealed);
        assertTrue(ok.passed(), ok.detail());
    }

    @Test
    void biomeColorFidelityOracleDetectsDirtBrownGrassOrHighDeltaEAndPassesWhenAccurate() {
        // Red: LOD 2 grass meadow turned brown dirt (0.48, 0.34, 0.22) relative to LOD 0 green grass (0.31, 0.56, 0.21)
        var dirty = List.of(
                new PlayerScenarioOracles.BiomeColorPair(
                        "plains_grass", true, new float[]{0.31f, 0.56f, 0.21f}, new float[]{0.48f, 0.34f, 0.22f}),
                new PlayerScenarioOracles.BiomeColorPair(
                        "beach_sand", false, new float[]{0.82f, 0.78f, 0.58f}, new float[]{0.80f, 0.76f, 0.56f}));
        var bad = PlayerScenarioOracles.evaluateBiomeColorFidelity(dirty);
        assertFalse(bad.passed(), bad.detail());

        // Green: grass stays green-dominant with small CIE76 deltaE <= 12.0; forest/beach match LOD 0
        var accurate = List.of(
                new PlayerScenarioOracles.BiomeColorPair(
                        "plains_grass", true, new float[]{0.31f, 0.56f, 0.21f}, new float[]{0.33f, 0.57f, 0.22f}),
                new PlayerScenarioOracles.BiomeColorPair(
                        "forest_canopy", true, new float[]{0.18f, 0.48f, 0.14f}, new float[]{0.19f, 0.49f, 0.15f}),
                new PlayerScenarioOracles.BiomeColorPair(
                        "beach_sand", false, new float[]{0.82f, 0.78f, 0.58f}, new float[]{0.81f, 0.77f, 0.57f}));
        var ok = PlayerScenarioOracles.evaluateBiomeColorFidelity(accurate);
        assertTrue(ok.passed(), ok.detail());
    }

    @Test
    void macroLightContrastOracleDetectsFlatWashedOutLightingAndPassesWithShadedDepth() {
        // Red: flat washed-out LOD 2 lighting across canopy top, shaded underside, and dark cave (contrast < 0.08)
        var flat = List.of(
                new PlayerScenarioOracles.MacroLightContrastSample("canopy_overhang", 2,
                        new float[]{0.55f, 0.58f, 0.52f}, new float[]{0.54f, 0.57f, 0.51f}),
                new PlayerScenarioOracles.MacroLightContrastSample("night_torch_village", 2,
                        new float[]{0.18f, 0.18f, 0.20f}, new float[]{0.17f, 0.17f, 0.19f}));
        var bad = PlayerScenarioOracles.evaluateMacroLightContrast(flat);
        assertFalse(bad.passed(), bad.detail());

        // Green: crisp sunlight vs shadow gradient in forest overhang, cave mouth, cliff, and warm torch pool
        var contrasted = List.of(
                new PlayerScenarioOracles.MacroLightContrastSample("canopy_overhang", 2,
                        new float[]{0.34f, 0.62f, 0.22f}, new float[]{0.11f, 0.20f, 0.08f}),
                new PlayerScenarioOracles.MacroLightContrastSample("cave_mouth", 2,
                        new float[]{0.48f, 0.48f, 0.48f}, new float[]{0.06f, 0.06f, 0.07f}),
                new PlayerScenarioOracles.MacroLightContrastSample("night_torch_village", 1,
                        new float[]{0.68f, 0.52f, 0.28f}, new float[]{0.05f, 0.06f, 0.09f}));
        var ok = PlayerScenarioOracles.evaluateMacroLightContrast(contrasted);
        assertTrue(ok.passed(), ok.detail());
        assertTrue(ok.primaryMetric() >= 0.10, ok.detail());
    }
}
