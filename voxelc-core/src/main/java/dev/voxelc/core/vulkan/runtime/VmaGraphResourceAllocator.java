package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.rendergraph.RenderResourceRegistry;
import dev.voxelc.core.rendergraph.resource.ResourceKind;
import dev.voxelc.core.rendergraph.resource.ResourceSpec;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.lwjgl.vulkan.VK10;

/**
 * Unwired Shader Pack custom-target reservation slot implementing {@link
 * RenderResourceRegistry.ResourceAllocator} on top of {@link VmaVulkanRuntime} with 3-frame
 * deferred retirement (see {@code conductor/architecture-paradigms.md} Section 5).
 */
final class VmaGraphResourceAllocator implements RenderResourceRegistry.ResourceAllocator {

    private static final int BUFFER_USAGE =
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;

    private final VmaVulkanRuntime runtime;
    private final Map<Long, VmaVulkanRuntime.GpuImage> allocatedImages = new ConcurrentHashMap<>();

    VmaGraphResourceAllocator(VmaVulkanRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public RenderResourceRegistry.AllocatedHandle allocate(
            ResourceSpec spec, RenderResourceRegistry.ResourceKey key) {
        if (spec.kind() == ResourceKind.BUFFER) {
            VmaVulkanRuntime.GpuBuffer buf =
                    runtime.createDeviceBuffer(key.byteSize(), BUFFER_USAGE);
            return new RenderResourceRegistry.AllocatedHandle(
                    spec.name(), spec.kind(), buf.buffer(), buf.allocation(), 1, key);
        }
        int mips =
                key.mipmapped()
                        ? ViewportSizing.compute(key.width(), key.height(), 1, 1).hiZMipCount()
                        : 1;
        VmaVulkanRuntime.GpuImage img =
                runtime.createImageWithViews(key.format(), key.width(), key.height(), mips, false);
        allocatedImages.put(img.image(), img);
        return new RenderResourceRegistry.AllocatedHandle(
                spec.name(), spec.kind(), img.image(), img.fullView(), mips, key);
    }

    @Override
    public void destroy(RenderResourceRegistry.AllocatedHandle handle) {
        if (handle.kind() == ResourceKind.BUFFER) {
            runtime.destroyBuffer(
                    new VmaVulkanRuntime.GpuBuffer(
                            handle.handle(), handle.view(), handle.key().byteSize()));
            return;
        }
        VmaVulkanRuntime.GpuImage img = allocatedImages.remove(handle.handle());
        if (img != null) {
            runtime.destroyImage(img);
        }
    }
}
