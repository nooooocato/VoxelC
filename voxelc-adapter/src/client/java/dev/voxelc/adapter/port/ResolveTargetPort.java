package dev.voxelc.adapter.port;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.vulkan.runtime.ComputeOutputTarget;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Backend-agnostic port for managing VoxelC's resolve targets, zero-copy direct-write
 * acquisition, optional copy fallback, and final fullscreen resolve onto Minecraft's main target.
 */
public interface ResolveTargetPort extends AutoCloseable {

    void ensureTargets(int width, int height);

    void ensurePipelines(String vertexGlsl, String overlayFragGlsl, String depthFragGlsl, String diffFragGlsl);

    /**
     * Acquires the {@link ComputeOutputTarget} for the current frame.
     * Implementations should cache the direct-write target on resize (zero per-frame allocation)
     * and fall back to {@code fallbackResources} when {@code requiresHdrSceneColor} is true
     * and the host backend only provides an LDR {@code RGBA8_UNORM} storage target.
     */
    ComputeOutputTarget acquireComputeOutputTarget(
            boolean requiresHdrSceneColor,
            VmaVulkanRuntime.ViewportResources fallbackResources,
            boolean internalImagesInitialized);

    /**
     * Copies {@code internalColorImage}/{@code internalDepthImage} into the host resolve targets
     * if the active frame did not write directly to them; no-op on the zero-copy direct-write path.
     */
    void copyFromInternalOverlayIfNeeded(
            VkCommandBuffer cmd,
            long internalColorImage,
            long internalDepthImage,
            int width,
            int height,
            boolean copyDepth);

    void resolveToMainTarget(DebugViewMode mode, RenderTarget mainTarget);

    void resolveDiffToMainTarget(RenderTarget mainTarget);

    @Override
    void close();
}
