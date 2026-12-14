package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.VclodCodec;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Package-private in-memory region and world-scope state models backing the pure-v5
 * {@link VclodRegionDiskCache}.
 */
final class VclodRegionScopeState {

    record SectionLodKey(long sectionKey, byte lodLevel) {
    }

    static final class RegionRamState {
        final int regionX;
        final int regionZ;
        final long regionKey;
        final Object stateLock = new Object();
        final Object ioMonitor = new Object();
        final ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry> byKey = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, ConcurrentHashMap<SectionLodKey, VclodCodec.RegionEntry>> byColumn =
                new ConcurrentHashMap<>();
        final AtomicBoolean loadQueued = new AtomicBoolean(false);
        volatile boolean loadedFromDisk;
        volatile boolean hasPreExistingDiskData;
        volatile boolean dirty;
        int dirtyLodMask;
        long firstDirtyNanos;
        long lastDirtyNanos;
        int estimatedDirtyBytes;
        long writeVersion;
        volatile long lastFlushedDiskBytes;

        RegionRamState(int regionX, int regionZ, long regionKey) {
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.regionKey = regionKey;
        }
    }

    final String scopeId;
    final Path cacheDir;
    volatile long resourcePackHash;
    volatile VclodCodec.MaterialKeyLookup keyLookup;
    volatile VclodCodec.MaterialIdResolver idResolver;
    volatile VclodPyramidDiskStore pyramidStore;
    final Set<Long> knownRegionKeys = ConcurrentHashMap.newKeySet();
    final Set<Long> knownPersistedRegionKeys = ConcurrentHashMap.newKeySet();
    final Set<Long> knownPageKeys = ConcurrentHashMap.newKeySet();
    final Set<Long> knownPyramidPageCoords = ConcurrentHashMap.newKeySet();
    final ConcurrentHashMap<Long, RegionRamState> regions = new ConcurrentHashMap<>();
    final ConcurrentHashMap<Long, VclodSuperNodePageCache.CachedSuperNodePage> superNodePages =
            new ConcurrentHashMap<>();
    final Set<Long> superNodeLoadsInFlight = ConcurrentHashMap.newKeySet();
    final Set<Long> dirtyRegionKeys = ConcurrentHashMap.newKeySet();
    final Set<Long> backpressureQueuedRegionKeys = ConcurrentHashMap.newKeySet();
    final Set<Long> backpressurePagesInFlight = ConcurrentHashMap.newKeySet();
    final Set<Long> backpressureReflushPages = ConcurrentHashMap.newKeySet();
    final Set<Long> asyncEncodePagesInFlight = ConcurrentHashMap.newKeySet();
    final Set<Long> rollupBackfillAttemptedPages = ConcurrentHashMap.newKeySet();
    final Set<Long> pendingParentRollupPages = ConcurrentHashMap.newKeySet();

    VclodRegionScopeState(
            String scopeId,
            Path cacheDir,
            long resourcePackHash,
            VclodCodec.MaterialKeyLookup keyLookup,
            VclodCodec.MaterialIdResolver idResolver
    ) {
        this.scopeId = scopeId;
        this.cacheDir = cacheDir;
        this.resourcePackHash = resourcePackHash;
        this.keyLookup = keyLookup;
        this.idResolver = idResolver;
    }

    RegionRamState getOrCreateRegion(int rx, int rz, long rKey) {
        return regions.computeIfAbsent(rKey, k -> new RegionRamState(rx, rz, k));
    }

    Path pyramidDir() {
        return cacheDir.resolve("pyramid_v5");
    }
}
