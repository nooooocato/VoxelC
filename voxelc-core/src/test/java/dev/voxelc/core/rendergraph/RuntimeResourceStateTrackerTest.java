package dev.voxelc.core.rendergraph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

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

        assertThrows(
                IllegalArgumentException.class,
                () -> new RuntimeResourceStateTracker(EngineGraphResource.COUNT - 1));

        RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker(totalSlots);
        assertEquals(totalSlots, tracker.slotCount());
        tracker.configureDynamicSlot(extraBufSlot, true, false);
        tracker.configureDynamicSlot(extraImgSlot, false, false);
        assertThrows(
                IllegalArgumentException.class, () -> tracker.configureDynamicSlot(0, true, false));
        assertThrows(
                IllegalArgumentException.class,
                () -> tracker.configureDynamicSlot(totalSlots, true, false));

        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        RuntimeResourceStateTracker.ResourceHandleTable handles =
                new RuntimeResourceStateTracker.ResourceHandleTable() {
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
        tracker.primeImage(
                EngineGraphResource.HIZ_PYRAMID,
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

        // Write -> Read compute barrier on dynamic buffer and image layout transition on dynamic
        // image.
        sink.onPassBoundary("dyn_write", true);
        tracker.prepareAndEmit(
                sink,
                handles,
                new int[] {extraBufSlot, extraImgSlot, EngineGraphResource.VIS_BUFFER.ordinal()},
                new ResourceAccessMode[] {
                    ResourceAccessMode.WRITE_STORAGE,
                    ResourceAccessMode.WRITE_STORAGE,
                    ResourceAccessMode.WRITE_STORAGE
                },
                3);
        sink.onPassBoundary("dyn_write", false);
        assertEquals(2, sink.barrierCountBefore("dyn_write"));

        sink.onPassBoundary("dyn_read", true);
        assertTrue(
                tracker.prepareAndEmit(
                        sink,
                        handles,
                        new int[] {extraBufSlot, extraImgSlot},
                        new ResourceAccessMode[] {
                            ResourceAccessMode.READ_STORAGE, ResourceAccessMode.READ_SAMPLED
                        },
                        2));
        sink.onPassBoundary("dyn_read", false);
        assertEquals(2, sink.barrierCountBefore("dyn_read"));

        // Sub-frame reset preserves dynamic buffer, persistent viewport images (Hi-Z & CloudLayer),
        // and parks VIS_BUFFER per handle while resetting transient dynamic images.
        tracker.beginSubFramePreservingBuffers();
        assertTrue(tracker.isKnown(EngineGraphResource.HIZ_PYRAMID));
        tracker.selectVisBufferHandle(0x90001L);
        assertFalse(tracker.isKnown(EngineGraphResource.VIS_BUFFER));

        sink.onPassBoundary("subframe_transfer_buf", true);
        assertTrue(
                tracker.prepareBuffersForTransferWrite(
                        sink, handles, new int[] {extraBufSlot, extraImgSlot}, 2));
        sink.onPassBoundary("subframe_transfer_buf", false);
        assertEquals(1, sink.barrierCountBefore("subframe_transfer_buf"));

        // beginFrame(true) preserves persistent viewport images and shared buffers (plus
        // handle-keyed VIS_BUFFER slots)
        // so Frame N's world_pre_transfer & world_clear emit inter-frame Sync2 WAR/WAW barriers.
        tracker.beginFrame(true);
        assertTrue(tracker.isKnown(EngineGraphResource.HIZ_PYRAMID));
        tracker.selectVisBufferHandle(handles.handle(EngineGraphResource.VIS_BUFFER.ordinal()));
        assertTrue(tracker.isKnown(EngineGraphResource.VIS_BUFFER));
        sink.onPassBoundary("after_frame_reset_preserve", true);
        assertTrue(
                tracker.prepareBuffersForTransferWrite(sink, handles, new int[] {extraBufSlot}, 1));
        sink.onPassBoundary("after_frame_reset_preserve", false);
        assertEquals(1, sink.barrierCountBefore("after_frame_reset_preserve"));

        // beginFrame(false) (cold Frame 0 / viewport reinit) clears all tracked state including
        // visBufferRing slots.
        tracker.beginFrame(false);
        assertFalse(tracker.isKnown(EngineGraphResource.HIZ_PYRAMID));
        assertFalse(tracker.isKnown(EngineGraphResource.VIS_BUFFER));
        sink.onPassBoundary("after_cold_reset", true);
        assertFalse(
                tracker.prepareBuffersForTransferWrite(sink, handles, new int[] {extraBufSlot}, 1));
        sink.onPassBoundary("after_cold_reset", false);
    }

    @Test
    void tracksTwoSlotHandleKeyedVisBufferRingAcrossAllThreeEdgesAndResize() {
        final long b0 = 0xB000L;
        final long b1 = 0xB100L;
        final long b2 = 0xB200L;
        final long b3 = 0xB300L;
        int visOrd = EngineGraphResource.VIS_BUFFER.ordinal();
        AtomicLong activeVis = new AtomicLong(b0);

        RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        RuntimeResourceStateTracker.ResourceHandleTable handles =
                new RuntimeResourceStateTracker.ResourceHandleTable() {
                    @Override
                    public long handle(int ord) {
                        return ord == visOrd ? activeVis.get() : 0x60000L + ord;
                    }

                    @Override
                    public int mipLevels(int ord) {
                        return 1;
                    }

                    @Override
                    public int aspectMask(int ord) {
                        return VK10.VK_IMAGE_ASPECT_COLOR_BIT;
                    }
                };
        int[] visOnly = {visOrd};
        ResourceAccessMode[] writeMode = {ResourceAccessMode.WRITE_STORAGE};
        ResourceAccessMode[] readMode = {ResourceAccessMode.READ_STORAGE};

        // Cold W0(B0): no prior barrier on B0
        tracker.beginFrame(false);
        tracker.selectVisBufferHandle(b0);
        assertFalse(
                tracker.prepareAndEmit(sink, handles, visOnly, writeMode, 1),
                "Cold W0(B0) needs no barrier");
        assertTrue(
                tracker.prepareAndEmit(sink, handles, visOnly, readMode, 1),
                "W0(B0) RAW write->read");

        // Intra-frame W0(B0) -> H0(B1): disjoint handle B1 must emit ZERO false barrier
        activeVis.set(b1);
        tracker.beginSubFramePreservingBuffers();
        tracker.selectVisBufferHandle(b1);
        assertFalse(
                tracker.prepareAndEmit(sink, handles, visOnly, writeMode, 1),
                "Disjoint W0(B0) -> H0(B1) must emit zero false intra-frame barrier");
        assertTrue(
                tracker.prepareAndEmit(sink, handles, visOnly, readMode, 1),
                "H0(B1) RAW write->read");

        // Cross-frame Edge 1: H0(B1) -> W1(B1) must synchronize B1!
        activeVis.set(b1);
        tracker.beginFrame(true);
        tracker.selectVisBufferHandle(b1);
        assertTrue(
                tracker.prepareAndEmit(sink, handles, visOnly, writeMode, 1),
                "Edge 1 Hand(N)->World(N+1) on B1 must emit cross-frame barrier");

        // Cross-frame Edge 2: W1(B1) -> H1(B0) must synchronize against W0(B0)!
        activeVis.set(b0);
        tracker.beginSubFramePreservingBuffers();
        tracker.selectVisBufferHandle(b0);
        assertTrue(
                tracker.prepareAndEmit(sink, handles, visOnly, writeMode, 1),
                "Edge 2 World(N-1)->Hand(N) on B0 must emit cross-frame barrier");

        // Cross-frame Edge 3: Skipped-Hand W0(B0) -> W1(B1) -> W2(B0)
        tracker.resetAll();
        activeVis.set(b0);
        tracker.beginFrame(false);
        tracker.selectVisBufferHandle(b0);
        assertFalse(tracker.prepareAndEmit(sink, handles, visOnly, writeMode, 1));

        activeVis.set(b1);
        tracker.beginFrame(true);
        tracker.selectVisBufferHandle(b1);
        assertFalse(
                tracker.prepareAndEmit(sink, handles, visOnly, writeMode, 1),
                "First use of B1 in W1(B1) needs no barrier");

        activeVis.set(b0);
        tracker.beginFrame(true);
        tracker.selectVisBufferHandle(b0);
        assertTrue(
                tracker.prepareAndEmit(sink, handles, visOnly, writeMode, 1),
                "Edge 3 Skipped-Hand World(N-1)->World(N+1) on B0 must emit cross-frame barrier");

        // Viewport resize introduces new handles B2/B3 -> zero stale barriers
        activeVis.set(b2);
        tracker.beginFrame(true);
        tracker.selectVisBufferHandle(b2);
        assertFalse(
                tracker.prepareAndEmit(sink, handles, visOnly, writeMode, 1),
                "Resize new handle B2 must not inherit stale B0/B1 state");
        activeVis.set(b3);
        tracker.beginSubFramePreservingBuffers();
        tracker.selectVisBufferHandle(b3);
        assertFalse(
                tracker.prepareAndEmit(sink, handles, visOnly, writeMode, 1),
                "Resize new handle B3 must not inherit stale B0/B1 state");
    }

    @Test
    void preservesCloudLayerAcrossSubFramesAndFramesAndMarksTileTotalCountsReadWrite() {
        RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();
        tracker.beginFrame(false);
        tracker.primeImage(
                EngineGraphResource.CLOUD_LAYER,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                false);

        tracker.beginSubFramePreservingBuffers();
        assertTrue(
                tracker.isKnown(EngineGraphResource.CLOUD_LAYER),
                "CLOUD_LAYER must remain known across World->Hand to avoid destructive UNDEFINED transition");
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                tracker.currentImageLayout(EngineGraphResource.CLOUD_LAYER));

        tracker.beginFrame(true);
        assertTrue(
                tracker.isKnown(EngineGraphResource.CLOUD_LAYER),
                "CLOUD_LAYER must remain known across Frame N->N+1 to synchronize env_sky_clouds WAR");

        boolean tileTotalCountsWritable =
                ComputePassId.TILE_PREFIX_SUM.descriptorPlan().bindings().stream()
                        .anyMatch(b ->
                                b.resource() == EngineGraphResource.TILE_TOTAL_COUNTS
                                        && b.accessMode().isWrite());
        assertTrue(
                tileTotalCountsWritable,
                "TILE_PREFIX_SUM writes uTileTotalCounts and must declare a write ResourceAccessMode");
    }
}
