package dev.voxelc.adapter.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.storage.BlockCompressor;
import dev.voxelc.lod.storage.BlockCompressors;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link Lz4BlockCompressor} (fast &amp; HC-6) and {@link BlockCompressors} ServiceLoader
 * discovery at the {@code :voxelc-adapter} runtime edge.
 */
final class Lz4BlockCompressorTest {

    @Test
    void fastAndHc6CompressorsRoundTripAndCrossDecompressDirectBuffers() {
        byte[] raw = new byte[4096];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) ((i >>> 4) ^ (i & 7));
        }

        BlockCompressor fast = Lz4BlockCompressor.fast();
        BlockCompressor hc6 = Lz4BlockCompressor.hc6();
        assertTrue(BlockCompressors.discoverFast() instanceof Lz4BlockCompressor);
        assertTrue(BlockCompressors.discoverHigh() instanceof Lz4BlockCompressor);

        ByteBuffer src = ByteBuffer.allocateDirect(raw.length);
        src.put(0, raw);
        ByteBuffer compFast = ByteBuffer.allocateDirect(fast.maxCompressedLength(raw.length));
        ByteBuffer compHc6 = ByteBuffer.allocateDirect(hc6.maxCompressedLength(raw.length));
        int fastLen = fast.compress(src, 0, raw.length, compFast, 0, compFast.capacity());
        int hc6Len = hc6.compress(src, 0, raw.length, compHc6, 0, compHc6.capacity());
        assertTrue(fastLen > 0 && hc6Len > 0 && hc6Len <= fastLen + 64);

        // Cross-decompress HC-6 output with fast's safe decompressor (identical LZ4 block wire
        // format).
        ByteBuffer out = ByteBuffer.allocateDirect(raw.length);
        int restored = fast.decompress(compHc6, 0, hc6Len, out, 0, raw.length);
        assertEquals(raw.length, restored);
        byte[] actual = new byte[raw.length];
        out.get(0, actual);
        assertArrayEquals(raw, actual);
    }
}
