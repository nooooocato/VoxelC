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
 * @param shaderFloat16                 whether Vulkan 1.2 {@code shaderFloat16} is available
 * @param r32SfloatStorageImage         whether {@code VK_FORMAT_R32_SFLOAT} supports {@code STORAGE_IMAGE_BIT}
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
        boolean samplerFilterMinmax,
        boolean shaderFloat16,
        boolean r32SfloatStorageImage,
        boolean textureCompressionBC,
        boolean textureCompressionASTC_LDR,
        boolean textureCompressionETC2
) {

    public VulkanPhysicalDeviceInfo {
        Objects.requireNonNull(deviceName, "deviceName");
        deviceUuid = deviceUuid == null ? null : deviceUuid.clone();
        deviceLuid = deviceLuid == null ? null : deviceLuid.clone();
        extensions = extensions == null ? Set.of() : Set.copyOf(extensions);
    }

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
            boolean subgroupSizeControl,
            boolean samplerFilterMinmax,
            boolean shaderFloat16,
            boolean r32SfloatStorageImage
    ) {
        this(deviceName, vendorId, deviceId, deviceType, apiVersion,
                maxComputeSharedMemorySize, maxComputeWorkGroupInvocations,
                subgroupSize, minSubgroupSize, maxSubgroupSize, amdComputeUnits,
                dedicatedVramBytes, deviceUuid, deviceLuid, pciBusInfo, extensions,
                shaderInt64, shaderBufferInt64Atomics, shaderSharedInt64Atomics,
                bindlessTextures, subgroupSizeControl, samplerFilterMinmax, shaderFloat16,
                r32SfloatStorageImage, false, false, false);
    }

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
            boolean subgroupSizeControl,
            boolean samplerFilterMinmax,
            boolean shaderFloat16
    ) {
        this(deviceName, vendorId, deviceId, deviceType, apiVersion,
                maxComputeSharedMemorySize, maxComputeWorkGroupInvocations,
                subgroupSize, minSubgroupSize, maxSubgroupSize, amdComputeUnits,
                dedicatedVramBytes, deviceUuid, deviceLuid, pciBusInfo, extensions,
                shaderInt64, shaderBufferInt64Atomics, shaderSharedInt64Atomics,
                bindlessTextures, subgroupSizeControl, samplerFilterMinmax, shaderFloat16,
                true, false, false, false);
    }

    /**
     * Returns a new {@link Builder} for constructing {@link VulkanPhysicalDeviceInfo} instances.
     *
     * @return new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Fluent builder for {@link VulkanPhysicalDeviceInfo}, avoiding telescoping constructor overloads.
     */
    public static final class Builder {
        private String deviceName = "";
        private int vendorId;
        private int deviceId;
        private int deviceType;
        private int apiVersion;
        private int maxComputeSharedMemorySize;
        private int maxComputeWorkGroupInvocations;
        private int subgroupSize;
        private int minSubgroupSize;
        private int maxSubgroupSize;
        private int amdComputeUnits;
        private long dedicatedVramBytes;
        private byte[] deviceUuid;
        private byte[] deviceLuid;
        private PciBusInfo pciBusInfo;
        private Set<String> extensions = Set.of();
        private boolean shaderInt64;
        private boolean shaderBufferInt64Atomics;
        private boolean shaderSharedInt64Atomics;
        private boolean bindlessTextures;
        private boolean subgroupSizeControl;
        private boolean samplerFilterMinmax;
        private boolean shaderFloat16;
        private boolean r32SfloatStorageImage = true;

        private Builder() {
        }

        public Builder deviceName(String v) { this.deviceName = v; return this; }
        public Builder vendorId(int v) { this.vendorId = v; return this; }
        public Builder deviceId(int v) { this.deviceId = v; return this; }
        public Builder deviceType(int v) { this.deviceType = v; return this; }
        public Builder apiVersion(int v) { this.apiVersion = v; return this; }
        public Builder maxComputeSharedMemorySize(int v) { this.maxComputeSharedMemorySize = v; return this; }
        public Builder maxComputeWorkGroupInvocations(int v) { this.maxComputeWorkGroupInvocations = v; return this; }
        public Builder subgroupSize(int v) { this.subgroupSize = v; return this; }
        public Builder minSubgroupSize(int v) { this.minSubgroupSize = v; return this; }
        public Builder maxSubgroupSize(int v) { this.maxSubgroupSize = v; return this; }
        public Builder amdComputeUnits(int v) { this.amdComputeUnits = v; return this; }
        public Builder dedicatedVramBytes(long v) { this.dedicatedVramBytes = v; return this; }
        public Builder deviceUuid(byte[] v) { this.deviceUuid = v; return this; }
        public Builder deviceLuid(byte[] v) { this.deviceLuid = v; return this; }
        public Builder pciBusInfo(PciBusInfo v) { this.pciBusInfo = v; return this; }
        public Builder extensions(Set<String> v) { this.extensions = v; return this; }
        public Builder shaderInt64(boolean v) { this.shaderInt64 = v; return this; }
        public Builder shaderBufferInt64Atomics(boolean v) { this.shaderBufferInt64Atomics = v; return this; }
        public Builder shaderSharedInt64Atomics(boolean v) { this.shaderSharedInt64Atomics = v; return this; }
        public Builder bindlessTextures(boolean v) { this.bindlessTextures = v; return this; }
        public Builder subgroupSizeControl(boolean v) { this.subgroupSizeControl = v; return this; }
        public Builder samplerFilterMinmax(boolean v) { this.samplerFilterMinmax = v; return this; }
        public Builder shaderFloat16(boolean v) { this.shaderFloat16 = v; return this; }
        public Builder r32SfloatStorageImage(boolean v) { this.r32SfloatStorageImage = v; return this; }

        /**
         * Builds the immutable {@link VulkanPhysicalDeviceInfo} record.
         *
         * @return new device info instance
         */
        public VulkanPhysicalDeviceInfo build() {
            return new VulkanPhysicalDeviceInfo(
                    deviceName, vendorId, deviceId, deviceType, apiVersion,
                    maxComputeSharedMemorySize, maxComputeWorkGroupInvocations,
                    subgroupSize, minSubgroupSize, maxSubgroupSize, amdComputeUnits,
                    dedicatedVramBytes, deviceUuid, deviceLuid, pciBusInfo, extensions,
                    shaderInt64, shaderBufferInt64Atomics, shaderSharedInt64Atomics,
                    bindlessTextures, subgroupSizeControl, samplerFilterMinmax, shaderFloat16,
                    r32SfloatStorageImage
            );
        }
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
