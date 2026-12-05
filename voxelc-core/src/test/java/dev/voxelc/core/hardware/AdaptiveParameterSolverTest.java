package dev.voxelc.core.hardware;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.testutil.HardwareProbeFixtures;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdaptiveParameterSolverTest {

    @Test
    void solvesHighEndDesktopImrRtx4090() {
        VulkanPhysicalDeviceInfo vk = HardwareProbeFixtures.rtx4090();
        OpenClDeviceInfo cl = HardwareProbeFixtures.rtx4090OpenCl();

        AdaptiveParameterSolver.SolvedParameters solved = AdaptiveParameterSolver.solve(vk, Optional.of(cl));

        assertEquals(GpuArchitectureTier.IMR_DISCRETE, solved.architectureTier());
        assertEquals(32, solved.tileWidth());
        assertEquals(32, solved.tileHeight());
        assertEquals(1, solved.subTileCount());
        assertEquals(16, solved.microMaxPixels());
        assertEquals(8, solved.microCutoutMaxPixels());
        assertEquals(256, solved.heavyTileChunkQuads());
        assertEquals(16, solved.rasterBatchSize());
        assertEquals(8, solved.translucentBatchSize());
        assertTrue(solved.useSharedInt64Atomics());
        assertTrue(solved.maxSetupQuads() <= FrameUniformsLayout.MAX_RASTER_QUADS);
        assertTrue(solved.maxResidentSections() <= FrameUniformsLayout.MAX_RESIDENT_SECTIONS);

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
        OpenClDeviceInfo cl = HardwareProbeFixtures.pascal1070OpenCl();

        AdaptiveParameterSolver.SolvedParameters solved = AdaptiveParameterSolver.solve(vk, Optional.of(cl));

        assertEquals(GpuArchitectureTier.IMR_DISCRETE, solved.architectureTier());
        assertEquals(16, solved.microMaxPixels());
        assertEquals(8, solved.microCutoutMaxPixels());
        assertEquals(256, solved.heavyTileChunkQuads());
        assertEquals(12, solved.rasterBatchSize());
        assertEquals(8, solved.translucentBatchSize());
        assertFalse(solved.useSharedInt64Atomics());
    }

    @Test
    void solvesIntegrated32kSharedMemIntelIrisXe() {
        VulkanPhysicalDeviceInfo vk = HardwareProbeFixtures.intelIrisXe32k();

        AdaptiveParameterSolver.SolvedParameters solved = AdaptiveParameterSolver.solve(vk, Optional.empty());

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

        AdaptiveParameterSolver.SolvedParameters solved = AdaptiveParameterSolver.solve(vk, Optional.empty());

        assertEquals(GpuArchitectureTier.TBDR, solved.architectureTier());
        assertEquals(32, solved.tileWidth());
        assertEquals(32, solved.tileHeight());
        assertEquals(1, solved.subTileCount());
        assertEquals(4, solved.microMaxPixels());
        assertEquals(4, solved.microCutoutMaxPixels());
        assertEquals(128, solved.heavyTileChunkQuads());
        assertEquals(8, solved.rasterBatchSize());
        assertEquals(4, solved.translucentBatchSize());
        assertFalse(solved.useSharedInt64Atomics());
        assertTrue(solved.maxResidentSections() <= FrameUniformsLayout.MAX_RESIDENT_SECTIONS);
    }

    @Test
    void solvesDynamicHeavyTileChunkQuadsFromViewportResolutionAndAspectRatio() {
        // 16-CU GTX 1070 baseline = 256 quads/chunk (saturationTiles = 1024).
        assertEquals(64, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 640, 480, 16));
        assertEquals(128, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 1280, 720, 16));
        assertEquals(256, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 1920, 1080, 16));
        assertEquals(512, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 3840, 2160, 16));
        // Ultrawide aspect >= 2.0 applies 0.85x effective tile factor (e.g. 2560x480 -> 1200*0.85=1020 < 1024 -> 128).
        assertEquals(128, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 2560, 480, 16));
    }
}
