package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validates that every {@link DescriptorPlan.DescriptorBinding} across all 11 {@link ComputePassId}
 * passes resolves cleanly via {@link VulkanFrameExecutor}'s {@code DescriptorPlan}-driven binder.
 */
final class DescriptorPlanResolutionTest {

    @Test
    void allComputePassDescriptorPlanBindingsAreRecognized() {
        for (ComputePassId pass : ComputePassId.values()) {
            for (DescriptorPlan.DescriptorBinding binding : pass.descriptorPlan().bindings()) {
                assertTrue(
                        VulkanFrameExecutor.isKnownDescriptorBinding(binding.type(), binding.name()),
                        "Unrecognized binding " + binding + " in pass " + pass);
            }
        }
    }
}
