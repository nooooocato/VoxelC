package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.PipelineCompileConfig;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ComputePipelineCompilePlanTest {

    @Test
    void clampsMissingSamplerFilterMinmaxAndFastHalfCapabilities() {
        assertEquals(
                BackendProfile.BASELINE_SSBO,
                ComputePipelineCompilePlan.clampProfile(null, true, true));
        assertEquals(
                BackendProfile.IMR_SSBO_MODERN_FP16,
                ComputePipelineCompilePlan.clampProfile(
                        BackendProfile.IMR_SSBO_MODERN_FP16, true, true));
        assertEquals(
                BackendProfile.IMR_SSBO_MINMAX,
                ComputePipelineCompilePlan.clampProfile(
                        BackendProfile.IMR_SSBO_MODERN_FP16, true, false));
        assertEquals(
                BackendProfile.BASELINE_SSBO,
                ComputePipelineCompilePlan.clampProfile(
                        BackendProfile.IMR_SSBO_MODERN_FP16, false, true));
        assertEquals(
                BackendProfile.BASELINE_SSBO,
                ComputePipelineCompilePlan.clampProfile(
                        BackendProfile.IMR_SSBO_MINMAX, false, true));
        assertEquals(
                BackendProfile.BASELINE_SSBO,
                ComputePipelineCompilePlan.clampProfile(
                        BackendProfile.BASELINE_SSBO, false, false));
    }

    @Test
    void resolvesMacrosSpecializationConstantsAndApiConfigConsistently() {
        HardwareSnapshot hw =
                new HardwareSnapshot(
                        "NVIDIA GeForce GTX 1070",
                        0x10DE,
                        "IMR_DISCRETE",
                        "1.4.312",
                        15,
                        32,
                        49_152,
                        8L << 30,
                        true,
                        false,
                        true,
                        true,
                        true,
                        24,
                        12,
                        512,
                        12,
                        4);

        ComputePipelineCompilePlan plan =
                ComputePipelineCompilePlan.resolve(
                        hw,
                        BackendProfile.IMR_SSBO_MODERN_FP16,
                        true,
                        false,
                        true,
                        true,
                        true,
                        false,
                        false);

        assertEquals(BackendProfile.IMR_SSBO_MINMAX, plan.backendProfile());
        assertEquals("12", plan.computeMacros().get("RASTER_BATCH_SIZE"));
        assertEquals("4", plan.computeMacros().get("TRANSLUCENT_BATCH_SIZE"));
        assertEquals("512", plan.computeMacros().get("CUTOUT_COMPACT_CAP"));
        assertFalse(plan.computeMacros().containsKey("USE_SHARED_INT64_ATOMICS"));
        assertFalse(plan.computeMacros().containsKey("MICRO_MAX_PIXELS"));
        assertFalse(plan.computeMacros().containsKey("HEAVY_TILE_CHUNK_QUADS"));

        assertEquals(512, plan.specializationConstants().heavyTileChunkQuads());
        assertFalse(plan.specializationConstants().enableTileLights());
        assertFalse(plan.specializationConstants().enableDiagCounters());

        PipelineCompileConfig apiConfig = plan.toApiConfig();
        assertEquals("IMR_SSBO_MINMAX", apiConfig.backendProfile());
        assertEquals(plan.computeMacros(), apiConfig.compileMacros());
        assertEquals(
                Map.of(
                        "kHeavyTileChunkQuads", "512",
                        "kEnableTileLights", "0",
                        "kEnableDiagCounters", "0",
                        "kEnableTierATextures", "0",
                        "kEnableStaticBindless", "0",
                        "kDebugViewMode", "5"),
                apiConfig.specConstants());

        ComputePipelineCompilePlan diagPlan = plan.withDiagCounters(true);
        assertNotSame(plan, diagPlan);
        assertEquals("1", diagPlan.toApiConfig().specConstants().get("kEnableDiagCounters"));
        assertEquals(
                plan.computeMacros(), diagPlan.macrosForPass(ComputePassId.RASTER_TRANSLUCENT));
    }
}
