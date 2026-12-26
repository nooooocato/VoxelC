package dev.voxelc.debug.core.watch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
import dev.voxelc.debug.core.capture.CaptureStagingPool;
import dev.voxelc.debug.core.capture.FrameCaptureCommandSink;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

@Tag("fast")
class BlackBoxFlightRecorderTest {

    private static final int W = 64;
    private static final int H = 48;

    @Test
    void worldJoinTriggerExportsChronologicalFilmstripAndReTriggersOnWorldEpochChange(
            @TempDir Path tmp) throws Exception {
        MockSlabOps ops = new MockSlabOps();
        CaptureDirectoryManager dm = new CaptureDirectoryManager(tmp);
        try (BlackBoxFlightRecorder rec = new BlackBoxFlightRecorder(ops, 3)) {
            rec.setBottomUp(false);
            BlackBoxWatchSpec spec =
                    BlackBoxWatchSpec.parseShorthand("world_join,stride=2,frames=8");
            assertNotNull(spec);
            assertEquals(8, spec.ringSlots());
            assertEquals(0, spec.preFrames());
            assertEquals(7, spec.postFrames());
            assertEquals(2, spec.sampleStride());
            assertTrue(spec.hasTrigger(BlackBoxWatchSpec.TRIGGER_WORLD_JOIN));

            rec.arm(spec, dm, Runnable::run, null);
            CompletableFuture<BlackBoxFilmstripRenderer.ExportArtifacts> dump1Future =
                    rec.awaitNextDump();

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
            RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
            RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();
            MockCopyRecorder copy = new MockCopyRecorder(ops, sink.handleTable(), W, H);

            // Frames 1..15 capture 8 strided frames (1,3,5,7,9,11,13,15); N+3 completes at frame
            // 18.
            for (long f = 1; f <= 18; f++) {
                rec.pollCompleted(f);
                long frame = f;
                stepFrame(
                        rec,
                        frame,
                        sizing,
                        target,
                        copy,
                        tracker,
                        sink,
                        fi -> meta(fi, 1L, 0, 0, (int) fi, 0, 10, 0L, 0, 0));
            }
            BlackBoxFilmstripRenderer.ExportArtifacts art1 = dump1Future.get(2, TimeUnit.SECONDS);
            assertEquals(8, art1.frameCount());
            assertTrue(Files.exists(art1.filmstripPng()) && Files.size(art1.filmstripPng()) > 0L);
            assertTrue(
                    Files.exists(art1.triggerFramePng())
                            && Files.size(art1.triggerFramePng()) > 0L);
            String timeline = Files.readString(art1.timelineJson());
            assertTrue(timeline.contains("\"triggerReason\": \"world_join("), timeline);
            assertTrue(
                    timeline.contains("\"frameIndex\":1,")
                            && timeline.contains("\"frameIndex\":15,"),
                    timeline);
            BufferedImage sheet = ImageIO.read(art1.filmstripPng().toFile());
            assertTrue(sheet.getWidth() >= 4 * 240 && sheet.getHeight() >= 2 * 150);

            // Re-armed recorder stays quiet on same worldEpoch, then fires again when worldEpoch
            // advances.
            assertTrue(rec.isArmed());
            CompletableFuture<BlackBoxFilmstripRenderer.ExportArtifacts> dump2Future =
                    rec.awaitNextDump();
            for (long f = 19; f <= 25; f++) {
                rec.pollCompleted(f);
                stepFrame(
                        rec,
                        f,
                        sizing,
                        target,
                        copy,
                        tracker,
                        sink,
                        fi -> meta(fi, 1L, 0, 0, 20, 0, 10, 0L, 0, 0));
            }
            assertFalse(
                    dump2Future.isDone(),
                    "Must not re-trigger world_join while worldEpoch is unchanged");

            for (long f = 26; f <= 44; f++) {
                rec.pollCompleted(f);
                stepFrame(
                        rec,
                        f,
                        sizing,
                        target,
                        copy,
                        tracker,
                        sink,
                        fi -> meta(fi, 2L, 0, 0, 0, 0, 5, 0L, 0, 0));
            }
            BlackBoxFilmstripRenderer.ExportArtifacts art2 = dump2Future.get(2, TimeUnit.SECONDS);
            assertEquals(8, art2.frameCount());
            assertEquals(2, rec.statusSnapshot().dumpsCompleted());
            assertEquals(
                    1,
                    ops.allocCount,
                    "Ring slab must be allocated once and reused across re-arms");
        }
        assertEquals(1, ops.destroyCount);
    }

    @Test
    void diskFlushAcrossRingWrapExportsExactPrePostWindow(@TempDir Path tmp) throws Exception {
        MockSlabOps ops = new MockSlabOps();
        CaptureDirectoryManager dm = new CaptureDirectoryManager(tmp);
        try (BlackBoxFlightRecorder rec = new BlackBoxFlightRecorder(ops, 3)) {
            rec.setBottomUp(false);
            BlackBoxWatchSpec spec =
                    new BlackBoxWatchSpec(
                            "flush_wrap",
                            8,
                            3,
                            2,
                            1,
                            Set.of(BlackBoxWatchSpec.TRIGGER_DISK_FLUSH),
                            0.015,
                            0.025,
                            0.15,
                            64,
                            2,
                            false,
                            false,
                            1);
            rec.arm(spec, dm, Runnable::run, null);
            CompletableFuture<BlackBoxFilmstripRenderer.ExportArtifacts> dumpFuture =
                    rec.awaitNextDump();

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
            RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
            RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();
            MockCopyRecorder copy = new MockCopyRecorder(ops, sink.handleTable(), W, H);

            // Wrap ring (capacity 8): frames 1..12 normal, frame 13 triggers disk_flush (+1 write),
            // frames 14..15 post-capture, frame 18 completes N+3 drain.
            for (long f = 1; f <= 18; f++) {
                rec.pollCompleted(f);
                long writes = f >= 13 ? 1L : 0L;
                stepFrame(
                        rec,
                        f,
                        sizing,
                        target,
                        copy,
                        tracker,
                        sink,
                        fi -> meta(fi, 1L, 0, 0, 50, 20, 4, writes, 0, 0));
            }
            BlackBoxFilmstripRenderer.ExportArtifacts art = dumpFuture.get(2, TimeUnit.SECONDS);
            assertEquals(6, art.frameCount(), "3 pre + 1 trigger + 2 post = 6 frames");
            String timeline = Files.readString(art.timelineJson());
            assertTrue(timeline.contains("disk_flush(0->1"), timeline);
            assertTrue(
                    timeline.contains("\"frameIndex\":10,")
                            && timeline.contains("\"frameIndex\":15,"),
                    timeline);
            assertFalse(
                    timeline.contains("\"frameIndex\":9,"),
                    "Older frames outside preFrames must be omitted");
            assertFalse(rec.isArmed(), "Oneshot watch must disarm cleanly after dump");
        }
    }

    @Test
    void darkSpikeVisualTriggerInvokesAutoFreezeAndExportsAnomaly(@TempDir Path tmp)
            throws Exception {
        MockSlabOps ops = new MockSlabOps();
        CaptureDirectoryManager dm = new CaptureDirectoryManager(tmp);
        AtomicInteger freezeCount = new AtomicInteger();
        try (BlackBoxFlightRecorder rec = new BlackBoxFlightRecorder(ops, 3)) {
            rec.setBottomUp(false);
            BlackBoxWatchSpec spec =
                    BlackBoxWatchSpec.parseShorthand(
                            "dark_spike,sky_spike,frames=10,pre=2,post=2,autoFreeze");
            assertNotNull(spec);
            assertTrue(spec.autoFreeze());
            rec.arm(spec, dm, Runnable::run, freezeCount::incrementAndGet);
            CompletableFuture<BlackBoxFilmstripRenderer.ExportArtifacts> dumpFuture =
                    rec.awaitNextDump();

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
            RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
            RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();
            MockCopyRecorder copy = new MockCopyRecorder(ops, sink.handleTable(), W, H);

            // Frames 1..5 clean terrain; frame 6 injects black square; N+3 poll at frame 9 fires
            // dark_spike + autoFreeze.
            for (long f = 1; f <= 16; f++) {
                rec.pollCompleted(f);
                copy.injectDarkHole = (f == 6);
                stepFrame(
                        rec,
                        f,
                        sizing,
                        target,
                        copy,
                        tracker,
                        sink,
                        fi -> meta(fi, 1L, 0, 0, 100, 30, 8, 0L, 0, 0));
            }
            BlackBoxFilmstripRenderer.ExportArtifacts art = dumpFuture.get(2, TimeUnit.SECONDS);
            assertEquals(
                    1, freezeCount.get(), "autoFreeze callback must fire exactly once on trigger");
            String timeline = Files.readString(art.timelineJson());
            assertTrue(timeline.contains("dark_spike("), timeline);
            assertEquals(
                    5, art.frameCount(), "2 pre + 1 trigger + 2 post = 5 frames around dark spike");
        }
    }

    @Test
    void eventAndVisualEvaluatorsDetectAllConfiguredEdges() {
        BlackBoxWatchSpec spec =
                BlackBoxWatchSpec.fromJson(
                        "{\"triggers\":[\"disk_flush\",\"view_center_jump\",\"retire_spike\",\"capacity_rollback\","
                                + "\"dark_spike\",\"sky_spike\",\"luma_flash\"],\"retireSpikeMin\":32,\"viewJumpChunks\":2}");
        BlackBoxFrameMeta prev = meta(1L, 1L, 0, 0, 10, 5, 4, 2L, 0, 0);

        Optional<String> jump =
                BlackBoxTriggerEvaluator.evaluateEventTrigger(
                        spec, prev, meta(2L, 1L, 48, 0, 10, 5, 4, 2L, 0, 0), false);
        assertTrue(jump.isPresent() && jump.get().startsWith("view_center_jump("));

        Optional<String> retire =
                BlackBoxTriggerEvaluator.evaluateEventTrigger(
                        spec, prev, meta(2L, 1L, 0, 0, 10, 5, 4, 2L, 40, 0), false);
        assertTrue(retire.isPresent() && retire.get().startsWith("retire_spike("));

        Optional<String> rollback =
                BlackBoxTriggerEvaluator.evaluateEventTrigger(
                        spec, prev, meta(2L, 1L, 0, 0, 10, 5, 4, 2L, 0, 1), false);
        assertTrue(rollback.isPresent() && rollback.get().startsWith("capacity_rollback("));

        var baseVis = new BlackBoxTriggerEvaluator.VisualStats(true, 0.20, 0.001, 0.50);
        assertTrue(
                BlackBoxTriggerEvaluator.evaluateVisualTrigger(
                                spec,
                                baseVis,
                                new BlackBoxTriggerEvaluator.VisualStats(true, 0.30, 0.001, 0.50))
                        .orElse("")
                        .startsWith("sky_spike("));
        assertTrue(
                BlackBoxTriggerEvaluator.evaluateVisualTrigger(
                                spec,
                                baseVis,
                                new BlackBoxTriggerEvaluator.VisualStats(true, 0.20, 0.001, 0.80))
                        .orElse("")
                        .startsWith("luma_flash("));
    }

    private static void stepFrame(
            BlackBoxFlightRecorder rec,
            long frameIndex,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            MockCopyRecorder copy,
            RuntimeResourceStateTracker tracker,
            RecordingRenderGraphCommandSink sink,
            BlackBoxFlightRecorder.MetaSupplier metaSupplier) {
        sink.onPassBoundary("present_transition", true);
        tracker.primeImage(
                EngineGraphResource.OUT_COLOR,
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
        rec.bindLiveFrame(frameIndex, sizing, target, copy, metaSupplier);
        rec.captureHook().onPassBoundary("present_transition", true, false, tracker, sink);
    }

    private static BlackBoxFrameMeta meta(
            long frameIndex,
            long worldEpoch,
            double camX,
            double camZ,
            int l0,
            int l1,
            int l4,
            long diskWrites,
            int retires,
            int uploadFailed) {
        return new BlackBoxFrameMeta(
                frameIndex,
                frameIndex * 8L,
                worldEpoch,
                camX,
                120.0,
                camZ,
                0f,
                0f,
                l0 + l1 + l4,
                l0,
                l1,
                0,
                0,
                0,
                l4,
                0,
                0,
                0,
                0,
                0,
                retires,
                diskWrites,
                0,
                false,
                1L,
                l0,
                uploadFailed,
                false);
    }

    private static final class MockSlabOps implements CaptureStagingPool.StagingOps {
        int allocCount;
        int destroyCount;
        ByteBuffer activeNative;

        @Override
        public CaptureStagingPool.StagingBuffer allocate(long byteSize) {
            allocCount++;
            activeNative =
                    MemoryUtil.memCalloc(Math.toIntExact(byteSize)).order(ByteOrder.LITTLE_ENDIAN);
            return new CaptureStagingPool.StagingBuffer(
                    0x9100L + allocCount,
                    0xA100L + allocCount,
                    byteSize,
                    MemoryUtil.memAddress(activeNative));
        }

        @Override
        public void invalidate(CaptureStagingPool.StagingBuffer buffer) {}

        @Override
        public byte[] readBytes(CaptureStagingPool.StagingBuffer buffer, int byteLength) {
            throw new AssertionError(
                    "BlackBoxFlightRecorder must not allocate intermediate byte[] copies");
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
        private final long hizHandle;
        private final int w;
        private final int h;
        boolean injectDarkHole;

        MockCopyRecorder(
                MockSlabOps ops,
                RuntimeResourceStateTracker.ResourceHandleTable handles,
                int w,
                int h) {
            this.ops = ops;
            this.colorHandle = handles.handle(EngineGraphResource.OUT_COLOR.ordinal());
            this.hizHandle = handles.handle(EngineGraphResource.HIZ_PYRAMID.ordinal());
            this.w = w;
            this.h = h;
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
            if (srcImage == colorHandle && mipLevel == 0) {
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        boolean hole = injectDarkHole && x >= 16 && x < 48 && y >= 12 && y < 36;
                        int p = off + ((y * w + x) << 2);
                        slab.put(p, (byte) (hole ? 0 : 120));
                        slab.put(p + 1, (byte) (hole ? 0 : 150));
                        slab.put(p + 2, (byte) (hole ? 0 : 180));
                        slab.put(p + 3, (byte) 255);
                    }
                }
            } else if (srcImage == hizHandle) {
                for (int i = 0; i < mipW * mipH; i++) {
                    slab.putFloat(off + (i << 2), 0.45f);
                }
            }
        }
    }
}
