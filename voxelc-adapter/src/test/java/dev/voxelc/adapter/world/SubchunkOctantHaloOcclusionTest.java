package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.meshing.VoxelCoords;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link SubchunkExtractor} retires {@code sealUnloadedHorizontalBorders} and consults
 * Band-2 {@code octantFullOpaque8} so unloaded cliffs survive while buried octants stay culled.
 */
final class SubchunkOctantHaloOcclusionTest {

    private static final class SyntheticSolidCliffSource
            implements SubchunkExtractor.SubchunkSource {
        private final int eastOctantMask;

        SyntheticSolidCliffSource(int eastOctantMask) {
            this.eastOctantMask = eastOctantMask;
        }

        @Override
        public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
            boolean inside = x >= 0 && x < 16 && y >= 0 && y < 16 && z >= 0 && z < 16;
            return inside
                    ? SubchunkExtractor.BlockClassification.SOLID
                    : SubchunkExtractor.BlockClassification.AIR;
        }

        @Override
        public int samplePackedLight(int x, int y, int z) {
            return 0xF0;
        }

        @Override
        public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                int x, int y, int z, QuadDirection dir) {
            return new SectionSnapshot.FaceMaterial(1, 0, false);
        }

        @Override
        public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                int x, int y, int z) {
            return List.of();
        }

        @Override
        public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
            return false;
        }

        @Override
        public int residentNeighborMask() {
            return 0; // Unloaded frontier
        }

        @Override
        public int neighborOctantFullOpaque8(QuadDirection dir) {
            return dir == QuadDirection.EAST ? eastOctantMask : 0;
        }
    }

    @Test
    void unloadedCliffIsNeverSealedWhileOpaqueNeighborOctantCullsSubterraneanFace() {
        int[] palette = new int[256];
        palette[0] = 0xFFFFFFFF;

        SubchunkExtractor.ExtractedSection openCliff =
                SubchunkExtractor.extract(new SyntheticSolidCliffSource(0), palette);
        boolean[] openSolid = openCliff.snapshot().solidOpaque();
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                assertFalse(
                        openSolid[VoxelCoords.paddedIndex(16, y, z)],
                        "Unloaded +X cliff must never be sealed when neighbor octantFullOpaque8 == 0");
            }
        }

        // Set only octant (ox=0, oy=0, oz=0) = bit 0 in EAST neighbor's octantFullOpaque8
        SubchunkExtractor.ExtractedSection buriedBottomCorner =
                SubchunkExtractor.extract(new SyntheticSolidCliffSource(0b0000_0001), palette);
        boolean[] maskedSolid = buriedBottomCorner.snapshot().solidOpaque();
        assertTrue(
                maskedSolid[VoxelCoords.paddedIndex(16, 3, 3)],
                "Subterranean face touching opaque octant 0 must be culled via Band-2 octantFullOpaque8");
        assertFalse(
                maskedSolid[VoxelCoords.paddedIndex(16, 12, 3)],
                "Exposed upper octant face (bit=0) must remain open");
        assertFalse(
                maskedSolid[VoxelCoords.paddedIndex(16, 3, 12)],
                "Exposed south octant face (bit=0) must remain open");
    }
}
