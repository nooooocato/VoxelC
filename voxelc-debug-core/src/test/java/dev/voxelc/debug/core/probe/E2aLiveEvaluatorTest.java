package dev.voxelc.debug.core.probe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-phase unit tests for {@link E2aLiveEvaluator}: percentile computation, threshold gating,
 * stale {@code gitHead}/{@code dirtyDiffSha} mechanical failure, and default-OFF {@code perfCompat}.
 */
final class E2aLiveEvaluatorTest {

    @Test
    void computesOnePercentLowPointOnePercentLowP99AndSpikeCounts() {
        double[] frameMs = new double[1000];
        double[] rtMs = new double[1000];
        for (int i = 0; i < 1000; i++) {
            frameMs[i] = 8.0; // 125 FPS steady
            rtMs[i] = 0.8;
        }
        // Inject 10 slow frames (top 1% = 15.0 ms -> ~66.7 FPS) and 1 worst frame (28.0 ms -> ~35.7 FPS)
        for (int i = 990; i < 999; i++) {
            frameMs[i] = 15.0;
            rtMs[i] = 1.4;
        }
        frameMs[999] = 28.0;
        rtMs[999] = 1.45;

        assertEquals(1000.0 / 15.0, E2aLiveEvaluator.computePercentileLowFps(frameMs, 0.99), 0.5);
        assertEquals(1000.0 / 28.0, E2aLiveEvaluator.computePercentileLowFps(frameMs, 0.999), 0.5);
        assertEquals(1.4, E2aLiveEvaluator.computePercentileMs(rtMs, 0.99), 0.05);
        assertEquals(0, E2aLiveEvaluator.countSpikesOverMs(frameMs, 50.0));

        frameMs[500] = 62.5;
        assertEquals(1, E2aLiveEvaluator.countSpikesOverMs(frameMs, 50.0));
    }

    @Test
    void passesWhenAllThresholdsFreshnessAndTeardownAreGreen() {
        E2aLiveEvaluator.LiveMetrics metrics = new E2aLiveEvaluator.LiveMetrics(
                "nonce-123", 4242L, "abc1234", "deadbeef", false,
                2560, 1440, 12, 128,
                72.5, 41.2, 0, 1.18, 34.0, 2.1, 140.0,
                0, 0, 0, 0, 0, 64, 0L, true, true);
        E2aLiveEvaluator.Verdict verdict = E2aLiveEvaluator.evaluate(
                metrics, E2aLiveEvaluator.Thresholds.DEFAULT, "nonce-123", "abc1234", "deadbeef");

        assertTrue(verdict.passed(), "Expected green verdict, failedGates=" + verdict.failedGates());
        assertTrue(verdict.failedGates().isEmpty());
        String json = verdict.toJson();
        assertTrue(json.contains("\"passed\":true"));
        assertTrue(json.contains("\"gitHead\":\"abc1234\""));
        assertTrue(json.contains("\"teardownVerified\":true"));
        assertTrue(E2aLiveEvaluator.validateVerdictJson("nonce-123", "abc1234", "deadbeef", json));
    }

    @Test
    void failsMechanicallyOnStaleGitHeadOrDirtyDiffOrThresholdBreach() {
        E2aLiveEvaluator.LiveMetrics greenMetrics = new E2aLiveEvaluator.LiveMetrics(
                "nonce-1", 100L, "oldhead0", "diff1111", false,
                2560, 1440, 12, 128,
                80.0, 45.0, 0, 0.9, 25.0, 1.5, 110.0,
                0, 0, 0, 0, 0, 64, 0L, true, true);
        E2aLiveEvaluator.Verdict staleVerdict = E2aLiveEvaluator.evaluate(
                greenMetrics, E2aLiveEvaluator.Thresholds.DEFAULT, "nonce-1", "newhead9", "diff1111");
        assertFalse(staleVerdict.passed(), "Stale gitHead != HEAD must mechanically fail");
        assertTrue(staleVerdict.failedGates().contains("gitHead"));
        assertFalse(E2aLiveEvaluator.validateVerdictJson("nonce-1", "newhead9", "diff1111", staleVerdict.toJson()));

        E2aLiveEvaluator.LiveMetrics dirtyMismatch = new E2aLiveEvaluator.LiveMetrics(
                "nonce-1", 100L, "newhead9", "olddiff", false,
                2560, 1440, 12, 128,
                80.0, 45.0, 0, 0.9, 25.0, 1.5, 110.0,
                0, 0, 0, 0, 0, 64, 0L, true, true);
        E2aLiveEvaluator.Verdict dirtyVerdict = E2aLiveEvaluator.evaluate(
                dirtyMismatch, E2aLiveEvaluator.Thresholds.DEFAULT, "nonce-1", "newhead9", "newdiff");
        assertFalse(dirtyVerdict.passed(), "Mismatched dirtyDiffSha must mechanically fail");
        assertTrue(dirtyVerdict.failedGates().contains("dirtyDiffSha"));

        E2aLiveEvaluator.LiveMetrics badThresholds = new E2aLiveEvaluator.LiveMetrics(
                "nonce-1", 100L, "newhead9", "newdiff", false,
                2560, 1440, 12, 128,
                42.0, 18.0, 3, 2.8, 120.0, 8.5, 950.0,
                2, 1, 0, 0, 0, 64, 0L, true, true);
        E2aLiveEvaluator.Verdict breach = E2aLiveEvaluator.evaluate(
                badThresholds, E2aLiveEvaluator.Thresholds.DEFAULT, "nonce-1", "newhead9", "newdiff");
        assertFalse(breach.passed());
        assertTrue(breach.failedGates().containsAll(List.of(
                "onePercentLowFps", "pointOnePercentLowFps", "frameSpikesOver50Ms",
                "rtVoxelCP99Ms", "zgcAllocMBps", "vclodWriteAmp", "exitFlushMs",
                "horizonHoleCount", "vvlVoxelCErrorCount")));
    }

    @Test
    void perfCompatModsDefaultsToOffInAdapterGradle() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertTrue(repoRoot != null, "Could not locate repository root");
        String gradle = Files.readString(repoRoot.resolve("voxelc-adapter/build.gradle"));
        assertTrue(gradle.contains("'voxelc.perfCompat'") && gradle.contains("'false'"),
                "voxelc-adapter/build.gradle must default perfCompatMods to OFF with opt-in -Dvoxelc.perfCompat=true");
        assertFalse(gradle.contains("(!automationEnabled).toString()"),
                "perfCompatMods must not default ON for interactive runs");
    }
}
