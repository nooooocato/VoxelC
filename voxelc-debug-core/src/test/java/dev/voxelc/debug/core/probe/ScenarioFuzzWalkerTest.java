package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntFunction;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Strict Red-First L0 TDD suite for seeded exploratory fuzzing ({@code
 * tools/ScenarioFuzzWalker.java}, {@code fuzz-walk} step + {@code --seed <N>}) and failure-only
 * Debug View capture ({@code debugViewOnFail} / {@code --debug-view-on-fail}) in {@code
 * tools/ScenarioRunnerCommand.java}.
 */
final class ScenarioFuzzWalkerTest {

    @TempDir static Path compiledDir;

    private static Path repoRoot;
    private static URLClassLoader toolLoader;
    private static Method cliRunMethod;
    private static Method miniJsonParse;

    private static Class<?> segmentPlanClass;
    private static Class<?> poseWaypointClass;
    private static Constructor<?> fuzzConfigCtor;
    private static Method planTrajectoryMethod;

    private static Method segIndex;
    private static Method segYaw;
    private static Method segPitch;
    private static Method segSpeed;
    private static Method segReversal;
    private static Method segTeleported;
    private static Method segWaypoints;

    private static Method wpX;
    private static Method wpY;
    private static Method wpZ;
    private static Method wpYaw;
    private static Method wpPitch;
    private static Method wpTeleport;

    @BeforeAll
    static void compileToolSuiteWithFuzzWalker() throws Exception {
        repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot, "Could not locate repository root");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK javac compiler must be available");

        ByteArrayOutputStream diagOut = new ByteArrayOutputStream();
        int rc =
                compiler.run(
                        null,
                        null,
                        diagOut,
                        "-sourcepath",
                        repoRoot.resolve("tools").toAbsolutePath().toString(),
                        "-d",
                        compiledDir.toString(),
                        repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                        repoRoot.resolve("tools/CliSupport.java").toString(),
                        repoRoot.resolve("tools/HotEvalCommand.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveEvaluator.java").toString(),
                        repoRoot.resolve("tools/ScenarioRunnerCommand.java").toString(),
                        repoRoot.resolve("tools/ScenarioFuzzWalker.java").toString());
        assertEquals(
                0,
                rc,
                "tools/*.java (including ScenarioFuzzWalker.java) must compile cleanly:\n"
                        + diagOut.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        ScenarioFuzzWalkerTest.class.getClassLoader());
        Class<?> cliClass = Class.forName("VoxelCDebugCli", true, toolLoader);
        cliRunMethod =
                cliClass.getMethod("run", String[].class, PrintStream.class, PrintStream.class);

        Class<?> miniJsonClass = Class.forName("CliSupport$MiniJson", true, toolLoader);
        miniJsonParse = miniJsonClass.getDeclaredMethod("parse", String.class);
        miniJsonParse.setAccessible(true);

        Class<?> walkerClass = Class.forName("ScenarioFuzzWalker", true, toolLoader);
        Class<?> fuzzConfigClass = Class.forName("ScenarioFuzzWalker$FuzzConfig", true, toolLoader);
        segmentPlanClass = Class.forName("ScenarioFuzzWalker$SegmentPlan", true, toolLoader);
        poseWaypointClass = Class.forName("ScenarioFuzzWalker$PoseWaypoint", true, toolLoader);

        assertTrue(fuzzConfigClass.isRecord(), "ScenarioFuzzWalker.FuzzConfig must be a record");
        assertTrue(segmentPlanClass.isRecord(), "ScenarioFuzzWalker.SegmentPlan must be a record");
        assertTrue(
                poseWaypointClass.isRecord(), "ScenarioFuzzWalker.PoseWaypoint must be a record");

        fuzzConfigCtor =
                fuzzConfigClass.getConstructor(
                        long.class,
                        int.class,
                        double.class,
                        long.class,
                        double.class,
                        double.class,
                        double.class,
                        double.class,
                        double.class,
                        double.class,
                        double.class,
                        int.class);
        planTrajectoryMethod =
                walkerClass.getMethod(
                        "planTrajectory",
                        double.class,
                        double.class,
                        double.class,
                        fuzzConfigClass);

        segIndex = segmentPlanClass.getMethod("index");
        segYaw = segmentPlanClass.getMethod("yaw");
        segPitch = segmentPlanClass.getMethod("pitch");
        segSpeed = segmentPlanClass.getMethod("speed");
        segReversal = segmentPlanClass.getMethod("reversal");
        segTeleported = segmentPlanClass.getMethod("teleported");
        segWaypoints = segmentPlanClass.getMethod("waypoints");

        wpX = poseWaypointClass.getMethod("x");
        wpY = poseWaypointClass.getMethod("y");
        wpZ = poseWaypointClass.getMethod("z");
        wpYaw = poseWaypointClass.getMethod("yaw");
        wpPitch = poseWaypointClass.getMethod("pitch");
        wpTeleport = poseWaypointClass.getMethod("teleport");
    }

    @AfterAll
    static void closeToolLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    // -------------------------------------------------------------------------
    // 1. Pure trajectory determinism, seed distinctness, and geometric bounds
    // -------------------------------------------------------------------------

    @Test
    void planTrajectoryIsDeterministicForSameSeedDistinctAcrossSeedsAndRespectsBounds()
            throws Exception {
        double startX = 120.5;
        double startY = 140.0;
        double startZ = -85.25;
        double minY = 96.0;
        double maxY = 168.0;
        double maxRadius = 240.0;
        int segments = 8;
        double segmentSeconds = 0.25;
        long stepMs = 50L;
        int expectedWaypoints = Math.max(1, (int) Math.round((segmentSeconds * 1000.0) / stepMs));

        long[] seeds = {0L, 42L, 777L, 123_456_789L, -99_999L};
        Map<Long, List<?>> plansBySeed = new LinkedHashMap<>();

        for (long seed : seeds) {
            Object cfg =
                    newFuzzConfig(
                            seed,
                            segments,
                            segmentSeconds,
                            stepMs,
                            15.0,
                            45.0,
                            minY,
                            maxY,
                            maxRadius,
                            0.35,
                            0.20,
                            2);
            List<?> rawA = invokePlanTrajectory(startX, startY, startZ, cfg);
            List<?> rawB = invokePlanTrajectory(startX, startY, startZ, cfg);
            assertEquals(
                    rawA,
                    rawB,
                    "Identical (start, cfg) must produce identical trajectories for seed=" + seed);
            plansBySeed.put(seed, rawA);

            List<SegmentView> segs = toSegmentViews(rawA);
            assertEquals(segments, segs.size(), "Segment count mismatch for seed=" + seed);
            for (int i = 0; i < segs.size(); i++) {
                SegmentView seg = segs.get(i);
                assertEquals(i, seg.index(), "Segment index mismatch");
                assertTrue(
                        seg.speed() >= 15.0 - 1e-9 && seg.speed() <= 45.0 + 1e-9,
                        "Segment speed out of [15,45]: " + seg.speed());
                assertAngleBounds(seg.yaw(), seg.pitch(), "seed=" + seed + " seg=" + i);
                assertEquals(
                        expectedWaypoints,
                        seg.waypoints().size(),
                        "Waypoint count mismatch for seed=" + seed + " seg=" + i);
                for (WaypointView wp : seg.waypoints()) {
                    assertWaypointBounds(
                            wp,
                            startX,
                            startZ,
                            minY,
                            maxY,
                            maxRadius,
                            "seed=" + seed + " seg=" + i);
                }
            }
        }

        for (int a = 0; a < seeds.length; a++) {
            for (int b = a + 1; b < seeds.length; b++) {
                assertNotEquals(
                        plansBySeed.get(seeds[a]),
                        plansBySeed.get(seeds[b]),
                        "Distinct seeds must yield distinct trajectories: "
                                + seeds[a]
                                + " vs "
                                + seeds[b]);
            }
        }

        // Tight tether overshoot stress + 1-waypoint lower clamp check
        Object tightCfg =
                newFuzzConfig(31_415L, 6, 2.0, 100L, 40.0, 60.0, 110.0, 130.0, 55.0, 0.0, 0.0, 3);
        List<SegmentView> tightSegs =
                toSegmentViews(invokePlanTrajectory(startX, 120.0, startZ, tightCfg));
        assertEquals(6, tightSegs.size());
        for (SegmentView seg : tightSegs) {
            assertEquals(20, seg.waypoints().size());
            for (WaypointView wp : seg.waypoints()) {
                assertWaypointBounds(
                        wp, startX, startZ, 110.0, 130.0, 55.0, "tight seg=" + seg.index());
            }
        }

        Object minWpCfg =
                newFuzzConfig(99L, 3, 0.01, 100L, 10.0, 20.0, 100.0, 150.0, 100.0, 0.0, 0.0, 1);
        List<SegmentView> minWpSegs =
                toSegmentViews(invokePlanTrajectory(0.0, 125.0, 0.0, minWpCfg));
        assertEquals(3, minWpSegs.size());
        for (SegmentView seg : minWpSegs) {
            assertEquals(1, seg.waypoints().size(), "Waypoint count must clamp to at least 1");
            assertWaypointBounds(
                    seg.waypoints().getFirst(), 0.0, 0.0, 100.0, 150.0, 100.0, "minWp");
        }
    }

    // -------------------------------------------------------------------------
    // 2. Forced reversals (180 +/- 25 deg) and forced teleports (>= 48m within tether)
    // -------------------------------------------------------------------------

    @Test
    void planTrajectoryHonorsForcedReversalsAndTeleportsWithinTether() throws Exception {
        // Part A: reversalChance = 1.0, teleportChance = 0.0
        for (long seed : new long[] {17L, 404L, 9001L}) {
            Object revCfg =
                    newFuzzConfig(seed, 8, 0.5, 50L, 20.0, 35.0, 100.0, 160.0, 300.0, 1.0, 0.0, 2);
            List<SegmentView> segs = toSegmentViews(invokePlanTrajectory(0.0, 130.0, 0.0, revCfg));
            assertEquals(8, segs.size());
            for (int k = 0; k < segs.size(); k++) {
                SegmentView seg = segs.get(k);
                assertFalse(
                        seg.teleported(), "teleportChance=0.0 must never teleport (seg=" + k + ")");
                assertEquals(10, seg.waypoints().size());
                if (k >= 1) {
                    assertTrue(
                            seg.reversal(),
                            "reversalChance=1.0 must set reversal=true on seg=" + k);
                    double oppositeYaw = (segs.get(k - 1).yaw() + 180.0) % 360.0;
                    double deltaDeg = angularDistanceDeg(seg.yaw(), oppositeYaw);
                    assertTrue(
                            deltaDeg <= 25.0 + 1e-6,
                            String.format(
                                    Locale.ROOT,
                                    "Forced reversal on seed=%d seg=%d expected yaw within 180+/-25 deg of %.2f (target=%.2f), got %.2f (diff=%.2f)",
                                    seed,
                                    k,
                                    segs.get(k - 1).yaw(),
                                    oppositeYaw,
                                    seg.yaw(),
                                    deltaDeg));
                }
                for (WaypointView wp : seg.waypoints()) {
                    assertFalse(
                            wp.teleport(),
                            "Non-teleported segment waypoint must have teleport=false");
                    assertWaypointBounds(
                            wp, 0.0, 0.0, 100.0, 160.0, 300.0, "rev seed=" + seed + " seg=" + k);
                }
            }
        }

        // Part B: teleportChance = 1.0, reversalChance = 0.0
        double startX = -50.0;
        double startY = 128.0;
        double startZ = 75.0;
        double maxRadius = 180.0;
        for (long seed : new long[] {101L, 202L, 303L}) {
            Object tpCfg =
                    newFuzzConfig(
                            seed, 8, 0.2, 50L, 10.0, 25.0, 90.0, 170.0, maxRadius, 0.0, 1.0, 2);
            List<SegmentView> segs =
                    toSegmentViews(invokePlanTrajectory(startX, startY, startZ, tpCfg));
            assertEquals(8, segs.size());
            double prevX = startX;
            double prevZ = startZ;
            for (int k = 0; k < segs.size(); k++) {
                SegmentView seg = segs.get(k);
                assertTrue(
                        seg.teleported(),
                        "teleportChance=1.0 must set teleported=true on seg=" + k);
                assertEquals(4, seg.waypoints().size());
                WaypointView first = seg.waypoints().getFirst();
                assertTrue(
                        first.teleport(),
                        "First waypoint of teleported segment must have teleport=true");
                double jumpDist = Math.hypot(first.x() - prevX, first.z() - prevZ);
                assertTrue(
                        jumpDist >= 48.0 - 1e-6,
                        String.format(
                                Locale.ROOT,
                                "Teleport on seed=%d seg=%d must jump >=48.0m horizontally, got %.3fm",
                                seed,
                                k,
                                jumpDist));
                for (int j = 1; j < seg.waypoints().size(); j++) {
                    assertFalse(
                            seg.waypoints().get(j).teleport(),
                            "Subsequent waypoints after teleport landing must have teleport=false");
                }
                for (WaypointView wp : seg.waypoints()) {
                    assertWaypointBounds(
                            wp,
                            startX,
                            startZ,
                            90.0,
                            170.0,
                            maxRadius,
                            "tp seed=" + seed + " seg=" + k);
                }
                WaypointView last = seg.waypoints().getLast();
                prevX = last.x();
                prevZ = last.z();
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. End-to-end fuzz-walk: CLI --seed override, exact repeatability, cadence
    // -------------------------------------------------------------------------

    @Test
    void fuzzWalkExecutesEndToEndWithCliSeedOverrideExactRepeatabilityAndCheckpointCadence(
            @TempDir Path tempDir) throws Exception {
        try (FuzzHttpMock h = new FuzzHttpMock()) {
            String spec5Seg =
                    buildFuzzWalkScenario(
                            "fuzz_e2e",
                            "fuzz_main",
                            111L,
                            5,
                            0.02,
                            5,
                            2,
                            84,
                            true,
                            List.of("zeroArenaPause", "zeroLod0Evict", "zeroUploadFail", "zeroVvl"),
                            List.of(
                                    "zeroHoles",
                                    "zeroInsideRdMacro",
                                    "zeroBlackSections",
                                    "zeroMissingColumns",
                                    "maxActiveLod",
                                    "zeroStaleLod0",
                                    "zeroMixedLod",
                                    "zeroInsideRdEvicted"));

            // Run #1 with CLI --seed 777 (must override JSON seed 111)
            CliResult run1 = runScenario(tempDir, h.port(), spec5Seg, "--seed", "777");
            assertEquals(
                    0,
                    run1.rc(),
                    "fuzz-walk --seed 777 must pass; stderr="
                            + run1.stderr()
                            + " out="
                            + run1.stdout());
            Map<String, Object> rep1 = asMap(parseJson(run1.stdout()));
            assertEquals(Boolean.TRUE, rep1.get("passed"));
            Map<String, Object> step1 = asMap(asList(rep1.get("steps")).getFirst());
            assertEquals("fuzz-walk", step1.get("action"));
            assertEquals(
                    777L,
                    num(step1.get("seed")).longValue(),
                    "CLI --seed 777 must override JSON seed 111");
            assertTrue(
                    String.valueOf(step1.get("summary")).contains("seed=777"),
                    "Step summary must include seed=777, got: " + step1.get("summary"));

            List<String> poses777Run1 = List.copyOf(h.posts("/api/automation/pose"));
            assertEquals(20, poses777Run1.size(), "5 segments * 4 waypoints must post 20 poses");
            assertEquals(
                    List.of(8, 16, 20),
                    List.copyOf(h.auditAtPoseCount),
                    "segments=5, auditEverySegments=2 must run 3 checkpoint audits at segments 1 (pose 8), 3 (pose 16), 4 (pose 20)");
            for (String poseJson : poses777Run1) {
                Map<String, Object> p = asMap(parseJson(poseJson));
                double px = num(p.get("x")).doubleValue();
                double py = num(p.get("y")).doubleValue();
                double pz = num(p.get("z")).doubleValue();
                double pyaw = num(p.get("yaw")).doubleValue();
                double ppitch = num(p.get("pitch")).doubleValue();
                assertTrue(
                        py >= 96.0 - 1e-2 && py <= 164.0 + 1e-2,
                        "Posted pose Y out of bounds: " + poseJson);
                assertTrue(
                        Math.hypot(px - 0.5, pz - 0.5) <= 200.0 + 1e-1,
                        "Posted pose radius out of bounds: " + poseJson);
                assertTrue(
                        Double.isFinite(pyaw) && pyaw >= 0.0 && pyaw <= 360.0,
                        "Posted pose yaw out of bounds: " + poseJson);
                assertTrue(
                        Double.isFinite(ppitch) && ppitch >= -25.0 - 1e-2 && ppitch <= 55.0 + 1e-2,
                        "Posted pose pitch out of bounds: " + poseJson);
            }

            // Run #2 with same --seed 777 must produce byte-identical pose sequence
            h.reset();
            CliResult run2 = runScenario(tempDir, h.port(), spec5Seg, "--seed", "777");
            assertEquals(0, run2.rc(), "Second --seed 777 run must pass; out=" + run2.stdout());
            List<String> poses777Run2 = List.copyOf(h.posts("/api/automation/pose"));
            assertEquals(
                    poses777Run1,
                    poses777Run2,
                    "Same --seed 777 must post byte-identical /api/automation/pose coordinates");
            assertEquals(List.of(8, 16, 20), List.copyOf(h.auditAtPoseCount));

            // Run #3 with different --seed 888 must produce a distinct pose sequence
            h.reset();
            CliResult run3 = runScenario(tempDir, h.port(), spec5Seg, "--seed", "888");
            assertEquals(0, run3.rc(), "--seed 888 run must pass; out=" + run3.stdout());
            Map<String, Object> step3 =
                    asMap(asList(asMap(parseJson(run3.stdout())).get("steps")).getFirst());
            assertEquals(888L, num(step3.get("seed")).longValue());
            assertTrue(String.valueOf(step3.get("summary")).contains("seed=888"));
            List<String> poses888 = List.copyOf(h.posts("/api/automation/pose"));
            assertEquals(20, poses888.size());
            assertNotEquals(
                    poses777Run1,
                    poses888,
                    "--seed 888 must produce a different trajectory than --seed 777");

            // Run #4 without --seed uses JSON seed 111
            h.reset();
            CliResult run4 = runScenario(tempDir, h.port(), spec5Seg);
            assertEquals(0, run4.rc(), "JSON seed 111 run must pass; out=" + run4.stdout());
            Map<String, Object> step4 =
                    asMap(asList(asMap(parseJson(run4.stdout())).get("steps")).getFirst());
            assertEquals(111L, num(step4.get("seed")).longValue());
            assertTrue(String.valueOf(step4.get("summary")).contains("seed=111"));
            assertNotEquals(poses777Run1, h.posts("/api/automation/pose"));

            // Run #5 evenly divisible final segment (segments=4, auditEverySegments=2 -> 2 audits,
            // NO duplicate on final)
            h.reset();
            String spec4Seg =
                    buildFuzzWalkScenario(
                            "fuzz_even",
                            "fuzz_even_step",
                            222L,
                            4,
                            0.02,
                            5,
                            2,
                            84,
                            true,
                            List.of("zeroVvl"),
                            List.of("zeroHoles"));
            CliResult run5 = runScenario(tempDir, h.port(), spec4Seg);
            assertEquals(0, run5.rc(), "Even-segment fuzz-walk must pass; out=" + run5.stdout());
            assertEquals(
                    List.of(8, 16),
                    List.copyOf(h.auditAtPoseCount),
                    "Final segment already divisible by auditEverySegments must not duplicate checkpoint frame-audit");
        }
    }

    // -------------------------------------------------------------------------
    // 4. Adversarial fault injection for fuzz-walk pressure, checkpoints & checks
    // -------------------------------------------------------------------------

    @Test
    void fuzzWalkFaultInjectionCatchesArenaPressurePoolSpikeCheckpointAuditDefectAndUnknownChecks(
            @TempDir Path tempDir) throws Exception {
        try (FuzzHttpMock h = new FuzzHttpMock()) {
            String pressureSpec =
                    buildFuzzWalkScenario(
                            "fuzz_pressure",
                            "fuzz_p",
                            1001L,
                            6,
                            0.03,
                            5,
                            2,
                            84,
                            true,
                            List.of("zeroArenaPause", "zeroLod0Evict", "zeroUploadFail", "zeroVvl"),
                            List.of(
                                    "zeroHoles",
                                    "maxActiveLod",
                                    "zeroStaleLod0",
                                    "zeroMixedLod",
                                    "zeroInsideRdEvicted"));

            // Clean baseline must pass before 1-by-1 fault injection
            CliResult clean = runScenario(tempDir, h.port(), pressureSpec);
            assertEquals(
                    0, clean.rc(), "Clean fuzz-walk baseline must pass; out=" + clean.stdout());

            // 1. Mid-walk arenaPaused:true (recovers to false before walk ends!)
            h.reset();
            h.midWalkArenaPausedOnly.set(true);
            CliResult pauseFail = runScenario(tempDir, h.port(), pressureSpec);
            assertFailContains(pauseFail, "arenaPaused(");

            // 2. pausedAdmissionRejectCount delta > 0
            h.reset();
            h.afterWalkPausedRejectDelta.set(1);
            CliResult rejectFail = runScenario(tempDir, h.port(), pressureSpec);
            assertFailContains(rejectFail, "arenaPaused(");

            // 3. lod0PressureEvictionCount delta > 0
            h.reset();
            h.afterWalkLod0EvictDelta.set(1);
            CliResult evictFail = runScenario(tempDir, h.port(), pressureSpec);
            assertFailContainsAny(evictFail, "lod0PressureEvictions=1", "lod0Evictions=1");

            // 4. uploadFailedCount delta > 0
            h.reset();
            h.afterWalkUploadFailDelta.set(1);
            CliResult uploadFail = runScenario(tempDir, h.port(), pressureSpec);
            assertFailContainsAny(uploadFail, "uploadFailedCount=1", "uploadFailures=1");

            // 5. vvlVoxelCErrorCount delta > 0
            h.reset();
            h.afterWalkVvlDelta.set(1);
            CliResult vvlFail = runScenario(tempDir, h.port(), pressureSpec);
            assertFailContainsAny(vvlFail, "vvlErrors=1", "newVvlErrors");

            // 6. Mid-walk generalPoolUtilPct spike > maxGeneralPoolPct (recovers to 60 before walk
            // ends!)
            h.reset();
            h.midWalkGenPoolPeakOnly.set(91);
            CliResult poolFail = runScenario(tempDir, h.port(), pressureSpec);
            assertFailContains(poolFail, "peakGenPoolPct=91>84");

            // 7. Checkpoint #2 audit failure (disallowedLodSlotCount = 2 at seg 3) + failFast early
            // abort
            h.reset();
            String checkpointSpec =
                    buildFuzzWalkScenario(
                            "fuzz_ckpt",
                            "fuzz_c",
                            99L,
                            6,
                            0.02,
                            5,
                            2,
                            84,
                            true,
                            List.of("zeroVvl"),
                            List.of("zeroHoles", "maxActiveLod", "zeroMixedLod"));
            h.auditResponder.set(callNum ->
                    callNum == 2
                            ? GREEN_AUDIT_JSON.replace(
                                    "\"disallowedLodSlotCount\":0", "\"disallowedLodSlotCount\":2")
                            : GREEN_AUDIT_JSON);
            CliResult ckptFail = runScenario(tempDir, h.port(), checkpointSpec, "--seed", "4242");
            assertNotEquals(
                    0,
                    ckptFail.rc(),
                    "Checkpoint #2 disallowedLod must fail fuzz-walk; out=" + ckptFail.stdout());
            Map<String, Object> ckptReport = asMap(parseJson(ckptFail.stdout()));
            assertEquals(Boolean.FALSE, ckptReport.get("passed"));
            Map<String, Object> ckptStep = asMap(asList(ckptReport.get("steps")).getFirst());
            assertEquals(4242L, num(ckptStep.get("seed")).longValue());
            String ckptFailures = String.join(" | ", toStringList(ckptStep.get("failures")));
            assertTrue(
                    ckptFailures.contains("fuzzFail(seed=4242,seg=3,"),
                    "Expected 'fuzzFail(seed=4242,seg=3,' in step failures: " + ckptFailures);
            assertTrue(
                    ckptFailures.contains("disallowedLod"),
                    "Expected underlying audit failure 'disallowedLod' in step failures: "
                            + ckptFailures);
            assertEquals(
                    2,
                    h.auditCalls.get(),
                    "failFast:true must abort after checkpoint #2 without executing checkpoint #3");
            assertEquals(
                    16,
                    h.posts("/api/automation/pose").size(),
                    "failFast:true must skip segments 4 and 5 after seg 3 checkpoint failure (expected 16 poses)");

            // 8. Unknown flight check in "checks"
            h.reset();
            String badFlightChkSpec =
                    buildFuzzWalkScenario(
                            "fuzz_bad_flt",
                            "fuzz_bf",
                            10L,
                            1,
                            0.01,
                            5,
                            1,
                            -1,
                            true,
                            List.of("zeroVvl", "bogusFlightCheck"),
                            List.of("zeroHoles"));
            assertFailContains(
                    runScenario(tempDir, h.port(), badFlightChkSpec),
                    "unknownCheck(bogusFlightCheck)");

            // 9. Unknown audit check in "auditChecks"
            h.reset();
            String badAuditChkSpec =
                    buildFuzzWalkScenario(
                            "fuzz_bad_aud",
                            "fuzz_ba",
                            10L,
                            1,
                            0.01,
                            5,
                            1,
                            -1,
                            true,
                            List.of("zeroVvl"),
                            List.of("zeroHoles", "bogusAuditCheck"));
            assertFailContains(
                    runScenario(tempDir, h.port(), badAuditChkSpec),
                    "unknownCheck(bogusAuditCheck)");
        }
    }

    // -------------------------------------------------------------------------
    // 5. Failure-only Debug View capture (debugViewOnFail / --debug-view-on-fail)
    // -------------------------------------------------------------------------

    @Test
    void debugViewOnFailCapturesOnlyOnFailureAndPairsWithExportReproOnFail(@TempDir Path tempDir)
            throws Exception {
        try (FuzzHttpMock h = new FuzzHttpMock()) {
            // 1. Clean PASSING steps (frame-audit + fuzz-walk) -> ZERO /api/capture/run views
            // calls, no debugViewPath
            String passingSpec =
                    """
                    {
                      "name": "dv_pass",
                      "defaults": {"failFast": true, "exportReproOnFail": true, "debugViewOnFail": "geometry_lod"},
                      "steps": [
                        {"id": "aud_ok", "action": "frame-audit", "label": "ok_a", "checks": ["zeroHoles", "maxActiveLod"]},
                        {"id": "fuzz_ok", "action": "fuzz-walk", "seed": 321, "segments": 2, "segmentSeconds": 0.01,
                         "stepMs": 5, "auditEverySegments": 1, "settle": "none",
                         "checks": ["zeroVvl"], "auditChecks": ["zeroHoles"]}
                      ]
                    }
                    """;
            CliResult passRes =
                    runScenario(
                            tempDir, h.port(), passingSpec, "--debug-view-on-fail", "geometry_lod");
            assertEquals(0, passRes.rc(), "Clean scenario must pass; out=" + passRes.stdout());
            assertTrue(
                    h.posts("/api/capture/run").isEmpty(),
                    "Passing steps must make ZERO /api/capture/run views calls");
            assertTrue(
                    h.posts("/api/capture/repro").isEmpty(),
                    "Passing steps must make ZERO /api/capture/repro calls");
            for (Object rawStep : asList(asMap(parseJson(passRes.stdout())).get("steps"))) {
                Map<String, Object> st = asMap(rawStep);
                assertFalse(
                        st.containsKey("debugViewPath"),
                        "Passing step JSON must omit debugViewPath: " + st);
                assertFalse(
                        st.containsKey("reproPath"),
                        "Passing step JSON must omit reproPath: " + st);
            }

            // 2. Failing frame-audit WITHOUT debugViewOnFail -> ZERO /api/capture/run calls
            h.reset();
            h.auditResponder.set(_ ->
                    GREEN_AUDIT_JSON.replace(
                            "\"interiorSkyHolePixelCount\":0", "\"interiorSkyHolePixelCount\":5"));
            String noOptFailSpec =
                    """
                    {
                      "name": "dv_off",
                      "steps": [{"id": "aud_plain", "action": "frame-audit", "checks": ["zeroHoles"]}]
                    }
                    """;
            CliResult plainFail = runScenario(tempDir, h.port(), noOptFailSpec);
            assertEquals(1, plainFail.rc());
            assertTrue(
                    h.posts("/api/capture/run").isEmpty(),
                    "Failing step without debugViewOnFail must not call /api/capture/run");
            assertFalse(
                    asMap(asList(asMap(parseJson(plainFail.stdout())).get("steps")).getFirst())
                            .containsKey("debugViewPath"));

            // 3. Failing frame-audit via JSON defaults (debugViewOnFail + exportReproOnFail) +
            // gridPath extraction
            h.reset();
            h.auditResponder.set(_ ->
                    GREEN_AUDIT_JSON.replace(
                            "\"interiorSkyHolePixelCount\":0", "\"interiorSkyHolePixelCount\":7"));
            h.captureRunResponder.set(_ ->
                    "{\"ok\":true,"
                            + "\"gridPath\":\"build/captures/fail_aud_fail/geometry_lod_grid.png\","
                            + "\"writtenFiles\":[\"build/captures/fail_aud_fail/lod.png\"],"
                            + "\"outputDir\":\"build/captures/fail_aud_fail\"}");
            String defaultsFailSpec =
                    """
                    {
                      "name": "dv_defaults_fail",
                      "defaults": {"failFast": true, "exportReproOnFail": true, "debugViewOnFail": "geometry_lod"},
                      "steps": [{"id": "aud_fail", "action": "frame-audit", "checks": ["zeroHoles"]}]
                    }
                    """;
            CliResult defFailRes = runScenario(tempDir, h.port(), defaultsFailSpec);
            assertEquals(1, defFailRes.rc());
            assertEquals(
                    1,
                    h.posts("/api/capture/run").size(),
                    "Failing frame-audit with defaults.debugViewOnFail must POST /api/capture/run once");
            assertEquals(
                    1,
                    h.posts("/api/capture/repro").size(),
                    "Failing frame-audit with defaults.exportReproOnFail must also POST /api/capture/repro once");
            assertViewsCaptureRequest(
                    h.posts("/api/capture/run").getFirst(), "geometry_lod", "fail_aud_fail");
            Map<String, Object> defFailStep =
                    asMap(asList(asMap(parseJson(defFailRes.stdout())).get("steps")).getFirst());
            assertEquals(
                    "build/captures/fail_aud_fail/geometry_lod_grid.png",
                    defFailStep.get("debugViewPath"),
                    "debugViewPath must prefer gridPath");
            assertEquals(
                    "build/repro/fail_aud_fail.voxelc-repro",
                    defFailStep.get("reproPath"),
                    "reproPath must be recorded alongside debugViewPath");

            // 4. Failing fuzz-walk via CLI --debug-view-on-fail + --export-repro-on-fail +
            // writtenFiles fallback
            h.reset();
            h.auditResponder.set(_ ->
                    GREEN_AUDIT_JSON.replace("\"blackSectionCount\":0", "\"blackSectionCount\":2"));
            h.captureRunResponder.set(_ ->
                    "{\"ok\":true,"
                            + "\"writtenFiles\":[\"build/captures/fail_fuzz_fail/lod_0.png\",\"build/captures/fail_fuzz_fail/norm_0.png\"],"
                            + "\"outputDir\":\"build/captures/fail_fuzz_fail\"}");
            String cliFuzzFailSpec =
                    buildFuzzWalkScenario(
                            "dv_cli_fuzz",
                            "fuzz_fail",
                            12L,
                            2,
                            0.01,
                            5,
                            1,
                            -1,
                            true,
                            List.of("zeroVvl"),
                            List.of("zeroBlackSections"));
            CliResult cliFuzzRes =
                    runScenario(
                            tempDir,
                            h.port(),
                            cliFuzzFailSpec,
                            "--seed",
                            "555",
                            "--debug-view-on-fail",
                            "geometry_lod",
                            "--export-repro-on-fail");
            assertEquals(1, cliFuzzRes.rc());
            assertEquals(
                    1,
                    h.posts("/api/capture/run").size(),
                    "Failing fuzz-walk with CLI --debug-view-on-fail must POST /api/capture/run once");
            assertEquals(
                    1,
                    h.posts("/api/capture/repro").size(),
                    "Failing fuzz-walk with CLI --export-repro-on-fail must POST /api/capture/repro once");
            assertViewsCaptureRequest(
                    h.posts("/api/capture/run").getFirst(), "geometry_lod", "fail_fuzz_fail");
            Map<String, Object> cliFuzzStep =
                    asMap(asList(asMap(parseJson(cliFuzzRes.stdout())).get("steps")).getFirst());
            assertEquals(
                    "build/captures/fail_fuzz_fail/lod_0.png",
                    cliFuzzStep.get("debugViewPath"),
                    "debugViewPath must fall back to first entry of writtenFiles when gridPath is absent");
            assertEquals(
                    "build/repro/fail_fuzz_fail.voxelc-repro",
                    cliFuzzStep.get("reproPath"),
                    "reproPath must be recorded alongside debugViewPath on failing fuzz-walk");

            // 5. Per-step debugViewOnFail ("normals") + outputDir fallback (neither gridPath nor
            // writtenFiles)
            h.reset();
            h.auditResponder.set(
                    _ -> GREEN_AUDIT_JSON.replace("\"missingColumns\":0", "\"missingColumns\":1"));
            h.captureRunResponder.set(
                    _ -> "{\"ok\":true,\"outputDir\":\"build/captures/fail_aud_norm\"}");
            String perStepSpec =
                    """
                    {
                      "name": "dv_per_step",
                      "steps": [
                        {"id": "aud_norm", "action": "frame-audit", "debugViewOnFail": "normals",
                         "checks": ["zeroMissingColumns"]}
                      ]
                    }
                    """;
            CliResult perStepRes = runScenario(tempDir, h.port(), perStepSpec);
            assertEquals(1, perStepRes.rc());
            assertEquals(1, h.posts("/api/capture/run").size());
            assertTrue(h.posts("/api/capture/repro").isEmpty());
            assertViewsCaptureRequest(
                    h.posts("/api/capture/run").getFirst(), "normals", "fail_aud_norm");
            Map<String, Object> perStep =
                    asMap(asList(asMap(parseJson(perStepRes.stdout())).get("steps")).getFirst());
            assertEquals(
                    "build/captures/fail_aud_norm",
                    perStep.get("debugViewPath"),
                    "debugViewPath must fall back to outputDir when gridPath and writtenFiles are absent");
            assertFalse(perStep.containsKey("reproPath"));
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Assertion Utilities
    // -------------------------------------------------------------------------

    private record CliResult(int rc, String stdout, String stderr) {}

    private record WaypointView(
            double x, double y, double z, double yaw, double pitch, boolean teleport) {}

    private record SegmentView(
            int index,
            double yaw,
            double pitch,
            double speed,
            boolean reversal,
            boolean teleported,
            List<WaypointView> waypoints) {}

    private static Object newFuzzConfig(
            long seed,
            int segments,
            double segmentSeconds,
            long stepMs,
            double speedMin,
            double speedMax,
            double minY,
            double maxY,
            double maxRadius,
            double reversalChance,
            double teleportChance,
            int auditEverySegments)
            throws Exception {
        return fuzzConfigCtor.newInstance(
                seed,
                segments,
                segmentSeconds,
                stepMs,
                speedMin,
                speedMax,
                minY,
                maxY,
                maxRadius,
                reversalChance,
                teleportChance,
                auditEverySegments);
    }

    private static List<?> invokePlanTrajectory(
            double startX, double startY, double startZ, Object cfg) {
        try {
            Object raw = planTrajectoryMethod.invoke(null, startX, startY, startZ, cfg);
            return assertInstanceOf(
                    List.class, raw, "planTrajectory must return a List<SegmentPlan>");
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new AssertionError("planTrajectory threw checked exception", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static List<SegmentView> toSegmentViews(List<?> rawSegments) throws Exception {
        List<SegmentView> out = new ArrayList<>(rawSegments.size());
        for (Object rawSeg : rawSegments) {
            assertTrue(
                    segmentPlanClass.isInstance(rawSeg),
                    "Expected SegmentPlan instance, got: " + rawSeg);
            List<?> rawWps = assertInstanceOf(List.class, segWaypoints.invoke(rawSeg));
            List<WaypointView> wps = new ArrayList<>(rawWps.size());
            for (Object rawWp : rawWps) {
                assertTrue(
                        poseWaypointClass.isInstance(rawWp),
                        "Expected PoseWaypoint instance, got: " + rawWp);
                wps.add(
                        new WaypointView(
                                (double) wpX.invoke(rawWp),
                                (double) wpY.invoke(rawWp),
                                (double) wpZ.invoke(rawWp),
                                (double) wpYaw.invoke(rawWp),
                                (double) wpPitch.invoke(rawWp),
                                (boolean) wpTeleport.invoke(rawWp)));
            }
            out.add(
                    new SegmentView(
                            (int) segIndex.invoke(rawSeg),
                            (double) segYaw.invoke(rawSeg),
                            (double) segPitch.invoke(rawSeg),
                            (double) segSpeed.invoke(rawSeg),
                            (boolean) segReversal.invoke(rawSeg),
                            (boolean) segTeleported.invoke(rawSeg),
                            List.copyOf(wps)));
        }
        return out;
    }

    private static void assertWaypointBounds(
            WaypointView wp,
            double startX,
            double startZ,
            double minY,
            double maxY,
            double maxRadius,
            String ctx) {
        assertTrue(
                Double.isFinite(wp.x()) && Double.isFinite(wp.y()) && Double.isFinite(wp.z()),
                "Non-finite waypoint coordinates (" + ctx + "): " + wp);
        assertTrue(
                wp.y() >= minY && wp.y() <= maxY,
                String.format(
                        Locale.ROOT, "Y=%.4f outside [%.2f, %.2f] (%s)", wp.y(), minY, maxY, ctx));
        double r = Math.hypot(wp.x() - startX, wp.z() - startZ);
        assertTrue(
                r <= maxRadius + 1e-6,
                String.format(
                        Locale.ROOT, "Radius=%.4f exceeds maxRadius=%.2f (%s)", r, maxRadius, ctx));
        assertAngleBounds(wp.yaw(), wp.pitch(), ctx);
    }

    private static void assertAngleBounds(double yaw, double pitch, String ctx) {
        assertTrue(
                Double.isFinite(yaw) && yaw >= 0.0 && yaw < 360.0,
                "yaw must be in [0, 360) (" + ctx + "), got: " + yaw);
        assertTrue(
                Double.isFinite(pitch) && pitch >= -25.0 && pitch <= 55.0,
                "pitch must be in [-25, 55] (" + ctx + "), got: " + pitch);
    }

    private static double angularDistanceDeg(double a, double b) {
        return Math.abs(((a - b) % 360.0 + 540.0) % 360.0 - 180.0);
    }

    private static void assertViewsCaptureRequest(
            String jsonBody, String expectedView, String expectedLabel) {
        Map<String, Object> req = asMap(parseJson(jsonBody));
        assertEquals(
                "views", req.get("mode"), "Debug view capture must post mode=views: " + jsonBody);
        assertEquals(
                expectedView, req.get("view"), "Debug view capture view mismatch: " + jsonBody);
        assertEquals(
                Boolean.TRUE,
                req.get("ruler"),
                "Debug view capture must set ruler=true: " + jsonBody);
        assertEquals(
                Boolean.FALSE,
                req.get("includeHand"),
                "Debug view capture must set includeHand=false: " + jsonBody);
        assertEquals(
                expectedLabel, req.get("label"), "Debug view capture label mismatch: " + jsonBody);
    }

    private static void assertFailContains(CliResult res, String expectedToken) {
        assertNotEquals(
                0,
                res.rc(),
                "Expected non-zero exit for '" + expectedToken + "'; out=" + res.stdout());
        assertTrue(
                res.stdout().contains(expectedToken),
                "Expected failure token '" + expectedToken + "' in stdout: " + res.stdout());
    }

    private static void assertFailContainsAny(CliResult res, String tokenA, String tokenB) {
        assertNotEquals(
                0,
                res.rc(),
                "Expected non-zero exit for '"
                        + tokenA
                        + "' / '"
                        + tokenB
                        + "'; out="
                        + res.stdout());
        assertTrue(
                res.stdout().contains(tokenA) || res.stdout().contains(tokenB),
                "Expected failure token '"
                        + tokenA
                        + "' or '"
                        + tokenB
                        + "' in stdout: "
                        + res.stdout());
    }

    private static String buildFuzzWalkScenario(
            String name,
            String stepId,
            long seed,
            int segments,
            double segmentSeconds,
            int stepMs,
            int auditEverySegments,
            int maxGenPct,
            boolean failFast,
            List<String> checks,
            List<String> auditChecks) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"name\":\"")
                .append(name)
                .append("\",\"defaults\":{\"failFast\":")
                .append(failFast)
                .append("},\"steps\":[{\"id\":\"")
                .append(stepId)
                .append("\",\"action\":\"fuzz-walk\",\"seed\":")
                .append(seed)
                .append(",\"segments\":")
                .append(segments)
                .append(",\"segmentSeconds\":")
                .append(segmentSeconds)
                .append(",\"stepMs\":")
                .append(stepMs)
                .append(
                        ",\"speedMin\":18.0,\"speedMax\":42.0,\"minY\":96.0,\"maxY\":164.0,\"maxRadius\":200.0")
                .append(",\"reversalChance\":0.3,\"teleportChance\":0.2")
                .append(",\"auditEverySegments\":")
                .append(auditEverySegments)
                .append(",\"settle\":\"none\",\"settleTimeoutMs\":500");
        if (maxGenPct > 0) {
            sb.append(",\"maxGeneralPoolPct\":").append(maxGenPct);
        }
        sb.append(",\"checks\":")
                .append(toJsonStrArray(checks))
                .append(",\"auditChecks\":")
                .append(toJsonStrArray(auditChecks))
                .append("}]}");
        return sb.toString();
    }

    private static String toJsonStrArray(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(items.get(i)).append('"');
        }
        return sb.append(']').toString();
    }

    private static CliResult runScenario(
            Path tempDir, int port, String jsonSpec, String... extraArgs) throws Exception {
        Path specFile = tempDir.resolve("fuzz_spec_" + System.nanoTime() + ".json");
        Files.writeString(specFile, jsonSpec, StandardCharsets.UTF_8);
        List<String> argv =
                new ArrayList<>(
                        List.of(
                                "--repo-root", repoRoot.toString(),
                                "--instance-file",
                                        tempDir.resolve("absent-instance.json").toString(),
                                "--port", Integer.toString(port),
                                "run-scenario", specFile.toString()));
        argv.addAll(Arrays.asList(extraArgs));

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc =
                (int)
                        cliRunMethod.invoke(
                                null,
                                argv.toArray(String[]::new),
                                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        return new CliResult(
                rc,
                outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8));
    }

    private static Object parseJson(String raw) {
        try {
            return miniJsonParse.invoke(null, raw);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new AssertionError("MiniJson.parse threw checked exception", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        assertInstanceOf(Map.class, o, "Expected JSON object, got: " + o);
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        assertInstanceOf(List.class, o, "Expected JSON array, got: " + o);
        return (List<Object>) o;
    }

    private static List<String> toStringList(Object o) {
        return asList(o).stream().map(String::valueOf).toList();
    }

    private static Number num(Object o) {
        assertInstanceOf(Number.class, o, "Expected JSON number, got: " + o);
        return (Number) o;
    }

    private static final String GREEN_AUDIT_JSON =
            "{"
                    + "\"ok\":true,\"passed\":true,\"terrainPixelCount\":95000,\"skyPixelCount\":826600,"
                    + "\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,"
                    + "\"insideRdMacroPixelCount\":0,\"blackSectionCount\":0,"
                    + "\"transitionBand\":{\"missingColumns\":0,\"insideRdVramMacroColumns\":0},"
                    + "\"lodIntegrity\":{\"maxAllowedLod\":1,\"disallowedLodSlotCount\":0,\"disallowedLodPixelCount\":0,"
                    + "\"outsideRdStaleLod0SlotCount\":0,\"outsideRdStaleLod0PixelCount\":0,"
                    + "\"mixedLodColumnCount\":0,\"lodRingMismatchSlotCount\":0,\"insideRdEvictedSectionCount\":0}}";

    private static final class FuzzHttpMock implements AutoCloseable {
        private final HttpServer server;
        private final Map<String, List<String>> postLog = new ConcurrentHashMap<>();

        final AtomicInteger auditCalls = new AtomicInteger(0);
        final List<Integer> auditAtPoseCount = new CopyOnWriteArrayList<>();
        final AtomicReference<IntFunction<String>> auditResponder =
                new AtomicReference<>(_ -> GREEN_AUDIT_JSON);
        final AtomicReference<Function<String, String>> captureRunResponder =
                new AtomicReference<>(_ -> "{\"ok\":true,\"passed\":true}");

        final AtomicBoolean midWalkArenaPausedOnly = new AtomicBoolean(false);
        final AtomicInteger midWalkGenPoolPeakOnly = new AtomicInteger(0);
        final AtomicInteger afterWalkPausedRejectDelta = new AtomicInteger(0);
        final AtomicInteger afterWalkLod0EvictDelta = new AtomicInteger(0);
        final AtomicInteger afterWalkUploadFailDelta = new AtomicInteger(0);
        final AtomicInteger afterWalkVvlDelta = new AtomicInteger(0);
        final AtomicInteger metricSeq = new AtomicInteger(100);

        FuzzHttpMock() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/api/automation/status",
                    ex -> {
                        drainBody(ex);
                        sendJson(ex, statusJson());
                    });
            server.createContext(
                    "/api/automation/pose",
                    ex -> {
                        recordPost("/api/automation/pose", drainBody(ex));
                        sendJson(ex, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/automation/await-steady",
                    ex -> {
                        drainBody(ex);
                        sendJson(ex, "{\"ok\":true,\"newVvlErrors\":[]}");
                    });
            server.createContext(
                    "/api/inspect/frame-audit",
                    ex -> {
                        recordPost("/api/inspect/frame-audit", drainBody(ex));
                        int callNum = auditCalls.incrementAndGet();
                        auditAtPoseCount.add(posts("/api/automation/pose").size());
                        sendJson(ex, auditResponder.get().apply(callNum));
                    });
            server.createContext(
                    "/api/capture/run",
                    ex -> {
                        String body = drainBody(ex);
                        recordPost("/api/capture/run", body);
                        sendJson(ex, captureRunResponder.get().apply(body));
                    });
            server.createContext(
                    "/api/capture/repro",
                    ex -> {
                        String body = drainBody(ex);
                        recordPost("/api/capture/repro", body);
                        String label =
                                String.valueOf(
                                        asMap(parseJson(body)).getOrDefault("label", "repro"));
                        sendJson(
                                ex,
                                "{\"ok\":true,\"outputPath\":\"build/repro/"
                                        + label
                                        + ".voxelc-repro\"}");
                    });
            server.createContext(
                    "/api/shader-isa",
                    ex -> {
                        drainBody(ex);
                        sendJson(
                                ex,
                                "[{\"passName\":\"BLIT_VOXEL\",\"analysis\":{\"vgprs\":48,\"explicitSpillBytes\":0,\"localMemoryBytes\":0}}]");
                    });
            server.createContext(
                    "/api/metrics",
                    ex -> {
                        drainBody(ex);
                        int f = metricSeq.incrementAndGet();
                        sendJson(
                                ex,
                                "{\"samples\":[{\"frameIndex\":"
                                        + f
                                        + ",\"frameIntervalMs\":10.0,\"cpuTotalMs\":0.8}]}");
                    });
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        List<String> posts(String path) {
            return postLog.getOrDefault(path, List.of());
        }

        void reset() {
            postLog.clear();
            auditCalls.set(0);
            auditAtPoseCount.clear();
            auditResponder.set(_ -> GREEN_AUDIT_JSON);
            captureRunResponder.set(_ -> "{\"ok\":true,\"passed\":true}");
            midWalkArenaPausedOnly.set(false);
            midWalkGenPoolPeakOnly.set(0);
            afterWalkPausedRejectDelta.set(0);
            afterWalkLod0EvictDelta.set(0);
            afterWalkUploadFailDelta.set(0);
            afterWalkVvlDelta.set(0);
            metricSeq.set(100);
        }

        private void recordPost(String path, String body) {
            postLog.computeIfAbsent(path, _ -> new CopyOnWriteArrayList<>()).add(body);
        }

        private String statusJson() {
            int poses = posts("/api/automation/pose").size();
            boolean midWalk = poses >= 6 && poses <= 22;
            boolean started = poses >= 1;
            boolean arenaPaused = midWalk && midWalkArenaPausedOnly.get();
            int genPct =
                    (midWalk && midWalkGenPoolPeakOnly.get() > 0)
                            ? midWalkGenPoolPeakOnly.get()
                            : 60;
            int pausedRej = started ? afterWalkPausedRejectDelta.get() : 0;
            int lod0Evict = started ? afterWalkLod0EvictDelta.get() : 0;
            int uploadFail = started ? afterWalkUploadFailDelta.get() : 0;
            int vvlErr = started ? afterWalkVvlDelta.get() : 0;

            return String.format(
                    Locale.ROOT,
                    "{\"ok\":true,\"worldLoaded\":true,\"ready\":true,\"windowIconified\":false,"
                            + "\"viewportWidth\":1280,\"viewportHeight\":720,\"renderDistance\":12,"
                            + "\"terrainPendingCount\":0,\"terrainPendingUploadCount\":0,\"vanillaChunksCompiling\":0,\"steadyFrames\":5,"
                            + "\"arenaPaused\":%s,\"arenaMaxPoolUtil\":%.2f,\"generalPoolUtilPct\":%d,"
                            + "\"pausedAdmissionRejectCount\":%d,\"lod0PressureEvictionCount\":%d,"
                            + "\"uploadFailedCount\":%d,\"vvlVoxelCErrorCount\":%d,"
                            + "\"camX\":0.5,\"camY\":132.0,\"camZ\":0.5}",
                    arenaPaused,
                    genPct / 100.0,
                    genPct,
                    pausedRej,
                    lod0Evict,
                    uploadFail,
                    vvlErr);
        }

        private static String drainBody(HttpExchange ex) throws IOException {
            return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        }

        private static void sendJson(HttpExchange ex, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
