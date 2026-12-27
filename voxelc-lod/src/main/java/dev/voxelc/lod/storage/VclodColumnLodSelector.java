package dev.voxelc.lod.storage;

import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.PyramidPageRecord.QuadrantData;
import dev.voxelc.lod.PyramidPageRecord.SectionLodKey;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VolumetricSidecar;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import java.util.Arrays;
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

    static boolean isCleanWarmColumnUnchanged(
            PyramidPageRecord page,
            int qIdx,
            int chunkX,
            int chunkZ,
            int minSecY,
            int maxSecY,
            List<VclodCodec.RegionEntry> occupiedEntries) {
        QuadrantData qd = page.quadrant(qIdx);
        if (qd.dirty || !qd.hasPreExistingDiskData || !qd.hasColumnLod1Data(chunkX, chunkZ)) {
            return false;
        }
        long colKey = PackedNodeKey.columnKey(0, chunkX, chunkZ);
        Map<SectionLodKey, VclodCodec.RegionEntry> existingCol = qd.byColumn.get(colKey);
        if (existingCol == null) {
            return false;
        }
        int newNonTombstone = 0;
        if (occupiedEntries != null) {
            for (int i = 0, n = occupiedEntries.size(); i < n; i++) {
                VclodCodec.RegionEntry e = occupiedEntries.get(i);
                if (e == null || e.isTombstone()) {
                    continue;
                }
                int sy = PackedNodeKey.ny(e.sectionKey());
                if (sy < minSecY || sy > maxSecY) {
                    return false;
                }
                VclodCodec.RegionEntry cur =
                        qd.findFast(PackedNodeKey.stripTier(e.sectionKey()), e.lodLevel());
                if (cur == null || !entriesSemanticallyEqual(cur, e)) {
                    return false;
                }
                newNonTombstone++;
            }
        }
        int existingNonTombstone = 0;
        for (VclodCodec.RegionEntry cur : existingCol.values()) {
            if (cur != null && (cur.lodLevel() & 0xFF) == 1 && !cur.isTombstone()) {
                int sy = PackedNodeKey.ny(cur.sectionKey());
                if (sy >= minSecY && sy <= maxSecY) {
                    existingNonTombstone++;
                }
            }
        }
        return existingNonTombstone == newNonTombstone;
    }

    /**
     * Compares two {@link VclodCodec.RegionEntry} records accounting for page-wide {@code
     * sharedPalette} biome index remapping on disk-decoded warm entries vs local 2-entry palettes
     * from live extraction.
     */
    static boolean entriesSemanticallyEqual(VclodCodec.RegionEntry a, VclodCodec.RegionEntry b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a.contentEquals(b)) {
            return true;
        }
        if (a.sectionKey() != b.sectionKey()
                || a.lodLevel() != b.lodLevel()
                || a.visibilityMask() != b.visibilityMask()
                || a.uniformLight() != b.uniformLight()
                || a.octantFullOpaque8() != b.octantFullOpaque8()
                || a.fine1m() != b.fine1m()
                || !Arrays.equals(a.macroCards16(), b.macroCards16())
                || !VolumetricSidecar.contentEquals(a.volumetricSidecar(), b.volumetricSidecar())) {
            return false;
        }
        int[] qa = a.packedVoxelQuads();
        int[] qb = b.packedVoxelQuads();
        if (qa.length != qb.length) {
            return false;
        }
        int[] palA = a.biomePalette();
        int[] palB = b.biomePalette();
        for (int i = 0; i < qa.length; i += 2) {
            int w0a = qa[i];
            if (w0a != qb[i]) {
                return false;
            }
            int w1a = qa[i + 1];
            int w1b = qb[i + 1];
            if ((w1a & 0x00FF_FFFF) != (w1b & 0x00FF_FFFF)) {
                return false;
            }
            if ((w0a & QuadData.FLAG_BIOME_TINT) != 0) {
                int idxA = w1a >>> 24;
                int idxB = w1b >>> 24;
                int argbA = (palA != null && idxA < palA.length) ? palA[idxA] : 0xFFFFFFFF;
                int argbB = (palB != null && idxB < palB.length) ? palB[idxB] : 0xFFFFFFFF;
                if (argbA != argbB) {
                    return false;
                }
            }
        }
        return true;
    }
}
