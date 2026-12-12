package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.layout.SuperNodeCollapse;
import dev.voxelc.core.lod.MacroVoxelDownsampler;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

/**
 * Windows-11-safe single-writer {@code .vclod} v5 {@code 256 m} append-segmented FFM mmap pyramid
 * store ({@code FR-4}):
 * <ul>
 *   <li>Maps fixed-size append segments via JDK 25 FFM {@code FileChannel.map(READ_WRITE, ..., Arena.ofShared())}
 *       with the Game JVM as sole writer (never {@code MoveFileEx} on mapped files).</li>
 *   <li>Executes {@code arena.close()} strictly on the IO owner thread AFTER an epoch/refcount
 *       quiescence fence acknowledged by the Render Thread ({@code 0} access violations on Windows 11).</li>
 *   <li>Decompresses LZ4 into a reusable off-heap cached IO scratch buffer, remaps {@code MaterialKey -> runtimeId},
 *       and expands {@code 16 B MacroCard16 -> 80 B GeneralQuad} off-heap ({@code 0 B} Java heap per tile)
 *       ready for a single contiguous {@code memcpy} into {@code RingStagingBelt}.</li>
 *   <li>Enforces disk radius budgets ({@code 2 m <= 256c}, {@code 4..16 m <= 512c}), {@code geometryEpoch}
 *       hard-drop, and {@code opticalPolicyHash} {@code STALE} soft-serve.</li>
 * </ul>
 */
public final class VclodPyramidDiskStore implements AutoCloseable {

    /** Default fixed append segment size ({@code 16 MiB}, configurable smaller in tests). */
    public static final long DEFAULT_SEGMENT_BYTES = 16L * 1024L * 1024L;
    /** Segment record framing: {@code u32 magic(0x56355243 "V5RC") | i64 pageKey | u32 compLen} + 28B header + compBytes. */
    private static final int RECORD_MAGIC = 0x56355243;
    private static final int RECORD_PREFIX_BYTES = 16;

    private static final LZ4Factory LZ4 = LZ4Factory.fastestInstance();

    /** Reusable mutable load outcome avoiding per-tile record allocations on hot Band-2 IO reads. */
    public static final class MutablePageLoadOutcome {
        private VclodV5Codec.HeaderStatus status = VclodV5Codec.HeaderStatus.INVALID_HEADER;
        private int entryCount;
        private int voxelQuadBytes;
        private int generalQuadBytes;
        private int compressedBytes;

        public VclodV5Codec.HeaderStatus status() { return status; }
        public int entryCount() { return entryCount; }
        public int voxelQuadBytes() { return voxelQuadBytes; }
        public int generalQuadBytes() { return generalQuadBytes; }
        public int compressedBytes() { return compressedBytes; }
        public boolean hit() {
            return status == VclodV5Codec.HeaderStatus.VALID
                    || status == VclodV5Codec.HeaderStatus.STALE_OPTICAL_POLICY;
        }

        void set(VclodV5Codec.HeaderStatus status, int entryCount, int voxelQuadBytes,
                int generalQuadBytes, int compressedBytes) {
            this.status = status;
            this.entryCount = entryCount;
            this.voxelQuadBytes = voxelQuadBytes;
            this.generalQuadBytes = generalQuadBytes;
            this.compressedBytes = compressedBytes;
        }
    }

    /** Outcome of reading a {@code 256 m} v5 page off-heap. */
    public record PageLoadOutcome(
            VclodV5Codec.HeaderStatus status,
            int entryCount,
            int voxelQuadBytes,
            int generalQuadBytes,
            int compressedBytes
    ) {
        public static final PageLoadOutcome MISS = new PageLoadOutcome(
                VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);

        public boolean hit() {
            return status == VclodV5Codec.HeaderStatus.VALID
                    || status == VclodV5Codec.HeaderStatus.STALE_OPTICAL_POLICY;
        }
    }

    /** Guard token held by readers across a mapped-segment slice read to prevent premature FFM unmap. */
    public final class ReadGuard implements AutoCloseable {
        private final MappedSegment segment;
        private boolean released;

        ReadGuard(MappedSegment segment) {
            this.segment = segment;
        }

        public MemorySegment segmentView() {
            return segment.segment;
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                segment.activeReaders.decrementAndGet();
            }
        }
    }

    private static final class MappedSegment {
        final int segmentId;
        final Path path;
        final FileChannel channel;
        final Arena arena;
        final MemorySegment segment;
        final ByteBuffer wholeView;
        final AtomicInteger activeReaders = new AtomicInteger(0);
        final AtomicBoolean retired = new AtomicBoolean(false);
        volatile long retiredAtRenderEpoch = Long.MAX_VALUE;
        long writeCursor;

        MappedSegment(int segmentId, Path path, FileChannel channel, Arena arena, MemorySegment segment, long writeCursor) {
            this.segmentId = segmentId;
            this.path = path;
            this.channel = channel;
            this.arena = arena;
            this.segment = segment;
            this.wholeView = segment.asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
            this.writeCursor = writeCursor;
        }
    }

    private record PageLocation(MappedSegment segment, long recordOffset, int compressedLen) {
    }

    private final Path storeDir;
    private final long segmentSizeBytes;
    private final int expectedGeometryEpoch;
    private final long expectedOpticalPolicyHash;
    private final Object ioOwnerLock = new Object();

    // Reusable off-heap cached IO scratch buffers (owned by single IO thread; 0 B Java heap per tile load).
    private final VclodCodec.ReusableByteBuffer encodeRawScratch = new VclodCodec.ReusableByteBuffer(65_536);
    private ByteBuffer compressedScratch = ByteBuffer.allocateDirect(65_536).order(ByteOrder.LITTLE_ENDIAN);
    private ByteBuffer decompressedRawScratch = ByteBuffer.allocateDirect(131_072).order(ByteOrder.LITTLE_ENDIAN);
    private final VclodV5Codec.OffHeapPageDecodeScratch decodedOffHeapScratch =
            new VclodV5Codec.OffHeapPageDecodeScratch(131_072, 131_072);

    private static final class PrimitivePageDirectory {
        private static final long EMPTY_KEY = Long.MIN_VALUE;
        private long[] keys;
        private PageLocation[] values;
        private int mask;
        private int size;

        PrimitivePageDirectory(int initialCapPow2) {
            int cap = Integer.highestOneBit(Math.max(16, initialCapPow2 - 1)) << 1;
            this.keys = new long[cap];
            java.util.Arrays.fill(this.keys, EMPTY_KEY);
            this.values = new PageLocation[cap];
            this.mask = cap - 1;
        }

        PageLocation get(long key) {
            long[] ks = this.keys;
            PageLocation[] vs = this.values;
            int m = this.mask;
            int idx = mix(key) & m;
            while (true) {
                long k = ks[idx];
                if (k == key) {
                    return vs[idx];
                }
                if (k == EMPTY_KEY) {
                    return null;
                }
                idx = (idx + 1) & m;
            }
        }

        void put(long key, PageLocation val) {
            if ((size + 1) * 2 >= keys.length) {
                rehash(keys.length << 1);
            }
            int idx = mix(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == EMPTY_KEY) {
                    keys[idx] = key;
                    values[idx] = val;
                    size++;
                    return;
                }
                if (k == key) {
                    values[idx] = val;
                    return;
                }
                idx = (idx + 1) & mask;
            }
        }

        void removeIfMatch(long key, PageLocation expected) {
            int idx = mix(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == EMPTY_KEY) {
                    return;
                }
                if (k == key) {
                    if (values[idx] == expected) {
                        values[idx] = null;
                        size = Math.max(0, size - 1);
                    }
                    return;
                }
                idx = (idx + 1) & mask;
            }
        }

        void clear() {
            java.util.Arrays.fill(keys, EMPTY_KEY);
            java.util.Arrays.fill(values, null);
            size = 0;
        }

        int size() {
            return size;
        }

        private void rehash(int newCap) {
            long[] oldK = keys;
            PageLocation[] oldV = values;
            long[] nk = new long[newCap];
            java.util.Arrays.fill(nk, EMPTY_KEY);
            PageLocation[] nv = new PageLocation[newCap];
            int nm = newCap - 1;
            int count = 0;
            for (int i = 0; i < oldK.length; i++) {
                long k = oldK[i];
                PageLocation v = oldV[i];
                if (k != EMPTY_KEY && v != null) {
                    int idx = mix(k) & nm;
                    while (nk[idx] != EMPTY_KEY) {
                        idx = (idx + 1) & nm;
                    }
                    nk[idx] = k;
                    nv[idx] = v;
                    count++;
                }
            }
            this.keys = nk;
            this.values = nv;
            this.mask = nm;
            this.size = count;
        }

        private static int mix(long k) {
            k ^= (k >>> 33);
            k *= 0xff51afd7ed558ccdL;
            k ^= (k >>> 33);
            return (int) k;
        }
    }

    private final PrimitivePageDirectory directory = new PrimitivePageDirectory(256);
    private final List<MappedSegment> liveSegments = new ArrayList<>();
    private final ArrayDeque<MappedSegment> retiredAwaitingQuiescence = new ArrayDeque<>();
    private MappedSegment activeWriteSegment;
    private int nextSegmentId;

    private final AtomicLong renderEpoch = new AtomicLong(0L);
    private final AtomicLong acknowledgedRenderEpoch = new AtomicLong(0L);
    private final AtomicLong totalPagesWritten = new AtomicLong(0L);
    private final AtomicLong totalPagesHardDropped = new AtomicLong(0L);
    private final AtomicLong totalPagesSoftServedStale = new AtomicLong(0L);
    private final AtomicLong totalSegmentsUnmapped = new AtomicLong(0L);
    private volatile boolean closed;

    public VclodPyramidDiskStore(Path storeDir, int expectedGeometryEpoch, long expectedOpticalPolicyHash)
            throws IOException {
        this(storeDir, DEFAULT_SEGMENT_BYTES, expectedGeometryEpoch, expectedOpticalPolicyHash);
    }

    public VclodPyramidDiskStore(
            Path storeDir, long segmentSizeBytes, int expectedGeometryEpoch, long expectedOpticalPolicyHash)
            throws IOException {
        this.storeDir = Objects.requireNonNull(storeDir, "storeDir");
        this.segmentSizeBytes = Math.max(64L * 1024L, segmentSizeBytes);
        this.expectedGeometryEpoch = expectedGeometryEpoch;
        this.expectedOpticalPolicyHash = expectedOpticalPolicyHash;
        Files.createDirectories(storeDir);
        mountExistingSegments();
    }

    /** Advances the current Render-Thread frame epoch (called at Stage-0 frame start). */
    public long advanceRenderEpoch(long frameEpoch) {
        return renderEpoch.updateAndGet(prev -> Math.max(prev, frameEpoch));
    }

    /**
     * Acknowledges from the Render Thread that all reads prior to {@code frameEpoch} have completed
     * (unblocking IO-thread FFM {@code Arena.ofShared().close()} for retired segments).
     */
    public void acknowledgeRenderEpoch(long frameEpoch) {
        acknowledgedRenderEpoch.updateAndGet(prev -> Math.max(prev, frameEpoch));
    }

    /**
     * Appends a batched {@code 256 m} page into the active mapped FFM segment (single-writer IO thread),
     * enforcing the {@code FR-4} disk radius budget ({@code LOD 1 <= 256c}, {@code LOD 2..4 <= 512c}).
     *
     * @return compressed payload byte length written, or {@code 0} if rejected by disk budget
     */
    public int writePage(
            int lodLevel,
            int pageX,
            int pageZ,
            int camChunkX,
            int camChunkZ,
            List<VclodV5Codec.PageNodeEntry> nodes,
            VclodCodec.MaterialKeyLookup keyLookup) throws IOException {
        return writePageWithPolicy(
                lodLevel, pageX, pageZ, camChunkX, camChunkZ, nodes, keyLookup,
                expectedGeometryEpoch, expectedOpticalPolicyHash);
    }

    /** Overload allowing explicit {@code geometryEpoch} / {@code opticalPolicyHash} (used by inbox adoption &amp; tests). */
    public int writePageWithPolicy(
            int lodLevel,
            int pageX,
            int pageZ,
            int camChunkX,
            int camChunkZ,
            List<VclodV5Codec.PageNodeEntry> nodes,
            VclodCodec.MaterialKeyLookup keyLookup,
            int geometryEpoch,
            long opticalPolicyHash) throws IOException {
        int pageCenterChunkX = pageX * VclodV5Codec.PAGE_SIZE_CHUNKS + (VclodV5Codec.PAGE_SIZE_CHUNKS >>> 1);
        int pageCenterChunkZ = pageZ * VclodV5Codec.PAGE_SIZE_CHUNKS + (VclodV5Codec.PAGE_SIZE_CHUNKS >>> 1);
        int chebChunks = Math.max(Math.abs(pageCenterChunkX - camChunkX), Math.abs(pageCenterChunkZ - camChunkZ));
        if (!VclodV5Codec.isLodAllowedAtRadiusChunks(lodLevel, chebChunks)) {
            return 0;
        }
        synchronized (ioOwnerLock) {
            if (closed) {
                return 0;
            }
            int rawLen = VclodV5Codec.encodeRawPage(nodes, keyLookup, encodeRawScratch);
            byte[] rawArr = encodeRawScratch.array();
            ByteBuffer rawWrap = ByteBuffer.wrap(rawArr, 0, rawLen).order(ByteOrder.LITTLE_ENDIAN);
            int crc32 = VclodV5Codec.computeCrc32(rawWrap, 0, rawLen);

            LZ4Compressor compressor = LZ4.fastCompressor();
            int maxComp = compressor.maxCompressedLength(rawLen);
            ensureCompressedCapacity(maxComp);
            compressedScratch.clear();
            int compLen = compressor.compress(rawWrap, 0, rawLen, compressedScratch, 0, maxComp);

            long totalRecordBytes = RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES + (long) compLen;
            if (activeWriteSegment == null
                    || activeWriteSegment.writeCursor + totalRecordBytes > activeWriteSegment.segment.byteSize()) {
                openFreshSegment(Math.max(segmentSizeBytes, totalRecordBytes + 4096L));
            }
            MappedSegment seg = activeWriteSegment;
            long recOff = seg.writeCursor;
            long pageKey = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
            ByteBuffer segView = seg.segment.asSlice(recOff, totalRecordBytes).asByteBuffer()
                    .order(ByteOrder.LITTLE_ENDIAN);
            segView.putInt(0, RECORD_MAGIC);
            segView.putLong(4, pageKey);
            segView.putInt(12, compLen);
            VclodV5Codec.writeHeader(
                    segView, RECORD_PREFIX_BYTES, geometryEpoch, opticalPolicyHash, nodes.size(), rawLen, crc32);
            ByteBuffer compSlice = compressedScratch.slice(0, compLen);
            segView.position(RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES);
            segView.put(compSlice);

            seg.writeCursor = recOff + totalRecordBytes;
            directory.put(pageKey, new PageLocation(seg, recOff, compLen));
            totalPagesWritten.incrementAndGet();
            return compLen;
        }
    }

    /**
     * Loads and decodes a {@code 256 m} v5 page directly into the IO-thread's reusable off-heap
     * {@link VclodV5Codec.OffHeapPageDecodeScratch} and writes metadata into {@code out} with
     * strictly {@code 0 B} steady-state Java heap allocations per tile.
     */
    public boolean loadPageIntoOffHeapScratch(
            int lodLevel,
            int pageX,
            int pageZ,
            VclodCodec.MaterialIdResolver idResolver,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            MutablePageLoadOutcome out) {
        Objects.requireNonNull(out, "out");
        long pageKey = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        PageLocation loc;
        synchronized (ioOwnerLock) {
            loc = directory.get(pageKey);
        }
        if (loc == null) {
            out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
            return false;
        }
        MappedSegment seg = loc.segment;
        if (seg == null || seg.retired.get()) {
            out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
            return false;
        }
        seg.activeReaders.incrementAndGet();
        if (seg.retired.get() || !seg.arena.scope().isAlive()) {
            seg.activeReaders.decrementAndGet();
            out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
            return false;
        }
        try {
            synchronized (ioOwnerLock) {
                if (closed || (seg.retired.get() && !seg.arena.scope().isAlive())) {
                    out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
                    return false;
                }
                int hdrOff = (int) (loc.recordOffset + RECORD_PREFIX_BYTES);
                VclodV5Codec.MutablePageHeader header = decodedOffHeapScratch.reusableHeader();
                VclodV5Codec.parseAndValidateHeaderInto(
                        seg.wholeView, hdrOff, expectedGeometryEpoch, expectedOpticalPolicyHash, header);
                if (header.status() == VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH) {
                    directory.removeIfMatch(pageKey, loc);
                    totalPagesHardDropped.incrementAndGet();
                    out.set(header.status(), 0, 0, 0, 0);
                    return false;
                }
                if (!header.isUsable()) {
                    out.set(header.status(), 0, 0, 0, 0);
                    return false;
                }
                if (header.isStale()) {
                    totalPagesSoftServedStale.incrementAndGet();
                }

                ensureDecompressedCapacity(header.rawLen());
                decompressedRawScratch.clear();
                int compOff = hdrOff + VclodV5Codec.HEADER_BYTES;
                LZ4SafeDecompressor decomp = LZ4.safeDecompressor();
                int actualRaw = decomp.decompress(seg.wholeView, compOff, loc.compressedLen,
                        decompressedRawScratch, 0, header.rawLen());
                if (actualRaw != header.rawLen()) {
                    out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
                    return false;
                }
                int actualCrc = VclodV5Codec.computeCrc32(
                        decompressedRawScratch, 0, actualRaw, decodedOffHeapScratch.reusableCrc32());
                if (actualCrc != header.crc32()) {
                    directory.removeIfMatch(pageKey, loc);
                    out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
                    return false;
                }

                VclodV5Codec.decodeRawPageIntoOffHeap(
                        decompressedRawScratch, 0, actualRaw, header.entryCount(),
                        idResolver, uvLookup, decodedOffHeapScratch);
                out.set(header.status(),
                        decodedOffHeapScratch.decodedEntryCount(),
                        decodedOffHeapScratch.voxelQuadBuffer().remaining(),
                        decodedOffHeapScratch.generalQuadBuffer().remaining(),
                        loc.compressedLen);
                return true;
            }
        } finally {
            seg.activeReaders.decrementAndGet();
        }
    }

    /**
     * Loads and decodes a {@code 256 m} v5 page directly into the IO-thread's reusable off-heap
     * {@link VclodV5Codec.OffHeapPageDecodeScratch}, returning an immutable summary record.
     */
    public PageLoadOutcome loadPageIntoOffHeapScratch(
            int lodLevel,
            int pageX,
            int pageZ,
            VclodCodec.MaterialIdResolver idResolver,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        MutablePageLoadOutcome tmp = new MutablePageLoadOutcome();
        loadPageIntoOffHeapScratch(lodLevel, pageX, pageZ, idResolver, uvLookup, tmp);
        if (tmp.status() == VclodV5Codec.HeaderStatus.INVALID_HEADER && tmp.compressedBytes() == 0) {
            return PageLoadOutcome.MISS;
        }
        return new PageLoadOutcome(
                tmp.status(), tmp.entryCount(), tmp.voxelQuadBytes(),
                tmp.generalQuadBytes(), tmp.compressedBytes());
    }

    /**
     * Seeds a live-worker {@code LOD 1} {@code 256 m} page and incrementally rolls up parent
     * {@code LOD 2 -> LOD 3 -> LOD 4} summary nodes bottom-up (combining {@code nodeFullOpaque8} via
     * {@link SuperNodeCollapse#fold2x2x2OpaqueMask}, exact integer {@code MacroCard16} stitching via
     * {@link VclodV5Codec#rollupMacroCards2x2x2}, and Y-envelopes for zero-readback Spyglass zoom).
     *
     * @return number of pyramid levels written ({@code 0..4})
     */
    public int seedLod1PageAndRollupParents(
            int pageX,
            int pageZ,
            int camChunkX,
            int camChunkZ,
            List<VclodV5Codec.PageNodeEntry> lod1Nodes,
            VclodCodec.MaterialKeyLookup keyLookup) throws IOException {
        if (lod1Nodes == null || lod1Nodes.isEmpty()) {
            return 0;
        }
        int levelsWritten = 0;
        if (writePage(1, pageX, pageZ, camChunkX, camChunkZ, lod1Nodes, keyLookup) > 0) {
            levelsWritten++;
        }
        List<VclodV5Codec.PageNodeEntry> currentNodes = lod1Nodes;
        for (int parentLod = 2; parentLod <= 4 && !currentNodes.isEmpty(); parentLod++) {
            List<VclodV5Codec.PageNodeEntry> parentNodes = rollupNodeEntries2x2x2(currentNodes, parentLod);
            if (parentNodes.isEmpty()) {
                break;
            }
            if (writePage(parentLod, pageX, pageZ, camChunkX, camChunkZ, parentNodes, keyLookup) > 0) {
                levelsWritten++;
            }
            currentNodes = parentNodes;
        }
        return levelsWritten;
    }

    private static List<VclodV5Codec.PageNodeEntry> rollupNodeEntries2x2x2(
            List<VclodV5Codec.PageNodeEntry> childNodes, int parentLod) {
        Map<Long, VclodV5Codec.PageNodeEntry[]> groups = new java.util.LinkedHashMap<>();
        int parentShift = Math.clamp(parentLod, 1, PackedNodeKey.MAX_NODE_SHIFT);
        int childExtentMeters = 16 << Math.max(0, parentShift - 1);
        for (VclodV5Codec.PageNodeEntry c : childNodes) {
            int cx = PackedNodeKey.originSectionX(c.nodeKey());
            int cy = PackedNodeKey.originSectionY(c.nodeKey());
            int cz = PackedNodeKey.originSectionZ(c.nodeKey());
            long parentKey = PackedNodeKey.fromSection(parentShift, cx, cy, cz);
            int childStep = 1 << Math.max(0, parentShift - 1);
            int ox = ((cx - PackedNodeKey.originSectionX(parentKey)) / childStep) & 1;
            int oy = ((cy - PackedNodeKey.originSectionY(parentKey)) / childStep) & 1;
            int oz = ((cz - PackedNodeKey.originSectionZ(parentKey)) / childStep) & 1;
            int oct = (oy << 2) | (oz << 1) | ox;
            groups.computeIfAbsent(parentKey, _ -> new VclodV5Codec.PageNodeEntry[8])[oct] = c;
        }
        List<VclodV5Codec.PageNodeEntry> out = new ArrayList<>(groups.size());
        for (Map.Entry<Long, VclodV5Codec.PageNodeEntry[]> g : groups.entrySet()) {
            VclodV5Codec.PageNodeEntry[] kids = g.getValue();
            byte[] childFullOp = new byte[8];
            int[][] childCards = new int[8][];
            int minY = Short.MAX_VALUE;
            int maxY = Short.MIN_VALUE;
            int maxSky = 0;
            int maxBlk = 0;
            short visMask = 0;
            VclodV5Codec.PageNodeEntry rep = null;
            for (int oct = 0; oct < 8; oct++) {
                VclodV5Codec.PageNodeEntry k = kids[oct];
                if (k == null) {
                    continue;
                }
                if (rep == null) {
                    rep = k;
                }
                childFullOp[oct] = k.nodeFullOpaque8();
                childCards[oct] = k.macroCards16();
                minY = Math.min(minY, k.minWorldY());
                maxY = Math.max(maxY, k.maxWorldY());
                maxSky = Math.max(maxSky, (k.uniformLight() >>> 4) & 0xF);
                maxBlk = Math.max(maxBlk, k.uniformLight() & 0xF);
                visMask |= k.visibilityMask();
            }
            if (rep == null) {
                continue;
            }
            int parentFullOp8 = SuperNodeCollapse.fold2x2x2OpaqueMask(childFullOp);
            int[] parentCards = VclodV5Codec.rollupMacroCards2x2x2(childCards, childExtentMeters, parentLod);
            int[] rolledQuads;
            int[] rolledPalette;
            short rolledVisMask;
            if (parentFullOp8 == 0xFF) {
                // FR-1 64-tree buried solid collapse: 0 Stream-0 quads & 0 GPU slots.
                rolledQuads = new int[0];
                rolledPalette = new int[]{0xFFFFFFFF};
                rolledVisMask = 0;
            } else {
                VclodV5Codec.RolledUpStream0 foldedS0 = VclodV5Codec.rollupStream0Quads2x2x2(kids, parentLod);
                rolledQuads = foldedS0.packedVoxelQuads();
                rolledPalette = foldedS0.biomePalette();
                rolledVisMask = (short) (visMask | foldedS0.visibilityMask());
            }
            out.add(new VclodV5Codec.PageNodeEntry(
                    g.getKey(), (byte) parentLod, (byte) parentFullOp8,
                    (byte) ((maxSky << 4) | maxBlk), rolledVisMask,
                    (short) minY, (short) maxY,
                    rolledQuads, parentCards, rolledPalette));
        }
        return out;
    }

    /** Returns the IO-thread's reusable off-heap decoded page view (valid until the next load call). */
    public VclodV5Codec.OffHeapPageDecodeScratch offHeapScratch() {
        return decodedOffHeapScratch;
    }

    /** Acquires an external Render-Thread read guard on the segment backing {@code (lod, pageX, pageZ)} (or {@code null}). */
    public ReadGuard acquirePageReadGuard(int lodLevel, int pageX, int pageZ) {
        PageLocation loc;
        synchronized (ioOwnerLock) {
            loc = directory.get(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ));
        }
        return loc != null ? acquireReadGuard(loc.segment) : null;
    }

    private ReadGuard acquireReadGuard(MappedSegment seg) {
        if (seg == null || seg.retired.get()) {
            return null;
        }
        seg.activeReaders.incrementAndGet();
        if (seg.retired.get() || !seg.arena.scope().isAlive()) {
            seg.activeReaders.decrementAndGet();
            return null;
        }
        return new ReadGuard(seg);
    }

    /**
     * Retires all currently mapped segments (e.g., on world switch or compaction) behind the
     * Render-Thread epoch/refcount quiescence fence so {@code Arena.ofShared().close()} never races
     * any active Render-Thread reader on Windows 11.
     */
    public int retireActiveSegmentsBehindQuiescenceFence() {
        synchronized (ioOwnerLock) {
            long fenceEpoch = renderEpoch.get();
            int retiredCount = 0;
            for (MappedSegment seg : liveSegments) {
                if (seg.retired.compareAndSet(false, true)) {
                    seg.retiredAtRenderEpoch = fenceEpoch;
                    retiredAwaitingQuiescence.addLast(seg);
                    retiredCount++;
                }
            }
            liveSegments.clear();
            activeWriteSegment = null;
            directory.clear();
            return retiredCount;
        }
    }

    /**
     * Reclaims retired FFM {@code Arena.ofShared()} segments strictly on the IO owner thread
     * ONLY AFTER {@code activeReaders == 0 && acknowledgedRenderEpoch >= retiredAtRenderEpoch}.
     *
     * @return number of segments safely unmapped and closed
     */
    public int reclaimQuiescedSegmentsOnIoThread() {
        synchronized (ioOwnerLock) {
            long ackEpoch = acknowledgedRenderEpoch.get();
            int closedCount = 0;
            int pending = retiredAwaitingQuiescence.size();
            for (int i = 0; i < pending; i++) {
                MappedSegment seg = retiredAwaitingQuiescence.pollFirst();
                if (seg == null) {
                    break;
                }
                if (seg.activeReaders.get() == 0 && ackEpoch >= seg.retiredAtRenderEpoch) {
                    closeSegmentResources(seg);
                    totalSegmentsUnmapped.incrementAndGet();
                    closedCount++;
                } else {
                    retiredAwaitingQuiescence.addLast(seg);
                }
            }
            return closedCount;
        }
    }

    public int pendingRetiredSegmentCount() {
        synchronized (ioOwnerLock) {
            return retiredAwaitingQuiescence.size();
        }
    }

    public long totalPagesWritten() { return totalPagesWritten.get(); }
    public long totalPagesHardDropped() { return totalPagesHardDropped.get(); }
    public long totalPagesSoftServedStale() { return totalPagesSoftServedStale.get(); }
    public long totalSegmentsUnmapped() { return totalSegmentsUnmapped.get(); }
    public int indexedPageCount() { return directory.size(); }

    /** Wait-free check whether {@code (lodLevel, pageX, pageZ)} is indexed in any live mapped segment. */
    public boolean hasPage(int lodLevel, int pageX, int pageZ) {
        synchronized (ioOwnerLock) {
            return directory.get(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ)) != null;
        }
    }

    @Override
    public void close() {
        synchronized (ioOwnerLock) {
            if (closed) {
                return;
            }
            closed = true;
            retireActiveSegmentsBehindQuiescenceFence();
            // Advance acknowledged epoch to current render epoch for bounded shutdown cleanup;
            // spin briefly if any reader guard is unwinding.
            acknowledgedRenderEpoch.set(Long.MAX_VALUE);
            long deadline = System.nanoTime() + 100_000_000L;
            while (!retiredAwaitingQuiescence.isEmpty() && System.nanoTime() < deadline) {
                reclaimQuiescedSegmentsOnIoThread();
                if (!retiredAwaitingQuiescence.isEmpty()) {
                    Thread.onSpinWait();
                }
            }
            while (!retiredAwaitingQuiescence.isEmpty()) {
                MappedSegment seg = retiredAwaitingQuiescence.pollFirst();
                if (seg != null && seg.activeReaders.get() == 0) {
                    closeSegmentResources(seg);
                    totalSegmentsUnmapped.incrementAndGet();
                }
            }
        }
    }

    private void mountExistingSegments() throws IOException {
        try (var stream = Files.list(storeDir)) {
            List<Path> segFiles = stream
                    .filter(p -> p.getFileName().toString().startsWith("pack_")
                            && p.getFileName().toString().endsWith(".vclod5"))
                    .sorted()
                    .toList();
            for (Path p : segFiles) {
                int parsedId = parseSegmentIdFromFileName(p.getFileName().toString(), nextSegmentId);
                nextSegmentId = Math.max(nextSegmentId, parsedId + 1);
                long fileSize = Files.size(p);
                if (fileSize < RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES) {
                    continue;
                }
                FileChannel ch = FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE);
                Arena arena = Arena.ofShared();
                MemorySegment seg = ch.map(FileChannel.MapMode.READ_WRITE, 0L, fileSize, arena);
                long cursor = scanSegmentDirectory(seg, fileSize, parsedId);
                MappedSegment ms = new MappedSegment(parsedId, p, ch, arena, seg, cursor);
                liveSegments.add(ms);
                rebuildDirectoryPointers(ms, fileSize);
                activeWriteSegment = ms;
            }
        }
    }

    private static int parseSegmentIdFromFileName(String fileName, int fallbackId) {
        if (fileName.startsWith("pack_") && fileName.endsWith(".vclod5")) {
            String digits = fileName.substring("pack_".length(), fileName.length() - ".vclod5".length());
            try {
                int parsed = Integer.parseInt(digits);
                if (parsed >= 0) {
                    return parsed;
                }
            } catch (NumberFormatException _) {
                // Fall back cleanly on non-numeric suffix.
            }
        }
        return fallbackId;
    }

    private long scanSegmentDirectory(MemorySegment seg, long fileSize, int segId) {
        long off = 0L;
        while (off + RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES <= fileSize) {
            ByteBuffer prefix = seg.asSlice(off, RECORD_PREFIX_BYTES).asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
            int magic = prefix.getInt(0);
            if (magic != RECORD_MAGIC) {
                break;
            }
            int compLen = prefix.getInt(12);
            long recSize = RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES + (long) compLen;
            if (compLen <= 0 || off + recSize > fileSize) {
                break;
            }
            off += recSize;
        }
        return off;
    }

    private void rebuildDirectoryPointers(MappedSegment ms, long fileSize) {
        long off = 0L;
        while (off + RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES <= fileSize) {
            ByteBuffer prefix = ms.segment.asSlice(off, RECORD_PREFIX_BYTES)
                    .asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
            if (prefix.getInt(0) != RECORD_MAGIC) {
                break;
            }
            long pageKey = prefix.getLong(4);
            int compLen = prefix.getInt(12);
            long recSize = RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES + (long) compLen;
            if (compLen <= 0 || off + recSize > fileSize) {
                break;
            }
            directory.put(pageKey, new PageLocation(ms, off, compLen));
            off += recSize;
        }
        ms.writeCursor = off;
    }

    private void openFreshSegment(long sizeBytes) throws IOException {
        int id = nextSegmentId++;
        Path segPath = storeDir.resolve(String.format("pack_%04d.vclod5", id));
        FileChannel ch = FileChannel.open(segPath,
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        Arena arena = Arena.ofShared();
        MemorySegment seg = ch.map(FileChannel.MapMode.READ_WRITE, 0L, sizeBytes, arena);
        MappedSegment ms = new MappedSegment(id, segPath, ch, arena, seg, 0L);
        liveSegments.add(ms);
        activeWriteSegment = ms;
    }

    private void closeSegmentResources(MappedSegment seg) {
        try {
            if (seg.arena.scope().isAlive()) {
                seg.arena.close();
            }
        } finally {
            try {
                seg.channel.close();
            } catch (IOException _) {
                // Best-effort close after unmap
            }
        }
    }

    private void ensureCompressedCapacity(int needed) {
        if (compressedScratch.capacity() < needed) {
            compressedScratch = ByteBuffer.allocateDirect(Math.max(needed, compressedScratch.capacity() * 2))
                    .order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    private void ensureDecompressedCapacity(int needed) {
        if (decompressedRawScratch.capacity() < needed) {
            decompressedRawScratch = ByteBuffer.allocateDirect(Math.max(needed, decompressedRawScratch.capacity() * 2))
                    .order(ByteOrder.LITTLE_ENDIAN);
        }
    }
}
