package dev.voxelc.lod.storage;

import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PrimitiveLongObjectMap;
import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodPaletteIntegrityGuard;
import dev.voxelc.lod.VclodV5Codec;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified per-world-scope state container holding the lock-free primitive {@link
 * PrimitiveLongObjectMap} of {@link PyramidPageRecord} control blocks (one per {@code 256 m} page)
 * plus the pre-packed {@code LOD 2..4} super-node payload cache (zero {@link Long} autoboxing on
 * Render-Thread reads).
 */
final class VclodRegionScopeState {

    final String scopeId;
    final Path cacheDir;
    volatile long resourcePackHash;
    volatile VclodCodec.MaterialKeyLookup keyLookup;
    volatile VclodCodec.MaterialIdResolver idResolver;
    volatile boolean requireMaterialPaletteAdapter;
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
            VclodCodec.MaterialIdResolver idResolver) {
        this(scopeId, cacheDir, resourcePackHash, keyLookup, idResolver, false);
    }

    VclodRegionScopeState(
            String scopeId,
            Path cacheDir,
            long resourcePackHash,
            VclodCodec.MaterialKeyLookup keyLookup,
            VclodCodec.MaterialIdResolver idResolver,
            boolean requireMaterialPaletteAdapter) {
        this.scopeId = scopeId;
        this.cacheDir = cacheDir;
        this.resourcePackHash = resourcePackHash;
        this.keyLookup = keyLookup;
        this.idResolver = idResolver;
        this.requireMaterialPaletteAdapter = requireMaterialPaletteAdapter;
    }

    boolean isPaletteAdapterPermitted() {
        return VclodPaletteIntegrityGuard.isPaletteAdapterPermitted(
                requireMaterialPaletteAdapter, resourcePackHash, keyLookup, idResolver);
    }

    void clearRamAndSuperNodes() {
        pages.clear();
        superNodePages.clear();
        superNodeCacheBytes.set(0L);
        superNodeLoadsInFlight.clear();
    }

    int countNonBackpressureDirtyQuadrants() {
        int count = 0;
        for (PyramidPageRecord p : dirtyPages.values()) {
            if (!p.backpressureQueued) {
                count += p.dirtyQuadrantCount();
            }
        }
        return count;
    }

    int countCoarsenBlockingPages() {
        int count = 0;
        for (PyramidPageRecord p : dirtyPages.values()) {
            if (p.hasCoarsenBlockingDirty()) {
                count++;
            }
        }
        return count;
    }

    long[] collectKnownPageCoords(boolean includeRamOrDirty) {
        List<PyramidPageRecord> allPages = pages.values();
        long[] buf = new long[allPages.size()];
        int count = 0;
        for (int i = 0; i < allPages.size(); i++) {
            PyramidPageRecord page = allPages.get(i);
            if (page.hasAnyPersistedPage()
                    || (includeRamOrDirty
                            && (page.ramQuadrantMask != 0 || page.dirtyQuadrantMask != 0))) {
                buf[count++] = page.pageCoordKey;
            }
        }
        return count == buf.length ? buf : Arrays.copyOf(buf, count);
    }

    List<VclodV5Codec.PageBeacon> collectRawActiveBeacons(int maxBeacons) {
        List<VclodV5Codec.PageBeacon> raw = new ArrayList<>(Math.min(maxBeacons * 2, 128));
        for (VclodSuperNodePageCache.CachedSuperNodePage page : superNodePages.values()) {
            if (page != null && !page.beacons().isEmpty()) {
                raw.addAll(page.beacons());
            }
        }
        for (PyramidPageRecord rec : pages.values()) {
            List<VclodV5Codec.PageBeacon> pb = rec.collectPageBeacons();
            if (!pb.isEmpty()) {
                raw.addAll(pb);
            }
        }
        return raw;
    }

    static String worldFamilyKey(String sanitizedScopeId) {
        if (sanitizedScopeId == null || sanitizedScopeId.isEmpty()) {
            return "";
        }
        int sep = sanitizedScopeId.lastIndexOf("__");
        return sep >= 0 ? sanitizedScopeId.substring(0, sep) : sanitizedScopeId;
    }

    static String sanitizeScopeId(String rawScope) {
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

    int cachedLod2ColumnOccupancy(int chunkX, int chunkZ) {
        VclodSuperNodePageCache.CachedSuperNodePage page =
                superNodePages.get(VclodV5Codec.packPageKey(2, chunkX >> 4, chunkZ >> 4));
        return page == null ? -1 : (page.hasLod2ChunkGeometry(chunkX, chunkZ) ? 1 : 0);
    }

    void flagUnpersistedIfMissingInCachedLod2(PyramidPageRecord page, int qIdx, int sx, int sz) {
        PyramidPageRecord.QuadrantData qd = page.quadrant(qIdx);
        if (qd.hasPreExistingDiskData
                && !qd.persistedLod1ColMaskKnown
                && !qd.fullLod1InRam
                && cachedLod2ColumnOccupancy(sx, sz) == 0) {
            page.markQuadrantUnpersisted(qIdx);
        }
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
