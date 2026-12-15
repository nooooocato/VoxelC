package dev.voxelc.debug.core.offline;

import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

/**
 * Pure-Java read-only reader for VoxelC {@code .vclod5} ({@code pyramid_v5}) append-segment packs
 * ({@code FR-4}). Zero Minecraft, Fabric, LWJGL, or Vulkan dependencies.
 */
public final class VclodPackReader {

    /** 4-byte segment record magic matching {@code VclodPyramidDiskStore.RECORD_MAGIC} ({@code "V5RC"}). */
    public static final int RECORD_MAGIC = 0x56355243;
    /** 16-byte record prefix: {@code u32 magic | i64 pageKey | u32 compLen}. */
    public static final int RECORD_PREFIX_BYTES = 16;

    private static final ThreadLocal<LZ4SafeDecompressor> DECOMPRESSOR =
            ThreadLocal.withInitial(() -> LZ4Factory.fastestInstance().safeDecompressor());

    private VclodPackReader() {
    }

    /** Metadata for a single on-disk record inside a {@code pack_*.vclod5} segment file. */
    public record PageRecord(
            Path segmentFile,
            int segmentId,
            long fileOffset,
            long pageKey,
            int lodLevel,
            int pageX,
            int pageZ,
            int compressedLen,
            long totalRecordBytes,
            int formatVersion,
            int geometryEpoch,
            long opticalPolicyHash,
            int entryCount,
            int rawLen,
            int crc32,
            boolean headerValid
    ) {
        public boolean isEpochCurrent() {
            return headerValid && geometryEpoch == VclodV5Codec.CURRENT_GEOMETRY_EPOCH;
        }
    }

    /** Complete indexed view over a {@code pyramid_v5} cache directory. */
    public record PackIndex(
            Path resolvedPackDir,
            List<Path> segmentFiles,
            List<PageRecord> allRecords,
            Map<Long, PageRecord> latestPages,
            long totalFileBytes,
            long liveRecordBytes,
            long deadRecordBytes
    ) {
        public int totalRecordCount() {
            return allRecords.size();
        }
    }

    /** Decoded v5 page paired with captured palette {@link VclodCodec.MaterialKey} metadata. */
    public record DecodedPackPage(
            PageRecord record,
            VclodV5Codec.DecodedPage page,
            List<VclodCodec.MaterialKey> capturedPalette,
            boolean crcValid
    ) {
    }

    /** Resolves {@code inputDir} directly or via {@code pyramid_v5} / first world subdir. */
    public static Path resolvePackDirectory(Path inputDir) throws IOException {
        Objects.requireNonNull(inputDir, "inputDir");
        if (!Files.isDirectory(inputDir)) {
            throw new IllegalArgumentException("Cache directory does not exist: " + inputDir);
        }
        if (hasAnyPackFile(inputDir)) {
            return inputDir;
        }
        Path directPyramid = inputDir.resolve("pyramid_v5");
        if (Files.isDirectory(directPyramid) && hasAnyPackFile(directPyramid)) {
            return directPyramid;
        }
        try (var children = Files.list(inputDir)) {
            List<Path> dirs = children.filter(Files::isDirectory).sorted().toList();
            for (Path sub : dirs) {
                if (hasAnyPackFile(sub)) {
                    return sub;
                }
                Path subPyramid = sub.resolve("pyramid_v5");
                if (Files.isDirectory(subPyramid) && hasAnyPackFile(subPyramid)) {
                    return subPyramid;
                }
            }
        }
        return Files.isDirectory(directPyramid) ? directPyramid : inputDir;
    }

    /** Scans and indexes all {@code pack_*.vclod5} files inside {@code cacheDir}. */
    public static PackIndex readDirectory(Path cacheDir) throws IOException {
        Path packDir = resolvePackDirectory(cacheDir);
        List<Path> segFiles;
        try (var stream = Files.list(packDir)) {
            segFiles = stream
                    .filter(p -> Files.isRegularFile(p) && isPackFileName(p.getFileName().toString()))
                    .sorted(Comparator.comparingInt(p -> parseSegmentId(p.getFileName().toString(), Integer.MAX_VALUE)))
                    .toList();
        }
        List<PageRecord> all = new ArrayList<>();
        Map<Long, PageRecord> latest = new LinkedHashMap<>();
        long totalFileBytes = 0L;
        for (Path seg : segFiles) {
            int segId = parseSegmentId(seg.getFileName().toString(), -1);
            totalFileBytes += Files.size(seg);
            scanSegmentRecords(seg, segId, all, latest);
        }
        long liveBytes = 0L;
        long totalValidRecBytes = 0L;
        for (PageRecord r : all) {
            totalValidRecBytes += r.totalRecordBytes();
        }
        for (PageRecord r : latest.values()) {
            liveBytes += r.totalRecordBytes();
        }
        long deadBytes = Math.max(0L, totalValidRecBytes - liveBytes);
        return new PackIndex(packDir, List.copyOf(segFiles), List.copyOf(all),
                Map.copyOf(latest), totalFileBytes, liveBytes, deadBytes);
    }

    /** Decompresses and decodes a single {@link PageRecord} cleanly with palette capture. */
    public static DecodedPackPage decodePage(PageRecord rec) throws IOException {
        Objects.requireNonNull(rec, "rec");
        if (!rec.headerValid() || rec.rawLen() <= 0 || rec.compressedLen() <= 0) {
            throw new IllegalArgumentException("Cannot decode invalid page record: " + rec.pageKey());
        }
        byte[] compBytes = new byte[rec.compressedLen()];
        ByteBuffer dst = ByteBuffer.wrap(compBytes);
        long dataOffset = rec.fileOffset() + RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES;
        try (FileChannel ch = FileChannel.open(rec.segmentFile(), StandardOpenOption.READ)) {
            readFully(ch, dst, dataOffset);
        }
        byte[] rawBytes = new byte[rec.rawLen()];
        int decompressed = DECOMPRESSOR.get().decompress(compBytes, 0, compBytes.length, rawBytes, 0, rec.rawLen());
        if (decompressed != rec.rawLen()) {
            throw new IOException("LZ4 decompressed length mismatch: expected "
                    + rec.rawLen() + ", got " + decompressed);
        }
        ByteBuffer rawBuf = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN);
        int actualCrc = VclodV5Codec.computeCrc32(rawBuf, 0, rec.rawLen());
        boolean crcValid = actualCrc == rec.crc32();

        List<VclodCodec.MaterialKey> palette = new ArrayList<>();
        palette.add(VclodCodec.MaterialKey.SENTINEL);
        Map<VclodCodec.MaterialKey, Integer> paletteIds = new LinkedHashMap<>();
        paletteIds.put(VclodCodec.MaterialKey.SENTINEL, 0);
        VclodCodec.MaterialIdResolver resolver = key -> {
            if (key == null || key.spriteKey().isEmpty()) {
                return 0;
            }
            Integer existing = paletteIds.get(key);
            if (existing != null) {
                return existing;
            }
            int idx = palette.size();
            palette.add(key);
            paletteIds.put(key, idx);
            return idx;
        };
        VclodV5Codec.DecodedPage page = VclodV5Codec.decodeRawPage(
                rawBuf, 0, rec.rawLen(), rec.entryCount(), resolver);
        return new DecodedPackPage(rec, page, List.copyOf(palette), crcValid);
    }

    private static void scanSegmentRecords(
            Path segFile, int segId, List<PageRecord> all, Map<Long, PageRecord> latest) throws IOException {
        try (FileChannel ch = FileChannel.open(segFile, StandardOpenOption.READ)) {
            long fileSize = ch.size();
            long off = 0L;
            ByteBuffer hdrScratch = ByteBuffer.allocate(RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN);
            while (off + RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES <= fileSize) {
                hdrScratch.clear();
                if (!readFully(ch, hdrScratch, off)) {
                    break;
                }
                hdrScratch.flip();
                if (hdrScratch.getInt(0) != RECORD_MAGIC) {
                    break;
                }
                long pageKey = hdrScratch.getLong(4);
                int compLen = hdrScratch.getInt(12);
                long recTotal = RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES + (long) compLen;
                if (compLen <= 0 || off + recTotal > fileSize) {
                    break;
                }
                int version = hdrScratch.getShort(RECORD_PREFIX_BYTES + 4) & 0xFFFF;
                int epoch = hdrScratch.getShort(RECORD_PREFIX_BYTES + 6) & 0xFFFF;
                long policyHash = hdrScratch.getLong(RECORD_PREFIX_BYTES + 8);
                int entryCount = hdrScratch.getInt(RECORD_PREFIX_BYTES + 16);
                int rawLen = hdrScratch.getInt(RECORD_PREFIX_BYTES + 20);
                int crc32 = hdrScratch.getInt(RECORD_PREFIX_BYTES + 24);
                boolean hdrValid = hdrScratch.getInt(RECORD_PREFIX_BYTES) == VclodV5Codec.MAGIC
                        && version == VclodV5Codec.FORMAT_VERSION
                        && rawLen > 0
                        && entryCount >= 0;

                PageRecord rec = new PageRecord(
                        segFile, segId, off, pageKey,
                        VclodV5Codec.unpackLodLevel(pageKey),
                        VclodV5Codec.unpackPageX(pageKey),
                        VclodV5Codec.unpackPageZ(pageKey),
                        compLen, recTotal,
                        version, epoch, policyHash, entryCount, rawLen, crc32, hdrValid);
                all.add(rec);
                latest.put(pageKey, rec);
                off += recTotal;
            }
        }
    }

    private static boolean readFully(FileChannel ch, ByteBuffer dst, long pos) throws IOException {
        long cur = pos;
        while (dst.hasRemaining()) {
            int n = ch.read(dst, cur);
            if (n < 0) {
                return false;
            }
            cur += n;
        }
        return true;
    }

    private static boolean hasAnyPackFile(Path dir) throws IOException {
        try (var stream = Files.list(dir)) {
            return stream.anyMatch(p -> Files.isRegularFile(p) && isPackFileName(p.getFileName().toString()));
        }
    }

    private static boolean isPackFileName(String name) {
        return name.startsWith("pack_") && name.endsWith(".vclod5");
    }

    private static int parseSegmentId(String name, int fallback) {
        if (!isPackFileName(name)) {
            return fallback;
        }
        try {
            return Integer.parseInt(name.substring("pack_".length(), name.length() - ".vclod5".length()));
        } catch (NumberFormatException _) {
            return fallback;
        }
    }
}
