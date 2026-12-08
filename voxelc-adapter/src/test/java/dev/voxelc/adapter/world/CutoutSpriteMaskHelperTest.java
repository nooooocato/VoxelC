package dev.voxelc.adapter.world;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link CutoutSpriteMaskHelper} full-sprite UV alignment and animation guards.
 */
final class CutoutSpriteMaskHelperTest {

    private static final float U0 = 0.25f;
    private static final float V0 = 0.50f;
    private static final float U1 = 0.375f;
    private static final float V1 = 0.625f;
    private static final float DU = U1 - U0;
    private static final float DV = V1 - V0;

    @Test
    void acceptsIdentityFullSpriteStaticUvsWithinEpsilon() {
        assertTrue(CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                U0, V0, DU, 0.0f, 0.0f, DV, U0, V0, U1, V1, false));
        assertTrue(CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                U0 + 1e-5f, V0 - 1e-5f, DU, 1e-5f, -1e-5f, DV, U0, V0, U1, V1, false));
    }

    @Test
    void rejectsSubRectRotatedFlippedOutOfBoundsAndAnimatedSprites() {
        // Sub-rect (e.g., torch, fence, flower pot)
        assertFalse(CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                U0 + 0.02f, V0, DU * 0.5f, 0.0f, 0.0f, DV, U0, V0, U1, V1, false));
        // 90-degree rotated
        assertFalse(CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                U0, V1, 0.0f, -DV, DU, 0.0f, U0, V0, U1, V1, false));
        // 180-degree rotated / flipped U+V
        assertFalse(CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                U1, V1, -DU, 0.0f, 0.0f, -DV, U0, V0, U1, V1, false));
        // Horizontally flipped U
        assertFalse(CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                U1, V0, -DU, 0.0f, 0.0f, DV, U0, V0, U1, V1, false));
        // Out-of-bounds UV
        assertFalse(CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                U0 - 0.01f, V0, DU, 0.0f, 0.0f, DV, U0, V0, U1, V1, false));
        // Animated sprite
        assertFalse(CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                U0, V0, DU, 0.0f, 0.0f, DV, U0, V0, U1, V1, true));
    }

    @Test
    void classifiesMinecraftTransposedBakedQuadUvOrientation() {
        org.junit.jupiter.api.Assertions.assertEquals(
                CutoutSpriteMaskHelper.UvOrientation.TRANSPOSED,
                CutoutSpriteMaskHelper.classifyFullStaticSpriteUv(
                        U0, V0, 0.0f, DV, DU, 0.0f, U0, V0, U1, V1, false));
        org.junit.jupiter.api.Assertions.assertEquals(
                CutoutSpriteMaskHelper.UvOrientation.IDENTITY,
                CutoutSpriteMaskHelper.classifyFullStaticSpriteUv(
                        U0, V0, DU, 0.0f, 0.0f, DV, U0, V0, U1, V1, false));
        org.junit.jupiter.api.Assertions.assertEquals(
                CutoutSpriteMaskHelper.UvOrientation.NONE,
                CutoutSpriteMaskHelper.classifyFullStaticSpriteUv(
                        U0, V0, 0.0f, DV, DU, 0.0f, U0, V0, U1, V1, true));
    }

    @Test
    void exposesOpaqueRatioLookupViaRegistryWithSafeFallbacks() {
        dev.voxelc.core.material.MacroMaskRegistry registry =
                new dev.voxelc.core.material.MacroMaskRegistry();
        byte[] alpha = new byte[256];
        for (int i = 0; i < 192; i++) {
            alpha[i] = (byte) 0xFF;
        }
        int id = registry.registerOrGet("test:leaves", 2, 16, 16, alpha, false);
        org.junit.jupiter.api.Assertions.assertEquals(
                0.75f, CutoutSpriteMaskHelper.opaqueRatio(registry, id), 1e-6f);
        org.junit.jupiter.api.Assertions.assertEquals(
                0.0f, CutoutSpriteMaskHelper.opaqueRatio(registry, 0), 1e-6f);
        org.junit.jupiter.api.Assertions.assertEquals(
                0.0f, CutoutSpriteMaskHelper.opaqueRatio(null, id), 1e-6f);
    }

    @Test
    void groupsWeightedExpandedVariantIndicesAcrossAllExpandedSlots() {
        java.util.Map<String, int[]> grouped = BlockMaterialRegistry.groupExpandedVariantIndices(
                10, 4, new int[]{3, 1}, java.util.List.of("minecraft:block/stone_a", "minecraft:block/stone_b"));
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                new int[]{10, 11, 12}, grouped.get("minecraft:block/stone_a"));
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                new int[]{13}, grouped.get("minecraft:block/stone_b"));
    }
}
