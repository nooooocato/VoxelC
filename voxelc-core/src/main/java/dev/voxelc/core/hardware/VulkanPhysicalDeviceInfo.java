package dev.voxelc.core.hardware;

import java.util.Objects;
import java.util.Set;

/**
 * Immutable snapshot of probed Vulkan physical device limits, identifiers, and feature flags.
 *
 * @param deviceName Vulkan device name
 * @param vendorId PCI vendor ID
 * @param deviceId PCI device ID
 * @param deviceType Vulkan {@code VkPhysicalDeviceType}
 * @param apiVersion raw Vulkan packed API version
 * @param maxComputeSharedMemorySize {@code limits.maxComputeSharedMemorySize} in bytes
 * @param maxComputeWorkGroupInvocations {@code limits.maxComputeWorkGroupInvocations}
 * @param subgroupSize default hardware subgroup size
 * @param minSubgroupSize minimum supported subgroup size (0 if unknown)
 * @param maxSubgroupSize maximum supported subgroup size (0 if unknown)
 * @param computeUnits unified SM / CU / shader-core count probed via Vulkan pNext (0 if
 *     unavailable)
 * @param shaderWarpsPerSM hardware warps/subgroups per SM/core (0 if unavailable)
 * @param dedicatedVramBytes device-local heap memory budget/size in bytes
 * @param deviceUuid optional 16-byte device UUID
 * @param deviceLuid optional 8-byte device LUID
 * @param pciBusInfo optional PCI BDF 4-tuple
 * @param extensions set of supported Vulkan device extension names
 * @param shaderInt64 whether {@code shaderInt64} is available
 * @param shaderBufferInt64Atomics whether {@code shaderBufferInt64Atomics} is available
 * @param shaderSharedInt64Atomics whether {@code shaderSharedInt64Atomics} is available
 * @param bindlessTextures whether bindless descriptor indexing is available
 * @param subgroupSizeControl whether subgroup size control is available
 * @param samplerFilterMinmax whether {@code samplerFilterMinmax} MIN/MAX sampler reduction is
 *     available
 * @param shaderFloat16 whether Vulkan 1.2 {@code shaderFloat16} is available
 * @param hasPackedDp4a whether hardware-accelerated 4x8-bit packed integer dot product ({@code
 *     DP4A}) is available
 * @param r32SfloatStorageImage whether {@code VK_FORMAT_R32_SFLOAT} supports {@code
 *     STORAGE_IMAGE_BIT}
 * @param textureCompressionBC whether BC1–BC7 texture compression is supported
 * @param textureCompressionASTC_LDR whether ASTC LDR texture compression is supported
 * @param textureCompressionETC2 whether ETC2/EAC texture compression is supported
 * @param maxSamplerAnisotropy {@code limits.maxSamplerAnisotropy} reported by the physical device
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
        int computeUnits,
        int shaderWarpsPerSM,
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
        boolean hasPackedDp4a,
        boolean r32SfloatStorageImage,
        boolean textureCompressionBC,
        boolean textureCompressionASTC_LDR,
        boolean textureCompressionETC2,
        float maxSamplerAnisotropy) {

    public VulkanPhysicalDeviceInfo {
        Objects.requireNonNull(deviceName, "deviceName");
        deviceUuid = deviceUuid == null ? null : deviceUuid.clone();
        deviceLuid = deviceLuid == null ? null : deviceLuid.clone();
        extensions = extensions == null ? Set.of() : Set.copyOf(extensions);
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
     * Fluent builder for {@link VulkanPhysicalDeviceInfo}, avoiding telescoping constructor
     * overloads.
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
        private int computeUnits;
        private int shaderWarpsPerSM;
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
        private boolean hasPackedDp4a;
        private boolean r32SfloatStorageImage = true;
        private boolean textureCompressionBC;
        private boolean textureCompressionASTC_LDR;
        private boolean textureCompressionETC2;
        private float maxSamplerAnisotropy = 16.0f;

        private Builder() {}

        public Builder deviceName(String v) {
            this.deviceName = v;
            return this;
        }

        public Builder vendorId(int v) {
            this.vendorId = v;
            return this;
        }

        public Builder deviceId(int v) {
            this.deviceId = v;
            return this;
        }

        public Builder deviceType(int v) {
            this.deviceType = v;
            return this;
        }

        public Builder apiVersion(int v) {
            this.apiVersion = v;
            return this;
        }

        public Builder maxComputeSharedMemorySize(int v) {
            this.maxComputeSharedMemorySize = v;
            return this;
        }

        public Builder maxComputeWorkGroupInvocations(int v) {
            this.maxComputeWorkGroupInvocations = v;
            return this;
        }

        public Builder subgroupSize(int v) {
            this.subgroupSize = v;
            return this;
        }

        public Builder minSubgroupSize(int v) {
            this.minSubgroupSize = v;
            return this;
        }

        public Builder maxSubgroupSize(int v) {
            this.maxSubgroupSize = v;
            return this;
        }

        public Builder computeUnits(int v) {
            this.computeUnits = v;
            return this;
        }

        public Builder shaderWarpsPerSM(int v) {
            this.shaderWarpsPerSM = v;
            return this;
        }

        public Builder dedicatedVramBytes(long v) {
            this.dedicatedVramBytes = v;
            return this;
        }

        public Builder deviceUuid(byte[] v) {
            this.deviceUuid = v;
            return this;
        }

        public Builder deviceLuid(byte[] v) {
            this.deviceLuid = v;
            return this;
        }

        public Builder pciBusInfo(PciBusInfo v) {
            this.pciBusInfo = v;
            return this;
        }

        public Builder extensions(Set<String> v) {
            this.extensions = v;
            return this;
        }

        public Builder shaderInt64(boolean v) {
            this.shaderInt64 = v;
            return this;
        }

        public Builder shaderBufferInt64Atomics(boolean v) {
            this.shaderBufferInt64Atomics = v;
            return this;
        }

        public Builder shaderSharedInt64Atomics(boolean v) {
            this.shaderSharedInt64Atomics = v;
            return this;
        }

        public Builder bindlessTextures(boolean v) {
            this.bindlessTextures = v;
            return this;
        }

        public Builder subgroupSizeControl(boolean v) {
            this.subgroupSizeControl = v;
            return this;
        }

        public Builder samplerFilterMinmax(boolean v) {
            this.samplerFilterMinmax = v;
            return this;
        }

        public Builder shaderFloat16(boolean v) {
            this.shaderFloat16 = v;
            return this;
        }

        public Builder hasPackedDp4a(boolean v) {
            this.hasPackedDp4a = v;
            return this;
        }

        public Builder r32SfloatStorageImage(boolean v) {
            this.r32SfloatStorageImage = v;
            return this;
        }

        public Builder textureCompressionBC(boolean v) {
            this.textureCompressionBC = v;
            return this;
        }

        public Builder textureCompressionASTC_LDR(boolean v) {
            this.textureCompressionASTC_LDR = v;
            return this;
        }

        public Builder textureCompressionETC2(boolean v) {
            this.textureCompressionETC2 = v;
            return this;
        }

        public Builder maxSamplerAnisotropy(float v) {
            this.maxSamplerAnisotropy = v;
            return this;
        }

        /**
         * Builds the immutable {@link VulkanPhysicalDeviceInfo} record.
         *
         * @return new device info instance
         */
        public VulkanPhysicalDeviceInfo build() {
            return new VulkanPhysicalDeviceInfo(
                    deviceName,
                    vendorId,
                    deviceId,
                    deviceType,
                    apiVersion,
                    maxComputeSharedMemorySize,
                    maxComputeWorkGroupInvocations,
                    subgroupSize,
                    minSubgroupSize,
                    maxSubgroupSize,
                    computeUnits,
                    shaderWarpsPerSM,
                    dedicatedVramBytes,
                    deviceUuid,
                    deviceLuid,
                    pciBusInfo,
                    extensions,
                    shaderInt64,
                    shaderBufferInt64Atomics,
                    shaderSharedInt64Atomics,
                    bindlessTextures,
                    subgroupSizeControl,
                    samplerFilterMinmax,
                    shaderFloat16,
                    hasPackedDp4a,
                    r32SfloatStorageImage,
                    textureCompressionBC,
                    textureCompressionASTC_LDR,
                    textureCompressionETC2,
                    maxSamplerAnisotropy);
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
