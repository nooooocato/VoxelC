package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.telemetry.TransferStatsLedger;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.Objects;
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

/**
 * Triple-buffered Vulkan/VMA device-local SSBO ring ({@code 3 x capacityQuads x 80B}) implementing
 * {@link DynamicQuadRingBuffer.DynamicQuadRingBackend} for Stream 2 dynamic geometry (Spec 2.8
 * &amp; 4.3).
 *
 * <p>Supports multi-region {@code VkBufferCopy} queuing per slot (so World + Hand uploads in the
 * same frame never clobber one another), exact native address verification for external direct
 * buffers, and deterministic per-frame slot advance via {@link #beginFrame(long)}.
 */
public final class VulkanDynamicQuadRing
        implements DynamicQuadRingBuffer.DynamicQuadRingBackend, AutoCloseable {

    private static final int FRAMES_IN_FLIGHT = DynamicQuadRingBuffer.FRAMES_IN_FLIGHT;
    private static final int INITIAL_REGION_CAP = 8;

    /** Headless test harness decoupling VMA/VkCommandBuffer calls for GPU-free unit testing. */
    public interface SlotTestHarness {
        long stagingBuffer(int slot);

        long stagingAllocation(int slot);

        long mappedPtr(int slot);

        long deviceBuffer(int slot);

        long deviceAllocation(int slot);

        boolean isDirectBar(int slot);

        void flushAllocation(long allocation, long offset, long size);

        void recordCopyRegions(long srcBuf, long dstBuf, long[] offsets, long[] sizes, int count);
    }

    private record RingSlot(
            long stagingBuffer,
            long stagingAllocation,
            long mappedPtr,
            long deviceBuffer,
            long deviceAllocation,
            boolean directBar) {}

    private final long allocator;
    private final int capacityQuads;
    private final long slotByteSize;
    private final TransferStatsLedger transferStats;
    private final SlotTestHarness testHarness;
    private final RingSlot[] slots = new RingSlot[FRAMES_IN_FLIGHT];

    private final long[][] pendingOffsets = new long[FRAMES_IN_FLIGHT][INITIAL_REGION_CAP];
    private final long[][] pendingSizes = new long[FRAMES_IN_FLIGHT][INITIAL_REGION_CAP];
    private final int[] pendingCount = new int[FRAMES_IN_FLIGHT];

    private int activeSlot;
    private boolean closed;

    /**
     * Allocates a triple-buffered Stream 2 dynamic quad ring on {@code runtime}'s VMA allocator.
     */
    public VulkanDynamicQuadRing(VmaVulkanRuntime runtime, int capacityQuads) {
        Objects.requireNonNull(runtime, "runtime");
        validateCapacity(capacityQuads);
        this.allocator = runtime.allocatorHandle();
        this.transferStats = runtime.transferStats();
        this.capacityQuads = capacityQuads;
        this.slotByteSize = (long) capacityQuads * GeneralQuadLayout.BYTE_SIZE;
        this.testHarness = null;
        boolean directBarMode = runtime.hasHostVisibleDeviceLocalBar();
        try {
            for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
                slots[i] = allocateSlot(allocator, slotByteSize, directBarMode);
                VulkanDebugUtils.nameBuffer(
                        runtime.device(), slots[i].deviceBuffer(), "dynamicQuads[" + i + "]");
                if (slots[i].stagingBuffer() != 0L) {
                    VulkanDebugUtils.nameBuffer(
                            runtime.device(),
                            slots[i].stagingBuffer(),
                            "dynamicQuadsStaging[" + i + "]");
                }
            }
        } catch (RuntimeException ex) {
            close();
            throw ex;
        }
    }

    private VulkanDynamicQuadRing(
            int capacityQuads, TransferStatsLedger ledger, SlotTestHarness harness) {
        validateCapacity(capacityQuads);
        this.allocator = 0L;
        this.transferStats = Objects.requireNonNull(ledger, "ledger");
        this.capacityQuads = capacityQuads;
        this.slotByteSize = (long) capacityQuads * GeneralQuadLayout.BYTE_SIZE;
        this.testHarness = Objects.requireNonNull(harness, "harness");
        for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
            slots[i] =
                    new RingSlot(
                            harness.stagingBuffer(i),
                            harness.stagingAllocation(i),
                            harness.mappedPtr(i),
                            harness.deviceBuffer(i),
                            harness.deviceAllocation(i),
                            harness.isDirectBar(i));
        }
    }

    /**
     * Creates a headless GPU-free {@link VulkanDynamicQuadRing} backed by {@code harness} for unit
     * tests.
     */
    public static VulkanDynamicQuadRing forTesting(
            int capacityQuads, TransferStatsLedger ledger, SlotTestHarness harness) {
        return new VulkanDynamicQuadRing(capacityQuads, ledger, harness);
    }

    /**
     * Deterministically advances {@code activeSlot} for {@code frameIndex} and clears any stale
     * un-flushed copy regions on that slot (preventing 0-quad frames from reusing stale handles).
     */
    @Override
    public void beginFrame(long frameIndex) {
        ensureOpen();
        this.activeSlot = Math.floorMod(frameIndex, FRAMES_IN_FLIGHT);
        this.pendingCount[activeSlot] = 0;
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
                    "Range ["
                            + byteOffset
                            + ", "
                            + ((long) byteOffset + byteLength)
                            + ") exceeds ring slot byte size "
                            + slotByteSize);
        }
        RingSlot slot = slots[ringSlot];
        long dstAddr = slot.mappedPtr() + byteOffset;
        boolean alreadyInMappedSlot =
                src.isDirect() && slot.mappedPtr() != 0L && MemoryUtil.memAddress(src) == dstAddr;
        if (!alreadyInMappedSlot) {
            if (src.isDirect()) {
                MemoryUtil.memCopy(MemoryUtil.memAddress(src), dstAddr, byteLength);
            } else {
                ByteBuffer dst = MemoryUtil.memByteBuffer(dstAddr, byteLength);
                ByteBuffer view = src.slice();
                view.limit(Math.min(view.limit(), byteLength));
                dst.put(view);
            }
        }
        long flushAlloc = slot.directBar() ? slot.deviceAllocation() : slot.stagingAllocation();
        if (testHarness != null) {
            testHarness.flushAllocation(flushAlloc, byteOffset, byteLength);
        } else {
            Vma.vmaFlushAllocation(allocator, flushAlloc, byteOffset, byteLength);
        }
        this.activeSlot = ringSlot;
        if (slot.directBar()) {
            transferStats.recordUpload(byteLength, 0);
        } else {
            enqueueCopyRegion(ringSlot, byteOffset, byteLength);
        }
    }

    /**
     * Records batched {@code vkCmdCopyBuffer} commands for all queued staging regions across slots.
     *
     * @param cmd active Vulkan command buffer
     * @return {@code true} if one or more staging-to-device copies were recorded
     */
    public boolean flushPendingCopy(VkCommandBuffer cmd) {
        ensureOpen();
        Objects.requireNonNull(cmd, "cmd");
        return flushPendingInternal(cmd);
    }

    /** Flushes queued regions through {@link SlotTestHarness} in headless tests. */
    public boolean flushPendingCopyForTesting() {
        ensureOpen();
        if (testHarness == null) {
            throw new IllegalStateException("Test harness not configured");
        }
        return flushPendingInternal(null);
    }

    private boolean flushPendingInternal(VkCommandBuffer cmd) {
        boolean anyCopied = false;
        for (int s = 0; s < FRAMES_IN_FLIGHT; s++) {
            int count = pendingCount[s];
            if (count <= 0) {
                continue;
            }
            RingSlot slot = slots[s];
            long[] offsets = pendingOffsets[s];
            long[] sizes = pendingSizes[s];
            long totalBytes = 0L;
            for (int i = 0; i < count; i++) {
                totalBytes += sizes[i];
            }
            if (testHarness != null) {
                testHarness.recordCopyRegions(
                        slot.stagingBuffer(), slot.deviceBuffer(), offsets, sizes, count);
            } else {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VkBufferCopy.Buffer regions = VkBufferCopy.calloc(count, stack);
                    for (int i = 0; i < count; i++) {
                        regions.get(i).set(offsets[i], offsets[i], sizes[i]);
                    }
                    VK10.vkCmdCopyBuffer(cmd, slot.stagingBuffer(), slot.deviceBuffer(), regions);
                }
            }
            transferStats.recordUpload(totalBytes, 1);
            pendingCount[s] = 0;
            anyCopied = true;
        }
        return anyCopied;
    }

    private void enqueueCopyRegion(int slotIndex, long byteOffset, long byteLength) {
        int count = pendingCount[slotIndex];
        if (count == pendingOffsets[slotIndex].length) {
            int newCap = count * 2;
            pendingOffsets[slotIndex] = Arrays.copyOf(pendingOffsets[slotIndex], newCap);
            pendingSizes[slotIndex] = Arrays.copyOf(pendingSizes[slotIndex], newCap);
        }
        pendingOffsets[slotIndex][count] = byteOffset;
        pendingSizes[slotIndex][count] = byteLength;
        pendingCount[slotIndex] = count + 1;
    }

    /** Returns the device-local {@code VkBuffer} handle for {@code ringSlot}. */
    public long deviceBufferHandle(int ringSlot) {
        ensureOpen();
        validateSlot(ringSlot);
        return slots[ringSlot].deviceBuffer();
    }

    /**
     * @return device-local {@code VkBuffer} handle for the active ring slot.
     */
    public long activeDeviceBufferHandle() {
        ensureOpen();
        return slots[activeSlot].deviceBuffer();
    }

    /**
     * @return per-slot quad capacity.
     */
    public int capacityQuads() {
        return capacityQuads;
    }

    /**
     * @return per-slot byte size ({@code capacityQuads * 80}).
     */
    public long slotByteSize() {
        return slotByteSize;
    }

    private static RingSlot allocateSlot(long allocator, long byteSize, boolean preferDirectBar) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (preferDirectBar) {
                VkBufferCreateInfo barInfo =
                        VkBufferCreateInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                                .size(byteSize)
                                .usage(
                                        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                                                | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
                                                | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                                .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
                VmaAllocationCreateInfo barAllocInfo =
                        VmaAllocationCreateInfo.calloc(stack)
                                .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
                                .flags(
                                        Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT
                                                | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
                LongBuffer pBarBuf = stack.mallocLong(1);
                PointerBuffer pBarAlloc = stack.mallocPointer(1);
                VmaAllocationInfo barOut = VmaAllocationInfo.calloc(stack);
                int barErr =
                        Vma.vmaCreateBuffer(
                                allocator, barInfo, barAllocInfo, pBarBuf, pBarAlloc, barOut);
                if (barErr == VK10.VK_SUCCESS && barOut.pMappedData() != 0L) {
                    return new RingSlot(
                            0L, 0L, barOut.pMappedData(), pBarBuf.get(0), pBarAlloc.get(0), true);
                }
                if (barErr == VK10.VK_SUCCESS) {
                    Vma.vmaDestroyBuffer(allocator, pBarBuf.get(0), pBarAlloc.get(0));
                }
            }

            VkBufferCreateInfo stagingInfo =
                    VkBufferCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                            .size(byteSize)
                            .usage(VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo stagingAllocInfo =
                    VmaAllocationCreateInfo.calloc(stack)
                            .usage(Vma.VMA_MEMORY_USAGE_CPU_TO_GPU)
                            .flags(Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
            LongBuffer pStagingBuf = stack.mallocLong(1);
            PointerBuffer pStagingAlloc = stack.mallocPointer(1);
            VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
            int err =
                    Vma.vmaCreateBuffer(
                            allocator,
                            stagingInfo,
                            stagingAllocInfo,
                            pStagingBuf,
                            pStagingAlloc,
                            outInfo);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vmaCreateBuffer (dynamic staging) failed with VkResult " + err);
            }

            VkBufferCreateInfo deviceInfo =
                    VkBufferCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                            .size(byteSize)
                            .usage(
                                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                                            | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
                                            | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo deviceAllocInfo =
                    VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pDeviceBuf = stack.mallocLong(1);
            PointerBuffer pDeviceAlloc = stack.mallocPointer(1);
            err =
                    Vma.vmaCreateBuffer(
                            allocator, deviceInfo, deviceAllocInfo, pDeviceBuf, pDeviceAlloc, null);
            if (err != VK10.VK_SUCCESS) {
                Vma.vmaDestroyBuffer(allocator, pStagingBuf.get(0), pStagingAlloc.get(0));
                throw new IllegalStateException(
                        "vmaCreateBuffer (dynamic device) failed with VkResult " + err);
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

    private static void validateCapacity(int capacityQuads) {
        if (capacityQuads < 1 || capacityQuads > DynamicQuadRingBuffer.MAX_CAPACITY_QUADS) {
            throw new IllegalArgumentException(
                    "capacityQuads must be in [1, "
                            + DynamicQuadRingBuffer.MAX_CAPACITY_QUADS
                            + "], got "
                            + capacityQuads);
        }
    }

    private static void validateSlot(int ringSlot) {
        if (ringSlot < 0 || ringSlot >= FRAMES_IN_FLIGHT) {
            throw new IllegalArgumentException(
                    "ringSlot must be in [0, " + (FRAMES_IN_FLIGHT - 1) + "], got " + ringSlot);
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
        if (testHarness != null) {
            Arrays.fill(slots, null);
            return;
        }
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
