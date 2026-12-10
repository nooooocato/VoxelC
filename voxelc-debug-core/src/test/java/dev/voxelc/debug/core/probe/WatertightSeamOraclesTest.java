package dev.voxelc.debug.core.probe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure-Java L0 TDD tests for {@link WatertightSeamOracles} covering the 5 mandatory
 * {@code U1-0} watertightness scenes, sub-horizon void/sky-leak detection, and cross-seam
 * {@code ΔE} bounds.
 */
final class WatertightSeamOraclesTest {

    @Test
    void subHorizonVoidScannerDetectsVoidHolesAndMoatsWhileAllowingOpenSkyAboveHorizon() {
        int w = 32;
        int h = 32;
        // Build a synthetic frame:
        // y in [0..11]: open sky (0)
        // y in [12..19]: far LOD 1 terrain (2)
        // y in [20..31]: near LOD 0 terrain (1)
        byte[] clean = new byte[w * h];
        for (int y = 12; y < 20; y++) {
            for (int x = 0; x < w; x++) {
                clean[y * w + x] = 2;
            }
        }
        for (int y = 20; y < h; y++) {
            for (int x = 0; x < w; x++) {
                clean[y * w + x] = 1;
            }
        }

        var okScan = WatertightSeamOracles.scanSubHorizonVoidLeaks(clean, w, h);
        assertEquals(0, okScan.totalVoidBelowHorizonPixels());
        assertEquals(0, okScan.interiorVoidPixels());
        assertEquals(0, okScan.seamMoatPixels());

        // Inject an enclosed void/sky hole inside LOD 0 seafloor (y=24..27, x=10..15)
        // and an LOD 0 <-> LOD 1 moat strip (y=19..20, x=2..9).
        byte[] leaky = clean.clone();
        for (int y = 24; y < 28; y++) {
            for (int x = 10; x < 16; x++) {
                leaky[y * w + x] = 0;
            }
        }
        for (int y = 19; y <= 20; y++) {
            for (int x = 2; x < 10; x++) {
                leaky[y * w + x] = 0;
            }
        }

        var badScan = WatertightSeamOracles.scanSubHorizonVoidLeaks(leaky, w, h);
        assertTrue(badScan.totalVoidBelowHorizonPixels() >= 32,
                "Expected >=32 void/moat pixels below terrain horizon, got " + badScan);
        assertTrue(badScan.interiorVoidPixels() > 0);
        assertTrue(badScan.seamMoatPixels() > 0);
    }

    @Test
    void crossSeamDeltaEEvaluatorEnforcesWaterAndTerrainBounds() {
        var waterOk = WatertightSeamOracles.evaluateCrossSeamColor(
                WatertightSeamOracles.SeamKind.WATER,
                new float[]{0.18f, 0.56f, 0.63f},
                new float[]{0.19f, 0.58f, 0.65f});
        assertTrue(waterOk.passed(), waterOk.detail());
        assertTrue(waterOk.deltaE() <= WatertightSeamOracles.MAX_WATER_SEAM_DELTA_E);

        var waterBad = WatertightSeamOracles.evaluateCrossSeamColor(
                WatertightSeamOracles.SeamKind.WATER,
                new float[]{0.18f, 0.56f, 0.63f},
                new float[]{0.65f, 0.85f, 0.90f});
        assertFalse(waterBad.passed(), waterBad.detail());

        var terrainOk = WatertightSeamOracles.evaluateCrossSeamColor(
                WatertightSeamOracles.SeamKind.TERRAIN,
                new float[]{0.31f, 0.56f, 0.21f},
                new float[]{0.33f, 0.57f, 0.22f});
        assertTrue(terrainOk.passed(), terrainOk.detail());

        var terrainBad = WatertightSeamOracles.evaluateCrossSeamColor(
                WatertightSeamOracles.SeamKind.TERRAIN,
                new float[]{0.31f, 0.56f, 0.21f},
                new float[]{0.55f, 0.30f, 0.20f});
        assertFalse(terrainBad.passed(), terrainBad.detail());
    }

    @Test
    void fiveSceneSuiteRequiresAllFiveScenesAndRejectsAnyVoidBlackRimRotHoleOrSeamDefect() {
        List<WatertightSeamOracles.SceneAuditSample> greenFive = List.of(
                new WatertightSeamOracles.SceneAuditSample(
                        WatertightSeamOracles.SceneKind.SUBMERGED_SEAFLOOR, 12,
                        0, 0, 0, 0, 0, 0, 2.5, 4.0, 120_000),
                new WatertightSeamOracles.SceneAuditSample(
                        WatertightSeamOracles.SceneKind.CLIFF_RIMS, 12,
                        0, 0, 0, 0, 0, 0, Double.NaN, 5.2, 180_000),
                new WatertightSeamOracles.SceneAuditSample(
                        WatertightSeamOracles.SceneKind.HIGH_ALTITUDE_TURN, 12,
                        0, 0, 0, 0, 0, 0, Double.NaN, Double.NaN, 140_000),
                new WatertightSeamOracles.SceneAuditSample(
                        WatertightSeamOracles.SceneKind.LOD_WATER_SEAM, 12,
                        0, 0, 0, 0, 0, 0, 4.1, 6.8, 160_000),
                new WatertightSeamOracles.SceneAuditSample(
                        WatertightSeamOracles.SceneKind.UNLOADED_FRONTIER, 12,
                        0, 0, 0, 0, 0, 0, Double.NaN, Double.NaN, 90_000));
        var passVerdict = WatertightSeamOracles.evaluateFiveSceneSuite(greenFive);
        assertTrue(passVerdict.passed(), passVerdict.detail());
        assertEquals(5, (int) passVerdict.tertiaryMetric());

        // Missing 5th scene (UNLOADED_FRONTIER) -> FAIL
        var incomplete = WatertightSeamOracles.evaluateFiveSceneSuite(greenFive.subList(0, 4));
        assertFalse(incomplete.passed(), incomplete.detail());

        // Defect in CLIFF_RIMS (blackRimSections=2) & HIGH_ALTITUDE_TURN (rotationalHolePixels=64) -> FAIL
        List<WatertightSeamOracles.SceneAuditSample> defective = List.of(
                greenFive.get(0),
                new WatertightSeamOracles.SceneAuditSample(
                        WatertightSeamOracles.SceneKind.CLIFF_RIMS, 12,
                        0, 0, 0, 2, 0, 0, Double.NaN, 5.2, 180_000),
                new WatertightSeamOracles.SceneAuditSample(
                        WatertightSeamOracles.SceneKind.HIGH_ALTITUDE_TURN, 12,
                        0, 0, 0, 0, 64, 0, Double.NaN, Double.NaN, 140_000),
                greenFive.get(3),
                greenFive.get(4));
        var failVerdict = WatertightSeamOracles.evaluateFiveSceneSuite(defective);
        assertFalse(failVerdict.passed(), failVerdict.detail());
        assertTrue(failVerdict.detail().contains("CLIFF_RIMS"));
        assertTrue(failVerdict.detail().contains("HIGH_ALTITUDE_TURN"));
    }

    @Test
    void probeCommandWiresSemanticOraclesRunAndClientCaptureServiceStaysUnder800Lines() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertTrue(repoRoot != null, "Could not locate repository root");

        String probeSrc = Files.readString(repoRoot.resolve("tools/ProbeCommand.java"));
        assertTrue(probeSrc.contains("semanticOraclesRun"),
                "ProbeCommand must wire semanticOraclesRun into Lane-2 verdict output");
        assertTrue(probeSrc.contains("watertight-probe") || probeSrc.contains("handleWatertightProbe"),
                "ProbeCommand must expose the 5-scene watertight oracle probe");

        long captureLines = Files.readAllLines(
                repoRoot.resolve("voxelc-debug-fabric/src/client/java/dev/voxelc/debug/fabric/ClientCaptureService.java"))
                .size();
        assertTrue(captureLines < 800L,
                "ClientCaptureService.java must stay frozen < 800 lines, got " + captureLines);
    }
}
