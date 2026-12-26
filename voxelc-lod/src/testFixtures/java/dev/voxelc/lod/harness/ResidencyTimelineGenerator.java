package dev.voxelc.lod.harness;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

/**
 * Deterministic PRNG + pure-JDK trace-record timeline generator for {@link ResidencyFuzzOracle}.
 *
 * <p>Exercises all 7 required {@code T-1 FR-1} residency stressors across {@code >= 10,000} frames:
 *
 * <ol>
 *   <li>Sustained {@code 40 m/s} straight and curved flight;
 *   <li>Immediate {@code 180°} sharp camera turnarounds;
 *   <li>Out-of-order asynchronous 3D {@code L0} subchunk arrivals and unloads;
 *   <li>{@code EMPTY_RESIDENT} demolitions (mining occupied chunks to air);
 *   <li>Dynamic {@code RD 2..32} runtime sweeps;
 *   <li>Dimension switches ({@code worldEpoch} increments);
 *   <li>Forced {@code FAILED_CAPACITY} pressure bursts with {@code N+3} quarantine drainage.
 * </ol>
 */
public final class ResidencyTimelineGenerator {

    /** Standard 10,000-frame soak length. */
    public static final int DEFAULT_SOAK_FRAMES = 10_000;

    private static final double DT_SECONDS = 1.0 / 60.0;
    private static final double FLIGHT_SPEED_MPS = 40.0;
    private static final int SURFACE_SECTION_Y = 4;

    /** Pure-JDK trace tick input (populated from {@code .vctrace} or synthetic callers). */
    public record TraceTickInput(
            long frameIndex,
            double camX,
            double camY,
            double camZ,
            float yawDeg,
            float pitchDeg,
            int renderDistanceChunks,
            long[] arrivedL0Sections,
            long[] unloadedL0Sections) {}

    private ResidencyTimelineGenerator() {}

    /** Generates a deterministic {@value #DEFAULT_SOAK_FRAMES}-frame multi-stressor timeline. */
    public static List<TimelineFrame> generateStandardSoak(long seed) {
        return generate(seed, DEFAULT_SOAK_FRAMES, 8);
    }

    /**
     * Generates {@code frameCount} deterministic stressor frames covering {@code 40 m/s} flight,
     * {@code 180°} turnarounds, out-of-order async {@code L0} arrivals, {@code EMPTY_RESIDENT}
     * demolitions, {@code RD 2..32} sweeps, dimension switches, and forced capacity bursts.
     */
    public static List<TimelineFrame> generate(
            long seed, int frameCount, int horizonCheckRadiusChunks) {
        if (frameCount <= 0) {
            throw new IllegalArgumentException("frameCount must be > 0: " + frameCount);
        }
        int auditRadius = Math.clamp(horizonCheckRadiusChunks, 2, 16);
        SplittableRandom rng = new SplittableRandom(seed);
        List<TimelineFrame> frames = new ArrayList<>(frameCount);

        double camX = 8.0;
        double camY = 96.0;
        double camZ = 8.0;
        float yawDeg = 0.0f;
        float pitchDeg = 12.0f;
        long worldEpoch = 1L;
        int rd = 8;

        Set<Long> liveL0 = new HashSet<>();
        Map<Long, Integer> pendingOutOfOrder = new HashMap<>();
        Set<Long> demolishedCols = new HashSet<>();
        List<Long> arrivedList = new ArrayList<>(32);
        List<Long> unloadedList = new ArrayList<>(32);
        List<Long> demolishedThisFrame = new ArrayList<>(4);

        for (int f = 0; f < frameCount; f++) {
            boolean dimSwitch = (f > 0 && (f % 2_500 == 0));
            if (dimSwitch) {
                worldEpoch++;
                liveL0.clear();
                pendingOutOfOrder.clear();
                demolishedCols.clear();
                camX = (worldEpoch * 512.0) + 8.0;
                camZ = (worldEpoch * 512.0) + 8.0;
                yawDeg = 0.0f;
            }

            // RD 2..32 dynamic sweeps every 400 frames
            int rdPhase = (f / 400) % 6;
            rd =
                    switch (rdPhase) {
                        case 0 -> 8;
                        case 1 -> 16;
                        case 2 -> 32;
                        case 3 -> 2;
                        case 4 -> 12;
                        default -> 24;
                    };

            // 180-degree turnaround triggers every 750 frames; curved + straight 40 m/s flight
            // otherwise
            if (f > 0 && (f % 750 == 0)) {
                yawDeg = (yawDeg + 180.0f) % 360.0f;
            } else if ((f / 300) % 2 == 1) {
                yawDeg = (float) ((yawDeg + 0.6) % 360.0);
            }
            double rad = Math.toRadians(yawDeg);
            camX += -Math.sin(rad) * FLIGHT_SPEED_MPS * DT_SECONDS;
            camZ += Math.cos(rad) * FLIGHT_SPEED_MPS * DT_SECONDS;

            int camCx = Math.floorDiv((int) Math.floor(camX), 16);
            int camCz = Math.floorDiv((int) Math.floor(camZ), 16);

            arrivedList.clear();
            unloadedList.clear();
            demolishedThisFrame.clear();

            // Queue async out-of-order L0 arrivals inside min(rd, auditRadius)
            int activeRd = Math.min(rd, auditRadius);
            for (int dz = -activeRd; dz <= activeRd; dz++) {
                for (int dx = -activeRd; dx <= activeRd; dx++) {
                    int cx = camCx + dx;
                    int cz = camCz + dz;
                    long key = PackedNodeKey.packLod0(cx, SURFACE_SECTION_Y, cz);
                    long colKey = TimelineFrame.packColumnKey(cx, cz);
                    if (!demolishedCols.contains(colKey)
                            && !liveL0.contains(key)
                            && !pendingOutOfOrder.containsKey(key)) {
                        int delay = rng.nextInt(1, 7);
                        pendingOutOfOrder.put(key, f + delay);
                    }
                }
            }
            var pendIt = pendingOutOfOrder.entrySet().iterator();
            while (pendIt.hasNext() && arrivedList.size() < 24) {
                var e = pendIt.next();
                if (e.getValue() <= f) {
                    long key = e.getKey();
                    pendIt.remove();
                    long colKey =
                            TimelineFrame.packColumnKey(
                                    PackedNodeKey.originSectionX(key),
                                    PackedNodeKey.originSectionZ(key));
                    if (!demolishedCols.contains(colKey) && liveL0.add(key)) {
                        arrivedList.add(key);
                    }
                }
            }

            // Unload far L0 sections outside activeRd + 2
            var liveIt = liveL0.iterator();
            while (liveIt.hasNext() && unloadedList.size() < 24) {
                long key = liveIt.next();
                int cx = PackedNodeKey.originSectionX(key);
                int cz = PackedNodeKey.originSectionZ(key);
                if (Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz)) > activeRd + 2) {
                    liveIt.remove();
                    unloadedList.add(key);
                }
            }

            // Periodic EMPTY_RESIDENT demolition near camera (every 120 frames)
            if (f > 20 && (f % 120 == 0)) {
                int dcx = camCx + rng.nextInt(-1, 2);
                int dcz = camCz + rng.nextInt(-1, 2);
                long colKey = TimelineFrame.packColumnKey(dcx, dcz);
                if (demolishedCols.add(colKey)) {
                    demolishedThisFrame.add(colKey);
                    long l0Key = PackedNodeKey.packLod0(dcx, SURFACE_SECTION_Y, dcz);
                    if (liveL0.remove(l0Key)) {
                        unloadedList.add(l0Key);
                    }
                }
            }

            // Required non-demolished horizon columns within auditRadius
            long[] requiredCols = collectRequiredColumns(camCx, camCz, auditRadius, demolishedCols);
            boolean capacityBurst = (f >= 600 && (f % 1_000) < 12);

            frames.add(
                    new TimelineFrame(
                            f,
                            worldEpoch,
                            dimSwitch,
                            camX,
                            camY,
                            camZ,
                            yawDeg,
                            pitchDeg,
                            rd,
                            toLongArray(arrivedList),
                            toLongArray(unloadedList),
                            toLongArray(demolishedThisFrame),
                            requiredCols,
                            capacityBurst));
        }
        return List.copyOf(frames);
    }

    /**
     * Converts {@code .vctrace}-derived {@link TraceTickInput} records into {@link TimelineFrame}s.
     */
    public static List<TimelineFrame> fromTraceTicks(
            List<TraceTickInput> ticks, int horizonCheckRadiusChunks) {
        if (ticks == null || ticks.isEmpty()) {
            return List.of();
        }
        int auditRadius = Math.clamp(horizonCheckRadiusChunks, 2, 16);
        Set<Long> emptySet = Set.of();
        List<TimelineFrame> frames = new ArrayList<>(ticks.size());
        for (int i = 0; i < ticks.size(); i++) {
            TraceTickInput t = ticks.get(i);
            int camCx = Math.floorDiv((int) Math.floor(t.camX()), 16);
            int camCz = Math.floorDiv((int) Math.floor(t.camZ()), 16);
            long[] reqCols = collectRequiredColumns(camCx, camCz, auditRadius, emptySet);
            frames.add(
                    new TimelineFrame(
                            t.frameIndex(),
                            1L,
                            i == 0,
                            t.camX(),
                            t.camY(),
                            t.camZ(),
                            t.yawDeg(),
                            t.pitchDeg(),
                            t.renderDistanceChunks(),
                            t.arrivedL0Sections(),
                            t.unloadedL0Sections(),
                            new long[0],
                            reqCols,
                            false));
        }
        return List.copyOf(frames);
    }

    private static long[] collectRequiredColumns(
            int camCx, int camCz, int radius, Set<Long> demolishedCols) {
        int side = (radius * 2) + 1;
        long[] tmp = new long[side * side];
        int w = 0;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                int cx = camCx + dx;
                int cz = camCz + dz;
                long colKey = TimelineFrame.packColumnKey(cx, cz);
                if (!demolishedCols.contains(colKey)) {
                    tmp[w++] = colKey;
                }
            }
        }
        if (w == tmp.length) {
            return tmp;
        }
        long[] out = new long[w];
        System.arraycopy(tmp, 0, out, 0, w);
        return out;
    }

    private static long[] toLongArray(List<Long> list) {
        if (list.isEmpty()) {
            return new long[0];
        }
        long[] arr = new long[list.size()];
        for (int i = 0; i < list.size(); i++) {
            arr[i] = list.get(i);
        }
        return arr;
    }
}
