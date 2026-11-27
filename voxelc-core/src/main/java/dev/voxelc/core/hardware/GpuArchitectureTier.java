package dev.voxelc.core.hardware;

import org.lwjgl.vulkan.VK10;

import java.util.Locale;

/**
 * Classified GPU rasterization architecture tier driving adaptive Nanite/Larrabee tuning.
 */
public enum GpuArchitectureTier {
    TBDR,
    IMR_DISCRETE,
    IMR_INTEGRATED,
    OTHER;

    public static final int VENDOR_ARM = 0x13B5;
    public static final int VENDOR_QUALCOMM = 0x5143;
    public static final int VENDOR_IMAGINATION = 0x1010;
    public static final int VENDOR_APPLE = 0x106B;

    /**
     * Classifies a Vulkan physical device into its architecture tier.
     *
     * @param vendorId     PCI vendor identifier
     * @param vkDeviceType Vulkan {@code VkPhysicalDeviceType} enum value
     * @param deviceName   reported device name (may be {@code null})
     * @return classified architecture tier
     */
    public static GpuArchitectureTier classify(int vendorId, int vkDeviceType, String deviceName) {
        if (vendorId == VENDOR_ARM
                || vendorId == VENDOR_QUALCOMM
                || vendorId == VENDOR_IMAGINATION
                || vendorId == VENDOR_APPLE) {
            return TBDR;
        }
        if (deviceName != null) {
            String lower = deviceName.toLowerCase(Locale.ROOT);
            if (lower.contains("mali")
                    || lower.contains("adreno")
                    || lower.contains("powervr")
                    || lower.contains("apple")) {
                return TBDR;
            }
        }
        return switch (vkDeviceType) {
            case VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU -> IMR_DISCRETE;
            case VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU -> IMR_INTEGRATED;
            default -> OTHER;
        };
    }
}
