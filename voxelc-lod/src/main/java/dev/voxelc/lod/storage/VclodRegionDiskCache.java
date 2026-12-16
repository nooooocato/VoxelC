package dev.voxelc.lod.storage;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.lod.HorizonBeaconStream2Emitter;
import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.PyramidPageRecord.QuadrantData;
import dev.voxelc.lod.PyramidPageRecord.SectionLodKey;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pure-v5 persistent {@code .vclod} pyramid disk cache ({@code pyramid_v5/pack_*.vclod5}, FFM
 * {@code Arena.ofShared()} mmap) unified around per-{@code 256 m}-page {@link PyramidPageRecord}
 * control blocks at the {@code voxelc-adapter} I/O edge (Track {@code U3} {@code FR-3} &amp; {@code FR-4}).
 */
public final class VclodRegionDiskCache implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");

    /** Region width in chunks ({@code 8×8} chunks = 64 columns per quadrant inside a {@code 256 m} page). */
    public static final int REGION_SIZE_CHUNKS = 8;
    public static final int REGION_SHIFT = 3;

    /** Default fallback age before flushing a stationary dirty page ({@code 3 s}). */
    public static final long DEFAULT_FLUSH_AGE_NANOS = 3_000_000_000L;

    /** Default dirty byte threshold ({@code 256 KiB}) when camera bounds are unset. */
    public static final int DEFAULT_FLUSH_THRESHOLD_BYTES = 256 * 1024;

    /** Hard cap on dirty {@code 8×8} quadrants retained in RAM before backpressure flushing. */
    public static final int MAX_DIRTY_RAM_REGIONS = 128;

    /** Bounded exit flush budget ({@code 90 ms <= 100 ms} safe cooperative exit flush). */
    public static final long MAX_CLOSE_FLUSH_NANOS = 90_000_000L;

    /** Bounded clean {@code 8×8} LOD 1 quadrant RAM cache (~100–150 MiB max during infinite flight). */
    public static final int MAX_CLEAN_RAM_REGIONS = 96;
    private static final long ASYNC_PARTIAL_PAGE_QUIET_SETTLE_NANOS = 1_500_000_000L;
    private static final long INBOX_POLL_INTERVAL_NANOS = 1_000_000_000L;

    private final Path baseCacheDir;
    private final BlockCompressor compressor;
    private final long max1mDiskBytes;
    private final int maxCleanRamRegions;
    private final ConcurrentHashMap<String, VclodRegionScopeState> scopesById = new ConcurrentHashMap<>();
    private final Object scopeAdminLock = new Object();
    private final VclodAsyncIoWorker ioWorker = new VclodAsyncIoWorker();
    private final AtomicBoolean closing = new AtomicBoolean(false);
    private final AtomicBoolean dueSweepQueued = new AtomicBoolean(false);
    private final AtomicLong pyramidDataGeneration = new AtomicLong();
    private final AtomicLong materialUvEpoch = new AtomicLong(1L);
    private final AtomicLong ramAccessClock = new AtomicLong();
    private final AtomicInteger pendingAsyncLoads = new AtomicInteger();

    private final AtomicLong totalDiskWrites = new AtomicLong();
    private final AtomicLong totalBytesWritten = new AtomicLong();
    private final AtomicLong totalBytesGenerated = new AtomicLong();
    private final AtomicLong skippedUnchangedWrites = new AtomicLong();
    private final AtomicLong evictedDirtyRegions = new AtomicLong();
    private final AtomicLong backpressureFlushedRegions = new AtomicLong();
    private final ConcurrentLinkedQueue<VclodPyramidDiskStore> retiredPyramidStores = new ConcurrentLinkedQueue<>();

    private final VclodEventQueue eventQueue = new VclodEventQueue();
    private final VclodPyramidPageDecoder pageDecoder;
    private final VclodPyramidPageFlusher pageFlusher;

    private volatile VclodRegionScopeState activeScope;
    private volatile long resourcePackHash;
    private volatile VclodCodec.MaterialKeyLookup materialKeyLookup = VclodCodec.IDENTITY_KEY_LOOKUP;
    private volatile VclodCodec.MaterialIdResolver materialIdResolver = VclodCodec.IDENTITY_ID_RESOLVER;
    private volatile MacroVoxelDownsampler.MaterialUvLookup materialUvLookup;
    private volatile long lastInboxPollNanos;

    public VclodRegionDiskCache(Path cacheDir) {
        this(cacheDir, DEFAULT_FLUSH_AGE_NANOS, DEFAULT_FLUSH_THRESHOLD_BYTES,
                VclodStatic1mDiskLru.DEFAULT_MAX_BYTES, MAX_CLEAN_RAM_REGIONS, BlockCompressors.discoverFast());
    }

    public VclodRegionDiskCache(Path cacheDir, BlockCompressor compressor) {
        this(cacheDir, DEFAULT_FLUSH_AGE_NANOS, DEFAULT_FLUSH_THRESHOLD_BYTES,
                VclodStatic1mDiskLru.DEFAULT_MAX_BYTES, MAX_CLEAN_RAM_REGIONS, compressor);
    }

    public VclodRegionDiskCache(
            Path cacheDir,
            long flushAgeNanos,
            int flushThresholdBytes,
            long ignoredLegacyRateCap
    ) {
        this(cacheDir, flushAgeNanos, flushThresholdBytes,
                VclodStatic1mDiskLru.DEFAULT_MAX_BYTES, MAX_CLEAN_RAM_REGIONS, BlockCompressors.discoverFast());
    }

    public VclodRegionDiskCache(
            Path cacheDir,
            long flushAgeNanos,
            int flushThresholdBytes,
            long ignoredLegacyRateCap,
            BlockCompressor compressor
    ) {
        this(cacheDir, flushAgeNanos, flushThresholdBytes,
                VclodStatic1mDiskLru.DEFAULT_MAX_BYTES, MAX_CLEAN_RAM_REGIONS, compressor);
    }

    public VclodRegionDiskCache(
            Path cacheDir,
            long flushAgeNanos,
            int flushThresholdBytes,
            long max1mDiskBytes,
            int maxCleanRamRegions,
            BlockCompressor compressor
    ) {
        this.baseCacheDir = Objects.requireNonNull(cacheDir, "cacheDir");
        this.compressor = Objects.requireNonNull(compressor, "compressor");
        this.max1mDiskBytes = Math.max(0L, max1mDiskBytes);
        this.maxCleanRamRegions = Math.max(1, maxCleanRamRegions);
        this.pageDecoder = new VclodPyramidPageDecoder(
                closing, pyramidDataGeneration, eventQueue, this::ensurePyramidStore);
        this.pageFlusher = new VclodPyramidPageFlusher(
                Math.max(0L, flushAgeNanos),
                Math.max(1, flushThresholdBytes),
                ioWorker, closing, pendingAsyncLoads, pyramidDataGeneration,
                totalDiskWrites, totalBytesWritten, skippedUnchangedWrites,
                eventQueue, pageDecoder, this::ensurePyramidStore, this::trimCleanPagesIfNeeded);
        this.activeScope = getOrCreateScope("");
        discoverExistingPyramidStore(this.activeScope);
        scheduleColdInboxAdoptionBurst(this.activeScope);
        scheduleLegacyV4PurgeAsync(this.activeScope.cacheDir);
    }

    /** Updates live camera chunk coordinates and render distance for quiescent {@code RD + 2} flushing. */
    public void updateCameraBounds(int camChunkX, int camChunkZ, int liveRenderDistanceChunks) {
        pageFlusher.updateCameraBounds(camChunkX, camChunkZ, liveRenderDistanceChunks);
    }

    /** Updates the dynamic read-priority anchor and horizon cutoff used by the concurrent read pool. */
    public void updateReadPriorityAnchor(
            int camChunkX, int camChunkZ, int anchorChunkX, int anchorChunkZ, int maxReadRadiusChunks) {
        ioWorker.updateReadAnchor(camChunkX, camChunkZ, anchorChunkX, anchorChunkZ, maxReadRadiusChunks, 0);
    }

    /** Updates the dynamic read-priority anchor, cutoff, and near-camera urgent handover radius. */
    public void updateReadPriorityAnchor(
            int camChunkX,
            int camChunkZ,
            int anchorChunkX,
            int anchorChunkZ,
            int maxReadRadiusChunks,
            int urgentNearRadiusChunks) {
        ioWorker.updateReadAnchor(
                camChunkX, camChunkZ, anchorChunkX, anchorChunkZ, maxReadRadiusChunks, urgentNearRadiusChunks);
    }

    /**
     * Switches the active world/dimension storage subdirectory, queuing an asynchronous background
     * flush of previous scopes so world/portal transitions never stall the Render Thread.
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
                    if (!candidate.dirtyPages.isEmpty()) {
                        ioWorker.submitFlush(() -> pageFlusher.flushScopeAll(candidate, false));
                    }
                } else if (candidate.dirtyPages.isEmpty()) {
                    retireScopePyramidStore(candidate);
                    candidate.pages.clear();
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
        pageFlusher.flushScopeAll(scope, false);
        synchronized (scopeAdminLock) {
            VclodRegionScopeState current = this.activeScope;
            if (scope == current) {
                return;
            }
            String activeFamily = current != null ? worldFamilyKey(current.scopeId) : "";
            boolean sameWorld = !activeFamily.isEmpty() && activeFamily.equals(worldFamilyKey(scope.scopeId));
            if (!sameWorld && scope.dirtyPages.isEmpty()) {
                retireScopePyramidStore(scope);
                scope.pages.clear();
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
        boolean needsPreReloadFlush;
        synchronized (scopeAdminLock) {
            needsPreReloadFlush = this.resourcePackHash != resourcePackHash && !closing.get();
        }
        if (needsPreReloadFlush) {
            ioWorker.drainPendingSync();
            for (VclodRegionScopeState s : scopesById.values()) {
                for (PyramidPageRecord page : s.dirtyPages.values()) {
                    pageFlusher.flushPageSync(s, page, true, true);
                }
            }
        }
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

    public Path activeCacheDir() { return activeScope.cacheDir; }

    /** Resolves the canonical cache directory for any raw world scope ID (e.g. from {@code SelectWorldScreen}). */
    public Path scopeCacheDir(String rawScopeId) {
        String sanitized = sanitizeScopeId(rawScopeId);
        return sanitized.isEmpty() ? baseCacheDir : baseCacheDir.resolve(sanitized);
    }

    /** Returns the active scope's {@code .vclod-inbox} directory for child-JVM baker batches. */
    public Path activeInboxDir() { return activeScope.cacheDir.resolve("inbox"); }

    /** Monotonic counter incremented whenever {@code .vclod} v5 pyramid pages or pure-RAM regions become newly available. */
    public long pyramidDataGeneration() { return pyramidDataGeneration.get(); }

    /** Total count of physical {@code (1, pageX, pageZ)} page decodes executed by readers. */
    long totalLod1PageDecodes() { return pageDecoder.lod1PageDecodeCount(); }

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
            pageDecoder.registerPyramidStoreRegions(scope, store, true);
            pageFlusher.tryCompactStoreOnIoThread(store);
        }
        return res;
    }

    private void scheduleLegacyV4PurgeAsync(Path scopeCacheDir) {
        if (closing.get() || scopeCacheDir == null || !Files.isDirectory(scopeCacheDir)) {
            return;
        }
        ioWorker.submitFlush(() -> VclodEventQueue.purgeLegacyV4Files(scopeCacheDir));
    }

    private void scheduleColdInboxAdoptionBurst(VclodRegionScopeState scope) {
        if (closing.get() || scope == null) {
            return;
        }
        Path inboxDir = scope.cacheDir.resolve("inbox");
        if (!Files.isDirectory(inboxDir)) {
            return;
        }
        ioWorker.submitFlush(() -> {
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
            pageDecoder.registerPyramidStoreRegions(scope, store, false);
            pageFlusher.schedulePendingParentRollupBackfill(scope, store);
            ioWorker.submitFlush(() -> {
                if (!closing.get() && scope.pyramidStore == store) {
                    pageFlusher.tryCompactStoreOnIoThread(store);
                }
            });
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
        if (out.equals(".") || out.isEmpty()) {
            return "";
        }
        return out.length() > 96 ? out.substring(0, 96) : out;
    }

    public static long packRegionKey(int regionX, int regionZ) {
        return (((long) regionX) << 32) | (regionZ & 0xFFFFFFFFL);
    }

    public static int unpackRegionX(long packed) { return (int) (packed >>> 32); }
    public static int unpackRegionZ(long packed) { return (int) packed; }

    /** Installs the live Tier-A/Tier-B UV lookup used when expanding cached {@code MacroCard16} proxies. */
    public void setMaterialUvLookup(MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        this.materialUvLookup = uvLookup;
        long nextEpoch = this.materialUvEpoch.incrementAndGet();
        VclodRegionScopeState scope = this.activeScope;
        if (scope != null) {
            scope.materialUvLookup = uvLookup;
            scope.materialUvEpoch = nextEpoch;
        }
    }

    /** Advances the UV epoch so pre-packed super-node payloads re-pack cleanly after Tier-A sprite promotion. */
    public void invalidateMaterialUvEpoch() {
        long nextEpoch = this.materialUvEpoch.incrementAndGet();
        VclodRegionScopeState scope = this.activeScope;
        if (scope != null) {
            scope.materialUvEpoch = nextEpoch;
        }
    }

    /** Monotonic UV lookup epoch used to validate background pre-packed super-node payloads in O(1). */
    public long materialUvEpoch() {
        return this.materialUvEpoch.get();
    }

    /** Returns the live Tier-A/Tier-B UV lookup, or {@code null} in headless tests. */
    public MacroVoxelDownsampler.MaterialUvLookup materialUvLookup() { return this.materialUvLookup; }

    /** Stages a downsampled macro-section into write-behind coalescing RAM (0 disk I/O). */
    public void putDownsampledSection(
            long sectionKey,
            MacroVoxelDownsampler.DownsampledSection section,
            short visibilityMask,
            byte uniformLight,
            long nowNanos
    ) {
        putDownsampledSection(sectionKey, section, visibilityMask, uniformLight, (byte) 0, nowNanos);
    }

    /** Stages a downsampled macro-section with real {@code octantFullOpaque8} into write-behind coalescing RAM. */
    public void putDownsampledSection(
            long sectionKey,
            MacroVoxelDownsampler.DownsampledSection section,
            short visibilityMask,
            byte uniformLight,
            byte octantFullOpaque8,
            long nowNanos
    ) {
        Objects.requireNonNull(section, "section");
        int[] cardsCopy = section.macroCards16().length > 0
                ? Arrays.copyOf(section.macroCards16(), section.macroCards16().length)
                : new int[0];
        putEntry(new VclodCodec.RegionEntry(
                sectionKey,
                (byte) section.lodLevel(),
                visibilityMask,
                uniformLight,
                section.packedVoxelQuads(),
                Arrays.copyOf(section.biomePalette(), section.biomePaletteCount()),
                cardsCopy,
                octantFullOpaque8), nowNanos);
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
        long stripped = PackedNodeKey.stripTier(parentNodeKey);
        int sx = PackedNodeKey.originSectionX(stripped);
        int sz = PackedNodeKey.originSectionZ(stripped);
        VclodPyramidDiskStore store = this.activeScope.pyramidStore;
        int rx = sx >> REGION_SHIFT;
        int rz = sz >> REGION_SHIFT;
        if (store != null) {
            int px = VclodV5Codec.pageCoordFromChunk(sx);
            int pz = VclodV5Codec.pageCoordFromChunk(sz);
            for (int lod = Math.max(1, desiredTargetLod); lod < fallbackLod; lod++) {
                boolean has = lod == 1 ? store.hasPage(1, rx, rz) : store.hasPage(lod, px, pz);
                if (has) {
                    return lod;
                }
            }
        }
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
                        scope.pyramidDir(),
                        VclodPyramidDiskStore.DEFAULT_SEGMENT_BYTES,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        scope.resourcePackHash,
                        compressor,
                        max1mDiskBytes);
            } catch (IOException ex) {
                LOGGER.warn("VoxelC failed to open .vclod v5 pyramid store: {}", ex.getMessage());
            }
            return scope.pyramidStore;
        }
    }

    /** Stages a raw {@link VclodCodec.RegionEntry} into write-behind coalescing RAM (0 disk I/O). */
    public void putEntry(VclodCodec.RegionEntry entry, long nowNanos) {
        putEntry(entry, nowNanos, false);
    }

    /** Stages a raw {@link VclodCodec.RegionEntry}, tagging {@code syncEdit} for exit flush ordering. */
    public void putEntry(VclodCodec.RegionEntry entry, long nowNanos, boolean syncEdit) {
        Objects.requireNonNull(entry, "entry");
        long canonicalKey = PackedNodeKey.stripTier(entry.sectionKey());
        int sx = PackedNodeKey.nx(canonicalKey);
        int sz = PackedNodeKey.nz(canonicalKey);
        int rx = sx >> REGION_SHIFT;
        int rz = sz >> REGION_SHIFT;
        int pageX = rx >> 1;
        int pageZ = rz >> 1;
        int qIdx = PyramidPageRecord.quadrantIndex(rx, rz);
        long colKey = PackedNodeKey.columnKey(0, sx, sz);
        SectionLodKey subKey = new SectionLodKey(canonicalKey, entry.lodLevel());

        VclodRegionScopeState scope = this.activeScope;
        PyramidPageRecord page = scope.getOrCreatePage(pageX, pageZ);
        boolean hadPageBefore = page.hasAnyPersistedPage() || page.ramQuadrantMask != 0;
        boolean hadEntryBefore = page.quadrant(qIdx).findFast(canonicalKey, entry.lodLevel()) != null;
        totalBytesGenerated.addAndGet(Math.max(0, entry.rawByteEstimate()));
        page.putEntry(qIdx, colKey, subKey, entry, nowNanos, syncEdit);
        page.touchAccess(ramAccessClock.incrementAndGet());
        scope.dirtyPages.put(page.pageCoordKey, page);
        if (!hadPageBefore || !hadEntryBefore || syncEdit) {
            pyramidDataGeneration.incrementAndGet();
        }
        if ((entry.lodLevel() & 0xFF) == 1 && !entry.isTombstone()) {
            eventQueue.recordLod1TileArchived(packRegionKey(sx >> 2, sz >> 2));
        }
        enforceDirtyRegionCap(scope, page.pageCoordKey);
    }

    /**
     * Atomically commits an entire chunk column {@code (chunkX, chunkZ)} over {@code [minSecY..maxSecY]}
     * into RAM with explicit empty-section tombstones for absent/demolished strata.
     */
    public void putColumnAtomic(
            int chunkX,
            int chunkZ,
            int minSecY,
            int maxSecY,
            List<VclodCodec.RegionEntry> occupiedEntries,
            long nowNanos) {
        putColumnAtomic(chunkX, chunkZ, minSecY, maxSecY, occupiedEntries, nowNanos, false);
    }

    /** Atomically commits an entire chunk column {@code (chunkX, chunkZ)} over {@code [minSecY..maxSecY]}. */
    public void putColumnAtomic(
            int chunkX,
            int chunkZ,
            int minSecY,
            int maxSecY,
            List<VclodCodec.RegionEntry> occupiedEntries,
            long nowNanos,
            boolean syncEdit) {
        int rx = chunkX >> REGION_SHIFT;
        int rz = chunkZ >> REGION_SHIFT;
        int pageX = rx >> 1;
        int pageZ = rz >> 1;
        int qIdx = PyramidPageRecord.quadrantIndex(rx, rz);

        VclodRegionScopeState scope = this.activeScope;
        PyramidPageRecord page = scope.getOrCreatePage(pageX, pageZ);
        boolean hadPageBefore = page.hasAnyPersistedPage() || page.ramQuadrantMask != 0;
        boolean hadColumnBefore = page.quadrant(qIdx).hasColumnLod1Data(chunkX, chunkZ);
        if (occupiedEntries != null) {
            for (VclodCodec.RegionEntry entry : occupiedEntries) {
                if (entry != null && !entry.isTombstone()) {
                    totalBytesGenerated.addAndGet(Math.max(0, entry.rawByteEstimate()));
                }
            }
        }
        page.putColumnAtomic(qIdx, chunkX, chunkZ, minSecY, maxSecY, occupiedEntries, nowNanos, syncEdit);
        page.touchAccess(ramAccessClock.incrementAndGet());
        scope.dirtyPages.put(page.pageCoordKey, page);
        if (!hadPageBefore || !hadColumnBefore || syncEdit) {
            pyramidDataGeneration.incrementAndGet();
        }
        if (occupiedEntries != null && !occupiedEntries.isEmpty()) {
            eventQueue.recordLod1TileArchived(packRegionKey(chunkX >> 2, chunkZ >> 2));
        }
        enforceDirtyRegionCap(scope, page.pageCoordKey);
    }

    /** Updates section-level sparse beacons inside the page record without waking disk write-behind unless modified. */
    public void updateSectionBeacons(long sectionKey, List<VclodV5Codec.PageBeacon> beacons) {
        long canonicalKey = PackedNodeKey.stripTier(sectionKey);
        int sx = PackedNodeKey.nx(canonicalKey);
        int sz = PackedNodeKey.nz(canonicalKey);
        int pageX = (sx >> REGION_SHIFT) >> 1;
        int pageZ = (sz >> REGION_SHIFT) >> 1;
        VclodRegionScopeState scope = this.activeScope;
        PyramidPageRecord page = scope.getPage(pageX, pageZ);
        if (page != null) {
            page.setSectionBeacons(canonicalKey, beacons);
            if (beacons != null && !beacons.isEmpty()) {
                beaconScanDirty = true;
            }
        }
    }

    private volatile boolean beaconScanDirty = true;
    private volatile long cachedBeaconGen = Long.MIN_VALUE;
    private volatile int cachedBeaconSuperCount = -1;
    private volatile VclodRegionScopeState cachedBeaconScope;
    private volatile boolean cachedHasAnyBeacons;

    /** Collects deduplicated active horizon beacons across resident {@code LOD 1} and {@code LOD 2..4} pages. */
    public void collectActivePageBeacons(List<VclodV5Codec.PageBeacon> out, int maxBeacons) {
        out.clear();
        VclodRegionScopeState scope = this.activeScope;
        if (scope == null || maxBeacons <= 0) {
            return;
        }
        long gen = pyramidDataGeneration.get();
        int superCount = scope.superNodePages.size();
        if (!beaconScanDirty && cachedBeaconScope == scope
                && gen == cachedBeaconGen && superCount == cachedBeaconSuperCount
                && !cachedHasAnyBeacons) {
            return;
        }
        List<VclodV5Codec.PageBeacon> raw = new ArrayList<>(Math.min(maxBeacons * 2, 128));
        for (VclodSuperNodePageCache.CachedSuperNodePage page : scope.superNodePages.values()) {
            if (page != null && !page.beacons().isEmpty()) {
                raw.addAll(page.beacons());
            }
        }
        for (PyramidPageRecord rec : scope.pages.values()) {
            List<VclodV5Codec.PageBeacon> pb = rec.collectPageBeacons();
            if (!pb.isEmpty()) {
                raw.addAll(pb);
            }
        }
        beaconScanDirty = false;
        cachedBeaconScope = scope;
        cachedBeaconGen = gen;
        cachedBeaconSuperCount = superCount;
        cachedHasAnyBeacons = !raw.isEmpty();
        if (!raw.isEmpty()) {
            out.addAll(HorizonBeaconStream2Emitter.deduplicateAndCapBeacons(raw, maxBeacons));
        }
    }

    private void enforceDirtyRegionCap(VclodRegionScopeState scope, long keepPageKey) {
        while (countNonBackpressureDirtyQuadrants(scope) > MAX_DIRTY_RAM_REGIONS) {
            long oldestNanos = Long.MAX_VALUE;
            PyramidPageRecord oldestPage = null;
            for (PyramidPageRecord candidate : scope.dirtyPages.values()) {
                if (candidate.pageCoordKey == keepPageKey || candidate.backpressureQueued) {
                    continue;
                }
                if (!candidate.isAnyDirty()) {
                    scope.dirtyPages.remove(candidate.pageCoordKey, candidate);
                    continue;
                }
                long t = candidate.earliestDirtyNanos();
                if (oldestPage == null || t < oldestNanos) {
                    oldestNanos = t;
                    oldestPage = candidate;
                }
            }
            if (oldestPage == null) {
                break;
            }
            int quadCount = Math.max(1, oldestPage.dirtyQuadrantCount());
            if (closing.get()) {
                oldestPage.discardDirtyOnAbort();
                scope.dirtyPages.remove(oldestPage.pageCoordKey, oldestPage);
                evictedDirtyRegions.addAndGet(quadCount);
                continue;
            }
            if (pageFlusher.scheduleBackpressurePageFlush(scope, oldestPage)) {
                backpressureFlushedRegions.addAndGet(quadCount);
            } else if (oldestPage.isAnyDirty()) {
                oldestPage.discardDirtyOnAbort();
                scope.dirtyPages.remove(oldestPage.pageCoordKey, oldestPage);
                evictedDirtyRegions.addAndGet(quadCount);
            } else {
                scope.dirtyPages.remove(oldestPage.pageCoordKey, oldestPage);
            }
        }
    }

    private static int countNonBackpressureDirtyQuadrants(VclodRegionScopeState scope) {
        int count = 0;
        for (PyramidPageRecord p : scope.dirtyPages.values()) {
            if (!p.backpressureQueued) {
                count += p.dirtyQuadrantCount();
            }
        }
        return count;
    }

    public int loadedRamRegionCount() {
        int count = 0;
        for (PyramidPageRecord page : activeScope.pages.values()) {
            count += page.populatedRamQuadrantCount();
        }
        return count;
    }

    public boolean hasAnyKnownRegions() {
        for (PyramidPageRecord page : activeScope.pages.values()) {
            if (page.hasAnyPersistedPage() || page.ramQuadrantMask != 0) {
                return true;
            }
        }
        return false;
    }

    public boolean hasAnyKnownPyramidPages() {
        for (PyramidPageRecord page : activeScope.pages.values()) {
            if (page.hasAnyPersistedPage()) {
                return true;
            }
        }
        return false;
    }

    /** Wait-free check whether the active scope has any persisted pyramid page or pure-RAM {@code LOD 1} region. */
    public boolean hasAnyKnownHorizonData() {
        for (PyramidPageRecord page : activeScope.pages.values()) {
            if (page.hasAnyPersistedPage() || page.ramQuadrantMask != 0 || page.dirtyQuadrantMask != 0) {
                return true;
            }
        }
        return false;
    }

    public boolean hasPersistedPyramidPage(int pageX, int pageZ) {
        PyramidPageRecord page = activeScope.getPage(pageX, pageZ);
        return page != null && page.hasAnyPersistedPage();
    }

    public boolean hasPersistedRegion(int regionX, int regionZ) {
        PyramidPageRecord page = activeScope.getPage(regionX >> 1, regionZ >> 1);
        return page != null && page.hasPersistedQuadrant(PyramidPageRecord.quadrantIndex(regionX, regionZ));
    }

    public boolean hasRegionData(int regionX, int regionZ) {
        PyramidPageRecord page = activeScope.getPage(regionX >> 1, regionZ >> 1);
        return page != null && page.hasRegionData(PyramidPageRecord.quadrantIndex(regionX, regionZ));
    }

    /** Wait-free check whether quadrant {@code (regionX, regionZ)} specifically has RAM or persisted {@code LOD 1} data. */
    public boolean hasLod1RegionData(int regionX, int regionZ) {
        PyramidPageRecord page = activeScope.getPage(regionX >> 1, regionZ >> 1);
        return page != null && page.hasLod1RegionData(PyramidPageRecord.quadrantIndex(regionX, regionZ));
    }

    /** Wait-free O(1) check whether {@code 8×8} region {@code (regionX, regionZ)} has unflushed dirty data in RAM or backpressure queue. */
    public boolean isRegionDirty(int regionX, int regionZ) {
        PyramidPageRecord page = activeScope.getPage(regionX >> 1, regionZ >> 1);
        return page != null && page.isQuadrantDirty(PyramidPageRecord.quadrantIndex(regionX, regionZ));
    }

    /** Wait-free O(1) check whether any {@code 8×8} quadrant inside {@code 256 m} page {@code (pageX, pageZ)} is dirty in RAM or queued. */
    public boolean hasDirtyRegionInPage(int pageX, int pageZ) {
        PyramidPageRecord page = activeScope.getPage(pageX, pageZ);
        return page != null && (page.isAnyDirty() || page.backpressureQueued);
    }

    /**
     * Returns {@code true} when {@code 256 m} page {@code (pageX, pageZ)} has dirty data that should block
     * super-node coarsening (either an active/cold flush or a large warm edit), while letting tiny
     * warm deltas deferred for write-amp coalesce without stalling horizon coarsening for 60 s.
     */
    public boolean hasCoarseningBlockedByDirtyPage(int pageX, int pageZ) {
        PyramidPageRecord page = activeScope.getPage(pageX, pageZ);
        if (page == null || (!page.isAnyDirty() && !page.backpressureQueued)) {
            return false;
        }
        return !VclodPyramidPageFlusher.isWarmRewriteDeferred(activeScope, page);
    }

    /** Wait-free O(1) check whether {@code 8×8} quadrant {@code (regionX, regionZ)} is persisted AND rolled up on disk. */
    public boolean isQuadrantRolledUpOnDisk(int regionX, int regionZ) {
        PyramidPageRecord page = activeScope.getPage(regionX >> 1, regionZ >> 1);
        if (page == null) {
            return false;
        }
        int q = PyramidPageRecord.quadrantIndex(regionX, regionZ);
        return page.hasPersistedQuadrant(q) && !page.isQuadrantDirty(q) && !page.isPageRollupPending();
    }

    /**
     * Returns {@code true} when quadrant {@code (regionX, regionZ)} has rolled-up {@code LOD 2..4} coverage
     * on disk AND either is clean or holds only a tiny warm delta deferred below the page rewrite threshold.
     */
    public boolean isQuadrantCoarsenableOnDisk(int regionX, int regionZ) {
        PyramidPageRecord page = activeScope.getPage(regionX >> 1, regionZ >> 1);
        if (page == null || page.isPageRollupPending()) {
            return false;
        }
        int q = PyramidPageRecord.quadrantIndex(regionX, regionZ);
        if (!page.hasPersistedQuadrant(q)) {
            return false;
        }
        return !page.isQuadrantDirty(q) || VclodPyramidPageFlusher.isWarmRewriteDeferred(activeScope, page);
    }

    /** Wait-free O(1) check whether {@code 256 m} page {@code (pageX, pageZ)} has an incomplete {@code LOD 2..4} parent rollup. */
    public boolean isPageRollupPending(int pageX, int pageZ) {
        PyramidPageRecord page = activeScope.getPage(pageX, pageZ);
        return page != null && page.isPageRollupPending();
    }

    /** Package-private test hook toggling explicit parent-rollup pending state for {@code (pageX, pageZ)}. */
    public void setPageRollupPendingForTest(int pageX, int pageZ, boolean pending) {
        activeScope.getOrCreatePage(pageX, pageZ).rollupPendingOverride = pending;
    }

    public boolean isRegionLoadedInRam(int regionX, int regionZ) {
        PyramidPageRecord page = activeScope.getPage(regionX >> 1, regionZ >> 1);
        return page == null || page.isQuadrantLoadedInRam(PyramidPageRecord.quadrantIndex(regionX, regionZ));
    }

    /** Queues a high-priority asynchronous disk load onto {@code LoadDeque} (strictly preempts flushes). */
    public void requestAsyncRegionLoad(int regionX, int regionZ) {
        requestAsyncPageLoadInternal(regionX, regionZ, true, VclodAsyncIoWorker.BAND_HORIZON_LOD1);
    }

    /** Queues a fast {@code LOD 1}-only asynchronous disk load onto {@code LoadDeque} (skips slicing {@code LOD 2..4}). */
    public void requestAsyncLod1RegionLoad(int regionX, int regionZ) {
        requestAsyncPageLoadInternal(regionX, regionZ, false, VclodAsyncIoWorker.BAND_HORIZON_LOD1);
    }

    /** Returns and clears whether any bounded event queue dropped notifications under burst load. */
    public boolean consumeEventQueueOverflowed() {
        return eventQueue.consumeOverflowed();
    }

    /** Queues an urgent {@link VclodAsyncIoWorker#BAND_URGENT} {@code LOD 1} load for {@code LOD 0} overlap handover. */
    public void requestAsyncLod1RegionLoadUrgent(int regionX, int regionZ) {
        requestAsyncPageLoadInternal(regionX, regionZ, false, VclodAsyncIoWorker.BAND_URGENT, false);
    }

    /** Updates zero-alloc Spyglass {@code staleCheck} gate and cancels queued zoom I/O during fast pan/release. */
    public void updateSpyglassReadGate(boolean zoomActive, boolean fastPanning) {
        spyglassFastPanBlocked = fastPanning;
        if (fastPanning || !zoomActive) {
            spyglassReadEpoch.incrementAndGet();
        }
    }

    /** Queues an urgent Spyglass {@link VclodAsyncIoWorker#BAND_URGENT} {@code LOD 1} load gated by pan {@code staleCheck}. */
    public boolean requestAsyncLod1RegionLoadSpyglass(int regionX, int regionZ) {
        if (spyglassFastPanBlocked) {
            return false;
        }
        return requestAsyncPageLoadInternal(regionX, regionZ, false, VclodAsyncIoWorker.BAND_URGENT, true);
    }

    /** Queues a speculative out-of-horizon corridor prefetch {@code LOD 1} load ({@link VclodAsyncIoWorker#BAND_SPECULATIVE_PREFETCH}). */
    public void requestAsyncLod1RegionPrefetch(int regionX, int regionZ) {
        if (ioWorker.queuedReadCount() >= VclodAsyncIoWorker.MAX_QUEUED_READS / 2) {
            return;
        }
        requestAsyncPageLoadInternal(regionX, regionZ, false, VclodAsyncIoWorker.BAND_SPECULATIVE_PREFETCH, false);
    }

    private volatile boolean spyglassFastPanBlocked;
    private final AtomicInteger spyglassReadEpoch = new AtomicInteger(0);

    private boolean requestAsyncPageLoadInternal(
            int regionX, int regionZ, boolean fullMultiLod, int priorityTier) {
        return requestAsyncPageLoadInternal(regionX, regionZ, fullMultiLod, priorityTier, false);
    }

    private boolean requestAsyncPageLoadInternal(
            int regionX, int regionZ, boolean fullMultiLod, int priorityTier, boolean spyglassGated) {
        if (spyglassGated && spyglassFastPanBlocked) {
            return false;
        }
        VclodRegionScopeState scope = this.activeScope;
        PyramidPageRecord page = scope.getPage(regionX >> 1, regionZ >> 1);
        int qIdx = PyramidPageRecord.quadrantIndex(regionX, regionZ);
        if (page == null || (fullMultiLod ? !page.hasRegionData(qIdx) : !page.hasLod1RegionData(qIdx))) {
            return false;
        }
        if (fullMultiLod ? page.fullLoadedFromDisk : page.lod1LoadedFromDisk) {
            return false;
        }
        AtomicBoolean token = fullMultiLod ? page.fullLoadQueued : page.lod1LoadQueued;
        if (!token.compareAndSet(false, true)) {
            return false;
        }
        int capturedZoomEpoch = spyglassGated ? spyglassReadEpoch.get() : 0;
        pendingAsyncLoads.incrementAndGet();
        int targetChunkX = (page.pageX << 4) + 8;
        int targetChunkZ = (page.pageZ << 4) + 8;
        if (!ioWorker.submitPrioritizedLoad(
                priorityTier,
                targetChunkX,
                targetChunkZ,
                () -> closing.get() || this.activeScope != scope
                        || (fullMultiLod ? page.fullLoadedFromDisk : page.lod1LoadedFromDisk)
                        || (spyglassGated && (spyglassFastPanBlocked || spyglassReadEpoch.get() != capturedZoomEpoch)),
                () -> {
                    try {
                        if (!closing.get()) {
                            pageDecoder.loadPageIntoRam(scope, page, fullMultiLod);
                            trimCleanPagesIfNeeded(scope, page);
                            beaconScanDirty = true;
                        }
                    } finally {
                        token.set(false);
                        pendingAsyncLoads.decrementAndGet();
                    }
                },
                () -> {
                    token.set(false);
                    pendingAsyncLoads.decrementAndGet();
                })) {
            token.set(false);
            pendingAsyncLoads.decrementAndGet();
            return false;
        }
        return true;
    }

    /** Returns a snapshot of packed {@code (pageX, pageZ)} coordinates known in the active scope's pyramid store. */
    public long[] knownPyramidPageCoordsSnapshot() {
        List<PyramidPageRecord> allPages = activeScope.pages.values();
        long[] buf = new long[allPages.size()];
        int count = 0;
        for (int i = 0; i < allPages.size(); i++) {
            PyramidPageRecord page = allPages.get(i);
            if (page.hasAnyPersistedPage()) {
                buf[count++] = page.pageCoordKey;
            }
        }
        return count == buf.length ? buf : Arrays.copyOf(buf, count);
    }

    private record KnownPagesSnapshot(
            VclodRegionScopeState scope,
            long generation,
            int mapSize,
            long[] coords) {
    }

    private volatile KnownPagesSnapshot cachedKnownPages;

    /**
     * Returns a unified snapshot of packed {@code (pageX, pageZ)} coordinates for all {@code 256 m}
     * pages that have either persisted {@code pyramid_v5} data OR unpersisted pure-RAM {@code LOD 1} regions.
     */
    public long[] knownHorizonPageCoordsSnapshot() {
        VclodRegionScopeState scope = this.activeScope;
        long gen = pyramidDataGeneration.get();
        int mapSize = scope.pages.size();
        KnownPagesSnapshot cached = this.cachedKnownPages;
        if (cached != null && cached.scope() == scope
                && cached.generation() == gen && cached.mapSize() == mapSize) {
            return cached.coords();
        }
        List<PyramidPageRecord> allPages = scope.pages.values();
        long[] buf = new long[allPages.size()];
        int count = 0;
        for (int i = 0; i < allPages.size(); i++) {
            PyramidPageRecord page = allPages.get(i);
            if (page.hasAnyPersistedPage() || page.ramQuadrantMask != 0 || page.dirtyQuadrantMask != 0) {
                buf[count++] = page.pageCoordKey;
            }
        }
        long[] result = count == buf.length ? buf : Arrays.copyOf(buf, count);
        this.cachedKnownPages = new KnownPagesSnapshot(scope, gen, mapSize, result);
        return result;
    }

    /** Wait-free, zero-allocation O(1) check whether {@code 256 m} page {@code (pageX, pageZ)} has any RAM or disk data. */
    public boolean hasAnyDataInPage(int pageX, int pageZ) {
        PyramidPageRecord page = activeScope.getPage(pageX, pageZ);
        return page != null && (page.hasAnyPersistedPage() || page.ramQuadrantMask != 0 || page.dirtyQuadrantMask != 0);
    }

    public boolean hasPyramidPage(int lodLevel, int pageX, int pageZ) {
        PyramidPageRecord page = activeScope.getPage(pageX, pageZ);
        return page != null && page.hasPersistedLod(lodLevel);
    }

    public boolean isSuperNodePageLoaded(int lodLevel, int pageX, int pageZ) {
        if (lodLevel < 2 || lodLevel > 4) {
            return true;
        }
        VclodRegionScopeState scope = this.activeScope;
        PyramidPageRecord page = scope.getPage(pageX, pageZ);
        if (page == null || !page.hasPersistedLod(lodLevel)) {
            return true;
        }
        return scope.superNodePages.containsKey(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ));
    }

    public List<VclodV5Codec.PageNodeEntry> getSuperNodePageEntries(int lodLevel, int pageX, int pageZ) {
        VclodSuperNodePageCache.CachedSuperNodePage cached = getCachedSuperNodePage(lodLevel, pageX, pageZ);
        return cached != null ? cached.entries() : null;
    }

    public VclodSuperNodePageCache.CachedSuperNodePage getCachedSuperNodePage(int lodLevel, int pageX, int pageZ) {
        if (lodLevel < 2 || lodLevel > 4) {
            return null;
        }
        return activeScope.superNodePages.get(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ));
    }

    /** Queues a prioritized single-page {@code LOD 2..4} super-node decode & pre-pack onto the reader pool. */
    public boolean requestAsyncSuperNodePageLoad(int lodLevel, int pageX, int pageZ) {
        int tier = Math.clamp(5 - lodLevel, VclodAsyncIoWorker.BAND_HORIZON_LOD4, VclodAsyncIoWorker.BAND_HORIZON_LOD2);
        return requestAsyncSuperNodePageLoadInternal(lodLevel, pageX, pageZ, tier);
    }

    /** Queues an urgent {@link VclodAsyncIoWorker#BAND_URGENT} super-node page load for {@code LOD 0} overlap split. */
    public boolean requestAsyncSuperNodePageLoadUrgent(int lodLevel, int pageX, int pageZ) {
        return requestAsyncSuperNodePageLoadInternal(lodLevel, pageX, pageZ, VclodAsyncIoWorker.BAND_URGENT, false);
    }

    /** Queues an urgent Spyglass {@link VclodAsyncIoWorker#BAND_URGENT} super-node read gated by pan {@code staleCheck}. */
    public boolean requestAsyncSuperNodePageLoadSpyglass(int lodLevel, int pageX, int pageZ) {
        if (spyglassFastPanBlocked) {
            return false;
        }
        return requestAsyncSuperNodePageLoadInternal(lodLevel, pageX, pageZ, VclodAsyncIoWorker.BAND_URGENT, true);
    }

    /** Queues a deduplicated off-thread parent rollup repair when persisted LOD 1 lacks covering LOD 2 nodes. */
    public boolean requestAsyncParentRollupRepair(int pageX, int pageZ) {
        return pageFlusher.requestAsyncParentRollupRepair(this.activeScope, pageX, pageZ);
    }

    /** Queues a speculative out-of-horizon corridor prefetch super-node load ({@link VclodAsyncIoWorker#BAND_SPECULATIVE_PREFETCH}). */
    public boolean requestAsyncSuperNodePagePrefetch(int lodLevel, int pageX, int pageZ) {
        if (ioWorker.queuedReadCount() >= VclodAsyncIoWorker.MAX_QUEUED_READS / 2) {
            return false;
        }
        return requestAsyncSuperNodePageLoadInternal(
                lodLevel, pageX, pageZ, VclodAsyncIoWorker.BAND_SPECULATIVE_PREFETCH, false);
    }

    private boolean requestAsyncSuperNodePageLoadInternal(int lodLevel, int pageX, int pageZ, int priorityTier) {
        return requestAsyncSuperNodePageLoadInternal(lodLevel, pageX, pageZ, priorityTier, false);
    }

    private boolean requestAsyncSuperNodePageLoadInternal(
            int lodLevel, int pageX, int pageZ, int priorityTier, boolean spyglassGated) {
        if (closing.get() || lodLevel < 2 || lodLevel > 4 || (spyglassGated && spyglassFastPanBlocked)) {
            return false;
        }
        VclodRegionScopeState scope = this.activeScope;
        PyramidPageRecord page = scope.getPage(pageX, pageZ);
        long pk = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        if (page == null || !page.hasPersistedLod(lodLevel)
                || scope.superNodePages.containsKey(pk)
                || !scope.superNodeLoadsInFlight.add(pk)) {
            return false;
        }
        int capturedZoomEpoch = spyglassGated ? spyglassReadEpoch.get() : 0;
        pendingAsyncLoads.incrementAndGet();
        int targetChunkX = (pageX << 4) + 8;
        int targetChunkZ = (pageZ << 4) + 8;
        if (!ioWorker.submitPrioritizedLoad(
                priorityTier,
                targetChunkX,
                targetChunkZ,
                () -> closing.get() || this.activeScope != scope || scope.superNodePages.containsKey(pk)
                        || (spyglassGated && (spyglassFastPanBlocked || spyglassReadEpoch.get() != capturedZoomEpoch)),
                () -> {
                    try {
                        if (!closing.get()) {
                            long uvEpoch = this.materialUvEpoch.get();
                            pageDecoder.loadSuperNodePage(
                                    scope, lodLevel, pageX, pageZ,
                                    this.materialUvLookup, uvEpoch,
                                    pageFlusher.camChunkX(), pageFlusher.camChunkZ());
                            beaconScanDirty = true;
                        }
                    } finally {
                        scope.superNodeLoadsInFlight.remove(pk);
                        pendingAsyncLoads.decrementAndGet();
                    }
                },
                () -> {
                    scope.superNodeLoadsInFlight.remove(pk);
                    pendingAsyncLoads.decrementAndGet();
                })) {
            scope.superNodeLoadsInFlight.remove(pk);
            pendingAsyncLoads.decrementAndGet();
            return false;
        }
        return true;
    }

    public List<VclodV5Codec.PageNodeEntry> loadSuperNodePageSync(int lodLevel, int pageX, int pageZ) {
        long uvEpoch = this.materialUvEpoch.get();
        return pageDecoder.loadSuperNodePage(
                this.activeScope, lodLevel, pageX, pageZ,
                this.materialUvLookup, uvEpoch,
                pageFlusher.camChunkX(), pageFlusher.camChunkZ()).entries();
    }

    public int drainRecentlyLoadedSuperNodePages(LongConsumer consumer) {
        return eventQueue.drainRecentlyLoadedSuperNodePages(consumer);
    }

    public boolean hasPendingAsyncLoads() { return pendingAsyncLoads.get() > 0; }

    public int drainRecentlyLoadedRegions(LongConsumer consumer) {
        return eventQueue.drainRecentlyLoadedRegions(consumer);
    }

    public int drainRecentlyUpdatedPyramidPages(LongConsumer consumer) {
        return eventQueue.drainRecentlyUpdatedPyramidPages(consumer);
    }

    public int drainRecentlyArchivedLod1Tiles(LongConsumer consumer) {
        return eventQueue.drainRecentlyArchivedLod1Tiles(consumer);
    }

    /** Strictly RAM-only wait-free lookup (0 locks, 0 disk I/O, 0 heap allocations). */
    public VclodCodec.RegionEntry findSectionInRam(long sectionKey, byte lodLevel) {
        long canonicalKey = PackedNodeKey.stripTier(sectionKey);
        int sx = PackedNodeKey.nx(canonicalKey);
        int sz = PackedNodeKey.nz(canonicalKey);
        int rx = sx >> REGION_SHIFT;
        int rz = sz >> REGION_SHIFT;
        PyramidPageRecord page = activeScope.getPage(rx >> 1, rz >> 1);
        if (page == null) {
            return null;
        }
        QuadrantData qd = page.quadrant(PyramidPageRecord.quadrantIndex(rx, rz));
        if (!qd.hasColumnData(sx, sz)) {
            return null;
        }
        VclodCodec.RegionEntry found = qd.findFast(canonicalKey, lodLevel);
        if (found != null) {
            page.touchAccess(ramAccessClock.incrementAndGet());
        }
        return found;
    }

    /**
     * Strictly RAM-only wait-free lookup of a background pre-folded {@code 2m} {@code LOD 1} entry
     * (0 locks, 0 disk I/O, 0 Render-Thread rollup/allocations).
     */
    public VclodCodec.RegionEntry findFolded2mSectionInRam(long sectionKey) {
        long canonicalKey = PackedNodeKey.stripTier(sectionKey);
        int sx = PackedNodeKey.nx(canonicalKey);
        int sz = PackedNodeKey.nz(canonicalKey);
        int rx = sx >> REGION_SHIFT;
        int rz = sz >> REGION_SHIFT;
        PyramidPageRecord page = activeScope.getPage(rx >> 1, rz >> 1);
        if (page == null) {
            return null;
        }
        QuadrantData qd = page.quadrant(PyramidPageRecord.quadrantIndex(rx, rz));
        if (!qd.hasColumnLod1Data(sx, sz)) {
            return null;
        }
        VclodCodec.RegionEntry folded = qd.findFolded2mFast(canonicalKey);
        if (folded != null) {
            page.touchAccess(ramAccessClock.incrementAndGet());
        }
        return folded;
    }

    /** Wait-free, zero-allocation O(1) bitmask test for renderable {@code LOD 1} geometry at {@code (chunkX, sy, chunkZ)}. */
    public boolean mayHaveRenderableLod1SectionInRam(int chunkX, int sy, int chunkZ) {
        QuadrantData qd = activeScope.findQuadrantForRegion(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT);
        return qd != null && qd.mayHaveRenderableLod1Section(chunkX, sy, chunkZ);
    }

    /** Wait-free zero-allocation O(1) check whether column {@code (chunkX, chunkZ)} has any cached entries in RAM. */
    public boolean hasLoadedColumnData(int chunkX, int chunkZ) {
        QuadrantData qd = activeScope.findQuadrantForRegion(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT);
        return qd != null && qd.hasColumnData(chunkX, chunkZ);
    }

    /** Wait-free zero-allocation O(1) check whether column {@code (chunkX, chunkZ)} has cached canonical {@code LOD 1} entries in RAM. */
    public boolean hasLoadedColumnLod1Data(int chunkX, int chunkZ) {
        QuadrantData qd = activeScope.findQuadrantForRegion(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT);
        return qd != null && qd.hasColumnLod1Data(chunkX, chunkZ);
    }

    /** Wait-free O(1) check whether column {@code (chunkX, chunkZ)} has a non-tombstone {@code LOD 1} section at {@code sy}. */
    public boolean hasLoadedColumnSectionLod1(int chunkX, int sy, int chunkZ) {
        VclodCodec.RegionEntry entry = findSectionInRam(PackedNodeKey.packLod0(chunkX, sy, chunkZ), (byte) 1);
        return entry != null && !entry.isTombstone();
    }

    /** Wait-free check whether column {@code (chunkX, chunkZ)} has any sunlit ({@code skyLight > 0}) {@code LOD 1} section in RAM. */
    public boolean hasLoadedColumnSunlitLod1Data(int chunkX, int chunkZ) {
        QuadrantData qd = activeScope.findQuadrantForRegion(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT);
        if (qd == null) {
            return false;
        }
        ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> col =
                qd.byColumn.get(PackedNodeKey.columnKey(0, chunkX, chunkZ));
        if (col == null || col.isEmpty()) {
            return false;
        }
        for (VclodCodec.RegionEntry e : col.values()) {
            if ((e.lodLevel() & 0xFF) == 1 && !e.isTombstone() && ((e.uniformLight() >>> 4) & 0xF) > 0) {
                return true;
            }
        }
        return false;
    }

    public int collectLoadedColumnBestLodEntries(
            int chunkX, int chunkZ, byte preferredLod, List<VclodCodec.RegionEntry> outTopDown) {
        return collectLoadedColumnBestLodEntries(chunkX, chunkZ, preferredLod, 4, outTopDown);
    }

    /** Wait-free, zero-disk-I/O column-uniform lookup capped strictly to {@code [1..maxAllowedLod]}. */
    public int collectLoadedColumnBestLodEntries(
            int chunkX, int chunkZ, byte preferredLod, int maxAllowedLod, List<VclodCodec.RegionEntry> outTopDown) {
        outTopDown.clear();
        if (maxAllowedLod <= 0) {
            return 0;
        }
        QuadrantData qd = activeScope.findQuadrantForRegion(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT);
        return qd != null ? collectFromQuadrantRam(qd, chunkX, chunkZ, preferredLod, maxAllowedLod, true, outTopDown) : 0;
    }

    public VclodCodec.RegionEntry findSection(long sectionKey, byte lodLevel) {
        return findSectionInRam(sectionKey, lodLevel);
    }

    public VclodCodec.RegionEntry findNearestLodSection(long sectionKey, byte preferredLod) {
        return findNearestLodSection(sectionKey, preferredLod, 4);
    }

    public VclodCodec.RegionEntry findNearestLodSection(long sectionKey, byte preferredLod, int maxAllowedLod) {
        if (maxAllowedLod <= 0) {
            return null;
        }
        long canonicalKey = PackedNodeKey.stripTier(sectionKey);
        int cap = Math.clamp(maxAllowedLod, 1, 4);
        int pref = Math.clamp(preferredLod & 0xFF, 1, cap);
        VclodCodec.RegionEntry exact = findSectionInRam(canonicalKey, (byte) pref);
        if (exact != null) {
            return exact;
        }
        for (int delta = 1; delta <= 3; delta++) {
            if (pref + delta <= cap) {
                VclodCodec.RegionEntry coarser = findSectionInRam(canonicalKey, (byte) (pref + delta));
                if (coarser != null) {
                    return coarser;
                }
            }
            if (pref - delta >= 1) {
                VclodCodec.RegionEntry finer = findSectionInRam(canonicalKey, (byte) (pref - delta));
                if (finer != null) {
                    return finer;
                }
            }
        }
        return null;
    }

    /** Collects the best available {@code LOD 1..4} entry per section Y top-down (loads on demand for tests). */
    public int collectColumnBestLodEntries(
            int chunkX, int chunkZ, byte preferredLod, List<VclodCodec.RegionEntry> outTopDown) {
        outTopDown.clear();
        int rx = chunkX >> REGION_SHIFT;
        int rz = chunkZ >> REGION_SHIFT;
        VclodRegionScopeState scope = this.activeScope;
        PyramidPageRecord page = scope.getPage(rx >> 1, rz >> 1);
        int qIdx = PyramidPageRecord.quadrantIndex(rx, rz);
        if (page == null || !page.hasRegionData(qIdx)) {
            return 0;
        }
        if (!page.fullLoadedFromDisk) {
            pageDecoder.loadPageIntoRam(scope, page, true);
        }
        return collectFromQuadrantRam(page.quadrant(qIdx), chunkX, chunkZ, preferredLod, 4, false, outTopDown);
    }

    /** Schedules a non-blocking parallel-encode quiescent-page flush &amp; inbox-adoption sweep. */
    public void scheduleDueFlushesAsync(long nowNanos) {
        VclodRegionScopeState scope = this.activeScope;
        boolean hasDirty = !scope.dirtyPages.isEmpty();
        boolean inboxPollDue = !closing.get()
                && (lastInboxPollNanos == 0L || (nowNanos - lastInboxPollNanos) >= INBOX_POLL_INTERVAL_NANOS);
        if ((!hasDirty && !inboxPollDue) || !dueSweepQueued.compareAndSet(false, true)) {
            return;
        }
        if (!ioWorker.submitFlush(() -> {
            boolean rescheduleContinuation = false;
            try {
                if (hasDirty) {
                    int scheduled = pageFlusher.scheduleDuePagesParallel(
                            scope, nowNanos, 4, ASYNC_PARTIAL_PAGE_QUIET_SETTLE_NANOS);
                    if (!closing.get() && scheduled > 0) {
                        if (scope.pyramidStore != null && scope.pyramidStore.isCompactionDue()) {
                            pageFlusher.tryCompactStoreOnIoThread(scope.pyramidStore);
                        }
                        if (pageFlusher.hasAnyDuePage(scope, nowNanos, ASYNC_PARTIAL_PAGE_QUIET_SETTLE_NANOS)) {
                            rescheduleContinuation = true;
                        }
                    }
                }
                if (inboxPollDue && !closing.get() && pendingAsyncLoads.get() == 0) {
                    lastInboxPollNanos = nowNanos;
                    adoptInboxForScopeOnIoThread(scope, 16);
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

    public void flushAllAsync() {
        VclodRegionScopeState scope = this.activeScope;
        if (!scope.dirtyPages.isEmpty()) {
            ioWorker.submitFlush(() -> pageFlusher.flushScopeAll(scope, false));
        }
    }

    public int flushDueRegions(long nowNanos) {
        return pageFlusher.flushDueRegionsInternal(this.activeScope, nowNanos, Integer.MAX_VALUE, 0L);
    }

    public int flushAllSync() {
        ioWorker.drainPendingSync();
        int flushed = 0;
        for (VclodRegionScopeState scope : scopesById.values()) {
            flushed += pageFlusher.flushScopeAll(scope, false);
        }
        return flushed;
    }

    /** Loads all persisted {@code pyramid_v5} entries belonging to region {@code (regionX, regionZ)} directly from disk. */
    public List<VclodCodec.RegionEntry> loadRegion(int regionX, int regionZ) {
        return pageDecoder.readRegionEntriesDirect(this.activeScope, regionX, regionZ);
    }

    public Path pyramidDir() { return activeScope.pyramidDir(); }

    public int pendingDirtyRegionCount() {
        return countNonBackpressureDirtyQuadrants(activeScope);
    }

    boolean isSyncEditPendingInPageForTest(int pageX, int pageZ) {
        PyramidPageRecord page = activeScope.getPage(pageX, pageZ);
        return page != null && page.hasSyncEdit;
    }

    public int retainedScopeCount() { return scopesById.size(); }

    public int retainedRamRegionCount() {
        int total = 0;
        for (VclodRegionScopeState scope : scopesById.values()) {
            for (PyramidPageRecord page : scope.pages.values()) {
                total += page.populatedRamQuadrantCount();
            }
        }
        return total;
    }

    public long totalDiskWrites() { return totalDiskWrites.get(); }
    public long totalBytesWritten() { return totalBytesWritten.get(); }
    public long totalBytesGenerated() { return totalBytesGenerated.get(); }
    public long skippedUnchangedWrites() { return skippedUnchangedWrites.get(); }
    public long evictedDirtyRegions() { return evictedDirtyRegions.get(); }
    public long backpressureFlushedRegions() { return backpressureFlushedRegions.get(); }

    public long fine1mDiskLruBytes() {
        VclodPyramidDiskStore ps = this.activeScope.pyramidStore;
        return ps != null ? ps.fine1mDiskLruBytes() : 0L;
    }

    public long fine1mDiskLruEvictions() {
        VclodPyramidDiskStore ps = this.activeScope.pyramidStore;
        return ps != null ? ps.fine1mDiskLruEvictions() : 0L;
    }

    public void setPyramidStore(VclodPyramidDiskStore store) { this.activeScope.pyramidStore = store; }
    public VclodPyramidDiskStore pyramidStore() { return this.activeScope.pyramidStore; }

    @Override
    public void close() {
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        long startNs = System.nanoTime();
        long workerStopBudgetNs = 20_000_000L;
        long flushDeadlineNs = startNs + 60_000_000L;
        ioWorker.closeWithin(workerStopBudgetNs);
        int droppedTail = 0;
        for (VclodRegionScopeState scope : scopesById.values()) {
            List<PyramidPageRecord> prioritized = new ArrayList<>(scope.dirtyPages.values());
            prioritized.sort((a, b) -> {
                int syncCmp = Boolean.compare(b.hasSyncEdit, a.hasSyncEdit);
                return syncCmp != 0 ? syncCmp : Long.compare(a.earliestDirtyNanos(), b.earliestDirtyNanos());
            });
            for (PyramidPageRecord page : prioritized) {
                if (!page.hasSyncEdit && VclodPyramidPageFlusher.isWarmRewriteDeferred(scope, page)) {
                    continue;
                }
                if (System.nanoTime() >= flushDeadlineNs) {
                    droppedTail += page.dirtyQuadrantCount();
                    continue;
                }
                pageFlusher.flushPageSync(scope, page, true, true);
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
        VclodEventQueue.writeCloseMetricsSidecar(
                baseCacheDir, pid, elapsedMs,
                totalBytesWritten.get(), totalBytesGenerated.get(), totalDiskWrites.get(), droppedTail);
        LOGGER.info("VoxelC pure-v5 .vclod cache closed in {} ms (pid={}, written={} B, generated={} B, writes={}, droppedTail={}).",
                String.format(Locale.ROOT, "%.2f", elapsedMs),
                pid, totalBytesWritten.get(), totalBytesGenerated.get(), totalDiskWrites.get(), droppedTail);
    }

    private VclodRegionScopeState getOrCreateScope(String sanitizedScopeId) {
        return scopesById.computeIfAbsent(sanitizedScopeId, id -> {
            Path dir = id.isEmpty() ? baseCacheDir : baseCacheDir.resolve(id);
            VclodRegionScopeState created = new VclodRegionScopeState(
                    id, dir, resourcePackHash, materialKeyLookup, materialIdResolver);
            created.materialUvLookup = this.materialUvLookup;
            created.materialUvEpoch = this.materialUvEpoch.get();
            return created;
        });
    }

    private void trimCleanPagesIfNeeded(VclodRegionScopeState scope, PyramidPageRecord keep) {
        int totalRamQuads = 0;
        for (PyramidPageRecord page : scope.pages.values()) {
            totalRamQuads += page.populatedRamQuadrantCount();
        }
        int excess = totalRamQuads - maxCleanRamRegions;
        if (excess <= 0) {
            return;
        }
        int camPx = pageFlusher.camChunkX() >> 4;
        int camPz = pageFlusher.camChunkZ() >> 4;
        List<PyramidPageRecord> candidates = new ArrayList<>();
        for (PyramidPageRecord candidate : scope.pages.values()) {
            if (candidate != keep
                    && candidate.ramQuadrantMask != 0
                    && candidate.dirtyQuadrantMask == 0
                    && !candidate.lod1LoadQueued.get()
                    && !candidate.fullLoadQueued.get()
                    && !candidate.flushInFlight.get()) {
                candidates.add(candidate);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        candidates.sort((a, b) -> {
            int da = Math.max(Math.abs(a.pageX - camPx), Math.abs(a.pageZ - camPz));
            int db = Math.max(Math.abs(b.pageX - camPx), Math.abs(b.pageZ - camPz));
            boolean aFar = da > 4;
            boolean bFar = db > 4;
            if (aFar != bFar) {
                return Boolean.compare(bFar, aFar);
            }
            int lruCmp = Long.compare(a.lastAccessSeq(), b.lastAccessSeq());
            return lruCmp != 0 ? lruCmp : Integer.compare(db, da);
        });
        for (int i = 0; i < candidates.size() && totalRamQuads > maxCleanRamRegions; i++) {
            PyramidPageRecord victim = candidates.get(i);
            int qCount = victim.populatedRamQuadrantCount();
            if (qCount > 0 && victim.tryEvictCleanRam()) {
                totalRamQuads -= qCount;
            }
        }
    }

    private static int collectFromQuadrantRam(
            QuadrantData qd, int chunkX, int chunkZ, byte preferredLod, int maxAllowedLod,
            boolean enforceColumnUniformLod, List<VclodCodec.RegionEntry> outTopDown) {
        ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> colEntries =
                qd.byColumn.get(PackedNodeKey.columnKey(0, chunkX, chunkZ));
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
                int sy = PackedNodeKey.ny(e.sectionKey());
                VclodCodec.RegionEntry prev = bestBySy.get(sy);
                if (prev == null || lodDistanceScore(lod, pref)
                        < lodDistanceScore(prev.lodLevel() & 0xFF, pref)) {
                    bestBySy.put(sy, e);
                }
            }
            outTopDown.addAll(bestBySy.values());
        }
        outTopDown.sort((a, b) -> Integer.compare(
                PackedNodeKey.ny(b.sectionKey()),
                PackedNodeKey.ny(a.sectionKey())));
        return outTopDown.size();
    }

    private static int lodDistanceScore(int lod, int preferredLod) {
        int diff = Math.abs(lod - preferredLod) * 2;
        return lod >= preferredLod ? diff : (diff + 1);
    }
}
