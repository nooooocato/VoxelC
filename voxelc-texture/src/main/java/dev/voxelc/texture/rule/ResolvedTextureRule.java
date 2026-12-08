package dev.voxelc.texture.rule;

import dev.voxelc.api.SpriteCompressionProfile;

import java.util.Locale;
import java.util.Objects;

/**
 * Effective, hardware-agnostic preprocessing rule resolved for a single sprite after merging
 * defaults, optional mod profile hint, wildcard overrides, and exact single-sprite overrides.
 *
 * @param colorProfile              semantic compression profile for RGB(A) color storage
 * @param alphaProfile              semantic compression profile for standalone cutout alpha storage
 * @param macroBlockEnabled         whether a dynamic 2-bit macro-block cutout mask should be baked
 * @param macroBlockCellSize        texels per macro-block cell edge ({@code >= 1})
 * @param macroBlockMaxMipThreshold maximum analytic mip level at which macro-block culling applies
 * @param alphaCutoff               cutout alpha threshold in {@code (0, 1]}
 * @param debugTargetOverride       optional hardware target override for diagnostics (nullable)
 */
public record ResolvedTextureRule(
        SpriteCompressionProfile colorProfile,
        SpriteCompressionProfile alphaProfile,
        boolean macroBlockEnabled,
        int macroBlockCellSize,
        int macroBlockMaxMipThreshold,
        float alphaCutoff,
        String debugTargetOverride
) {

    public ResolvedTextureRule {
        Objects.requireNonNull(colorProfile, "colorProfile");
        Objects.requireNonNull(alphaProfile, "alphaProfile");
        if (macroBlockCellSize <= 0) {
            throw new IllegalArgumentException("macroBlockCellSize must be > 0, got " + macroBlockCellSize);
        }
        if (macroBlockMaxMipThreshold < 0) {
            throw new IllegalArgumentException(
                    "macroBlockMaxMipThreshold must be >= 0, got " + macroBlockMaxMipThreshold);
        }
        if (!Float.isFinite(alphaCutoff) || alphaCutoff <= 0.0f || alphaCutoff > 1.0f) {
            throw new IllegalArgumentException("alphaCutoff must be in (0, 1], got " + alphaCutoff);
        }
        if (debugTargetOverride != null && debugTargetOverride.isBlank()) {
            debugTargetOverride = null;
        }
    }

    /**
     * Returns a deterministic canonical fingerprint string for GPU-agnostic SHA-256 cache keying.
     *
     * <p>Note: {@code debugTargetOverride} is excluded from the GPU-agnostic `.ktx2` source cache
     * fingerprint if unset, and included only when explicitly specified.
     *
     * @return canonical rule fingerprint string
     */
    public String canonicalFingerprint() {
        return String.format(
                Locale.ROOT,
                "color=%s;alpha=%s;macro=%b;cell=%d;maxMip=%d;cutoff=%.5f;debug=%s",
                colorProfile.name(),
                alphaProfile.name(),
                macroBlockEnabled,
                macroBlockCellSize,
                macroBlockMaxMipThreshold,
                alphaCutoff,
                debugTargetOverride == null ? "" : debugTargetOverride
        );
    }
}
