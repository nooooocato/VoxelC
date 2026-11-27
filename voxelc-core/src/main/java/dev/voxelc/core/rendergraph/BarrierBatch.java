package dev.voxelc.core.rendergraph;

import java.util.List;
import java.util.Objects;

/**
 * Synchronization2 barrier batch emitted immediately before a single compiled RenderGraph pass.
 *
 * @param passId         target pass identifier
 * @param bufferBarriers buffer memory barriers to emit before the pass
 * @param imageBarriers  image memory barriers to emit before the pass
 */
public record BarrierBatch(
        String passId,
        List<BufferBarrier> bufferBarriers,
        List<ImageBarrier> imageBarriers
) {

    /**
     * Single Vulkan Synchronization2 buffer memory barrier.
     *
     * @param resourceName  target buffer resource name
     * @param srcStageMask  source pipeline stage mask
     * @param srcAccessMask source access mask
     * @param dstStageMask  destination pipeline stage mask
     * @param dstAccessMask destination access mask
     */
    public record BufferBarrier(
            String resourceName,
            long srcStageMask,
            long srcAccessMask,
            long dstStageMask,
            long dstAccessMask
    ) {
        public BufferBarrier {
            Objects.requireNonNull(resourceName, "resourceName");
        }
    }

    /**
     * Single Vulkan Synchronization2 image memory barrier.
     *
     * @param resourceName  target image resource name
     * @param srcStageMask  source pipeline stage mask
     * @param srcAccessMask source access mask
     * @param dstStageMask  destination pipeline stage mask
     * @param dstAccessMask destination access mask
     * @param oldLayout     previous Vulkan image layout
     * @param newLayout     new Vulkan image layout
     * @param mipmapped     whether the barrier covers the full mip chain
     */
    public record ImageBarrier(
            String resourceName,
            long srcStageMask,
            long srcAccessMask,
            long dstStageMask,
            long dstAccessMask,
            int oldLayout,
            int newLayout,
            boolean mipmapped
    ) {
        public ImageBarrier {
            Objects.requireNonNull(resourceName, "resourceName");
        }
    }

    public BarrierBatch {
        Objects.requireNonNull(passId, "passId");
        bufferBarriers = List.copyOf(Objects.requireNonNull(bufferBarriers, "bufferBarriers"));
        imageBarriers = List.copyOf(Objects.requireNonNull(imageBarriers, "imageBarriers"));
    }

    /**
     * Returns whether this batch contains zero buffer and image barriers.
     *
     * @return {@code true} if no barriers are needed
     */
    public boolean isEmpty() {
        return bufferBarriers.isEmpty() && imageBarriers.isEmpty();
    }

    /**
     * Returns the total number of buffer + image barriers in this batch.
     *
     * @return barrier count
     */
    public int totalBarrierCount() {
        return bufferBarriers.size() + imageBarriers.size();
    }
}
