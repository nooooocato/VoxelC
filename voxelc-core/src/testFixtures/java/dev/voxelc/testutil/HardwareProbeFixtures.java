package dev.voxelc.testutil;

import dev.voxelc.core.hardware.GpuArchitectureTier;
import dev.voxelc.core.hardware.OpenClDeviceInfo;
import dev.voxelc.core.hardware.PciBusInfo;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;

import java.util.Set;

/**
 * Shared deterministic GPU hardware probe fixtures for GPU-free unit tests (Spec Section 6.3).
 */
public final class HardwareProbeFixtures {

    private static final int VENDOR_NVIDIA = 0x10DE;
    private static final int VENDOR_INTEL = 0x8086;
    private static final int VK_DEVICE_TYPE_INTEGRATED_GPU = 1;
    private static final int VK_DEVICE_TYPE_DISCRETE_GPU = 2;
    private static final String EXT_PCI_BUS_INFO = "VK_EXT_pci_bus_info";
    private static final String EXT_SUBGROUP_SIZE_CONTROL = "VK_EXT_subgroup_size_control";
    private static final String EXT_MEMORY_BUDGET = "VK_EXT_memory_budget";

    private HardwareProbeFixtures() {
    }

    private static int vkApiVersion(int major, int minor, int patch) {
        return (major << 22) | (minor << 12) | patch;
    }

    /**
     * High-end desktop IMR discrete GPU (NVIDIA RTX 4090, VK 1.3, 64 KiB shared mem, 24 GiB VRAM).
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
                .dedicatedVramBytes(24L << 30)
                .deviceUuid(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16})
                .deviceLuid(new byte[]{0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x08})
                .pciBusInfo(new PciBusInfo(0, 1, 0, 0))
                .extensions(Set.of(EXT_PCI_BUS_INFO, EXT_SUBGROUP_SIZE_CONTROL, EXT_MEMORY_BUDGET))
                .shaderInt64(true)
                .shaderBufferInt64Atomics(true)
                .shaderSharedInt64Atomics(true)
                .bindlessTextures(true)
                .subgroupSizeControl(true)
                .build();
    }

    /**
     * Matching OpenCL GPU descriptor for {@link #rtx4090()} (128 SMs).
     *
     * @return OpenCL device info fixture
     */
    public static OpenClDeviceInfo rtx4090OpenCl() {
        VulkanPhysicalDeviceInfo vk = rtx4090();
        return new OpenClDeviceInfo(
                "NVIDIA GeForce RTX 4090",
                VENDOR_NVIDIA,
                128,
                49_152L,
                vk.dedicatedVramBytes(),
                vk.deviceUuid(),
                vk.deviceLuid(),
                vk.pciBusInfo()
        );
    }

    /**
     * Mid-range desktop IMR discrete GPU (NVIDIA GTX 1070, VK 1.2, 48 KiB shared mem, no shared int64 atomics).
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
                .dedicatedVramBytes(8L << 30)
                .deviceUuid(new byte[]{2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2})
                .pciBusInfo(new PciBusInfo(0, 2, 0, 0))
                .extensions(Set.of(EXT_MEMORY_BUDGET))
                .shaderInt64(true)
                .shaderBufferInt64Atomics(true)
                .bindlessTextures(true)
                .build();
    }

    /**
     * Matching OpenCL GPU descriptor for {@link #pascal1070()} (15 SMs).
     *
     * @return OpenCL device info fixture
     */
    public static OpenClDeviceInfo pascal1070OpenCl() {
        VulkanPhysicalDeviceInfo vk = pascal1070();
        return new OpenClDeviceInfo(
                "NVIDIA GeForce GTX 1070",
                VENDOR_NVIDIA,
                15,
                49_152L,
                vk.dedicatedVramBytes(),
                vk.deviceUuid(),
                null,
                vk.pciBusInfo()
        );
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
