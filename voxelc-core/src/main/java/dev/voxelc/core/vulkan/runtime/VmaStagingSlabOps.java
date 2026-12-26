package dev.voxelc.core.vulkan.runtime;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;

/**
 * VMA-backed {@link RingStagingBelt.SlabOps} implementation for mapped host staging slabs and
 * batched {@code vkCmdCopyBuffer} submissions.
 */
final class VmaStagingSlabOps implements RingStagingBelt.SlabOps {

    private static final int MAX_COPY_REGIONS_PER_BATCH = 512;

    private final VkDevice device;
    private final long allocator;
    private final Supplier<VkCommandBuffer> activeFlushCmdSupplier;

    VmaStagingSlabOps(
            VkDevice device, long allocator, Supplier<VkCommandBuffer> activeFlushCmdSupplier) {
        this.device = device;
        this.allocator = allocator;
        this.activeFlushCmdSupplier =
                Objects.requireNonNull(activeFlushCmdSupplier, "activeFlushCmdSupplier");
    }

    @Override
    public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
        return createMappedHostBuffer(byteSize, null);
    }

    @Override
    public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
        return createMappedHostBuffer(src.remaining(), src);
    }

    @Override
    public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {
        if (buffer != null) {
            Vma.vmaDestroyBuffer(allocator, buffer.buffer(), buffer.allocation());
        }
    }

    @Override
    public void flushSlabRange(RingStagingBelt.SlabBuffer slab, long offset, long size) {
        Vma.vmaFlushAllocation(allocator, slab.allocation(), offset, size);
    }

    @Override
    public void cmdCopyRegions(
            long srcBuffer, long dstBuffer, List<RingStagingBelt.CopyRegion> regions) {
        VkCommandBuffer cmd =
                Objects.requireNonNull(activeFlushCmdSupplier.get(), "activeFlushCmd");
        MemoryStack stack = MemoryStack.stackGet();
        int total = regions.size();
        for (int start = 0; start < total; start += MAX_COPY_REGIONS_PER_BATCH) {
            int count = Math.min(MAX_COPY_REGIONS_PER_BATCH, total - start);
            try (MemoryStack frame = stack.push()) {
                VkBufferCopy.Buffer vkRegions = VkBufferCopy.malloc(count, frame);
                for (int i = 0; i < count; i++) {
                    RingStagingBelt.CopyRegion r = regions.get(start + i);
                    vkRegions.get(i).set(r.srcOffset(), r.dstOffset(), r.size());
                }
                VK10.vkCmdCopyBuffer(cmd, srcBuffer, dstBuffer, vkRegions);
            }
        }
    }

    @Override
    public void cmdCopyRegions(
            long srcBuffer,
            long dstBuffer,
            long[] srcOffsets,
            long[] dstOffsets,
            long[] sizes,
            int total) {
        VkCommandBuffer cmd =
                Objects.requireNonNull(activeFlushCmdSupplier.get(), "activeFlushCmd");
        MemoryStack stack = MemoryStack.stackGet();
        for (int start = 0; start < total; start += MAX_COPY_REGIONS_PER_BATCH) {
            int count = Math.min(MAX_COPY_REGIONS_PER_BATCH, total - start);
            try (MemoryStack frame = stack.push()) {
                VkBufferCopy.Buffer vkRegions = VkBufferCopy.malloc(count, frame);
                for (int i = 0; i < count; i++) {
                    int idx = start + i;
                    vkRegions.get(i).set(srcOffsets[idx], dstOffsets[idx], sizes[idx]);
                }
                VK10.vkCmdCopyBuffer(cmd, srcBuffer, dstBuffer, vkRegions);
            }
        }
    }

    private RingStagingBelt.SlabBuffer createMappedHostBuffer(
            long byteSize, ByteBuffer initialSrc) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bufInfo =
                    VkBufferCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                            .size(Math.max(4L, byteSize))
                            .usage(VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo allocInfo =
                    VmaAllocationCreateInfo.calloc(stack)
                            .usage(Vma.VMA_MEMORY_USAGE_CPU_ONLY)
                            .flags(Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
            int err = Vma.vmaCreateBuffer(allocator, bufInfo, allocInfo, pBuf, pAlloc, outInfo);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vmaCreateBuffer (ring staging) failed with VkResult " + err);
            }
            VulkanDebugUtils.nameBuffer(
                    device, pBuf.get(0), initialSrc != null ? "stagingOverflow" : "stagingSlab");
            int intSize = Math.toIntExact(byteSize);
            ByteBuffer mapped =
                    MemoryUtil.memByteBuffer(outInfo.pMappedData(), intSize)
                            .order(ByteOrder.LITTLE_ENDIAN);
            if (initialSrc != null) {
                mapped.duplicate().put(initialSrc.slice());
                Vma.vmaFlushAllocation(allocator, pAlloc.get(0), 0L, byteSize);
            }
            return new RingStagingBelt.SlabBuffer(pBuf.get(0), pAlloc.get(0), mapped, byteSize);
        }
    }
}
