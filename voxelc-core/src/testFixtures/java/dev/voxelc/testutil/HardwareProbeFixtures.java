package dev.voxelc.testutil;

import dev.voxelc.core.hardware.GpuArchitectureTier;
import dev.voxelc.core.hardware.PciBusInfo;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import java.util.Set;

/** Shared deterministic GPU hardware probe fixtures for GPU-free unit tests (Spec Section 6.3). */
public final class HardwareProbeFixtures {

    private static final int VENDOR_NVIDIA = 0x10DE;
    private static final int VENDOR_INTEL = 0x8086;
    private static final int VK_DEVICE_TYPE_INTEGRATED_GPU = 1;
    private static final int VK_DEVICE_TYPE_DISCRETE_GPU = 2;
    private static final String EXT_PCI_BUS_INFO = "VK_EXT_pci_bus_info";
    private static final String EXT_SUBGROUP_SIZE_CONTROL = "VK_EXT_subgroup_size_control";
    private static final String EXT_MEMORY_BUDGET = "VK_EXT_memory_budget";
    private static final String EXT_NV_SM_BUILTINS = "VK_NV_shader_sm_builtins";
    private static final String EXT_KHR_INTEGER_DOT = "VK_KHR_shader_integer_dot_product";

    private HardwareProbeFixtures() {}

    private static int vkApiVersion(int major, int minor, int patch) {
        return (major << 22) | (minor << 12) | patch;
    }

    /**
     * High-end desktop IMR discrete GPU (NVIDIA RTX 4090, VK 1.3, 128 SMs, 64 KiB shared mem, 24
     * GiB VRAM).
     *
     * @return Vulkan device info fixture
     */
    public static VulkanPhysicalDeviceInfo rtx4090() {
        return VulkanPhysicalDeviceInfo.builder()
                .deviceName("NVIDIA GeForce RTX 4090")
                .vendorId(VENDOR_NVIDIA)
                .deviceId(0x2684)
                .deviceType(VK_DEVICE_TYPE_DISCRETE_GPU)
                .apiVersion(vkApiVersion(1, 3, 280))
                .maxComputeSharedMemorySize(65_536)
                .maxComputeWorkGroupInvocations(1024)
                .subgroupSize(32)
                .minSubgroupSize(32)
                .maxSubgroupSize(32)
                .computeUnits(128)
                .shaderWarpsPerSM(48)
                .dedicatedVramBytes(24L << 30)
                .deviceUuid(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16})
                .deviceLuid(new byte[] {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x08})
                .pciBusInfo(new PciBusInfo(0, 1, 0, 0))
                .extensions(
                        Set.of(
                                EXT_PCI_BUS_INFO,
                                EXT_SUBGROUP_SIZE_CONTROL,
                                EXT_MEMORY_BUDGET,
                                EXT_NV_SM_BUILTINS))
                .shaderInt64(true)
                .shaderBufferInt64Atomics(true)
                .shaderSharedInt64Atomics(true)
                .bindlessTextures(true)
                .subgroupSizeControl(true)
                .samplerFilterMinmax(true)
                .shaderFloat16(true)
                .hasPackedDp4a(true)
                .build();
    }

    /**
     * Mid-range desktop IMR discrete GPU (NVIDIA GTX 1070 GP104 sm_61, VK 1.2, 15 SMs, 48 KiB
     * shared mem, 1:64 FP16, native DP4A, no shared int64 atomics).
     *
     * @return Vulkan device info fixture
     */
    public static VulkanPhysicalDeviceInfo pascal1070() {
        return VulkanPhysicalDeviceInfo.builder()
                .deviceName("NVIDIA GeForce GTX 1070")
                .vendorId(VENDOR_NVIDIA)
                .deviceId(0x1B81)
                .deviceType(VK_DEVICE_TYPE_DISCRETE_GPU)
                .apiVersion(vkApiVersion(1, 2, 242))
                .maxComputeSharedMemorySize(49_152)
                .maxComputeWorkGroupInvocations(1024)
                .subgroupSize(32)
                .computeUnits(15)
                .shaderWarpsPerSM(64)
                .dedicatedVramBytes(8L << 30)
                .deviceUuid(new byte[] {2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2})
                .pciBusInfo(new PciBusInfo(0, 2, 0, 0))
                .extensions(Set.of(EXT_MEMORY_BUDGET, EXT_NV_SM_BUILTINS, EXT_KHR_INTEGER_DOT))
                .shaderInt64(true)
                .shaderBufferInt64Atomics(true)
                .bindlessTextures(true)
                .samplerFilterMinmax(true)
                .shaderFloat16(true)
                .hasPackedDp4a(true)
                .build();
    }

    /** Compute Pascal GPU (NVIDIA Tesla P100 GP100 sm_60: 2:1 native FP16, no DP4A). */
    public static VulkanPhysicalDeviceInfo pascalP100() {
        return VulkanPhysicalDeviceInfo.builder()
                .deviceName("NVIDIA Tesla P100-PCIE-16GB")
                .vendorId(VENDOR_NVIDIA)
                .deviceId(0x15F8)
                .deviceType(VK_DEVICE_TYPE_DISCRETE_GPU)
                .apiVersion(vkApiVersion(1, 2, 242))
                .maxComputeSharedMemorySize(49_152)
                .maxComputeWorkGroupInvocations(1024)
                .subgroupSize(32)
                .computeUnits(56)
                .shaderWarpsPerSM(64)
                .dedicatedVramBytes(16L << 30)
                .extensions(Set.of(EXT_MEMORY_BUDGET, EXT_NV_SM_BUILTINS))
                .shaderInt64(true)
                .shaderBufferInt64Atomics(true)
                .bindlessTextures(true)
                .samplerFilterMinmax(true)
                .shaderFloat16(true)
                .hasPackedDp4a(false)
                .build();
    }

    /** Turing consumer GPU without Tensor/RT cores (NVIDIA GTX 1660 Ti TU116: fast FP16 + DP4A). */
    public static VulkanPhysicalDeviceInfo turingTu116() {
        return VulkanPhysicalDeviceInfo.builder()
                .deviceName("NVIDIA GeForce GTX 1660 Ti")
                .vendorId(VENDOR_NVIDIA)
                .deviceId(0x2182)
                .deviceType(VK_DEVICE_TYPE_DISCRETE_GPU)
                .apiVersion(vkApiVersion(1, 3, 270))
                .maxComputeSharedMemorySize(49_152)
                .maxComputeWorkGroupInvocations(1024)
                .subgroupSize(32)
                .computeUnits(24)
                .shaderWarpsPerSM(32)
                .dedicatedVramBytes(6L << 30)
                .extensions(
                        Set.of(EXT_MEMORY_BUDGET, EXT_NV_SM_BUILTINS, EXT_SUBGROUP_SIZE_CONTROL))
                .shaderInt64(true)
                .shaderBufferInt64Atomics(true)
                .bindlessTextures(true)
                .subgroupSizeControl(true)
                .samplerFilterMinmax(true)
                .shaderFloat16(true)
                .hasPackedDp4a(true)
                .build();
    }

    /** Turing RTX GPU with Tensor/RT cores (NVIDIA RTX 2060 TU106: fast FP16 + DP4A). */
    public static VulkanPhysicalDeviceInfo turingTu106() {
        return VulkanPhysicalDeviceInfo.builder()
                .deviceName("NVIDIA GeForce RTX 2060")
                .vendorId(VENDOR_NVIDIA)
                .deviceId(0x1F08)
                .deviceType(VK_DEVICE_TYPE_DISCRETE_GPU)
                .apiVersion(vkApiVersion(1, 3, 270))
                .maxComputeSharedMemorySize(49_152)
                .maxComputeWorkGroupInvocations(1024)
                .subgroupSize(32)
                .computeUnits(30)
                .shaderWarpsPerSM(32)
                .dedicatedVramBytes(6L << 30)
                .extensions(
                        Set.of(EXT_MEMORY_BUDGET, EXT_NV_SM_BUILTINS, EXT_SUBGROUP_SIZE_CONTROL))
                .shaderInt64(true)
                .shaderBufferInt64Atomics(true)
                .bindlessTextures(true)
                .subgroupSizeControl(true)
                .samplerFilterMinmax(true)
                .shaderFloat16(true)
                .hasPackedDp4a(true)
                .build();
    }

    /**
     * Integrated desktop GPU with 32 KiB shared memory (Intel Iris Xe).
     *
     * @return Vulkan device info fixture
     */
    public static VulkanPhysicalDeviceInfo intelIrisXe32k() {
        return VulkanPhysicalDeviceInfo.builder()
                .deviceName("Intel(R) Iris(R) Xe Graphics")
                .vendorId(VENDOR_INTEL)
                .deviceId(0x9A49)
                .deviceType(VK_DEVICE_TYPE_INTEGRATED_GPU)
                .apiVersion(vkApiVersion(1, 3, 250))
                .maxComputeSharedMemorySize(32_768)
                .maxComputeWorkGroupInvocations(1024)
                .subgroupSize(16)
                .minSubgroupSize(8)
                .maxSubgroupSize(32)
                .dedicatedVramBytes(4L << 30)
                .pciBusInfo(new PciBusInfo(0, 0, 2, 0))
                .extensions(Set.of(EXT_SUBGROUP_SIZE_CONTROL))
                .shaderInt64(true)
                .shaderBufferInt64Atomics(true)
                .bindlessTextures(true)
                .subgroupSizeControl(true)
                .build();
    }

    /**
     * Mobile TBDR GPU (ARM Mali-G710, VK 1.2, 32 KiB shared mem, 2 GiB VRAM).
     *
     * @return Vulkan device info fixture
     */
    public static VulkanPhysicalDeviceInfo armMaliTbdr() {
        return VulkanPhysicalDeviceInfo.builder()
                .deviceName("Mali-G710")
                .vendorId(GpuArchitectureTier.VENDOR_ARM)
                .deviceId(0xA867)
                .deviceType(VK_DEVICE_TYPE_INTEGRATED_GPU)
                .apiVersion(vkApiVersion(1, 2, 231))
                .maxComputeSharedMemorySize(32_768)
                .maxComputeWorkGroupInvocations(512)
                .subgroupSize(16)
                .minSubgroupSize(16)
                .maxSubgroupSize(16)
                .dedicatedVramBytes(2L << 30)
                .shaderInt64(true)
                .shaderBufferInt64Atomics(true)
                .build();
    }
}
