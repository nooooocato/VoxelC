package dev.voxelc.core.hardware;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.testutil.HardwareProbeFixtures;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdaptiveParameterSolverTest {

    @Test
    void solvesHighEndDesktopImrRtx4090() {
        VulkanPhysicalDeviceInfo vk = HardwareProbeFixtures.rtx4090();

        AdaptiveParameterSolver.SolvedParameters solved = AdaptiveParameterSolver.solve(vk);

        assertEquals(GpuArchitectureTier.IMR_DISCRETE, solved.architectureTier());
        assertEquals(32, solved.tileWidth());
        assertEquals(32, solved.tileHeight());
        assertEquals(1, solved.subTileCount());
        assertEquals(16, solved.microMaxPixels());
        assertEquals(8, solved.microCutoutMaxPixels());
        assertEquals(256, solved.heavyTileChunkQuads());
        assertEquals(16, solved.rasterBatchSize());
        assertEquals(8, solved.translucentBatchSize());
        assertTrue(solved.shaderSharedInt64Atomics());
        assertTrue(solved.maxSetupQuads() <= FrameUniformsLayout.MAX_RASTER_QUADS);
        assertTrue(solved.maxResidentSections() <= PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS);

        HardwareSnapshot snapshot = solved.toHardwareSnapshot(vk);
        assertEquals(vk.deviceName(), snapshot.gpuName());
        assertEquals("IMR_DISCRETE", snapshot.architectureTier());
        assertEquals(128, snapshot.computeUnits());
        assertEquals(16, snapshot.rasterBatchSize());
        assertEquals(8, snapshot.translucentBatchSize());
        assertEquals(vk.samplerFilterMinmax(), snapshot.samplerFilterMinmax());
        HardwareSnapshot resized = AdaptiveParameterSolver.resolveSnapshotForViewport(snapshot, 1280, 720);
        assertEquals(snapshot.samplerFilterMinmax(), resized.samplerFilterMinmax());
    }

    @Test
    void solvesMidRangeDesktopPascal1070WithoutSharedAtomics() {
        VulkanPhysicalDeviceInfo vk = HardwareProbeFixtures.pascal1070();

        AdaptiveParameterSolver.SolvedParameters solved = AdaptiveParameterSolver.solve(vk);

        assertEquals(GpuArchitectureTier.IMR_DISCRETE, solved.architectureTier());
        assertEquals(15, solved.computeUnits());
        assertEquals(16, solved.microMaxPixels());
        assertEquals(8, solved.microCutoutMaxPixels());
        assertEquals(256, solved.heavyTileChunkQuads());
        assertEquals(12, solved.rasterBatchSize());
        assertEquals(8, solved.translucentBatchSize());
        assertFalse(solved.shaderSharedInt64Atomics());
    }

    @Test
    void solvesIntegrated32kSharedMemIntelIrisXe() {
        VulkanPhysicalDeviceInfo vk = HardwareProbeFixtures.intelIrisXe32k();

        AdaptiveParameterSolver.SolvedParameters solved = AdaptiveParameterSolver.solve(vk);

        assertEquals(GpuArchitectureTier.IMR_INTEGRATED, solved.architectureTier());
        assertEquals(16, solved.microMaxPixels());
        assertEquals(8, solved.microCutoutMaxPixels());
        assertEquals(256, solved.heavyTileChunkQuads());
        assertEquals(8, solved.rasterBatchSize());
        assertEquals(4, solved.translucentBatchSize());
    }

    @Test
    void solvesMobileTbdrArmMaliWithConservativeThresholds() {
        VulkanPhysicalDeviceInfo vk = HardwareProbeFixtures.armMaliTbdr();

        AdaptiveParameterSolver.SolvedParameters solved = AdaptiveParameterSolver.solve(vk);

        assertEquals(GpuArchitectureTier.TBDR, solved.architectureTier());
        assertEquals(32, solved.tileWidth());
        assertEquals(32, solved.tileHeight());
        assertEquals(1, solved.subTileCount());
        assertEquals(4, solved.microMaxPixels());
        assertEquals(4, solved.microCutoutMaxPixels());
        assertEquals(128, solved.heavyTileChunkQuads());
        assertEquals(8, solved.rasterBatchSize());
        assertEquals(4, solved.translucentBatchSize());
        assertFalse(solved.shaderSharedInt64Atomics());
        assertTrue(solved.maxResidentSections() <= FrameUniformsLayout.MAX_RESIDENT_SECTIONS);
    }

    @Test
    void solvesDynamicHeavyTileChunkQuadsFromViewportResolutionAndAspectRatio() {
        assertEquals(64, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 640, 480, 16));
        assertEquals(128, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 1280, 720, 16));
        assertEquals(256, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 1920, 1080, 16));
        assertEquals(512, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 3840, 2160, 16));
        assertEquals(128, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 2560, 480, 16));
    }

    @Test
    void resolveSnapshotForViewportCachesSteadyStateWithoutPerFrameReallocation() {
        VulkanPhysicalDeviceInfo gtx1070 = HardwareProbeFixtures.pascal1070();
        HardwareSnapshot base = AdaptiveParameterSolver.solve(gtx1070).toHardwareSnapshot(gtx1070);

        HardwareSnapshot first = AdaptiveParameterSolver.resolveSnapshotForViewport(base, 1280, 720);
        HardwareSnapshot second = AdaptiveParameterSolver.resolveSnapshotForViewport(base, 1280, 720);
        assertSame(first, second, "Steady-state viewport resolution must reuse cached HardwareSnapshot");

        HardwareSnapshot resized = AdaptiveParameterSolver.resolveSnapshotForViewport(base, 2560, 1440);
        assertNotSame(first, resized, "Viewport dimension change must recompute HardwareSnapshot");
        assertSame(resized, AdaptiveParameterSolver.resolveSnapshotForViewport(base, 2560, 1440));
    }
}
