package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.voxelc.schema.layout.QuadData;
import org.junit.jupiter.api.Test;

final class CoreLodSharedMathTest {

    @Test
    void macroTopDropMetersMatchesShaderScaleAndFluidInsetContracts() {
        assertEquals(0.0, QuadData.macroTopDropMeters(0, false, 8, true), 1e-9);
        // LOD 1 fine1m (1m cell): matches v2_types.slang evalQuadTopDropMeters (8 * 1 * 0.0625 =
        // 0.5m)
        assertEquals(
                0.5 + QuadData.FLUID_SURFACE_INSET_METERS,
                QuadData.macroTopDropMeters(1, true, 8, true),
                1e-9);
        assertEquals(0.0, QuadData.macroTopDropMeters(1, true, 0, false), 1e-9);
        // LOD 1 (2m cell): topDrop4 = 8 => 8 * 2 * 0.0625 = 1.0 m
        assertEquals(1.0, QuadData.macroTopDropMeters(1, false, 8, false), 1e-9);
        // LOD 2 (4m cell): topDrop4 = 4 => 4 * 4 * 0.0625 = 1.0 m, plus fluid inset
        assertEquals(
                1.0 + QuadData.FLUID_SURFACE_INSET_METERS,
                QuadData.macroTopDropMeters(2, false, 4, true),
                1e-9);
    }

    @Test
    void selectBaseLodMatchesRingBoundariesAndHandlesDegenerateInputs() {
        float[] rings = {144.0f, 320.0f, 700.0f, 1500.0f, 2048.0f};
        assertEquals(0, LodParameterSolver.selectBaseLod(0.0, rings, 4));
        assertEquals(0, LodParameterSolver.selectBaseLod(144.0, rings, 4));
        assertEquals(1, LodParameterSolver.selectBaseLod(144.1, rings, 4));
        assertEquals(1, LodParameterSolver.selectBaseLod(320.0, rings, 4));
        assertEquals(2, LodParameterSolver.selectBaseLod(321.0, rings, 4));
        assertEquals(3, LodParameterSolver.selectBaseLod(1000.0, rings, 4));
        assertEquals(4, LodParameterSolver.selectBaseLod(1800.0, rings, 4));
        assertEquals(2, LodParameterSolver.selectBaseLod(1800.0, rings, 2));
        assertEquals(0, LodParameterSolver.selectBaseLod(500.0, null, 4));
        assertEquals(0, LodParameterSolver.selectBaseLod(500.0, rings, 0));
        assertEquals(2, LodParameterSolver.selectBaseLod(500.0, new float[] {100.0f, 200.0f}, 4));
    }
}
