package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.schema.layout.LodFocalConstants;
import dev.voxelc.testutil.AllocationAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Unit and zero-allocation tests for stateless 3-domain {@link LodParameterSolver}. */
final class LodParameterSolverTest {

    @Test
    void microLodGainCouplesResolutionFovErrorPxAndScaleWithZeroRegressionAt1440p() {
        ConfigTable cfg = ConfigTable.defaults();
        float p11 = LodFocalConstants.REFERENCE_FOCAL_P11; // 70 deg FOV

        float fy1440 = LodParameterSolver.focalPixelsY(1440, p11);
        assertEquals(1028.3f, fy1440, 0.2f);

        float gain1440 = LodParameterSolver.solveMicroLodGain(cfg, 1440, p11);
        float gain720 = LodParameterSolver.solveMicroLodGain(cfg, 720, p11);
        float gain4k = LodParameterSolver.solveMicroLodGain(cfg, 2160, p11);
        float sMicro1440 = LodParameterSolver.solveMicroFocalScale(cfg, 1440, p11);

        assertEquals(
                LodParameterSolver.REFERENCE_MICRO_SCALE,
                sMicro1440,
                0.2f,
                "Default 1440p 70-deg FOV must yield physical S_micro = (fy * k_micro) / eps_px");
        assertEquals(1.0f, gain1440, 1e-3f, "Default 1440p 70-deg FOV must preserve 1.0x gain");
        assertEquals(0.5f, gain720, 1e-3f, "720p must produce half the focal gain of 1440p");
        assertEquals(1.5f, gain4k, 1e-3f, "4K must produce 1.5x the focal gain of 1440p");
        assertTrue(gain720 < gain1440 && gain1440 < gain4k);

        // Doubling errorPx halves gain, while doubling kMicro (MICRO_LOD_SCALE) doubles gain
        // (monotonic)
        cfg.setFloat(ConfigKey.QUALITY_ERROR_PX, 3.0f, ConfigKey.LAYER_SESSION);
        assertEquals(0.5f, LodParameterSolver.solveMicroLodGain(cfg, 1440, p11), 1e-3f);
        cfg.setFloat(ConfigKey.MICRO_LOD_SCALE, 2.0f, ConfigKey.LAYER_PACK);
        assertEquals(1.0f, LodParameterSolver.solveMicroLodGain(cfg, 1440, p11), 1e-3f);

        // Preset monotonicity: PERFORMANCE (0.5625x) < BALANCED (1.0x) < EPIC (1.50x) < VISTA
        // (1.875x)
        ConfigTable presetCfg = ConfigTable.defaults();
        presetCfg.setFloat(ConfigKey.QUALITY_ERROR_PX, 2.0f, ConfigKey.LAYER_SESSION);
        presetCfg.setInt(ConfigKey.VEGETATION_QUALITY, 0, ConfigKey.LAYER_SESSION);
        float perfGain = LodParameterSolver.solveMicroLodGain(presetCfg, 1440, p11);
        presetCfg.setFloat(ConfigKey.QUALITY_ERROR_PX, 1.5f, ConfigKey.LAYER_SESSION);
        presetCfg.setInt(ConfigKey.VEGETATION_QUALITY, 1, ConfigKey.LAYER_SESSION);
        float balGain = LodParameterSolver.solveMicroLodGain(presetCfg, 1440, p11);
        presetCfg.setFloat(ConfigKey.QUALITY_ERROR_PX, 1.25f, ConfigKey.LAYER_SESSION);
        presetCfg.setInt(ConfigKey.VEGETATION_QUALITY, 2, ConfigKey.LAYER_SESSION);
        float epicGain = LodParameterSolver.solveMicroLodGain(presetCfg, 1440, p11);
        presetCfg.setFloat(ConfigKey.QUALITY_ERROR_PX, 1.0f, ConfigKey.LAYER_SESSION);
        presetCfg.setInt(ConfigKey.VEGETATION_QUALITY, 2, ConfigKey.LAYER_SESSION);
        float vistaGain = LodParameterSolver.solveMicroLodGain(presetCfg, 1440, p11);
        assertEquals(0.5625f, perfGain, 1e-3f);
        assertEquals(1.0f, balGain, 1e-3f);
        assertEquals(1.5f, epicGain, 1e-3f);
        assertEquals(1.875f, vistaGain, 1e-3f);
        assertTrue(perfGain < balGain && balGain < epicGain && epicGain < vistaGain);

        // Sampler settings read directly from ConfigTable
        cfg.setFloat(ConfigKey.SAMPLER_MIP_LOD_BIAS, -0.5f, ConfigKey.LAYER_PACK);
        cfg.setInt(ConfigKey.SAMPLER_MAX_ANISOTROPY, 8, ConfigKey.LAYER_SESSION);
        assertEquals(-0.5f, LodParameterSolver.solveSamplerMipLodBias(cfg), 1e-6f);
        assertEquals(8, LodParameterSolver.solveSamplerMaxAnisotropy(cfg));
    }

    @Test
    void horizonMaxDistanceDecouplesHorizonRadiusFromMaxFrustumDistance() {
        ConfigTable cfg = ConfigTable.defaults();
        assertEquals(
                256,
                LodParameterSolver.effectiveHorizonDistanceChunks(cfg),
                "Builtin defaults must resolve HORIZON_MAX_DISTANCE=256");

        // Setting only MAX_FRUSTUM_DISTANCE preserves legacy solver/test behavior.
        cfg.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 48, ConfigKey.LAYER_SESSION);
        assertEquals(48, LodParameterSolver.effectiveHorizonDistanceChunks(cfg));

        // Explicit HORIZON_MAX_DISTANCE decouples Clipmap horizon from live MAX_FRUSTUM_DISTANCE.
        cfg.setInt(ConfigKey.HORIZON_MAX_DISTANCE, 512, ConfigKey.LAYER_SESSION);
        assertEquals(512, LodParameterSolver.effectiveHorizonDistanceChunks(cfg));
    }

    @Test
    void k3cRestricts16cLiveLod0CapToPerformancePreset() {
        ConfigTable balanced = ConfigTable.defaults();
        assertEquals(32, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(balanced, 32));

        ConfigTable epic = balanced.copy();
        epic.setInt(
                ConfigKey.LOD_PRESET,
                dev.voxelc.api.LodPreset.EPIC_1024.ordinal(),
                ConfigKey.LAYER_SESSION);
        assertEquals(32, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(epic, 32));

        ConfigTable vista = balanced.copy();
        vista.setInt(
                ConfigKey.LOD_PRESET,
                dev.voxelc.api.LodPreset.VISTA_2048.ordinal(),
                ConfigKey.LAYER_SESSION);
        assertEquals(32, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(vista, 32));

        ConfigTable perf = balanced.copy();
        perf.setInt(
                ConfigKey.LOD_PRESET,
                dev.voxelc.api.LodPreset.PERFORMANCE.ordinal(),
                ConfigKey.LAYER_SESSION);
        assertEquals(16, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(perf, 32));
        assertEquals(12, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(perf, 12));
    }

    @Test
    @Tag("integration")
    void solveCallsAllocateZeroHeapBytesInSteadyState() {
        ConfigTable cfg = ConfigTable.defaults();
        float p11 = LodFocalConstants.REFERENCE_FOCAL_P11;

        AllocationAssertions.assertZeroAllocations(
                500,
                100,
                () -> {
                    LodParameterSolver.solveMicroLodGain(cfg, 1440, p11);
                    LodParameterSolver.solveSamplerMipLodBias(cfg);
                    LodParameterSolver.solveSamplerMaxAnisotropy(cfg);
                },
                "LodParameterSolver steady-state solve");
    }
}
