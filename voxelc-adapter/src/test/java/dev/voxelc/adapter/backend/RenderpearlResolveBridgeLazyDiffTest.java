package dev.voxelc.adapter.backend;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-phase tests verifying FR-2 lazy {@code vanillaColorTex} allocation in
 * {@link RenderpearlResolveBridge} (only allocated when F10 Diff Compare is active).
 */
final class RenderpearlResolveBridgeLazyDiffTest {

    @Test
    void skipsVanillaDiffTextureWhenDiffCompareIsInactiveAndAllocatesLazilyWhenEnabled() {
        List<String> created = new ArrayList<>();
        List<String> closed = new ArrayList<>();

        RenderpearlResolveBridge.TargetAllocationOps ops = new RenderpearlResolveBridge.TargetAllocationOps() {
            @Override
            public void createOverlayTargets(int width, int height) {
                created.add("overlay:" + width + "x" + height);
            }

            @Override
            public void createVanillaDiffTarget(int width, int height) {
                created.add("vanillaDiff:" + width + "x" + height);
            }

            @Override
            public void retireOverlayTargets(long frameIndex) {
                closed.add("retireOverlay@" + frameIndex);
            }

            @Override
            public void retireVanillaDiffTarget(long frameIndex) {
                closed.add("retireVanillaDiff@" + frameIndex);
            }

            @Override
            public void drainExpired(long frameIndex) {
                closed.add("drain@" + frameIndex);
            }
        };

        RenderpearlResolveBridge.TargetState state = new RenderpearlResolveBridge.TargetState();
        state.ensureTargets(1920, 1080, false, 10L, ops);
        assertEquals(List.of("overlay:1920x1080"), created,
                "vanillaColorTex must NOT be allocated when F10 Diff Compare is off");
        assertFalse(state.hasVanillaDiffTarget());

        // Resizing while diff is off only recreates overlay, still skips vanillaDiff.
        state.ensureTargets(1280, 720, false, 11L, ops);
        assertEquals(List.of("overlay:1920x1080", "overlay:1280x720"), created);
        assertTrue(closed.contains("retireOverlay@11"));

        // Turning F10 Diff Compare ON lazily allocates vanillaDiff for the current size!
        state.ensureTargets(1280, 720, true, 12L, ops);
        assertTrue(state.hasVanillaDiffTarget());
        assertEquals(List.of("overlay:1920x1080", "overlay:1280x720", "vanillaDiff:1280x720"), created);
    }
}
