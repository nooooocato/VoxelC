package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;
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
        List<GeneralQuadLayout.GeneralQuad> bakedCross = QuadLodBaker.bakeCellQuads(
                table,
                new CompiledLodTable.MatchInput(
                        "minecraft:short_grass", Set.of(), ModelPrototype.CROSS, "CUTOUT", false, false, 0),
                4, 5, 6, 0, false, crossQuads);

        assertEquals(4, bakedCross.size());
        int diagARankFront = GeneralQuadLayout.lodPlaneRank(bakedCross.get(0).packedMeta());
        int diagARankBack = GeneralQuadLayout.lodPlaneRank(bakedCross.get(1).packedMeta());
        int diagBRankFront = GeneralQuadLayout.lodPlaneRank(bakedCross.get(2).packedMeta());
        int diagBRankBack = GeneralQuadLayout.lodPlaneRank(bakedCross.get(3).packedMeta());
        assertEquals(diagARankFront, diagARankBack, "Front & back of diagonal sheet A must share planeRank");
        assertEquals(diagBRankFront, diagBRankBack, "Front & back of diagonal sheet B must share planeRank");
        assertEquals(1, diagARankFront ^ diagBRankFront, "Two crossing planes must occupy distinct ranks 0 and 1");
        assertEquals(GeneralQuadLayout.lodCoherentHash(bakedCross.get(0).packedMeta()),
                GeneralQuadLayout.lodCoherentHash(bakedCross.get(1).packedMeta()));

        // Single-sided fire quads facing +X (EAST) and -X (WEST) must record distinct cardinal facingGroup!
        List<QuadLodBaker.InputQuad> fireQuads = List.of(
                quad(4.95f, 5.0f, 6.0f, 4.95f, 5.0f, 7.0f, 4.95f, 6.0f, 6.0f,
                        GeneralQuadLayout.LAYER_CUTOUT, true, QuadDirection.EAST),
                quad(4.05f, 5.0f, 7.0f, 4.05f, 5.0f, 6.0f, 4.05f, 6.0f, 7.0f,
                        GeneralQuadLayout.LAYER_CUTOUT, true, QuadDirection.WEST)
        );
        List<GeneralQuadLayout.GeneralQuad> bakedFire = QuadLodBaker.bakeCellQuads(
                table,
                new CompiledLodTable.MatchInput(
                        "minecraft:fire", Set.of(), ModelPrototype.FIRE_MULTIPLANE, "CUTOUT", true, false, 0),
                4, 5, 6, 0, false, fireQuads);

        assertEquals(QuadDirection.EAST.dir(), GeneralQuadLayout.lodFacingGroup(bakedFire.get(0).packedMeta()));
        assertEquals(QuadDirection.WEST.dir(), GeneralQuadLayout.lodFacingGroup(bakedFire.get(1).packedMeta()));
        assertEquals(0, GeneralQuadLayout.lodPlaneRank(bakedFire.get(0).packedMeta()),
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
        List<GeneralQuadLayout.GeneralQuad> bakedCrop = QuadLodBaker.bakeCellQuads(
                table,
                new CompiledLodTable.MatchInput(
                        "minecraft:wheat", Set.of(), ModelPrototype.CROP_GRID, "CUTOUT", false, false, 0),
                4, 5, 6, 0, false, cropQuads);
        assertEquals(0, GeneralQuadLayout.lodPlaneRank(bakedCrop.get(0).packedMeta()));
        assertEquals(0, GeneralQuadLayout.lodPlaneRank(bakedCrop.get(1).packedMeta()));
        assertEquals(2, GeneralQuadLayout.lodPlaneRank(bakedCrop.get(2).packedMeta()));
        assertEquals(2, GeneralQuadLayout.lodPlaneRank(bakedCrop.get(3).packedMeta()));
        assertEquals(1, GeneralQuadLayout.lodPlaneRank(bakedCrop.get(4).packedMeta()));
        assertEquals(1, GeneralQuadLayout.lodPlaneRank(bakedCrop.get(5).packedMeta()));
        assertEquals(3, GeneralQuadLayout.lodPlaneRank(bakedCrop.get(6).packedMeta()));
        assertEquals(3, GeneralQuadLayout.lodPlaneRank(bakedCrop.get(7).packedMeta()));

        // Two adjacent vertical hanging vine columns (x=2 and x=3, y=8 and y=7) must preserve CHAIN_AXIS_Y!
        List<GeneralQuadLayout.GeneralQuad> vines = new ArrayList<>();
        CompiledLodTable.MatchInput vineMatch = new CompiledLodTable.MatchInput(
                "minecraft:vine", Set.of(), ModelPrototype.FLAT_SHEET, "CUTOUT", false, true, 0);
        for (int vx = 2; vx <= 3; vx++) {
            for (int r = 0; r <= 1; r++) {
                int vy = 8 - r;
                vines.addAll(QuadLodBaker.bakeCellQuads(
                        table, vineMatch, vx, vy, 5, r, 1 - r, vx, true,
                        List.of(quad(vx, vy, 5.05f, vx + 1f, vy, 5.05f, vx, vy + 1f, 5.05f,
                                GeneralQuadLayout.LAYER_CUTOUT, false, QuadDirection.SOUTH))));
            }
        }
        QuadLodBaker.bakeHorizontalChains(vines, new int[] { 555, 555, 555, 555 }, table);
        for (GeneralQuadLayout.GeneralQuad vq : vines) {
            assertTrue(GeneralQuadLayout.lodCanStretch(vq.packedMeta()));
            assertEquals(GeneralQuadLayout.CHAIN_AXIS_Y, GeneralQuadLayout.chain1dAxis(vq.packedLight()),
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
        // 3 full-cell straight rail quads along +X with identical BlockState hash (101)
        stream1.add(horizontalChainCandidate(2f, 4.0625f, 7f, 1.0f, 1.0f, 0xFFFFFFFF, 0.0f, chainSlot));
        stream1.add(horizontalChainCandidate(3f, 4.0625f, 7f, 1.0f, 1.0f, 0xFFFFFFFF, 0.0f, chainSlot));
        stream1.add(horizontalChainCandidate(4f, 4.0625f, 7f, 1.0f, 1.0f, 0xFFFFFFFF, 0.0f, chainSlot));
        // 3 half-block redstone stub quads along +X (span 0.50 -> must NEVER set canStretch = 1!)
        stream1.add(horizontalChainCandidate(6f, 4.02f, 9f, 0.50f, 1.0f, 0xFF0000FF, 0.25f, chainSlot));
        stream1.add(horizontalChainCandidate(7f, 4.02f, 9f, 0.50f, 1.0f, 0xFF0000FF, 0.25f, chainSlot));
        stream1.add(horizontalChainCandidate(8f, 4.02f, 9f, 0.50f, 1.0f, 0xFF0000FF, 0.25f, chainSlot));
        int[] stateHashes = new int[] { 101, 101, 101, 202, 202, 202 };

        QuadLodBaker.bakeHorizontalChains(stream1, stateHashes, table);

        // Full-cell rail chain gets canStretch = 1 and chain metadata
        for (int i = 0; i < 3; i++) {
            assertTrue(GeneralQuadLayout.lodCanStretch(stream1.get(i).packedMeta()),
                    "Full-cell same-BlockState straight rail must enable canStretch");
            assertEquals(GeneralQuadLayout.CHAIN_AXIS_X, GeneralQuadLayout.chain1dAxis(stream1.get(i).packedLight()));
            assertEquals(i, GeneralQuadLayout.chain1dRank(stream1.get(i).packedLight()));
            assertEquals(2 - i, GeneralQuadLayout.chain1dRemaining(stream1.get(i).packedLight()));
        }

        // Half-block redstone stubs must keep canStretch = false to avoid distortion!
        for (int i = 3; i < 6; i++) {
            assertFalse(GeneralQuadLayout.lodCanStretch(stream1.get(i).packedMeta()),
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
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>(List.of(
                horizontalChainCandidate(0, 0, 0, 1, 1, 0xFFFFFFFF, 0f, shell3Slot),
                horizontalChainCandidate(1, 0, 0, 1, 1, 0xFFFFFFFF, 0f, crossSlot),
                horizontalChainCandidate(2, 0, 0, 1, 1, 0xFFFFFFFF, 0f, 0)
        ));
        QuadLodBaker.sortStream1BySurvivalOrder(quads, table);
        assertTrue(SectionMetaLayout.computeSortedBounds(quads, table::survivalBucket).valid());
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

    private static GeneralQuadLayout.GeneralQuad horizontalChainCandidate(
            float x, float y, float z, float spanX, float spanZ, int color, float u0, int slot
    ) {
        int meta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, QuadDirection.UP.dir(), false, slot, 0);
        return new GeneralQuadLayout.GeneralQuad(
                x, y, z, meta,
                spanX, 0f, 0f, color,
                0f, 0f, spanZ, 0xF0F0F0F0,
                u0, 0f, 0.25f, 0f, 0f, 0.25f,
                0xFFFFFFFF, 0xF0F0F0F0);
    }
}
