package dev.voxelc.core.hardware;

import java.util.Objects;

/**
 * Immutable snapshot of a probed OpenCL GPU device used to supplement Vulkan hardware telemetry.
 *
 * @param deviceName     OpenCL device name
 * @param vendorId       PCI vendor ID
 * @param computeUnits   reported {@code CL_DEVICE_MAX_COMPUTE_UNITS}
 * @param localMemBytes  reported {@code CL_DEVICE_LOCAL_MEM_SIZE} in bytes
 * @param globalMemBytes reported {@code CL_DEVICE_GLOBAL_MEM_SIZE} in bytes
 * @param deviceUuid     optional 16-byte device UUID
 * @param deviceLuid     optional 8-byte device LUID
 * @param pciBusInfo     optional PCI BDF 4-tuple
 */
public record OpenClDeviceInfo(
        String deviceName,
        int vendorId,
        int computeUnits,
        long localMemBytes,
        long globalMemBytes,
        byte[] deviceUuid,
        byte[] deviceLuid,
        PciBusInfo pciBusInfo
) {

    public OpenClDeviceInfo {
        Objects.requireNonNull(deviceName, "deviceName");
        deviceUuid = deviceUuid == null ? null : deviceUuid.clone();
        deviceLuid = deviceLuid == null ? null : deviceLuid.clone();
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
