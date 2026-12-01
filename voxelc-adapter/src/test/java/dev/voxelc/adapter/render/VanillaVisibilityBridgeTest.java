package dev.voxelc.adapter.render;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VanillaVisibilityBridgeTest {

    private static float[] wideForwardFrustumPlanes() {
        return new float[]{
                1f, 0f, 0f, 512f,
                -1f, 0f, 0f, 512f,
                0f, 1f, 0f, 512f,
                0f, -1f, 0f, 512f,
                0f, 0f, -1f, -1f,   // z <= -1 (forward is -Z)
                0f, 0f, 1f, 1024f   // z >= -1024
        };
    }

    private static void uploadDummy(VmaRegionArena arena, SectionKey key) {
        arena.uploadSection(
                key,
                ByteBuffer.allocate(0), 0,
                ByteBuffer.allocate(0), 0,
                null, null, null,
                false,
                1L,
                _ -> true,
                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz()))
        );
    }

    @Test
    void hybridSelectionIncludesVanillaVisibleAndFarInFrustumAndSupportsFallback() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            SectionKey nearVisible = new SectionKey(0, 0, -2);      // dist 2 (in vanilla visible)
            SectionKey nearOccluded = new SectionKey(0, 0, -3);     // dist 3 (NOT in vanilla visible -> culled!)
            SectionKey farInFrustum = new SectionKey(0, 0, -10);    // dist 10 (> effectiveRenderDist 6, <= maxFrustum 12)
            SectionKey farBehind = new SectionKey(0, 0, 10);        // dist 10, behind camera -> culled!
            SectionKey tooFar = new SectionKey(0, 0, -15);          // dist 15 (> maxFrustum 12) -> culled!

            uploadDummy(arena, nearVisible);
            uploadDummy(arena, nearOccluded);
            uploadDummy(arena, farInFrustum);
            uploadDummy(arena, farBehind);
            uploadDummy(arena, tooFar);

            VanillaVisibilityBridge bridge = new VanillaVisibilityBridge();
            int[] outSlots = new int[64];
            float[] planes = wideForwardFrustumPlanes();

            int count = bridge.selectDispatchSlots(
                    arena,
                    List.of(nearVisible),
                    6,
                    12,
                    planes,
                    0.0, 0.0, 0.0,
                    outSlots
            );

            assertEquals(2, count);
            int slotNear = arena.findSection(nearVisible).orElseThrow().sectionSlot();
            int slotFar = arena.findSection(farInFrustum).orElseThrow().sectionSlot();
            // Sorted front-to-back: nearVisible first, then farInFrustum
            assertEquals(slotNear, outSlots[0]);
            assertEquals(slotFar, outSlots[1]);

            // Fallback when hybridCpuOcclusionEnabled == false
            bridge.setHybridCpuOcclusionEnabled(false);
            assertEquals(-1, bridge.selectDispatchSlots(
                    arena, List.of(nearVisible), 6, 12, planes, 0.0, 0.0, 0.0, outSlots));

            // Fallback when vanillaVisibleKeys == null
            bridge.setHybridCpuOcclusionEnabled(true);
            assertEquals(-1, bridge.selectDispatchSlots(
                    arena, null, 6, 12, planes, 0.0, 0.0, 0.0, outSlots));
        }
    }

    @Test
    void budgetedMissingSectionRecoveryCapsPerFrameAndAppliesCooldown() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            SectionKey present = new SectionKey(0, 0, 0);
            uploadDummy(arena, present);

            SectionKey m1 = new SectionKey(1, 0, 0);
            SectionKey m2 = new SectionKey(2, 0, 0);
            SectionKey m3 = new SectionKey(3, 0, 0);
            List<SectionKey> visibleNonEmpty = List.of(present, m1, m2, m3);

            Map<SectionKey, Long> cooldowns = new HashMap<>();
            List<SectionKey> frame1Recovered = new ArrayList<>();
            VanillaVisibilityBridge.collectMissingRecoveryKeys(
                    visibleNonEmpty, arena, 100L, 2, 30L, cooldowns, frame1Recovered::add);
            assertEquals(List.of(m1, m2), frame1Recovered, "Must cap recovery at maxUploadsPerFrame=2");

            // Frame 105: m1 & m2 still on cooldown -> m3 should be recovered now
            List<SectionKey> frame2Recovered = new ArrayList<>();
            VanillaVisibilityBridge.collectMissingRecoveryKeys(
                    visibleNonEmpty, arena, 105L, 2, 30L, cooldowns, frame2Recovered::add);
            assertEquals(List.of(m3), frame2Recovered);

            // Frame 130: cooldown expired for m1 & m2 -> eligible again if still missing
            List<SectionKey> frame3Recovered = new ArrayList<>();
            VanillaVisibilityBridge.collectMissingRecoveryKeys(
                    visibleNonEmpty, arena, 130L, 2, 30L, cooldowns, frame3Recovered::add);
            assertEquals(List.of(m1, m2), frame3Recovered);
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
}
