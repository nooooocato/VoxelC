package dev.voxelc.core.lod;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.testutil.AllocationAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit and zero-allocation tests for stateless 3-domain {@link LodParameterSolver}.
 */
final class LodParameterSolverTest {

    @Test
    void microLodGainCouplesResolutionFovErrorPxAndScaleWithZeroRegressionAt1440p() {
        ConfigTable cfg = ConfigTable.defaults();
        float p11 = FrameUniformsLayout.REFERENCE_FOCAL_P11; // 70 deg FOV

        float fy1440 = LodParameterSolver.focalPixelsY(1440, p11);
        assertEquals(1028.3f, fy1440, 0.2f);

        float gain1440 = LodParameterSolver.solveMicroLodGain(cfg, 1440, p11);
        float gain720 = LodParameterSolver.solveMicroLodGain(cfg, 720, p11);
        float gain4k = LodParameterSolver.solveMicroLodGain(cfg, 2160, p11);

        assertEquals(1.0f, gain1440, 1e-3f, "Default 1440p 70-deg FOV must preserve 1.0x gain");
        assertEquals(0.5f, gain720, 1e-3f, "720p must produce half the focal gain of 1440p");
        assertEquals(1.5f, gain4k, 1e-3f, "4K must produce 1.5x the focal gain of 1440p");
        assertTrue(gain720 < gain1440 && gain1440 < gain4k);

        // Doubling errorPx or microLod.scale halves the effective LOD distance gain
        cfg.setFloat(ConfigKey.QUALITY_ERROR_PX, 3.0f, ConfigKey.LAYER_SESSION);
        assertEquals(0.5f, LodParameterSolver.solveMicroLodGain(cfg, 1440, p11), 1e-3f);
        cfg.setFloat(ConfigKey.MICRO_LOD_SCALE, 2.0f, ConfigKey.LAYER_PACK);
        assertEquals(0.25f, LodParameterSolver.solveMicroLodGain(cfg, 1440, p11), 1e-3f);

        // Sampler settings read directly from ConfigTable
        cfg.setFloat(ConfigKey.SAMPLER_MIP_LOD_BIAS, -0.5f, ConfigKey.LAYER_PACK);
        cfg.setInt(ConfigKey.SAMPLER_MAX_ANISOTROPY, 8, ConfigKey.LAYER_SESSION);
        assertEquals(-0.5f, LodParameterSolver.solveSamplerMipLodBias(cfg), 1e-6f);
        assertEquals(8, LodParameterSolver.solveSamplerMaxAnisotropy(cfg));
    }

    @Test
    void clipmapRingRadiiRespectPerceptualErrorHysteresisAndMaxLod() {
        ConfigTable cfg = ConfigTable.defaults();
        cfg.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 128, ConfigKey.LAYER_SESSION); // 2048 blocks
        float p11 = FrameUniformsLayout.REFERENCE_FOCAL_P11;

        float[] radii720 = new float[LodParameterSolver.CLIPMAP_CASCADE_COUNT];
        float[] radii4k = new float[LodParameterSolver.CLIPMAP_CASCADE_COUNT];
        LodParameterSolver.solveClipmapRingRadiiBlocks(cfg, 720, p11, radii720);
        LodParameterSolver.solveClipmapRingRadiiBlocks(cfg, 2160, p11, radii4k);

        for (int l = 0; l < LodParameterSolver.CLIPMAP_CASCADE_COUNT; l++) {
            assertTrue(radii720[l] <= 2048.0f && radii4k[l] <= 2048.0f);
            assertTrue(radii4k[l] >= radii720[l], "4K ring " + l + " must be >= 720p ring");
            if (l > 0) {
                float minStep = 32.0f * (1 << (l - 1));
                assertTrue(radii720[l] >= Math.min(2048.0f, radii720[l - 1] + minStep) - 1e-3f,
                        "Ring " + l + " must maintain >= 2-chunk hysteresis step");
            }
        }

        // Clamping clipmapMaxLod collapses higher cascades to maxLod radius
        cfg.setInt(ConfigKey.CLIPMAP_MAX_LOD, 2, ConfigKey.LAYER_SESSION);
        float[] capped = new float[LodParameterSolver.CLIPMAP_CASCADE_COUNT];
        LodParameterSolver.solveClipmapRingRadiiBlocks(cfg, 1440, p11, capped);
        assertEquals(capped[2], capped[3], 1e-6f);
        assertEquals(capped[2], capped[5], 1e-6f);
    }

    @Test
    @Tag("integration")
    void solveCallsAllocateZeroHeapBytesInSteadyState() {
        ConfigTable cfg = ConfigTable.defaults();
        float p11 = FrameUniformsLayout.REFERENCE_FOCAL_P11;
        float[] radii = new float[LodParameterSolver.CLIPMAP_CASCADE_COUNT];

        AllocationAssertions.assertZeroAllocations(
                500,
                100,
                () -> {
                    LodParameterSolver.solveMicroLodGain(cfg, 1440, p11);
                    LodParameterSolver.solveClipmapRingRadiiBlocks(cfg, 1440, p11, radii);
                    LodParameterSolver.solveSamplerMipLodBias(cfg);
                    LodParameterSolver.solveSamplerMaxAnisotropy(cfg);
                },
                "LodParameterSolver steady-state solve");
    }
}
