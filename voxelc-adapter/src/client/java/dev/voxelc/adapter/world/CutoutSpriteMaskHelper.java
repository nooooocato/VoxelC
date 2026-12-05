package dev.voxelc.adapter.world;

import dev.voxelc.core.material.CutoutAlphaMaskRegistry;

/**
 * Stateless UV-alignment, animation-safety, and opaque-ratio helpers for cutout alpha masks.
 * All mutable sprite/mask caches live inside instance-scoped {@link CutoutSpriteMaskCache}.
 */
public final class CutoutSpriteMaskHelper {

    /** Allowed UV tolerance when verifying full unrotated sprite coverage. */
    public static final float UV_EPSILON = 1e-4f;

    /** Orientation of a full-sprite static UV mapping relative to {@code quadUv}. */
    public enum UvOrientation {
        NONE,
        IDENTITY,
        TRANSPOSED
    }

    private CutoutSpriteMaskHelper() {
    }

    /**
     * Returns the O(1) opaque cell ratio ({@code [0.0, 1.0]}) for {@code cutoutMaskId}, or
     * {@code 0.0f} if {@code registry} is {@code null} or {@code cutoutMaskId <= 0}.
     */
    public static float opaqueRatio(CutoutAlphaMaskRegistry registry, int cutoutMaskId) {
        return registry != null ? registry.opaqueRatio(cutoutMaskId) : 0.0f;
    }

    /**
     * Returns {@code true} only when {@code animated} is {@code false} and the quad's affine UV
     * basis {@code (u0, v0) + s*(duU, dvU) + t*(duV, dvV)} maps {@code [0,1]^2} strictly onto the
     * full unrotated, uncropped sprite rectangle {@code [spriteU0, spriteU1] x [spriteV0, spriteV1]}.
     */
    public static boolean isFullUnrotatedStaticSpriteUv(
            float u0,
            float v0,
            float duU,
            float dvU,
            float duV,
            float dvV,
            float spriteU0,
            float spriteV0,
            float spriteU1,
            float spriteV1,
            boolean animated
    ) {
        return classifyFullStaticSpriteUv(
                u0, v0, duU, dvU, duV, dvV, spriteU0, spriteV0, spriteU1, spriteV1, animated)
                == UvOrientation.IDENTITY;
    }

    /**
     * Classifies whether a quad's affine UV basis maps {@code [0,1]^2} strictly onto the full
     * static sprite rectangle in either {@link UvOrientation#IDENTITY} or
     * {@link UvOrientation#TRANSPOSED} (Minecraft {@code BakedQuad} corner order) orientation.
     */
    public static UvOrientation classifyFullStaticSpriteUv(
            float u0,
            float v0,
            float duU,
            float dvU,
            float duV,
            float dvV,
            float spriteU0,
            float spriteV0,
            float spriteU1,
            float spriteV1,
            boolean animated
    ) {
        if (animated) {
            return UvOrientation.NONE;
        }
        float spanU = spriteU1 - spriteU0;
        float spanV = spriteV1 - spriteV0;
        if (spanU <= UV_EPSILON || spanV <= UV_EPSILON) {
            return UvOrientation.NONE;
        }
        if (Math.abs(u0 - spriteU0) > UV_EPSILON || Math.abs(v0 - spriteV0) > UV_EPSILON) {
            return UvOrientation.NONE;
        }
        if (Math.abs(duU - spanU) <= UV_EPSILON
                && Math.abs(dvU) <= UV_EPSILON
                && Math.abs(duV) <= UV_EPSILON
                && Math.abs(dvV - spanV) <= UV_EPSILON) {
            return UvOrientation.IDENTITY;
        }
        if (Math.abs(duU) <= UV_EPSILON
                && Math.abs(dvU - spanV) <= UV_EPSILON
                && Math.abs(duV - spanU) <= UV_EPSILON
                && Math.abs(dvV) <= UV_EPSILON) {
            return UvOrientation.TRANSPOSED;
        }
        return UvOrientation.NONE;
    }
}
