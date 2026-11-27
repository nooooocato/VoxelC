package dev.voxelc.core.hardware;

import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.opencl.KHRDeviceUUID;
import org.lwjgl.system.MemoryStack;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Enumerates OpenCL GPU devices with graceful degradation when OpenCL ICDs or native bindings are absent.
 */
public final class OpenClDeviceProber {

    private OpenClDeviceProber() {
    }

    /**
     * Enumerates available OpenCL GPU devices on the current host, returning an empty list if OpenCL
     * is unavailable or throws {@link UnsatisfiedLinkError} / {@link NoClassDefFoundError}.
     *
     * @return immutable list of probed OpenCL GPU devices
     */
    public static List<OpenClDeviceInfo> probeGpuDevices() {
        return probeWith(OpenClDeviceProber::enumerateNative);
    }

    /**
     * Executes an OpenCL device enumerator inside the mandatory Spec Section 4.1 / 5.3 error boundary.
     *
     * @param enumerator enumeration supplier
     * @return immutable list of devices, or empty list on any linkage or runtime failure
     */
    public static List<OpenClDeviceInfo> probeWith(Supplier<List<OpenClDeviceInfo>> enumerator) {
        try {
            List<OpenClDeviceInfo> result = enumerator.get();
            return result == null ? List.of() : List.copyOf(result);
        } catch (UnsatisfiedLinkError | NoClassDefFoundError _) {
            return List.of();
        } catch (Throwable _) {
            return List.of();
        }
    }

    private static List<OpenClDeviceInfo> enumerateNative() {
        List<OpenClDeviceInfo> devices = new ArrayList<>();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer platformCountBuf = stack.mallocInt(1);
            if (CL10.clGetPlatformIDs(null, platformCountBuf) != CL10.CL_SUCCESS) {
                return List.of();
            }
            int platformCount = platformCountBuf.get(0);
            if (platformCount <= 0) {
                return List.of();
            }
            PointerBuffer platforms = stack.mallocPointer(platformCount);
            if (CL10.clGetPlatformIDs(platforms, (IntBuffer) null) != CL10.CL_SUCCESS) {
                return List.of();
            }

            IntBuffer deviceCountBuf = stack.mallocInt(1);
            for (int p = 0; p < platformCount; p++) {
                long platformId = platforms.get(p);
                int countStatus = CL10.clGetDeviceIDs(
                        platformId,
                        CL10.CL_DEVICE_TYPE_GPU,
                        null,
                        deviceCountBuf
                );
                if (countStatus != CL10.CL_SUCCESS || deviceCountBuf.get(0) <= 0) {
                    continue;
                }
                int devCount = deviceCountBuf.get(0);
                PointerBuffer devIds = stack.mallocPointer(devCount);
                if (CL10.clGetDeviceIDs(platformId, CL10.CL_DEVICE_TYPE_GPU, devIds, (IntBuffer) null)
                        != CL10.CL_SUCCESS) {
                    continue;
                }
                for (int d = 0; d < devCount; d++) {
                    long devId = devIds.get(d);
                    String name = OpenClInfoReader.readDeviceString(devId, CL10.CL_DEVICE_NAME);
                    int vendorId = OpenClInfoReader.readDeviceInt(devId, CL10.CL_DEVICE_VENDOR_ID);
                    int computeUnits = OpenClInfoReader.readDeviceInt(devId, CL10.CL_DEVICE_MAX_COMPUTE_UNITS);
                    long localMem = OpenClInfoReader.readDeviceLong(devId, CL10.CL_DEVICE_LOCAL_MEM_SIZE);
                    long globalMem = OpenClInfoReader.readDeviceLong(devId, CL10.CL_DEVICE_GLOBAL_MEM_SIZE);
                    byte[] uuid = OpenClInfoReader.readDeviceBytes(devId, KHRDeviceUUID.CL_DEVICE_UUID_KHR, 16);
                    byte[] luid = OpenClInfoReader.readDeviceBytes(devId, KHRDeviceUUID.CL_DEVICE_LUID_KHR, 8);
                    devices.add(new OpenClDeviceInfo(
                            name,
                            vendorId,
                            computeUnits,
                            localMem,
                            globalMem,
                            uuid,
                            luid,
                            null
                    ));
                }
            }
        }
        return List.copyOf(devices);
    }
}
