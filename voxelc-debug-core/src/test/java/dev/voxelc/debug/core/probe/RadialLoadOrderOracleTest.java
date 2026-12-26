package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Pure-Java L0 tests for {@link RadialLoadOrderOracle}, proving concentric radial star-burst
 * loading passes while row-major scanline loading is rejected across both temporal arrival
 * sequences and partial-load spatial snapshots.
 */
@Tag("fast")
final class RadialLoadOrderOracleTest {

    @Test
    void passesConcentricRadialFillAndRejectsRowMajorScanlineArrivalOrder() {
        int camCx = 100;
        int camCz = -50;
        int radius = 8;

        // 1. Concentric radial star-burst (expanding outward ring by ring r=0..8) -> PASS
        List<RadialLoadOrderOracle.ChunkArrival> radialArrivals = new ArrayList<>();
        int seq = 0;
        for (int r = 0; r <= radius; r++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) == r) {
                        radialArrivals.add(
                                new RadialLoadOrderOracle.ChunkArrival(
                                        camCx + dx, camCz + dz, seq++));
                    }
                }
            }
        }
        RadialLoadOrderOracle.Report radialReport =
                RadialLoadOrderOracle.evaluateArrivalSequence(camCx, camCz, radialArrivals);
        assertTrue(
                radialReport.passed(),
                "Concentric radial fill must pass: " + radialReport.summary());
        assertTrue(
                radialReport.spearmanRho() >= 0.90,
                "Expected high Spearman rho: " + radialReport.spearmanRho());
        assertTrue(
                radialReport.farBeforeNearInversionRate() <= 0.05,
                "Expected near-zero far-before-near inversion rate: "
                        + radialReport.farBeforeNearInversionRate());
        assertEquals("RADIAL_CONCENTRIC", radialReport.verdict());

        // 2. Row-major scanline (dz = -R..R, dx = -R..R) -> REJECTED!
        List<RadialLoadOrderOracle.ChunkArrival> rowMajorArrivals = new ArrayList<>();
        int rowSeq = 0;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                rowMajorArrivals.add(
                        new RadialLoadOrderOracle.ChunkArrival(camCx + dx, camCz + dz, rowSeq++));
            }
        }
        RadialLoadOrderOracle.Report rowReport =
                RadialLoadOrderOracle.evaluateArrivalSequence(camCx, camCz, rowMajorArrivals);
        assertFalse(
                rowReport.passed(),
                "Row-major scanline load order MUST be rejected: " + rowReport.summary());
        assertTrue(
                rowReport.spearmanRho() < 0.25,
                "Row-major Spearman rho should be ~0: " + rowReport.spearmanRho());
        assertTrue(
                rowReport.farBeforeNearInversionRate() > 0.25,
                "Row-major scanline must have high far-before-near inversion rate: "
                        + rowReport.farBeforeNearInversionRate());
        assertEquals("ROW_SCAN_OR_NON_RADIAL", rowReport.verdict());
    }

    @Test
    void partialSnapshotAndSessionTrackerDistinguishConcentricDiskFromRowScanHalfPlane() {
        int camCx = 20;
        int camCz = 40;
        int radius = 8;

        // Single partial snapshot: concentric inner disk r <= 5 -> radialAuc ~ 1.0 -> PASS
        List<RadialLoadOrderOracle.ChunkCoord> radialDisk = new ArrayList<>();
        for (int dz = -5; dz <= 5; dz++) {
            for (int dx = -5; dx <= 5; dx++) {
                radialDisk.add(new RadialLoadOrderOracle.ChunkCoord(camCx + dx, camCz + dz));
            }
        }
        RadialLoadOrderOracle.Report diskReport =
                RadialLoadOrderOracle.evaluateSinglePartialSnapshot(
                        camCx, camCz, radius, radialDisk);
        assertTrue(
                diskReport.passed(), "Concentric partial disk must pass: " + diskReport.summary());
        assertTrue(diskReport.radialAuc() >= 0.95, "radialAuc=" + diskReport.radialAuc());

        // Single partial snapshot: row-major top half (dz in [-8..-1]) -> radialAuc <= 0.55 ->
        // REJECTED!
        List<RadialLoadOrderOracle.ChunkCoord> rowHalf = new ArrayList<>();
        for (int dz = -radius; dz <= -1; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                rowHalf.add(new RadialLoadOrderOracle.ChunkCoord(camCx + dx, camCz + dz));
            }
        }
        RadialLoadOrderOracle.Report rowHalfReport =
                RadialLoadOrderOracle.evaluateSinglePartialSnapshot(camCx, camCz, radius, rowHalf);
        assertFalse(
                rowHalfReport.passed(),
                "Row-major half-plane must fail radial AUC: " + rowHalfReport.summary());
        assertTrue(rowHalfReport.radialAuc() < 0.60, "radialAuc=" + rowHalfReport.radialAuc());

        // SessionTracker across live multi-poll snapshots: radial rings pass, row-by-row scan fails
        RadialLoadOrderOracle.SessionTracker radialSession =
                new RadialLoadOrderOracle.SessionTracker();
        RadialLoadOrderOracle.Report lastRadial = null;
        List<RadialLoadOrderOracle.ChunkCoord> accumRadial = new ArrayList<>();
        for (int r = 0; r <= 6; r++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) == r) {
                        accumRadial.add(
                                new RadialLoadOrderOracle.ChunkCoord(camCx + dx, camCz + dz));
                    }
                }
            }
            lastRadial = radialSession.recordSnapshot(camCx, camCz, radius, accumRadial, r == 0);
        }
        assertTrue(
                lastRadial != null && lastRadial.passed(),
                "Radial multi-snapshot session must pass: " + lastRadial);

        RadialLoadOrderOracle.SessionTracker rowSession =
                new RadialLoadOrderOracle.SessionTracker();
        RadialLoadOrderOracle.Report lastRow = null;
        List<RadialLoadOrderOracle.ChunkCoord> accumRow = new ArrayList<>();
        for (int dz = -radius; dz <= 0; dz += 2) {
            for (int rowZ = dz; rowZ <= Math.min(0, dz + 1); rowZ++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    accumRow.add(new RadialLoadOrderOracle.ChunkCoord(camCx + dx, camCz + rowZ));
                }
            }
            lastRow = rowSession.recordSnapshot(camCx, camCz, radius, accumRow, dz == -radius);
        }
        assertTrue(
                lastRow != null && !lastRow.passed(),
                "Row-major multi-snapshot session must fail: " + lastRow);
    }
}
