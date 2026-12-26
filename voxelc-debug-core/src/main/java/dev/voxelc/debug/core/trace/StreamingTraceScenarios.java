package dev.voxelc.debug.core.trace;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.SplittableRandom;

/**
 * Built-in deterministic {@code .vctrace} stress scenarios exercising VoxelC's real streaming,
 * residency, slab allocation, LightGrid pressure eviction, and frustum protection invariants.
 */
public final class StreamingTraceScenarios {

    public static final String HIGH_RD_FLIGHT = "high_rd_flight";
    public static final String YAW_OSCILLATION = "yaw_oscillation";
    public static final String LIGHT_GRID_PRESSURE = "light_grid_pressure";
    public static final String MIXED_LOD_CHURN = "mixed_lod_churn";

    private static final List<String> ALL_NAMES =
            List.of(HIGH_RD_FLIGHT, YAW_OSCILLATION, LIGHT_GRID_PRESSURE, MIXED_LOD_CHURN);

    private StreamingTraceScenarios() {}

    /** Returns all built-in scenario identifiers. */
    public static List<String> scenarioNames() {
        return ALL_NAMES;
    }

    /**
     * Generates a deterministic built-in {@link StreamingTrace} with optional RD/tick overrides.
     */
    public static StreamingTrace create(String name, int rdOverride, int ticksOverride, long seed) {
        String key = name == null ? HIGH_RD_FLIGHT : name.trim().toLowerCase(Locale.ROOT);
        return switch (key) {
            case HIGH_RD_FLIGHT ->
                    buildHighRdFlight(
                            rdOverride > 0 ? rdOverride : 16,
                            ticksOverride > 0 ? ticksOverride : 180,
                            seed);
            case YAW_OSCILLATION ->
                    buildYawOscillation(
                            rdOverride > 0 ? rdOverride : 12,
                            ticksOverride > 0 ? ticksOverride : 180,
                            seed);
            case LIGHT_GRID_PRESSURE ->
                    buildLightGridPressure(
                            rdOverride > 0 ? rdOverride : 16,
                            ticksOverride > 0 ? ticksOverride : 160,
                            seed);
            case MIXED_LOD_CHURN ->
                    buildMixedLodChurn(
                            rdOverride > 0 ? rdOverride : 12,
                            ticksOverride > 0 ? ticksOverride : 160,
                            seed);
            default ->
                    throw new IllegalArgumentException(
                            "Unknown scenario '"
                                    + name
                                    + "'. Supported: "
                                    + String.join(", ", ALL_NAMES));
        };
    }

    private static StreamingTrace buildHighRdFlight(int rd, int tickCount, long seed) {
        // Scaled 8GB-class pressure ratios so high-RD straight flight actively hits eviction & slab
        // churn
        StreamingTrace.TraceHeader header =
                new StreamingTrace.TraceHeader(
                        HIGH_RD_FLIGHT, seed, rd, 24, 2_621_440, 262_144, 6_144, 3_600, 6_144);
        return generateFlightTrace(header, tickCount, 24.0, 0.0, 0.30, false);
    }

    private static StreamingTrace buildYawOscillation(int rd, int tickCount, long seed) {
        StreamingTrace.TraceHeader header =
                new StreamingTrace.TraceHeader(
                        YAW_OSCILLATION, seed, rd, 20, 1_572_864, 131_072, 4_096, 2_200, 4_096);
        return generateFlightTrace(header, tickCount, 6.0, 140.0, 0.25, false);
    }

    private static StreamingTrace buildLightGridPressure(int rd, int tickCount, long seed) {
        // Tight LightGrid slot cap with low uniform-light fraction (10%) to stress progressive N+3
        // drainage
        StreamingTrace.TraceHeader header =
                new StreamingTrace.TraceHeader(
                        LIGHT_GRID_PRESSURE, seed, rd, 28, 2_097_152, 262_144, 6_144, 1_800, 6_144);
        return generateFlightTrace(header, tickCount, 18.0, 20.0, 0.10, false);
    }

    private static StreamingTrace buildMixedLodChurn(int rd, int tickCount, long seed) {
        StreamingTrace.TraceHeader header =
                new StreamingTrace.TraceHeader(
                        MIXED_LOD_CHURN, seed, rd, 24, 2_097_152, 131_072, 6_144, 3_200, 6_144);
        return generateFlightTrace(header, tickCount, 20.0, 35.0, 0.28, true);
    }

    private static StreamingTrace generateFlightTrace(
            StreamingTrace.TraceHeader header,
            int tickCount,
            double speedBlocksPerSec,
            double yawSweepDegPerSec,
            double uniformLightProb,
            boolean emitOuterLod1) {
        SplittableRandom rng = new SplittableRandom(header.seed());
        int rd = header.renderDistance();
        double dt = 1.0 / 30.0;
        double camX = 8.0;
        double camY = 96.0;
        double camZ = 8.0;
        double yawDeg = 0.0;

        Set<Long> loadedCols = new HashSet<>();
        List<StreamingTrace.TraceTick> ticks = new ArrayList<>(tickCount);

        for (int t = 0; t < tickCount; t++) {
            camZ -= speedBlocksPerSec * dt;
            double angVel = 0.0;
            if (yawSweepDegPerSec > 0.0) {
                double amplitudeDeg = 95.0;
                double omega = yawSweepDegPerSec / amplitudeDeg;
                double nextYaw = Math.sin(t * dt * omega) * amplitudeDeg;
                angVel = Math.abs(nextYaw - yawDeg) / dt;
                yawDeg = nextYaw;
            }
            double yawRad = Math.toRadians(yawDeg);
            float fwdX = (float) Math.sin(yawRad);
            float fwdZ = (float) -Math.cos(yawRad);

            int camCx = Math.floorDiv((int) Math.floor(camX), 16);
            int camCz = Math.floorDiv((int) Math.floor(camZ), 16);
            List<StreamingTrace.TraceEvent> events = new ArrayList<>();

            // Load missing columns within RD (bounded burst per tick to mirror realistic server
            // streaming)
            int loadBudget = t == 0 ? 120 : 28;
            loadNewColumns(
                    loadedCols,
                    events,
                    rng,
                    camCx,
                    camCz,
                    rd,
                    loadBudget,
                    uniformLightProb,
                    emitOuterLod1);
            unloadFarColumns(loadedCols, events, camCx, camCz, rd + 2);

            // Inject periodic block-edit / lighting churn near camera
            if (t > 10 && (t % 5 == 0)) {
                int esx = camCx + rng.nextInt(-3, 4);
                int esz = camCz + rng.nextInt(-3, 4);
                int esy = rng.nextInt(1, 5);
                int vq = rng.nextInt(180, 1_400);
                int gq = rng.nextInt(16, 180);
                events.add(
                        StreamingTrace.TraceEvent.sectionDirty(esx, esy, esz, vq, gq, false, 0, 0));
            }

            ticks.add(
                    new StreamingTrace.TraceTick(
                            t, camX, camY, camZ, fwdX, -0.08f, fwdZ, angVel, dt, events));
        }
        return new StreamingTrace(header, ticks);
    }

    private static void loadNewColumns(
            Set<Long> loadedCols,
            List<StreamingTrace.TraceEvent> events,
            SplittableRandom rng,
            int camCx,
            int camCz,
            int rd,
            int loadBudget,
            double uniformLightProb,
            boolean emitOuterLod1) {
        int loaded = 0;
        for (int r = 0; r <= rd && loaded < loadBudget; r++) {
            for (int dx = -r; dx <= r && loaded < loadBudget; dx++) {
                for (int dz = -r; dz <= r && loaded < loadBudget; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                        continue;
                    }
                    if (dx * dx + dz * dz > rd * rd) {
                        continue;
                    }
                    int cx = camCx + dx;
                    int cz = camCz + dz;
                    long colKey = packCol(cx, cz);
                    if (!loadedCols.add(colKey)) {
                        continue;
                    }
                    int topSy = 4 + rng.nextInt(3);
                    events.add(StreamingTrace.TraceEvent.chunkLoad(cx, cz, 0, topSy, topSy));
                    boolean outerLod1 = emitOuterLod1 && r > (rd * 2) / 3;
                    int lod = outerLod1 ? 1 : 0;
                    for (int sy = 0; sy <= topSy; sy++) {
                        boolean surface = sy >= topSy - 1;
                        boolean uniform = rng.nextDouble() < uniformLightProb && !surface;
                        int vq = surface ? rng.nextInt(320, 1_850) : rng.nextInt(48, 520);
                        int gq =
                                outerLod1
                                        ? 0
                                        : (surface ? rng.nextInt(12, 220) : rng.nextInt(0, 48));
                        events.add(
                                StreamingTrace.TraceEvent.sectionDirty(
                                        cx, sy, cz, vq, gq, uniform, lod, 0));
                    }
                    loaded++;
                }
            }
        }
    }

    private static void unloadFarColumns(
            Set<Long> loadedCols,
            List<StreamingTrace.TraceEvent> events,
            int camCx,
            int camCz,
            int maxDist) {
        var it = loadedCols.iterator();
        while (it.hasNext()) {
            long packed = it.next();
            int cx = unpackColX(packed);
            int cz = unpackColZ(packed);
            if (Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz)) > maxDist) {
                it.remove();
                events.add(StreamingTrace.TraceEvent.chunkUnload(cx, cz, 0, 7));
            }
        }
    }

    private static long packCol(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFF_FFFFL);
    }

    private static int unpackColX(long packed) {
        return (int) (packed >> 32);
    }

    private static int unpackColZ(long packed) {
        return (int) packed;
    }
}
