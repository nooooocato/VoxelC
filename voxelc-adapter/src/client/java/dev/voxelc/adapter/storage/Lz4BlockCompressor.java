package dev.voxelc.adapter.storage;

import dev.voxelc.lod.storage.BlockCompressor;
import java.nio.ByteBuffer;
import java.util.Objects;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

/**
 * {@code :voxelc-adapter} runtime {@link BlockCompressor} implementation backed by {@code
 * at.yawk.lz4:lz4-java}, keeping {@code :voxelc-lod} 100% free of {@code net.jpountz.lz4}.
 */
public final class Lz4BlockCompressor implements BlockCompressor {

    private static final LZ4Factory LZ4 = LZ4Factory.fastestInstance();
    private static final Lz4BlockCompressor FAST =
            new Lz4BlockCompressor(LZ4.fastCompressor(), LZ4.safeDecompressor());
    private static final Lz4BlockCompressor HC6 =
            new Lz4BlockCompressor(LZ4.highCompressor(6), LZ4.safeDecompressor());

    private final LZ4Compressor compressor;
    private final LZ4SafeDecompressor decompressor;

    private Lz4BlockCompressor(LZ4Compressor compressor, LZ4SafeDecompressor decompressor) {
        this.compressor = Objects.requireNonNull(compressor, "compressor");
        this.decompressor = Objects.requireNonNull(decompressor, "decompressor");
    }

    /** Live interactive LZ4-fast compressor + safe decompressor. */
    public static Lz4BlockCompressor fast() {
        return FAST;
    }

    /** Offline pre-baker LZ4 HC-6 compressor + safe decompressor. */
    public static Lz4BlockCompressor hc6() {
        return HC6;
    }

    @Override
    public int compress(
            ByteBuffer src, int srcOff, int srcLen, ByteBuffer dst, int dstOff, int maxDstLen) {
        return compressor.compress(src, srcOff, srcLen, dst, dstOff, maxDstLen);
    }

    @Override
    public int decompress(
            ByteBuffer src, int srcOff, int srcLen, ByteBuffer dst, int dstOff, int maxDstLen) {
        return decompressor.decompress(src, srcOff, srcLen, dst, dstOff, maxDstLen);
    }

    @Override
    public int maxCompressedLength(int inputLength) {
        return compressor.maxCompressedLength(inputLength);
    }

    @Override
    public int compress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int maxDstLen) {
        return compressor.compress(src, srcOff, srcLen, dst, dstOff, maxDstLen);
    }

    @Override
    public int decompress(
            byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int maxDstLen) {
        return decompressor.decompress(src, srcOff, srcLen, dst, dstOff, maxDstLen);
    }

    /**
     * {@link java.util.ServiceLoader} provider exposing {@link Lz4BlockCompressor} to {@code
     * :voxelc-lod}.
     */
    public static final class ServiceProvider implements BlockCompressor.Provider {
        @Override
        public BlockCompressor fastCompressor() {
            return FAST;
        }

        @Override
        public BlockCompressor highCompressor() {
            return HC6;
        }
    }
}
