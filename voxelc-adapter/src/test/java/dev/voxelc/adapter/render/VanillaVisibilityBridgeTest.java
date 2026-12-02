package dev.voxelc.adapter.render;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for native synchronous CPU BFS visibility dispatch in {@link VanillaVisibilityBridge} (FR-4.3).
 */
class VanillaVisibilityBridgeTest {

    private static float[] wideForwardFrustumPlanes() {
        return new float[]{
                1f, 0f, 0f, 512f,
                -1f, 0f, 0f, 512f,
                0f, 1f, 0f, 512f,
                0f, -1f, 0f, 512f,
                0f, 0f, -1f, 0f,    // z <= 0 (forward is -Z)
                0f, 0f, 1f, 1024f   // z >= -1024
        };
    }

    private static int uploadSection(VmaRegionArena arena, SectionKey key, short visMask) {
        return arena.uploadSection(
                key,
                ByteBuffer.allocate(0), 0,
                ByteBuffer.allocate(0), 0,
                null, null, null,
                false,
                1L,
                _ -> true,
                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())),
                visMask
        ).sectionSlot();
    }

    @Test
    void nativeBfsDispatchIncludesNearCameraAndInFrustumFrontToBackWithoutMinecraftVisibleList() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            int slotCam = uploadSection(arena, new SectionKey(0, 0, 0), SectionVisibilityBuilder.ALL_VISIBLE);
            int slotNear = uploadSection(arena, new SectionKey(0, 0, -1), SectionVisibilityBuilder.ALL_VISIBLE);
            int slotMid = uploadSection(arena, new SectionKey(0, 0, -4), SectionVisibilityBuilder.ALL_VISIBLE);
            int slotBehind = uploadSection(arena, new SectionKey(0, 0, 5), SectionVisibilityBuilder.ALL_VISIBLE);
            int slotTooFar = uploadSection(arena, new SectionKey(0, 0, -15), SectionVisibilityBuilder.ALL_VISIBLE);

            VanillaVisibilityBridge bridge = new VanillaVisibilityBridge();
            int[] outSlots = new int[64];
            float[] planes = wideForwardFrustumPlanes();

            int count = bridge.preparePrimaryCameraDispatch(arena, 12, planes, 8.0, 8.0, 8.0, outSlots);
            assertEquals(3, count);
            assertEquals(slotCam, outSlots[0]);
            assertEquals(slotNear, outSlots[1]);
            assertEquals(slotMid, outSlots[2]);
            assertFalse(contains(outSlots, count, slotBehind));
            assertFalse(contains(outSlots, count, slotTooFar));

            // Second identical frame is clean (skips re-traversal & re-upload)
            int count2 = bridge.preparePrimaryCameraDispatch(arena, 12, planes, 8.0, 8.0, 8.0, outSlots);
            assertEquals(3, count2);
            assertTrue(bridge.wasLastDispatchClean());

            // Fallback when nativeVisibilityEnabled == false
            bridge.setNativeVisibilityEnabled(false);
            assertEquals(-1, bridge.preparePrimaryCameraDispatch(arena, 12, planes, 8.0, 8.0, 8.0, outSlots));
        }
    }

    @Test
    void effectiveHiZModeRespectsTwoPhaseToggleAndResetsPrimeOnReenable() {
        assertEquals(0, VanillaVisibilityBridge.resolveEffectiveHiZMode(false, true));
        assertEquals(0, VanillaVisibilityBridge.resolveEffectiveHiZMode(true, false));
        assertEquals(1, VanillaVisibilityBridge.resolveEffectiveHiZMode(true, true));
        assertTrue(VanillaVisibilityBridge.shouldResetHiZPrimeOnToggle(false, true));
    }

    @Test
    void visibleCoverageRequiresZeroNearMissingAndTargetPercentage() {
        assertFalse(new VanillaVisibilityBridge.VisibleCoverage(0, 0, 0).isNearReadyAndCovered(90));
        assertFalse(new VanillaVisibilityBridge.VisibleCoverage(100, 95, 1).isNearReadyAndCovered(90));
        assertFalse(new VanillaVisibilityBridge.VisibleCoverage(100, 89, 0).isNearReadyAndCovered(90));
        assertTrue(new VanillaVisibilityBridge.VisibleCoverage(100, 90, 0).isNearReadyAndCovered(90));
    }

    @Test
    void recoversAbsentKnownNonEmptyFrustumSectionsWithinPerFrameBudgetAndCooldown() {
        dev.voxelc.adapter.world.SectionCompileHooks.clearKnownNonEmptySections();
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            uploadSection(arena, new SectionKey(0, 0, 0), SectionVisibilityBuilder.ALL_VISIBLE);
            // Mark 14 absent in-frustum sections as known non-empty (e.g. previously evicted).
            for (int z = -1; z >= -14; z--) {
                dev.voxelc.adapter.world.SectionCompileHooks.markSectionNonEmpty(
                        net.minecraft.core.SectionPos.asLong(0, 0, z), true);
            }

            VanillaVisibilityBridge bridge = new VanillaVisibilityBridge();
            int[] outSlots = new int[64];
            float[] planes = wideForwardFrustumPlanes();
            java.util.List<int[]> recovered = new java.util.ArrayList<>();

            // Frame 1: (0,0,-2) is already tracked -> skipped; remaining capped at MAX_RECOVERY_PER_FRAME (12).
            bridge.preparePrimaryCameraDispatch(
                    arena, 16, planes, 8.0, 8.0, 8.0, outSlots,
                    1L,
                    (sx, sy, sz) -> sx == 0 && sy == 0 && sz == -2,
                    (sx, sy, sz) -> recovered.add(new int[]{sx, sy, sz}));
            assertEquals(VanillaVisibilityBridge.MAX_RECOVERY_PER_FRAME, recovered.size(),
                    "First frame must recover up to MAX_RECOVERY_PER_FRAME absent known-non-empty sections");
            assertEquals(-1, recovered.get(0)[2], "Nearest absent section must be recovered first");
            assertFalse(recovered.stream().anyMatch(c -> c[2] == -2),
                    "Already-tracked section must not be re-requested");

            // Frame 3: follow-up recovers the remaining 1 section (-14).
            bridge.preparePrimaryCameraDispatch(
                    arena, 16, planes, 8.0, 8.0, 8.0, outSlots,
                    3L,
                    (sx, sy, sz) -> sx == 0 && sy == 0 && sz == -2,
                    (sx, sy, sz) -> recovered.add(new int[]{sx, sy, sz}));
            assertEquals(13, recovered.size(),
                    "Follow-up frame must recover remaining absent section without re-triggering cooled-down ones");
            assertEquals(-14, recovered.get(12)[2]);

            // Bypass mode (camera inside solid) also recovers newly evicted known-non-empty underground sections.
            dev.voxelc.adapter.world.SectionCompileHooks.markSectionNonEmpty(
                    net.minecraft.core.SectionPos.asLong(0, -2, -3), true);
            java.util.List<int[]> bypassRecovered = new java.util.ArrayList<>();
            bridge.preparePrimaryCameraDispatch(
                    arena, 16, planes, 8.0, 8.0, 8.0, outSlots,
                    5L,
                    (_, _, _) -> false,
                    (sx, sy, sz) -> bypassRecovered.add(new int[]{sx, sy, sz}),
                    true);
            assertTrue(bypassRecovered.stream().anyMatch(c -> c[0] == 0 && c[1] == -2 && c[2] == -3),
                    "Bypass mode must still recover absent known-non-empty underground sections");
        } finally {
            dev.voxelc.adapter.world.SectionCompileHooks.clearKnownNonEmptySections();
        }
    }

    private static boolean contains(int[] arr, int count, int target) {
        for (int i = 0; i < count; i++) {
            if (arr[i] == target) {
                return true;
            }
        }
        return false;
    }
}
