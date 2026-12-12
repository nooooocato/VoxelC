package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.lod.BskSurvivalCodec;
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
        // Face-level conservative 2-shell canopy:
        // - x=2 (Shell 0 voxel) facing EAST into x=3 (canopy) promotes to Shell 1 (originX=3, LAYER_OPAQUE, 112m)
        // - x=9 (Shell 1 voxel) facing EAST into x=10 (Shell 0) is Shell 1 (originX=10, LAYER_OPAQUE, 112m)
        // - x=10 (Shell 0 voxel) facing EAST into x=11 (air) stays Shell 0 (originX=11, LAYER_CUTOUT, 0xFF)
        // - x=3..8 interior faces are statically culled at 0m.
        assertEquals(3, quads.size(),
                "Expected 1 Shell-0 outer face (x=10) + 2 Shell-1 canopy-facing backplates (x=2,9), got " + quads.size());
        GeneralQuadLayout.GeneralQuad shell1FromShell0 = quadNearX(quads, 3.0f);
        assertNotNull(shell1FromShell0, "Shell-0 voxel face facing adjacent canopy (x=2 -> originX=3) must promote to Shell 1");
        assertTrue(GeneralQuadLayout.isShell1Backplate(shell1FromShell0.packedMeta()));
        assertEquals(GeneralQuadLayout.LAYER_OPAQUE, GeneralQuadLayout.renderLayer(shell1FromShell0.packedMeta()));
        assertEquals(BskSurvivalCodec.encodeMeters(112.0f), BskSurvivalCodec.unpackKey(shell1FromShell0));

        GeneralQuadLayout.GeneralQuad shell1East = quadNearX(quads, 10.0f);
        assertNotNull(shell1East, "Outward Shell 1 face (x=9 -> originX=10) must survive");
        assertTrue(GeneralQuadLayout.hasShellPorosityAo(shell1East.packedMeta()),
                "Shell 1 volumetric leaf must enable packedMeta[15] porosity AO");
        assertEquals(GeneralQuadLayout.LAYER_OPAQUE, GeneralQuadLayout.renderLayer(shell1East.packedMeta()),
                "Shell 1 volumetric leaf must promote to LAYER_OPAQUE for Early-Z");
        assertEquals(BskSurvivalCodec.encodeMeters(112.0f), BskSurvivalCodec.unpackKey(shell1East));

        GeneralQuadLayout.GeneralQuad shell0Outer = quadNearX(quads, 11.0f);
        assertNotNull(shell0Outer, "Outer air-facing Shell 0 face (x=10 -> originX=11) must stay Shell 0");
        assertTrue(GeneralQuadLayout.isShell0Canopy(shell0Outer.packedMeta()));
        assertEquals(GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.renderLayer(shell0Outer.packedMeta()));
        assertEquals(BskSurvivalCodec.KEY_ALWAYS_KEEP, BskSurvivalCodec.unpackKey(shell0Outer));
        assertTrue(SectionMetaLayout.computeSortedBounds(quads).valid());
    }

    @Test
    void threeByThreeCanopySplitsOuterShell0FromInnerShell1Backplates() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                return (x >= 4 && x <= 6 && y >= 4 && y <= 6 && z >= 4 && z <= 6)
                        ? HIGH_FILL_LEAVES
                        : SubchunkExtractor.BlockClassification.AIR;
            }

            @Override public int samplePackedLight(int x, int y, int z) { return 0xF0; }

            @Override
            public dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, QuadDirection dir) {
                return new dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                if (x >= 4 && x <= 6 && y >= 4 && y <= 6 && z >= 4 && z <= 6) {
                    return List.of(
                            unitQuad(x, y, z, QuadDirection.EAST, GeneralQuadLayout.LAYER_CUTOUT, false),
                            unitQuad(x, y, z, QuadDirection.WEST, GeneralQuadLayout.LAYER_CUTOUT, false),
                            unitQuad(x, y, z, QuadDirection.UP, GeneralQuadLayout.LAYER_CUTOUT, false),
                            unitQuad(x, y, z, QuadDirection.DOWN, GeneralQuadLayout.LAYER_CUTOUT, false),
                            unitQuad(x, y, z, QuadDirection.SOUTH, GeneralQuadLayout.LAYER_CUTOUT, false),
                            unitQuad(x, y, z, QuadDirection.NORTH, GeneralQuadLayout.LAYER_CUTOUT, false));
                }
                return List.of();
            }

            @Override public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) { return false; }

            @Override
            public ModelPrototype modelPrototype(int x, int y, int z) {
                return (x >= 4 && x <= 6 && y >= 4 && y <= 6 && z >= 4 && z <= 6)
                        ? ModelPrototype.CUBE_VOLUMETRIC
                        : ModelPrototype.UNKNOWN;
            }
        };

        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        long shell0Count = res.stream1Quads().stream()
                .filter(q -> GeneralQuadLayout.isShell0Canopy(q.packedMeta()))
                .count();
        long shell1Count = res.stream1Quads().stream()
                .filter(q -> GeneralQuadLayout.isShell1Backplate(q.packedMeta()))
                .count();
        // A 3x3x3 leaf cube has 54 outer air-facing faces (Shell 0) and 108 inner canopy-facing faces (Shell 1),
        // and Shell 1 faces 2D-greedy-merge cleanly into far fewer opaque Early-Z backplates!
        assertTrue(shell0Count > 0 && shell0Count <= 54,
                "Only air-facing outer canopy faces may stay Shell 0 (<= 54), got " + shell0Count);
        assertTrue(shell1Count > 0 && shell1Count < 108,
                "Canopy-facing faces must promote to Shell 1 opaque backplates and 2D-greedy-merge (< 108), got " + shell1Count);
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
                if (y == 6 && z == 6 && (x == 10 || x == 9)) {
                    // Protruding [-1/16..17/16] bushy 3D resource-pack leaf card facing air at x=10 (no cullface).
                    float ox = x + 14.45f / 16f;
                    return List.of(new SubchunkExtractor.StaticModelQuad(
                            ox, y - 1f / 16f, z - 1f / 16f,
                            ox, y + 17f / 16f, z - 1f / 16f,
                            ox, y - 1f / 16f, z + 17f / 16f,
                            GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1,
                            0f, 0f, 1f, 0f, 0f, 1f,
                            0xFFFFFFFF, 0xF0F0F0F0));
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
        // Under conservative 2-shell canopy erosion, Shell 0 keeps non-cullface bushy leaf cards,
        // while Shell 1 only emits cardinal opaque backplates (non-cullface cards are cleanly skipped,
        // never promoted to opaque black boards).
        assertEquals(1, quads.size());

        GeneralQuadLayout.GeneralQuad shell0 = quadNearX(quads, 10f + 14.45f / 16f);
        assertNotNull(shell0);

        assertEquals(GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.renderLayer(shell0.packedMeta()));
        assertFalse(GeneralQuadLayout.isShell0Canopy(shell0.packedMeta()),
                "Protruding outer bushy leaf card must NEVER receive holeFill4 opaque solidification");
        assertEquals(GeneralQuadLayout.NORMAL_DIR_HINT_VOLUMETRIC_OCT16,
                GeneralQuadLayout.normalDirHint(shell0.packedMeta()),
                "Shell-0 protruding bushy leaf card must use NORMAL_DIR_HINT_VOLUMETRIC_OCT16");
        assertEquals(BskSurvivalCodec.KEY_ALWAYS_KEEP, BskSurvivalCodec.unpackKey(shell0),
                "Shell-0 air-facing protruding bushy leaf card must survive across [0..R_live]");
        assertTrue(SectionMetaLayout.computeSortedBounds(quads).valid());
    }

    @Test
    void nonCullfaceBushyLeafPackClassifiesInCellCubeFacesTiltedCardsAndProtrudingOuterFacesByGeometry() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        float c22 = (float) Math.cos(Math.toRadians(22.5));
        float s22 = (float) Math.sin(Math.toRadians(22.5));

        // 3x3x3 bushy leaf crown at [4..6]^3 with solid wood trunk directly below center (5, 3, 5).
        // Every leaf block has 0 cullface (cardinalHint == null):
        //   - in-cell UP/DOWN faces (inset at 15.5/16 and 1/16, all vertices inside [0,1]^3)
        //   - protruding EAST/WEST faces ([-1/16..17/16] oversized silhouette fringe)
        //   - 22.5-degree tilted interior card
        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                if (x == 4 && y == 3 && z == 5) {
                    return SOLID_STONE;
                }
                if (x >= 4 && x <= 6 && y >= 4 && y <= 6 && z >= 4 && z <= 6) {
                    return HIGH_FILL_LEAVES;
                }
                return SubchunkExtractor.BlockClassification.AIR;
            }

            @Override public int samplePackedLight(int x, int y, int z) { return 0xF0; }

            @Override
            public dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, QuadDirection dir) {
                return new dev.voxelc.core.meshing.SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                // Emit on (4,4,5) [Shell 0 resting on solid stone (4,3,5)], (5,5,5) [Shell 1 interior],
                // (5,6,5) [Shell 0 top], and (6,5,5) [Shell 0 east side].
                boolean emit = (x == 4 && y == 4 && z == 5)
                        || (x == 5 && y == 5 && z == 5)
                        || (x == 5 && y == 6 && z == 5)
                        || (x == 6 && y == 5 && z == 5);
                if (!emit) {
                    return List.of();
                }
                float topY = y + 15.5f / 16f;
                float botY = y + 1f / 16f;
                float eastX = x + 14.45f / 16f;
                return List.of(
                        // 1) In-cell UP face (no cullface)
                        new SubchunkExtractor.StaticModelQuad(
                                x, topY, z, x, topY, z + 1f, x + 1f, topY, z,
                                GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1,
                                0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0),
                        // 2) In-cell DOWN face (no cullface)
                        new SubchunkExtractor.StaticModelQuad(
                                x, botY, z, x + 1f, botY, z, x, botY, z + 1f,
                                GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1,
                                0f, 0f, 1f, 0f, 0f, 1f, 0x80808080, 0xF0F0F0F0),
                        // 3) Protruding EAST card [-1/16..17/16] (no cullface)
                        new SubchunkExtractor.StaticModelQuad(
                                eastX, y - 1f / 16f, z - 1f / 16f,
                                eastX, y + 17f / 16f, z - 1f / 16f,
                                eastX, y - 1f / 16f, z + 17f / 16f,
                                GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1,
                                0f, 0f, 1f, 0f, 0f, 1f, 0x99999999, 0xF0F0F0F0),
                        // 4) 22.5-degree tilted interior card (no cullface)
                        new SubchunkExtractor.StaticModelQuad(
                                x + 0.5f, y - 0.1f, z,
                                x + 0.5f - s22, y - 0.1f + c22, z,
                                x + 0.5f, y - 0.1f, z + 1f,
                                GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1,
                                0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0));
            }

            @Override public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) { return false; }

            @Override
            public ModelPrototype modelPrototype(int x, int y, int z) {
                return (x >= 4 && x <= 6 && y >= 4 && y <= 6 && z >= 4 && z <= 6)
                        ? ModelPrototype.CUBE_VOLUMETRIC
                        : ModelPrototype.UNKNOWN;
            }
        };

        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        List<GeneralQuadLayout.GeneralQuad> quads = res.stream1Quads();
        int key44 = BskSurvivalCodec.encodeMeters(44.0f);
        int key112 = BskSurvivalCodec.encodeMeters(112.0f);

        // In-cell UP on (5,6,5) facing air -> Shell 0 (LAYER_CUTOUT, isShell0Canopy, UP, 0xFF)
        long inCellShell0Up = quads.stream()
                .filter(q -> Math.abs(q.originY() - (6f + 15.5f / 16f)) < 1e-3f
                        && GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                        && GeneralQuadLayout.normalDirHint(q.packedMeta()) == QuadDirection.UP.dir()
                        && BskSurvivalCodec.unpackKey(q) == BskSurvivalCodec.KEY_ALWAYS_KEEP)
                .count();
        assertEquals(1L, inCellShell0Up, "Non-cullface in-cell UP face facing air must become Shell 0 canopy");

        // In-cell DOWN on (5,4,5) facing solid trunk (5,3,5) -> statically culled!
        long solidBuriedDown = quads.stream()
                .filter(q -> Math.abs(q.originY() - (4f + 1f / 16f)) < 1e-3f)
                .count();
        assertEquals(0L, solidBuriedDown, "Non-cullface in-cell DOWN face against solid trunk must be statically culled");

        // In-cell faces facing canopy (e.g. (5,6,5) DOWN -> (5,5,5), (5,5,5) UP/DOWN -> Shell 0, (5,4,5) UP -> (5,5,5))
        // must promote to Shell 1 (LAYER_OPAQUE, porosityAo, 112m)!
        long inCellShell1 = quads.stream()
                .filter(q -> GeneralQuadLayout.isShell1Backplate(q.packedMeta())
                        && BskSurvivalCodec.unpackKey(q) == key112)
                .count();
        assertTrue(inCellShell1 >= 4L,
                "Non-cullface in-cell faces touching canopy must promote to Shell 1 opaque backplates (112m), got " + inCellShell1);

        // Tilted 22.5-deg interior cards on Shell 0 (3 emitted cells: (5,4,5), (5,6,5), (6,5,5)) -> 44m CUTOUT, NEVER solidified!
        long tilted44 = quads.stream()
                .filter(q -> GeneralQuadLayout.renderLayer(q.packedMeta()) == GeneralQuadLayout.LAYER_CUTOUT
                        && !GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                        && GeneralQuadLayout.normalDirHint(q.packedMeta()) == GeneralQuadLayout.NORMAL_DIR_HINT_VOLUMETRIC_OCT16
                        && BskSurvivalCodec.unpackKey(q) == key44)
                .count();
        assertEquals(3L, tilted44,
                "Tilted 22.5-deg interior cards on Shell 0 must stay non-solidified CUTOUT with 44m BSK cull");

        // Protruding EAST card on (6,5,5) facing air -> 0xFF CUTOUT (NEVER solidified!)
        long protrudingAir = quads.stream()
                .filter(q -> Math.abs(q.originX() - (6f + 14.45f / 16f)) < 1e-3f
                        && GeneralQuadLayout.renderLayer(q.packedMeta()) == GeneralQuadLayout.LAYER_CUTOUT
                        && !GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                        && BskSurvivalCodec.unpackKey(q) == BskSurvivalCodec.KEY_ALWAYS_KEEP)
                .count();
        assertEquals(1L, protrudingAir, "Air-facing protruding bushy outer card must stay 0xFF non-solidified CUTOUT");

        // Protruding EAST cards on (4,4,5) and (5,6,5) facing canopy ((5,4,5) and (6,6,5)) -> 112m CUTOUT (NEVER opaque!)
        long protrudingCanopy = quads.stream()
                .filter(q -> (Math.abs(q.originX() - (4f + 14.45f / 16f)) < 1e-3f
                                || Math.abs(q.originX() - (5f + 14.45f / 16f)) < 1e-3f)
                        && GeneralQuadLayout.renderLayer(q.packedMeta()) == GeneralQuadLayout.LAYER_CUTOUT
                        && !GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                        && BskSurvivalCodec.unpackKey(q) == key112)
                .count();
        assertEquals(2L, protrudingCanopy, "Canopy-facing protruding bushy cards must stay CUTOUT with 112m BSK cull");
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
