package dev.voxelc.lod;

import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * Pure byte-level binary framing and file-naming SSOT for {@code .vclod5} ({@code pyramid_v5})
 * append-segment records shared between {@code VclodPyramidDiskStore} (runtime writer/reader in
 * {@code voxelc-lod}) and {@code VclodPackReader} (offline analyzer in {@code voxelc-debug-core}).
 *
 * <p>Record layout ({@code 48 + compLen} bytes):
 *
 * <pre>
 *   [0..4)              u32 RECORD_MAGIC ("V5RC")  -- committed LAST after releaseFence()
 *   [4..12)             i64 pageKey
 *   [12..16)            u32 compLen
 *   [16..44)            28 B VclodV5Codec page header
 *   [44..44+compLen)    LZ4/SPI compressed payload
 *   [44+compLen..+4)    u32 trailing CRC32 over [4 .. 44+compLen)
 * </pre>
 */
public final class VclodV5SegmentFormat {

    /** 4-byte append-segment record magic ({@code "V5RC"}). */
    public static final int RECORD_MAGIC = 0x56355243;

    /** 16-byte record prefix: {@code u32 magic | i64 pageKey | u32 compLen}. */
    public static final int RECORD_PREFIX_BYTES = 16;

    /** Minimum record header footprint ({@code 16 B prefix + 28 B v5 page header = 44 B}). */
    public static final int RECORD_HEADER_TOTAL_BYTES =
            RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES;

    /** Trailing 4-byte CRC32 covering {@code [4 .. RECORD_HEADER_TOTAL_BYTES + compLen)}. */
    public static final int RECORD_TRAILER_BYTES = 4;

    /** First geometry epoch whose append-segment records include the 4-byte trailing CRC32. */
    public static final int TRAILER_CRC_MIN_GEOMETRY_EPOCH = 5;

    /** Canonical append-segment filename prefix. */
    public static final String PACK_FILE_PREFIX = "pack_";

    /** Canonical append-segment filename suffix. */
    public static final String PACK_FILE_SUFFIX = ".vclod5";

    private VclodV5SegmentFormat() {}

    /** Validated 16-byte append-segment record prefix. */
    public record RecordPrefix(long pageKey, int compressedLen, long totalRecordBytes) {}

    /** Formats the canonical zero-padded append-segment filename ({@code pack_0000.vclod5}). */
    public static String packFileName(int segmentId) {
        if (segmentId < 0) {
            throw new IllegalArgumentException("segmentId must be >= 0, got " + segmentId);
        }
        return String.format(
                Locale.ROOT, "%s%04d%s", PACK_FILE_PREFIX, segmentId, PACK_FILE_SUFFIX);
    }

    /** Returns {@code true} when {@code fileName} matches {@code pack_*.vclod5}. */
    public static boolean isPackFileName(String fileName) {
        return fileName != null
                && fileName.startsWith(PACK_FILE_PREFIX)
                && fileName.endsWith(PACK_FILE_SUFFIX);
    }

    /**
     * Parses the non-negative numeric segment ID from {@code pack_NNNN.vclod5}, or {@code
     * fallbackId}.
     */
    public static int parseSegmentId(String fileName, int fallbackId) {
        if (!isPackFileName(fileName)) {
            return fallbackId;
        }
        String digits =
                fileName.substring(
                        PACK_FILE_PREFIX.length(), fileName.length() - PACK_FILE_SUFFIX.length());
        try {
            int parsed = Integer.parseInt(digits);
            return parsed >= 0 ? parsed : fallbackId;
        } catch (NumberFormatException _) {
            return fallbackId;
        }
    }

    /**
     * Computes total on-disk record bytes ({@code 16 B prefix + 28 B header + compLen + 4 B
     * trailing CRC32}).
     */
    public static long totalRecordBytes(int compressedLen) {
        return (long) RECORD_HEADER_TOTAL_BYTES + compressedLen + RECORD_TRAILER_BYTES;
    }

    /**
     * Writes the little-endian 16-byte {@code "V5RC"} record prefix at {@code offset} in {@code
     * dst}.
     */
    public static void writeRecordPrefix(
            ByteBuffer dst, int offset, long pageKey, int compressedLen) {
        writePrefixInternal(dst, offset, RECORD_MAGIC, pageKey, compressedLen);
    }

    /**
     * Writes {@code (0 placeholder magic, pageKey, compressedLen)} at {@code offset} so readers on
     * a crashed segment never observe {@link #RECORD_MAGIC} before payload and trailing CRC32 land.
     */
    public static void writeDeferredPrefixMetadata(
            ByteBuffer dst, int offset, long pageKey, int compressedLen) {
        writePrefixInternal(dst, offset, 0, pageKey, compressedLen);
    }

    /**
     * Executes {@link VarHandle#releaseFence()} and writes the 4-byte {@link #RECORD_MAGIC} commit
     * tag at {@code recordOffset} LAST after header, payload, and trailing CRC32 are written.
     */
    public static void commitRecordMagic(ByteBuffer dst, int recordOffset) {
        Objects.requireNonNull(dst, "dst");
        VarHandle.releaseFence();
        ByteOrder prev = dst.order();
        dst.order(ByteOrder.LITTLE_ENDIAN);
        try {
            dst.putInt(recordOffset, RECORD_MAGIC);
        } finally {
            dst.order(prev);
        }
    }

    /**
     * Computes the trailing CRC32 over {@code buf[recordOffset + 4 .. recordOffset + 44 +
     * compressedLen)}.
     */
    public static int computeRecordTrailerCrc32(
            ByteBuffer buf, int recordOffset, int compressedLen, CRC32 crc) {
        Objects.requireNonNull(buf, "buf");
        CRC32 calculator = crc != null ? crc : new CRC32();
        if (compressedLen <= 0) {
            throw new IllegalArgumentException("compressedLen must be > 0, got " + compressedLen);
        }
        int start = recordOffset + 4;
        int len = (RECORD_HEADER_TOTAL_BYTES - 4) + compressedLen;
        return VclodV5Codec.computeCrc32(buf, start, len, calculator);
    }

    /**
     * Computes the trailing CRC32 over {@code buf[recordOffset + 4 .. recordOffset + 44 +
     * compressedLen)}.
     */
    public static int computeRecordTrailerCrc32(
            ByteBuffer buf, int recordOffset, int compressedLen) {
        return computeRecordTrailerCrc32(buf, recordOffset, compressedLen, new CRC32());
    }

    /**
     * Writes the 4-byte trailing CRC32 at {@code recordOffset + RECORD_HEADER_TOTAL_BYTES +
     * compressedLen}.
     */
    public static void writeRecordTrailerCrc32(
            ByteBuffer dst, int recordOffset, int compressedLen, int trailerCrc32) {
        Objects.requireNonNull(dst, "dst");
        if (compressedLen <= 0) {
            throw new IllegalArgumentException("compressedLen must be > 0, got " + compressedLen);
        }
        ByteOrder prev = dst.order();
        dst.order(ByteOrder.LITTLE_ENDIAN);
        try {
            dst.putInt(recordOffset + RECORD_HEADER_TOTAL_BYTES + compressedLen, trailerCrc32);
        } finally {
            dst.order(prev);
        }
    }

    /**
     * Verifies the 4-byte trailing CRC32 of a record starting at {@code recordOffset} inside {@code
     * src}. Returns {@code false} if truncated or corrupted.
     */
    public static boolean verifyRecordTrailerCrc32(
            ByteBuffer src, int recordOffset, int compressedLen, CRC32 crc) {
        if (src == null || recordOffset < 0 || compressedLen <= 0) {
            return false;
        }
        CRC32 calculator = crc != null ? crc : new CRC32();
        long total = totalRecordBytes(compressedLen);
        if ((long) src.limit() - recordOffset < total) {
            return false;
        }
        int actual = computeRecordTrailerCrc32(src, recordOffset, compressedLen, calculator);
        ByteOrder prev = src.order();
        src.order(ByteOrder.LITTLE_ENDIAN);
        try {
            int expected = src.getInt(recordOffset + RECORD_HEADER_TOTAL_BYTES + compressedLen);
            return actual == expected;
        } finally {
            src.order(prev);
        }
    }

    /** Convenience overload verifying trailing CRC32 without a caller-owned {@link CRC32}. */
    public static boolean verifyRecordTrailerCrc32(
            ByteBuffer src, int recordOffset, int compressedLen) {
        return verifyRecordTrailerCrc32(src, recordOffset, compressedLen, new CRC32());
    }

    /**
     * Reads and validates a 16-byte {@code "V5RC"} record prefix from {@code src} at {@code
     * offset}. Returns {@code null} when magic mismatches, {@code compressedLen <= 0}, or buffer is
     * truncated.
     */
    public static RecordPrefix readRecordPrefix(ByteBuffer src, int offset) {
        if (src == null || offset < 0 || src.limit() - offset < RECORD_PREFIX_BYTES) {
            return null;
        }
        ByteOrder prev = src.order();
        src.order(ByteOrder.LITTLE_ENDIAN);
        try {
            if (src.getInt(offset) != RECORD_MAGIC) {
                return null;
            }
            long pageKey = src.getLong(offset + 4);
            int compLen = src.getInt(offset + 12);
            if (compLen <= 0) {
                return null;
            }
            return new RecordPrefix(pageKey, compLen, totalRecordBytes(compLen));
        } finally {
            src.order(prev);
        }
    }

    private static void writePrefixInternal(
            ByteBuffer dst, int offset, int magic, long pageKey, int compressedLen) {
        Objects.requireNonNull(dst, "dst");
        if (compressedLen <= 0) {
            throw new IllegalArgumentException("compressedLen must be > 0, got " + compressedLen);
        }
        ByteOrder prev = dst.order();
        dst.order(ByteOrder.LITTLE_ENDIAN);
        try {
            dst.putInt(offset, magic);
            dst.putLong(offset + 4, pageKey);
            dst.putInt(offset + 12, compressedLen);
        } finally {
            dst.order(prev);
        }
    }
}
