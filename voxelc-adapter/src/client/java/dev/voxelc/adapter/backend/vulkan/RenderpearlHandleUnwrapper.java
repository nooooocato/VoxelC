package dev.voxelc.adapter.backend.vulkan;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.voxelc.api.host.HostGraphicsPort;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;

/**
 * Confines Renderpearl Vulkan texture/sampler handle unwrapping strictly inside {@code
 * dev.voxelc.adapter.backend.vulkan}.
 */
public final class RenderpearlHandleUnwrapper {

    private RenderpearlHandleUnwrapper() {}

    /** Unwraps a {@link GpuTexture} to its native {@code VkImage} handle, or {@code 0L}. */
    public static long unwrapImage(GpuTexture texture) {
        return texture instanceof VulkanGpuTexture vk ? vk.vkImage() : 0L;
    }

    /** Unwraps a {@link GpuTextureView} to its native {@code VkImageView} handle, or {@code 0L}. */
    public static long unwrapView(GpuTextureView view) {
        return view instanceof VulkanGpuTextureView vk ? vk.vkImageView() : 0L;
    }

    /** Unwraps a {@link GpuSampler} to its native {@code VkSampler} handle, or {@code 0L}. */
    public static long unwrapSampler(GpuSampler sampler) {
        return sampler instanceof VulkanGpuSampler vk ? vk.vkSampler() : 0L;
    }

    /**
     * Unwraps a {@code (GpuTextureView, GpuSampler)} pair into a {@link
     * HostGraphicsPort.SamplerImageHandles}.
     */
    public static HostGraphicsPort.SamplerImageHandles unwrapHandles(
            GpuTextureView view, GpuSampler sampler) {
        long viewHandle = unwrapView(view);
        long samplerHandle = unwrapSampler(sampler);
        return (viewHandle != 0L && samplerHandle != 0L)
                ? new HostGraphicsPort.SamplerImageHandles(viewHandle, samplerHandle)
                : HostGraphicsPort.SamplerImageHandles.INVALID;
    }

    /** Unwraps Minecraft's active block atlas {@code (VkImageView, VkSampler)} handles. */
    public static HostGraphicsPort.SamplerImageHandles unwrapBlockAtlas() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getTextureManager() == null) {
            return HostGraphicsPort.SamplerImageHandles.INVALID;
        }
        AbstractTexture atlas = mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
        if (atlas == null) {
            return HostGraphicsPort.SamplerImageHandles.INVALID;
        }
        GpuSampler mipSampler =
                RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST, true);
        HostGraphicsPort.SamplerImageHandles handles =
                unwrapHandles(atlas.getTextureView(), mipSampler);
        if (!handles.isValid()) {
            handles = unwrapHandles(atlas.getTextureView(), atlas.getSampler());
        }
        return handles;
    }

    /** Unwraps Minecraft's active level lightmap {@code (VkImageView, VkSampler)} handles. */
    public static HostGraphicsPort.SamplerImageHandles unwrapLightmap() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null) {
            return HostGraphicsPort.SamplerImageHandles.INVALID;
        }
        GpuTextureView view = mc.gameRenderer.levelLightmap();
        GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        return unwrapHandles(view, sampler);
    }
}
