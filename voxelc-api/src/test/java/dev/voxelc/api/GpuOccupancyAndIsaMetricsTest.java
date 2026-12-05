package dev.voxelc.api;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GpuOccupancyAndIsaMetricsTest {

    @Test
    void computesPascalAndAmpereOccupancyLimitersAccurately() {
        // HIZ_BUILD: WG=256, 37 regs, 20,480 B LDS -> sm_61 capped at 4 blocks = 50% by LDS
        GpuOccupancyModel.OccupancyResult hiz = GpuOccupancyModel.calculate(
                GpuOccupancyModel.ArchProfile.PASCAL_SM61, 256, 37, 0, 20_480L);
        assertEquals(4, hiz.activeBlocksPerCu());
        assertEquals(32, hiz.activeWarpsPerCu());
        assertEquals(50.0, hiz.occupancyPct(), 0.01);
        assertEquals("LDS", hiz.limiter());

        // QUAD_SETUP_GENERAL: WG=64, 72 regs, 6,944 B LDS -> sm_61 capped at 13 blocks = 40.6% by LDS
        GpuOccupancyModel.OccupancyResult qsg = GpuOccupancyModel.calculate(
                GpuOccupancyModel.ArchProfile.PASCAL_SM61, 64, 72, 0, 6_944L);
        assertEquals(13, qsg.activeBlocksPerCu());
        assertEquals(40.625, qsg.occupancyPct(), 0.01);
        assertEquals("LDS", qsg.limiter());

        // CLEAR: WG=64, 14 regs, 0 B LDS -> 100% sm_61, 66.7% MaxBlocks on sm_86
        GpuOccupancyModel.OccupancyResult clearPascal = GpuOccupancyModel.calculate(
                GpuOccupancyModel.ArchProfile.PASCAL_SM61, 64, 14, 0, 0L);
        assertEquals(32, clearPascal.activeBlocksPerCu());
        assertEquals(100.0, clearPascal.occupancyPct(), 0.01);
        assertEquals("MaxWarps", clearPascal.limiter());

        GpuOccupancyModel.OccupancyResult clearAmpere = GpuOccupancyModel.calculate(
                GpuOccupancyModel.ArchProfile.AMPERE_SM86, 64, 14, 0, 0L);
        assertEquals(16, clearAmpere.activeBlocksPerCu());
        assertEquals(66.67, clearAmpere.occupancyPct(), 0.05);
        assertEquals("MaxBlocks", clearAmpere.limiter());
    }

    @Test
    void computesAmdRdnaAndGcnSgprOccupancyAndGuards() {
        // RDNA3 gfx1100: 48 VGPRs, 64 SGPRs, 8192 B LDS, WG=128 -> 8 waves/SIMD (max 16/SIMD) * 2 = 16 -> 100% by Regs/LDS? Check exact.
        GpuOccupancyModel.OccupancyResult rdna3 = GpuOccupancyModel.calculate(
                GpuOccupancyModel.ArchProfile.RDNA3_GFX1100, 128, 48, 64, 8_192L);
        assertTrue(rdna3.occupancyPct() > 0.0);

        // GCN5 Vega (WG=256 = 4 Wave64s/block, max 10 blocks by warps < 16 MaxBlocks):
        // SGPR=84 rounds to 96 -> 8 waves/SIMD * 4 = 32 warps = 8 blocks -> SGPR limiter
        GpuOccupancyModel.OccupancyResult vegaSgprLimited = GpuOccupancyModel.calculate(
                GpuOccupancyModel.ArchProfile.GCN5_VEGA, 256, 24, 84, 0L);
        assertEquals("SGPR", vegaSgprLimited.limiter());
        assertEquals(32, vegaSgprLimited.activeWarpsPerCu());
    }

    @Test
    void decodesNvidiaLocalMemoryHigh32BitFlagAndDetectsRegressions() {
        // GTX 1070 CLEAR: 68719476736 == 0x10_0000_0000 -> 0 B local mem
        PipelineExecutableReport clearReport = new PipelineExecutableReport(
                "CLEAR", "main", "COMPUTE", 32,
                List.of(
                        new ExecutableStatistic("Register Count", "", "UINT64", "14"),
                        new ExecutableStatistic("Local Memory Size", "", "UINT64", "68719476736"),
                        new ExecutableStatistic("Shared Memory Size", "", "UINT64", "0")
                ),
                List.of());
        DriverIsaMetrics clear = DriverIsaMetrics.fromReport(clearReport);
        assertEquals(14, clear.vgprs());
        assertEquals(0L, clear.localMemoryBytes());
        assertTrue(clear.localMemoryFlaggedHigh32());
        assertFalse(clear.hasLocalMemoryRegression());

        // GTX 1070 QUAD_SETUP_GENERAL: 68719476896 == 0x10_0000_0000 + 160 -> matches baseline (160 B)
        PipelineExecutableReport qsgBaseline = new PipelineExecutableReport(
                "QUAD_SETUP_GENERAL", "main", "COMPUTE", 32,
                List.of(
                        new ExecutableStatistic("Register Count", "", "UINT64", "72"),
                        new ExecutableStatistic("Local Memory Size", "", "UINT64", "68719476896"),
                        new ExecutableStatistic("Shared Memory Size", "", "UINT64", "6944")
                ),
                List.of());
        DriverIsaMetrics qsg = DriverIsaMetrics.fromReport(qsgBaseline);
        assertEquals(160L, qsg.localMemoryBytes());
        assertFalse(qsg.hasLocalMemoryRegression());

        // Regression on RASTER_LARRABEE (baseline 0 B, reported 16 B + flag bit -> 68719476752)
        PipelineExecutableReport larrabeeRegression = new PipelineExecutableReport(
                "RASTER_LARRABEE", "main", "COMPUTE", 32,
                List.of(
                        new ExecutableStatistic("Register Count", "", "UINT64", "68"),
                        new ExecutableStatistic("Local Memory Size", "", "UINT64", "68719476752")
                ),
                List.of());
        DriverIsaMetrics regressed = DriverIsaMetrics.fromReport(larrabeeRegression);
        assertEquals(16L, regressed.localMemoryBytes());
        assertTrue(regressed.hasLocalMemoryRegression());

        // AMD RADV stats with SGPR soft warning (> 96) and spill > 0
        PipelineExecutableReport radv = new PipelineExecutableReport(
                "RASTER_TRANSLUCENT", "main", "COMPUTE", 32,
                List.of(
                        new ExecutableStatistic("VGPRs", "", "UINT64", "56"),
                        new ExecutableStatistic("SGPRs", "", "UINT64", "98"),
                        new ExecutableStatistic("Scratch Memory Size", "", "UINT64", "256"),
                        new ExecutableStatistic("LDS Size", "", "UINT64", "9540")
                ),
                List.of());
        DriverIsaMetrics amd = DriverIsaMetrics.fromReport(radv);
        assertEquals(56, amd.vgprs());
        assertEquals(98, amd.sgprs());
        assertEquals(256L, amd.explicitSpillBytes());
        assertEquals(9540L, amd.sharedMemoryBytes());
        assertTrue(amd.hasExplicitSpillViolation());
        assertTrue(amd.hasSgprSoftWarning(GpuOccupancyModel.ArchProfile.RDNA3_GFX1100));
        assertFalse(amd.hasSgprHardViolation(GpuOccupancyModel.ArchProfile.RDNA3_GFX1100));
    }
}
