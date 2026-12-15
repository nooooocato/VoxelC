package dev.voxelc.lod.storage;

import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodQuadrantFraming;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;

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
    private static final int RECORD_PREFIX_BYTES = VclodV5SegmentFormat.RECORD_PREFIX_BYTES;

    private static final long COMPACT_MIN_DEAD_BYTES = 8L * 1024L * 1024L;
    private static final long COMPACT_DEAD_PERCENT_THRESHOLD = 35L;

    /**
     * Thread-safe parallel CPU-encoded {@code 28 B v5 header + LZ4 compressed payload} ready for
     * zero-recompression sequential segment append on the single IO writer thread.
     */
    public record PreEncodedPage(
            int lodLevel,
            int pageX,
            int pageZ,
            byte[] v5HeaderAndCompressedPayload,
            boolean containsFine1m) {
        public PreEncodedPage(int lodLevel, int pageX, int pageZ, byte[] v5HeaderAndCompressedPayload) {
            this(lodLevel, pageX, pageZ, v5HeaderAndCompressedPayload, false);
        }
    }

    private static final class EncoderScratch {
        final VclodCodec.ReusableByteBuffer rawScratch = new VclodCodec.ReusableByteBuffer(65_536);
        byte[] compScratch = new byte[65_536];

        byte[] ensureCompCapacity(int needed) {
            if (compScratch.length < needed) {
                compScratch = new byte[Math.max(needed, compScratch.length << 1)];
            }
            return compScratch;
        }
    }

    private static final ThreadLocal<EncoderScratch> THREAD_ENCODER_SCRATCH =
            ThreadLocal.withInitial(EncoderScratch::new);

    /** Per-thread reusable off-heap scratch buffers enabling lock-free concurrent page reads. */
    public static final class ReaderScratch {
        private ByteBuffer decompressedRaw = ByteBuffer.allocateDirect(131_072).order(ByteOrder.LITTLE_ENDIAN);
        private final VclodV5Codec.OffHeapPageDecodeScratch decoded =
                new VclodV5Codec.OffHeapPageDecodeScratch(131_072, 131_072);
        private final MutablePageLoadOutcome outcome = new MutablePageLoadOutcome();

        public VclodV5Codec.OffHeapPageDecodeScratch decoded() {
            return decoded;
        }

        public MutablePageLoadOutcome outcome() {
            return outcome;
        }

        ByteBuffer ensureDecompressedCapacity(int needed) {
            if (decompressedRaw.capacity() < needed) {
                decompressedRaw = ByteBuffer.allocateDirect(Math.max(needed, decompressedRaw.capacity() * 2))
                        .order(ByteOrder.LITTLE_ENDIAN);
            }
            decompressedRaw.clear();
            return decompressedRaw;
        }
    }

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
        long liveBytes;
        boolean deleteOnClose;
        boolean hasDirtyWrites;
        boolean flushDirtyOnUnmap;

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

    private record PageLocation(
            MappedSegment segment,
            long recordOffset,
            int compressedLen,
            int entryCount,
            int rawCrc32,
            int geometryEpoch,
            long opticalPolicyHash) {
    }

    private final Path storeDir;
    private final long segmentSizeBytes;
    private final int expectedGeometryEpoch;
    private final long expectedOpticalPolicyHash;
    private final BlockCompressor compressor;
    private final Object ioOwnerLock = new Object();

    // Reusable off-heap cached IO scratch buffers (writer + lazily allocated single-thread load API).
    private final VclodCodec.ReusableByteBuffer encodeRawScratch = new VclodCodec.ReusableByteBuffer(65_536);
    private ByteBuffer compressedScratch = ByteBuffer.allocateDirect(65_536).order(ByteOrder.LITTLE_ENDIAN);
    private ByteBuffer decompressedRawScratch;
    private VclodV5Codec.OffHeapPageDecodeScratch decodedOffHeapScratch;

    /**
     * Wait-free single-writer multi-reader primitive long-to-PageLocation hash table (0 B heap allocation
     * on concurrent lookups). Mutations occur strictly under {@code ioOwnerLock}; rehashes and clears
     * publish a fresh immutable {@link Table} reference atomically without mutating in-flight reader tables.
     */
    private static final class PrimitivePageDirectory {
        private static final long EMPTY_KEY = Long.MIN_VALUE;
        private static final VarHandle LONG_ARRAY_VH = MethodHandles.arrayElementVarHandle(long[].class);
        private static final VarHandle OBJ_ARRAY_VH = MethodHandles.arrayElementVarHandle(PageLocation[].class);

        private static final class Table {
            final long[] keys;
            final PageLocation[] values;
            final int mask;

            Table(int capPow2) {
                this.keys = new long[capPow2];
                Arrays.fill(this.keys, EMPTY_KEY);
                this.values = new PageLocation[capPow2];
                this.mask = capPow2 - 1;
            }
        }

        private volatile Table table;
        private volatile int size;
        private int usedSlots;

        PrimitivePageDirectory(int initialCapPow2) {
            int cap = Integer.highestOneBit(Math.max(16, initialCapPow2 - 1)) << 1;
            this.table = new Table(cap);
        }

        PageLocation get(long key) {
            Table t = this.table;
            long[] ks = t.keys;
            PageLocation[] vs = t.values;
            int m = t.mask;
            int idx = mix(key) & m;
            while (true) {
                long k = (long) LONG_ARRAY_VH.getAcquire(ks, idx);
                if (k == key) {
                    return (PageLocation) OBJ_ARRAY_VH.getAcquire(vs, idx);
                }
                if (k == EMPTY_KEY) {
                    return null;
                }
                idx = (idx + 1) & m;
            }
        }

        PageLocation put(long key, PageLocation val) {
            Table t = this.table;
            if ((usedSlots + 1) * 2 >= t.keys.length) {
                int targetCap = (size + 1) * 4 >= t.keys.length ? (t.keys.length << 1) : t.keys.length;
                rehash(targetCap);
                t = this.table;
            }
            long[] ks = t.keys;
            PageLocation[] vs = t.values;
            int m = t.mask;
            int idx = mix(key) & m;
            while (true) {
                long k = ks[idx];
                if (k == EMPTY_KEY) {
                    OBJ_ARRAY_VH.setRelease(vs, idx, val);
                    LONG_ARRAY_VH.setRelease(ks, idx, key);
                    usedSlots++;
                    size++;
                    return null;
                }
                if (k == key) {
                    PageLocation prev = vs[idx];
                    OBJ_ARRAY_VH.setRelease(vs, idx, val);
                    if (prev == null && val != null) {
                        size++;
                    }
                    return prev;
                }
                idx = (idx + 1) & m;
            }
        }

        boolean removeIfMatch(long key, PageLocation expected) {
            Table t = this.table;
            long[] ks = t.keys;
            PageLocation[] vs = t.values;
            int m = t.mask;
            int idx = mix(key) & m;
            while (true) {
                long k = ks[idx];
                if (k == EMPTY_KEY) {
                    return false;
                }
                if (k == key) {
                    if (vs[idx] == expected) {
                        OBJ_ARRAY_VH.setRelease(vs, idx, null);
                        size = Math.max(0, size - 1);
                        return true;
                    }
                    return false;
                }
                idx = (idx + 1) & m;
            }
        }

        void forEachLive(EntryVisitor visitor) {
            Table t = this.table;
            long[] ks = t.keys;
            PageLocation[] vs = t.values;
            for (int i = 0; i < ks.length; i++) {
                long k = (long) LONG_ARRAY_VH.getAcquire(ks, i);
                if (k != EMPTY_KEY) {
                    PageLocation v = (PageLocation) OBJ_ARRAY_VH.getAcquire(vs, i);
                    if (v != null) {
                        visitor.accept(k, v);
                    }
                }
            }
        }

        @FunctionalInterface
        interface EntryVisitor {
            void accept(long pageKey, PageLocation loc);
        }

        void clear() {
            this.table = new Table(16);
            this.size = 0;
            this.usedSlots = 0;
        }

        int size() {
            return size;
        }

        long[] copyKeysForGeometryEpoch(int expectedEpoch) {
            Table t = this.table;
            long[] ks = t.keys;
            PageLocation[] vs = t.values;
            long[] out = new long[Math.max(0, size)];
            int w = 0;
            for (int i = 0; i < ks.length; i++) {
                long k = (long) LONG_ARRAY_VH.getAcquire(ks, i);
                if (k != EMPTY_KEY) {
                    PageLocation loc = (PageLocation) OBJ_ARRAY_VH.getAcquire(vs, i);
                    if (loc != null && loc.geometryEpoch == expectedEpoch) {
                        if (w == out.length) {
                            out = Arrays.copyOf(out, Math.max(16, out.length << 1));
                        }
                        out[w++] = k;
                    }
                }
            }
            return w == out.length ? out : Arrays.copyOf(out, w);
        }

        private void rehash(int newCap) {
            Table old = this.table;
            long[] oldK = old.keys;
            PageLocation[] oldV = old.values;
            Table next = new Table(newCap);
            long[] nk = next.keys;
            PageLocation[] nv = next.values;
            int nm = next.mask;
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
            this.table = next;
            this.usedSlots = count;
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
    private long liveIndexedRecordBytes;

    private final VclodStatic1mDiskLru static1mLru;
    private final CRC32 writeCrcScratch = new CRC32();
    private final AtomicLong renderEpoch = new AtomicLong(0L);
    private final AtomicLong acknowledgedRenderEpoch = new AtomicLong(0L);
    private final AtomicLong totalPagesWritten = new AtomicLong(0L);
    private final AtomicLong totalPagesSkippedUnchanged = new AtomicLong(0L);
    private final AtomicLong totalBytesWritten = new AtomicLong(0L);
    private final AtomicLong fine1mBytesWritten = new AtomicLong(0L);
    private volatile long fine1mBudgetBytes;
    private final AtomicLong totalPagesHardDropped = new AtomicLong(0L);
    private final AtomicLong totalPagesSoftServedStale = new AtomicLong(0L);
    private final AtomicLong totalSegmentsUnmapped = new AtomicLong(0L);
    private final AtomicLong totalCompactions = new AtomicLong(0L);
    private final AtomicLong totalSegmentsDeleted = new AtomicLong(0L);
    private final AtomicLong totalCloseFlushes = new AtomicLong(0L);
    private final AtomicInteger retiredSegmentCount = new AtomicInteger(0);
    private volatile boolean closed;

    public VclodPyramidDiskStore(Path storeDir, int expectedGeometryEpoch, long expectedOpticalPolicyHash)
            throws IOException {
        this(storeDir, DEFAULT_SEGMENT_BYTES, expectedGeometryEpoch, expectedOpticalPolicyHash,
                BlockCompressors.discoverFast(), VclodStatic1mDiskLru.DEFAULT_MAX_BYTES);
    }

    public VclodPyramidDiskStore(
            Path storeDir, int expectedGeometryEpoch, long expectedOpticalPolicyHash, BlockCompressor compressor)
            throws IOException {
        this(storeDir, DEFAULT_SEGMENT_BYTES, expectedGeometryEpoch, expectedOpticalPolicyHash,
                compressor, VclodStatic1mDiskLru.DEFAULT_MAX_BYTES);
    }

    public VclodPyramidDiskStore(
            Path storeDir, long segmentSizeBytes, int expectedGeometryEpoch, long expectedOpticalPolicyHash)
            throws IOException {
        this(storeDir, segmentSizeBytes, expectedGeometryEpoch, expectedOpticalPolicyHash,
                BlockCompressors.discoverFast(), VclodStatic1mDiskLru.DEFAULT_MAX_BYTES);
    }

    public VclodPyramidDiskStore(
            Path storeDir,
            long segmentSizeBytes,
            int expectedGeometryEpoch,
            long expectedOpticalPolicyHash,
            BlockCompressor compressor)
            throws IOException {
        this(storeDir, segmentSizeBytes, expectedGeometryEpoch, expectedOpticalPolicyHash,
                compressor, VclodStatic1mDiskLru.DEFAULT_MAX_BYTES);
    }

    public VclodPyramidDiskStore(
            Path storeDir,
            long segmentSizeBytes,
            int expectedGeometryEpoch,
            long expectedOpticalPolicyHash,
            BlockCompressor compressor,
            long max1mDiskBytes)
            throws IOException {
        this.storeDir = Objects.requireNonNull(storeDir, "storeDir");
        this.segmentSizeBytes = Math.max(64L * 1024L, segmentSizeBytes);
        this.expectedGeometryEpoch = expectedGeometryEpoch;
        this.expectedOpticalPolicyHash = expectedOpticalPolicyHash;
        this.compressor = Objects.requireNonNull(compressor, "compressor");
        this.fine1mBudgetBytes = Math.max(0L, max1mDiskBytes);
        this.static1mLru = new VclodStatic1mDiskLru(this.fine1mBudgetBytes);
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
        return writePageInternal(
                lodLevel, pageX, pageZ, camChunkX, camChunkZ, true,
                nodes, keyLookup, geometryEpoch, opticalPolicyHash);
    }

    /**
     * Appends a live-explored {@code 256 m} page unconditionally (bypassing live camera radius
     * rejection so delayed background flushes or teleports never silently drop baked terrain).
     */
    public int writePageUnbounded(
            int lodLevel,
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> nodes,
            VclodCodec.MaterialKeyLookup keyLookup) throws IOException {
        return writePageUnbounded(lodLevel, pageX, pageZ, nodes, List.of(), keyLookup);
    }

    /** Appends a live-explored {@code 256 m} page with sparse {@code <= 8/page} beacons unconditionally. */
    public int writePageUnbounded(
            int lodLevel,
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> nodes,
            List<VclodV5Codec.PageBeacon> beacons,
            VclodCodec.MaterialKeyLookup keyLookup) throws IOException {
        return writePageInternal(
                lodLevel, pageX, pageZ, 0, 0, false,
                nodes, beacons, keyLookup, expectedGeometryEpoch, expectedOpticalPolicyHash);
    }

    /** Fast world-exit write persisting only {@code LOD 1} keyed per {@code 128 m (1, rx, rz)} quadrant. */
    public int writeLod1OnlyUnbounded(
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> lod1Nodes,
            VclodCodec.MaterialKeyLookup keyLookup) throws IOException {
        if (lod1Nodes == null || lod1Nodes.isEmpty()) {
            return 0;
        }
        List<VclodV5Codec.PageNodeEntry>[] byQuad = VclodQuadrantFraming.splitPageNodesByQuadrant(lod1Nodes);
        int totalComp = 0;
        for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
            if (!byQuad[q].isEmpty()) {
                int rx = VclodQuadrantFraming.quadrantXFromPage(pageX, q);
                int rz = VclodQuadrantFraming.quadrantZFromPage(pageZ, q);
                totalComp += writePageUnbounded(1, rx, rz, byQuad[q], keyLookup);
            }
        }
        return totalComp;
    }

    /** Persists one single {@code 128 m} {@code (1, regionX, regionZ)} quadrant unconditionally. */
    public int writeLod1QuadrantUnbounded(
            int regionX,
            int regionZ,
            List<VclodV5Codec.PageNodeEntry> quadrantNodes,
            VclodCodec.MaterialKeyLookup keyLookup) throws IOException {
        return writeLod1QuadrantUnbounded(regionX, regionZ, quadrantNodes, List.of(), keyLookup);
    }

    /** Persists one single {@code 128 m} {@code (1, regionX, regionZ)} quadrant with beacons unconditionally. */
    public int writeLod1QuadrantUnbounded(
            int regionX,
            int regionZ,
            List<VclodV5Codec.PageNodeEntry> quadrantNodes,
            List<VclodV5Codec.PageBeacon> beacons,
            VclodCodec.MaterialKeyLookup keyLookup) throws IOException {
        return writePageUnbounded(
                1, regionX, regionZ, quadrantNodes != null ? quadrantNodes : List.of(), beacons, keyLookup);
    }

    private int writePageInternal(
            int lodLevel,
            int pageX,
            int pageZ,
            int camChunkX,
            int camChunkZ,
            boolean enforceRadiusBudget,
            List<VclodV5Codec.PageNodeEntry> nodes,
            VclodCodec.MaterialKeyLookup keyLookup,
            int geometryEpoch,
            long opticalPolicyHash) throws IOException {
        return writePageInternal(
                lodLevel, pageX, pageZ, camChunkX, camChunkZ, enforceRadiusBudget,
                nodes, List.of(), keyLookup, geometryEpoch, opticalPolicyHash);
    }

    private int writePageInternal(
            int lodLevel,
            int pageX,
            int pageZ,
            int camChunkX,
            int camChunkZ,
            boolean enforceRadiusBudget,
            List<VclodV5Codec.PageNodeEntry> nodes,
            List<VclodV5Codec.PageBeacon> beacons,
            VclodCodec.MaterialKeyLookup keyLookup,
            int geometryEpoch,
            long opticalPolicyHash) throws IOException {
        if (enforceRadiusBudget) {
            int pageCenterChunkX = VclodQuadrantFraming.unitCenterChunk(lodLevel, pageX);
            int pageCenterChunkZ = VclodQuadrantFraming.unitCenterChunk(lodLevel, pageZ);
            int chebChunks = Math.max(Math.abs(pageCenterChunkX - camChunkX), Math.abs(pageCenterChunkZ - camChunkZ));
            if (!VclodV5Codec.isLodAllowedAtRadiusChunks(lodLevel, chebChunks)) {
                return 0;
            }
        }
        synchronized (ioOwnerLock) {
            if (closed) {
                return 0;
            }
            GateResult gated = applyFine1mWriteGate(lodLevel, nodes);
            List<VclodV5Codec.PageNodeEntry> effectiveNodes = gated.nodes();
            int rawLen = VclodV5Codec.encodeRawPage(effectiveNodes, beacons, keyLookup, encodeRawScratch);
            byte[] rawArr = encodeRawScratch.array();
            ByteBuffer rawWrap = ByteBuffer.wrap(rawArr, 0, rawLen).order(ByteOrder.LITTLE_ENDIAN);
            int crc32 = VclodV5Codec.computeCrc32(rawWrap, 0, rawLen);
            long pageKey = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
            PageLocation prev = directory.get(pageKey);
            if (prev != null
                    && prev.entryCount == effectiveNodes.size()
                    && prev.rawCrc32 == crc32
                    && prev.geometryEpoch == geometryEpoch
                    && prev.opticalPolicyHash == opticalPolicyHash) {
                totalPagesSkippedUnchanged.incrementAndGet();
                return 0;
            }

            int maxComp = compressor.maxCompressedLength(rawLen);
            ensureCompressedCapacity(maxComp);
            compressedScratch.clear();
            int compLen = compressor.compress(rawWrap, 0, rawLen, compressedScratch, 0, maxComp);

            long totalRecordBytes = recordTotalBytes(compLen);
            if (activeWriteSegment == null
                    || activeWriteSegment.writeCursor + totalRecordBytes > activeWriteSegment.segment.byteSize()) {
                openFreshSegment(Math.max(segmentSizeBytes, totalRecordBytes + 4096L));
            }
            MappedSegment seg = activeWriteSegment;
            long recOff = seg.writeCursor;
            ByteBuffer compSlice = compressedScratch.slice(0, compLen);
            VclodSegmentRecordIo.writeCommittedRecord(
                    seg.segment, recOff, pageKey, compLen,
                    geometryEpoch, opticalPolicyHash, effectiveNodes.size(), rawLen, crc32,
                    compSlice, writeCrcScratch);

            seg.writeCursor = recOff + totalRecordBytes;
            seg.hasDirtyWrites = true;
            indexPut(pageKey, new PageLocation(
                    seg, recOff, compLen, effectiveNodes.size(), crc32, geometryEpoch, opticalPolicyHash));
            totalPagesWritten.incrementAndGet();
            totalBytesWritten.addAndGet(totalRecordBytes);
            updateStatic1mLruAfterWrite(pageKey, lodLevel, gated.hasFine1m(), compLen, totalRecordBytes);
            return compLen;
        }
    }

    /**
     * Thread-safe parallel CPU-only encoder producing a {@link PreEncodedPage} (28 B v5 header + LZ4-fast
     * compressed payload) completely outside {@code ioOwnerLock}. Returns {@code null} if the current
     * indexed page already has identical CRC32, entry count, and epoch/policy hashes.
     */
    public PreEncodedPage preEncodePage(
            int lodLevel,
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> nodes,
            VclodCodec.MaterialKeyLookup keyLookup) {
        return preEncodePage(lodLevel, pageX, pageZ, nodes, List.of(), keyLookup);
    }

    /** Thread-safe parallel CPU-only encoder with sparse {@code <= 8/page} {@link VclodV5Codec.PageBeacon}s. */
    public PreEncodedPage preEncodePage(
            int lodLevel,
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> nodes,
            List<VclodV5Codec.PageBeacon> beacons,
            VclodCodec.MaterialKeyLookup keyLookup) {
        if (closed || nodes == null || nodes.isEmpty() || lodLevel < 1 || lodLevel > 4) {
            return null;
        }
        GateResult gated = applyFine1mWriteGate(lodLevel, nodes);
        List<VclodV5Codec.PageNodeEntry> effectiveNodes = gated.nodes();
        EncoderScratch scratch = THREAD_ENCODER_SCRATCH.get();
        int rawLen = VclodV5Codec.encodeRawPage(effectiveNodes, beacons, keyLookup, scratch.rawScratch);
        byte[] rawArr = scratch.rawScratch.array();
        ByteBuffer rawWrap = ByteBuffer.wrap(rawArr, 0, rawLen).order(ByteOrder.LITTLE_ENDIAN);
        int crc32 = VclodV5Codec.computeCrc32(rawWrap, 0, rawLen);
        long pageKey = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        PageLocation prev = directory.get(pageKey);
        if (prev != null
                && prev.entryCount == effectiveNodes.size()
                && prev.rawCrc32 == crc32
                && prev.geometryEpoch == expectedGeometryEpoch
                && prev.opticalPolicyHash == expectedOpticalPolicyHash) {
            totalPagesSkippedUnchanged.incrementAndGet();
            return null;
        }
        int maxComp = compressor.maxCompressedLength(rawLen);
        byte[] compBuf = scratch.ensureCompCapacity(maxComp);
        int compLen = compressor.compress(rawArr, 0, rawLen, compBuf, 0, maxComp);
        byte[] out = new byte[VclodV5Codec.HEADER_BYTES + compLen];
        ByteBuffer outWrap = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5Codec.writeHeader(
                outWrap, 0, expectedGeometryEpoch, expectedOpticalPolicyHash, effectiveNodes.size(), rawLen, crc32);
        System.arraycopy(compBuf, 0, out, VclodV5Codec.HEADER_BYTES, compLen);
        return new PreEncodedPage(lodLevel, pageX, pageZ, out, gated.hasFine1m());
    }

    /**
     * Thread-safe parallel {@code LOD 1 -> LOD 2 -> LOD 3 -> LOD 4} rollup and LZ4-fast pre-encoding
     * completely off the single FFM writer thread.
     */
    public List<PreEncodedPage> preEncodeLod1AndRollupParents(
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> lod1Nodes,
            VclodCodec.MaterialKeyLookup keyLookup,
            BooleanSupplier abortRollup) {
        if (closed || lod1Nodes == null || lod1Nodes.isEmpty()) {
            return List.of();
        }
        List<PreEncodedPage> out = new ArrayList<>(7);
        List<VclodV5Codec.PageNodeEntry>[] byQuad = VclodQuadrantFraming.splitPageNodesByQuadrant(lod1Nodes);
        for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
            if (!byQuad[q].isEmpty()) {
                int rx = VclodQuadrantFraming.quadrantXFromPage(pageX, q);
                int rz = VclodQuadrantFraming.quadrantZFromPage(pageZ, q);
                PreEncodedPage l1Quad = preEncodePage(1, rx, rz, byQuad[q], keyLookup);
                if (l1Quad != null) {
                    out.add(l1Quad);
                }
            }
        }
        List<VclodV5Codec.PageNodeEntry> currentNodes = lod1Nodes;
        for (int parentLod = 2; parentLod <= 4 && !currentNodes.isEmpty(); parentLod++) {
            if (closed || (abortRollup != null && abortRollup.getAsBoolean())) {
                break;
            }
            List<VclodV5Codec.PageNodeEntry> parentNodes = VclodV5Codec.rollupLodLevel(
                    currentNodes, parentLod, abortRollup);
            if (parentNodes.isEmpty() || closed || (abortRollup != null && abortRollup.getAsBoolean())) {
                break;
            }
            PreEncodedPage encodedParent = preEncodePage(parentLod, pageX, pageZ, parentNodes, keyLookup);
            if (encodedParent != null) {
                out.add(encodedParent);
            }
            currentNodes = parentNodes;
        }
        return out;
    }

    /**
     * Appends a pre-encoded {@code 28 B v5 header + LZ4 compressed payload} produced by the
     * isolated child-JVM {@code .mca} baker directly into the active single-writer mapped segment
     * (zero re-compression, zero Windows {@code ERROR_USER_MAPPED_FILE}).
     *
     * @return compressed payload bytes appended, or {@code 0} if rejected by geometry epoch / store closed
     */
    /** Appends a {@link PreEncodedPage} and accounts for {@code fine1m} disk writes and LRU eviction. */
    public int appendPreEncodedPage(PreEncodedPage page) throws IOException {
        Objects.requireNonNull(page, "page");
        return appendPreEncodedPageInternal(
                page.lodLevel(), page.pageX(), page.pageZ(), page.v5HeaderAndCompressedPayload(), page.containsFine1m());
    }

    public int appendPreEncodedPage(
            int lodLevel, int pageX, int pageZ, byte[] v5HeaderAndCompressedPayload) throws IOException {
        return appendPreEncodedPageInternal(lodLevel, pageX, pageZ, v5HeaderAndCompressedPayload, false);
    }

    private int appendPreEncodedPageInternal(
            int lodLevel,
            int pageX,
            int pageZ,
            byte[] v5HeaderAndCompressedPayload,
            boolean containsFine1m) throws IOException {
        Objects.requireNonNull(v5HeaderAndCompressedPayload, "v5HeaderAndCompressedPayload");
        if (lodLevel < 1 || lodLevel > 4 || v5HeaderAndCompressedPayload.length <= VclodV5Codec.HEADER_BYTES) {
            return 0;
        }
        VclodV5Codec.PageHeader hdr = VclodV5Codec.parseAndValidateHeader(
                ByteBuffer.wrap(v5HeaderAndCompressedPayload, 0, VclodV5Codec.HEADER_BYTES)
                        .order(ByteOrder.LITTLE_ENDIAN),
                0, expectedGeometryEpoch, expectedOpticalPolicyHash);
        if (!hdr.isUsable()) {
            return 0;
        }
        int compLen = v5HeaderAndCompressedPayload.length - VclodV5Codec.HEADER_BYTES;
        synchronized (ioOwnerLock) {
            if (closed) {
                return 0;
            }
            long pageKey = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
            PageLocation prev = directory.get(pageKey);
            if (prev != null
                    && prev.entryCount == hdr.entryCount()
                    && prev.rawCrc32 == hdr.crc32()
                    && prev.geometryEpoch == hdr.geometryEpoch()
                    && prev.opticalPolicyHash == hdr.opticalPolicyHash()) {
                totalPagesSkippedUnchanged.incrementAndGet();
                return 0;
            }
            long totalRecordBytes = recordTotalBytes(compLen);
            if (activeWriteSegment == null
                    || activeWriteSegment.writeCursor + totalRecordBytes > activeWriteSegment.segment.byteSize()) {
                openFreshSegment(Math.max(segmentSizeBytes, totalRecordBytes + 4096L));
            }
            MappedSegment seg = activeWriteSegment;
            long recOff = seg.writeCursor;
            VclodSegmentRecordIo.writeCommittedPreEncodedRecord(
                    seg.segment, recOff, pageKey, compLen, v5HeaderAndCompressedPayload, writeCrcScratch);
            seg.writeCursor = recOff + totalRecordBytes;
            seg.hasDirtyWrites = true;
            indexPut(pageKey, new PageLocation(
                    seg, recOff, compLen, hdr.entryCount(), hdr.crc32(),
                    hdr.geometryEpoch(), hdr.opticalPolicyHash()));
            totalPagesWritten.incrementAndGet();
            totalBytesWritten.addAndGet(totalRecordBytes);
            updateStatic1mLruAfterWrite(pageKey, lodLevel, containsFine1m, compLen, totalRecordBytes);
            return compLen;
        }
    }

    /** Returns the expected binary {@code geometryEpoch} enforced by this pyramid store. */
    public int expectedGeometryEpoch() {
        return expectedGeometryEpoch;
    }

    /** Returns a snapshot of all indexed {@code (lod, pageX, pageZ)} keys matching {@link #expectedGeometryEpoch()}. */
    public long[] knownPageKeysSnapshot() {
        return directory.copyKeysForGeometryEpoch(expectedGeometryEpoch);
    }

    /**
     * Lock-free concurrent page load into a caller-owned {@link ReaderScratch}. Reads directly from
     * immutable appended bytes in the FFM {@code MemorySegment} guarded by per-segment {@code activeReaders}
     * refcount (zero contention against writer compression, flushing, or segment compaction).
     */
    public boolean loadPageConcurrent(
            int lodLevel,
            int pageX,
            int pageZ,
            VclodCodec.MaterialIdResolver idResolver,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            boolean expandGeneralQuads,
            ReaderScratch scratch) {
        Objects.requireNonNull(scratch, "scratch");
        MutablePageLoadOutcome out = scratch.outcome();
        if (closed) {
            out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
            return false;
        }
        long pageKey = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        // Retry once if a concurrent compaction retired the old segment right after our directory lookup.
        for (int attempt = 0; attempt < 2; attempt++) {
            if (closed) {
                out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
                return false;
            }
            PageLocation loc = directory.get(pageKey);
            if (loc == null) {
                out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
                return false;
            }
            MappedSegment seg = loc.segment;
            if (seg == null || seg.retired.get()) {
                continue;
            }
            seg.activeReaders.incrementAndGet();
            if (closed || seg.retired.get() || !seg.arena.scope().isAlive()) {
                seg.activeReaders.decrementAndGet();
                continue;
            }
            int decodeOutcome;
            try {
                decodeOutcome = decodePinnedRecordConcurrent(
                        loc, seg, idResolver, uvLookup, expandGeneralQuads, scratch, out);
            } finally {
                seg.activeReaders.decrementAndGet();
            }
            // Never acquire ioOwnerLock while activeReaders > 0 (avoids AB-BA deadlock with close()).
            if (decodeOutcome == DECODE_REMOVE_BAD_INDEX) {
                synchronized (ioOwnerLock) {
                    indexRemoveIfMatch(pageKey, loc);
                    static1mLru.remove(pageKey);
                }
                return false;
            }
            if (decodeOutcome == DECODE_HIT) {
                if (lodLevel == 1) {
                    static1mLru.touch(pageKey);
                }
                return true;
            }
            return false;
        }
        out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
        return false;
    }

    private static final int DECODE_MISS = 0;
    private static final int DECODE_HIT = 1;
    private static final int DECODE_REMOVE_BAD_INDEX = 2;

    private int decodePinnedRecordConcurrent(
            PageLocation loc,
            MappedSegment seg,
            VclodCodec.MaterialIdResolver idResolver,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            boolean expandGeneralQuads,
            ReaderScratch scratch,
            MutablePageLoadOutcome out) {
        long hdrOff = loc.recordOffset + RECORD_PREFIX_BYTES;
        long sliceBytes = (long) VclodV5Codec.HEADER_BYTES + loc.compressedLen;
        ByteBuffer recordSlice = seg.segment.asSlice(hdrOff, sliceBytes).asByteBuffer()
                .order(ByteOrder.LITTLE_ENDIAN);
        VclodV5Codec.OffHeapPageDecodeScratch decoded = scratch.decoded();
        VclodV5Codec.MutablePageHeader header = decoded.reusableHeader();
        VclodV5Codec.parseAndValidateHeaderInto(
                recordSlice, 0, expectedGeometryEpoch, expectedOpticalPolicyHash, header);
        if (header.status() == VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH) {
            totalPagesHardDropped.incrementAndGet();
            out.set(header.status(), 0, 0, 0, 0);
            return DECODE_REMOVE_BAD_INDEX;
        }
        if (!header.isUsable()) {
            out.set(header.status(), 0, 0, 0, 0);
            return DECODE_MISS;
        }
        if (header.isStale()) {
            totalPagesSoftServedStale.incrementAndGet();
        }
        ByteBuffer decompBuf = scratch.ensureDecompressedCapacity(header.rawLen());
        int actualRaw = compressor.decompress(
                recordSlice, VclodV5Codec.HEADER_BYTES, loc.compressedLen, decompBuf, 0, header.rawLen());
        if (actualRaw != header.rawLen()) {
            out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
            return DECODE_MISS;
        }
        int actualCrc = VclodV5Codec.computeCrc32(decompBuf, 0, actualRaw, decoded.reusableCrc32());
        if (actualCrc != header.crc32()) {
            out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
            return DECODE_REMOVE_BAD_INDEX;
        }
        VclodV5Codec.decodeRawPageIntoOffHeap(
                decompBuf, 0, actualRaw, header.entryCount(),
                idResolver, uvLookup, decoded, expandGeneralQuads);
        out.set(header.status(),
                decoded.decodedEntryCount(),
                decoded.voxelQuadBuffer().remaining(),
                expandGeneralQuads ? decoded.generalQuadBuffer().remaining() : 0,
                loc.compressedLen);
        return DECODE_HIT;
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
        return loadPageIntoOffHeapScratch(lodLevel, pageX, pageZ, idResolver, uvLookup, true, out);
    }

    /**
     * Loads and decodes a {@code 256 m} v5 page into off-heap scratch, optionally skipping
     * {@code MacroCard16 -> 80 B GeneralQuad} expansion when callers consume raw {@code MacroCard16}s.
     */
    public boolean loadPageIntoOffHeapScratch(
            int lodLevel,
            int pageX,
            int pageZ,
            VclodCodec.MaterialIdResolver idResolver,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            boolean expandGeneralQuads,
            MutablePageLoadOutcome out) {
        Objects.requireNonNull(out, "out");
        long pageKey = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        synchronized (ioOwnerLock) {
            if (closed) {
                out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
                return false;
            }
            PageLocation loc = directory.get(pageKey);
            if (loc == null) {
                out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
                return false;
            }
            MappedSegment seg = loc.segment;
            if (seg == null || seg.retired.get() || !seg.arena.scope().isAlive()) {
                out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
                return false;
            }
            seg.activeReaders.incrementAndGet();
            try {
                VclodV5Codec.OffHeapPageDecodeScratch decoded = ensureDecodedOffHeapScratch();
                int hdrOff = (int) (loc.recordOffset + RECORD_PREFIX_BYTES);
                VclodV5Codec.MutablePageHeader header = decoded.reusableHeader();
                VclodV5Codec.parseAndValidateHeaderInto(
                        seg.wholeView, hdrOff, expectedGeometryEpoch, expectedOpticalPolicyHash, header);
                if (header.status() == VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH) {
                    indexRemoveIfMatch(pageKey, loc);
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
                int actualRaw = compressor.decompress(seg.wholeView, compOff, loc.compressedLen,
                        decompressedRawScratch, 0, header.rawLen());
                if (actualRaw != header.rawLen()) {
                    out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
                    return false;
                }
                int actualCrc = VclodV5Codec.computeCrc32(
                        decompressedRawScratch, 0, actualRaw, decoded.reusableCrc32());
                if (actualCrc != header.crc32()) {
                    indexRemoveIfMatch(pageKey, loc);
                    out.set(VclodV5Codec.HeaderStatus.INVALID_HEADER, 0, 0, 0, 0);
                    return false;
                }

                VclodV5Codec.decodeRawPageIntoOffHeap(
                        decompressedRawScratch, 0, actualRaw, header.entryCount(),
                        idResolver, uvLookup, decoded, expandGeneralQuads);
                if (lodLevel == 1) {
                    static1mLru.touch(pageKey);
                }
                out.set(header.status(),
                        decoded.decodedEntryCount(),
                        decoded.voxelQuadBuffer().remaining(),
                        expandGeneralQuads ? decoded.generalQuadBuffer().remaining() : 0,
                        loc.compressedLen);
                return true;
            } finally {
                seg.activeReaders.decrementAndGet();
            }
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
        List<VclodV5Codec.PageNodeEntry>[] byQuad = VclodQuadrantFraming.splitPageNodesByQuadrant(lod1Nodes);
        boolean wroteLod1 = false;
        for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
            if (!byQuad[q].isEmpty()) {
                int rx = VclodQuadrantFraming.quadrantXFromPage(pageX, q);
                int rz = VclodQuadrantFraming.quadrantZFromPage(pageZ, q);
                if (writePage(1, rx, rz, camChunkX, camChunkZ, byQuad[q], keyLookup) > 0) {
                    wroteLod1 = true;
                }
            }
        }
        if (wroteLod1) {
            levelsWritten++;
        }
        List<VclodV5Codec.PageNodeEntry> currentNodes = lod1Nodes;
        for (int parentLod = 2; parentLod <= 4 && !currentNodes.isEmpty(); parentLod++) {
            List<VclodV5Codec.PageNodeEntry> parentNodes = VclodV5Codec.rollupLodLevel(currentNodes, parentLod);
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

    /**
     * Seeds a live-explored {@code LOD 1} {@code 256 m} page unconditionally and rolls up
     * {@code LOD 2..4} parents bottom-up, aborting cleanly between parent levels if
     * {@code abortRollup} turns {@code true} (e.g. during world exit).
     */
    public int seedLod1PageAndRollupParentsUnbounded(
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> lod1Nodes,
            VclodCodec.MaterialKeyLookup keyLookup,
            BooleanSupplier abortRollup) throws IOException {
        if (lod1Nodes == null || lod1Nodes.isEmpty()) {
            return 0;
        }
        int levelsWritten = 0;
        if (writeLod1OnlyUnbounded(pageX, pageZ, lod1Nodes, keyLookup) > 0) {
            levelsWritten++;
        }
        return levelsWritten + rollupParentsFromLod1Unbounded(pageX, pageZ, lod1Nodes, keyLookup, abortRollup);
    }

    /** Rolls up {@code LOD 2..4} parents from an already-persisted {@code LOD 1} node list unconditionally. */
    public int rollupParentsFromLod1Unbounded(
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> lod1Nodes,
            VclodCodec.MaterialKeyLookup keyLookup,
            BooleanSupplier abortRollup) throws IOException {
        return rollupParentsFromLod1Unbounded(pageX, pageZ, lod1Nodes, List.of(), keyLookup, abortRollup);
    }

    /** Rolls up {@code LOD 2..4} parents carrying persisted page beacons unconditionally. */
    public int rollupParentsFromLod1Unbounded(
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> lod1Nodes,
            List<VclodV5Codec.PageBeacon> beacons,
            VclodCodec.MaterialKeyLookup keyLookup,
            BooleanSupplier abortRollup) throws IOException {
        if (lod1Nodes == null || lod1Nodes.isEmpty()) {
            return 0;
        }
        int levelsWritten = 0;
        List<VclodV5Codec.PageNodeEntry> currentNodes = lod1Nodes;
        for (int parentLod = 2; parentLod <= 4 && !currentNodes.isEmpty(); parentLod++) {
            if (abortRollup != null && abortRollup.getAsBoolean()) {
                break;
            }
            List<VclodV5Codec.PageNodeEntry> parentNodes = VclodV5Codec.rollupLodLevel(
                    currentNodes, parentLod, abortRollup);
            if (parentNodes.isEmpty()) {
                break;
            }
            if (abortRollup != null && abortRollup.getAsBoolean()) {
                break;
            }
            if (writePageUnbounded(parentLod, pageX, pageZ, parentNodes, beacons, keyLookup) > 0) {
                levelsWritten++;
            }
            currentNodes = parentNodes;
        }
        return levelsWritten;
    }

    /** Returns packed {@code (pageX, pageZ)} keys of persisted {@code LOD 1} pages missing any {@code LOD 2..4} parent. */
    public long[] findLod1PagesMissingParentRollup() {
        synchronized (ioOwnerLock) {
            if (closed || directory.size() == 0) {
                return new long[0];
            }
            LinkedHashSet<Long> missing = new LinkedHashSet<>();
            directory.forEachLive((pageKey, loc) -> {
                if (VclodV5Codec.unpackLodLevel(pageKey) != 1 || !isCurrentEpochLocation(loc)) {
                    return;
                }
                int px = VclodQuadrantFraming.pageXFromUnitKey(pageKey);
                int pz = VclodQuadrantFraming.pageZFromUnitKey(pageKey);
                PageLocation loc2 = directory.get(VclodV5Codec.packPageKey(2, px, pz));
                if (!isCurrentEpochLocation(loc2)
                        || isLocationNewerThan(loc, loc2)
                        || !isCurrentEpochLocation(directory.get(VclodV5Codec.packPageKey(3, px, pz)))
                        || !isCurrentEpochLocation(directory.get(VclodV5Codec.packPageKey(4, px, pz)))) {
                    missing.add(VclodRegionDiskCache.packRegionKey(px, pz));
                }
            });
            long[] out = new long[missing.size()];
            int idx = 0;
            for (long k : missing) {
                out[idx++] = k;
            }
            return out;
        }
    }

    private static boolean isLocationNewerThan(PageLocation candidate, PageLocation baseline) {
        if (candidate == null || baseline == null || candidate.segment == null || baseline.segment == null) {
            return false;
        }
        int segCmp = Integer.compare(candidate.segment.segmentId, baseline.segment.segmentId);
        return segCmp != 0 ? segCmp > 0 : candidate.recordOffset > baseline.recordOffset;
    }

    /** Returns the IO-thread's reusable off-heap decoded page view (valid until the next load call). */
    public VclodV5Codec.OffHeapPageDecodeScratch offHeapScratch() {
        synchronized (ioOwnerLock) {
            return ensureDecodedOffHeapScratch();
        }
    }

    private VclodV5Codec.OffHeapPageDecodeScratch ensureDecodedOffHeapScratch() {
        if (decodedOffHeapScratch == null) {
            decodedOffHeapScratch = new VclodV5Codec.OffHeapPageDecodeScratch(131_072, 131_072);
        }
        return decodedOffHeapScratch;
    }

    /** Acquires an external Render-Thread read guard on the segment backing {@code (lod, pageX, pageZ)} (or {@code null}). */
    public ReadGuard acquirePageReadGuard(int lodLevel, int pageX, int pageZ) {
        PageLocation loc = directory.get(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ));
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
        return retireActiveSegmentsBehindQuiescenceFence(false);
    }

    /** Retires all active segments behind the quiescence fence, optionally flushing dirty segments on unmap. */
    public int retireActiveSegmentsBehindQuiescenceFence(boolean flushDirtyOnUnmap) {
        synchronized (ioOwnerLock) {
            long fenceEpoch = renderEpoch.get();
            int retiredCount = 0;
            for (MappedSegment seg : liveSegments) {
                seg.liveBytes = 0L;
                if (flushDirtyOnUnmap) {
                    seg.flushDirtyOnUnmap = true;
                }
                if (seg.retired.compareAndSet(false, true)) {
                    seg.retiredAtRenderEpoch = fenceEpoch;
                    retiredAwaitingQuiescence.addLast(seg);
                    retiredSegmentCount.incrementAndGet();
                    retiredCount++;
                }
            }
            liveSegments.clear();
            activeWriteSegment = null;
            directory.clear();
            liveIndexedRecordBytes = 0L;
            return retiredCount;
        }
    }

    /**
     * Compacts fragmented append segments by raw FFM {@code memcpy} (zero re-compression) and
     * retires superseded segments for quiesced Windows-11-safe deletion when dead bytes exceed
     * policy thresholds (or unconditionally when {@code force} is {@code true}).
     *
     * @return number of superseded segments retired for deletion
     */
    /** Fast policy check indicating whether dead-byte or segment-count thresholds warrant compaction. */
    public boolean isCompactionDue() {
        synchronized (ioOwnerLock) {
            if (closed || liveSegments.isEmpty()) {
                return false;
            }
            long totalWritten = 0L;
            for (MappedSegment seg : liveSegments) {
                totalWritten += seg.writeCursor;
            }
            long deadBytes = Math.max(0L, totalWritten - liveIndexedRecordBytes);
            boolean highDead = deadBytes >= COMPACT_MIN_DEAD_BYTES
                    && deadBytes * 100L >= Math.max(1L, totalWritten) * COMPACT_DEAD_PERCENT_THRESHOLD;
            boolean manySmall = liveSegments.size() >= 8
                    && totalWritten < (long) (liveSegments.size() - 2) * (segmentSizeBytes >>> 1);
            return highDead || manySmall;
        }
    }

    public int compactIfFragmented() throws IOException {
        return compactIfFragmented(false);
    }

    public int compactIfFragmented(boolean force) throws IOException {
        synchronized (ioOwnerLock) {
            if (closed || liveSegments.isEmpty()) {
                return 0;
            }
            long totalWritten = 0L;
            for (MappedSegment seg : liveSegments) {
                totalWritten += seg.writeCursor;
            }
            long deadBytes = Math.max(0L, totalWritten - liveIndexedRecordBytes);
            if (!force) {
                boolean highDead = deadBytes >= COMPACT_MIN_DEAD_BYTES
                        && deadBytes * 100L >= Math.max(1L, totalWritten) * COMPACT_DEAD_PERCENT_THRESHOLD;
                boolean manySmall = liveSegments.size() >= 8
                        && totalWritten < (long) (liveSegments.size() - 2) * (segmentSizeBytes >>> 1);
                if (!highDead && !manySmall) {
                    return 0;
                }
            }
            List<MappedSegment> candidates = new ArrayList<>();
            IdentityHashMap<MappedSegment, Boolean> candidateSet = new IdentityHashMap<>();
            for (MappedSegment seg : liveSegments) {
                long segDead = Math.max(0L, seg.writeCursor - seg.liveBytes);
                boolean pick = seg.liveBytes <= 0L
                        || force
                        || (seg.writeCursor > 0L && segDead * 100L >= seg.writeCursor * 30L)
                        || (liveSegments.size() >= 8 && seg.writeCursor < (segmentSizeBytes >>> 1));
                if (pick) {
                    candidates.add(seg);
                    candidateSet.put(seg, Boolean.TRUE);
                }
            }
            if (candidates.isEmpty()) {
                return 0;
            }
            if (candidates.size() == 1 && candidates.getFirst().liveBytes == candidates.getFirst().writeCursor
                    && candidates.getFirst().liveBytes > 0L) {
                return 0;
            }
            record LiveCopyRef(long pageKey, PageLocation loc) {}
            List<LiveCopyRef> toCopy = new ArrayList<>();
            directory.forEachLive((pageKey, loc) -> {
                if (candidateSet.containsKey(loc.segment) && isCurrentEpochLocation(loc)) {
                    toCopy.add(new LiveCopyRef(pageKey, loc));
                }
            });
            // Preserve chronological write order so parent/child freshness survives segment compaction.
            toCopy.sort(Comparator.comparingInt((LiveCopyRef r) -> r.loc().segment.segmentId)
                    .thenComparingLong(r -> r.loc().recordOffset));
            if (activeWriteSegment != null && candidateSet.containsKey(activeWriteSegment)) {
                activeWriteSegment = null;
            }
            for (LiveCopyRef ref : toCopy) {
                PageLocation oldLoc = ref.loc();
                long recBytes = recordTotalBytes(oldLoc.compressedLen);
                if (activeWriteSegment == null
                        || activeWriteSegment.writeCursor + recBytes > activeWriteSegment.segment.byteSize()) {
                    openFreshSegment(Math.max(segmentSizeBytes, recBytes + 4096L));
                }
                MappedSegment dst = activeWriteSegment;
                long dstOff = dst.writeCursor;
                VclodSegmentRecordIo.copyRecordMagicLast(
                        oldLoc.segment.segment, oldLoc.recordOffset, dst.segment, dstOff, recBytes);
                dst.writeCursor = dstOff + recBytes;
                dst.hasDirtyWrites = true;
                indexPut(ref.pageKey(), new PageLocation(
                        dst, dstOff, oldLoc.compressedLen, oldLoc.entryCount, oldLoc.rawCrc32,
                        oldLoc.geometryEpoch, oldLoc.opticalPolicyHash));
            }
            long fenceEpoch = renderEpoch.get();
            int retiredCount = 0;
            liveSegments.removeIf(candidateSet::containsKey);
            for (MappedSegment oldSeg : candidates) {
                oldSeg.deleteOnClose = true;
                if (oldSeg.retired.compareAndSet(false, true)) {
                    oldSeg.retiredAtRenderEpoch = fenceEpoch;
                    retiredAwaitingQuiescence.addLast(oldSeg);
                    retiredSegmentCount.incrementAndGet();
                    retiredCount++;
                }
            }
            if (retiredCount > 0) {
                totalCompactions.incrementAndGet();
            }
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
                    retiredSegmentCount.decrementAndGet();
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

    /** Wait-free count of retired segments awaiting Render-Thread quiescence (0 lock contention on RT). */
    public int pendingRetiredSegmentCount() {
        return retiredSegmentCount.get();
    }

    public long totalPagesWritten() { return totalPagesWritten.get(); }
    public long totalPagesSkippedUnchanged() { return totalPagesSkippedUnchanged.get(); }
    public long totalBytesWritten() { return totalBytesWritten.get(); }
    public long fine1mBytesWritten() { return fine1mBytesWritten.get(); }
    public long max1mDiskBytes() { return static1mLru.maxBytes(); }
    public long fine1mDiskLruBytes() { return static1mLru.totalBytes(); }
    public long fine1mDiskLruEvictions() { return static1mLru.evictionCount(); }
    public int fine1mDiskLruEntryCount() { return static1mLru.entryCount(); }
    public boolean isClosed() { return closed; }

    public void setFine1mBudgetBytesForTest(long budgetBytes) {
        long clamped = Math.max(0L, budgetBytes);
        this.fine1mBudgetBytes = clamped;
        this.static1mLru.setMaxBytes(clamped);
    }

    private record GateResult(List<VclodV5Codec.PageNodeEntry> nodes, boolean hasFine1m) {}

    private GateResult applyFine1mWriteGate(int lodLevel, List<VclodV5Codec.PageNodeEntry> nodes) {
        if (lodLevel != 1 || nodes == null || nodes.isEmpty()) {
            return new GateResult(nodes, false);
        }
        boolean anyFine = false;
        for (int i = 0; i < nodes.size(); i++) {
            if (nodes.get(i).fine1m()) {
                anyFine = true;
                break;
            }
        }
        if (!anyFine) {
            return new GateResult(nodes, false);
        }
        long cap = this.fine1mBudgetBytes;
        if (cap > 0L && (cap >= 512L || fine1mBytesWritten.get() < cap)) {
            return new GateResult(nodes, true);
        }
        List<VclodV5Codec.PageNodeEntry> downgraded = new ArrayList<>(nodes.size());
        for (int i = 0; i < nodes.size(); i++) {
            VclodV5Codec.PageNodeEntry n = nodes.get(i);
            downgraded.add(n.fine1m() ? VclodV5Codec.foldSingleFine1mPageNodeTo2m(n) : n);
        }
        return new GateResult(downgraded, false);
    }

    private void updateStatic1mLruAfterWrite(
            long pageKey, int lodLevel, boolean containsFine1m, int compLen, long totalRecordBytes) {
        if (lodLevel != 1) {
            return;
        }
        if (!containsFine1m) {
            static1mLru.remove(pageKey);
            return;
        }
        fine1mBytesWritten.addAndGet(compLen);
        static1mLru.recordPut(pageKey, totalRecordBytes);
        evictOverflow1mVictims(pageKey);
    }

    private void evictOverflow1mVictims(long keepPageKey) {
        long[] victims = static1mLru.drainVictimsOverCap(keepPageKey);
        if (victims.length == 0) {
            return;
        }
        for (long victimKey : victims) {
            PageLocation victimLoc = directory.get(victimKey);
            if (victimLoc != null) {
                indexRemoveIfMatch(victimKey, victimLoc);
            }
        }
        static1mLru.saveState(storeDir);
    }
    public long totalPagesHardDropped() { return totalPagesHardDropped.get(); }
    public long totalPagesSoftServedStale() { return totalPagesSoftServedStale.get(); }
    public long totalSegmentsUnmapped() { return totalSegmentsUnmapped.get(); }
    public long totalCompactions() { return totalCompactions.get(); }
    public long totalSegmentsDeleted() { return totalSegmentsDeleted.get(); }
    public long totalCloseFlushes() { return totalCloseFlushes.get(); }
    public int indexedPageCount() { return directory.size(); }

    public long liveIndexedRecordBytes() {
        synchronized (ioOwnerLock) {
            return liveIndexedRecordBytes;
        }
    }

    public long totalWrittenRecordBytes() {
        synchronized (ioOwnerLock) {
            long sum = 0L;
            for (MappedSegment seg : liveSegments) {
                sum += seg.writeCursor;
            }
            return sum;
        }
    }

    public int liveSegmentCount() {
        synchronized (ioOwnerLock) {
            return liveSegments.size();
        }
    }

    private boolean isCurrentEpochLocation(PageLocation loc) {
        return loc != null && loc.geometryEpoch == expectedGeometryEpoch;
    }

    /** Wait-free query returning the compressed payload byte size of indexed page {@code (lodLevel, pageX, pageZ)}, or {@code 0}. */
    public int pageCompressedBytes(int lodLevel, int pageX, int pageZ) {
        PageLocation loc = directory.get(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ));
        return isCurrentEpochLocation(loc) ? loc.compressedLen : 0;
    }

    /** Wait-free check whether {@code (lodLevel, coordX, coordZ)} is indexed with matching {@code geometryEpoch}. */
    public boolean hasPage(int lodLevel, int pageX, int pageZ) {
        return isCurrentEpochLocation(directory.get(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ)));
    }

    /** Wait-free check whether any {@code 128 m} {@code LOD 1} quadrant of {@code 256 m} page {@code (pageX, pageZ)} exists. */
    public boolean hasAnyLod1QuadrantInPage(int pageX, int pageZ) {
        for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
            int rx = VclodQuadrantFraming.quadrantXFromPage(pageX, q);
            int rz = VclodQuadrantFraming.quadrantZFromPage(pageZ, q);
            if (isCurrentEpochLocation(directory.get(VclodV5Codec.packPageKey(1, rx, rz)))) {
                return true;
            }
        }
        return isCurrentEpochLocation(directory.get(VclodV5Codec.packPageKey(1, pageX, pageZ)));
    }

    /** Wait-free sum of compressed {@code LOD 1} bytes across the 4 quadrants of {@code 256 m} page {@code (pageX, pageZ)}. */
    public int sumLod1CompressedBytesForPage(int pageX, int pageZ) {
        int sum = 0;
        for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
            int rx = VclodQuadrantFraming.quadrantXFromPage(pageX, q);
            int rz = VclodQuadrantFraming.quadrantZFromPage(pageZ, q);
            PageLocation loc = directory.get(VclodV5Codec.packPageKey(1, rx, rz));
            if (isCurrentEpochLocation(loc)) {
                sum += loc.compressedLen;
            }
        }
        return sum > 0 ? sum : pageCompressedBytes(1, pageX, pageZ);
    }

    @Override
    public void close() {
        synchronized (ioOwnerLock) {
            if (closed) {
                return;
            }
            closed = true;
            static1mLru.saveState(storeDir);
            retireActiveSegmentsBehindQuiescenceFence(true);
            acknowledgedRenderEpoch.set(Long.MAX_VALUE);
        }
        // Release ioOwnerLock while waiting for in-flight readers to unwind (prevents AB-BA deadlock).
        long deadline = System.nanoTime() + 25_000_000L;
        while (retiredSegmentCount.get() > 0 && System.nanoTime() < deadline) {
            reclaimQuiescedSegmentsOnIoThread();
            if (retiredSegmentCount.get() > 0) {
                Thread.onSpinWait();
            }
        }
        reclaimQuiescedSegmentsOnIoThread();
    }

    private void mountExistingSegments() throws IOException {
        Map<Long, long[]> lruHint = new HashMap<>();
        boolean hasLruHint = static1mLru.loadStateHint(storeDir, lruHint);
        boolean recoveredTornTail = false;
        record ScannedRec(long pageKey, long offset, int compLen, VclodV5Codec.PageHeader parsed) {}

        try (var stream = Files.list(storeDir)) {
            List<Path> segFiles = stream
                    .filter(p -> VclodV5SegmentFormat.isPackFileName(p.getFileName().toString()))
                    .sorted(Comparator.comparingInt(
                            p -> VclodV5SegmentFormat.parseSegmentId(p.getFileName().toString(), Integer.MAX_VALUE)))
                    .toList();
            for (Path p : segFiles) {
                int parsedId = VclodV5SegmentFormat.parseSegmentId(p.getFileName().toString(), nextSegmentId);
                nextSegmentId = Math.max(nextSegmentId, parsedId + 1);
                long fileSize = Files.size(p);
                if (fileSize < VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES) {
                    continue;
                }
                FileChannel ch = FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE);
                Arena arena = Arena.ofShared();
                MemorySegment seg = ch.map(FileChannel.MapMode.READ_WRITE, 0L, fileSize, arena);
                List<ScannedRec> scanned = new ArrayList<>();
                VclodSegmentRecordIo.ScanResult scan = VclodSegmentRecordIo.scanAndVerifySegment(
                        seg, fileSize, expectedGeometryEpoch, expectedOpticalPolicyHash,
                        (pageKey, off, compLen, parsed) -> scanned.add(new ScannedRec(pageKey, off, compLen, parsed)));

                long validEnd = scan.validEndOffset();
                if (scan.hasNonZeroTail()) {
                    recoveredTornTail = true;
                    arena.close();
                    if (validEnd < fileSize) {
                        ch.truncate(validEnd);
                    }
                    if (validEnd <= 0L) {
                        ch.close();
                        Files.deleteIfExists(p);
                        continue;
                    }
                    arena = Arena.ofShared();
                    seg = ch.map(FileChannel.MapMode.READ_WRITE, 0L, validEnd, arena);
                }

                MappedSegment ms = new MappedSegment(parsedId, p, ch, arena, seg, validEnd);
                liveSegments.add(ms);
                for (ScannedRec rec : scanned) {
                    indexPut(rec.pageKey(), new PageLocation(
                            ms, rec.offset(), rec.compLen(), rec.parsed().entryCount(),
                            rec.parsed().crc32(), rec.parsed().geometryEpoch(), rec.parsed().opticalPolicyHash()));
                }
                activeWriteSegment = ms;
            }
        }
        restoreMounted1mDiskLru(lruHint, hasLruHint, recoveredTornTail);
    }

    private void restoreMounted1mDiskLru(
            Map<Long, long[]> lruHint, boolean hasLruHint, boolean recoveredTornTail) {
        long[] allKeys = directory.copyKeysForGeometryEpoch(expectedGeometryEpoch);
        for (long pageKey : allKeys) {
            if (VclodV5Codec.unpackLodLevel(pageKey) != 1) {
                continue;
            }
            PageLocation loc = directory.get(pageKey);
            if (loc == null) {
                continue;
            }
            long[] saved = lruHint.get(pageKey);
            if (saved != null) {
                static1mLru.restoreEntry(pageKey, recordTotalBytes(loc.compressedLen), saved[1]);
            } else if (probeLocationHasFine1m(loc)) {
                if (hasLruHint && !recoveredTornTail) {
                    // This fine1m page was previously evicted by the 1m LRU prior to clean state persistence.
                    indexRemoveIfMatch(pageKey, loc);
                } else {
                    static1mLru.restoreEntry(pageKey, recordTotalBytes(loc.compressedLen), 0L);
                }
            }
        }
        evictOverflow1mVictims(-1L);
    }

    private boolean probeLocationHasFine1m(PageLocation loc) {
        MappedSegment seg = loc.segment;
        if (seg == null || !seg.arena.scope().isAlive()) {
            return false;
        }
        int hdrOff = (int) (loc.recordOffset + RECORD_PREFIX_BYTES);
        VclodV5Codec.OffHeapPageDecodeScratch decoded = ensureDecodedOffHeapScratch();
        VclodV5Codec.MutablePageHeader header = decoded.reusableHeader();
        VclodV5Codec.parseAndValidateHeaderInto(
                seg.wholeView, hdrOff, expectedGeometryEpoch, expectedOpticalPolicyHash, header);
        if (!header.isUsable() || header.rawLen() <= 0) {
            return false;
        }
        ensureDecompressedCapacity(header.rawLen());
        decompressedRawScratch.clear();
        int compOff = hdrOff + VclodV5Codec.HEADER_BYTES;
        int actualRaw = compressor.decompress(
                seg.wholeView, compOff, loc.compressedLen, decompressedRawScratch, 0, header.rawLen());
        if (actualRaw != header.rawLen()) {
            return false;
        }
        int actualCrc = VclodV5Codec.computeCrc32(
                decompressedRawScratch, 0, actualRaw, decoded.reusableCrc32());
        if (actualCrc != header.crc32()) {
            return false;
        }
        VclodV5Codec.decodeRawPageIntoOffHeap(
                decompressedRawScratch, 0, actualRaw, header.entryCount(),
                VclodCodec.IDENTITY_ID_RESOLVER, null, decoded, false);
        int count = decoded.decodedEntryCount();
        for (int i = 0; i < count; i++) {
            if (decoded.entryFine1m(i)) {
                return true;
            }
        }
        return false;
    }

    private static long recordTotalBytes(int compLen) {
        return VclodV5SegmentFormat.totalRecordBytes(compLen);
    }

    private void indexPut(long pageKey, PageLocation next) {
        PageLocation prev = directory.put(pageKey, next);
        if (isCurrentEpochLocation(prev) && prev.segment != null) {
            long prevBytes = recordTotalBytes(prev.compressedLen);
            prev.segment.liveBytes = Math.max(0L, prev.segment.liveBytes - prevBytes);
            liveIndexedRecordBytes = Math.max(0L, liveIndexedRecordBytes - prevBytes);
        }
        if (isCurrentEpochLocation(next) && next.segment != null) {
            long nextBytes = recordTotalBytes(next.compressedLen);
            next.segment.liveBytes += nextBytes;
            liveIndexedRecordBytes += nextBytes;
        }
    }

    private void indexRemoveIfMatch(long pageKey, PageLocation expected) {
        if (directory.removeIfMatch(pageKey, expected)
                && isCurrentEpochLocation(expected) && expected.segment != null) {
            long prevBytes = recordTotalBytes(expected.compressedLen);
            expected.segment.liveBytes = Math.max(0L, expected.segment.liveBytes - prevBytes);
            liveIndexedRecordBytes = Math.max(0L, liveIndexedRecordBytes - prevBytes);
        }
    }

    private void openFreshSegment(long sizeBytes) throws IOException {
        int id = nextSegmentId++;
        Path segPath = storeDir.resolve(VclodV5SegmentFormat.packFileName(id));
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
            boolean shouldDelete = seg.deleteOnClose || seg.writeCursor <= 0L;
            try {
                if (!shouldDelete && seg.channel.isOpen()) {
                    long fileSize = seg.channel.size();
                    if (seg.writeCursor < fileSize) {
                        seg.channel.truncate(seg.writeCursor);
                    }
                    // Safe <= 100 ms exit flush: skip expensive FileChannel.force(false) metadata fsync on close;
                    // trailing CRC32 + magic-last commit guarantees crash-safe recovery on next mount.
                }
            } catch (IOException _) {
                // Best-effort tail truncation & dirty flush after unmap.
            }
            try {
                seg.channel.close();
            } catch (IOException _) {
                // Best-effort close after unmap
            }
            if (shouldDelete) {
                try {
                    if (Files.deleteIfExists(seg.path)) {
                        totalSegmentsDeleted.incrementAndGet();
                    }
                } catch (IOException _) {
                    // Best-effort deletion of compacted/empty segment.
                }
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
        if (decompressedRawScratch == null || decompressedRawScratch.capacity() < needed) {
            int base = decompressedRawScratch != null ? decompressedRawScratch.capacity() * 2 : 131_072;
            decompressedRawScratch = ByteBuffer.allocateDirect(Math.max(needed, base))
                    .order(ByteOrder.LITTLE_ENDIAN);
        }
    }
}
