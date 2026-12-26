package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.lod.BskSurvivalCodec;
import dev.voxelc.lod.ModelPrototype;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.meshing.SectionSnapshot;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link PhysicalCutoutLodClassifier} 3-shell volumetric canopy erosion, Shell-1
 * opacity promotion, glass inner/outer culling parity, and sidecar-free extraction in {@link
 * SubchunkExtractor}.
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

        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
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
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(1, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        if (y == 6 && z == 6 && x >= 2 && x <= 10) {
                            return List.of(
                                    unitQuad(
                                            x,
                                            y,
                                            z,
                                            QuadDirection.EAST,
                                            GeneralQuadLayout.LAYER_CUTOUT,
                                            false));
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
        int key112 = BskSurvivalCodec.encodeMeters(112.0f);
        int key44 = BskSurvivalCodec.encodeMeters(44.0f);
        int key24 = BskSurvivalCodec.encodeMeters(24.0f);
        // 4-shell inside-out canopy (STATIC_CULL_MIN_DEPTH = 4, matching 在LOD里打转):
        // - x=10 (Shell 0) facing air (x=11) -> Shell 0 (originX=11, LAYER_CUTOUT, isShell0Canopy,
        // 0xFF -> solidify 84m)
        // - x=2 (Shell 0) & x=9 (Shell 1) -> faceDepth=1 -> Shell 1 (originX=3,10, LAYER_CUTOUT,
        // isShell0Canopy, 112m -> solidify FIRST 44m!)
        // - x=3 (Shell 1) & x=8 (Shell 2) -> faceDepth=2 -> Shell 2 (originX=4,9, LAYER_CUTOUT,
        // !isShell0Canopy, 44m)
        // - x=4 (Shell 2) & x=7 (Shell 3) -> faceDepth=3 -> Shell 3 (originX=5,8, LAYER_CUTOUT,
        // !isShell0Canopy, 24m)
        // - x=5,6 -> faceDepth>=4 -> statically culled at 0m!
        assertEquals(
                7,
                quads.size(),
                "Expected 1 Shell-0 + 2 Shell-1 + 2 Shell-2 + 2 Shell-3 faces (depth >= 4 culled), got "
                        + quads.size());

        GeneralQuadLayout.GeneralQuad shell0Outer = quadNearX(quads, 11.0f);
        assertNotNull(
                shell0Outer,
                "Outer air-facing Shell 0 face (x=10 -> originX=11) must stay Shell 0");
        assertTrue(GeneralQuadLayout.isShell0Canopy(shell0Outer.packedMeta()));
        assertEquals(
                GeneralQuadLayout.LAYER_CUTOUT,
                GeneralQuadLayout.renderLayer(shell0Outer.packedMeta()));
        assertEquals(BskSurvivalCodec.KEY_ALWAYS_KEEP, BskSurvivalCodec.unpackKey(shell0Outer));

        for (float expectedX : new float[] {3.0f, 10.0f}) {
            GeneralQuadLayout.GeneralQuad shell1 = quadNearX(quads, expectedX);
            assertNotNull(shell1, "Shell-1 face at originX=" + expectedX + " must survive");
            assertEquals(
                    GeneralQuadLayout.LAYER_CUTOUT,
                    GeneralQuadLayout.renderLayer(shell1.packedMeta()),
                    "Shell 1 stays LAYER_CUTOUT up close and dynamically solidifies FIRST at [20..44m]");
            assertTrue(
                    GeneralQuadLayout.isShell0Canopy(shell1.packedMeta()),
                    "Dynamic Shell 1 uses packedMeta[15] + finite dSurv (112m) for 44m inside-out holeFill4");
            assertEquals(key112, BskSurvivalCodec.unpackKey(shell1));
        }

        for (float expectedX : new float[] {4.0f, 9.0f}) {
            GeneralQuadLayout.GeneralQuad shell2 = quadNearX(quads, expectedX);
            assertNotNull(shell2, "Shell-2 face at originX=" + expectedX + " must survive to 44m");
            assertEquals(
                    GeneralQuadLayout.LAYER_CUTOUT,
                    GeneralQuadLayout.renderLayer(shell2.packedMeta()));
            assertFalse(GeneralQuadLayout.isShell0Canopy(shell2.packedMeta()));
            assertEquals(key44, BskSurvivalCodec.unpackKey(shell2));
        }

        for (float expectedX : new float[] {5.0f, 8.0f}) {
            GeneralQuadLayout.GeneralQuad shell3 = quadNearX(quads, expectedX);
            assertNotNull(shell3, "Shell-3 face at originX=" + expectedX + " must survive to 24m");
            assertEquals(
                    GeneralQuadLayout.LAYER_CUTOUT,
                    GeneralQuadLayout.renderLayer(shell3.packedMeta()));
            assertFalse(GeneralQuadLayout.isShell0Canopy(shell3.packedMeta()));
            assertEquals(key24, BskSurvivalCodec.unpackKey(shell3));
        }
        assertTrue(SectionMetaLayout.computeSortedBounds(quads).valid());
    }

    @Test
    void threeByThreeCanopySplitsOuterShell0FromInnerShell1Backplates() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        return (x >= 4 && x <= 6 && y >= 4 && y <= 6 && z >= 4 && z <= 6)
                                ? HIGH_FILL_LEAVES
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
                        if (x >= 4 && x <= 6 && y >= 4 && y <= 6 && z >= 4 && z <= 6) {
                            return List.of(
                                    unitQuad(
                                            x,
                                            y,
                                            z,
                                            QuadDirection.EAST,
                                            GeneralQuadLayout.LAYER_CUTOUT,
                                            false),
                                    unitQuad(
                                            x,
                                            y,
                                            z,
                                            QuadDirection.WEST,
                                            GeneralQuadLayout.LAYER_CUTOUT,
                                            false),
                                    unitQuad(
                                            x,
                                            y,
                                            z,
                                            QuadDirection.UP,
                                            GeneralQuadLayout.LAYER_CUTOUT,
                                            false),
                                    unitQuad(
                                            x,
                                            y,
                                            z,
                                            QuadDirection.DOWN,
                                            GeneralQuadLayout.LAYER_CUTOUT,
                                            false),
                                    unitQuad(
                                            x,
                                            y,
                                            z,
                                            QuadDirection.SOUTH,
                                            GeneralQuadLayout.LAYER_CUTOUT,
                                            false),
                                    unitQuad(
                                            x,
                                            y,
                                            z,
                                            QuadDirection.NORTH,
                                            GeneralQuadLayout.LAYER_CUTOUT,
                                            false));
                        }
                        return List.of();
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }

                    @Override
                    public ModelPrototype modelPrototype(int x, int y, int z) {
                        return (x >= 4 && x <= 6 && y >= 4 && y <= 6 && z >= 4 && z <= 6)
                                ? ModelPrototype.CUBE_VOLUMETRIC
                                : ModelPrototype.UNKNOWN;
                    }
                };

        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        int key112 = BskSurvivalCodec.encodeMeters(112.0f);
        long shell0Count =
                res.stream1Quads().stream()
                        .filter(q ->
                                GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                                        && BskSurvivalCodec.unpackKey(q)
                                                == BskSurvivalCodec.KEY_ALWAYS_KEEP)
                        .count();
        long shell1Count =
                res.stream1Quads().stream()
                        .filter(q ->
                                GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                                        && BskSurvivalCodec.unpackKey(q) == key112)
                        .count();
        // A 3x3x3 leaf cube has 54 outer air-facing faces (Shell 0, 0xFF) and 108 inner
        // canopy-facing faces
        // (Shell 1, dynamic 112m cutout -> 44m inside-out solidify), both 2D-greedy-merged cleanly!
        assertTrue(
                shell0Count > 0 && shell0Count <= 54,
                "Only air-facing outer canopy faces may stay Shell 0 (<= 54), got " + shell0Count);
        assertTrue(
                shell1Count > 0 && shell1Count < 108,
                "Canopy-facing faces must become dynamic Shell 1 (112m) and 2D-greedy-merge (< 108), got "
                        + shell1Count);
    }

    @Test
    void disableVolumetricCutoutTagExemptsVolumetricBlocksFromShellCulling() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);

        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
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
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(1, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        if (x == 5 && y == 5 && z == 5) {
                            return List.of(
                                    unitQuad(
                                            x,
                                            y,
                                            z,
                                            QuadDirection.EAST,
                                            GeneralQuadLayout.LAYER_CUTOUT,
                                            false));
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
        assertEquals(
                1,
                res.stream1Quads().size(),
                "#voxelc:disable_volumetric_cutout must exempt center face from interior shell culling");
        assertFalse(
                GeneralQuadLayout.hasShellPorosityAo(res.stream1Quads().getFirst().packedMeta()));
    }

    @Test
    void sealedCaveAirIsCulledWhileEmissiveCavitiesAndLatticeRemainProtected() {
        assertTrue(PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(0.55f));
        assertFalse(PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(0.549f));

        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        boolean shellWall =
                                (x >= 4 && x <= 8 && y >= 4 && y <= 8 && z >= 4 && z <= 8)
                                        && (x == 4 || x == 8 || y == 4 || y == 8 || z == 4
                                                || z == 8);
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
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(1, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        if ((x == 6 && y == 6 && z == 6) || (x == 11 && y == 5 && z == 5)) {
                            return List.of(
                                    unitQuad(
                                            x,
                                            y,
                                            z,
                                            QuadDirection.EAST,
                                            GeneralQuadLayout.LAYER_CUTOUT,
                                            false));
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
        assertEquals(
                1,
                res.stream1Quads().size(),
                "Sealed interior cavity quad at (6,6,6) must be culled while exterior lattice survives");
        assertTrue(
                GeneralQuadLayout.isStructuralLattice(res.stream1Quads().getFirst().packedMeta()));
    }

    @Test
    void nonCullfaceBushyLeavesKeepShell0InBucket1AndNeverPromoteShell1ToOpaqueBlackBoards() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);

        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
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
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(1, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        if (y == 6 && z == 6 && (x == 10 || x == 9)) {
                            // Protruding [-1/16..17/16] bushy 3D resource-pack leaf card facing air
                            // at x=10 (no cullface).
                            float ox = x + 14.45f / 16f;
                            return List.of(
                                    new SubchunkExtractor.StaticModelQuad(
                                            ox,
                                            y - 1f / 16f,
                                            z - 1f / 16f,
                                            ox,
                                            y + 17f / 16f,
                                            z - 1f / 16f,
                                            ox,
                                            y - 1f / 16f,
                                            z + 17f / 16f,
                                            GeneralQuadLayout.LAYER_CUTOUT,
                                            false,
                                            null,
                                            0xFFFFFFFF,
                                            1,
                                            0f,
                                            0f,
                                            1f,
                                            0f,
                                            0f,
                                            1f,
                                            0xFFFFFFFF,
                                            0xF0F0F0F0));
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
        // Under 4-shell inside-out canopy, slight-protrusion [-1..17] axial side faces
        // (05_leaves.json)
        // participate symmetrically across X/Y/Z in Shell 0 (0xFF) and dynamic Shell 1 (112m,
        // LAYER_CUTOUT,
        // NEVER hardcoded 0m opaque black boards!).
        assertEquals(
                2,
                quads.size(),
                "Expected Shell 0 (x=10) + dynamic Shell 1 (x=9) axial side faces");

        GeneralQuadLayout.GeneralQuad shell0 = quadNearX(quads, 10f + 14.45f / 16f);
        assertNotNull(shell0);
        assertEquals(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.renderLayer(shell0.packedMeta()));
        assertTrue(
                GeneralQuadLayout.isShell0Canopy(shell0.packedMeta()),
                "Outer axial side face participates symmetrically in Shell-0 84m holeFill4 (no umbrella artifact)");
        assertEquals(
                QuadDirection.EAST.dir(), GeneralQuadLayout.normalDirHint(shell0.packedMeta()));
        assertEquals(BskSurvivalCodec.KEY_ALWAYS_KEEP, BskSurvivalCodec.unpackKey(shell0));

        GeneralQuadLayout.GeneralQuad shell1 = quadNearX(quads, 9f + 14.45f / 16f);
        assertNotNull(shell1);
        assertEquals(
                GeneralQuadLayout.LAYER_CUTOUT,
                GeneralQuadLayout.renderLayer(shell1.packedMeta()),
                "Shell 1 bushy side face stays LAYER_CUTOUT up close (never 0m opaque black board)");
        assertTrue(GeneralQuadLayout.isShell0Canopy(shell1.packedMeta()));
        assertEquals(BskSurvivalCodec.encodeMeters(112.0f), BskSurvivalCodec.unpackKey(shell1));
        assertTrue(SectionMetaLayout.computeSortedBounds(quads).valid());
    }

    @Test
    void
            nonCullfaceBushyLeafPackClassifiesInCellCubeFacesTiltedCardsAndProtrudingOuterFacesByGeometry() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        float c22 = (float) Math.cos(Math.toRadians(22.5));
        float s22 = (float) Math.sin(Math.toRadians(22.5));

        // 3x3x3 bushy leaf crown at [4..6]^3 with solid wood trunk directly below center (5, 3, 5).
        // Every leaf block has 0 cullface (cardinalHint == null):
        //   - in-cell UP/DOWN faces (inset at 15.5/16 and 1/16, all vertices inside [0,1]^3)
        //   - protruding EAST/WEST faces ([-1/16..17/16] oversized silhouette fringe)
        //   - 22.5-degree tilted interior card
        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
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
                        // Emit on (4,4,5) [Shell 0 resting on solid stone (4,3,5)], (5,5,5) [Shell
                        // 1 interior],
                        // (5,6,5) [Shell 0 top], and (6,5,5) [Shell 0 east side].
                        boolean emit =
                                (x == 4 && y == 4 && z == 5)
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
                                        x,
                                        topY,
                                        z,
                                        x,
                                        topY,
                                        z + 1f,
                                        x + 1f,
                                        topY,
                                        z,
                                        GeneralQuadLayout.LAYER_CUTOUT,
                                        false,
                                        null,
                                        0xFFFFFFFF,
                                        1,
                                        0f,
                                        0f,
                                        1f,
                                        0f,
                                        0f,
                                        1f,
                                        0xFFFFFFFF,
                                        0xF0F0F0F0),
                                // 2) In-cell DOWN face (no cullface)
                                new SubchunkExtractor.StaticModelQuad(
                                        x,
                                        botY,
                                        z,
                                        x + 1f,
                                        botY,
                                        z,
                                        x,
                                        botY,
                                        z + 1f,
                                        GeneralQuadLayout.LAYER_CUTOUT,
                                        false,
                                        null,
                                        0xFFFFFFFF,
                                        1,
                                        0f,
                                        0f,
                                        1f,
                                        0f,
                                        0f,
                                        1f,
                                        0x80808080,
                                        0xF0F0F0F0),
                                // 3) Protruding EAST card [-1/16..17/16] (no cullface)
                                new SubchunkExtractor.StaticModelQuad(
                                        eastX,
                                        y - 1f / 16f,
                                        z - 1f / 16f,
                                        eastX,
                                        y + 17f / 16f,
                                        z - 1f / 16f,
                                        eastX,
                                        y - 1f / 16f,
                                        z + 17f / 16f,
                                        GeneralQuadLayout.LAYER_CUTOUT,
                                        false,
                                        null,
                                        0xFFFFFFFF,
                                        1,
                                        0f,
                                        0f,
                                        1f,
                                        0f,
                                        0f,
                                        1f,
                                        0x99999999,
                                        0xF0F0F0F0),
                                // 4) 22.5-degree tilted interior card (no cullface)
                                new SubchunkExtractor.StaticModelQuad(
                                        x + 0.5f,
                                        y - 0.1f,
                                        z,
                                        x + 0.5f - s22,
                                        y - 0.1f + c22,
                                        z,
                                        x + 0.5f,
                                        y - 0.1f,
                                        z + 1f,
                                        GeneralQuadLayout.LAYER_CUTOUT,
                                        false,
                                        null,
                                        0xFFFFFFFF,
                                        1,
                                        0f,
                                        0f,
                                        1f,
                                        0f,
                                        0f,
                                        1f,
                                        0xFFFFFFFF,
                                        0xF0F0F0F0));
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }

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
        long inCellShell0Up =
                quads.stream()
                        .filter(q ->
                                Math.abs(q.originY() - (6f + 15.5f / 16f)) < 1e-3f
                                        && GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                                        && GeneralQuadLayout.normalDirHint(q.packedMeta())
                                                == QuadDirection.UP.dir()
                                        && BskSurvivalCodec.unpackKey(q)
                                                == BskSurvivalCodec.KEY_ALWAYS_KEEP)
                        .count();
        assertEquals(
                1L,
                inCellShell0Up,
                "Non-cullface in-cell UP face facing air must become Shell 0 canopy");

        // In-cell DOWN on (5,4,5) facing solid trunk (5,3,5) -> statically culled!
        long solidBuriedDown =
                quads.stream().filter(q -> Math.abs(q.originY() - (4f + 1f / 16f)) < 1e-3f).count();
        assertEquals(
                0L,
                solidBuriedDown,
                "Non-cullface in-cell DOWN face against solid trunk must be statically culled");

        // Axial faces facing canopy (both in-cell UP/DOWN AND slight-overhang EAST side walls!)
        // must become dynamic Shell 1 (LAYER_CUTOUT, isShell0Canopy, 112m -> 44m inside-out
        // solidify, 0 umbrella!).
        long dynamicShell1 =
                quads.stream()
                        .filter(q ->
                                GeneralQuadLayout.renderLayer(q.packedMeta())
                                                == GeneralQuadLayout.LAYER_CUTOUT
                                        && GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                                        && BskSurvivalCodec.unpackKey(q) == key112)
                        .count();
        assertTrue(
                dynamicShell1 >= 6L,
                "All 6 axes (UP/DOWN + slight-overhang EAST) touching canopy must become dynamic Shell 1 (112m), got "
                        + dynamicShell1);

        // Tilted 22.5-deg interior cards across Shell 0 AND Shell 1 (all 4 emitted cells) -> 44m
        // CUTOUT, NEVER solidified!
        long tilted44 =
                quads.stream()
                        .filter(q ->
                                GeneralQuadLayout.renderLayer(q.packedMeta())
                                                == GeneralQuadLayout.LAYER_CUTOUT
                                        && !GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                                        && GeneralQuadLayout.normalDirHint(q.packedMeta())
                                                == GeneralQuadLayout
                                                        .NORMAL_DIR_HINT_VOLUMETRIC_OCT16
                                        && BskSurvivalCodec.unpackKey(q) == key44)
                        .count();
        assertEquals(
                4L,
                tilted44,
                "Tilted 22.5-deg interior cards on Shell 0..1 must stay non-solidified CUTOUT with 44m BSK cull");

        // Slight-overhang EAST side wall on (6,5,5) facing air -> Shell 0 (0xFF, isShell0Canopy,
        // EAST)
        long eastShell0 =
                quads.stream()
                        .filter(q ->
                                Math.abs(q.originX() - (6f + 14.45f / 16f)) < 1e-3f
                                        && GeneralQuadLayout.renderLayer(q.packedMeta())
                                                == GeneralQuadLayout.LAYER_CUTOUT
                                        && GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                                        && GeneralQuadLayout.normalDirHint(q.packedMeta())
                                                == QuadDirection.EAST.dir()
                                        && BskSurvivalCodec.unpackKey(q)
                                                == BskSurvivalCodec.KEY_ALWAYS_KEEP)
                        .count();
        assertEquals(
                1L,
                eastShell0,
                "Air-facing bushy EAST side face must stay Shell 0 symmetrically with UP/DOWN");

        // Slight-overhang EAST side walls on (4,4,5), (5,5,5), and (5,6,5) facing canopy -> dynamic
        // Shell 1 (112m)
        long eastShell1 =
                quads.stream()
                        .filter(q ->
                                (Math.abs(q.originX() - (4f + 14.45f / 16f)) < 1e-3f
                                                || Math.abs(q.originX() - (5f + 14.45f / 16f))
                                                        < 1e-3f)
                                        && GeneralQuadLayout.renderLayer(q.packedMeta())
                                                == GeneralQuadLayout.LAYER_CUTOUT
                                        && GeneralQuadLayout.isShell0Canopy(q.packedMeta())
                                        && GeneralQuadLayout.normalDirHint(q.packedMeta())
                                                == QuadDirection.EAST.dir()
                                        && BskSurvivalCodec.unpackKey(q) == key112)
                        .count();
        assertEquals(
                3L,
                eastShell1,
                "Canopy-facing bushy EAST side faces (Shell 0 & Shell 1) must become dynamic Shell 1 (112m)");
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
                x + 1f,
                y,
                z,
                x + 1f,
                y + 1f,
                z,
                x + 1f,
                y,
                z + 1f,
                layer,
                emissive,
                dir,
                0xFFFFFFFF,
                1,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0);
    }
}
