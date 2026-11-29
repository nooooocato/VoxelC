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
        this(device, spirvByPass, bindlessSet1Layout, subgroupSizeControlEnabled, 32, 32);
    }

    /**
     * Compiles native Vulkan compute pipelines for every pass in {@code spirvByPass}, gating
     * {@code requiredSubgroupSize(32)} by the physical device's {@code [minSubgroupSize, maxSubgroupSize]}.
     *
     * @param device                     active Vulkan 1.2+ logical device
     * @param spirvByPass                map containing SPIR-V 1.5 bytecode for all 11 {@link ComputePassId}s
     * @param bindlessSet1Layout         optional {@code set=1} bindless {@code VkDescriptorSetLayout} ({@code 0L} if unused)
     * @param subgroupSizeControlEnabled whether subgroup size control is enabled on the device
     * @param minSubgroupSize            minimum supported subgroup size from device properties
     * @param maxSubgroupSize            maximum supported subgroup size from device properties
     */
    public VulkanComputePipelineSet(
            VkDevice device,
            Map<ComputePassId, byte[]> spirvByPass,
            long bindlessSet1Layout,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize
    ) {
        this.device = Objects.requireNonNull(device, "device");
        Objects.requireNonNull(spirvByPass, "spirvByPass");

        try {
            for (ComputePassId passId : ComputePassId.values()) {
                byte[] spirv = spirvByPass.get(passId);
                if (spirv == null || spirv.length == 0) {
                    throw new IllegalArgumentException("Missing SPIR-V bytecode for pass " + passId);
                }
                pipelines.put(
                        passId,
                        createPassPipeline(
                                passId,
                                spirv,
                                bindlessSet1Layout,
                                subgroupSizeControlEnabled,
                                minSubgroupSize,
                                maxSubgroupSize));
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
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize
    ) {
        String spirvEntryPoint = extractSpirvEntryPointName(spirv, passId.entryPoint());
        long shaderModule = createShaderModule(spirv);
        long set0Layout = createPushDescriptorSetLayout(passId.descriptorPlan());
        long pipelineLayout = createPipelineLayout(passId.descriptorPlan(), set0Layout, bindlessSet1Layout);
        long pipeline = createComputePipeline(
                passId,
                spirvEntryPoint,
                shaderModule,
                pipelineLayout,
                subgroupSizeControlEnabled,
                minSubgroupSize,
                maxSubgroupSize);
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
            String entryPointName,
            long shaderModule,
            long pipelineLayout,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(shaderModule)
                    .pName(stack.UTF8(entryPointName));

            if (shouldRequireSubgroupSize32(passId, subgroupSizeControlEnabled, minSubgroupSize, maxSubgroupSize)) {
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

    /**
     * Returns whether {@code VkPipelineShaderStageRequiredSubgroupSizeCreateInfo(32)} should be
     * attached for {@code passId} on a device with the given subgroup-size range.
     */
    public static boolean shouldRequireSubgroupSize32(
            ComputePassId passId,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize
    ) {
        return passId.requireSubgroupSize32()
                && dev.voxelc.core.hardware.VulkanPhysicalDeviceProber.supportsSubgroupSize32(
                        minSubgroupSize, maxSubgroupSize, subgroupSizeControlEnabled);
    }

    /**
     * Reads the first {@code OpEntryPoint} (opcode 15) name from a little-endian SPIR-V binary.
     * Slang's SPIR-V emitter renames entry points to {@code "main"} by default.
     */
    static String extractSpirvEntryPointName(byte[] spirv, String fallback) {
        if (spirv == null || spirv.length < 20) {
            return fallback;
        }
        ByteBuffer buf = ByteBuffer.wrap(spirv).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int wordCountTotal = spirv.length / Integer.BYTES;
        int idx = 5;
        while (idx < wordCountTotal) {
            int word0 = buf.getInt(idx * Integer.BYTES);
            int wc = word0 >>> 16;
            int opcode = word0 & 0xFFFF;
            if (wc < 1 || idx + wc > wordCountTotal) {
                break;
            }
            if (opcode == 15 && wc >= 4) {
                byte[] raw = new byte[(wc - 3) * Integer.BYTES];
                int len = 0;
                outer:
                for (int w = 3; w < wc; w++) {
                    int val = buf.getInt((idx + w) * Integer.BYTES);
                    for (int b = 0; b < 4; b++) {
                        byte ch = (byte) ((val >>> (b * 8)) & 0xFF);
                        if (ch == 0) {
                            break outer;
                        }
                        raw[len++] = ch;
                    }
                }
                if (len > 0) {
                    return new String(raw, 0, len, java.nio.charset.StandardCharsets.UTF_8);
                }
            }
            idx += wc;
        }
        return fallback;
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
