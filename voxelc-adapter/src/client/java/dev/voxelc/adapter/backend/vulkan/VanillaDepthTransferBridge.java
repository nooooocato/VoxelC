package dev.voxelc.adapter.backend.vulkan;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.voxelc.core.vulkan.runtime.FrameDispatchRequest;

/**
 * Cold-path Vanilla color &amp; depth availability probe confined to {@code
 * dev.voxelc.adapter.backend.vulkan}.
 *
 * <p>Verifies whether Renderpearl's {@code mainTarget} color and depth attachments support sampled
 * binding ({@code USAGE_TEXTURE_BINDING}) so cold-path depth inspection can degrade cleanly with
 * {@code depthDiffAvailable=false} instead of ever issuing an illegal raw {@code
 * vkCmdCopyImageToBuffer} on a non-{@code TRANSFER_SRC} depth attachment.
 */
public final class VanillaDepthTransferBridge {

    /**
     * Inspection result describing whether Vanilla depth can be safely sampled into {@code
     * R32_SFLOAT}.
     *
     * @param available {@code true} if color/depth views and sampler handles are ready for compute
     *     sampling
     * @param fallbackReason diagnostic explanation when {@code available} is {@code false} (empty
     *     otherwise)
     * @param seedInput unwrapped Vulkan view/sampler handles (or {@link
     *     FrameDispatchRequest.VanillaSolidSeedInput#NONE})
     */
    public record DepthTransferAvailability(
            boolean available,
            String fallbackReason,
            FrameDispatchRequest.VanillaSolidSeedInput seedInput) {
        /** Creates an unavailable probe outcome carrying {@code reason}. */
        public static DepthTransferAvailability unavailable(String reason) {
            return new DepthTransferAvailability(
                    false, reason, FrameDispatchRequest.VanillaSolidSeedInput.NONE);
        }
    }

    private VanillaDepthTransferBridge() {}

    /**
     * Inspects {@code mainTarget} and builds a safe {@link
     * FrameDispatchRequest.VanillaSolidSeedInput} descriptor for cold-path Vanilla color + depth
     * sampling, or returns an explicit {@code depthDiffAvailable=false} fallback reason if handles
     * or usage bits are unavailable.
     *
     * @param mainTarget Minecraft main render target (nullable)
     * @return probe availability result
     */
    public static DepthTransferAvailability probeMainTarget(RenderTarget mainTarget) {
        if (mainTarget == null) {
            return DepthTransferAvailability.unavailable("Minecraft mainRenderTarget is null");
        }
        GpuTexture colorTex = mainTarget.getColorTexture();
        GpuTexture depthTex = mainTarget.getDepthTexture();
        if (colorTex == null || mainTarget.getColorTextureView() == null) {
            return DepthTransferAvailability.unavailable(
                    "mainRenderTarget color texture/view unavailable");
        }
        if (depthTex == null || mainTarget.getDepthTextureView() == null) {
            return DepthTransferAvailability.unavailable(
                    "mainRenderTarget depth texture/view unavailable");
        }
        if ((colorTex.usage() & GpuTexture.USAGE_TEXTURE_BINDING) == 0) {
            return DepthTransferAvailability.unavailable(
                    "mainRenderTarget color texture lacks USAGE_TEXTURE_BINDING for sampled transfer");
        }
        if ((depthTex.usage() & GpuTexture.USAGE_TEXTURE_BINDING) == 0) {
            return DepthTransferAvailability.unavailable(
                    "mainRenderTarget depth texture lacks USAGE_TEXTURE_BINDING for sampled R32_SFLOAT transfer");
        }
        var samplerCache = RenderSystem.getSamplerCache();
        if (samplerCache == null) {
            return DepthTransferAvailability.unavailable(
                    "RenderSystem samplerCache is unavailable");
        }
        long colorImg = RenderpearlHandleUnwrapper.unwrapImage(colorTex);
        long colorView = RenderpearlHandleUnwrapper.unwrapView(mainTarget.getColorTextureView());
        long depthImg = RenderpearlHandleUnwrapper.unwrapImage(depthTex);
        long depthView = RenderpearlHandleUnwrapper.unwrapView(mainTarget.getDepthTextureView());
        GpuSampler nearest = samplerCache.getClampToEdge(FilterMode.NEAREST);
        long samplerHandle = RenderpearlHandleUnwrapper.unwrapSampler(nearest);
        if (colorImg == 0L
                || colorView == 0L
                || depthImg == 0L
                || depthView == 0L
                || samplerHandle == 0L) {
            return DepthTransferAvailability.unavailable(
                    "Failed to unwrap Renderpearl Vulkan handles for mainTarget");
        }
        return new DepthTransferAvailability(
                true,
                "",
                new FrameDispatchRequest.VanillaSolidSeedInput(
                        colorView, depthView, samplerHandle));
    }
}
