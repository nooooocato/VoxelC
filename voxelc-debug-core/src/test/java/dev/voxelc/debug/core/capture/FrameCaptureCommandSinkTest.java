package dev.voxelc.debug.core.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.RenderGraphCommandSink;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceKind;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

/**
 * Unit tests for {@link FrameCaptureCommandSink}, {@link CaptureSession}, {@link
 * CaptureStagingPool}, and {@link FrameCaptureCoordinator} covering TRANSFER_SRC flags, Sync2
 * barriers via {@link RuntimeResourceStateTracker}, Phase 1/2 separation, unified World+Hand
 * capture, and N+3 async completion with deferred staging reclamation.
 */
final class FrameCaptureCommandSinkTest {

    @Test
    void allEngineBuffersAndArenaPoolsIncludeTransferSrcBit() {
        assertTrue(
                (VmaBufferFactory.STORAGE_USAGE_FLAGS & VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT) != 0,
                "VmaBufferFactory.STORAGE_USAGE_FLAGS must include VK_BUFFER_USAGE_TRANSFER_SRC_BIT");
        for (EngineGraphResource res : EngineGraphResource.values()) {
            if (res.kind() == ResourceKind.BUFFER && res.vkBufferUsageFlags() != 0) {
                assertTrue(
                        (res.vkBufferUsageFlags() & VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT) != 0,
                        "EngineGraphResource."
                                + res.name()
                                + " must include VK_BUFFER_USAGE_TRANSFER_SRC_BIT");
            }
        }
    }

    @Test
    void capturesPhase1BeforePhase2AndSharesSessionAcrossWorldAndHandWithNPlus3Completion() {
        int width = 64;
        int height = 64;
        ViewportSizing sizing = ViewportSizing.compute(width, height, 256, 256);
        RenderGraphExecutor executor = new RenderGraphExecutor(width, height, false);
        FakeStagingOps stagingOps = new FakeStagingOps();
        FakeCopyRecorder copyRecorder = new FakeCopyRecorder(stagingOps);
        EventRecordingSink sink = new EventRecordingSink(sizing, copyRecorder);

        try (FrameCaptureCoordinator coordinator = new FrameCaptureCoordinator(stagingOps, 3)) {
            int[] boundCallbackCount = {0};
            CompletableFuture<CaptureSnapshot> future =
                    coordinator.armCapture(
                            CaptureRequest.stageStrip("test-world-hand", true),
                            () -> boundCallbackCount[0]++);
            assertTrue(coordinator.hasArmedCapture());
            assertEquals(
                    0,
                    boundCallbackCount[0],
                    "onFrameBound must not run until World frame actually binds");

            long captureFrame = 10L;
            ComputeOutputTarget target =
                    ComputeOutputTarget.externalDirect(
                            9001L,
                            9002L,
                            9003L,
                            9004L,
                            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                            VK10.VK_IMAGE_LAYOUT_GENERAL,
                            VK10.VK_IMAGE_LAYOUT_GENERAL,
                            ComputeOutputTarget.ColorPrecision.LDR_RGBA8);

            // Bind World frame on frame N
            coordinator.beginWorldFrame(captureFrame, sizing, target, copyRecorder, executor);
            assertEquals(
                    1,
                    boundCallbackCount[0],
                    "onFrameBound must run exactly once when World frame binds");
            executor.executeWorld(
                    new RenderGraphExecutor.ExecutionParams(
                            DebugViewMode.SHADED,
                            4,
                            8,
                            0,
                            FramePassActivation.worldMask(
                                    DebugViewMode.SHADED, true, 8, true, true, true),
                            false,
                            target),
                    sink);
            coordinator.endWorldFrame(captureFrame, executor);

            // Bind Hand sub-frame on SAME frame N (shares same CaptureSession!)
            coordinator.beginHandSubFrame(captureFrame, sizing, target, copyRecorder, executor);
            executor.executeHand(
                    new RenderGraphExecutor.ExecutionParams(
                            DebugViewMode.SHADED,
                            0,
                            4,
                            0,
                            FramePassActivation.handMask(DebugViewMode.SHADED, 4),
                            true,
                            target),
                    sink);
            coordinator.endHandSubFrame(captureFrame, executor);

            // Verify Phase 1 buffers were copied strictly AFTER phase1_tile_scatter and BEFORE
            // phase2_transfer
            int p1ScatterEnd = sink.events.indexOf("pass_end:phase1_tile_scatter");
            int p2TransferBegin = sink.events.indexOf("pass_begin:phase2_transfer");
            int p2ScatterEnd = sink.events.indexOf("pass_end:phase2_tile_scatter");
            assertTrue(
                    p1ScatterEnd >= 0
                            && p2TransferBegin > p1ScatterEnd
                            && p2ScatterEnd > p2TransferBegin);

            int p1SetupCopy =
                    sink.firstCopyIndex(EngineGraphResource.SETUP_COUNT_BUF, p1ScatterEnd);
            int p1TileCountsCopy =
                    sink.firstCopyIndex(EngineGraphResource.TILE_COUNTS, p1ScatterEnd);
            int p1IndirectCopy =
                    sink.firstCopyIndex(EngineGraphResource.INDIRECT_ARGS, p1ScatterEnd);
            assertTrue(
                    p1SetupCopy > p1ScatterEnd && p1SetupCopy < p2TransferBegin,
                    "Phase 1 SETUP_COUNT_BUF must be copied before phase2_transfer");
            assertTrue(
                    p1TileCountsCopy > p1ScatterEnd && p1TileCountsCopy < p2TransferBegin,
                    "Phase 1 TILE_COUNTS must be copied before phase2_transfer zeroes Bin 0");
            assertTrue(
                    p1IndirectCopy > p1ScatterEnd && p1IndirectCopy < p2TransferBegin,
                    "Phase 1 INDIRECT_ARGS must be copied before phase2_transfer overwrites slots");

            int p2SetupCopy =
                    sink.firstCopyIndex(EngineGraphResource.SETUP_COUNT_BUF, p2ScatterEnd);
            int p2TileCountsCopy =
                    sink.firstCopyIndex(EngineGraphResource.TILE_COUNTS, p2ScatterEnd);
            assertTrue(
                    p2SetupCopy > p2ScatterEnd,
                    "Phase 2 SETUP_COUNT_BUF must be copied after phase2_tile_scatter");
            assertTrue(
                    p2TileCountsCopy > p2ScatterEnd,
                    "Phase 2 TILE_COUNTS must be copied after phase2_tile_scatter");

            // Verify image barriers transitioned live layouts to TRANSFER_SRC_OPTIMAL and restored
            // via Sync2
            assertTrue(
                    sink.sawImageBarrier(
                            9001L,
                            VK10.VK_IMAGE_LAYOUT_GENERAL,
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            VK13.VK_ACCESS_2_TRANSFER_READ_BIT),
                    "OUT_COLOR capture must transition from tracked GENERAL layout to TRANSFER_SRC_OPTIMAL");
            assertTrue(
                    sink.sawImageBarrier(
                            9001L,
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            VK10.VK_IMAGE_LAYOUT_GENERAL,
                            0L),
                    "OUT_COLOR capture must restore back to tracked GENERAL layout");

            // N+0, N+1, N+2 must NOT complete the future
            coordinator.pollCompleted(captureFrame);
            assertFalse(future.isDone());
            coordinator.pollCompleted(captureFrame + 1);
            assertFalse(future.isDone());
            coordinator.pollCompleted(captureFrame + 2);
            assertFalse(future.isDone());
            assertEquals(
                    0,
                    stagingOps.destroyedCount,
                    "Staging buffers must not be destroyed before N+3");

            // N+3 MUST invalidate, extract snapshot, complete future, and retire staging to
            // DeferredCloseQueue
            coordinator.pollCompleted(captureFrame + 3);
            assertTrue(
                    future.isDone(),
                    "Capture future must complete at frameIndex >= captureFrameIndex + 3");
            CaptureSnapshot snap = future.join();
            assertEquals(captureFrame, snap.captureFrameIndex());
            assertEquals(width, snap.width());
            assertEquals(height, snap.height());
            assertTrue(
                    stagingOps.invalidatedCount > 0,
                    "Host-cached staging allocations must be invalidated on N+3");

            // Verify all 5 stage color/depth slices + visBuffer + Hi-Z + Phase 1 & Phase 2 counters
            // exist
            assertNotNull(snap.stageColor(CaptureStage.AFTER_SEED));
            assertNotNull(snap.stageColor(CaptureStage.AFTER_BLIT_OPAQUE));
            assertNotNull(snap.stageColor(CaptureStage.AFTER_SKY_CLOUDS));
            assertNotNull(snap.stageColor(CaptureStage.AFTER_TRANSLUCENT));
            assertNotNull(snap.stageColor(CaptureStage.AFTER_HAND));
            assertNotNull(snap.stageDepth(CaptureStage.AFTER_TRANSLUCENT));
            assertNotNull(snap.visBufferBytes());
            assertNotNull(snap.hiZMipBytes());
            assertEquals(sizing.hiZMipCount(), snap.hiZMipCount());
            assertNotNull(snap.phase1Buffers().get(EngineGraphResource.SETUP_COUNT_BUF));
            assertNotNull(snap.phase1Buffers().get(EngineGraphResource.INDIRECT_ARGS));
            assertNotNull(snap.phase1Buffers().get(EngineGraphResource.TILE_TOTAL_COUNTS));
            assertNotNull(snap.phase2Buffers().get(EngineGraphResource.SETUP_COUNT_BUF));
            assertNotNull(snap.phase2Buffers().get(EngineGraphResource.INDIRECT_ARGS));

            // DeferredCloseQueue reclaims retired staging once 3 more frames pass (or on close())
            coordinator.pollCompleted(captureFrame + 6);
            assertEquals(
                    stagingOps.allocatedCount,
                    stagingOps.destroyedCount,
                    "All retired staging allocations must be reclaimed by DeferredCloseQueue");
        }
    }

    @Test
    void rawSlicePresetCapturesRequestedPassResourceRange() {
        int width = 256;
        int height = 256;
        ViewportSizing sizing = ViewportSizing.compute(width, height, 128, 128);
        RenderGraphExecutor executor = new RenderGraphExecutor(width, height, false);
        FakeStagingOps stagingOps = new FakeStagingOps();
        FakeCopyRecorder copyRecorder = new FakeCopyRecorder(stagingOps);
        EventRecordingSink sink = new EventRecordingSink(sizing, copyRecorder);
        ComputeOutputTarget target =
                ComputeOutputTarget.internalFallback(
                        8001L,
                        8002L,
                        8003L,
                        8004L,
                        false,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);

        try (FrameCaptureCoordinator coordinator = new FrameCaptureCoordinator(stagingOps, 3)) {
            CompletableFuture<CaptureSnapshot> future =
                    coordinator.armCapture(
                            CaptureRequest.rawSlice(
                                    "raw-test",
                                    "phase1_tile_scatter",
                                    EngineGraphResource.TILE_TOTAL_COUNTS,
                                    0L,
                                    64L));
            coordinator.beginWorldFrame(5L, sizing, target, copyRecorder, executor);
            executor.executeWorld(
                    new RenderGraphExecutor.ExecutionParams(
                            DebugViewMode.SHADED,
                            2,
                            0,
                            0,
                            FramePassActivation.worldMask(
                                    DebugViewMode.SHADED, false, 0, false, false, false),
                            false,
                            target),
                    sink);
            coordinator.endWorldFrame(5L, executor);

            coordinator.pollCompleted(8L);
            assertTrue(future.isDone());
            CaptureSnapshot snap = future.join();
            assertNotNull(snap.rawSliceBytes());
            assertEquals(64, snap.rawSliceBytes().length);
            assertEquals(EngineGraphResource.TILE_TOTAL_COUNTS, snap.rawSliceResource());
        }
    }

    @Test
    void cloudLayerUsesEightBytesPerTexelAndSessionNeverLeaksOrDoubleDestroysStaging() {
        assertEquals(
                8,
                FrameCaptureCommandSink.resolveImageBytesPerTexel(
                        EngineGraphResource.CLOUD_LAYER,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8));
        assertEquals(
                8,
                FrameCaptureCommandSink.resolveImageBytesPerTexel(
                        EngineGraphResource.OUT_COLOR,
                        ComputeOutputTarget.ColorPrecision.HDR_RGBA16F));
        assertEquals(
                4,
                FrameCaptureCommandSink.resolveImageBytesPerTexel(
                        EngineGraphResource.OUT_DEPTH,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8));

        // Verify replacing an undersized staging slice retires the previous buffer and mid-read
        // throw
        // retires every remaining slice strictly once (zero double-destroy).
        FakeStagingOps throwingOps =
                new FakeStagingOps() {
                    int reads;

                    @Override
                    public byte[] readBytes(
                            CaptureStagingPool.StagingBuffer buffer, int byteLength) {
                        if (++reads == 2) {
                            throw new IllegalStateException("simulated staging readback failure");
                        }
                        return super.readBytes(buffer, byteLength);
                    }
                };
        try (CaptureStagingPool pool = new CaptureStagingPool(throwingOps, 1)) {
            CaptureSession session = new CaptureSession(CaptureRequest.summary("err-test", false));
            session.bindFrame(1L, 16, 16, ComputeOutputTarget.ColorPrecision.LDR_RGBA8, 1);
            session.acquireExtraSliceStaging("k1", 16L, pool);
            session.acquireExtraSliceStaging("k1", 64L, pool); // must retire the 16B buffer
            session.acquireExtraSliceStaging("k2", 32L, pool);
            session.acquireExtraSliceStaging("k3", 32L, pool);
            assertEquals(4, throwingOps.allocatedCount);

            assertThrows(
                    IllegalStateException.class,
                    () -> session.extractAndRetire(pool, 4L, Map.of(), Map.of()));
            pool.drainExpired(10L);
            assertEquals(
                    4,
                    throwingOps.destroyedCount,
                    "Every allocated staging buffer must be destroyed strictly once (no leak, no double destroy)");
        }
    }

    private static class FakeStagingOps implements CaptureStagingPool.StagingOps {
        private long nextHandle = 100_000L;
        private final Map<Long, byte[]> backing = new HashMap<>();
        int allocatedCount;
        int invalidatedCount;
        int destroyedCount;

        @Override
        public CaptureStagingPool.StagingBuffer allocate(long byteSize) {
            long buf = nextHandle++;
            long alloc = nextHandle++;
            int len = Math.toIntExact(Math.max(4L, byteSize));
            backing.put(buf, new byte[len]);
            allocatedCount++;
            return new CaptureStagingPool.StagingBuffer(buf, alloc, byteSize, 0L);
        }

        @Override
        public void invalidate(CaptureStagingPool.StagingBuffer buffer) {
            invalidatedCount++;
        }

        @Override
        public byte[] readBytes(CaptureStagingPool.StagingBuffer buffer, int byteLength) {
            byte[] src = backing.get(buffer.bufferHandle());
            byte[] out = new byte[byteLength];
            if (src != null) {
                System.arraycopy(src, 0, out, 0, Math.min(src.length, byteLength));
            }
            return out;
        }

        @Override
        public void destroy(CaptureStagingPool.StagingBuffer buffer) {
            backing.remove(buffer.bufferHandle());
            destroyedCount++;
        }

        void writePattern(long dstStagingBuf, long dstOffset, int tag) {
            byte[] arr = backing.get(dstStagingBuf);
            if (arr != null && dstOffset + 4 <= arr.length) {
                ByteBuffer.wrap(arr).order(ByteOrder.LITTLE_ENDIAN).putInt((int) dstOffset, tag);
            }
        }
    }

    private static final class FakeCopyRecorder implements FrameCaptureCommandSink.CopyRecorder {
        private final FakeStagingOps stagingOps;
        private EventRecordingSink sink;

        FakeCopyRecorder(FakeStagingOps stagingOps) {
            this.stagingOps = stagingOps;
        }

        void attachSink(EventRecordingSink sink) {
            this.sink = sink;
        }

        @Override
        public void copyBuffer(
                long srcBuffer, long srcOffset, long dstBuffer, long dstOffset, long size) {
            if (sink != null) {
                sink.events.add("copy_buf:" + srcBuffer + ":" + srcOffset + ":" + size);
            }
            stagingOps.writePattern(dstBuffer, dstOffset, (int) srcBuffer);
        }

        @Override
        public void copyImageMipsToBuffer(
                long srcImage,
                int srcLayout,
                long dstBuffer,
                int width,
                int height,
                int mipLevels,
                int bytesPerTexel,
                int aspectMask) {
            if (sink != null) {
                sink.events.add("copy_img:" + srcImage + ":mips=" + mipLevels);
            }
            stagingOps.writePattern(dstBuffer, 0L, (int) srcImage);
        }
    }

    private record RecordedImgBarrier(long handle, int oldLayout, int newLayout, long dstAccess) {}

    private static final class EventRecordingSink implements RenderGraphCommandSink {
        private final ViewportSizing sizing;
        final List<String> events = new ArrayList<>();
        final List<RecordedImgBarrier> imgBarriers = new ArrayList<>();

        private final RuntimeResourceStateTracker.ResourceHandleTable handles =
                new RuntimeResourceStateTracker.ResourceHandleTable() {
                    @Override
                    public long handle(int ord) {
                        EngineGraphResource res = EngineGraphResource.values()[ord];
                        return switch (res) {
                            case OUT_COLOR -> 9001L;
                            case OUT_DEPTH -> 9003L;
                            default -> 10_000L + ord;
                        };
                    }

                    @Override
                    public int mipLevels(int ord) {
                        return EngineGraphResource.values()[ord].computeMipCount(sizing);
                    }

                    @Override
                    public int aspectMask(int ord) {
                        return VK10.VK_IMAGE_ASPECT_COLOR_BIT;
                    }
                };

        EventRecordingSink(ViewportSizing sizing, FakeCopyRecorder recorder) {
            this.sizing = sizing;
            recorder.attachSink(this);
        }

        int firstCopyIndex(EngineGraphResource res, int fromIndex) {
            long h = handles.handle(res.ordinal());
            String prefix = "copy_buf:" + h + ":";
            for (int i = Math.max(0, fromIndex); i < events.size(); i++) {
                if (events.get(i).startsWith(prefix)) {
                    return i;
                }
            }
            return -1;
        }

        boolean sawImageBarrier(long handle, int oldLayout, int newLayout, long requiredDstAccess) {
            for (RecordedImgBarrier b : imgBarriers) {
                if (b.handle == handle
                        && b.oldLayout == oldLayout
                        && b.newLayout == newLayout
                        && (requiredDstAccess == 0L || (b.dstAccess & requiredDstAccess) != 0L)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public RuntimeResourceStateTracker.ResourceHandleTable handleTable() {
            return handles;
        }

        @Override
        public void emitSync2Barriers(
                int bufCount,
                long[] bufHandles,
                long[] bufSrcStage,
                long[] bufSrcAccess,
                long[] bufDstStage,
                long[] bufDstAccess,
                int imgCount,
                long[] imgHandles,
                long[] imgSrcStage,
                long[] imgSrcAccess,
                long[] imgDstStage,
                long[] imgDstAccess,
                int[] imgOldLayout,
                int[] imgNewLayout,
                int[] imgMipLevels,
                int[] imgAspectMasks) {
            for (int i = 0; i < imgCount; i++) {
                imgBarriers.add(
                        new RecordedImgBarrier(
                                imgHandles[i], imgOldLayout[i], imgNewLayout[i], imgDstAccess[i]));
            }
        }

        @Override
        public void onPassBoundary(String passId, boolean begin) {
            events.add((begin ? "pass_begin:" : "pass_end:") + passId);
        }

        @Override
        public void timestamp(GpuPassId pass, boolean isStart) {}

        @Override
        public void performPreFrameTransfers(boolean isHand) {}

        @Override
        public void performPhase2Transfers() {}

        @Override
        public void fastClearColorAndDepth(long colorImage, long depthImage) {}

        @Override
        public void pushDescriptors(ComputePassId passId, int hiZStage, int hiZSamplerLayout) {}

        @Override
        public void pushConstants2i(ComputePassId passId, int p0, int p1) {}

        @Override
        public void pushConstants6i(
                ComputePassId passId, int p0, int p1, int p2, int p3, int p4, int p5) {}

        @Override
        public void dispatch(int x, int y, int z) {}

        @Override
        public void dispatchIndirect(long indirectBuffer, long byteOffset) {}
    }
}
