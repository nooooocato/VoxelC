package dev.voxelc.adapter.world;

import dev.voxelc.adapter.world.VclodRegionScopeState.RegionRamState;
import dev.voxelc.adapter.world.VclodRegionScopeState.SectionLodKey;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.lod.MacroCard16;
import dev.voxelc.core.lod.MacroVoxelDownsampler;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pure-v5 persistent {@code .vclod} pyramid disk cache ({@code pyramid_v5/pack_*.vclod5}, FFM
 * {@code Arena.ofShared()} mmap) backed by wait-free {@code 8×8}-chunk RAM region tables at the
 * {@code voxelc-adapter} I/O edge (Track {@code U3} {@code FR-3} &amp; {@code FR-4}).
 *
 * <p>Legacy v4 {@code r.*.vclod} region files are completely retired (zero reads, zero writes;
 * any leftover files from older versions are purged asynchronously on scope activation). Worker
 * lookups ({@link #findSection}) are strictly RAM-only; cold regions load asynchronously on the
 * high-priority {@code LoadDeque} preempting quiescent flushes; dirty regions outside {@code RD + 2}
 * coalesce and RMW-merge into {@code 256 m} v5 pages with CRC32 unchanged-skip SSD wear protection.
 */
public final class VclodRegionDiskCache implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");

    /** Region width in chunks ({@code 8×8} chunks = 64 columns per {@code .vclod} file). */
    public static final int REGION_SIZE_CHUNKS = 8;
    public static final int REGION_SHIFT = 3;

    /** Default fallback age before flushing a stationary dirty region ({@code 60 s}). */
    public static final long DEFAULT_FLUSH_AGE_NANOS = 60_000_000_000L;

    /** Default dirty byte threshold ({@code 256 KiB}) when camera bounds are unset. */
    public static final int DEFAULT_FLUSH_THRESHOLD_BYTES = 256 * 1024;

    /** Hard cap on dirty {@code 8×8} regions retained in RAM before evicting the oldest regenerable region. */
    public static final int MAX_DIRTY_RAM_REGIONS = 128;

    /** Bounded exit flush budget ({@code 240 ms}, leaving safety margin inside the {@code 250 ms} FR-3 gate). */
    public static final long MAX_CLOSE_FLUSH_NANOS = 240_000_000L;

    /** Bounded clean {@code 8×8} LOD 1 region RAM cache (~100–150 MiB max during infinite flight). */
    static final int MAX_CLEAN_RAM_REGIONS = 96;
    /** Brief quiet settle window for partial ({@code < 4} quadrant) pages during async sweeps to cut diagonal RMW. */
    private static final long ASYNC_PARTIAL_PAGE_QUIET_SETTLE_NANOS = 3_000_000_000L;
    private static final int MAX_RECENT_LOADED_QUEUE = 1024;
    private static final int WARM_QUIESCENT_MIN_DIRTY_BYTES = 128 * 1024;

    private static final Comparator<VclodCodec.RegionEntry> DETERMINISTIC_ENTRY_ORDER =
            Comparator.comparingLong(VclodCodec.RegionEntry::sectionKey)
                    .thenComparingInt(e -> e.lodLevel() & 0xFF);

    private final Path baseCacheDir;
    private final long flushAgeNanos;
    private final int flushThresholdBytes;
    private final ConcurrentHashMap<String, VclodRegionScopeState> scopesById = new ConcurrentHashMap<>();
    private final Object scopeAdminLock = new Object();
    private final VclodAsyncIoWorker ioWorker = new VclodAsyncIoWorker();
    private final AtomicBoolean closing = new AtomicBoolean(false);
    private final AtomicBoolean dueSweepQueued = new AtomicBoolean(false);
    private volatile VclodRegionScopeState activeScope;
    private volatile long resourcePackHash;
    private volatile VclodCodec.MaterialKeyLookup materialKeyLookup = VclodCodec.IDENTITY_KEY_LOOKUP;
    private volatile VclodCodec.MaterialIdResolver materialIdResolver = VclodCodec.IDENTITY_ID_RESOLVER;
    private volatile MacroVoxelDownsampler.MaterialUvLookup materialUvLookup;

    private volatile int camChunkX;
    private volatile int camChunkZ;
    private volatile int liveRenderDistanceChunks = -1;

    private final AtomicLong totalDiskWrites = new AtomicLong();
    private final AtomicLong totalBytesWritten = new AtomicLong();
    private final AtomicLong totalBytesGenerated = new AtomicLong();
    private final AtomicLong skippedUnchangedWrites = new AtomicLong();
    private final AtomicLong evictedDirtyRegions = new AtomicLong();
    private final AtomicLong backpressureFlushedRegions = new AtomicLong();
    private final java.util.concurrent.ConcurrentLinkedQueue<VclodPyramidDiskStore> retiredPyramidStores =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final long INBOX_POLL_INTERVAL_NANOS = 1_000_000_000L;
    private volatile long lastInboxPollNanos;
    private final AtomicLong pyramidDataGeneration = new AtomicLong();
    private final Object pyramidScratchLock = new Object();
    private final VclodPyramidDiskStore.MutablePageLoadOutcome reusablePyramidOutcome =
            new VclodPyramidDiskStore.MutablePageLoadOutcome();
    private final java.util.concurrent.atomic.AtomicInteger pendingAsyncLoads =
            new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.ConcurrentLinkedQueue<Long> recentlyLoadedRegionKeys =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<Long> recentlyLoadedSuperNodePageKeys =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<Long> recentlyUpdatedPyramidPageKeys =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.Set<Long> recentlyUpdatedPyramidPageSet = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ConcurrentLinkedQueue<Long> recentlyArchivedLod1TileKeys =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.Set<Long> recentlyArchivedLod1TileSet = ConcurrentHashMap.newKeySet();

    public VclodRegionDiskCache(Path cacheDir) {
        this(cacheDir, DEFAULT_FLUSH_AGE_NANOS, DEFAULT_FLUSH_THRESHOLD_BYTES, 0L);
    }

    public VclodRegionDiskCache(
            Path cacheDir,
            long flushAgeNanos,
            int flushThresholdBytes,
            long ignoredLegacyRateCap
    ) {
        this.baseCacheDir = Objects.requireNonNull(cacheDir, "cacheDir");
        this.flushAgeNanos = Math.max(0L, flushAgeNanos);
        this.flushThresholdBytes = Math.max(1, flushThresholdBytes);
        this.activeScope = getOrCreateScope("");
        discoverExistingPyramidStore(this.activeScope);
        scheduleColdInboxAdoptionBurst(this.activeScope);
        scheduleLegacyV4PurgeAsync(this.activeScope.cacheDir);
    }

    /** Updates live camera chunk coordinates and render distance for quiescent {@code RD + 2} flushing. */
    public void updateCameraBounds(int camChunkX, int camChunkZ, int liveRenderDistanceChunks) {
        this.camChunkX = camChunkX;
        this.camChunkZ = camChunkZ;
        this.liveRenderDistanceChunks = liveRenderDistanceChunks;
    }

    /**
     * Switches the active world/dimension storage subdirectory, queuing an asynchronous background
     * flush of previous scopes so world/portal transitions never stall the Render Thread.
     *
     * <p>Dimensions within the same world family (matching prefix before {@code "__"}) stay warm
     * in RAM for fast portal round-trips, whereas scopes belonging to other worlds are flushed to
     * disk and evicted from {@link #scopesById} so switching across many saves never leaks Java heap.
     */
    public void switchWorldScope(String worldScopeId) {
        String sanitized = sanitizeScopeId(worldScopeId);
        synchronized (scopeAdminLock) {
            VclodRegionScopeState prev = this.activeScope;
            if (prev != null && sanitized.equals(prev.scopeId)) {
                return;
            }
            lastInboxPollNanos = 0L;
            VclodRegionScopeState next = getOrCreateScope(sanitized);
            this.activeScope = next;
            discoverExistingPyramidStore(next);
            scheduleColdInboxAdoptionBurst(next);
            scheduleLegacyV4PurgeAsync(next.cacheDir);
            String nextFamily = worldFamilyKey(sanitized);
            for (VclodRegionScopeState candidate : List.copyOf(scopesById.values())) {
                if (candidate == next) {
                    continue;
                }
                boolean sameWorld = !nextFamily.isEmpty() && nextFamily.equals(worldFamilyKey(candidate.scopeId));
                if (sameWorld) {
                    if (!candidate.dirtyRegionKeys.isEmpty()) {
                        ioWorker.submitFlush(() -> flushScopeAll(candidate, false));
                    }
                } else if (candidate.dirtyRegionKeys.isEmpty()) {
                    retireScopePyramidStore(candidate);
                    candidate.regions.clear();
                    candidate.superNodePages.clear();
                    candidate.superNodeLoadsInFlight.clear();
                    scopesById.remove(candidate.scopeId, candidate);
                } else {
                    ioWorker.submitFlush(() -> flushAndEvictInactiveScope(candidate));
                }
            }
        }
    }

    private void retireScopePyramidStore(VclodRegionScopeState scope) {
        VclodPyramidDiskStore ps = scope.pyramidStore;
        if (ps != null) {
            ps.retireActiveSegmentsBehindQuiescenceFence(true);
            retiredPyramidStores.add(ps);
            scope.pyramidStore = null;
        }
    }

    private void flushAndEvictInactiveScope(VclodRegionScopeState scope) {
        flushScopeAll(scope, false);
        synchronized (scopeAdminLock) {
            VclodRegionScopeState current = this.activeScope;
            if (scope == current) {
                return;
            }
            String activeFamily = current != null ? worldFamilyKey(current.scopeId) : "";
            boolean sameWorld = !activeFamily.isEmpty() && activeFamily.equals(worldFamilyKey(scope.scopeId));
            if (!sameWorld && scope.dirtyRegionKeys.isEmpty()) {
                retireScopePyramidStore(scope);
                scope.regions.clear();
                scope.superNodePages.clear();
                scope.superNodeLoadsInFlight.clear();
                scopesById.remove(scope.scopeId, scope);
            }
        }
    }

    private static String worldFamilyKey(String sanitizedScopeId) {
        if (sanitizedScopeId == null || sanitizedScopeId.isEmpty()) {
            return "";
        }
        int sep = sanitizedScopeId.lastIndexOf("__");
        return sep >= 0 ? sanitizedScopeId.substring(0, sep) : sanitizedScopeId;
    }

    /** Installs the active resource-pack hash and stable {@code (spriteKey, faceRole)} palette adapter. */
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
                for (VclodRegionScopeState s : scopesById.values()) {
                    retireScopePyramidStore(s);
                }
                scopesById.clear();
                this.activeScope = getOrCreateScope(currentScopeId);
                discoverExistingPyramidStore(this.activeScope);
            } else {
                for (VclodRegionScopeState s : scopesById.values()) {
                    s.keyLookup = nextLookup;
                    s.idResolver = nextResolver;
                }
            }
        }
    }

    public Path activeCacheDir() {
        return activeScope.cacheDir;
    }

    /** Resolves the canonical cache directory for any raw world scope ID (e.g. from {@code SelectWorldScreen}). */
    public Path scopeCacheDir(String rawScopeId) {
        String sanitized = sanitizeScopeId(rawScopeId);
        return sanitized.isEmpty() ? baseCacheDir : baseCacheDir.resolve(sanitized);
    }

    /** Returns the active scope's {@code .vclod-inbox} directory for child-JVM baker batches. */
    public Path activeInboxDir() {
        return activeScope.cacheDir.resolve("inbox");
    }

    /** Monotonic counter incremented whenever {@code .vclod} v5 pyramid pages become newly available. */
    public long pyramidDataGeneration() {
        return pyramidDataGeneration.get();
    }

    /** Queues an asynchronous Game-JVM IO-thread adoption of pending {@code .vclod-inbox} batches. */
    public void adoptInboxBatchesAsync() {
        if (closing.get() || pendingAsyncLoads.get() > 0) {
            return;
        }
        VclodRegionScopeState scope = this.activeScope;
        Path inboxDir = scope.cacheDir.resolve("inbox");
        if (!Files.isDirectory(inboxDir)) {
            return;
        }
        ioWorker.submitFlush(() -> {
            if (!closing.get() && pendingAsyncLoads.get() == 0) {
                adoptInboxForScopeOnIoThread(scope, 4);
            }
        });
    }

    /** Synchronously adopts up to {@code maxFiles} {@code .vclod-inbox} batches for the active scope. */
    public VclodInboxAdopter.AdoptResult adoptInboxBatchesSync(int maxFiles) {
        if (closing.get()) {
            return VclodInboxAdopter.AdoptResult.EMPTY;
        }
        return adoptInboxForScopeOnIoThread(this.activeScope, maxFiles);
    }

    private VclodInboxAdopter.AdoptResult adoptInboxForScopeOnIoThread(VclodRegionScopeState scope, int maxFiles) {
        Path inboxDir = scope.cacheDir.resolve("inbox");
        if (!Files.isDirectory(inboxDir)) {
            return VclodInboxAdopter.AdoptResult.EMPTY;
        }
        VclodPyramidDiskStore store = ensurePyramidStore(scope, false);
        if (store == null) {
            return VclodInboxAdopter.AdoptResult.EMPTY;
        }
        VclodInboxAdopter.AdoptResult res = VclodInboxAdopter.adoptPendingBatches(inboxDir, store, maxFiles);
        if (res.adoptedPages() > 0) {
            registerPyramidStoreRegions(scope, store, true);
            tryCompactStoreOnIoThread(store);
        }
        return res;
    }

    private void scheduleLegacyV4PurgeAsync(Path scopeCacheDir) {
        if (closing.get() || scopeCacheDir == null || !Files.isDirectory(scopeCacheDir)) {
            return;
        }
        ioWorker.submitFlush(() -> purgeLegacyV4Files(scopeCacheDir));
    }

    private static void purgeLegacyV4Files(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            stream.forEach(p -> {
                String name = p.getFileName().toString();
                if (name.startsWith("r.") && (name.endsWith(".vclod") || name.endsWith(".vclod.tmp"))) {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException _) {
                        // Best-effort cleanup of retired legacy v4 region files.
                    }
                }
            });
        } catch (IOException _) {
            // Ignore directory listing errors during legacy cleanup.
        }
    }

    private void scheduleColdInboxAdoptionBurst(VclodRegionScopeState scope) {
        if (closing.get() || scope == null) {
            return;
        }
        Path inboxDir = scope.cacheDir.resolve("inbox");
        if (!Files.isDirectory(inboxDir)) {
            return;
        }
        ioWorker.submitLoad(() -> {
            if (closing.get() || this.activeScope != scope) {
                return;
            }
            VclodInboxAdopter.AdoptResult res = adoptInboxForScopeOnIoThread(scope, 64);
            if (res.adoptedFiles() >= 64 && !closing.get() && this.activeScope == scope) {
                scheduleColdInboxAdoptionBurst(scope);
            }
        });
    }

    private void discoverExistingPyramidStore(VclodRegionScopeState scope) {
        if (closing.get() || !Files.isDirectory(scope.pyramidDir())) {
            return;
        }
        VclodPyramidDiskStore store = ensurePyramidStore(scope, false);
        if (store != null) {
            registerPyramidStoreRegions(scope, store, false);
            schedulePendingParentRollupBackfill(scope, store);
            ioWorker.submitFlush(() -> {
                if (!closing.get() && scope.pyramidStore == store) {
                    tryCompactStoreOnIoThread(store);
                }
            });
        }
    }

    private void schedulePendingParentRollupBackfill(VclodRegionScopeState scope, VclodPyramidDiskStore store) {
        if (closing.get() || scope == null || store == null) {
            return;
        }
        long[] missingPages = store.findLod1PagesMissingParentRollup();
        if (missingPages.length == 0) {
            return;
        }
        enqueueNextParentRollupBackfill(scope, store, missingPages, 0);
    }

    private void enqueueNextParentRollupBackfill(
            VclodRegionScopeState scope, VclodPyramidDiskStore store, long[] missingPages, int index) {
        if (closing.get() || index >= missingPages.length || scope.pyramidStore != store) {
            return;
        }
        ioWorker.submitFlush(() -> {
            if (closing.get() || scope.pyramidStore != store) {
                return;
            }
            if (ioWorker.hasQueuedLoads() || pendingAsyncLoads.get() > 0) {
                enqueueNextParentRollupBackfill(scope, store, missingPages, index);
                return;
            }
            long coord = missingPages[index];
            if (!scope.rollupBackfillAttemptedPages.contains(coord)) {
                int px = unpackRegionX(coord);
                int pz = unpackRegionZ(coord);
                boolean completed = rollupMissingParentsForPageOnIoThread(scope, store, px, pz);
                if (!completed) {
                    if (!closing.get() && scope.pyramidStore == store) {
                        enqueueNextParentRollupBackfill(scope, store, missingPages, index);
                    }
                    return;
                }
                scope.rollupBackfillAttemptedPages.add(coord);
            }
            enqueueNextParentRollupBackfill(scope, store, missingPages, index + 1);
        });
    }

    private boolean rollupMissingParentsForPageOnIoThread(
            VclodRegionScopeState scope, VclodPyramidDiskStore store, int pageX, int pageZ) {
        if (closing.get() || !store.hasPage(1, pageX, pageZ)) {
            return true;
        }
        BooleanSupplier loadPreemptCheck = () -> closing.get() || ioWorker.hasQueuedLoads() || pendingAsyncLoads.get() > 0;
        if (loadPreemptCheck.getAsBoolean()) {
            return false;
        }
        List<VclodV5Codec.PageNodeEntry> lod1Nodes = new ArrayList<>();
        synchronized (pyramidScratchLock) {
            if (store.loadPageIntoOffHeapScratch(
                    1, pageX, pageZ, scope.idResolver, null, false, reusablePyramidOutcome)
                    && reusablePyramidOutcome.hit()) {
                Map<Long, VclodV5Codec.PageNodeEntry> map = new LinkedHashMap<>();
                extractExistingPageNodesFromScratch(store.offHeapScratch(), map);
                lod1Nodes.addAll(map.values());
            }
        }
        if (lod1Nodes.isEmpty()) {
            return true;
        }
        lod1Nodes.sort(Comparator.comparingLong(VclodV5Codec.PageNodeEntry::nodeKey));
        try {
            int levelsWritten = store.rollupParentsFromLod1Unbounded(
                    pageX, pageZ, lod1Nodes, scope.keyLookup, loadPreemptCheck);
            if (levelsWritten > 0) {
                for (int lod = 2; lod <= 4; lod++) {
                    if (store.hasPage(lod, pageX, pageZ)) {
                        long pk = VclodV5Codec.packPageKey(lod, pageX, pageZ);
                        scope.knownPageKeys.add(pk);
                        scope.superNodePages.remove(pk);
                    }
                }
                pyramidDataGeneration.incrementAndGet();
                recordPyramidPageUpdatedNotification(packRegionKey(pageX, pageZ));
            }
            return !loadPreemptCheck.getAsBoolean();
        } catch (IOException ex) {
            LOGGER.warn("VoxelC failed background LOD 2..4 parent rollup for page ({}, {}): {}",
                    pageX, pageZ, ex.getMessage());
            return true;
        }
    }

    private void tryCompactStoreOnIoThread(VclodPyramidDiskStore store) {
        if (store == null || closing.get() || ioWorker.hasQueuedLoads() || pendingAsyncLoads.get() > 0) {
            return;
        }
        try {
            int retired = store.compactIfFragmented();
            if (retired > 0) {
                LOGGER.info("VoxelC compacted {} fragmented pyramid_v5 segment(s) (live={} KiB).",
                        retired, store.liveIndexedRecordBytes() / 1024L);
            }
        } catch (IOException ex) {
            LOGGER.warn("VoxelC pyramid_v5 compaction skipped: {}", ex.getMessage());
        }
    }

    private void registerPyramidStoreRegions(
            VclodRegionScopeState scope, VclodPyramidDiskStore store, boolean mergeIntoLoadedRegions) {
        long[] pageKeys = store.knownPageKeysSnapshot();
        if (pageKeys.length == 0) {
            return;
        }
        boolean anyChanged = false;
        for (long pk : pageKeys) {
            if (scope.knownPageKeys.add(pk)) {
                anyChanged = true;
            }
            int px = VclodV5Codec.unpackPageX(pk);
            int pz = VclodV5Codec.unpackPageZ(pk);
            long pageCoord = packRegionKey(px, pz);
            scope.knownPyramidPageCoords.add(pageCoord);
            if (mergeIntoLoadedRegions) {
                recordPyramidPageUpdatedNotification(pageCoord);
            }
            if (mergeIntoLoadedRegions && VclodV5Codec.unpackLodLevel(pk) >= 2) {
                scope.superNodePages.remove(pk);
            }
            int baseRx = px << 1;
            int baseRz = pz << 1;
            for (int dz = 0; dz < 2; dz++) {
                for (int dx = 0; dx < 2; dx++) {
                    long rKey = packRegionKey(baseRx + dx, baseRz + dz);
                    scope.knownPersistedRegionKeys.add(rKey);
                    if (scope.knownRegionKeys.add(rKey)) {
                        anyChanged = true;
                    }
                    if (mergeIntoLoadedRegions) {
                        RegionRamState existing = scope.regions.get(rKey);
                        if (existing != null && existing.loadedFromDisk) {
                            synchronized (existing.ioMonitor) {
                                loadPyramidPagesIntoRegionRam(scope, existing);
                            }
                            anyChanged = true;
                        }
                    }
                }
            }
        }
        if (anyChanged || mergeIntoLoadedRegions) {
            pyramidDataGeneration.incrementAndGet();
        }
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

    public static long packRegionKey(int regionX, int regionZ) {
        return (((long) regionX) << 32) | (regionZ & 0xFFFFFFFFL);
    }

    public static int unpackRegionX(long packed) {
        return (int) (packed >>> 32);
    }

    public static int unpackRegionZ(long packed) {
        return (int) packed;
    }

    /** Installs the live Tier-A/Tier-B UV lookup used when expanding cached {@code MacroCard16} proxies. */
    public void setMaterialUvLookup(MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        this.materialUvLookup = uvLookup;
    }

    /** Returns the live Tier-A/Tier-B UV lookup, or {@code null} in headless tests. */
    public MacroVoxelDownsampler.MaterialUvLookup materialUvLookup() {
        return this.materialUvLookup;
    }

    /** Stages a downsampled macro-section into write-behind coalescing RAM (0 disk I/O). */
    public void putDownsampledSection(
            long sectionKey,
            MacroVoxelDownsampler.DownsampledSection section,
            short visibilityMask,
            byte uniformLight,
            long nowNanos
    ) {
        Objects.requireNonNull(section, "section");
        int[] cardsCopy = section.macroCards16().length > 0
                ? java.util.Arrays.copyOf(section.macroCards16(), section.macroCards16().length)
                : new int[0];
        putEntry(new VclodCodec.RegionEntry(
                sectionKey,
                (byte) section.lodLevel(),
                visibilityMask,
                uniformLight,
                section.packedVoxelQuads(),
                java.util.Arrays.copyOf(section.biomePalette(), section.biomePaletteCount()),
                cardsCopy), nowNanos);
    }

    /** Advances Render-Thread quiescence epoch and reclaims retired FFM segments/stores asynchronously on the IO thread. */
    public void onRenderFrameEpoch(long frameIndex) {
        if (closing.get()) {
            return;
        }
        for (VclodRegionScopeState scope : scopesById.values()) {
            VclodPyramidDiskStore store = scope.pyramidStore;
            if (store != null) {
                store.advanceRenderEpoch(frameIndex);
                if (frameIndex >= 3L) {
                    store.acknowledgeRenderEpoch(frameIndex - 3L);
                }
                if (store.pendingRetiredSegmentCount() > 0) {
                    ioWorker.submitFlush(store::reclaimQuiescedSegmentsOnIoThread);
                }
            }
        }
        if (!retiredPyramidStores.isEmpty()) {
            for (VclodPyramidDiskStore old : retiredPyramidStores) {
                old.advanceRenderEpoch(frameIndex);
                if (frameIndex >= 3L) {
                    old.acknowledgeRenderEpoch(frameIndex - 3L);
                }
            }
            ioWorker.submitFlush(() -> {
                Iterator<VclodPyramidDiskStore> it = retiredPyramidStores.iterator();
                while (it.hasNext()) {
                    VclodPyramidDiskStore old = it.next();
                    old.reclaimQuiescedSegmentsOnIoThread();
                    if (old.pendingRetiredSegmentCount() == 0) {
                        old.close();
                        it.remove();
                    }
                }
            });
        }
    }

    /** Returns the finest available on-disk/RAM pyramid LOD for {@code parentNodeKey}, or {@code fallbackLod}. */
    public int finestAvailablePyramidLod(long parentNodeKey, int desiredTargetLod, int fallbackLod) {
        int sx = PackedNodeKey.originSectionX(parentNodeKey);
        int sz = PackedNodeKey.originSectionZ(parentNodeKey);
        VclodPyramidDiskStore store = this.activeScope.pyramidStore;
        if (store != null) {
            int px = VclodV5Codec.pageCoordFromChunk(sx);
            int pz = VclodV5Codec.pageCoordFromChunk(sz);
            for (int lod = Math.max(1, desiredTargetLod); lod < fallbackLod; lod++) {
                if (store.hasPage(lod, px, pz)) {
                    return lod;
                }
            }
        }
        int rx = sx >> REGION_SHIFT;
        int rz = sz >> REGION_SHIFT;
        if (hasRegionData(rx, rz)) {
            return Math.max(1, desiredTargetLod);
        }
        return fallbackLod;
    }

    private VclodPyramidDiskStore ensurePyramidStore(VclodRegionScopeState scope, boolean allowWhileClosing) {
        VclodPyramidDiskStore existing = scope.pyramidStore;
        if (existing != null) {
            return existing;
        }
        synchronized (scopeAdminLock) {
            if (scope.pyramidStore != null || (!allowWhileClosing && closing.get())) {
                return scope.pyramidStore;
            }
            try {
                scope.pyramidStore = new VclodPyramidDiskStore(
                        scope.pyramidDir(), VclodV5Codec.CURRENT_GEOMETRY_EPOCH, scope.resourcePackHash);
            } catch (IOException ex) {
                LOGGER.warn("VoxelC failed to open .vclod v5 pyramid store: {}", ex.getMessage());
            }
            return scope.pyramidStore;
        }
    }

    /** Stages a raw {@link VclodCodec.RegionEntry} into write-behind coalescing RAM (0 disk I/O). */
    public void putEntry(VclodCodec.RegionEntry entry, long nowNanos) {
        Objects.requireNonNull(entry, "entry");
        int sx = VclodCodec.unpackV4X(entry.sectionKey());
        int sz = VclodCodec.unpackV4Z(entry.sectionKey());
        int rx = sx >> REGION_SHIFT;
        int rz = sz >> REGION_SHIFT;
        long rKey = packRegionKey(rx, rz);
        long colKey = VclodCodec.packV4ColumnKey(sx, sz);
        SectionLodKey subKey = new SectionLodKey(entry.sectionKey(), entry.lodLevel());

        VclodRegionScopeState scope = this.activeScope;
        boolean persistedOnDisk = scope.knownPersistedRegionKeys.contains(rKey);
        RegionRamState reg = scope.getOrCreateRegion(rx, rz, rKey);
        totalBytesGenerated.addAndGet(Math.max(0, entry.rawByteEstimate()));
        synchronized (reg.stateLock) {
            if (!persistedOnDisk) {
                reg.loadedFromDisk = true;
            } else {
                reg.hasPreExistingDiskData = true;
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
            reg.lastDirtyNanos = nowNanos;
            reg.dirtyLodMask |= 1 << Math.clamp(entry.lodLevel() & 0xFF, 1, 4);
            scope.dirtyRegionKeys.add(rKey);
        }
        boolean addedRegion = scope.knownRegionKeys.add(rKey);
        if (addedRegion) {
            long pageCoord = packRegionKey(rx >> 1, rz >> 1);
            if (!scope.knownPyramidPageCoords.contains(pageCoord)) {
                pyramidDataGeneration.incrementAndGet();
            }
        }
        if ((entry.lodLevel() & 0xFF) == 1) {
            recordLod1TileArchivedNotification(packRegionKey(sx >> 2, sz >> 2));
        }
        enforceDirtyRegionCap(scope, rKey);
    }

    private void enforceDirtyRegionCap(VclodRegionScopeState scope, long keepRegionKey) {
        while (scope.dirtyRegionKeys.size() > MAX_DIRTY_RAM_REGIONS) {
            long oldestKey = Long.MIN_VALUE;
            long oldestNanos = Long.MAX_VALUE;
            RegionRamState oldestReg = null;
            for (Long candidateKey : scope.dirtyRegionKeys) {
                if (candidateKey == keepRegionKey) {
                    continue;
                }
                RegionRamState reg = scope.regions.get(candidateKey);
                if (reg == null) {
                    scope.dirtyRegionKeys.remove(candidateKey);
                    continue;
                }
                long firstDirty = reg.firstDirtyNanos;
                if (oldestReg == null || firstDirty < oldestNanos) {
                    oldestNanos = firstDirty;
                    oldestKey = candidateKey;
                    oldestReg = reg;
                }
            }
            if (oldestReg == null) {
                break;
            }
            int oldestPx = oldestReg.regionX >> 1;
            int oldestPz = oldestReg.regionZ >> 1;
            List<RegionRamState> pageSiblings = collectDirtyPageSiblings(scope, oldestPx, oldestPz, keepRegionKey);
            if (pageSiblings.isEmpty()) {
                pageSiblings.add(oldestReg);
            }
            for (RegionRamState sib : pageSiblings) {
                scope.dirtyRegionKeys.remove(sib.regionKey);
            }
            // FR-4: Replace silent drop at MAX_DIRTY_RAM_REGIONS with forced coalesced 16x16 page flush!
            long bpPageKey = packRegionKey(oldestPx, oldestPz);
            boolean queued = !closing.get()
                    && scope.backpressurePagesInFlight.add(bpPageKey)
                    && ioWorker.submitFlush(() -> {
                        try {
                            flushPageGroupToPyramid(scope, oldestPx, oldestPz, pageSiblings, false, false);
                        } finally {
                            scope.backpressurePagesInFlight.remove(bpPageKey);
                        }
                    });
            if (queued) {
                backpressureFlushedRegions.addAndGet(pageSiblings.size());
            } else if (!closing.get() && scope.backpressurePagesInFlight.contains(bpPageKey)) {
                backpressureFlushedRegions.addAndGet(pageSiblings.size());
            } else {
                scope.backpressurePagesInFlight.remove(bpPageKey);
                for (RegionRamState sib : pageSiblings) {
                    synchronized (sib.stateLock) {
                        sib.dirty = false;
                        sib.estimatedDirtyBytes = 0;
                    }
                    scope.regions.remove(sib.regionKey, sib);
                }
                evictedDirtyRegions.addAndGet(pageSiblings.size());
            }
        }
    }

    private static List<RegionRamState> collectDirtyPageSiblings(
            VclodRegionScopeState scope, int pageX, int pageZ, long excludeRegionKey) {
        List<RegionRamState> out = new ArrayList<>(4);
        int baseRx = pageX << 1;
        int baseRz = pageZ << 1;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                long rKey = packRegionKey(baseRx + dx, baseRz + dz);
                if (rKey == excludeRegionKey || !scope.dirtyRegionKeys.contains(rKey)) {
                    continue;
                }
                RegionRamState reg = scope.regions.get(rKey);
                if (reg != null && reg.dirty) {
                    out.add(reg);
                }
            }
        }
        return out;
    }

    public int loadedRamRegionCount() {
        int count = 0;
        for (RegionRamState reg : activeScope.regions.values()) {
            if (reg.loadedFromDisk) {
                count++;
            }
        }
        return count;
    }

    public boolean hasAnyKnownRegions() {
        return !activeScope.knownRegionKeys.isEmpty();
    }

    /** Wait-free check whether the active scope has any indexed {@code pyramid_v5} pages on disk. */
    public boolean hasAnyKnownPyramidPages() {
        return !activeScope.knownPyramidPageCoords.isEmpty();
    }

    /** Wait-free check whether the active scope has any persisted pyramid page or pure-RAM {@code LOD 1} region. */
    public boolean hasAnyKnownHorizonData() {
        VclodRegionScopeState scope = this.activeScope;
        return !scope.knownPyramidPageCoords.isEmpty() || !scope.knownRegionKeys.isEmpty();
    }

    /** Wait-free O(1) check whether {@code 256 m} page {@code (pageX, pageZ)} is persisted in {@code pyramid_v5}. */
    public boolean hasPersistedPyramidPage(int pageX, int pageZ) {
        return activeScope.knownPyramidPageCoords.contains(packRegionKey(pageX, pageZ));
    }

    /** Wait-free O(1) check whether {@code 8×8} region {@code (regionX, regionZ)} has been persisted to {@code pyramid_v5}. */
    public boolean hasPersistedRegion(int regionX, int regionZ) {
        return activeScope.knownPersistedRegionKeys.contains(packRegionKey(regionX, regionZ));
    }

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

    /** Queues a high-priority asynchronous disk load onto {@code LoadDeque} (strictly preempts flushes). */
    public void requestAsyncRegionLoad(int regionX, int regionZ) {
        requestAsyncRegionLoadInternal(regionX, regionZ, false);
    }

    /** Queues a fast {@code LOD 1}-only asynchronous disk load onto {@code LoadDeque} (skips slicing {@code LOD 2..4}). */
    public void requestAsyncLod1RegionLoad(int regionX, int regionZ) {
        requestAsyncRegionLoadInternal(regionX, regionZ, true);
    }

    private void requestAsyncRegionLoadInternal(int regionX, int regionZ, boolean lod1Only) {
        long rKey = packRegionKey(regionX, regionZ);
        VclodRegionScopeState scope = this.activeScope;
        if (!scope.knownRegionKeys.contains(rKey)) {
            return;
        }
        RegionRamState reg = scope.getOrCreateRegion(regionX, regionZ, rKey);
        if (reg.loadedFromDisk || !reg.loadQueued.compareAndSet(false, true)) {
            return;
        }
        pendingAsyncLoads.incrementAndGet();
        if (!ioWorker.submitLoad(() -> {
            try {
                if (!closing.get()) {
                    loadRegionIntoRam(scope, reg, lod1Only);
                }
            } finally {
                pendingAsyncLoads.decrementAndGet();
            }
        })) {
            pendingAsyncLoads.decrementAndGet();
            reg.loadQueued.set(false);
        }
    }

    /** Returns a snapshot of packed {@code (pageX, pageZ)} coordinates known in the active scope's pyramid store. */
    public long[] knownPyramidPageCoordsSnapshot() {
        VclodRegionScopeState scope = this.activeScope;
        if (scope.knownPyramidPageCoords.isEmpty()) {
            return new long[0];
        }
        List<Long> copy = new ArrayList<>(scope.knownPyramidPageCoords);
        long[] out = new long[copy.size()];
        for (int i = 0; i < copy.size(); i++) {
            out[i] = copy.get(i);
        }
        return out;
    }

    /**
     * Returns a unified snapshot of packed {@code (pageX, pageZ)} coordinates for all {@code 256 m}
     * pages that have either persisted {@code pyramid_v5} data OR unpersisted pure-RAM {@code LOD 1} regions.
     */
    public long[] knownHorizonPageCoordsSnapshot() {
        VclodRegionScopeState scope = this.activeScope;
        if (scope.knownPyramidPageCoords.isEmpty() && scope.knownRegionKeys.isEmpty()) {
            return new long[0];
        }
        Set<Long> merged = new HashSet<>(scope.knownPyramidPageCoords);
        for (Long rKey : scope.knownRegionKeys) {
            int rx = unpackRegionX(rKey);
            int rz = unpackRegionZ(rKey);
            merged.add(packRegionKey(rx >> 1, rz >> 1));
        }
        long[] out = new long[merged.size()];
        int i = 0;
        for (Long coord : merged) {
            out[i++] = coord;
        }
        return out;
    }

    /** Wait-free O(1) check whether pyramid page {@code (lodLevel, pageX, pageZ)} exists on disk. */
    public boolean hasPyramidPage(int lodLevel, int pageX, int pageZ) {
        return activeScope.knownPageKeys.contains(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ));
    }

    /** Wait-free O(1) check whether canonical {@code LOD 2..4} super-node page is warm in RAM (or absent on disk). */
    public boolean isSuperNodePageLoaded(int lodLevel, int pageX, int pageZ) {
        if (lodLevel < 2 || lodLevel > 4) {
            return true;
        }
        long pk = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        VclodRegionScopeState scope = this.activeScope;
        if (!scope.knownPageKeys.contains(pk)) {
            return true;
        }
        return scope.superNodePages.containsKey(pk);
    }

    /** Wait-free O(1) lookup of cached canonical {@code LOD 2..4} super-node entries, or {@code null} if cold. */
    public List<VclodV5Codec.PageNodeEntry> getSuperNodePageEntries(int lodLevel, int pageX, int pageZ) {
        if (lodLevel < 2 || lodLevel > 4) {
            return null;
        }
        return activeScope.superNodePages.get(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ));
    }

    /** Queues a single-page {@code LOD 2..4} super-node decode onto {@code LoadDeque} (zero {@code LOD 1} decode). */
    public boolean requestAsyncSuperNodePageLoad(int lodLevel, int pageX, int pageZ) {
        if (closing.get() || lodLevel < 2 || lodLevel > 4) {
            return false;
        }
        long pk = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        VclodRegionScopeState scope = this.activeScope;
        if (!scope.knownPageKeys.contains(pk) || scope.superNodePages.containsKey(pk)) {
            return false;
        }
        if (!scope.superNodeLoadsInFlight.add(pk)) {
            return false;
        }
        pendingAsyncLoads.incrementAndGet();
        if (!ioWorker.submitLoad(() -> {
            try {
                if (!closing.get()) {
                    loadSuperNodePageInternal(scope, lodLevel, pageX, pageZ);
                }
            } finally {
                scope.superNodeLoadsInFlight.remove(pk);
                pendingAsyncLoads.decrementAndGet();
            }
        })) {
            scope.superNodeLoadsInFlight.remove(pk);
            pendingAsyncLoads.decrementAndGet();
            return false;
        }
        return true;
    }

    /** Synchronously decodes and caches canonical {@code LOD 2..4} super-node entries for {@code (pageX, pageZ)}. */
    public List<VclodV5Codec.PageNodeEntry> loadSuperNodePageSync(int lodLevel, int pageX, int pageZ) {
        return loadSuperNodePageInternal(this.activeScope, lodLevel, pageX, pageZ);
    }

    private List<VclodV5Codec.PageNodeEntry> loadSuperNodePageInternal(
            VclodRegionScopeState scope, int lodLevel, int pageX, int pageZ) {
        if (closing.get() || scope == null || lodLevel < 2 || lodLevel > 4) {
            return List.of();
        }
        VclodPyramidDiskStore store = scope.pyramidStore;
        if (store == null && Files.isDirectory(scope.pyramidDir())) {
            store = ensurePyramidStore(scope, false);
        }
        if (store == null) {
            return List.of();
        }
        List<VclodV5Codec.PageNodeEntry> entries = VclodSuperNodePageCache.loadPage(
                scope, store, lodLevel, pageX, pageZ, pyramidScratchLock, reusablePyramidOutcome,
                this.camChunkX, this.camChunkZ);
        if (recentlyLoadedSuperNodePageKeys.size() < MAX_RECENT_LOADED_QUEUE) {
            recentlyLoadedSuperNodePageKeys.add(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ));
        }
        return entries;
    }

    /** Drains packed {@code VclodV5Codec.packPageKey(lod, px, pz)} keys of super-node pages newly loaded in RAM. */
    public int drainRecentlyLoadedSuperNodePages(java.util.function.LongConsumer consumer) {
        if (consumer == null) {
            return 0;
        }
        int drained = 0;
        Long key;
        while ((key = recentlyLoadedSuperNodePageKeys.poll()) != null) {
            consumer.accept(key);
            drained++;
        }
        return drained;
    }

    /** Returns {@code true} while one or more asynchronous cold-region disk loads are queued or executing. */
    public boolean hasPendingAsyncLoads() {
        return pendingAsyncLoads.get() > 0;
    }

    /** Drains packed {@code (rx, rz)} keys of regions newly populated in RAM since the last drain. */
    public int drainRecentlyLoadedRegions(java.util.function.LongConsumer consumer) {
        if (consumer == null) {
            return 0;
        }
        int drained = 0;
        Long key;
        while ((key = recentlyLoadedRegionKeys.poll()) != null) {
            consumer.accept(key);
            drained++;
        }
        return drained;
    }

    private void recordRegionLoadedNotification(long regionKey) {
        if (recentlyLoadedRegionKeys.size() < MAX_RECENT_LOADED_QUEUE) {
            recentlyLoadedRegionKeys.add(regionKey);
        }
    }

    /** Drains packed {@code (pageX, pageZ)} keys of pyramid pages whose persisted data changed since last drain. */
    public int drainRecentlyUpdatedPyramidPages(java.util.function.LongConsumer consumer) {
        if (consumer == null) {
            return 0;
        }
        int drained = 0;
        Long key;
        while ((key = recentlyUpdatedPyramidPageKeys.poll()) != null) {
            recentlyUpdatedPyramidPageSet.remove(key);
            consumer.accept(key);
            drained++;
        }
        return drained;
    }

    private void recordPyramidPageUpdatedNotification(long pageCoordKey) {
        if (recentlyUpdatedPyramidPageKeys.size() < MAX_RECENT_LOADED_QUEUE
                && recentlyUpdatedPyramidPageSet.add(pageCoordKey)) {
            recentlyUpdatedPyramidPageKeys.add(pageCoordKey);
        }
    }

    /** Drains packed {@code (tx4, tz4)} keys of {@code 4×4}-chunk tiles that received new live {@code LOD 1} entries. */
    public int drainRecentlyArchivedLod1Tiles(java.util.function.LongConsumer consumer) {
        if (consumer == null) {
            return 0;
        }
        int drained = 0;
        Long key;
        while ((key = recentlyArchivedLod1TileKeys.poll()) != null) {
            recentlyArchivedLod1TileSet.remove(key);
            consumer.accept(key);
            drained++;
        }
        return drained;
    }

    private void recordLod1TileArchivedNotification(long tile4Key) {
        if (recentlyArchivedLod1TileKeys.size() < MAX_RECENT_LOADED_QUEUE
                && recentlyArchivedLod1TileSet.add(tile4Key)) {
            recentlyArchivedLod1TileKeys.add(tile4Key);
        }
    }

    /** Strictly RAM-only wait-free lookup (0 locks, 0 disk I/O). */
    public VclodCodec.RegionEntry findSectionInRam(long sectionKey, byte lodLevel) {
        int rx = VclodCodec.unpackV4X(sectionKey) >> REGION_SHIFT;
        int rz = VclodCodec.unpackV4Z(sectionKey) >> REGION_SHIFT;
        RegionRamState reg = activeScope.regions.get(packRegionKey(rx, rz));
        return reg != null ? reg.byKey.get(new SectionLodKey(sectionKey, lodLevel)) : null;
    }

    /** Wait-free check whether column {@code (chunkX, chunkZ)} has any cached entries in RAM. */
    public boolean hasLoadedColumnData(int chunkX, int chunkZ) {
        RegionRamState reg = activeScope.regions.get(packRegionKey(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT));
        if (reg == null) {
            return false;
        }
        ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> col =
                reg.byColumn.get(VclodCodec.packV4ColumnKey(chunkX, chunkZ));
        return col != null && !col.isEmpty();
    }

    /** Wait-free, zero-disk-I/O column lookup for {@link VclodHorizonStreamer} on the Render Thread. */
    public int collectLoadedColumnBestLodEntries(
            int chunkX, int chunkZ, byte preferredLod, List<VclodCodec.RegionEntry> outTopDown) {
        return collectLoadedColumnBestLodEntries(chunkX, chunkZ, preferredLod, 4, outTopDown);
    }

    /**
     * Wait-free, zero-disk-I/O column-uniform lookup capped strictly to {@code [1..maxAllowedLod]}.
     * Guarantees zero disallowed-LOD leaks (e.g. {@code LOD 2} under Track {@code U1}) and zero
     * mixed-LOD columns.
     */
    public int collectLoadedColumnBestLodEntries(
            int chunkX, int chunkZ, byte preferredLod, int maxAllowedLod, List<VclodCodec.RegionEntry> outTopDown) {
        outTopDown.clear();
        if (maxAllowedLod <= 0) {
            return 0;
        }
        RegionRamState reg = activeScope.regions.get(packRegionKey(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT));
        return reg != null ? collectFromRegionRam(reg, chunkX, chunkZ, preferredLod, maxAllowedLod, true, outTopDown) : 0;
    }

    /**
     * Strictly RAM-only worker lookup by exact {@code (sectionKey, lodLevel)}: NEVER performs
     * synchronous disk I/O or waits on {@code reg.ioMonitor} so mesher workers never stall.
     */
    public VclodCodec.RegionEntry findSection(long sectionKey, byte lodLevel) {
        return findSectionInRam(sectionKey, lodLevel);
    }

    /** Strictly RAM-only lookup for the closest available {@code LOD 1..4} cached entry for {@code sectionKey}. */
    public VclodCodec.RegionEntry findNearestLodSection(long sectionKey, byte preferredLod) {
        return findNearestLodSection(sectionKey, preferredLod, 4);
    }

    /** Strictly RAM-only lookup for the closest available {@code LOD 1..maxAllowedLod} cached entry. */
    public VclodCodec.RegionEntry findNearestLodSection(long sectionKey, byte preferredLod, int maxAllowedLod) {
        if (maxAllowedLod <= 0) {
            return null;
        }
        int cap = Math.clamp(maxAllowedLod, 1, 4);
        int pref = Math.clamp(preferredLod & 0xFF, 1, cap);
        VclodCodec.RegionEntry exact = findSectionInRam(sectionKey, (byte) pref);
        if (exact != null) {
            return exact;
        }
        for (int delta = 1; delta <= 3; delta++) {
            if (pref + delta <= cap) {
                VclodCodec.RegionEntry coarser = findSectionInRam(sectionKey, (byte) (pref + delta));
                if (coarser != null) {
                    return coarser;
                }
            }
            if (pref - delta >= 1) {
                VclodCodec.RegionEntry finer = findSectionInRam(sectionKey, (byte) (pref - delta));
                if (finer != null) {
                    return finer;
                }
            }
        }
        return null;
    }

    /** Collects the best available {@code LOD 1..3} entry per section Y top-down (loads on demand for tests). */
    public int collectColumnBestLodEntries(
            int chunkX, int chunkZ, byte preferredLod, List<VclodCodec.RegionEntry> outTopDown) {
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
        return collectFromRegionRam(reg, chunkX, chunkZ, preferredLod, 4, false, outTopDown);
    }

    /** Schedules a non-blocking single-page-yielding background quiescent-region flush &amp; inbox-adoption sweep. */
    public void scheduleDueFlushesAsync(long nowNanos) {
        VclodRegionScopeState scope = this.activeScope;
        boolean hasDirty = !scope.dirtyRegionKeys.isEmpty();
        boolean inboxPollDue = !closing.get()
                && (lastInboxPollNanos == 0L || (nowNanos - lastInboxPollNanos) >= INBOX_POLL_INTERVAL_NANOS);
        if ((!hasDirty && !inboxPollDue) || !dueSweepQueued.compareAndSet(false, true)) {
            return;
        }
        if (!ioWorker.submitFlush(() -> {
            boolean rescheduleContinuation = false;
            try {
                if (ioWorker.hasQueuedLoads()) {
                    rescheduleContinuation = !closing.get() && (!scope.dirtyRegionKeys.isEmpty() || inboxPollDue);
                } else {
                    if (hasDirty) {
                        int flushed = flushDueRegionsInternal(
                                scope, nowNanos, 1, true, ASYNC_PARTIAL_PAGE_QUIET_SETTLE_NANOS);
                        if (!closing.get() && (ioWorker.hasQueuedLoads()
                                || (flushed > 0 && hasAnyDuePage(
                                        scope, nowNanos, ASYNC_PARTIAL_PAGE_QUIET_SETTLE_NANOS)))) {
                            // Yield back to VclodAsyncIoWorker between pages so LoadDeque strictly preempts!
                            rescheduleContinuation = true;
                            if (flushed > 0 && scope.pyramidStore != null && scope.pyramidStore.isCompactionDue()) {
                                tryCompactStoreOnIoThread(scope.pyramidStore);
                            }
                        } else if (flushed > 0) {
                            tryCompactStoreOnIoThread(scope.pyramidStore);
                        }
                    }
                    if (inboxPollDue && !closing.get() && !ioWorker.hasQueuedLoads() && pendingAsyncLoads.get() == 0) {
                        lastInboxPollNanos = nowNanos;
                        adoptInboxForScopeOnIoThread(scope, 16);
                    }
                }
            } finally {
                dueSweepQueued.set(false);
            }
            if (rescheduleContinuation && !closing.get() && this.activeScope == scope) {
                scheduleDueFlushesAsync(nowNanos);
            }
        })) {
            dueSweepQueued.set(false);
        }
    }

    /** Queues an asynchronous flush of all dirty regions in the active scope onto {@code QuiescentFlushDeque}. */
    public void flushAllAsync() {
        VclodRegionScopeState scope = this.activeScope;
        if (!scope.dirtyRegionKeys.isEmpty()) {
            ioWorker.submitFlush(() -> flushScopeAll(scope, false));
        }
    }

    /** Synchronous due/quiescent-region flush (used by unit tests and background sweeps). */
    public int flushDueRegions(long nowNanos) {
        return flushDueRegionsInternal(this.activeScope, nowNanos, Integer.MAX_VALUE, false, 0L);
    }

    /** Deterministic synchronous flush draining pending async I/O and flushing all dirty scopes. */
    public int flushAllSync() {
        ioWorker.drainPendingSync();
        int flushed = 0;
        for (VclodRegionScopeState scope : scopesById.values()) {
            flushed += flushScopeAll(scope, false);
        }
        return flushed;
    }

    /** Loads all persisted {@code pyramid_v5} entries belonging to region {@code (regionX, regionZ)} directly from disk. */
    public List<VclodCodec.RegionEntry> loadRegion(int regionX, int regionZ) {
        VclodRegionScopeState scope = this.activeScope;
        RegionRamState temp = new RegionRamState(regionX, regionZ, packRegionKey(regionX, regionZ));
        loadPyramidPagesIntoRegionRam(scope, temp, false);
        if (temp.byKey.isEmpty()) {
            return List.of();
        }
        List<VclodCodec.RegionEntry> out = new ArrayList<>(temp.byKey.values());
        out.sort(DETERMINISTIC_ENTRY_ORDER);
        return out;
    }

    /** Returns the active scope's {@code pyramid_v5} directory. */
    public Path pyramidDir() {
        return activeScope.pyramidDir();
    }

    public int pendingDirtyRegionCount() {
        return activeScope.dirtyRegionKeys.size();
    }

    /** Returns the number of world/dimension scopes currently retained in RAM. */
    public int retainedScopeCount() {
        return scopesById.size();
    }

    /** Returns the total number of {@code 8×8} regions currently resident in RAM across all retained scopes. */
    public int retainedRamRegionCount() {
        int total = 0;
        for (VclodRegionScopeState scope : scopesById.values()) {
            total += scope.regions.size();
        }
        return total;
    }

    public long totalDiskWrites() { return totalDiskWrites.get(); }
    public long totalBytesWritten() { return totalBytesWritten.get(); }
    public long totalBytesGenerated() { return totalBytesGenerated.get(); }
    public long skippedUnchangedWrites() { return skippedUnchangedWrites.get(); }
    public long evictedDirtyRegions() { return evictedDirtyRegions.get(); }
    public long backpressureFlushedRegions() { return backpressureFlushedRegions.get(); }

    /** Attaches or replaces the active scope's {@code .vclod} v5 FFM mmap pyramid store. */
    public void setPyramidStore(VclodPyramidDiskStore store) {
        this.activeScope.pyramidStore = store;
    }

    /** Returns the active scope's {@code .vclod} v5 FFM mmap pyramid store, or {@code null}. */
    public VclodPyramidDiskStore pyramidStore() {
        return this.activeScope.pyramidStore;
    }

    @Override
    public void close() {
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        long startNs = System.nanoTime();
        long deadlineNs = startNs + MAX_CLOSE_FLUSH_NANOS;
        long flushDeadlineNs = deadlineNs - 50_000_000L;
        // Stop the async I/O worker cleanly (any in-flight rollup aborts between LOD levels on closing=true).
        long workerStopBudgetNs = Math.min(80_000_000L, Math.max(1_000_000L, flushDeadlineNs - System.nanoTime()));
        ioWorker.closeWithin(workerStopBudgetNs);
        int droppedTail = 0;
        for (VclodRegionScopeState scope : scopesById.values()) {
            Map<Long, List<RegionRamState>> byPage = groupDirtyRegionsByPage(scope);
            for (Map.Entry<Long, List<RegionRamState>> e : byPage.entrySet()) {
                List<RegionRamState> siblings = e.getValue();
                if (System.nanoTime() >= flushDeadlineNs) {
                    droppedTail += siblings.size();
                    continue;
                }
                int pageX = unpackRegionX(e.getKey());
                int pageZ = unpackRegionZ(e.getKey());
                // Fast L1-only persistence (~12-15 ms/page) preserves ~10x more pages within <= 250 ms;
                // missing LOD 2..4 parents backfill asynchronously on next world open.
                flushPageGroupToPyramid(scope, pageX, pageZ, siblings, true, true);
            }
            VclodPyramidDiskStore ps = scope.pyramidStore;
            if (ps != null) {
                ps.close();
                scope.pyramidStore = null;
            }
        }
        for (VclodPyramidDiskStore old = retiredPyramidStores.poll(); old != null; old = retiredPyramidStores.poll()) {
            old.close();
        }
        double elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0;
        long pid = ProcessHandle.current().pid();
        writeCloseMetricsSidecar(pid, elapsedMs, droppedTail);
        LOGGER.info("VoxelC pure-v5 .vclod cache closed in {} ms (pid={}, written={} B, generated={} B, writes={}, droppedTail={}).",
                String.format(java.util.Locale.ROOT, "%.2f", elapsedMs),
                pid,
                totalBytesWritten.get(), totalBytesGenerated.get(), totalDiskWrites.get(), droppedTail);
    }

    private void writeCloseMetricsSidecar(long pid, double elapsedMs, int droppedTail) {
        try {
            Files.createDirectories(baseCacheDir);
            String json = String.format(java.util.Locale.ROOT,
                    "{\"pid\":%d,\"exitFlushMs\":%.3f,\"writtenBytes\":%d,\"generatedBytes\":%d,\"diskWrites\":%d,\"droppedTail\":%d}\n",
                    pid, elapsedMs, totalBytesWritten.get(), totalBytesGenerated.get(), totalDiskWrites.get(), droppedTail);
            Path target = baseCacheDir.resolve("last_close_metrics.json");
            Path tmp = baseCacheDir.resolve("last_close_metrics.json.tmp");
            Files.writeString(tmp, json, java.nio.charset.StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception _) {
            // Best-effort diagnostics sidecar; never interrupt shutdown.
        }
    }

    private VclodRegionScopeState getOrCreateScope(String sanitizedScopeId) {
        return scopesById.computeIfAbsent(sanitizedScopeId, id -> {
            Path dir = id.isEmpty() ? baseCacheDir : baseCacheDir.resolve(id);
            return new VclodRegionScopeState(id, dir, resourcePackHash, materialKeyLookup, materialIdResolver);
        });
    }

    private boolean isPageQuiescentOutsideRdPlus2(int pageX, int pageZ) {
        int liveRd = this.liveRenderDistanceChunks;
        if (liveRd < 0) {
            return false;
        }
        int camCx = this.camChunkX;
        int camCz = this.camChunkZ;
        int minCx = pageX << 4;
        int maxCx = minCx + VclodV5Codec.PAGE_SIZE_CHUNKS - 1;
        int minCz = pageZ << 4;
        int maxCz = minCz + VclodV5Codec.PAGE_SIZE_CHUNKS - 1;
        int dx = camCx < minCx ? (minCx - camCx) : (camCx > maxCx ? (camCx - maxCx) : 0);
        int dz = camCz < minCz ? (minCz - camCz) : (camCz > maxCz ? (camCz - maxCz) : 0);
        return Math.max(dx, dz) > (liveRd + 2);
    }

    private static Map<Long, List<RegionRamState>> groupDirtyRegionsByPage(VclodRegionScopeState scope) {
        Map<Long, List<RegionRamState>> byPage = new LinkedHashMap<>();
        for (Long rKey : scope.dirtyRegionKeys) {
            RegionRamState reg = scope.regions.get(rKey);
            if (reg == null || !reg.dirty) {
                scope.dirtyRegionKeys.remove(rKey);
                continue;
            }
            long pageCoordKey = packRegionKey(reg.regionX >> 1, reg.regionZ >> 1);
            byPage.computeIfAbsent(pageCoordKey, _ -> new ArrayList<>(4)).add(reg);
        }
        for (List<RegionRamState> list : byPage.values()) {
            if (list.size() > 1) {
                list.sort(Comparator.comparingInt((RegionRamState r) -> r.regionX)
                        .thenComparingInt(r -> r.regionZ));
            }
        }
        return byPage;
    }

    private boolean isPageGroupDue(
            VclodRegionScopeState scope,
            int pageX,
            int pageZ,
            List<RegionRamState> siblings,
            long nowNanos,
            long asyncPartialQuietSettleNanos) {
        boolean anyPreExisting = false;
        long maxPrevDiskBytes = 0L;
        long totalDirtyBytes = 0L;
        long earliestDirtyNanos = Long.MAX_VALUE;
        long latestDirtyNanos = Long.MIN_VALUE;
        for (RegionRamState reg : siblings) {
            if (reg.hasPreExistingDiskData) {
                anyPreExisting = true;
                maxPrevDiskBytes = Math.max(maxPrevDiskBytes, reg.lastFlushedDiskBytes);
            }
            synchronized (reg.stateLock) {
                totalDirtyBytes += reg.estimatedDirtyBytes;
                earliestDirtyNanos = Math.min(earliestDirtyNanos, reg.firstDirtyNanos);
                latestDirtyNanos = Math.max(latestDirtyNanos, reg.lastDirtyNanos);
            }
        }
        long minWarmDirty = WARM_QUIESCENT_MIN_DIRTY_BYTES;
        if (anyPreExisting) {
            if (maxPrevDiskBytes <= 0L) {
                VclodPyramidDiskStore store = scope.pyramidStore;
                if (store != null) {
                    maxPrevDiskBytes = Math.max(
                            store.pageCompressedBytes(1, pageX, pageZ),
                            store.pageCompressedBytes(2, pageX, pageZ));
                    for (RegionRamState reg : siblings) {
                        if (reg.hasPreExistingDiskData) {
                            reg.lastFlushedDiskBytes = maxPrevDiskBytes;
                        }
                    }
                }
            }
            minWarmDirty = Math.max(WARM_QUIESCENT_MIN_DIRTY_BYTES, maxPrevDiskBytes);
        }
        boolean partialSettled = asyncPartialQuietSettleNanos <= 0L
                || siblings.size() >= 4
                || latestDirtyNanos == Long.MIN_VALUE
                || (nowNanos - latestDirtyNanos) >= asyncPartialQuietSettleNanos;
        boolean quiescentOutsideRd = isPageQuiescentOutsideRdPlus2(pageX, pageZ)
                && partialSettled
                && (!anyPreExisting || totalDirtyBytes >= minWarmDirty);
        boolean ageDue = earliestDirtyNanos != Long.MAX_VALUE && (nowNanos - earliestDirtyNanos) >= flushAgeNanos;
        boolean sizeDue = liveRenderDistanceChunks < 0 && totalDirtyBytes >= flushThresholdBytes;
        return quiescentOutsideRd || ageDue || sizeDue;
    }

    private boolean hasAnyDuePage(VclodRegionScopeState scope, long nowNanos, long asyncPartialQuietSettleNanos) {
        if (scope.dirtyRegionKeys.isEmpty()) {
            return false;
        }
        Map<Long, List<RegionRamState>> byPage = groupDirtyRegionsByPage(scope);
        for (Map.Entry<Long, List<RegionRamState>> e : byPage.entrySet()) {
            if (isPageGroupDue(scope, unpackRegionX(e.getKey()), unpackRegionZ(e.getKey()),
                    e.getValue(), nowNanos, asyncPartialQuietSettleNanos)) {
                return true;
            }
        }
        return false;
    }

    private int flushDueRegionsInternal(
            VclodRegionScopeState scope,
            long nowNanos,
            int maxPages,
            boolean yieldToLoads,
            long asyncPartialQuietSettleNanos) {
        if (scope.dirtyRegionKeys.isEmpty()) {
            return 0;
        }
        Map<Long, List<RegionRamState>> byPage = groupDirtyRegionsByPage(scope);
        int flushedRegions = 0;
        int flushedPages = 0;
        for (Map.Entry<Long, List<RegionRamState>> e : byPage.entrySet()) {
            if (flushedPages >= maxPages || closing.get() || Thread.currentThread().isInterrupted()) {
                break;
            }
            if (yieldToLoads && ioWorker.hasQueuedLoads()) {
                break;
            }
            int pageX = unpackRegionX(e.getKey());
            int pageZ = unpackRegionZ(e.getKey());
            List<RegionRamState> siblings = e.getValue();
            if (!isPageGroupDue(scope, pageX, pageZ, siblings, nowNanos, asyncPartialQuietSettleNanos)) {
                continue;
            }
            int count = flushPageGroupToPyramid(scope, pageX, pageZ, siblings, false, false, yieldToLoads);
            if (count > 0) {
                flushedRegions += count;
                flushedPages++;
            }
        }
        return flushedRegions;
    }

    private int flushScopeAll(VclodRegionScopeState scope, boolean allowWhileClosing) {
        if (scope.dirtyRegionKeys.isEmpty()) {
            return 0;
        }
        Map<Long, List<RegionRamState>> byPage = groupDirtyRegionsByPage(scope);
        int flushed = 0;
        for (Map.Entry<Long, List<RegionRamState>> e : byPage.entrySet()) {
            if ((!allowWhileClosing && closing.get()) || Thread.currentThread().isInterrupted()) {
                break;
            }
            int pageX = unpackRegionX(e.getKey());
            int pageZ = unpackRegionZ(e.getKey());
            int count = flushPageGroupToPyramid(scope, pageX, pageZ, e.getValue(), allowWhileClosing, false, false);
            if (count > 0) {
                flushed += count;
            }
        }
        if (!allowWhileClosing && flushed > 0) {
            tryCompactStoreOnIoThread(scope.pyramidStore);
        }
        return flushed;
    }

    private void loadRegionIntoRam(VclodRegionScopeState scope, RegionRamState reg) {
        loadRegionIntoRam(scope, reg, false);
    }

    private void loadRegionIntoRam(VclodRegionScopeState scope, RegionRamState reg, boolean lod1Only) {
        if (reg.loadedFromDisk) {
            return;
        }
        synchronized (reg.ioMonitor) {
            if (reg.loadedFromDisk) {
                return;
            }
            try {
                loadPyramidPagesIntoRegionRam(scope, reg, true, lod1Only);
                synchronized (reg.stateLock) {
                    if (!reg.dirty && reg.byKey.isEmpty()) {
                        scope.knownRegionKeys.remove(reg.regionKey);
                    }
                }
            } finally {
                reg.loadedFromDisk = true;
                reg.loadQueued.set(false);
                recordRegionLoadedNotification(reg.regionKey);
            }
            trimCleanRegionsIfNeeded(scope, reg);
        }
    }

    private List<VclodV5Codec.PageNodeEntry> mergeWithExistingOnDiskPage(
            VclodPyramidDiskStore store,
            VclodRegionScopeState scope,
            int lodLevel,
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> deltaNodes) {
        if (!store.hasPage(lodLevel, pageX, pageZ)) {
            List<VclodV5Codec.PageNodeEntry> sorted = new ArrayList<>(deltaNodes);
            sorted.sort(Comparator.comparingLong(VclodV5Codec.PageNodeEntry::nodeKey));
            return sorted;
        }
        Map<Long, VclodV5Codec.PageNodeEntry> merged = new LinkedHashMap<>(Math.max(64, deltaNodes.size() * 2));
        synchronized (pyramidScratchLock) {
            if (store.loadPageIntoOffHeapScratch(
                    lodLevel, pageX, pageZ, scope.idResolver, null, false, reusablePyramidOutcome)
                    && reusablePyramidOutcome.hit()) {
                extractExistingPageNodesFromScratch(store.offHeapScratch(), merged);
            }
        }
        for (VclodV5Codec.PageNodeEntry delta : deltaNodes) {
            merged.put(delta.nodeKey(), delta);
        }
        List<VclodV5Codec.PageNodeEntry> sorted = new ArrayList<>(merged.values());
        sorted.sort(Comparator.comparingLong(VclodV5Codec.PageNodeEntry::nodeKey));
        return sorted;
    }

    private static void extractExistingPageNodesFromScratch(
            VclodV5Codec.OffHeapPageDecodeScratch scratch,
            Map<Long, VclodV5Codec.PageNodeEntry> outByNodeKey) {
        int entryCount = scratch.decodedEntryCount();
        if (entryCount <= 0) {
            return;
        }
        int[] sharedPalette = copySharedBiomePalette(scratch);
        java.nio.ByteBuffer vqBuf = scratch.voxelQuadBuffer();
        java.nio.ByteBuffer mcBuf = scratch.macroCardBuffer();
        for (int i = 0; i < entryCount; i++) {
            int vqCount = scratch.entryVoxelQuadCount(i);
            int mcCount = scratch.entryGeneralQuadCount(i);
            if (vqCount <= 0 && mcCount <= 0) {
                continue;
            }
            int[] vq = new int[vqCount * 2];
            int vOff = scratch.entryVoxelByteOffset(i);
            for (int q = 0; q < vq.length; q++) {
                vq[q] = vqBuf.getInt(vOff + q * Integer.BYTES);
            }
            int[] mc4 = new int[mcCount * MacroCard16.INT_STRIDE];
            int mcOff = scratch.entryMacroCardByteOffset(i);
            for (int c = 0; c < mc4.length; c++) {
                mc4[c] = mcBuf.getInt(mcOff + c * Integer.BYTES);
            }
            long nk = scratch.entryNodeKey(i);
            outByNodeKey.put(nk, new VclodV5Codec.PageNodeEntry(
                    nk,
                    (byte) scratch.entryLod(i),
                    (byte) scratch.entryFullOpaque8(i),
                    scratch.entryUniformLight(i),
                    scratch.entryVisibilityMask(i),
                    (short) scratch.entryMinY(i),
                    (short) scratch.entryMaxY(i),
                    vq, mc4, sharedPalette));
        }
    }

    private void loadPyramidPagesIntoRegionRam(VclodRegionScopeState scope, RegionRamState reg) {
        loadPyramidPagesIntoRegionRam(scope, reg, false, false);
    }

    private void loadPyramidPagesIntoRegionRam(
            VclodRegionScopeState scope, RegionRamState reg, boolean populateSiblings) {
        loadPyramidPagesIntoRegionRam(scope, reg, populateSiblings, false);
    }

    private void loadPyramidPagesIntoRegionRam(
            VclodRegionScopeState scope, RegionRamState reg, boolean populateSiblings, boolean lod1Only) {
        if (closing.get()) {
            return;
        }
        VclodPyramidDiskStore store = scope.pyramidStore;
        if (store == null && Files.isDirectory(scope.pyramidDir())) {
            store = ensurePyramidStore(scope, false);
        }
        if (store == null) {
            return;
        }
        int pageX = reg.regionX >> 1;
        int pageZ = reg.regionZ >> 1;
        // Populate all 4 sibling 8x8 sub-regions sharing this 256 m page in ONE decode pass (4x IO reduction).
        RegionRamState[] targets;
        if (populateSiblings) {
            int baseRx = pageX << 1;
            int baseRz = pageZ << 1;
            List<RegionRamState> list = new ArrayList<>(4);
            list.add(reg);
            for (int dz = 0; dz < 2; dz++) {
                for (int dx = 0; dx < 2; dx++) {
                    int srx = baseRx + dx;
                    int srz = baseRz + dz;
                    if (srx == reg.regionX && srz == reg.regionZ) {
                        continue;
                    }
                    long sKey = packRegionKey(srx, srz);
                    if (!scope.knownRegionKeys.contains(sKey)) {
                        continue;
                    }
                    RegionRamState sib = scope.getOrCreateRegion(srx, srz, sKey);
                    if (!sib.loadedFromDisk) {
                        list.add(sib);
                    }
                }
            }
            targets = list.toArray(RegionRamState[]::new);
        } else {
            targets = new RegionRamState[]{reg};
        }
        synchronized (pyramidScratchLock) {
            if (store.hasPage(1, pageX, pageZ)
                    && store.loadPageIntoOffHeapScratch(
                            1, pageX, pageZ, scope.idResolver, null, false, reusablePyramidOutcome)
                    && reusablePyramidOutcome.hit()) {
                for (RegionRamState t : targets) {
                    importShift0PyramidScratchIntoRegion(t, store.offHeapScratch(), 1);
                }
            }
            // Also load rolled-up or direct LOD 2..4 pages only when callers request full multi-tier RAM import.
            if (!lod1Only) {
                for (int lod = 2; lod <= 4; lod++) {
                    if (store.hasPage(lod, pageX, pageZ)
                            && store.loadPageIntoOffHeapScratch(
                                    lod, pageX, pageZ, scope.idResolver, null, false, reusablePyramidOutcome)
                            && reusablePyramidOutcome.hit()) {
                        for (RegionRamState t : targets) {
                            importSuperNodePyramidScratchIntoRegion(t, store.offHeapScratch(), lod);
                        }
                    }
                }
            }
        }
        if (populateSiblings && targets.length > 1) {
            for (int i = 1; i < targets.length; i++) {
                RegionRamState sib = targets[i];
                synchronized (sib.stateLock) {
                    if (!sib.dirty && sib.byKey.isEmpty()) {
                        scope.knownRegionKeys.remove(sib.regionKey);
                    }
                }
                sib.loadedFromDisk = true;
                sib.loadQueued.set(false);
                recordRegionLoadedNotification(sib.regionKey);
            }
        }
    }

    private static int[] copySharedBiomePalette(VclodV5Codec.OffHeapPageDecodeScratch scratch) {
        int bpCount = scratch.biomePaletteCount();
        if (bpCount <= 0) {
            return new int[]{0xFFFFFFFF};
        }
        int[] pal = new int[bpCount];
        java.nio.ByteBuffer bpBuf = scratch.biomePaletteBuffer();
        for (int b = 0; b < bpCount; b++) {
            pal[b] = bpBuf.getInt(b * Integer.BYTES);
        }
        return pal;
    }

    private static void importShift0PyramidScratchIntoRegion(
            RegionRamState reg, VclodV5Codec.OffHeapPageDecodeScratch scratch, int targetLod) {
        int entryCount = scratch.decodedEntryCount();
        if (entryCount <= 0) {
            return;
        }
        int[] sharedPalette = copySharedBiomePalette(scratch);
        java.nio.ByteBuffer vqBuf = scratch.voxelQuadBuffer();
        java.nio.ByteBuffer mcBuf = scratch.macroCardBuffer();
        synchronized (reg.stateLock) {
            for (int i = 0; i < entryCount; i++) {
                long nk = scratch.entryNodeKey(i);
                if (PackedNodeKey.nodeShift(nk) != 0) {
                    continue;
                }
                int sx = PackedNodeKey.originSectionX(nk);
                int sy = PackedNodeKey.originSectionY(nk);
                int sz = PackedNodeKey.originSectionZ(nk);
                if ((sx >> REGION_SHIFT) != reg.regionX || (sz >> REGION_SHIFT) != reg.regionZ) {
                    continue;
                }
                int vqCount = scratch.entryVoxelQuadCount(i);
                int mcCount = scratch.entryGeneralQuadCount(i);
                if (vqCount <= 0 && mcCount <= 0) {
                    continue;
                }
                int byteOff = scratch.entryVoxelByteOffset(i);
                int[] vq = new int[vqCount * 2];
                for (int q = 0; q < vq.length; q++) {
                    vq[q] = vqBuf.getInt(byteOff + q * Integer.BYTES);
                }
                int[] mc4 = new int[mcCount * MacroCard16.INT_STRIDE];
                if (mcCount > 0) {
                    int mcOff = scratch.entryMacroCardByteOffset(i);
                    for (int c = 0; c < mc4.length; c++) {
                        mc4[c] = mcBuf.getInt(mcOff + c * Integer.BYTES);
                    }
                }
                long secKey = VclodCodec.packV4SectionKey(sx, sy, sz);
                byte lod = (byte) Math.clamp(scratch.entryLod(i) > 0 ? scratch.entryLod(i) : targetLod, 1, 4);
                VclodCodec.RegionEntry entry = new VclodCodec.RegionEntry(
                        secKey, lod, scratch.entryVisibilityMask(i), scratch.entryUniformLight(i),
                        vq, sharedPalette, mc4);
                insertRegionEntryIfAbsent(reg, secKey, sx, sz, lod, entry);
            }
        }
    }

    private static final class SlicedSectionAcc {
        int[] words = new int[32];
        int size;
        final byte uniLight;
        final short visMask;

        SlicedSectionAcc(byte uniLight, short visMask) {
            this.uniLight = uniLight;
            this.visMask = visMask;
        }

        void addQuad(int w0, int w1) {
            if (size + 2 > words.length) {
                words = java.util.Arrays.copyOf(words, words.length << 1);
            }
            words[size++] = w0;
            words[size++] = w1;
        }

        int[] toTrimmedArray() {
            return size == words.length ? words : java.util.Arrays.copyOf(words, size);
        }
    }

    private static void importSuperNodePyramidScratchIntoRegion(
            RegionRamState reg, VclodV5Codec.OffHeapPageDecodeScratch scratch, int lodLevel) {
        int entryCount = scratch.decodedEntryCount();
        if (entryCount <= 0) {
            return;
        }
        // Prefer canonical shift > 0 super-nodes when present (self-heals mixed pages); fall back
        // to direct shift=0 entries only when the page contains no super-nodes at all.
        boolean hasSuperNodes = false;
        for (int i = 0; i < entryCount; i++) {
            if (PackedNodeKey.nodeShift(scratch.entryNodeKey(i)) > 0) {
                hasSuperNodes = true;
                break;
            }
        }
        if (!hasSuperNodes) {
            importShift0PyramidScratchIntoRegion(reg, scratch, lodLevel);
            return;
        }
        int[] sharedPalette = copySharedBiomePalette(scratch);
        java.nio.ByteBuffer vqBuf = scratch.voxelQuadBuffer();
        int cellsPerSec = Math.max(1, 16 >> lodLevel);
        int minSecX = reg.regionX << REGION_SHIFT;
        int maxSecX = minSecX + REGION_SIZE_CHUNKS - 1;
        int minSecZ = reg.regionZ << REGION_SHIFT;
        int maxSecZ = minSecZ + REGION_SIZE_CHUNKS - 1;
        Map<Long, SlicedSectionAcc> slicedBySec = new HashMap<>();
        for (int i = 0; i < entryCount; i++) {
            long nk = scratch.entryNodeKey(i);
            int shift = PackedNodeKey.nodeShift(nk);
            if (shift <= 0) {
                continue;
            }
            int spanSec = 1 << shift;
            int ox = PackedNodeKey.originSectionX(nk);
            int oy = PackedNodeKey.originSectionY(nk);
            int oz = PackedNodeKey.originSectionZ(nk);
            if (ox + spanSec - 1 < minSecX || ox > maxSecX || oz + spanSec - 1 < minSecZ || oz > maxSecZ) {
                continue;
            }
            int vqCount = scratch.entryVoxelQuadCount(i);
            if (vqCount <= 0) {
                continue;
            }
            int byteOff = scratch.entryVoxelByteOffset(i);
            byte uniLight = scratch.entryUniformLight(i);
            short visMask = scratch.entryVisibilityMask(i);
            for (int q = 0; q < vqCount; q++) {
                int w0 = vqBuf.getInt(byteOff + q * 8);
                int w1 = vqBuf.getInt(byteOff + q * 8 + 4);
                int cx0 = w0 & 0xF;
                int cy0 = (w0 >>> 4) & 0xF;
                int cz0 = (w0 >>> 8) & 0xF;
                int qw = ((w0 >>> 12) & 0xF) + 1;
                int qh = ((w0 >>> 16) & 0xF) + 1;
                int dir = (w0 >>> 20) & 0x7;
                int spanX = (dir == 0 || dir == 1) ? 1 : qw;
                int spanY = (dir == 2 || dir == 3) ? 1 : qh;
                int spanZ = (dir == 0 || dir == 1) ? qw : ((dir == 2 || dir == 3) ? qh : 1);
                int sxStart = Math.max(minSecX, ox + (cx0 / cellsPerSec));
                int sxEnd = Math.min(maxSecX, ox + ((cx0 + spanX - 1) / cellsPerSec));
                int syStart = oy + (cy0 / cellsPerSec);
                int syEnd = oy + ((cy0 + spanY - 1) / cellsPerSec);
                int szStart = Math.max(minSecZ, oz + (cz0 / cellsPerSec));
                int szEnd = Math.min(maxSecZ, oz + ((cz0 + spanZ - 1) / cellsPerSec));
                for (int sy = syStart; sy <= syEnd; sy++) {
                    int locY0 = Math.max(0, cy0 - (sy - oy) * cellsPerSec);
                    int locY1 = Math.min(cellsPerSec, cy0 + spanY - (sy - oy) * cellsPerSec);
                    for (int sz = szStart; sz <= szEnd; sz++) {
                        int locZ0 = Math.max(0, cz0 - (sz - oz) * cellsPerSec);
                        int locZ1 = Math.min(cellsPerSec, cz0 + spanZ - (sz - oz) * cellsPerSec);
                        for (int sx = sxStart; sx <= sxEnd; sx++) {
                            int locX0 = Math.max(0, cx0 - (sx - ox) * cellsPerSec);
                            int locX1 = Math.min(cellsPerSec, cx0 + spanX - (sx - ox) * cellsPerSec);
                            int lw = (dir == 0 || dir == 1) ? (locZ1 - locZ0) : (locX1 - locX0);
                            int lh = (dir == 2 || dir == 3) ? (locZ1 - locZ0) : (locY1 - locY0);
                            if (lw <= 0 || lh <= 0) {
                                continue;
                            }
                            int clippedW0 = (w0 & 0xFFF00000)
                                    | (locX0 & 0xF)
                                    | ((locY0 & 0xF) << 4)
                                    | ((locZ0 & 0xF) << 8)
                                    | (((lw - 1) & 0xF) << 12)
                                    | (((lh - 1) & 0xF) << 16);
                            long secKey = VclodCodec.packV4SectionKey(sx, sy, sz);
                            SlicedSectionAcc acc = slicedBySec.get(secKey);
                            if (acc == null) {
                                acc = new SlicedSectionAcc(uniLight, visMask);
                                slicedBySec.put(secKey, acc);
                            }
                            acc.addQuad(clippedW0, w1);
                        }
                    }
                }
            }
        }
        if (slicedBySec.isEmpty()) {
            return;
        }
        byte lodByte = (byte) lodLevel;
        synchronized (reg.stateLock) {
            for (Map.Entry<Long, SlicedSectionAcc> e : slicedBySec.entrySet()) {
                long secKey = e.getKey();
                SlicedSectionAcc acc = e.getValue();
                int sx = VclodCodec.unpackV4X(secKey);
                int sz = VclodCodec.unpackV4Z(secKey);
                VclodCodec.RegionEntry entry = new VclodCodec.RegionEntry(
                        secKey, lodByte, acc.visMask, acc.uniLight, acc.toTrimmedArray(), sharedPalette);
                insertRegionEntryIfAbsent(reg, secKey, sx, sz, lodByte, entry);
            }
        }
    }

    private static void insertRegionEntryIfAbsent(
            RegionRamState reg, long secKey, int sx, int sz, byte lod, VclodCodec.RegionEntry entry) {
        SectionLodKey subKey = new SectionLodKey(secKey, lod);
        if (reg.byKey.putIfAbsent(subKey, entry) == null) {
            long colKey = VclodCodec.packV4ColumnKey(sx, sz);
            reg.byColumn.computeIfAbsent(colKey, _ -> new ConcurrentHashMap<>()).putIfAbsent(subKey, entry);
        }
    }

    private int flushPageGroupToPyramid(
            VclodRegionScopeState scope, int pageX, int pageZ,
            List<RegionRamState> siblings, boolean allowWhileClosing, boolean lod1OnlyExitMode) {
        return flushPageGroupToPyramid(scope, pageX, pageZ, siblings, allowWhileClosing, lod1OnlyExitMode, false);
    }

    private int flushPageGroupToPyramid(
            VclodRegionScopeState scope, int pageX, int pageZ,
            List<RegionRamState> siblings, boolean allowWhileClosing, boolean lod1OnlyExitMode,
            boolean yieldRollupToLoads) {
        if (siblings == null || siblings.isEmpty()) {
            return 0;
        }
        return withOrderedIoMonitors(siblings, 0,
                () -> flushPageGroupLocked(
                        scope, pageX, pageZ, siblings, allowWhileClosing, lod1OnlyExitMode, yieldRollupToLoads));
    }

    private int withOrderedIoMonitors(
            List<RegionRamState> siblings, int idx, java.util.function.IntSupplier body) {
        if (idx >= siblings.size()) {
            return body.getAsInt();
        }
        synchronized (siblings.get(idx).ioMonitor) {
            return withOrderedIoMonitors(siblings, idx + 1, body);
        }
    }

    private int flushPageGroupLocked(
            VclodRegionScopeState scope, int pageX, int pageZ,
            List<RegionRamState> siblings, boolean allowWhileClosing, boolean lod1OnlyExitMode,
            boolean yieldRollupToLoads) {
        List<RegionRamState> activeSiblings = new ArrayList<>(siblings.size());
        long[] activeVersions = new long[siblings.size()];
        int combinedDirtyMask = 0;
        List<VclodCodec.RegionEntry> combinedSnapshot = new ArrayList<>();
        for (RegionRamState reg : siblings) {
            synchronized (reg.stateLock) {
                if (!reg.dirty) {
                    scope.dirtyRegionKeys.remove(reg.regionKey);
                    continue;
                }
                activeVersions[activeSiblings.size()] = reg.writeVersion;
                activeSiblings.add(reg);
                combinedDirtyMask |= reg.dirtyLodMask;
                combinedSnapshot.addAll(reg.byKey.values());
            }
        }
        if (activeSiblings.isEmpty()) {
            return 0;
        }
        if (combinedSnapshot.isEmpty()) {
            for (int i = 0; i < activeSiblings.size(); i++) {
                markFlushedIfVersionMatches(scope, activeSiblings.get(i), activeVersions[i]);
            }
            return activeSiblings.size();
        }
        combinedSnapshot.sort(DETERMINISTIC_ENTRY_ORDER);

        VclodPyramidDiskStore store = ensurePyramidStore(scope, allowWhileClosing);
        if (store == null) {
            return 0;
        }
        long writesBefore = store.totalPagesWritten();
        long skippedBefore = store.totalPagesSkippedUnchanged();
        long bytesBefore = store.totalBytesWritten();
        if (!writeGroupedEntriesToPyramidStore(
                scope, store, pageX, pageZ, combinedDirtyMask, combinedSnapshot,
                lod1OnlyExitMode, yieldRollupToLoads)) {
            return 0;
        }
        recordPageFlushMetadata(scope, store, pageX, pageZ, activeSiblings, activeVersions,
                store.totalPagesWritten() - writesBefore,
                store.totalPagesSkippedUnchanged() - skippedBefore,
                store.totalBytesWritten() - bytesBefore);
        if (!allowWhileClosing) {
            trimCleanRegionsIfNeeded(scope, null);
        }
        return activeSiblings.size();
    }

    private boolean writeGroupedEntriesToPyramidStore(
            VclodRegionScopeState scope, VclodPyramidDiskStore store, int pageX, int pageZ,
            int snapshotDirtyMask, List<VclodCodec.RegionEntry> snapshot, boolean lod1OnlyExitMode,
            boolean yieldRollupToLoads) {
        @SuppressWarnings("unchecked")
        List<VclodV5Codec.PageNodeEntry>[] byLod = new List[5];
        for (VclodCodec.RegionEntry e : snapshot) {
            int lod = Math.clamp(e.lodLevel() & 0xFF, 1, 4);
            if (byLod[lod] == null) {
                byLod[lod] = new ArrayList<>();
            }
            int sx = VclodCodec.unpackV4X(e.sectionKey());
            int sy = VclodCodec.unpackV4Y(e.sectionKey());
            int sz = VclodCodec.unpackV4Z(e.sectionKey());
            long nk = PackedNodeKey.fromSection(0, sx, sy, sz);
            byLod[lod].add(new VclodV5Codec.PageNodeEntry(
                    nk, (byte) lod, (byte) 0, e.uniformLight(), e.visibilityMask(),
                    (short) (sy << 4), (short) ((sy << 4) + 15),
                    e.packedVoxelQuads(), e.macroCards16(), e.biomePalette()));
        }
        try {
            boolean flushedLod1 = (snapshotDirtyMask & (1 << 1)) != 0
                    && byLod[1] != null && !byLod[1].isEmpty();
            if (flushedLod1) {
                List<VclodV5Codec.PageNodeEntry> mergedLod1 =
                        mergeWithExistingOnDiskPage(store, scope, 1, pageX, pageZ, byLod[1]);
                if (lod1OnlyExitMode) {
                    store.writeLod1OnlyUnbounded(pageX, pageZ, mergedLod1, scope.keyLookup);
                } else {
                    BooleanSupplier abortRollup = yieldRollupToLoads
                            ? () -> closing.get() || ioWorker.hasQueuedLoads()
                            : closing::get;
                    store.seedLod1PageAndRollupParentsUnbounded(
                            pageX, pageZ, mergedLod1, scope.keyLookup, abortRollup);
                    if (yieldRollupToLoads && !closing.get() && abortRollup.getAsBoolean()) {
                        long coord = packRegionKey(pageX, pageZ);
                        scope.rollupBackfillAttemptedPages.remove(coord);
                        enqueueNextParentRollupBackfill(scope, store, new long[]{coord}, 0);
                    }
                }
            } else {
                for (int lod = 2; lod <= 4; lod++) {
                    if ((snapshotDirtyMask & (1 << lod)) == 0
                            || byLod[lod] == null || byLod[lod].isEmpty()) {
                        continue;
                    }
                    List<VclodV5Codec.PageNodeEntry> merged =
                            mergeWithExistingOnDiskPage(store, scope, lod, pageX, pageZ, byLod[lod]);
                    store.writePageUnbounded(lod, pageX, pageZ, merged, scope.keyLookup);
                }
            }
            return true;
        } catch (IOException ex) {
            if (ex instanceof java.nio.channels.ClosedByInterruptException) {
                Thread.currentThread().interrupt();
            }
            LOGGER.warn("VoxelC failed to flush pyramid_v5 page ({}, {}): {}", pageX, pageZ, ex.getMessage());
            return false;
        }
    }

    private void recordPageFlushMetadata(
            VclodRegionScopeState scope, VclodPyramidDiskStore store, int pageX, int pageZ,
            List<RegionRamState> activeSiblings, long[] activeVersions,
            long writesDelta, long skippedDelta, long bytesDelta) {
        if (writesDelta > 0L) {
            totalDiskWrites.incrementAndGet();
            totalBytesWritten.addAndGet(bytesDelta);
            scope.knownPyramidPageCoords.add(packRegionKey(pageX, pageZ));
            for (int lod = 1; lod <= 4; lod++) {
                long pk = VclodV5Codec.packPageKey(lod, pageX, pageZ);
                if (store.hasPage(lod, pageX, pageZ)) {
                    scope.knownPageKeys.add(pk);
                }
                if (lod >= 2) {
                    scope.superNodePages.remove(pk);
                }
            }
            pyramidDataGeneration.incrementAndGet();
            recordPyramidPageUpdatedNotification(packRegionKey(pageX, pageZ));
        } else if (skippedDelta > 0L) {
            skippedUnchangedWrites.incrementAndGet();
        }
        for (int i = 0; i < activeSiblings.size(); i++) {
            RegionRamState reg = activeSiblings.get(i);
            if (writesDelta > 0L) {
                reg.lastFlushedDiskBytes = Math.max(reg.lastFlushedDiskBytes, bytesDelta);
            }
            reg.hasPreExistingDiskData = true;
            scope.knownPersistedRegionKeys.add(reg.regionKey);
            scope.knownRegionKeys.add(reg.regionKey);
            markFlushedIfVersionMatches(scope, reg, activeVersions[i]);
        }
    }

    private static void markFlushedIfVersionMatches(VclodRegionScopeState scope, RegionRamState reg, long snapshotVer) {
        synchronized (reg.stateLock) {
            if (reg.writeVersion == snapshotVer) {
                reg.dirty = false;
                reg.dirtyLodMask = 0;
                reg.estimatedDirtyBytes = 0;
                scope.dirtyRegionKeys.remove(reg.regionKey);
            }
        }
    }

    private void trimCleanRegionsIfNeeded(VclodRegionScopeState scope, RegionRamState keep) {
        int excess = scope.regions.size() - MAX_CLEAN_RAM_REGIONS;
        if (excess <= 0) {
            return;
        }
        int camRx = this.camChunkX >> REGION_SHIFT;
        int camRz = this.camChunkZ >> REGION_SHIFT;
        List<RegionRamState> candidates = new ArrayList<>();
        for (RegionRamState candidate : scope.regions.values()) {
            if (candidate != keep && !candidate.dirty && candidate.loadedFromDisk && !candidate.loadQueued.get()) {
                candidates.add(candidate);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        // Evict clean regions farthest from the live camera first so near-ring regions never thrash.
        candidates.sort((a, b) -> {
            int da = Math.max(Math.abs(a.regionX - camRx), Math.abs(a.regionZ - camRz));
            int db = Math.max(Math.abs(b.regionX - camRx), Math.abs(b.regionZ - camRz));
            return Integer.compare(db, da);
        });
        int toEvict = Math.min(candidates.size(), Math.max(excess, 16));
        for (int i = 0; i < toEvict && scope.regions.size() > MAX_CLEAN_RAM_REGIONS; i++) {
            RegionRamState victim = candidates.get(i);
            if (!victim.dirty && victim.loadedFromDisk && !victim.loadQueued.get()) {
                scope.regions.remove(victim.regionKey, victim);
            }
        }
    }

    private static int collectFromRegionRam(
            RegionRamState reg, int chunkX, int chunkZ, byte preferredLod, int maxAllowedLod,
            boolean enforceColumnUniformLod, List<VclodCodec.RegionEntry> outTopDown) {
        ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> colEntries =
                reg.byColumn.get(VclodCodec.packV4ColumnKey(chunkX, chunkZ));
        if (colEntries == null || colEntries.isEmpty()) {
            return 0;
        }
        int cap = Math.clamp(maxAllowedLod, 1, 4);
        int pref = Math.clamp(preferredLod & 0xFF, 1, cap);
        if (enforceColumnUniformLod) {
            int[] countsByLod = new int[5];
            int maxCount = 0;
            for (VclodCodec.RegionEntry e : colEntries.values()) {
                int lod = e.lodLevel() & 0xFF;
                if (lod >= 1 && lod <= cap) {
                    int next = ++countsByLod[lod];
                    if (next > maxCount) {
                        maxCount = next;
                    }
                }
            }
            // Always honor coarse super-node ring LODs (pref >= 2) whenever present (coarse super-nodes
            // legitimately span fewer vertical slices than finer tiers), while still protecting LOD 1
            // against incomplete live partial columns (e.g. 1/3 sections cached vs complete LOD 2).
            int bestLod = (countsByLod[pref] > 0 && (pref >= 2 || countsByLod[pref] * 2 >= maxCount)) ? pref : -1;
            if (bestLod < 1) {
                int bestCount = 0;
                int bestScore = Integer.MAX_VALUE;
                for (int lod = 1; lod <= cap; lod++) {
                    int c = countsByLod[lod];
                    if (c <= 0) {
                        continue;
                    }
                    int score = lodDistanceScore(lod, pref);
                    if (c > bestCount || (c == bestCount && score < bestScore)) {
                        bestCount = c;
                        bestScore = score;
                        bestLod = lod;
                    }
                }
            }
            if (bestLod < 1) {
                return 0;
            }
            for (VclodCodec.RegionEntry e : colEntries.values()) {
                if ((e.lodLevel() & 0xFF) == bestLod) {
                    outTopDown.add(e);
                }
            }
        } else {
            Map<Integer, VclodCodec.RegionEntry> bestBySy = new HashMap<>();
            for (VclodCodec.RegionEntry e : colEntries.values()) {
                int lod = e.lodLevel() & 0xFF;
                if (lod < 1 || lod > cap) {
                    continue;
                }
                int sy = VclodCodec.unpackV4Y(e.sectionKey());
                VclodCodec.RegionEntry prev = bestBySy.get(sy);
                if (prev == null || lodDistanceScore(lod, pref)
                        < lodDistanceScore(prev.lodLevel() & 0xFF, pref)) {
                    bestBySy.put(sy, e);
                }
            }
            outTopDown.addAll(bestBySy.values());
        }
        outTopDown.sort((a, b) -> Integer.compare(
                VclodCodec.unpackV4Y(b.sectionKey()),
                VclodCodec.unpackV4Y(a.sectionKey())));
        return outTopDown.size();
    }

    private static int lodDistanceScore(int lod, int preferredLod) {
        int diff = Math.abs(lod - preferredLod) * 2;
        return lod >= preferredLod ? diff : (diff + 1);
    }
}
