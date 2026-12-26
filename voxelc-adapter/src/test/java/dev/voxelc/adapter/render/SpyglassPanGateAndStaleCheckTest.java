package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.FrameUniformsLayout;
import org.junit.jupiter.api.Test;

/**
 * TDD contract tests for Track U3.1 Task 5.3 {@link SpyglassZoomTracker} pan velocity gating,
 * {@code 150 ms} pan-out debounce, and {@code 0 ms} release snap-back.
 */
final class SpyglassPanGateAndStaleCheckTest {

    private static final long MS = 1_000_000L;

    @Test
    void enforcesStage1AndStage2DwellTimesPanOutDebounceAndInstantReleaseSnapBack() {
        SpyglassZoomTracker tracker = new SpyglassZoomTracker();
        float base70P11 = FrameUniformsLayout.REFERENCE_FOCAL_P11;
        long t0 = 10_000_000_000L;

        // 1) Start scoping while panning rapidly (120 deg/s): BOTH Stage-1 and Stage-2 MUST stay
        // gated!
        tracker.update(true, base70P11, 2.0f, 1920, 1080, 120.0f, t0);
        assertFalse(tracker.zoomAllowed(), "120 deg/s pan must suppress Stage-1 activation");
        assertFalse(tracker.stage2Allowed());
        assertTrue(tracker.panSuppressionActive());

        // 2) Settle below 35 deg/s (e.g. 20 deg/s): wait 40 ms (< 60 ms) -> still suppressed; at 60
        // ms -> Stage-1 opens!
        tracker.update(true, base70P11, 5.0f, 1920, 1080, 20.0f, t0 + 10 * MS);
        assertFalse(tracker.zoomAllowed());
        tracker.update(true, base70P11, 8.0f, 1920, 1080, 20.0f, t0 + 50 * MS);
        assertFalse(tracker.zoomAllowed(), "Stage-1 must require >= 60 ms steady <= 35 deg/s");
        tracker.update(true, base70P11, 10.0f, 1920, 1080, 20.0f, t0 + 70 * MS);
        assertTrue(tracker.zoomAllowed(), "Stage-1 must activate after >= 60 ms <= 35 deg/s");
        assertFalse(tracker.stage2Allowed(), "Stage-2 must stay closed at 20 deg/s (> 15 deg/s)");

        // 3) Steady <= 15 deg/s: still closed at 100 ms, Stage-2 opens at 120 ms!
        long s2Start = t0 + 100 * MS;
        tracker.update(true, base70P11, 10.0f, 1920, 1080, 8.0f, s2Start);
        assertFalse(tracker.stage2Allowed());
        tracker.update(true, base70P11, 10.0f, 1920, 1080, 8.0f, s2Start + 100 * MS);
        assertFalse(tracker.stage2Allowed(), "Stage-2 must require >= 120 ms steady <= 15 deg/s");
        tracker.update(true, base70P11, 10.0f, 1920, 1080, 8.0f, s2Start + 125 * MS);
        assertTrue(tracker.stage2Allowed(), "Stage-2 must activate after >= 120 ms <= 15 deg/s");

        // 4) Sudden 120 deg/s pan: immediately flags staleCheck suppression, holds Stage-1 through
        // < 150 ms flick,
        //    and drops zoomAllowed once >= 150 ms pan-out debounce elapses.
        long panStart = s2Start + 200 * MS;
        tracker.update(true, base70P11, 10.0f, 1920, 1080, 120.0f, panStart);
        assertTrue(
                tracker.panSuppressionActive(),
                "120 deg/s pan must assert immediate stale suppression");
        assertTrue(
                tracker.zoomAllowed(),
                "Transient < 150 ms pan flick must honor 150 ms pan-out debounce");
        tracker.update(true, base70P11, 10.0f, 1920, 1080, 120.0f, panStart + 160 * MS);
        assertFalse(tracker.zoomAllowed(), "Sustained >= 150 ms fast pan must drop Stage-1 zoom");
        assertFalse(tracker.stage2Allowed());

        // 5) Re-settle cleanly, then test 0 ms instant release snap-back!
        long settle = panStart + 200 * MS;
        tracker.update(true, base70P11, 10.0f, 1920, 1080, 5.0f, settle);
        tracker.update(true, base70P11, 10.0f, 1920, 1080, 5.0f, settle + 130 * MS);
        assertTrue(tracker.zoomAllowed());
        assertTrue(tracker.stage2Allowed());

        // Release Spyglass -> 0 ms snap-back regardless of lingering 7x FOV lerp!
        tracker.update(false, base70P11, 7.0f, 1920, 1080, 0.0f, settle + 131 * MS);
        assertFalse(tracker.zoomAllowed(), "Release must snap back in 0 ms with zero debounce");
        assertFalse(tracker.stage2Allowed());
        assertTrue(
                tracker.stage1ConeCosThreshold()
                        == SpyglassZoomTracker.STAGE1_DEFAULT_CONE_COS_THRESHOLD);
    }
}
