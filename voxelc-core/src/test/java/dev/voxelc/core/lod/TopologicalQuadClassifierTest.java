package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.testutil.AllocationAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0/L2 tests for Track U2b FR-2: zero-alloc O(n) {@link Stream1SectionScratch} (2.2 KB L1)
 * and {@link TopologicalQuadClassifier} 18^3 SWAR exterior-air flood-fill, zMin shallow-relief
 * stripping, and geometric-error p0..p3 SectionMeta.reserved.xy bucketing.
 */
final class TopologicalQuadClassifierTest {

    @Test
    void stream1SectionScratchCoreSwarFootprintFitsTwoPointTwoKilobytesL1() {
        Stream1SectionScratch scratch = new Stream1SectionScratch();
        assertTrue(scratch.coreSwarBitsetBytes() <= 2_304,
                "3x long[92] SWAR 18^3 occupancy/air/canopy bitsets must fit <= 2.2 KB L1, got "
                        + scratch.coreSwarBitsetBytes() + " B");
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
        assertTrue(TopologicalQuadClassifier.isSealedCavityCell(scratch, 4, 4, 4),
                "Sealed vault interior must be flagged as SEALED (culled at 0m)");
        assertFalse(TopologicalQuadClassifier.isExteriorReachable(scratch, 3, 3, 3));

        // Open a 1-block louver/stair/hopper shaft at (6, 4, 4) connecting the interior cavity to exterior air.
        scratch.clearSolid(6, 4, 4);
        TopologicalQuadClassifier.floodFillExteriorAir(scratch);

        // Open courtyard / pipe / louver / hopper interior must become 100% EXTERIOR (0 false holes).
        assertTrue(TopologicalQuadClassifier.isExteriorReachable(scratch, 4, 4, 4),
                "Open vault with 1-cell louver must flood cleanly to EXTERIOR");
        assertFalse(TopologicalQuadClassifier.isSealedCavityCell(scratch, 3, 5, 3));
    }

    @Test
    void zMinShallowReliefStripsSubTwoSixteenthsSolidBackedOverlaysWithoutTouchingDeepGeometry() {
        Stream1SectionScratch scratch = new Stream1SectionScratch();
        scratch.clear();
        scratch.setSolid(8, 4, 8); // solid wall block at x=8

        // Shallow 1/16m overlay just outside x=9 facing +X (EAST) away from solid (8,4,8): <= 2/16m
        assertTrue(TopologicalQuadClassifier.isShallowReliefBacked(
                        scratch,
                        9.0625f, 4.0f, 8.0f,
                        9.0625f, 5.0f, 8.0f,
                        9.0625f, 4.0f, 9.0f,
                        QuadDirection.EAST.dir(), false),
                "1/16m non-emissive solid-backed relief must be stripped as <= 2/16m shallow relief");

        // Deeper 4/16m relief outside x=9 facing +X: > 2/16m must NOT be stripped.
        assertFalse(TopologicalQuadClassifier.isShallowReliefBacked(
                        scratch,
                        9.25f, 4.0f, 8.0f,
                        9.25f, 5.0f, 8.0f,
                        9.25f, 4.0f, 9.0f,
                        QuadDirection.EAST.dir(), false),
                "4/16m relief (> 2/16m) must survive shallow-relief strip");

        // Emissive 1/16m glow-lichen / torch relief must NOT be stripped.
        assertFalse(TopologicalQuadClassifier.isShallowReliefBacked(
                        scratch,
                        9.0625f, 4.0f, 8.0f,
                        9.0625f, 5.0f, 8.0f,
                        9.0625f, 4.0f, 9.0f,
                        QuadDirection.EAST.dir(), true),
                "Emissive overlays must never be shallow-relief stripped");
    }

    @Test
    @Tag("integration")
    void classifiesAndBuckets4096MicroSculptureInLinearTimeWithZeroHeapAllocations() {
        final int quadCount = 4_096;
        Stream1SectionScratch scratch = new Stream1SectionScratch();
        scratch.clear();
        scratch.setSolid(0, 0, 0);
        TopologicalQuadClassifier.floodFillExteriorAir(scratch);

        Stream1SectionScratch.MutableQuadSoa quads = new Stream1SectionScratch.MutableQuadSoa(quadCount);
        for (int i = 0; i < quadCount; i++) {
            float x = (i & 15) + 1.0f;
            float y = ((i >> 4) & 15);
            float z = ((i >> 8) & 15);
            float span = (i % 4 == 0) ? 1.0f : (i % 4 == 1) ? 0.5f : (i % 4 == 2) ? 0.25f : 0.08f;
            int layer = (i % 3 == 0) ? GeneralQuadLayout.LAYER_CUTOUT : GeneralQuadLayout.LAYER_OPAQUE;
            int packedMeta = GeneralQuadLayout.packMeta(
                    layer, GeneralQuadLayout.ALPHA_CUTOFF_0_5, false, false, false, false,
                    QuadDirection.UP.dir(), false, false, false, 1);
            quads.add(x, y, z, packedMeta,
                    span, 0f, 0f, 0xFFFFFFFF,
                    0f, 0f, span, 0,
                    0f, 0f, 1f, 0f, 0f, 1f,
                    0, 0, 0, false, (byte) 0);
        }

        assertTrue(TopologicalQuadClassifier.classifyAndBucketQuads(scratch, quads),
                "Sorted sculpture must mark SectionMeta.reserved.xy valid");
        int p0 = scratch.boundsLow() & 0xFFFF;
        int p1 = (scratch.boundsLow() >>> 16) & 0xFFFF;
        int p2 = scratch.boundsHigh() & 0xFFFF;
        int p3 = (scratch.boundsHigh() >>> 16) & 0xFFFF;
        assertTrue(p0 <= p1 && p1 <= p2 && p2 <= p3 && p3 <= quads.size(),
                "p0..p3 prefix bounds must be monotonically non-decreasing");

        long t0 = System.nanoTime();
        AllocationAssertions.assertZeroAllocations(
                500,
                1_000,
                () -> {
                    quads.setSize(quadCount);
                    TopologicalQuadClassifier.classifyAndBucketQuads(scratch, quads);
                },
                "TopologicalQuadClassifier.classifyAndBucket4096");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertTrue(elapsedMs < 2_500L, "1500x 4096-quad linear classifies should finish well under 2.5s, took " + elapsedMs + "ms");
    }
}
