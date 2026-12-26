package dev.voxelc.core.hardware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.testutil.HardwareProbeFixtures;
import java.util.Map;
import org.junit.jupiter.api.Test;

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
        HardwareSnapshot resized =
                AdaptiveParameterSolver.resolveSnapshotForViewport(snapshot, 1280, 720);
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
        assertEquals(
                64, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 640, 480, 16));
        assertEquals(
                128, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 1280, 720, 16));
        assertEquals(
                256, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 1920, 1080, 16));
        assertEquals(
                512, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 3840, 2160, 16));
        assertEquals(
                128, AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(256, 2560, 480, 16));
    }

    @Test
    void resolveSnapshotForViewportCachesSteadyStateWithoutPerFrameReallocation() {
        VulkanPhysicalDeviceInfo gtx1070 = HardwareProbeFixtures.pascal1070();
        HardwareSnapshot base = AdaptiveParameterSolver.solve(gtx1070).toHardwareSnapshot(gtx1070);

        HardwareSnapshot first =
                AdaptiveParameterSolver.resolveSnapshotForViewport(base, 1280, 720);
        HardwareSnapshot second =
                AdaptiveParameterSolver.resolveSnapshotForViewport(base, 1280, 720);
        assertSame(
                first,
                second,
                "Steady-state viewport resolution must reuse cached HardwareSnapshot");

        HardwareSnapshot resized =
                AdaptiveParameterSolver.resolveSnapshotForViewport(base, 2560, 1440);
        assertNotSame(first, resized, "Viewport dimension change must recompute HardwareSnapshot");
        assertSame(resized, AdaptiveParameterSolver.resolveSnapshotForViewport(base, 2560, 1440));
    }

    @Test
    void solvesCarbonFourTierArenaCapacitiesAndEnforces8GbCap() {
        // 1. < 4 GiB / TBDR
        VmaBufferFactory.ArenaCapacityConfig tbdr =
                AdaptiveParameterSolver.solveArenaCapacityConfig(
                        HardwareProbeFixtures.armMaliTbdr());
        assertEquals(2_097_152, tbdr.voxelQuadCapacity());
        assertEquals(524_288, tbdr.generalQuadCapacity());
        assertEquals(16_384, tbdr.maxSectionSlots());
        assertEquals(4_096, tbdr.maxLightGridSlots());
        assertEquals(8_192, tbdr.maxBiomePaletteSlots());

        // 2. 4..6 GiB entry discrete
        VulkanPhysicalDeviceInfo entry6Gb =
                VulkanPhysicalDeviceInfo.builder()
                        .deviceName("NVIDIA GeForce GTX 1660")
                        .vendorId(0x10DE)
                        .deviceId(0x2184)
                        .deviceType(2)
                        .apiVersion((1 << 22) | (2 << 12))
                        .maxComputeSharedMemorySize(49_152)
                        .maxComputeWorkGroupInvocations(1024)
                        .subgroupSize(32)
                        .minSubgroupSize(32)
                        .maxSubgroupSize(32)
                        .computeUnits(22)
                        .dedicatedVramBytes(6L << 30)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .bindlessTextures(true)
                        .build();
        VmaBufferFactory.ArenaCapacityConfig mid6Gb =
                AdaptiveParameterSolver.solveArenaCapacityConfig(entry6Gb);
        assertEquals(8_388_608, mid6Gb.voxelQuadCapacity());
        assertEquals(2_097_152, mid6Gb.generalQuadCapacity());
        assertEquals(65_536, mid6Gb.maxSectionSlots());
        assertEquals(8_192, mid6Gb.maxLightGridSlots());
        assertEquals(32_768, mid6Gb.maxBiomePaletteSlots());

        // 3. 8 GiB baseline (GTX 1070): 384 MiB VOXEL_QUADS + 640 MiB STATIC_GENERAL_QUAD + 128 MiB
        // BIOME_PALETTE
        VmaBufferFactory.ArenaCapacityConfig gtx1070 =
                AdaptiveParameterSolver.solveArenaCapacityConfig(
                        HardwareProbeFixtures.pascal1070());
        assertEquals(50_331_648, gtx1070.voxelQuadCapacity());
        assertEquals(8_388_608, gtx1070.generalQuadCapacity());
        assertEquals(262_144, gtx1070.maxSectionSlots());
        assertEquals(32_768, gtx1070.maxLightGridSlots());
        assertEquals(131_072, gtx1070.maxBiomePaletteSlots());
        Map<ArenaPoolId, VmaBufferFactory.PoolSpec> specs8Gb =
                VmaBufferFactory.createDecoupledArenaPoolSpecs(gtx1070);
        assertEquals(384L << 20, specs8Gb.get(ArenaPoolId.QUAD_DATA).byteSize());
        assertEquals(640L << 20, specs8Gb.get(ArenaPoolId.STATIC_GENERAL_QUAD).byteSize());
        assertEquals(128L << 20, specs8Gb.get(ArenaPoolId.BIOME_PALETTE).byteSize());
        long total8Gb =
                VmaBufferFactory.totalPoolBytes(specs8Gb)
                        + VmaBufferFactory.CLIPMAP_VOLUME_3D_BYTES;
        assertTrue(
                total8Gb <= VmaBufferFactory.VRAM_8GB_ARENA_AND_VOLUME_CAP_BYTES,
                "8 GiB Arena V3 + ClipmapVolume3D must fit under 2.45 GiB cap, got " + total8Gb);

        // 4. >= 12 GiB high-end (RTX 4090)
        VmaBufferFactory.ArenaCapacityConfig highEnd =
                AdaptiveParameterSolver.solveArenaCapacityConfig(HardwareProbeFixtures.rtx4090());
        assertEquals(67_108_864, highEnd.voxelQuadCapacity());
        assertEquals(16_777_216, highEnd.generalQuadCapacity());
        assertEquals(262_144, highEnd.maxSectionSlots());
        assertEquals(32_768, highEnd.maxLightGridSlots());
        assertEquals(262_144, highEnd.maxBiomePaletteSlots());
    }
}
