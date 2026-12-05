package dev.voxelc.core.arena;

import dev.voxelc.testutil.RecordingArenaPoolBackend;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Red-phase tests for FR-4: {@link VmaRegionArena#touchSectionSlots} updates
 * {@code long[] slotLastUsedFrame} in place without reallocating {@link VmaRegionArena.ResidentSection}.
 */
final class VmaRegionArenaZeroAllocTouchTest {

    @Test
    void touchSectionSlotsUpdatesPrimitiveFrameArrayInPlace() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaRegionArena arena = new VmaRegionArena(backend, 64, 16);

        VmaRegionArena.ResidentSection uploaded = arena.uploadSection(SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(0, 0, 0), 10L, _ -> true, _ -> 0)
                .voxelQuads(ByteBuffer.allocate(0), 0)
                .generalQuads(ByteBuffer.allocate(0), null, 0)
                .occupancy(ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN))
                .lightGrid(ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN))
                .biomePalette(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN))
                .build());

        int slot = uploaded.sectionSlot();
        assertEquals(10L, arena.slotLastUsedFrame(slot));

        arena.touchSectionSlots(new int[] {slot}, 1, 42L);
        assertEquals(42L, arena.slotLastUsedFrame(slot),
                "touchSectionSlots must update primitive slotLastUsedFrame in place");

        // Touching with an older frame must not regress the timestamp.
        arena.touchSectionSlots(new int[] {slot}, 1, 20L);
        assertEquals(42L, arena.slotLastUsedFrame(slot));
    }
}
