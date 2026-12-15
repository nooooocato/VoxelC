package dev.voxelc.lod.storage;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.CRC32;

/**
 * Pure stateless record framing, magic-last commit, and trailing-CRC32 recovery scanner for
 * {@link VclodPyramidDiskStore} append segments.
 */
final class VclodSegmentRecordIo {

    private VclodSegmentRecordIo() {
    }

    @FunctionalInterface
    interface IndexedRecordConsumer {
        void onValidRecord(
                long pageKey,
                long recordOffset,
                int compressedLen,
                VclodV5Codec.PageHeader header);
    }

    record ScanResult(long validEndOffset, boolean hasNonZeroTail) {
    }

    /**
     * Writes payload + 28B v5 header + {@code (pageKey, compLen)} + 4B trailing CRC32 first,
     * executes {@link VarHandle#releaseFence()}, and commits {@code "V5RC"} magic LAST.
     */
    static void writeCommittedRecord(
            MemorySegment seg,
            long recOff,
            long pageKey,
            int compLen,
            int geometryEpoch,
            long opticalPolicyHash,
            int entryCount,
            int rawLen,
            int rawCrc32,
            ByteBuffer compressedPayload,
            CRC32 crcScratch) {
        long totalRecordBytes = VclodV5SegmentFormat.totalRecordBytes(compLen);
        ByteBuffer segView = seg.asSlice(recOff, totalRecordBytes)
                .asByteBuffer()
                .order(ByteOrder.LITTLE_ENDIAN);
        VclodV5SegmentFormat.writeDeferredPrefixMetadata(segView, 0, pageKey, compLen);
        VclodV5Codec.writeHeader(
                segView, VclodV5SegmentFormat.RECORD_PREFIX_BYTES,
                geometryEpoch, opticalPolicyHash, entryCount, rawLen, rawCrc32);
        segView.position(VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES);
        segView.put(compressedPayload);
        int trailerCrc = VclodV5SegmentFormat.computeRecordTrailerCrc32(segView, 0, compLen, crcScratch);
        VclodV5SegmentFormat.writeRecordTrailerCrc32(segView, 0, compLen, trailerCrc);
        VclodV5SegmentFormat.commitRecordMagic(segView, 0);
    }

    /**
     * Writes a pre-encoded {@code 28 B v5 header + compressed payload} record with magic-last commit
     * and trailing CRC32.
     */
    static void writeCommittedPreEncodedRecord(
            MemorySegment seg,
            long recOff,
            long pageKey,
            int compLen,
            byte[] v5HeaderAndCompressedPayload,
            CRC32 crcScratch) {
        long totalRecordBytes = VclodV5SegmentFormat.totalRecordBytes(compLen);
        ByteBuffer segView = seg.asSlice(recOff, totalRecordBytes)
                .asByteBuffer()
                .order(ByteOrder.LITTLE_ENDIAN);
        VclodV5SegmentFormat.writeDeferredPrefixMetadata(segView, 0, pageKey, compLen);
        segView.position(VclodV5SegmentFormat.RECORD_PREFIX_BYTES);
        segView.put(v5HeaderAndCompressedPayload);
        int trailerCrc = VclodV5SegmentFormat.computeRecordTrailerCrc32(segView, 0, compLen, crcScratch);
        VclodV5SegmentFormat.writeRecordTrailerCrc32(segView, 0, compLen, trailerCrc);
        VclodV5SegmentFormat.commitRecordMagic(segView, 0);
    }

    /** Copies a live record during segment compaction while preserving magic-last commit semantics. */
    static void copyRecordMagicLast(
            MemorySegment srcSeg,
            long srcOff,
            MemorySegment dstSeg,
            long dstOff,
            long totalRecordBytes) {
        dstSeg.set(ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN), dstOff, 0);
        MemorySegment.copy(srcSeg, srcOff + 4L, dstSeg, dstOff + 4L, totalRecordBytes - 4L);
        VarHandle.releaseFence();
        dstSeg.set(
                ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN),
                dstOff,
                VclodV5SegmentFormat.RECORD_MAGIC);
    }

    /**
     * Scans a mapped segment from offset {@code 0}, verifying both magic and trailing CRC32 per
     * record, and cleanly halting at the first partial, uncommitted, or corrupt tail record.
     */
    static ScanResult scanAndVerifySegment(
            MemorySegment segment,
            long fileSize,
            int expectedGeometryEpoch,
            long expectedOpticalPolicyHash,
            IndexedRecordConsumer consumer) {
        CRC32 crc = new CRC32();
        long off = 0L;
        while (off + VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES <= fileSize) {
            ByteBuffer prefixBuf = segment.asSlice(off, VclodV5SegmentFormat.RECORD_PREFIX_BYTES)
                    .asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
            VclodV5SegmentFormat.RecordPrefix prefix = VclodV5SegmentFormat.readRecordPrefix(prefixBuf, 0);
            if (prefix == null || off + prefix.totalRecordBytes() > fileSize) {
                break;
            }
            ByteBuffer recSlice = segment.asSlice(off, prefix.totalRecordBytes())
                    .asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
            if (!VclodV5SegmentFormat.verifyRecordTrailerCrc32(recSlice, 0, prefix.compressedLen(), crc)) {
                break;
            }
            VclodV5Codec.PageHeader parsed = VclodV5Codec.parseAndValidateHeader(
                    recSlice, VclodV5SegmentFormat.RECORD_PREFIX_BYTES,
                    expectedGeometryEpoch, expectedOpticalPolicyHash);
            if (parsed.status() == VclodV5Codec.HeaderStatus.INVALID_HEADER) {
                break;
            }
            consumer.onValidRecord(prefix.pageKey(), off, prefix.compressedLen(), parsed);
            off += prefix.totalRecordBytes();
        }
        boolean hasNonZeroTail = detectNonZeroTail(segment, off, fileSize);
        return new ScanResult(off, hasNonZeroTail);
    }

    private static boolean detectNonZeroTail(MemorySegment segment, long off, long fileSize) {
        long checkEnd = Math.min(fileSize, off + 64L);
        for (long p = off; p < checkEnd; p++) {
            if (segment.get(ValueLayout.JAVA_BYTE, p) != 0) {
                return true;
            }
        }
        return false;
    }
}
