package dev.voxelc.texture.cache;

import dev.voxelc.texture.mask.BakedMacroMask;
import dev.voxelc.texture.rule.ResolvedTextureRule;

import java.util.Objects;

/**
 * Immutable compiled sprite output containing GPU-agnostic KTX2 containers and optional 2-bit
 * macro-block cutout mask ready for runtime transcoding and Tier A GPU upload.
 *
 * @param spriteKey     canonical sprite identifier
 * @param cacheKey      64-character SHA-256 hex cache key
 * @param width         base width in texels
 * @param height        base height in texels
 * @param animFrames    animation frame count (KTX2 array layers)
 * @param effectiveRule resolved preprocessing rule applied during compilation
 * @param colorKtx2     GPU-agnostic KTX2 bytes for the color mip chain
 * @param alphaKtx2     optional GPU-agnostic KTX2 bytes for the standalone cutout alpha mip chain (nullable)
 * @param macroMask     optional baked 2-bit macro-block cutout mask (nullable)
 * @param cacheHit      {@code true} if served directly from {@link PackTextureDiskCache} without re-encoding
 */
public record CompiledTextureArtifact(
        String spriteKey,
        String cacheKey,
        int width,
        int height,
        int animFrames,
        ResolvedTextureRule effectiveRule,
        byte[] colorKtx2,
        byte[] alphaKtx2,
        BakedMacroMask macroMask,
        boolean cacheHit
) {

    public CompiledTextureArtifact {
        Objects.requireNonNull(spriteKey, "spriteKey");
        Objects.requireNonNull(cacheKey, "cacheKey");
        if (width <= 0 || height <= 0 || animFrames < 1) {
            throw new IllegalArgumentException("Invalid artifact dimensions");
        }
        Objects.requireNonNull(effectiveRule, "effectiveRule");
        Objects.requireNonNull(colorKtx2, "colorKtx2");
        colorKtx2 = colorKtx2.clone();
        alphaKtx2 = (alphaKtx2 == null) ? null : alphaKtx2.clone();
    }

    /** Returns a defensive copy of the color KTX2 bytes. */
    @Override
    public byte[] colorKtx2() {
        return colorKtx2.clone();
    }

    /** Returns a defensive copy of the standalone alpha KTX2 bytes, or {@code null} if non-cutout. */
    @Override
    public byte[] alphaKtx2() {
        return alphaKtx2 == null ? null : alphaKtx2.clone();
    }

    byte[] rawColorKtx2() {
        return colorKtx2;
    }

    byte[] rawAlphaKtx2() {
        return alphaKtx2;
    }
}
