package dev.voxelc.adapter.storage;

import dev.voxelc.core.lod.PyramidPageRecord;

import dev.voxelc.core.lod.VclodCodec;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Unified per-world-scope state container holding the {@link ConcurrentHashMap} of
 * {@link PyramidPageRecord} control blocks (one per {@code 256 m} page) plus the pre-packed
 * {@code LOD 2..4} super-node payload cache.
 */
final class VclodRegionScopeState {

    final String scopeId;
    final Path cacheDir;
    volatile long resourcePackHash;
    volatile VclodCodec.MaterialKeyLookup keyLookup;
    volatile VclodCodec.MaterialIdResolver idResolver;
    volatile VclodPyramidDiskStore pyramidStore;
    final ConcurrentHashMap<Long, PyramidPageRecord> pages = new ConcurrentHashMap<>();
    final ConcurrentHashMap<Long, PyramidPageRecord> dirtyPages = new ConcurrentHashMap<>();
    final ConcurrentHashMap<Long, VclodSuperNodePageCache.CachedSuperNodePage> superNodePages =
            new ConcurrentHashMap<>();
    final Set<Long> superNodeLoadsInFlight = ConcurrentHashMap.newKeySet();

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
        return pages.computeIfAbsent(pageKey, k -> new PyramidPageRecord(pageX, pageZ, k));
    }

    PyramidPageRecord.QuadrantData findQuadrantForRegion(int regionX, int regionZ) {
        PyramidPageRecord page = getPage(regionX >> 1, regionZ >> 1);
        return page != null ? page.quadrantForRegion(regionX, regionZ) : null;
    }

    Path pyramidDir() {
        return cacheDir.resolve("pyramid_v5");
    }
}
