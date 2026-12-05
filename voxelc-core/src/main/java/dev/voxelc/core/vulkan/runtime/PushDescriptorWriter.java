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
 * scratch buffer with per-binding sampler {@code VkImageLayout} tracking.
 */
public final class PushDescriptorWriter {

    private static final ThreadLocal<DescriptorScratch> DESCRIPTOR_SCRATCH =
            ThreadLocal.withInitial(DescriptorScratch::new);

    private PushDescriptorWriter() {
    }

    /** Returns the reset thread-local {@link DescriptorScratch} for zero-allocation descriptor building. */
    public static DescriptorScratch scratch() {
        return DESCRIPTOR_SCRATCH.get().reset();
    }

    /** Thread-local scratch arrays for Set 0 descriptors and per-sampler layouts. */
    public static final class DescriptorScratch {
        final long[] ssbos = new long[20];
        final long[] samplerViews = new long[4];
        final long[] samplers = new long[4];
        final int[] samplerLayouts = new int[4];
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

        /** Appends an SSBO handle to the Set 0 binding list. */
        public DescriptorScratch ssbo(long h) {
            ssbos[ssboCount++] = h;
            return this;
        }

        /** Appends a combined image sampler using {@code VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL}. */
        public DescriptorScratch sampler(long view, long smp) {
            return sampler(view, smp, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }

        /** Appends a combined image sampler with an explicit per-binding {@code VkImageLayout}. */
        public DescriptorScratch sampler(long view, long smp, int imageLayout) {
            samplerViews[samplerCount] = view;
            samplers[samplerCount] = smp;
            samplerLayouts[samplerCount++] = imageLayout;
            return this;
        }

        /** Appends a storage image view handle ({@code VK_IMAGE_LAYOUT_GENERAL}). */
        public DescriptorScratch storageImg(long view) {
            storageImages[storageImgCount++] = view;
            return this;
        }

        /** Returns the recorded {@code VkImageLayout} for sampler index {@code index}. */
        public int samplerLayout(int index) {
            if (index < 0 || index >= samplerCount) {
                throw new IndexOutOfBoundsException("Sampler index " + index + " out of bounds " + samplerCount);
            }
            return samplerLayouts[index];
        }
    }

    /**
     * Pushes Set 0 (and optional bindless Set 1) descriptors using each sampler binding's recorded
     * {@code VkImageLayout}.
     */
    public static void pushDescriptors(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet.PassPipeline p,
            DescriptorScratch desc,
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
            for (int i = 0; i < samplerCount; i++) {
                imgInfos.get(imgCursor).set(desc.samplers[i], desc.samplerViews[i], desc.samplerLayouts[i]);
                writes.get(idx).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                        .dstBinding(idx).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .pImageInfo(imgInfos.slice(imgCursor, 1));
                imgCursor++;
                idx++;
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

    static void pushDescriptors(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet.PassPipeline p,
            DescriptorScratch desc,
            boolean imageSamplersAreReadOnly,
            long bindlessDescriptorSet) {
        if (!imageSamplersAreReadOnly) {
            for (int i = 0; i < desc.samplerCount; i++) {
                if (desc.samplerLayouts[i] == VK10.VK_IMAGE_LAYOUT_UNDEFINED) {
                    desc.samplerLayouts[i] = VK10.VK_IMAGE_LAYOUT_GENERAL;
                }
            }
        }
        pushDescriptors(cmd, p, desc, bindlessDescriptorSet);
    }
}
