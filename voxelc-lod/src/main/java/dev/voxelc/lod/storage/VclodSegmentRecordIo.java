package dev.voxelc.lod.storage;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

/**
 * Pure stateless record framing, magic-last commit, and trailing-CRC32 recovery scanner for {@link
 * VclodPyramidDiskStore} append segments.
 */
final class VclodSegmentRecordIo {

    private VclodSegmentRecordIo() {}

    @FunctionalInterface
    interface IndexedRecordConsumer {
        void onValidRecord(
                long pageKey, long recordOffset, int compressedLen, VclodV5Codec.PageHeader header);
    }

    record ScanResult(long validEndOffset, boolean hasNonZeroTail) {}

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
        ByteBuffer segView =
                seg.asSlice(recOff, totalRecordBytes).asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
        VclodV5SegmentFormat.writeDeferredPrefixMetadata(segView, 0, pageKey, compLen);
        VclodV5Codec.writeHeader(
                segView,
                VclodV5SegmentFormat.RECORD_PREFIX_BYTES,
                geometryEpoch,
                opticalPolicyHash,
                entryCount,
                rawLen,
                rawCrc32);
        segView.position(VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES);
        segView.put(compressedPayload);
        int trailerCrc =
                VclodV5SegmentFormat.computeRecordTrailerCrc32(segView, 0, compLen, crcScratch);
        VclodV5SegmentFormat.writeRecordTrailerCrc32(segView, 0, compLen, trailerCrc);
        VclodV5SegmentFormat.commitRecordMagic(segView, 0);
    }

    /**
     * Writes a pre-encoded {@code 28 B v5 header + compressed payload} record with magic-last
     * commit and trailing CRC32.
     */
    static void writeCommittedPreEncodedRecord(
            MemorySegment seg,
            long recOff,
            long pageKey,
            int compLen,
            byte[] v5HeaderAndCompressedPayload,
            CRC32 crcScratch) {
        long totalRecordBytes = VclodV5SegmentFormat.totalRecordBytes(compLen);
        ByteBuffer segView =
                seg.asSlice(recOff, totalRecordBytes).asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
        VclodV5SegmentFormat.writeDeferredPrefixMetadata(segView, 0, pageKey, compLen);
        segView.position(VclodV5SegmentFormat.RECORD_PREFIX_BYTES);
        segView.put(v5HeaderAndCompressedPayload);
        int trailerCrc =
                VclodV5SegmentFormat.computeRecordTrailerCrc32(segView, 0, compLen, crcScratch);
        VclodV5SegmentFormat.writeRecordTrailerCrc32(segView, 0, compLen, trailerCrc);
        VclodV5SegmentFormat.commitRecordMagic(segView, 0);
    }

    /**
     * Copies a live record during segment compaction while preserving magic-last commit semantics.
     */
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
     * Scans a segment file via buffered {@link FileChannel#read(ByteBuffer, long)} before mmap so
     * mounting never faults untouched segment pages into the process working set (avoiding tens of
     * milliseconds of Windows {@code UnmapViewOfFile} PTE teardown on {@code close()}).
     */
    static ScanResult scanAndVerifyChannel(
            FileChannel channel,
            long fileSize,
            int expectedGeometryEpoch,
            long expectedOpticalPolicyHash,
            byte[] ioScratch,
            IndexedRecordConsumer consumer)
            throws IOException {
        CRC32 crc = new CRC32();
        ByteBuffer winBuf = ByteBuffer.wrap(ioScratch).order(ByteOrder.LITTLE_ENDIAN);
        int winCap = ioScratch.length;
        long winStart = 0L;
        int winLen = 0;
        long off = 0L;
        while (off + VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES <= fileSize) {
            if (off < winStart
                    || off + VclodV5SegmentFormat.RECORD_PREFIX_BYTES > winStart + winLen) {
                winStart = off;
                winLen =
                        readChunkAt(
                                channel,
                                winStart,
                                ioScratch,
                                (int) Math.min(winCap, fileSize - winStart));
                if (winLen < VclodV5SegmentFormat.RECORD_PREFIX_BYTES) {
                    break;
                }
            }
            int rel = (int) (off - winStart);
            winBuf.limit(winLen).position(0);
            VclodV5SegmentFormat.RecordPrefix prefix =
                    VclodV5SegmentFormat.readRecordPrefix(winBuf, rel);
            if (prefix == null || off + prefix.totalRecordBytes() > fileSize) {
                break;
            }
            int recLen = (int) prefix.totalRecordBytes();
            ByteBuffer recBuf;
            int recRel;
            if (recLen <= winCap) {
                if (off + recLen > winStart + winLen) {
                    winStart = off;
                    winLen =
                            readChunkAt(
                                    channel,
                                    winStart,
                                    ioScratch,
                                    (int) Math.min(winCap, fileSize - winStart));
                    if (winLen < recLen) {
                        break;
                    }
                }
                recBuf = winBuf;
                recBuf.limit(winLen).position(0);
                recRel = (int) (off - winStart);
            } else {
                byte[] big = new byte[recLen];
                if (readChunkAt(channel, off, big, recLen) < recLen) {
                    break;
                }
                recBuf = ByteBuffer.wrap(big).order(ByteOrder.LITTLE_ENDIAN);
                recRel = 0;
            }
            if (!VclodV5SegmentFormat.verifyRecordTrailerCrc32(
                    recBuf, recRel, prefix.compressedLen(), crc)) {
                break;
            }
            VclodV5Codec.PageHeader parsed =
                    VclodV5Codec.parseAndValidateHeader(
                            recBuf,
                            recRel + VclodV5SegmentFormat.RECORD_PREFIX_BYTES,
                            expectedGeometryEpoch,
                            expectedOpticalPolicyHash);
            if (parsed.status() == VclodV5Codec.HeaderStatus.INVALID_HEADER) {
                break;
            }
            consumer.onValidRecord(prefix.pageKey(), off, prefix.compressedLen(), parsed);
            off += recLen;
        }
        boolean hasNonZeroTail =
                detectNonZeroTailChannel(channel, off, fileSize, ioScratch, winStart, winLen);
        return new ScanResult(off, hasNonZeroTail);
    }

    private static int readChunkAt(FileChannel ch, long pos, byte[] dst, int len)
            throws IOException {
        ByteBuffer wrap = ByteBuffer.wrap(dst, 0, len);
        long cur = pos;
        int total = 0;
        while (total < len) {
            int n = ch.read(wrap, cur);
            if (n <= 0) {
                break;
            }
            total += n;
            cur += n;
        }
        return total;
    }

    private static boolean detectNonZeroTailChannel(
            FileChannel ch, long off, long fileSize, byte[] ioScratch, long winStart, int winLen)
            throws IOException {
        int checkLen = (int) Math.min(64L, Math.max(0L, fileSize - off));
        if (checkLen <= 0) {
            return false;
        }
        if (off >= winStart && off + checkLen <= winStart + winLen) {
            int rel = (int) (off - winStart);
            for (int i = 0; i < checkLen; i++) {
                if (ioScratch[rel + i] != 0) {
                    return true;
                }
            }
            return false;
        }
        byte[] tail = new byte[checkLen];
        int read = readChunkAt(ch, off, tail, checkLen);
        for (int i = 0; i < read; i++) {
            if (tail[i] != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Lists all {@code pack_*.vclod5} segment files in {@code storeDir} sorted ascending by segment
     * id.
     */
    static List<Path> listSortedPackFiles(Path storeDir) throws IOException {
        try (var stream = Files.list(storeDir)) {
            return stream.filter(
                            p -> VclodV5SegmentFormat.isPackFileName(p.getFileName().toString()))
                    .sorted(
                            java.util.Comparator.comparingInt(p ->
                                    VclodV5SegmentFormat.parseSegmentId(
                                            p.getFileName().toString(), Integer.MAX_VALUE)))
                    .toList();
        }
    }

    /**
     * Executes independent shutdown unmap tasks across up to {@code maxThreads} threads without
     * creating a pool.
     */
    static void runBoundedParallel(List<Runnable> tasks, int maxThreads) {
        int n = tasks.size();
        if (n == 0) {
            return;
        }
        int workers = Math.min(Math.max(1, maxThreads), n);
        if (workers == 1 || n < 4) {
            for (int i = 0; i < n; i++) {
                tasks.get(i).run();
            }
            return;
        }
        AtomicInteger next = new AtomicInteger(0);
        Runnable loop =
                () -> {
                    for (; ; ) {
                        int i = next.getAndIncrement();
                        if (i >= n) {
                            return;
                        }
                        tasks.get(i).run();
                    }
                };
        Thread[] helpers = new Thread[workers - 1];
        for (int w = 0; w < helpers.length; w++) {
            helpers[w] = Thread.ofPlatform().daemon(true).name("voxelc-unmap-" + w).start(loop);
        }
        loop.run();
        for (Thread helper : helpers) {
            try {
                helper.join();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Unmaps an FFM shared arena, optionally truncates valid tail, closes channel, and deletes
     * compacted/empty segments.
     */
    static boolean closeSegmentResources(
            java.lang.foreign.Arena arena,
            FileChannel channel,
            Path path,
            long writeCursor,
            boolean deleteOnClose) {
        return closeSegmentResources(arena, channel, path, writeCursor, deleteOnClose, false);
    }

    /**
     * Unmaps an FFM shared arena; {@code skipTruncate == true} preserves an extended view mapped
     * onto the same file.
     */
    static boolean closeSegmentResources(
            java.lang.foreign.Arena arena,
            FileChannel channel,
            Path path,
            long writeCursor,
            boolean deleteOnClose,
            boolean skipTruncate) {
        try {
            if (arena.scope().isAlive()) {
                arena.close();
            }
        } finally {
            boolean shouldDelete = deleteOnClose || (!skipTruncate && writeCursor <= 0L);
            try {
                if (!shouldDelete && !skipTruncate && channel.isOpen()) {
                    long fileSize = channel.size();
                    if (writeCursor < fileSize) {
                        channel.truncate(writeCursor);
                    }
                }
            } catch (IOException _) {
                // Best-effort tail truncation after unmap.
            }
            try {
                channel.close();
            } catch (IOException _) {
                // Best-effort close after unmap.
            }
            if (shouldDelete) {
                try {
                    return Files.deleteIfExists(path);
                } catch (IOException _) {
                    // Best-effort deletion of compacted/empty segment.
                }
            }
        }
        return false;
    }
}
