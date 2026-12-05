package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.telemetry.TransferStatsLedger;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Owns per-frame ReBAR uniform/section-order ring indices and the 3-frame {@link RingStagingBelt}
 * extracted from {@link VmaVulkanRuntime}.
 */
final class VmaFrameRingsAndStaging implements AutoCloseable {

    private final long allocator;
    private final TransferStatsLedger transferStats;
    private RingStagingBelt stagingBelt;
    private VkCommandBuffer activeFlushCmd;
    private long stagingFlushFrameCounter;
    private long activeFrameIndex;
    private int activeUniformSlot;
    private int activeSectionOrderSlot;

    VmaFrameRingsAndStaging(long allocator, TransferStatsLedger transferStats) {
        this.allocator = allocator;
        this.transferStats = Objects.requireNonNull(transferStats, "transferStats");
    }

    void beginFrameSlots(long frameIndex) {
        this.activeFrameIndex = frameIndex;
        this.activeUniformSlot = Math.floorMod(frameIndex, VmaVulkanRuntime.BAR_RING_SLOTS);
    }

    long activeFrameIndex() {
        return activeFrameIndex;
    }

    int activeUniformSlot() {
        return activeUniformSlot;
    }

    int activeSectionOrderSlot() {
        return activeSectionOrderSlot;
    }

    int advanceSectionOrderSlot() {
        this.activeSectionOrderSlot = (this.activeSectionOrderSlot + 1) % VmaVulkanRuntime.BAR_RING_SLOTS;
        return this.activeSectionOrderSlot;
    }

    void resetSectionOrderSlot() {
        this.activeSectionOrderSlot = 0;
    }

    void writeBufferOrUpdate(
            VkCommandBuffer cmd,
            VmaVulkanRuntime.GpuBuffer dst,
            long dstOffset,
            ByteBuffer src
    ) {
        int len = src.remaining();
        if (len <= 0) {
            return;
        }
        if (dst.isPersistentlyMapped() && dstOffset >= 0L && dstOffset + len <= dst.byteSize()) {
            long dstAddr = dst.mappedPtr() + dstOffset;
            if (src.isDirect()) {
                MemoryUtil.memCopy(MemoryUtil.memAddress(src), dstAddr, len);
            } else {
                ByteBuffer dstView = MemoryUtil.memByteBuffer(dstAddr, len);
                dstView.put(src.slice());
            }
            Vma.vmaFlushAllocation(allocator, dst.allocation(), dstOffset, len);
            transferStats.recordUpload(len, 0);
            return;
        }
        VK10.vkCmdUpdateBuffer(cmd, dst.buffer(), dstOffset, src.slice());
        transferStats.recordUpload(len, 1);
    }

    void stagePoolWrite(long dstBuffer, long dstByteOffset, ByteBuffer src) {
        ensureStagingBelt().stage(dstBuffer, dstByteOffset, src);
    }

    boolean flushPendingUploads(VkCommandBuffer cmd) {
        return flushPendingUploads(cmd, stagingFlushFrameCounter++);
    }

    boolean flushPendingUploads(VkCommandBuffer cmd, long frameIndex) {
        if (stagingBelt == null) {
            return false;
        }
        activeFlushCmd = Objects.requireNonNull(cmd, "cmd");
        try {
            int copyCommands = stagingBelt.flush(frameIndex);
            long flushedBytes = stagingBelt.lastFlushedBytes();
            if (flushedBytes > 0L || copyCommands > 0) {
                transferStats.recordUpload(flushedBytes, copyCommands);
            }
            return copyCommands > 0;
        } finally {
            activeFlushCmd = null;
        }
    }

    long stagingSlabUsedBytes() {
        return stagingBelt != null ? stagingBelt.usedSlabBytes() : 0L;
    }

    long stagingSlabCapacityBytes() {
        return stagingBelt != null ? stagingBelt.slabCapacityBytes() : RingStagingBelt.DEFAULT_SLAB_BYTES;
    }

    private RingStagingBelt ensureStagingBelt() {
        if (stagingBelt == null) {
            stagingBelt = new RingStagingBelt(
                    RingStagingBelt.DEFAULT_SLAB_BYTES,
                    new VmaStagingSlabOps(allocator, () -> activeFlushCmd));
        }
        return stagingBelt;
    }

    @Override
    public void close() {
        if (stagingBelt != null) {
            stagingBelt.close();
            stagingBelt = null;
        }
    }
}
