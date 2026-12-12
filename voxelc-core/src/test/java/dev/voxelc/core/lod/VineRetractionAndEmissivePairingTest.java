package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 verification for V1/V2 vine retraction ({@code key_k = D_chain * (1 - 0.6 * k / N)} on
 * horizontal {@code d_xz} + shared column hash), progressive plane ranks (cross {@code 2->1->0},
 * crop {@code 4->2->0}, fire {@code 5->2}), and cell-level emissive lifetime pairing.
 */
final class VineRetractionAndEmissivePairingTest {

    @Test
    void v1DefaultVineRetractsMonotonicallyBottomToTopWithoutFloatingMidAirFragments() {
        int strandLen = 8;
        float dChain = 96.0f;
        int[] keys = new int[strandLen];
        for (int k = 0; k < strandLen; k++) {
            keys[k] = Stream1BskRules.computeVineSurvivalKey(
                    k, strandLen, dChain, Stream1LodConfig.VineRetractionMode.V1_ANCHOR_RETRACT);
        }
        // Top anchor k=0 must have highest survival key; bottom tip k=7 lowest.
        for (int k = 1; k < strandLen; k++) {
            assertTrue(keys[k - 1] > keys[k],
                    "V1 vine survival key must decrease monotonically from top anchor k=0 to bottom tip");
        }
        assertEquals(BskSurvivalCodec.encodeMeters(dChain), keys[0],
                "Top anchor (k=0) must retain full D_chain");

        // For any fixed column XZ hash and any horizontal distance d_xz, surviving blocks MUST form
        // a contiguous prefix [0..m] anchored at the top (zero floating bottom fragments!).
        float rLive = 160.0f;
        for (float colHash : new float[]{0.0f, 0.37f, 0.73f, 1.0f}) {
            for (float dXz = 10.0f; dXz <= 140.0f; dXz += 5.0f) {
                boolean sawCulled = false;
                for (int k = 0; k < strandLen; k++) {
                    boolean alive = Stream1BskRules.survivesVineAtHorizontalDist(dXz, keys[k], rLive, colHash);
                    if (!alive) {
                        sawCulled = true;
                    } else {
                        assertFalse(sawCulled,
                                "Floating vine fragment detected at k=" + k + " dXz=" + dXz + " hash=" + colHash);
                    }
                }
            }
        }
    }

    @Test
    void v2OptionalWholeStrandSharesIdenticalSurvivalKeyAcrossAllRanks() {
        float dChain = 96.0f;
        int expected = BskSurvivalCodec.encodeMeters(dChain);
        for (int k = 0; k < 10; k++) {
            assertEquals(expected,
                    Stream1BskRules.computeVineSurvivalKey(
                            k, 10, dChain, Stream1LodConfig.VineRetractionMode.V2_WHOLE_STRAND),
                    "V2 whole-strand mode must give every rank the identical D_chain key");
        }
    }

    @Test
    void progressivePlaneRanksGroupOppositeFacesAndStepDownCrossCropAndFireCleanly() {
        Stream1LodConfig cfg = Stream1LodConfig.DEFAULTS;

        // 2-plane cross with front+back faces per plane (4 quads total -> 2 distinct plane ranks 0 and 1).
        Stream1InputQuadBuffer cross = new Stream1InputQuadBuffer(16);
        // Plane 0 front & back
        cross.add(0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f, 0f,
                GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, -1, 0xF0F0F0F0, 0);
        cross.add(1f, 0f, 1f, 0f, 0f, 0f, 1f, 1f, 1f,
                GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, -1, 0xF0F0F0F0, 0);
        // Plane 1 front & back
        cross.add(1f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 0f,
                GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, -1, 0xF0F0F0F0, 0);
        cross.add(0f, 0f, 1f, 1f, 0f, 0f, 0f, 1f, 1f,
                GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, -1, 0xF0F0F0F0, 0);

        int[] ranks = new int[4];
        Stream1BskRules.assignPlaneRanks(cross, ranks);
        assertEquals(0, ranks[0]);
        assertEquals(0, ranks[1], "Back face of Plane 0 must share Plane Rank 0");
        assertEquals(1, ranks[2]);
        assertEquals(1, ranks[3], "Back face of Plane 1 must share Plane Rank 1");

        // Cross 2 -> 1 -> 0 (prominent rank 0 bridges to 1.0 * R_live via KEY_PROMINENT_BRIDGE)
        assertEquals(BskSurvivalCodec.KEY_PROMINENT_BRIDGE,
                Stream1BskRules.computeCrossPlaneSurvivalKey(0, true, cfg));
        int regularPrimary = Stream1BskRules.computeCrossPlaneSurvivalKey(0, false, cfg);
        int secondary = Stream1BskRules.computeCrossPlaneSurvivalKey(1, true, cfg);
        assertTrue(regularPrimary > secondary, "Cross primary plane must outlive secondary plane");

        // Crop 4 -> 2 -> 0
        int crop0 = Stream1BskRules.computeCropPlaneSurvivalKey(0, cfg);
        int crop1 = Stream1BskRules.computeCropPlaneSurvivalKey(1, cfg);
        int crop2 = Stream1BskRules.computeCropPlaneSurvivalKey(2, cfg);
        int crop3 = Stream1BskRules.computeCropPlaneSurvivalKey(3, cfg);
        assertEquals(crop0, crop1);
        assertEquals(crop2, crop3);
        assertTrue(crop0 > crop2, "Crop primary planes (0..1) must outlive secondary planes (2..3)");

        // Fire 5 -> 2
        assertEquals(BskSurvivalCodec.KEY_ALWAYS_KEEP, Stream1BskRules.computeFirePlaneSurvivalKey(0, cfg));
        assertEquals(BskSurvivalCodec.KEY_ALWAYS_KEEP, Stream1BskRules.computeFirePlaneSurvivalKey(1, cfg));
        int fireOuter = Stream1BskRules.computeFirePlaneSurvivalKey(2, cfg);
        assertTrue(fireOuter > 0 && fireOuter < BskSurvivalCodec.KEY_ALWAYS_KEEP,
                "Fire outer flicker planes (2..4) must thin at finite fireOuterMeters");
    }

    @Test
    void cellEmissivePairingProtectsWholeCellAndDecouplesFromUnshadedAndAlphaCutoff() {
        // Firefly bush: 1 non-emissive foliage cross quad (ALPHA_CUTOFF_0_5) + 1 glowing firefly quad
        Stream1InputQuadBuffer fireflyBush = new Stream1InputQuadBuffer(16);
        fireflyBush.addWithCutoff(0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f, 0f,
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5, false, null,
                0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, -1, 0xF0F0F0F0, 0);
        fireflyBush.addWithCutoff(0.2f, 0.2f, 0.2f, 0.8f, 0.2f, 0.8f, 0.2f, 0.8f, 0.2f,
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_1, true, null,
                0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, -1, 0xF0F0F0F0, 0);
        assertTrue(Stream1BskRules.resolveCellEmissivePaired(false, 2, fireflyBush),
                "Any intrinsically emissive quad in the cell must pair the entire cell");

        // Torch/lantern with stateLightEmission >= 4 even if quad emissive flags are false
        Stream1InputQuadBuffer lantern = new Stream1InputQuadBuffer(16);
        lantern.addWithCutoff(0.3f, 0f, 0.3f, 0.7f, 0f, 0.3f, 0.3f, 0.5f, 0.3f,
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5, false, null,
                0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, -1, 0xF0F0F0F0, 0);
        assertTrue(Stream1BskRules.resolveCellEmissivePaired(false, 15, lantern),
                "stateLightEmission >= 4 must protect entire lantern/torch cell");

        // Non-emissive plant using ALPHA_CUTOFF_0_1 with emission=0 must NOT falsely trigger emissive pairing!
        Stream1InputQuadBuffer nonEmissiveAlpha01 = new Stream1InputQuadBuffer(16);
        nonEmissiveAlpha01.addWithCutoff(0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f, 0f,
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_1, false, null,
                0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, -1, 0xF0F0F0F0, 0);
        assertFalse(Stream1BskRules.resolveCellEmissivePaired(false, 0, nonEmissiveAlpha01),
                "ALPHA_CUTOFF_0_1 alone without emission must NEVER falsely trigger cell emissive pairing");
    }
}
