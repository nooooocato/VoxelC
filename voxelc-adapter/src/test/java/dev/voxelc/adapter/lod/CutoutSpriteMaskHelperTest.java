package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.MinecraftSubchunkQuadCollector;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.material.MacroMaskRegistry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link CutoutSpriteMaskHelper} full-sprite UV alignment and animation guards. */
final class CutoutSpriteMaskHelperTest {

    private static final float U0 = 0.25f;
    private static final float V0 = 0.50f;
    private static final float U1 = 0.375f;
    private static final float V1 = 0.625f;
    private static final float DU = U1 - U0;
    private static final float DV = V1 - V0;

    @Test
    void acceptsIdentityFullSpriteStaticUvsWithinEpsilon() {
        assertTrue(
                CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                        U0, V0, DU, 0.0f, 0.0f, DV, U0, V0, U1, V1, false));
        assertTrue(
                CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                        U0 + 1e-5f, V0 - 1e-5f, DU, 1e-5f, -1e-5f, DV, U0, V0, U1, V1, false));
    }

    @Test
    void rejectsSubRectRotatedFlippedOutOfBoundsAndAnimatedSprites() {
        // Sub-rect (e.g., torch, fence, flower pot)
        assertFalse(
                CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                        U0 + 0.02f, V0, DU * 0.5f, 0.0f, 0.0f, DV, U0, V0, U1, V1, false));
        // 90-degree rotated
        assertFalse(
                CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                        U0, V1, 0.0f, -DV, DU, 0.0f, U0, V0, U1, V1, false));
        // 180-degree rotated / flipped U+V
        assertFalse(
                CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                        U1, V1, -DU, 0.0f, 0.0f, -DV, U0, V0, U1, V1, false));
        // Horizontally flipped U
        assertFalse(
                CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                        U1, V0, -DU, 0.0f, 0.0f, DV, U0, V0, U1, V1, false));
        // Out-of-bounds UV
        assertFalse(
                CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                        U0 - 0.01f, V0, DU, 0.0f, 0.0f, DV, U0, V0, U1, V1, false));
        // Animated sprite
        assertFalse(
                CutoutSpriteMaskHelper.isFullUnrotatedStaticSpriteUv(
                        U0, V0, DU, 0.0f, 0.0f, DV, U0, V0, U1, V1, true));
    }

    @Test
    void classifiesMinecraftTransposedBakedQuadUvOrientation() {
        assertEquals(
                CutoutSpriteMaskHelper.UvOrientation.TRANSPOSED,
                CutoutSpriteMaskHelper.classifyFullStaticSpriteUv(
                        U0, V0, 0.0f, DV, DU, 0.0f, U0, V0, U1, V1, false));
        assertEquals(
                CutoutSpriteMaskHelper.UvOrientation.IDENTITY,
                CutoutSpriteMaskHelper.classifyFullStaticSpriteUv(
                        U0, V0, DU, 0.0f, 0.0f, DV, U0, V0, U1, V1, false));
        assertEquals(
                CutoutSpriteMaskHelper.UvOrientation.NONE,
                CutoutSpriteMaskHelper.classifyFullStaticSpriteUv(
                        U0, V0, 0.0f, DV, DU, 0.0f, U0, V0, U1, V1, true));
    }

    @Test
    void exposesOpaqueRatioLookupViaRegistryWithSafeFallbacks() {
        MacroMaskRegistry registry = new MacroMaskRegistry();
        byte[] alpha = new byte[256];
        for (int i = 0; i < 192; i++) {
            alpha[i] = (byte) 0xFF;
        }
        int id = registry.registerOrGet("test:leaves", 2, 16, 16, alpha, false);
        assertEquals(0.75f, CutoutSpriteMaskHelper.opaqueRatio(registry, id), 1e-6f);
        assertEquals(0.0f, CutoutSpriteMaskHelper.opaqueRatio(registry, 0), 1e-6f);
        assertEquals(0.0f, CutoutSpriteMaskHelper.opaqueRatio(null, id), 1e-6f);
    }

    @Test
    void groupsWeightedExpandedVariantIndicesAcrossAllExpandedSlots() {
        Map<String, int[]> grouped =
                BlockMaterialRegistry.groupExpandedVariantIndices(
                        10,
                        4,
                        new int[] {3, 1},
                        List.of("minecraft:block/stone_a", "minecraft:block/stone_b"));
        assertArrayEquals(new int[] {10, 11, 12}, grouped.get("minecraft:block/stone_a"));
        assertArrayEquals(new int[] {13}, grouped.get("minecraft:block/stone_b"));
    }

    @Test
    void resolveMaskIdForOrientationUsesTransposedMaskForMinecraftCrossQuads() {
        MacroMaskRegistry registry = new MacroMaskRegistry();
        // 16x16 upright flower sprite: top-center (x=4..11, y=0..7) solid, bottom/sides empty.
        byte[] alpha = new byte[16 * 16];
        for (int y = 0; y < 8; y++) {
            for (int x = 4; x < 12; x++) {
                alpha[y * 16 + x] = (byte) 0xFF;
            }
        }
        int stdId =
                registry.registerOrGet(
                        "minecraft:block/oxeye_daisy", 2, 16, 16, alpha, false, 4, 1);
        assertEquals(
                stdId,
                MinecraftSubchunkQuadCollector.resolveMaskIdForOrientation(
                        registry,
                        "minecraft:block/oxeye_daisy",
                        CutoutSpriteMaskHelper.UvOrientation.IDENTITY,
                        false));

        int transId =
                MinecraftSubchunkQuadCollector.resolveMaskIdForOrientation(
                        registry,
                        "minecraft:block/oxeye_daisy",
                        CutoutSpriteMaskHelper.UvOrientation.TRANSPOSED,
                        false);
        assertTrue(
                transId > 0 && transId != stdId,
                "TRANSPOSED cross-quads must receive a transposed macro mask rather than the un-transposed mask");
        // In quadUv=(s=vertical V, t=horizontal U), top-center is (s=0.1, t=0.5) -> cell (cx=0,
        // cy=2).
        var transEntry = registry.getEntry(transId);
        assertEquals(
                MacroMaskHeaderLayout.MaskClassification.OPAQUE,
                transEntry.classifyCell(0, 2),
                "Top-center of upright flower must be OPAQUE in transposed mask");
        assertEquals(
                MacroMaskHeaderLayout.MaskClassification.EMPTY,
                transEntry.classifyCell(2, 0),
                "Bottom-left empty corner must be EMPTY in transposed mask");
        assertEquals(
                0,
                MinecraftSubchunkQuadCollector.resolveMaskIdForOrientation(
                        registry,
                        "minecraft:block/oxeye_daisy",
                        CutoutSpriteMaskHelper.UvOrientation.NONE,
                        false));
    }
}
