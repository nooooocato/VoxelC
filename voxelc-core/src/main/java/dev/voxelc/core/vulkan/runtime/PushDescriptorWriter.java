package dev.voxelc.core.vulkan.runtime;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

/**
 * Zero-allocation {@code VK_KHR_push_descriptor} Set 0 / Set 1 writer backed by a thread-local
 * scratch buffer.
 */
final class PushDescriptorWriter {

    private static final ThreadLocal<DescriptorScratch> DESCRIPTOR_SCRATCH =
            ThreadLocal.withInitial(DescriptorScratch::new);

    private PushDescriptorWriter() {
    }

    static DescriptorScratch scratch() {
        return DESCRIPTOR_SCRATCH.get().reset();
    }

    static final class DescriptorScratch {
        final long[] ssbos = new long[20];
        final long[] samplerViews = new long[4];
        final long[] samplers = new long[4];
        final long[] storageImages = new long[8];
        int ssboCount;
        int samplerCount;
        int storageImgCount;

        DescriptorScratch reset() {
            ssboCount = 0;
            samplerCount = 0;
            storageImgCount = 0;
            return this;
        }

        DescriptorScratch ssbo(long h) {
            ssbos[ssboCount++] = h;
            return this;
        }

        DescriptorScratch sampler(long view, long smp) {
            samplerViews[samplerCount] = view;
            samplers[samplerCount++] = smp;
            return this;
        }

        DescriptorScratch storageImg(long view) {
            storageImages[storageImgCount++] = view;
            return this;
        }
    }

    static void pushDescriptors(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet.PassPipeline p,
            DescriptorScratch desc,
            boolean imageSamplersAreReadOnly,
            long bindlessDescriptorSet) {
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, p.pipeline());
        int ssboCount = desc.ssboCount;
        int samplerCount = desc.samplerCount;
        int storageImgCount = desc.storageImgCount;
        int total = ssboCount + samplerCount + storageImgCount;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(total, stack);
            VkDescriptorBufferInfo.Buffer bufInfos = ssboCount > 0
                    ? VkDescriptorBufferInfo.calloc(ssboCount, stack) : null;
            int totalImgInfos = samplerCount + storageImgCount;
            VkDescriptorImageInfo.Buffer imgInfos = totalImgInfos > 0
                    ? VkDescriptorImageInfo.calloc(totalImgInfos, stack) : null;

            int idx = 0;
            for (int i = 0; i < ssboCount; i++) {
                bufInfos.get(i).set(desc.ssbos[i], 0L, VK10.VK_WHOLE_SIZE);
                writes.get(idx).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                        .dstBinding(idx).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .pBufferInfo(bufInfos.slice(i, 1));
                idx++;
            }
            int imgCursor = 0;
            if (samplerCount > 0) {
                int layout = imageSamplersAreReadOnly
                        ? VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
                        : VK10.VK_IMAGE_LAYOUT_GENERAL;
                for (int i = 0; i < samplerCount; i++) {
                    imgInfos.get(imgCursor).set(desc.samplers[i], desc.samplerViews[i], layout);
                    writes.get(idx).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                            .dstBinding(idx).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(imgInfos.slice(imgCursor, 1));
                    imgCursor++;
                    idx++;
                }
            }
            for (int i = 0; i < storageImgCount; i++) {
                imgInfos.get(imgCursor).set(VK10.VK_NULL_HANDLE, desc.storageImages[i], VK10.VK_IMAGE_LAYOUT_GENERAL);
                writes.get(idx).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                        .dstBinding(idx).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .pImageInfo(imgInfos.slice(imgCursor, 1));
                imgCursor++;
                idx++;
            }
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(
                    cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, p.pipelineLayout(), 0, writes);
            if (bindlessDescriptorSet != 0L && p.passId().descriptorPlan().usesBindlessSet1()) {
                VK10.vkCmdBindDescriptorSets(
                        cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, p.pipelineLayout(),
                        1, stack.longs(bindlessDescriptorSet), null);
            }
        }
    }
}
