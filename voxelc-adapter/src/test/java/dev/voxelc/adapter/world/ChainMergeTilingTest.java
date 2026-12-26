package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.BskSurvivalCodec;
import dev.voxelc.lod.ModelPrototype;
import dev.voxelc.lod.Stream1LodConfig;
import dev.voxelc.lod.Stream1QuadEncoder;
import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.lod.Stream1SoaBuilder;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.Oct16NormalCodec;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.testutil.AllocationAssertions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Phase 4c ({@code [DEC-20261212-01]}) L0/L2 tests for CPU static {@code L >= 2} 1D-chain
 * merge-tiling in {@link Stream1AxialGreedyMerger} and {@link SubchunkStream1Baker}: axial/45°
 * vertical chains, straight horizontal rails/redstone, whole-strand silhouette preservation,
 * non-coplanar/tip/translucent safety guards, and {@code 0 B} steady-state {@link
 * Stream1SoaBuilder} allocation.
 */
final class ChainMergeTilingTest {

    private static final int TIER_A_CUTOUT_MAT_ID = 42;

    @Test
    void
            axialVerticalVines45DegSugarcaneCoplanarBambooAndStraightRailsMergeIntoSmoothLightGridTileSpans() {
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>();

        // 1) 10-block hanging wall vine at x = 0.0625 (baked unshaded 0xFFFFFFFF, varying light per
        // y -> 1 quad 1x10)
        for (int y = 2; y < 12; y++) {
            int variedLight =
                    GeneralQuadLayout.packBakedVertexLight(
                            y & 15, 15, y & 15, 15, y & 15, 15, y & 15, 15);
            quads.add(
                    Stream1QuadEncoder.encodeSingleQuad(
                            0.0625f,
                            y,
                            4f,
                            0.0625f,
                            y,
                            5f,
                            0.0625f,
                            y + 1f,
                            4f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                            false,
                            QuadDirection.EAST,
                            0xFF55AA33,
                            7,
                            0f,
                            0f,
                            1f,
                            0f,
                            0f,
                            1f,
                            0xFFFFFFFF,
                            variedLight,
                            TIER_A_CUTOUT_MAT_ID,
                            false,
                            false,
                            false));
        }

        // 2) 8-block 45-degree diagonal sugarcane (2 planes, dirHint=6 OCT16 -> 16 quads merge to 2
        // quads 1x8)
        int expectedOct16A = Oct16NormalCodec.encodeOct16FromEdges(0.70f, 0f, 0.70f, 0f, 1f, 0f);
        for (int y = 1; y < 9; y++) {
            quads.add(
                    Stream1QuadEncoder.encodeSingleQuad(
                            6.15f,
                            y,
                            6.15f,
                            6.85f,
                            y,
                            6.85f,
                            6.15f,
                            y + 1f,
                            6.15f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                            false,
                            null,
                            0xFFFFFFFF,
                            9,
                            0.1f,
                            0.2f,
                            0.0625f,
                            0f,
                            0f,
                            0.0625f,
                            0xFFFFFFFF,
                            0xF0F0F0F0,
                            TIER_A_CUTOUT_MAT_ID,
                            false,
                            false,
                            false));
            quads.add(
                    Stream1QuadEncoder.encodeSingleQuad(
                            6.85f,
                            y,
                            6.15f,
                            6.15f,
                            y,
                            6.85f,
                            6.85f,
                            y + 1f,
                            6.15f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                            false,
                            null,
                            0xFFFFFFFF,
                            9,
                            0.1f,
                            0.2f,
                            0.0625f,
                            0f,
                            0f,
                            0.0625f,
                            0xFFFFFFFF,
                            0xF0F0F0F0,
                            TIER_A_CUTOUT_MAT_ID,
                            false,
                            false,
                            false));
        }

        // 3) 6-block coplanar bamboo stalk (2/16m wide, directional shaded 0xCCCCCCCC -> 1 quad
        // 1x6, disableDirShade=false)
        for (int y = 0; y < 6; y++) {
            quads.add(
                    Stream1QuadEncoder.encodeSingleQuad(
                            10.25f,
                            y,
                            10.375f,
                            10.375f,
                            y,
                            10.375f,
                            10.25f,
                            y + 1f,
                            10.375f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                            false,
                            QuadDirection.SOUTH,
                            0xFFFFFFFF,
                            11,
                            0.25f,
                            0.25f,
                            0.015625f,
                            0f,
                            0f,
                            0.0625f,
                            0xCCCCCCCC,
                            0xE0E0E0E0,
                            TIER_A_CUTOUT_MAT_ID,
                            false,
                            false,
                            false));
        }

        // 4) Straight horizontal Z-rails (8 blocks -> 1 quad) and X-redstone (5 blocks -> 1 quad)
        for (int z = 2; z < 10; z++) {
            quads.add(
                    Stream1QuadEncoder.encodeSingleQuad(
                            12f,
                            4.0625f,
                            z,
                            13f,
                            4.0625f,
                            z,
                            12f,
                            4.0625f,
                            z + 1f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                            false,
                            QuadDirection.UP,
                            0xFFFFFFFF,
                            12,
                            0.5f,
                            0.5f,
                            0.0625f,
                            0f,
                            0f,
                            0.0625f,
                            0xFFFFFFFF,
                            0xF0F0F0F0,
                            TIER_A_CUTOUT_MAT_ID,
                            false,
                            false,
                            false));
        }
        for (int x = 1; x < 6; x++) {
            quads.add(
                    Stream1QuadEncoder.encodeSingleQuad(
                            x,
                            4.015625f,
                            14f,
                            x + 1f,
                            4.015625f,
                            14f,
                            x,
                            4.015625f,
                            15f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                            false,
                            QuadDirection.UP,
                            0xFF2020FF,
                            13,
                            0.6f,
                            0.6f,
                            0.0625f,
                            0f,
                            0f,
                            0.0625f,
                            0xFFFFFFFF,
                            0xF0F0F0F0,
                            TIER_A_CUTOUT_MAT_ID,
                            false,
                            false,
                            false));
        }

        assertEquals(10 + 16 + 6 + 8 + 5, quads.size());
        Stream1QuadList merged = Stream1AxialGreedyMerger.merge(Stream1QuadList.of(quads));
        // MAX_CHAIN_SPAN=4 bounds oblique screen AABB & Hi-Z granularity:
        // 10 vine -> 3 (4+4+2), 16 sugarcane -> 4 (4+4 x 2 planes), 6 bamboo -> 2 (4+2),
        // 8 Z-rail -> 2 (4+4), 5 X-redstone -> 2 (4 merged + 1 untouched tail) = 13 quads!
        assertEquals(
                13,
                merged.size(),
                "Expected 45 chain quads to merge into 13 span-capped (<=4) quads");

        for (GeneralQuadLayout.GeneralQuad q : merged.quads()) {
            if (!GeneralQuadLayout.hasBakedVertexLight(q.packedMeta())) {
                int span = Math.max(q.bakedShadeOrAux() & 0xFF, (q.bakedShadeOrAux() >>> 8) & 0xFF);
                assertTrue(
                        span >= 2 && span <= Stream1AxialGreedyMerger.MAX_CHAIN_SPAN,
                        "Merged 1D chain span must stay within [2.."
                                + Stream1AxialGreedyMerger.MAX_CHAIN_SPAN
                                + "], got "
                                + span);
            }
        }

        GeneralQuadLayout.GeneralQuad vine = findByOriginX(merged.quads(), 0.0625f);
        assertFalse(
                GeneralQuadLayout.hasBakedVertexLight(vine.packedMeta()),
                "Merged chain must clear packedMeta[11]");
        assertTrue(
                GeneralQuadLayout.useSmoothLightGrid(vine.packedMeta()),
                "Merged chain must set packedMeta[6] smooth LightGrid");
        assertTrue(
                GeneralQuadLayout.disableDirShade(vine.packedMeta()),
                "Unshaded vine must preserve disableDirShade");
        assertEquals(
                TIER_A_CUTOUT_MAT_ID,
                GeneralQuadLayout.materialIdOrTexSlot(vine.packedMeta()),
                "MaterialId must stay intact for Tier-A getMaterialMacroMaskId(mat)");
        assertEquals(0, vine.auxFlags());
        assertEquals(
                4, Math.max(vine.bakedShadeOrAux() & 0xFF, (vine.bakedShadeOrAux() >>> 8) & 0xFF));
        assertEquals(
                1, Math.min(vine.bakedShadeOrAux() & 0xFF, (vine.bakedShadeOrAux() >>> 8) & 0xFF));

        GeneralQuadLayout.GeneralQuad sugarA = findByOriginX(merged.quads(), 6.15f);
        assertEquals(
                GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                GeneralQuadLayout.normalDirHint(sugarA.packedMeta()),
                "45-degree diagonal chain must preserve dirHint == 6 (OCT16)");
        assertEquals(
                expectedOct16A,
                (sugarA.packedLight() >>> 16) & 0xFFFF,
                "45-degree diagonal chain must preserve exact oct16 normal in packedLight[31:16]");
        assertFalse(GeneralQuadLayout.hasBakedVertexLight(sugarA.packedMeta()));
        assertTrue(GeneralQuadLayout.useSmoothLightGrid(sugarA.packedMeta()));
        assertEquals((1) | (4 << 8), sugarA.bakedShadeOrAux());
        assertEquals(4.0f, sugarA.edgeVY(), 1e-4f);

        GeneralQuadLayout.GeneralQuad bamboo = findByOriginX(merged.quads(), 10.25f);
        assertFalse(
                GeneralQuadLayout.disableDirShade(bamboo.packedMeta()),
                "Directionally shaded bamboo stalk must keep directional shading enabled");
        assertEquals(
                4,
                Math.max(bamboo.bakedShadeOrAux() & 0xFF, (bamboo.bakedShadeOrAux() >>> 8) & 0xFF));

        GeneralQuadLayout.GeneralQuad railZ = findByOriginX(merged.quads(), 12.0f);
        assertEquals(
                4,
                Math.max(railZ.bakedShadeOrAux() & 0xFF, (railZ.bakedShadeOrAux() >>> 8) & 0xFF));
        GeneralQuadLayout.GeneralQuad redstoneX = findByOriginX(merged.quads(), 1.0f);
        assertEquals(
                4,
                Math.max(
                        redstoneX.bakedShadeOrAux() & 0xFF,
                        (redstoneX.bakedShadeOrAux() >>> 8) & 0xFF));
    }

    @Test
    void
            subchunkExtractorPreservesFullHangingSilhouetteWithZeroCellByCellShorteningAndOptionalWholeStrandFade() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);

        // Default Phase 4c mode (MAX_CHAIN_SPAN=4): 12-block weeping_vines_plant column merges into
        // 6 diagonal 1x4 quads at KEY_ALWAYS_KEEP
        SubchunkExtractor.ExtractedSection full =
                SubchunkExtractor.extract(vineColumnSource(12, Stream1LodConfig.DEFAULTS), palette);
        assertEquals(
                6,
                full.stream1Quads().size(),
                "12-block 2-plane weeping_vines_plant column must merge from 24 quads -> 6 tiled 1x4 quads (MAX_CHAIN_SPAN=4)");
        for (GeneralQuadLayout.GeneralQuad q : full.stream1Quads()) {
            assertEquals(
                    BskSurvivalCodec.KEY_ALWAYS_KEEP,
                    BskSurvivalCodec.unpackKey(q),
                    "Phase 4c default must preserve 100% full silhouette (0 cell-by-cell shortening) up to 1.0*R_live");
            assertEquals(4.0f, Math.abs(q.edgeVY()), 1e-4f);
            assertEquals(1 | (4 << 8), q.bakedShadeOrAux());
            assertTrue(GeneralQuadLayout.useSmoothLightGrid(q.packedMeta()));
            assertFalse(GeneralQuadLayout.hasBakedVertexLight(q.packedMeta()));
        }

        // Optional V2_WHOLE_STRAND config: still merges 24 -> 6 quads with uniform finite
        // whole-strand dSurv & shared XZ center!
        Stream1LodConfig wholeStrandCfg =
                Stream1LodConfig.builder()
                        .vineRetractionMode(Stream1LodConfig.VineRetractionMode.V2_WHOLE_STRAND)
                        .vineChainMeters(88.0f)
                        .build();
        SubchunkExtractor.ExtractedSection sparse =
                SubchunkExtractor.extract(vineColumnSource(12, wholeStrandCfg), palette);
        assertEquals(
                6,
                sparse.stream1Quads().size(),
                "V2_WHOLE_STRAND dense inner strand must merge cleanly into 6 tiled 1x4 quads");
        int expectedKey = BskSurvivalCodec.encodeMeters(88.0f);
        for (GeneralQuadLayout.GeneralQuad q : sparse.stream1Quads()) {
            assertEquals(expectedKey, BskSurvivalCodec.unpackKey(q));
            assertEquals(
                    4.5f,
                    q.originX() + 0.5f * (q.edgeUX() + q.edgeVX()),
                    1e-3f,
                    "All vertical segments must share identical column center X for synchronized XZ hash fade");
            assertEquals(
                    4.5f,
                    q.originZ() + 0.5f * (q.edgeUZ() + q.edgeVZ()),
                    1e-3f,
                    "All vertical segments must share identical column center Z for synchronized XZ hash fade");
        }
    }

    @Test
    void randomOffsetPlantsDistinctTipsTranslucentQuadsAndNonUniformAoNeverMisMerge() {
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>();

        // 1) Random-XZ-offset bamboo (different ox per y) -> 4 quads stay 4
        for (int y = 0; y < 4; y++) {
            float jitterX = 2.0f + y * 0.0625f;
            quads.add(
                    Stream1QuadEncoder.encodeSingleQuad(
                            jitterX,
                            y,
                            2f,
                            jitterX + 0.125f,
                            y,
                            2f,
                            jitterX,
                            y + 1f,
                            2f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                            false,
                            QuadDirection.SOUTH,
                            0xFFFFFFFF,
                            1,
                            0f,
                            0f,
                            0.0625f,
                            0f,
                            0f,
                            0.0625f,
                            0xFFFFFFFF,
                            0xF0F0F0F0,
                            1,
                            false,
                            false,
                            false));
        }

        // 2) weeping_vines_plant body (y=2..8, uvV=0.25) + weeping_vines tip (y=1, uvV=0.50) ->
        // 7->1 body + 1 tip = 2
        for (int y = 2; y <= 8; y++) {
            quads.add(
                    Stream1QuadEncoder.encodeSingleQuad(
                            5.15f,
                            y,
                            5.15f,
                            5.85f,
                            y,
                            5.85f,
                            5.15f,
                            y + 1f,
                            5.15f,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                            false,
                            null,
                            0xFFFFFFFF,
                            2,
                            0.1f,
                            0.25f,
                            0.0625f,
                            0f,
                            0f,
                            0.0625f,
                            0xFFFFFFFF,
                            0xF0F0F0F0,
                            2,
                            false,
                            false,
                            false));
        }
        quads.add(
                Stream1QuadEncoder.encodeSingleQuad(
                        5.15f,
                        1f,
                        5.15f,
                        5.85f,
                        1f,
                        5.85f,
                        5.15f,
                        2f,
                        5.15f,
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false,
                        null,
                        0xFFFFFFFF,
                        3,
                        0.1f,
                        0.50f,
                        0.0625f,
                        0f,
                        0f,
                        0.0625f,
                        0xFFFFFFFF,
                        0xF0F0F0F0,
                        3,
                        false,
                        false,
                        false));

        // 3) Baked LAYER_TRANSLUCENT glass wall (3 stacked blocks) -> NEVER converted to smooth
        // LightGrid (0 water collision)
        for (int y = 0; y < 3; y++) {
            quads.add(
                    Stream1QuadEncoder.encodeSingleQuad(
                            9f,
                            y,
                            9f,
                            10f,
                            y,
                            9f,
                            9f,
                            y + 1f,
                            9f,
                            GeneralQuadLayout.LAYER_TRANSLUCENT,
                            GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                            false,
                            QuadDirection.SOUTH,
                            0x80FFFFFF,
                            0,
                            0f,
                            0f,
                            1f,
                            0f,
                            0f,
                            1f,
                            0xFFFFFFFF,
                            0xF0F0F0F0,
                            0,
                            false,
                            false,
                            false));
        }

        // 4) Non-uniform corner AO (2 stacked blocks) -> NEVER stripped of baked AO
        for (int y = 0; y < 2; y++) {
            quads.add(
                    Stream1QuadEncoder.encodeSingleQuad(
                            13f,
                            y,
                            3f,
                            14f,
                            y,
                            3f,
                            13f,
                            y + 1f,
                            3f,
                            GeneralQuadLayout.LAYER_OPAQUE,
                            GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                            false,
                            QuadDirection.SOUTH,
                            0xFFFFFFFF,
                            0,
                            0f,
                            0f,
                            1f,
                            0f,
                            0f,
                            1f,
                            0xFFCC9999,
                            0xF0F0F0F0,
                            0,
                            false,
                            false,
                            false));
        }

        Stream1QuadList merged = Stream1AxialGreedyMerger.merge(Stream1QuadList.of(quads));
        // 4 jittered + (2 merged body segments [4+3] + 1 tip) + 3 translucent + 2 AO = 12 quads
        assertEquals(12, merged.size());
        long translucentSmoothCount =
                merged.quads().stream()
                        .filter(q ->
                                GeneralQuadLayout.renderLayer(q.packedMeta())
                                                == GeneralQuadLayout.LAYER_TRANSLUCENT
                                        && GeneralQuadLayout.useSmoothLightGrid(q.packedMeta())
                                        && !GeneralQuadLayout.hasBakedVertexLight(q.packedMeta()))
                        .count();
        assertEquals(
                0L,
                translucentSmoothCount,
                "Baked translucent quads must never enter smooth LightGrid water path");
    }

    @Test
    @Tag("integration")
    void mergeSoa1DChainMergeTilingAllocatesZeroBytesInSteadyState() {
        Stream1SoaBuilder template = new Stream1SoaBuilder(128);
        for (int col = 0; col < 8; col++) {
            for (int y = 0; y < 12; y++) {
                GeneralQuadLayout.GeneralQuad q =
                        Stream1QuadEncoder.encodeSingleQuad(
                                col + 0.15f,
                                y,
                                4.15f,
                                col + 0.85f,
                                y,
                                4.85f,
                                col + 0.15f,
                                y + 1f,
                                4.15f,
                                GeneralQuadLayout.LAYER_CUTOUT,
                                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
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
                                0xF0F0F0F0,
                                5,
                                false,
                                false,
                                false);
                template.addQuad(
                        q.originX(),
                        q.originY(),
                        q.originZ(),
                        q.packedMeta(),
                        q.edgeUX(),
                        q.edgeUY(),
                        q.edgeUZ(),
                        q.packedColor(),
                        q.edgeVX(),
                        q.edgeVY(),
                        q.edgeVZ(),
                        q.packedLight(),
                        q.uvOriginU(),
                        q.uvOriginV(),
                        q.uvAxisUU(),
                        q.uvAxisUV(),
                        q.uvAxisVU(),
                        q.uvAxisVV(),
                        q.bakedShadeOrAux(),
                        q.auxFlags());
            }
        }
        Stream1SoaBuilder work = new Stream1SoaBuilder(128);
        work.replaceFrom(template);
        Stream1AxialGreedyMerger.mergeSoa(work);
        assertEquals(
                24,
                work.size(),
                "8 columns x 12 height with MAX_CHAIN_SPAN=4 must merge 96 -> 24 quads");

        AllocationAssertions.assertZeroAllocations(
                2_000,
                2_000,
                () -> {
                    work.replaceFrom(template);
                    Stream1AxialGreedyMerger.mergeSoa(work);
                },
                "Stream1AxialGreedyMerger.mergeSoa1DChains");
    }

    private static GeneralQuadLayout.GeneralQuad findByOriginX(
            List<GeneralQuadLayout.GeneralQuad> quads, float expectedX) {
        return quads.stream()
                .filter(q -> Math.abs(q.originX() - expectedX) < 1e-3f)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No quad found with originX=" + expectedX));
    }

    private static SubchunkExtractor.SubchunkSource vineColumnSource(
            int height, Stream1LodConfig cfg) {
        SubchunkExtractor.BlockClassification plant =
                SubchunkExtractor.BlockClassification.staticModel(1.0f, false, false);
        return new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                return (x == 4 && z == 4 && y >= 2 && y < 2 + height)
                        ? plant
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
                if (x == 4 && z == 4 && y >= 2 && y < 2 + height) {
                    return List.of(
                            new SubchunkExtractor.StaticModelQuad(
                                    x + 0.15f,
                                    y,
                                    z + 0.15f,
                                    x + 0.85f,
                                    y,
                                    z + 0.85f,
                                    x + 0.15f,
                                    y + 1f,
                                    z + 0.15f,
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
                                    x + 0.85f,
                                    y,
                                    z + 0.15f,
                                    x + 0.15f,
                                    y,
                                    z + 0.85f,
                                    x + 0.85f,
                                    y + 1f,
                                    z + 0.15f,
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
                return (x == 4 && z == 4 && y >= 2 && y < 2 + height)
                        ? ModelPrototype.CROSS
                        : ModelPrototype.UNKNOWN;
            }

            @Override
            public Stream1LodConfig stream1LodConfig() {
                return cfg;
            }
        };
    }
}
