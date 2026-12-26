package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0 unit, contract, and planted-fault negative-control tests compiling and exercising the honest
 * 3-state {@code tools/E2aGateThresholds.java}, {@code tools/E2aLiveEvaluator.java}, and {@code
 * tools/E2aLiveCommand.java}.
 */
final class E2aLiveEvaluatorTest {

    @TempDir static Path compiledDir;

    private static Path repoRoot;
    private static URLClassLoader toolLoader;
    private static Class<?> gateConstClass;
    private static Class<?> evalClass;
    private static Class<?> cmdClass;
    private static Class<?> thresholdsClass;
    private static Class<?> metricsClass;
    private static Class<?> frameRowClass;
    private static Class<?> ffClass;
    private static Class<?> oaClass;
    private static Object defaultThresholds;
    private static Object ffSkipped;
    private static Object oaSkipped;

    @BeforeAll
    static void compileToolsSingleSourceOfTruth() throws Exception {
        repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertTrue(repoRoot != null, "Could not locate repository root");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertTrue(compiler != null, "JDK javac compiler must be available");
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
                        repoRoot.resolve("tools/E2aGateThresholds.java").toString(),
                        repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                        repoRoot.resolve("tools/CliSupport.java").toString(),
                        repoRoot.resolve("tools/HotEvalCommand.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveEvaluator.java").toString(),
                        repoRoot.resolve("tools/ScenarioRunnerCommand.java").toString());
        assertEquals(
                0,
                rc,
                "tools/*.java must compile cleanly:\n" + diagOut.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        E2aLiveEvaluatorTest.class.getClassLoader());
        gateConstClass = Class.forName("E2aGateThresholds", true, toolLoader);
        evalClass = Class.forName("E2aLiveEvaluator", true, toolLoader);
        cmdClass = Class.forName("E2aLiveCommand", true, toolLoader);
        thresholdsClass = Class.forName("E2aLiveEvaluator$Thresholds", true, toolLoader);
        metricsClass = Class.forName("E2aLiveEvaluator$LiveMetrics", true, toolLoader);
        frameRowClass = Class.forName("E2aLiveEvaluator$FrameRow", true, toolLoader);
        ffClass = Class.forName("E2aLiveEvaluator$FastFlightAudit", true, toolLoader);
        oaClass = Class.forName("E2aLiveEvaluator$OfflineCacheAudit", true, toolLoader);
        defaultThresholds = thresholdsClass.getField("DEFAULT").get(null);
        ffSkipped = ffClass.getField("SKIPPED").get(null);
        oaSkipped = oaClass.getField("SKIPPED").get(null);
    }

    @AfterAll
    static void closeToolLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    private static Object newMetrics(
            String nonce,
            long pid,
            String gitHead,
            String dirtyDiffSha,
            boolean perfCompat,
            String flightMode,
            int flightSeconds,
            boolean keepRunning,
            boolean signoffEligible,
            boolean vvlEnabled,
            boolean debugAlloc,
            boolean perturbedByVvl,
            boolean enableVsync,
            int maxFps,
            String gcName,
            int sampleCount,
            int droppedFrameCount,
            double onePctLow,
            double pointOnePctLow,
            int rawSpikesOver50,
            int attributedSpikes,
            int stwCoincidentSpikes,
            double rtP99,
            double rtMax,
            double gcAlloc,
            double jvmTotalAlloc,
            long stwGcCount,
            long stwGcTimeMs,
            double writeAmp,
            double exitFlushMs,
            double vramMiB,
            int horizonHoles,
            int vvlErrors,
            int maxHotVgpr,
            long localMemBytes,
            boolean semanticRun,
            boolean semanticPassed,
            boolean teardownVerified,
            Object fastFlight,
            Object offlineAudit,
            int sprintChurn,
            int underRoofLeak,
            boolean strictArenaBreached)
            throws Exception {
        Constructor<?> ctor = metricsClass.getDeclaredConstructors()[0];
        return ctor.newInstance(
                nonce,
                pid,
                gitHead,
                dirtyDiffSha,
                perfCompat,
                flightMode,
                flightSeconds,
                keepRunning,
                signoffEligible,
                vvlEnabled,
                debugAlloc,
                perturbedByVvl,
                enableVsync,
                maxFps,
                gcName,
                2560,
                1440,
                12,
                128,
                sampleCount,
                droppedFrameCount,
                18,
                onePctLow,
                pointOnePctLow,
                rawSpikesOver50,
                attributedSpikes,
                stwCoincidentSpikes,
                rtP99,
                rtMax,
                gcAlloc,
                jvmTotalAlloc,
                stwGcCount,
                stwGcTimeMs,
                1024L,
                2048L,
                writeAmp,
                exitFlushMs,
                vramMiB,
                horizonHoles,
                vvlErrors,
                maxHotVgpr,
                localMemBytes,
                semanticRun,
                semanticPassed,
                teardownVerified,
                fastFlight,
                offlineAudit,
                sprintChurn,
                underRoofLeak,
                strictArenaBreached);
    }

    private static Object baseGreenMetrics(
            String nonce, String gitHead, String dirtyDiffSha, String mode) throws Exception {
        return newMetrics(
                nonce,
                4242L,
                gitHead,
                dirtyDiffSha,
                false,
                mode,
                30,
                false,
                true,
                false,
                false,
                false,
                false,
                260,
                "G1 Young Generation+G1 Old Generation",
                1200,
                0,
                72.5,
                31.2,
                0,
                0,
                -1,
                1.18,
                2.45,
                84.0,
                240.0,
                4L,
                32L,
                1.4,
                14.0,
                780.5,
                0,
                0,
                64,
                0L,
                false,
                true,
                true,
                ffSkipped,
                oaSkipped,
                0,
                0,
                false);
    }

    @Test
    void gateThresholdsAreIsolatedAndGcSubtractionIsDeleted() throws Exception {
        assertEquals(
                60.0,
                (double) gateConstClass.getField("MIN_RAW_ONE_PERCENT_LOW_FPS").get(null),
                1e-9);
        assertEquals(
                45.0,
                (double) gateConstClass.getField("INCONCLUSIVE_HOST_NOISE_FLOOR_FPS").get(null),
                1e-9);
        assertEquals(1.5, (double) gateConstClass.getField("MAX_RT_VOXELC_P99_MS").get(null), 1e-9);
        assertEquals(0, (int) gateConstClass.getField("MAX_RAW_SPIKES_OVER_50_MS").get(null));
        assertEquals(0, (int) gateConstClass.getField("MAX_DROPPED_FRAME_COUNT").get(null));
        assertEquals(100.0, (double) gateConstClass.getField("MAX_EXIT_FLUSH_MS").get(null), 1e-9);
        assertEquals(2508.8, (double) gateConstClass.getField("MAX_VRAM_8GB_MIB").get(null), 1e-9);
        assertEquals(64, (int) gateConstClass.getField("MAX_HOT_VGPR").get(null));
        assertEquals(0L, (long) gateConstClass.getField("MAX_LOCAL_MEM_BYTES").get(null));
        assertEquals(24, (int) gateConstClass.getField("MAX_FAST_FLIGHT_FWD_RING_MIS").get(null));
        assertEquals(30, (int) gateConstClass.getField("MIN_SIGNOFF_FLIGHT_SECONDS").get(null));
        assertEquals(
                0,
                gateConstClass.getDeclaredMethods().length,
                "E2aGateThresholds must remain a pure constants-only class with zero methods");

        assertThrows(
                NoSuchMethodException.class,
                () ->
                        evalClass.getMethod(
                                "computeGcExcludedOnePercentLowFps",
                                double[].class,
                                double[].class,
                                double[].class,
                                long.class,
                                long.class,
                                double.class),
                "Heuristic GC frame subtraction MUST be deleted from E2aLiveEvaluator");
    }

    @Test
    @SuppressWarnings("unchecked")
    void enforcesHonestThreeStateVerdictPassInconclusiveHostNoiseAndFail() throws Exception {
        Method evaluate =
                evalClass.getMethod(
                        "evaluate",
                        metricsClass,
                        thresholdsClass,
                        String.class,
                        String.class,
                        String.class);

        // 1. Clean raw metrics -> PASS (exit 0, passed=true)
        Object green = baseGreenMetrics("nonce-pass", "abc1234", "clean", "warm");
        Object passVerdict =
                evaluate.invoke(null, green, defaultThresholds, "nonce-pass", "abc1234", "clean");
        assertTrue((boolean) passVerdict.getClass().getMethod("passed").invoke(passVerdict));
        Object passState = passVerdict.getClass().getMethod("verdictState").invoke(passVerdict);
        assertEquals("PASS", passState.toString());
        assertEquals(0, (int) passState.getClass().getMethod("exitCode").invoke(passState));
        assertTrue(
                ((List<String>) passVerdict.getClass().getMethod("failedGates").invoke(passVerdict))
                        .isEmpty());

        // 2. Raw 1% low in [45.0, 60.0) with healthy VoxelC RT & alloc -> INCONCLUSIVE_HOST_NOISE
        // (exit 2, passed=false)
        Object hostNoiseLowFps =
                newMetrics(
                        "nonce-hn1",
                        4242L,
                        "abc1234",
                        "clean",
                        false,
                        "warm",
                        30,
                        false,
                        true,
                        false,
                        false,
                        false,
                        false,
                        260,
                        "G1 Young Generation",
                        900,
                        0,
                        55.3,
                        22.0,
                        0,
                        0,
                        -1,
                        1.10,
                        2.8,
                        95.0,
                        280.0,
                        2L,
                        20L,
                        1.1,
                        12.0,
                        820.0,
                        0,
                        0,
                        64,
                        0L,
                        false,
                        true,
                        true,
                        ffSkipped,
                        oaSkipped,
                        0,
                        0,
                        false);
        Object hn1Verdict =
                evaluate.invoke(
                        null, hostNoiseLowFps, defaultThresholds, "nonce-hn1", "abc1234", "clean");
        assertFalse(
                (boolean) hn1Verdict.getClass().getMethod("passed").invoke(hn1Verdict),
                "45-60 FPS host noise MUST NEVER pass (must be INCONCLUSIVE_HOST_NOISE)");
        Object hn1State = hn1Verdict.getClass().getMethod("verdictState").invoke(hn1Verdict);
        assertEquals("INCONCLUSIVE_HOST_NOISE", hn1State.toString());
        assertEquals(2, (int) hn1State.getClass().getMethod("exitCode").invoke(hn1State));

        // 3. Single >50ms spike coinciding with measured STW GC + healthy VoxelC RT & alloc ->
        // INCONCLUSIVE_HOST_NOISE (exit 2)
        Object stwCoincidentSpike =
                newMetrics(
                        "nonce-hn2",
                        4242L,
                        "abc1234",
                        "clean",
                        false,
                        "warm",
                        30,
                        false,
                        true,
                        false,
                        false,
                        false,
                        false,
                        260,
                        "G1 Young Generation",
                        900,
                        0,
                        68.0,
                        18.0,
                        1,
                        0,
                        1,
                        1.10,
                        2.2,
                        85.0,
                        220.0,
                        1L,
                        62L,
                        1.1,
                        12.0,
                        820.0,
                        0,
                        0,
                        64,
                        0L,
                        false,
                        true,
                        true,
                        ffSkipped,
                        oaSkipped,
                        0,
                        0,
                        false);
        Object hn2Verdict =
                evaluate.invoke(
                        null,
                        stwCoincidentSpike,
                        defaultThresholds,
                        "nonce-hn2",
                        "abc1234",
                        "clean");
        assertFalse((boolean) hn2Verdict.getClass().getMethod("passed").invoke(hn2Verdict));
        Object hn2State = hn2Verdict.getClass().getMethod("verdictState").invoke(hn2Verdict);
        assertEquals("INCONCLUSIVE_HOST_NOISE", hn2State.toString());
        assertEquals(2, (int) hn2State.getClass().getMethod("exitCode").invoke(hn2State));

        // 4. Raw 1% low < 45.0 -> hard FAIL (exit 1) even with low RT p99
        Object catastrophic =
                newMetrics(
                        "nonce-cat",
                        4242L,
                        "abc1234",
                        "clean",
                        false,
                        "warm",
                        30,
                        false,
                        true,
                        false,
                        false,
                        false,
                        false,
                        260,
                        "G1 Young Generation",
                        900,
                        0,
                        44.5,
                        18.0,
                        0,
                        0,
                        -1,
                        1.0,
                        2.0,
                        85.0,
                        220.0,
                        2L,
                        30L,
                        1.1,
                        12.0,
                        820.0,
                        0,
                        0,
                        64,
                        0L,
                        false,
                        true,
                        true,
                        ffSkipped,
                        oaSkipped,
                        0,
                        0,
                        false);
        Object catVerdict =
                evaluate.invoke(
                        null, catastrophic, defaultThresholds, "nonce-cat", "abc1234", "clean");
        assertFalse((boolean) catVerdict.getClass().getMethod("passed").invoke(catVerdict));
        assertEquals(
                "FAIL",
                catVerdict.getClass().getMethod("verdictState").invoke(catVerdict).toString());

        // 5. Raw 1% low in [45, 60) with HIGH VoxelC alloc rate (>150 MB/s) -> hard FAIL (exit 1)
        Object highAlloc =
                newMetrics(
                        "nonce-alloc",
                        4242L,
                        "abc1234",
                        "clean",
                        false,
                        "warm",
                        30,
                        false,
                        true,
                        false,
                        false,
                        false,
                        false,
                        260,
                        "G1 Young Generation",
                        900,
                        0,
                        54.0,
                        20.0,
                        0,
                        0,
                        -1,
                        1.1,
                        2.0,
                        180.0,
                        320.0,
                        2L,
                        30L,
                        1.1,
                        12.0,
                        820.0,
                        0,
                        0,
                        64,
                        0L,
                        false,
                        true,
                        true,
                        ffSkipped,
                        oaSkipped,
                        0,
                        0,
                        false);
        Object allocVerdict =
                evaluate.invoke(
                        null, highAlloc, defaultThresholds, "nonce-alloc", "abc1234", "clean");
        assertEquals(
                "FAIL",
                allocVerdict.getClass().getMethod("verdictState").invoke(allocVerdict).toString());
        assertTrue(
                ((List<String>)
                                allocVerdict
                                        .getClass()
                                        .getMethod("failedGates")
                                        .invoke(allocVerdict))
                        .containsAll(List.of("gcAllocMBps", "onePercentLowFps")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void plantedFault15x90msGpuFreezeCsvWithConcurrentGcIsHardRejected(@TempDir Path bundleDir)
            throws Exception {
        // Planted Fault (i): 15 x 90ms GPU freezes in frames.csv with concurrent GC (stwGcCount=0,
        // rtP99=1.0ms)
        List<Object> rows = new ArrayList<>();
        Constructor<?> rowCtor = frameRowClass.getDeclaredConstructors()[0];
        for (int i = 1; i <= 1000; i++) {
            double frameMs = (i % 60 == 0 && i <= 900) ? 90.0 : 10.0; // exactly 15 x 90ms freezes
            rows.add(rowCtor.newInstance("seg1", (long) i, frameMs, 1.0, 0.0));
        }
        String csvText =
                (String) evalClass.getMethod("formatFramesCsv", List.class).invoke(null, rows);
        List<Object> parsedRows =
                (List<Object>)
                        evalClass.getMethod("parseFramesCsv", String.class).invoke(null, csvText);
        Object rawStats =
                evalClass
                        .getMethod("computeRawFrameStats", List.class, thresholdsClass)
                        .invoke(null, parsedRows, defaultThresholds);
        assertEquals(
                15, (int) rawStats.getClass().getMethod("frameSpikesOver50Ms").invoke(rawStats));
        assertEquals(0, (int) rawStats.getClass().getMethod("droppedFrameCount").invoke(rawStats));

        Object baseEnvMetrics =
                newMetrics(
                        "nonce-freeze",
                        4242L,
                        "head123",
                        "clean",
                        false,
                        "warm",
                        30,
                        false,
                        true,
                        false,
                        false,
                        false,
                        false,
                        260,
                        "G1 Concurrent GC",
                        1000,
                        0,
                        95.0,
                        90.0,
                        0,
                        0,
                        -1,
                        1.0,
                        1.4,
                        65.0,
                        180.0,
                        0L,
                        0L,
                        1.2,
                        18.0,
                        750.0,
                        0,
                        0,
                        56,
                        0L,
                        false,
                        true,
                        true,
                        ffSkipped,
                        oaSkipped,
                        0,
                        0,
                        false);
        Object freezeMetrics =
                metricsClass
                        .getMethod("withRawStats", rawStats.getClass())
                        .invoke(baseEnvMetrics, rawStats);

        Method evaluate =
                evalClass.getMethod(
                        "evaluate",
                        metricsClass,
                        thresholdsClass,
                        String.class,
                        String.class,
                        String.class);
        Object freezeVerdict =
                evaluate.invoke(
                        null, freezeMetrics, defaultThresholds, "nonce-freeze", "head123", "clean");
        assertFalse((boolean) freezeVerdict.getClass().getMethod("passed").invoke(freezeVerdict));
        assertEquals(
                "FAIL",
                freezeVerdict
                        .getClass()
                        .getMethod("verdictState")
                        .invoke(freezeVerdict)
                        .toString());
        List<String> failed =
                (List<String>)
                        freezeVerdict.getClass().getMethod("failedGates").invoke(freezeVerdict);
        assertTrue(
                failed.containsAll(List.of("onePercentLowFps", "frameSpikesOver50Ms")),
                "failed=" + failed);

        // Even over 2000 frames (so 15 freezes = 0.75% leaves raw 1% low = 100 FPS), 15 spikes w/
        // concurrent GC STILL FAIL!
        List<Object> rows2k = new ArrayList<>();
        for (int i = 1; i <= 2000; i++) {
            double frameMs = (i <= 15) ? 90.0 : 10.0;
            rows2k.add(rowCtor.newInstance("seg1", (long) i, frameMs, 1.0, 0.0));
        }
        Object stats2k =
                evalClass
                        .getMethod("computeRawFrameStats", List.class, thresholdsClass)
                        .invoke(null, rows2k, defaultThresholds);
        Object metrics2k =
                metricsClass
                        .getMethod("withRawStats", stats2k.getClass())
                        .invoke(baseEnvMetrics, stats2k);
        Object verdict2k =
                evaluate.invoke(
                        null, metrics2k, defaultThresholds, "nonce-freeze", "head123", "clean");
        assertEquals(
                "FAIL",
                verdict2k.getClass().getMethod("verdictState").invoke(verdict2k).toString());
        assertTrue(
                ((List<String>) verdict2k.getClass().getMethod("failedGates").invoke(verdict2k))
                        .contains("frameSpikesOver50Ms"));

        // Planted Fault (ii): Forged "passed":true verdict JSON alongside failing frames.csv MUST
        // FAIL verify-verdict!
        String envJson =
                (String)
                        evalClass
                                .getMethod(
                                        "serializeEnvJson",
                                        metricsClass,
                                        String.class,
                                        String.class)
                                .invoke(null, baseEnvMetrics, "frames.csv", "");
        Path csvFile = bundleDir.resolve("frames.csv");
        Path envFile = bundleDir.resolve("env.json");
        Path forgedVerdictFile = bundleDir.resolve("e2a_live_verdict.json");
        Files.writeString(csvFile, csvText, StandardCharsets.UTF_8);
        Files.writeString(envFile, envJson, StandardCharsets.UTF_8);

        Object forgedVerdict =
                evaluate.invoke(
                        null,
                        baseEnvMetrics,
                        defaultThresholds,
                        "nonce-freeze",
                        "head123",
                        "clean");
        String forgedJson =
                (String) forgedVerdict.getClass().getMethod("toJson").invoke(forgedVerdict);
        assertTrue(
                forgedJson.contains("\"passed\":true")
                        && forgedJson.contains("\"verdictState\":\"PASS\""),
                forgedJson);
        Files.writeString(forgedVerdictFile, forgedJson, StandardCharsets.UTF_8);

        Method verifyBundle =
                evalClass.getMethod(
                        "verifyVerdictBundle",
                        Path.class,
                        String.class,
                        String.class,
                        String.class,
                        boolean.class);
        List<String> forgedFailures =
                (List<String>)
                        verifyBundle.invoke(
                                null, forgedVerdictFile, "nonce-freeze", "head123", "clean", false);
        assertFalse(
                forgedFailures.isEmpty(),
                "Forged passed:true JSON with 15x90ms frames.csv MUST fail verification");
        assertTrue(forgedFailures.contains("recomputedState:FAIL"), "failures=" + forgedFailures);
        assertTrue(
                forgedFailures.contains("recomputed:frameSpikesOver50Ms"),
                "failures=" + forgedFailures);
        assertTrue(
                forgedFailures.contains("verdictTamperedSummaryMismatch"),
                "failures=" + forgedFailures);
    }

    @Test
    @SuppressWarnings("unchecked")
    void plantedFaultsQuickSkipBlankNonceDirtyWorktreeAndDroppedFramesAllFailVerifyVerdict(
            @TempDir Path dir) throws Exception {
        Method evaluate =
                evalClass.getMethod(
                        "evaluate",
                        metricsClass,
                        thresholdsClass,
                        String.class,
                        String.class,
                        String.class);
        Method verifyBundle =
                evalClass.getMethod(
                        "verifyVerdictBundle",
                        Path.class,
                        String.class,
                        String.class,
                        String.class,
                        boolean.class);
        Method verifyJson =
                evalClass.getMethod(
                        "verifyVerdictJson",
                        String.class,
                        String.class,
                        String.class,
                        String.class,
                        boolean.class);
        Constructor<?> rowCtor = frameRowClass.getDeclaredConstructors()[0];

        // Build clean contiguous 400-frame CSV (10ms frame, 0.9ms RT -> 100 FPS, 0 spikes, 0 drops)
        List<Object> cleanRows = new ArrayList<>();
        for (int i = 1; i <= 400; i++) {
            cleanRows.add(rowCtor.newInstance("seg1", (long) i, 10.0, 0.9, 0.0));
        }
        String cleanCsv =
                (String) evalClass.getMethod("formatFramesCsv", List.class).invoke(null, cleanRows);
        Object cleanStats =
                evalClass
                        .getMethod("computeRawFrameStats", List.class, thresholdsClass)
                        .invoke(null, cleanRows, defaultThresholds);
        Object cleanMetrics =
                metricsClass
                        .getMethod("withRawStats", cleanStats.getClass())
                        .invoke(baseGreenMetrics("nonce-ok", "h1", "clean", "warm"), cleanStats);

        // Write legitimate full sign-off bundle -> MUST PASS strict verifyVerdictBundle
        Path okDir = dir.resolve("ok");
        Files.createDirectories(okDir);
        writeBundle(okDir, cleanMetrics, cleanCsv, "nonce-ok", "h1", "clean", evaluate);
        List<String> okFailures =
                (List<String>)
                        verifyBundle.invoke(
                                null,
                                okDir.resolve("e2a_live_verdict.json"),
                                "nonce-ok",
                                "h1",
                                "clean",
                                false);
        assertTrue(okFailures.isEmpty(), "Clean full sign-off bundle must pass: " + okFailures);

        // Planted Fault (iv): Blank --nonce MUST fail both verifyVerdictJson & verifyVerdictBundle!
        List<String> blankNonceFail =
                (List<String>)
                        verifyBundle.invoke(
                                null,
                                okDir.resolve("e2a_live_verdict.json"),
                                "",
                                "h1",
                                "clean",
                                false);
        assertTrue(
                blankNonceFail.contains("nonceRequired"),
                "Blank nonce must fail: " + blankNonceFail);
        List<String> wsNonceFail =
                (List<String>)
                        verifyJson.invoke(
                                null,
                                "   ",
                                "h1",
                                "clean",
                                Files.readString(okDir.resolve("e2a_live_verdict.json")),
                                false);
        assertTrue(
                wsNonceFail.contains("nonceRequired"),
                "Whitespace nonce must fail: " + wsNonceFail);

        // Planted Fault (iii): --quick / --skip-* / <30s flight (signoffEligible=false) MUST fail
        // verify-verdict!
        Object quickMetrics =
                newMetrics(
                        "nonce-quick",
                        4242L,
                        "h1",
                        "clean",
                        false,
                        "warm",
                        10,
                        false,
                        false,
                        false,
                        false,
                        false,
                        false,
                        260,
                        "G1 Young Generation",
                        400,
                        0,
                        100.0,
                        100.0,
                        0,
                        0,
                        -1,
                        0.9,
                        1.0,
                        80.0,
                        200.0,
                        0L,
                        0L,
                        1.0,
                        15.0,
                        700.0,
                        0,
                        0,
                        56,
                        0L,
                        false,
                        true,
                        true,
                        ffSkipped,
                        oaSkipped,
                        0,
                        0,
                        false);
        Path quickDir = dir.resolve("quick");
        Files.createDirectories(quickDir);
        writeBundle(quickDir, quickMetrics, cleanCsv, "nonce-quick", "h1", "clean", evaluate);
        List<String> quickFail =
                (List<String>)
                        verifyBundle.invoke(
                                null,
                                quickDir.resolve("e2a_live_verdict.json"),
                                "nonce-quick",
                                "h1",
                                "clean",
                                false);
        assertTrue(
                quickFail.contains("signoffEligible"),
                "--quick must fail verify-verdict: " + quickFail);
        assertTrue(
                quickFail.contains("flightSeconds<30"),
                "<30s flight must fail verify-verdict: " + quickFail);

        // Dirty worktree MUST fail strict verify-verdict, and pass only with explicit
        // allowDirty=true
        Object dirtyMetrics =
                metricsClass
                        .getMethod("withRawStats", cleanStats.getClass())
                        .invoke(
                                baseGreenMetrics("nonce-dirty", "h1", "deadbeef1234", "warm"),
                                cleanStats);
        Path dirtyDir = dir.resolve("dirty");
        Files.createDirectories(dirtyDir);
        writeBundle(
                dirtyDir, dirtyMetrics, cleanCsv, "nonce-dirty", "h1", "deadbeef1234", evaluate);
        List<String> dirtyStrictFail =
                (List<String>)
                        verifyBundle.invoke(
                                null,
                                dirtyDir.resolve("e2a_live_verdict.json"),
                                "nonce-dirty",
                                "h1",
                                "deadbeef1234",
                                false);
        assertTrue(
                dirtyStrictFail.contains("dirtyDiffSha"),
                "Dirty worktree must fail strict sign-off: " + dirtyStrictFail);
        List<String> dirtyAllowed =
                (List<String>)
                        verifyBundle.invoke(
                                null,
                                dirtyDir.resolve("e2a_live_verdict.json"),
                                "nonce-dirty",
                                "h1",
                                "deadbeef1234",
                                true);
        assertTrue(
                dirtyAllowed.isEmpty(),
                "Explicit --allow-dirty should pass matching dirty SHA: " + dirtyAllowed);

        // Planted Fault (v): droppedFrameCount > 0 MUST fail BOTH evaluate() AND verify-verdict!
        List<Object> gappedRows = new ArrayList<>();
        for (int i = 1; i <= 400; i++) {
            long fi = i <= 200 ? i : (i + 5); // 5 dropped frames between 200 and 206!
            gappedRows.add(rowCtor.newInstance("seg1", fi, 10.0, 0.9, 0.0));
        }
        String gappedCsv =
                (String)
                        evalClass.getMethod("formatFramesCsv", List.class).invoke(null, gappedRows);
        Object gappedStats =
                evalClass
                        .getMethod("computeRawFrameStats", List.class, thresholdsClass)
                        .invoke(null, gappedRows, defaultThresholds);
        assertEquals(
                5, (int) gappedStats.getClass().getMethod("droppedFrameCount").invoke(gappedStats));
        Object droppedMetrics =
                metricsClass
                        .getMethod("withRawStats", gappedStats.getClass())
                        .invoke(baseGreenMetrics("nonce-drop", "h1", "clean", "warm"), gappedStats);
        Object dropVerdict =
                evaluate.invoke(
                        null, droppedMetrics, defaultThresholds, "nonce-drop", "h1", "clean");
        assertFalse((boolean) dropVerdict.getClass().getMethod("passed").invoke(dropVerdict));
        assertEquals(
                "FAIL",
                dropVerdict.getClass().getMethod("verdictState").invoke(dropVerdict).toString());
        assertTrue(
                ((List<String>) dropVerdict.getClass().getMethod("failedGates").invoke(dropVerdict))
                        .contains("droppedFrameCount"));

        Path dropDir = dir.resolve("drop");
        Files.createDirectories(dropDir);
        writeBundle(dropDir, droppedMetrics, gappedCsv, "nonce-drop", "h1", "clean", evaluate);
        List<String> dropVerifyFail =
                (List<String>)
                        verifyBundle.invoke(
                                null,
                                dropDir.resolve("e2a_live_verdict.json"),
                                "nonce-drop",
                                "h1",
                                "clean",
                                false);
        assertTrue(
                dropVerifyFail.contains("droppedFrameCount"),
                "Dropped frames must fail verify-verdict: " + dropVerifyFail);
    }

    @Test
    void extractsHotPassMaxVgprExcludingColdDebugBlitAndChecksFastFlightAndOfflineAudits()
            throws Exception {
        String isaJson =
                """
                {"passes":[
                  {"passName":"BLIT_VOXEL","analysis":{"vgprs":53}},
                  {"passName":"RASTER_TRANSLUCENT","analysis":{"vgprs":64}},
                  {"passName":"DEBUG_BLIT","analysis":{"vgprs":74}},
                  {"passName":"HAND_DEBUG_BLIT","analysis":{"vgprs":72}}
                ]}
                """;
        Method extractVgpr = evalClass.getMethod("extractMaxHotVgpr", String.class);
        Method isCold = evalClass.getMethod("isColdDebugPass", String.class);
        assertEquals(64, (int) extractVgpr.invoke(null, isaJson));
        assertTrue((boolean) isCold.invoke(null, "DEBUG_BLIT"));
        assertTrue((boolean) isCold.invoke(null, "HAND_DEBUG_BLIT"));
        assertFalse((boolean) isCold.invoke(null, "BLIT_VOXEL"));

        // Verify fast-flight and offline cache audits fail closed on defects (fwdRingMis=24 passes,
        // 25 fails!)
        Constructor<?> ffCtor = ffClass.getDeclaredConstructors()[0];
        Object edgeOkFf =
                ffCtor.newInstance(true, 90.0, 5, 4, 2, 0, 0, 24, 0, 0, 0, 4, 0, 0, 0, 0, 0, 0, 0);
        Object edgeOkMetrics =
                newMetrics(
                        "n-ff-24",
                        4242L,
                        "h1",
                        "clean",
                        false,
                        "warm",
                        30,
                        false,
                        true,
                        false,
                        false,
                        false,
                        false,
                        260,
                        "G1 Young Generation",
                        900,
                        0,
                        72.0,
                        30.0,
                        0,
                        0,
                        -1,
                        1.1,
                        2.0,
                        80.0,
                        200.0,
                        0L,
                        0L,
                        1.2,
                        12.0,
                        2400.0,
                        0,
                        0,
                        64,
                        0L,
                        false,
                        true,
                        true,
                        edgeOkFf,
                        oaSkipped,
                        0,
                        0,
                        false);
        Method evaluate =
                evalClass.getMethod(
                        "evaluate",
                        metricsClass,
                        thresholdsClass,
                        String.class,
                        String.class,
                        String.class);
        Object edgeOkVerdict =
                evaluate.invoke(null, edgeOkMetrics, defaultThresholds, "n-ff-24", "h1", "clean");
        assertTrue(
                (boolean) edgeOkVerdict.getClass().getMethod("passed").invoke(edgeOkVerdict),
                "2.45 GiB VRAM budget (2400 MiB <= 2508.8) and fwdRingMis=24 (with 0 holes & 0 settledRingMis) must pass");

        Object badFf =
                ffCtor.newInstance(
                        true, 90.0, 5, 14, 12, 18, 0, 25, 0, 51, 0, 882, 16, 4, 51, 0, 8, 2, 3);
        Object badOa =
                oaClass.getMethod("failed", String.class, String.class)
                        .invoke(null, "cache/pyramid_v5", "cli_rc=1");
        Object badAuditMetrics =
                newMetrics(
                        "n-aud",
                        4242L,
                        "h1",
                        "clean",
                        false,
                        "warm",
                        30,
                        false,
                        true,
                        false,
                        false,
                        false,
                        false,
                        260,
                        "G1 Young Generation",
                        900,
                        0,
                        72.0,
                        30.0,
                        0,
                        0,
                        -1,
                        1.1,
                        2.0,
                        80.0,
                        200.0,
                        0L,
                        0L,
                        1.2,
                        12.0,
                        2600.0,
                        0,
                        0,
                        64,
                        0L,
                        false,
                        true,
                        true,
                        badFf,
                        badOa,
                        2,
                        3,
                        false);
        Object badVerdict =
                evaluate.invoke(null, badAuditMetrics, defaultThresholds, "n-aud", "h1", "clean");
        assertFalse((boolean) badVerdict.getClass().getMethod("passed").invoke(badVerdict));
        @SuppressWarnings("unchecked")
        List<String> failed =
                (List<String>) badVerdict.getClass().getMethod("failedGates").invoke(badVerdict);
        assertTrue(
                failed.containsAll(
                        List.of(
                                "vramUsedMiB",
                                "fastFlightFwdHoles",
                                "fastFlightFwdRingLag",
                                "fastFlightTurnaroundHoles",
                                "fastFlightTurnaroundMissingSubchunks",
                                "fastFlightSettledHoles",
                                "fastFlightSettledRingLag",
                                "fastFlightSettledMissingSubchunks",
                                "fastFlightSettledStaleLod0",
                                "offlineAuditExecutionError",
                                "sprintFovRingChurn",
                                "underRoofLod1LeakCount")),
                "failed=" + failed);

        // handleVerifyVerdict without --nonce must exit 1 and emit nonceRequired in quoted JSON
        // array
        Path badVerdictFile = compiledDir.resolve("bad_verdict.json");
        Files.writeString(
                badVerdictFile,
                "{\"passed\":false,\"teardownVerified\":false}",
                StandardCharsets.UTF_8);
        Method handleVerify =
                cmdClass.getDeclaredMethod(
                        "handleVerifyVerdict",
                        Path.class,
                        List.class,
                        PrintStream.class,
                        PrintStream.class);
        handleVerify.setAccessible(true);
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc =
                (int)
                        handleVerify.invoke(
                                null,
                                repoRoot,
                                List.of(badVerdictFile.toString()),
                                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        assertEquals(1, rc);
        String stdout = outBuf.toString(StandardCharsets.UTF_8);
        assertTrue(
                stdout.contains("\"nonceRequired\""),
                "Missing --nonce must report nonceRequired: " + stdout);
    }

    @Test
    void readsPidMatchedCloseMetricsSidecarAndVerifiesPreFlightAndLane2Contracts(
            @TempDir Path fakeRepo) throws Exception {
        Path sidecar =
                fakeRepo.resolve("voxelc-adapter/run/cache/voxelc/lod/last_close_metrics.json");
        Files.createDirectories(sidecar.getParent());
        Files.writeString(sidecar, "{\"pid\":7777,\"exitFlushMs\":12.345,\"writtenBytes\":100}\n");

        Method readExit = cmdClass.getDeclaredMethod("readExitFlushMs", Path.class, long.class);
        readExit.setAccessible(true);
        assertEquals(12.345, (double) readExit.invoke(null, fakeRepo, 7777L), 1e-6);
        assertEquals(-1.0, (double) readExit.invoke(null, fakeRepo, 9999L), 1e-6);

        Method detectPreFlight =
                cmdClass.getDeclaredMethod(
                        "detectPreFlightHardFailure",
                        String.class,
                        boolean.class,
                        int.class,
                        long.class,
                        thresholdsClass);
        detectPreFlight.setAccessible(true);
        String cleanStatus =
                "{\"vvlEnabled\":false,\"debugAllocatorEnabled\":false,\"enableVsync\":false,\"maxFps\":260,\"vvlVoxelCErrorCount\":0}";
        assertEquals(
                null, detectPreFlight.invoke(null, cleanStatus, false, 56, 0L, defaultThresholds));
        assertEquals(
                "maxHotVgpr(68)",
                detectPreFlight.invoke(null, cleanStatus, false, 68, 0L, defaultThresholds));
        assertEquals(
                "localMemBytes(16)",
                detectPreFlight.invoke(null, cleanStatus, false, 56, 16L, defaultThresholds));

        // Lane-2 e2a_verdict.json validation requires non-blank nonce and clean dirtyDiffSha
        Method verifyJson =
                evalClass.getMethod(
                        "verifyVerdictJson",
                        String.class,
                        String.class,
                        String.class,
                        String.class);
        String lane2Json =
                """
                {"ok":true,"passed":true,"nonce":"n2","pid":42,"vvlVoxelCErrorCount":0,"fullMatrix":true,
                 "teardownVerified":true,"localMemBytes":0,"gitHead":"h2","dirtyDiffSha":"clean"}\
                """;
        @SuppressWarnings("unchecked")
        List<String> l2Ok = (List<String>) verifyJson.invoke(null, "n2", "h2", "clean", lane2Json);
        assertTrue(l2Ok.isEmpty(), "Clean Lane-2 verdict must pass: " + l2Ok);
        @SuppressWarnings("unchecked")
        List<String> l2BlankNonce =
                (List<String>) verifyJson.invoke(null, "", "h2", "clean", lane2Json);
        assertTrue(l2BlankNonce.contains("nonceRequired"));
        @SuppressWarnings("unchecked")
        List<String> l2Dirty =
                (List<String>)
                        verifyJson.invoke(
                                null,
                                "n2",
                                "h2",
                                "dirtysha",
                                lane2Json.replace("\"clean\"", "\"dirtysha\""));
        assertTrue(l2Dirty.contains("dirtyDiffSha"));
    }

    private static void writeBundle(
            Path dir,
            Object metrics,
            String csvText,
            String nonce,
            String head,
            String dirtySha,
            Method evaluate)
            throws Exception {
        Class<?> cliSupport = Class.forName("CliSupport", true, toolLoader);
        Method sha = cliSupport.getMethod("sha256Hex", String.class);
        String csvSha = (String) sha.invoke(null, csvText);
        String envJson =
                (String)
                                evalClass
                                        .getMethod(
                                                "serializeEnvJson",
                                                metricsClass,
                                                String.class,
                                                String.class)
                                        .invoke(null, metrics, "frames.csv", csvSha)
                        + "\n";
        String envSha = (String) sha.invoke(null, envJson);
        Object verdict = evaluate.invoke(null, metrics, defaultThresholds, nonce, head, dirtySha);
        verdict =
                verdict.getClass()
                        .getMethod(
                                "withArtifacts",
                                String.class,
                                String.class,
                                String.class,
                                String.class)
                        .invoke(verdict, "frames.csv", "env.json", csvSha, envSha);
        String verdictJson = (String) verdict.getClass().getMethod("toJson").invoke(verdict) + "\n";
        Files.writeString(dir.resolve("frames.csv"), csvText, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("env.json"), envJson, StandardCharsets.UTF_8);
        Files.writeString(
                dir.resolve("e2a_live_verdict.json"), verdictJson, StandardCharsets.UTF_8);
    }
}
