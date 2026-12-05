package dev.voxelc.core.rendergraph;

import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

/**
 * Resource access mode within a RenderGraph pass, mapped directly to Vulkan Synchronization2
 * pipeline stages, access flags, and image layouts.
 */
public enum ResourceAccessMode {
    READ_STORAGE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            true,
            false,
            false
    ),
    READ_INDIRECT_ARGS(
            VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
            VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            true,
            false,
            false
    ),
    /** Combined indirect command read and compute shader storage read. */
    READ_INDIRECT_AND_STORAGE(
            VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT | VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            true,
            false,
            false
    ),
    /** Combined indirect command read and compute shader storage read/write (e.g. {@code tile_prefix_sum}). */
    READ_INDIRECT_WRITE_STORAGE(
            VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT
                    | VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
                    | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            true,
            true,
            false
    ),
    WRITE_STORAGE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            false,
            true,
            false
    ),
    READ_WRITE_STORAGE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            true,
            true,
            false
    ),
    /** Atomic read-modify-write across consecutive passes in the same concurrent group (zero intermediate barrier). */
    CONCURRENT_ATOMIC_WRITE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            true,
            true,
            true
    ),
    /** Non-overlapping storage writes across consecutive passes (e.g. Opaque->Cutout tiles, BlitVoxel->BlitGeneral). */
    DISJOINT_STORAGE_WRITE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            false,
            true,
            true
    ),
    READ_SAMPLED(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            true,
            false,
            false
    ),
    READ_TRANSFER(
            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
            VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            true,
            false,
            false
    ),
    WRITE_TRANSFER(
            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
            VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            false,
            true,
            false
    ),
    /** Transfer copy reading and writing the same buffer within a pass (e.g. {@code phase2_transfer}). */
    READ_WRITE_TRANSFER(
            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
            VK13.VK_ACCESS_2_TRANSFER_READ_BIT | VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            true,
            true,
            false
    ),
    COLOR_ATTACHMENT_WRITE(
            VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
            VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            false,
            true,
            false
    ),
    DEPTH_ATTACHMENT_WRITE(
            VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
            VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
            false,
            true,
            false
    );

    private final long stageMask;
    private final long accessMask;
    private final int imageLayout;
    private final boolean reads;
    private final boolean writes;
    private final boolean concurrentWrite;

    ResourceAccessMode(
            long stageMask,
            long accessMask,
            int imageLayout,
            boolean reads,
            boolean writes,
            boolean concurrentWrite
    ) {
        this.stageMask = stageMask;
        this.accessMask = accessMask;
        this.imageLayout = imageLayout;
        this.reads = reads;
        this.writes = writes;
        this.concurrentWrite = concurrentWrite;
    }

    /**
     * Returns the Vulkan Synchronization2 pipeline stage mask for this access mode.
     *
     * @return {@code VkPipelineStageFlags2} bitmask
     */
    public long stageMask() {
        return stageMask;
    }

    /**
     * Returns the Vulkan Synchronization2 access mask for this access mode.
     *
     * @return {@code VkAccessFlags2} bitmask
     */
    public long accessMask() {
        return accessMask;
    }

    /**
     * Returns the required Vulkan image layout for image resources accessed in this mode.
     *
     * @return {@code VkImageLayout} constant
     */
    public int imageLayout() {
        return imageLayout;
    }

    /**
     * Returns whether this access mode reads data.
     *
     * @return {@code true} if reading
     */
    public boolean isRead() {
        return reads;
    }

    /**
     * Returns whether this access mode writes data.
     *
     * @return {@code true} if writing
     */
    public boolean isWrite() {
        return writes;
    }

    /**
     * Returns whether consecutive passes using the same concurrent/disjoint write mode may execute
     * without an intermediate barrier.
     *
     * @return {@code true} for {@link #CONCURRENT_ATOMIC_WRITE} and {@link #DISJOINT_STORAGE_WRITE}
     */
    public boolean isConcurrentWrite() {
        return concurrentWrite;
    }

    /**
     * Coalesces two accesses to the same resource within a single pass per Spec Section 5.2.4.
     * Transfer read+write promotes to {@link #READ_WRITE_TRANSFER}, indirect+storage combinations
     * preserve {@code DRAW_INDIRECT_BIT} alongside compute shader access, and general read+write or
     * incompatible write modes promote to {@link #READ_WRITE_STORAGE}.
     *
     * @param other second access mode for the same resource within the same pass
     * @return coalesced access mode
     */
    public ResourceAccessMode coalesceIntraPass(ResourceAccessMode other) {
        if (this == other) {
            return this;
        }
        if (isTransferMode(this) && isTransferMode(other)) {
            return READ_WRITE_TRANSFER;
        }
        if ((hasIndirectRead(this) && hasComputeStorage(other))
                || (hasIndirectRead(other) && hasComputeStorage(this))) {
            return (this.writes || other.writes) ? READ_INDIRECT_WRITE_STORAGE : READ_INDIRECT_AND_STORAGE;
        }
        if (!this.writes && !other.writes && this.imageLayout == other.imageLayout) {
            return this;
        }
        return READ_WRITE_STORAGE;
    }

    private static boolean isTransferMode(ResourceAccessMode mode) {
        return mode == READ_TRANSFER || mode == WRITE_TRANSFER || mode == READ_WRITE_TRANSFER;
    }

    private static boolean hasIndirectRead(ResourceAccessMode mode) {
        return mode == READ_INDIRECT_ARGS
                || mode == READ_INDIRECT_AND_STORAGE
                || mode == READ_INDIRECT_WRITE_STORAGE;
    }

    private static boolean hasComputeStorage(ResourceAccessMode mode) {
        return mode == READ_STORAGE
                || mode == WRITE_STORAGE
                || mode == READ_WRITE_STORAGE
                || mode == CONCURRENT_ATOMIC_WRITE
                || mode == DISJOINT_STORAGE_WRITE
                || mode == READ_INDIRECT_AND_STORAGE
                || mode == READ_INDIRECT_WRITE_STORAGE;
    }
}
