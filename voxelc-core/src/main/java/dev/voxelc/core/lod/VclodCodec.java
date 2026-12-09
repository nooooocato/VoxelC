package dev.voxelc.core.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * Pure-Java binary codec and standard LZ4 block compressor/decompressor for {@code .vclod}
 * Clipmap LOD region files ({@code FR-5}).
 *
 * <p>Strictly pure-memory (zero {@code java.nio.file.Files} disk I/O in {@code voxelc-core},
 * honoring {@code [DEC-20261208-01]}). Physical file persistence and 4-layer SSD wear protection
 * live at the {@code voxelc-adapter} I/O edge in {@code VclodRegionDiskCache}.
 */
public final class VclodCodec {

    /** 4-byte ASCII magic header {@code "VCLD"}. */
    public static final int MAGIC = 0x56434C44;

    /** Current binary schema version (v2 invalidates pre-fix LOD caches). */
    public static final int FORMAT_VERSION = 2;

    /** Header byte size: magic(4) + version(4) + entryCount(4) + rawLen(4) + crc32(4) = 20 bytes. */
    public static final int HEADER_BYTES = 20;

    /** Per-entry fixed header bytes inside uncompressed stream: key(8)+lod(1)+light(1)+vis(2)+qLen(4)+pLen(4). */
    private static final int ENTRY_HEADER_BYTES = 20;

    private static final int MAX_DECODED_BYTES = 64 * 1024 * 1024;
    private static final int LZ4_MIN_MATCH = 4;
    private static final int LZ4_HASH_LOG = 14;
    private static final int LZ4_HASH_SIZE = 1 << LZ4_HASH_LOG;
    private static final int LZ4_MAX_DISTANCE = 65_535;

    private VclodCodec() {
    }

    /** Single cached Clipmap LOD section payload inside a {@code .vclod} region archive. */
    public record RegionEntry(
            long sectionKey,
            byte lodLevel,
            short visibilityMask,
            byte uniformLight,
            int[] packedVoxelQuads,
            int[] biomePalette
    ) {
        public RegionEntry {
            packedVoxelQuads = packedVoxelQuads != null ? packedVoxelQuads : new int[0];
            biomePalette = biomePalette != null ? biomePalette : new int[0];
        }

        public int rawByteEstimate() {
            return ENTRY_HEADER_BYTES + packedVoxelQuads.length * 4 + biomePalette.length * 4;
        }
    }

    /** Computes standard LZ4 worst-case compressed output size {@code srcLen + srcLen / 255 + 16}. */
    public static int maxCompressedLength(int srcLen) {
        if (srcLen < 0) {
            throw new IllegalArgumentException("Negative srcLen: " + srcLen);
        }
        long bound = (long) srcLen + ((long) srcLen / 255L) + 16L;
        if (bound > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("Input too large for LZ4 block: " + srcLen);
        }
        return (int) bound;
    }

    /** Encodes a region's entries into a CRC32-checked LZ4-compressed {@code .vclod} byte array. */
    public static byte[] encodeRegion(List<RegionEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        long rawSizeLong = 0L;
        for (RegionEntry e : entries) {
            rawSizeLong += ENTRY_HEADER_BYTES
                    + (long) e.packedVoxelQuads().length * 4L
                    + (long) e.biomePalette().length * 4L;
        }
        if (rawSizeLong > MAX_DECODED_BYTES) {
            throw new IllegalArgumentException(".vclod region exceeds 64 MiB limit: " + rawSizeLong);
        }
        ByteBuffer raw = ByteBuffer.allocate((int) rawSizeLong).order(ByteOrder.LITTLE_ENDIAN);
        for (RegionEntry e : entries) {
            raw.putLong(e.sectionKey());
            raw.put(e.lodLevel());
            raw.put(e.uniformLight());
            raw.putShort(e.visibilityMask());
            raw.putInt(e.packedVoxelQuads().length);
            raw.putInt(e.biomePalette().length);
            for (int w : e.packedVoxelQuads()) {
                raw.putInt(w);
            }
            for (int c : e.biomePalette()) {
                raw.putInt(c);
            }
        }
        byte[] rawBytes = raw.array();
        byte[] compressed = lz4Compress(rawBytes);

        int crcValue = contentCrc32(rawBytes);
        ByteBuffer out = ByteBuffer.allocate(HEADER_BYTES + compressed.length).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(MAGIC);
        out.putInt(FORMAT_VERSION);
        out.putInt(entries.size());
        out.putInt(rawBytes.length);
        out.putInt(crcValue);
        out.put(compressed);
        return out.array();
    }

    /**
     * Decodes a {@code .vclod} byte array, verifying magic, version, LZ4 length, entry framing,
     * and CRC32. Always throws {@link IllegalArgumentException} on any corruption or truncation.
     */
    public static List<RegionEntry> decodeRegion(byte[] archiveBytes) {
        if (archiveBytes == null || archiveBytes.length < HEADER_BYTES) {
            throw new IllegalArgumentException("Truncated .vclod archive");
        }
        ByteBuffer in = ByteBuffer.wrap(archiveBytes).order(ByteOrder.LITTLE_ENDIAN);
        int magic = in.getInt();
        int version = in.getInt();
        int entryCount = in.getInt();
        int rawLen = in.getInt();
        int expectedCrc = in.getInt();
        if (magic != MAGIC) {
            throw new IllegalArgumentException("Invalid .vclod magic: 0x" + Integer.toHexString(magic));
        }
        if (version != FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported .vclod version: " + version);
        }
        if (entryCount < 0 || rawLen < 0 || rawLen > MAX_DECODED_BYTES
                || (long) entryCount * ENTRY_HEADER_BYTES > rawLen) {
            throw new IllegalArgumentException("Invalid .vclod header counts");
        }
        byte[] compressed = Arrays.copyOfRange(archiveBytes, HEADER_BYTES, archiveBytes.length);
        byte[] rawBytes = lz4Decompress(compressed, rawLen);

        if (contentCrc32(rawBytes) != expectedCrc) {
            throw new IllegalArgumentException(".vclod CRC32 mismatch");
        }

        ByteBuffer buf = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN);
        List<RegionEntry> result = new ArrayList<>(entryCount);
        for (int i = 0; i < entryCount; i++) {
            if (buf.remaining() < ENTRY_HEADER_BYTES) {
                throw new IllegalArgumentException("Truncated .vclod entry header at index " + i);
            }
            long key = buf.getLong();
            byte lod = buf.get();
            byte uniformLight = buf.get();
            short visMask = buf.getShort();
            int quadIntLen = buf.getInt();
            int palLen = buf.getInt();
            long payloadBytes = ((long) quadIntLen + (long) palLen) * 4L;
            if (quadIntLen < 0 || palLen < 0 || payloadBytes > buf.remaining()) {
                throw new IllegalArgumentException("Corrupted .vclod entry lengths");
            }
            int[] quads = new int[quadIntLen];
            for (int q = 0; q < quadIntLen; q++) {
                quads[q] = buf.getInt();
            }
            int[] pal = new int[palLen];
            for (int p = 0; p < palLen; p++) {
                pal[p] = buf.getInt();
            }
            result.add(new RegionEntry(key, lod, visMask, uniformLight, quads, pal));
        }
        return result;
    }

    /** Computes a deterministic 32-bit CRC content hash for Layer-4 skip-unchanged SSD protection. */
    public static int contentCrc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return (int) crc.getValue();
    }

    /** Pure-Java standard LZ4 block compressor using the exact {@code srcLen + srcLen / 255 + 16} bound. */
    public static byte[] lz4Compress(byte[] src) {
        Objects.requireNonNull(src, "src");
        int srcLen = src.length;
        if (srcLen == 0) {
            return new byte[0];
        }
        byte[] dst = new byte[maxCompressedLength(srcLen)];
        int[] hashTable = new int[LZ4_HASH_SIZE];
        Arrays.fill(hashTable, -1);

        int anchor = 0;
        int ip = 0;
        int op = 0;
        int mflimit = srcLen - 12;
        int matchLimit = srcLen - 5;

        while (ip <= mflimit) {
            int seq = readIntLE(src, ip);
            int h = hash4(seq);
            int ref = hashTable[h];
            hashTable[h] = ip;

            if (ref < 0 || (ip - ref) > LZ4_MAX_DISTANCE || readIntLE(src, ref) != seq) {
                ip++;
                continue;
            }

            int litLen = ip - anchor;
            int tokenPos = op++;
            dst[tokenPos] = (byte) (Math.min(litLen, 15) << 4);
            if (litLen >= 15) {
                op = writeExtendedLength(dst, op, litLen - 15);
            }
            System.arraycopy(src, anchor, dst, op, litLen);
            op += litLen;

            int offset = ip - ref;
            dst[op++] = (byte) offset;
            dst[op++] = (byte) (offset >>> 8);

            int matchLen = LZ4_MIN_MATCH;
            while (ip + matchLen < matchLimit && src[ref + matchLen] == src[ip + matchLen]) {
                matchLen++;
            }
            int extraMatch = matchLen - LZ4_MIN_MATCH;
            dst[tokenPos] = (byte) ((dst[tokenPos] & 0xF0) | Math.min(extraMatch, 15));
            if (extraMatch >= 15) {
                op = writeExtendedLength(dst, op, extraMatch - 15);
            }
            ip += matchLen;
            anchor = ip;
        }

        // Emit final literals
        int lastLit = srcLen - anchor;
        int tokenPos = op++;
        dst[tokenPos] = (byte) (Math.min(lastLit, 15) << 4);
        if (lastLit >= 15) {
            op = writeExtendedLength(dst, op, lastLit - 15);
        }
        System.arraycopy(src, anchor, dst, op, lastLit);
        op += lastLit;
        return Arrays.copyOf(dst, op);
    }

    /** Pure-Java standard LZ4 block decompressor with overflow-safe bounds checks. */
    public static byte[] lz4Decompress(byte[] src, int expectedUncompressedLen) {
        Objects.requireNonNull(src, "src");
        if (expectedUncompressedLen < 0 || expectedUncompressedLen > MAX_DECODED_BYTES) {
            throw new IllegalArgumentException("Invalid uncompressed length: " + expectedUncompressedLen);
        }
        if (expectedUncompressedLen == 0) {
            if (src.length != 0) {
                throw new IllegalArgumentException("Non-empty LZ4 stream for 0-byte output");
            }
            return new byte[0];
        }
        byte[] dst = new byte[expectedUncompressedLen];
        int ip = 0;
        int op = 0;
        int srcLen = src.length;

        while (ip < srcLen) {
            int token = src[ip++] & 0xFF;
            int litLen = token >>> 4;
            if (litLen == 15) {
                int b;
                do {
                    if (ip >= srcLen) {
                        throw new IllegalArgumentException("Truncated LZ4 literal length");
                    }
                    b = src[ip++] & 0xFF;
                    if (litLen > expectedUncompressedLen - op - b) {
                        throw new IllegalArgumentException("LZ4 literal length overflow");
                    }
                    litLen += b;
                } while (b == 255);
            }
            if (litLen > srcLen - ip || litLen > expectedUncompressedLen - op) {
                throw new IllegalArgumentException("LZ4 literal overflow");
            }
            System.arraycopy(src, ip, dst, op, litLen);
            ip += litLen;
            op += litLen;

            if (ip >= srcLen) {
                break;
            }
            if (srcLen - ip < 2) {
                throw new IllegalArgumentException("Truncated LZ4 match offset");
            }
            int offset = (src[ip++] & 0xFF) | ((src[ip++] & 0xFF) << 8);
            if (offset <= 0 || offset > op) {
                throw new IllegalArgumentException("Invalid LZ4 match offset: " + offset);
            }
            int matchLen = (token & 0xF) + LZ4_MIN_MATCH;
            if ((token & 0xF) == 15) {
                int b;
                do {
                    if (ip >= srcLen) {
                        throw new IllegalArgumentException("Truncated LZ4 match length");
                    }
                    b = src[ip++] & 0xFF;
                    if (matchLen > expectedUncompressedLen - op - b) {
                        throw new IllegalArgumentException("LZ4 match length overflow");
                    }
                    matchLen += b;
                } while (b == 255);
            }
            if (matchLen > expectedUncompressedLen - op) {
                throw new IllegalArgumentException("LZ4 match overflow");
            }
            int matchPos = op - offset;
            for (int i = 0; i < matchLen; i++) {
                dst[op++] = dst[matchPos + i];
            }
        }
        if (op != expectedUncompressedLen) {
            throw new IllegalArgumentException(
                    "LZ4 uncompressed size mismatch: expected " + expectedUncompressedLen + ", got " + op);
        }
        return dst;
    }

    private static int readIntLE(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static int hash4(int seq) {
        return (seq * 0x9E3779B1) >>> (32 - LZ4_HASH_LOG);
    }

    private static int writeExtendedLength(byte[] dst, int op, int remaining) {
        int rem = remaining;
        while (rem >= 255) {
            dst[op++] = (byte) 255;
            rem -= 255;
        }
        dst[op++] = (byte) rem;
        return op;
    }
}
