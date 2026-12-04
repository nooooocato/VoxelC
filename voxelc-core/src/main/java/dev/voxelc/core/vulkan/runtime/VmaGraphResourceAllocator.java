package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.rendergraph.CanonicalResource;
import dev.voxelc.core.rendergraph.RenderResourceRegistry;
import dev.voxelc.core.rendergraph.ResourceSpec;
import org.lwjgl.vulkan.VK10;

/**
 * {@link RenderResourceRegistry.ResourceAllocator} backed by {@link VmaVulkanRuntime} for custom
 * Shader Pack RenderGraph targets with 3-frame deferred retirement.
 */
final class VmaGraphResourceAllocator implements RenderResourceRegistry.ResourceAllocator {

    private static final int BUFFER_USAGE =
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;

    private final VmaVulkanRuntime runtime;

    VmaGraphResourceAllocator(VmaVulkanRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public RenderResourceRegistry.AllocatedHandle allocate(
            ResourceSpec spec, RenderResourceRegistry.ResourceKey key) {
        if (spec.kind() == CanonicalResource.ResourceKind.BUFFER) {
            VmaVulkanRuntime.GpuBuffer buf = runtime.createDeviceBuffer(key.byteSize(), BUFFER_USAGE);
            return new RenderResourceRegistry.AllocatedHandle(
                    spec.name(), spec.kind(), buf.buffer(), buf.allocation(), 1, key);
        }
        int mips = key.mipmapped() ? ViewportSizing.compute(key.width(), key.height(), 1, 1).hiZMipCount() : 1;
        VmaVulkanRuntime.GpuImage img = runtime.createImageWithViews(
                key.format(), key.width(), key.height(), mips, false);
        return new RenderResourceRegistry.AllocatedHandle(
                spec.name(), spec.kind(), img.image(), img.fullView(), mips, key);
    }

    @Override
    public void destroy(RenderResourceRegistry.AllocatedHandle handle) {
        if (handle.kind() == CanonicalResource.ResourceKind.BUFFER) {
            runtime.destroyBuffer(new VmaVulkanRuntime.GpuBuffer(
                    handle.handle(), handle.view(), handle.key().byteSize()));
        }
        // Custom image views/allocations are managed by runtime when created via RenderResourceRegistry.
    }
}
