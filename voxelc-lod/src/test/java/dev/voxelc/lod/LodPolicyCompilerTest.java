package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * L0 unit tests for {@link LodPolicyCompiler} and {@link CompiledLodPolicyTable} (Track U2 FR-4 /
 * K3b).
 */
final class LodPolicyCompilerTest {

    @Test
    void validPolicyPreservesK3bSolidifyBeforeInnerCullAndMonotonicShiftsAndRadii() {
        LodPolicyCompiler.PolicySpec spec =
                new LodPolicyCompiler.PolicySpec(
                        36.0f,
                        44.0f,
                        16,
                        false,
                        false,
                        false,
                        List.of(
                                new LodPolicyCompiler.TierOverride(
                                        0,
                                        true,
                                        0,
                                        0,
                                        128.0f,
                                        CompiledLodPolicyTable.Representation.LIVE_HYBRID),
                                new LodPolicyCompiler.TierOverride(
                                        1,
                                        true,
                                        1,
                                        0,
                                        256.0f,
                                        CompiledLodPolicyTable.Representation.BAKED_VOXEL),
                                new LodPolicyCompiler.TierOverride(
                                        5,
                                        false,
                                        4,
                                        2,
                                        16384.0f,
                                        CompiledLodPolicyTable.Representation.FAR_HEIGHTFIELD)));

        LodPolicyCompiler.CompileResult result = LodPolicyCompiler.compile(spec, 16, false);
        assertFalse(result.hadRejections());
        assertTrue(result.warnings().isEmpty());

        CompiledLodPolicyTable table = result.table();
        assertTrue(
                table.solidifyDistMeters() <= table.innerCullDistMeters(),
                "K3b: solidifyDist must remain <= innerCullDist");
        assertEquals(36.0f, table.solidifyDistMeters());
        assertEquals(44.0f, table.innerCullDistMeters());
        assertEquals(16, table.liveLod0MaxRadiusChunks());
        assertTrue(table.watertightEnforced());
        assertTrue(table.atomicSwapEnforced());
        assertFalse(table.netherHeightfieldEnabled());

        for (int i = 1; i < CompiledLodPolicyTable.TIER_COUNT; i++) {
            assertTrue(
                    table.tier(i).geomLevel().geomIndex()
                            >= table.tier(i - 1).geomLevel().geomIndex(),
                    "cellShift must be monotonically non-decreasing");
            assertTrue(
                    table.tier(i).nodeShift() >= table.tier(i - 1).nodeShift(),
                    "nodeShift must be monotonically non-decreasing");
            assertTrue(
                    table.tierMaxRadiusBlocks(i) >= table.tierMaxRadiusBlocks(i - 1),
                    "R[i] must be monotonically non-decreasing");
        }
    }

    @Test
    void compilerClampsOrRejectsK3bViolationNonMonotonicLiveGtRdNetherHfAndWatertightDisable() {
        LodPolicyCompiler.PolicySpec illegal =
                new LodPolicyCompiler.PolicySpec(
                        52.0f, // illegal: solidifyDist > innerCullDist (36m)
                        36.0f,
                        48, // illegal: LIVE_HYBRID 48c > Vanilla RD 16c
                        true, // illegal: try enable Nether heightfield
                        true, // illegal: try disable watertightness
                        true, // illegal: try disable atomic swaps
                        List.of(
                                // illegal: attempt to shrink LOD 1 cellShift or nodeShift below LOD
                                // 0
                                new LodPolicyCompiler.TierOverride(
                                        1,
                                        true,
                                        0,
                                        0,
                                        64.0f,
                                        CompiledLodPolicyTable.Representation.BAKED_VOXEL),
                                // illegal: try decreasing LOD 2 geomLevel/radius vs LOD 1 and
                                // enabling HF in Nether
                                new LodPolicyCompiler.TierOverride(
                                        2,
                                        true,
                                        0,
                                        0,
                                        32.0f,
                                        CompiledLodPolicyTable.Representation.FAR_HEIGHTFIELD)));

        LodPolicyCompiler.CompileResult result = LodPolicyCompiler.compile(illegal, 16, true);
        assertTrue(
                result.hadRejections(),
                "Illegal overrides must trigger compiler rejections/clamps");
        assertFalse(result.warnings().isEmpty());

        CompiledLodPolicyTable table = result.table();
        // K3b enforced
        assertTrue(
                table.solidifyDistMeters() <= table.innerCullDistMeters(),
                "K3b must clamp solidifyDist <= innerCullDist");
        assertEquals(36.0f, table.solidifyDistMeters());
        assertEquals(36.0f, table.innerCullDistMeters());
        // LIVE <= RD enforced
        assertEquals(
                16,
                table.liveLod0MaxRadiusChunks(),
                "LIVE_HYBRID radius must never exceed Vanilla RD");
        // Watertight + atomic invariants preserved
        assertTrue(table.watertightEnforced(), "Watertight invariant must never be disabled");
        assertTrue(table.atomicSwapEnforced(), "Atomic swap invariant must never be disabled");
        // Nether heightfield rejected cleanly
        assertFalse(table.netherHeightfieldEnabled(), "Nether heightfield must stay rejected");
        for (int i = 0; i < CompiledLodPolicyTable.TIER_COUNT; i++) {
            assertFalse(
                    table.tier(i).representation()
                                    == CompiledLodPolicyTable.Representation.FAR_HEIGHTFIELD
                            && table.tier(i).activeInRuntime(),
                    "FAR_HEIGHTFIELD must stay inactive in ceiling/Nether dimensions");
            if (i > 0) {
                assertTrue(
                        table.tier(i).geomLevel().geomIndex()
                                >= table.tier(i - 1).geomLevel().geomIndex());
                assertTrue(table.tierMaxRadiusBlocks(i) >= table.tierMaxRadiusBlocks(i - 1));
            }
        }
    }
}
