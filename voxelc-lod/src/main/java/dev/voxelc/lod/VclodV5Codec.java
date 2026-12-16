package dev.voxelc.lod;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SuperNodeCollapse;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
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
    public static final int CURRENT_GEOMETRY_EPOCH = 7;
    /** Linear quantization step for 2 B {@code (delta_xz, delta_y)} geometric error ({@code 0.125 m}). */
    public static final float DELTA_QUANT_STEP_METERS = 0.125f;
    /** Maximum representable quantized geometric error in meters ({@code 255 * 0.125 = 31.875 m}). */
    public static final float MAX_DELTA_METERS = 255 * DELTA_QUANT_STEP_METERS;
    /** Fixed 28-byte v5 page header size. */
    public static final int HEADER_BYTES = 28;
    /** Batched pyramid page footprint in chunks ({@code 16 × 16} chunks = {@code 256 m × 256 m}). */
    public static final int PAGE_SIZE_CHUNKS = 16;
    /** Disk budget ceiling for {@code LOD 1} ({@code 2 m} voxel): strictly {@code <= 256} chunks. */
    public static final int MAX_LOD1_DISK_RADIUS_CHUNKS = 256;
    /** Disk budget ceiling for {@code LOD 2..4} ({@code 4..16 m} voxel): {@code <= 512} chunks. */
    public static final int MAX_PYRAMID_DISK_RADIUS_CHUNKS = 512;

    /** Bit 7 of per-node disk {@code lod} byte tagging adaptive {@code fine1m} ({@code 16^3}, {@code 1 m}) sections. */
    public static final int FLAG_LOD_BYTE_FINE_1M = 0x80;
    /** Sparse per-page ceiling for sky-unobstructed dynamic Stream-2 beacons ({@code Track U3.1 GOAL-5}). */
    public static final int MAX_PAGE_BEACONS = 8;
    /** Pack/decode ceiling of {@code dSurv <= 650 m} {@code P3} flora cards per {@code LOD 2} super-node. */
    public static final int LOD2_P3_MAX_CARDS_PER_NODE = 48;
    /** Static GeneralQuad utilization threshold ({@code >= 64%}) skipping optional {@code LOD 2 P3} cards. */
    public static final int LOD2_P3_STATIC_GENERAL_SKIP_PCT = 64;
    /** Hard {@code 2.2 MiB} budget cap on {@code LOD 2 P3} GeneralQuad admission ({@code Track U3.1 GOAL-6}). */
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
            byte[] volumetricSidecar,
            boolean fine1m,
            int deltaXzU8,
            int deltaYU8,
            boolean hasDeltaFields
    ) {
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
            this(nodeKey, lodLevel, nodeFullOpaque8, uniformLight, visibilityMask,
                    minWorldY, maxWorldY, packedVoxelQuads, macroCards16, localBiomePalette,
                    volumetricSidecar, fine1m, deltaXzU8, deltaYU8, true);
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
            this(nodeKey, lodLevel, nodeFullOpaque8, uniformLight, visibilityMask,
                    minWorldY, maxWorldY, packedVoxelQuads, macroCards16, localBiomePalette,
                    volumetricSidecar, fine1m, 0, 0, false);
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
            this(nodeKey, lodLevel, nodeFullOpaque8, uniformLight, visibilityMask,
                    minWorldY, maxWorldY, packedVoxelQuads, macroCards16, localBiomePalette,
                    volumetricSidecar, false, 0, 0, false);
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
                    minWorldY, maxWorldY, packedVoxelQuads, macroCards16, localBiomePalette,
                    EMPTY_BYTES, false, 0, 0, false);
        }

        public int voxelQuadCount() {
            return packedVoxelQuads.length >>> 1;
        }

        public int macroCardCount() {
            return macroCards16.length / MacroCard16.INT_STRIDE;
        }
    }

    /** Sparse sky-unobstructed beacon persisted per {@code 256 m} page (capped {@code <= 8/page}). */
    public record PageBeacon(int worldX, int worldY, int worldZ, int rgb) {
    }

    /** Decoded {@code 256 m} v5 page (heap view for unit tests, baker, and rollup). */
    public record DecodedPage(
            int[] sharedBiomePalette,
            int sharedBiomePaletteCount,
            List<PageNodeEntry> nodes,
            List<PageBeacon> beacons
    ) {
        public DecodedPage {
            beacons = beacons != null ? List.copyOf(beacons) : List.of();
        }

        public DecodedPage(
                int[] sharedBiomePalette,
                int sharedBiomePaletteCount,
                List<PageNodeEntry> nodes) {
            this(sharedBiomePalette, sharedBiomePaletteCount, nodes, List.of());
        }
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
        public int entryLod(int i) { return entryLods[i] & 0x7F; }
        public boolean entryFine1m(int i) { return (entryLods[i] & FLAG_LOD_BYTE_FINE_1M) != 0; }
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
        public int entryDeltaXzU8(int i) { return entryDeltaXzU8[i] & 0xFF; }
        public int entryDeltaYU8(int i) { return entryDeltaYU8[i] & 0xFF; }
        public boolean entryHasDeltaFields(int i) { return entryHasDelta[i]; }
        public int decodedBeaconCount() { return decodedBeaconCount; }
        public int beaconWorldX(int i) { return beaconWorldX[i]; }
        public int beaconWorldY(int i) { return beaconWorldY[i]; }
        public int beaconWorldZ(int i) { return beaconWorldZ[i]; }
        public int beaconRgb(int i) { return beaconRgb[i]; }

        /** Returns immutable snapshot of decoded sparse beacons ({@code 0} alloc when empty). */
        public List<PageBeacon> copyDecodedBeacons() {
            if (decodedBeaconCount <= 0) {
                return List.of();
            }
            ArrayList<PageBeacon> out = new ArrayList<>(decodedBeaconCount);
            for (int i = 0; i < decodedBeaconCount; i++) {
                out.add(new PageBeacon(beaconWorldX[i], beaconWorldY[i], beaconWorldZ[i], beaconRgb[i]));
            }
            return List.copyOf(out);
        }
        /** Configures pack/decode-time {@code LOD 2 P3} admission ceiling and survival distance cap. */
        public void setLod2P3AdmissionBudget(boolean allowLod2P3, float maxDSurvMeters) {
            setLod2P3AdmissionBudget(allowLod2P3, maxDSurvMeters, LOD2_P3_MAX_RAM_BYTES);
        }

        /** Configures {@code LOD 2 P3} budget with explicit remaining bytes ({@code <= 2.2 MiB}). */
        public void setLod2P3AdmissionBudget(boolean allowLod2P3, float maxDSurvMeters, long remainingBytes) {
            this.allowLod2P3 = allowLod2P3;
            this.lod2P3MaxDSurvMeters = maxDSurvMeters > 0.0f ? maxDSurvMeters : MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS;
            this.lod2P3BytesRemaining = Math.max(0L, remainingBytes);
        }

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
                entryGeneralByteOffsets = new int[next];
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

    /** Quantizes geometric error {@code meters >= 0} into unsigned 8-bit {@code 0.125 m} steps ({@code 0..255}). */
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
     * Rolls up a {@code 256 m} page from child nodes to {@code parentLod} ({@code 2..4}) via
     * volumetric {@link PorterDuffPyramidRollup} backed by Epoch-4 {@link VolumetricSidecar} data
     * and 6-cardinal {@code faceMat6}, cooperatively aborting between parent groups if
     * {@code abortCheck} turns {@code true}.
     */
    public static List<PageNodeEntry> rollupLodLevel(
            List<PageNodeEntry> childNodes, int parentLod, BooleanSupplier abortCheck) {
        if (childNodes == null || childNodes.isEmpty() || (abortCheck != null && abortCheck.getAsBoolean())) {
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
                shift0Groups.computeIfAbsent(parentKey, _ -> new PageNodeEntry[64])[(ly << 4) | (lz << 2) | lx] = c;
                shiftGroups.putIfAbsent(parentKey, new PageNodeEntry[8]);
            } else {
                int childStep = 1 << Math.max(0, targetShift - 1);
                int ox = ((cx - px0) / childStep) & 1;
                int oy = ((cy - py0) / childStep) & 1;
                int oz = ((cz - pz0) / childStep) & 1;
                shiftGroups.computeIfAbsent(parentKey, _ -> new PageNodeEntry[8])[(oy << 2) | (oz << 1) | ox] = c;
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
        RollupScratch rollupScratch = ROLLUP_SCRATCH.get();
        int pageFluidMat = findFirstPageFluidMat(childNodes, rollupScratch);
        Set<Long> knownColumns = new HashSet<>(shiftGroups.size() * 2);
        Map<Long, long[]> edgeMasksByKey = new LinkedHashMap<>(shiftGroups.size() * 2);
        for (Map.Entry<Long, PageNodeEntry[]> g : shiftGroups.entrySet()) {
            long gk = g.getKey();
            knownColumns.add((((long) PackedNodeKey.nx(gk)) << 32) | (PackedNodeKey.nz(gk) & 0xFFFFFFFFL));
            edgeMasksByKey.put(gk, buildParentBoundaryMask16(
                    g.getValue(), shift0Groups != null ? shift0Groups.get(gk) : null, rollupScratch));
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
                bakedDeltaXzU8 = 0;
                bakedDeltaYU8 = 0;
            } else {
                MacroSectionMesher.CrossNodeBoundaryOracle oracle =
                        (dir, x, y, z, selfDrop4) -> isOuterSuperNodeFluidOccluded(
                                parentKey, targetShift, dir, x, y, z, selfDrop4, knownColumns, edgeMasksByKey);
                rollupScratch.deltaXzY2[0] = 0.0f;
                rollupScratch.deltaXzY2[1] = 0.0f;
                MacroVoxelDownsampler.DownsampledSection meshed =
                        foldVolumetricOctantsViaPorterDuff(kids, sub0, targetLod, pageFluidMat, oracle);
                rolledQuads = meshed.packedVoxelQuads();
                rolledPalette = Arrays.copyOf(meshed.biomePalette(), meshed.biomePaletteCount());
                rolledVisMask = (short) (visMask | meshed.visibilityMask());
                bakedDeltaXzU8 = Math.max(maxChildDeltaXzU8, encodeDeltaMeters(rollupScratch.deltaXzY2[0]));
                bakedDeltaYU8 = Math.max(maxChildDeltaYU8, encodeDeltaMeters(rollupScratch.deltaXzY2[1]));
                if (targetLod < 4 && rolledQuads.length > 0) {
                    rolledRamSidecar = VolumetricSidecar.extractFromParentGridSummary(ROLLUP_SCRATCH.get().parentGrid);
                }
            }
            out.add(new PageNodeEntry(
                    PackedNodeKey.stripTier(parentKey), (byte) targetLod, (byte) parentFullOp8,
                    (byte) ((maxSky << 4) | maxBlk), rolledVisMask,
                    (short) minY, (short) maxY,
                    rolledQuads, parentCards, rolledPalette, rolledRamSidecar,
                    false, bakedDeltaXzU8, bakedDeltaYU8, true));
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
        return encodeRawPage(nodes, List.of(), keyLookup, outBuf);
    }

    /**
     * Encodes a batched {@code 256 m} page with shared {@code MaterialKey} palette, shared quantized
     * {@code BiomePalette}, and optional sparse {@code <= 8/page} {@link PageBeacon} trailer ({@code 0 B}
     * overhead when empty).
     */
    public static int encodeRawPage(
            List<PageNodeEntry> nodes,
            List<PageBeacon> beacons,
            VclodCodec.MaterialKeyLookup keyLookup,
            VclodCodec.ReusableByteBuffer outBuf) {
        Objects.requireNonNull(nodes, "nodes");
        Objects.requireNonNull(outBuf, "outBuf");
        List<PageBeacon> cappedBeacons = (beacons != null && !beacons.isEmpty())
                ? HorizonBeaconStream2Emitter.deduplicateAndCapBeacons(beacons, MAX_PAGE_BEACONS)
                : List.of();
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
        long beaconTrailerBytes = cappedBeacons.isEmpty() ? 0L : (8L + (long) cappedBeacons.size() * 16L);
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
            int nodeFlags = (mc.length > 0 ? NODE_FLAG_MACRO_CARDS : 0)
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
                        ".vclod v5 node quad/card count exceeds u16 limit: vq=" + vqCount + ", mc=" + mcCount);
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
            long nk = PackedNodeKey.stripTier(buf.getLong());
            int rawLod = buf.get() & 0xFF;
            byte fullOp8 = buf.get();
            byte uniLight = buf.get();
            int nodeFlags = buf.get() & 0xFF;
            boolean fine1m = (rawLod & FLAG_LOD_BYTE_FINE_1M) != 0 || (nodeFlags & NODE_FLAG_FINE_1M) != 0;
            boolean hasDelta = (nodeFlags & NODE_FLAG_HAS_DELTA_FIELDS) != 0;
            byte lod = (byte) (rawLod & 0x7F);
            short visMask = buf.getShort();
            short minY = buf.getShort();
            short maxY = buf.getShort();
            int vqCount = buf.getShort() & 0xFFFF;
            int mcCount = buf.getShort() & 0xFFFF;
            int deltaXzU8 = buf.get() & 0xFF;
            int deltaYU8 = buf.get() & 0xFF;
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
            nodes.add(new PageNodeEntry(
                    nk, lod, fullOp8, uniLight, visMask, minY, maxY, vq, mc, sharedBiome, sidecar, fine1m,
                    deltaXzU8, deltaYU8, hasDelta));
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
                long nk = PackedNodeKey.stripTier(rawBuf.getLong(pos));
                int rawLod = rawBuf.get(pos + 8) & 0xFF;
                byte fullOp8 = rawBuf.get(pos + 9);
                byte uniLight = rawBuf.get(pos + 10);
                int nodeFlags = rawBuf.get(pos + 11) & 0xFF;
                boolean fine1m = (rawLod & FLAG_LOD_BYTE_FINE_1M) != 0 || (nodeFlags & NODE_FLAG_FINE_1M) != 0;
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
                        continue; // Never emit sentinel material 0 (missingno) cards across pack changes.
                    }
                    if (isLod2Node && MacroCard16.unpackPrio2(w3) == MacroCard16.PRIO_P3_CROP_FLORA) {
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
     * {@code fine1m} GPU admission falls outside its spatial/VRAM budget ({@code Track U3.1 FR-3.2}).
     */
    public static VclodCodec.RegionEntry foldSingleFine1mTo2m(VclodCodec.RegionEntry entry) {
        Objects.requireNonNull(entry, "entry");
        if (!entry.fine1m()) {
            return entry;
        }
        long canonicalKey = PackedNodeKey.stripTier(entry.sectionKey());
        int sy = PackedNodeKey.ny(canonicalKey);
        PageNodeEntry node = new PageNodeEntry(
                canonicalKey, (byte) 1, entry.octantFullOpaque8(), entry.uniformLight(),
                entry.visibilityMask(), (short) (sy << 4), (short) ((sy << 4) + 15),
                entry.packedVoxelQuads(), entry.macroCards16(), entry.biomePalette(),
                entry.volumetricSidecar(), true);
        PageNodeEntry folded = foldSingleFine1mPageNodeTo2m(node);
        return new VclodCodec.RegionEntry(
                canonicalKey, (byte) 1, folded.visibilityMask(), folded.uniformLight(),
                folded.packedVoxelQuads(), folded.localBiomePalette(), folded.macroCards16(),
                folded.nodeFullOpaque8(), folded.volumetricSidecar(), false);
    }

    /** Zero-disk-I/O in-RAM {@code 16^3 (1 m) -> 8^3 (2 m)} folding operator for disk write downgrading. */
    public static PageNodeEntry foldSingleFine1mPageNodeTo2m(PageNodeEntry entry) {
        Objects.requireNonNull(entry, "entry");
        if (!entry.fine1m()) {
            return entry;
        }
        RollupScratch scratch = ROLLUP_SCRATCH.get();
        populateFoldedOuterExposedMask(entry.packedVoxelQuads(), scratch.foldExposedOuterMask6);
        PageNodeEntry[] singleEntry = new PageNodeEntry[]{entry};
        int groupCleanSolid = findFirstCleanSolidMat(singleEntry, null);
        long groupFallbackPacked = groupCleanSolid > 0 ? 0L : findGroupQuadFallbackPacked(singleEntry, null);
        hydrateChildNodeIntoGrid(entry, 1, 16, groupCleanSolid, groupFallbackPacked, 0, 0L, scratch);
        MacroCellAggregator.MacroCellGridSoa parentGrid = scratch.parentGrid;
        parentGrid.reset(1, 8, 2);
        Arrays.fill(scratch.opaqueCells, 0, 512, false);
        PorterDuffPyramidRollup.rollupIntoParentSubGrid(
                scratch.childGrid, 1, parentGrid, 0, 0, 0, scratch.opaqueCells);
        parentGrid.visibilityMask = SectionVisibilityBuilder.buildFromCellOpaque(8, scratch.opaqueCells);
        MacroVoxelDownsampler.DownsampledSection meshed = MacroSectionMesher.emitMacroSectionSoa(
                1, parentGrid, null, null, null, 0xFF79C05A, 0xFF59AE30, false, scratch.foldBoundaryOracle);
        int[] pal = Arrays.copyOf(meshed.biomePalette(), meshed.biomePaletteCount());
        return new PageNodeEntry(
                PackedNodeKey.stripTier(entry.nodeKey()), (byte) 1, entry.nodeFullOpaque8(),
                entry.uniformLight(), (short) (entry.visibilityMask() | meshed.visibilityMask()),
                entry.minWorldY(), entry.maxWorldY(),
                meshed.packedVoxelQuads(), entry.macroCards16(), pal,
                entry.volumetricSidecar(), false, entry.deltaXzU8(), entry.deltaYU8(), entry.hasDeltaFields());
    }

    /**
     * Real {@code 2×2×2} volumetric voxel rollup across up to 8 child octants ({@code oct = (oy<<2)|(oz<<1)|ox})
     * into a parent {@code LOD 2..4} {@code 16×16×16} super-node via {@link PorterDuffPyramidRollup} and
     * {@link MacroSectionMesher}.
     */
    public static RolledUpStream0 rollupStream0Quads2x2x2(PageNodeEntry[] childOctants8, int parentLod) {
        if (childOctants8 == null || childOctants8.length != 8) {
            return new RolledUpStream0(new int[0], new int[]{0xFFFFFFFF}, (short) 0);
        }
        MacroVoxelDownsampler.DownsampledSection meshed = foldVolumetricOctantsViaPorterDuff(
                childOctants8, null, Math.clamp(parentLod, 2, 4), 0, null);
        return new RolledUpStream0(
                meshed.packedVoxelQuads(),
                Arrays.copyOf(meshed.biomePalette(), meshed.biomePaletteCount()),
                meshed.visibilityMask());
    }

    private static long[] buildParentBoundaryMask16(
            PageNodeEntry[] kids8, PageNodeEntry[] shift0Kids64, RollupScratch scratch) {
        long[] mask = new long[32];
        if (shift0Kids64 != null) {
            for (int ly = 0; ly < 4; ly++) {
                for (int lz = 0; lz < 4; lz++) {
                    for (int lx = 0; lx < 4; lx++) {
                        PageNodeEntry child = shift0Kids64[(ly << 4) | (lz << 2) | lx];
                        if (child != null) {
                            markChildIntoBoundaryMask16(mask, child, lx << 2, ly << 2, lz << 2, 8, scratch);
                        }
                    }
                }
            }
        }
        if (kids8 != null) {
            for (int oct = 0; oct < 8; oct++) {
                PageNodeEntry child = kids8[oct];
                if (child != null) {
                    markChildIntoBoundaryMask16(mask, child,
                            (oct & 1) << 3, ((oct >>> 2) & 1) << 3, ((oct >>> 1) & 1) << 3, 16, scratch);
                }
            }
        }
        return mask;
    }

    private static void markChildIntoBoundaryMask16(
            long[] mask, PageNodeEntry child, int ox, int oy, int oz, int childDimLimit, RollupScratch scratch) {
        int fullOp = child.nodeFullOpaque8() & 0xFF;
        int subExtentMinus1 = (childDimLimit == 8) ? 1 : 3;
        int subShift = (childDimLimit == 8) ? 1 : 2;
        for (int b = 0; b < 8; b++) {
            if ((fullOp & (1 << b)) == 0) {
                continue;
            }
            int sx0 = ox + ((b & 1) << subShift);
            int sz0 = oz + (((b >>> 1) & 1) << subShift);
            int sy0 = oy + (((b >>> 2) & 1) << subShift);
            markBoundaryBox(mask, 0, sx0, sx0 + subExtentMinus1, sy0, sy0 + subExtentMinus1, sz0, sz0 + subExtentMinus1);
        }
        boolean hasSidecar = child.volumetricSidecar().length > 0;
        boolean trackSidecarDrop8 = (childDimLimit == 8 && hasSidecar);
        boolean trackSidecarDrop16 = (childDimLimit == 16 && hasSidecar);
        if (trackSidecarDrop8) {
            Arrays.fill(scratch.scDropped, 0L);
        } else if (trackSidecarDrop16) {
            Arrays.fill(scratch.scDropped16, 0L);
        }
        boolean fine = child.fine1m();
        int[] vq = child.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            int cx0 = w0 & 0xF;
            int cy0 = (w0 >>> 4) & 0xF;
            int cz0 = (w0 >>> 8) & 0xF;
            int w = ((w0 >>> 12) & 0xF) + 1;
            int h = ((w0 >>> 16) & 0xF) + 1;
            int dir = (w0 >>> 20) & 0x7;
            if (dir >= 6) {
                continue;
            }
            boolean hasDrop = ((w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0)
                    || (((w1 >>> QuadData.TOP_DROP4_SHIFT) & QuadData.TOP_DROP4_MASK) > 0);
            int spanX = (dir == 0 || dir == 1) ? 1 : w;
            int spanY = (dir == 2 || dir == 3) ? 1 : h;
            int spanZ = (dir == 0 || dir == 1) ? w : ((dir == 2 || dir == 3) ? h : 1);
            int px0 = ox + (cx0 >>> 1);
            int py0 = oy + (cy0 >>> 1);
            int pz0 = oz + (cz0 >>> 1);
            int cx1 = Math.min(childDimLimit - 1, cx0 + spanX - 1);
            int cy1 = Math.min(childDimLimit - 1, cy0 + spanY - 1);
            int cz1 = Math.min(childDimLimit - 1, cz0 + spanZ - 1);
            int py1 = oy + (cy1 >>> 1);
            boolean topRowPartial = hasDrop || (childDimLimit == 8 && (cy1 & 1) == 0);
            if (!topRowPartial) {
                markBoundaryBox(mask, 0, px0, ox + (cx1 >>> 1), py0, py1, pz0, oz + (cz1 >>> 1));
            } else {
                if (py0 < py1) {
                    markBoundaryBox(mask, 0, px0, ox + (cx1 >>> 1), py0, py1 - 1, pz0, oz + (cz1 >>> 1));
                }
                markBoundaryBox(mask, 16, px0, ox + (cx1 >>> 1), py1, py1, pz0, oz + (cz1 >>> 1));
            }
            if (hasDrop && dir == 2) {
                if (trackSidecarDrop8) {
                    int sMinX = cx0 >>> (fine ? 1 : 0);
                    int sMaxX = Math.min(7, (cx0 + spanX - 1) >>> (fine ? 1 : 0));
                    int sCy = Math.min(7, cy0 >>> (fine ? 1 : 0));
                    int sMinZ = cz0 >>> (fine ? 1 : 0);
                    int sMaxZ = Math.min(7, (cz0 + spanZ - 1) >>> (fine ? 1 : 0));
                    for (int sz = sMinZ; sz <= sMaxZ; sz++) {
                        for (int sx = sMinX; sx <= sMaxX; sx++) {
                            scratch.scDropped[sCy] |= 1L << ((sz << 3) | sx);
                        }
                    }
                } else if (trackSidecarDrop16) {
                    markDroppedGrid16Rect(scratch.scDropped16, cx0, cy0, cz0, cx1, cz1);
                }
            }
        }
        if (trackSidecarDrop8 || trackSidecarDrop16) {
            markSidecarBoundarySlices(mask, child, ox, oy, oz, childDimLimit, scratch);
        }
    }

    private static void markDroppedGrid16Rect(long[] dropped16, int x0, int y, int z0, int x1, int z1) {
        int cy = Math.clamp(y, 0, 15);
        for (int cz = Math.max(0, z0); cz <= Math.min(15, z1); cz++) {
            int wIdx = (cy << 2) | (cz >>> 2);
            int zShift = (cz & 3) << 4;
            for (int cx = Math.max(0, x0); cx <= Math.min(15, x1); cx++) {
                dropped16[wIdx] |= 1L << (zShift | cx);
            }
        }
    }

    private static void markSidecarBoundarySlices(
            long[] mask, PageNodeEntry child, int ox, int oy, int oz, int childDimLimit, RollupScratch scratch) {
        if ((childDimLimit != 8 && childDimLimit != 16) || child.volumetricSidecar().length == 0) {
            return;
        }
        int span = childDimLimit >>> 1;
        boolean needWest = (ox == 0);
        boolean needEast = (ox == 16 - span);
        boolean needNorth = (oz == 0);
        boolean needSouth = (oz == 16 - span);
        if (!needWest && !needEast && !needNorth && !needSouth) {
            return;
        }
        if (!VolumetricSidecar.decodeInto(
                child.volumetricSidecar(), scratch.scSolid, scratch.scFluid, scratch.scOptMask, scratch.scOptWords)) {
            return;
        }
        if (childDimLimit == 16) {
            if (VolumetricSidecar.decodeExactGrid16Masks(
                    child.volumetricSidecar(), scratch.scSolid4096, scratch.scFluid4096)) {
                markExactGrid16SidecarBoundarySlices(
                        mask, ox, oy, oz, needWest, needEast, needNorth, needSouth, scratch);
            } else {
                markSummary8SidecarForGrid16Child(
                        mask, ox, oy, oz, needWest, needEast, needNorth, needSouth, scratch);
            }
            return;
        }
        for (int cy = 0; cy < 8; cy++) {
            // Only 100% opaque solid cells (not in scOptMask) or true fluid cells occlude neighbor fluid faces;
            // partial canopy/flora/slope cells in scOptMask must not falsely cull adjacent water cliffs.
            long occ = (scratch.scSolid[cy] & ~scratch.scOptMask[cy]) | scratch.scFluid[cy];
            if (occ == 0L) {
                continue;
            }
            int py = oy + (cy >>> 1);
            long occFull = ((cy & 1) == 1) ? (occ & ~scratch.scDropped[cy]) : 0L;
            if (occFull != 0L) {
                markSidecarSliceBits(mask, 0, occFull, py, ox, oz, needWest, needEast, needNorth, needSouth);
            }
            long occDrop = occ & ~occFull;
            if (occDrop != 0L) {
                markSidecarSliceBits(mask, 16, occDrop, py, ox, oz, needWest, needEast, needNorth, needSouth);
            }
        }
    }

    private static void markSidecarSliceBits(
            long[] mask, int baseOff, long occ, int py, int ox, int oz,
            boolean needWest, boolean needEast, boolean needNorth, boolean needSouth) {
        if (needEast) {
            for (int cz = 0; cz < 8; cz++) {
                if ((occ & (1L << ((cz << 3) | 7))) != 0L) {
                    int pz = oz + (cz >>> 1);
                    markFaceRect(mask, baseOff, pz, pz, py, py);
                }
            }
        }
        if (needWest) {
            for (int cz = 0; cz < 8; cz++) {
                if ((occ & (1L << (cz << 3))) != 0L) {
                    int pz = oz + (cz >>> 1);
                    markFaceRect(mask, baseOff + 4, pz, pz, py, py);
                }
            }
        }
        if (needSouth) {
            long row7 = occ >>> 56;
            if (row7 != 0L) {
                for (int cx = 0; cx < 8; cx++) {
                    if ((row7 & (1L << cx)) != 0L) {
                        int px = ox + (cx >>> 1);
                        markFaceRect(mask, baseOff + 8, px, px, py, py);
                    }
                }
            }
        }
        if (needNorth) {
            long row0 = occ & 0xFFL;
            if (row0 != 0L) {
                for (int cx = 0; cx < 8; cx++) {
                    if ((row0 & (1L << cx)) != 0L) {
                        int px = ox + (cx >>> 1);
                        markFaceRect(mask, baseOff + 12, px, px, py, py);
                    }
                }
            }
        }
    }

    private static void markExactGrid16SidecarBoundarySlices(
            long[] mask, int ox, int oy, int oz,
            boolean needWest, boolean needEast, boolean needNorth, boolean needSouth, RollupScratch scratch) {
        long[] solid = scratch.scSolid4096;
        long[] fluid = scratch.scFluid4096;
        long[] opt8 = scratch.scOptMask;
        long[] dropped = scratch.scDropped16;
        for (int cy = 0; cy < 16; cy++) {
            int py = oy + (cy >>> 1);
            boolean upperHalf = (cy & 1) == 1;
            long optY = opt8[cy >>> 1];
            if (needEast || needWest) {
                for (int cz = 0; cz < 16; cz++) {
                    int wIdx = (cy << 2) | (cz >>> 2);
                    int zShift = (cz & 3) << 4;
                    int pz = oz + (cz >>> 1);
                    if (needEast && isExactGrid16BoundaryOccluder(solid, fluid, optY, wIdx, zShift, 15, cz)) {
                        int baseOff = (upperHalf && ((dropped[wIdx] & (1L << (zShift | 15))) == 0L)) ? 0 : 16;
                        markFaceRect(mask, baseOff, pz, pz, py, py);
                    }
                    if (needWest && isExactGrid16BoundaryOccluder(solid, fluid, optY, wIdx, zShift, 0, cz)) {
                        int baseOff = (upperHalf && ((dropped[wIdx] & (1L << zShift)) == 0L)) ? 0 : 16;
                        markFaceRect(mask, baseOff + 4, pz, pz, py, py);
                    }
                }
            }
            if (needSouth) {
                int wIdx = (cy << 2) | 3;
                int zShift = 3 << 4;
                for (int cx = 0; cx < 16; cx++) {
                    if (isExactGrid16BoundaryOccluder(solid, fluid, optY, wIdx, zShift, cx, 15)) {
                        int baseOff = (upperHalf && ((dropped[wIdx] & (1L << (zShift | cx))) == 0L)) ? 0 : 16;
                        int px = ox + (cx >>> 1);
                        markFaceRect(mask, baseOff + 8, px, px, py, py);
                    }
                }
            }
            if (needNorth) {
                int wIdx = cy << 2;
                for (int cx = 0; cx < 16; cx++) {
                    if (isExactGrid16BoundaryOccluder(solid, fluid, optY, wIdx, 0, cx, 0)) {
                        int baseOff = (upperHalf && ((dropped[wIdx] & (1L << cx)) == 0L)) ? 0 : 16;
                        int px = ox + (cx >>> 1);
                        markFaceRect(mask, baseOff + 12, px, px, py, py);
                    }
                }
            }
        }
    }

    private static boolean isExactGrid16BoundaryOccluder(
            long[] solid4096, long[] fluid4096, long optY, int wIdx, int zShift, int cx, int cz) {
        long bit16 = 1L << (zShift | cx);
        if ((fluid4096[wIdx] & bit16) != 0L) {
            return true;
        }
        if ((solid4096[wIdx] & bit16) == 0L) {
            return false;
        }
        long optBit = 1L << (((cz >>> 1) << 3) | (cx >>> 1));
        return (optY & optBit) == 0L;
    }

    private static void markSummary8SidecarForGrid16Child(
            long[] mask, int ox, int oy, int oz,
            boolean needWest, boolean needEast, boolean needNorth, boolean needSouth, RollupScratch scratch) {
        for (int cy = 0; cy < 8; cy++) {
            long occ = (scratch.scSolid[cy] & ~scratch.scOptMask[cy]) | scratch.scFluid[cy];
            if (occ == 0L) {
                continue;
            }
            int py = oy + cy;
            if (needEast) {
                for (int cz = 0; cz < 8; cz++) {
                    if ((occ & (1L << ((cz << 3) | 7))) != 0L) {
                        markFaceRect(mask, 0, oz + cz, oz + cz, py, py);
                    }
                }
            }
            if (needWest) {
                for (int cz = 0; cz < 8; cz++) {
                    if ((occ & (1L << (cz << 3))) != 0L) {
                        markFaceRect(mask, 4, oz + cz, oz + cz, py, py);
                    }
                }
            }
            if (needSouth) {
                long row7 = occ >>> 56;
                for (int cx = 0; cx < 8; cx++) {
                    if ((row7 & (1L << cx)) != 0L) {
                        markFaceRect(mask, 8, ox + cx, ox + cx, py, py);
                    }
                }
            }
            if (needNorth) {
                long row0 = occ & 0xFFL;
                for (int cx = 0; cx < 8; cx++) {
                    if ((row0 & (1L << cx)) != 0L) {
                        markFaceRect(mask, 12, ox + cx, ox + cx, py, py);
                    }
                }
            }
        }
    }

    private static void markBoundaryBox(long[] mask, int baseOff, int x0, int x1, int y0, int y1, int z0, int z1) {
        if (x1 == 15) {
            markFaceRect(mask, baseOff, z0, z1, y0, y1);
        }
        if (x0 == 0) {
            markFaceRect(mask, baseOff + 4, z0, z1, y0, y1);
        }
        if (z1 == 15) {
            markFaceRect(mask, baseOff + 8, x0, x1, y0, y1);
        }
        if (z0 == 0) {
            markFaceRect(mask, baseOff + 12, x0, x1, y0, y1);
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
            long parentKey, int targetShift, int dir, int x, int y, int z, int selfDrop4,
            Set<Long> knownColumns, Map<Long, long[]> edgeMasksByKey) {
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
        int bitPos = ((y & 3) << 4) + u;
        int wordOff = oppBaseWord + (y >>> 2);
        if (((nbMask[wordOff] >>> bitPos) & 1L) != 0L) {
            return true;
        }
        return selfDrop4 > 0 && ((nbMask[16 + wordOff] >>> bitPos) & 1L) != 0L;
    }

    private static final class RollupScratch {
        final MacroCellAggregator.MacroCellGridSoa childGrid = new MacroCellAggregator.MacroCellGridSoa(4096);
        final MacroCellAggregator.MacroCellGridSoa parentGrid = new MacroCellAggregator.MacroCellGridSoa(4096);
        final boolean[] opaqueCells = new boolean[4096];
        final boolean[] fromSidecar = new boolean[4096];
        final boolean[] quadSkyStamped = new boolean[4096];
        final int[] quadBestDrop = new int[4096];
        final boolean[] quadAuthTop = new boolean[4096];
        final long[] foldExposedOuterMask6 = new long[6];
        final MacroSectionMesher.CrossNodeBoundaryOracle foldBoundaryOracle = new MacroSectionMesher.CrossNodeBoundaryOracle() {
            @Override
            public boolean isOuterFluidFaceOccluded(int dir, int x, int y, int z, int selfDrop4) {
                return isFoldedOuterFaceOccluded(foldExposedOuterMask6, dir, x, y, z);
            }

            @Override
            public boolean isOuterSolidFaceOccluded(int dir, int x, int y, int z) {
                return isFoldedOuterFaceOccluded(foldExposedOuterMask6, dir, x, y, z);
            }
        };
        final long[] scSolid = new long[8];
        final long[] scFluid = new long[8];
        final long[] scOptMask = new long[8];
        final long[] scDropped = new long[8];
        final int[] scOptWords = new int[512];
        final long[] scSolid4096 = new long[64];
        final long[] scFluid4096 = new long[64];
        final long[] scDropped16 = new long[64];
        final int[] scOptByCell512 = new int[512];
        final float[] deltaXzY2 = new float[2];
    }

    private static final ThreadLocal<RollupScratch> ROLLUP_SCRATCH =
            ThreadLocal.withInitial(RollupScratch::new);

    private static MacroVoxelDownsampler.DownsampledSection foldVolumetricOctantsViaPorterDuff(
            PageNodeEntry[] kids8,
            PageNodeEntry[] shift0Kids64,
            int targetLod,
            int pageFluidFallbackMat,
            MacroSectionMesher.CrossNodeBoundaryOracle boundaryOracle) {
        int clampedLod = Math.clamp(targetLod, 2, 4);
        RollupScratch scratch = ROLLUP_SCRATCH.get();
        MacroCellAggregator.MacroCellGridSoa parentGrid = scratch.parentGrid;
        parentGrid.reset(clampedLod, 16, 1 << clampedLod);
        Arrays.fill(scratch.opaqueCells, false);

        int groupCleanSolid = findFirstCleanSolidMat(kids8, shift0Kids64);
        long groupFallbackPacked = groupCleanSolid > 0 ? 0L : findGroupQuadFallbackPacked(kids8, shift0Kids64);
        int groupFluidMat = resolveGroupFluidFallbackMat(kids8, shift0Kids64, pageFluidFallbackMat, scratch);
        if (shift0Kids64 != null) {
            for (int ly = 0; ly < 4; ly++) {
                for (int lz = 0; lz < 4; lz++) {
                    for (int lx = 0; lx < 4; lx++) {
                        PageNodeEntry s0 = shift0Kids64[(ly << 4) | (lz << 2) | lx];
                        if (s0 != null) {
                            PageNodeEntry above = (ly < 3) ? shift0Kids64[((ly + 1) << 4) | (lz << 2) | lx] : null;
                            long topMask64 = extractBottomOccupiedMask64(above, scratch);
                            hydrateChildNodeIntoGrid(
                                    s0, 1, 8, groupCleanSolid, groupFallbackPacked, groupFluidMat, topMask64, scratch);
                            PorterDuffPyramidRollup.rollupIntoParentSubGrid(
                                    scratch.childGrid, clampedLod, parentGrid,
                                    lx << 2, ly << 2, lz << 2, scratch.opaqueCells, scratch.deltaXzY2);
                        }
                    }
                }
            }
        }
        if (kids8 != null) {
            for (int oct = 0; oct < 8; oct++) {
                PageNodeEntry child = kids8[oct];
                if (child != null) {
                    int childLod = Math.clamp(child.lodLevel() & 0xFF, 1, 3);
                    long topMask64 = (oct < 4) ? extractBottomOccupiedMask64(kids8[oct | 4], scratch) : 0L;
                    hydrateChildNodeIntoGrid(
                            child, childLod, 16, groupCleanSolid, groupFallbackPacked, groupFluidMat, topMask64, scratch);
                    PorterDuffPyramidRollup.rollupIntoParentSubGrid(
                            scratch.childGrid, clampedLod, parentGrid,
                            (oct & 1) << 3, ((oct >>> 2) & 1) << 3, ((oct >>> 1) & 1) << 3,
                            scratch.opaqueCells, scratch.deltaXzY2);
                }
            }
        }
        parentGrid.visibilityMask = SectionVisibilityBuilder.buildFromCellOpaque(16, scratch.opaqueCells);
        return MacroSectionMesher.emitMacroSectionSoa(
                clampedLod, parentGrid, null, null, null, 0xFF79C05A, 0xFF59AE30, false, boundaryOracle);
    }

    private static int findFirstCleanSolidMat(PageNodeEntry[] kids8, PageNodeEntry[] shift0Kids64) {
        if (shift0Kids64 != null) {
            for (PageNodeEntry c : shift0Kids64) {
                int clean = findCleanSolidMatInNode(c);
                if (clean > 0) {
                    return clean;
                }
            }
        }
        if (kids8 != null) {
            for (PageNodeEntry c : kids8) {
                int clean = findCleanSolidMatInNode(c);
                if (clean > 0) {
                    return clean;
                }
            }
        }
        return 0;
    }

    private static long findGroupQuadFallbackPacked(PageNodeEntry[] kids8, PageNodeEntry[] shift0Kids64) {
        if (shift0Kids64 != null) {
            for (PageNodeEntry c : shift0Kids64) {
                long packed = findFirstQuadFallbackPacked(c);
                if (packed != 0L) {
                    return packed;
                }
            }
        }
        if (kids8 != null) {
            for (PageNodeEntry c : kids8) {
                long packed = findFirstQuadFallbackPacked(c);
                if (packed != 0L) {
                    return packed;
                }
            }
        }
        return 0L;
    }

    /** Packs {@code [63] tinted | [47:32] matId | [31:0] argb} for the first valid quad in {@code child}. */
    private static long findFirstQuadFallbackPacked(PageNodeEntry child) {
        if (child == null) {
            return 0L;
        }
        int[] vq = child.packedVoxelQuads();
        int[] pal = child.localBiomePalette();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            int matId = w1 & 0xFFFF;
            if (matId <= 0) {
                continue;
            }
            boolean tinted = (w0 & QuadData.FLAG_BIOME_TINT) != 0;
            int biomeIdx = (w1 >>> 24) & 0xFF;
            int argb = (tinted && pal != null && biomeIdx > 0 && biomeIdx < pal.length) ? pal[biomeIdx] : 0xFFFFFFFF;
            return (tinted ? Long.MIN_VALUE : 0L) | (((long) matId) << 32) | (argb & 0xFFFFFFFFL);
        }
        return 0L;
    }

    private static long findCanopyFallbackPacked(PageNodeEntry child, int childFluidMat, RollupScratch scratch) {
        if (child == null) {
            return 0L;
        }
        int[] vq = child.packedVoxelQuads();
        int[] pal = child.localBiomePalette();
        boolean fine = child.fine1m();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            if ((w0 & QuadData.FLAG_BIOME_TINT) == 0
                    || (w1 & (QuadData.FLAG_MACRO_FLUID_INSET | QuadData.FLAG_FLORA_SPLAT)) != 0) {
                continue;
            }
            int matId = w1 & 0xFFFF;
            if (matId <= 0 || (childFluidMat > 0 && matId == childFluidMat)) {
                continue;
            }
            int cx = (w0 & 0xF) >>> (fine ? 1 : 0);
            int cy = ((w0 >>> 4) & 0xF) >>> (fine ? 1 : 0);
            int cz = ((w0 >>> 8) & 0xF) >>> (fine ? 1 : 0);
            if (cx < 8 && cy < 8 && cz < 8
                    && sidecarRoleAt(scratch, cx, cy, cz) == VolumetricSidecar.ROLE_CANOPY) {
                int biomeIdx = (w1 >>> 24) & 0xFF;
                int argb = (pal != null && biomeIdx > 0 && biomeIdx < pal.length) ? pal[biomeIdx] : 0xFFFFFFFF;
                if (!isWhiteRgb(argb)) {
                    return (((long) matId) << 32) | (argb & 0xFFFFFFFFL);
                }
            }
        }
        return 0L;
    }

    private static boolean isWhiteRgb(int argb) {
        return (argb & 0x00FFFFFF) == 0x00FFFFFF;
    }

    private static int findCleanSolidMatInNode(PageNodeEntry child) {
        if (child == null) {
            return 0;
        }
        int[] vq = child.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            if ((w0 & QuadData.FLAG_BIOME_TINT) == 0
                    && (w1 & (QuadData.FLAG_MACRO_FLUID_INSET | QuadData.FLAG_FLORA_SPLAT)) == 0) {
                int m = w1 & 0xFFFF;
                if (m > 0) {
                    return m;
                }
            }
        }
        return 0;
    }

    private static int findFirstPageFluidMat(List<PageNodeEntry> nodes, RollupScratch scratch) {
        if (nodes == null) {
            return 0;
        }
        for (int i = 0; i < nodes.size(); i++) {
            int found = findFluidMatInNode(nodes.get(i), scratch);
            if (found > 0) {
                return found;
            }
        }
        return 0;
    }

    private static int resolveGroupFluidFallbackMat(
            PageNodeEntry[] kids8, PageNodeEntry[] shift0Kids64, int pageFluidFallbackMat, RollupScratch scratch) {
        if (pageFluidFallbackMat > 0) {
            return pageFluidFallbackMat;
        }
        if (shift0Kids64 != null) {
            for (PageNodeEntry c : shift0Kids64) {
                int found = findFluidMatInNode(c, scratch);
                if (found > 0) {
                    return found;
                }
            }
        }
        if (kids8 != null) {
            for (PageNodeEntry c : kids8) {
                int found = findFluidMatInNode(c, scratch);
                if (found > 0) {
                    return found;
                }
            }
        }
        return 0;
    }

    private static int findFluidMatInNode(PageNodeEntry child, RollupScratch scratch) {
        if (child == null) {
            return 0;
        }
        int[] vq = child.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w1 = vq[q + 1];
            if ((w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0) {
                int m = w1 & 0xFFFF;
                if (m > 0) {
                    return m;
                }
            }
        }
        if (child.volumetricSidecar().length == 0
                || !VolumetricSidecar.decodeInto(
                        child.volumetricSidecar(), scratch.scSolid, scratch.scFluid, scratch.scOptMask, scratch.scOptWords)) {
            return 0;
        }
        boolean fine = child.fine1m();
        int[] pal = child.localBiomePalette();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            if ((w0 & QuadData.FLAG_BIOME_TINT) == 0 || (w1 & QuadData.FLAG_FLORA_SPLAT) != 0) {
                continue;
            }
            int dir = (w0 >>> 20) & 0x7;
            if (dir >= 6) {
                continue;
            }
            int biomeIdx = (w1 >>> 24) & 0xFF;
            if (biomeIdx <= 0 || biomeIdx >= pal.length) {
                continue;
            }
            if (biomeIdx <= 0 || biomeIdx >= pal.length || !argbWaterLike(pal[biomeIdx])) {
                continue; // Exclude grass/foliage tints; water tints are blue-dominant.
            }
            int cx = (w0 & 0xF) >>> (fine ? 1 : 0);
            int cy = ((w0 >>> 4) & 0xF) >>> (fine ? 1 : 0);
            int cz = ((w0 >>> 8) & 0xF) >>> (fine ? 1 : 0);
            if (cx < 8 && cy < 8 && cz < 8) {
                long bit = 1L << ((cz << 3) | cx);
                if ((scratch.scFluid[cy] & bit) != 0L && (scratch.scSolid[cy] & scratch.scFluid[cy] & bit) != 0L
                        && isSidecarFluidRoleCell(scratch, cx, cy, cz)) {
                    int m = w1 & 0xFFFF;
                    if (m > 0) {
                        return m;
                    }
                }
            }
        }
        return 0;
    }

    private static int findFluidArgbInNode(PageNodeEntry child, int childFluidMat) {
        if (child == null) {
            return 0xFF3F76E4;
        }
        int[] pal = child.localBiomePalette();
        int[] vq = child.packedVoxelQuads();
        int anyFluidArgb = 0;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            int dir = (w0 >>> 20) & 0x7;
            if (dir >= 6) {
                continue;
            }
            boolean isFluidQuad = (w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0
                    || (childFluidMat > 0 && (w1 & 0xFFFF) == childFluidMat);
            if (!isFluidQuad || (w0 & QuadData.FLAG_BIOME_TINT) == 0) {
                continue;
            }
            int biomeIdx = (w1 >>> 24) & 0xFF;
            if (biomeIdx > 0 && biomeIdx < pal.length) {
                if (dir == 2) {
                    return pal[biomeIdx];
                }
                if (anyFluidArgb == 0) {
                    anyFluidArgb = pal[biomeIdx];
                }
            }
        }
        if (anyFluidArgb != 0) {
            return anyFluidArgb;
        }
        if (pal != null) {
            for (int i = 1; i < pal.length; i++) {
                if (argbWaterLike(pal[i])) {
                    return pal[i];
                }
            }
        }
        return 0xFF3F76E4;
    }

    private static boolean argbWaterLike(int argb) {
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        return b > r && b >= g;
    }

    private static boolean isSidecarFluidRoleCell(RollupScratch scratch, int targetX, int targetY, int targetZ) {
        return sidecarRoleAt(scratch, targetX, targetY, targetZ) == VolumetricSidecar.ROLE_FLUID;
    }

    private static int sidecarRoleAt(RollupScratch scratch, int targetX, int targetY, int targetZ) {
        int bitPos = (targetZ << 3) | targetX;
        long bit = 1L << bitPos;
        if ((scratch.scOptMask[targetY] & bit) == 0L) {
            return -1;
        }
        int wordIdx = 0;
        for (int cy = 0; cy < targetY; cy++) {
            wordIdx += Long.bitCount(scratch.scOptMask[cy]);
        }
        long maskBefore = (bitPos == 0) ? 0L : (scratch.scOptMask[targetY] & (bit - 1L));
        wordIdx += Long.bitCount(maskBefore);
        return VolumetricSidecar.unpackRole4(scratch.scOptWords[wordIdx]);
    }

    private static long extractBottomOccupiedMask64(PageNodeEntry above, RollupScratch scratch) {
        if (above == null) {
            return 0L;
        }
        long mask64 = 0L;
        int fullOp = above.nodeFullOpaque8() & 0xFF;
        if ((fullOp & 0x0F) != 0) {
            for (int b = 0; b < 4; b++) {
                if ((fullOp & (1 << b)) != 0) {
                    int bx = (b & 1) << 2;
                    int bz = ((b >>> 1) & 1) << 2;
                    for (int dz = 0; dz < 4; dz++) {
                        mask64 |= (0xFL << ((bz + dz) << 3) + bx);
                    }
                }
            }
        }
        if (above.volumetricSidecar().length > 0 && VolumetricSidecar.decodeInto(
                above.volumetricSidecar(), scratch.scSolid, scratch.scFluid, scratch.scOptMask, scratch.scOptWords)) {
            mask64 |= scratch.scSolid[0] | scratch.scFluid[0];
        }
        return mask64;
    }

    private static void hydrateChildNodeIntoGrid(
            PageNodeEntry child, int childLod, int gridDim, int groupCleanSolidMat,
            long groupFallbackPacked, int groupFluidFallbackMat,
            long topNeighborBottomMask64, RollupScratch scratch) {
        int totalCells = gridDim * gridDim * gridDim;
        MacroCellAggregator.MacroCellGridSoa grid = scratch.childGrid;
        int cellDim = (gridDim == 16 && child.fine1m()) ? 1 : (1 << childLod);
        grid.reset(childLod, gridDim, cellDim);
        Arrays.fill(scratch.fromSidecar, 0, totalCells, false);
        Arrays.fill(scratch.quadSkyStamped, 0, totalCells, false);
        Arrays.fill(scratch.quadBestDrop, 0, totalCells, Integer.MAX_VALUE);
        Arrays.fill(scratch.quadAuthTop, 0, totalCells, false);

        int entrySky = (child.uniformLight() >>> 4) & 0xF;
        int[] vq = child.packedVoxelQuads();
        int[] pal = child.localBiomePalette();
        int childCleanSolid = findCleanSolidMatInNode(child);
        int childFallbackMat;
        int fallbackTint6;
        int fallbackArgb;
        if (childCleanSolid > 0) {
            childFallbackMat = childCleanSolid;
            fallbackTint6 = 0;
            fallbackArgb = 0xFFFFFFFF;
        } else if (groupCleanSolidMat > 0) {
            childFallbackMat = groupCleanSolidMat;
            fallbackTint6 = 0;
            fallbackArgb = 0xFFFFFFFF;
        } else {
            long packed = findFirstQuadFallbackPacked(child);
            if (packed == 0L) {
                packed = groupFallbackPacked;
            }
            int m = (int) ((packed >>> 32) & 0xFFFFL);
            if (m > 0) {
                childFallbackMat = m;
                boolean tinted = packed < 0L;
                fallbackTint6 = tinted ? 0x3F : 0;
                fallbackArgb = tinted ? (int) packed : 0xFFFFFFFF;
            } else {
                childFallbackMat = 1;
                fallbackTint6 = 0;
                fallbackArgb = 0xFFFFFFFF;
            }
        }
        int childFluidMat = findFluidMatInNode(child, scratch);
        if (childFluidMat <= 0) {
            childFluidMat = groupFluidFallbackMat;
        }
        int childWaterArgb = findFluidArgbInNode(child, childFluidMat);
        boolean downscaleFine1mTo8 = (gridDim == 8 && child.fine1m());
        int defaultFluidTopDrop4 = (gridDim == 8)
                ? findDefaultExposedFluidTopDrop4(child, childFluidMat, downscaleFine1mTo8)
                : 0;
        boolean hasSidecar = child.volumetricSidecar().length > 0 && VolumetricSidecar.decodeInto(
                child.volumetricSidecar(), scratch.scSolid, scratch.scFluid, scratch.scOptMask, scratch.scOptWords);
        boolean hasExactGrid16 = gridDim == 16 && hasSidecar
                && VolumetricSidecar.decodeExactGrid16Masks(
                        child.volumetricSidecar(), scratch.scSolid4096, scratch.scFluid4096);
        long canopyPacked = hasSidecar ? findCanopyFallbackPacked(child, childFluidMat, scratch) : 0L;
        int canopyMat = (int) ((canopyPacked >>> 32) & 0xFFFFL);
        int canopyArgb = canopyMat > 0 ? (int) canopyPacked : 0xFFFFFFFF;

        if (gridDim == 8 && hasSidecar) {
            stampSidecarIntoGrid(
                    grid, gridDim, childFallbackMat, fallbackTint6, fallbackArgb, canopyMat, canopyArgb,
                    childFluidMat, childWaterArgb, defaultFluidTopDrop4, topNeighborBottomMask64, entrySky, scratch);
        } else if (hasExactGrid16) {
            stampExactGrid16IntoGrid(
                    grid, childFallbackMat, fallbackTint6, fallbackArgb, canopyMat, canopyArgb,
                    childFluidMat, childWaterArgb, topNeighborBottomMask64, entrySky, scratch);
        }

        int fullOp = child.nodeFullOpaque8() & 0xFF;
        if (fullOp != 0) {
            int subSize = gridDim >>> 1;
            int subShift = (gridDim == 8) ? 2 : 3;
            int baseFlags = MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_TERRAIN_SOLID;
            for (int b = 0; b < 8; b++) {
                if ((fullOp & (1 << b)) == 0) {
                    continue;
                }
                int sx0 = (b & 1) << subShift;
                int sz0 = ((b >>> 1) & 1) << subShift;
                int sy0 = ((b >>> 2) & 1) << subShift;
                for (int ly = 0; ly < subSize; ly++) {
                    for (int lz = 0; lz < subSize; lz++) {
                        for (int lx = 0; lx < subSize; lx++) {
                            int idx = grid.index(sx0 + lx, sy0 + ly, sz0 + lz);
                            if (grid.flags[idx] == 0) {
                                grid.setUniformMats(idx, childFallbackMat, childFallbackMat, fallbackTint6);
                                grid.setCellMetrics(idx, baseFlags, fallbackArgb, fallbackArgb, fallbackArgb,
                                        3, 0, 0, 0, 1.0f, 0.0f, 1.0f, 1.0f,
                                        1.0f, 1.0f, 1.0f, 1.0f, 0.0f);
                            }
                        }
                    }
                }
            }
        }

        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            int dir = (w0 >>> 20) & 0x7;
            if (dir >= 6) {
                continue;
            }
            int cx0 = w0 & 0xF;
            int cy0 = (w0 >>> 4) & 0xF;
            int cz0 = (w0 >>> 8) & 0xF;
            int w = ((w0 >>> 12) & 0xF) + 1;
            int h = ((w0 >>> 16) & 0xF) + 1;
            int matId = w1 & 0xFFFF;
            boolean biomeTint = (w0 & QuadData.FLAG_BIOME_TINT) != 0;
            boolean floraSplat = (w1 & QuadData.FLAG_FLORA_SPLAT) != 0 && dir == 2;
            int topDrop4 = (w1 >>> QuadData.TOP_DROP4_SHIFT) & QuadData.TOP_DROP4_MASK;
            boolean isFluidInset = (w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0;
            boolean isFluidMat = isFluidInset || (childFluidMat > 0 && matId == childFluidMat);
            int porosityAo = (w1 >>> QuadData.POROSITY_AO2_SHIFT) & QuadData.POROSITY_AO2_MASK;
            int emit = QuadData.unpackMacroBlk4(w0);
            int sky4 = QuadData.unpackMacroSky4(w0);
            int biomeIdx = (w1 >>> 24) & 0xFF;
            int argb = (biomeIdx > 0 && biomeIdx < pal.length) ? pal[biomeIdx] : 0xFFFFFFFF;
            int spanX = (dir == 0 || dir == 1) ? 1 : w;
            int spanY = (dir == 2 || dir == 3) ? 1 : h;
            int spanZ = (dir == 0 || dir == 1) ? w : ((dir == 2 || dir == 3) ? h : 1);
            int qMinX = downscaleFine1mTo8 ? (cx0 >>> 1) : cx0;
            int qMinY = downscaleFine1mTo8 ? (cy0 >>> 1) : cy0;
            int qMinZ = downscaleFine1mTo8 ? (cz0 >>> 1) : cz0;
            int maxX = downscaleFine1mTo8
                    ? Math.min(gridDim, ((cx0 + spanX - 1) >>> 1) + 1)
                    : Math.min(gridDim, cx0 + spanX);
            int maxY = downscaleFine1mTo8
                    ? Math.min(gridDim, ((cy0 + spanY - 1) >>> 1) + 1)
                    : Math.min(gridDim, cy0 + spanY);
            int maxZ = downscaleFine1mTo8
                    ? Math.min(gridDim, ((cz0 + spanZ - 1) >>> 1) + 1)
                    : Math.min(gridDim, cz0 + spanZ);
            for (int cy = qMinY; cy < maxY; cy++) {
                int effTopDrop4 = topDrop4;
                if (downscaleFine1mTo8) {
                    int topCell1m = Math.min(cy0 + spanY - 1, (cy << 1) + 1);
                    int lowerHalfOffset = ((topCell1m & 1) == 0) ? 8 : 0;
                    effTopDrop4 = Math.min(15, lowerHalfOffset + (topDrop4 >>> 1));
                }
                for (int cz = qMinZ; cz < maxZ; cz++) {
                    for (int cx = qMinX; cx < maxX; cx++) {
                        int idx = grid.index(cx, cy, cz);
                        boolean cellIsFluid = isFluidMat || (scratch.fromSidecar[idx] && grid.isFluid(idx)
                                && biomeTint && argbWaterLike(argb) && !floraSplat);
                        stampHydratedQuadCell(grid, scratch, idx, dir, matId, argb,
                                biomeTint, floraSplat, cellIsFluid, isFluidInset, effTopDrop4, porosityAo, emit, sky4);
                    }
                }
            }
        }
        if (gridDim == 16 && hasSidecar && !hasExactGrid16) {
            stampSidecarIntoGrid(
                    grid, gridDim, childFallbackMat, fallbackTint6, fallbackArgb, canopyMat, canopyArgb,
                    childFluidMat, childWaterArgb, 0, 0L, entrySky, scratch);
        }
    }

    private static void populateFoldedOuterExposedMask(int[] packedVoxelQuads, long[] exposedOuterMask6) {
        Arrays.fill(exposedOuterMask6, 0L);
        for (int q = 0; q + 1 < packedVoxelQuads.length; q += 2) {
            int w0 = packedVoxelQuads[q];
            int dir = (w0 >>> 20) & 0x7;
            if (dir >= 6) {
                continue;
            }
            int cx0 = w0 & 0xF;
            int cy0 = (w0 >>> 4) & 0xF;
            int cz0 = (w0 >>> 8) & 0xF;
            boolean onOuter2mSlice = switch (dir) {
                case 0 -> (cx0 >>> 1) == 7;
                case 1 -> (cx0 >>> 1) == 0;
                case 2 -> (cy0 >>> 1) == 7;
                case 3 -> (cy0 >>> 1) == 0;
                case 4 -> (cz0 >>> 1) == 7;
                case 5 -> (cz0 >>> 1) == 0;
                default -> false;
            };
            if (!onOuter2mSlice) {
                continue;
            }
            int w = ((w0 >>> 12) & 0xF) + 1;
            int h = ((w0 >>> 16) & 0xF) + 1;
            int u0 = (dir < 2) ? cz0 : cx0;
            int v0 = (dir == 2 || dir == 3) ? cz0 : cy0;
            int u2Min = u0 >>> 1;
            int u2Max = Math.min(7, (u0 + w - 1) >>> 1);
            int v2Min = v0 >>> 1;
            int v2Max = Math.min(7, (v0 + h - 1) >>> 1);
            long mask = exposedOuterMask6[dir];
            for (int v2 = v2Min; v2 <= v2Max; v2++) {
                int rowShift = v2 << 3;
                for (int u2 = u2Min; u2 <= u2Max; u2++) {
                    mask |= 1L << (rowShift | u2);
                }
            }
            exposedOuterMask6[dir] = mask;
        }
    }

    private static boolean isFoldedOuterFaceOccluded(long[] exposedOuterMask6, int dir, int x, int y, int z) {
        if (dir < 0 || dir >= 6) {
            return false;
        }
        int u2 = (dir < 2) ? z : x;
        int v2 = (dir == 2 || dir == 3) ? z : y;
        if (u2 < 0 || u2 >= 8 || v2 < 0 || v2 >= 8) {
            return true;
        }
        return ((exposedOuterMask6[dir] >>> ((v2 << 3) | u2)) & 1L) == 0L;
    }

    private static int findDefaultExposedFluidTopDrop4(
            PageNodeEntry child, int childFluidMat, boolean downscaleFine1mTo8) {
        if (child == null) {
            return 0;
        }
        int[] vq = child.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            int dir = (w0 >>> 20) & 0x7;
            if (dir != 2) {
                continue;
            }
            boolean isFluidQuad = (w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0
                    || (childFluidMat > 0 && (w1 & 0xFFFF) == childFluidMat);
            if (!isFluidQuad) {
                continue;
            }
            int topDrop4 = (w1 >>> QuadData.TOP_DROP4_SHIFT) & QuadData.TOP_DROP4_MASK;
            if (!downscaleFine1mTo8) {
                return topDrop4;
            }
            int cy0 = (w0 >>> 4) & 0xF;
            int lowerHalfOffset = ((cy0 & 1) == 0) ? 8 : 0;
            return Math.min(15, lowerHalfOffset + (topDrop4 >>> 1));
        }
        return 0;
    }

    private static void stampExactGrid16IntoGrid(
            MacroCellAggregator.MacroCellGridSoa grid, int fallbackMat, int fallbackTint6, int fallbackArgb,
            int canopyMat, int canopyArgb, int fluidFallbackMat, int waterArgb,
            long topNeighborBottomMask64, int entrySky, RollupScratch scratch) {
        long[] opt8 = scratch.scOptMask;
        int[] optWords = scratch.scOptWords;
        int[] optByCell = scratch.scOptByCell512;
        int wordCursor = 0;
        for (int py = 0; py < 8; py++) {
            int yBase = py << 6;
            long om = opt8[py];
            for (int pz = 0; pz < 8; pz++) {
                int zBase = yBase | (pz << 3);
                for (int px = 0; px < 8; px++) {
                    int bitPos = (pz << 3) | px;
                    optByCell[zBase | px] = ((om & (1L << bitPos)) != 0L)
                            ? optWords[wordCursor++]
                            : VolumetricSidecar.DEFAULT_FULL_SOLID_WORD;
                }
            }
        }
        long[] solid4096 = scratch.scSolid4096;
        long[] fluid4096 = scratch.scFluid4096;
        for (int cy = 0; cy < 16; cy++) {
            int pyBase = (cy >>> 1) << 6;
            for (int cz = 0; cz < 16; cz++) {
                int wIdx = (cy << 2) | (cz >>> 2);
                long sWord = solid4096[wIdx];
                long fWord = fluid4096[wIdx];
                if ((sWord | fWord) == 0L) {
                    continue;
                }
                int zShift = (cz & 3) << 4;
                int pzBase = pyBase | ((cz >>> 1) << 3);
                long aboveOccWord = (cy < 15)
                        ? (solid4096[((cy + 1) << 2) | (cz >>> 2)] | fluid4096[((cy + 1) << 2) | (cz >>> 2)])
                        : 0L;
                for (int cx = 0; cx < 16; cx++) {
                    long bit16 = 1L << (zShift | cx);
                    boolean isSolid = (sWord & bit16) != 0L;
                    boolean isFluid = (fWord & bit16) != 0L;
                    if (!isSolid && !isFluid) {
                        continue;
                    }
                    int word = optByCell[pzBase | (cx >>> 1)];
                    int role = VolumetricSidecar.unpackRole4(word);
                    int emit = VolumetricSidecar.unpackSelfEmit4(word);
                    int halo = VolumetricSidecar.unpackHaloBlk4(word);
                    int flags = MacroCellAggregator.FLAG_SOLID;
                    boolean fluidCell = isFluid;
                    boolean exposedWater = false;
                    if (fluidCell) {
                        flags |= MacroCellAggregator.FLAG_FLUID | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID;
                        if (cy < 15) {
                            exposedWater = (aboveOccWord & bit16) == 0L;
                        } else {
                            long topBit64 = 1L << (((cz >>> 1) << 3) | (cx >>> 1));
                            exposedWater = (topNeighborBottomMask64 & topBit64) == 0L;
                        }
                        if (exposedWater) {
                            flags |= MacroCellAggregator.FLAG_EXPOSED_WATER_TOP | MacroCellAggregator.FLAG_FLUID_INSET;
                        }
                    } else if (role == VolumetricSidecar.ROLE_GLASS) {
                        flags |= MacroCellAggregator.FLAG_STRUCTURE | MacroCellAggregator.FLAG_GLASS;
                    } else if (role == VolumetricSidecar.ROLE_CANOPY) {
                        flags |= MacroCellAggregator.FLAG_CANOPY;
                    } else if (role == VolumetricSidecar.ROLE_STRUCTURE) {
                        flags |= MacroCellAggregator.FLAG_STRUCTURE;
                    } else {
                        flags |= MacroCellAggregator.FLAG_TERRAIN_SOLID
                                | (role == VolumetricSidecar.ROLE_FLORA ? MacroCellAggregator.FLAG_FLORA_SPLATTED : 0);
                    }
                    float ax = VolumetricSidecar.unpackAlphaX4(word) / 15.0f;
                    float ay = VolumetricSidecar.unpackAlphaY4(word) / 15.0f;
                    float az = VolumetricSidecar.unpackAlphaZ4(word) / 15.0f;
                    float fill = VolumetricSidecar.unpackSigmaOrFill4(word) / 15.0f;
                    int effHalo = Math.max(emit, halo);
                    float sv = exposedWater ? (entrySky / 15.0f) : 0.0f;
                    float sigma = (role == VolumetricSidecar.ROLE_CANOPY) ? (float) -Math.log(Math.max(0.05, 1.0 - ay)) : 0f;
                    int cellMat = resolveSidecarCellMat(fluidCell, role, fallbackMat, canopyMat, fluidFallbackMat);
                    int tint6 = resolveSidecarCellTint6(fluidCell, role, fallbackTint6, canopyMat);
                    int argb = resolveSidecarCellArgb(fluidCell, role, fallbackArgb, canopyMat, canopyArgb, waterArgb);
                    int cluster = emit >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD ? 1 : 0;
                    int idx = grid.index(cx, cy, cz);
                    grid.setUniformMats(idx, cellMat, cellMat, tint6);
                    grid.setCellMetrics(idx, flags, argb, argb, argb, fluidCell ? 0 : 3, emit, effHalo, cluster, 0,
                            exposedWater ? entrySky : 0, Math.max(fill, Math.max(ax, Math.max(ay, az))),
                            sv, fluidCell ? MacroCellAggregator.DEFAULT_FLUID_ALPHA : 0f, fluidCell ? 0.72f : 0f, ax, ay, az, fill, sigma);
                    scratch.fromSidecar[idx] = true;
                }
            }
        }
    }

    private static int resolveSidecarCellMat(
            boolean fluidCell, int role, int fallbackMat, int canopyMat, int fluidFallbackMat) {
        if (fluidCell) {
            return fluidFallbackMat > 0 ? fluidFallbackMat : fallbackMat;
        }
        return (role == VolumetricSidecar.ROLE_CANOPY && canopyMat > 0) ? canopyMat : fallbackMat;
    }

    private static int resolveSidecarCellTint6(boolean fluidCell, int role, int fallbackTint6, int canopyMat) {
        if (fluidCell || (role == VolumetricSidecar.ROLE_CANOPY && canopyMat > 0)) {
            return 0x3F;
        }
        return fallbackTint6;
    }

    private static int resolveSidecarCellArgb(
            boolean fluidCell, int role, int fallbackArgb, int canopyMat, int canopyArgb, int waterArgb) {
        if (fluidCell) {
            return waterArgb;
        }
        return (role == VolumetricSidecar.ROLE_CANOPY && canopyMat > 0) ? canopyArgb : fallbackArgb;
    }

    static void hydrateGridFromSidecar(
            byte[] sidecarBytes, MacroCellAggregator.MacroCellGridSoa grid, int fallbackMat, int waterArgb) {
        RollupScratch scratch = ROLLUP_SCRATCH.get();
        Arrays.fill(scratch.scSolid, 0L);
        Arrays.fill(scratch.scFluid, 0L);
        Arrays.fill(scratch.scOptMask, 0L);
        Arrays.fill(scratch.fromSidecar, 0, Math.min(scratch.fromSidecar.length, grid.cellsPerAxis * grid.cellsPerAxis * grid.cellsPerAxis), false);
        if (sidecarBytes == null || sidecarBytes.length == 0
                || !VolumetricSidecar.decodeInto(sidecarBytes, scratch.scSolid, scratch.scFluid, scratch.scOptMask, scratch.scOptWords)) {
            return;
        }
        stampSidecarIntoGrid(
                grid, grid.cellsPerAxis, fallbackMat, 0, 0xFFFFFFFF, 0, 0xFFFFFFFF,
                fallbackMat, waterArgb, 0, 0L, 0, scratch);
    }

    private static void stampSidecarIntoGrid(
            MacroCellAggregator.MacroCellGridSoa grid, int gridDim, int fallbackMat, int fallbackTint6,
            int fallbackArgb, int canopyMat, int canopyArgb, int fluidFallbackMat, int waterArgb,
            int defaultFluidTopDrop4, long topNeighborBottomMask64, int entrySky, RollupScratch scratch) {
        long[] solid8 = scratch.scSolid;
        long[] fluid8 = scratch.scFluid;
        long[] opt8 = scratch.scOptMask;
        int[] optWords = scratch.scOptWords;
        int wordCursor = 0;
        for (int cy = 0; cy < 8; cy++) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    int bitPos = (cz << 3) | cx;
                    long bit = 1L << bitPos;
                    boolean hasOpt = (opt8[cy] & bit) != 0L;
                    int word = hasOpt ? optWords[wordCursor++] : VolumetricSidecar.DEFAULT_FULL_SOLID_WORD;
                    boolean isSolid = (solid8[cy] & bit) != 0L;
                    boolean isFluid = (fluid8[cy] & bit) != 0L;
                    int role = VolumetricSidecar.unpackRole4(word);
                    int emit = VolumetricSidecar.unpackSelfEmit4(word);
                    int halo = VolumetricSidecar.unpackHaloBlk4(word);
                    if (!isSolid && !isFluid
                            && emit < MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD) {
                        continue;
                    }
                    int flags = MacroCellAggregator.FLAG_SOLID;
                    boolean exposedWater = false;
                    boolean fluidCell = isFluid || role == VolumetricSidecar.ROLE_FLUID;
                    if (fluidCell) {
                        flags |= MacroCellAggregator.FLAG_FLUID | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID;
                        exposedWater = (cy == 7)
                                ? ((topNeighborBottomMask64 & bit) == 0L)
                                : (((solid8[cy + 1] | fluid8[cy + 1]) & bit) == 0L);
                        if (exposedWater) {
                            flags |= MacroCellAggregator.FLAG_EXPOSED_WATER_TOP | MacroCellAggregator.FLAG_FLUID_INSET;
                        }
                    } else if (role == VolumetricSidecar.ROLE_GLASS) {
                        flags |= MacroCellAggregator.FLAG_STRUCTURE | MacroCellAggregator.FLAG_GLASS;
                    } else if (role == VolumetricSidecar.ROLE_CANOPY) {
                        flags |= MacroCellAggregator.FLAG_CANOPY;
                    } else if (role == VolumetricSidecar.ROLE_STRUCTURE) {
                        flags |= MacroCellAggregator.FLAG_STRUCTURE;
                    } else {
                        flags |= MacroCellAggregator.FLAG_TERRAIN_SOLID
                                | (role == VolumetricSidecar.ROLE_FLORA ? MacroCellAggregator.FLAG_FLORA_SPLATTED : 0);
                    }
                    float ax = VolumetricSidecar.unpackAlphaX4(word) / 15.0f;
                    float ay = VolumetricSidecar.unpackAlphaY4(word) / 15.0f;
                    float az = VolumetricSidecar.unpackAlphaZ4(word) / 15.0f;
                    float fill = VolumetricSidecar.unpackSigmaOrFill4(word) / 15.0f;
                    int effHalo = Math.max(emit, halo);
                    float sv = exposedWater ? (entrySky / 15.0f) : 0.0f;
                    float sigma = (role == VolumetricSidecar.ROLE_CANOPY) ? (float) -Math.log(Math.max(0.05, 1.0 - ay)) : 0f;
                    int cellMat = resolveSidecarCellMat(fluidCell, role, fallbackMat, canopyMat, fluidFallbackMat);
                    int tint6 = resolveSidecarCellTint6(fluidCell, role, fallbackTint6, canopyMat);
                    int argb = resolveSidecarCellArgb(fluidCell, role, fallbackArgb, canopyMat, canopyArgb, waterArgb);
                    int cluster = emit >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD ? 1 : 0;
                    if (gridDim == 8) {
                        int idx = grid.index(cx, cy, cz);
                        int sidecarDrop4 = (fluidCell && exposedWater) ? defaultFluidTopDrop4 : 0;
                        grid.setUniformMats(idx, cellMat, cellMat, tint6);
                        grid.setCellMetrics(idx, flags, argb, argb, argb, fluidCell ? 0 : 3, emit, effHalo, cluster,
                                sidecarDrop4, exposedWater ? entrySky : 0, Math.max(fill, Math.max(ax, Math.max(ay, az))),
                                sv, fluidCell ? MacroCellAggregator.DEFAULT_FLUID_ALPHA : 0f, fluidCell ? 0.72f : 0f, ax, ay, az, fill, sigma);
                        scratch.fromSidecar[idx] = true;
                    } else {
                        int bx = cx << 1;
                        int by = cy << 1;
                        int bz = cz << 1;
                        for (int dy = 0; dy < 2; dy++) {
                            for (int dz = 0; dz < 2; dz++) {
                                for (int dx = 0; dx < 2; dx++) {
                                    int idx = grid.index(bx + dx, by + dy, bz + dz);
                                    if (grid.flags[idx] != 0) {
                                        grid.alphaX[idx] = ax;
                                        grid.alphaY[idx] = ay;
                                        grid.alphaZ[idx] = az;
                                        grid.volumeFill[idx] = fill;
                                        grid.sigmaTotal[idx] = sigma;
                                        grid.haloBlkLight[idx] = (byte) Math.max(grid.haloBlkLight[idx] & 0xF, effHalo);
                                        if (effHalo > grid.maxHaloBlkLight) {
                                            grid.maxHaloBlkLight = effHalo;
                                        }
                                        grid.flags[idx] |= (short) (flags & (MacroCellAggregator.FLAG_STRUCTURE
                                                | MacroCellAggregator.FLAG_GLASS | MacroCellAggregator.FLAG_CANOPY));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private static void stampHydratedQuadCell(
            MacroCellAggregator.MacroCellGridSoa grid, RollupScratch scratch, int idx,
            int dir, int matId, int argb, boolean biomeTint, boolean floraSplat,
            boolean isFluid, boolean isFluidInset, int topDrop4, int porosityAo, int emit, int sky4) {
        float skyVis = sky4 / 15.0f;
        int roleMask = isFluid
                ? (MacroCellAggregator.FLAG_FLUID | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                        | (isFluidInset
                                ? (MacroCellAggregator.FLAG_EXPOSED_WATER_TOP | MacroCellAggregator.FLAG_FLUID_INSET)
                                : 0))
                : MacroCellAggregator.FLAG_TERRAIN_SOLID;
        int dropScore = (topDrop4 << 1) + (isFluid ? 1 : 0);
        int prevFlags = grid.flags[idx];
        boolean hasSidecarVol = scratch.fromSidecar[idx];
        if (prevFlags == 0) {
            int f = MacroCellAggregator.FLAG_SOLID | roleMask | (floraSplat ? MacroCellAggregator.FLAG_FLORA_SPLATTED : 0);
            if (isFluid) {
                grid.setUniformMats(idx, matId, matId, biomeTint ? 0x3F : 0);
            } else {
                grid.setUniformMats(idx, 0, 0, 0);
                grid.setFaceMat(idx, dir, matId);
                grid.setFaceTinted(idx, dir, biomeTint);
            }
            grid.setFaceQuadStamped(idx, dir);
            grid.setCellMetrics(idx, f, argb, argb, argb, porosityAo, emit, topDrop4,
                    isFluid ? sky4 : 0, 1.0f, skyVis,
                    isFluid ? MacroCellAggregator.DEFAULT_FLUID_ALPHA : 0f, isFluid ? 0.72f : 0f, 1.0f, 1.0f, 1.0f, 1.0f, 0.0f);
            grid.recordFaceSky4(idx, dir, sky4);
            scratch.quadBestDrop[idx] = dropScore;
            scratch.quadAuthTop[idx] = (dir == 2);
            scratch.quadSkyStamped[idx] = true;
            return;
        }
        int preserveFlags = hasSidecarVol
                ? (prevFlags & (MacroCellAggregator.FLAG_STRUCTURE | MacroCellAggregator.FLAG_GLASS | MacroCellAggregator.FLAG_CANOPY))
                : 0;
        boolean prevIsFluid = (prevFlags & MacroCellAggregator.FLAG_FLUID) != 0;
        if (dir == 2) {
            boolean replaceTop = !scratch.quadAuthTop[idx]
                    || dropScore < scratch.quadBestDrop[idx]
                    || (dropScore == scratch.quadBestDrop[idx] && prevIsFluid && !isFluid);
            if (replaceTop) {
                if (isFluid) {
                    if (!scratch.quadAuthTop[idx] && scratch.quadBestDrop[idx] == Integer.MAX_VALUE) {
                        grid.setUniformMats(idx, matId, matId, biomeTint ? 0x3F : 0);
                    } else {
                        grid.setFaceMat(idx, 2, matId);
                        grid.setFaceTinted(idx, 2, biomeTint);
                        if (biomeTint) {
                            for (int sd = 0; sd < 6; sd++) {
                                if (sd != 2 && sd != 3) {
                                    grid.setFaceMat(idx, sd, matId);
                                    grid.setFaceTinted(idx, sd, true);
                                }
                            }
                        }
                    }
                    if (biomeTint) {
                        grid.sideArgb[idx] = argb;
                    }
                } else {
                    grid.setFaceMat(idx, 2, matId);
                    grid.setFaceTinted(idx, 2, biomeTint);
                }
                grid.setFaceQuadStamped(idx, 2);
                int cleared = prevFlags & ~(MacroCellAggregator.FLAG_FLUID | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                        | MacroCellAggregator.FLAG_FLUID_INSET | MacroCellAggregator.FLAG_EXPOSED_WATER_TOP
                        | MacroCellAggregator.FLAG_TERRAIN_SOLID | MacroCellAggregator.FLAG_FLORA_SPLATTED);
                grid.flags[idx] = (short) (cleared | preserveFlags | roleMask
                        | (floraSplat ? MacroCellAggregator.FLAG_FLORA_SPLATTED : 0));
                if (!biomeTint || !isWhiteRgb(argb) || isWhiteRgb(grid.topArgb[idx])) {
                    grid.topArgb[idx] = argb;
                }
                grid.topDrop4[idx] = (byte) (topDrop4 & 0xF);
                grid.porosityAo[idx] = (byte) (porosityAo & 0xFF);
                if (isFluid) {
                    grid.exposedWaterTopSky[idx] = (byte) sky4;
                }
                scratch.quadBestDrop[idx] = dropScore;
                scratch.quadAuthTop[idx] = true;
            }
        } else {
            if (!isFluid || prevIsFluid) {
                if (isFluid && !scratch.quadAuthTop[idx] && scratch.quadBestDrop[idx] == Integer.MAX_VALUE) {
                    grid.setUniformMats(idx, matId, matId, biomeTint ? 0x3F : 0);
                } else {
                    grid.setFaceMat(idx, dir, matId);
                    grid.setFaceTinted(idx, dir, biomeTint);
                }
                grid.setFaceQuadStamped(idx, dir);
                if (biomeTint) {
                    if (!isWhiteRgb(argb) || isWhiteRgb(grid.sideArgb[idx])) {
                        grid.sideArgb[idx] = argb;
                    }
                    if (!isWhiteRgb(argb) && isWhiteRgb(grid.topArgb[idx])) {
                        grid.topArgb[idx] = argb;
                    }
                } else if (dir != 3 && (grid.faceTintMask(idx) & 0b111011) == 0) {
                    grid.sideArgb[idx] = argb;
                }
            }
            boolean prevExposedWater = prevIsFluid && (prevFlags & MacroCellAggregator.FLAG_EXPOSED_WATER_TOP) != 0;
            if (!scratch.quadAuthTop[idx] && dropScore < scratch.quadBestDrop[idx]
                    && !(prevExposedWater && !isFluid)) {
                int cleared = (grid.flags[idx] & 0xFFFF) & ~(MacroCellAggregator.FLAG_FLUID
                        | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID | MacroCellAggregator.FLAG_FLUID_INSET
                        | MacroCellAggregator.FLAG_EXPOSED_WATER_TOP | MacroCellAggregator.FLAG_TERRAIN_SOLID);
                grid.flags[idx] = (short) (cleared | preserveFlags | roleMask);
                grid.topDrop4[idx] = (byte) (topDrop4 & 0xF);
                scratch.quadBestDrop[idx] = dropScore;
            }
            if (!scratch.quadAuthTop[idx]) {
                grid.porosityAo[idx] = (byte) Math.max(grid.porosityAo[idx] & 0xFF, porosityAo);
            }
        }
        grid.recordFaceSky4(idx, dir, sky4);
        grid.emittedLight[idx] = (byte) Math.max(grid.emittedLight[idx] & 0xFF, emit);
        if (!scratch.quadSkyStamped[idx]) {
            grid.skyVis[idx] = skyVis;
            scratch.quadSkyStamped[idx] = true;
        } else {
            grid.skyVis[idx] = Math.max(grid.skyVis[idx], skyVis);
        }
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
        int lod2P3MinCode = MacroCard16.encodeSurvivalDistMeters(520.0f);
        int lod2P3MaxCode = MacroCard16.encodeSurvivalDistMeters(MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS);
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
                        continue; // Drop short-range oddPitch P3; carry <= 48 stratified evenPitch P3 to LOD 2.
                    }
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
        if (targetLod == 2 && stitched > 0) {
            int[] p3Bounded = MacroCard16.filterLod2P3Cards(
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
                outIdx += MacroCard16.selectStratifiedP3Cards(merged, stitched, prioCounts[p], 0, out, outIdx);
                continue;
            }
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
