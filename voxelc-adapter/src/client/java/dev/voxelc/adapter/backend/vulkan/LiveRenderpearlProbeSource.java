package dev.voxelc.adapter.backend.vulkan;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import dev.voxelc.adapter.mixin.FrontendGpuDeviceAccessor;
import dev.voxelc.adapter.mixin.VulkanCommandEncoderAccessor;
import dev.voxelc.adapter.mixin.VulkanDeviceAccessor;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;

/**
 * Live Renderpearl-backed {@link RenderpearlVulkanBackendPort.BackendProbeSource} implementation
 * that unwraps active Vulkan handles from {@link RenderSystem#tryGetDevice()}.
 */
final class LiveRenderpearlProbeSource implements RenderpearlVulkanBackendPort.BackendProbeSource {

    @Override
    public boolean isVulkanBackendActive() {
        return unwrapVulkanDevice() != null;
    }

    @Override
    public VkPhysicalDevice vkPhysicalDevice() {
        VkDevice device = unwrapVkDevice();
        return device != null ? device.getPhysicalDevice() : null;
    }

    @Override
    public VkDevice vkDevice() {
        return unwrapVkDevice();
    }

    @Override
    public VkCommandBuffer currentVkCommandBuffer() {
        return unwrapCommandBuffer();
    }

    @Override
    public long physicalDeviceHandle() {
        VkPhysicalDevice phys = vkPhysicalDevice();
        return phys != null ? phys.address() : 0L;
    }

    @Override
    public long deviceHandle() {
        VkDevice device = unwrapVkDevice();
        return device != null ? device.address() : 0L;
    }

    @Override
    public long currentCommandBufferHandle() {
        VkCommandBuffer cmd = currentVkCommandBuffer();
        return cmd != null ? cmd.address() : 0L;
    }

    @Override
    public Optional<FeatureSet> enabledFeatureSet() {
        VulkanDevice vd = unwrapVulkanDevice();
        if (vd == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(((VulkanDeviceAccessor) (Object) vd).voxelc$getEnabledFeatures());
    }

    @Override
    public Set<String> enabledFeatures() {
        FeatureSet fs = enabledFeatureSet().orElse(null);
        if (fs == null) {
            return Set.of();
        }
        Set<String> names = new LinkedHashSet<>(fs.extensions());
        for (VulkanFeature f : fs.features()) {
            if (f != null && f.name() != null) {
                names.add(f.name());
            }
        }
        return Set.copyOf(names);
    }

    @Override
    public Optional<VulkanPhysicalDeviceInfo> probeVulkanPhysicalDevice(
            boolean shaderInt64,
            boolean shaderBufferInt64Atomics,
            boolean shaderSharedInt64Atomics,
            boolean bindlessTextures,
            boolean subgroupSizeControl
    ) {
        VkDevice device = unwrapVkDevice();
        if (device == null || device.getPhysicalDevice() == null) {
            return Optional.empty();
        }
        return Optional.of(VulkanPhysicalDeviceProber.probe(
                device.getPhysicalDevice(),
                shaderInt64,
                shaderBufferInt64Atomics,
                shaderSharedInt64Atomics,
                bindlessTextures,
                subgroupSizeControl
        ));
    }

    static VulkanDevice unwrapVulkanDevice() {
        GpuDevice frontend = RenderSystem.tryGetDevice();
        if (frontend instanceof FrontendGpuDeviceAccessor accessor) {
            GpuDeviceBackend backend = accessor.voxelc$getBackend();
            if (backend instanceof VulkanDevice vd) {
                return vd;
            }
        }
        return null;
    }

    static VkDevice unwrapVkDevice() {
        VulkanDevice vd = unwrapVulkanDevice();
        if (vd == null) {
            return null;
        }
        return ((VulkanDeviceAccessor) (Object) vd).voxelc$getVkDevice();
    }

    static VkCommandBuffer unwrapCommandBuffer() {
        VulkanDevice vd = unwrapVulkanDevice();
        if (vd == null) {
            return null;
        }
        VulkanCommandEncoder encoder = ((VulkanDeviceAccessor) (Object) vd).voxelc$getCommandEncoder();
        return encoder != null
                ? ((VulkanCommandEncoderAccessor) (Object) encoder).voxelc$getCurrentCommandBuffer()
                : null;
    }
}
