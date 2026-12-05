package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link QuadLodBaker}: CPU topology pre-baking into {@code packedMeta[31:16]},
 * thin-sheet front/back {@code planeRank} pairing, single-sided {@code facingGroup} assignment,
 * strict {@code canStretch} gating for full-cell same-{@code BlockState} chains vs half-block redstone,
 * blacklist geometry-analysis short-circuit, and dynamic survival sorting.
 */
final class QuadLodBakerTest {

    @Test
    void pairsFrontAndBackThinSheetsUnderIdenticalPlaneRankAndPreservesFireFacingGroup() {
        List<LodRuleSpec> rules = List.of(
                new LodRuleSpec(
                        "cross_plant", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.CROSS)),
                        LodProfileLayout.ACTION_PLANE_COLLAPSE | LodProfileLayout.ACTION_FAR_CULL,
                        52, 0, 0, 119, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_CROSS, false, Set.of()),
                new LodRuleSpec(
                        "fire_multiplane", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.FIRE_MULTIPLANE)),
                        LodProfileLayout.ACTION_PLANE_COLLAPSE,
                        36, 68, 0, 0, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_MULTIPLANE, false, Set.of())
        );
        CompiledLodTable table = LodRuleCompiler.compile(LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), rules);

        // Two double-sided diagonal sheets modeled as front + back quad pairs (Diagonal A and Diagonal B)
        List<QuadLodBaker.InputQuad> crossQuads = List.of(
                quad(4.15f, 5.0f, 6.15f, 4.85f, 5.0f, 6.85f, 4.15f, 6.0f, 6.15f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, null),
                // Opposite winding back-face of Diagonal A
                quad(4.85f, 5.0f, 6.85f, 4.15f, 5.0f, 6.15f, 4.85f, 6.0f, 6.85f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, null),
                // Diagonal B front + back
                quad(4.15f, 5.0f, 6.85f, 4.85f, 5.0f, 6.15f, 4.15f, 6.0f, 6.85f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, null),
                quad(4.85f, 5.0f, 6.15f, 4.15f, 5.0f, 6.85f, 4.85f, 6.0f, 6.15f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, null)
        );
        List<QuadLodBaker.BakedQuadEntry> bakedCross = QuadLodBaker.bakeCellQuadsWithSidecars(
                table,
                new CompiledLodTable.MatchInput(
                        "minecraft:short_grass", Set.of(), ModelPrototype.CROSS, "CUTOUT", false, false, 0),
                4, 5, 6, 0, false, crossQuads);

        assertEquals(4, bakedCross.size());
        int diagARankFront = StaticGeneralLodSidecarLayout.planeRank(bakedCross.get(0).sidecar().lodMeta());
        int diagARankBack = StaticGeneralLodSidecarLayout.planeRank(bakedCross.get(1).sidecar().lodMeta());
        int diagBRankFront = StaticGeneralLodSidecarLayout.planeRank(bakedCross.get(2).sidecar().lodMeta());
        int diagBRankBack = StaticGeneralLodSidecarLayout.planeRank(bakedCross.get(3).sidecar().lodMeta());
        assertEquals(diagARankFront, diagARankBack, "Front & back of diagonal sheet A must share planeRank");
        assertEquals(diagBRankFront, diagBRankBack, "Front & back of diagonal sheet B must share planeRank");
        assertEquals(1, diagARankFront ^ diagBRankFront, "Two crossing planes must occupy distinct ranks 0 and 1");
        assertEquals(StaticGeneralLodSidecarLayout.coherentHash(bakedCross.get(0).sidecar().lodMeta()),
                StaticGeneralLodSidecarLayout.coherentHash(bakedCross.get(1).sidecar().lodMeta()));

        // Single-sided fire quads facing +X (EAST) and -X (WEST) must record distinct cardinal facingGroup!
        List<QuadLodBaker.InputQuad> fireQuads = List.of(
                quad(4.95f, 5.0f, 6.0f, 4.95f, 5.0f, 7.0f, 4.95f, 6.0f, 6.0f,
                        GeneralQuadLayout.LAYER_CUTOUT, true, QuadDirection.EAST),
                quad(4.05f, 5.0f, 7.0f, 4.05f, 5.0f, 6.0f, 4.05f, 6.0f, 7.0f,
                        GeneralQuadLayout.LAYER_CUTOUT, true, QuadDirection.WEST)
        );
        List<QuadLodBaker.BakedQuadEntry> bakedFire = QuadLodBaker.bakeCellQuadsWithSidecars(
                table,
                new CompiledLodTable.MatchInput(
                        "minecraft:fire", Set.of(), ModelPrototype.FIRE_MULTIPLANE, "CUTOUT", true, false, 0),
                4, 5, 6, 0, false, fireQuads);

        assertEquals(QuadDirection.EAST.dir(),
                StaticGeneralLodSidecarLayout.facingGroup(bakedFire.get(0).sidecar().lodMeta()));
        assertEquals(QuadDirection.WEST.dir(),
                StaticGeneralLodSidecarLayout.facingGroup(bakedFire.get(1).sidecar().lodMeta()));
        assertEquals(0, StaticGeneralLodSidecarLayout.planeRank(bakedFire.get(0).sidecar().lodMeta()),
                "Primary fire card faces must retain planeRank 0");
    }

    @Test
    void assignsDistinctFourPlaneRanksForCropGridAndPreservesAdjacentVerticalVineChains() {
        List<LodRuleSpec> rules = List.of(
                new LodRuleSpec(
                        "crop_grid", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.CROP_GRID)),
                        LodProfileLayout.ACTION_PLANE_COLLAPSE | LodProfileLayout.ACTION_FAR_CULL,
                        28, 52, 0, 88, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_CROP_GRID, false, Set.of()),
                new LodRuleSpec(
                        "chain_1d", true,
                        new LodRuleSpec.MatchCriteria(
                                Set.of(), Set.of(), Set.of(ModelPrototype.FLAT_SHEET),
                                Set.of("CUTOUT"), false, true, null, null),
                        LodProfileLayout.ACTION_CHAIN_STRETCH,
                        0, 0, 0, 0, 0, 0, 0, 64, 112, 220,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of())
        );
        CompiledLodTable table = LodRuleCompiler.compile(LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), rules);

        // 4 crop planes (each front+back paired) at x=0.25, x=0.75, z=0.25, z=0.75
        List<QuadLodBaker.InputQuad> cropQuads = List.of(
                quad(4.25f, 5f, 6f, 4.25f, 5f, 7f, 4.25f, 6f, 6f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.EAST),
                quad(4.25f, 5f, 7f, 4.25f, 5f, 6f, 4.25f, 6f, 7f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.WEST),
                quad(4.75f, 5f, 6f, 4.75f, 5f, 7f, 4.75f, 6f, 6f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.EAST),
                quad(4.75f, 5f, 7f, 4.75f, 5f, 6f, 4.75f, 6f, 7f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.WEST),
                quad(4f, 5f, 6.25f, 5f, 5f, 6.25f, 4f, 6f, 6.25f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.SOUTH),
                quad(5f, 5f, 6.25f, 4f, 5f, 6.25f, 5f, 6f, 6.25f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.NORTH),
                quad(4f, 5f, 6.75f, 5f, 5f, 6.75f, 4f, 6f, 6.75f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.SOUTH),
                quad(5f, 5f, 6.75f, 4f, 5f, 6.75f, 5f, 6f, 6.75f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.NORTH)
        );
        List<QuadLodBaker.BakedQuadEntry> bakedCrop = QuadLodBaker.bakeCellQuadsWithSidecars(
                table,
                new CompiledLodTable.MatchInput(
                        "minecraft:wheat", Set.of(), ModelPrototype.CROP_GRID, "CUTOUT", false, false, 0),
                4, 5, 6, 0, false, cropQuads);
        assertEquals(0, StaticGeneralLodSidecarLayout.planeRank(bakedCrop.get(0).sidecar().lodMeta()));
        assertEquals(0, StaticGeneralLodSidecarLayout.planeRank(bakedCrop.get(1).sidecar().lodMeta()));
        assertEquals(2, StaticGeneralLodSidecarLayout.planeRank(bakedCrop.get(2).sidecar().lodMeta()));
        assertEquals(2, StaticGeneralLodSidecarLayout.planeRank(bakedCrop.get(3).sidecar().lodMeta()));
        assertEquals(1, StaticGeneralLodSidecarLayout.planeRank(bakedCrop.get(4).sidecar().lodMeta()));
        assertEquals(1, StaticGeneralLodSidecarLayout.planeRank(bakedCrop.get(5).sidecar().lodMeta()));
        assertEquals(3, StaticGeneralLodSidecarLayout.planeRank(bakedCrop.get(6).sidecar().lodMeta()));
        assertEquals(3, StaticGeneralLodSidecarLayout.planeRank(bakedCrop.get(7).sidecar().lodMeta()));

        // Two adjacent vertical hanging vine columns (x=2 and x=3, y=8 and y=7) must preserve CHAIN_AXIS_Y!
        List<GeneralQuadLayout.GeneralQuad> vines = new ArrayList<>();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> vineSidecars = new ArrayList<>();
        CompiledLodTable.MatchInput vineMatch = new CompiledLodTable.MatchInput(
                "minecraft:vine", Set.of(), ModelPrototype.FLAT_SHEET, "CUTOUT", false, true, 0);
        for (int vx = 2; vx <= 3; vx++) {
            for (int r = 0; r <= 1; r++) {
                int vy = 8 - r;
                for (QuadLodBaker.BakedQuadEntry e : QuadLodBaker.bakeCellQuadsWithSidecars(
                        table, vineMatch, vx, vy, 5, r, 1 - r, vx, true,
                        List.of(quad(vx, vy, 5.05f, vx + 1f, vy, 5.05f, vx, vy + 1f, 5.05f,
                                GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.SOUTH)))) {
                    vines.add(e.quad());
                    vineSidecars.add(e.sidecar());
                }
            }
        }
        QuadLodBaker.bakeHorizontalChains(vines, vineSidecars, new int[] { 555, 555, 555, 555 }, table);
        for (StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar vsc : vineSidecars) {
            assertTrue(StaticGeneralLodSidecarLayout.canStretch(vsc.lodMeta()));
            assertEquals(GeneralQuadLayout.CHAIN_AXIS_Y, StaticGeneralLodSidecarLayout.chainAxis(vsc.chainMeta()),
                    "Horizontal adjacency must not overwrite vertical Y-axis vine chain metadata");
        }
    }

    @Test
    void setsCanStretchOnlyForFullCellSameBlockStateChainsAndProtectsHalfBlockRedstone() {
        List<LodRuleSpec> rules = List.of(
                new LodRuleSpec(
                        "chain_1d", true,
                        new LodRuleSpec.MatchCriteria(
                                Set.of(), Set.of(), Set.of(ModelPrototype.FLAT_SHEET),
                                Set.of("CUTOUT"), false, true, null, null),
                        LodProfileLayout.ACTION_CHAIN_STRETCH | LodProfileLayout.ACTION_FAR_CULL,
                        0, 0, 0, 202, 0, 0, null, 47, 90, 202,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of()),
                new LodRuleSpec(
                        "single_face", true,
                        new LodRuleSpec.MatchCriteria(
                                Set.of(), Set.of(), Set.of(ModelPrototype.FLAT_SHEET),
                                Set.of("CUTOUT"), false, false, null, null),
                        LodProfileLayout.ACTION_SUBPIXEL_CULL,
                        0, 0, 0, 0, 0, 1, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of())
        );
        CompiledLodTable table = LodRuleCompiler.compile(LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), rules);
        int chainSlot = table.ruleNameToSlot().get("chain_1d");

        List<GeneralQuadLayout.GeneralQuad> stream1 = new ArrayList<>();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars = new ArrayList<>();
        // 3 full-cell straight rail quads along +X with identical BlockState hash (101)
        addCandidate(stream1, sidecars, 2f, 4.0625f, 7f, 1.0f, 1.0f, 0xFFFFFFFF, 0.0f, chainSlot);
        addCandidate(stream1, sidecars, 3f, 4.0625f, 7f, 1.0f, 1.0f, 0xFFFFFFFF, 0.0f, chainSlot);
        addCandidate(stream1, sidecars, 4f, 4.0625f, 7f, 1.0f, 1.0f, 0xFFFFFFFF, 0.0f, chainSlot);
        // 3 half-block redstone stub quads along +X (span 0.50 -> must NEVER set canStretch = 1!)
        addCandidate(stream1, sidecars, 6f, 4.02f, 9f, 0.50f, 1.0f, 0xFF0000FF, 0.25f, chainSlot);
        addCandidate(stream1, sidecars, 7f, 4.02f, 9f, 0.50f, 1.0f, 0xFF0000FF, 0.25f, chainSlot);
        addCandidate(stream1, sidecars, 8f, 4.02f, 9f, 0.50f, 1.0f, 0xFF0000FF, 0.25f, chainSlot);
        int[] stateHashes = new int[] { 101, 101, 101, 202, 202, 202 };

        QuadLodBaker.bakeHorizontalChains(stream1, sidecars, stateHashes, table);

        // Full-cell rail chain gets canStretch = 1 and chain metadata
        for (int i = 0; i < 3; i++) {
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sc = sidecars.get(i);
            assertTrue(StaticGeneralLodSidecarLayout.canStretch(sc.lodMeta()),
                    "Full-cell same-BlockState straight rail must enable canStretch");
            assertEquals(GeneralQuadLayout.CHAIN_AXIS_X, StaticGeneralLodSidecarLayout.chainAxis(sc.chainMeta()));
            assertEquals(i, StaticGeneralLodSidecarLayout.chainRank(sc.chainMeta()));
            assertEquals(2 - i, StaticGeneralLodSidecarLayout.chainRemaining(sc.chainMeta()));
        }

        // Half-block redstone stubs must keep canStretch = false to avoid distortion!
        for (int i = 3; i < 6; i++) {
            assertFalse(StaticGeneralLodSidecarLayout.canStretch(sidecars.get(i).lodMeta()),
                    "Half-block redstone/partial quad must NEVER enable canStretch");
        }
    }

    @Test
    void skipsGeometryAnalysisForDisabledBlacklistAndSortsStream1InSurvivalOrder() {
        List<LodRuleSpec> rules = List.of(
                new LodRuleSpec(
                        "cross_plant", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.CROSS)),
                        LodProfileLayout.ACTION_PLANE_COLLAPSE | LodProfileLayout.ACTION_FAR_CULL,
                        40, 0, 0, 90, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_CROSS, false, Set.of()),
                new LodRuleSpec(
                        "leaves_shell_3", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.CUBE_VOLUMETRIC)),
                        LodProfileLayout.ACTION_SHELL_CULL,
                        24, 0, 0, 0, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of())
        );
        CompiledLodTable table = LodRuleCompiler.compile(
                LodGlobalTuning.DEFAULTS, Set.of("minecraft:spruce_leaves"), Map.of(), rules);

        AtomicBoolean geometryInvoked = new AtomicBoolean(false);
        int resolved = QuadLodBaker.resolveOrShortCircuit(
                table, "minecraft:spruce_leaves", Set.of("#minecraft:leaves"),
                () -> {
                    geometryInvoked.set(true);
                    return new CompiledLodTable.MatchInput(
                            "minecraft:spruce_leaves", Set.of("#minecraft:leaves"),
                            ModelPrototype.CUBE_VOLUMETRIC, "CUTOUT", false, false, 3);
                });
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED, resolved);
        assertFalse(geometryInvoked.get(),
                "Global disabledBlocks blacklist must skip expensive geometry analysis");

        int crossSlot = table.ruleNameToSlot().get("cross_plant");
        int shell3Slot = table.ruleNameToSlot().get("leaves_shell_3");
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars = new ArrayList<>();
        addCandidate(quads, sidecars, 0, 0, 0, 1, 1, 0xFFFFFFFF, 0f, shell3Slot);
        addCandidate(quads, sidecars, 1, 0, 0, 1, 1, 0xFFFFFFFF, 0f, crossSlot);
        addCandidate(quads, sidecars, 2, 0, 0, 1, 1, 0xFFFFFFFF, 0f, 0);
        QuadLodBaker.sortStream1BySurvivalOrder(quads, sidecars, table);
        assertTrue(SectionMetaLayout.computeSortedBounds(quads, sidecars, table::survivalBucket).valid());
    }

    @Test
    void protectsInnerFaceBoxesFromCubeGlassAndSinglePlaneWallFireFromMultiplaneCollapse() {
        // 12-face inner+outer box (spawner) must infer UNKNOWN (never CUBE_GLASS), whereas 6-face glass remains CUBE_GLASS.
        List<QuadLodBaker.InputQuad> spawnerBox = List.of(
                quad(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.NORTH),
                quad(1f, 0f, 0.001f, 0f, 0f, 0.001f, 1f, 1f, 0.001f, GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.SOUTH),
                quad(0f, 0f, 1f, 0f, 1f, 1f, 1f, 0f, 1f, GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.SOUTH),
                quad(0f, 0f, 0.999f, 1f, 0f, 0.999f, 0f, 1f, 0.999f, GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.NORTH),
                quad(0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.WEST),
                quad(0.001f, 0f, 1f, 0.001f, 0f, 0f, 0.001f, 1f, 1f, GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.EAST),
                quad(1f, 0f, 0f, 1f, 1f, 0f, 1f, 0f, 1f, GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.EAST)
        );
        assertEquals(ModelPrototype.UNKNOWN,
                QuadLodBaker.inferBakedFallbackPrototype(spawnerBox, 0, 0, 0, true, false, false));

        List<QuadLodBaker.InputQuad> glassBox = List.of(
                quad(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, GeneralQuadLayout.LAYER_TRANSLUCENT, false, QuadDirection.NORTH),
                quad(0f, 0f, 1f, 0f, 1f, 1f, 1f, 0f, 1f, GeneralQuadLayout.LAYER_TRANSLUCENT, false, QuadDirection.SOUTH),
                quad(0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, GeneralQuadLayout.LAYER_TRANSLUCENT, false, QuadDirection.WEST),
                quad(1f, 0f, 0f, 1f, 1f, 0f, 1f, 0f, 1f, GeneralQuadLayout.LAYER_TRANSLUCENT, false, QuadDirection.EAST),
                quad(0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, GeneralQuadLayout.LAYER_TRANSLUCENT, false, QuadDirection.DOWN),
                quad(0f, 1f, 0f, 0f, 1f, 1f, 1f, 1f, 0f, GeneralQuadLayout.LAYER_TRANSLUCENT, false, QuadDirection.UP)
        );
        assertEquals(ModelPrototype.CUBE_GLASS,
                QuadLodBaker.inferBakedFallbackPrototype(glassBox, 0, 0, 0, true, false, false));

        // Single-plane paired wall fire (2 opposing coplanar quads) gets CUTOUT_LOD_PROTECTED;
        // multi-plane floor fire (4 intersecting planes) keeps emissive_multiplane.
        CompiledLodTable table = LodRuleCompiler.compile(LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), List.of(
                new LodRuleSpec(
                        "emissive_multiplane", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.FIRE_MULTIPLANE)),
                        LodProfileLayout.ACTION_PLANE_COLLAPSE,
                        36, 68, 0, 0, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_MULTIPLANE, false, Set.of())
        ));
        CompiledLodTable.MatchInput fireMatch = new CompiledLodTable.MatchInput(
                "minecraft:fire", Set.of(), ModelPrototype.FIRE_MULTIPLANE, "CUTOUT", true, false, 0);
        List<QuadLodBaker.BakedQuadEntry> singlePlaneWallFire = QuadLodBaker.bakeCellQuadsWithSidecars(
                table, fireMatch, 1, 2, 3, 0, false, List.of(
                        quad(1f, 2f, 3.01f, 2f, 2f, 3.01f, 1f, 3.4f, 3.01f, GeneralQuadLayout.LAYER_CUTOUT, true, null),
                        quad(1f, 2f, 3.01f, 1f, 3.4f, 3.01f, 2f, 2f, 3.01f, GeneralQuadLayout.LAYER_CUTOUT, true, null)
                ));
        for (QuadLodBaker.BakedQuadEntry e : singlePlaneWallFire) {
            assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                    StaticGeneralLodSidecarLayout.lodProfileId(e.sidecar().lodMeta()));
        }

        List<QuadLodBaker.BakedQuadEntry> multiPlaneFloorFire = QuadLodBaker.bakeCellQuadsWithSidecars(
                table, fireMatch, 1, 2, 3, 0, false, List.of(
                        quad(1f, 2f, 3.55f, 2f, 2f, 3.55f, 1f, 3.4f, 3.45f, GeneralQuadLayout.LAYER_CUTOUT, true, null),
                        quad(1.45f, 2f, 3f, 1.45f, 2f, 4f, 1.55f, 3.4f, 3f, GeneralQuadLayout.LAYER_CUTOUT, true, null)
                ));
        int expectedSlot = table.ruleNameToSlot().get("emissive_multiplane");
        for (QuadLodBaker.BakedQuadEntry e : multiPlaneFloorFire) {
            assertEquals(expectedSlot, StaticGeneralLodSidecarLayout.lodProfileId(e.sidecar().lodMeta()));
        }
    }

    private static QuadLodBaker.InputQuad quad(
            float p0x, float p0y, float p0z,
            float p1x, float p1y, float p1z,
            float p3x, float p3y, float p3z,
            int renderLayer, boolean emissive, QuadDirection dirHint
    ) {
        return new QuadLodBaker.InputQuad(
                p0x, p0y, p0z, p1x, p1y, p1z, p3x, p3y, p3z,
                renderLayer, GeneralQuadLayout.ALPHA_CUTOFF_0_5, emissive, dirHint,
                0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0);
    }

    private static void addCandidate(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            float x, float y, float z, float spanX, float spanZ, int color, float u0, int slot
    ) {
        int meta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, QuadDirection.UP.dir(), true, false, slot != 0, 0);
        quads.add(new GeneralQuadLayout.GeneralQuad(
                x, y, z, meta,
                spanX, 0f, 0f, color,
                0f, 0f, spanZ, 0xF0F0F0F0,
                u0, 0f, 0.25f, 0f, 0f, 0.25f,
                0xFFFFFFFF, 0xF0F0F0F0));
        sidecars.add(slot != 0
                ? new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(
                        StaticGeneralLodSidecarLayout.packLodMeta(
                                slot, 0, QuadDirection.UP.dir(), 0, false, false, true),
                        0)
                : StaticGeneralLodSidecarLayout.EMPTY);
    }
}
