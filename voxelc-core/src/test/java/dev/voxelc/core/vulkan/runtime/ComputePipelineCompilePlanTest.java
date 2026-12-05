package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.PipelineCompileConfig;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComputePipelineCompilePlanTest {

    @Test
    void clampsImage64ProfilesAndGuardsMissingSamplerFilterMinmax() {
        assertEquals(BackendProfile.BASELINE_SSBO,
                ComputePipelineCompilePlan.clampProfile(null, true));
        assertEquals(BackendProfile.IMR_SSBO_MINMAX,
                ComputePipelineCompilePlan.clampProfile(BackendProfile.IMR_MODERN_FP16, true));
        assertEquals(BackendProfile.IMR_SSBO_MINMAX,
                ComputePipelineCompilePlan.clampProfile(BackendProfile.IMR_IMAGE64_MINMAX, true));
        assertEquals(BackendProfile.BASELINE_SSBO,
                ComputePipelineCompilePlan.clampProfile(BackendProfile.IMR_MODERN_FP16, false));
        assertEquals(BackendProfile.BASELINE_SSBO,
                ComputePipelineCompilePlan.clampProfile(BackendProfile.IMR_SSBO_MINMAX, false));
        assertEquals(BackendProfile.TBDR_LOW_BANDWIDTH,
                ComputePipelineCompilePlan.clampProfile(BackendProfile.TBDR_LOW_BANDWIDTH, false));
    }

    @Test
    void resolvesMacrosSpecializationConstantsAndApiConfigConsistently() {
        HardwareSnapshot hw = new HardwareSnapshot(
                "NVIDIA GeForce GTX 1070", 0x10DE, "IMR_DISCRETE", "1.4.312",
                15, 32, 49_152, 8L << 30,
                true, false, true, true, true,
                24, 12, 512, 12, 4);

        ComputePipelineCompilePlan plan = ComputePipelineCompilePlan.resolve(
                hw, BackendProfile.IMR_MODERN_FP16, false, true, false, false);

        assertEquals(BackendProfile.IMR_SSBO_MINMAX, plan.backendProfile());
        assertEquals("12", plan.computeMacros().get("RASTER_BATCH_SIZE"));
        assertEquals("4", plan.computeMacros().get("TRANSLUCENT_BATCH_SIZE"));
        assertEquals("512", plan.computeMacros().get("CUTOUT_COMPACT_CAP"));
        assertEquals("0", plan.computeMacros().get("USE_SHARED_INT64_ATOMICS"));
        assertFalse(plan.computeMacros().containsKey("MICRO_MAX_PIXELS"));
        assertFalse(plan.computeMacros().containsKey("HEAVY_TILE_CHUNK_QUADS"));

        assertEquals(512, plan.specializationConstants().heavyTileChunkQuads());
        assertTrue(plan.specializationConstants().enableCutoutAlphaMask());
        assertFalse(plan.specializationConstants().enableTileLights());
        assertFalse(plan.specializationConstants().enableDiagCounters());

        PipelineCompileConfig apiConfig = plan.toApiConfig();
        assertEquals("IMR_SSBO_MINMAX", apiConfig.backendProfile());
        assertEquals(plan.computeMacros(), apiConfig.compileMacros());
        assertEquals(Map.of(
                "kHeavyTileChunkQuads", "512",
                "kEnableCutoutAlphaMask", "1",
                "kEnableTileLights", "0",
                "kEnableDiagCounters", "0",
                "kEnableTierATextures", "0",
                "kEnableStaticBindless", "0"), apiConfig.specConstants());

        ComputePipelineCompilePlan diagPlan = plan.withDiagCounters(true);
        assertNotSame(plan, diagPlan);
        assertEquals("1", diagPlan.toApiConfig().specConstants().get("kEnableDiagCounters"));
        assertEquals(plan.computeMacros(), diagPlan.macrosForPass(ComputePassId.RASTER_TRANSLUCENT));
    }
}
