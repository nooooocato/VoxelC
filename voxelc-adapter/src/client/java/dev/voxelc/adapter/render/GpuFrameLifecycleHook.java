package dev.voxelc.adapter.render;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Minimal cold-path lifecycle hook attached to {@link GpuRenderSession} only when an external
 * dev-only debug harness module ({@code voxelc-debug-fabric}) is loaded. Remains {@code null} in
 * production release builds for strict zero-allocation overhead.
 */
public interface GpuFrameLifecycleHook extends AutoCloseable {

    /** Invoked once after {@link VmaVulkanRuntime} and baseline GPU pools finish initialization. */
    default void onGpuInitialized(VmaVulkanRuntime runtime) {
    }

    /** Invoked immediately before recording the World {@code RenderGraph} on {@code frameIndex}. */
    default void onBeforeWorldFrame(
            long frameIndex,
            VkCommandBuffer cmd,
            VmaVulkanRuntime runtime,
            ViewportSizing sizing,
            ComputeOutputTarget target) {
    }

    /** Invoked in {@code finally} after World {@code RenderGraph} recording completes or throws. */
    default void onAfterWorldFrame(long frameIndex, VmaVulkanRuntime runtime) {
    }

    /** Invoked immediately before recording the First-Person Hand sub-frame on {@code frameIndex}. */
    default void onBeforeHandSubFrame(
            long frameIndex,
            VkCommandBuffer cmd,
            VmaVulkanRuntime runtime,
            ViewportSizing sizing,
            ComputeOutputTarget target) {
    }

    /** Invoked in {@code finally} after First-Person Hand recording completes or throws. */
    default void onAfterHandSubFrame(long frameIndex, VmaVulkanRuntime runtime) {
    }

    @Override
    default void close() {
    }
}
