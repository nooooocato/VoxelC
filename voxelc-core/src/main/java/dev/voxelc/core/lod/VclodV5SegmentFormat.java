package dev.voxelc.core.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure byte-level binary framing and file-naming SSOT for {@code .vclod5} ({@code pyramid_v5})
 * append-segment records shared between {@code VclodPyramidDiskStore} (runtime writer/reader in
 * {@code voxelc-adapter}) and {@code VclodPackReader} (offline analyzer in {@code voxelc-debug-core}).
 *
 * <p>Strictly zero {@code java.nio.file.Files} I/O so {@code voxelc-core} remains a pure kernel.
 */
public final class VclodV5SegmentFormat {

    /** 4-byte append-segment record magic ({@code "V5RC"}). */
    public static final int RECORD_MAGIC = 0x56355243;
    /** 16-byte record prefix: {@code u32 magic | i64 pageKey | u32 compLen}. */
    public static final int RECORD_PREFIX_BYTES = 16;
    /** Minimum record header footprint ({@code 16 B prefix + 28 B v5 page header = 44 B}). */
    public static final int RECORD_HEADER_TOTAL_BYTES = RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES;
    /** Canonical append-segment filename prefix. */
    public static final String PACK_FILE_PREFIX = "pack_";
    /** Canonical append-segment filename suffix. */
    public static final String PACK_FILE_SUFFIX = ".vclod5";

    private VclodV5SegmentFormat() {
    }

    /** Validated 16-byte append-segment record prefix. */
    public record RecordPrefix(long pageKey, int compressedLen, long totalRecordBytes) {
    }

    /** Formats the canonical zero-padded append-segment filename ({@code pack_0000.vclod5}). */
    public static String packFileName(int segmentId) {
        if (segmentId < 0) {
            throw new IllegalArgumentException("segmentId must be >= 0, got " + segmentId);
        }
        return String.format(Locale.ROOT, "%s%04d%s", PACK_FILE_PREFIX, segmentId, PACK_FILE_SUFFIX);
    }

    /** Returns {@code true} when {@code fileName} matches {@code pack_*.vclod5}. */
    public static boolean isPackFileName(String fileName) {
        return fileName != null
                && fileName.startsWith(PACK_FILE_PREFIX)
                && fileName.endsWith(PACK_FILE_SUFFIX);
    }

    /** Parses the non-negative numeric segment ID from {@code pack_NNNN.vclod5}, or {@code fallbackId}. */
    public static int parseSegmentId(String fileName, int fallbackId) {
        if (!isPackFileName(fileName)) {
            return fallbackId;
        }
        String digits = fileName.substring(
                PACK_FILE_PREFIX.length(),
                fileName.length() - PACK_FILE_SUFFIX.length());
        try {
            int parsed = Integer.parseInt(digits);
            return parsed >= 0 ? parsed : fallbackId;
        } catch (NumberFormatException _) {
            return fallbackId;
        }
    }

    /** Computes the total on-disk record byte size ({@code 16 B prefix + 28 B header + compLen}). */
    public static long totalRecordBytes(int compressedLen) {
        return (long) RECORD_HEADER_TOTAL_BYTES + compressedLen;
    }

    /** Writes the little-endian 16-byte {@code "V5RC"} record prefix at {@code offset} in {@code dst}. */
    public static void writeRecordPrefix(ByteBuffer dst, int offset, long pageKey, int compressedLen) {
        Objects.requireNonNull(dst, "dst");
        if (compressedLen <= 0) {
            throw new IllegalArgumentException("compressedLen must be > 0, got " + compressedLen);
        }
        ByteOrder prev = dst.order();
        dst.order(ByteOrder.LITTLE_ENDIAN);
        try {
            dst.putInt(offset, RECORD_MAGIC);
            dst.putLong(offset + 4, pageKey);
            dst.putInt(offset + 12, compressedLen);
        } finally {
            dst.order(prev);
        }
    }

    /**
     * Reads and validates a 16-byte {@code "V5RC"} record prefix from {@code src} at {@code offset}.
     * Returns {@code null} when magic mismatches, {@code compressedLen <= 0}, or buffer is truncated.
     */
    public static RecordPrefix readRecordPrefix(ByteBuffer src, int offset) {
        if (src == null || offset < 0 || src.capacity() - offset < RECORD_PREFIX_BYTES) {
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
}
