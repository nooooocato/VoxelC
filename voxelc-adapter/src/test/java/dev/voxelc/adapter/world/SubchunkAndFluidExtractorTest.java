package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.BskSurvivalCodec;
import dev.voxelc.lod.DynamicModelTopologyCache;
import dev.voxelc.lod.ModelPrototype;
import dev.voxelc.lod.Stream1LodConfig;
import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.meshing.VoxelCoords;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Headless unit tests for {@link SubchunkExtractor} and {@link FluidQuadExtractor} covering Spec
 * Sections 4.2 and 5.3 regressions.
 */
final class SubchunkAndFluidExtractorTest {

    private static final SubchunkExtractor.BlockClassification SOLID_STONE =
            SubchunkExtractor.BlockClassification.SOLID;

    private static final SubchunkExtractor.BlockClassification SOLID_FURNACE_BE =
            new SubchunkExtractor.BlockClassification(
                    true,
                    true,
                    FluidQuadExtractor.FluidKind.NONE,
                    0f,
                    1.0f,
                    false,
                    true,
                    0xFFFFFFFF,
                    0f,
                    0f,
                    true,
                    0,
                    true,
                    false,
                    -1,
                    false);

    @Test
    void blockClassificationDeclaresStrictlyOneCanonicalConstructor() {
        assertEquals(
                1,
                SubchunkExtractor.BlockClassification.class.getDeclaredConstructors().length,
                "SubchunkExtractor.BlockClassification must declare strictly 1 canonical constructor (0 telescoping overloads)");
    }

    @Test
    void decouplesSolidOpaqueFromAoSolidForBlockEntitiesAndSkipsBuriedSixSolidInteriors() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);

        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        // 3x3x3 stone cube centered at (5,5,5) -> (5,5,5) is buried by 6 solid
                        // neighbors.
                        if (x >= 4 && x <= 6 && y >= 4 && y <= 6 && z >= 4 && z <= 6) {
                            return SOLID_STONE;
                        }
                        // Solid BlockEntity (furnace) at (10, 5, 5): must NOT be solidOpaque, MUST
                        // be aoSolid.
                        if (x == 10 && y == 5 && z == 5) {
                            return SOLID_FURNACE_BE;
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
                        if (x == 10 && y == 5 && z == 5) {
                            // Intentionally CW winding on +Y face to verify CCW canonicalization.
                            return List.of(
                                    new SubchunkExtractor.StaticModelQuad(
                                            10f,
                                            6f,
                                            5f,
                                            11f,
                                            6f,
                                            5f,
                                            10f,
                                            6f,
                                            6f,
                                            GeneralQuadLayout.LAYER_CUTOUT,
                                            false,
                                            QuadDirection.UP,
                                            0xFFFFFFFF,
                                            7,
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
                };

        SubchunkExtractor.ExtractedSection res = SubchunkExtractor.extract(source, palette);
        SectionSnapshot snap = res.snapshot();

        int furnaceIdx = VoxelCoords.paddedIndex(10, 5, 5);
        assertFalse(
                snap.solidOpaque()[furnaceIdx],
                "BlockEntity must not be solidOpaque (prevents border holes)");
        assertTrue(
                snap.aoSolid()[furnaceIdx],
                "Solid BlockEntity must remain aoSolid (preserves contact AO)");
        assertTrue(snap.lightBlocking()[furnaceIdx], "Solid BlockEntity must block light");

        // Buried stone (5,5,5) keeps its OccupancyBitmap bit and is counted as fast-skipped.
        assertEquals(27, snap.solidVoxelCount());
        assertEquals(1, res.buriedSolidSkippedCount());
        assertTrue(
                (res.occupancyBitmap()[VoxelCoords.occupancyWord(5, 5, 5)]
                                & VoxelCoords.occupancyBitMask(5, 5, 5))
                        != 0L);
        assertEquals(
                VoxelCoords.PADDED_VOLUME - 27,
                res.lightQueriesExecuted(),
                "Solid voxels must skip light grid queries");
        assertEquals(
                (byte) 0x00,
                snap.lightGrid()[VoxelCoords.paddedIndex(5, 5, 5)],
                "Solid opaque cells must stay 0x00 in lightGrid to prevent sky=15 leak into caves");
        SubchunkExtractor.BlockClassification magmaSolid =
                new SubchunkExtractor.BlockClassification(
                        true,
                        false,
                        FluidQuadExtractor.FluidKind.NONE,
                        0.0f,
                        0.2f,
                        false,
                        false,
                        0xFFFFFFFF,
                        0.0f,
                        0.0f,
                        true,
                        3,
                        true,
                        false,
                        -1,
                        true);
        SubchunkExtractor.BlockClassification nonEmissiveLitSolid =
                new SubchunkExtractor.BlockClassification(
                        true,
                        false,
                        FluidQuadExtractor.FluidKind.NONE,
                        0.0f,
                        0.2f,
                        false,
                        false,
                        0xFFFFFFFF,
                        0.0f,
                        0.0f,
                        true,
                        3,
                        true,
                        false,
                        -1,
                        false);
        SubchunkExtractor.SubchunkSource magmaSource =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        if (x == 5 && y == 5 && z == 5) {
                            return magmaSolid;
                        }
                        if (x == 9 && y == 5 && z == 5) {
                            return nonEmissiveLitSolid;
                        }
                        return SubchunkExtractor.BlockClassification.AIR;
                    }

                    @Override
                    public int samplePackedLight(int x, int y, int z) {
                        return 0xFB; // sky=15, block=11
                    }

                    @Override
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(1, 0, false);
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        return List.of();
                    }
                };
        SubchunkExtractor.ExtractedSection magmaRes =
                SubchunkExtractor.extract(magmaSource, palette);
        assertEquals(
                (byte) 0xFF,
                magmaRes.snapshot().lightGrid()[VoxelCoords.paddedIndex(5, 5, 5)],
                "Solid emissiveRendering blocks (e.g. magma_block) must encode 0xFF (FULL_BRIGHT) in lightGrid to match MC 26.3 LightCoordsUtil.getLightCoords");
        assertEquals(
                (byte) 0x00,
                magmaRes.snapshot().lightGrid()[VoxelCoords.paddedIndex(9, 5, 5)],
                "Non-emissive solid opaque cells must stay 0x00 in lightGrid so fixZeroLightNeighbor protects adjacent blocks");
        assertEquals(
                (byte) 0xFB, magmaRes.snapshot().lightGrid()[VoxelCoords.paddedIndex(6, 5, 5)]);
        assertEquals(VoxelCoords.PADDED_VOLUME - 2, magmaRes.lightQueriesExecuted());

        // Stream 1 quad: doubleSided=false, cutoff 0.5, CCW canonicalized (+Y normal).
        assertEquals(1, res.stream1Quads().size());
        GeneralQuadLayout.GeneralQuad mq = res.stream1Quads().getFirst();
        assertFalse(
                GeneralQuadLayout.isDoubleSided(mq.packedMeta()),
                "Static BakedQuads must emit doubleSided=false");
        assertEquals(
                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                GeneralQuadLayout.alphaCutoffMode(mq.packedMeta()));
        assertEquals(7, GeneralQuadLayout.packedCutoutMaskId(mq.packedLight()));
        float ny = mq.edgeUZ() * mq.edgeVX() - mq.edgeUX() * mq.edgeVZ();
        assertTrue(ny > 0f, "Canonicalized +Y quad must have outward CCW normal (+Y)");
    }

    @Test
    void fluidCornerHeightEnforcesDiagonalBehindSolidGuard() {
        FluidQuadExtractor.FluidCell shallowWater =
                new FluidQuadExtractor.FluidCell(
                        FluidQuadExtractor.FluidKind.WATER, 0.25f, false, 0xFF3F76E4);
        FluidQuadExtractor.FluidCell fullWater =
                new FluidQuadExtractor.FluidCell(
                        FluidQuadExtractor.FluidKind.WATER, 0.888f, false, 0xFF3F76E4);
        FluidQuadExtractor.FluidCell solidBlock =
                new FluidQuadExtractor.FluidCell(
                        FluidQuadExtractor.FluidKind.NONE, 0f, true, 0xFFFFFFFF);

        // Diagonal full water at (1, 0, 1) hidden behind two solid blocks at (1, 0, 0) and (0, 0,
        // 1).
        FluidQuadExtractor.FluidFieldSource blockedDiag =
                (x, y, z) -> {
                    if (y != 0) {
                        return FluidQuadExtractor.FluidCell.EMPTY;
                    }
                    if (x == 0 && z == 0) {
                        return shallowWater;
                    }
                    if ((x == 1 && z == 0) || (x == 0 && z == 1)) {
                        return solidBlock;
                    }
                    if (x == 1 && z == 1) {
                        return fullWater;
                    }
                    return FluidQuadExtractor.FluidCell.EMPTY;
                };

        float guardedH =
                FluidQuadExtractor.computeCornerHeight(
                        blockedDiag, 0, 0, 0, FluidQuadExtractor.FluidKind.WATER, +1, +1);
        assertEquals(
                0.25f,
                guardedH,
                1e-4f,
                "Diagonal water behind two solid blocks must NOT distort corner height");

        // Open side at (1, 0, 0) allows diagonal water to contribute.
        FluidQuadExtractor.FluidFieldSource openSide =
                (x, y, z) -> {
                    if (y == 0 && x == 1 && z == 0) {
                        return shallowWater;
                    }
                    return blockedDiag.sample(x, y, z);
                };
        float openH =
                FluidQuadExtractor.computeCornerHeight(
                        openSide, 0, 0, 0, FluidQuadExtractor.FluidKind.WATER, +1, +1);
        assertTrue(
                openH > 0.7f, "Diagonal water should contribute when an adjacent side has fluid");
    }

    @Test
    void fluidSplitsNonCoplanarTopsAndTrapezoidsIntoTrianglesWithInsetAndLavaFlags() {
        FluidQuadExtractor.FluidCell waterSource =
                new FluidQuadExtractor.FluidCell(
                        FluidQuadExtractor.FluidKind.WATER, 0.888f, false, 0xFF3F76E4);
        FluidQuadExtractor.FluidCell waterLow =
                new FluidQuadExtractor.FluidCell(
                        FluidQuadExtractor.FluidKind.WATER, 0.25f, false, 0xFF3F76E4);

        // Asymmetric neighbors produce non-coplanar top and trapezoidal side.
        FluidQuadExtractor.FluidFieldSource slopedField =
                (x, y, z) -> {
                    if (y != 0) {
                        return FluidQuadExtractor.FluidCell.EMPTY;
                    }
                    if (x == 0 && z == 0) {
                        return waterLow;
                    }
                    if (x == 1 && z == 0) {
                        return waterSource;
                    }
                    return FluidQuadExtractor.FluidCell.EMPTY;
                };

        List<GeneralQuadLayout.GeneralQuad> waterQuads = new ArrayList<>();
        FluidQuadExtractor.extractCell(
                slopedField,
                (_, _, _, _) -> true,
                0,
                0,
                0,
                0f,
                0f,
                1f,
                1f,
                waterQuads,
                SubchunkExtractor.MAX_STREAM1_QUADS);

        assertTrue(
                waterQuads.stream().anyMatch(q -> GeneralQuadLayout.isTriangle(q.packedMeta())),
                "Non-coplanar fluid top / trapezoidal side must split into native triangles");
        assertTrue(
                waterQuads.stream()
                        .anyMatch(q ->
                                GeneralQuadLayout.normalDirHint(q.packedMeta())
                                                == QuadDirection.UP.dir()
                                        && GeneralQuadLayout.isDoubleSided(q.packedMeta())
                                        && GeneralQuadLayout.renderLayer(q.packedMeta())
                                                == GeneralQuadLayout.LAYER_TRANSLUCENT),
                "Water top must be translucent and doubleSided=true");
        assertTrue(
                waterQuads.stream()
                        .anyMatch(q ->
                                GeneralQuadLayout.normalDirHint(q.packedMeta())
                                                == QuadDirection.DOWN.dir()
                                        && Math.abs(q.originY() - FluidQuadExtractor.FACE_INSET)
                                                < 1e-6f),
                "Bottom face must be inset inward by 0.001f");

        // Lava cell: opaque + disableDirShade=true.
        FluidQuadExtractor.FluidCell lava =
                new FluidQuadExtractor.FluidCell(
                        FluidQuadExtractor.FluidKind.LAVA, 0.888f, false, 0xFFFF6600);
        List<GeneralQuadLayout.GeneralQuad> lavaQuads = new ArrayList<>();
        FluidQuadExtractor.extractCell(
                (x, y, z) ->
                        (x == 0 && y == 0 && z == 0) ? lava : FluidQuadExtractor.FluidCell.EMPTY,
                (_, _, _, dir) -> dir == QuadDirection.UP,
                0,
                0,
                0,
                0f,
                0f,
                1f,
                1f,
                lavaQuads,
                SubchunkExtractor.MAX_STREAM1_QUADS);
        assertEquals(1, lavaQuads.size());
        int lavaMeta = lavaQuads.getFirst().packedMeta();
        assertEquals(GeneralQuadLayout.LAYER_OPAQUE, GeneralQuadLayout.renderLayer(lavaMeta));
        assertFalse(GeneralQuadLayout.disableDirShade(lavaMeta));
        assertFalse(GeneralQuadLayout.isDoubleSided(lavaMeta));
    }

    @Test
    void fluidSideFacesHaveOutwardCcwWindingDownwardFlowUvsAndTopRotatesWithFlowVector() {
        FluidQuadExtractor.FluidCell flowingLava =
                new FluidQuadExtractor.FluidCell(
                        FluidQuadExtractor.FluidKind.LAVA, 0.888f, false, 0xFFFF6600, 1.0f, 0.0f);
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>();
        FluidQuadExtractor.extractCell(
                (x, y, z) ->
                        (x == 0 && y == 0 && z == 0)
                                ? flowingLava
                                : FluidQuadExtractor.FluidCell.EMPTY,
                (_, _, _, _) -> true,
                0,
                0,
                0,
                0.0f,
                0.0f,
                0.25f,
                0.25f,
                0.5f,
                0.5f,
                0.25f,
                0.25f,
                quads,
                SubchunkExtractor.MAX_STREAM1_QUADS);

        for (QuadDirection dir :
                new QuadDirection[] {
                    QuadDirection.NORTH, QuadDirection.SOUTH, QuadDirection.WEST, QuadDirection.EAST
                }) {
            List<GeneralQuadLayout.GeneralQuad> side =
                    quads.stream()
                            .filter(q ->
                                    GeneralQuadLayout.normalDirHint(q.packedMeta()) == dir.dir())
                            .toList();
            assertFalse(side.isEmpty(), "Expected side face for " + dir);
            for (GeneralQuadLayout.GeneralQuad q : side) {
                float nx = q.edgeUY() * q.edgeVZ() - q.edgeUZ() * q.edgeVY();
                float ny = q.edgeUZ() * q.edgeVX() - q.edgeUX() * q.edgeVZ();
                float nz = q.edgeUX() * q.edgeVY() - q.edgeUY() * q.edgeVX();
                float dot = nx * dir.normalX() + ny * dir.normalY() + nz * dir.normalZ();
                assertTrue(
                        dot > 0f,
                        "Side face " + dir + " must have outward CCW winding, got dot=" + dot);
                if (!GeneralQuadLayout.isTriangle(q.packedMeta())) {
                    assertTrue(
                            q.uvAxisVV() < 0f,
                            "Waterfall side V must decrease upward so flow moves downward");
                }
            }
        }

        // Flowing east (+X): top face UV V must increase along edgeV (+X), i.e. uvAxisVV > 0.
        GeneralQuadLayout.GeneralQuad top =
                quads.stream()
                        .filter(q ->
                                GeneralQuadLayout.normalDirHint(q.packedMeta())
                                        == QuadDirection.UP.dir())
                        .findFirst()
                        .orElseThrow();
        assertTrue(
                top.uvAxisVV() > 0.1f,
                "Eastward flowing top face must orient increasing V along +X, got "
                        + top.uvAxisVV());
        assertFalse(
                GeneralQuadLayout.isTranslucentOpaqueAlpha(top),
                "Lava is opaque layer and must not set TRANSLUCENT_NO_ZERO_ALPHA_TAG");

        // Water faces in translucent layer must carry TRANSLUCENT_NO_ZERO_ALPHA_TAG for Stage 2
        // skip.
        FluidQuadExtractor.FluidCell waterCell =
                new FluidQuadExtractor.FluidCell(
                        FluidQuadExtractor.FluidKind.WATER, 0.888f, false, 0xFF3F76E4, 0.0f, 0.0f);
        List<GeneralQuadLayout.GeneralQuad> waterQuads = new ArrayList<>();
        FluidQuadExtractor.extractCell(
                (x, y, z) ->
                        (x == 0 && y == 0 && z == 0)
                                ? waterCell
                                : FluidQuadExtractor.FluidCell.EMPTY,
                (_, _, _, _) -> true,
                0,
                0,
                0,
                0.0f,
                0.0f,
                0.25f,
                0.25f,
                0.5f,
                0.5f,
                0.25f,
                0.25f,
                waterQuads,
                SubchunkExtractor.MAX_STREAM1_QUADS);
        assertFalse(waterQuads.isEmpty());
        assertTrue(
                waterQuads.stream().allMatch(GeneralQuadLayout::isTranslucentOpaqueAlpha),
                "Water translucent quads must carry TRANSLUCENT_NO_ZERO_ALPHA_TAG");
    }

    @Test
    void vanillaFluidBridgeDeduplicatesBackToBackWaterTopPairsIntoDoubleSidedPrimitives() {
        VanillaFluidQuadBridge bridge = new VanillaFluidQuadBridge();
        Stream1QuadList.Builder out = Stream1QuadList.builder();
        bridge.beginTestCapture(out, 64, 0);

        // 1. Planar flat back-to-back pair: 2 submitted faces -> 1 doubleSided quad
        bridge.addVertex(0f, 0.888f, 0f, 0xFF3F76E4, 0f, 0f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(0f, 0.888f, 1f, 0xFF3F76E4, 0f, 1f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(1f, 0.888f, 1f, 0xFF3F76E4, 1f, 1f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(1f, 0.888f, 0f, 0xFF3F76E4, 1f, 0f, 0, 0xF000F0, 0f, 1f, 0f);

        bridge.addVertex(0f, 0.888f, 0f, 0xFF3F76E4, 0f, 0f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(1f, 0.888f, 0f, 0xFF3F76E4, 1f, 0f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(1f, 0.888f, 1f, 0xFF3F76E4, 1f, 1f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(0f, 0.888f, 1f, 0xFF3F76E4, 0f, 1f, 0, 0xF000F0, 0f, 1f, 0f);

        // 2. Non-planar sloped back-to-back pair: 2 submitted faces -> 2 doubleSided triangles (not
        // 4!)
        bridge.addVertex(0f, 0.8f, 0f, 0xFF3F76E4, 0f, 0f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(0f, 0.4f, 1f, 0xFF3F76E4, 0f, 1f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(1f, 0.2f, 1f, 0xFF3F76E4, 1f, 1f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(1f, 0.5f, 0f, 0xFF3F76E4, 1f, 0f, 0, 0xF000F0, 0f, 1f, 0f);

        bridge.addVertex(0f, 0.8f, 0f, 0xFF3F76E4, 0f, 0f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(1f, 0.5f, 0f, 0xFF3F76E4, 1f, 0f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(1f, 0.2f, 1f, 0xFF3F76E4, 1f, 1f, 0, 0xF000F0, 0f, 1f, 0f);
        bridge.addVertex(0f, 0.4f, 1f, 0xFF3F76E4, 0f, 1f, 0, 0xF000F0, 0f, 1f, 0f);

        bridge.finishTestCapture();
        Stream1QuadList list = out.build();
        assertEquals(3, list.size(), "Planar pair -> 1 quad + non-planar pair -> 2 triangles");
        for (int i = 0; i < list.size(); i++) {
            assertTrue(
                    GeneralQuadLayout.isDoubleSided(list.quad(i).packedMeta()),
                    "Deduplicated pair #" + i + " must have doubleSided=true");
        }
        assertFalse(GeneralQuadLayout.isTriangle(list.quad(0).packedMeta()));
        assertTrue(GeneralQuadLayout.isTriangle(list.quad(1).packedMeta()));
        assertTrue(GeneralQuadLayout.isTriangle(list.quad(2).packedMeta()));
    }

    @Test
    void preservesBakedEmissiveSoulFireLightAndProtectsSpawnerInnerFaces() {
        assertTrue(MinecraftSubchunkQuadCollector.isBakedEmissiveQuad(false, 10, 0));
        assertTrue(MinecraftSubchunkQuadCollector.isBakedEmissiveQuad(false, 0, 12));
        assertFalse(
                MinecraftSubchunkQuadCollector.isBakedEmissiveQuad(false, 2, 0),
                "Low-emission flora like firefly_bush (light=2 < 4) must enter plant LOD instead of emissive protection");
        assertFalse(MinecraftSubchunkQuadCollector.isBakedEmissiveQuad(false, 0, 0));

        // Inner faces of cube_all_inner_faces retain their inward quadNormalDir even when
        // cullFaceDir is opposite.
        assertEquals(
                QuadDirection.EAST,
                MinecraftSubchunkQuadCollector.resolveEffectiveCardinalHint(
                        QuadDirection.WEST, QuadDirection.EAST, 0f, 0f, 1f, 0f, 1f, 0f));
        assertEquals(
                QuadDirection.DOWN,
                MinecraftSubchunkQuadCollector.resolveEffectiveCardinalHint(
                        QuadDirection.UP, QuadDirection.DOWN, 1f, 0f, 0f, 0f, 0f, 1f));
        assertEquals(
                null,
                MinecraftSubchunkQuadCollector.resolveEffectiveCardinalHint(
                        null, QuadDirection.SOUTH, 1f, 0f, 0f, 0f, 1f, 0f));

        SubchunkExtractor.BlockClassification soulFireBc =
                new SubchunkExtractor.BlockClassification(
                        false,
                        false,
                        FluidQuadExtractor.FluidKind.NONE,
                        0f,
                        1.0f,
                        true,
                        true,
                        0xFFFFFFFF,
                        0f,
                        0f,
                        false,
                        10,
                        false,
                        false,
                        -1,
                        false);
        SubchunkExtractor.BlockClassification spawnerBc =
                new SubchunkExtractor.BlockClassification(
                        false,
                        true,
                        FluidQuadExtractor.FluidKind.NONE,
                        0f,
                        1.0f,
                        true,
                        true,
                        0xFFFFFFFF,
                        0f,
                        0f,
                        false,
                        0,
                        true,
                        false,
                        -1,
                        false);

        List<SubchunkExtractor.StaticModelQuad> soulFireQuads =
                List.of(
                        new SubchunkExtractor.StaticModelQuad(
                                3f,
                                2f,
                                3.55f,
                                4f,
                                2f,
                                3.55f,
                                3f,
                                3.4f,
                                3.45f,
                                GeneralQuadLayout.LAYER_CUTOUT,
                                true,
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
                                0x0A0A0A0A),
                        new SubchunkExtractor.StaticModelQuad(
                                3.45f,
                                2f,
                                3f,
                                3.45f,
                                2f,
                                4f,
                                3.55f,
                                3.4f,
                                3f,
                                GeneralQuadLayout.LAYER_CUTOUT,
                                true,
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
                                0x0A0A0A0A));

        List<SubchunkExtractor.StaticModelQuad> spawnerQuads = new ArrayList<>(12);
        for (QuadDirection dir : QuadDirection.values()) {
            QuadDirection opp = QuadDirection.fromDir(dir.dir() ^ 1);
            spawnerQuads.add(unitFaceQuad(5, 2, 5, dir, dir));
            spawnerQuads.add(unitFaceQuad(5, 2, 5, opp, opp));
        }

        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        if (x == 3 && y == 2 && z == 3) {
                            return soulFireBc;
                        }
                        if (x == 5 && y == 2 && z == 5) {
                            return spawnerBc;
                        }
                        return SubchunkExtractor.BlockClassification.AIR;
                    }

                    @Override
                    public int samplePackedLight(int x, int y, int z) {
                        return 0;
                    }

                    @Override
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(0, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        if (x == 3 && y == 2 && z == 3) {
                            return soulFireQuads;
                        }
                        if (x == 5 && y == 2 && z == 5) {
                            return spawnerQuads;
                        }
                        return List.of();
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }

                    @Override
                    public ModelPrototype modelPrototype(int x, int y, int z) {
                        if (x == 3 && y == 2 && z == 3) {
                            return ModelPrototype.FIRE_MULTIPLANE;
                        }
                        return ModelPrototype.UNKNOWN;
                    }

                    @Override
                    public String blockId(int x, int y, int z) {
                        if (x == 3 && y == 2 && z == 3) {
                            return "minecraft:soul_fire";
                        }
                        if (x == 5 && y == 2 && z == 5) {
                            return "minecraft:spawner";
                        }
                        return "minecraft:air";
                    }
                };

        SubchunkExtractor.ExtractedSection section =
                SubchunkExtractor.extract(source, new int[256]);
        assertEquals(14, section.stream1().size(), "2 soul fire quads + all 12 spawner quads");

        int spawnerCount = 0;
        int fireCount = 0;
        for (int i = 0; i < section.stream1().size(); i++) {
            GeneralQuadLayout.GeneralQuad q = section.stream1().quad(i);
            if (Math.floor(q.originX()) == 3.0) {
                fireCount++;
                assertTrue(GeneralQuadLayout.disableDirShade(q.packedMeta()));
                assertTrue(GeneralQuadLayout.hasBakedVertexLight(q.packedMeta()));
                assertEquals(0x0A0A0A0A, q.auxFlags());
            } else {
                spawnerCount++;
                assertEquals(
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.renderLayer(q.packedMeta()));
            }
        }
        assertEquals(2, fireCount);
        assertEquals(12, spawnerCount);
    }

    @Test
    void fireflyBushFollowsGrassCrossLodWithHalfCutoffAndNoEmissiveProtect() {
        SubchunkExtractor.BlockClassification fireflyBc =
                new SubchunkExtractor.BlockClassification(
                        false,
                        false,
                        FluidQuadExtractor.FluidKind.NONE,
                        0f,
                        1.0f,
                        true,
                        true,
                        0xFFFFFFFF,
                        0f,
                        0f,
                        false,
                        2,
                        false,
                        false,
                        -1,
                        false);
        List<SubchunkExtractor.StaticModelQuad> bushQuads =
                List.of(
                        // 4 foliage cross quads (non-emissive)
                        new SubchunkExtractor.StaticModelQuad(
                                4.05f,
                                2f,
                                4.05f,
                                4.95f,
                                2f,
                                4.95f,
                                4.05f,
                                3f,
                                4.05f,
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
                        new SubchunkExtractor.StaticModelQuad(
                                4.95f,
                                2f,
                                4.95f,
                                4.05f,
                                2f,
                                4.05f,
                                4.95f,
                                3f,
                                4.95f,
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
                        new SubchunkExtractor.StaticModelQuad(
                                4.95f,
                                2f,
                                4.05f,
                                4.05f,
                                2f,
                                4.95f,
                                4.95f,
                                3f,
                                4.05f,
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
                        new SubchunkExtractor.StaticModelQuad(
                                4.05f,
                                2f,
                                4.95f,
                                4.95f,
                                2f,
                                4.05f,
                                4.05f,
                                3f,
                                4.95f,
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
                        // 4 coplanar animated emissive firefly overlay quads (quadEmission=15 ->
                        // emissive=true)
                        new SubchunkExtractor.StaticModelQuad(
                                4.05f,
                                2f,
                                4.05f,
                                4.95f,
                                2f,
                                4.95f,
                                4.05f,
                                3f,
                                4.05f,
                                GeneralQuadLayout.LAYER_CUTOUT,
                                true,
                                null,
                                0xFFFFFFFF,
                                0,
                                0f,
                                0f,
                                1f,
                                0f,
                                0f,
                                1f,
                                0xFFFFFFFF,
                                0xFFFFFFFF),
                        new SubchunkExtractor.StaticModelQuad(
                                4.95f,
                                2f,
                                4.95f,
                                4.05f,
                                2f,
                                4.05f,
                                4.95f,
                                3f,
                                4.95f,
                                GeneralQuadLayout.LAYER_CUTOUT,
                                true,
                                null,
                                0xFFFFFFFF,
                                0,
                                0f,
                                0f,
                                1f,
                                0f,
                                0f,
                                1f,
                                0xFFFFFFFF,
                                0xFFFFFFFF),
                        new SubchunkExtractor.StaticModelQuad(
                                4.95f,
                                2f,
                                4.05f,
                                4.05f,
                                2f,
                                4.95f,
                                4.95f,
                                3f,
                                4.05f,
                                GeneralQuadLayout.LAYER_CUTOUT,
                                true,
                                null,
                                0xFFFFFFFF,
                                0,
                                0f,
                                0f,
                                1f,
                                0f,
                                0f,
                                1f,
                                0xFFFFFFFF,
                                0xFFFFFFFF),
                        new SubchunkExtractor.StaticModelQuad(
                                4.05f,
                                2f,
                                4.95f,
                                4.95f,
                                2f,
                                4.05f,
                                4.05f,
                                3f,
                                4.95f,
                                GeneralQuadLayout.LAYER_CUTOUT,
                                true,
                                null,
                                0xFFFFFFFF,
                                0,
                                0f,
                                0f,
                                1f,
                                0f,
                                0f,
                                1f,
                                0xFFFFFFFF,
                                0xFFFFFFFF));

        DynamicModelTopologyCache topoCache = new DynamicModelTopologyCache();
        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        return (x == 4 && y == 2 && z == 4)
                                ? fireflyBc
                                : SubchunkExtractor.BlockClassification.AIR;
                    }

                    @Override
                    public int samplePackedLight(int x, int y, int z) {
                        return 0xF2;
                    }

                    @Override
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(0, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        return (x == 4 && y == 2 && z == 4) ? bushQuads : List.of();
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }

                    @Override
                    public int stateLightEmission(int x, int y, int z) {
                        return (x == 4 && y == 2 && z == 4) ? 2 : 0;
                    }

                    @Override
                    public DynamicModelTopologyCache dynamicTopologyCache() {
                        return topoCache;
                    }

                    @Override
                    public String blockId(int x, int y, int z) {
                        return (x == 4 && y == 2 && z == 4)
                                ? "minecraft:firefly_bush"
                                : "minecraft:air";
                    }
                };

        SubchunkExtractor.ExtractedSection extracted =
                SubchunkExtractor.extract(source, new int[256]);
        assertEquals(8, extracted.stream1().size());
        int primaryCount = 0;
        int secondaryCount = 0;
        int primaryKey = BskSurvivalCodec.KEY_PROMINENT_BRIDGE;
        int secondaryKey =
                BskSurvivalCodec.encodeMeters(Stream1LodConfig.DEFAULTS.crossSecondaryMeters());
        for (int i = 0; i < extracted.stream1().size(); i++) {
            GeneralQuadLayout.GeneralQuad q = extracted.stream1().quad(i);
            assertEquals(
                    GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                    GeneralQuadLayout.alphaCutoffMode(q.packedMeta()),
                    "firefly_bush quads must use ALPHA_CUTOFF_0_5 so animated mipmaps do not turn opaque");
            assertFalse(
                    GeneralQuadLayout.isEmissiveProtect(q.packedMeta()),
                    "firefly_bush must not set emissiveProtect");
            int key = BskSurvivalCodec.unpackKey(q);
            assertTrue(
                    key < BskSurvivalCodec.KEY_ALWAYS_KEEP,
                    "firefly_bush must receive finite grass CROSS survival keys, got " + key);
            if (key == primaryKey) {
                primaryCount++;
            } else if (key == secondaryKey) {
                secondaryCount++;
            }
        }
        assertEquals(
                4, primaryCount, "Plane 0 (2 foliage + 2 firefly) must share primary CROSS key");
        assertEquals(
                4,
                secondaryCount,
                "Plane 1 (2 foliage + 2 firefly) must share secondary CROSS key");
    }

    private static SubchunkExtractor.StaticModelQuad unitFaceQuad(
            int bx, int by, int bz, QuadDirection posFace, QuadDirection normalDir) {
        return switch (posFace) {
            case EAST ->
                    new SubchunkExtractor.StaticModelQuad(
                            bx + 1f,
                            by,
                            bz,
                            bx + 1f,
                            by,
                            bz + 1f,
                            bx + 1f,
                            by + 1f,
                            bz,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            false,
                            normalDir,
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
            case WEST ->
                    new SubchunkExtractor.StaticModelQuad(
                            bx,
                            by,
                            bz,
                            bx,
                            by + 1f,
                            bz,
                            bx,
                            by,
                            bz + 1f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            false,
                            normalDir,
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
            case UP ->
                    new SubchunkExtractor.StaticModelQuad(
                            bx,
                            by + 1f,
                            bz,
                            bx,
                            by + 1f,
                            bz + 1f,
                            bx + 1f,
                            by + 1f,
                            bz,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            false,
                            normalDir,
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
            case DOWN ->
                    new SubchunkExtractor.StaticModelQuad(
                            bx,
                            by,
                            bz,
                            bx + 1f,
                            by,
                            bz,
                            bx,
                            by,
                            bz + 1f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            false,
                            normalDir,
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
            case SOUTH ->
                    new SubchunkExtractor.StaticModelQuad(
                            bx,
                            by,
                            bz + 1f,
                            bx + 1f,
                            by,
                            bz + 1f,
                            bx,
                            by + 1f,
                            bz + 1f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            false,
                            normalDir,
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
            case NORTH ->
                    new SubchunkExtractor.StaticModelQuad(
                            bx,
                            by,
                            bz,
                            bx,
                            by + 1f,
                            bz,
                            bx + 1f,
                            by,
                            bz,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            false,
                            normalDir,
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
        };
    }
}
