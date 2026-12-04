package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.telemetry.TransferStatsLedger;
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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.Objects;

/**
 * Triple-buffered Vulkan/VMA device-local SSBO ring ({@code 3 x capacityQuads x 80B}) implementing
 * {@link DynamicQuadRingBuffer.DynamicQuadRingBackend} for Stream 2 dynamic geometry (Spec 2.8 &amp; 4.3).
 *
 * <p>Each ring slot pairs a persistent host-visible mapped staging buffer with a device-local
 * storage buffer. Calling {@link #uploadSlot(int, ByteBuffer, int)} copies CPU quads into the
 * slot's mapped staging buffer and records the exact byte count for {@link #flushPendingCopy(VkCommandBuffer)}.
 */
public final class VulkanDynamicQuadRing implements DynamicQuadRingBuffer.DynamicQuadRingBackend, AutoCloseable {

    private static final int FRAMES_IN_FLIGHT = DynamicQuadRingBuffer.FRAMES_IN_FLIGHT;

    private record RingSlot(
            long stagingBuffer,
            long stagingAllocation,
            long mappedPtr,
            long deviceBuffer,
            long deviceAllocation,
            boolean directBar
    ) {
    }

    private final long allocator;
    private final int capacityQuads;
    private final long slotByteSize;
    private final boolean directBarMode;
    private final TransferStatsLedger transferStats;
    private final RingSlot[] slots = new RingSlot[FRAMES_IN_FLIGHT];

    private int activeSlot;
    private int pendingCopySlot = -1;
    private int pendingCopyOffset;
    private int pendingCopyBytes;
    private boolean closed;

    /**
     * Allocates a triple-buffered Stream 2 dynamic quad ring on {@code runtime}'s VMA allocator.
     *
     * @param runtime       active {@link VmaVulkanRuntime}
     * @param capacityQuads quads per ring slot in {@code [1, DynamicQuadRingBuffer.MAX_CAPACITY_QUADS]}
     */
    public VulkanDynamicQuadRing(VmaVulkanRuntime runtime, int capacityQuads) {
        Objects.requireNonNull(runtime, "runtime");
        if (capacityQuads < 1 || capacityQuads > DynamicQuadRingBuffer.MAX_CAPACITY_QUADS) {
            throw new IllegalArgumentException(
                    "capacityQuads must be in [1, " + DynamicQuadRingBuffer.MAX_CAPACITY_QUADS + "], got " + capacityQuads);
        }
        this.allocator = runtime.allocatorHandle();
        this.transferStats = runtime.transferStats();
        this.capacityQuads = capacityQuads;
        this.slotByteSize = (long) capacityQuads * GeneralQuadLayout.BYTE_SIZE;
        this.directBarMode = runtime.hasHostVisibleDeviceLocalBar();
        try {
            for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
                slots[i] = allocateSlot(allocator, slotByteSize, directBarMode);
            }
        } catch (RuntimeException ex) {
            close();
            throw ex;
        }
    }

    @Override
    public ByteBuffer mapSlot(int ringSlot, int capacityBytes) {
        ensureOpen();
        validateSlot(ringSlot);
        long ptr = slots[ringSlot].mappedPtr();
        if (ptr == 0L) {
            return null;
        }
        return MemoryUtil.memByteBuffer(ptr, Math.min(capacityBytes, Math.toIntExact(slotByteSize)))
                .order(ByteOrder.LITTLE_ENDIAN);
    }

    @Override
    public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
        uploadSlotRange(ringSlot, src, 0, byteLength);
    }

    @Override
    public void uploadSlotRange(int ringSlot, ByteBuffer src, int byteOffset, int byteLength) {
        ensureOpen();
        validateSlot(ringSlot);
        Objects.requireNonNull(src, "src");
        if (byteLength <= 0) {
            return;
        }
        if (byteOffset < 0 || (long) byteOffset + byteLength > slotByteSize) {
            throw new IllegalArgumentException(
                    "Range [" + byteOffset + ", " + ((long) byteOffset + byteLength)
                            + ") exceeds ring slot byte size " + slotByteSize);
        }
        RingSlot slot = slots[ringSlot];
        if (!src.isDirect()) {
            ByteBuffer dst = MemoryUtil.memByteBuffer(slot.mappedPtr() + byteOffset, byteLength);
            ByteBuffer view = src.slice();
            view.limit(Math.min(view.limit(), byteLength));
            dst.put(view);
        }
        long flushAlloc = slot.directBar() ? slot.deviceAllocation() : slot.stagingAllocation();
        Vma.vmaFlushAllocation(allocator, flushAlloc, byteOffset, byteLength);
        this.activeSlot = ringSlot;
        if (slot.directBar()) {
            // ReBAR/SAM direct-write: zero staging buffer, zero vkCmdCopyBuffer.
            transferStats.recordUpload(byteLength, 0);
            this.pendingCopySlot = -1;
            this.pendingCopyOffset = 0;
            this.pendingCopyBytes = 0;
        } else {
            this.pendingCopySlot = ringSlot;
            this.pendingCopyOffset = byteOffset;
            this.pendingCopyBytes = byteLength;
        }
    }

    /**
     * Records a {@code vkCmdCopyBuffer} from the active staging slot to its device-local SSBO if
     * an upload was staged for this frame.
     *
     * @param cmd active Vulkan command buffer
     * @return {@code true} if a staging-to-device copy was recorded
     */
    public boolean flushPendingCopy(VkCommandBuffer cmd) {
        ensureOpen();
        Objects.requireNonNull(cmd, "cmd");
        if (pendingCopySlot < 0 || pendingCopyBytes <= 0) {
            return false;
        }
        RingSlot slot = slots[pendingCopySlot];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
            region.get(0).set(pendingCopyOffset, pendingCopyOffset, pendingCopyBytes);
            VK10.vkCmdCopyBuffer(cmd, slot.stagingBuffer(), slot.deviceBuffer(), region);
        }
        transferStats.recordUpload(pendingCopyBytes, 1);
        pendingCopySlot = -1;
        pendingCopyOffset = 0;
        pendingCopyBytes = 0;
        return true;
    }

    /**
     * Returns the device-local {@code VkBuffer} handle for {@code ringSlot}.
     *
     * @param ringSlot ring slot index {@code 0..2}
     * @return native {@code VkBuffer} handle
     */
    public long deviceBufferHandle(int ringSlot) {
        ensureOpen();
        validateSlot(ringSlot);
        return slots[ringSlot].deviceBuffer();
    }

    /** @return device-local {@code VkBuffer} handle for the most recently uploaded ring slot. */
    public long activeDeviceBufferHandle() {
        ensureOpen();
        return slots[activeSlot].deviceBuffer();
    }

    /** @return per-slot quad capacity. */
    public int capacityQuads() {
        return capacityQuads;
    }

    /** @return per-slot byte size ({@code capacityQuads * 80}). */
    public long slotByteSize() {
        return slotByteSize;
    }

    private static RingSlot allocateSlot(long allocator, long byteSize, boolean preferDirectBar) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (preferDirectBar) {
                VkBufferCreateInfo barInfo = VkBufferCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                        .size(byteSize)
                        .usage(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                        .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
                VmaAllocationCreateInfo barAllocInfo = VmaAllocationCreateInfo.calloc(stack)
                        .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
                        .flags(Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT
                                | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
                LongBuffer pBarBuf = stack.mallocLong(1);
                PointerBuffer pBarAlloc = stack.mallocPointer(1);
                VmaAllocationInfo barOut = VmaAllocationInfo.calloc(stack);
                int barErr = Vma.vmaCreateBuffer(allocator, barInfo, barAllocInfo, pBarBuf, pBarAlloc, barOut);
                if (barErr == VK10.VK_SUCCESS && barOut.pMappedData() != 0L) {
                    return new RingSlot(
                            0L, 0L, barOut.pMappedData(),
                            pBarBuf.get(0), pBarAlloc.get(0), true);
                }
                if (barErr == VK10.VK_SUCCESS) {
                    Vma.vmaDestroyBuffer(allocator, pBarBuf.get(0), pBarAlloc.get(0));
                }
            }

            VkBufferCreateInfo stagingInfo = VkBufferCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(byteSize)
                    .usage(VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo stagingAllocInfo = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_CPU_TO_GPU)
                    .flags(Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
            LongBuffer pStagingBuf = stack.mallocLong(1);
            PointerBuffer pStagingAlloc = stack.mallocPointer(1);
            VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
            int err = Vma.vmaCreateBuffer(allocator, stagingInfo, stagingAllocInfo, pStagingBuf, pStagingAlloc, outInfo);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vmaCreateBuffer (dynamic staging) failed with VkResult " + err);
            }

            VkBufferCreateInfo deviceInfo = VkBufferCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(byteSize)
                    .usage(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo deviceAllocInfo = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pDeviceBuf = stack.mallocLong(1);
            PointerBuffer pDeviceAlloc = stack.mallocPointer(1);
            err = Vma.vmaCreateBuffer(allocator, deviceInfo, deviceAllocInfo, pDeviceBuf, pDeviceAlloc, null);
            if (err != VK10.VK_SUCCESS) {
                Vma.vmaDestroyBuffer(allocator, pStagingBuf.get(0), pStagingAlloc.get(0));
                throw new IllegalStateException("vmaCreateBuffer (dynamic device) failed with VkResult " + err);
            }

            return new RingSlot(
                    pStagingBuf.get(0),
                    pStagingAlloc.get(0),
                    outInfo.pMappedData(),
                    pDeviceBuf.get(0),
                    pDeviceAlloc.get(0),
                    false);
        }
    }

    private static void validateSlot(int ringSlot) {
        if (ringSlot < 0 || ringSlot >= FRAMES_IN_FLIGHT) {
            throw new IllegalArgumentException("ringSlot must be in [0, " + (FRAMES_IN_FLIGHT - 1) + "], got " + ringSlot);
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("VulkanDynamicQuadRing is closed");
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
            RingSlot slot = slots[i];
            if (slot != null) {
                Vma.vmaDestroyBuffer(allocator, slot.deviceBuffer(), slot.deviceAllocation());
                if (slot.stagingBuffer() != 0L) {
                    Vma.vmaDestroyBuffer(allocator, slot.stagingBuffer(), slot.stagingAllocation());
                }
                slots[i] = null;
            }
        }
    }
}
