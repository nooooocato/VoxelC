package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Red-phase tests for {@link ViewportResizePolicy} (FR-2: 64px-aligned high-water SSBO reuse and
 * debounced shrink).
 */
final class ViewportResizePolicyTest {

    @Test
    void alignsTo64PixelGrid() {
        assertEquals(64, ViewportResizePolicy.align64(1));
        assertEquals(512, ViewportResizePolicy.align64(480));
        assertEquals(896, ViewportResizePolicy.align64(854));
        assertEquals(1920, ViewportResizePolicy.align64(1920));
        assertEquals(1024, ViewportResizePolicy.align64(1009));
        assertThrows(IllegalArgumentException.class, () -> ViewportResizePolicy.align64(0));
    }

    @Test
    void reusesSsbosWithinHighWaterMarkAndDebouncesShrink() {
        ViewportResizePolicy policy = new ViewportResizePolicy(30);

        // Initial allocation: 854x480 -> aligned 896x512.
        ViewportResizePolicy.Decision d0 = policy.evaluate(854, 480, 1024, 1024);
        assertEquals(ViewportResizePolicy.Action.REALLOCATE_SSBOS, d0.action());
        assertEquals(896, d0.ssboWidth());
        assertEquals(512, d0.ssboHeight());

        // Dragging larger within 896x512 -> reuse SSBOs!
        ViewportResizePolicy.Decision d1 = policy.evaluate(880, 500, 1024, 1024);
        assertEquals(ViewportResizePolicy.Action.REUSE_SSBOS, d1.action());
        assertEquals(896, d1.ssboWidth());
        assertEquals(512, d1.ssboHeight());

        // Growing past 896x512 -> immediate expansion to 1920x1024 (1920x1009 aligned).
        ViewportResizePolicy.Decision d2 = policy.evaluate(1920, 1009, 1024, 1024);
        assertEquals(ViewportResizePolicy.Action.REALLOCATE_SSBOS, d2.action());
        assertEquals(1920, d2.ssboWidth());
        assertEquals(1024, d2.ssboHeight());

        // Dragging smaller continuously (changing size every frame) must NOT shrink or reallocate
        // SSBOs.
        for (int i = 0; i < 40; i++) {
            ViewportResizePolicy.Decision drag =
                    policy.evaluate(1280 - i * 4, 720 - i * 2, 1024, 1024);
            assertEquals(
                    ViewportResizePolicy.Action.REUSE_SSBOS,
                    drag.action(),
                    "active drag shrinking must reuse SSBOs without thrashing");
        }

        // Holding a smaller 64px bucket (1000x600 -> 1024x640) steady for 29 frames still reuses.
        for (int f = 0; f < 29; f++) {
            ViewportResizePolicy.Decision steady = policy.evaluate(1000, 600, 1024, 1024);
            assertEquals(ViewportResizePolicy.Action.REUSE_SSBOS, steady.action());
        }

        // On the 30th stable frame, debounce shrink triggers!
        ViewportResizePolicy.Decision shrink = policy.evaluate(1000, 600, 1024, 1024);
        assertEquals(ViewportResizePolicy.Action.REALLOCATE_SSBOS, shrink.action());
        assertEquals(1024, shrink.ssboWidth());
        assertEquals(640, shrink.ssboHeight());
    }

    @Test
    void budgetGrowthForcesImmediateReallocation() {
        ViewportResizePolicy policy = new ViewportResizePolicy(30);
        policy.evaluate(1920, 1080, 1024, 1024);

        ViewportResizePolicy.Decision grewBudget = policy.evaluate(1920, 1080, 2048, 1024);
        assertEquals(ViewportResizePolicy.Action.REALLOCATE_SSBOS, grewBudget.action());
    }
}
