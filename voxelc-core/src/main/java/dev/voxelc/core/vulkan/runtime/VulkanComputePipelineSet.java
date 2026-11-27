package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageRequiredSubgroupSizeCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Builds and owns native Vulkan compute pipelines ({@code VkShaderModule}, push-descriptor
 * {@code VkDescriptorSetLayout}, {@code VkPipelineLayout}, and {@code VkPipeline}) for all 11
 * {@link ComputePassId}s from compiled SPIR-V 1.5 bytecode.
 */
public final class VulkanComputePipelineSet implements AutoCloseable {

    /** Native Vulkan handles for one compiled compute pass. */
    public record PassPipeline(
            ComputePassId passId,
            long shaderModule,
            long descriptorSetLayout,
            long pipelineLayout,
            long pipeline
    ) {
    }

    private final VkDevice device;
    private final Map<ComputePassId, PassPipeline> pipelines = new EnumMap<>(ComputePassId.class);
    private boolean closed;

    /**
     * Compiles native Vulkan compute pipelines for every pass in {@code spirvByPass}.
     *
     * @param device                     active Vulkan 1.2+ logical device
     * @param spirvByPass                map containing SPIR-V 1.5 bytecode for all 11 {@link ComputePassId}s
     * @param bindlessSet1Layout         optional {@code set=1} bindless {@code VkDescriptorSetLayout} ({@code 0L} if unused)
     * @param subgroupSizeControlEnabled whether Wave32 subgroup size control is enabled on the device
     */
    public VulkanComputePipelineSet(
            VkDevice device,
            Map<ComputePassId, byte[]> spirvByPass,
            long bindlessSet1Layout,
            boolean subgroupSizeControlEnabled
    ) {
        this.device = Objects.requireNonNull(device, "device");
        Objects.requireNonNull(spirvByPass, "spirvByPass");

        try {
            for (ComputePassId passId : ComputePassId.values()) {
                byte[] spirv = spirvByPass.get(passId);
                if (spirv == null || spirv.length == 0) {
                    throw new IllegalArgumentException("Missing SPIR-V bytecode for pass " + passId);
                }
                pipelines.put(passId, createPassPipeline(passId, spirv, bindlessSet1Layout, subgroupSizeControlEnabled));
            }
        } catch (RuntimeException ex) {
            close();
            throw ex;
        }
    }

    /**
     * Returns the compiled {@link PassPipeline} for {@code passId}.
     *
     * @param passId compute pass identifier
     * @return compiled {@link PassPipeline}
     */
    public PassPipeline get(ComputePassId passId) {
        if (closed) {
            throw new IllegalStateException("VulkanComputePipelineSet is closed");
        }
        PassPipeline p = pipelines.get(passId);
        if (p == null) {
            throw new IllegalStateException("Pipeline not built for " + passId);
        }
        return p;
    }

    private PassPipeline createPassPipeline(
            ComputePassId passId,
            byte[] spirv,
            long bindlessSet1Layout,
            boolean subgroupSizeControlEnabled
    ) {
        long shaderModule = createShaderModule(spirv);
        long set0Layout = createPushDescriptorSetLayout(passId.descriptorPlan());
        long pipelineLayout = createPipelineLayout(passId.descriptorPlan(), set0Layout, bindlessSet1Layout);
        long pipeline = createComputePipeline(passId, shaderModule, pipelineLayout, subgroupSizeControlEnabled);
        return new PassPipeline(passId, shaderModule, set0Layout, pipelineLayout, pipeline);
    }

    private long createShaderModule(byte[] spirv) {
        ByteBuffer code = MemoryUtil.memAlloc(spirv.length);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            code.put(spirv).flip();
            VkShaderModuleCreateInfo info = VkShaderModuleCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                    .pCode(code);
            LongBuffer pModule = stack.mallocLong(1);
            int err = VK10.vkCreateShaderModule(device, info, null, pModule);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkCreateShaderModule failed with VkResult " + err);
            }
            return pModule.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }

    private long createPushDescriptorSetLayout(DescriptorPlan plan) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            List<DescriptorPlan.DescriptorBinding> bindings = plan.bindings();
            VkDescriptorSetLayoutBinding.Buffer vkBindings =
                    VkDescriptorSetLayoutBinding.calloc(bindings.size(), stack);
            for (int i = 0; i < bindings.size(); i++) {
                DescriptorPlan.DescriptorBinding b = bindings.get(i);
                vkBindings.get(i)
                        .binding(b.binding())
                        .descriptorType(b.type().vkDescriptorType())
                        .descriptorCount(1)
                        .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                    .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                    .pBindings(vkBindings);
            LongBuffer pLayout = stack.mallocLong(1);
            int err = VK10.vkCreateDescriptorSetLayout(device, info, null, pLayout);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkCreateDescriptorSetLayout failed with VkResult " + err);
            }
            return pLayout.get(0);
        }
    }

    private long createPipelineLayout(DescriptorPlan plan, long set0Layout, long bindlessSet1Layout) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            boolean attachSet1 = plan.usesBindlessSet1() && bindlessSet1Layout != 0L;
            LongBuffer pSetLayouts = attachSet1
                    ? stack.longs(set0Layout, bindlessSet1Layout)
                    : stack.longs(set0Layout);

            VkPushConstantRange.Buffer pushRanges = null;
            if (plan.pushConstantBytes() > 0) {
                pushRanges = VkPushConstantRange.calloc(1, stack)
                        .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                        .offset(0)
                        .size(plan.pushConstantBytes());
            }

            VkPipelineLayoutCreateInfo info = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pSetLayouts(pSetLayouts)
                    .pPushConstantRanges(pushRanges);
            LongBuffer pLayout = stack.mallocLong(1);
            int err = VK10.vkCreatePipelineLayout(device, info, null, pLayout);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkCreatePipelineLayout failed with VkResult " + err);
            }
            return pLayout.get(0);
        }
    }

    private long createComputePipeline(
            ComputePassId passId,
            long shaderModule,
            long pipelineLayout,
            boolean subgroupSizeControlEnabled
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(shaderModule)
                    .pName(stack.UTF8(passId.entryPoint()));

            if (passId.requireSubgroupSize32() && subgroupSizeControlEnabled) {
                VkPipelineShaderStageRequiredSubgroupSizeCreateInfo subgroupInfo =
                        VkPipelineShaderStageRequiredSubgroupSizeCreateInfo.calloc(stack)
                                .sType(VK13.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_REQUIRED_SUBGROUP_SIZE_CREATE_INFO)
                                .requiredSubgroupSize(32);
                stage.pNext(subgroupInfo);
            }

            VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                    .stage(stage)
                    .layout(pipelineLayout);

            LongBuffer pPipeline = stack.mallocLong(1);
            int err = VK10.vkCreateComputePipelines(device, VK10.VK_NULL_HANDLE, info, null, pPipeline);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vkCreateComputePipelines failed for " + passId + " with VkResult " + err);
            }
            return pPipeline.get(0);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (PassPipeline p : pipelines.values()) {
            if (p.pipeline() != 0L) {
                VK10.vkDestroyPipeline(device, p.pipeline(), null);
            }
            if (p.pipelineLayout() != 0L) {
                VK10.vkDestroyPipelineLayout(device, p.pipelineLayout(), null);
            }
            if (p.descriptorSetLayout() != 0L) {
                VK10.vkDestroyDescriptorSetLayout(device, p.descriptorSetLayout(), null);
            }
            if (p.shaderModule() != 0L) {
                VK10.vkDestroyShaderModule(device, p.shaderModule(), null);
            }
        }
        pipelines.clear();
    }
}
