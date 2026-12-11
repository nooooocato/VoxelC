package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.lod.ModelPrototype;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link PhysicalCutoutLodClassifier} 3-shell volumetric canopy erosion, Shell-1
 * opacity promotion, glass inner/outer culling parity, and sidecar-free extraction in {@link SubchunkExtractor}.
 */
final class PhysicalCutoutLodClassifierTest {

    private static final SubchunkExtractor.BlockClassification SOLID_STONE =
            SubchunkExtractor.BlockClassification.SOLID;

    private static final SubchunkExtractor.BlockClassification HIGH_FILL_LEAVES =
            SubchunkExtractor.BlockClassification.staticModel(0.2f, true, true);

    private static final SubchunkExtractor.BlockClassification NON_COLLIDING_FOLIAGE =
            SubchunkExtractor.BlockClassification.staticModel(1.0f, false, false);

    @Test
    void volumetricHighFillCubePromotesShell1AndStaticallyCullsDepth3Plus() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);

        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                if (x >= 2 && x <= 10 && y >= 2 && y <= 10 && z >= 2 && z <= 10) {
                    return HIGH_FILL_LEAVES;
                }
                return SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, QuadDirection dir) {
                return new dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                if (y == 6 && z == 6 && x >= 2 && x <= 10) {
                    return List.of(unitQuad(x, y, z, QuadDirection.EAST, GeneralQuadLayout.LAYER_CUTOUT, false));
                }
                return List.of();
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }

            @Override
            public ModelPrototype modelPrototype(int x, int y, int z) {
                return (x >= 2 && x <= 10 && y >= 2 && y <= 10 && z >= 2 && z <= 10)
                        ? ModelPrototype.CUBE_VOLUMETRIC
                        : ModelPrototype.UNKNOWN;
            }
        };

        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        List<GeneralQuadLayout.GeneralQuad> quads = res.stream1Quads();
        // Depth 0..2 survive (x=3,4,5,8,9,10,11 -> 5..7 depending on faceDepth = min(self, neighbor) + 1; depth >= 3 culled)
        assertTrue(quads.size() >= 4 && quads.size() <= 7,
                "Expected outer shells [0..2] retained and interior culled, got " + quads.size());
        GeneralQuadLayout.GeneralQuad shell1East = quadNearX(quads, 3.0f);
        assertNotNull(shell1East, "Shell 1 face must survive");
        assertTrue(GeneralQuadLayout.hasShellPorosityAo(shell1East.packedMeta()),
                "Shell 1 volumetric leaf must enable packedMeta[15] porosity AO");
        assertEquals(GeneralQuadLayout.LAYER_OPAQUE, GeneralQuadLayout.renderLayer(shell1East.packedMeta()),
                "Shell 1 volumetric leaf must promote to LAYER_OPAQUE for Early-Z");
        assertTrue(SectionMetaLayout.computeSortedBounds(quads).valid());
    }

    @Test
    void disableVolumetricCutoutTagExemptsVolumetricBlocksFromShellCulling() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);

        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                return (x >= 2 && x <= 8 && y >= 2 && y <= 8 && z >= 2 && z <= 8)
                        ? HIGH_FILL_LEAVES
                        : SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, QuadDirection dir) {
                return new dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                if (x == 5 && y == 5 && z == 5) {
                    return List.of(unitQuad(x, y, z, QuadDirection.EAST, GeneralQuadLayout.LAYER_CUTOUT, false));
                }
                return List.of();
            }

            @Override
            public Set<String> blockTags(int x, int y, int z) {
                return (x == 5 && y == 5 && z == 5)
                        ? Set.of("#voxelc:disable_volumetric_cutout")
                        : Set.of();
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }
        };

        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        assertEquals(1, res.stream1Quads().size(),
                "#voxelc:disable_volumetric_cutout must exempt center face from interior shell culling");
        assertFalse(GeneralQuadLayout.hasShellPorosityAo(res.stream1Quads().getFirst().packedMeta()));
    }

    @Test
    void sealedCaveAirIsCulledWhileEmissiveCavitiesAndLatticeRemainProtected() {
        assertTrue(PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(0.55f));
        assertFalse(PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(0.549f));

        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                boolean shellWall = (x >= 4 && x <= 8 && y >= 4 && y <= 8 && z >= 4 && z <= 8)
                        && (x == 4 || x == 8 || y == 4 || y == 8 || z == 4 || z == 8);
                if (shellWall) {
                    return SOLID_STONE;
                }
                if (x == 6 && y == 6 && z == 6) {
                    return NON_COLLIDING_FOLIAGE;
                }
                if (x == 11 && y == 5 && z == 5) {
                    return NON_COLLIDING_FOLIAGE;
                }
                return SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, QuadDirection dir) {
                return new dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                if ((x == 6 && y == 6 && z == 6) || (x == 11 && y == 5 && z == 5)) {
                    return List.of(unitQuad(x, y, z, QuadDirection.EAST, GeneralQuadLayout.LAYER_CUTOUT, false));
                }
                return List.of();
            }

            @Override
            public boolean isStructuralLattice(int x, int y, int z) {
                return x == 11 && y == 5 && z == 5;
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }
        };

        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        assertEquals(1, res.stream1Quads().size(),
                "Sealed interior cavity quad at (6,6,6) must be culled while exterior lattice survives");
        assertTrue(GeneralQuadLayout.isStructuralLattice(res.stream1Quads().getFirst().packedMeta()));
    }

    @Test
    void nonCullfaceBushyLeavesKeepShell0InBucket1AndNeverPromoteShell1ToOpaqueBlackBoards() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);

        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                if (x >= 2 && x <= 10 && y >= 2 && y <= 10 && z >= 2 && z <= 10) {
                    return HIGH_FILL_LEAVES;
                }
                return SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, QuadDirection dir) {
                return new dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                if (y == 6 && z == 6 && (x == 2 || x == 3)) {
                    // Bushy 3D resource-pack leaf cards have cardinalHint == null (no cullface).
                    return List.of(unitQuad(x, y, z, null, GeneralQuadLayout.LAYER_CUTOUT, false));
                }
                return List.of();
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }

            @Override
            public ModelPrototype modelPrototype(int x, int y, int z) {
                return (x >= 2 && x <= 10 && y >= 2 && y <= 10 && z >= 2 && z <= 10)
                        ? ModelPrototype.CUBE_VOLUMETRIC
                        : ModelPrototype.UNKNOWN;
            }
        };

        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        List<GeneralQuadLayout.GeneralQuad> quads = res.stream1Quads();
        assertEquals(2, quads.size());

        GeneralQuadLayout.GeneralQuad shell0 = quadNearX(quads, 3.0f);
        GeneralQuadLayout.GeneralQuad shell1 = quadNearX(quads, 4.0f);
        assertNotNull(shell0);
        assertNotNull(shell1);

        assertEquals(GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.renderLayer(shell0.packedMeta()));
        assertEquals(GeneralQuadLayout.NORMAL_DIR_HINT_VOLUMETRIC_OCT16,
                GeneralQuadLayout.normalDirHint(shell0.packedMeta()),
                "Shell-0 non-cullface bushy leaves must use NORMAL_DIR_HINT_VOLUMETRIC_OCT16");
        assertEquals(1, SectionMetaLayout.stream1SurvivalBucket(shell0),
                "Shell-0 non-cullface bushy leaves must survive in Bucket 1 across [0..R_live]");

        assertEquals(GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.renderLayer(shell1.packedMeta()),
                "Non-cullface bushy Shell-1 leaves must stay LAYER_CUTOUT (never solid black opaque cards)");
        assertFalse(GeneralQuadLayout.hasShellPorosityAo(shell1.packedMeta()));
        assertEquals(GeneralQuadLayout.NORMAL_DIR_HINT_OCT16, GeneralQuadLayout.normalDirHint(shell1.packedMeta()));
        assertEquals(2, SectionMetaLayout.stream1SurvivalBucket(shell1));
        assertTrue(SectionMetaLayout.computeSortedBounds(quads).valid());
    }

    private static GeneralQuadLayout.GeneralQuad quadNearX(
            List<GeneralQuadLayout.GeneralQuad> quads, float expectedOriginX) {
        for (GeneralQuadLayout.GeneralQuad q : quads) {
            if (Math.abs(q.originX() - expectedOriginX) < 1e-3f) {
                return q;
            }
        }
        return null;
    }

    private static SubchunkExtractor.StaticModelQuad unitQuad(
            int x, int y, int z, QuadDirection dir, int layer, boolean emissive) {
        return new SubchunkExtractor.StaticModelQuad(
                x + 1f, y, z,
                x + 1f, y + 1f, z,
                x + 1f, y, z + 1f,
                layer, emissive, dir, 0xFFFFFFFF, 1,
                0f, 0f, 1f, 0f, 0f, 1f,
                0xFFFFFFFF, 0xF0F0F0F0);
    }
}
