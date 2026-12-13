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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Exception;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Persistent {@code .vclod} v3 region disk cache ({@code 8×8} chunks per region) at the
 * {@code voxelc-adapter} I/O edge ({@code FR-3}).
 *
 * <p>Worker lookups ({@link #findSection}) are strictly RAM-only (zero disk I/O or lock stalls);
 * cold regions load asynchronously on the high-priority {@code LoadDeque} preempting quiescent
 * flushes; dirty regions outside {@code RD + 2} flush once via MC-bundled {@code lz4-java}
 * ({@code LZ4Factory.fastestInstance()}) with encode -> intrinsic {@code CRC32} -> unchanged-skip
 * -> compress using a single reusable grow-only buffer.
 */
public final class VclodRegionDiskCache implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");
    private static final LZ4Factory LZ4 = LZ4Factory.fastestInstance();

    /** Region width in chunks ({@code 8×8} chunks = 64 columns per {@code .vclod} file). */
    public static final int REGION_SIZE_CHUNKS = 8;
    public static final int REGION_SHIFT = 3;

    /** Default fallback age before flushing a stationary dirty region ({@code 60 s}). */
    public static final long DEFAULT_FLUSH_AGE_NANOS = 60_000_000_000L;

    /** Default dirty byte threshold ({@code 256 KiB}) when camera bounds are unset. */
    public static final int DEFAULT_FLUSH_THRESHOLD_BYTES = 256 * 1024;

    /** Hard cap on dirty {@code 8×8} regions retained in RAM before evicting the oldest regenerable region. */
    public static final int MAX_DIRTY_RAM_REGIONS = 128;

    /** Bounded exit flush budget ({@code 200 ms}, leaving margin inside the {@code 250 ms} FR-3 gate). */
    public static final long MAX_CLOSE_FLUSH_NANOS = 200_000_000L;

    private static final int MAX_CLEAN_RAM_REGIONS = 256;
    private static final int MAX_ASYNC_DUE_FLUSH_PER_SWEEP = 8;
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

    // Single reusable grow-only encode/compress buffers guarded by bufferLock (single I/O thread + sync close).
    private final Object bufferLock = new Object();
    private final VclodCodec.ReusableByteBuffer reusableRawBuf = new VclodCodec.ReusableByteBuffer(65_536);
    private byte[] reusableOutBuf = new byte[65_536];

    private final AtomicLong totalDiskWrites = new AtomicLong();
    private final AtomicLong totalBytesWritten = new AtomicLong();
    private final AtomicLong totalBytesGenerated = new AtomicLong();
    private final AtomicLong skippedUnchangedWrites = new AtomicLong();
    private final AtomicLong evictedDirtyRegions = new AtomicLong();
    private final AtomicLong backpressureFlushedRegions = new AtomicLong();
    private volatile VclodPyramidDiskStore pyramidStore;
    private final java.util.concurrent.ConcurrentLinkedQueue<VclodPyramidDiskStore> retiredPyramidStores =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<Long, PendingPyramidPage> pendingPyramidPages = new ConcurrentHashMap<>();
    private final java.util.Set<Long> dirtyPyramidPageKeys = ConcurrentHashMap.newKeySet();
    private static final long PYRAMID_PAGE_QUIESCENT_NANOS = 8_000_000_000L;
    private static final long INBOX_POLL_INTERVAL_NANOS = 1_000_000_000L;
    private volatile long lastInboxPollNanos;
    private final AtomicLong pyramidDataGeneration = new AtomicLong();
    private final Object pyramidScratchLock = new Object();
    private final VclodPyramidDiskStore.MutablePageLoadOutcome reusablePyramidOutcome =
            new VclodPyramidDiskStore.MutablePageLoadOutcome();
    private final java.util.concurrent.atomic.AtomicInteger pendingAsyncLoads =
            new java.util.concurrent.atomic.AtomicInteger();

    private static final class PendingPyramidPage {
        final int pageX;
        final int pageZ;
        final VclodRegionScopeState scope;
        final ConcurrentHashMap<Long, VclodV5Codec.PageNodeEntry> nodes = new ConcurrentHashMap<>();
        final java.util.concurrent.atomic.AtomicInteger dirtyDeltaSinceFlush =
                new java.util.concurrent.atomic.AtomicInteger();
        volatile long lastMutatedNanos;
        volatile boolean dirty;

        PendingPyramidPage(int pageX, int pageZ, VclodRegionScopeState scope, long nowNanos) {
            this.pageX = pageX;
            this.pageZ = pageZ;
            this.scope = scope;
            this.lastMutatedNanos = nowNanos;
            this.dirty = true;
        }
    }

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
            VclodPyramidDiskStore prevPyramid = this.pyramidStore;
            if (prevPyramid != null) {
                prevPyramid.retireActiveSegmentsBehindQuiescenceFence();
                retiredPyramidStores.add(prevPyramid);
                this.pyramidStore = null;
            }
            pendingPyramidPages.clear();
            dirtyPyramidPageKeys.clear();
            lastInboxPollNanos = 0L;
            VclodRegionScopeState next = getOrCreateScope(sanitized);
            this.activeScope = next;
            discoverExistingPyramidStore(next);
            scheduleColdInboxAdoptionBurst(next);
            String nextFamily = worldFamilyKey(sanitized);
            for (VclodRegionScopeState candidate : List.copyOf(scopesById.values())) {
                if (candidate == next) {
                    continue;
                }
                boolean sameWorld = !nextFamily.isEmpty() && nextFamily.equals(worldFamilyKey(candidate.scopeId));
                if (sameWorld) {
                    if (!candidate.dirtyRegionKeys.isEmpty()) {
                        ioWorker.submitFlush(() -> flushScopeAll(candidate));
                    }
                } else if (candidate.dirtyRegionKeys.isEmpty()) {
                    candidate.regions.clear();
                    scopesById.remove(candidate.scopeId, candidate);
                } else {
                    ioWorker.submitFlush(() -> flushAndEvictInactiveScope(candidate));
                }
            }
        }
    }

    private void flushAndEvictInactiveScope(VclodRegionScopeState scope) {
        flushScopeAll(scope);
        synchronized (scopeAdminLock) {
            VclodRegionScopeState current = this.activeScope;
            if (scope == current) {
                return;
            }
            String activeFamily = current != null ? worldFamilyKey(current.scopeId) : "";
            boolean sameWorld = !activeFamily.isEmpty() && activeFamily.equals(worldFamilyKey(scope.scopeId));
            if (!sameWorld && scope.dirtyRegionKeys.isEmpty()) {
                scope.regions.clear();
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
        VclodPyramidDiskStore store = ensurePyramidStore(scope);
        if (store == null) {
            return VclodInboxAdopter.AdoptResult.EMPTY;
        }
        VclodInboxAdopter.AdoptResult res = VclodInboxAdopter.adoptPendingBatches(inboxDir, store, maxFiles);
        if (res.adoptedPages() > 0) {
            registerPyramidStoreRegions(scope, store, true);
        }
        return res;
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
        if (closing.get() || !Files.isDirectory(scope.cacheDir.resolve("pyramid_v5"))) {
            return;
        }
        VclodPyramidDiskStore store = ensurePyramidStore(scope);
        if (store != null) {
            registerPyramidStoreRegions(scope, store, false);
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
            int px = VclodV5Codec.unpackPageX(pk);
            int pz = VclodV5Codec.unpackPageZ(pk);
            int baseRx = px << 1;
            int baseRz = pz << 1;
            for (int dz = 0; dz < 2; dz++) {
                for (int dx = 0; dx < 2; dx++) {
                    long rKey = packRegionKey(baseRx + dx, baseRz + dz);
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
        if (section.lodLevel() == 1 && (section.quadCount() > 0 || cardsCopy.length > 0) && !closing.get()) {
            schedulePyramidLod1SeedAsync(sectionKey, section, cardsCopy, visibilityMask, uniformLight);
        }
    }

    private void schedulePyramidLod1SeedAsync(
            long sectionKey,
            MacroVoxelDownsampler.DownsampledSection section,
            int[] macroCards16,
            short visibilityMask,
            byte uniformLight) {
        int sx = VclodCodec.unpackV4X(sectionKey);
        int sy = VclodCodec.unpackV4Y(sectionKey);
        int sz = VclodCodec.unpackV4Z(sectionKey);
        int pageX = VclodV5Codec.pageCoordFromChunk(sx);
        int pageZ = VclodV5Codec.pageCoordFromChunk(sz);
        long pageKey = VclodV5Codec.packPageKey(1, pageX, pageZ);
        VclodRegionScopeState scope = this.activeScope;
        int[] voxelCopy = java.util.Arrays.copyOf(section.packedVoxelQuads(), section.packedVoxelQuads().length);
        int[] palCopy = java.util.Arrays.copyOf(section.biomePalette(), section.biomePaletteCount());
        long nodeKey = PackedNodeKey.fromSection(0, sx, sy, sz);
        short minY = (short) (sy << 4);
        short maxY = (short) ((sy << 4) + 15);
        VclodV5Codec.PageNodeEntry entry = new VclodV5Codec.PageNodeEntry(
                nodeKey, (byte) 1, (byte) 0, uniformLight, visibilityMask, minY, maxY,
                voxelCopy, macroCards16, palCopy);
        long nowNanos = System.nanoTime();
        PendingPyramidPage page = pendingPyramidPages.computeIfAbsent(
                pageKey, _ -> new PendingPyramidPage(pageX, pageZ, scope, nowNanos));
        page.nodes.put(nodeKey, entry);
        page.lastMutatedNanos = nowNanos;
        page.dirtyDeltaSinceFlush.incrementAndGet();
        page.dirty = true;
        dirtyPyramidPageKeys.add(pageKey);
    }

    private void flushDuePyramidPages(long nowNanos, int maxPages, boolean forceAll) {
        if (dirtyPyramidPageKeys.isEmpty() || closing.get()
                || (!forceAll && pendingAsyncLoads.get() > 0)) {
            return;
        }
        int flushed = 0;
        for (Long pageKey : dirtyPyramidPageKeys) {
            if (flushed >= maxPages || closing.get() || (!forceAll && pendingAsyncLoads.get() > 0)) {
                break;
            }
            PendingPyramidPage page = pendingPyramidPages.get(pageKey);
            if (page == null || !page.dirty || page.nodes.isEmpty()) {
                dirtyPyramidPageKeys.remove(pageKey);
                continue;
            }
            int delta = page.dirtyDeltaSinceFlush.get();
            boolean due = forceAll
                    || (delta > 0 && (nowNanos - page.lastMutatedNanos) >= PYRAMID_PAGE_QUIESCENT_NANOS);
            if (!due) {
                continue;
            }
            VclodPyramidDiskStore store = ensurePyramidStore(page.scope);
            if (store == null) {
                break;
            }
            List<VclodV5Codec.PageNodeEntry> snapshot = new ArrayList<>(page.nodes.values());
            if (page.dirtyDeltaSinceFlush.addAndGet(-delta) <= 0) {
                page.dirty = false;
                dirtyPyramidPageKeys.remove(pageKey);
            }
            try {
                // Read-modify-write merge with existing on-disk LOD 1 page so live partial unloads
                // never wipe out pre-baked or previously unloaded sibling chunks in the same 256 m page.
                List<VclodV5Codec.PageNodeEntry> mergedNodes = mergeWithExistingOnDiskLod1Page(
                        store, page.scope, page.pageX, page.pageZ, snapshot);
                store.seedLod1PageAndRollupParents(
                        page.pageX, page.pageZ, camChunkX, camChunkZ, mergedNodes, page.scope.keyLookup);
                flushed++;
            } catch (IOException _) {
                // Best-effort batched v5 pyramid persistence.
            }
        }
    }

    /** Advances Render-Thread quiescence epoch and reclaims retired FFM segments/stores asynchronously on the IO thread. */
    public void onRenderFrameEpoch(long frameIndex) {
        if (closing.get()) {
            return;
        }
        VclodPyramidDiskStore store = this.pyramidStore;
        if (store != null) {
            store.advanceRenderEpoch(frameIndex);
            if (frameIndex >= 3L) {
                store.acknowledgeRenderEpoch(frameIndex - 3L);
            }
            if (store.pendingRetiredSegmentCount() > 0) {
                ioWorker.submitFlush(store::reclaimQuiescedSegmentsOnIoThread);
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
        VclodPyramidDiskStore store = this.pyramidStore;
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

    private VclodPyramidDiskStore ensurePyramidStore(VclodRegionScopeState scope) {
        VclodPyramidDiskStore existing = this.pyramidStore;
        if (existing != null) {
            return existing;
        }
        synchronized (scopeAdminLock) {
            if (this.pyramidStore != null || closing.get()) {
                return this.pyramidStore;
            }
            try {
                Path pyramidDir = scope.cacheDir.resolve("pyramid_v5");
                this.pyramidStore = new VclodPyramidDiskStore(
                        pyramidDir, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, scope.resourcePackHash);
            } catch (IOException ex) {
                LOGGER.warn("VoxelC failed to open .vclod v5 pyramid store: {}", ex.getMessage());
            }
            return this.pyramidStore;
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
        boolean brandNewRegion = !scope.knownRegionKeys.contains(rKey);
        RegionRamState reg = scope.getOrCreateRegion(rx, rz, rKey);
        totalBytesGenerated.addAndGet(Math.max(0, entry.rawByteEstimate()));
        synchronized (reg.stateLock) {
            if (brandNewRegion) {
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
            scope.dirtyRegionKeys.add(rKey);
        }
        scope.knownRegionKeys.add(rKey);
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
            // FR-4: Replace silent drop at MAX_DIRTY_RAM_REGIONS with forced async backpressure flush!
            scope.dirtyRegionKeys.remove(oldestKey);
            RegionRamState flushTarget = oldestReg;
            boolean queued = !closing.get() && ioWorker.submitFlush(() -> flushOneRegion(scope, flushTarget));
            if (queued) {
                backpressureFlushedRegions.incrementAndGet();
            } else {
                synchronized (oldestReg.stateLock) {
                    oldestReg.dirty = false;
                    oldestReg.estimatedDirtyBytes = 0;
                }
                scope.regions.remove(oldestKey, oldestReg);
                evictedDirtyRegions.incrementAndGet();
            }
        }
    }

    public boolean hasAnyKnownRegions() {
        return !activeScope.knownRegionKeys.isEmpty();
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
                    loadRegionIntoRam(scope, reg);
                }
            } finally {
                pendingAsyncLoads.decrementAndGet();
            }
        })) {
            pendingAsyncLoads.decrementAndGet();
            reg.loadQueued.set(false);
        }
    }

    /** Returns {@code true} while one or more asynchronous cold-region disk loads are queued or executing. */
    public boolean hasPendingAsyncLoads() {
        return pendingAsyncLoads.get() > 0;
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

    /** Schedules a non-blocking background quiescent-region flush &amp; inbox-adoption sweep onto {@code QuiescentFlushDeque}. */
    public void scheduleDueFlushesAsync(long nowNanos) {
        VclodRegionScopeState scope = this.activeScope;
        boolean hasDirty = !scope.dirtyRegionKeys.isEmpty() || !dirtyPyramidPageKeys.isEmpty();
        boolean inboxPollDue = !closing.get()
                && (lastInboxPollNanos == 0L || (nowNanos - lastInboxPollNanos) >= INBOX_POLL_INTERVAL_NANOS);
        if ((!hasDirty && !inboxPollDue) || !dueSweepQueued.compareAndSet(false, true)) {
            return;
        }
        if (!ioWorker.submitFlush(() -> {
            try {
                if (hasDirty) {
                    flushDueRegionsInternal(scope, nowNanos, MAX_ASYNC_DUE_FLUSH_PER_SWEEP);
                    flushDuePyramidPages(nowNanos, 1, false);
                }
                if (inboxPollDue && !closing.get() && pendingAsyncLoads.get() == 0) {
                    lastInboxPollNanos = nowNanos;
                    adoptInboxForScopeOnIoThread(scope, 16);
                }
            } finally {
                dueSweepQueued.set(false);
            }
        })) {
            dueSweepQueued.set(false);
        }
    }

    /** Queues an asynchronous flush of all dirty regions in the active scope onto {@code QuiescentFlushDeque}. */
    public void flushAllAsync() {
        VclodRegionScopeState scope = this.activeScope;
        if (!scope.dirtyRegionKeys.isEmpty()) {
            ioWorker.submitFlush(() -> flushScopeAll(scope));
        }
    }

    /** Synchronous due/quiescent-region flush (used by unit tests and background sweeps). */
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

    /** Loads and verifies an LZ4-compressed {@code .vclod} v3 region directly from disk. */
    public List<VclodCodec.RegionEntry> loadRegion(int regionX, int regionZ) {
        VclodRegionScopeState scope = this.activeScope;
        Path path = scope.regionPath(regionX, regionZ);
        if (!Files.isRegularFile(path)) {
            return List.of();
        }
        try {
            byte[] bytes = Files.readAllBytes(path);
            DecodedArchive decoded = decodeArchiveBytes(bytes, scope.resourcePackHash, scope.idResolver);
            RegionRamState reg = scope.regions.get(packRegionKey(regionX, regionZ));
            if (reg != null && !reg.dirty) {
                reg.lastFlushedCrc = decoded.rawCrc();
            }
            return decoded.entries();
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

    /** Attaches or replaces the companion {@code .vclod} v5 FFM mmap pyramid store. */
    public void setPyramidStore(VclodPyramidDiskStore store) {
        this.pyramidStore = store;
    }

    /** Returns the attached {@code .vclod} v5 FFM mmap pyramid store, or {@code null}. */
    public VclodPyramidDiskStore pyramidStore() {
        return pyramidStore;
    }

    @Override
    public void close() {
        long startNs = System.nanoTime();
        long deadlineNs = startNs + MAX_CLOSE_FLUSH_NANOS;
        long flushDeadlineNs = deadlineNs - 35_000_000L;
        closing.set(true);
        // Stop the async I/O worker first so it cannot contend with the bounded tail flush
        // or continue writing files after close() returns.
        long workerStopBudgetNs = Math.min(50_000_000L, Math.max(1_000_000L, flushDeadlineNs - System.nanoTime()));
        ioWorker.closeWithin(workerStopBudgetNs);
        int droppedTail = 0;
        for (VclodRegionScopeState scope : scopesById.values()) {
            for (Long rKey : scope.dirtyRegionKeys) {
                if (System.nanoTime() >= flushDeadlineNs) {
                    droppedTail++;
                    continue;
                }
                RegionRamState reg = scope.regions.get(rKey);
                if (reg == null || !reg.dirty) {
                    scope.dirtyRegionKeys.remove(rKey);
                    continue;
                }
                flushOneRegion(scope, reg);
            }
        }
        VclodPyramidDiskStore ps = this.pyramidStore;
        if (ps != null) {
            ps.close();
            this.pyramidStore = null;
        }
        for (VclodPyramidDiskStore old = retiredPyramidStores.poll(); old != null; old = retiredPyramidStores.poll()) {
            old.close();
        }
        pendingPyramidPages.clear();
        dirtyPyramidPageKeys.clear();
        double elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0;
        long pid = ProcessHandle.current().pid();
        writeCloseMetricsSidecar(pid, elapsedMs, droppedTail);
        LOGGER.info("VoxelC .vclod cache closed in {} ms (pid={}, written={} B, generated={} B, writes={}, droppedTail={}).",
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

    private boolean isRegionQuiescentOutsideRdPlus2(int regionX, int regionZ) {
        int liveRd = this.liveRenderDistanceChunks;
        if (liveRd < 0) {
            return false;
        }
        int camCx = this.camChunkX;
        int camCz = this.camChunkZ;
        int minCx = regionX << REGION_SHIFT;
        int maxCx = minCx + REGION_SIZE_CHUNKS - 1;
        int minCz = regionZ << REGION_SHIFT;
        int maxCz = minCz + REGION_SIZE_CHUNKS - 1;
        int dx = camCx < minCx ? (minCx - camCx) : (camCx > maxCx ? (camCx - maxCx) : 0);
        int dz = camCz < minCz ? (minCz - camCz) : (camCz > maxCz ? (camCz - maxCz) : 0);
        return Math.max(dx, dz) > (liveRd + 2);
    }

    private int flushDueRegionsInternal(VclodRegionScopeState scope, long nowNanos, int maxRegions) {
        if (scope.dirtyRegionKeys.isEmpty()) {
            return 0;
        }
        int flushed = 0;
        for (Long rKey : scope.dirtyRegionKeys) {
            if (flushed >= maxRegions || closing.get() || Thread.currentThread().isInterrupted()) {
                break;
            }
            RegionRamState reg = scope.regions.get(rKey);
            if (reg == null || !reg.dirty) {
                scope.dirtyRegionKeys.remove(rKey);
                continue;
            }
            long minWarmDirty = WARM_QUIESCENT_MIN_DIRTY_BYTES;
            if (reg.hasPreExistingDiskData) {
                long prevDiskBytes = reg.lastFlushedDiskBytes;
                if (prevDiskBytes <= 0L) {
                    try {
                        Path p = scope.regionPath(reg.regionX, reg.regionZ);
                        if (Files.isRegularFile(p)) {
                            prevDiskBytes = Files.size(p);
                            reg.lastFlushedDiskBytes = prevDiskBytes;
                        }
                    } catch (IOException _) {
                        // Fall back to default warm threshold.
                    }
                }
                minWarmDirty = Math.max(WARM_QUIESCENT_MIN_DIRTY_BYTES, prevDiskBytes);
            }
            boolean quiescentOutsideRd = isRegionQuiescentOutsideRdPlus2(reg.regionX, reg.regionZ)
                    && (!reg.hasPreExistingDiskData || reg.estimatedDirtyBytes >= minWarmDirty);
            boolean ageDue;
            boolean sizeDue;
            synchronized (reg.stateLock) {
                ageDue = (nowNanos - reg.firstDirtyNanos) >= flushAgeNanos;
                sizeDue = liveRenderDistanceChunks < 0 && reg.estimatedDirtyBytes >= flushThresholdBytes;
            }
            if (!quiescentOutsideRd && !ageDue && !sizeDue) {
                continue;
            }
            if (flushOneRegion(scope, reg) >= 0L) {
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
            if (closing.get() || Thread.currentThread().isInterrupted()) {
                break;
            }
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
                    reg.lastFlushedDiskBytes = bytes.length;
                    DecodedArchive decoded = decodeArchiveBytes(bytes, scope.resourcePackHash, scope.idResolver);
                    synchronized (reg.stateLock) {
                        if (!reg.dirty && reg.lastFlushedCrc == null) {
                            reg.lastFlushedCrc = decoded.rawCrc();
                        }
                        for (VclodCodec.RegionEntry e : decoded.entries()) {
                            SectionLodKey subKey = new SectionLodKey(e.sectionKey(), e.lodLevel());
                            if (reg.byKey.putIfAbsent(subKey, e) == null) {
                                long colKey = VclodCodec.packV4ColumnKey(
                                        VclodCodec.unpackV4X(e.sectionKey()),
                                        VclodCodec.unpackV4Z(e.sectionKey()));
                                reg.byColumn.computeIfAbsent(colKey, _ -> new ConcurrentHashMap<>())
                                        .putIfAbsent(subKey, e);
                            }
                        }
                    }
                }
                loadPyramidPagesIntoRegionRam(scope, reg);
                if (!Files.isRegularFile(path)) {
                    synchronized (reg.stateLock) {
                        if (!reg.dirty && reg.byKey.isEmpty()) {
                            scope.knownRegionKeys.remove(reg.regionKey);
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

    private List<VclodV5Codec.PageNodeEntry> mergeWithExistingOnDiskLod1Page(
            VclodPyramidDiskStore store,
            VclodRegionScopeState scope,
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> deltaNodes) {
        if (!store.hasPage(1, pageX, pageZ)) {
            return deltaNodes;
        }
        Map<Long, VclodV5Codec.PageNodeEntry> merged = new LinkedHashMap<>(Math.max(64, deltaNodes.size() * 2));
        synchronized (pyramidScratchLock) {
            if (store.loadPageIntoOffHeapScratch(
                    1, pageX, pageZ, scope.idResolver, null, reusablePyramidOutcome)
                    && reusablePyramidOutcome.hit()) {
                extractExistingPageNodesFromScratch(store.offHeapScratch(), merged);
            }
        }
        for (VclodV5Codec.PageNodeEntry delta : deltaNodes) {
            merged.put(delta.nodeKey(), delta);
        }
        return new ArrayList<>(merged.values());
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
        if (closing.get()) {
            return;
        }
        VclodPyramidDiskStore store = this.pyramidStore;
        if (store == null && Files.isDirectory(scope.cacheDir.resolve("pyramid_v5"))) {
            store = ensurePyramidStore(scope);
        }
        if (store == null) {
            return;
        }
        int pageX = reg.regionX >> 1;
        int pageZ = reg.regionZ >> 1;
        synchronized (pyramidScratchLock) {
            if (store.hasPage(1, pageX, pageZ)
                    && store.loadPageIntoOffHeapScratch(
                            1, pageX, pageZ, scope.idResolver, this.materialUvLookup, reusablePyramidOutcome)
                    && reusablePyramidOutcome.hit()) {
                importShift0PyramidScratchIntoRegion(reg, store.offHeapScratch());
            }
            // Also load rolled-up LOD 2..4 super-node pages so concentric outer rings render true LOD 2/3/4
            // instead of falling back to LOD 1 across the entire 256-chunk disk radius.
            for (int lod = 2; lod <= 4; lod++) {
                if (store.hasPage(lod, pageX, pageZ)
                        && store.loadPageIntoOffHeapScratch(lod, pageX, pageZ, scope.idResolver, null, reusablePyramidOutcome)
                        && reusablePyramidOutcome.hit()) {
                    importSuperNodePyramidScratchIntoRegion(reg, store.offHeapScratch(), lod);
                }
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
            RegionRamState reg, VclodV5Codec.OffHeapPageDecodeScratch scratch) {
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
                byte lod = (byte) scratch.entryLod(i);
                VclodCodec.RegionEntry entry = new VclodCodec.RegionEntry(
                        secKey, lod, scratch.entryVisibilityMask(i), scratch.entryUniformLight(i),
                        vq, sharedPalette, mc4);
                insertRegionEntryIfAbsent(reg, secKey, sx, sz, lod, entry);
            }
        }
    }

    private static void importSuperNodePyramidScratchIntoRegion(
            RegionRamState reg, VclodV5Codec.OffHeapPageDecodeScratch scratch, int lodLevel) {
        int entryCount = scratch.decodedEntryCount();
        if (entryCount <= 0) {
            return;
        }
        int[] sharedPalette = copySharedBiomePalette(scratch);
        java.nio.ByteBuffer vqBuf = scratch.voxelQuadBuffer();
        int cellsPerSec = Math.max(1, 16 >> lodLevel);
        int minSecX = reg.regionX << REGION_SHIFT;
        int maxSecX = minSecX + REGION_SIZE_CHUNKS - 1;
        int minSecZ = reg.regionZ << REGION_SHIFT;
        int maxSecZ = minSecZ + REGION_SIZE_CHUNKS - 1;
        Map<Long, List<Integer>> slicedBySec = new HashMap<>();
        Map<Long, Byte> lightBySec = new HashMap<>();
        Map<Long, Short> visBySec = new HashMap<>();
        for (int i = 0; i < entryCount; i++) {
            long nk = scratch.entryNodeKey(i);
            int shift = PackedNodeKey.nodeShift(nk);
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
                            List<Integer> list = slicedBySec.computeIfAbsent(secKey, _ -> new ArrayList<>(16));
                            list.add(clippedW0);
                            list.add(w1);
                            lightBySec.putIfAbsent(secKey, uniLight);
                            visBySec.putIfAbsent(secKey, visMask);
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
            for (Map.Entry<Long, List<Integer>> e : slicedBySec.entrySet()) {
                long secKey = e.getKey();
                List<Integer> words = e.getValue();
                int[] vq = new int[words.size()];
                for (int k = 0; k < words.size(); k++) {
                    vq[k] = words.get(k);
                }
                int sx = VclodCodec.unpackV4X(secKey);
                int sz = VclodCodec.unpackV4Z(secKey);
                VclodCodec.RegionEntry entry = new VclodCodec.RegionEntry(
                        secKey, lodByte, visBySec.getOrDefault(secKey, (short) 0),
                        lightBySec.getOrDefault(secKey, (byte) 0xF0), vq, sharedPalette);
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

            Path target = scope.regionPath(reg.regionX, reg.regionZ);
            synchronized (bufferLock) {
                int rawLen = VclodCodec.encodeRawPayload(snapshot, scope.keyLookup, reusableRawBuf);
                int rawCrc = VclodCodec.contentCrc32(reusableRawBuf.array(), 0, rawLen);
                Integer prevCrc = reg.lastFlushedCrc;
                if (prevCrc != null && prevCrc == rawCrc && Files.isRegularFile(target)) {
                    skippedUnchangedWrites.incrementAndGet();
                    markFlushedIfVersionMatches(scope, reg, snapshotVer);
                    return 0L;
                }
                LZ4Compressor compressor = LZ4.fastCompressor();
                int maxCompLen = compressor.maxCompressedLength(rawLen);
                int needed = VclodCodec.HEADER_BYTES + maxCompLen;
                if (reusableOutBuf.length < needed) {
                    int next = reusableOutBuf.length;
                    while (next < needed) {
                        next = Math.max(needed, next << 1);
                    }
                    reusableOutBuf = new byte[next];
                }
                int compLen = compressor.compress(
                        reusableRawBuf.array(), 0, rawLen,
                        reusableOutBuf, VclodCodec.HEADER_BYTES, maxCompLen);
                VclodCodec.writeHeader(
                        reusableOutBuf, 0, scope.resourcePackHash, snapshot.size(), rawLen, rawCrc);
                int totalLen = VclodCodec.HEADER_BYTES + compLen;

                try {
                    if (!scope.dirCreated) {
                        Files.createDirectories(scope.cacheDir);
                        scope.dirCreated = true;
                    }
                    Path tmp = scope.cacheDir.resolve("r." + reg.regionX + "." + reg.regionZ + ".vclod.tmp");
                    try (var out = Files.newOutputStream(tmp)) {
                        out.write(reusableOutBuf, 0, totalLen);
                    }
                    try {
                        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException _) {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                    reg.lastFlushedCrc = rawCrc;
                    reg.lastFlushedDiskBytes = totalLen;
                    reg.hasPreExistingDiskData = true;
                    scope.knownRegionKeys.add(reg.regionKey);
                    totalDiskWrites.incrementAndGet();
                    totalBytesWritten.addAndGet(totalLen);
                    markFlushedIfVersionMatches(scope, reg, snapshotVer);
                    return totalLen;
                } catch (IOException ex) {
                    if (ex instanceof java.nio.channels.ClosedByInterruptException) {
                        Thread.currentThread().interrupt();
                    }
                    LOGGER.warn("VoxelC failed to flush .vclod region ({}, {}): {}",
                            reg.regionX, reg.regionZ, ex.getMessage());
                    return -1L;
                }
            }
        }
    }

    private record DecodedArchive(List<VclodCodec.RegionEntry> entries, int rawCrc) {
    }

    private static DecodedArchive decodeArchiveBytes(
            byte[] archiveBytes, long expectedPackHash, VclodCodec.MaterialIdResolver idResolver) {
        VclodCodec.ArchiveHeader hdr = VclodCodec.parseAndValidateHeader(archiveBytes, expectedPackHash);
        int compLen = archiveBytes.length - VclodCodec.HEADER_BYTES;
        byte[] raw = new byte[hdr.rawLen()];
        try {
            LZ4SafeDecompressor decompressor = LZ4.safeDecompressor();
            int decodedLen = decompressor.decompress(
                    archiveBytes, VclodCodec.HEADER_BYTES, compLen, raw, 0, hdr.rawLen());
            if (decodedLen != hdr.rawLen()) {
                throw new IllegalArgumentException("LZ4 decoded length mismatch: " + decodedLen + " != " + hdr.rawLen());
            }
        } catch (LZ4Exception ex) {
            throw new IllegalArgumentException("Corrupted LZ4 .vclod payload: " + ex.getMessage(), ex);
        }
        int actualCrc = VclodCodec.contentCrc32(raw, 0, hdr.rawLen());
        if (actualCrc != hdr.crc32()) {
            throw new IllegalArgumentException(".vclod CRC32 mismatch");
        }
        return new DecodedArchive(
                VclodCodec.decodeRawPayload(raw, 0, hdr.rawLen(), hdr.entryCount(), idResolver),
                actualCrc);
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
            // Prefer the requested ring LOD whenever it covers >= 50% of the column's non-empty sections
            // (so sparse tree-top sections where tau_2 < tau_1 adds 1 extra LOD-2 section never hijack a
            // complete LOD-1 column into LOD-2 ring mismatches), while still falling back when pref is
            // genuinely incomplete (e.g. 1/3 sections cached).
            int bestLod = (countsByLod[pref] > 0 && countsByLod[pref] * 2 >= maxCount) ? pref : -1;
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
