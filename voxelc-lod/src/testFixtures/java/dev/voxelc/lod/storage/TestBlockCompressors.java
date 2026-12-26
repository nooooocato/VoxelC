package dev.voxelc.lod.storage;

import java.nio.ByteBuffer;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Reusable pure-JDK {@link BlockCompressor} test implementations exported from {@code :voxelc-lod}
 * {@code testFixtures} for Loom-free, LZ4-free L0 tests and {@code T-1} storage crash/soak oracles.
 */
public final class TestBlockCompressors {

    private static final BlockCompressor IDENTITY = new IdentityBlockCompressor();
    private static final BlockCompressor DEFLATE = new DeflateBlockCompressor();

    private TestBlockCompressors() {}

    /** Zero-overhead passthrough compressor copying raw bytes verbatim (0 B heap overhead). */
    public static BlockCompressor identity() {
        return IDENTITY;
    }

    /**
     * Pure-JDK {@link Deflater}/{@link Inflater} compressor exercising real size reduction without
     * LZ4.
     */
    public static BlockCompressor deflate() {
        return DEFLATE;
    }

    /**
     * Test-only {@link BlockCompressor.Provider} using {@link #identity()} on LZ4-free test
     * classpaths.
     */
    public static final class IdentityServiceProvider implements BlockCompressor.Provider {
        @Override
        public BlockCompressor fastCompressor() {
            return IDENTITY;
        }

        @Override
        public BlockCompressor highCompressor() {
            return IDENTITY;
        }
    }

    private static final class IdentityBlockCompressor implements BlockCompressor {
        @Override
        public int compress(
                ByteBuffer src, int srcOff, int srcLen, ByteBuffer dst, int dstOff, int maxDstLen) {
            return copyZeroAlloc(src, srcOff, srcLen, dst, dstOff, maxDstLen);
        }

        @Override
        public int decompress(
                ByteBuffer src, int srcOff, int srcLen, ByteBuffer dst, int dstOff, int maxDstLen) {
            return copyZeroAlloc(src, srcOff, srcLen, dst, dstOff, maxDstLen);
        }

        private static int copyZeroAlloc(
                ByteBuffer src, int srcOff, int srcLen, ByteBuffer dst, int dstOff, int maxDstLen) {
            if (srcLen > maxDstLen) {
                throw new IllegalArgumentException(
                        "Destination buffer too small: " + maxDstLen + " < " + srcLen);
            }
            if (srcOff + srcLen <= src.limit() && dstOff + srcLen <= dst.limit()) {
                dst.put(dstOff, src, srcOff, srcLen);
            } else {
                dst.duplicate().clear().put(dstOff, src.duplicate().clear(), srcOff, srcLen);
            }
            return srcLen;
        }

        @Override
        public int compress(
                byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int maxDstLen) {
            if (srcLen > maxDstLen) {
                throw new IllegalArgumentException(
                        "Destination buffer too small: " + maxDstLen + " < " + srcLen);
            }
            System.arraycopy(src, srcOff, dst, dstOff, srcLen);
            return srcLen;
        }

        @Override
        public int decompress(
                byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int maxDstLen) {
            if (srcLen > maxDstLen) {
                throw new IllegalArgumentException(
                        "Destination buffer too small: " + maxDstLen + " < " + srcLen);
            }
            System.arraycopy(src, srcOff, dst, dstOff, srcLen);
            return srcLen;
        }
    }

    private static final class DeflateBlockCompressor implements BlockCompressor {
        @Override
        public int compress(
                ByteBuffer src, int srcOff, int srcLen, ByteBuffer dst, int dstOff, int maxDstLen) {
            byte[] in = new byte[srcLen];
            src.duplicate().clear().get(srcOff, in, 0, srcLen);
            Deflater def = new Deflater(Deflater.BEST_SPEED, true);
            try {
                def.setInput(in);
                def.finish();
                byte[] out = new byte[maxDstLen];
                int n = def.deflate(out, 0, maxDstLen);
                if (!def.finished()) {
                    throw new IllegalArgumentException(
                            "Deflate output exceeded maxDstLen=" + maxDstLen);
                }
                dst.duplicate().clear().put(dstOff, out, 0, n);
                return n;
            } finally {
                def.end();
            }
        }

        @Override
        public int decompress(
                ByteBuffer src, int srcOff, int srcLen, ByteBuffer dst, int dstOff, int maxDstLen) {
            byte[] in = new byte[srcLen];
            src.duplicate().clear().get(srcOff, in, 0, srcLen);
            Inflater inf = new Inflater(true);
            try {
                inf.setInput(in);
                byte[] out = new byte[maxDstLen];
                int n = inf.inflate(out, 0, maxDstLen);
                dst.duplicate().clear().put(dstOff, out, 0, n);
                return n;
            } catch (DataFormatException ex) {
                throw new IllegalArgumentException("Corrupt deflate stream", ex);
            } finally {
                inf.end();
            }
        }
    }
}
