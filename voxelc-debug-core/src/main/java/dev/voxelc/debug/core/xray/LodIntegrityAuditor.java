package dev.voxelc.debug.core.xray;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.core.lod.ClipmapLodManager;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java structural LOD integrity auditor backing {@link FrameVramAuditAnalyzer}.
 *
 * <p>Closes four real-world blind spots in `< 1 ms` with zero GPU overhead:
 * <ol>
 *   <li>Policy ceiling violations ({@code slotLod > maxAllowedLod}, e.g., LOD 2 leaking under Track U1);</li>
 *   <li>Stale un-evicted {@code LOD 0} islands stranded past {@code cheb > RD + 2};</li>
 *   <li>Same-column macro LOD patchwork (e.g., {@code LOD 1} stacked on {@code LOD 2} in one {@code (sx, sz)} column);</li>
 *   <li>Distance-vs-ring LOD mismatches past the hysteresis margin (catching stuck non-upgrading macro sections
 *       during roundtrip flight) plus inside-RD pressure-evicted live sections even when backed by distant terrain.</li>
 * </ol>
 */
final class LodIntegrityAuditor {

    private static final float RING_HYSTERESIS_MARGIN_BLOCKS = ClipmapLodManager.HYSTERESIS_BLOCKS + 16.0f;
    private static final int MAX_SAMPLES = 16;

    private LodIntegrityAuditor() {
    }

    static FrameVramAuditAnalyzer.LodIntegritySummary audit(
            int slotCap,
            boolean[] slotActive,
            int[] slotSx,
            int[] slotSy,
            int[] slotSz,
            byte[] slotLod,
            boolean[] slotUniformLight,
            int[] slotUniformLightByte,
            boolean[] submittedSlot,
            boolean[] occludedSlot,
            int[] renderedPixels,
            double[] sumLuma,
            int[] firstHitX,
            int[] firstHitY,
            double camX,
            double camY,
            double camZ,
            int camCx,
            int camCz,
            int vanillaRdChunks,
            int maxAllowedLod,
            float[] lodRingRadiiBlocks,
            int insideRdEvictedSectionCount) {
        int staleLod0MinCheb = vanillaRdChunks + 3;
        int disallowedSlots = 0;
        int disallowedPixels = 0;
        int staleLod0Slots = 0;
        int staleLod0Pixels = 0;
        int ringMismatchSlots = 0;

        Map<Long, Integer> colMinMacroLod = new HashMap<>(256);
        Map<Long, Integer> colMaxMacroLod = new HashMap<>(256);
        Map<Long, Integer> colSampleSlot = new HashMap<>(256);
        List<FrameVramAuditAnalyzer.SectionAnomaly> samples = new ArrayList<>();

        for (int s = 0; s < slotCap; s++) {
            if (!slotActive[s]) {
                continue;
            }
            int sx = slotSx[s];
            int sy = slotSy[s];
            int sz = slotSz[s];
            int lod = slotLod[s] & 0xFF;
            int cheb = Math.max(Math.abs(sx - camCx), Math.abs(sz - camCz));
            int px = renderedPixels[s];
            boolean flagged = false;

            if (maxAllowedLod >= 0 && lod > maxAllowedLod) {
                disallowedSlots++;
                disallowedPixels += px;
                flagged = true;
            }

            if (lod == 0 && cheb >= staleLod0MinCheb) {
                staleLod0Slots++;
                staleLod0Pixels += px;
                flagged = true;
            }

            if (lod >= 1) {
                long colKey = PackedNodeKey.columnKey(0, sx, sz);
                colMinMacroLod.merge(colKey, lod, Math::min);
                colMaxMacroLod.merge(colKey, lod, Math::max);
                colSampleSlot.putIfAbsent(colKey, s);

                if (lodRingRadiiBlocks != null && lodRingRadiiBlocks.length >= 2
                        && isRingMismatch(sx, sy, sz, lod, camX, camY, camZ, maxAllowedLod, lodRingRadiiBlocks)) {
                    ringMismatchSlots++;
                    flagged = true;
                }
            }

            if (flagged && samples.size() < MAX_SAMPLES * 2) {
                double avgLuma = px > 0 ? (sumLuma[s] / px) : 0.0;
                samples.add(new FrameVramAuditAnalyzer.SectionAnomaly(
                        s, sx, sy, sz, lod, cheb, px, avgLuma,
                        slotUniformLight[s], slotUniformLightByte[s],
                        submittedSlot[s], occludedSlot[s], firstHitX[s], firstHitY[s]));
            }
        }

        int mixedMacroCols = 0;
        for (Map.Entry<Long, Integer> e : colMinMacroLod.entrySet()) {
            int minL = e.getValue();
            int maxL = colMaxMacroLod.getOrDefault(e.getKey(), minL);
            if (minL != maxL) {
                mixedMacroCols++;
                Integer rep = colSampleSlot.get(e.getKey());
                if (rep != null && samples.size() < MAX_SAMPLES * 2) {
                    int s = rep;
                    int px = renderedPixels[s];
                    double avgLuma = px > 0 ? (sumLuma[s] / px) : 0.0;
                    int cheb = Math.max(Math.abs(slotSx[s] - camCx), Math.abs(slotSz[s] - camCz));
                    samples.add(new FrameVramAuditAnalyzer.SectionAnomaly(
                            s, slotSx[s], slotSy[s], slotSz[s], slotLod[s] & 0xFF, cheb, px, avgLuma,
                            slotUniformLight[s], slotUniformLightByte[s],
                            submittedSlot[s], occludedSlot[s], firstHitX[s], firstHitY[s]));
                }
            }
        }

        samples.sort(Comparator.comparingInt(FrameVramAuditAnalyzer.SectionAnomaly::renderedPixels).reversed());
        List<FrameVramAuditAnalyzer.SectionAnomaly> capped = samples.size() <= MAX_SAMPLES
                ? List.copyOf(samples)
                : List.copyOf(samples.subList(0, MAX_SAMPLES));

        return new FrameVramAuditAnalyzer.LodIntegritySummary(
                maxAllowedLod,
                disallowedSlots,
                disallowedPixels,
                staleLod0Slots,
                staleLod0Pixels,
                mixedMacroCols,
                ringMismatchSlots,
                insideRdEvictedSectionCount,
                capped);
    }

    private static boolean isRingMismatch(
            int sx, int sy, int sz, int actualLod,
            double camX, double camY, double camZ,
            int maxAllowedLod, float[] ringRadii) {
        int capLod = maxAllowedLod >= 0
                ? Math.min(maxAllowedLod, ringRadii.length - 1)
                : (ringRadii.length - 1);
        if (actualLod <= 0 || actualLod > capLod) {
            return false;
        }
        double dx = (sx * 16.0 + 8.0) - camX;
        double dz = (sz * 16.0 + 8.0) - camZ;
        // Match ClipmapLodManager.selectLodWithHysteresis 2D XZ cylindrical ring selection so high-altitude
        // flight (Y=400) does not falsely flag valid LOD 1 ground columns beneath the camera as ring mismatches.
        double ringDist = Math.hypot(dx, dz);

        // If actualLod >= 2, its inner boundary is ringRadii[actualLod - 1].
        // Being strictly inside (innerRadius - margin) proves it failed to upgrade when flying closer.
        if (actualLod >= 2 && (actualLod - 1) < ringRadii.length) {
            double innerBound = ringRadii[actualLod - 1] - RING_HYSTERESIS_MARGIN_BLOCKS;
            if (innerBound > 0.0 && ringDist < innerBound) {
                return true;
            }
        }
        // If a coarser allowed LOD exists above actualLod, its outer boundary is ringRadii[actualLod].
        // Being strictly beyond (outerRadius + margin) proves it failed to downgrade when flying farther.
        if (actualLod < capLod && actualLod < ringRadii.length) {
            double outerBound = ringRadii[actualLod] + RING_HYSTERESIS_MARGIN_BLOCKS;
            if (ringDist > outerBound) {
                return true;
            }
        }
        return false;
    }
}
