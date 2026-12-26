package dev.voxelc.lod.storage;

import java.nio.ByteBuffer;

/**
 * Minimal 2-method block compression SPI decoupling {@code :voxelc-lod} storage and headless {@code
 * .mca} baking from any concrete compression library (such as {@code lz4-java} injected at the
 * {@code :voxelc-adapter} runtime edge).
 *
 * <p>Implementations must be thread-safe and must not mutate buffer position/limit when operating
 * on absolute offsets.
 */
public interface BlockCompressor {

    /**
     * Compresses {@code srcLen} bytes starting at {@code srcOff} in {@code src} into {@code dst}
     * starting at {@code dstOff} (up to {@code maxDstLen} bytes) and returns the exact compressed
     * byte count written.
     */
    int compress(ByteBuffer src, int srcOff, int srcLen, ByteBuffer dst, int dstOff, int maxDstLen);

    /**
     * Decompresses {@code srcLen} bytes starting at {@code srcOff} in {@code src} into {@code dst}
     * starting at {@code dstOff} (up to {@code maxDstLen} bytes) and returns the exact decompressed
     * byte count written.
     */
    int decompress(
            ByteBuffer src, int srcOff, int srcLen, ByteBuffer dst, int dstOff, int maxDstLen);

    /**
     * Conservative worst-case compressed output size in bytes for {@code inputLength} raw bytes.
     */
    default int maxCompressedLength(int inputLength) {
        if (inputLength < 0) {
            throw new IllegalArgumentException("inputLength must be >= 0: " + inputLength);
        }
        return inputLength + (inputLength / 255) + 16;
    }

    /** Convenience {@code byte[]} compression overload delegating to the {@link ByteBuffer} SPI. */
    default int compress(
            byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int maxDstLen) {
        return compress(
                ByteBuffer.wrap(src), srcOff, srcLen, ByteBuffer.wrap(dst), dstOff, maxDstLen);
    }

    /**
     * Convenience {@code byte[]} decompression overload delegating to the {@link ByteBuffer} SPI.
     */
    default int decompress(
            byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int maxDstLen) {
        return decompress(
                ByteBuffer.wrap(src), srcOff, srcLen, ByteBuffer.wrap(dst), dstOff, maxDstLen);
    }

    /**
     * Optional {@link java.util.ServiceLoader} provider SPI allowing runtime modules to supply fast
     * (live) and high-compression (offline baker) {@link BlockCompressor} instances.
     */
    interface Provider {
        BlockCompressor fastCompressor();

        BlockCompressor highCompressor();
    }
}
