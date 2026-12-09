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
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import dev.voxelc.adapter.world.VclodRegionScopeState.RegionRamState;
import dev.voxelc.adapter.world.VclodRegionScopeState.SectionLodKey;

/**
 * Lock-free RAM-first {@code .vclod} LZ4 region cache backed by {@link VclodAsyncIoWorker} with
 * 4-layer SSD wear protection and zero Render-Thread disk I/O ({@code FR-5}).
 *
 * <ol>
 *   <li><b>Layer 1 — Write-Behind RAM Coalescing</b>: coalesces repeated edits inside per-region
 *       concurrent maps without touching disk or blocking Render-Thread lookups.</li>
 *   <li><b>Layer 2 — Time + Byte-Threshold Batching</b>: flushes a dirty region only when
 *       {@code age >= flushAgeNanos} (default {@code 30s}) OR {@code dirtyBytes >= flushThresholdBytes}
 *       (default {@code 256 KiB}).</li>
 *   <li><b>Layer 3 — Global Per-Minute Write Budget</b>: caps background SSD writes at
 *       {@code <= 8 MiB / 60s} (bypassed strictly by world-unload / shutdown flush).</li>
 *   <li><b>Layer 4 — Content-Hash Skip + Atomic Temp-Rename</b>: merges on-disk baseline at most once
 *       into RAM, skips writes when CRC32 matches, and writes via {@code *.tmp -> *.vclod}.</li>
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
    private static final int MAX_CLEAN_RAM_REGIONS = 1024;
    private static final int MAX_ASYNC_DUE_FLUSH_PER_SWEEP = 4;

    private static final Comparator<VclodCodec.RegionEntry> DETERMINISTIC_ENTRY_ORDER =
            Comparator.comparingLong(VclodCodec.RegionEntry::sectionKey)
                    .thenComparingInt(e -> e.lodLevel() & 0xFF);

    private final Path baseCacheDir;
    private final long flushAgeNanos;
    private final int flushThresholdBytes;
    private final long maxBytesPerMinute;
    private final VclodAsyncIoWorker ioWorker = new VclodAsyncIoWorker();
    private final ConcurrentHashMap<String, VclodRegionScopeState> scopesById = new ConcurrentHashMap<>();
    private final Object scopeAdminLock = new Object();
    private final Object rateLock = new Object();
    private final AtomicBoolean dueSweepQueued = new AtomicBoolean(false);
    private final AtomicInteger pendingAsyncLoads = new AtomicInteger();

    private volatile VclodRegionScopeState activeScope;
    private volatile long resourcePackHash;
    private volatile VclodCodec.MaterialKeyLookup materialKeyLookup = VclodCodec.IDENTITY_KEY_LOOKUP;
    private volatile VclodCodec.MaterialIdResolver materialIdResolver = VclodCodec.IDENTITY_ID_RESOLVER;

    private long rateWindowStartNanos;
    private long bytesWrittenInWindow;
    private final AtomicLong totalDiskWrites = new AtomicLong();
    private final AtomicLong totalBytesWritten = new AtomicLong();
    private final AtomicLong totalBytesGenerated = new AtomicLong();
    private final AtomicLong skippedUnchangedWrites = new AtomicLong();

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
        this.flushAgeNanos = Math.max(0L, flushAgeNanos);
        this.flushThresholdBytes = Math.max(1, flushThresholdBytes);
        this.maxBytesPerMinute = Math.max(1024L, maxBytesPerMinute);
        this.activeScope = getOrCreateScope("");
    }

    /**
     * Switches the active world/dimension storage subdirectory, queuing an asynchronous background
     * flush of the previous scope so world/portal transitions never stall the Render Thread.
     */
    public void switchWorldScope(String worldScopeId) {
        String sanitized = sanitizeScopeId(worldScopeId);
        synchronized (scopeAdminLock) {
            VclodRegionScopeState prev = this.activeScope;
            if (prev != null && sanitized.equals(prev.scopeId)) {
                return;
            }
            if (prev != null && !prev.dirtyRegionKeys.isEmpty()) {
                ioWorker.submit(() -> flushScopeAll(prev));
            }
            this.activeScope = getOrCreateScope(sanitized);
        }
    }

    /**
     * Installs the active resource-pack hash and stable {@code (spriteKey, faceRole)} palette
     * adapter for {@code .vclod} v3 encoding/decoding.
     */
    public void setMaterialPaletteAdapter(
            long resourcePackHash,
            VclodCodec.MaterialKeyLookup keyLookup,
            VclodCodec.MaterialIdResolver idResolver
    ) {
        VclodCodec.MaterialKeyLookup nextLookup = keyLookup != null ? keyLookup : VclodCodec.IDENTITY_KEY_LOOKUP;
        VclodCodec.MaterialIdResolver nextResolver = idResolver != null ? idResolver : VclodCodec.IDENTITY_ID_RESOLVER;
        synchronized (scopeAdminLock) {
            boolean hashChanged = this.resourcePackHash != resourcePackHash;
            this.resourcePackHash = resourcePackHash;
            this.materialKeyLookup = nextLookup;
            this.materialIdResolver = nextResolver;
            if (hashChanged) {
                String currentScopeId = activeScope != null ? activeScope.scopeId : "";
                scopesById.clear();
                this.activeScope = getOrCreateScope(currentScopeId);
            } else {
                for (VclodRegionScopeState s : scopesById.values()) {
                    s.keyLookup = nextLookup;
                    s.idResolver = nextResolver;
                }
            }
        }
    }

    /** Returns the currently active world/dimension cache directory. */
    public Path activeCacheDir() {
        return activeScope.cacheDir;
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

    /** Stages a downsampled macro-section into Layer-1 write-behind coalescing RAM (0 disk I/O). */
    public void putDownsampledSection(
            long sectionKey,
            MacroVoxelDownsampler.DownsampledSection section,
            short visibilityMask,
            byte uniformLight,
            long nowNanos
    ) {
        Objects.requireNonNull(section, "section");
        putEntry(new VclodCodec.RegionEntry(
                sectionKey,
                (byte) section.lodLevel(),
                visibilityMask,
                uniformLight,
                section.packedVoxelQuads(),
                java.util.Arrays.copyOf(section.biomePalette(), section.biomePaletteCount())), nowNanos);
    }

    /** Stages a raw {@link VclodCodec.RegionEntry} into Layer-1 write-behind coalescing RAM (0 disk I/O). */
    public void putEntry(VclodCodec.RegionEntry entry, long nowNanos) {
        Objects.requireNonNull(entry, "entry");
        int sx = ChunkResidencyTable.unpackX(entry.sectionKey());
        int sz = ChunkResidencyTable.unpackZ(entry.sectionKey());
        int rx = sx >> REGION_SHIFT;
        int rz = sz >> REGION_SHIFT;
        long rKey = packRegionKey(rx, rz);
        long colKey = ChunkResidencyTable.packColumnPos(sx, sz);
        SectionLodKey subKey = new SectionLodKey(entry.sectionKey(), entry.lodLevel());

        VclodRegionScopeState scope = this.activeScope;
        boolean brandNewRegion = !scope.knownRegionKeys.contains(rKey);
        RegionRamState reg = scope.getOrCreateRegion(rx, rz, rKey);
        totalBytesGenerated.addAndGet(Math.max(0, entry.rawByteEstimate()));
        synchronized (reg.stateLock) {
            if (brandNewRegion) {
                reg.loadedFromDisk = true;
            }
            reg.writeVersion++;
            VclodCodec.RegionEntry prev = reg.byKey.put(subKey, entry);
            reg.byColumn.computeIfAbsent(colKey, _ -> new ConcurrentHashMap<>()).put(subKey, entry);
            int delta = entry.rawByteEstimate() - (prev != null ? prev.rawByteEstimate() : 0);
            reg.estimatedDirtyBytes = Math.max(0, reg.estimatedDirtyBytes + delta);
            if (!reg.dirty) {
                reg.firstDirtyNanos = nowNanos;
                reg.dirty = true;
            }
            scope.dirtyRegionKeys.add(rKey);
        }
        scope.knownRegionKeys.add(rKey);
    }

    /** Returns {@code true} in O(1) if the active world scope has any in-memory or on-disk regions. */
    public boolean hasAnyKnownRegions() {
        return !activeScope.knownRegionKeys.isEmpty();
    }

    /** Returns {@code true} in O(1) (0 locks, 0 disk syscalls) if region {@code (regionX, regionZ)} exists. */
    public boolean hasRegionData(int regionX, int regionZ) {
        return activeScope.knownRegionKeys.contains(packRegionKey(regionX, regionZ));
    }

    /** Returns {@code true} in O(1) (0 locks, 0 disk I/O) if region {@code (regionX, regionZ)} is warm in RAM. */
    public boolean isRegionLoadedInRam(int regionX, int regionZ) {
        long rKey = packRegionKey(regionX, regionZ);
        VclodRegionScopeState scope = this.activeScope;
        if (!scope.knownRegionKeys.contains(rKey)) {
            return true;
        }
        RegionRamState reg = scope.regions.get(rKey);
        return reg != null && reg.loadedFromDisk;
    }

    /** Queues an asynchronous, deduplicated background disk load for cold region {@code (regionX, regionZ)}. */
    public void requestAsyncRegionLoad(int regionX, int regionZ) {
        long rKey = packRegionKey(regionX, regionZ);
        VclodRegionScopeState scope = this.activeScope;
        if (!scope.knownRegionKeys.contains(rKey)) {
            return;
        }
        RegionRamState reg = scope.getOrCreateRegion(regionX, regionZ, rKey);
        if (!reg.loadedFromDisk && reg.loadQueued.compareAndSet(false, true)) {
            pendingAsyncLoads.incrementAndGet();
            if (!ioWorker.submit(() -> {
                try {
                    loadRegionIntoRam(scope, reg);
                } finally {
                    pendingAsyncLoads.decrementAndGet();
                }
            })) {
                pendingAsyncLoads.decrementAndGet();
                reg.loadQueued.set(false);
            }
        }
    }

    /** Returns {@code true} while background region disk loads are in flight on {@link VclodAsyncIoWorker}. */
    public boolean hasPendingAsyncLoads() {
        return pendingAsyncLoads.get() > 0;
    }

    /** Wait-free, zero-disk-I/O RAM lookup safe for the Minecraft Render Thread. */
    public VclodCodec.RegionEntry findSectionInRam(long sectionKey, byte lodLevel) {
        int rx = ChunkResidencyTable.unpackX(sectionKey) >> REGION_SHIFT;
        int rz = ChunkResidencyTable.unpackZ(sectionKey) >> REGION_SHIFT;
        RegionRamState reg = activeScope.regions.get(packRegionKey(rx, rz));
        return reg != null ? reg.byKey.get(new SectionLodKey(sectionKey, lodLevel)) : null;
    }

    /**
     * Wait-free, zero-disk-I/O column lookup for {@link VclodHorizonStreamer} on the Render Thread.
     * Reads strictly from already-warm {@link RegionRamState} entries.
     */
    public int collectLoadedColumnBestLodEntries(
            int chunkX,
            int chunkZ,
            byte preferredLod,
            List<VclodCodec.RegionEntry> outTopDown
    ) {
        outTopDown.clear();
        RegionRamState reg = activeScope.regions.get(packRegionKey(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT));
        if (reg == null) {
            return 0;
        }
        return collectFromRegionRam(reg, chunkX, chunkZ, preferredLod, outTopDown);
    }

    /**
     * Worker/test lookup by exact {@code (sectionKey, lodLevel)}: checks RAM first without locking,
     * falling back to a one-time disk load into {@link RegionRamState} when cold.
     */
    public VclodCodec.RegionEntry findSection(long sectionKey, byte lodLevel) {
        int sx = ChunkResidencyTable.unpackX(sectionKey);
        int sz = ChunkResidencyTable.unpackZ(sectionKey);
        int rx = sx >> REGION_SHIFT;
        int rz = sz >> REGION_SHIFT;
        long rKey = packRegionKey(rx, rz);
        SectionLodKey subKey = new SectionLodKey(sectionKey, lodLevel);

        VclodRegionScopeState scope = this.activeScope;
        RegionRamState reg = scope.regions.get(rKey);
        if (reg != null) {
            VclodCodec.RegionEntry hit = reg.byKey.get(subKey);
            if (hit != null || reg.loadedFromDisk) {
                return hit;
            }
        }
        if (!scope.knownRegionKeys.contains(rKey)) {
            return null;
        }
        RegionRamState target = reg != null ? reg : scope.getOrCreateRegion(rx, rz, rKey);
        loadRegionIntoRam(scope, target);
        return target.byKey.get(subKey);
    }

    /** Looks up the closest available {@code LOD 1..3} cached entry for {@code sectionKey}. */
    public VclodCodec.RegionEntry findNearestLodSection(long sectionKey, byte preferredLod) {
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

    /** Collects the best available {@code LOD 1..3} entry per section Y in column {@code (chunkX, chunkZ)} top-down. */
    public int collectColumnBestLodEntries(
            int chunkX,
            int chunkZ,
            byte preferredLod,
            List<VclodCodec.RegionEntry> outTopDown
    ) {
        outTopDown.clear();
        int rx = chunkX >> REGION_SHIFT;
        int rz = chunkZ >> REGION_SHIFT;
        long rKey = packRegionKey(rx, rz);
        VclodRegionScopeState scope = this.activeScope;
        if (!scope.knownRegionKeys.contains(rKey)) {
            return 0;
        }
        RegionRamState reg = scope.getOrCreateRegion(rx, rz, rKey);
        if (!reg.loadedFromDisk) {
            loadRegionIntoRam(scope, reg);
        }
        return collectFromRegionRam(reg, chunkX, chunkZ, preferredLod, outTopDown);
    }

    /** Schedules a non-blocking background Layer-2/3 due-region flush sweep (0 Render-Thread disk I/O). */
    public void scheduleDueFlushesAsync(long nowNanos) {
        VclodRegionScopeState scope = this.activeScope;
        if (scope.dirtyRegionKeys.isEmpty() || !dueSweepQueued.compareAndSet(false, true)) {
            return;
        }
        if (!ioWorker.submit(() -> {
            try {
                flushDueRegionsInternal(scope, nowNanos, MAX_ASYNC_DUE_FLUSH_PER_SWEEP);
            } finally {
                dueSweepQueued.set(false);
            }
        })) {
            dueSweepQueued.set(false);
        }
    }

    /**
     * Queues an immediate asynchronous flush of all dirty regions in the active scope (invoked on
     * {@code onWorldUnload} / Quit-to-Title so the Render Thread never stalls on SSD writes).
     */
    public void flushAllAsync() {
        VclodRegionScopeState scope = this.activeScope;
        if (!scope.dirtyRegionKeys.isEmpty()) {
            ioWorker.submit(() -> flushScopeAll(scope));
        }
    }

    /** Synchronous Layer-2/3/4 due-region flush (used by unit tests and background sweeps). */
    public int flushDueRegions(long nowNanos) {
        return flushDueRegionsInternal(this.activeScope, nowNanos, Integer.MAX_VALUE);
    }

    /** Deterministic synchronous flush draining pending async I/O and flushing all dirty scopes. */
    public int flushAllSync() {
        ioWorker.drainPendingSync();
        int flushed = 0;
        for (VclodRegionScopeState scope : scopesById.values()) {
            flushed += flushScopeAll(scope);
        }
        return flushed;
    }

    /** Loads and verifies a {@code .vclod} region archive directly from disk (returns empty list if missing/corrupt). */
    public List<VclodCodec.RegionEntry> loadRegion(int regionX, int regionZ) {
        VclodRegionScopeState scope = this.activeScope;
        Path path = scope.regionPath(regionX, regionZ);
        if (!Files.isRegularFile(path)) {
            return List.of();
        }
        try {
            byte[] bytes = Files.readAllBytes(path);
            List<VclodCodec.RegionEntry> entries =
                    VclodCodec.decodeRegion(bytes, scope.resourcePackHash, scope.idResolver);
            RegionRamState reg = scope.regions.get(packRegionKey(regionX, regionZ));
            if (reg != null && !reg.dirty) {
                reg.lastFlushedCrc = VclodCodec.contentCrc32(bytes);
            }
            return entries;
        } catch (IOException | IllegalArgumentException ex) {
            LOGGER.warn("VoxelC ignoring corrupted .vclod region {}: {}", path.getFileName(), ex.getMessage());
            return List.of();
        }
    }

    public Path regionPath(int regionX, int regionZ) {
        return activeScope.regionPath(regionX, regionZ);
    }

    public int pendingDirtyRegionCount() {
        return activeScope.dirtyRegionKeys.size();
    }

    public long totalDiskWrites() {
        return totalDiskWrites.get();
    }

    public long totalBytesWritten() {
        return totalBytesWritten.get();
    }

    public long totalBytesGenerated() {
        return totalBytesGenerated.get();
    }

    public long skippedUnchangedWrites() {
        return skippedUnchangedWrites.get();
    }

    @Override
    public void close() {
        long startNs = System.nanoTime();
        flushAllSync();
        ioWorker.close();
        double elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0;
        LOGGER.info("VoxelC .vclod cache closed in {} ms (written={} B, generated={} B, writes={}).",
                String.format(java.util.Locale.ROOT, "%.2f", elapsedMs),
                totalBytesWritten.get(), totalBytesGenerated.get(), totalDiskWrites.get());
    }

    private VclodRegionScopeState getOrCreateScope(String sanitizedScopeId) {
        return scopesById.computeIfAbsent(sanitizedScopeId, id -> {
            Path dir = id.isEmpty() ? baseCacheDir : baseCacheDir.resolve(id);
            return new VclodRegionScopeState(id, dir, resourcePackHash, materialKeyLookup, materialIdResolver);
        });
    }

    private int flushDueRegionsInternal(VclodRegionScopeState scope, long nowNanos, int maxRegions) {
        if (scope.dirtyRegionKeys.isEmpty()) {
            return 0;
        }
        synchronized (rateLock) {
            if (rateWindowStartNanos == 0L || (nowNanos - rateWindowStartNanos) >= ONE_MINUTE_NANOS) {
                rateWindowStartNanos = nowNanos;
                bytesWrittenInWindow = 0L;
            }
            if (bytesWrittenInWindow >= maxBytesPerMinute) {
                return 0;
            }
        }
        int flushed = 0;
        for (Long rKey : scope.dirtyRegionKeys) {
            if (flushed >= maxRegions) {
                break;
            }
            RegionRamState reg = scope.regions.get(rKey);
            if (reg == null || !reg.dirty) {
                scope.dirtyRegionKeys.remove(rKey);
                continue;
            }
            boolean ageDue;
            boolean sizeDue;
            synchronized (reg.stateLock) {
                ageDue = (nowNanos - reg.firstDirtyNanos) >= flushAgeNanos;
                sizeDue = reg.estimatedDirtyBytes >= flushThresholdBytes;
            }
            if (!ageDue && !sizeDue) {
                continue;
            }
            synchronized (rateLock) {
                if (bytesWrittenInWindow >= maxBytesPerMinute) {
                    break;
                }
            }
            long written = flushOneRegion(scope, reg);
            if (written >= 0L) {
                synchronized (rateLock) {
                    bytesWrittenInWindow += written;
                }
                flushed++;
            }
        }
        return flushed;
    }

    private int flushScopeAll(VclodRegionScopeState scope) {
        if (scope.dirtyRegionKeys.isEmpty()) {
            return 0;
        }
        int flushed = 0;
        for (Long rKey : scope.dirtyRegionKeys) {
            RegionRamState reg = scope.regions.get(rKey);
            if (reg == null || !reg.dirty) {
                scope.dirtyRegionKeys.remove(rKey);
                continue;
            }
            if (flushOneRegion(scope, reg) >= 0L) {
                flushed++;
            }
        }
        return flushed;
    }

    private void loadRegionIntoRam(VclodRegionScopeState scope, RegionRamState reg) {
        if (reg.loadedFromDisk) {
            return;
        }
        synchronized (reg.ioMonitor) {
            if (reg.loadedFromDisk) {
                return;
            }
            try {
                Path path = scope.regionPath(reg.regionX, reg.regionZ);
                if (Files.isRegularFile(path)) {
                    byte[] bytes = Files.readAllBytes(path);
                    List<VclodCodec.RegionEntry> decoded =
                            VclodCodec.decodeRegion(bytes, scope.resourcePackHash, scope.idResolver);
                    int diskCrc = VclodCodec.contentCrc32(bytes);
                    synchronized (reg.stateLock) {
                        if (!reg.dirty && reg.lastFlushedCrc == null) {
                            reg.lastFlushedCrc = diskCrc;
                        }
                        for (VclodCodec.RegionEntry e : decoded) {
                            SectionLodKey subKey = new SectionLodKey(e.sectionKey(), e.lodLevel());
                            if (reg.byKey.putIfAbsent(subKey, e) == null) {
                                long colKey = ChunkResidencyTable.packColumnPos(
                                        ChunkResidencyTable.unpackX(e.sectionKey()),
                                        ChunkResidencyTable.unpackZ(e.sectionKey()));
                                reg.byColumn.computeIfAbsent(colKey, _ -> new ConcurrentHashMap<>())
                                        .putIfAbsent(subKey, e);
                            }
                        }
                    }
                }
            } catch (IllegalArgumentException ex) {
                LOGGER.debug("VoxelC purging stale/incompatible .vclod region ({}, {}): {}",
                        reg.regionX, reg.regionZ, ex.getMessage());
                purgeStaleOnDiskRegionIfClean(scope, reg);
            } catch (IOException ex) {
                LOGGER.warn("VoxelC ignoring unreadable .vclod region ({}, {}): {}",
                        reg.regionX, reg.regionZ, ex.getMessage());
            } finally {
                reg.loadedFromDisk = true;
                reg.loadQueued.set(false);
            }
            trimCleanRegionsIfNeeded(scope, reg);
        }
    }

    private long flushOneRegion(VclodRegionScopeState scope, RegionRamState reg) {
        synchronized (reg.ioMonitor) {
            if (!reg.loadedFromDisk) {
                loadRegionIntoRam(scope, reg);
            }
            final long snapshotVer;
            final List<VclodCodec.RegionEntry> snapshot;
            synchronized (reg.stateLock) {
                if (!reg.dirty) {
                    scope.dirtyRegionKeys.remove(reg.regionKey);
                    return -1L;
                }
                snapshotVer = reg.writeVersion;
                snapshot = new ArrayList<>(reg.byKey.values());
            }
            snapshot.sort(DETERMINISTIC_ENTRY_ORDER);
            byte[] archive = VclodCodec.encodeRegion(snapshot, scope.resourcePackHash, scope.keyLookup);
            int crc = VclodCodec.contentCrc32(archive);
            Path target = scope.regionPath(reg.regionX, reg.regionZ);
            Integer prevCrc = reg.lastFlushedCrc;
            if (prevCrc != null && prevCrc == crc && Files.isRegularFile(target)) {
                skippedUnchangedWrites.incrementAndGet();
                markFlushedIfVersionMatches(scope, reg, snapshotVer);
                return 0L;
            }
            try {
                if (!scope.dirCreated) {
                    Files.createDirectories(scope.cacheDir);
                    scope.dirCreated = true;
                }
                Path tmp = scope.cacheDir.resolve("r." + reg.regionX + "." + reg.regionZ + ".vclod.tmp");
                Files.write(tmp, archive);
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException _) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                reg.lastFlushedCrc = crc;
                scope.knownRegionKeys.add(reg.regionKey);
                totalDiskWrites.incrementAndGet();
                totalBytesWritten.addAndGet(archive.length);
                markFlushedIfVersionMatches(scope, reg, snapshotVer);
                return archive.length;
            } catch (IOException ex) {
                LOGGER.warn("VoxelC failed to flush .vclod region ({}, {}): {}",
                        reg.regionX, reg.regionZ, ex.getMessage());
                return -1L;
            }
        }
    }

    private static void purgeStaleOnDiskRegionIfClean(VclodRegionScopeState scope, RegionRamState reg) {
        boolean removeKnown = false;
        synchronized (reg.stateLock) {
            if (!reg.dirty) {
                try {
                    Files.deleteIfExists(scope.regionPath(reg.regionX, reg.regionZ));
                } catch (IOException _) {
                    // Best-effort stale cache cleanup.
                }
                removeKnown = reg.byKey.isEmpty();
            }
        }
        if (removeKnown) {
            scope.knownRegionKeys.remove(reg.regionKey);
        }
    }

    private static void markFlushedIfVersionMatches(VclodRegionScopeState scope, RegionRamState reg, long snapshotVer) {
        synchronized (reg.stateLock) {
            if (reg.writeVersion == snapshotVer) {
                reg.dirty = false;
                reg.estimatedDirtyBytes = 0;
                scope.dirtyRegionKeys.remove(reg.regionKey);
            }
        }
    }

    private static void trimCleanRegionsIfNeeded(VclodRegionScopeState scope, RegionRamState keep) {
        if (scope.regions.size() <= MAX_CLEAN_RAM_REGIONS) {
            return;
        }
        Iterator<Map.Entry<Long, RegionRamState>> it = scope.regions.entrySet().iterator();
        while (scope.regions.size() > MAX_CLEAN_RAM_REGIONS && it.hasNext()) {
            RegionRamState candidate = it.next().getValue();
            if (candidate != keep && !candidate.dirty && candidate.loadedFromDisk && !candidate.loadQueued.get()) {
                it.remove();
            }
        }
    }

    private static int collectFromRegionRam(
            RegionRamState reg,
            int chunkX,
            int chunkZ,
            byte preferredLod,
            List<VclodCodec.RegionEntry> outTopDown
    ) {
        ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> colEntries =
                reg.byColumn.get(ChunkResidencyTable.packColumnPos(chunkX, chunkZ));
        if (colEntries == null || colEntries.isEmpty()) {
            return 0;
        }
        int pref = Math.clamp(preferredLod & 0xFF, 1, 3);
        Map<Integer, VclodCodec.RegionEntry> bestBySy = new HashMap<>();
        for (VclodCodec.RegionEntry e : colEntries.values()) {
            int sy = ChunkResidencyTable.unpackY(e.sectionKey());
            VclodCodec.RegionEntry prev = bestBySy.get(sy);
            if (prev == null || lodDistanceScore(e.lodLevel() & 0xFF, pref)
                    < lodDistanceScore(prev.lodLevel() & 0xFF, pref)) {
                bestBySy.put(sy, e);
            }
        }
        outTopDown.addAll(bestBySy.values());
        outTopDown.sort((a, b) -> Integer.compare(
                ChunkResidencyTable.unpackY(b.sectionKey()),
                ChunkResidencyTable.unpackY(a.sectionKey())));
        return outTopDown.size();
    }

    private static int lodDistanceScore(int lod, int preferredLod) {
        int diff = Math.abs(lod - preferredLod) * 2;
        return lod >= preferredLod ? diff : (diff + 1);
    }
}
