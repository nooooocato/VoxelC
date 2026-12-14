package dev.voxelc.adapter.world;

import dev.voxelc.adapter.world.VclodRegionScopeState.RegionRamState;
import dev.voxelc.adapter.world.VclodRegionScopeState.SectionLodKey;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.lod.MacroVoxelDownsampler;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
 * {@code Arena.ofShared()} mmap) backed by wait-free {@code 8×8}-chunk RAM region tables at the
 * {@code voxelc-adapter} I/O edge (Track {@code U3} {@code FR-3} &amp; {@code FR-4}).
 *
 * <p>Coordinates world-scope lifecycle and the wait-free {@code 8×8} RAM hot table while delegating
 * off-heap page decoding to {@link VclodPyramidPageDecoder}, {@code 16×16} page coalescing/RMW
 * flushing and rollup backfill to {@link VclodPyramidPageFlusher}, and lock-free quadtree
 * notifications to {@link VclodEventQueue}.
 */
public final class VclodRegionDiskCache implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");

    /** Region width in chunks ({@code 8×8} chunks = 64 columns per {@code .vclod} region). */
    public static final int REGION_SIZE_CHUNKS = 8;
    public static final int REGION_SHIFT = 3;

    /** Default fallback age before flushing a stationary dirty region ({@code 60 s}). */
    public static final long DEFAULT_FLUSH_AGE_NANOS = 60_000_000_000L;

    /** Default dirty byte threshold ({@code 256 KiB}) when camera bounds are unset. */
    public static final int DEFAULT_FLUSH_THRESHOLD_BYTES = 256 * 1024;

    /** Hard cap on dirty {@code 8×8} regions retained in RAM before backpressure flushing. */
    public static final int MAX_DIRTY_RAM_REGIONS = 128;

    /** Bounded exit flush budget ({@code 240 ms}, leaving safety margin inside the {@code 250 ms} FR-3 gate). */
    public static final long MAX_CLOSE_FLUSH_NANOS = 240_000_000L;

    /** Bounded clean {@code 8×8} LOD 1 region RAM cache (~100–150 MiB max during infinite flight). */
    static final int MAX_CLEAN_RAM_REGIONS = 96;
    private static final long ASYNC_PARTIAL_PAGE_QUIET_SETTLE_NANOS = 1_500_000_000L;
    private static final long INBOX_POLL_INTERVAL_NANOS = 1_000_000_000L;

    private final Path baseCacheDir;
    private final ConcurrentHashMap<String, VclodRegionScopeState> scopesById = new ConcurrentHashMap<>();
    private final Object scopeAdminLock = new Object();
    private final VclodAsyncIoWorker ioWorker = new VclodAsyncIoWorker();
    private final AtomicBoolean closing = new AtomicBoolean(false);
    private final AtomicBoolean dueSweepQueued = new AtomicBoolean(false);
    private final AtomicLong pyramidDataGeneration = new AtomicLong();
    private final AtomicLong materialUvEpoch = new AtomicLong(1L);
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
        this(cacheDir, DEFAULT_FLUSH_AGE_NANOS, DEFAULT_FLUSH_THRESHOLD_BYTES, 0L);
    }

    public VclodRegionDiskCache(
            Path cacheDir,
            long flushAgeNanos,
            int flushThresholdBytes,
            long ignoredLegacyRateCap
    ) {
        this.baseCacheDir = Objects.requireNonNull(cacheDir, "cacheDir");
        this.pageDecoder = new VclodPyramidPageDecoder(
                closing, pyramidDataGeneration, eventQueue, this::ensurePyramidStore);
        this.pageFlusher = new VclodPyramidPageFlusher(
                Math.max(0L, flushAgeNanos),
                Math.max(1, flushThresholdBytes),
                ioWorker, closing, pendingAsyncLoads, pyramidDataGeneration,
                totalDiskWrites, totalBytesWritten, skippedUnchangedWrites,
                eventQueue, pageDecoder, this::ensurePyramidStore, this::trimCleanRegionsIfNeeded);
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
                    if (!candidate.dirtyRegionKeys.isEmpty()) {
                        ioWorker.submitFlush(() -> pageFlusher.flushScopeAll(candidate, false));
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
        pageFlusher.flushScopeAll(scope, false);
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
        this.materialUvEpoch.incrementAndGet();
    }

    /** Advances the UV epoch so pre-packed super-node payloads re-pack cleanly after Tier-A sprite promotion. */
    public void invalidateMaterialUvEpoch() {
        this.materialUvEpoch.incrementAndGet();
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
            eventQueue.recordLod1TileArchived(packRegionKey(sx >> 2, sz >> 2));
        }
        enforceDirtyRegionCap(scope, rKey);
    }

    private void enforceDirtyRegionCap(VclodRegionScopeState scope, long keepRegionKey) {
        while (scope.dirtyRegionKeys.size() > MAX_DIRTY_RAM_REGIONS) {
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
                if (oldestReg == null || reg.firstDirtyNanos < oldestNanos) {
                    oldestNanos = reg.firstDirtyNanos;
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
            long bpPageKey = packRegionKey(oldestPx, oldestPz);
            // Fence parent coarsening BEFORE removing from dirtyRegionKeys so the Render Thread never
            // observes a clean/unrolled gap while backpressure flushes sit in the writer queue!
            scope.pendingParentRollupPages.add(bpPageKey);
            for (RegionRamState sib : pageSiblings) {
                scope.backpressureQueuedRegionKeys.add(sib.regionKey);
                scope.dirtyRegionKeys.remove(sib.regionKey);
            }
            if (closing.get()) {
                for (RegionRamState sib : pageSiblings) {
                    scope.backpressureQueuedRegionKeys.remove(sib.regionKey);
                    synchronized (sib.stateLock) {
                        sib.dirty = false;
                        sib.estimatedDirtyBytes = 0;
                    }
                    scope.regions.remove(sib.regionKey, sib);
                }
                evictedDirtyRegions.addAndGet(pageSiblings.size());
                continue;
            }
            if (scope.backpressurePagesInFlight.add(bpPageKey)) {
                if (submitBackpressurePageFlush(scope, oldestPx, oldestPz, bpPageKey, pageSiblings)) {
                    backpressureFlushedRegions.addAndGet(pageSiblings.size());
                } else {
                    scope.backpressurePagesInFlight.remove(bpPageKey);
                    for (RegionRamState sib : pageSiblings) {
                        scope.backpressureQueuedRegionKeys.remove(sib.regionKey);
                        synchronized (sib.stateLock) {
                            sib.dirty = false;
                            sib.estimatedDirtyBytes = 0;
                        }
                        scope.regions.remove(sib.regionKey, sib);
                    }
                    evictedDirtyRegions.addAndGet(pageSiblings.size());
                }
            } else {
                // Page already has a backpressure flush in flight: mark for guaranteed follow-up
                // re-flush when the current flush finishes so newly dirty sibling quadrants are NEVER lost!
                scope.backpressureReflushPages.add(bpPageKey);
                backpressureFlushedRegions.addAndGet(pageSiblings.size());
            }
        }
    }

    private boolean submitBackpressurePageFlush(
            VclodRegionScopeState scope,
            int pageX,
            int pageZ,
            long bpPageKey,
            List<RegionRamState> pageSiblings) {
        Runnable onComplete = () -> {
            for (RegionRamState sib : pageSiblings) {
                synchronized (sib.stateLock) {
                    if (!sib.dirty) {
                        scope.backpressureQueuedRegionKeys.remove(sib.regionKey);
                    }
                }
            }
            boolean needsReflush = scope.backpressureReflushPages.remove(bpPageKey) && !closing.get();
            List<RegionRamState> followUp = needsReflush
                    ? collectAllDirtySiblingsInPage(scope, pageX, pageZ)
                    : List.of();
            if (!followUp.isEmpty()) {
                scope.pendingParentRollupPages.add(bpPageKey);
                for (RegionRamState sib : followUp) {
                    scope.backpressureQueuedRegionKeys.add(sib.regionKey);
                    scope.dirtyRegionKeys.remove(sib.regionKey);
                }
                if (!submitBackpressurePageFlush(scope, pageX, pageZ, bpPageKey, followUp)) {
                    scope.backpressurePagesInFlight.remove(bpPageKey);
                }
            } else {
                scope.backpressurePagesInFlight.remove(bpPageKey);
                clearCleanQueuedSiblingsInPage(scope, pageX, pageZ);
            }
        };
        if (pageFlusher.schedulePageGroupParallelEncodeAndWrite(scope, pageX, pageZ, pageSiblings, onComplete)) {
            return true;
        }
        // Fallback when page is already being encoded by a due-flush sweep: serialize on writer thread.
        return ioWorker.submitFlush(() -> {
            try {
                pageFlusher.flushPageGroupToPyramid(scope, pageX, pageZ, pageSiblings, false, false);
            } finally {
                onComplete.run();
            }
        });
    }

    private static List<RegionRamState> collectAllDirtySiblingsInPage(
            VclodRegionScopeState scope, int pageX, int pageZ) {
        List<RegionRamState> out = new ArrayList<>(4);
        int baseRx = pageX << 1;
        int baseRz = pageZ << 1;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                long rKey = packRegionKey(baseRx + dx, baseRz + dz);
                RegionRamState reg = scope.regions.get(rKey);
                if (reg != null && reg.dirty) {
                    out.add(reg);
                }
            }
        }
        return out;
    }

    private static void clearCleanQueuedSiblingsInPage(VclodRegionScopeState scope, int pageX, int pageZ) {
        int baseRx = pageX << 1;
        int baseRz = pageZ << 1;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                long rKey = packRegionKey(baseRx + dx, baseRz + dz);
                RegionRamState reg = scope.regions.get(rKey);
                if (reg == null || !reg.dirty) {
                    scope.backpressureQueuedRegionKeys.remove(rKey);
                }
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

    public boolean hasAnyKnownRegions() { return !activeScope.knownRegionKeys.isEmpty(); }
    public boolean hasAnyKnownPyramidPages() { return !activeScope.knownPyramidPageCoords.isEmpty(); }

    /** Wait-free check whether the active scope has any persisted pyramid page or pure-RAM {@code LOD 1} region. */
    public boolean hasAnyKnownHorizonData() {
        VclodRegionScopeState scope = this.activeScope;
        return !scope.knownPyramidPageCoords.isEmpty() || !scope.knownRegionKeys.isEmpty();
    }

    public boolean hasPersistedPyramidPage(int pageX, int pageZ) {
        return activeScope.knownPyramidPageCoords.contains(packRegionKey(pageX, pageZ));
    }

    public boolean hasPersistedRegion(int regionX, int regionZ) {
        return activeScope.knownPersistedRegionKeys.contains(packRegionKey(regionX, regionZ));
    }

    public boolean hasRegionData(int regionX, int regionZ) {
        return activeScope.knownRegionKeys.contains(packRegionKey(regionX, regionZ));
    }

    /** Wait-free O(1) check whether {@code 8×8} region {@code (regionX, regionZ)} has unflushed dirty data in RAM or backpressure queue. */
    public boolean isRegionDirty(int regionX, int regionZ) {
        long rKey = packRegionKey(regionX, regionZ);
        VclodRegionScopeState scope = this.activeScope;
        return scope.dirtyRegionKeys.contains(rKey) || scope.backpressureQueuedRegionKeys.contains(rKey);
    }

    /** Wait-free O(1) check whether any {@code 8×8} quadrant inside {@code 256 m} page {@code (pageX, pageZ)} is dirty in RAM or queued. */
    public boolean hasDirtyRegionInPage(int pageX, int pageZ) {
        VclodRegionScopeState scope = this.activeScope;
        if (scope.dirtyRegionKeys.isEmpty() && scope.backpressureQueuedRegionKeys.isEmpty()) {
            return false;
        }
        int baseRx = pageX << 1;
        int baseRz = pageZ << 1;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                long rKey = packRegionKey(baseRx + dx, baseRz + dz);
                if (scope.dirtyRegionKeys.contains(rKey) || scope.backpressureQueuedRegionKeys.contains(rKey)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Wait-free O(1) check whether {@code 8×8} quadrant {@code (regionX, regionZ)} is persisted AND rolled up on disk. */
    public boolean isQuadrantRolledUpOnDisk(int regionX, int regionZ) {
        return hasPersistedRegion(regionX, regionZ)
                && !isRegionDirty(regionX, regionZ)
                && !isPageRollupPending(regionX >> 1, regionZ >> 1);
    }

    /** Wait-free O(1) check whether {@code 256 m} page {@code (pageX, pageZ)} has an incomplete {@code LOD 2..4} parent rollup. */
    public boolean isPageRollupPending(int pageX, int pageZ) {
        return activeScope.pendingParentRollupPages.contains(packRegionKey(pageX, pageZ));
    }

    /** Package-private test hook for simulating an in-flight/incomplete {@code LOD 2..4} rollup fence. */
    void setPageRollupPendingForTest(int pageX, int pageZ, boolean pending) {
        long coord = packRegionKey(pageX, pageZ);
        if (pending) {
            activeScope.pendingParentRollupPages.add(coord);
        } else {
            activeScope.pendingParentRollupPages.remove(coord);
        }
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
        requestAsyncRegionLoadInternal(regionX, regionZ, false, VclodAsyncIoWorker.BAND_HORIZON_LOD1);
    }

    /** Queues a fast {@code LOD 1}-only asynchronous disk load onto {@code LoadDeque} (skips slicing {@code LOD 2..4}). */
    public void requestAsyncLod1RegionLoad(int regionX, int regionZ) {
        requestAsyncRegionLoadInternal(regionX, regionZ, true, VclodAsyncIoWorker.BAND_HORIZON_LOD1);
    }

    /** Queues an urgent {@link VclodAsyncIoWorker#BAND_URGENT} {@code LOD 1} load for {@code LOD 0} overlap handover. */
    public void requestAsyncLod1RegionLoadUrgent(int regionX, int regionZ) {
        requestAsyncRegionLoadInternal(regionX, regionZ, true, VclodAsyncIoWorker.BAND_URGENT);
    }

    /** Queues a speculative out-of-horizon corridor prefetch {@code LOD 1} load ({@link VclodAsyncIoWorker#BAND_SPECULATIVE_PREFETCH}). */
    public void requestAsyncLod1RegionPrefetch(int regionX, int regionZ) {
        if (ioWorker.queuedReadCount() >= VclodAsyncIoWorker.MAX_QUEUED_READS / 2) {
            return;
        }
        requestAsyncRegionLoadInternal(regionX, regionZ, true, VclodAsyncIoWorker.BAND_SPECULATIVE_PREFETCH);
    }

    private void requestAsyncRegionLoadInternal(int regionX, int regionZ, boolean lod1Only, int priorityTier) {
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
        int targetChunkX = (regionX << REGION_SHIFT) + (REGION_SIZE_CHUNKS >>> 1);
        int targetChunkZ = (regionZ << REGION_SHIFT) + (REGION_SIZE_CHUNKS >>> 1);
        if (!ioWorker.submitPrioritizedLoad(
                priorityTier,
                targetChunkX,
                targetChunkZ,
                () -> closing.get() || this.activeScope != scope || reg.loadedFromDisk,
                () -> {
                    try {
                        if (!closing.get()) {
                            loadRegionIntoRam(scope, reg, lod1Only);
                        }
                    } finally {
                        pendingAsyncLoads.decrementAndGet();
                    }
                },
                () -> {
                    reg.loadQueued.set(false);
                    pendingAsyncLoads.decrementAndGet();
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
            merged.add(packRegionKey(unpackRegionX(rKey) >> 1, unpackRegionZ(rKey) >> 1));
        }
        long[] out = new long[merged.size()];
        int i = 0;
        for (Long coord : merged) {
            out[i++] = coord;
        }
        return out;
    }

    public boolean hasPyramidPage(int lodLevel, int pageX, int pageZ) {
        return activeScope.knownPageKeys.contains(VclodV5Codec.packPageKey(lodLevel, pageX, pageZ));
    }

    public boolean isSuperNodePageLoaded(int lodLevel, int pageX, int pageZ) {
        if (lodLevel < 2 || lodLevel > 4) {
            return true;
        }
        long pk = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        VclodRegionScopeState scope = this.activeScope;
        return !scope.knownPageKeys.contains(pk) || scope.superNodePages.containsKey(pk);
    }

    public List<VclodV5Codec.PageNodeEntry> getSuperNodePageEntries(int lodLevel, int pageX, int pageZ) {
        VclodSuperNodePageCache.CachedSuperNodePage cached = getCachedSuperNodePage(lodLevel, pageX, pageZ);
        return cached != null ? cached.entries() : null;
    }

    VclodSuperNodePageCache.CachedSuperNodePage getCachedSuperNodePage(int lodLevel, int pageX, int pageZ) {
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
        return requestAsyncSuperNodePageLoadInternal(lodLevel, pageX, pageZ, VclodAsyncIoWorker.BAND_URGENT);
    }

    /** Queues a speculative out-of-horizon corridor prefetch super-node load ({@link VclodAsyncIoWorker#BAND_SPECULATIVE_PREFETCH}). */
    public boolean requestAsyncSuperNodePagePrefetch(int lodLevel, int pageX, int pageZ) {
        if (ioWorker.queuedReadCount() >= VclodAsyncIoWorker.MAX_QUEUED_READS / 2) {
            return false;
        }
        return requestAsyncSuperNodePageLoadInternal(
                lodLevel, pageX, pageZ, VclodAsyncIoWorker.BAND_SPECULATIVE_PREFETCH);
    }

    private boolean requestAsyncSuperNodePageLoadInternal(int lodLevel, int pageX, int pageZ, int priorityTier) {
        if (closing.get() || lodLevel < 2 || lodLevel > 4) {
            return false;
        }
        long pk = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        VclodRegionScopeState scope = this.activeScope;
        if (!scope.knownPageKeys.contains(pk) || scope.superNodePages.containsKey(pk)
                || !scope.superNodeLoadsInFlight.add(pk)) {
            return false;
        }
        pendingAsyncLoads.incrementAndGet();
        int targetChunkX = (pageX << 4) + 8;
        int targetChunkZ = (pageZ << 4) + 8;
        if (!ioWorker.submitPrioritizedLoad(
                priorityTier,
                targetChunkX,
                targetChunkZ,
                () -> closing.get() || this.activeScope != scope || scope.superNodePages.containsKey(pk),
                () -> {
                    try {
                        if (!closing.get()) {
                            long uvEpoch = this.materialUvEpoch.get();
                            pageDecoder.loadSuperNodePage(
                                    scope, lodLevel, pageX, pageZ,
                                    this.materialUvLookup, uvEpoch,
                                    pageFlusher.camChunkX(), pageFlusher.camChunkZ());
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

    /** Wait-free check whether column {@code (chunkX, chunkZ)} specifically has cached canonical {@code LOD 1} entries in RAM. */
    public boolean hasLoadedColumnLod1Data(int chunkX, int chunkZ) {
        RegionRamState reg = activeScope.regions.get(packRegionKey(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT));
        if (reg == null) {
            return false;
        }
        ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> col =
                reg.byColumn.get(VclodCodec.packV4ColumnKey(chunkX, chunkZ));
        if (col == null || col.isEmpty()) {
            return false;
        }
        for (VclodCodec.RegionEntry e : col.values()) {
            if ((e.lodLevel() & 0xFF) == 1) {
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
        RegionRamState reg = activeScope.regions.get(packRegionKey(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT));
        return reg != null ? collectFromRegionRam(reg, chunkX, chunkZ, preferredLod, maxAllowedLod, true, outTopDown) : 0;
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

    /** Collects the best available {@code LOD 1..4} entry per section Y top-down (loads on demand for tests). */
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
            loadRegionIntoRam(scope, reg, false);
        }
        return collectFromRegionRam(reg, chunkX, chunkZ, preferredLod, 4, false, outTopDown);
    }

    /** Schedules a non-blocking parallel-encode quiescent-region flush &amp; inbox-adoption sweep. */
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
        if (!scope.dirtyRegionKeys.isEmpty()) {
            ioWorker.submitFlush(() -> pageFlusher.flushScopeAll(scope, false));
        }
    }

    public int flushDueRegions(long nowNanos) {
        return pageFlusher.flushDueRegionsInternal(this.activeScope, nowNanos, Integer.MAX_VALUE, false, 0L);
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
        VclodRegionScopeState scope = this.activeScope;
        RegionRamState temp = new RegionRamState(regionX, regionZ, packRegionKey(regionX, regionZ));
        pageDecoder.loadPyramidPagesIntoRegionRam(scope, temp, false, false);
        if (temp.byKey.isEmpty()) {
            return List.of();
        }
        List<VclodCodec.RegionEntry> out = new ArrayList<>(temp.byKey.values());
        out.sort(VclodPyramidPageFlusher.DETERMINISTIC_ENTRY_ORDER);
        return out;
    }

    public Path pyramidDir() { return activeScope.pyramidDir(); }
    public int pendingDirtyRegionCount() { return activeScope.dirtyRegionKeys.size(); }
    public int retainedScopeCount() { return scopesById.size(); }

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

    public void setPyramidStore(VclodPyramidDiskStore store) { this.activeScope.pyramidStore = store; }
    public VclodPyramidDiskStore pyramidStore() { return this.activeScope.pyramidStore; }

    @Override
    public void close() {
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        long startNs = System.nanoTime();
        long deadlineNs = startNs + MAX_CLOSE_FLUSH_NANOS;
        long flushDeadlineNs = deadlineNs - 50_000_000L;
        long workerStopBudgetNs = Math.min(80_000_000L, Math.max(1_000_000L, flushDeadlineNs - System.nanoTime()));
        ioWorker.closeWithin(workerStopBudgetNs);
        int droppedTail = 0;
        for (VclodRegionScopeState scope : scopesById.values()) {
            Map<Long, List<RegionRamState>> byPage = VclodPyramidPageFlusher.groupDirtyRegionsByPage(scope);
            for (Map.Entry<Long, List<RegionRamState>> e : byPage.entrySet()) {
                List<RegionRamState> siblings = e.getValue();
                if (System.nanoTime() >= flushDeadlineNs) {
                    droppedTail += siblings.size();
                    continue;
                }
                pageFlusher.flushPageGroupToPyramid(
                        scope, unpackRegionX(e.getKey()), unpackRegionZ(e.getKey()), siblings, true, true);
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
            return new VclodRegionScopeState(id, dir, resourcePackHash, materialKeyLookup, materialIdResolver);
        });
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
                pageDecoder.loadPyramidPagesIntoRegionRam(scope, reg, true, lod1Only);
                synchronized (reg.stateLock) {
                    if (!reg.dirty && reg.byKey.isEmpty()) {
                        scope.knownRegionKeys.remove(reg.regionKey);
                        scope.knownPersistedRegionKeys.remove(reg.regionKey);
                    }
                }
            } finally {
                reg.loadedFromDisk = true;
                reg.loadQueued.set(false);
                eventQueue.recordRegionLoaded(reg.regionKey);
            }
            trimCleanRegionsIfNeeded(scope, reg);
        }
    }

    private void trimCleanRegionsIfNeeded(VclodRegionScopeState scope, RegionRamState keep) {
        int excess = scope.regions.size() - MAX_CLEAN_RAM_REGIONS;
        if (excess <= 0) {
            return;
        }
        int camRx = pageFlusher.camChunkX() >> REGION_SHIFT;
        int camRz = pageFlusher.camChunkZ() >> REGION_SHIFT;
        List<RegionRamState> candidates = new ArrayList<>();
        for (RegionRamState candidate : scope.regions.values()) {
            if (candidate != keep && !candidate.dirty && candidate.loadedFromDisk && !candidate.loadQueued.get()) {
                candidates.add(candidate);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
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
