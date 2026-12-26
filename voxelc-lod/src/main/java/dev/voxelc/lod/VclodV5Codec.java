package dev.voxelc.lod;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SuperNodeCollapse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;

/**
 * Pure-Java binary {@code .vclod} v5 {@code 256 m} batched pyramid page codec (Track {@code U3}
 * {@code FR-2b} &amp; {@code FR-4}, zero disk I/O in {@code voxelc-core}):
 *
 * <ul>
 *   <li>28-byte header: {@code u32 magic("VCLD") | u16 formatVersion(5) | u16 geometryEpoch | i64
 *       opticalPolicyHash | u32 entryCount | u32 rawLen | u32 crc32}.
 *   <li>Hard-drops on {@code geometryEpoch} mismatch; soft-serves {@code STALE} on {@code
 *       opticalPolicyHash} mismatch so distant terrain stays visible while rebaking.
 *   <li>Shared page {@code MaterialKey} palette + shared quantized {@code BiomePalette} ({@code <=
 *       256} entries) eliminating per-{@code 16 m} header bloat.
 *   <li>Compact per-node payload carrying {@code 1 B} {@code nodeFullOpaque8}, Y-envelope {@code
 *       (minY, maxY)} for zero-readback Spyglass zoom, Stream-0 {@code QuadData}, and canonical
 *       {@code 16 B} {@link MacroCard16} proxies ({@code 0} atlas UVs on disk).
 *   <li>Zero-Java-heap off-heap {@link ByteBuffer} decode &amp; {@code 16 B -> 80 B} expansion into
 *       reusable cached scratch ready for a single contiguous {@code memcpy} to {@code
 *       RingStagingBelt}.
 * </ul>
 */
public final class VclodV5Codec {

    /** 4-byte ASCII magic header {@code "VCLD"}. */
    public static final int MAGIC = VclodCodec.MAGIC;

    /** Binary v5 schema version. */
    public static final int FORMAT_VERSION = 5;

    /** Current topology / binary geometry epoch (bump only on breaking geometry layout changes). */
    public static final int CURRENT_GEOMETRY_EPOCH = 13;

    /**
     * Linear quantization step for 2 B {@code (delta_xz, delta_y)} geometric error ({@code 0.125
     * m}).
     */
    public static final float DELTA_QUANT_STEP_METERS = 0.125f;

    /**
     * Maximum representable quantized geometric error in meters ({@code 255 * 0.125 = 31.875 m}).
     */
    public static final float MAX_DELTA_METERS = 255 * DELTA_QUANT_STEP_METERS;

    /** Fixed 28-byte v5 page header size. */
    public static final int HEADER_BYTES = 28;

    /**
     * Batched pyramid page footprint in chunks ({@code 16 × 16} chunks = {@code 256 m × 256 m}).
     */
    public static final int PAGE_SIZE_CHUNKS = 16;

    /**
     * Disk budget ceiling for {@code LOD 1} ({@code 2 m} voxel): strictly {@code <= 256} chunks.
     */
    public static final int MAX_LOD1_DISK_RADIUS_CHUNKS = 256;

    /** Disk budget ceiling for {@code LOD 2..4} ({@code 4..16 m} voxel): {@code <= 512} chunks. */
    public static final int MAX_PYRAMID_DISK_RADIUS_CHUNKS = 512;

    /**
     * Bit 7 of per-node disk {@code lod} byte tagging adaptive {@code fine1m} ({@code 16^3}, {@code
     * 1 m}) sections.
     */
    public static final int FLAG_LOD_BYTE_FINE_1M = 0x80;

    /**
     * Sparse per-page ceiling for sky-unobstructed dynamic Stream-2 beacons ({@code Track U3.1
     * GOAL-5}).
     */
    public static final int MAX_PAGE_BEACONS = 8;

    /**
     * Pack/decode ceiling of {@code dSurv <= 650 m} {@code P3} flora cards per {@code LOD 2}
     * super-node.
     */
    public static final int LOD2_P3_MAX_CARDS_PER_NODE = 48;

    /**
     * Static GeneralQuad utilization threshold ({@code >= 64%}) skipping optional {@code LOD 2 P3}
     * cards.
     */
    public static final int LOD2_P3_STATIC_GENERAL_SKIP_PCT = 64;

    /**
     * Hard {@code 2.2 MiB} budget cap on {@code LOD 2 P3} GeneralQuad admission ({@code Track U3.1
     * GOAL-6}).
     */
    public static final long LOD2_P3_MAX_RAM_BYTES = 2_306_867L;

    private static final int BEACON_TRAILER_MAGIC = 0x42434E31; // "BCN1"
    private static final int NODE_HEADER_BYTES = 24;
    private static final int NODE_FLAG_MACRO_CARDS = 1 << 0;
    private static final int NODE_FLAG_VOLUMETRIC_SIDECAR = 1 << 1;
    private static final int NODE_FLAG_FINE_1M = 1 << 2;
    private static final int NODE_FLAG_HAS_DELTA_FIELDS = 1 << 3;
    private static final int MAX_RAW_PAGE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_PAGE_PALETTE_ENTRIES = 4096;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private VclodV5Codec() {}

    /** Validation outcome for a 28-byte {@code .vclod} v5 page header. */
    public enum HeaderStatus {
        VALID,
        STALE_OPTICAL_POLICY,
        HARD_DROP_GEOMETRY_EPOCH,
        INVALID_HEADER
    }

    /**
     * Reusable mutable header view avoiding per-page {@link PageHeader} allocations on hot IO
     * decode.
     */
    public static final class MutablePageHeader {
        private HeaderStatus status = HeaderStatus.INVALID_HEADER;
        private int formatVersion;
        private int geometryEpoch;
        private long opticalPolicyHash;
        private int entryCount;
        private int rawLen;
        private int crc32;

        public HeaderStatus status() {
            return status;
        }

        public int formatVersion() {
            return formatVersion;
        }

        public int geometryEpoch() {
            return geometryEpoch;
        }

        public long opticalPolicyHash() {
            return opticalPolicyHash;
        }

        public int entryCount() {
            return entryCount;
        }

        public int rawLen() {
            return rawLen;
        }

        public int crc32() {
            return crc32;
        }

        public boolean isUsable() {
            return status == HeaderStatus.VALID || status == HeaderStatus.STALE_OPTICAL_POLICY;
        }

        public boolean isStale() {
            return status == HeaderStatus.STALE_OPTICAL_POLICY;
        }

        void set(
                HeaderStatus status,
                int formatVersion,
                int geometryEpoch,
                long opticalPolicyHash,
                int entryCount,
                int rawLen,
                int crc32) {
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
    public record RolledUpStream0(
            int[] packedVoxelQuads, int[] biomePalette, short visibilityMask) {}

    /** Parsed 28-byte {@code .vclod} v5 page header plus validation status. */
    public record PageHeader(
            HeaderStatus status,
            int formatVersion,
            int geometryEpoch,
            long opticalPolicyHash,
            int entryCount,
            int rawLen,
            int crc32) {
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
            byte[] volumetricSidecar,
            boolean fine1m,
            int deltaXzU8,
            int deltaYU8,
            boolean hasDeltaFields) {
        public PageNodeEntry {
            packedVoxelQuads = packedVoxelQuads != null ? packedVoxelQuads : new int[0];
            macroCards16 = macroCards16 != null ? macroCards16 : new int[0];
            localBiomePalette = localBiomePalette != null ? localBiomePalette : new int[0];
            volumetricSidecar = volumetricSidecar != null ? volumetricSidecar : EMPTY_BYTES;
            deltaXzU8 = deltaXzU8 & 0xFF;
            deltaYU8 = deltaYU8 & 0xFF;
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
                int[] localBiomePalette,
                byte[] volumetricSidecar,
                boolean fine1m,
                int deltaXzU8,
                int deltaYU8) {
            this(
                    nodeKey,
                    lodLevel,
                    nodeFullOpaque8,
                    uniformLight,
                    visibilityMask,
                    minWorldY,
                    maxWorldY,
                    packedVoxelQuads,
                    macroCards16,
                    localBiomePalette,
                    volumetricSidecar,
                    fine1m,
                    deltaXzU8,
                    deltaYU8,
                    true);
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
                int[] localBiomePalette,
                byte[] volumetricSidecar,
                boolean fine1m) {
            this(
                    nodeKey,
                    lodLevel,
                    nodeFullOpaque8,
                    uniformLight,
                    visibilityMask,
                    minWorldY,
                    maxWorldY,
                    packedVoxelQuads,
                    macroCards16,
                    localBiomePalette,
                    volumetricSidecar,
                    fine1m,
                    0,
                    0,
                    false);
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
                int[] localBiomePalette,
                byte[] volumetricSidecar) {
            this(
                    nodeKey,
                    lodLevel,
                    nodeFullOpaque8,
                    uniformLight,
                    visibilityMask,
                    minWorldY,
                    maxWorldY,
                    packedVoxelQuads,
                    macroCards16,
                    localBiomePalette,
                    volumetricSidecar,
                    false,
                    0,
                    0,
                    false);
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
            this(
                    nodeKey,
                    lodLevel,
                    nodeFullOpaque8,
                    uniformLight,
                    visibilityMask,
                    minWorldY,
                    maxWorldY,
                    packedVoxelQuads,
                    macroCards16,
                    localBiomePalette,
                    EMPTY_BYTES,
                    false,
                    0,
                    0,
                    false);
        }

        public int voxelQuadCount() {
            return packedVoxelQuads.length >>> 1;
        }

        public int macroCardCount() {
            return macroCards16.length / MacroCard16.INT_STRIDE;
        }
    }

    /**
     * Sparse sky-unobstructed beacon persisted per {@code 256 m} page (capped {@code <= 8/page}).
     */
    public record PageBeacon(int worldX, int worldY, int worldZ, int rgb) {}

    /** Decoded {@code 256 m} v5 page (heap view for unit tests, baker, and rollup). */
    public record DecodedPage(
            int[] sharedBiomePalette,
            int sharedBiomePaletteCount,
            List<PageNodeEntry> nodes,
            List<PageBeacon> beacons) {
        public DecodedPage {
            beacons = beacons != null ? List.copyOf(beacons) : List.of();
        }

        public DecodedPage(
                int[] sharedBiomePalette, int sharedBiomePaletteCount, List<PageNodeEntry> nodes) {
            this(sharedBiomePalette, sharedBiomePaletteCount, nodes, List.of());
        }
    }

    /**
     * Reusable off-heap decode destination for {@code 0 B} Java-heap Band-2 streaming: IO thread
     * decodes LZ4 + remaps {@code MaterialKey -> runtimeId} + expands {@code 16 B MacroCard16 -> 80
     * B GeneralQuad} directly into these off-heap buffers before a single contiguous {@code memcpy}
     * to {@code RingStagingBelt}.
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

        // Parallel metadata arrays for decoded entries in this page (reused across pages, 0
        // per-tile alloc).
        private long[] entryNodeKeys = new long[256];
        private byte[] entryLods = new byte[256];
        private byte[] entryFullOpaque8 = new byte[256];
        private byte[] entryUniformLight = new byte[256];
        private short[] entryVisMasks = new short[256];
        private short[] entryMinY = new short[256];
        private short[] entryMaxY = new short[256];
        private int[] entryVoxelByteOffsets = new int[256];
        private int[] entryVoxelQuadCounts = new int[256];
        private int[] entryGeneralQuadCounts = new int[256];
        private int[] entryMacroCardByteOffsets = new int[256];
        private int[] entrySidecarByteOffsets = new int[256];
        private int[] entrySidecarByteLengths = new int[256];
        private byte[] entryDeltaXzU8 = new byte[256];
        private byte[] entryDeltaYU8 = new byte[256];
        private boolean[] entryHasDelta = new boolean[256];
        private int decodedEntryCount;
        private int biomePaletteCount;
        private final int[] beaconWorldX = new int[MAX_PAGE_BEACONS];
        private final int[] beaconWorldY = new int[MAX_PAGE_BEACONS];
        private final int[] beaconWorldZ = new int[MAX_PAGE_BEACONS];
        private final int[] beaconRgb = new int[MAX_PAGE_BEACONS];
        private int decodedBeaconCount;
        private boolean allowLod2P3 = true;
        private float lod2P3MaxDSurvMeters = MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS;
        private long lod2P3BytesRemaining = LOD2_P3_MAX_RAM_BYTES;

        public OffHeapPageDecodeScratch(int initialVoxelBytes, int initialGeneralBytes) {
            this.voxelQuadDst =
                    ByteBuffer.allocateDirect(Math.max(4096, initialVoxelBytes))
                            .order(ByteOrder.LITTLE_ENDIAN);
            this.generalQuadDst =
                    ByteBuffer.allocateDirect(Math.max(4096, initialGeneralBytes))
                            .order(ByteOrder.LITTLE_ENDIAN);
            this.macroCardDst =
                    ByteBuffer.allocateDirect(Math.max(4096, initialGeneralBytes / 4))
                            .order(ByteOrder.LITTLE_ENDIAN);
            this.biomePaletteDst =
                    ByteBuffer.allocateDirect(BiomePaletteInterner.MAX_ENTRIES * Integer.BYTES)
                            .order(ByteOrder.LITTLE_ENDIAN);
            this.sidecarDst = ByteBuffer.allocateDirect(4096).order(ByteOrder.LITTLE_ENDIAN);
        }

        public int decodedEntryCount() {
            return decodedEntryCount;
        }

        public int biomePaletteCount() {
            return biomePaletteCount;
        }

        public ByteBuffer voxelQuadBuffer() {
            return voxelQuadDst;
        }

        public ByteBuffer generalQuadBuffer() {
            return generalQuadDst;
        }

        public ByteBuffer macroCardBuffer() {
            return macroCardDst;
        }

        public ByteBuffer biomePaletteBuffer() {
            return biomePaletteDst;
        }

        public ByteBuffer volumetricSidecarBuffer() {
            return sidecarDst;
        }

        public long entryNodeKey(int i) {
            return entryNodeKeys[i];
        }

        public int entryLod(int i) {
            return entryLods[i] & 0x7F;
        }

        public boolean entryFine1m(int i) {
            return (entryLods[i] & FLAG_LOD_BYTE_FINE_1M) != 0;
        }

        public int entryFullOpaque8(int i) {
            return entryFullOpaque8[i] & 0xFF;
        }

        public byte entryUniformLight(int i) {
            return entryUniformLight[i];
        }

        public short entryVisibilityMask(int i) {
            return entryVisMasks[i];
        }

        public int entryMinY(int i) {
            return entryMinY[i];
        }

        public int entryMaxY(int i) {
            return entryMaxY[i];
        }

        public int entryVoxelByteOffset(int i) {
            return entryVoxelByteOffsets[i];
        }

        public int entryVoxelQuadCount(int i) {
            return entryVoxelQuadCounts[i];
        }

        public int entryGeneralQuadCount(int i) {
            return entryGeneralQuadCounts[i];
        }

        public int entryMacroCardByteOffset(int i) {
            return entryMacroCardByteOffsets[i];
        }

        public int entrySidecarByteOffset(int i) {
            return entrySidecarByteOffsets[i];
        }

        public int entrySidecarByteLength(int i) {
            return entrySidecarByteLengths[i];
        }

        public int entryDeltaXzU8(int i) {
            return entryDeltaXzU8[i] & 0xFF;
        }

        public int entryDeltaYU8(int i) {
            return entryDeltaYU8[i] & 0xFF;
        }

        public boolean entryHasDeltaFields(int i) {
            return entryHasDelta[i];
        }

        public int decodedBeaconCount() {
            return decodedBeaconCount;
        }

        /** Returns immutable snapshot of decoded sparse beacons ({@code 0} alloc when empty). */
        public List<PageBeacon> copyDecodedBeacons() {
            if (decodedBeaconCount <= 0) {
                return List.of();
            }
            ArrayList<PageBeacon> out = new ArrayList<>(decodedBeaconCount);
            for (int i = 0; i < decodedBeaconCount; i++) {
                out.add(
                        new PageBeacon(
                                beaconWorldX[i], beaconWorldY[i], beaconWorldZ[i], beaconRgb[i]));
            }
            return List.copyOf(out);
        }

        /**
         * Configures pack/decode-time {@code LOD 2 P3} admission ceiling and survival distance cap.
         */
        public void setLod2P3AdmissionBudget(boolean allowLod2P3, float maxDSurvMeters) {
            setLod2P3AdmissionBudget(allowLod2P3, maxDSurvMeters, LOD2_P3_MAX_RAM_BYTES);
        }

        /**
         * Configures {@code LOD 2 P3} budget with explicit remaining bytes ({@code <= 2.2 MiB}).
         */
        public void setLod2P3AdmissionBudget(
                boolean allowLod2P3, float maxDSurvMeters, long remainingBytes) {
            this.allowLod2P3 = allowLod2P3;
            this.lod2P3MaxDSurvMeters =
                    maxDSurvMeters > 0.0f
                            ? maxDSurvMeters
                            : MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS;
            this.lod2P3BytesRemaining = Math.max(0L, remainingBytes);
        }

        public CRC32 reusableCrc32() {
            return reusableCrc32;
        }

        public MutablePageHeader reusableHeader() {
            return reusableHeader;
        }

        int resolveMaterialZeroAlloc(
                ByteBuffer rawBuf,
                int strStart,
                int strLen,
                byte role,
                VclodCodec.MaterialIdResolver resolver) {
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
                    int rawId =
                            resolver.resolveMaterialId(
                                    new VclodCodec.MaterialKey(
                                            new String(
                                                    utf8Scratch, 0, strLen, StandardCharsets.UTF_8),
                                            role));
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
            int rawId =
                    resolver.resolveMaterialId(
                            new VclodCodec.MaterialKey(
                                    new String(utf8Scratch, 0, strLen, StandardCharsets.UTF_8),
                                    role));
            return (rawId > 0 && rawId <= 0xFFFF) ? rawId : 0;
        }

        void reset(int entryCount) {
            this.decodedEntryCount = 0;
            this.biomePaletteCount = 0;
            this.decodedBeaconCount = 0;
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
                entryGeneralQuadCounts = new int[next];
                entryMacroCardByteOffsets = new int[next];
                entrySidecarByteOffsets = new int[next];
                entrySidecarByteLengths = new int[next];
                entryDeltaXzU8 = new byte[next];
                entryDeltaYU8 = new byte[next];
                entryHasDelta = new boolean[next];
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
                ByteBuffer next =
                        ByteBuffer.allocateDirect(
                                        Math.max(neededBytes, voxelQuadDst.capacity() * 2))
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
                ByteBuffer next =
                        ByteBuffer.allocateDirect(
                                        Math.max(neededBytes, generalQuadDst.capacity() * 2))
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
                ByteBuffer next =
                        ByteBuffer.allocateDirect(
                                        Math.max(neededBytes, macroCardDst.capacity() * 2))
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
                ByteBuffer next =
                        ByteBuffer.allocateDirect(Math.max(neededBytes, sidecarDst.capacity() * 2))
                                .order(ByteOrder.LITTLE_ENDIAN);
                sidecarDst.flip();
                next.put(sidecarDst);
                next.position(pos);
                sidecarDst = next;
            }
        }
    }

    /**
     * Quantizes geometric error {@code meters >= 0} into unsigned 8-bit {@code 0.125 m} steps
     * ({@code 0..255}).
     */
    public static int encodeDeltaMeters(float meters) {
        if (!Float.isFinite(meters) || meters <= 0.0f) {
            return 0;
        }
        return Math.clamp(Math.round(meters / DELTA_QUANT_STEP_METERS), 1, 255);
    }

    /** Decodes an unsigned 8-bit {@code (delta_xz, delta_y)} field into geometric error meters. */
    public static float decodeDeltaMeters(int u8) {
        return (u8 & 0xFF) * DELTA_QUANT_STEP_METERS;
    }

    /**
     * Enforces the {@code FR-4} disk budget policy: {@code LOD 1} ({@code 2 m}) {@code <= 256c},
     * {@code LOD 2..4} {@code <= 512c}.
     */
    public static boolean isLodAllowedAtRadiusChunks(int lodLevel, int chebyshevChunks) {
        int r = Math.abs(chebyshevChunks);
        if (lodLevel <= 1) {
            return r <= MAX_LOD1_DISK_RADIUS_CHUNKS;
        }
        return lodLevel <= 4 && r <= MAX_PYRAMID_DISK_RADIUS_CHUNKS;
    }

    /**
     * Computes page coordinate {@code (pageX, pageZ)} for a world chunk coordinate ({@code 256 m =
     * 16 chunks}).
     */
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
     * Rolls up a list of child {@link PageNodeEntry} nodes by {@code 2×2×2} into {@code parentLod ∈
     * [2..4]} combining {@code nodeFullOpaque8} ({@link SuperNodeCollapse#fold2x2x2OpaqueMask}),
     * Stream-0 {@link #rollupStream0Quads2x2x2}, and {@code MacroCard16} {@link
     * #rollupMacroCards2x2x2}.
     *
     * <p>When {@code parentLod == 2} and inputs include {@code nodeShift = 0} ({@code 16 m}) {@code
     * LOD 1} sections, those sections are first merged losslessly {@code 2×2×2} into {@code
     * nodeShift = 1} ({@code 32 m}, {@code 16×16×16} of {@code 2 m} cells) so all 8 octants per
     * {@code 32 m} tile are preserved with zero overwrites or spatial gaps before folding into
     * {@code nodeShift = 2} ({@code 64 m}).
     */
    public static List<PageNodeEntry> rollupLodLevel(
            List<PageNodeEntry> childNodes, int parentLod) {
        return rollupLodLevel(childNodes, parentLod, null);
    }

    /**
     * Rolls up a {@code 256 m} page from child nodes to {@code parentLod} ({@code 2..4}) via
     * volumetric {@link PorterDuffPyramidRollup} backed by Epoch-4 {@link VolumetricSidecar} data
     * and 6-cardinal {@code faceMat6}, cooperatively aborting between parent groups if {@code
     * abortCheck} turns {@code true}.
     */
    public static List<PageNodeEntry> rollupLodLevel(
            List<PageNodeEntry> childNodes, int parentLod, BooleanSupplier abortCheck) {
        if (childNodes == null
                || childNodes.isEmpty()
                || (abortCheck != null && abortCheck.getAsBoolean())) {
            return List.of();
        }
        int targetLod = Math.clamp(parentLod, 2, 4);
        int targetShift = targetLod;
        Map<Long, PageNodeEntry[]> shiftGroups = new LinkedHashMap<>();
        Map<Long, PageNodeEntry[]> shift0Groups = null;
        for (PageNodeEntry c : childNodes) {
            if ((c.lodLevel() & 0x7F) == 1 && CanonicalColumnSectionCarrier.isTombstone(c)) {
                continue;
            }
            long canonicalCk = PackedNodeKey.stripTier(c.nodeKey());
            int cShift = PackedNodeKey.nodeShift(canonicalCk);
            int cx = PackedNodeKey.originSectionX(canonicalCk);
            int cy = PackedNodeKey.originSectionY(canonicalCk);
            int cz = PackedNodeKey.originSectionZ(canonicalCk);
            long parentKey = PackedNodeKey.fromSection(targetShift, cx, cy, cz);
            int px0 = PackedNodeKey.originSectionX(parentKey);
            int py0 = PackedNodeKey.originSectionY(parentKey);
            int pz0 = PackedNodeKey.originSectionZ(parentKey);
            if (targetShift == 2 && cShift == 0) {
                if (shift0Groups == null) {
                    shift0Groups = new LinkedHashMap<>();
                }
                int lx = (cx - px0) & 3;
                int ly = (cy - py0) & 3;
                int lz = (cz - pz0) & 3;
                shift0Groups
                                .computeIfAbsent(parentKey, _ -> new PageNodeEntry[64])[
                                (ly << 4) | (lz << 2) | lx] =
                        c;
                shiftGroups.putIfAbsent(parentKey, new PageNodeEntry[8]);
            } else {
                int childStep = 1 << Math.max(0, targetShift - 1);
                int ox = ((cx - px0) / childStep) & 1;
                int oy = ((cy - py0) / childStep) & 1;
                int oz = ((cz - pz0) / childStep) & 1;
                shiftGroups
                                .computeIfAbsent(parentKey, _ -> new PageNodeEntry[8])[
                                (oy << 2) | (oz << 1) | ox] =
                        c;
            }
        }

        Map<Long, Byte> parentOpaqueByKey = new LinkedHashMap<>(shiftGroups.size());
        byte[] tmpChildOp = new byte[8];
        byte[] tmpSubOp = new byte[8];
        for (Map.Entry<Long, PageNodeEntry[]> g : shiftGroups.entrySet()) {
            long gk = g.getKey();
            PageNodeEntry[] kids = g.getValue();
            PageNodeEntry[] sub0 = shift0Groups != null ? shift0Groups.get(gk) : null;
            Arrays.fill(tmpChildOp, (byte) 0);
            for (int oct = 0; oct < 8; oct++) {
                if (kids[oct] != null) {
                    tmpChildOp[oct] = kids[oct].nodeFullOpaque8();
                } else if (sub0 != null) {
                    int bx = (oct & 1) << 1;
                    int bz = ((oct >>> 1) & 1) << 1;
                    int by = ((oct >>> 2) & 1) << 1;
                    Arrays.fill(tmpSubOp, (byte) 0);
                    for (int so = 0; so < 8; so++) {
                        int sx = bx | (so & 1);
                        int sz = bz | ((so >>> 1) & 1);
                        int sy = by | ((so >>> 2) & 1);
                        PageNodeEntry sNode = sub0[(sy << 4) | (sz << 2) | sx];
                        if (sNode != null) {
                            tmpSubOp[so] = sNode.nodeFullOpaque8();
                        }
                    }
                    tmpChildOp[oct] = SuperNodeCollapse.fold2x2x2OpaqueMask(tmpSubOp);
                }
            }
            parentOpaqueByKey.put(gk, SuperNodeCollapse.fold2x2x2OpaqueMask(tmpChildOp));
        }

        int parentStep = 1 << targetShift;
        int childExtentMeters = 16 << Math.max(0, targetShift - 1);
        VclodOctantHydrator.RollupScratch rollupScratch = VclodOctantHydrator.rollupScratch();
        int pageFluidMat = VclodOctantHydrator.findFirstPageFluidMat(childNodes, rollupScratch);
        Set<Long> knownColumns = new HashSet<>(shiftGroups.size() * 2);
        Map<Long, long[]> edgeMasksByKey = new LinkedHashMap<>(shiftGroups.size() * 2);
        for (Map.Entry<Long, PageNodeEntry[]> g : shiftGroups.entrySet()) {
            long gk = g.getKey();
            knownColumns.add(
                    (((long) PackedNodeKey.nx(gk)) << 32) | (PackedNodeKey.nz(gk) & 0xFFFFFFFFL));
            edgeMasksByKey.put(
                    gk,
                    VclodOctantHydrator.buildParentBoundaryMask16(
                            g.getValue(),
                            shift0Groups != null ? shift0Groups.get(gk) : null,
                            rollupScratch));
        }

        byte[] neighborOpaque6 = new byte[6];
        int[][] tmpCards8 = new int[8][];
        int[][] subCards8 = new int[8][];
        List<PageNodeEntry> out = new ArrayList<>(shiftGroups.size());
        for (Map.Entry<Long, PageNodeEntry[]> g : shiftGroups.entrySet()) {
            if (abortCheck != null && abortCheck.getAsBoolean()) {
                return List.of();
            }
            long parentKey = g.getKey();
            PageNodeEntry[] kids = g.getValue();
            PageNodeEntry[] sub0 = shift0Groups != null ? shift0Groups.get(parentKey) : null;
            int minY = Short.MAX_VALUE;
            int maxY = Short.MIN_VALUE;
            int maxSky = 0;
            int maxBlk = 0;
            short visMask = 0;
            int maxChildDeltaXzU8 = 0;
            int maxChildDeltaYU8 = 0;
            boolean anyInput = false;
            Arrays.fill(tmpCards8, null);
            for (int oct = 0; oct < 8; oct++) {
                PageNodeEntry k = kids[oct];
                if (k != null) {
                    anyInput = true;
                    tmpCards8[oct] = k.macroCards16();
                    minY = Math.min(minY, k.minWorldY());
                    maxY = Math.max(maxY, k.maxWorldY());
                    maxSky = Math.max(maxSky, (k.uniformLight() >>> 4) & 0xF);
                    maxBlk = Math.max(maxBlk, k.uniformLight() & 0xF);
                    visMask |= k.visibilityMask();
                    if (k.hasDeltaFields()) {
                        maxChildDeltaXzU8 = Math.max(maxChildDeltaXzU8, k.deltaXzU8());
                        maxChildDeltaYU8 = Math.max(maxChildDeltaYU8, k.deltaYU8());
                    }
                } else if (sub0 != null && targetLod <= 2) {
                    int bx = (oct & 1) << 1;
                    int bz = ((oct >>> 1) & 1) << 1;
                    int by = ((oct >>> 2) & 1) << 1;
                    Arrays.fill(subCards8, null);
                    boolean anySubCard = false;
                    for (int so = 0; so < 8; so++) {
                        int sx = bx | (so & 1);
                        int sz = bz | ((so >>> 1) & 1);
                        int sy = by | ((so >>> 2) & 1);
                        PageNodeEntry sNode = sub0[(sy << 4) | (sz << 2) | sx];
                        if (sNode != null) {
                            anyInput = true;
                            minY = Math.min(minY, sNode.minWorldY());
                            maxY = Math.max(maxY, sNode.maxWorldY());
                            maxSky = Math.max(maxSky, (sNode.uniformLight() >>> 4) & 0xF);
                            maxBlk = Math.max(maxBlk, sNode.uniformLight() & 0xF);
                            visMask |= sNode.visibilityMask();
                            if (sNode.hasDeltaFields()) {
                                maxChildDeltaXzU8 = Math.max(maxChildDeltaXzU8, sNode.deltaXzU8());
                                maxChildDeltaYU8 = Math.max(maxChildDeltaYU8, sNode.deltaYU8());
                            }
                            if (sNode.macroCards16().length > 0) {
                                subCards8[so] = sNode.macroCards16();
                                anySubCard = true;
                            }
                        }
                    }
                    if (anySubCard) {
                        tmpCards8[oct] = rollupMacroCards2x2x2(subCards8, 16, 1);
                    }
                }
            }
            if (!anyInput) {
                continue;
            }
            int parentFullOp8 = parentOpaqueByKey.getOrDefault(parentKey, (byte) 0) & 0xFF;
            int[] parentCards = rollupMacroCards2x2x2(tmpCards8, childExtentMeters, targetLod);
            int[] rolledQuads;
            int[] rolledPalette;
            short rolledVisMask;
            byte[] rolledRamSidecar = EMPTY_BYTES;
            int bakedDeltaXzU8 = maxChildDeltaXzU8;
            int bakedDeltaYU8 = maxChildDeltaYU8;
            boolean buriedSolid = false;
            if (parentFullOp8 == 0xFF) {
                int px = PackedNodeKey.originSectionX(parentKey);
                int py = PackedNodeKey.originSectionY(parentKey);
                int pz = PackedNodeKey.originSectionZ(parentKey);
                neighborOpaque6[0] =
                        parentOpaqueByKey.getOrDefault(
                                PackedNodeKey.fromSection(targetShift, px + parentStep, py, pz),
                                (byte) 0);
                neighborOpaque6[1] =
                        parentOpaqueByKey.getOrDefault(
                                PackedNodeKey.fromSection(targetShift, px - parentStep, py, pz),
                                (byte) 0);
                neighborOpaque6[2] =
                        parentOpaqueByKey.getOrDefault(
                                PackedNodeKey.fromSection(targetShift, px, py + parentStep, pz),
                                (byte) 0);
                neighborOpaque6[3] =
                        parentOpaqueByKey.getOrDefault(
                                PackedNodeKey.fromSection(targetShift, px, py - parentStep, pz),
                                (byte) 0);
                neighborOpaque6[4] =
                        parentOpaqueByKey.getOrDefault(
                                PackedNodeKey.fromSection(targetShift, px, py, pz + parentStep),
                                (byte) 0);
                neighborOpaque6[5] =
                        parentOpaqueByKey.getOrDefault(
                                PackedNodeKey.fromSection(targetShift, px, py, pz - parentStep),
                                (byte) 0);
                buriedSolid =
                        SuperNodeCollapse.computeExposedBoundaryFaceMask6(neighborOpaque6) == 0;
            }
            if (buriedSolid) {
                rolledQuads = new int[0];
                rolledPalette = new int[] {0xFFFFFFFF};
                rolledVisMask = 0;
                bakedDeltaXzU8 = 0;
                bakedDeltaYU8 = 0;
            } else {
                MacroSectionMesher.CrossNodeBoundaryOracle oracle =
                        VclodOctantHydrator.createSuperNodeBoundaryOracle(
                                parentKey,
                                targetShift,
                                knownColumns,
                                edgeMasksByKey,
                                parentOpaqueByKey);
                rollupScratch.deltaXzY2[0] = 0.0f;
                rollupScratch.deltaXzY2[1] = 0.0f;
                MacroVoxelDownsampler.DownsampledSection meshed =
                        VclodOctantHydrator.foldVolumetricOctantsViaPorterDuff(
                                kids, sub0, targetLod, pageFluidMat, parentCards, oracle);
                rolledQuads = meshed.packedVoxelQuads();
                rolledPalette = Arrays.copyOf(meshed.biomePalette(), meshed.biomePaletteCount());
                rolledVisMask = (short) (visMask | meshed.visibilityMask());
                bakedDeltaXzU8 =
                        Math.max(maxChildDeltaXzU8, encodeDeltaMeters(rollupScratch.deltaXzY2[0]));
                bakedDeltaYU8 =
                        Math.max(maxChildDeltaYU8, encodeDeltaMeters(rollupScratch.deltaXzY2[1]));
                if (targetLod < 4 && rolledQuads.length > 0) {
                    rolledRamSidecar =
                            VolumetricSidecar.extractFromParentGridSummary(
                                    rollupScratch.parentGrid);
                }
            }
            out.add(
                    new PageNodeEntry(
                            PackedNodeKey.stripTier(parentKey),
                            (byte) targetLod,
                            (byte) parentFullOp8,
                            (byte) ((maxSky << 4) | maxBlk),
                            rolledVisMask,
                            (short) minY,
                            (short) maxY,
                            rolledQuads,
                            parentCards,
                            rolledPalette,
                            rolledRamSidecar,
                            false,
                            bakedDeltaXzU8,
                            bakedDeltaYU8,
                            true));
        }
        return out;
    }

    /** Writes the 28-byte {@code .vclod} v5 header into {@code dst} (little-endian). */
    public static void writeHeader(
            ByteBuffer dst,
            int offset,
            int geometryEpoch,
            long opticalPolicyHash,
            int entryCount,
            int rawLen,
            int crc32) {
        dst.order(ByteOrder.LITTLE_ENDIAN);
        dst.putInt(offset, MAGIC);
        dst.putShort(offset + 4, (short) (FORMAT_VERSION & 0xFFFF));
        dst.putShort(offset + 6, (short) (geometryEpoch & 0xFFFF));
        dst.putLong(offset + 8, opticalPolicyHash);
        dst.putInt(offset + 16, entryCount);
        dst.putInt(offset + 20, rawLen);
        dst.putInt(offset + 24, crc32);
    }

    /**
     * Parses and validates a 28-byte {@code .vclod} v5 header into {@code out} with zero heap
     * allocations.
     */
    public static void parseAndValidateHeaderInto(
            ByteBuffer src,
            int offset,
            int expectedGeometryEpoch,
            long expectedOpticalPolicyHash,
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
            if (magic != MAGIC
                    || version != FORMAT_VERSION
                    || entryCount < 0
                    || rawLen < 8
                    || rawLen > MAX_RAW_PAGE_BYTES
                    || (long) entryCount * NODE_HEADER_BYTES > rawLen) {
                out.set(
                        HeaderStatus.INVALID_HEADER,
                        version,
                        geomEpoch,
                        optHash,
                        entryCount,
                        rawLen,
                        crc32);
                return;
            }
            if (geomEpoch != expectedGeometryEpoch) {
                out.set(
                        HeaderStatus.HARD_DROP_GEOMETRY_EPOCH,
                        version,
                        geomEpoch,
                        optHash,
                        entryCount,
                        rawLen,
                        crc32);
                return;
            }
            HeaderStatus status =
                    (expectedOpticalPolicyHash != 0L && optHash != expectedOpticalPolicyHash)
                            ? HeaderStatus.STALE_OPTICAL_POLICY
                            : HeaderStatus.VALID;
            out.set(status, version, geomEpoch, optHash, entryCount, rawLen, crc32);
        } finally {
            src.order(prev);
        }
    }

    /**
     * Parses and validates a 28-byte {@code .vclod} v5 header (hard-dropping {@code geometryEpoch},
     * soft-serving {@code STALE} on {@code opticalPolicyHash}).
     */
    public static PageHeader parseAndValidateHeader(
            ByteBuffer src, int offset, int expectedGeometryEpoch, long expectedOpticalPolicyHash) {
        MutablePageHeader tmp = new MutablePageHeader();
        parseAndValidateHeaderInto(
                src, offset, expectedGeometryEpoch, expectedOpticalPolicyHash, tmp);
        return new PageHeader(
                tmp.status(),
                tmp.formatVersion(),
                tmp.geometryEpoch(),
                tmp.opticalPolicyHash(),
                tmp.entryCount(),
                tmp.rawLen(),
                tmp.crc32());
    }

    /**
     * Computes standard CRC32 over {@code buf[offset .. offset + len)} with zero heap allocation
     * using {@code crc}.
     */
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
     * Encodes a batched {@code 256 m} page with shared {@code MaterialKey} palette and shared
     * quantized {@code BiomePalette} into {@code outBuf}, returning uncompressed {@code rawLen}.
     */
    public static int encodeRawPage(
            List<PageNodeEntry> nodes,
            VclodCodec.MaterialKeyLookup keyLookup,
            VclodCodec.ReusableByteBuffer outBuf) {
        return encodeRawPage(nodes, List.of(), keyLookup, outBuf);
    }

    /**
     * Encodes a batched {@code 256 m} page with shared {@code MaterialKey} palette, shared
     * quantized {@code BiomePalette}, and optional sparse {@code <= 8/page} {@link PageBeacon}
     * trailer ({@code 0 B} overhead when empty).
     */
    public static int encodeRawPage(
            List<PageNodeEntry> nodes,
            List<PageBeacon> beacons,
            VclodCodec.MaterialKeyLookup keyLookup,
            VclodCodec.ReusableByteBuffer outBuf) {
        Objects.requireNonNull(nodes, "nodes");
        Objects.requireNonNull(outBuf, "outBuf");
        List<PageBeacon> cappedBeacons =
                (beacons != null && !beacons.isEmpty())
                        ? HorizonBeaconStream2Emitter.deduplicateAndCapBeacons(
                                beacons, MAX_PAGE_BEACONS)
                        : List.of();
        VclodCodec.MaterialKeyLookup lookup =
                keyLookup != null ? keyLookup : VclodCodec.IDENTITY_KEY_LOOKUP;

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
                if (((srcV[i] >>> 20) & 7) == 2 && (w1 & QuadData.FLAG_FLORA_SPLAT) != 0) {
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
                // Preserve water vs terrain quantization separation cleanly: FLAG_FLORA_SPLAT
                // encodes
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
                int sharedBiomeIdx =
                        localBiome < localToSharedBiome.length ? localToSharedBiome[localBiome] : 0;
                dstV[i + 1] =
                        (w1 & 0x00FF0000) | (palIdx & 0xFFFF) | ((sharedBiomeIdx & 0xFF) << 24);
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
            byte[] sc =
                    VolumetricSidecar.shouldEmit(node.lodLevel(), node.nodeFullOpaque8(), hasGeo)
                            ? node.volumetricSidecar()
                            : EMPTY_BYTES;
            filteredSidecars.add(sc);
            sidecarBytesTotal += sc.length;
            nodesBytes += NODE_HEADER_BYTES + (long) dstV.length * 4L + (long) dstC.length * 4L;
        }

        if (sidecarBytesTotal > 0L
                && nodes.size() >= 16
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
        long beaconTrailerBytes =
                cappedBeacons.isEmpty() ? 0L : (8L + (long) cappedBeacons.size() * 16L);
        long totalRaw = headerAndPalBytes + nodesBytes + beaconTrailerBytes;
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
            int nodeFlags =
                    (mc.length > 0 ? NODE_FLAG_MACRO_CARDS : 0)
                            | (sc.length > 0 ? NODE_FLAG_VOLUMETRIC_SIDECAR : 0)
                            | (n.fine1m() ? NODE_FLAG_FINE_1M : 0)
                            | (n.hasDeltaFields() ? NODE_FLAG_HAS_DELTA_FIELDS : 0);
            int diskLod = (n.lodLevel() & 0x7F) | (n.fine1m() ? FLAG_LOD_BYTE_FINE_1M : 0);
            raw.putLong(PackedNodeKey.stripTier(n.nodeKey()));
            raw.put((byte) diskLod);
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
                        ".vclod v5 node quad/card count exceeds u16 limit: vq="
                                + vqCount
                                + ", mc="
                                + mcCount);
            }
            raw.putShort((short) vqCount);
            raw.putShort((short) mcCount);
            raw.put((byte) (n.deltaXzU8() & 0xFF));
            raw.put((byte) (n.deltaYU8() & 0xFF));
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
        if (!cappedBeacons.isEmpty()) {
            raw.putInt(BEACON_TRAILER_MAGIC);
            raw.putInt(cappedBeacons.size());
            for (PageBeacon b : cappedBeacons) {
                raw.putInt(b.worldX());
                raw.putInt(b.worldY());
                raw.putInt(b.worldZ());
                raw.putInt(b.rgb());
            }
        }
        return rawLen;
    }

    /**
     * Decodes a raw uncompressed {@code .vclod} v5 page into heap records (tests, baker, rollup).
     */
    public static DecodedPage decodeRawPage(
            ByteBuffer rawBuf,
            int rawOffset,
            int rawLen,
            int entryCount,
            VclodCodec.MaterialIdResolver idResolver) {
        VclodCodec.MaterialIdResolver resolver =
                idResolver != null ? idResolver : VclodCodec.IDENTITY_ID_RESOLVER;
        ByteBuffer buf = rawBuf.slice(rawOffset, rawLen).order(ByteOrder.LITTLE_ENDIAN);
        int[] liveMats = readMaterialPalette(buf, resolver);
        int biomeCount = buf.getInt();
        if (biomeCount <= 0 || biomeCount > BiomePaletteInterner.MAX_ENTRIES) {
            throw new IllegalArgumentException(
                    "Invalid .vclod v5 biomePalette count: " + biomeCount);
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
            long nk = PackedNodeKey.stripTier(buf.getLong());
            int rawLod = buf.get() & 0xFF;
            byte fullOp8 = buf.get();
            byte uniLight = buf.get();
            int nodeFlags = buf.get() & 0xFF;
            boolean fine1m =
                    (rawLod & FLAG_LOD_BYTE_FINE_1M) != 0 || (nodeFlags & NODE_FLAG_FINE_1M) != 0;
            boolean hasDelta = (nodeFlags & NODE_FLAG_HAS_DELTA_FIELDS) != 0;
            byte lod = (byte) (rawLod & 0x7F);
            short visMask = buf.getShort();
            short minY = buf.getShort();
            short maxY = buf.getShort();
            int vqCount = buf.getShort() & 0xFFFF;
            int mcCount = buf.getShort() & 0xFFFF;
            int deltaXzU8 = buf.get() & 0xFF;
            int deltaYU8 = buf.get() & 0xFF;
            long neededBytes =
                    (long) vqCount * QuadData.BYTE_SIZE + (long) mcCount * MacroCard16.BYTE_SIZE;
            if (neededBytes > buf.remaining()) {
                throw new IllegalArgumentException(
                        "Truncated .vclod v5 node payload at entry " + i);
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
                int scLen =
                        VolumetricSidecar.encodedLengthFromBuffer(buf, buf.position(), buf.limit());
                sidecar = new byte[scLen];
                buf.get(sidecar);
            }
            nodes.add(
                    new PageNodeEntry(
                            nk,
                            lod,
                            fullOp8,
                            uniLight,
                            visMask,
                            minY,
                            maxY,
                            vq,
                            mc,
                            sharedBiome,
                            sidecar,
                            fine1m,
                            deltaXzU8,
                            deltaYU8,
                            hasDelta));
        }
        List<PageBeacon> decodedBeacons = List.of();
        if (buf.remaining() >= 8 && buf.getInt(buf.position()) == BEACON_TRAILER_MAGIC) {
            buf.getInt(); // magic
            int bCount = Math.clamp(buf.getInt(), 0, MAX_PAGE_BEACONS);
            if (bCount > 0 && buf.remaining() >= (long) bCount * 16L) {
                ArrayList<PageBeacon> bl = new ArrayList<>(bCount);
                for (int bi = 0; bi < bCount; bi++) {
                    bl.add(new PageBeacon(buf.getInt(), buf.getInt(), buf.getInt(), buf.getInt()));
                }
                decodedBeacons = List.copyOf(bl);
            }
        }
        return new DecodedPage(sharedBiome, biomeCount, nodes, decodedBeacons);
    }

    /**
     * Decodes a raw uncompressed {@code .vclod} v5 page directly from off-heap {@code rawBuf} into
     * reusable off-heap {@link OffHeapPageDecodeScratch} buffers (remapping {@code MaterialKey ->
     * runtimeId} and expanding {@code 16 B MacroCard16 -> 80 B GeneralQuad} in-place with {@code 0
     * B} Java heap per tile).
     */
    public static int decodeRawPageIntoOffHeap(
            ByteBuffer rawBuf,
            int rawOffset,
            int rawLen,
            int entryCount,
            VclodCodec.MaterialIdResolver idResolver,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            OffHeapPageDecodeScratch dst) {
        return decodeRawPageIntoOffHeap(
                rawBuf, rawOffset, rawLen, entryCount, idResolver, uvLookup, dst, true);
    }

    /**
     * Decodes a raw uncompressed {@code .vclod} v5 page into reusable off-heap scratch buffers,
     * optionally skipping {@code 16 B MacroCard16 -> 80 B GeneralQuad} expansion when callers
     * consume only packed {@code MacroCard16} records (avoiding wasted expansion and {@code
     * uvLookup} locks).
     */
    public static int decodeRawPageIntoOffHeap(
            ByteBuffer rawBuf,
            int rawOffset,
            int rawLen,
            int entryCount,
            VclodCodec.MaterialIdResolver idResolver,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            OffHeapPageDecodeScratch dst,
            boolean expandGeneralQuads) {
        Objects.requireNonNull(dst, "dst");
        VclodCodec.MaterialIdResolver resolver =
                idResolver != null ? idResolver : VclodCodec.IDENTITY_ID_RESOLVER;
        ByteOrder prevOrder = rawBuf.order();
        rawBuf.order(ByteOrder.LITTLE_ENDIAN);
        try {
            if (rawOffset < 0
                    || rawLen < 8
                    || (long) rawOffset + rawLen > rawBuf.capacity()
                    || entryCount < 0
                    || (long) entryCount * NODE_HEADER_BYTES > rawLen) {
                throw new IllegalArgumentException(
                        "Invalid .vclod v5 raw slice or entryCount: " + entryCount);
            }
            int pos = rawOffset;
            int end = rawOffset + rawLen;
            dst.reset(entryCount);

            int palCount = rawBuf.getInt(pos);
            pos += 4;
            if (palCount <= 0 || palCount > MAX_PAGE_PALETTE_ENTRIES) {
                throw new IllegalArgumentException(
                        "Invalid .vclod v5 material palette count: " + palCount);
            }
            dst.ensureMatCapacity(palCount);
            for (int p = 0; p < palCount; p++) {
                if (pos + 3 > end) {
                    throw new IllegalArgumentException(
                            "Truncated .vclod v5 material palette entry " + p);
                }
                int strLen = rawBuf.getShort(pos) & 0xFFFF;
                pos += 2;
                if ((long) pos + strLen + 1L > end) {
                    throw new IllegalArgumentException(
                            "Truncated .vclod v5 material string at entry " + p);
                }
                int strStart = pos;
                pos += strLen;
                byte role = rawBuf.get(pos++);
                if (p == 0 && strLen == 0) {
                    dst.liveMatIds[0] = 0;
                } else {
                    dst.liveMatIds[p] =
                            dst.resolveMaterialZeroAlloc(rawBuf, strStart, strLen, role, resolver);
                }
            }

            if (pos + 4 > end) {
                throw new IllegalArgumentException("Truncated .vclod v5 biome palette count");
            }
            int biomeCount = rawBuf.getInt(pos);
            pos += 4;
            if (biomeCount <= 0
                    || biomeCount > BiomePaletteInterner.MAX_ENTRIES
                    || (long) pos + (long) biomeCount * 4L > end) {
                throw new IllegalArgumentException(
                        "Invalid .vclod v5 biomePalette count: " + biomeCount);
            }
            dst.biomePaletteCount = biomeCount;
            for (int b = 0; b < biomeCount; b++) {
                dst.biomePaletteDst.putInt(rawBuf.getInt(pos));
                pos += 4;
            }
            dst.biomePaletteDst.flip();

            for (int i = 0; i < entryCount; i++) {
                if (pos + NODE_HEADER_BYTES > end) {
                    throw new IllegalArgumentException(
                            "Truncated .vclod v5 node header at entry " + i);
                }
                long nk = PackedNodeKey.stripTier(rawBuf.getLong(pos));
                int rawLod = rawBuf.get(pos + 8) & 0xFF;
                byte fullOp8 = rawBuf.get(pos + 9);
                byte uniLight = rawBuf.get(pos + 10);
                int nodeFlags = rawBuf.get(pos + 11) & 0xFF;
                boolean fine1m =
                        (rawLod & FLAG_LOD_BYTE_FINE_1M) != 0
                                || (nodeFlags & NODE_FLAG_FINE_1M) != 0;
                boolean hasDelta = (nodeFlags & NODE_FLAG_HAS_DELTA_FIELDS) != 0;
                byte lod = (byte) ((rawLod & 0x7F) | (fine1m ? FLAG_LOD_BYTE_FINE_1M : 0));
                short visMask = rawBuf.getShort(pos + 12);
                short minY = rawBuf.getShort(pos + 14);
                short maxY = rawBuf.getShort(pos + 16);
                int vqCount = rawBuf.getShort(pos + 18) & 0xFFFF;
                int mcCount = rawBuf.getShort(pos + 20) & 0xFFFF;
                int deltaXzU8 = rawBuf.get(pos + 22) & 0xFF;
                int deltaYU8 = rawBuf.get(pos + 23) & 0xFF;
                pos += NODE_HEADER_BYTES;
                if ((long) pos
                                + (long) vqCount * QuadData.BYTE_SIZE
                                + (long) mcCount * MacroCard16.BYTE_SIZE
                        > end) {
                    throw new IllegalArgumentException(
                            "Truncated .vclod v5 node payload at entry " + i);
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
                boolean isLod2Node = (lod & 0x7F) == 2 || PackedNodeKey.nodeShift(nk) == 2;
                int lod2P3MinCode = MacroCard16.encodeSurvivalDistMeters(520.0f);
                int lod2P3MaxCode = MacroCard16.encodeSurvivalDistMeters(dst.lod2P3MaxDSurvMeters);
                int lod2P3Emitted = 0;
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
                        continue; // Never emit sentinel material 0 (missingno) cards across pack
                        // changes.
                    }
                    if (isLod2Node
                            && MacroCard16.unpackPrio2(w3) == MacroCard16.PRIO_P3_CROP_FLORA) {
                        int dCode = MacroCard16.gpuSurvKey(w2);
                        if (!dst.allowLod2P3
                                || lod2P3Emitted >= LOD2_P3_MAX_CARDS_PER_NODE
                                || dst.lod2P3BytesRemaining < GeneralQuadLayout.BYTE_SIZE
                                || dCode < lod2P3MinCode
                                || (lod2P3MaxCode > 0 && dCode > lod2P3MaxCode)) {
                            continue;
                        }
                        lod2P3Emitted++;
                        dst.lod2P3BytesRemaining -= GeneralQuadLayout.BYTE_SIZE;
                    }
                    int liveW1 = (w1 & 0xF000_FFFF) | ((liveMat & 0xFFF) << 16);
                    int liveW3 = MacroCard16.packRuntimeMatHi4(w3, liveMat);
                    dst.macroCardDst.putInt(w0);
                    dst.macroCardDst.putInt(liveW1);
                    dst.macroCardDst.putInt(w2);
                    dst.macroCardDst.putInt(liveW3);
                    if (expandGeneralQuads) {
                        MacroCard16.expandCardToGeneralQuadBuffer(
                                w0,
                                w1,
                                w2,
                                liveW3,
                                liveMat,
                                uvLookup,
                                dst.uvScratch,
                                dst.generalQuadDst);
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
                dst.entryGeneralQuadCounts[i] = emittedCards;
                dst.entryMacroCardByteOffsets[i] = mcByteOff;
                dst.entrySidecarByteOffsets[i] = scOff;
                dst.entrySidecarByteLengths[i] = scLen;
                dst.entryDeltaXzU8[i] = (byte) deltaXzU8;
                dst.entryDeltaYU8[i] = (byte) deltaYU8;
                dst.entryHasDelta[i] = hasDelta;
                dst.decodedEntryCount = i + 1;
            }
            if (pos + 8 <= end && rawBuf.getInt(pos) == BEACON_TRAILER_MAGIC) {
                int bCount = Math.clamp(rawBuf.getInt(pos + 4), 0, MAX_PAGE_BEACONS);
                int bPos = pos + 8;
                int actual = 0;
                while (actual < bCount && bPos + 16 <= end) {
                    dst.beaconWorldX[actual] = rawBuf.getInt(bPos);
                    dst.beaconWorldY[actual] = rawBuf.getInt(bPos + 4);
                    dst.beaconWorldZ[actual] = rawBuf.getInt(bPos + 8);
                    dst.beaconRgb[actual] = rawBuf.getInt(bPos + 12);
                    actual++;
                    bPos += 16;
                }
                dst.decodedBeaconCount = actual;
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
     * Zero-disk-I/O in-RAM {@code 16^3 (1 m) -> 8^3 (2 m)} folding operator executed when native
     * {@code fine1m} GPU admission falls outside its spatial/VRAM budget ({@code Track U3.1
     * FR-3.2}).
     */
    public static VclodCodec.RegionEntry foldSingleFine1mTo2m(VclodCodec.RegionEntry entry) {
        return VclodOctantHydrator.foldSingleFine1mTo2m(entry);
    }

    /**
     * Zero-disk-I/O in-RAM {@code 16^3 (1 m) -> 8^3 (2 m)} folding operator for disk write
     * downgrading.
     */
    public static PageNodeEntry foldSingleFine1mPageNodeTo2m(PageNodeEntry entry) {
        return VclodOctantHydrator.foldSingleFine1mPageNodeTo2m(entry);
    }

    /**
     * Real {@code 2×2×2} volumetric voxel rollup across up to 8 child octants ({@code oct =
     * (oy<<2)|(oz<<1)|ox}) into a parent {@code LOD 2..4} {@code 16×16×16} super-node via {@link
     * PorterDuffPyramidRollup} and {@link MacroSectionMesher}.
     */
    public static RolledUpStream0 rollupStream0Quads2x2x2(
            PageNodeEntry[] childOctants8, int parentLod) {
        return VclodOctantHydrator.rollupStream0Quads2x2x2(childOctants8, parentLod);
    }

    static void hydrateGridFromSidecar(
            byte[] sidecarBytes,
            MacroCellAggregator.MacroCellGridSoa grid,
            int fallbackMat,
            int waterArgb) {
        VclodOctantHydrator.hydrateGridFromSidecar(sidecarBytes, grid, fallbackMat, waterArgb);
    }

    /**
     * Exact integer {@code 2×2×2} {@link MacroCard16} rollup across 8 octant children ({@code oct =
     * (oy << 2) | (oz << 1) | ox}) into a parent {@code LOD 2} super-node: offsets child card
     * origins by exact quarter-meter octant shifts, drops {@code P3} flora cards (fading into
     * Stream-0 {@code FLAG_FLORA_SPLAT}), runs exact integer coplanar stitching, and enforces
     * {@link MacroStream1ProxyExtractor#CAP_LOD2_NODE} ({@code <= 192}) with {@code 0} {@code
     * BiomePalette} overflow.
     */
    public static int[] rollupMacroCards2x2x2(
            int[][] octantCards8, int childExtentMeters, int targetLod) {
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
        int lod2P3MinCode = MacroCard16.encodeSurvivalDistMeters(520.0f);
        int lod2P3MaxCode =
                MacroCard16.encodeSurvivalDistMeters(
                        MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS);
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
                    int dCode = MacroCard16.gpuSurvKey(w2);
                    if (dCode < lod2P3MinCode || dCode > lod2P3MaxCode) {
                        continue; // Drop short-range oddPitch P3; carry <= 48 stratified evenPitch
                        // P3 to LOD 2.
                    }
                }
                int nxQ = MacroCard16.unpackOxQ(w0) + dxQ;
                int nyQ = MacroCard16.unpackOyQ(w0) + dyQ;
                int nzQ = MacroCard16.unpackOzQ(w0) + dzQ;
                if (nxQ > MacroCard16.MAX_ORIGIN_Q
                        || nyQ > MacroCard16.MAX_ORIGIN_Q
                        || nzQ > MacroCard16.MAX_ORIGIN_Q) {
                    continue;
                }
                int dstBase = count * MacroCard16.INT_STRIDE;
                merged[dstBase] =
                        MacroCard16.packW0(
                                nxQ,
                                nyQ,
                                nzQ,
                                MacroCard16.unpackOrient3(w0),
                                MacroCard16.unpackBiasMode2(w0));
                merged[dstBase + 1] = w1;
                merged[dstBase + 2] = w2;
                merged[dstBase + 3] = w3;
                count++;
            }
        }
        int stitched = MacroCard16.stitchCoplanarCards(merged, count);
        if (targetLod == 2 && stitched > 0) {
            int[] p3Bounded =
                    MacroCard16.filterLod2P3Cards(
                            MacroCard16.trimCopy(merged, stitched),
                            LOD2_P3_MAX_CARDS_PER_NODE,
                            true,
                            MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS);
            stitched = p3Bounded.length / MacroCard16.INT_STRIDE;
            System.arraycopy(p3Bounded, 0, merged, 0, p3Bounded.length);
        }
        int cap = MacroStream1ProxyExtractor.maxCardsForLod(targetLod);
        if (stitched <= cap) {
            return MacroCard16.trimCopy(merged, stitched);
        }
        // Trim strictly in P3 -> P2 -> P1 -> P0 order down to cap (stratified Morton for P3).
        int[] prioCounts = new int[4];
        for (int i = 0; i < stitched; i++) {
            prioCounts[MacroCard16.unpackPrio2(merged[i * MacroCard16.INT_STRIDE + 3])]++;
        }
        int[] availCounts = Arrays.copyOf(prioCounts, 4);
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
            if (prioCounts[p] <= 0) {
                continue;
            }
            if (p == MacroCard16.PRIO_P3_CROP_FLORA && prioCounts[p] < availCounts[p]) {
                outIdx +=
                        MacroCard16.selectStratifiedP3Cards(
                                merged, stitched, prioCounts[p], 0, out, outIdx);
                continue;
            }
            for (int i = 0; i < stitched && kept[p] < prioCounts[p]; i++) {
                int base = i * MacroCard16.INT_STRIDE;
                if (MacroCard16.unpackPrio2(merged[base + 3]) == p) {
                    System.arraycopy(
                            merged,
                            base,
                            out,
                            outIdx * MacroCard16.INT_STRIDE,
                            MacroCard16.INT_STRIDE);
                    outIdx++;
                    kept[p]++;
                }
            }
        }
        return MacroCard16.trimCopy(out, outIdx);
    }

    private static int internMaterialKey(
            int matId,
            VclodCodec.MaterialKeyLookup lookup,
            List<VclodCodec.MaterialKey> palette,
            Map<VclodCodec.MaterialKey, Integer> indexMap) {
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

    private static int[] readMaterialPalette(
            ByteBuffer buf, VclodCodec.MaterialIdResolver resolver) {
        int palCount = buf.getInt();
        if (palCount <= 0 || palCount > MAX_PAGE_PALETTE_ENTRIES) {
            throw new IllegalArgumentException(
                    "Invalid .vclod v5 material palette count: " + palCount);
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
                int resolved =
                        resolver.resolveMaterialId(
                                new VclodCodec.MaterialKey(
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
