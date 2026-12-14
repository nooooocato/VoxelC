package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SuperNodeCollapse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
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
    public static final int CURRENT_GEOMETRY_EPOCH = 4;
    /** Fixed 28-byte v5 page header size. */
    public static final int HEADER_BYTES = 28;
    /** Batched pyramid page footprint in chunks ({@code 16 × 16} chunks = {@code 256 m × 256 m}). */
    public static final int PAGE_SIZE_CHUNKS = 16;
    /** Disk budget ceiling for {@code LOD 1} ({@code 2 m} voxel): strictly {@code <= 256} chunks. */
    public static final int MAX_LOD1_DISK_RADIUS_CHUNKS = 256;
    /** Disk budget ceiling for {@code LOD 2..4} ({@code 4..16 m} voxel): {@code <= 512} chunks. */
    public static final int MAX_PYRAMID_DISK_RADIUS_CHUNKS = 512;

    private static final int NODE_HEADER_BYTES = 24;
    private static final int NODE_FLAG_MACRO_CARDS = 1 << 0;
    private static final int NODE_FLAG_VOLUMETRIC_SIDECAR = 1 << 1;
    private static final int MAX_RAW_PAGE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_PAGE_PALETTE_ENTRIES = 4096;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private VclodV5Codec() {
    }

    /** Validation outcome for a 28-byte {@code .vclod} v5 page header. */
    public enum HeaderStatus {
        VALID,
        STALE_OPTICAL_POLICY,
        HARD_DROP_GEOMETRY_EPOCH,
        INVALID_HEADER
    }

    /** Reusable mutable header view avoiding per-page {@link PageHeader} allocations on hot IO decode. */
    public static final class MutablePageHeader {
        private HeaderStatus status = HeaderStatus.INVALID_HEADER;
        private int formatVersion;
        private int geometryEpoch;
        private long opticalPolicyHash;
        private int entryCount;
        private int rawLen;
        private int crc32;

        public HeaderStatus status() { return status; }
        public int formatVersion() { return formatVersion; }
        public int geometryEpoch() { return geometryEpoch; }
        public long opticalPolicyHash() { return opticalPolicyHash; }
        public int entryCount() { return entryCount; }
        public int rawLen() { return rawLen; }
        public int crc32() { return crc32; }
        public boolean isUsable() { return status == HeaderStatus.VALID || status == HeaderStatus.STALE_OPTICAL_POLICY; }
        public boolean isStale() { return status == HeaderStatus.STALE_OPTICAL_POLICY; }

        void set(HeaderStatus status, int formatVersion, int geometryEpoch,
                long opticalPolicyHash, int entryCount, int rawLen, int crc32) {
            this.status = status;
            this.formatVersion = formatVersion;
            this.geometryEpoch = geometryEpoch;
            this.opticalPolicyHash = opticalPolicyHash;
            this.entryCount = entryCount;
            this.rawLen = rawLen;
            this.crc32 = crc32;
        }
    }

    /** Result of folding 8 child octants' Stream-0 {@code QuadData} into a parent super-node. */
    public record RolledUpStream0(int[] packedVoxelQuads, int[] biomePalette, short visibilityMask) {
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
            int[] localBiomePalette,
            byte[] volumetricSidecar
    ) {
        public PageNodeEntry {
            packedVoxelQuads = packedVoxelQuads != null ? packedVoxelQuads : new int[0];
            macroCards16 = macroCards16 != null ? macroCards16 : new int[0];
            localBiomePalette = localBiomePalette != null ? localBiomePalette : new int[0];
            volumetricSidecar = volumetricSidecar != null ? volumetricSidecar : EMPTY_BYTES;
        }

        public PageNodeEntry(
                long nodeKey,
                byte lodLevel,
                byte nodeFullOpaque8,
                byte uniformLight,
                short visibilityMask,
                short minWorldY,
                short maxWorldY,
                int[] packedVoxelQuads,
                int[] macroCards16,
                int[] localBiomePalette) {
            this(nodeKey, lodLevel, nodeFullOpaque8, uniformLight, visibilityMask,
                    minWorldY, maxWorldY, packedVoxelQuads, macroCards16, localBiomePalette, EMPTY_BYTES);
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
        private ByteBuffer macroCardDst;
        private ByteBuffer biomePaletteDst;
        private ByteBuffer sidecarDst;
        private int[] liveMatIds = new int[256];
        private final float[] uvScratch = new float[4];
        private final CRC32 reusableCrc32 = new CRC32();
        private final MutablePageHeader reusableHeader = new MutablePageHeader();
        private byte[] utf8Scratch = new byte[256];
        private static final int MAT_CACHE_CAP = 2048;
        private static final int MAT_CACHE_MASK = MAT_CACHE_CAP - 1;
        private final long[] matCacheHash = new long[MAT_CACHE_CAP];
        private final int[] matCacheMeta = new int[MAT_CACHE_CAP];
        private final int[] matCacheId = new int[MAT_CACHE_CAP];
        private VclodCodec.MaterialIdResolver lastMatResolver;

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
        private int[] entryMacroCardByteOffsets = new int[256];
        private int[] entrySidecarByteOffsets = new int[256];
        private int[] entrySidecarByteLengths = new int[256];
        private int decodedEntryCount;
        private int biomePaletteCount;

        public OffHeapPageDecodeScratch(int initialVoxelBytes, int initialGeneralBytes) {
            this.voxelQuadDst = ByteBuffer.allocateDirect(Math.max(4096, initialVoxelBytes))
                    .order(ByteOrder.LITTLE_ENDIAN);
            this.generalQuadDst = ByteBuffer.allocateDirect(Math.max(4096, initialGeneralBytes))
                    .order(ByteOrder.LITTLE_ENDIAN);
            this.macroCardDst = ByteBuffer.allocateDirect(Math.max(4096, initialGeneralBytes / 4))
                    .order(ByteOrder.LITTLE_ENDIAN);
            this.biomePaletteDst = ByteBuffer.allocateDirect(BiomePaletteInterner.MAX_ENTRIES * Integer.BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN);
            this.sidecarDst = ByteBuffer.allocateDirect(4096).order(ByteOrder.LITTLE_ENDIAN);
        }

        public int decodedEntryCount() { return decodedEntryCount; }
        public int biomePaletteCount() { return biomePaletteCount; }
        public ByteBuffer voxelQuadBuffer() { return voxelQuadDst; }
        public ByteBuffer generalQuadBuffer() { return generalQuadDst; }
        public ByteBuffer macroCardBuffer() { return macroCardDst; }
        public ByteBuffer biomePaletteBuffer() { return biomePaletteDst; }
        public ByteBuffer volumetricSidecarBuffer() { return sidecarDst; }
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
        public int entryMacroCardByteOffset(int i) { return entryMacroCardByteOffsets[i]; }
        public int entrySidecarByteOffset(int i) { return entrySidecarByteOffsets[i]; }
        public int entrySidecarByteLength(int i) { return entrySidecarByteLengths[i]; }
        public CRC32 reusableCrc32() { return reusableCrc32; }
        public MutablePageHeader reusableHeader() { return reusableHeader; }

        int resolveMaterialZeroAlloc(
                ByteBuffer rawBuf, int strStart, int strLen, byte role, VclodCodec.MaterialIdResolver resolver) {
            if (resolver != lastMatResolver) {
                Arrays.fill(matCacheMeta, 0);
                lastMatResolver = resolver;
            }
            long h = 0xcbf29ce484222325L;
            for (int i = 0; i < strLen; i++) {
                h ^= (rawBuf.get(strStart + i) & 0xFFL);
                h *= 0x100000001b3L;
            }
            h ^= (role & 0xFFL);
            h *= 0x100000001b3L;
            h ^= (h >>> 33);
            int meta = ((strLen + 1) << 8) | (role & 0xFF);
            int slot = (int) h & MAT_CACHE_MASK;
            for (int probe = 0; probe < 16; probe++) {
                int m = matCacheMeta[slot];
                if (m == 0) {
                    if (utf8Scratch.length < strLen) {
                        utf8Scratch = new byte[Math.max(strLen, utf8Scratch.length * 2)];
                    }
                    for (int i = 0; i < strLen; i++) {
                        utf8Scratch[i] = rawBuf.get(strStart + i);
                    }
                    int rawId = resolver.resolveMaterialId(new VclodCodec.MaterialKey(
                            new String(utf8Scratch, 0, strLen, StandardCharsets.UTF_8), role));
                    int resolved = (rawId > 0 && rawId <= 0xFFFF) ? rawId : 0;
                    matCacheHash[slot] = h;
                    matCacheMeta[slot] = meta;
                    matCacheId[slot] = resolved;
                    return resolved;
                }
                if (m == meta && matCacheHash[slot] == h) {
                    return matCacheId[slot];
                }
                slot = (slot + 1) & MAT_CACHE_MASK;
            }
            if (utf8Scratch.length < strLen) {
                utf8Scratch = new byte[Math.max(strLen, utf8Scratch.length * 2)];
            }
            for (int i = 0; i < strLen; i++) {
                utf8Scratch[i] = rawBuf.get(strStart + i);
            }
            int rawId = resolver.resolveMaterialId(new VclodCodec.MaterialKey(
                    new String(utf8Scratch, 0, strLen, StandardCharsets.UTF_8), role));
            return (rawId > 0 && rawId <= 0xFFFF) ? rawId : 0;
        }

        void reset(int entryCount) {
            this.decodedEntryCount = 0;
            this.biomePaletteCount = 0;
            voxelQuadDst.clear();
            generalQuadDst.clear();
            macroCardDst.clear();
            biomePaletteDst.clear();
            sidecarDst.clear();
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
                entryMacroCardByteOffsets = new int[next];
                entrySidecarByteOffsets = new int[next];
                entrySidecarByteLengths = new int[next];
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

        void ensureMacroCardCapacity(int neededBytes) {
            if (macroCardDst.capacity() < neededBytes) {
                int pos = macroCardDst.position();
                ByteBuffer next = ByteBuffer.allocateDirect(Math.max(neededBytes, macroCardDst.capacity() * 2))
                        .order(ByteOrder.LITTLE_ENDIAN);
                macroCardDst.flip();
                next.put(macroCardDst);
                next.position(pos);
                macroCardDst = next;
            }
        }

        void ensureSidecarCapacity(int neededBytes) {
            if (sidecarDst.capacity() < neededBytes) {
                int pos = sidecarDst.position();
                ByteBuffer next = ByteBuffer.allocateDirect(Math.max(neededBytes, sidecarDst.capacity() * 2))
                        .order(ByteOrder.LITTLE_ENDIAN);
                sidecarDst.flip();
                next.put(sidecarDst);
                next.position(pos);
                sidecarDst = next;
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

    /** Unpacks signed 28-bit {@code pageX} from a packed {@link #packPageKey} value. */
    public static int unpackPageX(long pageKey) {
        return (int) ((pageKey << 8) >> 36);
    }

    /** Unpacks signed 28-bit {@code pageZ} from a packed {@link #packPageKey} value. */
    public static int unpackPageZ(long pageKey) {
        return (int) ((pageKey << 36) >> 36);
    }

    /** Unpacks {@code lodLevel} ({@code 1..4}) from a packed {@link #packPageKey} value. */
    public static int unpackLodLevel(long pageKey) {
        return (int) ((pageKey >>> 56) & 0xFL);
    }

    /**
     * Rolls up a list of child {@link PageNodeEntry} nodes by {@code 2×2×2} into {@code parentLod ∈ [2..4]}
     * combining {@code nodeFullOpaque8} ({@link SuperNodeCollapse#fold2x2x2OpaqueMask}), Stream-0
     * {@link #rollupStream0Quads2x2x2}, and {@code MacroCard16} {@link #rollupMacroCards2x2x2}.
     *
     * <p>When {@code parentLod == 2} and inputs include {@code nodeShift = 0} ({@code 16 m}) {@code LOD 1}
     * sections, those sections are first merged losslessly {@code 2×2×2} into {@code nodeShift = 1}
     * ({@code 32 m}, {@code 16×16×16} of {@code 2 m} cells) so all 8 octants per {@code 32 m} tile are
     * preserved with zero overwrites or spatial gaps before folding into {@code nodeShift = 2} ({@code 64 m}).
     */
    public static List<PageNodeEntry> rollupLodLevel(List<PageNodeEntry> childNodes, int parentLod) {
        return rollupLodLevel(childNodes, parentLod, null);
    }

    /**
     * Rolls up a {@code 256 m} page from child nodes to {@code parentLod} ({@code 2..4}),
     * cooperatively aborting with an empty list between parent node groups if {@code abortCheck}
     * turns {@code true} (for sub-millisecond preemption by world exit or high-priority horizon loads).
     */
    public static List<PageNodeEntry> rollupLodLevel(
            List<PageNodeEntry> childNodes, int parentLod, BooleanSupplier abortCheck) {
        if (childNodes == null || childNodes.isEmpty() || (abortCheck != null && abortCheck.getAsBoolean())) {
            return List.of();
        }
        int parentShift = Math.clamp(parentLod, 1, PackedNodeKey.MAX_NODE_SHIFT);
        List<PageNodeEntry> inputs = childNodes;
        if (parentShift == 2) {
            List<PageNodeEntry> shift0 = null;
            List<PageNodeEntry> ready = null;
            for (PageNodeEntry c : childNodes) {
                if (PackedNodeKey.nodeShift(c.nodeKey()) == 0) {
                    if (shift0 == null) {
                        shift0 = new ArrayList<>();
                    }
                    shift0.add(c);
                } else {
                    if (ready == null) {
                        ready = new ArrayList<>();
                    }
                    ready.add(c);
                }
            }
            if (shift0 != null) {
                List<PageNodeEntry> mergedShift1 = fold2x2x2Level(shift0, 1, 1, false, abortCheck);
                if (abortCheck != null && abortCheck.getAsBoolean()) {
                    return List.of();
                }
                if (ready == null || ready.isEmpty()) {
                    inputs = mergedShift1;
                } else {
                    inputs = new ArrayList<>(mergedShift1.size() + ready.size());
                    inputs.addAll(mergedShift1);
                    inputs.addAll(ready);
                }
            }
        }
        return fold2x2x2Level(inputs, parentShift, parentLod, true, abortCheck);
    }

    private static List<PageNodeEntry> fold2x2x2Level(
            List<PageNodeEntry> childNodes,
            int targetShift,
            int targetLod,
            boolean downsample2x,
            BooleanSupplier abortCheck) {
        if (childNodes == null || childNodes.isEmpty() || (abortCheck != null && abortCheck.getAsBoolean())) {
            return List.of();
        }
        Map<Long, PageNodeEntry[]> groups = new LinkedHashMap<>();
        int childExtentMeters = 16 << Math.max(0, targetShift - 1);
        int childStep = 1 << Math.max(0, targetShift - 1);
        for (PageNodeEntry c : childNodes) {
            int cx = PackedNodeKey.originSectionX(c.nodeKey());
            int cy = PackedNodeKey.originSectionY(c.nodeKey());
            int cz = PackedNodeKey.originSectionZ(c.nodeKey());
            long parentKey = PackedNodeKey.fromSection(targetShift, cx, cy, cz);
            int ox = ((cx - PackedNodeKey.originSectionX(parentKey)) / childStep) & 1;
            int oy = ((cy - PackedNodeKey.originSectionY(parentKey)) / childStep) & 1;
            int oz = ((cz - PackedNodeKey.originSectionZ(parentKey)) / childStep) & 1;
            int oct = (oy << 2) | (oz << 1) | ox;
            groups.computeIfAbsent(parentKey, _ -> new PageNodeEntry[8])[oct] = c;
        }
        Map<Long, Byte> parentOpaqueByKey = new LinkedHashMap<>(groups.size());
        byte[] tmpChildOp = new byte[8];
        for (Map.Entry<Long, PageNodeEntry[]> g : groups.entrySet()) {
            PageNodeEntry[] kids = g.getValue();
            Arrays.fill(tmpChildOp, (byte) 0);
            for (int oct = 0; oct < 8; oct++) {
                if (kids[oct] != null) {
                    tmpChildOp[oct] = kids[oct].nodeFullOpaque8();
                }
            }
            parentOpaqueByKey.put(g.getKey(), SuperNodeCollapse.fold2x2x2OpaqueMask(tmpChildOp));
        }
        int parentStep = 1 << targetShift;
        java.util.Set<Long> knownColumns = new java.util.HashSet<>(groups.size() * 2);
        Map<Long, long[]> edgeMasksByKey = new LinkedHashMap<>(groups.size() * 2);
        for (Map.Entry<Long, PageNodeEntry[]> g : groups.entrySet()) {
            long gk = g.getKey();
            int gnx = PackedNodeKey.nx(gk);
            int gnz = PackedNodeKey.nz(gk);
            knownColumns.add((((long) gnx) << 32) | (gnz & 0xFFFFFFFFL));
            edgeMasksByKey.put(gk, buildParentBoundaryMask16(g.getValue(), downsample2x));
        }
        byte[] neighborOpaque6 = new byte[6];
        List<PageNodeEntry> out = new ArrayList<>(groups.size());
        for (Map.Entry<Long, PageNodeEntry[]> g : groups.entrySet()) {
            if (abortCheck != null && abortCheck.getAsBoolean()) {
                return List.of();
            }
            PageNodeEntry[] kids = g.getValue();
            int[][] childCards = new int[8][];
            int minY = Short.MAX_VALUE;
            int maxY = Short.MIN_VALUE;
            int maxSky = 0;
            int maxBlk = 0;
            short visMask = 0;
            PageNodeEntry rep = null;
            for (int oct = 0; oct < 8; oct++) {
                PageNodeEntry k = kids[oct];
                if (k == null) {
                    continue;
                }
                if (rep == null) {
                    rep = k;
                }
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
            long parentKey = g.getKey();
            int parentFullOp8 = parentOpaqueByKey.getOrDefault(parentKey, (byte) 0) & 0xFF;
            int[] parentCards = rollupMacroCards2x2x2(childCards, childExtentMeters, targetLod);
            int[] rolledQuads;
            int[] rolledPalette;
            short rolledVisMask;
            boolean buriedSolid = false;
            if (parentFullOp8 == 0xFF) {
                int px = PackedNodeKey.originSectionX(parentKey);
                int py = PackedNodeKey.originSectionY(parentKey);
                int pz = PackedNodeKey.originSectionZ(parentKey);
                neighborOpaque6[0] = parentOpaqueByKey.getOrDefault(PackedNodeKey.fromSection(targetShift, px + parentStep, py, pz), (byte) 0);
                neighborOpaque6[1] = parentOpaqueByKey.getOrDefault(PackedNodeKey.fromSection(targetShift, px - parentStep, py, pz), (byte) 0);
                neighborOpaque6[2] = parentOpaqueByKey.getOrDefault(PackedNodeKey.fromSection(targetShift, px, py + parentStep, pz), (byte) 0);
                neighborOpaque6[3] = parentOpaqueByKey.getOrDefault(PackedNodeKey.fromSection(targetShift, px, py - parentStep, pz), (byte) 0);
                neighborOpaque6[4] = parentOpaqueByKey.getOrDefault(PackedNodeKey.fromSection(targetShift, px, py, pz + parentStep), (byte) 0);
                neighborOpaque6[5] = parentOpaqueByKey.getOrDefault(PackedNodeKey.fromSection(targetShift, px, py, pz - parentStep), (byte) 0);
                buriedSolid = SuperNodeCollapse.computeExposedBoundaryFaceMask6(neighborOpaque6) == 0;
            }
            if (buriedSolid) {
                rolledQuads = new int[0];
                rolledPalette = new int[]{0xFFFFFFFF};
                rolledVisMask = 0;
            } else {
                RolledUpStream0 foldedS0 = foldStream0Octants2x2x2(
                        kids, targetLod, downsample2x,
                        (dir, x, y, z) -> isOuterSuperNodeFluidOccluded(
                                parentKey, targetShift, dir, x, y, z, knownColumns, edgeMasksByKey));
                rolledQuads = foldedS0.packedVoxelQuads();
                rolledPalette = foldedS0.biomePalette();
                rolledVisMask = (short) (visMask | foldedS0.visibilityMask());
            }
            out.add(new PageNodeEntry(
                    parentKey, (byte) targetLod, (byte) parentFullOp8,
                    (byte) ((maxSky << 4) | maxBlk), rolledVisMask,
                    (short) minY, (short) maxY,
                    rolledQuads, parentCards, rolledPalette));
        }
        return out;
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

    /** Parses and validates a 28-byte {@code .vclod} v5 header into {@code out} with zero heap allocations. */
    public static void parseAndValidateHeaderInto(
            ByteBuffer src, int offset, int expectedGeometryEpoch, long expectedOpticalPolicyHash,
            MutablePageHeader out) {
        if (src == null || src.capacity() - offset < HEADER_BYTES) {
            out.set(HeaderStatus.INVALID_HEADER, 0, 0, 0L, 0, 0, 0);
            return;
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
                    || entryCount < 0 || rawLen < 8 || rawLen > MAX_RAW_PAGE_BYTES
                    || (long) entryCount * NODE_HEADER_BYTES > rawLen) {
                out.set(HeaderStatus.INVALID_HEADER, version, geomEpoch, optHash, entryCount, rawLen, crc32);
                return;
            }
            if (geomEpoch != expectedGeometryEpoch) {
                out.set(HeaderStatus.HARD_DROP_GEOMETRY_EPOCH, version, geomEpoch, optHash, entryCount, rawLen, crc32);
                return;
            }
            HeaderStatus status = (expectedOpticalPolicyHash != 0L && optHash != expectedOpticalPolicyHash)
                    ? HeaderStatus.STALE_OPTICAL_POLICY
                    : HeaderStatus.VALID;
            out.set(status, version, geomEpoch, optHash, entryCount, rawLen, crc32);
        } finally {
            src.order(prev);
        }
    }

    /** Parses and validates a 28-byte {@code .vclod} v5 header (hard-dropping {@code geometryEpoch}, soft-serving {@code STALE} on {@code opticalPolicyHash}). */
    public static PageHeader parseAndValidateHeader(
            ByteBuffer src, int offset, int expectedGeometryEpoch, long expectedOpticalPolicyHash) {
        MutablePageHeader tmp = new MutablePageHeader();
        parseAndValidateHeaderInto(src, offset, expectedGeometryEpoch, expectedOpticalPolicyHash, tmp);
        return new PageHeader(tmp.status(), tmp.formatVersion(), tmp.geometryEpoch(),
                tmp.opticalPolicyHash(), tmp.entryCount(), tmp.rawLen(), tmp.crc32());
    }

    /** Computes standard CRC32 over {@code buf[offset .. offset + len)} with zero heap allocation using {@code crc}. */
    public static int computeCrc32(ByteBuffer buf, int offset, int len, CRC32 crc) {
        crc.reset();
        int prevPos = buf.position();
        int prevLim = buf.limit();
        buf.limit(offset + len).position(offset);
        try {
            crc.update(buf);
            return (int) crc.getValue();
        } finally {
            buf.limit(prevLim).position(prevPos);
        }
    }

    /** Computes standard CRC32 over {@code buf[offset .. offset + len)}. */
    public static int computeCrc32(ByteBuffer buf, int offset, int len) {
        return computeCrc32(buf, offset, len, new CRC32());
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
        long encodeStartNs = System.nanoTime();
        List<int[]> remappedVoxels = new ArrayList<>(nodes.size());
        List<int[]> remappedCards = new ArrayList<>(nodes.size());
        List<byte[]> filteredSidecars = new ArrayList<>(nodes.size());
        long nodesBytes = 0L;
        long sidecarBytesTotal = 0L;

        for (PageNodeEntry node : nodes) {
            int[] localPal = node.localBiomePalette();
            int[] srcV = node.packedVoxelQuads();
            boolean[] floraSplatSlot = new boolean[Math.max(1, localPal.length)];
            for (int i = 0; i + 1 < srcV.length; i += 2) {
                int w1 = srcV[i + 1];
                if ((w1 & QuadData.FLAG_FLORA_SPLAT) != 0) {
                    int localBiome = (w1 >>> 24) & 0xFF;
                    if (localBiome < floraSplatSlot.length) {
                        floraSplatSlot[localBiome] = true;
                    }
                }
            }
            int[] localToSharedBiome = new int[Math.max(1, localPal.length)];
            for (int i = 1; i < localPal.length; i++) {
                int argb = localPal[i];
                int alpha = (argb >>> 24) & 0xFF;
                // Preserve water vs terrain quantization separation cleanly: FLAG_FLORA_SPLAT encodes
                // coverage alpha in [1..191] and must remain in the 5-5-5 terrain/flora domain.
                boolean isWater = !floraSplatSlot[i] && alpha > 0 && alpha < 0xFF;
                localToSharedBiome[i] = sharedBiome.intern(argb, isWater);
            }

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
                int w3 = srcC[base + 3];
                int matId = MacroCard16.unpackRuntimeMatId16(w1, w3);
                int palIdx = internMaterialKey(matId, lookup, matPalette, matIndex);
                dstC[base] = w0;
                dstC[base + 1] = (w1 & 0xF000FFFF) | ((palIdx & 0xFFF) << 16);
                dstC[base + 2] = srcC[base + 2];
                dstC[base + 3] = MacroCard16.clearRuntimeMatHi4(w3);
            }
            remappedCards.add(dstC);
            boolean hasGeo = dstV.length > 0 || dstC.length > 0;
            byte[] sc = VolumetricSidecar.shouldEmit(node.lodLevel(), node.nodeFullOpaque8(), hasGeo)
                    ? node.volumetricSidecar()
                    : EMPTY_BYTES;
            filteredSidecars.add(sc);
            sidecarBytesTotal += sc.length;
            nodesBytes += NODE_HEADER_BYTES + (long) dstV.length * 4L + (long) dstC.length * 4L;
        }

        if (sidecarBytesTotal > 0L && nodes.size() >= 16
                && VolumetricSidecar.shouldDegradeToCompact2B(
                        nodesBytes, sidecarBytesTotal, System.nanoTime() - encodeStartNs)) {
            long degradedTotal = 0L;
            for (int i = 0; i < filteredSidecars.size(); i++) {
                byte[] sc = filteredSidecars.get(i);
                if (sc.length > 0) {
                    byte[] downgraded = VolumetricSidecar.rewriteAsCompact2B(sc);
                    filteredSidecars.set(i, downgraded);
                    degradedTotal += downgraded.length;
                }
            }
            sidecarBytesTotal = degradedTotal;
        }
        nodesBytes += sidecarBytesTotal;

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
            byte[] sc = filteredSidecars.get(i);
            int nodeFlags = (mc.length > 0 ? NODE_FLAG_MACRO_CARDS : 0)
                    | (sc.length > 0 ? NODE_FLAG_VOLUMETRIC_SIDECAR : 0);
            raw.putLong(n.nodeKey());
            raw.put(n.lodLevel());
            raw.put(n.nodeFullOpaque8());
            raw.put(n.uniformLight());
            raw.put((byte) nodeFlags);
            raw.putShort(n.visibilityMask());
            raw.putShort(n.minWorldY());
            raw.putShort(n.maxWorldY());
            int vqCount = vq.length >>> 1;
            int mcCount = mc.length / MacroCard16.INT_STRIDE;
            if (vqCount > 0xFFFF || mcCount > 0xFFFF) {
                throw new IllegalArgumentException(
                        ".vclod v5 node quad/card count exceeds u16 limit: vq=" + vqCount + ", mc=" + mcCount);
            }
            raw.putShort((short) vqCount);
            raw.putShort((short) mcCount);
            raw.putShort((short) 0); // alignment pad -> exact 24B node header
            for (int w : vq) {
                raw.putInt(w);
            }
            for (int w : mc) {
                raw.putInt(w);
            }
            if (sc.length > 0) {
                raw.put(sc);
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
        if (entryCount < 0 || (long) entryCount * NODE_HEADER_BYTES > rawLen) {
            throw new IllegalArgumentException("Invalid .vclod v5 entryCount: " + entryCount);
        }
        List<PageNodeEntry> nodes = new ArrayList<>(entryCount);
        for (int i = 0; i < entryCount; i++) {
            if (buf.remaining() < NODE_HEADER_BYTES) {
                throw new IllegalArgumentException("Truncated .vclod v5 node header at entry " + i);
            }
            long nk = buf.getLong();
            byte lod = buf.get();
            byte fullOp8 = buf.get();
            byte uniLight = buf.get();
            int nodeFlags = buf.get() & 0xFF;
            short visMask = buf.getShort();
            short minY = buf.getShort();
            short maxY = buf.getShort();
            int vqCount = buf.getShort() & 0xFFFF;
            int mcCount = buf.getShort() & 0xFFFF;
            buf.getShort(); // pad
            long neededBytes = (long) vqCount * QuadData.BYTE_SIZE + (long) mcCount * MacroCard16.BYTE_SIZE;
            if (neededBytes > buf.remaining()) {
                throw new IllegalArgumentException("Truncated .vclod v5 node payload at entry " + i);
            }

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
                mc[base + 3] = MacroCard16.packRuntimeMatHi4(buf.getInt(), liveMat);
            }
            byte[] sidecar = EMPTY_BYTES;
            if ((nodeFlags & NODE_FLAG_VOLUMETRIC_SIDECAR) != 0) {
                int scLen = VolumetricSidecar.encodedLengthFromBuffer(buf, buf.position(), buf.limit());
                sidecar = new byte[scLen];
                buf.get(sidecar);
            }
            nodes.add(new PageNodeEntry(nk, lod, fullOp8, uniLight, visMask, minY, maxY, vq, mc, sharedBiome, sidecar));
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
        return decodeRawPageIntoOffHeap(
                rawBuf, rawOffset, rawLen, entryCount, idResolver, uvLookup, dst, true);
    }

    /**
     * Decodes a raw uncompressed {@code .vclod} v5 page into reusable off-heap scratch buffers,
     * optionally skipping {@code 16 B MacroCard16 -> 80 B GeneralQuad} expansion when callers consume
     * only packed {@code MacroCard16} records (avoiding wasted expansion and {@code uvLookup} locks).
     */
    public static int decodeRawPageIntoOffHeap(
            ByteBuffer rawBuf, int rawOffset, int rawLen, int entryCount,
            VclodCodec.MaterialIdResolver idResolver,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            OffHeapPageDecodeScratch dst,
            boolean expandGeneralQuads) {
        Objects.requireNonNull(dst, "dst");
        VclodCodec.MaterialIdResolver resolver = idResolver != null ? idResolver : VclodCodec.IDENTITY_ID_RESOLVER;
        ByteOrder prevOrder = rawBuf.order();
        rawBuf.order(ByteOrder.LITTLE_ENDIAN);
        try {
            if (rawOffset < 0 || rawLen < 8 || (long) rawOffset + rawLen > rawBuf.capacity()
                    || entryCount < 0 || (long) entryCount * NODE_HEADER_BYTES > rawLen) {
                throw new IllegalArgumentException("Invalid .vclod v5 raw slice or entryCount: " + entryCount);
            }
            int pos = rawOffset;
            int end = rawOffset + rawLen;
            dst.reset(entryCount);

            int palCount = rawBuf.getInt(pos);
            pos += 4;
            if (palCount <= 0 || palCount > MAX_PAGE_PALETTE_ENTRIES) {
                throw new IllegalArgumentException("Invalid .vclod v5 material palette count: " + palCount);
            }
            dst.ensureMatCapacity(palCount);
            for (int p = 0; p < palCount; p++) {
                if (pos + 3 > end) {
                    throw new IllegalArgumentException("Truncated .vclod v5 material palette entry " + p);
                }
                int strLen = rawBuf.getShort(pos) & 0xFFFF;
                pos += 2;
                if ((long) pos + strLen + 1L > end) {
                    throw new IllegalArgumentException("Truncated .vclod v5 material string at entry " + p);
                }
                int strStart = pos;
                pos += strLen;
                byte role = rawBuf.get(pos++);
                if (p == 0 && strLen == 0) {
                    dst.liveMatIds[0] = 0;
                } else {
                    dst.liveMatIds[p] = dst.resolveMaterialZeroAlloc(rawBuf, strStart, strLen, role, resolver);
                }
            }

            if (pos + 4 > end) {
                throw new IllegalArgumentException("Truncated .vclod v5 biome palette count");
            }
            int biomeCount = rawBuf.getInt(pos);
            pos += 4;
            if (biomeCount <= 0 || biomeCount > BiomePaletteInterner.MAX_ENTRIES
                    || (long) pos + (long) biomeCount * 4L > end) {
                throw new IllegalArgumentException("Invalid .vclod v5 biomePalette count: " + biomeCount);
            }
            dst.biomePaletteCount = biomeCount;
            for (int b = 0; b < biomeCount; b++) {
                dst.biomePaletteDst.putInt(rawBuf.getInt(pos));
                pos += 4;
            }
            dst.biomePaletteDst.flip();

            for (int i = 0; i < entryCount; i++) {
                if (pos + NODE_HEADER_BYTES > end) {
                    throw new IllegalArgumentException("Truncated .vclod v5 node header at entry " + i);
                }
                long nk = rawBuf.getLong(pos);
                byte lod = rawBuf.get(pos + 8);
                byte fullOp8 = rawBuf.get(pos + 9);
                byte uniLight = rawBuf.get(pos + 10);
                int nodeFlags = rawBuf.get(pos + 11) & 0xFF;
                short visMask = rawBuf.getShort(pos + 12);
                short minY = rawBuf.getShort(pos + 14);
                short maxY = rawBuf.getShort(pos + 16);
                int vqCount = rawBuf.getShort(pos + 18) & 0xFFFF;
                int mcCount = rawBuf.getShort(pos + 20) & 0xFFFF;
                pos += NODE_HEADER_BYTES;
                if ((long) pos + (long) vqCount * QuadData.BYTE_SIZE + (long) mcCount * MacroCard16.BYTE_SIZE > end) {
                    throw new IllegalArgumentException("Truncated .vclod v5 node payload at entry " + i);
                }

                int vByteOff = dst.voxelQuadDst.position();
                dst.ensureVoxelCapacity(vByteOff + vqCount * QuadData.BYTE_SIZE);
                for (int q = 0; q < vqCount; q++) {
                    dst.voxelQuadDst.putInt(rawBuf.getInt(pos));
                    int w1 = rawBuf.getInt(pos + 4);
                    pos += 8;
                    int palIdx = w1 & 0xFFFF;
                    int liveMat = palIdx < palCount ? dst.liveMatIds[palIdx] : 0;
                    dst.voxelQuadDst.putInt((w1 & 0xFFFF0000) | (liveMat & 0xFFFF));
                }

                int gByteOff = dst.generalQuadDst.position();
                int mcByteOff = dst.macroCardDst.position();
                if (expandGeneralQuads) {
                    dst.ensureGeneralCapacity(gByteOff + mcCount * GeneralQuadLayout.BYTE_SIZE);
                }
                dst.ensureMacroCardCapacity(mcByteOff + mcCount * MacroCard16.BYTE_SIZE);
                int emittedCards = 0;
                for (int c = 0; c < mcCount; c++) {
                    int w0 = rawBuf.getInt(pos);
                    int w1 = rawBuf.getInt(pos + 4);
                    int w2 = rawBuf.getInt(pos + 8);
                    int w3 = rawBuf.getInt(pos + 12);
                    pos += 16;
                    int palIdx = MacroCard16.unpackRegionMatIdx12(w1);
                    int liveMat = palIdx < palCount ? dst.liveMatIds[palIdx] : 0;
                    if (liveMat <= 0) {
                        continue; // Never emit sentinel material 0 (missingno) cards across pack changes.
                    }
                    int liveW1 = (w1 & 0xF000_FFFF) | ((liveMat & 0xFFF) << 16);
                    int liveW3 = MacroCard16.packRuntimeMatHi4(w3, liveMat);
                    dst.macroCardDst.putInt(w0);
                    dst.macroCardDst.putInt(liveW1);
                    dst.macroCardDst.putInt(w2);
                    dst.macroCardDst.putInt(liveW3);
                    if (expandGeneralQuads) {
                        MacroCard16.expandCardToGeneralQuadBuffer(
                                w0, w1, w2, liveW3, liveMat, uvLookup, dst.uvScratch, dst.generalQuadDst);
                    }
                    emittedCards++;
                }

                int scOff = dst.sidecarDst.position();
                int scLen = 0;
                if ((nodeFlags & NODE_FLAG_VOLUMETRIC_SIDECAR) != 0) {
                    scLen = VolumetricSidecar.encodedLengthFromBuffer(rawBuf, pos, end);
                    dst.ensureSidecarCapacity(scOff + scLen);
                    for (int s = 0; s < scLen; s++) {
                        dst.sidecarDst.put(rawBuf.get(pos + s));
                    }
                    pos += scLen;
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
                dst.entryGeneralQuadCounts[i] = emittedCards;
                dst.entryMacroCardByteOffsets[i] = mcByteOff;
                dst.entrySidecarByteOffsets[i] = scOff;
                dst.entrySidecarByteLengths[i] = scLen;
                dst.decodedEntryCount = i + 1;
            }
            dst.voxelQuadDst.flip();
            dst.generalQuadDst.flip();
            dst.macroCardDst.flip();
            dst.sidecarDst.flip();
            return entryCount;
        } finally {
            rawBuf.order(prevOrder);
        }
    }

    /**
     * Real {@code 2×2×2} Stream-0 voxel rollup across up to 8 child octants ({@code oct = (oy<<2)|(oz<<1)|ox})
     * into a parent {@code LOD 2..4} {@code 16×16×16} super-node via {@link MacroSectionMesher}:
     * projects every child octant's Stream-0 quads (plus fully-opaque collapsed child octants) into the
     * parent {@code 8×8×8} octant, preserves skyline {@code topDrop4}, {@code MAX} emissive light, and
     * re-interns a unified quantized {@code BiomePalette}.
     */
    public static RolledUpStream0 rollupStream0Quads2x2x2(PageNodeEntry[] childOctants8, int parentLod) {
        return foldStream0Octants2x2x2(childOctants8, Math.clamp(parentLod, 2, 4), true, null);
    }

    private static long[] buildParentBoundaryMask16(PageNodeEntry[] childOctants8, boolean downsample2x) {
        long[] mask = new long[16];
        int childDimLimit = downsample2x ? 16 : 8;
        for (int oct = 0; oct < 8; oct++) {
            PageNodeEntry child = childOctants8[oct];
            if (child == null) {
                continue;
            }
            int ox = (oct & 1) << 3;
            int oz = ((oct >>> 1) & 1) << 3;
            int oy = ((oct >>> 2) & 1) << 3;
            int fullOp = child.nodeFullOpaque8() & 0xFF;
            for (int b = 0; b < 8; b++) {
                if ((fullOp & (1 << b)) == 0) {
                    continue;
                }
                int sx0 = ox + ((b & 1) << 2);
                int sz0 = oz + (((b >>> 1) & 1) << 2);
                int sy0 = oy + (((b >>> 2) & 1) << 2);
                markBoundaryBox(mask, sx0, sx0 + 3, sy0, sy0 + 3, sz0, sz0 + 3);
            }
            int[] vq = child.packedVoxelQuads();
            for (int q = 0; q + 1 < vq.length; q += 2) {
                int w0 = vq[q];
                int cx0 = w0 & 0xF;
                int cy0 = (w0 >>> 4) & 0xF;
                int cz0 = (w0 >>> 8) & 0xF;
                int w = ((w0 >>> 12) & 0xF) + 1;
                int h = ((w0 >>> 16) & 0xF) + 1;
                int dir = (w0 >>> 20) & 0x7;
                if (dir >= 6) {
                    continue;
                }
                int spanX = (dir == 0 || dir == 1) ? 1 : w;
                int spanY = (dir == 2 || dir == 3) ? 1 : h;
                int spanZ = (dir == 0 || dir == 1) ? w : ((dir == 2 || dir == 3) ? h : 1);
                int px0 = ox + (downsample2x ? (cx0 >>> 1) : cx0);
                int py0 = oy + (downsample2x ? (cy0 >>> 1) : cy0);
                int pz0 = oz + (downsample2x ? (cz0 >>> 1) : cz0);
                int cx1 = Math.min(childDimLimit - 1, cx0 + spanX - 1);
                int cy1 = Math.min(childDimLimit - 1, cy0 + spanY - 1);
                int cz1 = Math.min(childDimLimit - 1, cz0 + spanZ - 1);
                int px1 = ox + (downsample2x ? (cx1 >>> 1) : cx1);
                int py1 = oy + (downsample2x ? (cy1 >>> 1) : cy1);
                int pz1 = oz + (downsample2x ? (cz1 >>> 1) : cz1);
                markBoundaryBox(mask, px0, px1, py0, py1, pz0, pz1);
            }
        }
        return mask;
    }

    private static void markBoundaryBox(long[] mask, int x0, int x1, int y0, int y1, int z0, int z1) {
        if (x1 == 15) {
            markFaceRect(mask, 0, z0, z1, y0, y1);
        }
        if (x0 == 0) {
            markFaceRect(mask, 4, z0, z1, y0, y1);
        }
        if (z1 == 15) {
            markFaceRect(mask, 8, x0, x1, y0, y1);
        }
        if (z0 == 0) {
            markFaceRect(mask, 12, x0, x1, y0, y1);
        }
    }

    private static void markFaceRect(long[] mask, int baseWord, int u0, int u1, int y0, int y1) {
        for (int y = y0; y <= y1; y++) {
            int wordIdx = baseWord + (y >>> 2);
            int yShift = (y & 3) << 4;
            for (int u = u0; u <= u1; u++) {
                mask[wordIdx] |= 1L << (yShift + u);
            }
        }
    }

    private static boolean isOuterSuperNodeFluidOccluded(
            long parentKey, int targetShift, int dir, int x, int y, int z,
            java.util.Set<Long> knownColumns, Map<Long, long[]> edgeMasksByKey) {
        int nbNx = PackedNodeKey.nx(parentKey) + (dir == 0 ? 1 : (dir == 1 ? -1 : 0));
        int nbNz = PackedNodeKey.nz(parentKey) + (dir == 4 ? 1 : (dir == 5 ? -1 : 0));
        long colKey = (((long) nbNx) << 32) | (nbNz & 0xFFFFFFFFL);
        if (!knownColumns.contains(colKey)) {
            return true; // Unbaked frontier / isolated tile: keep outer fluid edge free of curtains.
        }
        int ny = PackedNodeKey.ny(parentKey);
        long nbKey = PackedNodeKey.pack(targetShift, nbNx, nbNz, ny);
        long[] nbMask = edgeMasksByKey.get(nbKey);
        if (nbMask == null) {
            return false; // Known column has pure air at this elevation -> keep aqueduct/waterfall outer wall!
        }
        int oppBaseWord = switch (dir) {
            case 0 -> 4;  // self +X touches neighbor -X
            case 1 -> 0;  // self -X touches neighbor +X
            case 4 -> 12; // self +Z touches neighbor -Z
            case 5 -> 8;  // self -Z touches neighbor +Z
            default -> 0;
        };
        int u = (dir == 0 || dir == 1) ? z : x;
        return ((nbMask[oppBaseWord + (y >>> 2)] >>> (((y & 3) << 4) + u)) & 1L) != 0L;
    }

    private static final class RollupScratch {
        final MacroCellAggregator.MacroCellGridSoa parentGrid = new MacroCellAggregator.MacroCellGridSoa(4096);
        final int[] bestDropEighths = new int[4096];
        final boolean[] hasAuthoritativeTop = new boolean[4096];
        final boolean[] fromOpaqueFill = new boolean[4096];
    }

    private static final ThreadLocal<RollupScratch> ROLLUP_SCRATCH =
            ThreadLocal.withInitial(RollupScratch::new);

    private static RolledUpStream0 foldStream0Octants2x2x2(
            PageNodeEntry[] childOctants8, int targetLod, boolean downsample2x,
            MacroSectionMesher.CrossNodeBoundaryOracle boundaryOracle) {
        if (childOctants8 == null || childOctants8.length != 8) {
            return new RolledUpStream0(new int[0], new int[]{0xFFFFFFFF}, (short) 0);
        }
        int clampedLod = Math.clamp(targetLod, 1, 4);
        int childDimLimit = downsample2x ? 16 : 8;
        int childCellDim = downsample2x ? (1 << Math.max(1, clampedLod - 1)) : (1 << clampedLod);
        RollupScratch scratch = ROLLUP_SCRATCH.get();
        MacroCellAggregator.MacroCellGridSoa parentGrid = scratch.parentGrid;
        parentGrid.reset(clampedLod, 16, 1 << clampedLod);
        int[] bestDropEighths = scratch.bestDropEighths;
        Arrays.fill(bestDropEighths, Integer.MAX_VALUE);
        boolean[] hasAuthoritativeTop = scratch.hasAuthoritativeTop;
        Arrays.fill(hasAuthoritativeTop, false);
        boolean[] fromOpaqueFill = scratch.fromOpaqueFill;
        Arrays.fill(fromOpaqueFill, false);
        int fallbackSolidMat = 1;
        for (PageNodeEntry child : childOctants8) {
            if (child != null && child.packedVoxelQuads().length >= 2) {
                int m = child.packedVoxelQuads()[1] & 0xFFFF;
                if (m > 0) {
                    fallbackSolidMat = m;
                    break;
                }
            }
        }
        for (int oct = 0; oct < 8; oct++) {
            PageNodeEntry child = childOctants8[oct];
            if (child == null) {
                continue;
            }
            int ox = (oct & 1) << 3;
            int oz = ((oct >>> 1) & 1) << 3;
            int oy = ((oct >>> 2) & 1) << 3;
            int[] vq = child.packedVoxelQuads();
            int[] pal = child.localBiomePalette();
            int childFallbackMat = fallbackSolidMat;
            if (vq.length >= 2) {
                int firstMat = vq[1] & 0xFFFF;
                if (firstMat > 0) {
                    childFallbackMat = firstMat;
                }
            }
            int fullOp = child.nodeFullOpaque8() & 0xFF;
            if (fullOp != 0) {
                fillOpaqueSubOctants(parentGrid, bestDropEighths, fromOpaqueFill, ox, oy, oz, fullOp, childFallbackMat);
                if (vq.length < 2 && fullOp == 0xFF) {
                    continue;
                }
            }
            for (int q = 0; q + 1 < vq.length; q += 2) {
                int w0 = vq[q];
                int w1 = vq[q + 1];
                int quadSky4 = QuadData.unpackMacroSky4(w0);
                int quadBlk4 = QuadData.unpackMacroBlk4(w0);
                int quadEmit = quadBlk4;
                float quadSkyVis = quadSky4 / 15.0f;
                int cx0 = w0 & 0xF;
                int cy0 = (w0 >>> 4) & 0xF;
                int cz0 = (w0 >>> 8) & 0xF;
                int w = ((w0 >>> 12) & 0xF) + 1;
                int h = ((w0 >>> 16) & 0xF) + 1;
                int dir = (w0 >>> 20) & 0x7;
                if (dir >= 6) {
                    continue;
                }
                boolean biomeTint = (w0 & QuadData.FLAG_BIOME_TINT) != 0;
                int matId = w1 & 0xFFFF;
                boolean floraSplat = (w1 & QuadData.FLAG_FLORA_SPLAT) != 0 && dir == 2;
                int topDrop4 = (w1 >>> QuadData.TOP_DROP4_SHIFT) & QuadData.TOP_DROP4_MASK;
                int childDropBlocks = (topDrop4 * childCellDim) >>> 4;
                boolean childFluidInset = (w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0;
                int porosityAo = (w1 >>> QuadData.POROSITY_AO2_SHIFT) & QuadData.POROSITY_AO2_MASK;
                int biomeIdx = (w1 >>> 24) & 0xFF;
                int argb = (biomeIdx > 0 && biomeIdx < pal.length) ? pal[biomeIdx] : 0xFFFFFFFF;
                boolean isFluid = childFluidInset;

                int spanX = (dir == 0 || dir == 1) ? 1 : w;
                int spanY = (dir == 2 || dir == 3) ? 1 : h;
                int spanZ = (dir == 0 || dir == 1) ? w : ((dir == 2 || dir == 3) ? h : 1);
                int maxX = Math.min(childDimLimit, cx0 + spanX);
                int maxY = Math.min(childDimLimit, cy0 + spanY);
                int maxZ = Math.min(childDimLimit, cz0 + spanZ);
                for (int cy = cy0; cy < maxY; cy++) {
                    int py = oy + (downsample2x ? (cy >>> 1) : cy);
                    int parentDropBlocks = downsample2x
                            ? (((cy & 1) == 1) ? childDropBlocks : (childCellDim + childDropBlocks))
                            : childDropBlocks;
                    int scaledDrop = QuadData.packScaledTopDrop4(parentDropBlocks, 1 << clampedLod);
                    int dropEighths = (Math.clamp(parentDropBlocks, 0, 15) << 3)
                            + (childFluidInset ? 1 : 0);
                    for (int cz = cz0; cz < maxZ; cz++) {
                        int pz = oz + (downsample2x ? (cz >>> 1) : cz);
                        for (int cx = cx0; cx < maxX; cx++) {
                            int px = ox + (downsample2x ? (cx >>> 1) : cx);
                            mergeRolledQuadIntoCell(
                                    parentGrid, bestDropEighths, hasAuthoritativeTop, fromOpaqueFill,
                                    parentGrid.index(px, py, pz), dir, matId, argb, biomeTint, floraSplat,
                                    isFluid, scaledDrop, dropEighths, porosityAo, quadEmit, quadSkyVis);
                        }
                    }
                }
            }
        }
        MacroVoxelDownsampler.DownsampledSection meshed =
                MacroSectionMesher.emitMacroSectionSoa(
                        clampedLod, parentGrid, null, null, null, 0xFF79C05A, 0xFF59AE30, true, boundaryOracle);
        int[] trimmedPalette = Arrays.copyOf(meshed.biomePalette(), meshed.biomePaletteCount());
        return new RolledUpStream0(meshed.packedVoxelQuads(), trimmedPalette, meshed.visibilityMask());
    }

    private static void fillOpaqueSubOctants(
            MacroCellAggregator.MacroCellGridSoa parentGrid,
            int[] bestDropEighths,
            boolean[] fromOpaqueFill,
            int ox, int oy, int oz, int fullOpMask, int fallbackSolidMat) {
        int baseFlags = MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_TERRAIN_SOLID;
        for (int b = 0; b < 8; b++) {
            if ((fullOpMask & (1 << b)) == 0) {
                continue;
            }
            int sx0 = ox + ((b & 1) << 2);
            int sz0 = oz + (((b >>> 1) & 1) << 2);
            int sy0 = oy + (((b >>> 2) & 1) << 2);
            for (int ly = 0; ly < 4; ly++) {
                for (int lz = 0; lz < 4; lz++) {
                    for (int lx = 0; lx < 4; lx++) {
                        int idx = parentGrid.index(sx0 + lx, sy0 + ly, sz0 + lz);
                        if (parentGrid.flags[idx] == 0) {
                            parentGrid.setCell(idx, baseFlags,
                                    fallbackSolidMat, fallbackSolidMat, 0, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF,
                                    3, 0, 0, 0, 1.0f, 0.0f, 1.0f, 1.0f);
                            bestDropEighths[idx] = 0;
                            fromOpaqueFill[idx] = true;
                        }
                    }
                }
            }
        }
    }

    private static void mergeRolledQuadIntoCell(
            MacroCellAggregator.MacroCellGridSoa parentGrid,
            int[] bestDropEighths,
            boolean[] hasAuthoritativeTop,
            boolean[] fromOpaqueFill,
            int idx, int dir, int matId, int argb, boolean biomeTint, boolean floraSplat,
            boolean isFluid, int scaledDrop, int dropEighths, int porosityAo, int childEmit, float childSkyVis) {
        int surfaceRoleFlags = isFluid
                ? (MacroCellAggregator.FLAG_FLUID | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                        | MacroCellAggregator.FLAG_FLUID_INSET)
                : MacroCellAggregator.FLAG_TERRAIN_SOLID;
        int prevFlags = parentGrid.flags[idx];
        if (prevFlags == 0 || fromOpaqueFill[idx]) {
            int flags = MacroCellAggregator.FLAG_SOLID | surfaceRoleFlags
                    | (floraSplat ? MacroCellAggregator.FLAG_FLORA_SPLATTED : 0);
            int tintMask6 = biomeTint ? (isFluid ? 0x3F : (dir == 2 ? (1 << 2) : (1 << dir))) : 0;
            parentGrid.setCell(idx, flags, matId, matId, tintMask6, argb, argb, argb,
                    porosityAo, childEmit, scaledDrop, 0, 1.0f, childSkyVis, 1.0f, 1.0f);
            bestDropEighths[idx] = dropEighths;
            hasAuthoritativeTop[idx] = (dir == 2);
            fromOpaqueFill[idx] = false;
            return;
        }
        boolean prevIsFluid = (prevFlags & MacroCellAggregator.FLAG_FLUID) != 0;
        if (dir == 2) {
            boolean replaceTop = !hasAuthoritativeTop[idx]
                    || dropEighths < bestDropEighths[idx]
                    || (dropEighths == bestDropEighths[idx] && prevIsFluid && !isFluid);
            if (replaceTop) {
                int cleared = prevFlags & ~(MacroCellAggregator.FLAG_FLUID
                        | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                        | MacroCellAggregator.FLAG_FLUID_INSET
                        | MacroCellAggregator.FLAG_TERRAIN_SOLID
                        | MacroCellAggregator.FLAG_FLORA_SPLATTED);
                int nextFlags = cleared | surfaceRoleFlags
                        | (floraSplat ? MacroCellAggregator.FLAG_FLORA_SPLATTED : 0);
                parentGrid.setFaceTinted(idx, 2, biomeTint);
                if (isFluid && biomeTint) {
                    for (int sd = 0; sd < 6; sd++) {
                        if (sd != 2 && sd != 3) {
                            parentGrid.setFaceMat(idx, sd, matId);
                            parentGrid.setFaceTinted(idx, sd, true);
                        }
                    }
                    parentGrid.sideArgb[idx] = argb;
                }
                parentGrid.flags[idx] = (short) nextFlags;
                parentGrid.setFaceMat(idx, 2, matId);
                parentGrid.topArgb[idx] = argb;
                parentGrid.topDrop4[idx] = (byte) (scaledDrop & 0xF);
                bestDropEighths[idx] = dropEighths;
                hasAuthoritativeTop[idx] = true;
            }
        } else {
            if (!isFluid || prevIsFluid) {
                parentGrid.setFaceMat(idx, dir, matId);
                parentGrid.setFaceTinted(idx, dir, biomeTint);
                if (dir != 3) {
                    parentGrid.sideArgb[idx] = argb;
                }
            }
            if (!hasAuthoritativeTop[idx] && dropEighths < bestDropEighths[idx]) {
                int cleared = (parentGrid.flags[idx] & 0xFFFF) & ~(MacroCellAggregator.FLAG_FLUID
                        | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                        | MacroCellAggregator.FLAG_FLUID_INSET
                        | MacroCellAggregator.FLAG_TERRAIN_SOLID);
                parentGrid.flags[idx] = (short) (cleared | surfaceRoleFlags);
                parentGrid.topDrop4[idx] = (byte) (scaledDrop & 0xF);
                bestDropEighths[idx] = dropEighths;
            }
        }
        parentGrid.emittedLight[idx] = (byte) Math.max(parentGrid.emittedLight[idx] & 0xFF, childEmit);
        parentGrid.porosityAo[idx] = (byte) Math.max(parentGrid.porosityAo[idx] & 0xFF, porosityAo);
        parentGrid.skyVis[idx] = Math.max(parentGrid.skyVis[idx], childSkyVis);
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
