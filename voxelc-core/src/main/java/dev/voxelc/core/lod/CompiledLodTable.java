package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable compiled Micro-LOD runtime table produced by {@link LodRuleCompiler}:
 * maps rules into dynamic GPU slots {@code 1..15} (with {@code 0 = protected} fixed),
 * precomputes {@code SectionMeta} survival buckets {@code 0..4}, and resolves blocks/models
 * in O(ruleCount) according to strict precedence.
 *
 * @param globalTuning        global perceptual transition and solidify-shading curves
 * @param gpuProfiles         16-entry compiled {@link LodProfileLayout.LodProfileGpu} array
 * @param slotSurvivalBuckets 16-entry map from GPU slot ({@code 0..15}) to survival bucket ({@code 0..4})
 * @param bucketHardMaxDistSq 4 descending squared distance cutoffs for buckets {@code 1..4}
 * @param ruleNameToSlot      assigned rule names mapped to GPU slots {@code 1..15}
 * @param overflowedRuleNames enabled rule names exceeding slot 15 that degraded to {@code 0}
 * @param activeRules         enabled rules assigned slots {@code 1..15} in declaration order
 * @param overflowRules       enabled rules beyond slot 15 retained for explicit-match protection
 * @param disabledBlocks      global blacklist of block IDs and {@code #tags}
 * @param blockOverrides      explicit block ID / {@code #tag} -> target rule name overrides
 */
public record CompiledLodTable(
        LodGlobalTuning globalTuning,
        LodProfileLayout.LodProfileGpu[] gpuProfiles,
        int[] slotSurvivalBuckets,
        float[] bucketHardMaxDistSq,
        Map<String, Integer> ruleNameToSlot,
        Set<String> overflowedRuleNames,
        List<CompiledRule> activeRules,
        List<LodRuleSpec> overflowRules,
        Set<String> disabledBlocks,
        Map<String, String> blockOverrides
) {
    /** Number of finite survival buckets packed in {@code SectionMeta.reserved.xy}. */
    public static final int SURVIVAL_BUCKET_COUNT = 4;

    /**
     * Compiled active rule bound to a concrete 4-bit GPU profile slot {@code 1..15}.
     *
     * @param slot           assigned GPU profile slot ({@code 1..15})
     * @param survivalBucket {@code SectionMeta} survival bucket ({@code 0..4})
     * @param spec           source rule specification
     */
    public record CompiledRule(int slot, int survivalBucket, LodRuleSpec spec) {
        public CompiledRule {
            if (slot < 1 || slot >= LodProfileLayout.MAX_PROFILES) {
                throw new IllegalArgumentException("Active rule slot must be in [1, 15], got " + slot);
            }
            if (survivalBucket < 0 || survivalBucket > SURVIVAL_BUCKET_COUNT) {
                throw new IllegalArgumentException(
                        "survivalBucket must be in [0, 4], got " + survivalBucket);
            }
            Objects.requireNonNull(spec, "spec");
        }
    }

    /**
     * Block/model facts supplied by CPU meshing or {@code QuadLodBaker} when resolving a rule.
     *
     * @param blockId     canonical registry ID (e.g. {@code "minecraft:oak_leaves"}), nullable
     * @param blockTags   normalized or raw block tags associated with the block
     * @param prototype   scanned {@link ModelPrototype}
     * @param renderLayer uppercase render layer ({@code "OPAQUE"}, {@code "CUTOUT"}, {@code "TRANSLUCENT"})
     * @param emissive    whether quad/block is emissive
     * @param chain1d     whether block participates in a >=2-unit continuous 1D chain
     * @param shellDepth  Manhattan volumetric/interior shell depth ({@code 0..4})
     */
    public record MatchInput(
            String blockId,
            Set<String> blockTags,
            ModelPrototype prototype,
            String renderLayer,
            boolean emissive,
            boolean chain1d,
            int shellDepth
    ) {
        public MatchInput {
            blockTags = blockTags == null ? Set.of() : Set.copyOf(blockTags);
            prototype = prototype == null ? ModelPrototype.UNKNOWN : prototype;
            renderLayer = renderLayer == null ? "CUTOUT" : renderLayer.trim().toUpperCase(Locale.ROOT);
        }
    }

    public CompiledLodTable {
        Objects.requireNonNull(globalTuning, "globalTuning");
        Objects.requireNonNull(gpuProfiles, "gpuProfiles");
        Objects.requireNonNull(slotSurvivalBuckets, "slotSurvivalBuckets");
        Objects.requireNonNull(bucketHardMaxDistSq, "bucketHardMaxDistSq");
        if (gpuProfiles.length != LodProfileLayout.MAX_PROFILES) {
            throw new IllegalArgumentException("Expected 16 gpuProfiles");
        }
        if (slotSurvivalBuckets.length != LodProfileLayout.MAX_PROFILES) {
            throw new IllegalArgumentException("Expected 16 slotSurvivalBuckets");
        }
        if (bucketHardMaxDistSq.length != SURVIVAL_BUCKET_COUNT) {
            throw new IllegalArgumentException("Expected 4 bucketHardMaxDistSq entries");
        }
        gpuProfiles = gpuProfiles.clone();
        slotSurvivalBuckets = slotSurvivalBuckets.clone();
        bucketHardMaxDistSq = bucketHardMaxDistSq.clone();
        ruleNameToSlot = Map.copyOf(Objects.requireNonNull(ruleNameToSlot, "ruleNameToSlot"));
        overflowedRuleNames = Set.copyOf(Objects.requireNonNull(overflowedRuleNames, "overflowedRuleNames"));
        activeRules = List.copyOf(Objects.requireNonNull(activeRules, "activeRules"));
        overflowRules = List.copyOf(Objects.requireNonNull(overflowRules, "overflowRules"));
        disabledBlocks = Set.copyOf(Objects.requireNonNull(disabledBlocks, "disabledBlocks"));
        blockOverrides = Map.copyOf(Objects.requireNonNull(blockOverrides, "blockOverrides"));
    }

    @Override
    public LodProfileLayout.LodProfileGpu[] gpuProfiles() {
        return gpuProfiles.clone();
    }

    @Override
    public int[] slotSurvivalBuckets() {
        return slotSurvivalBuckets.clone();
    }

    @Override
    public float[] bucketHardMaxDistSq() {
        return bucketHardMaxDistSq.clone();
    }

    /**
     * Returns {@code true} when {@code blockId} or any tag in {@code blockTags} hits the global
     * {@code disabledBlocks} blacklist, allowing callers to skip expensive geometry analysis.
     */
    public boolean isDisabledBlock(String blockId, Set<String> blockTags) {
        return matchesBlockOrTag(disabledBlocks, blockId, blockTags == null ? Set.of() : blockTags);
    }

    /** Resolves the effective 4-bit GPU profile slot ({@code 0..15}) with {@code 0} as fallback. */
    public int resolveSlot(MatchInput input) {
        return resolveSlot(input, GeneralQuadLayout.CUTOUT_LOD_PROTECTED);
    }

    /**
     * Resolves the effective 4-bit GPU profile slot ({@code 0..15}) using strict precedence:
     * <ol>
     *   <li>Global {@code disabledBlocks} -> {@code 0 (protected)}.</li>
     *   <li>Explicit {@code blockOverrides} (exact ID then {@code #tag}) -> target rule slot (or {@code 0}).</li>
     *   <li>Explicit {@code rule.match().blocks()/tags()} (active or overflowed) -> rule slot (or {@code 0}).</li>
     *   <li>Automatic {@code rule.match().modelPrototypes()} + context predicates -> rule slot (or {@code 0}).</li>
     *   <li>{@code fallbackSlot}.</li>
     * </ol>
     */
    public int resolveSlot(MatchInput input, int fallbackSlot) {
        Objects.requireNonNull(input, "input");
        String blockId = input.blockId();
        Set<String> tags = input.blockTags();

        // 1. Global blacklist short-circuits everything.
        if (matchesBlockOrTag(disabledBlocks, blockId, tags)) {
            return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        }

        // 2. Explicit blockOverrides (exact ID > #tag).
        String overrideRule = resolveOverrideRuleName(blockId, tags);
        if (overrideRule != null) {
            if ("protected".equals(overrideRule) || overflowedRuleNames.contains(overrideRule)) {
                return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
            }
            CompiledRule target = findActiveRuleByName(overrideRule);
            if (target == null || matchesBlockOrTag(target.spec().excludeBlocks(), blockId, tags)) {
                return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
            }
            return target.slot();
        }

        // 3. Explicit blocks / tags declared on individual rules beat modelPrototype matches.
        for (CompiledRule compiled : activeRules) {
            LodRuleSpec spec = compiled.spec();
            if (matchesExplicitRuleBlockOrTag(spec, input)) {
                if (matchesBlockOrTag(spec.excludeBlocks(), blockId, tags)) {
                    return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
                }
                return compiled.slot();
            }
        }
        for (LodRuleSpec overflow : overflowRules) {
            if (matchesExplicitRuleBlockOrTag(overflow, input)) {
                return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
            }
        }

        // 4. Automatic prototype + context matching.
        for (CompiledRule compiled : activeRules) {
            LodRuleSpec spec = compiled.spec();
            if (matchesPrototypeRule(spec, input)) {
                if (matchesBlockOrTag(spec.excludeBlocks(), blockId, tags)) {
                    return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
                }
                return compiled.slot();
            }
        }
        for (LodRuleSpec overflow : overflowRules) {
            if (matchesPrototypeRule(overflow, input)) {
                return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
            }
        }

        return Math.clamp(fallbackSlot, 0, GeneralQuadLayout.LOD_PROFILE_MAX);
    }

    /** Returns the precomputed {@code SectionMeta} survival bucket ({@code 0..4}) for {@code profileId}. */
    public int survivalBucket(int profileId) {
        return slotSurvivalBuckets[profileId & GeneralQuadLayout.LOD_PROFILE_MAX];
    }

    /** Returns {@code true} if the compiled rule at {@code profileId} requests solidify pre-blend. */
    public boolean isSolidifyPreblend(int profileId) {
        int slot = profileId & GeneralQuadLayout.LOD_PROFILE_MAX;
        if (slot == 0) {
            return false;
        }
        for (CompiledRule rule : activeRules) {
            if (rule.slot() == slot) {
                return rule.spec().solidifyPreblend();
            }
        }
        return false;
    }

    /** Returns the rule spec bound to {@code profileId}, or {@code null} for protected/unassigned. */
    public LodRuleSpec specForSlot(int profileId) {
        int slot = profileId & GeneralQuadLayout.LOD_PROFILE_MAX;
        if (slot == 0) {
            return null;
        }
        for (CompiledRule rule : activeRules) {
            if (rule.slot() == slot) {
                return rule.spec();
            }
        }
        return null;
    }

    /**
     * Returns {@code true} if CPU-side classification rules or slot assignments changed relative to
     * {@code other}, requiring a chunk remesh. Pure distance/tuning edits return {@code false}.
     */
    public boolean requiresRemeshComparedTo(CompiledLodTable other) {
        if (other == null) {
            return true;
        }
        if (!Objects.equals(disabledBlocks, other.disabledBlocks)
                || !Objects.equals(blockOverrides, other.blockOverrides)
                || !Objects.equals(ruleNameToSlot, other.ruleNameToSlot)
                || !Objects.equals(overflowedRuleNames, other.overflowedRuleNames)) {
            return true;
        }
        if (activeRules.size() != other.activeRules.size()) {
            return true;
        }
        Map<String, LodRuleSpec> otherSpecs = new LinkedHashMap<>();
        for (CompiledRule r : other.activeRules) {
            otherSpecs.put(r.spec().name(), r.spec());
        }
        for (CompiledRule r : activeRules) {
            LodRuleSpec a = r.spec();
            LodRuleSpec b = otherSpecs.get(a.name());
            if (b == null
                    || !Objects.equals(a.match(), b.match())
                    || !Objects.equals(a.excludeBlocks(), b.excludeBlocks())
                    || a.solidifyPreblend() != b.solidifyPreblend()
                    || ((a.actionFlags() & LodProfileLayout.ACTION_CHAIN_STRETCH)
                            != (b.actionFlags() & LodProfileLayout.ACTION_CHAIN_STRETCH))) {
                return true;
            }
        }
        return false;
    }

    private CompiledRule findActiveRuleByName(String name) {
        for (CompiledRule rule : activeRules) {
            if (rule.spec().name().equals(name)) {
                return rule;
            }
        }
        return null;
    }

    private String resolveOverrideRuleName(String blockId, Set<String> tags) {
        if (blockId != null) {
            String exact = blockOverrides.get(blockId);
            if (exact != null) {
                return exact;
            }
        }
        for (String tag : tags) {
            String tagMatch = blockOverrides.get(normalizeTag(tag));
            if (tagMatch != null) {
                return tagMatch;
            }
        }
        return null;
    }

    private static boolean matchesExplicitRuleBlockOrTag(LodRuleSpec spec, MatchInput input) {
        LodRuleSpec.MatchCriteria match = spec.match();
        if (match.blocks().isEmpty() && match.tags().isEmpty()) {
            return false;
        }
        boolean idMatched = matchesBlockOrTag(match.blocks(), input.blockId(), Set.of())
                || matchesBlockOrTag(match.tags(), null, input.blockTags());
        return idMatched && matchesScalarContext(match, input);
    }

    private static boolean matchesPrototypeRule(LodRuleSpec spec, MatchInput input) {
        LodRuleSpec.MatchCriteria match = spec.match();
        if (match.modelPrototypes().isEmpty() || !match.modelPrototypes().contains(input.prototype())) {
            return false;
        }
        return matchesScalarContext(match, input);
    }

    private static boolean matchesScalarContext(LodRuleSpec.MatchCriteria match, MatchInput input) {
        if (!match.renderLayers().isEmpty() && !match.renderLayers().contains(input.renderLayer())) {
            return false;
        }
        if (match.emissive() != null && match.emissive() != input.emissive()) {
            return false;
        }
        if (match.chain1d() != null && match.chain1d() != input.chain1d()) {
            return false;
        }
        if (match.minShellDepth() != null && input.shellDepth() < match.minShellDepth()) {
            return false;
        }
        if (match.maxShellDepth() != null && input.shellDepth() > match.maxShellDepth()) {
            return false;
        }
        return true;
    }

    private static boolean matchesBlockOrTag(Set<String> set, String blockId, Set<String> tags) {
        if (set.isEmpty()) {
            return false;
        }
        if (blockId != null && set.contains(blockId)) {
            return true;
        }
        for (String tag : tags) {
            if (set.contains(normalizeTag(tag))) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeTag(String tag) {
        return tag.startsWith("#") ? tag : "#" + tag;
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof CompiledLodTable other
                && Objects.equals(globalTuning, other.globalTuning)
                && Arrays.equals(gpuProfiles, other.gpuProfiles)
                && Arrays.equals(slotSurvivalBuckets, other.slotSurvivalBuckets)
                && Arrays.equals(bucketHardMaxDistSq, other.bucketHardMaxDistSq)
                && Objects.equals(ruleNameToSlot, other.ruleNameToSlot)
                && Objects.equals(overflowedRuleNames, other.overflowedRuleNames)
                && Objects.equals(activeRules, other.activeRules)
                && Objects.equals(overflowRules, other.overflowRules)
                && Objects.equals(disabledBlocks, other.disabledBlocks)
                && Objects.equals(blockOverrides, other.blockOverrides);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(
                globalTuning, ruleNameToSlot, overflowedRuleNames,
                activeRules, overflowRules, disabledBlocks, blockOverrides);
        result = 31 * result + Arrays.hashCode(gpuProfiles);
        result = 31 * result + Arrays.hashCode(slotSurvivalBuckets);
        result = 31 * result + Arrays.hashCode(bucketHardMaxDistSq);
        return result;
    }
}
