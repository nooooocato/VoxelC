package dev.voxelc.debug.core.capture;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.PassBoundaryCaptureHook;
import dev.voxelc.core.rendergraph.RenderGraphCommandSink;
import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.debug.core.probe.ProbeSpec;
import dev.voxelc.debug.core.probe.TemporalOscilloscope;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import javax.imageio.ImageIO;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;

/**
 * Zero-observer-effect {@code <= 720p} single-slab temporal burst recorder. Pre-allocates and
 * reuses one pinned {@code HOST_CACHED | MAPPED} VMA slab ({@code <= 256 MiB}), copies {@code
 * OUT_COLOR}, {@code OUT_DEPTH}, and {@code HIZ_PYRAMID} Mip 3 at frame tail with narrowed restore
 * barriers, invalidates once post-{@code N+3}, evaluates {@link TemporalOscilloscope} directly over
 * mapped memory, and exports {@code DataBufferInt} PNGs strictly for anomalous {@code (k*-1, k*,
 * k*+1)} triplets.
 */
public final class TemporalBurstRecorder implements AutoCloseable {

    public static final long MAX_SLAB_BYTES = 256L * 1024L * 1024L;

    /** Completed burst result including oracle verdict, frame range, and exported anomaly PNGs. */
    public record BurstResult(
            TemporalOscilloscope.Report report,
            long firstFrameIndex,
            long lastFrameIndex,
            int width,
            int height,
            List<Path> exportedPngs) {}

    /** Per-frame telemetry supplier invoked once per recorded World frame (zero allocations). */
    @FunctionalInterface
    public interface FrameTelemetrySupplier {
        TemporalOscilloscope.FrameMeta snapshot(int burstIndex, long frameIndex);
    }

    private final CaptureStagingPool.StagingOps ops;
    private final int completionDelayFrames;
    private CaptureStagingPool.StagingBuffer slab;
    private boolean closed;

    // Active burst state
    private ProbeSpec activeSpec;
    private int width, height, colorBpp, hizMip, hizW, hizH;
    private long colorBytes, depthBytes, frameStride;
    private int recordedCount;
    private long firstFrameIndex = -1L;
    private long lastFrameIndex = -1L;
    private Path artifactDir;
    private TemporalOscilloscope.FrameMeta[] metas;
    private CompletableFuture<BurstResult> activeFuture;
    private FrameTelemetrySupplier telemetrySupplier;
    private FrameCaptureCommandSink.CopyRecorder liveCopyRecorder;
    private ViewportSizing liveSizing;
    private ComputeOutputTarget liveTarget;
    private long liveFrameIndex;

    private final PassBoundaryCaptureHook hook =
            (passId, begin, isHand, tracker, sink) -> {
                if (begin && !isHand && "present_transition".equals(passId) && isRecording()) {
                    TemporalOscilloscope.FrameMeta m =
                            telemetrySupplier != null
                                    ? telemetrySupplier.snapshot(recordedCount, liveFrameIndex)
                                    : new TemporalOscilloscope.FrameMeta(
                                            liveFrameIndex,
                                            0L,
                                            false,
                                            0,
                                            0f,
                                            0f,
                                            70f,
                                            0,
                                            0,
                                            0,
                                            0f,
                                            0f);
                    recordFrameTail(m, liveSizing, liveTarget, liveCopyRecorder, tracker, sink);
                }
            };

    public TemporalBurstRecorder(CaptureStagingPool.StagingOps ops, int completionDelayFrames) {
        this.ops = Objects.requireNonNull(ops, "ops");
        this.completionDelayFrames = Math.max(1, completionDelayFrames);
    }

    /**
     * @return {@code true} while actively recording burst frames into the mapped slab.
     */
    public synchronized boolean isRecording() {
        return activeFuture != null && recordedCount < activeSpec.frames();
    }

    /**
     * @return {@code true} when a burst is recording or awaiting {@code N+3} completion.
     */
    public synchronized boolean isBusy() {
        return activeFuture != null;
    }

    /**
     * @return zero-alloc {@link PassBoundaryCaptureHook} attached during active burst frames.
     */
    public PassBoundaryCaptureHook captureHook() {
        return hook;
    }

    /** Binds per-frame live Vulkan handles before {@code present_transition} executes. */
    public void bindLiveFrame(
            long frameIndex,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            FrameCaptureCommandSink.CopyRecorder copyRecorder,
            FrameTelemetrySupplier supplier) {
        this.liveFrameIndex = frameIndex;
        this.liveSizing = sizing;
        this.liveTarget = target;
        this.liveCopyRecorder = copyRecorder;
        this.telemetrySupplier = supplier;
    }

    /** Pre-allocates/reuses the single pinned slab and arms a new burst before frame {@code 0}. */
    public synchronized CompletableFuture<BurstResult> startBurst(
            ProbeSpec spec, ViewportSizing sizing, ComputeOutputTarget target, Path artifactDir) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(sizing, "sizing");
        Objects.requireNonNull(target, "target");
        if (closed) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("TemporalBurstRecorder is closed"));
        }
        if (activeFuture != null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Another temporal burst is already active"));
        }
        int w = sizing.width();
        int h = sizing.height();
        spec.validateDimensions(w, h);
        int bpp = target.colorPrecision() == ComputeOutputTarget.ColorPrecision.HDR_RGBA16F ? 8 : 4;
        int mip = Math.min(3, Math.max(0, sizing.hiZMipCount() - 1));
        int hw = ViewportSizing.mipDim(w, mip);
        int hh = ViewportSizing.mipDim(h, mip);
        long cBytes = (long) w * h * bpp;
        long dBytes = (long) w * h * Float.BYTES;
        long hBytes = (long) hw * hh * Float.BYTES;
        long stride = (cBytes + dBytes + hBytes + 255L) & ~255L;
        long totalBytes = stride * spec.frames();
        if (totalBytes > MAX_SLAB_BYTES) {
            throw new IllegalArgumentException(
                    "Burst slab " + totalBytes + " B exceeds 256 MiB cap");
        }
        if (slab == null || slab.byteSize() < totalBytes) {
            if (slab != null) {
                ops.destroy(slab);
                slab = null;
            }
            slab = ops.allocate(totalBytes);
        }
        this.activeSpec = spec;
        this.width = w;
        this.height = h;
        this.colorBpp = bpp;
        this.hizMip = mip;
        this.hizW = hw;
        this.hizH = hh;
        this.colorBytes = cBytes;
        this.depthBytes = dBytes;
        this.frameStride = stride;
        this.recordedCount = 0;
        this.firstFrameIndex = -1L;
        this.lastFrameIndex = -1L;
        this.artifactDir = artifactDir;
        this.metas = new TemporalOscilloscope.FrameMeta[spec.frames()];
        this.activeFuture = new CompletableFuture<>();
        return this.activeFuture;
    }

    /**
     * Records 3 single-region frame-tail copies into the pre-allocated slab with narrowed restore
     * barriers.
     */
    public synchronized void recordFrameTail(
            long frameIndex,
            long gameTick,
            boolean uploaded,
            int terrainPending,
            float yawDeg,
            float pitchDeg,
            float fovDeg,
            double posX,
            double posY,
            double posZ,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            FrameCaptureCommandSink.CopyRecorder copyRecorder,
            RuntimeResourceStateTracker tracker,
            RenderGraphCommandSink sink) {
        recordFrameTail(
                new TemporalOscilloscope.FrameMeta(
                        frameIndex,
                        gameTick,
                        uploaded,
                        terrainPending,
                        yawDeg,
                        pitchDeg,
                        fovDeg,
                        posX,
                        posY,
                        posZ,
                        0f,
                        0f),
                sizing,
                target,
                copyRecorder,
                tracker,
                sink);
    }

    /**
     * Records 3 single-region frame-tail copies using a caller-supplied {@link
     * TemporalOscilloscope.FrameMeta} (preserving Stage-2 telemetry scalars with zero duplicate
     * record allocation and guarding against mid-burst viewport/precision changes).
     */
    public synchronized void recordFrameTail(
            TemporalOscilloscope.FrameMeta meta,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            FrameCaptureCommandSink.CopyRecorder copyRecorder,
            RuntimeResourceStateTracker tracker,
            RenderGraphCommandSink sink) {
        if (activeFuture == null || recordedCount >= activeSpec.frames() || slab == null) {
            return;
        }
        int liveBpp =
                target.colorPrecision() == ComputeOutputTarget.ColorPrecision.HDR_RGBA16F ? 8 : 4;
        if (sizing.width() != width || sizing.height() != height || liveBpp != colorBpp) {
            CompletableFuture<BurstResult> aborted = activeFuture;
            activeFuture = null;
            aborted.completeExceptionally(
                    new IllegalStateException(
                            "Viewport or color precision changed mid-burst ("
                                    + width
                                    + "x"
                                    + height
                                    + " bpp="
                                    + colorBpp
                                    + " -> "
                                    + sizing.width()
                                    + "x"
                                    + sizing.height()
                                    + " bpp="
                                    + liveBpp
                                    + ")"));
            return;
        }
        int slot = recordedCount;
        long baseOff = slot * frameStride;
        copyTailImage(
                slab.bufferHandle(),
                EngineGraphResource.OUT_COLOR,
                0,
                width,
                height,
                baseOff,
                copyRecorder,
                tracker,
                sink);
        copyTailImage(
                slab.bufferHandle(),
                EngineGraphResource.OUT_DEPTH,
                0,
                width,
                height,
                baseOff + colorBytes,
                copyRecorder,
                tracker,
                sink);
        copyTailImage(
                slab.bufferHandle(),
                EngineGraphResource.HIZ_PYRAMID,
                hizMip,
                hizW,
                hizH,
                baseOff + colorBytes + depthBytes,
                copyRecorder,
                tracker,
                sink);
        metas[slot] = meta;
        if (firstFrameIndex < 0L) {
            firstFrameIndex = meta.frameIndex();
        }
        lastFrameIndex = meta.frameIndex();
        recordedCount++;
    }

    /**
     * Shared readback-barrier + single-mip image-to-buffer tail copy helper reused by black-box
     * watch.
     */
    public static void copyTailImage(
            long dstBufferHandle,
            EngineGraphResource res,
            int mip,
            int mw,
            int mh,
            long dstOffset,
            FrameCaptureCommandSink.CopyRecorder copyRecorder,
            RuntimeResourceStateTracker tracker,
            RenderGraphCommandSink sink) {
        var handles = sink.handleTable();
        int ord = res.ordinal();
        long srcHandle = handles.handle(ord);
        if (srcHandle == 0L) {
            return;
        }
        long prevStage = tracker.currentStageMask(res);
        long prevAccess = tracker.currentAccessMask(res);
        boolean prevWrite = tracker.wasWrite(res);
        int prevLayout = tracker.emitImageReadbackPreBarrier(sink, handles, res);
        if (prevLayout == VK10.VK_IMAGE_LAYOUT_UNDEFINED) {
            return;
        }
        copyRecorder.copyImageSingleMipToBuffer(
                srcHandle,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                dstBufferHandle,
                dstOffset,
                mip,
                mw,
                mh,
                handles.aspectMask(ord));
        tracker.restoreImageAfterReadback(
                sink, handles, res, prevLayout, prevStage, prevAccess, prevWrite, true);
    }

    /**
     * Completes the active burst once {@code currentFrameIndex >= lastFrameIndex +
     * completionDelayFrames}.
     */
    public void pollCompleted(long currentFrameIndex) {
        CompletableFuture<BurstResult> futureToComplete;
        BurstResult result = null;
        Throwable failure = null;
        synchronized (this) {
            if (activeFuture == null
                    || recordedCount < activeSpec.frames()
                    || currentFrameIndex < lastFrameIndex + completionDelayFrames) {
                return;
            }
            futureToComplete = activeFuture;
            activeFuture = null;
            try {
                ops.invalidate(slab);
                int totalIntBytes = Math.toIntExact(frameStride * recordedCount);
                ByteBuffer mapped =
                        MemoryUtil.memByteBuffer(slab.mappedPtr(), totalIntBytes)
                                .order(ByteOrder.LITTLE_ENDIAN);
                List<TemporalOscilloscope.FrameSample> samples = new ArrayList<>(recordedCount);
                for (int k = 0; k < recordedCount; k++) {
                    int off = Math.toIntExact(k * frameStride);
                    samples.add(
                            new TemporalOscilloscope.FrameSample(
                                    k,
                                    width,
                                    height,
                                    mapped,
                                    off,
                                    colorBpp,
                                    mapped,
                                    off + (int) colorBytes,
                                    metas[k]));
                }
                TemporalOscilloscope.Report report =
                        TemporalOscilloscope.evaluate(activeSpec, samples, List.of());
                List<Path> pngs =
                        exportAnomalyTriplets(samples, report.flaggedFrames(), artifactDir);
                result =
                        new BurstResult(
                                report, firstFrameIndex, lastFrameIndex, width, height, pngs);
            } catch (Throwable t) {
                failure = t;
            }
        }
        if (failure != null) {
            futureToComplete.completeExceptionally(failure);
        } else {
            futureToComplete.complete(result);
        }
    }

    private static List<Path> exportAnomalyTriplets(
            List<TemporalOscilloscope.FrameSample> samples, List<Integer> flagged, Path outDir)
            throws IOException {
        if (flagged.isEmpty() || outDir == null) {
            return List.of();
        }
        TreeSet<Integer> indices = new TreeSet<>();
        int maxAnomalies = Math.min(3, flagged.size());
        for (int i = 0; i < maxAnomalies; i++) {
            int k = flagged.get(i);
            for (int d = -1; d <= 1; d++) {
                int idx = k + d;
                if (idx >= 0 && idx < samples.size()) {
                    indices.add(idx);
                }
            }
        }
        Files.createDirectories(outDir);
        List<Path> written = new ArrayList<>(indices.size());
        for (int idx : indices) {
            TemporalOscilloscope.FrameSample s = samples.get(idx);
            int w = s.width();
            int h = s.height();
            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            int[] dst = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
            for (int gpuY = 0; gpuY < h; gpuY++) {
                int dstRow = (s.bottomUp() ? (h - 1 - gpuY) : gpuY) * w;
                int srcRow = gpuY * w;
                for (int x = 0; x < w; x++) {
                    dst[dstRow + x] = TemporalOscilloscope.rgb8At(s, srcRow + x);
                }
            }
            Path p = outDir.resolve(String.format(Locale.ROOT, "anomaly_frame_%03d.png", idx));
            ImageIO.write(img, "png", p.toFile());
            written.add(p);
        }
        return List.copyOf(written);
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (activeFuture != null) {
            activeFuture.completeExceptionally(
                    new IllegalStateException("TemporalBurstRecorder closed"));
            activeFuture = null;
        }
        if (slab != null) {
            ops.destroy(slab);
            slab = null;
        }
    }
}
