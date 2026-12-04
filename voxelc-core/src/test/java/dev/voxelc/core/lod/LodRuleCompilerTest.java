package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link LodRuleCompiler}, {@link LodGlobalTuning}, {@link CompiledLodTable},
 * dynamic {@code 1..15} slot assignment, overflow WARN degradation, rule precedence,
 * and automatic {@link SectionMetaLayout} survival bucketing.
 */
final class LodRuleCompilerTest {

    @Test
    void reservesSlot0ProtectedAndAssignsEnabledRulesDynamicallyToSlots1Through15() {
        List<LodRuleSpec> rules = List.of(
                rule("disabled_rule", false,
                        LodRuleSpec.MatchCriteria.EMPTY.withBlocks(Set.of("minecraft:fern")),
                        LodProfileLayout.ACTION_FAR_CULL, 0, 0, 0, 60, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of()),
                rule("custom_crop", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.CROP_GRID)),
                        LodProfileLayout.ACTION_PLANE_COLLAPSE | LodProfileLayout.ACTION_FAR_CULL,
                        28, 52, 0, 88, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_CROP_GRID, false, Set.of()),
                rule("custom_leaves", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.CUBE_VOLUMETRIC)),
                        LodProfileLayout.ACTION_SOLIDIFY_OPAQUE | LodProfileLayout.ACTION_HOLE_RGB_FALLBACK,
                        0, 0, 0, 0, 108, 16, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, true, Set.of())
        );

        CompiledLodTable compiled = LodRuleCompiler.compile(
                LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), rules);

        assertEquals(LodProfileLayout.LodProfileGpu.PROTECTED,
                compiled.gpuProfiles()[GeneralQuadLayout.CUTOUT_LOD_PROTECTED]);
        assertFalse(compiled.ruleNameToSlot().containsKey("disabled_rule"),
                "Disabled rules must not consume GPU slots 1..15");
        assertEquals(1, compiled.ruleNameToSlot().get("custom_crop"));
        assertEquals(2, compiled.ruleNameToSlot().get("custom_leaves"));
        assertTrue(compiled.overflowedRuleNames().isEmpty());
        assertTrue(compiled.isSolidifyPreblend(2));
        assertFalse(compiled.isSolidifyPreblend(1));
    }

    @Test
    void warnsAndSafelyDegradesToProtectedSlot0WhenEnabledRulesExceed15() {
        List<LodRuleSpec> rules = new ArrayList<>();
        for (int i = 1; i <= 17; i++) {
            rules.add(rule("rule_" + i, true,
                    LodRuleSpec.MatchCriteria.EMPTY.withBlocks(Set.of("mod:block_" + i)),
                    LodProfileLayout.ACTION_FAR_CULL,
                    0, 0, 0, 40 + i, 0, 0, null, 0, 0, 0,
                    LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of()));
        }

        List<String> warnings = new ArrayList<>();
        CompiledLodTable compiled = LodRuleCompiler.compile(
                LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), rules, warnings::add);

        for (int i = 1; i <= 15; i++) {
            assertEquals(i, compiled.ruleNameToSlot().get("rule_" + i));
        }
        assertEquals(Set.of("rule_16", "rule_17"), compiled.overflowedRuleNames());
        assertFalse(warnings.isEmpty(), "Overflow beyond 15 slots must log a WARN");
        assertTrue(warnings.stream().anyMatch(w -> w.contains("rule_16") && w.contains("15")));

        // Overflowed rules safely resolve to protected slot 0 without crashing
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED, compiled.resolveSlot(
                new CompiledLodTable.MatchInput(
                        "mod:block_16", Set.of(), ModelPrototype.UNKNOWN, "CUTOUT", false, false, 0)));
    }

    @Test
    void enforcesPrecedenceBlacklistThenOverrideThenBlocksOrTagsThenPrototypeThenFallback() {
        List<LodRuleSpec> rules = List.of(
                rule("rule_cross_proto", true,
                        new LodRuleSpec.MatchCriteria(
                                Set.of(), Set.of(), Set.of(ModelPrototype.CROSS),
                                Set.of("CUTOUT"), null, null, null, null),
                        LodProfileLayout.ACTION_PLANE_COLLAPSE | LodProfileLayout.ACTION_FAR_CULL,
                        40, 0, 0, 90, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_CROSS, false, Set.of("mod:excluded_cross")),
                rule("rule_special_flowers", true,
                        new LodRuleSpec.MatchCriteria(
                                Set.of("mod:rose_bush"), Set.of("#mod:tall_flowers"),
                                Set.of(), Set.of("CUTOUT"), null, null, null, null),
                        LodProfileLayout.ACTION_FAR_CULL,
                        0, 0, 0, 120, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of()),
                rule("rule_crop_proto", true,
                        new LodRuleSpec.MatchCriteria(
                                Set.of(), Set.of(), Set.of(ModelPrototype.CROP_GRID),
                                Set.of("CUTOUT"), false, null, null, null),
                        LodProfileLayout.ACTION_PLANE_COLLAPSE | LodProfileLayout.ACTION_FAR_CULL,
                        28, 52, 0, 88, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_CROP_GRID, false, Set.of())
        );

        CompiledLodTable compiled = LodRuleCompiler.compile(
                LodGlobalTuning.DEFAULTS,
                Set.of("minecraft:barrier", "#minecraft:protected_group"),
                Map.of(
                        "mod:override_target", "rule_crop_proto",
                        "#mod:override_tag", "rule_special_flowers"
                ),
                rules);

        int crossSlot = compiled.ruleNameToSlot().get("rule_cross_proto");
        int flowerSlot = compiled.ruleNameToSlot().get("rule_special_flowers");
        int cropSlot = compiled.ruleNameToSlot().get("rule_crop_proto");

        // 1. Global blacklist short-circuits everything (even with matching override & prototype)
        assertTrue(compiled.isDisabledBlock("minecraft:barrier", Set.of()));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED, compiled.resolveSlot(
                new CompiledLodTable.MatchInput(
                        "minecraft:barrier", Set.of(), ModelPrototype.CROSS, "CUTOUT", false, false, 0)));
        assertTrue(compiled.isDisabledBlock("mod:any_block", Set.of("#minecraft:protected_group")));

        // 2. Explicit blockOverrides beat rule blocks/tags and prototypes
        assertEquals(cropSlot, compiled.resolveSlot(
                new CompiledLodTable.MatchInput(
                        "mod:override_target", Set.of(), ModelPrototype.CROSS, "CUTOUT", false, false, 0)));
        assertEquals(flowerSlot, compiled.resolveSlot(
                new CompiledLodTable.MatchInput(
                        "mod:tagged_fern", Set.of("#mod:override_tag"), ModelPrototype.CROSS, "CUTOUT", false, false, 0)));

        // 3. Explicit rule blocks/tags beat earlier rules' modelPrototypes!
        assertEquals(flowerSlot, compiled.resolveSlot(
                new CompiledLodTable.MatchInput(
                        "mod:rose_bush", Set.of(), ModelPrototype.CROSS, "CUTOUT", false, false, 0)));
        assertEquals(flowerSlot, compiled.resolveSlot(
                new CompiledLodTable.MatchInput(
                        "mod:sunflower", Set.of("#mod:tall_flowers"), ModelPrototype.CROSS, "CUTOUT", false, false, 0)));

        // 4. Prototype match when no explicit block/tag match exists; per-rule excludeBlocks falls through/protects
        assertEquals(crossSlot, compiled.resolveSlot(
                new CompiledLodTable.MatchInput(
                        "minecraft:short_grass", Set.of(), ModelPrototype.CROSS, "CUTOUT", false, false, 0)));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED, compiled.resolveSlot(
                new CompiledLodTable.MatchInput(
                        "mod:excluded_cross", Set.of(), ModelPrototype.CROSS, "CUTOUT", false, false, 0)));

        // 5. Fallback slot when nothing matches
        assertEquals(7, compiled.resolveSlot(
                new CompiledLodTable.MatchInput(
                        "mod:unknown", Set.of(), ModelPrototype.UNKNOWN, "CUTOUT", false, false, 0),
                7));
    }

    @Test
    void computesConservativeSurvivalBucketsAndMonotonicPrefixBounds() {
        List<LodRuleSpec> rules = List.of(
                rule("emissive_fire", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.FIRE_MULTIPLANE)),
                        LodProfileLayout.ACTION_PLANE_COLLAPSE,
                        36, 68, 0, 0, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_MULTIPLANE, false, Set.of()),
                rule("shell_1", true,
                        LodRuleSpec.MatchCriteria.EMPTY,
                        LodProfileLayout.ACTION_SHELL_CULL,
                        112, 0, 0, 0, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of()),
                rule("shell_2", true,
                        LodRuleSpec.MatchCriteria.EMPTY,
                        LodProfileLayout.ACTION_SHELL_CULL,
                        44, 0, 0, 0, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of()),
                rule("shell_3", true,
                        LodRuleSpec.MatchCriteria.EMPTY,
                        LodProfileLayout.ACTION_SHELL_CULL,
                        24, 0, 0, 0, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of()),
                rule("crop_far", true,
                        LodRuleSpec.MatchCriteria.EMPTY,
                        LodProfileLayout.ACTION_PLANE_COLLAPSE | LodProfileLayout.ACTION_FAR_CULL,
                        28, 52, 0, 88, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_CROP_GRID, false, Set.of())
        );

        CompiledLodTable compiled = LodRuleCompiler.compile(
                LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), rules);

        int fireSlot = compiled.ruleNameToSlot().get("emissive_fire");
        int shell1Slot = compiled.ruleNameToSlot().get("shell_1");
        int shell2Slot = compiled.ruleNameToSlot().get("shell_2");
        int shell3Slot = compiled.ruleNameToSlot().get("shell_3");
        int cropSlot = compiled.ruleNameToSlot().get("crop_far");

        // Uncullable rules (slot 0 protected & fire with no farCull) MUST stay in bucket 0!
        assertEquals(0, compiled.survivalBucket(0));
        assertEquals(0, compiled.survivalBucket(fireSlot));

        // Cullable rules get assigned in non-increasing distance order across buckets 1..4
        float[] cutoffs = compiled.bucketHardMaxDistSq();
        assertEquals(4, cutoffs.length);
        assertTrue(cutoffs[0] >= cutoffs[1] && cutoffs[1] >= cutoffs[2] && cutoffs[2] >= cutoffs[3]);
        assertTrue(compiled.survivalBucket(shell3Slot) >= compiled.survivalBucket(shell2Slot));
        assertTrue(compiled.survivalBucket(shell2Slot) >= compiled.survivalBucket(shell1Slot));

        // Crop hard cull includes elevGainMax (1.30) and octaveRatio (1.38): 88 * 1.30 * 1.38 = 157.872m
        float cropMinHardSq = 157.872f * 157.872f;
        int cropBucket = compiled.survivalBucket(cropSlot);
        assertTrue(cropBucket >= 1 && cropBucket <= 4);
        assertTrue(cutoffs[cropBucket - 1] >= cropMinHardSq - 1e-2f,
                "Bucket cutoff must conservatively enclose elevGainMax * octaveRatio without false culling");

        // SectionMetaLayout.computeSortedBounds accepts compiled slot->bucket mapping via StaticGeneralLodSidecar
        List<GeneralQuadLayout.GeneralQuad> sortedQuads = List.of(
                dummyQuad(),
                dummyQuad(),
                dummyQuad(),
                dummyQuad(),
                dummyQuad()
        );
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars = List.of(
                dummySidecar(fireSlot),
                dummySidecar(cropSlot),
                dummySidecar(shell1Slot),
                dummySidecar(shell2Slot),
                dummySidecar(shell3Slot)
        );
        SectionMetaLayout.Stream1Bounds bounds = SectionMetaLayout.computeSortedBounds(
                sortedQuads, sidecars, compiled::survivalBucket);
        assertTrue(bounds.valid());
    }

    @Test
    void validatesGlobalTuningBoundsAndAppliesSparsePatch() {
        LodGlobalTuning patched = LodGlobalTuning.DEFAULTS.applyPatch(
                new LodGlobalTuning.Patch(0.85f, 1.40f, null, 1.45f, 6, null, 1.60f, null, null));
        assertEquals(0.85f, patched.elevGainMin(), 1e-5f);
        assertEquals(1.40f, patched.elevGainMax(), 1e-5f);
        assertEquals(LodGlobalTuning.DEFAULTS.elevSlope(), patched.elevSlope(), 1e-5f);
        assertEquals(1.45f, patched.octaveRatio(), 1e-5f);
        assertEquals(6, patched.ditherHalfBand());
        assertEquals(LodGlobalTuning.DEFAULTS.solidifyFogWeight(), patched.solidifyFogWeight(), 1e-5f);
        assertEquals(1.60f, patched.solidifyAlphaBoost(), 1e-5f);

        assertThrows(IllegalArgumentException.class, () ->
                new LodGlobalTuning(1.5f, 1.0f, 1.6f, 1.38f, 4, 0.45f, 1.4f, 40.0f, 150.0f));
    }

    private static LodRuleSpec rule(
            String name,
            boolean enabled,
            LodRuleSpec.MatchCriteria match,
            int actionFlags,
            int stage1Dist,
            int stage2Dist,
            int stage3Dist,
            int farCullDist,
            int solidifyDist,
            int subpixelMaxPx,
            Integer ditherHalfBand,
            int chainLod1Dist,
            int chainLod2Dist,
            int chainFarDist,
            int planeCollapseMode,
            boolean solidifyPreblend,
            Set<String> excludeBlocks
    ) {
        return new LodRuleSpec(
                name, enabled, match, actionFlags,
                stage1Dist, stage2Dist, stage3Dist, farCullDist,
                solidifyDist, subpixelMaxPx, ditherHalfBand,
                chainLod1Dist, chainLod2Dist, chainFarDist,
                planeCollapseMode, solidifyPreblend, excludeBlocks);
    }

    private static GeneralQuadLayout.GeneralQuad dummyQuad() {
        int meta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, 0, false, false, true, 0);
        return new GeneralQuadLayout.GeneralQuad(
                0f, 0f, 0f, meta,
                1f, 0f, 0f, 0xFFFFFFFF,
                0f, 1f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f,
                0xFFFFFFFF, 0);
    }

    private static StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar dummySidecar(int profileId) {
        return new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(
                StaticGeneralLodSidecarLayout.packLodMeta(profileId, 0, 0, 0, false, false, true),
                0);
    }
}
