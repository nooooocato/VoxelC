package dev.voxelc.lod.storage;

import dev.voxelc.lod.PyramidPageRecord.QuadrantData;
import dev.voxelc.lod.PyramidPageRecord.SectionLodKey;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure stateless column-LOD entry selector extracted from {@link VclodRegionDiskCache}.
 *
 * <p>Resolves either column-uniform or per-{@code sy} best-fit {@code LOD 1..4} entries from a
 * resident {@link QuadrantData} bucket, ordered top-down by section {@code ny}.
 */
final class VclodColumnLodSelector {

    private VclodColumnLodSelector() {}

    static int collectFromQuadrantRam(
            QuadrantData qd,
            int chunkX,
            int chunkZ,
            byte preferredLod,
            int maxAllowedLod,
            boolean enforceColumnUniformLod,
            List<VclodCodec.RegionEntry> outTopDown) {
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
            int bestLod =
                    (countsByLod[pref] > 0 && (pref >= 2 || countsByLod[pref] * 2 >= maxCount))
                            ? pref
                            : -1;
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
                if (prev == null
                        || lodDistanceScore(lod, pref)
                                < lodDistanceScore(prev.lodLevel() & 0xFF, pref)) {
                    bestBySy.put(sy, e);
                }
            }
            outTopDown.addAll(bestBySy.values());
        }
        outTopDown.sort((a, b) ->
                Integer.compare(
                        PackedNodeKey.ny(b.sectionKey()), PackedNodeKey.ny(a.sectionKey())));
        return outTopDown.size();
    }

    static int lodDistanceScore(int lod, int preferredLod) {
        int diff = Math.abs(lod - preferredLod) * 2;
        return lod >= preferredLod ? diff : (diff + 1);
    }
}
