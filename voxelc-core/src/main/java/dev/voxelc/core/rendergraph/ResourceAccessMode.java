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
            false
    ),
    WRITE_STORAGE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            false,
            true
    ),
    READ_WRITE_STORAGE(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            true,
            true
    ),
    READ_SAMPLED(
            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
            VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            true,
            false
    ),
    READ_TRANSFER(
            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
            VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            true,
            false
    ),
    WRITE_TRANSFER(
            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
            VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            false,
            true
    ),
    COLOR_ATTACHMENT_WRITE(
            VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
            VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            false,
            true
    ),
    DEPTH_ATTACHMENT_WRITE(
            VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
            VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
            VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
            false,
            true
    );

    private final long stageMask;
    private final long accessMask;
    private final int imageLayout;
    private final boolean reads;
    private final boolean writes;

    ResourceAccessMode(long stageMask, long accessMask, int imageLayout, boolean reads, boolean writes) {
        this.stageMask = stageMask;
        this.accessMask = accessMask;
        this.imageLayout = imageLayout;
        this.reads = reads;
        this.writes = writes;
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
     * Coalesces two accesses to the same resource within a single pass per Spec Section 5.2.4.
     * Any combination of distinct modes or any read+write combination promotes to {@link #READ_WRITE_STORAGE}.
     *
     * @param other second access mode for the same resource within the same pass
     * @return coalesced access mode
     */
    public ResourceAccessMode coalesceIntraPass(ResourceAccessMode other) {
        if (this == other) {
            return this;
        }
        return READ_WRITE_STORAGE;
    }
}
