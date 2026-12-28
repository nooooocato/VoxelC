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

    private record TrimCandidate(
            PyramidPageRecord page, boolean far, long distSq, long accessSeq) {}

    private VclodCleanRamPageTrimmer() {}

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
        List<TrimCandidate> candidates = new ArrayList<>();
        for (PyramidPageRecord candidate : scope.pages.values()) {
            if (candidate != keep
                    && candidate.ramQuadrantMask != 0
                    && candidate.dirtyQuadrantMask == 0
                    && !candidate.lod1LoadQueued.get()
                    && !candidate.fullLoadQueued.get()
                    && !candidate.flushInFlight.get()) {
                int dx = candidate.pageX - camPx;
                int dz = candidate.pageZ - camPz;
                boolean far = Math.max(Math.abs(dx), Math.abs(dz)) > 4;
                long distSq = (long) dx * dx + (long) dz * dz;
                candidates.add(
                        new TrimCandidate(candidate, far, distSq, candidate.lastAccessSeq()));
            }
        }
        if (candidates.isEmpty()) {
            return 0;
        }
        candidates.sort((a, b) -> {
            if (a.far != b.far) {
                return Boolean.compare(b.far, a.far);
            }
            if (!a.far && a.distSq != b.distSq) {
                return Long.compare(b.distSq, a.distSq);
            }
            int lruCmp = Long.compare(a.accessSeq, b.accessSeq);
            return lruCmp != 0 ? lruCmp : Long.compare(b.distSq, a.distSq);
        });
        int evictedQuads = 0;
        for (int i = 0; i < candidates.size() && totalRamQuads > maxCleanRamRegions; i++) {
            PyramidPageRecord victim = candidates.get(i).page;
            int qCount = victim.populatedRamQuadrantCount();
            if (qCount > 0 && victim.tryEvictCleanRam()) {
                totalRamQuads -= qCount;
                evictedQuads += qCount;
            }
        }
        return evictedQuads;
    }
}
