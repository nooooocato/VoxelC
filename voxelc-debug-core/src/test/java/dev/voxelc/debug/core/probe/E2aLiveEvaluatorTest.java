package dev.voxelc.debug.core.probe;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 unit &amp; contract tests directly compiling and exercising the single-source-of-truth
 * {@code tools/E2aLiveEvaluator.java} together with {@code tools/E2aLiveCommand.java},
 * {@code tools/ProbeCommand.java}, and {@code tools/VoxelCDebugCli.java}.
 */
final class E2aLiveEvaluatorTest {

    @TempDir
    static Path compiledDir;

    private static Path repoRoot;
    private static URLClassLoader toolLoader;
    private static Class<?> evalClass;
    private static Class<?> cmdClass;
    private static Class<?> thresholdsClass;
    private static Class<?> metricsClass;
    private static Object defaultThresholds;

    @BeforeAll
    static void compileToolsSingleSourceOfTruth() throws Exception {
        repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertTrue(repoRoot != null, "Could not locate repository root");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertTrue(compiler != null, "JDK javac compiler must be available");
        int rc = compiler.run(null, null, null,
                "-sourcepath", repoRoot.resolve("tools").toAbsolutePath().toString(),
                "-d", compiledDir.toString(),
                repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                repoRoot.resolve("tools/CliSupport.java").toString(),
                repoRoot.resolve("tools/HotEvalCommand.java").toString(),
                repoRoot.resolve("tools/ProbeCommand.java").toString(),
                repoRoot.resolve("tools/E2aLiveCommand.java").toString(),
                repoRoot.resolve("tools/E2aLiveEvaluator.java").toString(),
                repoRoot.resolve("tools/ScenarioRunnerCommand.java").toString());
        assertEquals(0, rc, "tools/*.java (including single-source E2aLiveEvaluator) must compile cleanly");

        toolLoader = new URLClassLoader(
                new URL[]{compiledDir.toUri().toURL()}, E2aLiveEvaluatorTest.class.getClassLoader());
        evalClass = Class.forName("E2aLiveEvaluator", true, toolLoader);
        cmdClass = Class.forName("E2aLiveCommand", true, toolLoader);
        thresholdsClass = Class.forName("E2aLiveEvaluator$Thresholds", true, toolLoader);
        metricsClass = Class.forName("E2aLiveEvaluator$LiveMetrics", true, toolLoader);
        defaultThresholds = thresholdsClass.getField("DEFAULT").get(null);
    }

    @AfterAll
    static void closeToolLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    private static Object newMetrics(
            String nonce, long pid, String gitHead, String dirtyDiffSha, boolean perfCompat,
            String flightMode, int flightSeconds, boolean keepRunning,
            boolean vvlEnabled, boolean debugAlloc, boolean perturbedByVvl, boolean enableVsync,
            int maxFps, String gcName, int sampleCount,
            double onePctLow, double voxelcAttributedOnePctLow, double pointOnePctLow,
            int spikesOver50, int attributedSpikes,
            double rtP99, double rtMax, double gcAlloc, double jvmTotalAlloc,
            double writeAmp, double exitFlushMs, double vramMiB,
            int horizonHoles, int vvlErrors, int maxHotVgpr, long localMemBytes,
            boolean semanticRun, boolean semanticPassed, boolean teardownVerified) throws Exception {
        Constructor<?> ctor = Arrays.stream(metricsClass.getDeclaredConstructors())
                .filter(c -> c.getParameterCount() == 44)
                .findFirst()
                .orElseThrow();
        return ctor.newInstance(
                nonce, pid, gitHead, dirtyDiffSha, perfCompat, flightMode, flightSeconds,
                keepRunning, vvlEnabled, debugAlloc, perturbedByVvl, enableVsync, maxFps, gcName,
                2560, 1440, 12, 128, sampleCount, 0, 18,
                onePctLow, voxelcAttributedOnePctLow, pointOnePctLow, spikesOver50, attributedSpikes,
                rtP99, rtMax, gcAlloc, jvmTotalAlloc, 14L, 120L,
                1024L, 2048L, writeAmp, exitFlushMs, vramMiB,
                horizonHoles, vvlErrors, maxHotVgpr, localMemBytes,
                semanticRun, semanticPassed, teardownVerified);
    }

    private static Object baseGreenMetrics(String nonce, String gitHead, String dirtyDiffSha, String mode)
            throws Exception {
        return newMetrics(
                nonce, 4242L, gitHead, dirtyDiffSha, false, mode, 30, false,
                false, false, false, false, 260, "G1 Young Generation+G1 Old Generation", 1200,
                72.5, 74.0, 31.2, 1, 0,
                1.18, 2.45, 84.0, 240.0,
                1.4, 14.0, 780.5,
                0, 0, 64, 0L,
                false, true, true);
    }

    @Test
    void computesPercentilesMaxAndVoxelCAttributedSpikes() throws Exception {
        double[] frameMs = new double[1000];
        double[] rtMs = new double[1000];
        for (int i = 0; i < 1000; i++) {
            frameMs[i] = 8.0;
            rtMs[i] = 0.8;
        }
        for (int i = 990; i < 999; i++) {
            frameMs[i] = 15.0;
            rtMs[i] = 1.4;
        }
        frameMs[999] = 38.0;
        rtMs[999] = 1.45;

        Method lowFps = evalClass.getMethod("computePercentileLowFps", double[].class, double.class);
        Method pctMs = evalClass.getMethod("computePercentileMs", double[].class, double.class);
        Method maxMs = evalClass.getMethod("computeMaxMs", double[].class);
        Method countSpikes = evalClass.getMethod("countSpikesOverMs", double[].class, double.class);
        Method countAttr = evalClass.getMethod(
                "countVoxelCAttributedSpikes", double[].class, double[].class, double.class, double.class);

        assertEquals(1000.0 / 15.0, (double) lowFps.invoke(null, frameMs, 0.99), 0.5);
        assertEquals(1000.0 / 38.0, (double) lowFps.invoke(null, frameMs, 0.999), 0.5);
        assertEquals(1.4, (double) pctMs.invoke(null, rtMs, 0.99), 0.05);
        assertEquals(1.45, (double) maxMs.invoke(null, rtMs), 1e-6);
        assertEquals(0, (int) countSpikes.invoke(null, frameMs, 50.0));

        // External G1GC/host >50ms frame spike where VoxelC RT stayed <= 5ms is NOT attributed to VoxelC.
        frameMs[500] = 62.5;
        rtMs[500] = 1.2;
        assertEquals(1, (int) countSpikes.invoke(null, frameMs, 50.0));
        assertEquals(0, (int) countAttr.invoke(null, frameMs, rtMs, 50.0, 5.0));

        // Genuine VoxelC RT spike >5ms during >50ms frame IS attributed to VoxelC.
        frameMs[501] = 65.0;
        rtMs[501] = 18.5;
        assertEquals(1, (int) countAttr.invoke(null, frameMs, rtMs, 50.0, 5.0));
    }

    @Test
    void computesGcExcludedVoxelCAttributedOnePercentLowAndReportsBothSimultaneously() throws Exception {
        double[] frameMs = new double[1000];
        double[] rtMs = new double[1000];
        double[] gcPauseMs = new double[1000];
        for (int i = 0; i < 1000; i++) {
            frameMs[i] = 10.0;
            rtMs[i] = 1.0;
        }
        // Inject 12 external G1GC STW pauses of 40ms where VoxelC RT stayed 1.1ms <= 5.0ms
        for (int i = 0; i < 12; i++) {
            frameMs[i * 50] = 50.0;
            gcPauseMs[i * 50] = 40.0;
            rtMs[i * 50] = 1.1;
        }
        Method rawLowFps = evalClass.getMethod("computePercentileLowFps", double[].class, double.class);
        Method attrLowFps = evalClass.getMethod(
                "computeGcExcludedOnePercentLowFps",
                double[].class, double[].class, double[].class, long.class, long.class, double.class);

        double raw = (double) rawLowFps.invoke(null, frameMs, 0.99);
        double attrExplicit = (double) attrLowFps.invoke(null, frameMs, rtMs, gcPauseMs, 12L, 480L, 5.0);
        double attrAggregate = (double) attrLowFps.invoke(null, frameMs, rtMs, null, 12L, 480L, 5.0);

        assertTrue(raw <= 25.0, "Raw 1% low must reflect the GC pauses: " + raw);
        assertTrue(attrExplicit >= 90.0, "GC-excluded 1% low with explicit GC pauses must recover: " + attrExplicit);
        assertTrue(attrAggregate >= 90.0, "GC-excluded 1% low with aggregate GC count/time must recover: " + attrAggregate);

        // When rtMs > 5.0ms (genuine VoxelC stall) or gcCount == 0, spikes are NOT excluded.
        double[] vcStallRt = rtMs.clone();
        for (int i = 0; i < 12; i++) {
            vcStallRt[i * 50] = 22.0;
        }
        double attrWithVoxelCStall = (double) attrLowFps.invoke(null, frameMs, vcStallRt, null, 12L, 480L, 5.0);
        double attrWithZeroGc = (double) attrLowFps.invoke(null, frameMs, rtMs, null, 0L, 0L, 5.0);
        assertTrue(attrWithVoxelCStall <= 25.0, "VoxelC-attributed RT spikes must NOT be excluded");
        assertEquals(raw, attrWithZeroGc, 1e-6, "Zero GC pauses must keep attributed == raw 1% low");
    }

    @Test
    void extractsHotPassMaxVgprExcludingColdDebugBlit() throws Exception {
        String isaJson = """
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
    }

    @Test
    @SuppressWarnings("unchecked")
    void passesGreenLane4AndKeepsSingleFrameOsGcTailNoiseDiagnostic() throws Exception {
        Method evaluate = evalClass.getMethod(
                "evaluate", metricsClass, thresholdsClass, String.class, String.class, String.class);
        Method validateJson = evalClass.getMethod(
                "validateVerdictJson", String.class, String.class, String.class, String.class);

        Object green = baseGreenMetrics("nonce-123", "abc1234", "deadbeef", "warm");
        Object verdict = evaluate.invoke(null, green, defaultThresholds, "nonce-123", "abc1234", "deadbeef");
        assertTrue((boolean) verdict.getClass().getMethod("passed").invoke(verdict));
        assertTrue(((List<String>) verdict.getClass().getMethod("failedGates").invoke(verdict)).isEmpty());
        String json = (String) verdict.getClass().getMethod("toJson").invoke(verdict);
        assertTrue(json.contains("\"passed\":true") && json.contains("\"perturbedByVvl\":false"));
        assertTrue(json.contains("\"onePercentLowFps\":")
                && json.contains("\"voxelcAttributedOnePercentLowFps\":")
                && json.contains("\"rtVoxelCP99Ms\":")
                && json.contains("\"voxelcAttributedSpikesOver50Ms\":")
                && json.contains("\"gcCollectionCount\":")
                && json.contains("\"gcCollectionTimeMs\":"));
        assertTrue((boolean) validateJson.invoke(null, "nonce-123", "abc1234", "deadbeef", json));

        // GC-perturbed raw 1% low (44.0) with healthy GC-excluded VoxelC-attributed 1% low (71.5) passes.
        Object gcPerturbed = newMetrics(
                "nonce-gc", 4242L, "abc1234", "deadbeef", false, "warm", 30, false,
                false, false, false, false, 260, "G1 Young Generation", 900,
                44.0, 71.5, 18.5, 2, 0,
                1.2, 3.5, 95.0, 280.0,
                1.1, 12.0, 820.0,
                0, 0, 64, 0L,
                false, true, true);
        Object gcVerdict = evaluate.invoke(null, gcPerturbed, defaultThresholds, "nonce-gc", "abc1234", "deadbeef");
        assertTrue((boolean) gcVerdict.getClass().getMethod("passed").invoke(gcVerdict));

        // Single-frame Windows preemption / G1GC Pause Remark hitting 0.1% low and RT max stays diagnostic.
        Object noisyTail = newMetrics(
                "nonce-tail", 4242L, "abc1234", "deadbeef", false, "warm", 30, false,
                false, false, false, false, 260, "G1 Young Generation", 900,
                64.0, 68.0, 18.5, 2, 0,
                1.2, 6.5, 95.0, 280.0,
                1.1, 12.0, 820.0,
                0, 0, 64, 0L,
                false, true, true);
        Object tailVerdict = evaluate.invoke(null, noisyTail, defaultThresholds, "nonce-tail", "abc1234", "deadbeef");
        assertTrue((boolean) tailVerdict.getClass().getMethod("passed").invoke(tailVerdict));

        // Host-dominated 1% low (e.g. 55.3 fps @ 1440p on 6C/12T with healthy VoxelC RT P99=1.106 ms and 0 attributed spikes)
        // stays diagnostic instead of deadlocking Lane-4 on external Vanilla/OS scheduling jitter.
        Object hostDominated = newMetrics(
                "nonce-host", 4242L, "abc1234", "deadbeef", false, "warm", 30, false,
                false, false, false, false, 260, "G1 Young Generation", 900,
                55.335, 55.335, 22.0, 1, 0,
                1.106, 2.8, 95.0, 280.0,
                1.1, 12.0, 820.0,
                0, 0, 64, 0L,
                false, true, true);
        Object hostVerdict = evaluate.invoke(null, hostDominated, defaultThresholds, "nonce-host", "abc1234", "deadbeef");
        assertTrue((boolean) hostVerdict.getClass().getMethod("passed").invoke(hostVerdict));
        List<String> hostWarnings = (List<String>) hostVerdict.getClass().getMethod("diagnosticWarnings").invoke(hostVerdict);
        assertTrue(hostWarnings.contains("onePercentLowFpsHostDominated"), "Expected host-noise warning: " + hostWarnings);
        String hostJson = (String) hostVerdict.getClass().getMethod("toJson").invoke(hostVerdict);
        assertTrue(hostJson.contains("\"diagnosticWarnings\":[\"onePercentLowFpsHostDominated\"]"), hostJson);

        // If VoxelC RT P99 breaches OR FPS collapses below the 45 fps catastrophic floor, onePercentLowFps STILL hard-fails.
        Object rtRegressed = newMetrics(
                "nonce-rt-bad", 4242L, "abc1234", "deadbeef", false, "warm", 30, false,
                false, false, false, false, 260, "G1 Young Generation", 900,
                55.3, 55.3, 22.0, 1, 0,
                2.1, 4.0, 95.0, 280.0,
                1.1, 12.0, 820.0,
                0, 0, 64, 0L,
                false, true, true);
        Object rtBadVerdict = evaluate.invoke(null, rtRegressed, defaultThresholds, "nonce-rt-bad", "abc1234", "deadbeef");
        assertFalse((boolean) rtBadVerdict.getClass().getMethod("passed").invoke(rtBadVerdict));
        List<String> rtBadFailed = (List<String>) rtBadVerdict.getClass().getMethod("failedGates").invoke(rtBadVerdict);
        assertTrue(rtBadFailed.containsAll(List.of("onePercentLowFps", "rtVoxelCP99Ms")), "Failed=" + rtBadFailed);

        Object catastrophicCollapse = newMetrics(
                "nonce-cat", 4242L, "abc1234", "deadbeef", false, "warm", 30, false,
                false, false, false, false, 260, "G1 Young Generation", 900,
                42.0, 42.0, 18.0, 0, 0,
                1.0, 2.0, 95.0, 280.0,
                1.1, 12.0, 820.0,
                0, 0, 64, 0L,
                false, true, true);
        Object catVerdict = evaluate.invoke(null, catastrophicCollapse, defaultThresholds, "nonce-cat", "abc1234", "deadbeef");
        assertFalse((boolean) catVerdict.getClass().getMethod("passed").invoke(catVerdict));
        List<String> catFailed = (List<String>) catVerdict.getClass().getMethod("failedGates").invoke(catVerdict);
        assertTrue(catFailed.contains("onePercentLowFps"), "Catastrophic <45 fps must hard-fail: " + catFailed);

        // --keep-running skips exitFlushMs & teardownVerified checks cleanly.
        Object keepRunning = newMetrics(
                "nonce-kr", 4242L, "abc1234", "deadbeef", false, "warm", 30, true,
                false, false, false, false, 260, "G1", 900,
                70.0, 72.0, 28.0, 0, 0,
                1.1, 2.0, 80.0, 200.0,
                1.0, -1.0, 700.0,
                0, 0, 64, 0L,
                false, true, false);
        Object krVerdict = evaluate.invoke(null, keepRunning, defaultThresholds, "nonce-kr", "abc1234", "deadbeef");
        assertTrue((boolean) krVerdict.getClass().getMethod("passed").invoke(krVerdict));
    }

    @Test
    @SuppressWarnings("unchecked")
    void failsMechanicallyOnVvlPerturbationVsyncLowSamplesStaleGitOrThresholdBreach() throws Exception {
        Method evaluate = evalClass.getMethod(
                "evaluate", metricsClass, thresholdsClass, String.class, String.class, String.class);
        Method validateJson = evalClass.getMethod(
                "validateVerdictJson", String.class, String.class, String.class, String.class);

        Object stale = baseGreenMetrics("nonce-1", "oldhead0", "diff1111", "warm");
        Object staleVerdict = evaluate.invoke(null, stale, defaultThresholds, "nonce-1", "newhead9", "diff1111");
        assertFalse((boolean) staleVerdict.getClass().getMethod("passed").invoke(staleVerdict));
        String staleJson = (String) staleVerdict.getClass().getMethod("toJson").invoke(staleVerdict);
        assertFalse((boolean) validateJson.invoke(null, "nonce-1", "newhead9", "diff1111", staleJson));

        Object bad = newMetrics(
                "nonce-1", 100L, "newhead9", "olddiff", false, "warm", 30, false,
                true, true, true, true, 60, "G1", 40,
                42.0, 42.0, 18.0, 3, 2,
                2.8, 9.5, 220.0, 390.0,
                8.5, 950.0, 2100.0,
                2, 1, 68, 16L,
                true, false, false);
        Object breach = evaluate.invoke(null, bad, defaultThresholds, "nonce-1", "newhead9", "newdiff");
        assertFalse((boolean) breach.getClass().getMethod("passed").invoke(breach));
        List<String> failed = (List<String>) breach.getClass().getMethod("failedGates").invoke(breach);
        assertTrue(failed.containsAll(List.of(
                "dirtyDiffSha", "teardownVerified", "perturbedByVvl", "enableVsync", "maxFpsCapped", "sampleCount",
                "onePercentLowFps", "rtVoxelCP99Ms", "voxelcAttributedSpikesOver50Ms",
                "gcAllocMBps", "vclodWriteAmp", "exitFlushMs",
                "vramUsedMiB", "horizonHoleCount", "vvlVoxelCErrorCount", "maxHotVgpr",
                "localMemBytes", "semanticOraclesPassed")));

        // Verify Lane-2 e2a_verdict.json validation uses actual "localMemBytes" key from ProbeCommand
        Method verifyJson = evalClass.getMethod(
                "verifyVerdictJson", String.class, String.class, String.class, String.class);
        String lane2Json = """
                {"ok":true,"passed":true,"nonce":"n2","pid":42,"vvlVoxelCErrorCount":0,
                 "teardownVerified":true,"localMemBytes":0,"gitHead":"h2","dirtyDiffSha":"d2"}""";
        assertTrue(((List<String>) verifyJson.invoke(null, "n2", "h2", "d2", lane2Json)).isEmpty());
        assertFalse(((List<String>) verifyJson.invoke(null, "n2", "h2", "stale", lane2Json)).isEmpty());
        List<String> lane2LocalMemFail = (List<String>) verifyJson.invoke(
                null, "n2", "h2", "d2", lane2Json.replace("\"localMemBytes\":0", "\"localMemBytes\":16"));
        assertTrue(lane2LocalMemFail.contains("localMemBytes"), "Lane-2 non-zero localMemBytes must fail");

        String lane2PartialJson = """
                {"ok":true,"passed":true,"nonce":"n2","pid":42,"vvlVoxelCErrorCount":0,"fullMatrix":false,
                 "teardownVerified":true,"localMemBytes":0,"gitHead":"h2","dirtyDiffSha":"d2"}""";
        List<String> partialFail = (List<String>) verifyJson.invoke(null, "n2", "h2", "d2", lane2PartialJson);
        assertTrue(partialFail.contains("partialMatrix"), "Filtered Lane-2 e2a-run must fail formal verify-verdict");
        assertTrue(((List<String>) verifyJson.invoke(
                null, "n2", "h2", "d2", lane2PartialJson.replace("\"fullMatrix\":false", "\"fullMatrix\":true"))).isEmpty());

        // Verify handleVerifyVerdict emits valid quoted JSON string array on failure
        Path badVerdictFile = compiledDir.resolve("bad_verdict.json");
        Files.writeString(badVerdictFile, "{\"passed\":false,\"teardownVerified\":false}", StandardCharsets.UTF_8);
        Method handleVerify = cmdClass.getDeclaredMethod(
                "handleVerifyVerdict", Path.class, List.class, PrintStream.class, PrintStream.class);
        handleVerify.setAccessible(true);
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc = (int) handleVerify.invoke(null, repoRoot, List.of(badVerdictFile.toString()),
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        assertEquals(1, rc);
        String stdout = outBuf.toString(StandardCharsets.UTF_8);
        assertTrue(stdout.contains("\"failures\":[\"passed\","), "Failure array must emit valid quoted JSON: " + stdout);
    }

    @Test
    @SuppressWarnings("unchecked")
    void failsFastFlightAuditGatesOnFragmentedLod1MissingSubchunksOrRingLag() throws Exception {
        Class<?> ffClass = Class.forName("E2aLiveEvaluator$FastFlightAudit", true, toolLoader);
        Constructor<?> ffCtor = ffClass.getDeclaredConstructors()[0];
        Constructor<?> fullMetricsCtor = Arrays.stream(metricsClass.getDeclaredConstructors())
                .filter(c -> c.getParameterCount() == 45)
                .findFirst()
                .orElseThrow();
        Method evaluate = evalClass.getMethod(
                "evaluate", metricsClass, thresholdsClass, String.class, String.class, String.class);

        Object cleanFf = ffCtor.newInstance(
                true, 90.0, 5, 2, 1,
                0, 0, 4, 0,
                0, 0, 2, 0, 0,
                0, 0, 0, 0, 0);
        Object cleanMetrics = fullMetricsCtor.newInstance(
                "n-ff-ok", 4242L, "h1", "d1", false, "warm", 30, false,
                false, false, false, false, 260, "G1", 2560, 1440, 12, 128, 900, 0, 18,
                72.0, 74.0, 30.0, 0, 0, 1.1, 2.0, 80.0, 200.0, 10L, 80L,
                1024L, 2048L, 1.2, 12.0, 780.0, 0, 0, 64, 0L, false, true, true, cleanFf);
        Object cleanVerdict = evaluate.invoke(null, cleanMetrics, defaultThresholds, "n-ff-ok", "h1", "d1");
        assertTrue((boolean) cleanVerdict.getClass().getMethod("passed").invoke(cleanVerdict));
        String cleanJson = (String) cleanVerdict.getClass().getMethod("toJson").invoke(cleanVerdict);
        assertTrue(cleanJson.contains("\"fastFlightAudit\":{\"executed\":true"), cleanJson);

        Object badFf = ffCtor.newInstance(
                true, 90.0, 5, 14, 12,
                18, 0, 24, 0,
                51, 0, 882, 16, 4,
                51, 0, 8, 2, 3);
        Object badMetrics = fullMetricsCtor.newInstance(
                "n-ff-bad", 4242L, "h1", "d1", false, "warm", 30, false,
                false, false, false, false, 260, "G1", 2560, 1440, 12, 128, 900, 0, 18,
                72.0, 74.0, 30.0, 0, 0, 1.1, 2.0, 80.0, 200.0, 10L, 80L,
                1024L, 2048L, 1.2, 12.0, 780.0, 0, 0, 64, 0L, false, true, true, badFf);
        Object badVerdict = evaluate.invoke(null, badMetrics, defaultThresholds, "n-ff-bad", "h1", "d1");
        assertFalse((boolean) badVerdict.getClass().getMethod("passed").invoke(badVerdict));
        List<String> failed = (List<String>) badVerdict.getClass().getMethod("failedGates").invoke(badVerdict);
        assertTrue(failed.containsAll(List.of(
                "fastFlightFwdHoles", "fastFlightFwdRingLag",
                "fastFlightTurnaroundHoles", "fastFlightTurnaroundMissingSubchunks",
                "fastFlightSettledHoles", "fastFlightSettledRingLag",
                "fastFlightSettledMissingSubchunks", "fastFlightSettledStaleLod0")),
                "Unexpected failedGates: " + failed);
    }

    @Test
    void readsPidMatchedCloseMetricsSidecarAndVerifiesToolRouting(@TempDir Path fakeRepo) throws Exception {
        Path sidecar = fakeRepo.resolve("voxelc-adapter/run/cache/voxelc/lod/last_close_metrics.json");
        Files.createDirectories(sidecar.getParent());
        Files.writeString(sidecar, "{\"pid\":7777,\"exitFlushMs\":12.345,\"writtenBytes\":100}\n");

        Method readExit = cmdClass.getDeclaredMethod("readExitFlushMs", Path.class, long.class);
        readExit.setAccessible(true);
        assertEquals(12.345, (double) readExit.invoke(null, fakeRepo, 7777L), 1e-6);
        assertEquals(-1.0, (double) readExit.invoke(null, fakeRepo, 9999L), 1e-6);

        String gradle = Files.readString(repoRoot.resolve("voxelc-adapter/build.gradle"));
        assertTrue(gradle.contains("'voxelc.perfCompat'") && gradle.contains("'false'"));
        assertTrue(gradle.contains("'-Xms8G'") && gradle.contains("'-XX:+UseCompactObjectHeaders'"),
                "Lane-4 client VM args must standardize -Xms8G and -XX:+UseCompactObjectHeaders (JEP 519)");
        assertTrue(gradle.contains("automationEnabled ? '-Xms8G' : '-Xms1G'"),
                "Interactive client runs must default to -Xms1G while Lane-4 automation retains -Xms8G");
        assertFalse(gradle.contains("(!automationEnabled).toString()"));

        String cli = Files.readString(repoRoot.resolve("tools/E2aLiveCommand.java"));
        assertTrue(cli.contains("E2aLiveEvaluator.Thresholds.DEFAULT"),
                "E2aLiveCommand must consume E2aLiveEvaluator directly with zero duplicated thresholds");
        assertTrue(cli.contains("args.contains(\"--with-vvl\")") && cli.contains("args.contains(\"--with-semantic\")"));
        assertFalse(cli.contains("extractStr(statusEnd, \"e2aNonce\", nonce)"),
                "E2aLiveCommand must never silently fall back to expected nonce when client fails to echo e2aNonce");

        String probeCmd = Files.readString(repoRoot.resolve("tools/ProbeCommand.java"));
        assertFalse(probeCmd.contains("AsyncTransfer"));
        assertTrue(probeCmd.contains("RingStagingBelt") && probeCmd.contains("\\\"T-P\\\""));

        Method detectPreFlight = cmdClass.getDeclaredMethod(
                "detectPreFlightHardFailure", String.class, boolean.class, int.class, long.class, thresholdsClass);
        detectPreFlight.setAccessible(true);
        String cleanStatus = "{\"vvlEnabled\":false,\"debugAllocatorEnabled\":false,\"enableVsync\":false,\"maxFps\":260,\"vvlVoxelCErrorCount\":0}";
        assertEquals(null, detectPreFlight.invoke(null, cleanStatus, false, 56, 0L, defaultThresholds));
        assertEquals("maxHotVgpr(68)", detectPreFlight.invoke(null, cleanStatus, false, 68, 0L, defaultThresholds));
        assertEquals("localMemBytes(16)", detectPreFlight.invoke(null, cleanStatus, false, 56, 16L, defaultThresholds));
        assertEquals("enableVsync", detectPreFlight.invoke(
                null, cleanStatus.replace("\"enableVsync\":false", "\"enableVsync\":true"), false, 56, 0L, defaultThresholds));
        assertEquals("perturbedByVvl", detectPreFlight.invoke(
                null, cleanStatus.replace("\"vvlEnabled\":false", "\"vvlEnabled\":true"), false, 56, 0L, defaultThresholds));
        assertEquals(null, detectPreFlight.invoke(
                null, cleanStatus.replace("\"vvlEnabled\":false", "\"vvlEnabled\":true"), true, 56, 0L, defaultThresholds));
    }

    @Test
    @SuppressWarnings("unchecked")
    void offlineCacheAuditGatesStaleEpochStrataBreakAndWaterStepDefects() throws Exception {
        Class<?> ffClass = Class.forName("E2aLiveEvaluator$FastFlightAudit", true, toolLoader);
        Object ffSkipped = ffClass.getField("SKIPPED").get(null);
        Class<?> oaClass = Class.forName("E2aLiveEvaluator$OfflineCacheAudit", true, toolLoader);
        Constructor<?> oaCtor = oaClass.getDeclaredConstructor(
                boolean.class, String.class, int.class, int.class, int.class, int.class, int.class, long.class, List.class);
        Constructor<?> fullMetricsCtor = Arrays.stream(metricsClass.getDeclaredConstructors())
                .filter(c -> c.getParameterCount() == 46)
                .findFirst()
                .orElseThrow();

        Object cleanOa = oaCtor.newInstance(true, "cache/pyramid_v5", 0, 0, 0, 0, 0, 420L, List.of());
        Object cleanMetrics = fullMetricsCtor.newInstance(
                "n-oa-ok", 4242L, "h1", "d1", false, "cold", 10, false,
                false, false, false, false, 260, "G1", 2560, 1440, 12, 128, 900, 0, 18,
                72.0, 74.0, 30.0, 0, 0, 1.1, 2.0, 80.0, 200.0, 10L, 80L,
                1024L, 2048L, 1.2, 12.0, 780.0, 0, 0, 64, 0L, false, true, true, ffSkipped, cleanOa);
        Method evaluate = evalClass.getMethod("evaluate", metricsClass, thresholdsClass, String.class, String.class, String.class);
        Object okVerdict = evaluate.invoke(null, cleanMetrics, defaultThresholds, "n-oa-ok", "h1", "d1");
        assertTrue((boolean) okVerdict.getClass().getMethod("passed").invoke(okVerdict));
        String okJson = (String) okVerdict.getClass().getMethod("toJson").invoke(okVerdict);
        assertTrue(okJson.contains("\"offlineCacheAudit\":{\"executed\":true"), okJson);

        Object badOa = oaCtor.newInstance(true, "cache/pyramid_v5", 1, 2, 3, 1, 4, 512L, List.of("CROSS_LOD_WATER_STEP@3,3"));
        Object badMetrics = fullMetricsCtor.newInstance(
                "n-oa-bad", 4242L, "h1", "d1", false, "warm", 10, false,
                false, false, false, false, 260, "G1", 2560, 1440, 12, 128, 900, 0, 18,
                72.0, 74.0, 30.0, 0, 0, 1.1, 2.0, 80.0, 200.0, 10L, 80L,
                1024L, 2048L, 1.2, 12.0, 780.0, 0, 0, 64, 0L, false, true, true, ffSkipped, badOa);
        Object badVerdict = evaluate.invoke(null, badMetrics, defaultThresholds, "n-oa-bad", "h1", "d1");
        assertFalse((boolean) badVerdict.getClass().getMethod("passed").invoke(badVerdict));
        List<String> failed = (List<String>) badVerdict.getClass().getMethod("failedGates").invoke(badVerdict);
        assertTrue(failed.containsAll(List.of(
                "offlineAuditStaleEpoch",
                "offlineAuditVerticalStrataBreak",
                "offlineAuditWaterElevationStep")), "Unexpected failedGates: " + failed);

        Method failedFactory = oaClass.getMethod("failed", String.class, String.class);
        Object errOa = failedFactory.invoke(null, "cache/pyramid_v5", "cli_rc=1");
        Object errMetrics = fullMetricsCtor.newInstance(
                "n-oa-err", 4242L, "h1", "d1", false, "warm", 10, false,
                false, false, false, false, 260, "G1", 2560, 1440, 12, 128, 900, 0, 18,
                72.0, 74.0, 30.0, 0, 0, 1.1, 2.0, 80.0, 200.0, 10L, 80L,
                1024L, 2048L, 1.2, 12.0, 780.0, 0, 0, 64, 0L, false, true, true, ffSkipped, errOa);
        Object errVerdict = evaluate.invoke(null, errMetrics, defaultThresholds, "n-oa-err", "h1", "d1");
        assertFalse((boolean) errVerdict.getClass().getMethod("passed").invoke(errVerdict));
        List<String> errFailed = (List<String>) errVerdict.getClass().getMethod("failedGates").invoke(errVerdict);
        assertTrue(errFailed.contains("offlineAuditExecutionError"), "Must fail closed on audit CLI error: " + errFailed);
    }

    @Test
    @SuppressWarnings("unchecked")
    void tightenedExitFlushDeadlineAndSemanticProbeGates() throws Exception {
        double maxExitFlushMs = (double) thresholdsClass.getMethod("maxExitFlushMs").invoke(defaultThresholds);
        assertEquals(100.0, maxExitFlushMs, 1e-6, "Track T-1 tightens exitFlushMs budget to 100.0 ms");

        Class<?> ffClass = Class.forName("E2aLiveEvaluator$FastFlightAudit", true, toolLoader);
        Object ffSkipped = ffClass.getField("SKIPPED").get(null);
        Class<?> oaClass = Class.forName("E2aLiveEvaluator$OfflineCacheAudit", true, toolLoader);
        Object oaSkipped = oaClass.getField("SKIPPED").get(null);
        Constructor<?> full48Ctor = Arrays.stream(metricsClass.getDeclaredConstructors())
                .filter(c -> c.getParameterCount() == 48)
                .findFirst()
                .orElseThrow();
        Method evaluate = evalClass.getMethod("evaluate", metricsClass, thresholdsClass, String.class, String.class, String.class);

        Object borderPass = full48Ctor.newInstance(
                "n-t1-ok", 4242L, "h1", "d1", false, "warm", 10, false,
                false, false, false, false, 260, "G1", 2560, 1440, 12, 128, 900, 0, 18,
                72.0, 74.0, 30.0, 0, 0, 1.1, 2.0, 80.0, 200.0, 10L, 80L,
                1024L, 2048L, 1.2, 99.5, 780.0, 0, 0, 64, 0L, false, true, true,
                ffSkipped, oaSkipped, 0, 0);
        Object okVerdict = evaluate.invoke(null, borderPass, defaultThresholds, "n-t1-ok", "h1", "d1");
        assertTrue((boolean) okVerdict.getClass().getMethod("passed").invoke(okVerdict));

        Object flushSlow = full48Ctor.newInstance(
                "n-t1-flush", 4242L, "h1", "d1", false, "warm", 10, false,
                false, false, false, false, 260, "G1", 2560, 1440, 12, 128, 900, 0, 18,
                72.0, 74.0, 30.0, 0, 0, 1.1, 2.0, 80.0, 200.0, 10L, 80L,
                1024L, 2048L, 1.2, 105.0, 780.0, 0, 0, 64, 0L, false, true, true,
                ffSkipped, oaSkipped, 0, 0);
        Object flushVerdict = evaluate.invoke(null, flushSlow, defaultThresholds, "n-t1-flush", "h1", "d1");
        assertFalse((boolean) flushVerdict.getClass().getMethod("passed").invoke(flushVerdict));
        assertTrue(((List<String>) flushVerdict.getClass().getMethod("failedGates").invoke(flushVerdict))
                .contains("exitFlushMs"));

        Object churnBad = full48Ctor.newInstance(
                "n-t1-churn", 4242L, "h1", "d1", false, "warm", 10, false,
                false, false, false, false, 260, "G1", 2560, 1440, 12, 128, 900, 0, 18,
                72.0, 74.0, 30.0, 0, 0, 1.1, 2.0, 80.0, 200.0, 10L, 80L,
                1024L, 2048L, 1.2, 12.0, 780.0, 0, 0, 64, 0L, false, true, true,
                ffSkipped, oaSkipped, 3, 0);
        Object churnVerdict = evaluate.invoke(null, churnBad, defaultThresholds, "n-t1-churn", "h1", "d1");
        assertFalse((boolean) churnVerdict.getClass().getMethod("passed").invoke(churnVerdict));
        assertTrue(((List<String>) churnVerdict.getClass().getMethod("failedGates").invoke(churnVerdict))
                .contains("sprintFovRingChurn"));

        Object leakBad = full48Ctor.newInstance(
                "n-t1-leak", 4242L, "h1", "d1", false, "warm", 10, false,
                false, false, false, false, 260, "G1", 2560, 1440, 12, 128, 900, 0, 18,
                72.0, 74.0, 30.0, 0, 0, 1.1, 2.0, 80.0, 200.0, 10L, 80L,
                1024L, 2048L, 1.2, 12.0, 780.0, 0, 0, 64, 0L, false, true, true,
                ffSkipped, oaSkipped, 0, 2);
        Object leakVerdict = evaluate.invoke(null, leakBad, defaultThresholds, "n-t1-leak", "h1", "d1");
        assertFalse((boolean) leakVerdict.getClass().getMethod("passed").invoke(leakVerdict));
        assertTrue(((List<String>) leakVerdict.getClass().getMethod("failedGates").invoke(leakVerdict))
                .contains("underRoofLod1LeakCount"));

        Method verifyJson = evalClass.getMethod(
                "verifyVerdictJson", String.class, String.class, String.class, String.class);
        String legacyJson = """
                {"ok":true,"passed":true,"nonce":"n2","pid":42,"vvlVoxelCErrorCount":0,
                 "teardownVerified":true,"localMemBytes":0,"gitHead":"h2","dirtyDiffSha":"d2"}""";
        assertTrue(((List<String>) verifyJson.invoke(null, "n2", "h2", "d2", legacyJson)).isEmpty());

        String t1GreenJson = """
                {"ok":true,"passed":true,"nonce":"n2","pid":42,"vvlVoxelCErrorCount":0,
                 "teardownVerified":true,"localMemBytes":0,"gitHead":"h2","dirtyDiffSha":"d2",
                 "sprintFovRingChurn":0,"underRoofLod1LeakCount":0}""";
        assertTrue(((List<String>) verifyJson.invoke(null, "n2", "h2", "d2", t1GreenJson)).isEmpty());
        assertTrue(((List<String>) verifyJson.invoke(null, "n2", "h2", "d2",
                t1GreenJson.replace("\"sprintFovRingChurn\":0", "\"sprintFovRingChurn\":2")))
                .contains("sprintFovRingChurn"));
        assertTrue(((List<String>) verifyJson.invoke(null, "n2", "h2", "d2",
                t1GreenJson.replace("\"underRoofLod1LeakCount\":0", "\"underRoofLod1LeakCount\":4")))
                .contains("underRoofLod1LeakCount"));
    }
}
