package dev.voxelc.adapter.world;

/**
 * Pure UV-alignment, animation-safety, and sprite-alpha extraction helpers for wiring
 * {@link dev.voxelc.core.material.CutoutAlphaMaskRegistry} into {@link MinecraftSubchunkSource}.
 */
public final class CutoutSpriteMaskHelper {

    /** Allowed UV tolerance when verifying full unrotated sprite coverage. */
    public static final float UV_EPSILON = 1e-4f;

    private CutoutSpriteMaskHelper() {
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
        return false;
    }
}
