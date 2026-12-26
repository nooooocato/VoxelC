package dev.voxelc.adapter.world;

import java.util.Arrays;
import java.util.function.LongSupplier;

/**
 * Pure stateless-policy cursor planner for proactive in-{@code RD} {@code LOD 1} archival.
 *
 * <p>Preserves two-stage priority so active flight never hits unbaked {@code RD}-edge moats while
 * settled/calm worlds backfill the entire interior {@code [0 .. outerRingMinCheb - 1]} radially
 * outward from the player's own chunk {@code (0, 0)}, preventing hollow square donut holes in
 * persisted {@code .vclod5} caches on subsequent world joins.
 */
final class ProactiveColumnArchivePlanner {

    enum ProbeOutcome {
        ALREADY_BACKED,
        SUBMITTED,
        SKIPPED_NOT_READY,
        UNLOADED_REGION_WARMED
    }

    @FunctionalInterface
    interface ColumnProbe {
        ProbeOutcome probe(int cx, int cz, boolean allowRegionWarm);
    }

    private int outerRimCursor;
    private int interiorCursor;
    private int cachedInteriorRadius = -1;
    private long[] cachedInteriorOffsets = new long[0];

    void reset() {
        outerRimCursor = 0;
        interiorCursor = 0;
    }

    /**
     * Runs one bounded proactive archive sweep:
     *
     * <ol>
     *   <li>Phase A: outer {@code RD} rim {@code [outerRingMinCheb .. maxRingCheb]} (anti-moat
     *       priority).
     *   <li>Phase B: when {@code allowInteriorBackfill} is {@code true} and budget remains,
     *       interior {@code [0 .. outerRingMinCheb - 1]} radially outward from {@code (camCx,
     *       camCz)}.
     * </ol>
     */
    int runProactiveSweep(
            int camCx,
            int camCz,
            int outerRingMinCheb,
            int maxRingCheb,
            boolean allowInteriorBackfill,
            int maxProbesPerPhase,
            int maxColumnsToSubmit,
            int maxRegionWarms,
            LongSupplier nanoClock,
            long startNanos,
            long budgetNanos,
            ColumnProbe probe) {
        if (maxColumnsToSubmit <= 0
                || maxProbesPerPhase <= 0
                || maxRingCheb < 0
                || budgetNanos <= 0L
                || probe == null) {
            return 0;
        }
        int clampedMinRim = Math.clamp(outerRingMinCheb, 0, maxRingCheb);
        int submitted = 0;
        int regionWarms = 0;

        // Phase A: Outer RD rim [clampedMinRim .. maxRingCheb]
        int ringSpan = maxRingCheb - clampedMinRim + 1;
        for (int p = 0; p < maxProbesPerPhase && submitted < maxColumnsToSubmit; p++) {
            if ((nanoClock.getAsLong() - startNanos) >= budgetNanos) {
                return submitted;
            }
            int cursor = outerRimCursor++;
            int r = clampedMinRim + Math.floorMod(cursor, ringSpan);
            int dx;
            int dz;
            if (r == 0) {
                dx = 0;
                dz = 0;
            } else {
                int perimeter = 8 * r;
                int idx = Math.floorMod(cursor / ringSpan, perimeter);
                int side = idx / (2 * r);
                int off = (idx % (2 * r)) - r;
                switch (side) {
                    case 0 -> {
                        dx = off;
                        dz = -r;
                    }
                    case 1 -> {
                        dx = r;
                        dz = off;
                    }
                    case 2 -> {
                        dx = -off;
                        dz = r;
                    }
                    default -> {
                        dx = -r;
                        dz = -off;
                    }
                }
            }
            ProbeOutcome outcome =
                    probe.probe(camCx + dx, camCz + dz, regionWarms < maxRegionWarms);
            if (outcome == ProbeOutcome.SUBMITTED) {
                submitted++;
            } else if (outcome == ProbeOutcome.UNLOADED_REGION_WARMED) {
                regionWarms++;
            }
        }

        // Phase B: Calm/idle radial interior backfill [0 .. clampedMinRim - 1] starting at player
        // chunk (0, 0).
        int interiorMaxRadius = clampedMinRim - 1;
        if (!allowInteriorBackfill || interiorMaxRadius < 0 || submitted >= maxColumnsToSubmit) {
            return submitted;
        }
        long[] offsets = ensureInteriorRadialOffsets(interiorMaxRadius);
        int totalInterior = offsets.length;
        int interiorProbes = Math.min(maxProbesPerPhase, totalInterior);
        for (int p = 0; p < interiorProbes && submitted < maxColumnsToSubmit; p++) {
            if ((nanoClock.getAsLong() - startNanos) >= budgetNanos) {
                break;
            }
            int idx = Math.floorMod(interiorCursor++, totalInterior);
            long packed = offsets[idx];
            int dx = unpackRadialDx(packed, interiorMaxRadius);
            int dz = unpackRadialDz(packed, interiorMaxRadius);
            ProbeOutcome outcome =
                    probe.probe(camCx + dx, camCz + dz, regionWarms < maxRegionWarms);
            if (outcome == ProbeOutcome.SUBMITTED) {
                submitted++;
            } else if (outcome == ProbeOutcome.UNLOADED_REGION_WARMED) {
                regionWarms++;
            }
        }
        return submitted;
    }

    private long[] ensureInteriorRadialOffsets(int radius) {
        if (cachedInteriorRadius != radius) {
            cachedInteriorOffsets = buildRadialOffsets(radius);
            cachedInteriorRadius = radius;
            interiorCursor = 0;
        }
        return cachedInteriorOffsets;
    }

    /**
     * Builds camera-centered {@code (dx, dz)} offsets in {@code [-radiusChunks..radiusChunks]^2}
     * sorted radially outward by ascending Euclidean squared distance so seeding and interior
     * backfill expand as a true radial star-burst.
     */
    static long[] buildRadialOffsets(int radiusChunks) {
        int r = Math.max(0, radiusChunks);
        int side = (2 * r) + 1;
        long[] packed = new long[side * side];
        int idx = 0;
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                long distSq = (long) dx * dx + (long) dz * dz;
                packed[idx++] = (distSq << 32) | ((long) (dx + r) << 16) | (dz + r);
            }
        }
        Arrays.sort(packed);
        return packed;
    }

    static int unpackRadialDx(long packed, int radiusChunks) {
        return ((int) ((packed >>> 16) & 0xFFFFL)) - radiusChunks;
    }

    static int unpackRadialDz(long packed, int radiusChunks) {
        return ((int) (packed & 0xFFFFL)) - radiusChunks;
    }
}
