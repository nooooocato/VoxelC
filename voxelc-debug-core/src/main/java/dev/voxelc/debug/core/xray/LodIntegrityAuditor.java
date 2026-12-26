package dev.voxelc.debug.core.xray;

import dev.voxelc.lod.LodParameterSolver;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java structural LOD integrity auditor backing {@link FrameVramAuditAnalyzer}.
 *
 * <p>Closes four real-world blind spots in `< 1 ms` with zero GPU overhead:
 *
 * <ol>
 *   <li>Policy ceiling violations ({@code slotLod > maxAllowedLod}, e.g., LOD 2 leaking under Track
 *       U1);
 *   <li>Stale un-evicted {@code LOD 0} islands stranded past {@code cheb > RD + 2};
 *   <li>Same-column macro LOD patchwork (e.g., {@code LOD 1} stacked on {@code LOD 2} in one {@code
 *       (sx, sz)} column);
 *   <li>Distance-vs-ring LOD mismatches past the hysteresis margin (catching stuck non-upgrading
 *       macro sections during roundtrip flight) plus inside-RD pressure-evicted live sections even
 *       when backed by distant terrain.
 * </ol>
 */
final class LodIntegrityAuditor {

    private static final float RING_HYSTERESIS_MARGIN_BLOCKS =
            LodParameterSolver.HYSTERESIS_BLOCKS + 16.0f;

    /**
     * Matches {@code LodDesiredField} concave {@code (delta_xz, delta_y)} refinement reach ceiling
     * ({@code +25%}).
     */
    private static final double MAX_CONCAVE_DELTA_GAIN = 1.25;

    /**
     * Matches {@code RetainedLod0HandoffTracker.MAX_RETAIN_MARGIN_CHUNKS} during active cold-flight
     * handoff.
     */
    private static final int MAX_RETAINED_HANDOFF_MARGIN_CHUNKS = 12;

    private static final int MAX_SAMPLES = 16;

    private LodIntegrityAuditor() {}

    static FrameVramAuditAnalyzer.LodIntegritySummary audit(
            int slotCap,
            boolean[] slotActive,
            int[] slotSx,
            int[] slotSy,
            int[] slotSz,
            byte[] slotLod,
            byte[] slotNodeShift,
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
            int insideRdEvictedSectionCount,
            boolean detectUnbakedMoats,
            List<FrameVramAuditAnalyzer.ColumnAuditInfo> columns) {
        int staleLod0MinCheb = vanillaRdChunks + 3;
        int retainedHandoffMaxCheb = vanillaRdChunks + MAX_RETAINED_HANDOFF_MARGIN_CHUNKS;
        Set<Long> retainedHandoffCols = null;
        if (detectUnbakedMoats && columns != null && !columns.isEmpty()) {
            for (FrameVramAuditAnalyzer.ColumnAuditInfo col : columns) {
                if (col.retainedForUnbakedHandoff()) {
                    int cheb =
                            Math.max(
                                    Math.abs(col.chunkX() - camCx), Math.abs(col.chunkZ() - camCz));
                    if (cheb <= retainedHandoffMaxCheb) {
                        if (retainedHandoffCols == null) {
                            retainedHandoffCols = new HashSet<>(64);
                        }
                        retainedHandoffCols.add(
                                PackedNodeKey.columnKey(0, col.chunkX(), col.chunkZ()));
                    }
                }
            }
        }
        int disallowedSlots = 0;
        int disallowedPixels = 0;
        int staleLod0Slots = 0;
        int staleLod0Pixels = 0;
        int retainedHandoffLod0Slots = 0;
        int ringMismatchSlots = 0;

        Map<Long, Integer> colMinMacroLod = new HashMap<>(256);
        Map<Long, Integer> colMaxMacroLod = new HashMap<>(256);
        Map<Long, Integer> colSampleSlot = new HashMap<>(256);
        Set<Long> activeMacroShift0Sections =
                retainedHandoffCols != null ? new HashSet<>(256) : null;
        List<Integer> activeMacroSuperSlots = null;
        List<Integer> candidateRetainedLod0Slots = null;
        List<FrameVramAuditAnalyzer.SectionAnomaly> samples = new ArrayList<>();

        for (int s = 0; s < slotCap; s++) {
            if (!slotActive[s]) {
                continue;
            }
            int sx = slotSx[s];
            int sy = slotSy[s];
            int sz = slotSz[s];
            int lod = slotLod[s] & 0xFF;
            int shift =
                    slotNodeShift != null && s < slotNodeShift.length
                            ? (slotNodeShift[s] & 0xFF)
                            : 0;
            int cheb = Math.max(Math.abs(sx - camCx), Math.abs(sz - camCz));
            int px = renderedPixels[s];
            boolean flagged = false;

            if (maxAllowedLod >= 0 && lod > maxAllowedLod) {
                disallowedSlots++;
                disallowedPixels += px;
                flagged = true;
            }

            if (lod == 0 && cheb >= staleLod0MinCheb) {
                long colKey = PackedNodeKey.columnKey(0, sx, sz);
                if (retainedHandoffCols != null
                        && cheb <= retainedHandoffMaxCheb
                        && retainedHandoffCols.contains(colKey)) {
                    if (candidateRetainedLod0Slots == null) {
                        candidateRetainedLod0Slots = new ArrayList<>(32);
                    }
                    candidateRetainedLod0Slots.add(s);
                } else {
                    staleLod0Slots++;
                    staleLod0Pixels += px;
                    flagged = true;
                }
            }

            if (lod >= 1) {
                int span = 1 << Math.clamp(shift, 0, 4);
                if (activeMacroShift0Sections != null) {
                    if (shift == 0) {
                        activeMacroShift0Sections.add(PackedNodeKey.packLod0(sx, sy, sz));
                    } else {
                        if (activeMacroSuperSlots == null) {
                            activeMacroSuperSlots = new ArrayList<>(64);
                        }
                        activeMacroSuperSlots.add(s);
                    }
                }
                for (int dz = 0; dz < span; dz++) {
                    for (int dx = 0; dx < span; dx++) {
                        long colKey = PackedNodeKey.columnKey(0, sx + dx, sz + dz);
                        colMinMacroLod.merge(colKey, lod, Math::min);
                        colMaxMacroLod.merge(colKey, lod, Math::max);
                        colSampleSlot.putIfAbsent(colKey, s);
                    }
                }

                if (lodRingRadiiBlocks != null
                        && lodRingRadiiBlocks.length >= 2
                        && isRingMismatch(
                                sx,
                                sy,
                                sz,
                                lod,
                                shift,
                                camX,
                                camY,
                                camZ,
                                maxAllowedLod,
                                lodRingRadiiBlocks)) {
                    ringMismatchSlots++;
                    flagged = true;
                }
            }

            if (flagged && samples.size() < MAX_SAMPLES * 2) {
                double avgLuma = px > 0 ? (sumLuma[s] / px) : 0.0;
                samples.add(
                        new FrameVramAuditAnalyzer.SectionAnomaly(
                                s,
                                sx,
                                sy,
                                sz,
                                lod,
                                cheb,
                                px,
                                avgLuma,
                                slotUniformLight[s],
                                slotUniformLightByte[s],
                                submittedSlot[s],
                                occludedSlot[s],
                                firstHitX[s],
                                firstHitY[s]));
            }
        }

        // Only exempt retained handoff L0 slots when the exact 3D section lacks an overlapping
        // active macro LOD
        // in VRAM (allowing non-overlapping partial-column atomic swaps while strictly catching
        // true overlaps).
        if (candidateRetainedLod0Slots != null) {
            for (int s : candidateRetainedLod0Slots) {
                int sx = slotSx[s];
                int sy = slotSy[s];
                int sz = slotSz[s];
                if (overlapsActiveMacroSection(
                        sx,
                        sy,
                        sz,
                        activeMacroShift0Sections,
                        activeMacroSuperSlots,
                        slotSx,
                        slotSy,
                        slotSz,
                        slotNodeShift)) {
                    int px = renderedPixels[s];
                    staleLod0Slots++;
                    staleLod0Pixels += px;
                    if (samples.size() < MAX_SAMPLES * 2) {
                        double avgLuma = px > 0 ? (sumLuma[s] / px) : 0.0;
                        int cheb = Math.max(Math.abs(sx - camCx), Math.abs(sz - camCz));
                        samples.add(
                                new FrameVramAuditAnalyzer.SectionAnomaly(
                                        s,
                                        sx,
                                        sy,
                                        sz,
                                        0,
                                        cheb,
                                        px,
                                        avgLuma,
                                        slotUniformLight[s],
                                        slotUniformLightByte[s],
                                        submittedSlot[s],
                                        occludedSlot[s],
                                        firstHitX[s],
                                        firstHitY[s]));
                    }
                } else {
                    retainedHandoffLod0Slots++;
                }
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
                    samples.add(
                            new FrameVramAuditAnalyzer.SectionAnomaly(
                                    s,
                                    slotSx[s],
                                    slotSy[s],
                                    slotSz[s],
                                    slotLod[s] & 0xFF,
                                    cheb,
                                    px,
                                    avgLuma,
                                    slotUniformLight[s],
                                    slotUniformLightByte[s],
                                    submittedSlot[s],
                                    occludedSlot[s],
                                    firstHitX[s],
                                    firstHitY[s]));
                }
            }
        }

        samples.sort(
                Comparator.comparingInt(FrameVramAuditAnalyzer.SectionAnomaly::renderedPixels)
                        .reversed());
        List<FrameVramAuditAnalyzer.SectionAnomaly> capped =
                samples.size() <= MAX_SAMPLES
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
                capped,
                retainedHandoffLod0Slots);
    }

    private static boolean overlapsActiveMacroSection(
            int sx,
            int sy,
            int sz,
            Set<Long> activeMacroShift0Sections,
            List<Integer> activeMacroSuperSlots,
            int[] slotSx,
            int[] slotSy,
            int[] slotSz,
            byte[] slotNodeShift) {
        if (activeMacroShift0Sections != null
                && activeMacroShift0Sections.contains(PackedNodeKey.packLod0(sx, sy, sz))) {
            return true;
        }
        if (activeMacroSuperSlots != null) {
            for (int i = 0, n = activeMacroSuperSlots.size(); i < n; i++) {
                int ms = activeMacroSuperSlots.get(i);
                int shift =
                        slotNodeShift != null && ms < slotNodeShift.length
                                ? (slotNodeShift[ms] & 0xFF)
                                : 0;
                int span = 1 << Math.clamp(shift, 0, 4);
                int mx = slotSx[ms];
                int my = slotSy[ms];
                int mz = slotSz[ms];
                if (sx >= mx
                        && sx < mx + span
                        && sy >= my
                        && sy < my + span
                        && sz >= mz
                        && sz < mz + span) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isRingMismatch(
            int sx,
            int sy,
            int sz,
            int actualLod,
            int nodeShift,
            double camX,
            double camY,
            double camZ,
            int maxAllowedLod,
            float[] ringRadii) {
        int capLod =
                maxAllowedLod >= 0
                        ? Math.min(maxAllowedLod, ringRadii.length - 1)
                        : (ringRadii.length - 1);
        if (actualLod <= 0 || actualLod > capLod) {
            return false;
        }
        double extent = 16.0 * (1 << Math.clamp(nodeShift, 0, 4));
        double minX = sx * 16.0;
        double minZ = sz * 16.0;
        double maxX = minX + extent;
        double maxZ = minZ + extent;
        double nearDx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
        double nearDz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
        // Match LodDesiredField nearest-box 2D XZ cylindrical ring distance so super-nodes &
        // high-altitude
        // flight (Y=400) never trigger false ring mismatches on valid nested-monotone tiles.
        double ringDist = Math.hypot(nearDx, nearDz);

        // If actualLod >= 2, its inner boundary is ringRadii[actualLod - 1].
        // Being strictly inside (innerRadius - margin) proves it failed to upgrade when flying
        // closer.
        if (actualLod >= 2 && (actualLod - 1) < ringRadii.length) {
            double innerBound = ringRadii[actualLod - 1] - RING_HYSTERESIS_MARGIN_BLOCKS;
            if (innerBound > 0.0 && ringDist < innerBound) {
                return true;
            }
        }
        // If a coarser allowed LOD exists above actualLod, its outer boundary is
        // ringRadii[actualLod]
        // (extended up to 1.25x for LodDesiredField's concave (delta_xz, delta_y) cliff refinement
        // reach).
        if (actualLod < capLod && actualLod < ringRadii.length) {
            double outerBound =
                    ringRadii[actualLod] * MAX_CONCAVE_DELTA_GAIN + RING_HYSTERESIS_MARGIN_BLOCKS;
            if (ringDist > outerBound) {
                return true;
            }
        }
        return false;
    }
}
