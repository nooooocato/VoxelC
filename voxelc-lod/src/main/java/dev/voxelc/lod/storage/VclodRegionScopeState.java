package dev.voxelc.lod.storage;

import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PrimitiveLongObjectMap;
import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.VclodCodec;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified per-world-scope state container holding the lock-free primitive {@link PrimitiveLongObjectMap}
 * of {@link PyramidPageRecord} control blocks (one per {@code 256 m} page) plus the pre-packed
 * {@code LOD 2..4} super-node payload cache (zero {@link Long} autoboxing on Render-Thread reads).
 */
final class VclodRegionScopeState {

    final String scopeId;
    final Path cacheDir;
    volatile long resourcePackHash;
    volatile VclodCodec.MaterialKeyLookup keyLookup;
    volatile VclodCodec.MaterialIdResolver idResolver;
    volatile VclodPyramidDiskStore pyramidStore;
    volatile MacroVoxelDownsampler.MaterialUvLookup materialUvLookup;
    volatile long materialUvEpoch;
    final PrimitiveLongObjectMap<PyramidPageRecord> pages = new PrimitiveLongObjectMap<>();
    final ConcurrentHashMap<Long, PyramidPageRecord> dirtyPages = new ConcurrentHashMap<>();
    final PrimitiveLongObjectMap<VclodSuperNodePageCache.CachedSuperNodePage> superNodePages =
            new PrimitiveLongObjectMap<>();
    final Set<Long> superNodeLoadsInFlight = ConcurrentHashMap.newKeySet();
    final AtomicLong superNodeCacheBytes = new AtomicLong();
    final AtomicLong superNodeCacheEvictions = new AtomicLong();
    final AtomicLong superNodeAsyncLoadRequests = new AtomicLong();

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

    PyramidPageRecord getPage(int pageX, int pageZ) {
        return pages.get(VclodRegionDiskCache.packRegionKey(pageX, pageZ));
    }

    PyramidPageRecord getOrCreatePage(int pageX, int pageZ) {
        long pageKey = VclodRegionDiskCache.packRegionKey(pageX, pageZ);
        PyramidPageRecord existing = pages.get(pageKey);
        if (existing != null) {
            return existing;
        }
        return pages.computeIfAbsent(pageKey, k -> new PyramidPageRecord(pageX, pageZ, k));
    }

    PyramidPageRecord.QuadrantData findQuadrantForRegion(int regionX, int regionZ) {
        PyramidPageRecord page = getPage(regionX >> 1, regionZ >> 1);
        return page != null ? page.quadrantForRegion(regionX, regionZ) : null;
    }

    Path pyramidDir() {
        return cacheDir.resolve("pyramid_v5");
    }

    void advanceRenderEpoch(long frameIndex, VclodAsyncIoWorker ioWorker) {
        VclodPyramidDiskStore store = this.pyramidStore;
        if (store == null) {
            return;
        }
        store.advanceRenderEpoch(frameIndex);
        if (frameIndex >= 3L) {
            store.acknowledgeRenderEpoch(frameIndex - 3L);
        }
        if (store.pendingRetiredSegmentCount() > 0) {
            ioWorker.submitFlush(store::reclaimQuiescedSegmentsOnIoThread);
        }
    }
}
