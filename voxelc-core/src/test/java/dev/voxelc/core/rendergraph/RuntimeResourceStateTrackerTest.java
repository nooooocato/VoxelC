package dev.voxelc.core.rendergraph;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for slot-count-parameterized, metadata-driven {@link RuntimeResourceStateTracker},
 * ensuring dynamic slots beyond {@link EngineGraphResource#COUNT} track barriers without touching
 * {@code EngineGraphResource.values()[ord]}.
 */
class RuntimeResourceStateTrackerTest {

    @Test
    void tracksDynamicBufferAndImageSlotsBeyondEnumCountUsingBakedSlotFlags() {
        int extraBufSlot = EngineGraphResource.COUNT;
        int extraImgSlot = EngineGraphResource.COUNT + 1;
        int totalSlots = EngineGraphResource.COUNT + 2;

        RuntimeResourceStateTracker defaultTracker = new RuntimeResourceStateTracker();
        assertEquals(EngineGraphResource.COUNT, defaultTracker.slotCount());

        assertThrows(IllegalArgumentException.class,
                () -> new RuntimeResourceStateTracker(EngineGraphResource.COUNT - 1));

        RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker(totalSlots);
        assertEquals(totalSlots, tracker.slotCount());
        tracker.configureDynamicSlot(extraBufSlot, true, false);
        tracker.configureDynamicSlot(extraImgSlot, false, false);
        assertThrows(IllegalArgumentException.class,
                () -> tracker.configureDynamicSlot(0, true, false));
        assertThrows(IllegalArgumentException.class,
                () -> tracker.configureDynamicSlot(totalSlots, true, false));

        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        RuntimeResourceStateTracker.ResourceHandleTable handles = new RuntimeResourceStateTracker.ResourceHandleTable() {
            @Override
            public long handle(int resourceOrdinal) {
                return 0x50000L + resourceOrdinal;
            }

            @Override
            public int mipLevels(int resourceOrdinal) {
                return 1;
            }

            @Override
            public int aspectMask(int resourceOrdinal) {
                return VK10.VK_IMAGE_ASPECT_COLOR_BIT;
            }
        };

        tracker.beginFrame(false);
        tracker.primeImage(EngineGraphResource.HIZ_PYRAMID,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                true);

        // Transfer write on dynamic buffer slot publishes cleanly to compute.
        tracker.recordTransferBufferWrite(extraBufSlot);
        sink.onPassBoundary("publish_dynamic", true);
        assertTrue(tracker.publishTransferBuffersToCompute(sink, handles));
        sink.onPassBoundary("publish_dynamic", false);
        assertEquals(1, sink.barrierCountBefore("publish_dynamic"));

        // Write -> Read compute barrier on dynamic buffer and image layout transition on dynamic image.
        sink.onPassBoundary("dyn_write", true);
        tracker.prepareAndEmit(
                sink,
                handles,
                new int[]{extraBufSlot, extraImgSlot, EngineGraphResource.VIS_BUFFER.ordinal()},
                new ResourceAccessMode[]{
                        ResourceAccessMode.WRITE_STORAGE,
                        ResourceAccessMode.WRITE_STORAGE,
                        ResourceAccessMode.WRITE_STORAGE
                },
                3);
        sink.onPassBoundary("dyn_write", false);
        assertEquals(2, sink.barrierCountBefore("dyn_write"));

        sink.onPassBoundary("dyn_read", true);
        assertTrue(tracker.prepareAndEmit(
                sink,
                handles,
                new int[]{extraBufSlot, extraImgSlot},
                new ResourceAccessMode[]{
                        ResourceAccessMode.READ_STORAGE,
                        ResourceAccessMode.READ_SAMPLED
                },
                2));
        sink.onPassBoundary("dyn_read", false);
        assertEquals(2, sink.barrierCountBefore("dyn_read"));

        // Sub-frame reset preserves dynamic buffer and persistent Hi-Z, while resetting VIS_BUFFER and dynamic image.
        tracker.beginSubFramePreservingBuffers();
        assertTrue(tracker.isKnown(EngineGraphResource.HIZ_PYRAMID));
        assertFalse(tracker.isKnown(EngineGraphResource.VIS_BUFFER));

        sink.onPassBoundary("subframe_transfer_buf", true);
        assertTrue(tracker.prepareBuffersForTransferWrite(sink, handles, new int[]{extraBufSlot, extraImgSlot}, 2));
        sink.onPassBoundary("subframe_transfer_buf", false);
        assertEquals(1, sink.barrierCountBefore("subframe_transfer_buf"));

        // beginFrame(true) preserves persistent HIZ_PYRAMID and shared buffers (excluding VIS_BUFFER)
        // so Frame N's world_pre_transfer & world_clear emit inter-frame Sync2 WAR/WAW barriers.
        tracker.beginFrame(true);
        assertTrue(tracker.isKnown(EngineGraphResource.HIZ_PYRAMID));
        assertFalse(tracker.isKnown(EngineGraphResource.VIS_BUFFER));
        sink.onPassBoundary("after_frame_reset_preserve", true);
        assertTrue(tracker.prepareBuffersForTransferWrite(sink, handles, new int[]{extraBufSlot}, 1));
        sink.onPassBoundary("after_frame_reset_preserve", false);
        assertEquals(1, sink.barrierCountBefore("after_frame_reset_preserve"));

        // beginFrame(false) (cold Frame 0 / viewport reinit) clears all tracked state.
        tracker.beginFrame(false);
        assertFalse(tracker.isKnown(EngineGraphResource.HIZ_PYRAMID));
        sink.onPassBoundary("after_cold_reset", true);
        assertFalse(tracker.prepareBuffersForTransferWrite(sink, handles, new int[]{extraBufSlot}, 1));
        sink.onPassBoundary("after_cold_reset", false);
    }
}
