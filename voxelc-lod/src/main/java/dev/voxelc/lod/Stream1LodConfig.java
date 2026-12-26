package dev.voxelc.lod;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable data-driven Stream-1 {@code BSK-on-80B} LOD configuration compiled from Tier-1
 * resource-pack {@code assets/<ns>/voxelc/stream1_lod.json} + {@code #voxelc:*} tags and Tier-2
 * {@code config/voxelc/lod_policy.json} ({@code [DEC-20261212-01]}).
 */
public final class Stream1LodConfig {

    /** Canonical tag exempting volumetric cutout blocks from 2-shell erosion. */
    public static final String TAG_DISABLE_VOLUMETRIC_CUTOUT = "#voxelc:disable_volumetric_cutout";

    /** Canonical tag marking blocks exempt from Stream-1 BSK distance culling (always-keep). */
    public static final String TAG_DISABLE_BSK_CULL = "#voxelc:disable_stream1_lod";

    /** Vine/hanging-strand distance survival & merge-tiling policy. */
    public enum VineRetractionMode {
        /**
         * Phase 4c default: CPU static 1D-chain merge-tiling preserving {@code 100%} full hanging
         * silhouette up to {@code 1.0 * R_live} ({@code 0} cell-by-cell shortening).
         */
        PHASE4C_MERGE_TILING,
        /**
         * Legacy opt-in: bottom-to-top anchor retraction {@code key_k = D_chain * (1 - 0.6 * k /
         * N)}.
         */
        V1_ANCHOR_RETRACT,
        /** Optional config override: whole vertical strand shares finite {@code D_chain}. */
        V2_WHOLE_STRAND
    }

    /** Canonical defaults matching {@code [DEC-20261212-01]} Track U2 Phase 4b spec. */
    public static final Stream1LodConfig DEFAULTS = builder().build();

    private final VineRetractionMode vineRetractionMode;
    private final float vineChainMeters;
    private final float crossSecondaryMeters;
    private final float cropPrimaryMeters;
    private final float cropSecondaryMeters;
    private final float fireOuterMeters;
    private final float distinctGlassInnerMeters;
    private final float shell1BackplateMeters;
    private final float solidifyFarMeters;
    private final float holeFillStartFraction;
    private final float holeFillEndFraction;
    private final float shell1CullFraction;
    private final Set<String> disabledBlocks;
    private final Set<String> disabledTags;
    private final Set<String> disableVolumetricTags;
    private final Map<String, Float> blockSurvivalMetersOverrides;
    private final Map<String, Float> tagSurvivalMetersOverrides;

    private Stream1LodConfig(Builder b) {
        this.vineRetractionMode = b.vineRetractionMode;
        this.vineChainMeters = b.vineChainMeters;
        this.crossSecondaryMeters = b.crossSecondaryMeters;
        this.cropPrimaryMeters = b.cropPrimaryMeters;
        this.cropSecondaryMeters = b.cropSecondaryMeters;
        this.fireOuterMeters = b.fireOuterMeters;
        this.distinctGlassInnerMeters = b.distinctGlassInnerMeters;
        this.shell1BackplateMeters = b.shell1BackplateMeters;
        this.solidifyFarMeters = b.solidifyFarMeters;
        this.holeFillStartFraction = b.holeFillStartFraction;
        this.holeFillEndFraction = b.holeFillEndFraction;
        this.shell1CullFraction = b.shell1CullFraction;
        this.disabledBlocks = Collections.unmodifiableSet(new HashSet<>(b.disabledBlocks));
        this.disabledTags = Collections.unmodifiableSet(new HashSet<>(b.disabledTags));
        this.disableVolumetricTags =
                Collections.unmodifiableSet(new HashSet<>(b.disableVolumetricTags));
        this.blockSurvivalMetersOverrides =
                Collections.unmodifiableMap(new HashMap<>(b.blockSurvivalMetersOverrides));
        this.tagSurvivalMetersOverrides =
                Collections.unmodifiableMap(new HashMap<>(b.tagSurvivalMetersOverrides));
    }

    public static Builder builder() {
        return new Builder();
    }

    public VineRetractionMode vineRetractionMode() {
        return vineRetractionMode;
    }

    public float vineChainMeters() {
        return vineChainMeters;
    }

    public float crossSecondaryMeters() {
        return crossSecondaryMeters;
    }

    public float cropPrimaryMeters() {
        return cropPrimaryMeters;
    }

    public float cropSecondaryMeters() {
        return cropSecondaryMeters;
    }

    public float fireOuterMeters() {
        return fireOuterMeters;
    }

    public float distinctGlassInnerMeters() {
        return distinctGlassInnerMeters;
    }

    public float shell1BackplateMeters() {
        return shell1BackplateMeters;
    }

    public float solidifyFarMeters() {
        return solidifyFarMeters;
    }

    /**
     * Validated K3b frontier start fraction (GPU shader enforces compile-time-locked {@code 0.72 *
     * R_live}).
     */
    public float holeFillStartFraction() {
        return holeFillStartFraction;
    }

    /**
     * Validated K3b frontier end fraction (GPU shader enforces compile-time-locked {@code 0.85 *
     * R_live}).
     */
    public float holeFillEndFraction() {
        return holeFillEndFraction;
    }

    /**
     * Validated K3b Shell-1 cull fraction (GPU shader enforces compile-time-locked {@code 0.88 *
     * R_live}).
     */
    public float shell1CullFraction() {
        return shell1CullFraction;
    }

    public Set<String> disabledBlocks() {
        return disabledBlocks;
    }

    public Set<String> disabledTags() {
        return disabledTags;
    }

    public Set<String> disableVolumetricTags() {
        return disableVolumetricTags;
    }

    public Map<String, Float> blockSurvivalMetersOverrides() {
        return blockSurvivalMetersOverrides;
    }

    public Map<String, Float> tagSurvivalMetersOverrides() {
        return tagSurvivalMetersOverrides;
    }

    /**
     * Returns {@code true} if {@code blockId} or any of {@code blockTags} disables Stream-1 BSK
     * culling.
     */
    public boolean isDisabledBlock(String blockId, Set<String> blockTags) {
        if (blockId != null && disabledBlocks.contains(blockId)) {
            return true;
        }
        if (blockTags != null && !blockTags.isEmpty()) {
            for (String tag : blockTags) {
                if (disabledTags.contains(tag)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Returns {@code true} if any tag disables volumetric 2-shell canopy erosion. */
    public boolean isVolumetricDisabled(Set<String> blockTags) {
        if (blockTags == null || blockTags.isEmpty()) {
            return false;
        }
        for (String tag : blockTags) {
            if (disableVolumetricTags.contains(tag)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves an explicit block/tag survival distance override in meters, or {@code -1f} if none.
     */
    public float resolveSurvivalOverrideMeters(String blockId, Set<String> blockTags) {
        if (blockId != null) {
            Float direct = blockSurvivalMetersOverrides.get(blockId);
            if (direct != null) {
                return direct;
            }
        }
        if (blockTags != null && !blockTags.isEmpty()) {
            for (String tag : blockTags) {
                Float byTag = tagSurvivalMetersOverrides.get(tag);
                if (byTag != null) {
                    return byTag;
                }
            }
        }
        return -1.0f;
    }

    /** Mutable builder enforcing safe numeric bounds and {@code K3b} frontier ordering. */
    public static final class Builder {
        private VineRetractionMode vineRetractionMode = VineRetractionMode.PHASE4C_MERGE_TILING;
        private float vineChainMeters = 96.0f;
        private float crossSecondaryMeters = 52.0f;
        private float cropPrimaryMeters = 88.0f;
        private float cropSecondaryMeters = 52.0f;
        private float fireOuterMeters = 68.0f;
        private float distinctGlassInnerMeters = 48.0f;
        private float shell1BackplateMeters = 112.0f;
        private float solidifyFarMeters = 84.0f;
        private float holeFillStartFraction = 0.72f;
        private float holeFillEndFraction = 0.85f;
        private float shell1CullFraction = 0.88f;
        private final Set<String> disabledBlocks = new HashSet<>();
        private final Set<String> disabledTags = new HashSet<>(Set.of(TAG_DISABLE_BSK_CULL));
        private final Set<String> disableVolumetricTags =
                new HashSet<>(Set.of(TAG_DISABLE_VOLUMETRIC_CUTOUT));
        private final Map<String, Float> blockSurvivalMetersOverrides = new HashMap<>();
        private final Map<String, Float> tagSurvivalMetersOverrides = new HashMap<>();

        private Builder() {}

        public Builder vineRetractionMode(VineRetractionMode mode) {
            this.vineRetractionMode = Objects.requireNonNull(mode, "mode");
            return this;
        }

        public Builder vineChainMeters(float meters) {
            if (Float.isFinite(meters) && meters >= 4.0f) {
                this.vineChainMeters = Math.clamp(meters, 4.0f, BskSurvivalCodec.MAX_FINITE_METERS);
            }
            return this;
        }

        public Builder crossSecondaryMeters(float meters) {
            if (Float.isFinite(meters) && meters >= 4.0f) {
                this.crossSecondaryMeters =
                        Math.clamp(meters, 4.0f, BskSurvivalCodec.MAX_FINITE_METERS);
            }
            return this;
        }

        public Builder cropMeters(float primaryMeters, float secondaryMeters) {
            if (Float.isFinite(primaryMeters) && primaryMeters >= 8.0f) {
                this.cropPrimaryMeters =
                        Math.clamp(primaryMeters, 8.0f, BskSurvivalCodec.MAX_FINITE_METERS);
            }
            if (Float.isFinite(secondaryMeters) && secondaryMeters >= 4.0f) {
                this.cropSecondaryMeters =
                        Math.clamp(secondaryMeters, 4.0f, this.cropPrimaryMeters);
            }
            return this;
        }

        public Builder fireOuterMeters(float meters) {
            if (Float.isFinite(meters) && meters >= 8.0f) {
                this.fireOuterMeters = Math.clamp(meters, 8.0f, BskSurvivalCodec.MAX_FINITE_METERS);
            }
            return this;
        }

        public Builder distinctGlassInnerMeters(float meters) {
            if (Float.isFinite(meters) && meters >= 8.0f) {
                this.distinctGlassInnerMeters =
                        Math.clamp(meters, 8.0f, BskSurvivalCodec.MAX_FINITE_METERS);
            }
            return this;
        }

        public Builder shell1BackplateMeters(float meters) {
            if (Float.isFinite(meters) && meters >= 16.0f) {
                this.shell1BackplateMeters =
                        Math.clamp(meters, 16.0f, BskSurvivalCodec.MAX_FINITE_METERS);
            }
            return this;
        }

        public Builder solidifyFarMeters(float meters) {
            if (Float.isFinite(meters) && meters >= 16.0f) {
                this.solidifyFarMeters = Math.clamp(meters, 16.0f, 255.0f);
            }
            return this;
        }

        public Builder frontierFractions(float holeFillStart, float holeFillEnd, float shell1Cull) {
            float s1 = Float.isFinite(shell1Cull) ? Math.clamp(shell1Cull, 0.50f, 0.98f) : 0.88f;
            float hfEnd =
                    Float.isFinite(holeFillEnd)
                            ? Math.clamp(holeFillEnd, 0.30f, s1 - 0.02f)
                            : Math.min(0.85f, s1 - 0.02f);
            float hfStart =
                    Float.isFinite(holeFillStart)
                            ? Math.clamp(holeFillStart, 0.10f, hfEnd - 0.05f)
                            : Math.min(0.72f, hfEnd - 0.05f);
            this.holeFillStartFraction = hfStart;
            this.holeFillEndFraction = hfEnd;
            this.shell1CullFraction = s1;
            return this;
        }

        public Builder addDisabledBlock(String blockId) {
            if (blockId != null && !blockId.isBlank()) {
                disabledBlocks.add(blockId.trim());
            }
            return this;
        }

        public Builder addDisabledTag(String tag) {
            if (tag != null && !tag.isBlank()) {
                disabledTags.add(normalizeTag(tag));
            }
            return this;
        }

        public Builder addDisableVolumetricTag(String tag) {
            if (tag != null && !tag.isBlank()) {
                disableVolumetricTags.add(normalizeTag(tag));
            }
            return this;
        }

        public Builder putBlockSurvivalOverride(String blockId, float meters) {
            if (blockId != null && !blockId.isBlank() && Float.isFinite(meters)) {
                blockSurvivalMetersOverrides.put(blockId.trim(), Math.max(0.0f, meters));
            }
            return this;
        }

        public Builder putTagSurvivalOverride(String tag, float meters) {
            if (tag != null && !tag.isBlank() && Float.isFinite(meters)) {
                tagSurvivalMetersOverrides.put(normalizeTag(tag), Math.max(0.0f, meters));
            }
            return this;
        }

        private static String normalizeTag(String raw) {
            String t = raw.trim();
            return t.startsWith("#") ? t : ("#" + t);
        }

        public Stream1LodConfig build() {
            // Enforce K3b invariant: holeFill4 completes strictly before Shell-1 backplate cull,
            // and Shell-1 backplate survives at least to solidifyFarMeters.
            if (holeFillEndFraction >= shell1CullFraction) {
                holeFillEndFraction = Math.max(0.30f, shell1CullFraction - 0.03f);
            }
            if (holeFillStartFraction >= holeFillEndFraction) {
                holeFillStartFraction = Math.max(0.10f, holeFillEndFraction - 0.05f);
            }
            if (shell1BackplateMeters < solidifyFarMeters) {
                shell1BackplateMeters = solidifyFarMeters;
            }
            return new Stream1LodConfig(this);
        }
    }
}
