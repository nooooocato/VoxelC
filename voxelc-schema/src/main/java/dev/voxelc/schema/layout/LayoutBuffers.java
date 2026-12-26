package dev.voxelc.schema.layout;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/** Package-private buffer validation and range-checking helpers shared by binary layout codecs. */
public final class LayoutBuffers {

    private LayoutBuffers() {}

    public static void requireWritable(ByteBuffer buf, int byteOffset, int byteSize) {
        Objects.requireNonNull(buf, "buf");
        if (buf.order() != ByteOrder.LITTLE_ENDIAN) {
            throw new IllegalArgumentException(
                    "GPU layout buffers must use LITTLE_ENDIAN byte order");
        }
        if (byteOffset < 0 || byteSize < 0 || byteOffset > buf.capacity() - byteSize) {
            throw new IndexOutOfBoundsException(
                    "Offset "
                            + byteOffset
                            + " + size "
                            + byteSize
                            + " exceeds capacity "
                            + buf.capacity());
        }
    }

    public static int requireRange(String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(
                    name + " must be in [" + min + ", " + max + "], got " + value);
        }
        return value;
    }

    public static float requireFinite(String name, float value) {
        if (!Float.isFinite(value)) {
            throw new IllegalArgumentException(name + " must be finite, got " + value);
        }
        return value;
    }
}
