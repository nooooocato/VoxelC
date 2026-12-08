package dev.voxelc.core.vulkan.runtime;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies FR-3 {@link AsyncTransferUploadDispatcher}: single-queue handle-aliasing fallback,
 * distinct transfer-queue QFOT Release/Acquire synchronization, and rapid Nether/Overworld
 * {@code worldEpoch} + {@code timelineSemaphore} fencing with zero stale-epoch buffer corruption.
 */
final class AsyncTransferUploadDispatcherTest {

    private record SubmittedCopy(long epoch, long dstBuf, long dstOff, int len, long timelineValue, boolean qfot) { }

    private static final class SpyTransferOps implements AsyncTransferUploadDispatcher.TransferOps {
        final List<SubmittedCopy> submitted = new ArrayList<>();
        final List<Long> waitedTimelineValues = new ArrayList<>();
        final List<Long> acquiredBuffers = new ArrayList<>();
        boolean closed;

        @Override
        public void submitTransferCopy(
                long dstBuffer, long dstOffset, ByteBuffer src,
                long signalTimelineValue, boolean emitQfotRelease,
                int transferFamily, int graphicsFamily) {
            submitted.add(new SubmittedCopy(
                    -1L, dstBuffer, dstOffset, src.remaining(), signalTimelineValue, emitQfotRelease));
        }

        @Override
        public void recordGraphicsAcquireBarrier(
                Object graphicsCmd, long dstBuffer, long dstOffset, long byteSize,
                int transferFamily, int graphicsFamily) {
            acquiredBuffers.add(dstBuffer);
        }

        @Override
        public void waitTimelineValue(long value) {
            waitedTimelineValues.add(value);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    void detectsSingleQueueHandleAliasingAndFallsBackWithoutQfot() {
        SpyTransferOps ops = new SpyTransferOps();
        try (AsyncTransferUploadDispatcher aliased = new AsyncTransferUploadDispatcher(
                0x1000L, 0, 0x1000L, 0, ops)) {
            assertFalse(aliased.isAsyncTransferActive(),
                    "Identical transferQueue and graphicsQueue handles must disable async DMA");
            assertFalse(aliased.requiresQueueFamilyOwnershipTransfer());
        }
        assertTrue(ops.closed);

        SpyTransferOps opsDistinct = new SpyTransferOps();
        try (AsyncTransferUploadDispatcher dedicated = new AsyncTransferUploadDispatcher(
                0x2000L, 2, 0x1000L, 0, opsDistinct)) {
            assertTrue(dedicated.isAsyncTransferActive());
            assertTrue(dedicated.requiresQueueFamilyOwnershipTransfer());
        }
    }

    @Test
    void dropsStaleWorldEpochJobsAndFencesTimelineSemaphoreAcrossRapidDimensionSwitches() {
        SpyTransferOps ops = new SpyTransferOps();
        try (AsyncTransferUploadDispatcher dispatcher = new AsyncTransferUploadDispatcher(
                0x2000L, 2, 0x1000L, 0, ops)) {

            long overworldEpoch = dispatcher.currentWorldEpoch();
            ByteBuffer payload = ByteBuffer.allocate(64);

            // Queue Overworld jobs, submit half, then rapidly switch Overworld -> Nether -> Overworld
            dispatcher.enqueue(overworldEpoch, 0xA001L, 0L, payload.duplicate());
            dispatcher.enqueue(overworldEpoch, 0xA002L, 64L, payload.duplicate());
            int flushed1 = dispatcher.flushTransferQueue();
            assertEquals(2, flushed1);
            assertEquals(2, ops.submitted.size());
            assertTrue(ops.submitted.get(0).qfot());

            // Queue another Overworld job that has NOT been submitted yet, then switch to Nether
            dispatcher.enqueue(overworldEpoch, 0xA003L, 128L, payload.duplicate());
            long netherEpoch = dispatcher.fenceForWorldReset();
            assertTrue(netherEpoch > overworldEpoch);
            assertFalse(ops.waitedTimelineValues.isEmpty(),
                    "fenceForWorldReset must wait timelineSemaphore before Arena slab reuse");
            assertEquals(dispatcher.lastSubmittedTimelineValue(), ops.waitedTimelineValues.getLast());

            // Stale Overworld job queued before reset OR arriving late from worker must be dropped!
            dispatcher.enqueue(overworldEpoch, 0xA004L, 192L, payload.duplicate());
            assertEquals(0, dispatcher.flushTransferQueue(),
                    "Stale-epoch DMA jobs must be dropped without touching GPU buffers");
            assertEquals(2, ops.submitted.size());

            // Nether job with current epoch succeeds and emits graphics Acquire barriers for ALL
            // previously released QFOT buffers (including the 2 Overworld copies released before reset
            // so Vulkan VK_SHARING_MODE_EXCLUSIVE ownership never leaks Release-without-Acquire!)
            dispatcher.enqueue(netherEpoch, 0xB001L, 0L, payload.duplicate());
            assertEquals(1, dispatcher.flushTransferQueue());
            assertEquals(3, ops.submitted.size());
            int acquired = dispatcher.recordPendingGraphicsAcquires("gfxCmd");
            assertEquals(3, acquired, "All previously released QFOT copies must emit matching Acquire barriers");
            assertEquals(List.of(0xA001L, 0xA002L, 0xB001L), ops.acquiredBuffers);

            // Stress 50 rapid portal transitions
            for (int i = 0; i < 50; i++) {
                long ep = dispatcher.currentWorldEpoch();
                dispatcher.enqueue(ep, 0xC000L + i, 0L, payload.duplicate());
                if ((i & 1) == 0) {
                    dispatcher.flushTransferQueue();
                }
                long nextEp = dispatcher.fenceForWorldReset();
                assertEquals(ep + 1, nextEp);
                // Attempt late write from old epoch -> dropped!
                dispatcher.enqueue(ep, 0xDEADL, 0L, payload.duplicate());
                assertEquals(0, dispatcher.flushTransferQueue());
            }
            assertTrue(dispatcher.droppedStaleEpochJobs() >= 52);
        }
    }
}
