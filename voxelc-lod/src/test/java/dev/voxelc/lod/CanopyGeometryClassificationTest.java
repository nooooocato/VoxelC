package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.QuadDirection;
import org.junit.jupiter.api.Test;

/**
 * Pure L0 TDD tests verifying resource-pack-agnostic 3D geometric canopy quad classification
 * ({@link Stream1BskRules.CanopyQuadKind}): in-cell cube-body faces (with or without {@code
 * cullface}), protruding axial outer fringe cards, and tilted / mid-cell interior filler cards.
 */
final class CanopyGeometryClassificationTest {

    @Test
    void classifiesVanillaFlushAndNonCullfaceInsetCubeFacesAsInCellCubeFace() {
        // 1) Vanilla flush EAST face [1, 0..1, 0..1] with explicit cullface
        QuadDirection eastDir =
                Stream1BskRules.resolveGeometricAxialDirection(
                        QuadDirection.EAST, 5f, 4f, 3f, 5f, 5f, 3f, 5f, 4f, 4f);
        assertEquals(QuadDirection.EAST, eastDir);
        assertEquals(
                Stream1BskRules.CanopyQuadKind.IN_CELL_CUBE_FACE,
                Stream1BskRules.classifyCanopyQuadKind(
                        4, 4, 3, 5f, 4f, 3f, 5f, 5f, 3f, 5f, 4f, 4f, eastDir));

        // 2) Bushy pack inset UP face [0..1, 15.5/16, 0..1] with NO cullface (cardinalHint == null)
        float topY = 4f + 15.5f / 16f;
        QuadDirection upDir =
                Stream1BskRules.resolveGeometricAxialDirection(
                        null, 4f, topY, 3f, 4f, topY, 4f, 5f, topY, 3f);
        assertEquals(QuadDirection.UP, upDir);
        assertEquals(
                Stream1BskRules.CanopyQuadKind.IN_CELL_CUBE_FACE,
                Stream1BskRules.classifyCanopyQuadKind(
                        4, 4, 3, 4f, topY, 3f, 4f, topY, 4f, 5f, topY, 3f, upDir));

        // 3) Bushy pack inset DOWN face [0..1, 1/16, 0..1] with NO cullface (cardinalHint == null)
        float botY = 4f + 1f / 16f;
        QuadDirection downDir =
                Stream1BskRules.resolveGeometricAxialDirection(
                        null, 4f, botY, 3f, 5f, botY, 3f, 4f, botY, 4f);
        assertEquals(QuadDirection.DOWN, downDir);
        assertEquals(
                Stream1BskRules.CanopyQuadKind.IN_CELL_CUBE_FACE,
                Stream1BskRules.classifyCanopyQuadKind(
                        4, 4, 3, 4f, botY, 3f, 5f, botY, 3f, 4f, botY, 4f, downDir));
    }

    @Test
    void classifiesOversizedAxialCardsAsProtrudingAxialEvenWithOrWithoutCullface() {
        // Oversized [-1/16 .. 17/16] SOUTH face at z = 14.65/16 (like 05_leaves.json north_south)
        float zSouth = 3f + 14.65f / 16f;
        float xMin = 4f - 1f / 16f;
        float xMax = 4f + 17f / 16f;
        float yMin = 4f - 1f / 16f;
        float yMax = 4f + 17f / 16f;
        QuadDirection southDir =
                Stream1BskRules.resolveGeometricAxialDirection(
                        null, xMin, yMin, zSouth, xMax, yMin, zSouth, xMin, yMax, zSouth);
        assertEquals(QuadDirection.SOUTH, southDir);
        assertEquals(
                Stream1BskRules.CanopyQuadKind.PROTRUDING_AXIAL_CARD,
                Stream1BskRules.classifyCanopyQuadKind(
                        4, 4, 3, xMin, yMin, zSouth, xMax, yMin, zSouth, xMin, yMax, zSouth,
                        southDir));

        // Even if a pack mistakenly tagged a protruding card with cullface, vertices outside
        // [0,1]^3 MUST stay protruding.
        assertEquals(
                Stream1BskRules.CanopyQuadKind.PROTRUDING_AXIAL_CARD,
                Stream1BskRules.classifyCanopyQuadKind(
                        4,
                        4,
                        3,
                        xMin,
                        yMin,
                        zSouth,
                        xMax,
                        yMin,
                        zSouth,
                        xMin,
                        yMax,
                        zSouth,
                        QuadDirection.SOUTH));
        assertTrue(
                Stream1BskRules.isAxialCanopyShellFace(
                        Stream1BskRules.CanopyQuadKind.IN_CELL_CUBE_FACE));
        assertTrue(
                Stream1BskRules.isAxialCanopyShellFace(
                        Stream1BskRules.CanopyQuadKind.PROTRUDING_AXIAL_CARD),
                "Slight-overhang [-1..17] axial box walls must participate symmetrically across X/Y/Z (no umbrella artifact)");
        assertFalse(
                Stream1BskRules.isAxialCanopyShellFace(
                        Stream1BskRules.CanopyQuadKind.TILTED_OR_INTERIOR_CARD));

        // Wildly oversized billboard [-0.5..1.5] outside 0.20m margin must NOT classify as axial
        // box shell face.
        assertEquals(
                Stream1BskRules.CanopyQuadKind.TILTED_OR_INTERIOR_CARD,
                Stream1BskRules.classifyCanopyQuadKind(
                        4,
                        4,
                        3,
                        3.5f,
                        3.5f,
                        zSouth,
                        5.5f,
                        3.5f,
                        zSouth,
                        3.5f,
                        5.5f,
                        zSouth,
                        QuadDirection.SOUTH),
                "Wildly oversized [-0.5..1.5] billboard must stay non-solidified interior/fringe card");
    }

    @Test
    void classifiesTiltedCardsAndMidCellAxialDividersAsTiltedOrInteriorCard() {
        // 1) 22.5-degree tilted interior leaf card (non-axial normal)
        float c22 = (float) Math.cos(Math.toRadians(22.5));
        float s22 = (float) Math.sin(Math.toRadians(22.5));
        QuadDirection nonAxialDir =
                Stream1BskRules.resolveGeometricAxialDirection(
                        null, 4.5f, 3.8f, 3.0f, 4.5f - s22, 3.8f + c22, 3.0f, 4.5f, 3.8f, 4.0f);
        assertNull(nonAxialDir, "22.5-degree tilted card must have null axial direction");
        assertEquals(
                Stream1BskRules.CanopyQuadKind.TILTED_OR_INTERIOR_CARD,
                Stream1BskRules.classifyCanopyQuadKind(
                        4,
                        4,
                        3,
                        4.5f,
                        3.8f,
                        3.0f,
                        4.5f - s22,
                        3.8f + c22,
                        3.0f,
                        4.5f,
                        3.8f,
                        4.0f,
                        nonAxialDir));

        // 2) In-plane-rotated mid-cell protruding card at x=5.6/16=0.35 (like 05_leaves.json
        // inside_ns)
        float midX = 4f + 5.6f / 16f;
        QuadDirection inPlaneDir =
                Stream1BskRules.resolveGeometricAxialDirection(
                        null,
                        midX,
                        4f - 3.6f / 16f,
                        3f - 1.9f / 16f,
                        midX,
                        4f + 16.4f / 16f,
                        3f - 1.9f / 16f,
                        midX,
                        4f - 3.6f / 16f,
                        3f + 18.1f / 16f);
        assertEquals(QuadDirection.EAST, inPlaneDir);
        assertEquals(
                Stream1BskRules.CanopyQuadKind.TILTED_OR_INTERIOR_CARD,
                Stream1BskRules.classifyCanopyQuadKind(
                        4,
                        4,
                        3,
                        midX,
                        4f - 3.6f / 16f,
                        3f - 1.9f / 16f,
                        midX,
                        4f + 16.4f / 16f,
                        3f - 1.9f / 16f,
                        midX,
                        4f - 3.6f / 16f,
                        3f + 18.1f / 16f,
                        inPlaneDir),
                "Mid-cell protruding interior card at x=0.35 must classify as TILTED_OR_INTERIOR_CARD (44m cull)");

        // 3) Mid-cell axial divider at x = 4.5 (inside [0,1]^3, axial normal, but NOT near block
        // boundary!)
        QuadDirection midDir =
                Stream1BskRules.resolveGeometricAxialDirection(
                        null, 4.5f, 4f, 3f, 4.5f, 5f, 3f, 4.5f, 4f, 4f);
        assertEquals(QuadDirection.EAST, midDir);
        assertEquals(
                Stream1BskRules.CanopyQuadKind.TILTED_OR_INTERIOR_CARD,
                Stream1BskRules.classifyCanopyQuadKind(
                        4, 4, 3, 4.5f, 4f, 3f, 4.5f, 5f, 3f, 4.5f, 4f, 4f, midDir),
                "Mid-cell axial slice at x=0.5 must classify as interior filler card, never cube skin");
    }
}
