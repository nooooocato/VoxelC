package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.voxelc.core.visibility.CameraView;
import dev.voxelc.core.visibility.SectionVisibilityTraverser;
import dev.voxelc.testutil.AllocationAssertions;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Verifies that {@link VmaRegionArena#touchSectionSlots} updates {@code long[] slotLastUsedFrame}
 * in place with zero steady-state heap allocations.
 */
@Tag("integration")
final class VmaRegionArenaZeroAllocTouchTest {

    @Test
    void touchSectionSlotsUpdatesPrimitiveFrameArrayInPlaceWithZeroAllocations() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaRegionArena arena = new VmaRegionArena(backend, 64, 16);

        VmaRegionArena.ResidentSection uploaded =
                arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new VmaRegionArena.SectionKey(0, 0, 0),
                                        10L,
                                        _ -> true,
                                        _ -> 0)
                                .voxelQuads(ByteBuffer.allocate(0), 0)
                                .generalQuads(ByteBuffer.allocate(0), 0)
                                .lightGrid(ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN))
                                .biomePalette(
                                        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN))
                                .build());

        int slot = uploaded.sectionSlot();
        assertEquals(10L, arena.slotLastUsedFrame(slot));

        arena.touchSectionSlots(new int[] {slot}, 1, 42L);
        assertEquals(
                42L,
                arena.slotLastUsedFrame(slot),
                "touchSectionSlots must update primitive slotLastUsedFrame in place");

        // Touching with an older frame must not regress the timestamp.
        arena.touchSectionSlots(new int[] {slot}, 1, 20L);
        assertEquals(42L, arena.slotLastUsedFrame(slot));

        int[] slotIds = new int[] {slot};
        long[] frame = new long[] {42L};
        AllocationAssertions.assertZeroAllocations(
                500,
                1_000,
                () -> arena.touchSectionSlots(slotIds, 1, ++frame[0]),
                "VmaRegionArena.touchSectionSlots");

        long[] sink = new long[1];
        AllocationAssertions.assertZeroAllocations(
                500,
                1_000,
                () -> {
                    int n = arena.activePrimaryCount();
                    int[] active = arena.activePrimarySlotsArray();
                    long[] packed = arena.activePrimaryPackedPosLodArray();
                    long acc = 0L;
                    for (int i = 0; i < n; i++) {
                        acc += active[i] + packed[i];
                    }
                    sink[0] = acc;
                },
                "VmaRegionArena.denseSoAIteration");

        SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
        float[] planes = new float[24];
        for (int i = 0; i < 6; i++) {
            planes[i * 4 + 3] = 1_000_000.0f;
        }
        int[] outSlots = new int[32];
        CameraView view = CameraView.of(8.0, 8.0, 8.0, planes, 18, 64);
        AllocationAssertions.assertZeroAllocations(
                200,
                500,
                () -> sink[0] = traverser.traverse(arena, view, outSlots),
                "SectionVisibilityTraverser.traverse(37x24x37)");
    }
}
