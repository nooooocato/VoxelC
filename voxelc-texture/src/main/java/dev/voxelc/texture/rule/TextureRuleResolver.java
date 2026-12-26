package dev.voxelc.texture.rule;

import dev.voxelc.api.SpriteCompressionProfile;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Thread-safe 3-tier layered rule resolver merging {@link TextureRuleConfig.Defaults}, optional mod
 * {@link SpriteCompressionProfile} hints, wildcard glob overrides, and exact single-sprite
 * overrides into an immutable {@link ResolvedTextureRule}.
 */
public final class TextureRuleResolver {

    private record CompiledWildcard(Pattern pattern, TextureRuleConfig.RuleOverride override) {}

    private final TextureRuleConfig config;
    private final List<CompiledWildcard> compiledWildcards;
    private final Map<String, TextureRuleConfig.RuleOverride> exactOverrides;

    /**
     * Constructs a resolver backed by {@code config} and pre-compiles all wildcard glob patterns.
     *
     * @param config validated texture rule configuration
     */
    public TextureRuleResolver(TextureRuleConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        List<CompiledWildcard> compiled = new ArrayList<>(config.wildcardOverrides().size());
        for (TextureRuleConfig.RuleOverride override : config.wildcardOverrides()) {
            compiled.add(new CompiledWildcard(compileGlob(override.match()), override));
        }
        this.compiledWildcards = List.copyOf(compiled);
        this.exactOverrides = config.exactOverrides();
    }

    /** Returns the underlying immutable {@link TextureRuleConfig}. */
    public TextureRuleConfig config() {
        return config;
    }

    /**
     * Resolves the effective rule for a sprite with no mod profile hint.
     *
     * @param spriteKey canonical sprite key (e.g., {@code "minecraft:block/oak_leaves"})
     * @param width sprite width in texels ({@code > 0})
     * @param height sprite height in texels ({@code > 0})
     * @param isCutout whether the sprite is used in cutout alpha-tested rendering
     * @return resolved immutable {@link ResolvedTextureRule}
     */
    public ResolvedTextureRule resolve(String spriteKey, int width, int height, boolean isCutout) {
        return resolve(spriteKey, width, height, isCutout, null);
    }

    /**
     * Resolves the effective rule for a sprite across all 3 tiers: {@code defaults (+ optional mod
     * profileHint) -> wildcard overrides -> exact override}.
     *
     * @param spriteKey canonical sprite key
     * @param width sprite width in texels ({@code > 0})
     * @param height sprite height in texels ({@code > 0})
     * @param isCutout whether the sprite is used in cutout alpha-tested rendering
     * @param profileHint optional mod compression profile hint (nullable)
     * @return resolved immutable {@link ResolvedTextureRule}
     */
    public ResolvedTextureRule resolve(
            String spriteKey,
            int width,
            int height,
            boolean isCutout,
            SpriteCompressionProfile profileHint) {
        Objects.requireNonNull(spriteKey, "spriteKey");
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Sprite dimensions must be positive: " + width + "x" + height);
        }

        TextureRuleConfig.Defaults d = config.defaultSettings();
        int maxDim = Math.max(width, height);
        boolean isLowRes = maxDim <= d.losslessMaxRes();

        MutableRule state =
                new MutableRule(
                        profileHint != null
                                ? profileHint
                                : (isLowRes
                                        ? SpriteCompressionProfile.LOSSLESS
                                        : d.highResColorProfile()),
                        isLowRes ? SpriteCompressionProfile.LOSSLESS : d.cutoutAlphaProfile(),
                        isCutout && d.macroBlockEnabled() && maxDim >= d.macroBlockEnabledMinRes(),
                        d.macroBlockCellSize(),
                        d.macroBlockMaxMipThreshold(),
                        d.alphaCutoff(),
                        null);

        for (CompiledWildcard wildcard : compiledWildcards) {
            if (wildcard.pattern().matcher(spriteKey).matches()) {
                state.apply(wildcard.override(), isCutout);
            }
        }

        TextureRuleConfig.RuleOverride exact = exactOverrides.get(spriteKey);
        if (exact != null) {
            state.apply(exact, isCutout);
        }

        return state.toImmutable();
    }

    private static Pattern compileGlob(String glob) {
        StringBuilder regex = new StringBuilder(glob.length() + 16);
        regex.append('^');
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            switch (c) {
                case '*' -> regex.append(".*");
                case '?' -> regex.append('.');
                case '.', '\\', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|' -> {
                    regex.append('\\').append(c);
                }
                default -> regex.append(c);
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString());
    }

    private static final class MutableRule {
        SpriteCompressionProfile colorProfile;
        SpriteCompressionProfile alphaProfile;
        boolean macroBlockEnabled;
        int macroBlockCellSize;
        int macroBlockMaxMipThreshold;
        float alphaCutoff;
        String debugTargetOverride;

        MutableRule(
                SpriteCompressionProfile colorProfile,
                SpriteCompressionProfile alphaProfile,
                boolean macroBlockEnabled,
                int macroBlockCellSize,
                int macroBlockMaxMipThreshold,
                float alphaCutoff,
                String debugTargetOverride) {
            this.colorProfile = colorProfile;
            this.alphaProfile = alphaProfile;
            this.macroBlockEnabled = macroBlockEnabled;
            this.macroBlockCellSize = macroBlockCellSize;
            this.macroBlockMaxMipThreshold = macroBlockMaxMipThreshold;
            this.alphaCutoff = alphaCutoff;
            this.debugTargetOverride = debugTargetOverride;
        }

        void apply(TextureRuleConfig.RuleOverride override, boolean isCutout) {
            if (override.colorProfile() != null) {
                colorProfile = override.colorProfile();
            }
            if (override.alphaProfile() != null) {
                alphaProfile = override.alphaProfile();
            }
            if (override.macroBlockEnabled() != null) {
                macroBlockEnabled = isCutout && override.macroBlockEnabled();
            }
            if (override.macroBlockCellSize() != null) {
                macroBlockCellSize = override.macroBlockCellSize();
            }
            if (override.macroBlockMaxMipThreshold() != null) {
                macroBlockMaxMipThreshold = override.macroBlockMaxMipThreshold();
            }
            if (override.alphaCutoff() != null) {
                alphaCutoff = override.alphaCutoff();
            }
            if (override.debugTargetOverride() != null) {
                debugTargetOverride = override.debugTargetOverride();
            }
        }

        ResolvedTextureRule toImmutable() {
            return new ResolvedTextureRule(
                    colorProfile,
                    alphaProfile,
                    macroBlockEnabled,
                    macroBlockCellSize,
                    macroBlockMaxMipThreshold,
                    alphaCutoff,
                    debugTargetOverride);
        }
    }
}
