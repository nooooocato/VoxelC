package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.hardware.BackendProfile;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.EXTSamplerFilterMinmax;

class BackendStrategyAssemblyTest {

    @Test
    void assemblesHiZStrategiesFromThreeWiredSsboBackendProfiles() {
        BackendStrategyBundle baseline =
                BackendStrategyBundle.assemble(BackendProfile.BASELINE_SSBO);
        assertEquals(BackendProfile.BASELINE_SSBO, baseline.profile());
        assertFalse(baseline.hiZStrategy().usesSamplerFilterMinmax());
        assertEquals(0, baseline.hiZStrategy().samplerReductionModeVk());

        BackendStrategyBundle minmax =
                BackendStrategyBundle.assemble(BackendProfile.IMR_SSBO_MINMAX);
        assertTrue(minmax.hiZStrategy().usesSamplerFilterMinmax());
        assertEquals(
                EXTSamplerFilterMinmax.VK_SAMPLER_REDUCTION_MODE_MIN_EXT,
                minmax.hiZStrategy().samplerReductionModeVk());

        BackendStrategyBundle modern =
                BackendStrategyBundle.assemble(BackendProfile.IMR_SSBO_MODERN_FP16);
        assertTrue(modern.hiZStrategy().usesSamplerFilterMinmax());
        assertEquals(
                EXTSamplerFilterMinmax.VK_SAMPLER_REDUCTION_MODE_MIN_EXT,
                modern.hiZStrategy().samplerReductionModeVk());
    }
}
