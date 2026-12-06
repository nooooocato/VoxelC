package dev.voxelc.adapter.backend.vulkan;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.voxelc.core.vulkan.runtime.FrameDispatchRequest;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Cold-path Vanilla color &amp; depth extraction bridge confined to {@code dev.voxelc.adapter.backend.vulkan}.
 *
 * <p>Reuses {@link RenderpearlResolveOverlayCopier}'s Synchronization2 barrier contract so
 * {@code SEED_VANILLA_SOLID} can safely sample Renderpearl's {@code mainTarget} depth texture
 * (even when {@code D24_UNORM_S8_UINT} / {@code D32_SFLOAT_S8_UINT} or missing {@code TRANSFER_SRC_BIT})
 * into VoxelC's transfer-safe {@code R32_SFLOAT} {@code OUT_DEPTH} image without ever issuing an
 * illegal raw {@code vkCmdCopyImageToBuffer} on a non-{@code TRANSFER_SRC} depth attachment.
 */
public final class VanillaDepthTransferBridge {

    /** Inspection result describing whether Vanilla depth can be safely sampled into {@code R32_SFLOAT}. */
    public record DepthTransferAvailability(
            boolean available,
            String fallbackReason,
            FrameDispatchRequest.VanillaSolidSeedInput seedInput
    ) {
        public static DepthTransferAvailability unavailable(String reason) {
            return new DepthTransferAvailability(false, reason, FrameDispatchRequest.VanillaSolidSeedInput.NONE);
        }
    }

    private VanillaDepthTransferBridge() {
    }

    /**
     * Inspects {@code mainTarget} and builds a safe {@link FrameDispatchRequest.VanillaSolidSeedInput}
     * descriptor for cold-path Vanilla color + depth transfer via {@code SEED_VANILLA_SOLID}, or
     * returns a clear {@code depthDiffAvailable=false} fallback reason if handles are unavailable.
     */
    public static DepthTransferAvailability probeMainTarget(RenderTarget mainTarget) {
        if (mainTarget == null) {
            return DepthTransferAvailability.unavailable("Minecraft mainRenderTarget is null");
        }
        GpuTexture colorTex = mainTarget.getColorTexture();
        GpuTexture depthTex = mainTarget.getDepthTexture();
        if (colorTex == null || mainTarget.getColorTextureView() == null) {
            return DepthTransferAvailability.unavailable("mainRenderTarget color texture/view unavailable");
        }
        if (depthTex == null || mainTarget.getDepthTextureView() == null) {
            return DepthTransferAvailability.unavailable("mainRenderTarget depth texture/view unavailable");
        }
        if ((depthTex.usage() & GpuTexture.USAGE_TEXTURE_BINDING) == 0) {
            return DepthTransferAvailability.unavailable(
                    "mainRenderTarget depth texture lacks USAGE_TEXTURE_BINDING for sampled R32_SFLOAT transfer");
        }
        long colorImg = RenderpearlHandleUnwrapper.unwrapImage(colorTex);
        long colorView = RenderpearlHandleUnwrapper.unwrapView(mainTarget.getColorTextureView());
        long depthImg = RenderpearlHandleUnwrapper.unwrapImage(depthTex);
        long depthView = RenderpearlHandleUnwrapper.unwrapView(mainTarget.getDepthTextureView());
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        long samplerHandle = RenderpearlHandleUnwrapper.unwrapSampler(nearest);
        if (colorImg == 0L || colorView == 0L || depthImg == 0L || depthView == 0L || samplerHandle == 0L) {
            return DepthTransferAvailability.unavailable("Failed to unwrap Renderpearl Vulkan handles for mainTarget");
        }
        return new DepthTransferAvailability(
                true,
                "",
                new FrameDispatchRequest.VanillaSolidSeedInput(colorView, depthView, samplerHandle));
    }

    /**
     * Synchronizes Vanilla attachment writes on {@code mainTarget} before compute sampling into
     * transfer-safe {@code RGBA8_UNORM} + {@code R32_SFLOAT} images using the exact
     * {@link RenderpearlResolveOverlayCopier} Sync2 barrier contract.
     */
    public static boolean emitPreSampleBarriers(VkCommandBuffer cmd, RenderTarget mainTarget) {
        if (cmd == null || mainTarget == null
                || mainTarget.getColorTexture() == null
                || mainTarget.getDepthTexture() == null) {
            return false;
        }
        long mainColorImg = RenderpearlHandleUnwrapper.unwrapImage(mainTarget.getColorTexture());
        long mainDepthImg = RenderpearlHandleUnwrapper.unwrapImage(mainTarget.getDepthTexture());
        if (mainColorImg == 0L || mainDepthImg == 0L) {
            return false;
        }
        RenderpearlResolveOverlayCopier.emitVanillaSolidToComputeBarriers(
                cmd, mainColorImg, mainDepthImg,
                RenderpearlResolveBridge.resolveDepthAspectMask(mainTarget.getDepthTexture()));
        return true;
    }

    /**
     * Restores {@code mainTarget} synchronization after compute sampling via
     * {@link RenderpearlResolveOverlayCopier}.
     */
    public static void emitPostSampleBarriers(VkCommandBuffer cmd, RenderTarget mainTarget) {
        if (cmd == null || mainTarget == null
                || mainTarget.getColorTexture() == null
                || mainTarget.getDepthTexture() == null) {
            return;
        }
        long mainColorImg = RenderpearlHandleUnwrapper.unwrapImage(mainTarget.getColorTexture());
        long mainDepthImg = RenderpearlHandleUnwrapper.unwrapImage(mainTarget.getDepthTexture());
        if (mainColorImg == 0L || mainDepthImg == 0L) {
            return;
        }
        RenderpearlResolveOverlayCopier.emitComputeToMainTargetBarriers(
                cmd, mainColorImg, mainDepthImg,
                RenderpearlResolveBridge.resolveDepthAspectMask(mainTarget.getDepthTexture()));
    }
}
