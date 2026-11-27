package dev.voxelc.core.hardware;

import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * Shared 2-call OpenCL info query helper (Spec Section 6.2) avoiding duplicated buffer sizing boilerplate.
 */
public final class OpenClInfoReader {

    private OpenClInfoReader() {
    }

    /**
     * Queries a null-terminated OpenCL device string property via the canonical 2-call pattern.
     *
     * @param deviceId  OpenCL device handle
     * @param paramName {@code CL_DEVICE_*} parameter constant
     * @return decoded string, or empty string if unavailable
     */
    public static String readDeviceString(long deviceId, int paramName) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer sizeBuf = stack.mallocPointer(1);
            int status = CL10.clGetDeviceInfo(deviceId, paramName, (ByteBuffer) null, sizeBuf);
            if (status != CL10.CL_SUCCESS) {
                return "";
            }
            int size = (int) sizeBuf.get(0);
            if (size <= 0) {
                return "";
            }
            ByteBuffer buf = stack.malloc(size);
            if (CL10.clGetDeviceInfo(deviceId, paramName, buf, null) != CL10.CL_SUCCESS) {
                return "";
            }
            return MemoryUtil.memUTF8(buf).trim();
        }
    }

    /**
     * Queries a fixed-size OpenCL device byte array property (such as UUID or LUID).
     *
     * @param deviceId      OpenCL device handle
     * @param paramName     OpenCL parameter constant
     * @param expectedBytes expected byte length
     * @return byte array of length {@code expectedBytes}, or {@code null} if unsupported
     */
    public static byte[] readDeviceBytes(long deviceId, int paramName, int expectedBytes) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer buf = stack.malloc(expectedBytes);
            PointerBuffer sizeBuf = stack.mallocPointer(1);
            int status = CL10.clGetDeviceInfo(deviceId, paramName, buf, sizeBuf);
            if (status != CL10.CL_SUCCESS || sizeBuf.get(0) < expectedBytes) {
                return null;
            }
            byte[] out = new byte[expectedBytes];
            buf.get(0, out);
            return out;
        }
    }

    /**
     * Queries a 32-bit unsigned integer OpenCL device property.
     *
     * @param deviceId  OpenCL device handle
     * @param paramName {@code CL_DEVICE_*} parameter constant
     * @return queried integer value, or {@code 0} on failure
     */
    public static int readDeviceInt(long deviceId, int paramName) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var buf = stack.mallocInt(1);
            if (CL10.clGetDeviceInfo(deviceId, paramName, buf, null) != CL10.CL_SUCCESS) {
                return 0;
            }
            return buf.get(0);
        }
    }

    /**
     * Queries a 64-bit unsigned integer OpenCL device property.
     *
     * @param deviceId  OpenCL device handle
     * @param paramName {@code CL_DEVICE_*} parameter constant
     * @return queried long value, or {@code 0L} on failure
     */
    public static long readDeviceLong(long deviceId, int paramName) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var buf = stack.mallocLong(1);
            if (CL10.clGetDeviceInfo(deviceId, paramName, buf, null) != CL10.CL_SUCCESS) {
                return 0L;
            }
            return buf.get(0);
        }
    }
}
