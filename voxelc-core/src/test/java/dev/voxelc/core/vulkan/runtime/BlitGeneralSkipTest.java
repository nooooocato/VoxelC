package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for FR-3.1 conditional {@code blit_general} skip gating.
 */
class BlitGeneralSkipTest {

    @Test
    void skipsBlitGeneralOnlyWhenBothStaticAndDynamicGeneralQuadsAreZero() {
        assertFalse(VulkanFrameExecutor.shouldDispatchBlitGeneral(false, 0));
        assertTrue(VulkanFrameExecutor.shouldDispatchBlitGeneral(true, 0));
        assertTrue(VulkanFrameExecutor.shouldDispatchBlitGeneral(false, 1));
        assertTrue(VulkanFrameExecutor.shouldDispatchBlitGeneral(true, 5));
    }

    @Test
    void vmaRegionArenaTracksActiveStaticGeneralQuadsAcrossUploadEvictAndReset() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 16)) {
            assertFalse(arena.hasActiveStaticGeneralQuads());
            assertEquals(0, arena.allocatedGeneralQuadSlots());

            SectionKey voxelOnly = new SectionKey(0, 0, 0);
            arena.uploadSection(
                    voxelOnly,
                    ByteBuffer.allocate(QuadData.BYTE_SIZE), 1,
                    ByteBuffer.allocate(0), 0,
                    null, null, null, false, 1L, _ -> true, _ -> 0);
            assertFalse(arena.hasActiveStaticGeneralQuads());

            SectionKey withGeneral = new SectionKey(1, 0, 0);
            arena.uploadSection(
                    withGeneral,
                    ByteBuffer.allocate(0), 0,
                    ByteBuffer.allocate(3 * GeneralQuadLayout.BYTE_SIZE), 3,
                    null, null, null, false, 2L, _ -> true, _ -> 1);
            assertTrue(arena.hasActiveStaticGeneralQuads());
            assertEquals(3, arena.allocatedGeneralQuadSlots());

            arena.evictSection(withGeneral);
            assertFalse(arena.hasActiveStaticGeneralQuads());
            assertEquals(0, arena.allocatedGeneralQuadSlots());

            arena.uploadSection(
                    withGeneral,
                    ByteBuffer.allocate(0), 0,
                    ByteBuffer.allocate(2 * GeneralQuadLayout.BYTE_SIZE), 2,
                    null, null, null, false, 3L, _ -> true, _ -> 1);
            assertTrue(arena.hasActiveStaticGeneralQuads());

            arena.reset();
            assertFalse(arena.hasActiveStaticGeneralQuads());
        }
    }
}
