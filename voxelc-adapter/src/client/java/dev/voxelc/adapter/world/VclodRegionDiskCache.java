package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.MacroVoxelDownsampler;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.streaming.ChunkResidencyTable;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code .vclod} LZ4 region disk cache with 4-layer SSD wear protection and deterministic
 * flush on {@code onWorldUnload} / client shutdown ({@code FR-5}).
 *
 * <ol>
 *   <li><b>Layer 1 — Write-Behind Coalescing</b>: coalesces repeated edits to the same
 *       {@code (sectionKey, lod)} inside an in-memory region map (0 writes per individual edit).</li>
 *   <li><b>Layer 2 — Time + Byte-Threshold Batching</b>: flushes a dirty region only when
 *       {@code age >= flushAgeNanos} (default {@code 30s}) OR {@code dirtyBytes >= flushThresholdBytes}
 *       (default {@code 256 KiB}).</li>
 *   <li><b>Layer 3 — Global Per-Minute Write Budget</b>: caps background SSD writes at
 *       {@code <= 8 MiB / 60s} (bypassed strictly by deterministic {@link #flushAllSync()}).</li>
 *   <li><b>Layer 4 — Content-Hash Skip + Atomic Temp-Rename</b>: skips writing when CRC32 matches
 *       the last flushed archive and writes via {@code *.tmp -> *.vclod} atomic replace.</li>
 * </ol>
 */
public final class VclodRegionDiskCache implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");

    /** Each {@code .vclod} region file groups {@code 8×8} chunk columns ({@code shift = 3}). */
    public static final int REGION_SHIFT = 3;

    /** Default Layer-2 coalescing age before background flush ({@code 30 seconds}). */
    public static final long DEFAULT_FLUSH_AGE_NANOS = 30_000_000_000L;

    /** Default Layer-2 dirty byte threshold per region ({@code 256 KiB}). */
    public static final int DEFAULT_FLUSH_THRESHOLD_BYTES = 256 * 1024;

    /** Default Layer-3 global per-minute write budget ({@code 8 MiB / 60s}). */
    public static final long DEFAULT_MAX_BYTES_PER_MINUTE = 8L * 1024L * 1024L;

    private static final long ONE_MINUTE_NANOS = 60_000_000_000L;
    private static final int MAX_READ_CACHE_REGIONS = 64;

    private record SectionLodKey(long sectionKey, byte lodLevel) {
    }

    private record CachedRegion(
            Map<SectionLodKey, VclodCodec.RegionEntry> byKey,
            Map<Long, List<VclodCodec.RegionEntry>> byColumn
    ) {
    }

    private static final Comparator<VclodCodec.RegionEntry> DETERMINISTIC_ENTRY_ORDER =
            Comparator.comparingLong(VclodCodec.RegionEntry::sectionKey)
                    .thenComparingInt(e -> e.lodLevel() & 0xFF);

    private static final class DirtyRegion {
        final int regionX;
        final int regionZ;
        final Map<SectionLodKey, VclodCodec.RegionEntry> entriesBySectionAndLod = new HashMap<>();
        long firstDirtyNanos;
        int estimatedDirtyBytes;

        DirtyRegion(int regionX, int regionZ, long nowNanos) {
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.firstDirtyNanos = nowNanos;
        }
    }

    private final Path baseCacheDir;
    private final long flushAgeNanos;
    private final int flushThresholdBytes;
    private final long maxBytesPerMinute;

    private Path activeCacheDir;
    private String activeWorldScope = "";
    private long resourcePackHash;
    private VclodCodec.MaterialKeyLookup materialKeyLookup = VclodCodec.IDENTITY_KEY_LOOKUP;
    private VclodCodec.MaterialIdResolver materialIdResolver = VclodCodec.IDENTITY_ID_RESOLVER;
    private final Map<Long, DirtyRegion> dirtyRegions = new HashMap<>();
    private final Map<Long, Integer> lastFlushedCrcByRegion = new HashMap<>();
    private final Set<Long> knownRegionKeys = new HashSet<>();
    private final Map<Long, CachedRegion> readCacheByRegion =
            new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, CachedRegion> eldest) {
                    return size() > MAX_READ_CACHE_REGIONS;
                }
            };
    private long rateWindowStartNanos;
    private long bytesWrittenInWindow;
    private long totalDiskWrites;
    private long totalBytesWritten;
    private long skippedUnchangedWrites;

    public VclodRegionDiskCache(Path cacheDir) {
        this(cacheDir, DEFAULT_FLUSH_AGE_NANOS, DEFAULT_FLUSH_THRESHOLD_BYTES, DEFAULT_MAX_BYTES_PER_MINUTE);
    }

    public VclodRegionDiskCache(
            Path cacheDir,
            long flushAgeNanos,
            int flushThresholdBytes,
            long maxBytesPerMinute
    ) {
        this.baseCacheDir = Objects.requireNonNull(cacheDir, "cacheDir");
        this.activeCacheDir = this.baseCacheDir;
        this.flushAgeNanos = Math.max(0L, flushAgeNanos);
        this.flushThresholdBytes = Math.max(1, flushThresholdBytes);
        this.maxBytesPerMinute = Math.max(1024L, maxBytesPerMinute);
        scanKnownRegionsOnDisk();
    }

    /**
     * Switches the active world/dimension storage subdirectory, synchronously flushing any dirty
     * regions from the previous world/dimension first so Overworld/Nether/End/multi-server caches
     * never collide or leak across worlds.
     */
    public synchronized void switchWorldScope(String worldScopeId) {
        String sanitized = sanitizeScopeId(worldScopeId);
        if (sanitized.equals(activeWorldScope)) {
            return;
        }
        flushAllSync();
        lastFlushedCrcByRegion.clear();
        readCacheByRegion.clear();
        activeWorldScope = sanitized;
        activeCacheDir = sanitized.isEmpty() ? baseCacheDir : baseCacheDir.resolve(sanitized);
        scanKnownRegionsOnDisk();
    }

    /**
     * Installs the active resource-pack hash and stable {@code (spriteKey, faceRole)} palette
     * adapter for {@code .vclod} v3 encoding/decoding. Flushes pending dirty regions and clears
     * stale in-memory read caches whenever the resource-pack hash changes.
     */
    public synchronized void setMaterialPaletteAdapter(
            long resourcePackHash,
            VclodCodec.MaterialKeyLookup keyLookup,
            VclodCodec.MaterialIdResolver idResolver
    ) {
        VclodCodec.MaterialKeyLookup nextLookup = keyLookup != null ? keyLookup : VclodCodec.IDENTITY_KEY_LOOKUP;
        VclodCodec.MaterialIdResolver nextResolver = idResolver != null ? idResolver : VclodCodec.IDENTITY_ID_RESOLVER;
        if (this.resourcePackHash != resourcePackHash) {
            flushAllSync();
            lastFlushedCrcByRegion.clear();
            readCacheByRegion.clear();
            this.resourcePackHash = resourcePackHash;
        }
        this.materialKeyLookup = nextLookup;
        this.materialIdResolver = nextResolver;
    }

    /** Returns the currently active world/dimension cache directory. */
    public synchronized Path activeCacheDir() {
        return activeCacheDir;
    }

    /** Sanitizes a world/server/dimension identifier into a portable subdirectory name. */
    public static String sanitizeScopeId(String rawScope) {
        if (rawScope == null || rawScope.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(rawScope.length());
        for (int i = 0; i < rawScope.length(); i++) {
            char c = rawScope.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String out = sb.toString();
        while (out.contains("..")) {
            out = out.replace("..", "_");
        }
        return out.length() > 96 ? out.substring(0, 96) : out;
    }

    /** Packs {@code (regionX, regionZ)} into a 64-bit region key. */
    public static long packRegionKey(int regionX, int regionZ) {
        return (((long) regionX) << 32) | (regionZ & 0xFFFFFFFFL);
    }

    /** Stages a downsampled macro-section into Layer-1 write-behind coalescing memory (0 disk I/O). */
    public synchronized void putDownsampledSection(
            long sectionKey,
            MacroVoxelDownsampler.DownsampledSection section,
            short visibilityMask,
            byte uniformLight,
            long nowNanos
    ) {
        Objects.requireNonNull(section, "section");
        VclodCodec.RegionEntry entry = new VclodCodec.RegionEntry(
                sectionKey,
                (byte) section.lodLevel(),
                visibilityMask,
                uniformLight,
                section.packedVoxelQuads(),
                java.util.Arrays.copyOf(section.biomePalette(), section.biomePaletteCount()));
        putEntry(entry, nowNanos);
    }

    /** Stages a raw {@link VclodCodec.RegionEntry} into Layer-1 write-behind coalescing memory. */
    public synchronized void putEntry(VclodCodec.RegionEntry entry, long nowNanos) {
        Objects.requireNonNull(entry, "entry");
        int sx = ChunkResidencyTable.unpackX(entry.sectionKey());
        int sz = ChunkResidencyTable.unpackZ(entry.sectionKey());
        int rx = sx >> REGION_SHIFT;
        int rz = sz >> REGION_SHIFT;
        long rKey = packRegionKey(rx, rz);

        DirtyRegion region = dirtyRegions.computeIfAbsent(rKey, _ -> new DirtyRegion(rx, rz, nowNanos));
        SectionLodKey subKey = new SectionLodKey(entry.sectionKey(), entry.lodLevel());
        VclodCodec.RegionEntry prev = region.entriesBySectionAndLod.put(subKey, entry);
        if (prev != null) {
            region.estimatedDirtyBytes = Math.max(0, region.estimatedDirtyBytes - prev.rawByteEstimate());
        }
        region.estimatedDirtyBytes += entry.rawByteEstimate();
        knownRegionKeys.add(rKey);
        CachedRegion cachedRegion = readCacheByRegion.get(rKey);
        if (cachedRegion != null) {
            cachedRegion.byKey().put(subKey, entry);
            indexEntryByColumn(cachedRegion.byColumn(), entry);
        }
    }

    /** Returns {@code true} in O(1) (0 disk syscalls) if region {@code (regionX, regionZ)} exists in memory or on disk. */
    public synchronized boolean hasRegionData(int regionX, int regionZ) {
        long rKey = packRegionKey(regionX, regionZ);
        return knownRegionKeys.contains(rKey) || dirtyRegions.containsKey(rKey);
    }

    /**
     * Looks up a cached macro-section by exact {@code (sectionKey, lodLevel)} from pending dirty
     * memory first, then the bounded LRU region cache / on-disk {@code .vclod} archive.
     */
    public synchronized VclodCodec.RegionEntry findSection(long sectionKey, byte lodLevel) {
        int sx = ChunkResidencyTable.unpackX(sectionKey);
        int sz = ChunkResidencyTable.unpackZ(sectionKey);
        int rx = sx >> REGION_SHIFT;
        int rz = sz >> REGION_SHIFT;
        long rKey = packRegionKey(rx, rz);
        SectionLodKey subKey = new SectionLodKey(sectionKey, lodLevel);

        DirtyRegion dirty = dirtyRegions.get(rKey);
        if (dirty != null) {
            VclodCodec.RegionEntry pending = dirty.entriesBySectionAndLod.get(subKey);
            if (pending != null) {
                return pending;
            }
        }
        if (!knownRegionKeys.contains(rKey)) {
            return null;
        }
        return ensureRegionLoaded(rx, rz, rKey).byKey().get(subKey);
    }

    /**
     * Looks up the closest available {@code LOD 1..3} cached entry for {@code sectionKey},
     * preferring {@code preferredLod}, then coarser cascades, then finer cascades.
     */
    public synchronized VclodCodec.RegionEntry findNearestLodSection(long sectionKey, byte preferredLod) {
        int pref = Math.clamp(preferredLod & 0xFF, 1, 3);
        VclodCodec.RegionEntry exact = findSection(sectionKey, (byte) pref);
        if (exact != null) {
            return exact;
        }
        for (int delta = 1; delta <= 2; delta++) {
            if (pref + delta <= 3) {
                VclodCodec.RegionEntry coarser = findSection(sectionKey, (byte) (pref + delta));
                if (coarser != null) {
                    return coarser;
                }
            }
            if (pref - delta >= 1) {
                VclodCodec.RegionEntry finer = findSection(sectionKey, (byte) (pref - delta));
                if (finer != null) {
                    return finer;
                }
            }
        }
        return null;
    }

    /**
     * Collects the best available {@code LOD 1..3} cached entry per section Y in column
     * {@code (chunkX, chunkZ)}, ordered top-down (descending {@code sy}) into {@code outTopDown}.
     */
    public synchronized int collectColumnBestLodEntries(
            int chunkX,
            int chunkZ,
            byte preferredLod,
            List<VclodCodec.RegionEntry> outTopDown
    ) {
        outTopDown.clear();
        int rx = chunkX >> REGION_SHIFT;
        int rz = chunkZ >> REGION_SHIFT;
        long rKey = packRegionKey(rx, rz);
        DirtyRegion dirty = dirtyRegions.get(rKey);
        if (dirty == null && !knownRegionKeys.contains(rKey)) {
            return 0;
        }
        int pref = Math.clamp(preferredLod & 0xFF, 1, 3);
        long colKey = ChunkResidencyTable.packColumnPos(chunkX, chunkZ);
        Map<Integer, VclodCodec.RegionEntry> bestBySy = new HashMap<>();

        if (knownRegionKeys.contains(rKey)) {
            List<VclodCodec.RegionEntry> colEntries = ensureRegionLoaded(rx, rz, rKey).byColumn().get(colKey);
            if (colEntries != null) {
                for (VclodCodec.RegionEntry e : colEntries) {
                    mergeBestLodEntry(bestBySy, e, pref);
                }
            }
        }
        if (dirty != null) {
            for (VclodCodec.RegionEntry e : dirty.entriesBySectionAndLod.values()) {
                long sk = e.sectionKey();
                if (ChunkResidencyTable.unpackX(sk) == chunkX && ChunkResidencyTable.unpackZ(sk) == chunkZ) {
                    mergeBestLodEntry(bestBySy, e, pref);
                }
            }
        }
        if (bestBySy.isEmpty()) {
            return 0;
        }
        outTopDown.addAll(bestBySy.values());
        outTopDown.sort((a, b) -> Integer.compare(
                ChunkResidencyTable.unpackY(b.sectionKey()),
                ChunkResidencyTable.unpackY(a.sectionKey())));
        return outTopDown.size();
    }

    /**
     * Background flush enforcing Layer-2 (age/size threshold), Layer-3 (per-minute write budget),
     * and Layer-4 (CRC skip + atomic temp-rename).
     *
     * @return number of regions flushed or resolved during this tick
     */
    public synchronized int flushDueRegions(long nowNanos) {
        if (dirtyRegions.isEmpty()) {
            return 0;
        }
        if (rateWindowStartNanos == 0L || (nowNanos - rateWindowStartNanos) >= ONE_MINUTE_NANOS) {
            rateWindowStartNanos = nowNanos;
            bytesWrittenInWindow = 0L;
        }
        int flushed = 0;
        Iterator<Map.Entry<Long, DirtyRegion>> it = dirtyRegions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, DirtyRegion> e = it.next();
            DirtyRegion region = e.getValue();
            boolean ageDue = (nowNanos - region.firstDirtyNanos) >= flushAgeNanos;
            boolean sizeDue = region.estimatedDirtyBytes >= flushThresholdBytes;
            if (!ageDue && !sizeDue) {
                continue;
            }
            if (bytesWrittenInWindow >= maxBytesPerMinute) {
                break; // Layer-3 global per-minute SSD wear cap reached
            }
            long written = writeRegionFile(e.getKey(), region);
            if (written >= 0L) {
                bytesWrittenInWindow += written;
                it.remove();
                flushed++;
            }
        }
        return flushed;
    }

    /**
     * Deterministic synchronous flush invoked on {@code onWorldUnload} and client shutdown:
     * bypasses Layer-2 age/size thresholds and Layer-3 rate budget so zero cached LOD work is lost.
     *
     * @return number of dirty regions flushed
     */
    public synchronized int flushAllSync() {
        if (dirtyRegions.isEmpty()) {
            return 0;
        }
        int flushed = 0;
        Iterator<Map.Entry<Long, DirtyRegion>> it = dirtyRegions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, DirtyRegion> e = it.next();
            if (writeRegionFile(e.getKey(), e.getValue()) >= 0L) {
                it.remove();
                flushed++;
            }
        }
        return flushed;
    }

    /** Loads and verifies a {@code .vclod} region archive from disk (returns empty list if missing or corrupt). */
    public synchronized List<VclodCodec.RegionEntry> loadRegion(int regionX, int regionZ) {
        Path path = regionPath(regionX, regionZ);
        if (!Files.isRegularFile(path)) {
            return List.of();
        }
        try {
            byte[] bytes = Files.readAllBytes(path);
            List<VclodCodec.RegionEntry> entries = VclodCodec.decodeRegion(
                    bytes, resourcePackHash, materialIdResolver);
            lastFlushedCrcByRegion.put(packRegionKey(regionX, regionZ), VclodCodec.contentCrc32(bytes));
            return entries;
        } catch (IOException | IllegalArgumentException ex) {
            LOGGER.warn("VoxelC ignoring corrupted .vclod region {}: {}", path.getFileName(), ex.getMessage());
            return List.of();
        }
    }

    public synchronized Path regionPath(int regionX, int regionZ) {
        return activeCacheDir.resolve("r." + regionX + "." + regionZ + ".vclod");
    }

    public synchronized int pendingDirtyRegionCount() {
        return dirtyRegions.size();
    }

    public synchronized long totalDiskWrites() {
        return totalDiskWrites;
    }

    public synchronized long totalBytesWritten() {
        return totalBytesWritten;
    }

    public synchronized long skippedUnchangedWrites() {
        return skippedUnchangedWrites;
    }

    @Override
    public void close() {
        flushAllSync();
    }

    /** Returns bytes written ({@code 0} when skipped via Layer-4 CRC match, {@code -1} on I/O failure). */
    private long writeRegionFile(long regionKey, DirtyRegion region) {
        List<VclodCodec.RegionEntry> merged = mergeWithExistingOnDisk(region);
        byte[] archive = VclodCodec.encodeRegion(merged, resourcePackHash, materialKeyLookup);
        int crc = VclodCodec.contentCrc32(archive);

        // Layer 4a: skip physical SSD write when encoded content matches last flushed CRC32.
        Integer prevCrc = lastFlushedCrcByRegion.get(regionKey);
        Path target = regionPath(region.regionX, region.regionZ);
        if (prevCrc != null && prevCrc == crc && Files.isRegularFile(target)) {
            skippedUnchangedWrites++;
            return 0L;
        }

        // Layer 4b: atomic temp-file write + rename so crashes never corrupt .vclod archives.
        try {
            Files.createDirectories(activeCacheDir);
            Path tmp = activeCacheDir.resolve("r." + region.regionX + "." + region.regionZ + ".vclod.tmp");
            Files.write(tmp, archive);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            lastFlushedCrcByRegion.put(regionKey, crc);
            knownRegionKeys.add(regionKey);
            totalDiskWrites++;
            totalBytesWritten += archive.length;
            return archive.length;
        } catch (IOException ex) {
            LOGGER.warn("VoxelC failed to flush .vclod region ({}, {}): {}",
                    region.regionX, region.regionZ, ex.getMessage());
            return -1L;
        }
    }

    private List<VclodCodec.RegionEntry> mergeWithExistingOnDisk(DirtyRegion region) {
        Path target = regionPath(region.regionX, region.regionZ);
        Map<SectionLodKey, VclodCodec.RegionEntry> combined = new HashMap<>();
        if (Files.isRegularFile(target)) {
            try {
                for (VclodCodec.RegionEntry existing : VclodCodec.decodeRegion(
                        Files.readAllBytes(target), resourcePackHash, materialIdResolver)) {
                    combined.put(new SectionLodKey(existing.sectionKey(), existing.lodLevel()), existing);
                }
            } catch (IOException | IllegalArgumentException _) {
                // Overwrite corrupted on-disk region with clean dirty entries.
            }
        }
        combined.putAll(region.entriesBySectionAndLod);
        List<VclodCodec.RegionEntry> sorted = new ArrayList<>(combined.values());
        sorted.sort(DETERMINISTIC_ENTRY_ORDER);
        return sorted;
    }

    private CachedRegion ensureRegionLoaded(int rx, int rz, long rKey) {
        CachedRegion cached = readCacheByRegion.get(rKey);
        if (cached != null) {
            return cached;
        }
        List<VclodCodec.RegionEntry> loaded = loadRegion(rx, rz);
        Map<SectionLodKey, VclodCodec.RegionEntry> byKey = new HashMap<>(Math.max(4, loaded.size() * 2));
        Map<Long, List<VclodCodec.RegionEntry>> byColumn = new HashMap<>();
        for (VclodCodec.RegionEntry e : loaded) {
            byKey.put(new SectionLodKey(e.sectionKey(), e.lodLevel()), e);
            indexEntryByColumn(byColumn, e);
        }
        cached = new CachedRegion(byKey, byColumn);
        readCacheByRegion.put(rKey, cached);
        return cached;
    }

    private static void indexEntryByColumn(
            Map<Long, List<VclodCodec.RegionEntry>> byColumn,
            VclodCodec.RegionEntry entry
    ) {
        long sk = entry.sectionKey();
        long colKey = ChunkResidencyTable.packColumnPos(
                ChunkResidencyTable.unpackX(sk),
                ChunkResidencyTable.unpackZ(sk));
        List<VclodCodec.RegionEntry> list = byColumn.computeIfAbsent(colKey, _ -> new ArrayList<>(8));
        for (int i = 0; i < list.size(); i++) {
            VclodCodec.RegionEntry prev = list.get(i);
            if (prev.sectionKey() == sk && prev.lodLevel() == entry.lodLevel()) {
                list.set(i, entry);
                return;
            }
        }
        list.add(entry);
    }

    private static void mergeBestLodEntry(
            Map<Integer, VclodCodec.RegionEntry> bestBySy,
            VclodCodec.RegionEntry candidate,
            int preferredLod
    ) {
        int sy = ChunkResidencyTable.unpackY(candidate.sectionKey());
        VclodCodec.RegionEntry existing = bestBySy.get(sy);
        if (existing == null || lodDistanceScore(candidate.lodLevel() & 0xFF, preferredLod)
                < lodDistanceScore(existing.lodLevel() & 0xFF, preferredLod)) {
            bestBySy.put(sy, candidate);
        }
    }

    private static int lodDistanceScore(int lod, int preferredLod) {
        int diff = Math.abs(lod - preferredLod) * 2;
        return lod >= preferredLod ? diff : (diff + 1);
    }

    private void scanKnownRegionsOnDisk() {
        knownRegionKeys.clear();
        if (!Files.isDirectory(activeCacheDir)) {
            return;
        }
        try (Stream<Path> stream = Files.list(activeCacheDir)) {
            stream.forEach(p -> {
                String name = p.getFileName().toString();
                if (!name.startsWith("r.") || !name.endsWith(".vclod")) {
                    return;
                }
                int secondDot = name.indexOf('.', 2);
                int thirdDot = secondDot > 2 ? name.indexOf('.', secondDot + 1) : -1;
                if (secondDot > 2 && thirdDot == name.length() - 6) {
                    try {
                        int rx = Integer.parseInt(name.substring(2, secondDot));
                        int rz = Integer.parseInt(name.substring(secondDot + 1, thirdDot));
                        knownRegionKeys.add(packRegionKey(rx, rz));
                    } catch (NumberFormatException _) {
                        // Ignore non-region filenames.
                    }
                }
            });
        } catch (IOException _) {
            // Directory unreadable or not yet created; populated dynamically on putEntry/writeRegionFile.
        }
    }
}
