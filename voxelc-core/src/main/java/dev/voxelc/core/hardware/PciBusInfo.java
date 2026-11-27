package dev.voxelc.core.hardware;

/**
 * PCI Bus/Device/Function (BDF) 4-tuple used for Vulkan-to-OpenCL physical device pairing.
 *
 * @param domain   PCI domain
 * @param bus      PCI bus number
 * @param device   PCI device number
 * @param function PCI function number
 */
public record PciBusInfo(int domain, int bus, int device, int function) {
}
