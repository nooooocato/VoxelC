package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.testutil.AllocationAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L0/L2 tests for {@link Stream1SectionScratch} (2.2 KB L1 core bitsets) and {@link
 * TopologicalQuadClassifier} 18^3 SWAR exterior-air flood-fill &amp; conservative 2-shell erosion.
 */
final class TopologicalQuadClassifierTest {

    @Test
    void stream1SectionScratchCoreSwarFootprintFitsTwoPointTwoKilobytesL1() {
        Stream1SectionScratch scratch = new Stream1SectionScratch();
        assertTrue(
                scratch.coreSwarBitsetBytes() <= 2_304,
                "3x long[92] SWAR 18^3 occupancy/air/canopy bitsets must fit <= 2.2 KB L1, got "
                        + scratch.coreSwarBitsetBytes()
                        + " B");
    }

    @Test
    void swarExteriorAirCullsSealedCavitiesAtZeroMetersAndPreservesOpenCavities() {
        Stream1SectionScratch scratch = new Stream1SectionScratch();
        scratch.clear();

        // Construct a closed 5x5x5 stone vault at [2..6]^3 enclosing an interior [3..5]^3 cavity.
        for (int y = 2; y <= 6; y++) {
            for (int z = 2; z <= 6; z++) {
                for (int x = 2; x <= 6; x++) {
                    boolean shell = x == 2 || x == 6 || y == 2 || y == 6 || z == 2 || z == 6;
                    if (shell) {
                        scratch.setSolid(x, y, z);
                    }
                }
            }
        }
        TopologicalQuadClassifier.floodFillExteriorAir(scratch);

        // Sealed cavity interior cells must NOT be exterior-reachable.
        assertTrue(
                TopologicalQuadClassifier.isSealedCavityCell(scratch, 4, 4, 4),
                "Sealed vault interior must be flagged as SEALED (culled at 0m)");
        assertFalse(TopologicalQuadClassifier.isExteriorReachable(scratch, 3, 3, 3));

        // Open a 1-block louver/stair/hopper shaft at (6, 4, 4) connecting the interior cavity to
        // exterior air.
        scratch.clearSolid(6, 4, 4);
        TopologicalQuadClassifier.floodFillExteriorAir(scratch);

        // Open courtyard / pipe / louver / hopper interior must become 100% EXTERIOR (0 false
        // holes).
        assertTrue(
                TopologicalQuadClassifier.isExteriorReachable(scratch, 4, 4, 4),
                "Open vault with 1-cell louver must flood cleanly to EXTERIOR");
        assertFalse(TopologicalQuadClassifier.isSealedCavityCell(scratch, 3, 5, 3));
    }

    @Test
    @Tag("integration")
    void floodFillAndTwoShellCanopyErosionRunWithZeroHeapAllocations() {
        Stream1SectionScratch scratch = new Stream1SectionScratch();
        scratch.clear();
        for (int y = 2; y <= 10; y++) {
            for (int z = 2; z <= 10; z++) {
                for (int x = 2; x <= 10; x++) {
                    scratch.setVolumetricCanopy(x, y, z, false);
                }
            }
        }
        TopologicalQuadClassifier.floodFillExteriorAir(scratch);
        TopologicalQuadClassifier.erodeCanopyTwoShells(scratch);
        assertTrue(TopologicalQuadClassifier.isCanopyShell0(scratch, 2, 6, 6));
        assertTrue(TopologicalQuadClassifier.isCanopyShell1(scratch, 3, 6, 6));
        assertFalse(TopologicalQuadClassifier.isCanopyShell0(scratch, 6, 6, 6));
        assertFalse(TopologicalQuadClassifier.isCanopyShell1(scratch, 6, 6, 6));

        long t0 = System.nanoTime();
        AllocationAssertions.assertZeroAllocations(
                500,
                1_000,
                () -> {
                    TopologicalQuadClassifier.floodFillExteriorAir(scratch);
                    TopologicalQuadClassifier.erodeCanopyTwoShells(scratch);
                },
                "TopologicalQuadClassifier.swarFloodAndTwoShell");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertTrue(
                elapsedMs < 2_000L,
                "1500x SWAR flood+erode should finish well under 2s, took " + elapsedMs + "ms");
    }

    @Test
    void fourShellCanopyErosionAssignsDepthsZeroThroughFourWithStaticCullAtDepthFourPlus() {
        Stream1SectionScratch scratch = new Stream1SectionScratch();
        scratch.clear();
        for (int y = 2; y <= 10; y++) {
            for (int z = 2; z <= 10; z++) {
                for (int x = 2; x <= 10; x++) {
                    scratch.setVolumetricCanopy(x, y, z, false);
                }
            }
        }
        TopologicalQuadClassifier.erodeCanopyFourShells(scratch);
        assertEquals(0, TopologicalQuadClassifier.canopyFourShellDepth(scratch, 2, 6, 6));
        assertEquals(1, TopologicalQuadClassifier.canopyFourShellDepth(scratch, 3, 6, 6));
        assertEquals(2, TopologicalQuadClassifier.canopyFourShellDepth(scratch, 4, 6, 6));
        assertEquals(3, TopologicalQuadClassifier.canopyFourShellDepth(scratch, 5, 6, 6));
        assertEquals(4, TopologicalQuadClassifier.canopyFourShellDepth(scratch, 6, 6, 6));
        assertEquals(3, TopologicalQuadClassifier.canopyFourShellDepth(scratch, 7, 6, 6));
        assertEquals(2, TopologicalQuadClassifier.canopyFourShellDepth(scratch, 8, 6, 6));
        assertEquals(1, TopologicalQuadClassifier.canopyFourShellDepth(scratch, 9, 6, 6));
        assertEquals(0, TopologicalQuadClassifier.canopyFourShellDepth(scratch, 10, 6, 6));
    }
}
