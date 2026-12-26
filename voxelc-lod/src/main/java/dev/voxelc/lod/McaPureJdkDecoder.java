package dev.voxelc.lod;

import dev.voxelc.lod.ir.SectionVisualIR;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Pure-JDK Anvil {@code .mca} region &amp; binary NBT decoder synthesizing {@code LOD 1..4} {@link
 * VclodV5Codec.PageNodeEntry} batches (including {@code LOD 1..2} {@link MacroCard16} proxies
 * directly from {@link BakeDictionaryCodec.BakedDictionary}, zero {@code net.minecraft.*}, zero
 * {@code java.nio.file} disk I/O in {@code voxelc-core} — Track {@code U3} {@code FR-5}).
 *
 * <p>Torn-read safety guarantees:
 *
 * <ul>
 *   <li>Verifies chunk {@code xPos} / {@code zPos} against expected {@code (regionX * 32 + lx,
 *       regionZ * 32 + lz)};
 *   <li>Survives truncated/overlapping sectors, invalid compression types, corrupt zlib/gzip
 *       streams, and malformed NBT payloads cleanly without throwing or aborting the region;
 *   <li>Filters {@code DataVersion < minDataVersion} (default {@value #DEFAULT_MIN_DATA_VERSION},
 *       MC 1.18+ modern {@code sections[]} schema) so un-upgraded legacy chunks are skipped for
 *       live backfill.
 * </ul>
 */
public final class McaPureJdkDecoder {

    /**
     * Number of chunks per {@code .mca} region axis ({@code 32×32 = 1024} chunks = {@code 512 m}).
     */
    public static final int REGION_CHUNKS_PER_AXIS = 32;

    /** Sector size in bytes ({@code 4 KiB}). */
    public static final int SECTOR_BYTES = 4096;

    /** Minimum {@code .mca} header size ({@code 8 KiB}: 4 KiB locations + 4 KiB timestamps). */
    public static final int HEADER_BYTES = SECTOR_BYTES * 2;

    /**
     * Default minimum supported Minecraft {@code DataVersion} (1.18+ modern 3D {@code sections[]}).
     */
    public static final int DEFAULT_MIN_DATA_VERSION = 2860;

    private static final int TAG_END = 0;
    private static final int TAG_BYTE = 1;
    private static final int TAG_SHORT = 2;
    private static final int TAG_INT = 3;
    private static final int TAG_LONG = 4;
    private static final int TAG_FLOAT = 5;
    private static final int TAG_DOUBLE = 6;
    private static final int TAG_BYTE_ARRAY = 7;
    private static final int TAG_STRING = 8;
    private static final int TAG_LIST = 9;
    private static final int TAG_COMPOUND = 10;
    private static final int TAG_INT_ARRAY = 11;
    private static final int TAG_LONG_ARRAY = 12;

    private static final int MAX_DECOMPRESSED_CHUNK_BYTES = 8 * 1024 * 1024;
    private static final int MAX_NBT_DEPTH = 32;

    private McaPureJdkDecoder() {}

    /** Per-region decode telemetry returned alongside baked {@code 256 m} page node lists. */
    public record RegionDecodeStats(
            int decodedChunks,
            int skippedEmptyChunks,
            int skippedLegacyChunks,
            int skippedCorruptChunks,
            int emittedLod1Sections) {}

    /**
     * Complete result of decoding one {@code 512 m} {@code .mca} region into {@code 256 m} {@code
     * LOD 1} pages.
     */
    public record RegionBakeResult(
            int regionX,
            int regionZ,
            Map<Long, List<VclodV5Codec.PageNodeEntry>> lod1PagesByPageKey,
            RegionDecodeStats stats,
            Map<Long, List<VclodV5Codec.PageBeacon>> lod1BeaconsByPageKey) {
        public RegionBakeResult {
            lod1BeaconsByPageKey = lod1BeaconsByPageKey != null ? lod1BeaconsByPageKey : Map.of();
        }

        public RegionBakeResult(
                int regionX,
                int regionZ,
                Map<Long, List<VclodV5Codec.PageNodeEntry>> lod1PagesByPageKey,
                RegionDecodeStats stats) {
            this(regionX, regionZ, lod1PagesByPageKey, stats, Map.of());
        }
    }

    /**
     * Decodes a raw {@code .mca} region byte array into {@code 256 m} {@code LOD 1} {@link
     * VclodV5Codec.PageNodeEntry} lists (including {@link MacroCard16} proxies) using {@link
     * #DEFAULT_MIN_DATA_VERSION}.
     */
    public static RegionBakeResult decodeRegionToLod1Pages(
            int regionX,
            int regionZ,
            byte[] mcaBytes,
            BakeDictionaryCodec.BakedDictionary dictionary,
            boolean hasSkyLight) {
        return decodeRegionToLod1Pages(
                regionX, regionZ, mcaBytes, dictionary, hasSkyLight, DEFAULT_MIN_DATA_VERSION);
    }

    /** Decodes a raw {@code .mca} byte array with an explicit {@code minDataVersion} filter. */
    public static RegionBakeResult decodeRegionToLod1Pages(
            int regionX,
            int regionZ,
            byte[] mcaBytes,
            BakeDictionaryCodec.BakedDictionary dictionary,
            boolean hasSkyLight,
            int minDataVersion) {
        return decodeRegionToLod1Pages(
                regionX, regionZ, mcaBytes, dictionary, hasSkyLight, minDataVersion, null);
    }

    /**
     * Predicate gating bounded {@code fine1m} baking per chunk column during {@code .mca} decoding.
     */
    @FunctionalInterface
    public interface Fine1mChunkPredicate {
        boolean allowFine1m(int chunkX, int chunkZ);
    }

    /**
     * Decodes a raw {@code .mca} byte array with optional bounded {@code fine1m} chunk eligibility
     * predicate.
     */
    public static RegionBakeResult decodeRegionToLod1Pages(
            int regionX,
            int regionZ,
            byte[] mcaBytes,
            BakeDictionaryCodec.BakedDictionary dictionary,
            boolean hasSkyLight,
            int minDataVersion,
            Fine1mChunkPredicate fine1mPredicate) {
        Objects.requireNonNull(dictionary, "dictionary");
        if (mcaBytes == null || mcaBytes.length < HEADER_BYTES) {
            return new RegionBakeResult(
                    regionX,
                    regionZ,
                    Map.of(),
                    new RegionDecodeStats(
                            0, 0, 0, mcaBytes == null || mcaBytes.length == 0 ? 0 : 1, 0));
        }

        ByteBuffer hdr = ByteBuffer.wrap(mcaBytes, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        Map<Long, List<VclodV5Codec.PageNodeEntry>> pages = new LinkedHashMap<>();
        Map<Long, List<VclodV5Codec.PageBeacon>> beaconsByPage = new LinkedHashMap<>();
        CanonicalColumnSectionCarrier.ColumnOpticalState opticalState =
                new CanonicalColumnSectionCarrier.ColumnOpticalState();
        SectionVisualIR irScratch = new SectionVisualIR();
        BlockStateDescriptorTable descriptors = dictionary.toDescriptorTable();
        int[] biomeTint3 = new int[3];

        int[] statsCounters =
                new int[4]; // [decodedChunks, skippedEmpty, skippedLegacy, skippedCorrupt]
        int emittedLod1 = 0;

        DecodedChunk[] prevRow = null;
        DecodedChunk[] currRow =
                decodeChunkRow(
                        regionX,
                        regionZ,
                        0,
                        mcaBytes,
                        hdr,
                        dictionary,
                        hasSkyLight,
                        minDataVersion,
                        statsCounters);
        DecodedChunk[] nextRow =
                decodeChunkRow(
                        regionX,
                        regionZ,
                        1,
                        mcaBytes,
                        hdr,
                        dictionary,
                        hasSkyLight,
                        minDataVersion,
                        statsCounters);

        for (int lz = 0; lz < REGION_CHUNKS_PER_AXIS; lz++) {
            for (int lx = 0; lx < REGION_CHUNKS_PER_AXIS; lx++) {
                DecodedChunk cur = currRow[lx];
                if (cur == null) {
                    continue;
                }
                DecodedChunk east = (lx + 1 < REGION_CHUNKS_PER_AXIS) ? currRow[lx + 1] : null;
                DecodedChunk west = (lx > 0) ? currRow[lx - 1] : null;
                DecodedChunk south = (nextRow != null) ? nextRow[lx] : null;
                DecodedChunk north = (prevRow != null) ? prevRow[lx] : null;
                boolean allowFine1m =
                        fine1mPredicate != null && fine1mPredicate.allowFine1m(cur.cx(), cur.cz());
                emittedLod1 +=
                        bakeChunkSections(
                                cur,
                                east,
                                west,
                                south,
                                north,
                                dictionary,
                                descriptors,
                                opticalState,
                                irScratch,
                                biomeTint3,
                                hasSkyLight,
                                pages,
                                beaconsByPage,
                                allowFine1m);
            }
            prevRow = currRow;
            currRow = nextRow;
            nextRow =
                    (lz + 2 < REGION_CHUNKS_PER_AXIS)
                            ? decodeChunkRow(
                                    regionX,
                                    regionZ,
                                    lz + 2,
                                    mcaBytes,
                                    hdr,
                                    dictionary,
                                    hasSkyLight,
                                    minDataVersion,
                                    statsCounters)
                            : null;
        }
        return new RegionBakeResult(
                regionX,
                regionZ,
                pages,
                new RegionDecodeStats(
                        statsCounters[0],
                        statsCounters[1],
                        statsCounters[2],
                        statsCounters[3],
                        emittedLod1),
                beaconsByPage);
    }

    private static DecodedChunk[] decodeChunkRow(
            int regionX,
            int regionZ,
            int lz,
            byte[] mcaBytes,
            ByteBuffer hdr,
            BakeDictionaryCodec.BakedDictionary dictionary,
            boolean hasSkyLight,
            int minDataVersion,
            int[] statsCounters) {
        DecodedChunk[] row = new DecodedChunk[REGION_CHUNKS_PER_AXIS];
        for (int lx = 0; lx < REGION_CHUNKS_PER_AXIS; lx++) {
            int loc = hdr.getInt(((lz << 5) | lx) << 2);
            int sectorOffset = (loc >>> 8) & 0x00FF_FFFF;
            int sectorCount = loc & 0xFF;
            if (sectorOffset == 0 || sectorCount == 0) {
                statsCounters[1]++;
                continue;
            }
            if (sectorOffset < 2) {
                statsCounters[3]++;
                continue;
            }
            long byteOff = (long) sectorOffset * SECTOR_BYTES;
            long maxBytes = (long) sectorCount * SECTOR_BYTES;
            if (byteOff + 5L > mcaBytes.length || byteOff + maxBytes > mcaBytes.length) {
                statsCounters[3]++;
                continue;
            }
            int expectedCx = (regionX << 5) + lx;
            int expectedCz = (regionZ << 5) + lz;
            try {
                byte[] nbtBytes = decompressChunkRecord(mcaBytes, (int) byteOff, (int) maxBytes);
                if (nbtBytes == null) {
                    statsCounters[3]++;
                    continue;
                }
                Map<String, Object> root = readRootCompound(nbtBytes);
                int dataVersion = asInt(root.get("DataVersion"), -1);
                if (dataVersion < minDataVersion) {
                    statsCounters[2]++;
                    continue;
                }
                int xPos = asInt(root.get("xPos"), Integer.MIN_VALUE);
                int zPos = asInt(root.get("zPos"), Integer.MIN_VALUE);
                if (xPos != expectedCx || zPos != expectedCz) {
                    statsCounters[3]++;
                    continue;
                }
                if (!isFinishedLitChunk(root)) {
                    statsCounters[1]++;
                    continue;
                }
                DecodedChunk decoded =
                        decodeChunkSections(expectedCx, expectedCz, root, dictionary, hasSkyLight);
                statsCounters[0]++;
                row[lx] = decoded;
            } catch (IOException | IllegalArgumentException ex) {
                statsCounters[3]++;
            }
        }
        return row;
    }

    /**
     * Filters out incomplete / unlit Minecraft ProtoChunks ({@code minecraft:structure_starts},
     * {@code biomes}, {@code terrain}, {@code initialize_light}, or {@code isLightOn == 0}) saved
     * along the world-generation frontier so they never bake as pitch-black unlit borders.
     */
    private static boolean isFinishedLitChunk(Map<String, Object> root) {
        Object rawStatus = root.get("Status");
        if (rawStatus instanceof String status && !status.isEmpty()) {
            if (!"minecraft:full".equals(status) && !"full".equals(status)) {
                return false;
            }
            Object lightOn = root.get("isLightOn");
            if (lightOn instanceof Number n && n.intValue() == 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns {@code true} if {@code .mca} region {@code (regionX, regionZ)} overlaps the live
     * server's active open radius.
     */
    public static boolean intersectsActiveRegionRadius(
            int regionX, int regionZ, int camChunkX, int camChunkZ, int activeSkipRadiusChunks) {
        if (activeSkipRadiusChunks < 0) {
            return false;
        }
        int minCx = regionX << 5;
        int maxCx = minCx + REGION_CHUNKS_PER_AXIS - 1;
        int minCz = regionZ << 5;
        int maxCz = minCz + REGION_CHUNKS_PER_AXIS - 1;
        int dx =
                camChunkX < minCx
                        ? (minCx - camChunkX)
                        : (camChunkX > maxCx ? (camChunkX - maxCx) : 0);
        int dz =
                camChunkZ < minCz
                        ? (minCz - camChunkZ)
                        : (camChunkZ > maxCz ? (camChunkZ - maxCz) : 0);
        return Math.max(dx, dz) <= activeSkipRadiusChunks;
    }

    @SuppressWarnings("unchecked")
    private static DecodedChunk decodeChunkSections(
            int cx,
            int cz,
            Map<String, Object> root,
            BakeDictionaryCodec.BakedDictionary dictionary,
            boolean hasSkyLight) {
        Object rawSections = root.get("sections");
        if (!(rawSections instanceof List<?> secList) || secList.isEmpty()) {
            return null;
        }
        List<DecodedSection> decoded = new ArrayList<>(secList.size());
        for (Object item : secList) {
            if (!(item instanceof Map<?, ?> secMapObj)) {
                continue;
            }
            Map<String, Object> secMap = (Map<String, Object>) secMapObj;
            int sy = asInt(secMap.get("Y"), Integer.MIN_VALUE);
            if (sy == Integer.MIN_VALUE || sy < -16 || sy > 47) {
                continue;
            }
            int[] blockStates = decodeBlockStates(secMap.get("block_states"), dictionary);
            byte[] skyLight = asByteArray(secMap.get("SkyLight"));
            byte[] blockLight = asByteArray(secMap.get("BlockLight"));
            if (blockStates == null && skyLight == null && blockLight == null) {
                continue;
            }
            DecodedBiomes biomes = decodeSectionBiomes(secMap.get("biomes"), dictionary, cx, cz);
            decoded.add(
                    new DecodedSection(
                            sy,
                            blockStates,
                            skyLight,
                            blockLight,
                            biomes.primaryBiome(),
                            biomes.primaryWaterTint(),
                            biomes.quartWaterTints16(),
                            0));
        }
        if (decoded.isEmpty()) {
            return null;
        }
        decoded.sort(Comparator.comparingInt(DecodedSection::sy));
        int maxExplicitSkySy = Integer.MIN_VALUE;
        int maxNonAirSy = Integer.MIN_VALUE;
        for (DecodedSection ds : decoded) {
            if (ds.skyLight() != null) {
                maxExplicitSkySy = Math.max(maxExplicitSkySy, ds.sy());
            }
            if (ds.states() != null && hasAnyNonAirBlock(ds.states())) {
                maxNonAirSy = Math.max(maxNonAirSy, ds.sy());
            }
        }
        if (hasSkyLight) {
            for (int i = 0; i < decoded.size(); i++) {
                DecodedSection ds = decoded.get(i);
                int nullSky =
                        maxExplicitSkySy != Integer.MIN_VALUE
                                ? (ds.sy() > maxExplicitSkySy ? 15 : 0)
                                : (ds.sy() < maxNonAirSy ? 0 : 15);
                if (nullSky != ds.nullSkyDefault()) {
                    decoded.set(
                            i,
                            new DecodedSection(
                                    ds.sy(),
                                    ds.states(),
                                    ds.skyLight(),
                                    ds.blockLight(),
                                    ds.primaryBiome(),
                                    ds.primaryWaterTint(),
                                    ds.quartWaterTints16(),
                                    nullSky));
                }
            }
        }
        Map<Integer, DecodedSection> bySy = new HashMap<>(decoded.size() * 2);
        for (DecodedSection ds : decoded) {
            bySy.put(ds.sy(), ds);
        }
        return new DecodedChunk(cx, cz, decoded, bySy, maxExplicitSkySy, maxNonAirSy);
    }

    private static int bakeChunkSections(
            DecodedChunk chunk,
            DecodedChunk eastChunk,
            DecodedChunk westChunk,
            DecodedChunk southChunk,
            DecodedChunk northChunk,
            BakeDictionaryCodec.BakedDictionary dictionary,
            BlockStateDescriptorTable descriptors,
            CanonicalColumnSectionCarrier.ColumnOpticalState opticalState,
            SectionVisualIR irScratch,
            int[] biomeTint3,
            boolean hasSkyLight,
            Map<Long, List<VclodV5Codec.PageNodeEntry>> pagesOut,
            Map<Long, List<VclodV5Codec.PageBeacon>> beaconsOut,
            boolean allowFine1m) {
        int cx = chunk.cx();
        int cz = chunk.cz();
        List<DecodedSection> decoded = chunk.sections();

        // Carry bottom-up submerged seabed & kelp/seagrass/coral optics across stacked 16 m
        // sections.
        opticalState.reset();
        int pageX = VclodV5Codec.pageCoordFromChunk(cx);
        int pageZ = VclodV5Codec.pageCoordFromChunk(cz);
        long pageKey = VclodV5Codec.packPageKey(1, pageX, pageZ);
        List<VclodV5Codec.PageNodeEntry> pageEntries = null;
        int emitted = 0;

        for (int i = 0; i < decoded.size(); i++) {
            DecodedSection cur = decoded.get(i);
            if (cur.states() == null) {
                opticalState.reset();
                continue;
            }
            DecodedSection below =
                    (i > 0 && decoded.get(i - 1).sy() == cur.sy() - 1) ? decoded.get(i - 1) : null;
            DecodedSection above =
                    (i + 1 < decoded.size() && decoded.get(i + 1).sy() == cur.sy() + 1)
                            ? decoded.get(i + 1)
                            : null;
            dictionary.resolveBiomeColors(
                    cur.primaryBiome(), (cx << 4) + 8, (cz << 4) + 8, biomeTint3);
            long nodeKey = PackedNodeKey.fromSection(0, cx, cur.sy(), cz);
            populateSectionVisualIr(
                    irScratch,
                    nodeKey,
                    chunk,
                    cur,
                    below,
                    above,
                    eastChunk,
                    westChunk,
                    southChunk,
                    northChunk,
                    hasSkyLight,
                    biomeTint3[0],
                    biomeTint3[1],
                    biomeTint3[2]);
            irScratch.setOctantFullOpaque8Hint(
                    CanonicalColumnSectionCarrier.computeSectionOctantOpaque8(
                                    cur.states(), descriptors)
                            & 0xFF);
            CanonicalColumnSectionCarrier.ExtractedSection extracted =
                    CanonicalColumnSectionCarrier.extractLod1Section(
                            irScratch, descriptors, opticalState, false, allowFine1m);
            if (extracted == null) {
                continue;
            }
            if (pageEntries == null) {
                pageEntries = pagesOut.computeIfAbsent(pageKey, _ -> new ArrayList<>(64));
            }
            pageEntries.add(extracted.pageNodeEntry());
            if (!extracted.beacons().isEmpty()) {
                beaconsOut
                        .computeIfAbsent(pageKey, _ -> new ArrayList<>(4))
                        .addAll(extracted.beacons());
            }
            emitted++;
        }
        return emitted;
    }

    @SuppressWarnings("unchecked")
    private static int[] decodeBlockStates(
            Object rawBlockStates, BakeDictionaryCodec.BakedDictionary dict) {
        if (!(rawBlockStates instanceof Map<?, ?> bsObj)) {
            return null;
        }
        Map<String, Object> bs = (Map<String, Object>) bsObj;
        Object rawPal = bs.get("palette");
        if (!(rawPal instanceof List<?> palList) || palList.isEmpty()) {
            return null;
        }
        int palSize = palList.size();
        int[] mappedPalette = new int[palSize];
        boolean anyNonAir = false;
        for (int i = 0; i < palSize; i++) {
            Object item = palList.get(i);
            String name = "";
            Map<String, String> props = null;
            if (item instanceof String directName) {
                // MC 26.3+ TAG_List<TAG_String> palette when all entries are default block states.
                name = directName;
            } else if (item instanceof Map<?, ?> entryObj) {
                Map<String, Object> entry = (Map<String, Object>) entryObj;
                if (entry.get("") instanceof String wrappedName) {
                    // MC 26.3+ heterogeneous list wrapper: {"": "minecraft:grass_block"}.
                    name = wrappedName;
                } else if (entry.get("id") instanceof String modernId) {
                    // MC 26.3+ stateful palette entry: {"id": "...", "properties": {...}}.
                    name = modernId;
                    props = extractStringProps(entry.get("properties"));
                } else if (entry.get("Name") instanceof String legacyName) {
                    // Pre-26.3 Anvil palette entry: {"Name": "...", "Properties": {...}}.
                    name = legacyName;
                    props = extractStringProps(entry.get("Properties"));
                }
            }
            int denseId = dict.resolveStateId(name, props);
            mappedPalette[i] = denseId;
            if (denseId > 0) {
                anyNonAir = true;
            }
        }
        if (!anyNonAir) {
            return null;
        }
        int[] out = new int[4096];
        if (palSize == 1) {
            Arrays.fill(out, mappedPalette[0]);
            return out;
        }
        Object rawData = bs.get("data");
        if (!(rawData instanceof long[] packed) || packed.length == 0) {
            return null;
        }
        int bitsPerEntry = Math.max(4, 32 - Integer.numberOfLeadingZeros(palSize - 1));
        int entriesPerLong = 64 / bitsPerEntry;
        long entryMask = (1L << bitsPerEntry) - 1L;
        for (int idx = 0; idx < 4096; idx++) {
            int longIdx = idx / entriesPerLong;
            if (longIdx >= packed.length) {
                break;
            }
            int bitOffset = (idx % entriesPerLong) * bitsPerEntry;
            int palIdx = (int) ((packed[longIdx] >>> bitOffset) & entryMask);
            if (palIdx >= 0 && palIdx < palSize) {
                out[idx] = mappedPalette[palIdx];
            }
        }
        return out;
    }

    private static Map<String, String> extractStringProps(Object raw) {
        if (!(raw instanceof Map<?, ?> rawProps) || rawProps.isEmpty()) {
            return null;
        }
        Map<String, String> props = new HashMap<>(rawProps.size() * 2);
        for (Map.Entry<?, ?> pe : rawProps.entrySet()) {
            if (pe.getKey() != null && pe.getValue() != null) {
                props.put(pe.getKey().toString(), pe.getValue().toString());
            }
        }
        return props;
    }

    private record DecodedBiomes(
            String primaryBiome, int primaryWaterTint, int[] quartWaterTints16) {}

    @SuppressWarnings("unchecked")
    private static DecodedBiomes decodeSectionBiomes(
            Object rawBiomes, BakeDictionaryCodec.BakedDictionary dictionary, int cx, int cz) {
        int[] tmpTint3 = new int[3];
        int centerX = (cx << 4) + 8;
        int centerZ = (cz << 4) + 8;
        if (!(rawBiomes instanceof Map<?, ?> bObj)) {
            dictionary.resolveBiomeColors("minecraft:plains", centerX, centerZ, tmpTint3);
            return new DecodedBiomes("minecraft:plains", tmpTint3[2], null);
        }
        Map<String, Object> bm = (Map<String, Object>) bObj;
        if (!(bm.get("palette") instanceof List<?> pal) || pal.isEmpty()) {
            dictionary.resolveBiomeColors("minecraft:plains", centerX, centerZ, tmpTint3);
            return new DecodedBiomes("minecraft:plains", tmpTint3[2], null);
        }
        int palSize = pal.size();
        String[] palNames = new String[palSize];
        for (int i = 0; i < palSize; i++) {
            palNames[i] = extractBiomeName(pal.get(i));
        }
        if (palSize == 1 || !(bm.get("data") instanceof long[] packed) || packed.length == 0) {
            String primary = palNames[0];
            dictionary.resolveBiomeColors(primary, centerX, centerZ, tmpTint3);
            return new DecodedBiomes(primary, tmpTint3[2], null);
        }
        int bitsPerEntry = Math.max(1, 32 - Integer.numberOfLeadingZeros(palSize - 1));
        int entriesPerLong = 64 / bitsPerEntry;
        long entryMask = (1L << bitsPerEntry) - 1L;
        int[] palWaterTints = new int[palSize];
        for (int i = 0; i < palSize; i++) {
            dictionary.resolveBiomeColors(palNames[i], centerX, centerZ, tmpTint3);
            palWaterTints[i] = tmpTint3[2];
        }
        int centerIdx = (2 << 4) | (2 << 2) | 2;
        int centerPalIdx =
                readPackedBiomeIndex(
                        packed, centerIdx, entriesPerLong, bitsPerEntry, entryMask, palSize);
        String primaryBiome = palNames[centerPalIdx];
        int primaryWaterTint = palWaterTints[centerPalIdx];
        int[] quartWater16 = new int[16];
        boolean varied = false;
        for (int qz = 0; qz < 4; qz++) {
            for (int qx = 0; qx < 4; qx++) {
                int idx = (2 << 4) | (qz << 2) | qx;
                int pIdx =
                        readPackedBiomeIndex(
                                packed, idx, entriesPerLong, bitsPerEntry, entryMask, palSize);
                int wTint = palWaterTints[pIdx];
                quartWater16[(qz << 2) | qx] = wTint;
                if (wTint != primaryWaterTint) {
                    varied = true;
                }
            }
        }
        return new DecodedBiomes(primaryBiome, primaryWaterTint, varied ? quartWater16 : null);
    }

    private static String extractBiomeName(Object item) {
        if (item instanceof String s && !s.isEmpty()) {
            return s;
        }
        if (item instanceof Map<?, ?> m
                && m.get("") instanceof String wrapped
                && !wrapped.isEmpty()) {
            return wrapped;
        }
        return "minecraft:plains";
    }

    private static int readPackedBiomeIndex(
            long[] packed,
            int idx,
            int entriesPerLong,
            int bitsPerEntry,
            long entryMask,
            int palSize) {
        int longIdx = idx / entriesPerLong;
        if (longIdx >= packed.length) {
            return 0;
        }
        int bitOffset = (idx % entriesPerLong) * bitsPerEntry;
        int palIdx = (int) ((packed[longIdx] >>> bitOffset) & entryMask);
        return (palIdx >= 0 && palIdx < palSize) ? palIdx : 0;
    }

    private static byte[] decompressChunkRecord(byte[] mcaBytes, int byteOff, int maxRecordBytes)
            throws IOException {
        ByteBuffer rec =
                ByteBuffer.wrap(mcaBytes, byteOff, Math.min(5, mcaBytes.length - byteOff))
                        .order(ByteOrder.BIG_ENDIAN);
        int length = rec.getInt();
        int compressionType = rec.get() & 0xFF;
        if (length <= 1 || length > maxRecordBytes - 4 || byteOff + 4 + length > mcaBytes.length) {
            return null;
        }
        int compStart = byteOff + 5;
        int compLen = length - 1;
        ByteArrayInputStream bais = new ByteArrayInputStream(mcaBytes, compStart, compLen);
        InputStream stream =
                switch (compressionType) {
                    case 1 -> new GZIPInputStream(bais);
                    case 2 -> new InflaterInputStream(bais);
                    case 3 -> bais;
                    default -> null;
                };
        if (stream == null) {
            return null;
        }
        try (InputStream in = stream) {
            byte[] buf = new byte[Math.min(65_536, Math.max(4096, compLen * 4))];
            ByteArrayOutputStream baos = new ByteArrayOutputStream(buf.length);
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > MAX_DECOMPRESSED_CHUNK_BYTES) {
                    return null;
                }
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readRootCompound(byte[] nbtBytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(nbtBytes))) {
            int rootType = in.readUnsignedByte();
            if (rootType != TAG_COMPOUND) {
                throw new IOException("Expected TAG_Compound root, got " + rootType);
            }
            in.readUTF(); // root name
            return (Map<String, Object>) readTagPayload(in, TAG_COMPOUND, 0);
        }
    }

    private static Object readTagPayload(DataInputStream in, int tagType, int depth)
            throws IOException {
        if (depth > MAX_NBT_DEPTH) {
            throw new IOException("NBT nesting depth exceeded");
        }
        return switch (tagType) {
            case TAG_BYTE -> in.readByte();
            case TAG_SHORT -> in.readShort();
            case TAG_INT -> in.readInt();
            case TAG_LONG -> in.readLong();
            case TAG_FLOAT -> in.readFloat();
            case TAG_DOUBLE -> in.readDouble();
            case TAG_BYTE_ARRAY -> {
                int len = in.readInt();
                if (len < 0 || len > MAX_DECOMPRESSED_CHUNK_BYTES) {
                    throw new IOException("Invalid TAG_Byte_Array length: " + len);
                }
                byte[] arr = new byte[len];
                in.readFully(arr);
                yield arr;
            }
            case TAG_STRING -> in.readUTF();
            case TAG_LIST -> {
                int elemType = in.readUnsignedByte();
                int len = in.readInt();
                if (len < 0 || len > 1_048_576) {
                    throw new IOException("Invalid TAG_List length: " + len);
                }
                List<Object> list = new ArrayList<>(Math.min(len, 64));
                for (int i = 0; i < len; i++) {
                    list.add(readTagPayload(in, elemType, depth + 1));
                }
                yield list;
            }
            case TAG_COMPOUND -> {
                Map<String, Object> map = new HashMap<>();
                while (true) {
                    int childType;
                    try {
                        childType = in.readUnsignedByte();
                    } catch (EOFException eof) {
                        throw new IOException("Truncated NBT compound", eof);
                    }
                    if (childType == TAG_END) {
                        break;
                    }
                    String name = in.readUTF();
                    Object val = readTagPayload(in, childType, depth + 1);
                    map.put(name, val);
                }
                yield map;
            }
            case TAG_INT_ARRAY -> {
                int len = in.readInt();
                if (len < 0 || len > 1_048_576) {
                    throw new IOException("Invalid TAG_Int_Array length: " + len);
                }
                int[] arr = new int[len];
                for (int i = 0; i < len; i++) {
                    arr[i] = in.readInt();
                }
                yield arr;
            }
            case TAG_LONG_ARRAY -> {
                int len = in.readInt();
                if (len < 0 || len > 1_048_576) {
                    throw new IOException("Invalid TAG_Long_Array length: " + len);
                }
                long[] arr = new long[len];
                for (int i = 0; i < len; i++) {
                    arr[i] = in.readLong();
                }
                yield arr;
            }
            default -> throw new IOException("Unknown NBT tag type: " + tagType);
        };
    }

    private static int asInt(Object val, int fallback) {
        return val instanceof Number n ? n.intValue() : fallback;
    }

    private static byte[] asByteArray(Object val) {
        return val instanceof byte[] arr && arr.length == 2048 ? arr : null;
    }

    private static boolean hasAnyNonAirBlock(int[] states4096) {
        for (int sid : states4096) {
            if (sid > 0) {
                return true;
            }
        }
        return false;
    }

    private record DecodedChunk(
            int cx,
            int cz,
            List<DecodedSection> sections,
            Map<Integer, DecodedSection> bySy,
            int maxExplicitSkySy,
            int maxNonAirSy) {
        DecodedSection sectionAt(int sy) {
            return bySy.get(sy);
        }

        int missingSectionSkyDefault(int sy, boolean hasSkyLight) {
            if (!hasSkyLight) {
                return 0;
            }
            if (maxExplicitSkySy != Integer.MIN_VALUE) {
                return sy > maxExplicitSkySy ? 15 : 0;
            }
            return sy < maxNonAirSy ? 0 : 15;
        }
    }

    private record DecodedSection(
            int sy,
            int[] states,
            byte[] skyLight,
            byte[] blockLight,
            String primaryBiome,
            int primaryWaterTint,
            int[] quartWaterTints16,
            int nullSkyDefault) {
        int waterTintAtLocalXz(int lx, int lz) {
            if (quartWaterTints16 == null) {
                return primaryWaterTint;
            }
            int qx = Math.clamp(lx, 0, 15) >>> 2;
            int qz = Math.clamp(lz, 0, 15) >>> 2;
            return quartWaterTints16[(qz << 2) | qx];
        }
    }

    /**
     * Populates a reusable {@link SectionVisualIR} directly from decoded {@code 16×16×16} Anvil
     * sections and 6-way halos.
     */
    private static void populateSectionVisualIr(
            SectionVisualIR ir,
            long nodeKey,
            DecodedChunk centerChunk,
            DecodedSection cur,
            DecodedSection below,
            DecodedSection above,
            DecodedChunk eastChunk,
            DecodedChunk westChunk,
            DecodedChunk southChunk,
            DecodedChunk northChunk,
            boolean hasSkyLight,
            int grassTint,
            int foliageTint,
            int waterTint) {
        ir.reset(nodeKey, grassTint, foliageTint, waterTint);
        int sy = cur.sy();
        DecodedSection eastSec = eastChunk != null ? eastChunk.sectionAt(sy) : null;
        DecodedSection westSec = westChunk != null ? westChunk.sectionAt(sy) : null;
        DecodedSection southSec = southChunk != null ? southChunk.sectionAt(sy) : null;
        DecodedSection northSec = northChunk != null ? northChunk.sectionAt(sy) : null;

        int residentMask = (1 << 2) | (1 << 3);
        if (eastChunk != null) residentMask |= (1 << 0);
        if (westChunk != null) residentMask |= (1 << 1);
        if (southChunk != null) residentMask |= (1 << 4);
        if (northChunk != null) residentMask |= (1 << 5);
        ir.setResidentCardinalMask(residentMask);
        ir.setAuthoritativeSkyLight(hasSkyLight);

        int[] outStates = ir.haloBlockStatesArray();
        int[] curStates = cur.states();
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        if (curStates != null) {
            for (int y = 0; y < 16; y++) {
                int dstY = (y + 1) * dY;
                int srcY = y << 8;
                for (int z = 0; z < 16; z++) {
                    System.arraycopy(
                            curStates, srcY | (z << 4), outStates, dstY + (z + 1) * dZ + 1, 16);
                }
            }
        }
        int[] east = eastSec != null ? eastSec.states() : null;
        int[] west = westSec != null ? westSec.states() : null;
        int[] south = southSec != null ? southSec.states() : null;
        int[] north = northSec != null ? northSec.states() : null;
        int[] down = below != null ? below.states() : null;
        int[] up = above != null ? above.states() : null;
        for (int y = 0; y < 16; y++) {
            int dstY = (y + 1) * dY;
            int srcY = y << 8;
            for (int z = 0; z < 16; z++) {
                int row = dstY + (z + 1) * dZ;
                outStates[row] = west != null ? west[srcY | (z << 4) | 15] : 0;
                outStates[row + 17] = east != null ? east[srcY | (z << 4)] : 0;
            }
            if (north != null) {
                System.arraycopy(north, srcY | (15 << 4), outStates, dstY + 1, 16);
            }
            if (south != null) {
                System.arraycopy(south, srcY, outStates, dstY + 17 * dZ + 1, 16);
            }
        }
        for (int z = 0; z < 16; z++) {
            int dstRow = (z + 1) * dZ + 1;
            if (down != null) {
                System.arraycopy(down, (15 << 8) | (z << 4), outStates, dstRow, 16);
            }
            if (up != null) {
                System.arraycopy(up, z << 4, outStates, 17 * dY + dstRow, 16);
            }
        }

        byte[] outLight = ir.haloPackedLightArray();
        byte[] curSky = cur.skyLight();
        byte[] curBlk = cur.blockLight();
        int curNullSky = cur.nullSkyDefault();
        for (int y = 0; y < 16; y++) {
            int dstY = (y + 1) * dY;
            int srcY = y << 8;
            for (int z = 0; z < 16; z++) {
                int dstRow = dstY + (z + 1) * dZ + 1;
                int srcZ = srcY | (z << 4);
                for (int x = 0; x < 16; x++) {
                    int idx = srcZ | x;
                    int sky = hasSkyLight ? readNibble(curSky, idx, curNullSky) : 0;
                    int blk = readNibble(curBlk, idx, 0);
                    outLight[dstRow + x] = (byte) ((sky << 4) | blk);
                }
            }
        }
        for (int y = 0; y < 16; y++) {
            int dstY = (y + 1) * dY;
            for (int z = 0; z < 16; z++) {
                int row = dstY + (z + 1) * dZ;
                if (westChunk != null) {
                    outLight[row] =
                            (byte)
                                    sampleNeighborLight(
                                            westChunk, westSec, 15, y, z, sy, hasSkyLight);
                }
                if (eastChunk != null) {
                    outLight[row + 17] =
                            (byte)
                                    sampleNeighborLight(
                                            eastChunk, eastSec, 0, y, z, sy, hasSkyLight);
                }
            }
            for (int x = 0; x < 16; x++) {
                if (northChunk != null) {
                    outLight[dstY + 1 + x] =
                            (byte)
                                    sampleNeighborLight(
                                            northChunk, northSec, x, y, 15, sy, hasSkyLight);
                }
                if (southChunk != null) {
                    outLight[dstY + 17 * dZ + 1 + x] =
                            (byte)
                                    sampleNeighborLight(
                                            southChunk, southSec, x, y, 0, sy, hasSkyLight);
                }
            }
        }
        for (int z = 0; z < 16; z++) {
            int dstRow = (z + 1) * dZ + 1;
            for (int x = 0; x < 16; x++) {
                outLight[dstRow + x] =
                        (byte)
                                sampleNeighborLight(
                                        centerChunk, below, x, 15, z, sy - 1, hasSkyLight);
                outLight[17 * dY + dstRow + x] =
                        (byte)
                                sampleNeighborLight(
                                        centerChunk, above, x, 0, z, sy + 1, hasSkyLight);
            }
        }
        ir.recomputeDerivedFlags();
        populateBlendedWaterTintGrid(ir, cur, eastSec, westSec, southSec, northSec, waterTint);
    }

    private static void populateBlendedWaterTintGrid(
            SectionVisualIR ir,
            DecodedSection cur,
            DecodedSection eastSec,
            DecodedSection westSec,
            DecodedSection southSec,
            DecodedSection northSec,
            int fallbackWaterTint) {
        int baseTint = cur.primaryWaterTint();
        boolean needsBlend =
                cur.quartWaterTints16() != null
                        || hasDifferentWaterBiome(eastSec, baseTint)
                        || hasDifferentWaterBiome(westSec, baseTint)
                        || hasDifferentWaterBiome(southSec, baseTint)
                        || hasDifferentWaterBiome(northSec, baseTint);
        if (!needsBlend) {
            return;
        }
        int[] grid = ir.waterTintGrid8x8Array();
        boolean varied = false;
        final int r = 2; // Match Vanilla default biomeBlendRadius=2 (5x5 kernel)
        final int samples = (2 * r + 1) * (2 * r + 1);
        for (int mz = 0; mz < SectionVisualIR.WATER_TINT_GRID_DIM; mz++) {
            int cz = (mz << 1) + 1;
            for (int mx = 0; mx < SectionVisualIR.WATER_TINT_GRID_DIM; mx++) {
                int cx = (mx << 1) + 1;
                int sumR = 0;
                int sumG = 0;
                int sumB = 0;
                for (int oz = -r; oz <= r; oz++) {
                    int lz = cz + oz;
                    for (int ox = -r; ox <= r; ox++) {
                        int lx = cx + ox;
                        int argb =
                                sampleWaterTintWithNeighbors(
                                        cur, eastSec, westSec, southSec, northSec, lx, lz);
                        sumR += (argb >>> 16) & 0xFF;
                        sumG += (argb >>> 8) & 0xFF;
                        sumB += argb & 0xFF;
                    }
                }
                int blended =
                        0xFF000000
                                | ((sumR / samples) << 16)
                                | ((sumG / samples) << 8)
                                | (sumB / samples);
                grid[(mz << 3) | mx] = blended;
                if (blended != fallbackWaterTint) {
                    varied = true;
                }
            }
        }
        ir.setHasPerCellWaterTintGrid(varied);
    }

    private static boolean hasDifferentWaterBiome(DecodedSection neighbor, int baseTint) {
        return neighbor != null
                && (neighbor.quartWaterTints16() != null
                        || neighbor.primaryWaterTint() != baseTint);
    }

    private static int sampleWaterTintWithNeighbors(
            DecodedSection cur,
            DecodedSection eastSec,
            DecodedSection westSec,
            DecodedSection southSec,
            DecodedSection northSec,
            int lx,
            int lz) {
        if (lx < 0 && westSec != null) {
            return westSec.waterTintAtLocalXz(lx + 16, lz);
        }
        if (lx >= 16 && eastSec != null) {
            return eastSec.waterTintAtLocalXz(lx - 16, lz);
        }
        if (lz < 0 && northSec != null) {
            return northSec.waterTintAtLocalXz(lx, lz + 16);
        }
        if (lz >= 16 && southSec != null) {
            return southSec.waterTintAtLocalXz(lx, lz - 16);
        }
        return cur.waterTintAtLocalXz(lx, lz);
    }

    private static int sampleNeighborLight(
            DecodedChunk chunk,
            DecodedSection sec,
            int nx,
            int ny,
            int nz,
            int targetSy,
            boolean hasSkyLight) {
        if (sec == null) {
            int sky = chunk.missingSectionSkyDefault(targetSy, hasSkyLight);
            return (sky & 0xF) << 4;
        }
        int idx = (ny << 8) | (nz << 4) | nx;
        int sky = hasSkyLight ? readNibble(sec.skyLight(), idx, sec.nullSkyDefault()) : 0;
        int blk = readNibble(sec.blockLight(), idx, 0);
        return ((sky & 0xF) << 4) | (blk & 0xF);
    }

    private static int readNibble(byte[] nibble2048, int idx, int defaultVal) {
        if (nibble2048 == null) {
            return defaultVal;
        }
        int b = nibble2048[idx >>> 1] & 0xFF;
        return (idx & 1) == 0 ? (b & 0xF) : ((b >>> 4) & 0xF);
    }
}
