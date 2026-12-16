package dev.voxelc.lod.storage;

import dev.voxelc.lod.PyramidPageRecord;
import java.util.ArrayList;
import java.util.List;

/**
 * Stateless clean-RAM page eviction helper extracted from {@link VclodRegionDiskCache}.
 *
 * <p>Evicts clean, non-in-flight {@link PyramidPageRecord} RAM buckets once total populated
 * quadrants exceed {@code maxCleanRamRegions}, prioritizing pages farther than 4 pages from the
 * camera and then oldest {@link PyramidPageRecord#lastAccessSeq()}.
 */
final class VclodCleanRamPageTrimmer {

    private VclodCleanRamPageTrimmer() {
    }

    static int trimIfNeeded(
            VclodRegionScopeState scope,
            PyramidPageRecord keep,
            int maxCleanRamRegions,
            int camChunkX,
            int camChunkZ) {
        int totalRamQuads = 0;
        for (PyramidPageRecord page : scope.pages.values()) {
            totalRamQuads += page.populatedRamQuadrantCount();
        }
        if (totalRamQuads <= maxCleanRamRegions) {
            return 0;
        }
        int camPx = camChunkX >> 4;
        int camPz = camChunkZ >> 4;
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
            return 0;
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
        int evictedQuads = 0;
        for (int i = 0; i < candidates.size() && totalRamQuads > maxCleanRamRegions; i++) {
            PyramidPageRecord victim = candidates.get(i);
            int qCount = victim.populatedRamQuadrantCount();
            if (qCount > 0 && victim.tryEvictCleanRam()) {
                totalRamQuads -= qCount;
                evictedQuads += qCount;
            }
        }
        return evictedQuads;
    }
}
