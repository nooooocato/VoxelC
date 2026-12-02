package dev.voxelc.core.lod;

import dev.voxelc.core.layout.LodProfileLayout;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Pure data-driven Micro-LOD rule specification describing both block/prototype matching criteria
 * and GPU reduction behavior compiled dynamically into slots {@code 1..15}.
 *
 * @param name              unique rule name (e.g., {@code "crop_grid"})
 * @param enabled           whether this rule should be allocated a GPU slot {@code 1..15}
 * @param match             block/tag/prototype/context match predicates
 * @param actionFlags       bitmask of {@code LodProfileLayout.ACTION_*} (excluding {@code ACTION_ENABLED})
 * @param stage1Dist        Stage 1 distance threshold in meters ({@code 0..255})
 * @param stage2Dist        Stage 2 distance threshold in meters ({@code 0..255})
 * @param stage3Dist        Stage 3 distance threshold in meters ({@code 0..255})
 * @param farCullDist       far-distance cull threshold in meters ({@code 0..255})
 * @param solidifyDist      cutout/translucent solidification distance in meters ({@code 0..255})
 * @param subpixelMaxPx     sub-pixel cull/promotion threshold in pixels ({@code 0..255})
 * @param ditherHalfBand    optional per-rule dither half-band override in meters (null inherits global)
 * @param chainLod1Dist     1D chain stride-2 distance in meters ({@code 0..255})
 * @param chainLod2Dist     1D chain stride-4 distance in meters ({@code 0..255})
 * @param chainFarDist      1D chain far cull distance in meters ({@code 0..255})
 * @param planeCollapseMode {@code LodProfileLayout.PLANE_COLLAPSE_*} mode
 * @param solidifyPreblend  whether quads under this rule enable {@code packedMeta[30]} pre-blend
 * @param excludeBlocks     per-rule excluded block IDs ({@code "ns:id"}) or tags ({@code "#ns:tag"})
 */
public record LodRuleSpec(
        String name,
        boolean enabled,
        MatchCriteria match,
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

    /**
     * Declarative matching criteria evaluated for rule selection.
     *
     * @param blocks          explicit block IDs ({@code "minecraft:oak_leaves"})
     * @param tags            normalized block tags ({@code "#minecraft:leaves"})
     * @param modelPrototypes matched {@link ModelPrototype} categories
     * @param renderLayers    normalized uppercase render layer names ({@code "CUTOUT"}, {@code "TRANSLUCENT"})
     * @param emissive        optional emissive filter ({@code null} = ignore)
     * @param chain1d         optional continuous 1D chain filter ({@code null} = ignore)
     * @param minShellDepth   optional inclusive minimum shell depth ({@code null} = unbounded)
     * @param maxShellDepth   optional inclusive maximum shell depth ({@code null} = unbounded)
     */
    public record MatchCriteria(
            Set<String> blocks,
            Set<String> tags,
            Set<ModelPrototype> modelPrototypes,
            Set<String> renderLayers,
            Boolean emissive,
            Boolean chain1d,
            Integer minShellDepth,
            Integer maxShellDepth
    ) {
        /** Empty match criteria matching nothing automatically unless referenced via override. */
        public static final MatchCriteria EMPTY = new MatchCriteria(
                Set.of(), Set.of(), Set.of(), Set.of(), null, null, null, null);

        public MatchCriteria {
            blocks = blocks == null ? Set.of() : Set.copyOf(blocks);
            tags = normalizeTagSet(tags);
            modelPrototypes = modelPrototypes == null ? Set.of() : Set.copyOf(modelPrototypes);
            renderLayers = normalizeUpperSet(renderLayers);
            if (minShellDepth != null && maxShellDepth != null && maxShellDepth < minShellDepth) {
                throw new IllegalArgumentException(
                        "maxShellDepth (" + maxShellDepth + ") must be >= minShellDepth (" + minShellDepth + ")");
            }
        }

        /** Returns a copy with updated {@code blocks}. */
        public MatchCriteria withBlocks(Set<String> newBlocks) {
            return new MatchCriteria(
                    newBlocks, tags, modelPrototypes, renderLayers,
                    emissive, chain1d, minShellDepth, maxShellDepth);
        }

        /** Returns a copy with updated {@code tags}. */
        public MatchCriteria withTags(Set<String> newTags) {
            return new MatchCriteria(
                    blocks, newTags, modelPrototypes, renderLayers,
                    emissive, chain1d, minShellDepth, maxShellDepth);
        }

        /** Returns a copy with updated {@code modelPrototypes}. */
        public MatchCriteria withModelPrototypes(Set<ModelPrototype> newPrototypes) {
            return new MatchCriteria(
                    blocks, tags, newPrototypes, renderLayers,
                    emissive, chain1d, minShellDepth, maxShellDepth);
        }

        /** Returns a copy with updated {@code renderLayers}. */
        public MatchCriteria withRenderLayers(Set<String> newRenderLayers) {
            return new MatchCriteria(
                    blocks, tags, modelPrototypes, newRenderLayers,
                    emissive, chain1d, minShellDepth, maxShellDepth);
        }

        /** Returns a copy with updated optional scalar constraints. */
        public MatchCriteria withConstraints(
                Boolean newEmissive,
                Boolean newChain1d,
                Integer newMinShellDepth,
                Integer newMaxShellDepth
        ) {
            return new MatchCriteria(
                    blocks, tags, modelPrototypes, renderLayers,
                    newEmissive, newChain1d, newMinShellDepth, newMaxShellDepth);
        }
    }

    /** Sparse JSON overlay patch targeting a named {@link LodRuleSpec}. */
    public record Patch(
            Boolean enabled,
            MatchCriteria match,
            Integer actionFlags,
            Integer stage1Dist,
            Integer stage2Dist,
            Integer stage3Dist,
            Integer farCullDist,
            Integer solidifyDist,
            Integer subpixelMaxPx,
            Integer ditherHalfBand,
            int chainLod1DistValue,
            boolean hasChainLod1Dist,
            int chainLod2DistValue,
            boolean hasChainLod2Dist,
            int chainFarDistValue,
            boolean hasChainFarDist,
            Integer planeCollapseMode,
            Boolean solidifyPreblend,
            Set<String> excludeBlocks
    ) {
        public Patch {
            excludeBlocks = excludeBlocks == null ? Set.of() : normalizeStringSet(excludeBlocks);
        }

        /** Creates a sparse patch using nullable boxed parameters for all rule fields. */
        public static Patch of(
                Boolean enabled,
                MatchCriteria match,
                Integer actionFlags,
                Integer stage1Dist,
                Integer stage2Dist,
                Integer stage3Dist,
                Integer farCullDist,
                Integer solidifyDist,
                Integer subpixelMaxPx,
                Integer ditherHalfBand,
                Integer chainLod1Dist,
                Integer chainLod2Dist,
                Integer chainFarDist,
                Integer planeCollapseMode,
                Boolean solidifyPreblend,
                Set<String> excludeBlocks
        ) {
            return new Patch(
                    enabled,
                    match,
                    actionFlags,
                    stage1Dist,
                    stage2Dist,
                    stage3Dist,
                    farCullDist,
                    solidifyDist,
                    subpixelMaxPx,
                    ditherHalfBand,
                    chainLod1Dist != null ? chainLod1Dist : 0,
                    chainLod1Dist != null,
                    chainLod2Dist != null ? chainLod2Dist : 0,
                    chainLod2Dist != null,
                    chainFarDist != null ? chainFarDist : 0,
                    chainFarDist != null,
                    planeCollapseMode,
                    solidifyPreblend,
                    excludeBlocks
            );
        }
    }

    public LodRuleSpec {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("Rule name must not be blank");
        }
        match = match == null ? MatchCriteria.EMPTY : match;
        stage1Dist = Math.clamp(stage1Dist, 0, 255);
        stage2Dist = Math.clamp(stage2Dist, 0, 255);
        stage3Dist = Math.clamp(stage3Dist, 0, 255);
        farCullDist = Math.clamp(farCullDist, 0, 255);
        solidifyDist = Math.clamp(solidifyDist, 0, 255);
        subpixelMaxPx = Math.clamp(subpixelMaxPx, 0, 255);
        ditherHalfBand = ditherHalfBand == null ? null : Math.clamp(ditherHalfBand, 0, 255);
        chainLod1Dist = Math.clamp(chainLod1Dist, 0, 255);
        chainLod2Dist = Math.clamp(chainLod2Dist, 0, 255);
        chainFarDist = Math.clamp(chainFarDist, 0, 255);
        excludeBlocks = excludeBlocks == null ? Set.of() : normalizeStringSet(excludeBlocks);
    }

    /** Returns a copy of this rule with non-null overlay fields from {@code patch} applied. */
    public LodRuleSpec applyPatch(Patch patch) {
        if (patch == null) {
            return this;
        }
        Set<String> mergedExcludes = excludeBlocks;
        if (!patch.excludeBlocks().isEmpty()) {
            LinkedHashSet<String> union = new LinkedHashSet<>(excludeBlocks);
            union.addAll(patch.excludeBlocks());
            mergedExcludes = Set.copyOf(union);
        }
        return new LodRuleSpec(
                name,
                patch.enabled() != null ? patch.enabled() : enabled,
                patch.match() != null ? patch.match() : match,
                patch.actionFlags() != null ? patch.actionFlags() : actionFlags,
                patch.stage1Dist() != null ? patch.stage1Dist() : stage1Dist,
                patch.stage2Dist() != null ? patch.stage2Dist() : stage2Dist,
                patch.stage3Dist() != null ? patch.stage3Dist() : stage3Dist,
                patch.farCullDist() != null ? patch.farCullDist() : farCullDist,
                patch.solidifyDist() != null ? patch.solidifyDist() : solidifyDist,
                patch.subpixelMaxPx() != null ? patch.subpixelMaxPx() : subpixelMaxPx,
                patch.ditherHalfBand() != null ? patch.ditherHalfBand() : ditherHalfBand,
                patch.hasChainLod1Dist() ? patch.chainLod1DistValue() : chainLod1Dist,
                patch.hasChainLod2Dist() ? patch.chainLod2DistValue() : chainLod2Dist,
                patch.hasChainFarDist() ? patch.chainFarDistValue() : chainFarDist,
                patch.planeCollapseMode() != null ? patch.planeCollapseMode() : planeCollapseMode,
                patch.solidifyPreblend() != null ? patch.solidifyPreblend() : solidifyPreblend,
                mergedExcludes
        );
    }

    /** Creates a brand-new disabled base {@link LodRuleSpec} initialized from a sparse {@link Patch}. */
    public static LodRuleSpec fromPatch(String name, Patch patch) {
        LodRuleSpec base = new LodRuleSpec(
                name, true, MatchCriteria.EMPTY, 0,
                0, 0, 0, 0, 0, 0, null,
                0, 0, 0, LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of());
        return base.applyPatch(patch);
    }

    /** Compiles this rule into its 32-byte {@link LodProfileLayout.LodProfileGpu} entry. */
    public LodProfileLayout.LodProfileGpu toGpu(LodGlobalTuning globalTuning) {
        if (!enabled) {
            return LodProfileLayout.LodProfileGpu.PROTECTED;
        }
        int effectiveFlags = actionFlags | LodProfileLayout.ACTION_ENABLED;
        int effectiveDither = ditherHalfBand != null ? ditherHalfBand : globalTuning.ditherHalfBand();
        int verticalGainByte = LodProfileLayout.packVerticalGain(
                globalTuning.elevGainMin(), globalTuning.elevGainMax());
        return new LodProfileLayout.LodProfileGpu(
                effectiveFlags,
                LodProfileLayout.packUint8x4(stage1Dist, stage2Dist, stage3Dist, farCullDist),
                LodProfileLayout.packUint8x4(solidifyDist, subpixelMaxPx, effectiveDither, verticalGainByte),
                LodProfileLayout.packUint8x4(chainLod1Dist, chainLod2Dist, chainFarDist, 0),
                planeCollapseMode,
                solidifyPreblend ? 1 : 0,
                0,
                0
        );
    }

    private static Set<String> normalizeStringSet(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : raw) {
            if (s != null && !s.isBlank()) {
                out.add(s.trim());
            }
        }
        return Set.copyOf(out);
    }

    private static Set<String> normalizeTagSet(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : raw) {
            if (s != null && !s.isBlank()) {
                String trimmed = s.trim();
                out.add(trimmed.startsWith("#") ? trimmed : "#" + trimmed);
            }
        }
        return Set.copyOf(out);
    }

    private static Set<String> normalizeUpperSet(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : raw) {
            if (s != null && !s.isBlank()) {
                out.add(s.trim().toUpperCase(Locale.ROOT));
            }
        }
        return Set.copyOf(out);
    }
}
