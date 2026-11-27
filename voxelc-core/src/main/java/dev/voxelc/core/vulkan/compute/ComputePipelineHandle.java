package dev.voxelc.core.vulkan.compute;

import java.util.Objects;

/**
 * Immutable handle bundle for a compiled Vulkan compute pipeline.
 *
 * <p>Accepts an explicit {@code requireSubgroupSize32} flag to eliminate static singleton coupling
 * (Spec Section 5.2.8).
 *
 * @param passId                compute pass identifier
 * @param pipeline              native {@code VkPipeline} handle
 * @param pipelineLayout        native {@code VkPipelineLayout} handle
 * @param descriptorSetLayout   native Set 0 {@code VkDescriptorSetLayout} handle
 * @param shaderModule          native {@code VkShaderModule} handle
 * @param descriptorPlan        validated Set 0 / Set 1 descriptor plan
 * @param requireSubgroupSize32 whether Wave32 subgroup size control was requested for this pipeline
 * @param generation            monotonic reload generation counter
 */
public record ComputePipelineHandle(
        ComputePassId passId,
        long pipeline,
        long pipelineLayout,
        long descriptorSetLayout,
        long shaderModule,
        DescriptorPlan descriptorPlan,
        boolean requireSubgroupSize32,
        long generation
) {
    public ComputePipelineHandle {
        Objects.requireNonNull(passId, "passId");
        Objects.requireNonNull(descriptorPlan, "descriptorPlan");
        if (generation < 0L) {
            throw new IllegalArgumentException("generation must be >= 0, got " + generation);
        }
    }
}
