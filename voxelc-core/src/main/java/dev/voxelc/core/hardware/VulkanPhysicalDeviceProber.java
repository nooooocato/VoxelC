package dev.voxelc.core.hardware;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.AMDShaderCoreProperties;
import org.lwjgl.vulkan.EXTMemoryBudget;
import org.lwjgl.vulkan.EXTPciBusInfo;
import org.lwjgl.vulkan.EXTSamplerFilterMinmax;
import org.lwjgl.vulkan.EXTShaderImageAtomicInt64;
import org.lwjgl.vulkan.EXTSubgroupSizeControl;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceIDProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryBudgetPropertiesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties2;
import org.lwjgl.vulkan.VkPhysicalDevicePCIBusInfoPropertiesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDeviceShaderCorePropertiesAMD;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupSizeControlProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Probes Vulkan physical device properties, limits, extensions, subgroup capabilities, and memory budgets.
 */
public final class VulkanPhysicalDeviceProber {

    private VulkanPhysicalDeviceProber() {
    }

    /**
     * Returns whether {@link VkPhysicalDeviceSubgroupSizeControlProperties} may be chained into
     * {@code vkGetPhysicalDeviceProperties2} (Spec Section 5.2.5: gated on Vulkan 1.3+ OR
     * {@code VK_EXT_subgroup_size_control}).
     *
     * @param apiVersion packed Vulkan API version
     * @param extensions supported device extension names
     * @return {@code true} if safe to query subgroup size control properties
     */
    public static boolean shouldQuerySubgroupSizeControl(int apiVersion, Set<String> extensions) {
        int major = VK10.VK_API_VERSION_MAJOR(apiVersion);
        int minor = VK10.VK_API_VERSION_MINOR(apiVersion);
        boolean hasVk13 = major > 1 || (major == 1 && minor >= 3);
        if (hasVk13) {
            return true;
        }
        return extensions != null
                && extensions.contains(EXTSubgroupSizeControl.VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME);
    }

    /**
     * Returns whether pinning compute pipelines to subgroup size 32 is supported.
     *
     * @param minSubgroupSize     minimum supported subgroup size
     * @param maxSubgroupSize     maximum supported subgroup size
     * @param subgroupSizeControl whether subgroup size control is enabled
     * @return {@code true} when {@code minSubgroupSize <= 32 <= maxSubgroupSize}
     */
    public static boolean supportsSubgroupSize32(
            int minSubgroupSize,
            int maxSubgroupSize,
            boolean subgroupSizeControl
    ) {
        return subgroupSizeControl && minSubgroupSize > 0 && minSubgroupSize <= 32 && maxSubgroupSize >= 32;
    }

    /**
     * Returns whether {@code samplerFilterMinmax} hardware MIN/MAX sampler reduction is supported
     * via Vulkan 1.2 core features or {@code VK_EXT_sampler_filter_minmax}.
     *
     * @param apiVersion              packed Vulkan API version
     * @param extensions              supported device extension names
     * @param vk12SamplerFilterMinmax {@code VkPhysicalDeviceVulkan12Features.samplerFilterMinmax}
     * @return {@code true} when hardware MIN/MAX reduction sampling is available
     */
    public static boolean supportsSamplerFilterMinmax(
            int apiVersion,
            Set<String> extensions,
            boolean vk12SamplerFilterMinmax
    ) {
        int major = VK10.VK_API_VERSION_MAJOR(apiVersion);
        int minor = VK10.VK_API_VERSION_MINOR(apiVersion);
        boolean hasVk12 = major > 1 || (major == 1 && minor >= 2);
        if (hasVk12 && vk12SamplerFilterMinmax) {
            return true;
        }
        return extensions != null
                && extensions.contains(EXTSamplerFilterMinmax.VK_EXT_SAMPLER_FILTER_MINMAX_EXTENSION_NAME);
    }

    /**
     * Returns whether {@code VK_EXT_shader_image_atomic_int64} is usable for an {@code R64_UINT}
     * storage-image visibility buffer. Mobile TBDR GPUs are excluded (Spec Section 2.8).
     *
     * @param extensions              supported device extension names
     * @param imageInt64AtomicsFeature whether {@code shaderImageInt64Atomics} is enabled
     * @param archTier                classified GPU architecture tier
     * @return {@code true} when {@code R64_UINT} image atomics are supported and beneficial
     */
    public static boolean supportsShaderImageInt64Atomics(
            Set<String> extensions,
            boolean imageInt64AtomicsFeature,
            GpuArchitectureTier archTier
    ) {
        if (archTier == GpuArchitectureTier.TBDR || !imageInt64AtomicsFeature || extensions == null) {
            return false;
        }
        return extensions.contains(EXTShaderImageAtomicInt64.VK_EXT_SHADER_IMAGE_ATOMIC_INT64_EXTENSION_NAME);
    }

    /**
     * Returns whether {@code VK_FORMAT_R32_SFLOAT} supports {@code VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT}
     * under optimal tiling via {@code vkGetPhysicalDeviceFormatProperties}.
     *
     * @param physicalDevice live Vulkan physical device
     * @return {@code true} if {@code R32_SFLOAT} storage images are supported
     */
    public static boolean supportsR32SfloatStorageImage(VkPhysicalDevice physicalDevice) {
        Objects.requireNonNull(physicalDevice, "physicalDevice");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkFormatProperties props = VkFormatProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceFormatProperties(physicalDevice, VK10.VK_FORMAT_R32_SFLOAT, props);
            return hasR32SfloatStorageImageFeature(props.optimalTilingFeatures());
        }
    }

    /**
     * Checks whether optimal tiling format features include {@code VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT}.
     */
    public static boolean hasR32SfloatStorageImageFeature(int optimalTilingFeatures) {
        return (optimalTilingFeatures & VK10.VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0;
    }

    /**
     * Returns whether the physical device exposes a {@code DEVICE_LOCAL | HOST_VISIBLE} (BAR) memory type.
     *
     * @param physicalDevice live Vulkan physical device
     * @return {@code true} if a BAR memory type is present
     */
    public static boolean hasHostVisibleDeviceLocalBar(VkPhysicalDevice physicalDevice) {
        Objects.requireNonNull(physicalDevice, "physicalDevice");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceMemoryProperties mem = VkPhysicalDeviceMemoryProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, mem);
            int required = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT | VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
            for (int i = 0; i < mem.memoryTypeCount(); i++) {
                if ((mem.memoryTypes(i).propertyFlags() & required) == required) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Probes whether {@code samplerFilterMinmax} is supported on a live {@link VkPhysicalDevice}.
     *
     * @param physicalDevice live Vulkan physical device
     * @return {@code true} if {@code samplerFilterMinmax} is supported
     */
    public static boolean probeSamplerFilterMinmax(VkPhysicalDevice physicalDevice) {
        Objects.requireNonNull(physicalDevice, "physicalDevice");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties baseProps = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(physicalDevice, baseProps);
            int apiVersion = baseProps.apiVersion();
            Set<String> extensions = queryExtensions(physicalDevice, stack);
            return querySamplerFilterMinmax(physicalDevice, apiVersion, extensions, stack);
        }
    }

    /**
     * Probes the hardware/driver identity token used to key on-disk {@code VkPipelineCache} blobs.
     *
     * @param physicalDevice live Vulkan physical device
     * @return identity string encoding vendor, device, driver version, and {@code pipelineCacheUUID}
     */
    public static String probePipelineCacheIdentity(VkPhysicalDevice physicalDevice) {
        Objects.requireNonNull(physicalDevice, "physicalDevice");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties baseProps = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(physicalDevice, baseProps);
            ByteBuffer uuidBuf = baseProps.pipelineCacheUUID();
            StringBuilder hex = new StringBuilder(uuidBuf.remaining() * 2);
            for (int i = uuidBuf.position(); i < uuidBuf.limit(); i++) {
                int v = uuidBuf.get(i) & 0xFF;
                hex.append(Character.forDigit(v >>> 4, 16));
                hex.append(Character.forDigit(v & 0x0F, 16));
            }
            return dev.voxelc.compiler.cache.ShaderCacheKey.gpuIdentity(
                    baseProps.vendorID(),
                    baseProps.deviceID(),
                    baseProps.driverVersion(),
                    hex.toString());
        }
    }

    /**
     * Formats a packed Vulkan API version as {@code major.minor.patch}.
     *
     * @param apiVersion packed Vulkan API version
     * @return formatted version string
     */
    public static String formatApiVersion(int apiVersion) {
        return VK10.VK_API_VERSION_MAJOR(apiVersion)
                + "." + VK10.VK_API_VERSION_MINOR(apiVersion)
                + "." + VK10.VK_API_VERSION_PATCH(apiVersion);
    }

    /**
     * Probes a live {@link VkPhysicalDevice} for hardware properties and limits.
     *
     * @param physicalDevice           live Vulkan physical device
     * @param shaderInt64              enabled {@code shaderInt64} flag
     * @param shaderBufferInt64Atomics enabled {@code shaderBufferInt64Atomics} flag
     * @param shaderSharedInt64Atomics enabled {@code shaderSharedInt64Atomics} flag
     * @param bindlessTextures         enabled bindless texture flag
     * @param subgroupSizeControl      enabled subgroup size control flag
     * @return immutable probed device info
     */
    public static VulkanPhysicalDeviceInfo probe(
            VkPhysicalDevice physicalDevice,
            boolean shaderInt64,
            boolean shaderBufferInt64Atomics,
            boolean shaderSharedInt64Atomics,
            boolean bindlessTextures,
            boolean subgroupSizeControl
    ) {
        Objects.requireNonNull(physicalDevice, "physicalDevice");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties baseProps = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(physicalDevice, baseProps);

            String deviceName = baseProps.deviceNameString();
            int vendorId = baseProps.vendorID();
            int deviceId = baseProps.deviceID();
            int deviceType = baseProps.deviceType();
            int apiVersion = baseProps.apiVersion();
            int sharedMem = baseProps.limits().maxComputeSharedMemorySize();
            int maxWorkGroupInvocations = baseProps.limits().maxComputeWorkGroupInvocations();

            Set<String> extensions = queryExtensions(physicalDevice, stack);
            boolean hasVk11 = VK10.VK_API_VERSION_MAJOR(apiVersion) > 1
                    || (VK10.VK_API_VERSION_MAJOR(apiVersion) == 1
                            && VK10.VK_API_VERSION_MINOR(apiVersion) >= 1);

            int subgroupSize = 32;
            int minSubgroupSize = 0;
            int maxSubgroupSize = 0;
            int amdComputeUnits = 0;
            byte[] uuid = null;
            byte[] luid = null;
            PciBusInfo pciBusInfo = null;

            if (hasVk11) {
                VkPhysicalDeviceProperties2 props2 = VkPhysicalDeviceProperties2.calloc(stack)
                        .sType$Default();
                VkPhysicalDeviceIDProperties idProps = VkPhysicalDeviceIDProperties.calloc(stack)
                        .sType$Default();
                VkPhysicalDeviceSubgroupProperties subgroupProps = VkPhysicalDeviceSubgroupProperties.calloc(stack)
                        .sType$Default();

                props2.pNext(idProps.address());
                idProps.pNext(subgroupProps.address());
                long tailAddr = subgroupProps.address();

                VkPhysicalDevicePCIBusInfoPropertiesEXT pciProps = null;
                if (extensions.contains(EXTPciBusInfo.VK_EXT_PCI_BUS_INFO_EXTENSION_NAME)) {
                    pciProps = VkPhysicalDevicePCIBusInfoPropertiesEXT.calloc(stack).sType$Default();
                    subgroupProps.pNext(pciProps.address());
                    tailAddr = pciProps.address();
                }

                VkPhysicalDeviceSubgroupSizeControlProperties sscProps = null;
                if (shouldQuerySubgroupSizeControl(apiVersion, extensions)) {
                    sscProps = VkPhysicalDeviceSubgroupSizeControlProperties.calloc(stack).sType$Default();
                    if (pciProps != null) {
                        pciProps.pNext(sscProps.address());
                    } else {
                        subgroupProps.pNext(sscProps.address());
                    }
                    tailAddr = sscProps.address();
                }

                VkPhysicalDeviceShaderCorePropertiesAMD amdProps = null;
                if (extensions.contains(AMDShaderCoreProperties.VK_AMD_SHADER_CORE_PROPERTIES_EXTENSION_NAME)) {
                    amdProps = VkPhysicalDeviceShaderCorePropertiesAMD.calloc(stack).sType$Default();
                    if (sscProps != null) {
                        sscProps.pNext(amdProps.address());
                    } else if (pciProps != null) {
                        pciProps.pNext(amdProps.address());
                    } else {
                        subgroupProps.pNext(amdProps.address());
                    }
                }
                if (tailAddr == 0L) {
                    throw new IllegalStateException("Unexpected null pNext chain");
                }

                VK11.vkGetPhysicalDeviceProperties2(physicalDevice, props2);
                subgroupSize = subgroupProps.subgroupSize();
                uuid = copyBytes(idProps.deviceUUID());
                if (idProps.deviceLUIDValid()) {
                    luid = copyBytes(idProps.deviceLUID());
                }
                if (pciProps != null) {
                    pciBusInfo = new PciBusInfo(
                            pciProps.pciDomain(),
                            pciProps.pciBus(),
                            pciProps.pciDevice(),
                            pciProps.pciFunction()
                    );
                }
                if (sscProps != null) {
                    minSubgroupSize = sscProps.minSubgroupSize();
                    maxSubgroupSize = sscProps.maxSubgroupSize();
                }
                if (amdProps != null) {
                    amdComputeUnits = amdProps.shaderEngineCount()
                            * amdProps.shaderArraysPerEngineCount()
                            * amdProps.computeUnitsPerShaderArray();
                }
            }

            long dedicatedVram = queryDedicatedVramBytes(physicalDevice, hasVk11, extensions, stack);
            boolean[] vk12Flags = queryVk12Flags(physicalDevice, apiVersion, extensions, stack);
            boolean samplerFilterMinmax = vk12Flags[0];
            boolean shaderFloat16 = vk12Flags[1];
            boolean texBC = vk12Flags[2];
            boolean texAstc = vk12Flags[3];
            boolean texEtc2 = vk12Flags[4];
            boolean r32SfloatStorageImage = supportsR32SfloatStorageImage(physicalDevice);
            return new VulkanPhysicalDeviceInfo(
                    deviceName,
                    vendorId,
                    deviceId,
                    deviceType,
                    apiVersion,
                    sharedMem,
                    maxWorkGroupInvocations,
                    subgroupSize,
                    minSubgroupSize,
                    maxSubgroupSize,
                    amdComputeUnits,
                    dedicatedVram,
                    uuid,
                    luid,
                    pciBusInfo,
                    extensions,
                    shaderInt64,
                    shaderBufferInt64Atomics,
                    shaderSharedInt64Atomics,
                    bindlessTextures,
                    subgroupSizeControl,
                    samplerFilterMinmax,
                    shaderFloat16,
                    r32SfloatStorageImage,
                    texBC,
                    texAstc,
                    texEtc2
            );
        }
    }

    private static boolean querySamplerFilterMinmax(
            VkPhysicalDevice physicalDevice,
            int apiVersion,
            Set<String> extensions,
            MemoryStack stack
    ) {
        return queryVk12Flags(physicalDevice, apiVersion, extensions, stack)[0];
    }

    private static boolean[] queryVk12Flags(
            VkPhysicalDevice physicalDevice,
            int apiVersion,
            Set<String> extensions,
            MemoryStack stack
    ) {
        int major = VK10.VK_API_VERSION_MAJOR(apiVersion);
        int minor = VK10.VK_API_VERSION_MINOR(apiVersion);
        boolean hasVk12 = major > 1 || (major == 1 && minor >= 2);
        boolean vk12Minmax = false;
        boolean shaderFloat16 = false;
        boolean texBC = false;
        boolean texAstc = false;
        boolean texEtc2 = false;
        if (hasVk12) {
            VkPhysicalDeviceVulkan12Features vk12Features = VkPhysicalDeviceVulkan12Features.calloc(stack)
                    .sType$Default();
            VkPhysicalDeviceFeatures2 features2 = VkPhysicalDeviceFeatures2.calloc(stack)
                    .sType$Default()
                    .pNext(vk12Features.address());
            VK11.vkGetPhysicalDeviceFeatures2(physicalDevice, features2);
            vk12Minmax = vk12Features.samplerFilterMinmax();
            shaderFloat16 = vk12Features.shaderFloat16();
            texBC = features2.features().textureCompressionBC();
            texAstc = features2.features().textureCompressionASTC_LDR();
            texEtc2 = features2.features().textureCompressionETC2();
        }
        return new boolean[] {
                supportsSamplerFilterMinmax(apiVersion, extensions, vk12Minmax),
                shaderFloat16,
                texBC,
                texAstc,
                texEtc2
        };
    }

    private static Set<String> queryExtensions(VkPhysicalDevice physicalDevice, MemoryStack stack) {
        IntBuffer countBuf = stack.ints(0);
        VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (String) null, countBuf, null);
        int count = countBuf.get(0);
        if (count <= 0) {
            return Set.of();
        }
        VkExtensionProperties.Buffer extBuf = VkExtensionProperties.calloc(count, stack);
        VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (String) null, countBuf, extBuf);
        Set<String> names = new HashSet<>(count);
        for (int i = 0; i < count; i++) {
            names.add(extBuf.get(i).extensionNameString());
        }
        return Set.copyOf(names);
    }

    private static long queryDedicatedVramBytes(
            VkPhysicalDevice physicalDevice,
            boolean hasVk11,
            Set<String> extensions,
            MemoryStack stack
    ) {
        if (hasVk11 && extensions.contains(EXTMemoryBudget.VK_EXT_MEMORY_BUDGET_EXTENSION_NAME)) {
            VkPhysicalDeviceMemoryBudgetPropertiesEXT budget =
                    VkPhysicalDeviceMemoryBudgetPropertiesEXT.calloc(stack).sType$Default();
            VkPhysicalDeviceMemoryProperties2 mem2 = VkPhysicalDeviceMemoryProperties2.calloc(stack)
                    .sType$Default()
                    .pNext(budget);
            VK11.vkGetPhysicalDeviceMemoryProperties2(physicalDevice, mem2);
            VkPhysicalDeviceMemoryProperties mem = mem2.memoryProperties();
            long total = 0L;
            for (int i = 0; i < mem.memoryHeapCount(); i++) {
                if ((mem.memoryHeaps(i).flags() & VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                    long heapBudget = budget.heapBudget(i);
                    total += heapBudget > 0L ? heapBudget : mem.memoryHeaps(i).size();
                }
            }
            return total;
        }
        VkPhysicalDeviceMemoryProperties mem = VkPhysicalDeviceMemoryProperties.calloc(stack);
        VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, mem);
        long total = 0L;
        for (int i = 0; i < mem.memoryHeapCount(); i++) {
            if ((mem.memoryHeaps(i).flags() & VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                total += mem.memoryHeaps(i).size();
            }
        }
        return total;
    }

    private static byte[] copyBytes(ByteBuffer src) {
        byte[] out = new byte[src.remaining()];
        for (int i = 0; i < out.length; i++) {
            out[i] = src.get(src.position() + i);
        }
        return out;
    }
}
