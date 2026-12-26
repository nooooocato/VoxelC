package dev.voxelc.debug.core.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.debug.core.probe.ProbeSpec;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

@Tag("fast")
class TemporalBurstRecorderTest {

    private static final int W = 64;
    private static final int H = 48;

    @Test
    void reusesSinglePreAllocatedSlabNarrowsTailRestoreBarrierAndExportsOnlyAnomalyTriplets(
            @TempDir Path tmp) throws Exception {
        MockSlabOps ops = new MockSlabOps();
        try (TemporalBurstRecorder recorder = new TemporalBurstRecorder(ops, 3)) {
            ViewportSizing sizing = ViewportSizing.compute(W, H, 1024, 1024);
            ComputeOutputTarget target =
                    new ComputeOutputTarget(
                            0x100L,
                            0x101L,
                            0x102L,
                            0x103L,
                            W,
                            H,
                            1,
                            1,
                            false,
                            ComputeOutputTarget.ColorPrecision.LDR_RGBA8);

            // Bounds guards: > 720p or > 64 frames rejected cleanly
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            recorder.startBurst(
                                    ProbeSpec.defaults(8),
                                    ViewportSizing.compute(1920, 1080, 1024, 1024),
                                    target,
                                    tmp.resolve("bad1")));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            recorder.startBurst(
                                    ProbeSpec.fromJson("{\"schema\":1,\"frames\":65}"),
                                    sizing,
                                    target,
                                    tmp.resolve("bad2")));

            // Burst 1: Clean 5-frame burst -> 1 slab alloc before frame 0, 0 allocs mid-burst, 0
            // PNGs written
            Path outClean = tmp.resolve("clean");
            CompletableFuture<TemporalBurstRecorder.BurstResult> f1 =
                    recorder.startBurst(ProbeSpec.defaults(5), sizing, target, outClean);
            assertEquals(1, ops.allocCount, "Single slab must be pre-allocated before frame 0");
            assertEquals(0, ops.invalidateCount);

            RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
            RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();
            MockCopyRecorder copyRec = new MockCopyRecorder(ops, sink.handleTable(), W, H, false);
            for (int k = 0; k < 5; k++) {
                sink.onPassBoundary("present_transition", true);
                primeTailImages(tracker);
                copyRec.setCurrentFrame(k);
                recorder.recordFrameTail(
                        100L + k, 50L, false, 0, 0f, 0f, 70f, 0, 80, 0, sizing, target, copyRec,
                        tracker, sink);
                assertEquals(1, ops.allocCount, "Zero allocations allowed mid-burst");
            }

            // Verify tail restore barriers narrowed to FRAGMENT_SHADER_BIT (not ALL_COMMANDS_BIT)
            // for OUT_COLOR/OUT_DEPTH
            var imgBarriers = sink.imageBarriersBefore("present_transition");
            boolean sawFragmentRestore =
                    imgBarriers.stream()
                            .anyMatch(ev ->
                                    ev.newLayout() == VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
                                            && ev.dstStageMask()
                                                    == VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT);
            boolean sawAllCommandsRestore =
                    imgBarriers.stream()
                            .anyMatch(ev ->
                                    ev.newLayout() == VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
                                            && (ev.dstStageMask()
                                                            & VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT)
                                                    != 0L);
            assertTrue(sawFragmentRestore, "Tail restore must target FRAGMENT_SHADER_BIT");
            assertFalse(sawAllCommandsRestore, "Tail restore must NOT stall on ALL_COMMANDS_BIT");

            // Not completed until N+3 (frame 104 + 3 = 107)
            recorder.pollCompleted(106L);
            assertFalse(f1.isDone());
            assertEquals(0, ops.invalidateCount);

            recorder.pollCompleted(107L);
            TemporalBurstRecorder.BurstResult res1 = f1.get(2, TimeUnit.SECONDS);
            assertTrue(res1.report().passed());
            assertEquals(1, ops.invalidateCount, "Exactly 1 post-N+3 slab invalidation");
            assertTrue(res1.exportedPngs().isEmpty(), "Clean burst must write 0 PNGs");

            // Burst 2: Injected 1-frame depth dropout on frame 2 -> REUSES same slab (allocCount
            // still 1) and exports triplet (1,2,3)
            Path outFail = tmp.resolve("fail");
            CompletableFuture<TemporalBurstRecorder.BurstResult> f2 =
                    recorder.startBurst(ProbeSpec.defaults(5), sizing, target, outFail);
            assertEquals(1, ops.allocCount, "Second same-size burst must reuse pre-allocated slab");
            MockCopyRecorder failCopy = new MockCopyRecorder(ops, sink.handleTable(), W, H, true);
            for (int k = 0; k < 5; k++) {
                sink.onPassBoundary("present_transition", true);
                primeTailImages(tracker);
                failCopy.setCurrentFrame(k);
                recorder.recordFrameTail(
                        200L + k, 60L, false, 0, 0f, 0f, 70f, 0, 80, 0, sizing, target, failCopy,
                        tracker, sink);
            }
            recorder.pollCompleted(207L);
            TemporalBurstRecorder.BurstResult res2 = f2.get(2, TimeUnit.SECONDS);
            assertFalse(res2.report().passed());
            assertEquals(List.of(2), res2.report().flaggedFrames());
            assertEquals(
                    3,
                    res2.exportedPngs().size(),
                    "Must export exactly triplet (k*-1, k*, k*+1) PNGs");
            for (Path png : res2.exportedPngs()) {
                assertTrue(Files.exists(png) && Files.size(png) > 0L);
            }

            // Burst 3: Mid-burst viewport resize aborts cleanly without out-of-bounds copy
            CompletableFuture<TemporalBurstRecorder.BurstResult> f3 =
                    recorder.startBurst(
                            ProbeSpec.defaults(4), sizing, target, tmp.resolve("resize_abort"));
            ViewportSizing resized = ViewportSizing.compute(W + 16, H, 1024, 1024);
            sink.onPassBoundary("present_transition", true);
            primeTailImages(tracker);
            recorder.recordFrameTail(
                    300L, 70L, false, 0, 0f, 0f, 70f, 0, 80, 0, resized, target, copyRec, tracker,
                    sink);
            assertTrue(
                    f3.isCompletedExceptionally(),
                    "Mid-burst viewport resize must abort burst future cleanly");
            assertFalse(recorder.isBusy(), "Aborted burst must release busy state cleanly");
        }
        assertEquals(1, ops.destroyCount, "Slab must be destroyed cleanly on close()");
    }

    private static void primeTailImages(RuntimeResourceStateTracker tracker) {
        tracker.primeImage(
                EngineGraphResource.OUT_COLOR,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                true);
        tracker.primeImage(
                EngineGraphResource.OUT_DEPTH,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                true);
        tracker.primeImage(
                EngineGraphResource.HIZ_PYRAMID,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                true);
    }

    private static final class MockSlabOps implements CaptureStagingPool.StagingOps {
        int allocCount;
        int invalidateCount;
        int destroyCount;
        ByteBuffer activeNative;

        @Override
        public CaptureStagingPool.StagingBuffer allocate(long byteSize) {
            allocCount++;
            activeNative =
                    MemoryUtil.memCalloc(Math.toIntExact(byteSize)).order(ByteOrder.LITTLE_ENDIAN);
            long addr = MemoryUtil.memAddress(activeNative);
            return new CaptureStagingPool.StagingBuffer(
                    0x9000L + allocCount, 0xA000L + allocCount, byteSize, addr);
        }

        @Override
        public void invalidate(CaptureStagingPool.StagingBuffer buffer) {
            invalidateCount++;
        }

        @Override
        public byte[] readBytes(CaptureStagingPool.StagingBuffer buffer, int byteLength) {
            throw new AssertionError(
                    "TemporalBurstRecorder must not allocate intermediate byte[] copies");
        }

        @Override
        public void destroy(CaptureStagingPool.StagingBuffer buffer) {
            destroyCount++;
            if (activeNative != null) {
                MemoryUtil.memFree(activeNative);
                activeNative = null;
            }
        }
    }

    private static final class MockCopyRecorder implements FrameCaptureCommandSink.CopyRecorder {
        private final MockSlabOps ops;
        private final long colorHandle;
        private final long depthHandle;
        private final int w;
        private final int h;
        private final boolean injectDropoutAt2;
        private int currentFrame;

        MockCopyRecorder(
                MockSlabOps ops,
                RuntimeResourceStateTracker.ResourceHandleTable handles,
                int w,
                int h,
                boolean injectDropoutAt2) {
            this.ops = ops;
            this.colorHandle = handles.handle(EngineGraphResource.OUT_COLOR.ordinal());
            this.depthHandle = handles.handle(EngineGraphResource.OUT_DEPTH.ordinal());
            this.w = w;
            this.h = h;
            this.injectDropoutAt2 = injectDropoutAt2;
        }

        void setCurrentFrame(int k) {
            this.currentFrame = k;
        }

        @Override
        public void copyBuffer(
                long srcBuffer, long srcOffset, long dstBuffer, long dstOffset, long size) {}

        @Override
        public void copyImageMipsToBuffer(
                long srcImage,
                int srcLayout,
                long dstBuffer,
                int width,
                int height,
                int mipLevels,
                int bytesPerTexel,
                int aspectMask) {}

        @Override
        public void copyImageSingleMipToBuffer(
                long srcImage,
                int srcLayout,
                long dstBuffer,
                long dstOffset,
                int mipLevel,
                int mipW,
                int mipH,
                int aspectMask) {
            ByteBuffer slab = ops.activeNative;
            int off = Math.toIntExact(dstOffset);
            if (mipLevel == 0 && srcImage == colorHandle) {
                for (int i = 0; i < w * h; i++) {
                    slab.put(off + (i << 2), (byte) 110);
                    slab.put(off + (i << 2) + 1, (byte) 140);
                    slab.put(off + (i << 2) + 2, (byte) 170);
                    slab.put(off + (i << 2) + 3, (byte) 255);
                }
            } else if (mipLevel == 0 && srcImage == depthHandle) {
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        boolean hole =
                                injectDropoutAt2
                                        && currentFrame == 2
                                        && x >= 10
                                        && x < 22
                                        && y >= 10
                                        && y < 22;
                        slab.putFloat(off + ((y * w + x) << 2), hole ? 0.0f : 0.45f);
                    }
                }
            }
        }
    }
}
