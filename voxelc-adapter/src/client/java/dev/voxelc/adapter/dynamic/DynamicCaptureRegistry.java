package dev.voxelc.adapter.dynamic;

import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.material.BindlessTextureRegistry;

/**
 * Narrow registry contract consumed by {@link DynamicFrameCaptureSession} and {@link
 * Stream2PipelineClassifier} to break the {@code adapter.dynamic <-> adapter.render} package cycle
 * without leaking {@code VoxelCRegistrySync} internals.
 */
public interface DynamicCaptureRegistry {

    /**
     * @return {@code true} if a live Vulkan bindless descriptor backend is attached.
     */
    boolean isBindlessBackendAttached();

    /**
     * @return monotonic generation incremented whenever bindless slots are reset or reattached.
     */
    long bindlessGeneration();

    /**
     * @return Stream 2 triple-buffered dynamic quad ring.
     */
    DynamicQuadRingBuffer dynamicQuadRing();

    /**
     * @return Stream 2 3D-only dynamic collection controller.
     */
    DynamicCollectionController dynamicCollectionController();

    /**
     * @return bindless texture slot registry.
     */
    BindlessTextureRegistry bindlessTextureRegistry();

    /**
     * @return bindless Sampler0 texture resolver.
     */
    DynamicTextureResolver dynamicTextureResolver();

    /** Opens the 3D world Stream 2 dynamic collection window for {@code frameIndex}. */
    void beginDynamicFrame(long frameIndex);

    /**
     * Closes the 3D world Stream 2 collection window and flushes recorded quads to the ring
     * backend.
     */
    int endDynamicFrameAndUpload();

    /** Opens the first-person hand Stream 2 sub-window and returns its starting quad offset. */
    int beginFirstPersonHand();

    /** Closes the hand sub-window and uploads only the newly appended hand quads. */
    int endFirstPersonHandAndUpload(int startQuadIndex);

    /** Resets dynamic quad ring counters so aborted/unloaded captures never leak stale quads. */
    void resetDynamicQuadRing();
}
