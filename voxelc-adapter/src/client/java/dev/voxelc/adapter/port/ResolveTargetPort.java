package dev.voxelc.adapter.port;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.vulkan.runtime.ComputeOutputTarget;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Backend-agnostic port for managing VoxelC's resolve targets, zero-copy direct-write
 * acquisition, optional copy fallback, and final fullscreen resolve onto Minecraft's main target.
 */
public interface ResolveTargetPort extends AutoCloseable {

    /**
     * Ensures host resolve targets are allocated and sized for the given viewport dimensions.
     *
     * @param width  viewport width in pixels
     * @param height viewport height in pixels
     */
    void ensureTargets(int width, int height);

    /**
     * Ensures host resolve targets are allocated for {@code width x height}, lazily allocating the
     * vanilla diff-compare texture only when {@code diffCompareActive} is {@code true} and retiring
     * superseded targets after 3 frames.
     */
    default void ensureTargets(int width, int height, boolean diffCompareActive, long frameIndex) {
        ensureTargets(width, height);
    }

    /** Returns whether a direct-write LDR target is currently cached and ready. */
    default boolean hasDirectLdrTarget() {
        return true;
    }

    /** Configures whether host {@code R32_SFLOAT} textures support {@code STORAGE_IMAGE_BIT}. */
    default void setDirectDepthStorageSupported(boolean supported) {
    }

    /**
     * Ensures fullscreen resolve graphics pipelines are compiled from the given GLSL sources.
     *
     * @param vertexGlsl      fullscreen triangle vertex shader GLSL
     * @param overlayFragGlsl color+depth overlay resolve fragment shader GLSL
     * @param depthFragGlsl   depth-only resolve fragment shader GLSL
     * @param diffFragGlsl    vanilla diff-compare fragment shader GLSL
     */
    void ensurePipelines(String vertexGlsl, String overlayFragGlsl, String depthFragGlsl, String diffFragGlsl);

    /**
     * Acquires the {@link ComputeOutputTarget} for the current frame.
     * Implementations should cache the direct-write target on resize (zero per-frame allocation)
     * and fall back to {@code fallbackResources} when {@code requiresHdrSceneColor} is true
     * and the host backend only provides an LDR {@code RGBA8_UNORM} storage target.
     *
     * @param requiresHdrSceneColor     {@code true} when the active pipeline requires {@code HDR_RGBA16F}
     * @param fallbackResources         internal VMA viewport resources for copy-fallback mode
     * @param internalImagesInitialized whether internal viewport images are already initialized
     * @return the {@link ComputeOutputTarget} to bind for compute passes
     */
    ComputeOutputTarget acquireComputeOutputTarget(
            boolean requiresHdrSceneColor,
            ViewportResourceSet fallbackResources,
            boolean internalImagesInitialized);

    /**
     * Copies {@code internalColorImage}/{@code internalDepthImage} into the host resolve targets
     * if the active frame did not write directly to them; no-op on the zero-copy direct-write path.
     *
     * @param cmd                active Vulkan command buffer
     * @param internalColorImage internal VMA color image handle
     * @param internalDepthImage internal VMA depth image handle
     * @param width              viewport width in pixels
     * @param height             viewport height in pixels
     * @param copyDepth          whether depth should also be copied
     */
    void copyFromInternalOverlayIfNeeded(
            VkCommandBuffer cmd,
            long internalColorImage,
            long internalDepthImage,
            int width,
            int height,
            boolean copyDepth);

    /**
     * Resolves VoxelC's overlay output onto Minecraft's main {@link RenderTarget}.
     *
     * @param mode       active debug/shaded view mode
     * @param mainTarget Minecraft's main render target
     */
    void resolveToMainTarget(DebugViewMode mode, RenderTarget mainTarget);

    /**
     * Resolves the F10 vanilla diff-compare view onto Minecraft's main {@link RenderTarget}.
     *
     * @param mainTarget Minecraft's main render target
     */
    void resolveDiffToMainTarget(RenderTarget mainTarget);

    /**
     * Resolves the First-Person Hand sub-frame onto {@code mainTarget} without world depth rejection
     * ({@code ALWAYS_PASS} premultiplied-alpha composite).
     *
     * @param mode       active debug/shaded view mode
     * @param mainTarget Minecraft's main render target
     */
    default void resolveHandToMainTarget(DebugViewMode mode, RenderTarget mainTarget) {
        resolveToMainTarget(mode, mainTarget);
    }

    /**
     * Resolves the F10 vanilla diff-compare heatmap for First-Person Hand pixels only, preserving
     * the already-diffed world background wherever the hand target is transparent.
     *
     * @param mainTarget Minecraft's main render target
     */
    default void resolveHandDiffToMainTarget(RenderTarget mainTarget) {
        resolveDiffToMainTarget(mainTarget);
    }

    @Override
    void close();
}
