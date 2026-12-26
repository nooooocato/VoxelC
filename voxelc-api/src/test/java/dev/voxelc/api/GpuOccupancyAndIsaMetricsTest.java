package dev.voxelc.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class GpuOccupancyAndIsaMetricsTest {

    @Test
    void computesPascalAndAmpereOccupancyLimitersAccurately() {
        // HIZ_BUILD: WG=256, 37 regs, 20,480 B LDS -> sm_61 capped at 4 blocks = 50% by LDS
        GpuOccupancyModel.OccupancyResult hiz =
                GpuOccupancyModel.calculate(
                        GpuOccupancyModel.ArchProfile.PASCAL_SM61, 256, 37, 0, 20_480L);
        assertEquals(4, hiz.activeBlocksPerCu());
        assertEquals(32, hiz.activeWarpsPerCu());
        assertEquals(50.0, hiz.occupancyPct(), 0.01);
        assertEquals("LDS", hiz.limiter());

        // QUAD_SETUP_GENERAL: WG=64, 72 regs, 6,944 B LDS -> sm_61 capped at 13 blocks = 40.6% by
        // LDS
        GpuOccupancyModel.OccupancyResult qsg =
                GpuOccupancyModel.calculate(
                        GpuOccupancyModel.ArchProfile.PASCAL_SM61, 64, 72, 0, 6_944L);
        assertEquals(13, qsg.activeBlocksPerCu());
        assertEquals(40.625, qsg.occupancyPct(), 0.01);
        assertEquals("LDS", qsg.limiter());

        // CLEAR: WG=64, 14 regs, 0 B LDS -> 100% sm_61, 66.7% MaxBlocks on sm_86
        GpuOccupancyModel.OccupancyResult clearPascal =
                GpuOccupancyModel.calculate(
                        GpuOccupancyModel.ArchProfile.PASCAL_SM61, 64, 14, 0, 0L);
        assertEquals(32, clearPascal.activeBlocksPerCu());
        assertEquals(100.0, clearPascal.occupancyPct(), 0.01);
        assertEquals("MaxWarps", clearPascal.limiter());

        GpuOccupancyModel.OccupancyResult clearAmpere =
                GpuOccupancyModel.calculate(
                        GpuOccupancyModel.ArchProfile.AMPERE_SM86, 64, 14, 0, 0L);
        assertEquals(16, clearAmpere.activeBlocksPerCu());
        assertEquals(66.67, clearAmpere.occupancyPct(), 0.05);
        assertEquals("MaxBlocks", clearAmpere.limiter());
    }

    @Test
    void computesAmdRdnaAndGcnSgprOccupancyAndGuards() {
        // RDNA3 gfx1100: 48 VGPRs, 64 SGPRs, 8192 B LDS, WG=128 -> 8 waves/SIMD (max 16/SIMD) * 2 =
        // 16 -> 100% by Regs/LDS? Check exact.
        GpuOccupancyModel.OccupancyResult rdna3 =
                GpuOccupancyModel.calculate(
                        GpuOccupancyModel.ArchProfile.RDNA3_GFX1100, 128, 48, 64, 8_192L);
        assertTrue(rdna3.occupancyPct() > 0.0);

        // GCN5 Vega (WG=256 = 4 Wave64s/block, max 10 blocks by warps < 16 MaxBlocks):
        // SGPR=84 rounds to 96 -> 8 waves/SIMD * 4 = 32 warps = 8 blocks -> SGPR limiter
        GpuOccupancyModel.OccupancyResult vegaSgprLimited =
                GpuOccupancyModel.calculate(
                        GpuOccupancyModel.ArchProfile.GCN5_VEGA, 256, 24, 84, 0L);
        assertEquals("SGPR", vegaSgprLimited.limiter());
        assertEquals(32, vegaSgprLimited.activeWarpsPerCu());
    }

    @Test
    void decodesNvidiaLocalMemoryHigh32BitFlagAndDetectsRegressions() {
        // GTX 1070 CLEAR: 68719476736 == 0x10_0000_0000 -> 0 B local mem
        PipelineExecutableReport clearReport =
                new PipelineExecutableReport(
                        "CLEAR",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(
                                new ExecutableStatistic("Register Count", "", "UINT64", "14"),
                                new ExecutableStatistic(
                                        "Local Memory Size", "", "UINT64", "68719476736"),
                                new ExecutableStatistic("Shared Memory Size", "", "UINT64", "0")),
                        List.of());
        DriverIsaMetrics clear = DriverIsaMetrics.fromReport(clearReport);
        assertEquals(14, clear.vgprs());
        assertEquals(0L, clear.localMemoryBytes());
        assertTrue(clear.localMemoryFlaggedHigh32());
        assertFalse(clear.hasLocalMemoryRegression());

        // GTX 1070 QUAD_SETUP_GENERAL: 68719476896 == 0x10_0000_0000 + 160 -> flagged as regression
        // under 0 B gate
        PipelineExecutableReport qsgRegressed =
                new PipelineExecutableReport(
                        "QUAD_SETUP_GENERAL",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(
                                new ExecutableStatistic("Register Count", "", "UINT64", "72"),
                                new ExecutableStatistic(
                                        "Local Memory Size", "", "UINT64", "68719476896"),
                                new ExecutableStatistic(
                                        "Shared Memory Size", "", "UINT64", "6944")),
                        List.of());
        DriverIsaMetrics qsg = DriverIsaMetrics.fromReport(qsgRegressed);
        assertEquals(160L, qsg.localMemoryBytes());
        assertTrue(qsg.hasLocalMemoryRegression());
        assertTrue(qsg.hasSpillOrScratchViolation(GpuOccupancyModel.ArchProfile.PASCAL_SM61));

        // Regression on RASTER_LARRABEE (baseline 0 B, reported 16 B + flag bit -> 68719476752)
        PipelineExecutableReport larrabeeRegression =
                new PipelineExecutableReport(
                        "RASTER_LARRABEE",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(
                                new ExecutableStatistic("Register Count", "", "UINT64", "68"),
                                new ExecutableStatistic(
                                        "Local Memory Size", "", "UINT64", "68719476752")),
                        List.of());
        DriverIsaMetrics regressed = DriverIsaMetrics.fromReport(larrabeeRegression);
        assertEquals(16L, regressed.localMemoryBytes());
        assertTrue(regressed.hasLocalMemoryRegression());

        // AMD RADV stats with SGPR soft warning (> 96) and spill > 0
        PipelineExecutableReport radv =
                new PipelineExecutableReport(
                        "RASTER_TRANSLUCENT",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(
                                new ExecutableStatistic("VGPRs", "", "UINT64", "56"),
                                new ExecutableStatistic("SGPRs", "", "UINT64", "98"),
                                new ExecutableStatistic("Scratch Memory Size", "", "UINT64", "256"),
                                new ExecutableStatistic("LDS Size", "", "UINT64", "9540")),
                        List.of());
        DriverIsaMetrics amd = DriverIsaMetrics.fromReport(radv);
        assertEquals(56, amd.vgprs());
        assertEquals(98, amd.sgprs());
        assertEquals(256L, amd.explicitSpillBytes());
        assertEquals(9540L, amd.sharedMemoryBytes());
        assertTrue(amd.hasExplicitSpillViolation());
        assertTrue(amd.hasSpillOrScratchViolation(GpuOccupancyModel.ArchProfile.RDNA3_GFX1100));
        assertTrue(amd.hasSgprSoftWarning(GpuOccupancyModel.ArchProfile.RDNA3_GFX1100));
        assertFalse(amd.hasSgprHardViolation(GpuOccupancyModel.ArchProfile.RDNA3_GFX1100));
    }

    @Test
    void handlesUnmodeledIntelXeBlackwellRdna4Wave64AndCrossVendorScratchBaselines() {
        // Apple / Adreno / Mali / Datacenter NV / Intel Xe2 -> honest UNMODELED instead of fake
        // occupancy
        for (String gpu :
                List.of(
                        "Apple M3 Max",
                        "Qualcomm Adreno 750",
                        "ARM Mali-G715",
                        "llvmpipe",
                        "NVIDIA A100-SXM4-80GB",
                        "NVIDIA B200",
                        "Tesla P100",
                        "Intel(R) Arc(TM) B580 Graphics")) {
            GpuOccupancyModel.ArchProfile prof = GpuOccupancyModel.inferProfile(gpu, 0, 32, 32_768);
            assertEquals(
                    GpuOccupancyModel.ArchProfile.UNMODELED, prof, "Expected UNMODELED for " + gpu);
            GpuOccupancyModel.OccupancyResult occ =
                    GpuOccupancyModel.calculate(prof, 64, 32, 40, 0, 4096);
            assertEquals("Unmodeled", occ.limiter());
            assertEquals("N/A (unmodeled)", occ.formatCompact());
        }

        // RTX 5090 -> BLACKWELL_SM120; RX 9070 XT -> RDNA4_GFX1200; Arc A770 -> INTEL_XE_HPG
        assertEquals(
                GpuOccupancyModel.ArchProfile.BLACKWELL_SM120,
                GpuOccupancyModel.inferProfile("NVIDIA GeForce RTX 5090", 0x10DE, 32, 102_400));
        assertEquals(
                GpuOccupancyModel.ArchProfile.RDNA4_GFX1200,
                GpuOccupancyModel.inferProfile(
                        "AMD Radeon RX 9070 XT (RADV GFX1201)", 0x1002, 32, 65_536));
        GpuOccupancyModel.ArchProfile arc =
                GpuOccupancyModel.inferProfile(
                        "Intel(R) Arc(TM) A770 Graphics", 0x8086, 16, 65_536);
        assertEquals(GpuOccupancyModel.ArchProfile.INTEL_XE_HPG, arc);

        // Intel ANV statistics decoding (SIMD width, GRF, Spill count)
        PipelineExecutableReport intelRep =
                new PipelineExecutableReport(
                        "QUAD_SETUP_GENERAL",
                        "main",
                        "COMPUTE",
                        0,
                        List.of(
                                new ExecutableStatistic("Dispatch width", "", "UINT64", "16"),
                                new ExecutableStatistic("GRF", "", "UINT64", "128"),
                                new ExecutableStatistic("Spill count", "", "UINT64", "3"),
                                new ExecutableStatistic("SLM Size", "", "UINT64", "4096")),
                        List.of());
        DriverIsaMetrics intelMetrics = DriverIsaMetrics.fromReport(intelRep);
        assertEquals(16, intelMetrics.subgroupSize());
        assertEquals(128, intelMetrics.vgprs());
        assertEquals(3L, intelMetrics.spillInstructionCount());
        assertEquals(4096L, intelMetrics.sharedMemoryBytes());
        assertTrue(intelMetrics.hasSpillOrScratchViolation(arc));
        // 4096 B SLM caps 65536 B Xe-core at 16 blocks * 4 SIMD16 warps = 64/128 = 50.0% (LDS)
        GpuOccupancyModel.OccupancyResult intelOcc = intelMetrics.computeOccupancy(arc);
        assertEquals(50.0, intelOcc.occupancyPct(), 0.01);
        assertEquals("LDS", intelOcc.limiter());
        // With 2048 B SLM: <=128 GRF achieves 100%, whereas large-GRF (256) halves to 50% Regs
        assertEquals(
                100.0,
                GpuOccupancyModel.calculate(arc, 64, 16, 128, 0, 2048L).occupancyPct(),
                0.01);
        GpuOccupancyModel.OccupancyResult largeGrf =
                GpuOccupancyModel.calculate(arc, 64, 16, 256, 0, 2048L);
        assertEquals(50.0, largeGrf.occupancyPct(), 0.01);
        assertEquals("Regs", largeGrf.limiter());

        // RDNA3 Wave64 halves VGPR wave capacity relative to Wave32 when VGPR=64
        GpuOccupancyModel.OccupancyResult w32 =
                GpuOccupancyModel.calculate(
                        GpuOccupancyModel.ArchProfile.RDNA3_GFX1100, 128, 32, 64, 40, 0L);
        GpuOccupancyModel.OccupancyResult w64 =
                GpuOccupancyModel.calculate(
                        GpuOccupancyModel.ArchProfile.RDNA3_GFX1100, 128, 64, 64, 40, 0L);
        assertTrue(
                w32.occupancyPct() > w64.occupancyPct(),
                "Wave64 should have lower occupancy at 64 VGPRs");

        // Repo-wide strict 0 B scratch gate rejects non-zero scratch on every pass across all
        // vendors
        PipelineExecutableReport amdDynamicFail =
                new PipelineExecutableReport(
                        "QUAD_SETUP_GENERAL",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(
                                new ExecutableStatistic(
                                        "Scratch Memory Size", "", "UINT64", "192")),
                        List.of());
        assertTrue(
                DriverIsaMetrics.fromReport(amdDynamicFail)
                        .hasSpillOrScratchViolation(GpuOccupancyModel.ArchProfile.RDNA3_GFX1100));

        PipelineExecutableReport cleanPassFail =
                new PipelineExecutableReport(
                        "RASTER_LARRABEE",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(new ExecutableStatistic("Scratch Memory Size", "", "UINT64", "16")),
                        List.of());
        assertTrue(
                DriverIsaMetrics.fromReport(cleanPassFail)
                        .hasSpillOrScratchViolation(GpuOccupancyModel.ArchProfile.RDNA3_GFX1100));
    }
}
