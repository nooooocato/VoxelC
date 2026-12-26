package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import org.junit.jupiter.api.Test;

/**
 * Red-first L0 tests for {@link ClipDerivedChildBuilder}: bit-exact {@code topDrop4} preservation
 * (retaining parent {@code cellShift}), {@code floorSkirtDown} edge face emission along exposed
 * sibling boundaries, and strict memory-only {@code derivedChild == true} lifecycle.
 */
final class ClipDerivedChildBuilderTest {

    @Test
    void clipsParentEntryPreservingCellShiftBitExactTopDrop4AndEmittingFloorSkirtDown() {
        // Parent is LOD 2 (nodeShift = 2, 64m = 4x4x4 sections, cellShift = 2 -> 4m cells, 16x16x16
        // cell space).
        long parentCanonical = PackedNodeKey.pack(2, 2, -1, 1); // origin sections (8, 4, -4)
        // Build a parent UP quad spanning full XZ [0..15] at y = 2 with non-zero topDrop4 = 11 and
        // fluidInset = true,
        // plus a WEST side quad at x = 4, y = 0, z = [0..7] with topDrop4 = 7.
        int upTopDrop4 = 11;
        int sideTopDrop4 = 7;
        int upW0 = QuadData.packWord0Raw(0, 2, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
        int upW1 = QuadData.packWord1Raw(42, true, false, upTopDrop4, 2, 13);
        int westW0 = QuadData.packWord0Raw(4, 0, 0, 8, 2, QuadDirection.WEST.dir(), 0xE0, false);
        int westW1 = QuadData.packWord1Raw(77, false, false, sideTopDrop4, 1, 5);
        // Also add an unrelated quad outside the target child's [4..7] x [0..3] x [4..7] cell box
        // (at x = 12, z = 12).
        int outsideW0 = QuadData.packWord0Raw(12, 2, 12, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int outsideW1 = QuadData.packWord1Raw(99, false, false, 3, 0, 0);

        VclodV5Codec.PageNodeEntry parentEntry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.withTier(parentCanonical, ResidencyTier.SUPER),
                        (byte) 2,
                        (byte) 0x0F,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 64,
                        (short) 128,
                        new int[] {upW0, upW1, westW0, westW1, outsideW0, outsideW1},
                        new int[0],
                        new int[] {0xFF55AA33},
                        new byte[0],
                        false,
                        10,
                        14);

        // Target child is section (9, 4, -3) at nodeShift = 0:
        // relative to parent origin (8, 4, -4) -> section offset (+1, 0, +1) -> parent cell box
        // [4..7] x [0..3] x [4..7].
        long childCanonical = PackedNodeKey.packLod0(9, 4, -3);
        // Expose WEST (-X, bit 1) and NORTH (-Z, bit 5) sibling boundaries facing live L0 sections.
        int exposedFaceMask6 = (1 << QuadDirection.WEST.dir()) | (1 << QuadDirection.NORTH.dir());

        ClipDerivedChildBuilder.ClipDerivedChild child =
                ClipDerivedChildBuilder.buildFromParent(
                        parentEntry, childCanonical, exposedFaceMask6);

        assertTrue(
                child.derivedChild(),
                "Clip-derived child must strictly be flagged derivedChild=true");
        assertEquals(
                parentCanonical,
                child.parentCanonicalKey(),
                "Parent key must be tier-stripped canonical");
        assertEquals(
                childCanonical,
                child.canonicalSpatialKey(),
                "Child canonical key must be tier-stripped");
        assertEquals(ResidencyTier.L1_2M, PackedNodeKey.residencyTier(child.tieredNodeKey()));
        assertEquals(0, child.childNodeShift());
        assertEquals(
                2,
                child.retainedCellShift(),
                "Derived child MUST retain parent cellShift=2 (never rescale)");
        assertEquals(
                2,
                child.retainedLodLevel(),
                "Derived child MUST retain parent LOD=2 for macroTopDropMeters parity");
        assertFalse(child.fine1m());
        assertTrue(
                child.emittedSkirtQuadCount() >= 2,
                "Exposed WEST and NORTH sibling edges under UP surface must emit floorSkirtDown boundary faces");

        int[] quads = child.packedVoxelQuads();
        int quadCount = quads.length >>> 1;
        boolean foundClippedUp = false;
        boolean foundClippedWestWithSkirt = false;
        boolean foundNorthSkirt = false;
        int prevDir = -1;
        for (int i = 0; i < quadCount; i++) {
            int w0 = quads[i * 2];
            int w1 = quads[i * 2 + 1];
            QuadData q = QuadData.unpack(w0, w1);
            assertTrue(
                    q.direction().dir() >= prevDir,
                    "Output quads must be sorted by canonical direction 0..5");
            prevDir = q.direction().dir();
            assertTrue(
                    q.x() >= 0 && q.x() < 4 && q.y() >= 0 && q.y() < 4 && q.z() >= 0 && q.z() < 4,
                    "Clipped child coordinates must stay within 4x4x4 cell sub-box: " + q);
            assertTrue(q.materialId() != 99, "Out-of-bounds parent quad must be clipped away");

            if (q.direction() == QuadDirection.UP && q.materialId() == 42) {
                foundClippedUp = true;
                assertEquals(0, q.x());
                assertEquals(2, q.y());
                assertEquals(0, q.z());
                assertEquals(4, q.width());
                assertEquals(4, q.height());
                assertEquals(
                        upTopDrop4,
                        q.topDrop4(),
                        "topDrop4 nibble must be preserved bit-for-bit identically");
                assertEquals(
                        QuadData.macroTopDropMeters(2, false, upTopDrop4, true),
                        QuadData.macroTopDropMeters(
                                child.retainedLodLevel(),
                                child.fine1m(),
                                q.topDrop4(),
                                q.centerOccluded()),
                        1e-12,
                        "World-space top elevation drop in meters must match parent bit-for-bit");
            }
            if (q.direction() == QuadDirection.WEST && q.materialId() == 77) {
                foundClippedWestWithSkirt = true;
                assertEquals(0, q.x());
                assertEquals(0, q.y());
                assertEquals(0, q.z());
                assertEquals(4, q.width());
                assertEquals(2, q.height());
                assertEquals(
                        sideTopDrop4, q.topDrop4(), "Side topDrop4 nibble must be bit-identical");
                assertTrue(
                        (w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN) != 0,
                        "Exposed WEST sibling boundary side quad at floor must carry FLAG_FLOOR_SKIRT_DOWN");
            }
            if (q.direction() == QuadDirection.NORTH && q.materialId() == 42) {
                foundNorthSkirt = true;
                assertEquals(
                        upTopDrop4,
                        q.topDrop4(),
                        "Synthesized boundary skirt must preserve parent topDrop4 bit-for-bit");
                assertTrue(
                        (w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN) != 0,
                        "Synthesized exposed NORTH edge face must carry FLAG_FLOOR_SKIRT_DOWN");
            }
        }
        assertTrue(foundClippedUp, "Expected clipped UP quad inside target child");
        assertTrue(foundClippedWestWithSkirt, "Expected clipped WEST quad with floorSkirtDown");
        assertTrue(foundNorthSkirt, "Expected synthesized NORTH floorSkirtDown edge face");

        UploadTicket ticket = child.toUploadTicket(100L, false);
        assertTrue(ticket.derivedChild(), "UploadTicket must mark derivedChild=true");
        assertEquals(childCanonical, ticket.canonicalDiskKey());
        assertEquals(quadCount, ticket.estimatedVoxelQuads());
    }

    @Test
    void rejectsChildOutsideParentFootprintOrInvalidShift() {
        long parentCanonical = PackedNodeKey.pack(2, 0, 0, 0);
        VclodV5Codec.PageNodeEntry parentEntry =
                new VclodV5Codec.PageNodeEntry(
                        parentCanonical,
                        (byte) 2,
                        (byte) 0,
                        (byte) 0,
                        (short) 0,
                        (short) 0,
                        (short) 64,
                        new int[0],
                        new int[0],
                        new int[0]);

        long outsideChild = PackedNodeKey.packLod0(10, 0, 0);
        assertThrows(
                IllegalArgumentException.class,
                () -> ClipDerivedChildBuilder.buildFromParent(parentEntry, outsideChild, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> ClipDerivedChildBuilder.buildFromParent(parentEntry, parentCanonical, 0));
    }

    @Test
    void
            skipsBiomePaletteSlotWhenClippedChildReferencesAtMostWhiteDefaultAndCompactsTintedChildren() {
        long parentCanonical = PackedNodeKey.pack(2, 0, 0, 0);
        // Sub-box [0..3]^3 (section (0,0,0)): untinted stone quad carrying stale non-zero
        // biomeColorIdx=3
        int stoneW0 = QuadData.packWord0Raw(0, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int stoneW1 = QuadData.packWord1Raw(10, false, false, 0, 0, 3);
        // Sub-box [4..7] x [0..3] x [0..3] (section (1,0,0)): tinted quad referencing default-white
        // slot 0 (0xFFFFFFFF)
        int whiteTintW0 = QuadData.packWord0Raw(4, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, true);
        int whiteTintW1 = QuadData.packWord1Raw(11, false, false, 0, 0, 0);
        // Sub-box [8..11] x [0..3] x [0..3] (section (2,0,0)): grass quad referencing palette index
        // 3 (0xFF79C05A)
        int grassW0 = QuadData.packWord0Raw(8, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, true);
        int grassW1 = QuadData.packWord1Raw(12, false, false, 0, 0, 3);

        int[] parentPalette = {0xFFFFFFFF, 0xFF3F76E4, 0xFF558822, 0xFF79C05A, 0xFF996633};
        VclodV5Codec.PageNodeEntry parent =
                new VclodV5Codec.PageNodeEntry(
                        parentCanonical,
                        (byte) 2,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 0,
                        (short) 64,
                        new int[] {stoneW0, stoneW1, whiteTintW0, whiteTintW1, grassW0, grassW1},
                        new int[0],
                        parentPalette);

        // 1. Untinted child (0,0,0) -> empty localBiomePalette -> 0 B palette payload
        // (BIOME_PALETTE_SLOT_NONE)
        ClipDerivedChildBuilder.ClipDerivedChild untintedChild =
                ClipDerivedChildBuilder.buildFromParent(parent, PackedNodeKey.packLod0(0, 0, 0), 0);
        assertEquals(
                0,
                untintedChild.localBiomePalette().length,
                "Untinted derived child must emit empty biome palette");
        PackedSectionPayload untintedPacked =
                SectionPayloadPacker.packMacroVoxelQuads(
                        untintedChild.retainedLodLevel(), untintedChild.packedVoxelQuads(),
                        untintedChild.localBiomePalette(), SectionVisibilityBuilder.ALL_VISIBLE,
                        untintedChild.uniformLight(), untintedChild.fine1m());
        assertEquals(
                0,
                untintedPacked.biomePaletteBytes(),
                "Untinted derived child must pack to 0 biome palette bytes (BIOME_PALETTE_SLOT_NONE)");

        // 2. Default-white-only child (1,0,0) -> empty localBiomePalette -> 0 B palette payload
        ClipDerivedChildBuilder.ClipDerivedChild whiteOnlyChild =
                ClipDerivedChildBuilder.buildFromParent(parent, PackedNodeKey.packLod0(1, 0, 0), 0);
        assertEquals(
                0,
                whiteOnlyChild.localBiomePalette().length,
                "Derived child referencing only default white slot 0 must emit empty biome palette");
        PackedSectionPayload whitePacked =
                SectionPayloadPacker.packMacroVoxelQuads(
                        whiteOnlyChild.retainedLodLevel(), whiteOnlyChild.packedVoxelQuads(),
                        whiteOnlyChild.localBiomePalette(), SectionVisibilityBuilder.ALL_VISIBLE,
                        whiteOnlyChild.uniformLight(), whiteOnlyChild.fine1m());
        assertEquals(
                0,
                whitePacked.biomePaletteBytes(),
                "Default-white derived child must consume 0 BIOME_PALETTE slots");

        // 3. Tinted grass child (2,0,0) -> compacted canonical [0xFFFFFFFF, 0xFF79C05A] with
        // remapped index 1
        ClipDerivedChildBuilder.ClipDerivedChild grassChild =
                ClipDerivedChildBuilder.buildFromParent(parent, PackedNodeKey.packLod0(2, 0, 0), 0);
        assertEquals(
                2,
                grassChild.localBiomePalette().length,
                "Single-tint derived child must compact parent palette to [0xFFFFFFFF, grassColor]");
        assertEquals(0xFFFFFFFF, grassChild.localBiomePalette()[0]);
        assertEquals(0xFF79C05A, grassChild.localBiomePalette()[1]);
        QuadData grassQuad =
                QuadData.unpack(grassChild.packedVoxelQuads()[0], grassChild.packedVoxelQuads()[1]);
        assertEquals(
                1,
                grassQuad.biomeColorIdx(),
                "Tinted quad must remap biomeColorIdx to compacted slot 1");
    }
}
