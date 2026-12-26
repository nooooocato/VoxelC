package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import org.junit.jupiter.api.Test;

/**
 * L0 tests for Track {@code U3} {@code FR-2b} / {@code FR-4} exact integer {@code 2×2×2} {@link
 * MacroCard16} rollup &amp; coplanar span stitching (verifying zero float drift, {@code P3} drop at
 * {@code LOD 2}, {@code LOD 3..4} {@code 100%} Stream-0 handoff, and {@code <= 192} node cap).
 */
final class MacroCard16RollupTest {

    @Test
    void stitchesCoplanarChildCardsAcrossOctantsWithoutFloatDriftAndDropsP3AtLod2() {
        int[][] octants = new int[8][];
        int matId = 31;
        int dSurv8 = MacroCard16.encodeSurvivalDistMeters(390.0f);
        // Octant 0 (ox=0,oy=0,oz=0) has a 16m-wide (64q) SOUTH fence card along x=[0..16m),
        // y=[0..1m), z=2m
        // plus one P3 crop card that MUST drop when rolling up to LOD 2.
        octants[0] =
                new int[] {
                    MacroCard16.packW0(0, 0, 8, 4, MacroCard16.BIAS_NONE),
                    MacroCard16.packW1(64, 4, matId, GeneralQuadLayout.LAYER_CUTOUT, true, false),
                    MacroCard16.packW2(0xA2824E, dSurv8),
                    MacroCard16.packW3(
                            15,
                            0,
                            0,
                            0,
                            0,
                            MacroCard16.PRIO_P1_FENCE_GRATE,
                            0,
                            false,
                            false,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5),
                    // P3 crop card (must be dropped on LOD 2 rollup)
                    MacroCard16.packW0(4, 4, 4, 4, MacroCard16.BIAS_CROP_LIFT),
                    MacroCard16.packW1(8, 4, 50, GeneralQuadLayout.LAYER_CUTOUT, true, true),
                    MacroCard16.packW2(0xE6C83A, MacroCard16.encodeSurvivalDistMeters(380.0f)),
                    MacroCard16.packW3(
                            15,
                            0,
                            0,
                            0,
                            0,
                            MacroCard16.PRIO_P3_CROP_FLORA,
                            0,
                            false,
                            false,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5)
                };
        // Octant 1 (ox=1 -> +16m = +64q) has the contiguous continuation of the SAME fence card at
        // x=[0..16m)!
        octants[1] =
                new int[] {
                    MacroCard16.packW0(0, 0, 8, 4, MacroCard16.BIAS_NONE),
                    MacroCard16.packW1(64, 4, matId, GeneralQuadLayout.LAYER_CUTOUT, true, false),
                    MacroCard16.packW2(0xA2824E, dSurv8),
                    MacroCard16.packW3(
                            15,
                            0,
                            0,
                            0,
                            0,
                            MacroCard16.PRIO_P1_FENCE_GRATE,
                            0,
                            false,
                            false,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5)
                };

        int[] lod2Cards = VclodV5Codec.rollupMacroCards2x2x2(octants, 16, 2);
        assertEquals(
                MacroCard16.INT_STRIDE,
                lod2Cards.length,
                "Adjacent coplanar octant 0 + octant 1 fence cards must stitch into 1 exact 32m card and drop P3");
        assertEquals(0, MacroCard16.unpackOxQ(lod2Cards[0]));
        assertEquals(
                128,
                MacroCard16.unpackSpanUQ(lod2Cards[1]),
                "Stitched 16m + 16m fence run must have exact integer spanU = 32m (128 quarter-meters)");
        assertEquals(4, MacroCard16.unpackSpanVQ(lod2Cards[1]));
        assertEquals(
                0xA2824E,
                MacroCard16.unpackTintRgb24(lod2Cards[2]),
                "Direct tintRgb24 must preserve color across rollup with zero BiomePalette dependency");

        // LOD 3..4 rollup MUST emit 0 MacroCard16 cards (100% Stream 0).
        assertEquals(0, VclodV5Codec.rollupMacroCards2x2x2(octants, 32, 3).length);
        assertEquals(0, VclodV5Codec.rollupMacroCards2x2x2(octants, 64, 4).length);
    }

    @Test
    void enforcesLod2CapOf192CardsInPriorityOrderP2ThenP1ThenP0() {
        int[][] octants = new int[8][];
        int cardsPerOct = 40; // 8 * 40 = 320 > 192 cap
        for (int oct = 0; oct < 8; oct++) {
            int[] arr = new int[cardsPerOct * MacroCard16.INT_STRIDE];
            for (int i = 0; i < cardsPerOct; i++) {
                int prio =
                        (i < 10)
                                ? MacroCard16.PRIO_P0_GLASS_PORTAL
                                : MacroCard16.PRIO_P2_BAMBOO_VINE;
                int base = i * MacroCard16.INT_STRIDE;
                // Distinct plane z = i*4 so cards cannot stitch and force cap enforcement.
                arr[base] = MacroCard16.packW0(0, 0, i * 4, 4, MacroCard16.BIAS_NONE);
                arr[base + 1] =
                        MacroCard16.packW1(
                                4, 4, 20 + prio, GeneralQuadLayout.LAYER_CUTOUT, true, false);
                arr[base + 2] = MacroCard16.packW2(0xFFFFFF, 0);
                arr[base + 3] =
                        MacroCard16.packW3(
                                15,
                                0,
                                0,
                                0,
                                0,
                                prio,
                                0,
                                false,
                                false,
                                GeneralQuadLayout.ALPHA_CUTOFF_0_5);
            }
            octants[oct] = arr;
        }
        int[] rolled = VclodV5Codec.rollupMacroCards2x2x2(octants, 16, 2);
        int count = rolled.length / MacroCard16.INT_STRIDE;
        assertEquals(
                MacroStream1ProxyExtractor.CAP_LOD2_NODE,
                count,
                "LOD 2 rollup must cap strictly at 192 MacroCard16 cards");
        int p0Kept = 0;
        for (int i = 0; i < count; i++) {
            if (MacroCard16.unpackPrio2(rolled[i * MacroCard16.INT_STRIDE + 3])
                    == MacroCard16.PRIO_P0_GLASS_PORTAL) {
                p0Kept++;
            }
        }
        assertTrue(
                p0Kept == 80,
                "All 80 P0 glass/portal cards must survive while excess P2 cards are trimmed, got "
                        + p0Kept);
    }
}
