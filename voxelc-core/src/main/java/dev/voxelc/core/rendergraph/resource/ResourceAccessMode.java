package dev.voxelc.core.rendergraph.resource;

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
            false),
    /**
     * Compute shader uniform buffer read ({@code ConstantBuffer<T>} / {@code LDC} Constant Cache).
     */
    READ_UNIFORM(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_UNIFORM_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            true,
            false,
            false),
    /**
     * Combined compute storage + uniform read protecting dual-usage buffers during SSBO->UBO
     * migration.
     */
    READ_STORAGE_AND_UNIFORM(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK13.VK_ACCESS_2_UNIFORM_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            true,
            false,
            false),
    READ_INDIRECT_ARGS(
            VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
            VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            true,
            false,
            false),
    /** Combined indirect command read and compute shader storage read. */
    READ_INDIRECT_AND_STORAGE(
            VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT
                    | VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT | VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            true,
            false,
            false),
    /**
     * Combined indirect command read and compute shader storage read/write (e.g. {@code
     * tile_prefix_sum}).
     */
    READ_INDIRECT_WRITE_STORAGE(
            VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT
                    | VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT
                    | VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
                    | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            true,
            true,
            false),
    WRITE_STORAGE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            false,
            true,
            false),
    READ_WRITE_STORAGE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            true,
            true,
            false),
    /**
     * Atomic read-modify-write across consecutive passes in the same concurrent group (zero
     * intermediate barrier).
     */
    CONCURRENT_ATOMIC_WRITE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            true,
            true,
            true),
    /**
     * Non-overlapping storage writes across consecutive passes (e.g. Opaque->Cutout tiles,
     * BlitVoxel->BlitGeneral).
     */
    DISJOINT_STORAGE_WRITE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            false,
            true,
            true),
    /**
     * Non-overlapping storage reads+writes across consecutive passes (e.g. BlitVoxel->BlitGeneral
     * depth test).
     */
    DISJOINT_STORAGE_READ_WRITE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            true,
            true,
            true),
    READ_SAMPLED(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT
                    | VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            true,
            false,
            false),
    /**
     * Compute sampled read of an externally managed image kept in {@code VK_IMAGE_LAYOUT_GENERAL}.
     */
    READ_SAMPLED_GENERAL(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            true,
            false,
            false),
    /**
     * Combined compute sampled read + storage write on disjoint mip subresources in {@code GENERAL}
     * layout.
     */
    READ_SAMPLED_WRITE_STORAGE_GENERAL(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            true,
            true,
            false),
    READ_TRANSFER(
            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
            VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            true,
            false,
            false),
    WRITE_TRANSFER(
            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
            VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            false,
            true,
            false),
    /**
     * Transfer copy reading and writing the same buffer within a pass (e.g. {@code
     * phase2_transfer}).
     */
    READ_WRITE_TRANSFER(
            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
            VK13.VK_ACCESS_2_TRANSFER_READ_BIT | VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            true,
            true,
            false),
    COLOR_ATTACHMENT_WRITE(
            VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
            VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            false,
            true,
            false),
    DEPTH_ATTACHMENT_WRITE(
            VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT
                    | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
            VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
            false,
            true,
            false);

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
            boolean concurrentWrite) {
        this.stageMask = stageMask;
        this.accessMask = accessMask;
        this.imageLayout = imageLayout;
        this.reads = reads;
        this.writes = writes;
        this.concurrentWrite = concurrentWrite;
    }

    /** Returns the Vulkan Synchronization2 pipeline stage mask for this access mode. */
    public long stageMask() {
        return stageMask;
    }

    /** Returns the Vulkan Synchronization2 access mask for this access mode. */
    public long accessMask() {
        return accessMask;
    }

    /** Returns the required Vulkan image layout for image resources accessed in this mode. */
    public int imageLayout() {
        return imageLayout;
    }

    /** Returns whether this access mode reads data. */
    public boolean isRead() {
        return reads;
    }

    /** Returns whether this access mode writes data. */
    public boolean isWrite() {
        return writes;
    }

    /**
     * Returns whether consecutive passes using the same concurrent/disjoint write mode may execute
     * without an intermediate barrier.
     */
    public boolean isConcurrentWrite() {
        return concurrentWrite;
    }

    /** Coalesces two accesses to the same resource within a single pass per Spec Section 5.2.4. */
    public ResourceAccessMode coalesceIntraPass(ResourceAccessMode other) {
        if (this == other) {
            return this;
        }
        if (isTransferMode(this) && isTransferMode(other)) {
            return READ_WRITE_TRANSFER;
        }
        if ((hasIndirectRead(this) && hasComputeStorage(other))
                || (hasIndirectRead(other) && hasComputeStorage(this))) {
            return (this.writes || other.writes)
                    ? READ_INDIRECT_WRITE_STORAGE
                    : READ_INDIRECT_AND_STORAGE;
        }
        if (isUniformOrStorageRead(this) && isUniformOrStorageRead(other)) {
            return READ_STORAGE_AND_UNIFORM;
        }
        if (!this.writes && !other.writes && this.imageLayout == other.imageLayout) {
            return this;
        }
        if ((this == READ_SAMPLED_GENERAL && other == WRITE_STORAGE)
                || (this == WRITE_STORAGE && other == READ_SAMPLED_GENERAL)
                || (this == READ_SAMPLED_WRITE_STORAGE_GENERAL
                        && (other == WRITE_STORAGE || other == READ_SAMPLED_GENERAL))
                || (other == READ_SAMPLED_WRITE_STORAGE_GENERAL
                        && (this == WRITE_STORAGE || this == READ_SAMPLED_GENERAL))) {
            return READ_SAMPLED_WRITE_STORAGE_GENERAL;
        }
        return READ_WRITE_STORAGE;
    }

    private static boolean isUniformOrStorageRead(ResourceAccessMode mode) {
        return mode == READ_STORAGE || mode == READ_UNIFORM || mode == READ_STORAGE_AND_UNIFORM;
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
                || mode == DISJOINT_STORAGE_READ_WRITE
                || mode == READ_INDIRECT_AND_STORAGE
                || mode == READ_INDIRECT_WRITE_STORAGE;
    }
}
