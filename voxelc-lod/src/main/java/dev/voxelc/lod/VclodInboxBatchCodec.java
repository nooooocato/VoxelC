package dev.voxelc.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * Pure-Java binary codec for immutable {@code .vclod-inbox} batch files produced by the isolated
 * child-JVM {@code .mca} baker and adopted strictly by the Game JVM IO thread (Track {@code U3}
 * {@code FR-5}, zero disk I/O in {@code voxelc-core}).
 *
 * <p>Each immutable inbox file wraps one or more pre-encoded {@link VclodV5Codec} page payloads
 * ({@code 28 B v5 header + LZ4 compressed bytes}) inside a CRC32-checked envelope so the Game JVM
 * IO thread validates {@code geometryEpoch} and CRC32 and appends straight into its single-writer
 * FFM-mapped {@code VclodPyramidDiskStore} segments with zero Windows {@code
 * ERROR_USER_MAPPED_FILE}.
 */
public final class VclodInboxBatchCodec {

    /** 4-byte ASCII magic header {@code "VCIB"}. */
    public static final int MAGIC = 0x56434942;

    /** Inbox envelope schema version. */
    public static final int FORMAT_VERSION = 1;

    /** Fixed envelope header size in bytes (32 B). */
    public static final int HEADER_BYTES = 32;

    /**
     * Per-page sub-record prefix size in bytes (16 B: lod1 | flags3 | pageX4 | pageZ4 |
     * payloadLen4).
     */
    public static final int RECORD_PREFIX_BYTES = 16;

    /**
     * Sub-record flag bit indicating this page contains {@code fine1m} ({@code 1 m}) LOD 1 nodes.
     */
    public static final int RECORD_FLAG_HAS_FINE_1M = 1 << 8;

    private VclodInboxBatchCodec() {}

    /**
     * One pre-encoded {@code .vclod} v5 page ({@code 28 B v5 header + LZ4 compressed body}) inside
     * an inbox batch.
     */
    public record EncodedPageRecord(
            int lodLevel,
            int pageX,
            int pageZ,
            byte[] v5HeaderAndCompressedPayload,
            boolean containsFine1m) {
        public EncodedPageRecord(
                int lodLevel, int pageX, int pageZ, byte[] v5HeaderAndCompressedPayload) {
            this(lodLevel, pageX, pageZ, v5HeaderAndCompressedPayload, false);
        }

        public EncodedPageRecord {
            Objects.requireNonNull(v5HeaderAndCompressedPayload, "v5HeaderAndCompressedPayload");
            if (lodLevel < 1 || lodLevel > 4) {
                throw new IllegalArgumentException("Invalid inbox page lodLevel: " + lodLevel);
            }
            if (v5HeaderAndCompressedPayload.length < VclodV5Codec.HEADER_BYTES) {
                throw new IllegalArgumentException(
                        "v5 payload too short: " + v5HeaderAndCompressedPayload.length);
            }
        }
    }

    /** Decoded and CRC32-verified {@code .vclod-inbox} batch. */
    public record DecodedBatch(
            int geometryEpoch, long opticalPolicyHash, List<EncodedPageRecord> pages) {}

    /**
     * Encodes a list of pre-compressed v5 page records into an immutable CRC32-verified inbox byte
     * array.
     */
    public static byte[] encode(
            int geometryEpoch, long opticalPolicyHash, List<EncodedPageRecord> pages) {
        Objects.requireNonNull(pages, "pages");
        int bodyLen = 0;
        for (EncodedPageRecord rec : pages) {
            bodyLen += RECORD_PREFIX_BYTES + rec.v5HeaderAndCompressedPayload().length;
        }
        byte[] out = new byte[HEADER_BYTES + bodyLen];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        int pos = HEADER_BYTES;
        for (EncodedPageRecord rec : pages) {
            byte[] payload = rec.v5HeaderAndCompressedPayload();
            int lodAndFlags =
                    (rec.lodLevel() & 0xFF) | (rec.containsFine1m() ? RECORD_FLAG_HAS_FINE_1M : 0);
            buf.putInt(pos, lodAndFlags);
            buf.putInt(pos + 4, rec.pageX());
            buf.putInt(pos + 8, rec.pageZ());
            buf.putInt(pos + 12, payload.length);
            System.arraycopy(payload, 0, out, pos + RECORD_PREFIX_BYTES, payload.length);
            pos += RECORD_PREFIX_BYTES + payload.length;
        }
        CRC32 crc = new CRC32();
        crc.update(out, HEADER_BYTES, bodyLen);
        int crcVal = (int) crc.getValue();

        buf.putInt(0, MAGIC);
        buf.putShort(4, (short) FORMAT_VERSION);
        buf.putShort(6, (short) (geometryEpoch & 0xFFFF));
        buf.putLong(8, opticalPolicyHash);
        buf.putInt(16, pages.size());
        buf.putInt(20, bodyLen);
        buf.putInt(24, crcVal);
        buf.putInt(28, 0);
        return out;
    }

    /**
     * Decodes and validates a {@code .vclod-inbox} batch, hard-rejecting geometry-epoch or CRC32
     * mismatches.
     */
    public static DecodedBatch decode(byte[] bytes, int expectedGeometryEpoch) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length < HEADER_BYTES) {
            throw new IllegalArgumentException("Inbox batch too short: " + bytes.length);
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int magic = buf.getInt(0);
        if (magic != MAGIC) {
            throw new IllegalArgumentException(
                    "Invalid inbox magic: 0x" + Integer.toHexString(magic));
        }
        int version = buf.getShort(4) & 0xFFFF;
        if (version != FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported inbox version: " + version);
        }
        int geomEpoch = buf.getShort(6) & 0xFFFF;
        if (expectedGeometryEpoch >= 0 && geomEpoch != expectedGeometryEpoch) {
            throw new IllegalArgumentException(
                    "Inbox geometryEpoch mismatch: expected="
                            + expectedGeometryEpoch
                            + ", actual="
                            + geomEpoch);
        }
        long opticalHash = buf.getLong(8);
        int pageCount = buf.getInt(16);
        int bodyLen = buf.getInt(20);
        int expectedCrc = buf.getInt(24);
        if (pageCount < 0
                || bodyLen < 0
                || HEADER_BYTES + bodyLen != bytes.length
                || (long) pageCount * RECORD_PREFIX_BYTES > bodyLen) {
            throw new IllegalArgumentException(
                    "Inbox length mismatch: pageCount="
                            + pageCount
                            + ", declared="
                            + bodyLen
                            + ", actual="
                            + (bytes.length - HEADER_BYTES));
        }
        CRC32 crc = new CRC32();
        crc.update(bytes, HEADER_BYTES, bodyLen);
        if ((int) crc.getValue() != expectedCrc) {
            throw new IllegalArgumentException("Inbox batch CRC32 mismatch");
        }
        List<EncodedPageRecord> pages = new ArrayList<>(pageCount);
        int pos = HEADER_BYTES;
        int end = bytes.length;
        for (int i = 0; i < pageCount; i++) {
            if (pos + RECORD_PREFIX_BYTES > end) {
                throw new IllegalArgumentException("Truncated inbox record prefix at index " + i);
            }
            int lodAndFlags = buf.getInt(pos);
            int lod = lodAndFlags & 0xFF;
            boolean containsFine1m = (lodAndFlags & RECORD_FLAG_HAS_FINE_1M) != 0;
            int pageX = buf.getInt(pos + 4);
            int pageZ = buf.getInt(pos + 8);
            int payloadLen = buf.getInt(pos + 12);
            pos += RECORD_PREFIX_BYTES;
            if (payloadLen < VclodV5Codec.HEADER_BYTES || (long) pos + payloadLen > end) {
                throw new IllegalArgumentException("Invalid inbox payload length " + payloadLen);
            }
            byte[] payload = new byte[payloadLen];
            System.arraycopy(bytes, pos, payload, 0, payloadLen);
            pos += payloadLen;
            pages.add(new EncodedPageRecord(lod, pageX, pageZ, payload, containsFine1m));
        }
        return new DecodedBatch(geomEpoch, opticalHash, List.copyOf(pages));
    }
}
