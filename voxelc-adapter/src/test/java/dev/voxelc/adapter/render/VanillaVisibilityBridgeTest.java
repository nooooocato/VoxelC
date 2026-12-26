package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.core.visibility.RenderDebugFilter;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for stateless {@code CameraView} visibility dispatch and {@code F10} Diff View {@code
 * LOD >= 1} Clipmap ring masking in {@link VanillaVisibilityBridge} ({@code FR-4}).
 */
class VanillaVisibilityBridgeTest {

    private static float[] wideForwardFrustumPlanes() {
        return new float[] {
            1f, 0f, 0f, 512f,
            -1f, 0f, 0f, 512f,
            0f, 1f, 0f, 512f,
            0f, -1f, 0f, 512f,
            0f, 0f, -1f, 0f, // z <= 0 (forward is -Z)
            0f, 0f, 1f, 1024f // z >= -1024
        };
    }

    private static int uploadSection(
            VmaRegionArena arena, SectionKey key, short visMask, int lodLevel) {
        return arena.uploadSection(
                        SectionUploadPayload.builder(
                                        key,
                                        1L,
                                        _ -> true,
                                        k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                                .voxelQuads(ByteBuffer.allocate(0), 0)
                                .generalQuads(ByteBuffer.allocate(0), 0)
                                .visibilityMask(visMask)
                                .lodLevel(lodLevel)
                                .build())
                .sectionSlot();
    }

    @Test
    void nativeBfsDispatchIncludesNearCameraAndInFrustumFrontToBackWithoutMinecraftVisibleList() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            int slotCam =
                    uploadSection(
                            arena,
                            new SectionKey(0, 0, 0),
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            0);
            int slotNear =
                    uploadSection(
                            arena,
                            new SectionKey(0, 0, -1),
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            0);
            int slotMid =
                    uploadSection(
                            arena,
                            new SectionKey(0, 0, -4),
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            0);
            int slotBehind =
                    uploadSection(
                            arena,
                            new SectionKey(0, 0, 5),
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            0);
            int slotTooFar =
                    uploadSection(
                            arena,
                            new SectionKey(0, 0, -15),
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            0);

            VanillaVisibilityBridge bridge = new VanillaVisibilityBridge();
            int[] outSlots = new int[64];
            float[] planes = wideForwardFrustumPlanes();

            int count =
                    bridge.preparePrimaryCameraDispatch(arena, 12, planes, 8.0, 8.0, 8.0, outSlots);
            assertEquals(3, count);
            assertEquals(slotCam, outSlots[0]);
            assertEquals(slotNear, outSlots[1]);
            assertEquals(slotMid, outSlots[2]);
            assertFalse(contains(outSlots, count, slotBehind));
            assertFalse(contains(outSlots, count, slotTooFar));

            // Second identical frame is clean (skips re-traversal & re-upload)
            int count2 =
                    bridge.preparePrimaryCameraDispatch(arena, 12, planes, 8.0, 8.0, 8.0, outSlots);
            assertEquals(3, count2);
            assertTrue(bridge.wasLastDispatchClean());

            // Fallback when nativeVisibilityEnabled == false
            bridge.setNativeVisibilityEnabled(false);
            assertEquals(
                    -1,
                    bridge.preparePrimaryCameraDispatch(
                            arena, 12, planes, 8.0, 8.0, 8.0, outSlots));
        }
    }

    @Test
    void f10DiffCompareToggleImmediatelyMasksAndUnmasksLodOnePlusClipmapRings() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            int nearLod0 =
                    uploadSection(
                            arena,
                            new SectionKey(0, 0, -2),
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            0);
            int ringLod2 =
                    uploadSection(
                            arena,
                            new SectionKey(0, 0, -18),
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            2);

            VanillaVisibilityBridge bridge = new VanillaVisibilityBridge();
            int[] outSlots = new int[64];
            float[] planes = wideForwardFrustumPlanes();

            // Normal mode (maskFarLodRings=false): both LOD 0 and LOD 2 dispatched.
            int normalCount =
                    bridge.preparePrimaryCameraDispatch(
                            arena, 32, planes, 8.0, 8.0, 8.0, outSlots, false, false);
            assertTrue(contains(outSlots, normalCount, nearLod0));
            assertTrue(contains(outSlots, normalCount, ringLod2));

            // Toggle F10 Diff View ON (maskFarLodRings=true) at identical camera -> dirty & masks
            // LOD 2!
            int diffCount =
                    bridge.preparePrimaryCameraDispatch(
                            arena, 32, planes, 8.0, 8.0, 8.0, outSlots, false, true);
            assertFalse(
                    bridge.wasLastDispatchClean(),
                    "Toggling F10 LOD mask must invalidate cached dispatch");
            assertTrue(contains(outSlots, diffCount, nearLod0));
            assertFalse(
                    contains(outSlots, diffCount, ringLod2),
                    "F10 Diff View must mask LOD >= 1 Clipmap rings");

            // Toggle F10 Diff View OFF -> restores LOD 2 immediately.
            int restoredCount =
                    bridge.preparePrimaryCameraDispatch(
                            arena, 32, planes, 8.0, 8.0, 8.0, outSlots, false, false);
            assertFalse(bridge.wasLastDispatchClean());
            assertTrue(contains(outSlots, restoredCount, ringLod2));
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
    void renderDebugFilterIsolatesPairwiseLodAndLod1Fine1mSubModesWithCacheInvalidation() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            int nearLod0 =
                    uploadSection(
                            arena,
                            new SectionKey(0, 0, -2),
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            0);
            int lod1Fine =
                    arena.uploadSection(
                                    SectionUploadPayload.builder(
                                                    new SectionKey(0, 0, -18),
                                                    1L,
                                                    _ -> true,
                                                    _ -> 18)
                                            .voxelQuads(ByteBuffer.allocate(0), 0)
                                            .generalQuads(ByteBuffer.allocate(0), 0)
                                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                            .lodLevel(1)
                                            .fine1mCells(true)
                                            .build())
                            .sectionSlot();
            int lod1Coarse =
                    arena.uploadSection(
                                    SectionUploadPayload.builder(
                                                    new SectionKey(1, 0, -18),
                                                    1L,
                                                    _ -> true,
                                                    _ -> 18)
                                            .voxelQuads(ByteBuffer.allocate(0), 0)
                                            .generalQuads(ByteBuffer.allocate(0), 0)
                                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                            .lodLevel(1)
                                            .fine1mCells(false)
                                            .build())
                            .sectionSlot();
            int ringLod2 =
                    uploadSection(
                            arena,
                            new SectionKey(0, 0, -32),
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            2);

            VanillaVisibilityBridge bridge = new VanillaVisibilityBridge();
            int[] outSlots = new int[64];
            float[] planes = wideForwardFrustumPlanes();

            RenderDebugFilter pair12 = RenderDebugFilter.pairwiseLod(1, 2);
            int c12 =
                    bridge.preparePrimaryCameraDispatch(
                            arena, 8, 64, planes, 8.0, 8.0, 8.0, outSlots, false, pair12, 0.0f);
            assertFalse(contains(outSlots, c12, nearLod0));
            assertTrue(contains(outSlots, c12, lod1Fine));
            assertTrue(contains(outSlots, c12, lod1Coarse));
            assertTrue(contains(outSlots, c12, ringLod2));

            RenderDebugFilter fineOnly =
                    RenderDebugFilter.onlyLod(1).withLod1SubFilters(true, false);
            int cFine =
                    bridge.preparePrimaryCameraDispatch(
                            arena, 8, 64, planes, 8.0, 8.0, 8.0, outSlots, false, fineOnly, 0.0f);
            assertFalse(bridge.wasLastDispatchClean());
            assertTrue(contains(outSlots, cFine, lod1Fine));
            assertFalse(contains(outSlots, cFine, lod1Coarse));
            assertFalse(contains(outSlots, cFine, ringLod2));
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
