package dev.voxelc.lod.storage;

import dev.voxelc.lod.VclodQuadrantFraming;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.zip.CRC32;

/**
 * Clean-close CRC32-protected directory snapshot ({@code segment_dir.idx}) for {@link
 * VclodPyramidDiskStore}.
 *
 * <p>Eliminates unconditional full-store sequential scans on clean world open (reducing mount read
 * amplification from {@code ~372x–2,200x} down to {@code ~1x}) while preserving full crash safety:
 * every matched segment checks exact file size, the tail segment's final record is spot-verified
 * (magic + trailing CRC32) to detect in-place corruption, and any unmatched/grown/corrupt segment
 * transparently falls back to {@link VclodSegmentRecordIo#scanAndVerifyChannel}. Also persists
 * explicit {@code pendingParentRollupPages} so {@code fine1m -> 2m} downgrades and segment
 * compactions never trigger false reopen parent-rollup storms.
 */
final class VclodSegmentDirectoryIndex {

    private static final String INDEX_FILE_NAME = "segment_dir.idx";
    private static final int INDEX_MAGIC = 0x56354449; // "V5DI"
    private static final int INDEX_VERSION = 1;
    private static final int HEADER_BYTES = 32;
    private static final int SEGMENT_RECORD_BYTES = 28;
    private static final int ENTRY_RECORD_BYTES = 44;
    private static final int ROLLUP_RECORD_BYTES = 8;
    private static final int FOOTER_BYTES = 4;

    record SegmentSnapshot(
            int segmentId, long validEndOffset, long lastRecordOffset, int lastRecordCompLen) {}

    record EntrySnapshot(
            long pageKey,
            int segmentId,
            long recordOffset,
            int compressedLen,
            int entryCount,
            int rawCrc32,
            int geometryEpoch,
            long opticalPolicyHash) {}

    record LoadedIndex(
            Map<Integer, SegmentSnapshot> segmentsById,
            Map<Integer, List<EntrySnapshot>> entriesBySegmentId,
            long[] pendingParentRollupPages,
            int maxSegmentId,
            long indexFileBytes) {}

    private VclodSegmentDirectoryIndex() {}

    /**
     * Atomically writes {@code segment_dir.idx} capturing all live segments, directory entries, and
     * pending rollups.
     */
    static boolean save(
            Path storeDir,
            int expectedGeometryEpoch,
            long expectedOpticalPolicyHash,
            List<VclodPyramidDiskStore.MappedSegment> liveSegments,
            PrimitivePageDirectory directory,
            Set<Long> pendingParentRollupPages) {
        if (storeDir == null || liveSegments.isEmpty()) {
            return false;
        }
        try {
            Files.createDirectories(storeDir);
            Map<Integer, long[]> tailMetaBySeg = new HashMap<>(liveSegments.size() * 2);
            for (int i = 0, n = liveSegments.size(); i < n; i++) {
                VclodPyramidDiskStore.MappedSegment seg = liveSegments.get(i);
                tailMetaBySeg.put(seg.segmentId, new long[] {-1L, 0L});
            }
            List<EntrySnapshot> entries = new ArrayList<>(directory.size());
            directory.forEachLive((pageKey, loc) -> {
                VclodPyramidDiskStore.MappedSegment seg = loc.segment();
                if (seg == null) {
                    return;
                }
                long[] tail = tailMetaBySeg.get(seg.segmentId);
                if (tail == null) {
                    return;
                }
                if (loc.recordOffset() > tail[0]) {
                    tail[0] = loc.recordOffset();
                    tail[1] = loc.compressedLen();
                }
                entries.add(
                        new EntrySnapshot(
                                pageKey,
                                seg.segmentId,
                                loc.recordOffset(),
                                loc.compressedLen(),
                                loc.entryCount(),
                                loc.rawCrc32(),
                                loc.geometryEpoch(),
                                loc.opticalPolicyHash()));
            });

            int segCount = liveSegments.size();
            int entryCount = entries.size();
            int rollupCount =
                    pendingParentRollupPages != null ? pendingParentRollupPages.size() : 0;
            int totalBytes =
                    HEADER_BYTES
                            + segCount * SEGMENT_RECORD_BYTES
                            + entryCount * ENTRY_RECORD_BYTES
                            + rollupCount * ROLLUP_RECORD_BYTES
                            + FOOTER_BYTES;
            byte[] raw = new byte[totalBytes];
            ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            buf.putInt(INDEX_MAGIC);
            buf.putInt(INDEX_VERSION);
            buf.putInt(expectedGeometryEpoch);
            buf.putLong(expectedOpticalPolicyHash);
            buf.putInt(segCount);
            buf.putInt(entryCount);
            buf.putInt(rollupCount);

            for (int i = 0; i < segCount; i++) {
                VclodPyramidDiskStore.MappedSegment seg = liveSegments.get(i);
                long[] tail = tailMetaBySeg.get(seg.segmentId);
                buf.putInt(seg.segmentId);
                buf.putLong(seg.writeCursor);
                buf.putLong(tail != null ? tail[0] : -1L);
                buf.putInt(tail != null ? (int) tail[1] : 0);
                buf.putInt(0); // reserved
            }
            for (int i = 0; i < entryCount; i++) {
                EntrySnapshot e = entries.get(i);
                buf.putLong(e.pageKey());
                buf.putInt(e.segmentId());
                buf.putLong(e.recordOffset());
                buf.putInt(e.compressedLen());
                buf.putInt(e.entryCount());
                buf.putInt(e.rawCrc32());
                buf.putInt(e.geometryEpoch());
                buf.putLong(e.opticalPolicyHash());
            }
            if (rollupCount > 0) {
                for (Long coord : pendingParentRollupPages) {
                    buf.putLong(coord);
                }
            }
            CRC32 crc = new CRC32();
            crc.update(raw, 0, totalBytes - FOOTER_BYTES);
            buf.putInt((int) crc.getValue());

            Path target = storeDir.resolve(INDEX_FILE_NAME);
            Path tmp = storeDir.resolve(INDEX_FILE_NAME + ".tmp");
            Files.write(tmp, raw);
            try {
                Files.move(
                        tmp,
                        target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException _) {
            return false;
        }
    }

    /**
     * Loads and CRC32-validates {@code segment_dir.idx}, returning {@code null} if missing,
     * corrupt, or mismatched.
     */
    static LoadedIndex load(
            Path storeDir, int expectedGeometryEpoch, long expectedOpticalPolicyHash) {
        if (storeDir == null) {
            return null;
        }
        Path target = storeDir.resolve(INDEX_FILE_NAME);
        if (!Files.isRegularFile(target)) {
            return null;
        }
        try {
            byte[] raw = Files.readAllBytes(target);
            if (raw.length < HEADER_BYTES + FOOTER_BYTES) {
                return null;
            }
            ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            int magic = buf.getInt();
            int version = buf.getInt();
            int geoEpoch = buf.getInt();
            long optHash = buf.getLong();
            int segCount = buf.getInt();
            int entryCount = buf.getInt();
            int rollupCount = buf.getInt();
            if (magic != INDEX_MAGIC
                    || version != INDEX_VERSION
                    || geoEpoch != expectedGeometryEpoch
                    || optHash != expectedOpticalPolicyHash
                    || segCount < 0
                    || entryCount < 0
                    || rollupCount < 0) {
                return null;
            }
            long expectedBytes =
                    (long) HEADER_BYTES
                            + (long) segCount * SEGMENT_RECORD_BYTES
                            + (long) entryCount * ENTRY_RECORD_BYTES
                            + (long) rollupCount * ROLLUP_RECORD_BYTES
                            + FOOTER_BYTES;
            if (expectedBytes != raw.length) {
                return null;
            }
            CRC32 crc = new CRC32();
            crc.update(raw, 0, raw.length - FOOTER_BYTES);
            int storedCrc = buf.getInt(raw.length - FOOTER_BYTES);
            if ((int) crc.getValue() != storedCrc) {
                return null;
            }
            Map<Integer, SegmentSnapshot> segmentsById = new HashMap<>(Math.max(4, segCount * 2));
            int maxSegId = -1;
            for (int i = 0; i < segCount; i++) {
                int sid = buf.getInt();
                long validEnd = buf.getLong();
                long lastOff = buf.getLong();
                int lastCompLen = buf.getInt();
                buf.getInt(); // reserved
                segmentsById.put(sid, new SegmentSnapshot(sid, validEnd, lastOff, lastCompLen));
                if (sid > maxSegId) {
                    maxSegId = sid;
                }
            }
            Map<Integer, List<EntrySnapshot>> entriesBySeg =
                    new HashMap<>(Math.max(4, segCount * 2));
            for (int i = 0; i < entryCount; i++) {
                long pk = buf.getLong();
                int sid = buf.getInt();
                long off = buf.getLong();
                int compLen = buf.getInt();
                int entCount = buf.getInt();
                int rawCrc = buf.getInt();
                int ep = buf.getInt();
                long oh = buf.getLong();
                entriesBySeg
                        .computeIfAbsent(sid, _ -> new ArrayList<>())
                        .add(new EntrySnapshot(pk, sid, off, compLen, entCount, rawCrc, ep, oh));
            }
            long[] rollups = new long[rollupCount];
            for (int i = 0; i < rollupCount; i++) {
                rollups[i] = buf.getLong();
            }
            return new LoadedIndex(segmentsById, entriesBySeg, rollups, maxSegId, raw.length);
        } catch (IOException _) {
            return null;
        }
    }

    record MountOutcome(
            int nextSegmentId,
            VclodPyramidDiskStore.MappedSegment activeWriteSegment,
            long bytesScanned,
            boolean recoveredTornTail,
            boolean directoryIndexDirty) {}

    /**
     * Mounts all {@code pack_*.vclod5} segments using {@code segment_dir.idx} fast-path
     * verification (falling back to {@link VclodSegmentRecordIo#scanAndVerifyChannel} only for
     * unindexed, grown, or tail-corrupted segments).
     */
    static MountOutcome mountAllSegments(
            Path storeDir,
            int expectedGeometryEpoch,
            long expectedOpticalPolicyHash,
            List<VclodPyramidDiskStore.MappedSegment> liveSegments,
            PrimitivePageDirectory directory,
            Set<Long> pendingParentRollupPages,
            BiConsumer<Long, VclodPyramidDiskStore.PageLocation> indexPutConsumer)
            throws IOException {
        LoadedIndex dirIdx = load(storeDir, expectedGeometryEpoch, expectedOpticalPolicyHash);
        List<Path> segFiles = VclodSegmentRecordIo.listSortedPackFiles(storeDir);
        int maxOnDiskSegId = -1;
        Map<Integer, Long> onDiskSizes = new HashMap<>(segFiles.size() * 2);
        for (Path p : segFiles) {
            int sid =
                    VclodV5SegmentFormat.parseSegmentId(
                            p.getFileName().toString(), Integer.MIN_VALUE);
            long sz = Files.size(p);
            if (sid >= 0 && sz >= VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES) {
                onDiskSizes.put(sid, sz);
                if (sid > maxOnDiskSegId) {
                    maxOnDiskSegId = sid;
                }
            }
        }
        long bytesScanned = 0L;
        boolean indexUsable = dirIdx != null;
        if (indexUsable) {
            bytesScanned += dirIdx.indexFileBytes();
            for (Integer expectedSid : dirIdx.segmentsById().keySet()) {
                if (!onDiskSizes.containsKey(expectedSid)) {
                    indexUsable = false;
                    break;
                }
            }
        }
        boolean recoveredTornTail = false;
        boolean anyFallbackScan = false;
        LinkedHashSet<Integer> fallbackScannedSegIds = null;
        record ScannedRec(long pageKey, long offset, int compLen, VclodV5Codec.PageHeader parsed) {}
        byte[] scanScratch = null;
        int nextSegId = 0;
        VclodPyramidDiskStore.MappedSegment activeSeg = null;

        for (Path p : segFiles) {
            int parsedId =
                    VclodV5SegmentFormat.parseSegmentId(p.getFileName().toString(), nextSegId);
            nextSegId = Math.max(nextSegId, parsedId + 1);
            long fileSize = Files.size(p);
            if (fileSize < VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES) {
                continue;
            }
            FileChannel ch = FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE);
            SegmentSnapshot snap = indexUsable ? dirIdx.segmentsById().get(parsedId) : null;
            boolean fastVerified = false;
            if (snap != null && snap.validEndOffset() == fileSize) {
                if (parsedId == maxOnDiskSegId) {
                    long tailBytes = verifyTailRecord(ch, fileSize, snap);
                    if (tailBytes >= 0L) {
                        bytesScanned += tailBytes;
                        fastVerified = true;
                    }
                } else {
                    fastVerified = true;
                }
            }
            if (fastVerified) {
                Arena arena = Arena.ofShared();
                MemorySegment seg = ch.map(FileChannel.MapMode.READ_WRITE, 0L, fileSize, arena);
                VclodPyramidDiskStore.MappedSegment ms =
                        new VclodPyramidDiskStore.MappedSegment(
                                parsedId, p, ch, arena, seg, fileSize);
                liveSegments.add(ms);
                List<EntrySnapshot> entries = dirIdx.entriesBySegmentId().get(parsedId);
                if (entries != null) {
                    for (int i = 0, n = entries.size(); i < n; i++) {
                        EntrySnapshot e = entries.get(i);
                        indexPutConsumer.accept(
                                e.pageKey(),
                                new VclodPyramidDiskStore.PageLocation(
                                        ms,
                                        e.recordOffset(),
                                        e.compressedLen(),
                                        e.entryCount(),
                                        e.rawCrc32(),
                                        e.geometryEpoch(),
                                        e.opticalPolicyHash()));
                    }
                }
                activeSeg = ms;
                continue;
            }
            anyFallbackScan = true;
            if (fallbackScannedSegIds == null) {
                fallbackScannedSegIds = new LinkedHashSet<>();
            }
            fallbackScannedSegIds.add(parsedId);
            if (scanScratch == null) {
                scanScratch = new byte[1024 * 1024];
            }
            List<ScannedRec> scanned = new ArrayList<>();
            VclodSegmentRecordIo.ScanResult scan =
                    VclodSegmentRecordIo.scanAndVerifyChannel(
                            ch,
                            fileSize,
                            expectedGeometryEpoch,
                            expectedOpticalPolicyHash,
                            scanScratch,
                            (pageKey, off, compLen, parsed) ->
                                    scanned.add(new ScannedRec(pageKey, off, compLen, parsed)));
            bytesScanned += fileSize;

            long validEnd = scan.validEndOffset();
            long mapLen = fileSize;
            if (scan.hasNonZeroTail()) {
                recoveredTornTail = true;
                if (validEnd < fileSize) {
                    ch.truncate(validEnd);
                }
                if (validEnd <= 0L) {
                    ch.close();
                    Files.deleteIfExists(p);
                    continue;
                }
                mapLen = validEnd;
            }
            Arena arena = Arena.ofShared();
            MemorySegment seg = ch.map(FileChannel.MapMode.READ_WRITE, 0L, mapLen, arena);
            VclodPyramidDiskStore.MappedSegment ms =
                    new VclodPyramidDiskStore.MappedSegment(parsedId, p, ch, arena, seg, validEnd);
            liveSegments.add(ms);
            for (ScannedRec rec : scanned) {
                indexPutConsumer.accept(
                        rec.pageKey(),
                        new VclodPyramidDiskStore.PageLocation(
                                ms,
                                rec.offset(),
                                rec.compLen(),
                                rec.parsed().entryCount(),
                                rec.parsed().crc32(),
                                rec.parsed().geometryEpoch(),
                                rec.parsed().opticalPolicyHash()));
            }
            activeSeg = ms;
        }
        if (indexUsable && dirIdx != null) {
            for (long coord : dirIdx.pendingParentRollupPages()) {
                pendingParentRollupPages.add(coord);
            }
        }
        if (fallbackScannedSegIds != null) {
            LinkedHashSet<Integer> scannedIds = fallbackScannedSegIds;
            directory.forEachLive((pageKey, loc) -> {
                if (VclodV5Codec.unpackLodLevel(pageKey) == 1
                        && loc.geometryEpoch() == expectedGeometryEpoch
                        && loc.segment() != null
                        && scannedIds.contains(loc.segment().segmentId)) {
                    int px = VclodQuadrantFraming.pageXFromUnitKey(pageKey);
                    int pz = VclodQuadrantFraming.pageZFromUnitKey(pageKey);
                    VclodPyramidDiskStore.PageLocation loc2 =
                            directory.get(VclodV5Codec.packPageKey(2, px, pz));
                    if (loc2 != null
                            && loc2.geometryEpoch() == expectedGeometryEpoch
                            && isLocationNewerThan(loc, loc2)) {
                        pendingParentRollupPages.add(VclodRegionDiskCache.packRegionKey(px, pz));
                    }
                }
            });
        }
        boolean dirty = (!indexUsable || anyFallbackScan) && !liveSegments.isEmpty();
        return new MountOutcome(nextSegId, activeSeg, bytesScanned, recoveredTornTail, dirty);
    }

    private static boolean isLocationNewerThan(
            VclodPyramidDiskStore.PageLocation candidate,
            VclodPyramidDiskStore.PageLocation baseline) {
        if (candidate == null
                || baseline == null
                || candidate.segment() == null
                || baseline.segment() == null) {
            return false;
        }
        int segCmp = Integer.compare(candidate.segment().segmentId, baseline.segment().segmentId);
        return segCmp != 0 ? segCmp > 0 : candidate.recordOffset() > baseline.recordOffset();
    }

    /**
     * Spot-verifies the final live record of a snapshot-matched tail segment ({@code magic +
     * trailer CRC32}) so in-place tail corruption without a size change still falls back to full
     * channel recovery.
     *
     * @return bytes read from channel if valid, or {@code -1L} if verification failed
     */
    static long verifyTailRecord(FileChannel ch, long fileSize, SegmentSnapshot snap)
            throws IOException {
        if (snap == null || snap.validEndOffset() != fileSize) {
            return -1L;
        }
        long lastOff = snap.lastRecordOffset();
        int compLen = snap.lastRecordCompLen();
        if (lastOff < 0L || compLen < 0) {
            // Segment has 0 live records (e.g., all overwritten in later segments) -> verify empty
            // or scan.
            return snap.validEndOffset() == 0L ? 0L : -1L;
        }
        long recLen = VclodV5SegmentFormat.totalRecordBytes(compLen);
        if (lastOff + recLen > fileSize || recLen > Integer.MAX_VALUE) {
            return -1L;
        }
        int len = (int) recLen;
        byte[] recBytes = new byte[len];
        ByteBuffer wrap = ByteBuffer.wrap(recBytes).order(ByteOrder.LITTLE_ENDIAN);
        long pos = lastOff;
        int total = 0;
        while (total < len) {
            int n = ch.read(wrap, pos);
            if (n <= 0) {
                return -1L;
            }
            total += n;
            pos += n;
        }
        wrap.limit(len).position(0);
        VclodV5SegmentFormat.RecordPrefix prefix = VclodV5SegmentFormat.readRecordPrefix(wrap, 0);
        if (prefix == null || prefix.compressedLen() != compLen) {
            return -1L;
        }
        CRC32 crc = new CRC32();
        if (!VclodV5SegmentFormat.verifyRecordTrailerCrc32(wrap, 0, compLen, crc)) {
            return -1L;
        }
        return len;
    }
}
