package dev.voxelc.core.hardware;

import java.util.Objects;
import java.util.Set;

/**
 * Immutable snapshot of probed Vulkan physical device limits, identifiers, and feature flags.
 *
 * @param deviceName                    Vulkan device name
 * @param vendorId                      PCI vendor ID
 * @param deviceId                      PCI device ID
 * @param deviceType                    Vulkan {@code VkPhysicalDeviceType}
 * @param apiVersion                    raw Vulkan packed API version
 * @param maxComputeSharedMemorySize    {@code limits.maxComputeSharedMemorySize} in bytes
 * @param maxComputeWorkGroupInvocations {@code limits.maxComputeWorkGroupInvocations}
 * @param subgroupSize                  default hardware subgroup size
 * @param minSubgroupSize               minimum supported subgroup size (0 if unknown)
 * @param maxSubgroupSize               maximum supported subgroup size (0 if unknown)
 * @param amdComputeUnits               AMD shader core compute unit count (0 if unavailable)
 * @param dedicatedVramBytes            device-local heap memory budget/size in bytes
 * @param deviceUuid                    optional 16-byte device UUID
 * @param deviceLuid                    optional 8-byte device LUID
 * @param pciBusInfo                    optional PCI BDF 4-tuple
 * @param extensions                    set of supported Vulkan device extension names
 * @param shaderInt64                   whether {@code shaderInt64} is available
 * @param shaderBufferInt64Atomics      whether {@code shaderBufferInt64Atomics} is available
 * @param shaderSharedInt64Atomics      whether {@code shaderSharedInt64Atomics} is available
 * @param bindlessTextures              whether bindless descriptor indexing is available
 * @param subgroupSizeControl           whether subgroup size control is available
 * @param samplerFilterMinmax           whether {@code samplerFilterMinmax} MIN/MAX sampler reduction is available
 */
public record VulkanPhysicalDeviceInfo(
        String deviceName,
        int vendorId,
        int deviceId,
        int deviceType,
        int apiVersion,
        int maxComputeSharedMemorySize,
        int maxComputeWorkGroupInvocations,
        int subgroupSize,
        int minSubgroupSize,
        int maxSubgroupSize,
        int amdComputeUnits,
        long dedicatedVramBytes,
        byte[] deviceUuid,
        byte[] deviceLuid,
        PciBusInfo pciBusInfo,
        Set<String> extensions,
        boolean shaderInt64,
        boolean shaderBufferInt64Atomics,
        boolean shaderSharedInt64Atomics,
        boolean bindlessTextures,
        boolean subgroupSizeControl,
        boolean samplerFilterMinmax
) {

    public VulkanPhysicalDeviceInfo(
            String deviceName,
            int vendorId,
            int deviceId,
            int deviceType,
            int apiVersion,
            int maxComputeSharedMemorySize,
            int maxComputeWorkGroupInvocations,
            int subgroupSize,
            int minSubgroupSize,
            int maxSubgroupSize,
            int amdComputeUnits,
            long dedicatedVramBytes,
            byte[] deviceUuid,
            byte[] deviceLuid,
            PciBusInfo pciBusInfo,
            Set<String> extensions,
            boolean shaderInt64,
            boolean shaderBufferInt64Atomics,
            boolean shaderSharedInt64Atomics,
            boolean bindlessTextures,
            boolean subgroupSizeControl
    ) {
        this(
                deviceName, vendorId, deviceId, deviceType, apiVersion,
                maxComputeSharedMemorySize, maxComputeWorkGroupInvocations,
                subgroupSize, minSubgroupSize, maxSubgroupSize, amdComputeUnits,
                dedicatedVramBytes, deviceUuid, deviceLuid, pciBusInfo, extensions,
                shaderInt64, shaderBufferInt64Atomics, shaderSharedInt64Atomics,
                bindlessTextures, subgroupSizeControl, false
        );
    }

    public VulkanPhysicalDeviceInfo {
        Objects.requireNonNull(deviceName, "deviceName");
        deviceUuid = deviceUuid == null ? null : deviceUuid.clone();
        deviceLuid = deviceLuid == null ? null : deviceLuid.clone();
        extensions = extensions == null ? Set.of() : Set.copyOf(extensions);
    }

    @Override
    public byte[] deviceUuid() {
        return deviceUuid == null ? null : deviceUuid.clone();
    }

    @Override
    public byte[] deviceLuid() {
        return deviceLuid == null ? null : deviceLuid.clone();
    }
}
