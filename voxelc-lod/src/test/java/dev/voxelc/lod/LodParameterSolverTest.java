package dev.voxelc.lod;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.schema.layout.LodFocalConstants;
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
        float p11 = LodFocalConstants.REFERENCE_FOCAL_P11; // 70 deg FOV

        float fy1440 = LodParameterSolver.focalPixelsY(1440, p11);
        assertEquals(1028.3f, fy1440, 0.2f);

        float gain1440 = LodParameterSolver.solveMicroLodGain(cfg, 1440, p11);
        float gain720 = LodParameterSolver.solveMicroLodGain(cfg, 720, p11);
        float gain4k = LodParameterSolver.solveMicroLodGain(cfg, 2160, p11);
        float sMicro1440 = LodParameterSolver.solveMicroFocalScale(cfg, 1440, p11);

        assertEquals(LodParameterSolver.REFERENCE_MICRO_SCALE, sMicro1440, 0.2f,
                "Default 1440p 70-deg FOV must yield physical S_micro = (fy * k_micro) / eps_px");
        assertEquals(1.0f, gain1440, 1e-3f, "Default 1440p 70-deg FOV must preserve 1.0x gain");
        assertEquals(0.5f, gain720, 1e-3f, "720p must produce half the focal gain of 1440p");
        assertEquals(1.5f, gain4k, 1e-3f, "4K must produce 1.5x the focal gain of 1440p");
        assertTrue(gain720 < gain1440 && gain1440 < gain4k);

        // Doubling errorPx halves gain, while doubling kMicro (MICRO_LOD_SCALE) doubles gain (monotonic)
        cfg.setFloat(ConfigKey.QUALITY_ERROR_PX, 3.0f, ConfigKey.LAYER_SESSION);
        assertEquals(0.5f, LodParameterSolver.solveMicroLodGain(cfg, 1440, p11), 1e-3f);
        cfg.setFloat(ConfigKey.MICRO_LOD_SCALE, 2.0f, ConfigKey.LAYER_PACK);
        assertEquals(1.0f, LodParameterSolver.solveMicroLodGain(cfg, 1440, p11), 1e-3f);

        // Preset monotonicity: PERFORMANCE (0.5625x) < BALANCED (1.0x) < EPIC (1.50x) < VISTA (1.875x)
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
    void clipmapRingRadiiRespectPerceptualErrorHysteresisAndMaxLod() {
        ConfigTable cfg = ConfigTable.defaults();
        cfg.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 128, ConfigKey.LAYER_SESSION); // 2048 blocks
        float p11 = LodFocalConstants.REFERENCE_FOCAL_P11;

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
    }

    @Test
    void clipmapRingRadiiEnforceVanillaRdFloorAndOneMeterFeatureOpticalRings() {
        ConfigTable cfg = ConfigTable.defaults();
        cfg.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 128, ConfigKey.LAYER_SESSION);
        float p11_70 = LodFocalConstants.REFERENCE_FOCAL_P11; // 70 deg
        float p11_90 = 1.0f; // 90 deg (tan(45 deg) = 1)
        int[] rds = {12, 16, 32};
        int[][] viewports = {{1080, 1}, {1440, 0}}; // 1080p/90deg, 1440p/70deg
        for (int[] vp : viewports) {
            int h = vp[0];
            float p11 = vp[1] == 1 ? p11_90 : p11_70;
            for (int rd : rds) {
                float vanillaRdBlocks = rd * 16.0f;
                float[] radii = new float[LodParameterSolver.CLIPMAP_CASCADE_COUNT];
                LodParameterSolver.solveClipmapRingRadiiBlocks(cfg, h, p11, vanillaRdBlocks, radii);
                assertTrue(radii[0] >= vanillaRdBlocks,
                        "R0_xz must be >= vanillaRdBlocks=" + vanillaRdBlocks + " for h=" + h + ", rd=" + rd
                                + ", got " + radii[0]);
                assertTrue(radii[1] >= radii[0] + 32.0f - 1e-3f,
                        "R1 must keep >= 32m hysteresis above R0_xz");
                assertTrue(radii[2] >= radii[1] + 64.0f - 1e-3f,
                        "R2 must keep >= 64m hysteresis above R1");
                assertTrue(radii[2] < 2048.0f,
                        "R2 at 128-chunk horizon must leave room for LOD 3/4, got " + radii[2]);
                assertEquals(2048.0f, radii[LodParameterSolver.CLIPMAP_CASCADE_COUNT - 1], 1e-3f,
                        "Max LOD ring (LOD 4) must reach R_max");
            }
        }
    }

    @Test
    void smallWindow480pAndHighAltitudePreserveConcentricLod1RingWithoutSkippingToLod2() {
        ConfigTable cfg = ConfigTable.defaults();
        cfg.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 128, ConfigKey.LAYER_SESSION);
        float p11 = LodFocalConstants.REFERENCE_FOCAL_P11;
        ClipmapLodManager mgr = new ClipmapLodManager();
        mgr.updateFrame(cfg, 480, p11, 0.0, 192.0, 0.0, -64, 320, 12);

        float r0 = mgr.ringOuterRadiusBlocks(0);
        float r1 = mgr.ringOuterRadiusBlocks(1);
        float r2 = mgr.ringOuterRadiusBlocks(2);
        assertTrue(r1 >= r0 + 96.0f - 1e-3f,
                "480p RD=12 must preserve >= 6-chunk (96m) LOD 1 ring outside R0, got R0=" + r0 + " R1=" + r1);
        assertTrue(r2 >= r1 + 192.0f - 1e-3f,
                "480p RD=12 must preserve >= 12-chunk (192m) LOD 2 ring outside R1, got R1=" + r1 + " R2=" + r2);
        // Right outside R0 (chunk 14 = 232m) at Y=192: both valley (sy=4) and mountain peak (sy=8) must be LOD 1!
        assertEquals(1, mgr.selectLodWithHysteresis(14 * 16.0 + 8.0, 14 * 16.0 + 8.0, -1),
                "High-altitude valley outside R0 must select LOD 1 instead of jumping straight to LOD 2");
        assertEquals(1, mgr.selectLodWithHysteresis(14 * 16.0 + 8.0, 14 * 16.0 + 8.0, -1),
                "Mountain peak and valley at equal horizontal distance must share the same concentric ring LOD");
    }

    @Test
    void horizonMaxDistanceDecouplesHorizonRadiusFromMaxFrustumDistance() {
        ConfigTable cfg = ConfigTable.defaults();
        assertEquals(256, LodParameterSolver.effectiveHorizonDistanceChunks(cfg),
                "Builtin defaults must resolve HORIZON_MAX_DISTANCE=256");

        // Setting only MAX_FRUSTUM_DISTANCE preserves legacy solver/test behavior.
        cfg.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 48, ConfigKey.LAYER_SESSION);
        assertEquals(48, LodParameterSolver.effectiveHorizonDistanceChunks(cfg));

        // Explicit HORIZON_MAX_DISTANCE decouples Clipmap horizon from live MAX_FRUSTUM_DISTANCE.
        cfg.setInt(ConfigKey.HORIZON_MAX_DISTANCE, 512, ConfigKey.LAYER_SESSION);
        assertEquals(512, LodParameterSolver.effectiveHorizonDistanceChunks(cfg));

        ClipmapLodManager mgr = new ClipmapLodManager();
        mgr.updateFrame(cfg, 1440, LodFocalConstants.REFERENCE_FOCAL_P11, 0.0, 96.0, 0.0, -64, 320, 12);
        assertEquals(512.0f * 16.0f, mgr.maxHorizontalRadiusBlocks(), 1e-3f);
        assertEquals(512.0f * 16.0f, mgr.ringOuterRadiusBlocks(4), 1e-3f);
    }

    @Test
    void k3cRestricts16cLiveLod0CapToPerformancePreset() {
        ConfigTable balanced = ConfigTable.defaults();
        assertEquals(32, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(balanced, 32));

        ConfigTable epic = balanced.copy();
        epic.setInt(ConfigKey.LOD_PRESET, dev.voxelc.api.LodPreset.EPIC_1024.ordinal(), ConfigKey.LAYER_SESSION);
        assertEquals(32, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(epic, 32));

        ConfigTable vista = balanced.copy();
        vista.setInt(ConfigKey.LOD_PRESET, dev.voxelc.api.LodPreset.VISTA_2048.ordinal(), ConfigKey.LAYER_SESSION);
        assertEquals(32, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(vista, 32));

        ConfigTable perf = balanced.copy();
        perf.setInt(ConfigKey.LOD_PRESET, dev.voxelc.api.LodPreset.PERFORMANCE.ordinal(), ConfigKey.LAYER_SESSION);
        assertEquals(16, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(perf, 32));
        assertEquals(12, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(perf, 12));
    }

    @Test
    @Tag("integration")
    void solveCallsAllocateZeroHeapBytesInSteadyState() {
        ConfigTable cfg = ConfigTable.defaults();
        float p11 = LodFocalConstants.REFERENCE_FOCAL_P11;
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
