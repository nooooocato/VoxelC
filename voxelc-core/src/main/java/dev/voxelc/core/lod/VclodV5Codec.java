package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.layout.QuadData;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * Pure-Java binary {@code .vclod} v5 {@code 256 m} batched pyramid page codec (Track {@code U3}
 * {@code FR-2b} &amp; {@code FR-4}, zero disk I/O in {@code voxelc-core}):
 * <ul>
 *   <li>28-byte header: {@code u32 magic("VCLD") | u16 formatVersion(5) | u16 geometryEpoch |
 *       i64 opticalPolicyHash | u32 entryCount | u32 rawLen | u32 crc32}.</li>
 *   <li>Hard-drops on {@code geometryEpoch} mismatch; soft-serves {@code STALE} on
 *       {@code opticalPolicyHash} mismatch so distant terrain stays visible while rebaking.</li>
 *   <li>Shared page {@code MaterialKey} palette + shared quantized {@code BiomePalette}
 *       ({@code <= 256} entries) eliminating per-{@code 16 m} header bloat.</li>
 *   <li>Compact per-node payload carrying {@code 1 B} {@code nodeFullOpaque8}, Y-envelope
 *       {@code (minY, maxY)} for zero-readback Spyglass zoom, Stream-0 {@code QuadData}, and
 *       canonical {@code 16 B} {@link MacroCard16} proxies ({@code 0} atlas UVs on disk).</li>
 *   <li>Zero-Java-heap off-heap {@link ByteBuffer} decode &amp; {@code 16 B -> 80 B} expansion
 *       into reusable cached scratch ready for a single contiguous {@code memcpy} to {@code RingStagingBelt}.</li>
 * </ul>
 */
public final class VclodV5Codec {

    /** 4-byte ASCII magic header {@code "VCLD"}. */
    public static final int MAGIC = VclodCodec.MAGIC;
    /** Binary v5 schema version. */
    public static final int FORMAT_VERSION = 5;
    /** Current topology / binary geometry epoch (bump only on breaking geometry layout changes). */
    public static final int CURRENT_GEOMETRY_EPOCH = 1;
    /** Fixed 28-byte v5 page header size. */
    public static final int HEADER_BYTES = 28;
    /** Batched pyramid page footprint in chunks ({@code 16 × 16} chunks = {@code 256 m × 256 m}). */
    public static final int PAGE_SIZE_CHUNKS = 16;
    /** Disk budget ceiling for {@code LOD 1} ({@code 2 m} voxel): strictly {@code <= 256} chunks. */
    public static final int MAX_LOD1_DISK_RADIUS_CHUNKS = 256;
    /** Disk budget ceiling for {@code LOD 2..4} ({@code 4..16 m} voxel): {@code <= 512} chunks. */
    public static final int MAX_PYRAMID_DISK_RADIUS_CHUNKS = 512;

    private static final int NODE_HEADER_BYTES = 24;
    private static final int MAX_RAW_PAGE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_PAGE_PALETTE_ENTRIES = 4096;

    private VclodV5Codec() {
    }

    /** Validation outcome for a 28-byte {@code .vclod} v5 page header. */
    public enum HeaderStatus {
        VALID,
        STALE_OPTICAL_POLICY,
        HARD_DROP_GEOMETRY_EPOCH,
        INVALID_HEADER
    }

    /** Parsed 28-byte {@code .vclod} v5 page header plus validation status. */
    public record PageHeader(
            HeaderStatus status,
            int formatVersion,
            int geometryEpoch,
            long opticalPolicyHash,
            int entryCount,
            int rawLen,
            int crc32
    ) {
        public boolean isUsable() {
            return status == HeaderStatus.VALID || status == HeaderStatus.STALE_OPTICAL_POLICY;
        }

        public boolean isStale() {
            return status == HeaderStatus.STALE_OPTICAL_POLICY;
        }
    }

    /** Single node payload inside a batched {@code 256 m} {@code .vclod} v5 page. */
    public record PageNodeEntry(
            long nodeKey,
            byte lodLevel,
            byte nodeFullOpaque8,
            byte uniformLight,
            short visibilityMask,
            short minWorldY,
            short maxWorldY,
            int[] packedVoxelQuads,
            int[] macroCards16,
            int[] localBiomePalette
    ) {
        public PageNodeEntry {
            packedVoxelQuads = packedVoxelQuads != null ? packedVoxelQuads : new int[0];
            macroCards16 = macroCards16 != null ? macroCards16 : new int[0];
            localBiomePalette = localBiomePalette != null ? localBiomePalette : new int[0];
        }

        public int voxelQuadCount() {
            return packedVoxelQuads.length >>> 1;
        }

        public int macroCardCount() {
            return macroCards16.length / MacroCard16.INT_STRIDE;
        }
    }

    /** Decoded {@code 256 m} v5 page (heap view for unit tests, baker, and rollup). */
    public record DecodedPage(
            int[] sharedBiomePalette,
            int sharedBiomePaletteCount,
            List<PageNodeEntry> nodes
    ) {
    }

    /**
     * Reusable off-heap decode destination for {@code 0 B} Java-heap Band-2 streaming:
     * IO thread decodes LZ4 + remaps {@code MaterialKey -> runtimeId} + expands {@code 16 B MacroCard16 -> 80 B GeneralQuad}
     * directly into these off-heap buffers before a single contiguous {@code memcpy} to {@code RingStagingBelt}.
     */
    public static final class OffHeapPageDecodeScratch {
        private ByteBuffer voxelQuadDst;
        private ByteBuffer generalQuadDst;
        private ByteBuffer biomePaletteDst;
        private int[] liveMatIds = new int[256];
        private final float[] uvScratch = new float[4];

        // Parallel metadata arrays for decoded entries in this page (reused across pages, 0 per-tile alloc).
        private long[] entryNodeKeys = new long[256];
        private byte[] entryLods = new byte[256];
        private byte[] entryFullOpaque8 = new byte[256];
        private byte[] entryUniformLight = new byte[256];
        private short[] entryVisMasks = new short[256];
        private short[] entryMinY = new short[256];
        private short[] entryMaxY = new short[256];
        private int[] entryVoxelByteOffsets = new int[256];
        private int[] entryVoxelQuadCounts = new int[256];
        private int[] entryGeneralByteOffsets = new int[256];
        private int[] entryGeneralQuadCounts = new int[256];
        private int decodedEntryCount;
        private int biomePaletteCount;

        public OffHeapPageDecodeScratch(int initialVoxelBytes, int initialGeneralBytes) {
            this.voxelQuadDst = ByteBuffer.allocateDirect(Math.max(4096, initialVoxelBytes))
                    .order(ByteOrder.LITTLE_ENDIAN);
            this.generalQuadDst = ByteBuffer.allocateDirect(Math.max(4096, initialGeneralBytes))
                    .order(ByteOrder.LITTLE_ENDIAN);
            this.biomePaletteDst = ByteBuffer.allocateDirect(BiomePaletteInterner.MAX_ENTRIES * Integer.BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN);
        }

        public int decodedEntryCount() { return decodedEntryCount; }
        public int biomePaletteCount() { return biomePaletteCount; }
        public ByteBuffer voxelQuadBuffer() { return voxelQuadDst; }
        public ByteBuffer generalQuadBuffer() { return generalQuadDst; }
        public ByteBuffer biomePaletteBuffer() { return biomePaletteDst; }
        public long entryNodeKey(int i) { return entryNodeKeys[i]; }
        public int entryLod(int i) { return entryLods[i] & 0xFF; }
        public int entryFullOpaque8(int i) { return entryFullOpaque8[i] & 0xFF; }
        public byte entryUniformLight(int i) { return entryUniformLight[i]; }
        public short entryVisibilityMask(int i) { return entryVisMasks[i]; }
        public int entryMinY(int i) { return entryMinY[i]; }
        public int entryMaxY(int i) { return entryMaxY[i]; }
        public int entryVoxelByteOffset(int i) { return entryVoxelByteOffsets[i]; }
        public int entryVoxelQuadCount(int i) { return entryVoxelQuadCounts[i]; }
        public int entryGeneralByteOffset(int i) { return entryGeneralByteOffsets[i]; }
        public int entryGeneralQuadCount(int i) { return entryGeneralQuadCounts[i]; }

        void reset(int entryCount) {
            this.decodedEntryCount = 0;
            this.biomePaletteCount = 0;
            voxelQuadDst.clear();
            generalQuadDst.clear();
            biomePaletteDst.clear();
            if (entryNodeKeys.length < entryCount) {
                int next = Math.max(entryCount, entryNodeKeys.length * 2);
                entryNodeKeys = new long[next];
                entryLods = new byte[next];
                entryFullOpaque8 = new byte[next];
                entryUniformLight = new byte[next];
                entryVisMasks = new short[next];
                entryMinY = new short[next];
                entryMaxY = new short[next];
                entryVoxelByteOffsets = new int[next];
                entryVoxelQuadCounts = new int[next];
                entryGeneralByteOffsets = new int[next];
                entryGeneralQuadCounts = new int[next];
            }
        }

        void ensureMatCapacity(int count) {
            if (liveMatIds.length < count) {
                liveMatIds = new int[Math.max(count, liveMatIds.length * 2)];
            }
        }

        void ensureVoxelCapacity(int neededBytes) {
            if (voxelQuadDst.capacity() < neededBytes) {
                int pos = voxelQuadDst.position();
                ByteBuffer next = ByteBuffer.allocateDirect(Math.max(neededBytes, voxelQuadDst.capacity() * 2))
                        .order(ByteOrder.LITTLE_ENDIAN);
                voxelQuadDst.flip();
                next.put(voxelQuadDst);
                next.position(pos);
                voxelQuadDst = next;
            }
        }

        void ensureGeneralCapacity(int neededBytes) {
            if (generalQuadDst.capacity() < neededBytes) {
                int pos = generalQuadDst.position();
                ByteBuffer next = ByteBuffer.allocateDirect(Math.max(neededBytes, generalQuadDst.capacity() * 2))
                        .order(ByteOrder.LITTLE_ENDIAN);
                generalQuadDst.flip();
                next.put(generalQuadDst);
                next.position(pos);
                generalQuadDst = next;
            }
        }
    }

    /** Enforces the {@code FR-4} disk budget policy: {@code LOD 1} ({@code 2 m}) {@code <= 256c}, {@code LOD 2..4} {@code <= 512c}. */
    public static boolean isLodAllowedAtRadiusChunks(int lodLevel, int chebyshevChunks) {
        int r = Math.abs(chebyshevChunks);
        if (lodLevel <= 1) {
            return r <= MAX_LOD1_DISK_RADIUS_CHUNKS;
        }
        return lodLevel <= 4 && r <= MAX_PYRAMID_DISK_RADIUS_CHUNKS;
    }

    /** Computes page coordinate {@code (pageX, pageZ)} for a world chunk coordinate ({@code 256 m = 16 chunks}). */
    public static int pageCoordFromChunk(int chunkCoord) {
        return Math.floorDiv(chunkCoord, PAGE_SIZE_CHUNKS);
    }

    /** Packs {@code (lodLevel, pageX, pageZ)} into a canonical 64-bit page key. */
    public static long packPageKey(int lodLevel, int pageX, int pageZ) {
        return (((long) (lodLevel & 0xF)) << 56)
                | (((long) pageX & 0xFFFFFFFL) << 28)
                | ((long) pageZ & 0xFFFFFFFL);
    }

    /** Writes the 28-byte {@code .vclod} v5 header into {@code dst} (little-endian). */
    public static void writeHeader(
            ByteBuffer dst, int offset, int geometryEpoch, long opticalPolicyHash,
            int entryCount, int rawLen, int crc32) {
        dst.order(ByteOrder.LITTLE_ENDIAN);
        dst.putInt(offset, MAGIC);
        dst.putShort(offset + 4, (short) (FORMAT_VERSION & 0xFFFF));
        dst.putShort(offset + 6, (short) (geometryEpoch & 0xFFFF));
        dst.putLong(offset + 8, opticalPolicyHash);
        dst.putInt(offset + 16, entryCount);
        dst.putInt(offset + 20, rawLen);
        dst.putInt(offset + 24, crc32);
    }

    /** Parses and validates a 28-byte {@code .vclod} v5 header (hard-dropping {@code geometryEpoch}, soft-serving {@code STALE} on {@code opticalPolicyHash}). */
    public static PageHeader parseAndValidateHeader(
            ByteBuffer src, int offset, int expectedGeometryEpoch, long expectedOpticalPolicyHash) {
        if (src == null || src.limit() - offset < HEADER_BYTES) {
            return new PageHeader(HeaderStatus.INVALID_HEADER, 0, 0, 0L, 0, 0, 0);
        }
        ByteOrder prev = src.order();
        src.order(ByteOrder.LITTLE_ENDIAN);
        try {
            int magic = src.getInt(offset);
            int version = src.getShort(offset + 4) & 0xFFFF;
            int geomEpoch = src.getShort(offset + 6) & 0xFFFF;
            long optHash = src.getLong(offset + 8);
            int entryCount = src.getInt(offset + 16);
            int rawLen = src.getInt(offset + 20);
            int crc32 = src.getInt(offset + 24);
            if (magic != MAGIC || version != FORMAT_VERSION
                    || entryCount < 0 || rawLen < 8 || rawLen > MAX_RAW_PAGE_BYTES) {
                return new PageHeader(HeaderStatus.INVALID_HEADER, version, geomEpoch, optHash, entryCount, rawLen, crc32);
            }
            if (geomEpoch != expectedGeometryEpoch) {
                return new PageHeader(HeaderStatus.HARD_DROP_GEOMETRY_EPOCH, version, geomEpoch, optHash, entryCount, rawLen, crc32);
            }
            HeaderStatus status = (expectedOpticalPolicyHash != 0L && optHash != expectedOpticalPolicyHash)
                    ? HeaderStatus.STALE_OPTICAL_POLICY
                    : HeaderStatus.VALID;
            return new PageHeader(status, version, geomEpoch, optHash, entryCount, rawLen, crc32);
        } finally {
            src.order(prev);
        }
    }

    /** Computes standard CRC32 over {@code buf[offset .. offset + len)}. */
    public static int computeCrc32(ByteBuffer buf, int offset, int len) {
        CRC32 crc = new CRC32();
        ByteBuffer slice = buf.slice(offset, len);
        crc.update(slice);
        return (int) crc.getValue();
    }

    /**
     * Encodes a batched {@code 256 m} page with shared {@code MaterialKey} palette and shared quantized
     * {@code BiomePalette} into {@code outBuf}, returning uncompressed {@code rawLen}.
     */
    public static int encodeRawPage(
            List<PageNodeEntry> nodes,
            VclodCodec.MaterialKeyLookup keyLookup,
            VclodCodec.ReusableByteBuffer outBuf) {
        Objects.requireNonNull(nodes, "nodes");
        Objects.requireNonNull(outBuf, "outBuf");
        VclodCodec.MaterialKeyLookup lookup = keyLookup != null ? keyLookup : VclodCodec.IDENTITY_KEY_LOOKUP;

        List<VclodCodec.MaterialKey> matPalette = new ArrayList<>(64);
        Map<VclodCodec.MaterialKey, Integer> matIndex = new LinkedHashMap<>(64);
        matPalette.add(VclodCodec.MaterialKey.SENTINEL);
        matIndex.put(VclodCodec.MaterialKey.SENTINEL, 0);

        BiomePaletteInterner sharedBiome = new BiomePaletteInterner();
        List<int[]> remappedVoxels = new ArrayList<>(nodes.size());
        List<int[]> remappedCards = new ArrayList<>(nodes.size());
        long nodesBytes = 0L;

        for (PageNodeEntry node : nodes) {
            int[] localPal = node.localBiomePalette();
            int[] localToSharedBiome = new int[Math.max(1, localPal.length)];
            for (int i = 1; i < localPal.length; i++) {
                int argb = localPal[i];
                // Preserve water vs terrain quantization separation cleanly.
                boolean isWater = ((argb >>> 24) & 0xFF) < 0xFF && ((argb >>> 24) & 0xFF) > 0;
                localToSharedBiome[i] = sharedBiome.intern(argb, isWater);
            }

            int[] srcV = node.packedVoxelQuads();
            int[] dstV = new int[srcV.length];
            for (int i = 0; i + 1 < srcV.length; i += 2) {
                dstV[i] = srcV[i];
                int w1 = srcV[i + 1];
                int matId = w1 & 0xFFFF;
                int palIdx = internMaterialKey(matId, lookup, matPalette, matIndex);
                int localBiome = (w1 >>> 24) & 0xFF;
                int sharedBiomeIdx = localBiome < localToSharedBiome.length ? localToSharedBiome[localBiome] : 0;
                dstV[i + 1] = (w1 & 0x00FF0000) | (palIdx & 0xFFFF) | ((sharedBiomeIdx & 0xFF) << 24);
            }
            remappedVoxels.add(dstV);

            int[] srcC = node.macroCards16();
            int cardCount = srcC.length / MacroCard16.INT_STRIDE;
            int[] dstC = new int[cardCount * MacroCard16.INT_STRIDE];
            for (int c = 0; c < cardCount; c++) {
                int base = c * MacroCard16.INT_STRIDE;
                int w0 = srcC[base];
                int w1 = srcC[base + 1];
                int matId = MacroCard16.unpackRegionMatIdx12(w1);
                int palIdx = internMaterialKey(matId, lookup, matPalette, matIndex);
                dstC[base] = w0;
                dstC[base + 1] = (w1 & 0xF000FFFF) | ((palIdx & 0xFFF) << 16);
                dstC[base + 2] = srcC[base + 2];
                dstC[base + 3] = srcC[base + 3];
            }
            remappedCards.add(dstC);
            nodesBytes += NODE_HEADER_BYTES + (long) dstV.length * 4L + (long) dstC.length * 4L;
        }

        byte[][] encodedKeys = new byte[matPalette.size()][];
        long headerAndPalBytes = 4L + 4L + (long) sharedBiome.count() * 4L;
        for (int p = 0; p < matPalette.size(); p++) {
            byte[] utf8 = matPalette.get(p).spriteKey().getBytes(StandardCharsets.UTF_8);
            encodedKeys[p] = utf8;
            headerAndPalBytes += 2L + utf8.length + 1L;
        }
        long totalRaw = headerAndPalBytes + nodesBytes;
        if (totalRaw > MAX_RAW_PAGE_BYTES) {
            throw new IllegalArgumentException(".vclod v5 page exceeds 32 MiB limit: " + totalRaw);
        }
        int rawLen = (int) totalRaw;
        byte[] dstArr = outBuf.ensureCapacity(rawLen);
        ByteBuffer raw = ByteBuffer.wrap(dstArr, 0, rawLen).order(ByteOrder.LITTLE_ENDIAN);

        raw.putInt(matPalette.size());
        for (int p = 0; p < matPalette.size(); p++) {
            byte[] utf8 = encodedKeys[p];
            raw.putShort((short) utf8.length);
            raw.put(utf8);
            raw.put(matPalette.get(p).faceRole());
        }
        raw.putInt(sharedBiome.count());
        for (int b = 0; b < sharedBiome.count(); b++) {
            raw.putInt(sharedBiome.colorAt(b));
        }
        for (int i = 0; i < nodes.size(); i++) {
            PageNodeEntry n = nodes.get(i);
            int[] vq = remappedVoxels.get(i);
            int[] mc = remappedCards.get(i);
            raw.putLong(n.nodeKey());
            raw.put(n.lodLevel());
            raw.put(n.nodeFullOpaque8());
            raw.put(n.uniformLight());
            raw.put((byte) (mc.length > 0 ? 1 : 0));
            raw.putShort(n.visibilityMask());
            raw.putShort(n.minWorldY());
            raw.putShort(n.maxWorldY());
            raw.putShort((short) (vq.length >>> 1));
            raw.putShort((short) (mc.length / MacroCard16.INT_STRIDE));
            raw.putShort((short) 0); // alignment pad -> exact 24B node header
            for (int w : vq) {
                raw.putInt(w);
            }
            for (int w : mc) {
                raw.putInt(w);
            }
        }
        return rawLen;
    }

    /** Decodes a raw uncompressed {@code .vclod} v5 page into heap records (tests, baker, rollup). */
    public static DecodedPage decodeRawPage(
            ByteBuffer rawBuf, int rawOffset, int rawLen, int entryCount, VclodCodec.MaterialIdResolver idResolver) {
        VclodCodec.MaterialIdResolver resolver = idResolver != null ? idResolver : VclodCodec.IDENTITY_ID_RESOLVER;
        ByteBuffer buf = rawBuf.slice(rawOffset, rawLen).order(ByteOrder.LITTLE_ENDIAN);
        int[] liveMats = readMaterialPalette(buf, resolver);
        int biomeCount = buf.getInt();
        if (biomeCount <= 0 || biomeCount > BiomePaletteInterner.MAX_ENTRIES) {
            throw new IllegalArgumentException("Invalid .vclod v5 biomePalette count: " + biomeCount);
        }
        int[] sharedBiome = new int[BiomePaletteInterner.MAX_ENTRIES];
        Arrays.fill(sharedBiome, 0xFFFFFFFF);
        for (int b = 0; b < biomeCount; b++) {
            sharedBiome[b] = buf.getInt();
        }
        List<PageNodeEntry> nodes = new ArrayList<>(entryCount);
        for (int i = 0; i < entryCount; i++) {
            long nk = buf.getLong();
            byte lod = buf.get();
            byte fullOp8 = buf.get();
            byte uniLight = buf.get();
            buf.get(); // flags
            short visMask = buf.getShort();
            short minY = buf.getShort();
            short maxY = buf.getShort();
            int vqCount = buf.getShort() & 0xFFFF;
            int mcCount = buf.getShort() & 0xFFFF;
            buf.getShort(); // pad

            int[] vq = new int[vqCount * 2];
            for (int q = 0; q < vqCount; q++) {
                vq[q * 2] = buf.getInt();
                int w1 = buf.getInt();
                int palIdx = w1 & 0xFFFF;
                int liveMat = palIdx < liveMats.length ? liveMats[palIdx] : 0;
                vq[q * 2 + 1] = (w1 & 0xFFFF0000) | (liveMat & 0xFFFF);
            }
            int[] mc = new int[mcCount * MacroCard16.INT_STRIDE];
            for (int c = 0; c < mcCount; c++) {
                int base = c * MacroCard16.INT_STRIDE;
                mc[base] = buf.getInt();
                int w1 = buf.getInt();
                int palIdx = MacroCard16.unpackRegionMatIdx12(w1);
                int liveMat = palIdx < liveMats.length ? liveMats[palIdx] : 0;
                mc[base + 1] = (w1 & 0xF000FFFF) | ((liveMat & 0xFFF) << 16);
                mc[base + 2] = buf.getInt();
                mc[base + 3] = buf.getInt();
            }
            nodes.add(new PageNodeEntry(nk, lod, fullOp8, uniLight, visMask, minY, maxY, vq, mc, sharedBiome));
        }
        return new DecodedPage(sharedBiome, biomeCount, nodes);
    }

    /**
     * Decodes a raw uncompressed {@code .vclod} v5 page directly from off-heap {@code rawBuf} into
     * reusable off-heap {@link OffHeapPageDecodeScratch} buffers (remapping {@code MaterialKey -> runtimeId}
     * and expanding {@code 16 B MacroCard16 -> 80 B GeneralQuad} in-place with {@code 0 B} Java heap per tile).
     */
    public static int decodeRawPageIntoOffHeap(
            ByteBuffer rawBuf, int rawOffset, int rawLen, int entryCount,
            VclodCodec.MaterialIdResolver idResolver,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            OffHeapPageDecodeScratch dst) {
        Objects.requireNonNull(dst, "dst");
        VclodCodec.MaterialIdResolver resolver = idResolver != null ? idResolver : VclodCodec.IDENTITY_ID_RESOLVER;
        ByteBuffer buf = rawBuf.slice(rawOffset, rawLen).order(ByteOrder.LITTLE_ENDIAN);
        dst.reset(entryCount);

        int palCount = buf.getInt();
        if (palCount <= 0 || palCount > MAX_PAGE_PALETTE_ENTRIES) {
            throw new IllegalArgumentException("Invalid .vclod v5 material palette count: " + palCount);
        }
        dst.ensureMatCapacity(palCount);
        for (int p = 0; p < palCount; p++) {
            int strLen = buf.getShort() & 0xFFFF;
            byte[] strBytes = new byte[strLen];
            buf.get(strBytes);
            byte role = buf.get();
            if (p == 0 && strLen == 0) {
                dst.liveMatIds[0] = 0;
            } else {
                int resolved = resolver.resolveMaterialId(new VclodCodec.MaterialKey(
                        new String(strBytes, StandardCharsets.UTF_8), role));
                dst.liveMatIds[p] = Math.max(0, resolved & 0xFFFF);
            }
        }

        int biomeCount = buf.getInt();
        if (biomeCount <= 0 || biomeCount > BiomePaletteInterner.MAX_ENTRIES) {
            throw new IllegalArgumentException("Invalid .vclod v5 biomePalette count: " + biomeCount);
        }
        dst.biomePaletteCount = biomeCount;
        for (int b = 0; b < biomeCount; b++) {
            dst.biomePaletteDst.putInt(buf.getInt());
        }
        dst.biomePaletteDst.flip();

        for (int i = 0; i < entryCount; i++) {
            long nk = buf.getLong();
            byte lod = buf.get();
            byte fullOp8 = buf.get();
            byte uniLight = buf.get();
            buf.get(); // flags
            short visMask = buf.getShort();
            short minY = buf.getShort();
            short maxY = buf.getShort();
            int vqCount = buf.getShort() & 0xFFFF;
            int mcCount = buf.getShort() & 0xFFFF;
            buf.getShort(); // pad

            int vByteOff = dst.voxelQuadDst.position();
            dst.ensureVoxelCapacity(vByteOff + vqCount * QuadData.BYTE_SIZE);
            for (int q = 0; q < vqCount; q++) {
                dst.voxelQuadDst.putInt(buf.getInt());
                int w1 = buf.getInt();
                int palIdx = w1 & 0xFFFF;
                int liveMat = palIdx < palCount ? dst.liveMatIds[palIdx] : 0;
                dst.voxelQuadDst.putInt((w1 & 0xFFFF0000) | (liveMat & 0xFFFF));
            }

            int gByteOff = dst.generalQuadDst.position();
            dst.ensureGeneralCapacity(gByteOff + mcCount * GeneralQuadLayout.BYTE_SIZE);
            for (int c = 0; c < mcCount; c++) {
                int w0 = buf.getInt();
                int w1 = buf.getInt();
                int w2 = buf.getInt();
                int w3 = buf.getInt();
                int palIdx = MacroCard16.unpackRegionMatIdx12(w1);
                int liveMat = palIdx < palCount ? dst.liveMatIds[palIdx] : 0;
                MacroCard16.expandCardToGeneralQuadBuffer(
                        w0, w1, w2, w3, liveMat, uvLookup, dst.uvScratch, dst.generalQuadDst);
            }

            dst.entryNodeKeys[i] = nk;
            dst.entryLods[i] = lod;
            dst.entryFullOpaque8[i] = fullOp8;
            dst.entryUniformLight[i] = uniLight;
            dst.entryVisMasks[i] = visMask;
            dst.entryMinY[i] = minY;
            dst.entryMaxY[i] = maxY;
            dst.entryVoxelByteOffsets[i] = vByteOff;
            dst.entryVoxelQuadCounts[i] = vqCount;
            dst.entryGeneralByteOffsets[i] = gByteOff;
            dst.entryGeneralQuadCounts[i] = mcCount;
            dst.decodedEntryCount = i + 1;
        }
        dst.voxelQuadDst.flip();
        dst.generalQuadDst.flip();
        return entryCount;
    }

    /**
     * Exact integer {@code 2×2×2} {@link MacroCard16} rollup across 8 octant children
     * ({@code oct = (oy << 2) | (oz << 1) | ox}) into a parent {@code LOD 2} super-node:
     * offsets child card origins by exact quarter-meter octant shifts, drops {@code P3} flora cards
     * (fading into Stream-0 {@code FLAG_FLORA_SPLAT}), runs exact integer coplanar stitching, and
     * enforces {@link MacroStream1ProxyExtractor#CAP_LOD2_NODE} ({@code <= 192}) with {@code 0}
     * {@code BiomePalette} overflow.
     */
    public static int[] rollupMacroCards2x2x2(int[][] octantCards8, int childExtentMeters, int targetLod) {
        if (octantCards8 == null || octantCards8.length != 8 || targetLod > 2) {
            return new int[0]; // LOD 3..4 stays 100% Stream 0!
        }
        int childExtentQ = childExtentMeters * MacroCard16.UNITS_PER_METER;
        int totalCap = 0;
        for (int[] c : octantCards8) {
            if (c != null) {
                totalCap += c.length;
            }
        }
        if (totalCap == 0) {
            return new int[0];
        }
        int[] merged = new int[totalCap];
        int count = 0;
        for (int oct = 0; oct < 8; oct++) {
            int[] src = octantCards8[oct];
            if (src == null || src.length < MacroCard16.INT_STRIDE) {
                continue;
            }
            int dxQ = (oct & 1) * childExtentQ;
            int dzQ = ((oct >>> 1) & 1) * childExtentQ;
            int dyQ = ((oct >>> 2) & 1) * childExtentQ;
            int nCards = src.length / MacroCard16.INT_STRIDE;
            for (int i = 0; i < nCards; i++) {
                int b = i * MacroCard16.INT_STRIDE;
                int w0 = src[b], w1 = src[b + 1], w2 = src[b + 2], w3 = src[b + 3];
                int prio = MacroCard16.unpackPrio2(w3);
                if (targetLod == 2 && prio == MacroCard16.PRIO_P3_CROP_FLORA) {
                    continue; // P3 crops fade into LOD 2..4 FLAG_FLORA_SPLAT
                }
                int nxQ = MacroCard16.unpackOxQ(w0) + dxQ;
                int nyQ = MacroCard16.unpackOyQ(w0) + dyQ;
                int nzQ = MacroCard16.unpackOzQ(w0) + dzQ;
                if (nxQ > MacroCard16.MAX_ORIGIN_Q || nyQ > MacroCard16.MAX_ORIGIN_Q || nzQ > MacroCard16.MAX_ORIGIN_Q) {
                    continue;
                }
                int dstBase = count * MacroCard16.INT_STRIDE;
                merged[dstBase] = MacroCard16.packW0(
                        nxQ, nyQ, nzQ, MacroCard16.unpackOrient3(w0), MacroCard16.unpackBiasMode2(w0));
                merged[dstBase + 1] = w1;
                merged[dstBase + 2] = w2;
                merged[dstBase + 3] = w3;
                count++;
            }
        }
        int stitched = MacroCard16.stitchCoplanarCards(merged, count);
        int cap = MacroStream1ProxyExtractor.maxCardsForLod(targetLod);
        if (stitched <= cap) {
            return MacroCard16.trimCopy(merged, stitched);
        }
        // Trim strictly in P3 -> P2 -> P1 -> P0 order down to cap.
        int[] prioCounts = new int[4];
        for (int i = 0; i < stitched; i++) {
            prioCounts[MacroCard16.unpackPrio2(merged[i * MacroCard16.INT_STRIDE + 3])]++;
        }
        int excess = stitched - cap;
        for (int p = 3; p >= 0 && excess > 0; p--) {
            int drop = Math.min(prioCounts[p], excess);
            prioCounts[p] -= drop;
            excess -= drop;
        }
        int[] out = new int[cap * MacroCard16.INT_STRIDE];
        int[] kept = new int[4];
        int outIdx = 0;
        for (int p = 0; p < 4; p++) {
            for (int i = 0; i < stitched && kept[p] < prioCounts[p]; i++) {
                int base = i * MacroCard16.INT_STRIDE;
                if (MacroCard16.unpackPrio2(merged[base + 3]) == p) {
                    System.arraycopy(merged, base, out, outIdx * MacroCard16.INT_STRIDE, MacroCard16.INT_STRIDE);
                    outIdx++;
                    kept[p]++;
                }
            }
        }
        return MacroCard16.trimCopy(out, outIdx);
    }

    private static int internMaterialKey(
            int matId, VclodCodec.MaterialKeyLookup lookup,
            List<VclodCodec.MaterialKey> palette, Map<VclodCodec.MaterialKey, Integer> indexMap) {
        if (matId == 0) {
            return 0;
        }
        VclodCodec.MaterialKey mk = lookup.keyForMaterialId(matId);
        if (mk == null) {
            mk = VclodCodec.MaterialKey.SENTINEL;
        }
        Integer existing = indexMap.get(mk);
        if (existing != null) {
            return existing;
        }
        if (palette.size() >= MAX_PAGE_PALETTE_ENTRIES) {
            return 0;
        }
        int idx = palette.size();
        palette.add(mk);
        indexMap.put(mk, idx);
        return idx;
    }

    private static int[] readMaterialPalette(ByteBuffer buf, VclodCodec.MaterialIdResolver resolver) {
        int palCount = buf.getInt();
        if (palCount <= 0 || palCount > MAX_PAGE_PALETTE_ENTRIES) {
            throw new IllegalArgumentException("Invalid .vclod v5 material palette count: " + palCount);
        }
        int[] liveMats = new int[palCount];
        for (int p = 0; p < palCount; p++) {
            int strLen = buf.getShort() & 0xFFFF;
            byte[] strBytes = new byte[strLen];
            buf.get(strBytes);
            byte role = buf.get();
            if (p == 0 && strLen == 0) {
                liveMats[0] = 0;
            } else {
                int resolved = resolver.resolveMaterialId(new VclodCodec.MaterialKey(
                        new String(strBytes, StandardCharsets.UTF_8), role));
                if (resolved < 0 || resolved > 0xFFFF) {
                    throw new IllegalArgumentException("Unresolved .vclod v5 MaterialKey");
                }
                liveMats[p] = resolved;
            }
        }
        return liveMats;
    }
}
