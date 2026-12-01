package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import org.lwjgl.vulkan.EXTSamplerFilterMinmax;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackendStrategyAssemblyTest {

    @Test
    void assemblesVisBufferAndHiZStrategiesFromBackendProfile() {
        BackendStrategyBundle baseline = BackendStrategyBundle.assemble(BackendProfile.BASELINE_SSBO);
        assertEquals(BackendProfile.BASELINE_SSBO, baseline.profile());
        assertFalse(baseline.visBufferStrategy().usesStorageImage());
        assertEquals(DescriptorPlan.BindingType.STORAGE_BUFFER,
                baseline.visBufferStrategy().descriptorBindingType());
        assertFalse(baseline.hiZStrategy().usesSamplerFilterMinmax());
        assertEquals(0, baseline.hiZStrategy().samplerReductionModeVk());

        BackendStrategyBundle image64 = BackendStrategyBundle.assemble(BackendProfile.IMR_IMAGE64_MINMAX);
        assertTrue(image64.visBufferStrategy().usesStorageImage());
        assertEquals(DescriptorPlan.BindingType.STORAGE_IMAGE,
                image64.visBufferStrategy().descriptorBindingType());
        assertTrue(image64.hiZStrategy().usesSamplerFilterMinmax());
        assertEquals(EXTSamplerFilterMinmax.VK_SAMPLER_REDUCTION_MODE_MIN_EXT,
                image64.hiZStrategy().samplerReductionModeVk());

        BackendStrategyBundle modern = BackendStrategyBundle.assemble(BackendProfile.IMR_MODERN_FP16);
        assertTrue(modern.visBufferStrategy().usesStorageImage());
        assertTrue(modern.hiZStrategy().usesSamplerFilterMinmax());

        BackendStrategyBundle tbdr = BackendStrategyBundle.assemble(BackendProfile.TBDR_LOW_BANDWIDTH);
        assertFalse(tbdr.visBufferStrategy().usesStorageImage());
        assertEquals(DescriptorPlan.BindingType.STORAGE_BUFFER,
                tbdr.visBufferStrategy().descriptorBindingType());
        assertFalse(tbdr.hiZStrategy().usesSamplerFilterMinmax());
    }
}
