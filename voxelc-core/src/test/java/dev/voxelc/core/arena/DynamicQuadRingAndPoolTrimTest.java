package dev.voxelc.core.arena;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-phase tests for FR-3:
 * <ul>
 *   <li>{@link DynamicQuadRingBuffer} zero-heap direct mapped slot writing</li>
 *   <li>{@link VmaRegionArena} {@code OCCUPANCY_BITMAP} on-demand gating</li>
 * </ul>
 */
final class DynamicQuadRingAndPoolTrimTest {

    @Test
    void dynamicQuadRingWritesDirectlyIntoMappedSlotWhenBackendSupportsMapping() {
        ByteBuffer[] mappedSlots = new ByteBuffer[DynamicQuadRingBuffer.FRAMES_IN_FLIGHT];
        for (int i = 0; i < mappedSlots.length; i++) {
            mappedSlots[i] = ByteBuffer.allocateDirect(4 * GeneralQuadLayout.BYTE_SIZE)
                    .order(ByteOrder.LITTLE_ENDIAN);
        }
        int[] uploadedBytes = new int[1];

        DynamicQuadRingBuffer.DynamicQuadRingBackend backend = new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
            @Override
            public ByteBuffer mapSlot(int ringSlot, int capacityBytes) {
                return mappedSlots[ringSlot];
            }

            @Override
            public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
                uploadedBytes[0] = byteLength;
            }
        };

        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer(backend, 4);
        ring.beginFrame(1L);
        int idx = ring.appendQuad(new GeneralQuadLayout.GeneralQuad(
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
        assertEquals(0, idx);
        assertEquals(GeneralQuadLayout.BYTE_SIZE, ring.flushAndUpload());
        assertEquals(GeneralQuadLayout.BYTE_SIZE, uploadedBytes[0]);
    }

    @Test
    void occupancyBitmapUploadIsSkippedUnlessEnabled() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaRegionArena arena = new VmaRegionArena(backend, 64, 16);
        assertFalse(arena.isOccupancyBitmapEnabled(), "OCCUPANCY_BITMAP must default to gated off");

        ByteBuffer occupancy = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer lightGrid = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer biome = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);

        arena.uploadSection(
                new VmaRegionArena.SectionKey(0, 0, 0),
                ByteBuffer.allocate(0), 0,
                ByteBuffer.allocate(0), 0,
                occupancy, lightGrid, biome,
                false, 1L, _ -> true, _ -> 0);

        boolean wroteOccupancyWhenOff = backend.writes().stream()
                .anyMatch(w -> w.pool() == ArenaPoolId.OCCUPANCY_BITMAP);
        assertFalse(wroteOccupancyWhenOff, "OCCUPANCY_BITMAP must not be uploaded when gated off");

        arena.setOccupancyBitmapEnabled(true);
        assertTrue(arena.isOccupancyBitmapEnabled());
        arena.uploadSection(
                new VmaRegionArena.SectionKey(1, 0, 0),
                ByteBuffer.allocate(0), 0,
                ByteBuffer.allocate(0), 0,
                occupancy.duplicate(), lightGrid.duplicate(), biome.duplicate(),
                false, 2L, _ -> true, _ -> 0);

        boolean wroteOccupancyWhenOn = backend.writes().stream()
                .anyMatch(w -> w.pool() == ArenaPoolId.OCCUPANCY_BITMAP);
        assertTrue(wroteOccupancyWhenOn, "OCCUPANCY_BITMAP must upload once enabled");
    }
}
