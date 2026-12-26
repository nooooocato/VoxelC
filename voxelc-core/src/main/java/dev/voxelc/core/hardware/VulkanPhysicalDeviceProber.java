package dev.voxelc.core.hardware;

import dev.voxelc.compiler.cache.ShaderCacheKey;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.AMDShaderCoreProperties;
import org.lwjgl.vulkan.ARMShaderCoreBuiltins;
import org.lwjgl.vulkan.EXTMemoryBudget;
import org.lwjgl.vulkan.EXTPciBusInfo;
import org.lwjgl.vulkan.EXTSamplerFilterMinmax;
import org.lwjgl.vulkan.EXTSubgroupSizeControl;
import org.lwjgl.vulkan.KHRShaderIntegerDotProduct;
import org.lwjgl.vulkan.NVShaderSmBuiltins;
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
import org.lwjgl.vulkan.VkPhysicalDeviceShaderCoreBuiltinsPropertiesARM;
import org.lwjgl.vulkan.VkPhysicalDeviceShaderCorePropertiesAMD;
import org.lwjgl.vulkan.VkPhysicalDeviceShaderIntegerDotProductFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceShaderIntegerDotProductProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceShaderSMBuiltinsPropertiesNV;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupSizeControlProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;

/**
 * Probes Vulkan physical device properties, limits, extensions, subgroup capabilities, native SM/CU
 * counts, hardware DP4A support, and memory budgets using pure Vulkan {@code pNext} chains (zero
 * OpenCL dependency).
 */
public final class VulkanPhysicalDeviceProber {

    private VulkanPhysicalDeviceProber() {}

    /**
     * Returns whether {@link VkPhysicalDeviceSubgroupSizeControlProperties} may be chained into
     * {@code vkGetPhysicalDeviceProperties2} (Vulkan 1.3+ OR {@code VK_EXT_subgroup_size_control}).
     *
     * @param apiVersion packed Vulkan API version
     * @param extensions supported device extension names
     * @return {@code true} if safe to query subgroup size control properties
     */
    public static boolean shouldQuerySubgroupSizeControl(int apiVersion, Set<String> extensions) {
        if (isAtLeastApiVersion(apiVersion, 1, 3)) {
            return true;
        }
        return extensions != null
                && extensions.contains(
                        EXTSubgroupSizeControl.VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME);
    }

    /**
     * Returns whether {@link VkPhysicalDeviceShaderSMBuiltinsPropertiesNV} may be chained into
     * {@code vkGetPhysicalDeviceProperties2} ({@code VK_NV_shader_sm_builtins}).
     *
     * @param extensions supported device extension names
     * @return {@code true} if {@code VK_NV_shader_sm_builtins} is advertised
     */
    public static boolean shouldQueryNvShaderSmBuiltins(Set<String> extensions) {
        return extensions != null
                && extensions.contains(NVShaderSmBuiltins.VK_NV_SHADER_SM_BUILTINS_EXTENSION_NAME);
    }

    /**
     * Returns whether {@link VkPhysicalDeviceShaderCoreBuiltinsPropertiesARM} may be chained into
     * {@code vkGetPhysicalDeviceProperties2} ({@code VK_ARM_shader_core_builtins}).
     *
     * @param extensions supported device extension names
     * @return {@code true} if {@code VK_ARM_shader_core_builtins} is advertised
     */
    public static boolean shouldQueryArmShaderCoreBuiltins(Set<String> extensions) {
        return extensions != null
                && extensions.contains(
                        ARMShaderCoreBuiltins.VK_ARM_SHADER_CORE_BUILTINS_EXTENSION_NAME);
    }

    /**
     * Returns whether {@link VkPhysicalDeviceShaderIntegerDotProductProperties} / Features may be
     * chained into {@code vkGetPhysicalDeviceProperties2} / {@code Features2} (Vulkan 1.3+ OR
     * {@code VK_KHR_shader_integer_dot_product}).
     *
     * @param apiVersion packed Vulkan API version
     * @param extensions supported device extension names
     * @return {@code true} if safe to query integer dot-product features/properties
     */
    public static boolean shouldQueryIntegerDotProduct(int apiVersion, Set<String> extensions) {
        if (isAtLeastApiVersion(apiVersion, 1, 3)) {
            return true;
        }
        return extensions != null
                && extensions.contains(
                        KHRShaderIntegerDotProduct
                                .VK_KHR_SHADER_INTEGER_DOT_PRODUCT_EXTENSION_NAME);
    }

    /**
     * Unifies vendor-specific Vulkan SM / CU / shader-core counts into a single compute-unit count.
     *
     * @param nvSmCount NVIDIA SM count from {@code VK_NV_shader_sm_builtins} ({@code 0} if absent)
     * @param amdComputeUnits AMD compute-unit count from {@code VK_AMD_shader_core_properties}
     *     ({@code 0} if absent)
     * @param armCoreCount ARM shader-core count from {@code VK_ARM_shader_core_builtins} ({@code 0}
     *     if absent)
     * @return unified compute-unit count ({@code >= 0})
     */
    public static int resolveComputeUnits(int nvSmCount, int amdComputeUnits, int armCoreCount) {
        if (nvSmCount > 0) {
            return nvSmCount;
        }
        if (amdComputeUnits > 0) {
            return amdComputeUnits;
        }
        return Math.max(0, armCoreCount);
    }

    /**
     * Returns {@code true} only when {@code shaderIntegerDotProduct} is supported AND all three
     * 4x8-bit packed dot-product forms (signed, unsigned, mixed-signedness) are hardware
     * accelerated (preventing compiler-emulated pseudo-acceleration).
     *
     * @param featureEnabled whether {@code shaderIntegerDotProduct} feature is supported
     * @param signedAccel whether signed 4x8-bit packed dot product is hardware accelerated
     * @param unsignedAccel whether unsigned 4x8-bit packed dot product is hardware accelerated
     * @param mixedAccel whether mixed-signedness 4x8-bit packed dot product is hardware accelerated
     * @return {@code true} if hardware DP4A acceleration is verified across all three signedness
     *     modes
     */
    public static boolean resolveHasPackedDp4a(
            boolean featureEnabled,
            boolean signedAccel,
            boolean unsignedAccel,
            boolean mixedAccel) {
        return featureEnabled && signedAccel && unsignedAccel && mixedAccel;
    }

    /**
     * Returns whether pinning compute pipelines to subgroup size 32 is supported.
     *
     * @param minSubgroupSize minimum supported subgroup size
     * @param maxSubgroupSize maximum supported subgroup size
     * @param subgroupSizeControl whether subgroup size control is enabled
     * @return {@code true} when {@code minSubgroupSize <= 32 <= maxSubgroupSize}
     */
    public static boolean supportsSubgroupSize32(
            int minSubgroupSize, int maxSubgroupSize, boolean subgroupSizeControl) {
        return subgroupSizeControl
                && minSubgroupSize > 0
                && minSubgroupSize <= 32
                && maxSubgroupSize >= 32;
    }

    /**
     * Returns whether {@code samplerFilterMinmax} hardware MIN/MAX sampler reduction is supported
     * via Vulkan 1.2 core features or {@code VK_EXT_sampler_filter_minmax}.
     *
     * @param apiVersion packed Vulkan API version
     * @param extensions supported device extension names
     * @param vk12SamplerFilterMinmax {@code VkPhysicalDeviceVulkan12Features.samplerFilterMinmax}
     * @return {@code true} when hardware MIN/MAX reduction sampling is available
     */
    public static boolean supportsSamplerFilterMinmax(
            int apiVersion, Set<String> extensions, boolean vk12SamplerFilterMinmax) {
        if (isAtLeastApiVersion(apiVersion, 1, 2) && vk12SamplerFilterMinmax) {
            return true;
        }
        return extensions != null
                && extensions.contains(
                        EXTSamplerFilterMinmax.VK_EXT_SAMPLER_FILTER_MINMAX_EXTENSION_NAME);
    }

    /**
     * Returns whether {@code VK_FORMAT_R32_SFLOAT} supports {@code
     * VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT} under optimal tiling via {@code
     * vkGetPhysicalDeviceFormatProperties}.
     *
     * @param physicalDevice live Vulkan physical device
     * @return {@code true} if {@code R32_SFLOAT} storage images are supported
     */
    public static boolean supportsR32SfloatStorageImage(VkPhysicalDevice physicalDevice) {
        Objects.requireNonNull(physicalDevice, "physicalDevice");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkFormatProperties props = VkFormatProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceFormatProperties(
                    physicalDevice, VK10.VK_FORMAT_R32_SFLOAT, props);
            return hasR32SfloatStorageImageFeature(props.optimalTilingFeatures());
        }
    }

    /**
     * Checks whether optimal tiling format features include {@code
     * VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT}.
     *
     * @param optimalTilingFeatures bitmask from {@code VkFormatProperties.optimalTilingFeatures()}
     * @return {@code true} if storage-image bit is present
     */
    public static boolean hasR32SfloatStorageImageFeature(int optimalTilingFeatures) {
        return (optimalTilingFeatures & VK10.VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0;
    }

    /**
     * Returns whether the physical device exposes a {@code DEVICE_LOCAL | HOST_VISIBLE} (BAR)
     * memory type.
     *
     * @param physicalDevice live Vulkan physical device
     * @return {@code true} if a BAR memory type is present
     */
    public static boolean hasHostVisibleDeviceLocalBar(VkPhysicalDevice physicalDevice) {
        Objects.requireNonNull(physicalDevice, "physicalDevice");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceMemoryProperties mem = VkPhysicalDeviceMemoryProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, mem);
            int required =
                    VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT
                            | VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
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
            return queryDeviceFeatureFlags(physicalDevice, apiVersion, extensions, stack)
                    .samplerFilterMinmax;
        }
    }

    /**
     * Probes the hardware/driver identity token used to key on-disk {@code VkPipelineCache} blobs.
     *
     * @param physicalDevice live Vulkan physical device
     * @return identity string encoding vendor, device, driver version, and {@code
     *     pipelineCacheUUID}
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
            return ShaderCacheKey.gpuIdentity(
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
                + "."
                + VK10.VK_API_VERSION_MINOR(apiVersion)
                + "."
                + VK10.VK_API_VERSION_PATCH(apiVersion);
    }

    /**
     * Probes a live {@link VkPhysicalDevice} for hardware properties, native SM/CU counts, DP4A
     * acceleration, and limits.
     *
     * @param physicalDevice live Vulkan physical device
     * @param shaderInt64 enabled {@code shaderInt64} flag
     * @param shaderBufferInt64Atomics enabled {@code shaderBufferInt64Atomics} flag
     * @param shaderSharedInt64Atomics enabled {@code shaderSharedInt64Atomics} flag
     * @param bindlessTextures enabled bindless texture flag
     * @param subgroupSizeControl enabled subgroup size control flag
     * @return immutable probed device info
     */
    public static VulkanPhysicalDeviceInfo probe(
            VkPhysicalDevice physicalDevice,
            boolean shaderInt64,
            boolean shaderBufferInt64Atomics,
            boolean shaderSharedInt64Atomics,
            boolean bindlessTextures,
            boolean subgroupSizeControl) {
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
            float maxSamplerAnisotropy = baseProps.limits().maxSamplerAnisotropy();

            Set<String> extensions = queryExtensions(physicalDevice, stack);
            boolean hasVk11 = isAtLeastApiVersion(apiVersion, 1, 1);

            int subgroupSize = 32;
            int minSubgroupSize = 0;
            int maxSubgroupSize = 0;
            int nvSmCount = 0;
            int amdComputeUnits = 0;
            int armCoreCount = 0;
            int shaderWarpsPerSM = 0;
            boolean dp4aSignedAccel = false;
            boolean dp4aUnsignedAccel = false;
            boolean dp4aMixedAccel = false;
            byte[] uuid = null;
            byte[] luid = null;
            PciBusInfo pciBusInfo = null;

            if (hasVk11) {
                VkPhysicalDeviceProperties2 props2 =
                        VkPhysicalDeviceProperties2.calloc(stack).sType$Default();
                VkPhysicalDeviceIDProperties idProps =
                        VkPhysicalDeviceIDProperties.calloc(stack).sType$Default();
                VkPhysicalDeviceSubgroupProperties subgroupProps =
                        VkPhysicalDeviceSubgroupProperties.calloc(stack).sType$Default();

                // Build pNext chain in reverse prepending onto props2 so optional extensions
                // compose cleanly.
                long head = 0L;

                VkPhysicalDeviceShaderIntegerDotProductProperties dotProps = null;
                if (shouldQueryIntegerDotProduct(apiVersion, extensions)) {
                    dotProps =
                            VkPhysicalDeviceShaderIntegerDotProductProperties.calloc(stack)
                                    .sType$Default()
                                    .pNext(head);
                    head = dotProps.address();
                }

                VkPhysicalDeviceShaderCoreBuiltinsPropertiesARM armProps = null;
                if (shouldQueryArmShaderCoreBuiltins(extensions)) {
                    armProps =
                            VkPhysicalDeviceShaderCoreBuiltinsPropertiesARM.calloc(stack)
                                    .sType$Default()
                                    .pNext(head);
                    head = armProps.address();
                }

                VkPhysicalDeviceShaderSMBuiltinsPropertiesNV nvProps = null;
                if (shouldQueryNvShaderSmBuiltins(extensions)) {
                    nvProps =
                            VkPhysicalDeviceShaderSMBuiltinsPropertiesNV.calloc(stack)
                                    .sType$Default()
                                    .pNext(head);
                    head = nvProps.address();
                }

                VkPhysicalDeviceShaderCorePropertiesAMD amdProps = null;
                if (extensions.contains(
                        AMDShaderCoreProperties.VK_AMD_SHADER_CORE_PROPERTIES_EXTENSION_NAME)) {
                    amdProps =
                            VkPhysicalDeviceShaderCorePropertiesAMD.calloc(stack)
                                    .sType$Default()
                                    .pNext(head);
                    head = amdProps.address();
                }

                VkPhysicalDeviceSubgroupSizeControlProperties sscProps = null;
                if (shouldQuerySubgroupSizeControl(apiVersion, extensions)) {
                    sscProps =
                            VkPhysicalDeviceSubgroupSizeControlProperties.calloc(stack)
                                    .sType$Default()
                                    .pNext(head);
                    head = sscProps.address();
                }

                VkPhysicalDevicePCIBusInfoPropertiesEXT pciProps = null;
                if (extensions.contains(EXTPciBusInfo.VK_EXT_PCI_BUS_INFO_EXTENSION_NAME)) {
                    pciProps =
                            VkPhysicalDevicePCIBusInfoPropertiesEXT.calloc(stack)
                                    .sType$Default()
                                    .pNext(head);
                    head = pciProps.address();
                }

                subgroupProps.pNext(head);
                idProps.pNext(subgroupProps.address());
                props2.pNext(idProps.address());

                VK11.vkGetPhysicalDeviceProperties2(physicalDevice, props2);
                subgroupSize = subgroupProps.subgroupSize();
                uuid = copyBytes(idProps.deviceUUID());
                if (idProps.deviceLUIDValid()) {
                    luid = copyBytes(idProps.deviceLUID());
                }
                if (pciProps != null) {
                    pciBusInfo =
                            new PciBusInfo(
                                    pciProps.pciDomain(),
                                    pciProps.pciBus(),
                                    pciProps.pciDevice(),
                                    pciProps.pciFunction());
                }
                if (sscProps != null) {
                    minSubgroupSize = sscProps.minSubgroupSize();
                    maxSubgroupSize = sscProps.maxSubgroupSize();
                }
                if (amdProps != null) {
                    amdComputeUnits =
                            amdProps.shaderEngineCount()
                                    * amdProps.shaderArraysPerEngineCount()
                                    * amdProps.computeUnitsPerShaderArray();
                }
                if (nvProps != null) {
                    nvSmCount = nvProps.shaderSMCount();
                    shaderWarpsPerSM = nvProps.shaderWarpsPerSM();
                }
                if (armProps != null) {
                    armCoreCount = armProps.shaderCoreCount();
                    if (shaderWarpsPerSM == 0) {
                        shaderWarpsPerSM = armProps.shaderWarpsPerCore();
                    }
                }
                if (dotProps != null) {
                    dp4aSignedAccel = dotProps.integerDotProduct4x8BitPackedSignedAccelerated();
                    dp4aUnsignedAccel = dotProps.integerDotProduct4x8BitPackedUnsignedAccelerated();
                    dp4aMixedAccel =
                            dotProps.integerDotProduct4x8BitPackedMixedSignednessAccelerated();
                }
            }

            long dedicatedVram =
                    queryDedicatedVramBytes(physicalDevice, hasVk11, extensions, stack);
            ProbedFeatureFlags flags =
                    queryDeviceFeatureFlags(physicalDevice, apiVersion, extensions, stack);
            boolean hasPackedDp4a =
                    resolveHasPackedDp4a(
                            flags.shaderIntegerDotProduct,
                            dp4aSignedAccel,
                            dp4aUnsignedAccel,
                            dp4aMixedAccel);
            int computeUnits = resolveComputeUnits(nvSmCount, amdComputeUnits, armCoreCount);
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
                    computeUnits,
                    shaderWarpsPerSM,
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
                    flags.samplerFilterMinmax,
                    flags.shaderFloat16,
                    hasPackedDp4a,
                    r32SfloatStorageImage,
                    flags.textureCompressionBC,
                    flags.textureCompressionASTC_LDR,
                    flags.textureCompressionETC2,
                    maxSamplerAnisotropy);
        }
    }

    private record ProbedFeatureFlags(
            boolean samplerFilterMinmax,
            boolean shaderFloat16,
            boolean shaderIntegerDotProduct,
            boolean textureCompressionBC,
            boolean textureCompressionASTC_LDR,
            boolean textureCompressionETC2) {}

    private static ProbedFeatureFlags queryDeviceFeatureFlags(
            VkPhysicalDevice physicalDevice,
            int apiVersion,
            Set<String> extensions,
            MemoryStack stack) {
        boolean hasVk12 = isAtLeastApiVersion(apiVersion, 1, 2);
        boolean vk12Minmax = false;
        boolean shaderFloat16 = false;
        boolean integerDotProduct = false;
        boolean texBC = false;
        boolean texAstc = false;
        boolean texEtc2 = false;
        if (hasVk12) {
            long head = 0L;
            VkPhysicalDeviceShaderIntegerDotProductFeatures dotFeatures = null;
            if (shouldQueryIntegerDotProduct(apiVersion, extensions)) {
                dotFeatures =
                        VkPhysicalDeviceShaderIntegerDotProductFeatures.calloc(stack)
                                .sType$Default()
                                .pNext(head);
                head = dotFeatures.address();
            }
            VkPhysicalDeviceVulkan12Features vk12Features =
                    VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default().pNext(head);
            VkPhysicalDeviceFeatures2 features2 =
                    VkPhysicalDeviceFeatures2.calloc(stack)
                            .sType$Default()
                            .pNext(vk12Features.address());
            VK11.vkGetPhysicalDeviceFeatures2(physicalDevice, features2);
            vk12Minmax = vk12Features.samplerFilterMinmax();
            shaderFloat16 = vk12Features.shaderFloat16();
            if (dotFeatures != null) {
                integerDotProduct = dotFeatures.shaderIntegerDotProduct();
            }
            texBC = features2.features().textureCompressionBC();
            texAstc = features2.features().textureCompressionASTC_LDR();
            texEtc2 = features2.features().textureCompressionETC2();
        }
        return new ProbedFeatureFlags(
                supportsSamplerFilterMinmax(apiVersion, extensions, vk12Minmax),
                shaderFloat16,
                integerDotProduct,
                texBC,
                texAstc,
                texEtc2);
    }

    private static boolean isAtLeastApiVersion(int apiVersion, int reqMajor, int reqMinor) {
        int major = VK10.VK_API_VERSION_MAJOR(apiVersion);
        int minor = VK10.VK_API_VERSION_MINOR(apiVersion);
        return major > reqMajor || (major == reqMajor && minor >= reqMinor);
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
            MemoryStack stack) {
        if (hasVk11 && extensions.contains(EXTMemoryBudget.VK_EXT_MEMORY_BUDGET_EXTENSION_NAME)) {
            VkPhysicalDeviceMemoryBudgetPropertiesEXT budget =
                    VkPhysicalDeviceMemoryBudgetPropertiesEXT.calloc(stack).sType$Default();
            VkPhysicalDeviceMemoryProperties2 mem2 =
                    VkPhysicalDeviceMemoryProperties2.calloc(stack).sType$Default().pNext(budget);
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
