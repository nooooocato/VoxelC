package dev.voxelc.debug.core.watch;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.PassBoundaryCaptureHook;
import dev.voxelc.core.rendergraph.RenderGraphCommandSink;
import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
import dev.voxelc.debug.core.capture.CaptureStagingPool;
import dev.voxelc.debug.core.capture.FrameCaptureCommandSink;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.capture.TemporalBurstRecorder;
import dev.voxelc.debug.core.probe.TemporalOscilloscope;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.lwjgl.system.MemoryUtil;

/**
 * Always-on-when-armed black-box flight recorder and oscilloscope edge-trigger engine.
 *
 * <p>Reuses a single pinned {@code HOST_CACHED | MAPPED} circular VMA slab ({@code <= 220 MiB})
 * copying {@code OUT_COLOR} (mip 0) + {@code HIZ_PYRAMID} (mip 3) at {@code present_transition}
 * with zero CPU stalls. Supports 0-frame synchronous event triggers ({@code world_join}, {@code
 * disk_flush}, {@code view_center_jump}, {@code retire_spike}, {@code capacity_rollback}) and
 * {@code N+3} completed visual edge triggers ({@code dark_spike}, {@code sky_spike}, {@code
 * luma_flash}), exporting {@code filmstrip.png} + {@code trigger_frame.png} + {@code timeline.json}
 * asynchronously on an I/O executor.
 */
public final class BlackBoxFlightRecorder implements FrameCaptureCoordinator.BackgroundRecorder {

    public static final long MAX_RING_SLAB_BYTES = 220L * 1024L * 1024L;

    /** Per-frame metadata callback invoked on Render Thread only when armed. */
    @FunctionalInterface
    public interface MetaSupplier {
        BlackBoxFrameMeta capture(long frameIndex);
    }

    /** Immutable status snapshot for CLI / HTTP inspection. */
    public record WatchStatus(
            boolean armed,
            String state,
            String label,
            int ringCapacity,
            int ringFilled,
            int dumpsCompleted,
            String lastTriggerReason,
            String lastDumpDir,
            String lastFilmstripPng,
            String lastTimelineJson,
            String lastError) {}

    private enum State {
        IDLE,
        WATCHING,
        POST_CAPTURE,
        DRAINING_N3
    }

    private final CaptureStagingPool.StagingOps ops;
    private final int completionDelayFrames;
    private CaptureStagingPool.StagingBuffer slab;
    private boolean closed;

    private volatile boolean armed;
    private State state = State.IDLE;
    private BlackBoxWatchSpec spec;
    private CaptureDirectoryManager dirManager;
    private Executor ioExecutor;
    private Runnable onAutoFreeze;

    // Ring slab geometry
    private int width;
    private int height;
    private int colorBpp;
    private int hizMip;
    private int hizW;
    private int hizH;
    private long colorBytes;
    private long frameStride;
    private int ringCapacity;

    // Circular ring bookkeeping
    private BlackBoxFrameMeta[] ringMeta;
    private BlackBoxTriggerEvaluator.VisualStats[] ringVisual;
    private long[] ringSeq;
    private long writeSeq;
    private long strideCounter;
    private boolean worldJoinPending;
    private BlackBoxFrameMeta lastEventMeta;
    private BlackBoxTriggerEvaluator.VisualStats lastVisualStats;
    private long lastInspectedSeq = -1L;

    // Triggered window bookkeeping
    private long triggerSeq = -1L;
    private long stopCaptureSeq = -1L;
    private long lastCapturedFrameIndex = -1L;
    private String activeTriggerReason = "";
    private int dumpsCompleted;
    private String lastTriggerReason = "";
    private String lastDumpDir = "";
    private String lastFilmstripPng = "";
    private String lastTimelineJson = "";
    private String lastError = "";
    private CompletableFuture<BlackBoxFilmstripRenderer.ExportArtifacts> pendingDumpFuture;

    // Per-frame transient bindings
    private volatile MetaSupplier defaultMetaSupplier;
    private long liveFrameIndex;
    private ViewportSizing liveSizing;
    private ComputeOutputTarget liveTarget;
    private FrameCaptureCommandSink.CopyRecorder liveCopyRecorder;
    private MetaSupplier liveMetaSupplier;
    private boolean bottomUp = true;

    private final PassBoundaryCaptureHook hook =
            (passId, begin, isHand, tracker, sink) -> {
                if (begin && !isHand && "present_transition".equals(passId) && armed) {
                    onPresentTransition(tracker, sink);
                }
            };

    public BlackBoxFlightRecorder(CaptureStagingPool.StagingOps ops, int completionDelayFrames) {
        this.ops = Objects.requireNonNull(ops, "ops");
        this.completionDelayFrames = Math.max(1, completionDelayFrames);
    }

    /** Test seam controlling top-down vs GPU bottom-up image orientation. */
    public void setBottomUp(boolean bottomUp) {
        this.bottomUp = bottomUp;
    }

    /** Configures the default per-frame metadata supplier used by {@link #bindFrame}. */
    public void setMetaSupplier(MetaSupplier metaSupplier) {
        this.defaultMetaSupplier = metaSupplier;
    }

    /** Fast volatile gate checked once per frame by {@link FrameCaptureCoordinator}. */
    @Override
    public boolean isArmed() {
        return armed;
    }

    /** Returns the zero-alloc {@link PassBoundaryCaptureHook} attached while armed. */
    public PassBoundaryCaptureHook captureHook() {
        return hook;
    }

    @Override
    public PassBoundaryCaptureHook bindFrame(
            long frameIndex,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            FrameCaptureCommandSink.CopyRecorder copyRecorder) {
        bindLiveFrame(frameIndex, sizing, target, copyRecorder, defaultMetaSupplier);
        return hook;
    }

    /** Binds live Vulkan handles and metadata supplier for the active frame. */
    public void bindLiveFrame(
            long frameIndex,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            FrameCaptureCommandSink.CopyRecorder copyRecorder,
            MetaSupplier metaSupplier) {
        this.liveFrameIndex = frameIndex;
        this.liveSizing = sizing;
        this.liveTarget = target;
        this.liveCopyRecorder = copyRecorder;
        this.liveMetaSupplier = metaSupplier;
    }

    /** Arms the black-box flight recorder with {@code watchSpec}. */
    public synchronized WatchStatus arm(
            BlackBoxWatchSpec watchSpec,
            CaptureDirectoryManager directoryManager,
            Executor exportExecutor,
            Runnable autoFreezeCallback) {
        Objects.requireNonNull(watchSpec, "watchSpec");
        Objects.requireNonNull(directoryManager, "directoryManager");
        if (closed) {
            throw new IllegalStateException("BlackBoxFlightRecorder is closed");
        }
        this.spec = watchSpec;
        this.dirManager = directoryManager;
        this.ioExecutor = exportExecutor != null ? exportExecutor : Runnable::run;
        this.onAutoFreeze = autoFreezeCallback;
        this.state = State.WATCHING;
        this.armed = true;
        this.dumpsCompleted = 0;
        this.lastError = "";
        resetRingState(true);
        return statusSnapshot();
    }

    /**
     * Notifies recorder of a world/dimension reset so {@code world_join} fires cleanly on the next
     * join.
     */
    public synchronized void onWorldReset() {
        if (!armed) {
            return;
        }
        resetRingState(true);
        if (state != State.DRAINING_N3) {
            state = State.WATCHING;
        }
    }

    /** Triggers an immediate manual dump of the rolling ring window and returns its future. */
    public synchronized CompletableFuture<BlackBoxFilmstripRenderer.ExportArtifacts>
            triggerManualDump(String reason) {
        if (!armed || state == State.IDLE) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("BlackBoxFlightRecorder is not armed"));
        }
        if (writeSeq <= 0L) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("No frames recorded yet"));
        }
        if (state == State.WATCHING) {
            fireTriggerLocked(
                    writeSeq - 1L, reason == null || reason.isBlank() ? "manual" : reason, 0);
        }
        if (pendingDumpFuture == null) {
            pendingDumpFuture = new CompletableFuture<>();
        }
        return pendingDumpFuture;
    }

    /**
     * Returns a future that completes on the next completed dump (or immediately if already
     * completed).
     */
    public synchronized CompletableFuture<BlackBoxFilmstripRenderer.ExportArtifacts>
            awaitNextDump() {
        if (pendingDumpFuture == null) {
            pendingDumpFuture = new CompletableFuture<>();
        }
        return pendingDumpFuture;
    }

    /** Disarms recording (preserving slab allocation for instant reuse until {@link #close()}). */
    public synchronized WatchStatus disarm() {
        this.armed = false;
        this.state = State.IDLE;
        this.spec = null;
        return statusSnapshot();
    }

    /** Returns an immutable watch status snapshot. */
    public synchronized WatchStatus statusSnapshot() {
        int filled = (int) Math.min(writeSeq, ringCapacity);
        return new WatchStatus(
                armed,
                state.name(),
                spec != null ? spec.label() : "",
                ringCapacity,
                filled,
                dumpsCompleted,
                lastTriggerReason,
                lastDumpDir,
                lastFilmstripPng,
                lastTimelineJson,
                lastError);
    }

    /**
     * Polls {@code N+3} completed ring slots for visual edge triggers and finalizes any {@code
     * DRAINING_N3} triggered dump once {@code currentFrameIndex >= lastCapturedFrameIndex + delay}.
     */
    @Override
    public void pollCompleted(long currentFrameIndex) {
        if (!armed) {
            return;
        }
        Runnable exportTask = null;
        synchronized (this) {
            if (!armed || slab == null || ringCapacity <= 0) {
                return;
            }
            if (state == State.DRAINING_N3
                    && currentFrameIndex >= lastCapturedFrameIndex + completionDelayFrames) {
                exportTask = prepareDumpExportLocked();
            } else if (state == State.WATCHING
                    && spec != null
                    && spec.hasVisualTrigger()
                    && writeSeq > 0L) {
                inspectCompletedVisualSlotsLocked(currentFrameIndex);
            }
        }
        if (exportTask != null) {
            ioExecutor.execute(exportTask);
        }
    }

    private synchronized void onPresentTransition(
            RuntimeResourceStateTracker tracker, RenderGraphCommandSink sink) {
        if (!armed || spec == null || state == State.IDLE || state == State.DRAINING_N3) {
            return;
        }
        ViewportSizing sizing = liveSizing;
        ComputeOutputTarget target = liveTarget;
        if (sizing == null || target == null) {
            return;
        }
        ensureSlabAllocatedLocked(sizing, target);
        if (slab == null || ringCapacity <= 0) {
            return;
        }
        BlackBoxFrameMeta meta =
                liveMetaSupplier != null
                        ? liveMetaSupplier.capture(liveFrameIndex)
                        : new BlackBoxFrameMeta(
                                liveFrameIndex,
                                0L,
                                0L,
                                0,
                                0,
                                0,
                                0f,
                                0f,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0L,
                                0,
                                false,
                                0L,
                                0,
                                0,
                                false);

        if (lastEventMeta != null && meta.worldEpoch() != lastEventMeta.worldEpoch()) {
            resetRingState(true);
            state = State.WATCHING;
        }

        Optional<String> eventTrig = Optional.empty();
        if (state == State.WATCHING) {
            eventTrig =
                    BlackBoxTriggerEvaluator.evaluateEventTrigger(
                            spec, lastEventMeta, meta, worldJoinPending);
            lastEventMeta = meta;
            if (worldJoinPending && spec.hasTrigger(BlackBoxWatchSpec.TRIGGER_WORLD_JOIN)) {
                worldJoinPending = false;
            }
        }

        boolean mustRecordThisFrame =
                eventTrig.isPresent() || (strideCounter % spec.sampleStride()) == 0L;
        strideCounter++;
        if (!mustRecordThisFrame) {
            return;
        }

        long seq = writeSeq++;
        int slot = (int) (seq % ringCapacity);
        long baseOff = slot * frameStride;
        TemporalBurstRecorder.copyTailImage(
                slab.bufferHandle(),
                EngineGraphResource.OUT_COLOR,
                0,
                width,
                height,
                baseOff,
                liveCopyRecorder,
                tracker,
                sink);
        TemporalBurstRecorder.copyTailImage(
                slab.bufferHandle(),
                EngineGraphResource.HIZ_PYRAMID,
                hizMip,
                hizW,
                hizH,
                baseOff + colorBytes,
                liveCopyRecorder,
                tracker,
                sink);
        ringMeta[slot] = meta;
        ringVisual[slot] = BlackBoxTriggerEvaluator.VisualStats.INVALID;
        ringSeq[slot] = seq;
        lastCapturedFrameIndex = meta.frameIndex();

        if (eventTrig.isPresent() && state == State.WATCHING) {
            fireTriggerLocked(seq, eventTrig.get(), spec.postFrames());
        } else if (state == State.POST_CAPTURE && seq >= stopCaptureSeq) {
            state = State.DRAINING_N3;
        }
    }

    private void fireTriggerLocked(long trigSeq, String reason, int postFrames) {
        this.triggerSeq = trigSeq;
        this.activeTriggerReason = reason;
        this.lastTriggerReason = reason;
        int clampedPost = Math.min(postFrames, Math.max(0, ringCapacity - 1 - spec.preFrames()));
        this.stopCaptureSeq = trigSeq + clampedPost;
        this.state =
                (writeSeq - 1L) >= this.stopCaptureSeq ? State.DRAINING_N3 : State.POST_CAPTURE;
        if (spec.autoFreeze() && onAutoFreeze != null) {
            onAutoFreeze.run();
        }
    }

    private void inspectCompletedVisualSlotsLocked(long currentFrameIndex) {
        long minValidSeq = Math.max(0L, writeSeq - ringCapacity);
        long startSeq = Math.max(minValidSeq, lastInspectedSeq + 1L);
        ByteBuffer mapped = null;
        for (long seq = startSeq; seq < writeSeq; seq++) {
            int slot = (int) (seq % ringCapacity);
            BlackBoxFrameMeta meta = ringMeta[slot];
            if (meta == null || ringSeq[slot] != seq) {
                continue;
            }
            if (currentFrameIndex < meta.frameIndex() + completionDelayFrames) {
                break;
            }
            if (mapped == null) {
                ops.invalidate(slab);
                mapped =
                        MemoryUtil.memByteBuffer(
                                        slab.mappedPtr(),
                                        Math.toIntExact(frameStride * ringCapacity))
                                .order(ByteOrder.LITTLE_ENDIAN);
            }
            int baseOff = Math.toIntExact(slot * frameStride);
            BlackBoxTriggerEvaluator.VisualStats stats =
                    BlackBoxTriggerEvaluator.computeVisualStats(
                            mapped,
                            baseOff,
                            colorBpp,
                            width,
                            height,
                            baseOff + (int) colorBytes,
                            hizW,
                            hizH,
                            bottomUp);
            ringVisual[slot] = stats;
            lastInspectedSeq = seq;
            Optional<String> visTrig =
                    BlackBoxTriggerEvaluator.evaluateVisualTrigger(spec, lastVisualStats, stats);
            lastVisualStats = stats;
            if (visTrig.isPresent()) {
                // Visual trigger fires N+3 frames after the anomalous slot; keep preFrames before
                // seq
                // and preserve already-captured post frames up to spec.postFrames() after seq.
                fireTriggerLocked(seq, visTrig.get(), spec.postFrames());
                break;
            }
        }
    }

    private Runnable prepareDumpExportLocked() {
        ops.invalidate(slab);
        int totalBytes = Math.toIntExact(frameStride * ringCapacity);
        ByteBuffer mapped =
                MemoryUtil.memByteBuffer(slab.mappedPtr(), totalBytes)
                        .order(ByteOrder.LITTLE_ENDIAN);

        long earliestInRing = Math.max(0L, writeSeq - ringCapacity);
        long firstSeq = Math.max(earliestInRing, triggerSeq - spec.preFrames());
        long lastSeq = Math.min(writeSeq - 1L, stopCaptureSeq);
        List<BlackBoxFilmstripRenderer.ExportFrame> frames = new ArrayList<>();
        int pxCount = width * height;
        for (long seq = firstSeq; seq <= lastSeq; seq++) {
            int slot = (int) (seq % ringCapacity);
            if (ringSeq[slot] != seq || ringMeta[slot] == null) {
                continue;
            }
            int baseOff = Math.toIntExact(slot * frameStride);
            BlackBoxTriggerEvaluator.VisualStats vis = ringVisual[slot];
            if (vis == null || !vis.valid()) {
                vis =
                        BlackBoxTriggerEvaluator.computeVisualStats(
                                mapped,
                                baseOff,
                                colorBpp,
                                width,
                                height,
                                baseOff + (int) colorBytes,
                                hizW,
                                hizH,
                                bottomUp);
            }
            int[] argb = decodeArgb(mapped, baseOff, colorBpp, width, height, pxCount, bottomUp);
            frames.add(
                    new BlackBoxFilmstripRenderer.ExportFrame(
                            frames.size(),
                            seq == triggerSeq,
                            width,
                            height,
                            argb,
                            ringMeta[slot],
                            vis));
        }

        String dumpLabel = spec.label();
        String reason = activeTriggerReason;
        CaptureDirectoryManager dm = dirManager;
        CompletableFuture<BlackBoxFilmstripRenderer.ExportArtifacts> future = pendingDumpFuture;
        pendingDumpFuture = null;

        dumpsCompleted++;
        if (spec.rearm() && dumpsCompleted < spec.maxDumps()) {
            state = State.WATCHING;
            triggerSeq = -1L;
            stopCaptureSeq = -1L;
            activeTriggerReason = "";
        } else {
            armed = false;
            state = State.IDLE;
        }

        return () -> {
            try {
                Path outDir = dm.allocateCaptureDirectory("watch_" + dumpLabel);
                BlackBoxFilmstripRenderer.ExportArtifacts art =
                        BlackBoxFilmstripRenderer.writeDump(outDir, dumpLabel, reason, frames);
                synchronized (BlackBoxFlightRecorder.this) {
                    lastDumpDir = art.outputDir().toString();
                    lastFilmstripPng = art.filmstripPng().toString();
                    lastTimelineJson = art.timelineJson().toString();
                    lastError = "";
                }
                if (future != null) {
                    future.complete(art);
                }
            } catch (IOException | RuntimeException ex) {
                synchronized (BlackBoxFlightRecorder.this) {
                    lastError =
                            ex.getMessage() != null
                                    ? ex.getMessage()
                                    : ex.getClass().getSimpleName();
                }
                if (future != null) {
                    future.completeExceptionally(ex);
                }
            }
        };
    }

    private static int[] decodeArgb(
            ByteBuffer mapped,
            int colorOff,
            int colorBpp,
            int w,
            int h,
            int pxCount,
            boolean bottomUp) {
        TemporalOscilloscope.FrameSample sample =
                new TemporalOscilloscope.FrameSample(
                        0, w, h, mapped, colorOff, colorBpp, mapped, colorOff, bottomUp, null);
        int[] out = new int[pxCount];
        for (int gpuY = 0; gpuY < h; gpuY++) {
            int dstRow = (bottomUp ? (h - 1 - gpuY) : gpuY) * w;
            int srcRow = gpuY * w;
            for (int x = 0; x < w; x++) {
                out[dstRow + x] = TemporalOscilloscope.rgb8At(sample, srcRow + x);
            }
        }
        return out;
    }

    private void ensureSlabAllocatedLocked(ViewportSizing sizing, ComputeOutputTarget target) {
        int w = sizing.width();
        int h = sizing.height();
        int bpp = target.colorPrecision() == ComputeOutputTarget.ColorPrecision.HDR_RGBA16F ? 8 : 4;
        int mip = Math.min(3, Math.max(0, sizing.hiZMipCount() - 1));
        int hw = ViewportSizing.mipDim(w, mip);
        int hh = ViewportSizing.mipDim(h, mip);
        long cBytes = (long) w * h * bpp;
        long hBytes = (long) hw * hh * Float.BYTES;
        long stride = (cBytes + hBytes + 255L) & ~255L;
        int maxSlotsByBudget =
                (int)
                        Math.max(
                                4L,
                                Math.min(
                                        spec.ringSlots(),
                                        MAX_RING_SLAB_BYTES / Math.max(256L, stride)));
        long totalBytes = stride * maxSlotsByBudget;

        boolean geomChanged =
                (w != width || h != height || bpp != colorBpp || maxSlotsByBudget != ringCapacity);
        if (slab == null || slab.byteSize() < totalBytes || geomChanged) {
            if (slab == null || slab.byteSize() < totalBytes) {
                if (slab != null) {
                    ops.destroy(slab);
                    slab = null;
                }
                slab = ops.allocate(totalBytes);
            }
            this.width = w;
            this.height = h;
            this.colorBpp = bpp;
            this.hizMip = mip;
            this.hizW = hw;
            this.hizH = hh;
            this.colorBytes = cBytes;
            this.frameStride = stride;
            this.ringCapacity = maxSlotsByBudget;
            this.ringMeta = new BlackBoxFrameMeta[ringCapacity];
            this.ringVisual = new BlackBoxTriggerEvaluator.VisualStats[ringCapacity];
            this.ringSeq = new long[ringCapacity];
            resetRingState(worldJoinPending);
        }
    }

    private void resetRingState(boolean markWorldJoin) {
        this.writeSeq = 0L;
        this.strideCounter = 0L;
        this.worldJoinPending = markWorldJoin;
        this.lastEventMeta = null;
        this.lastVisualStats = null;
        this.lastInspectedSeq = -1L;
        this.triggerSeq = -1L;
        this.stopCaptureSeq = -1L;
        this.lastCapturedFrameIndex = -1L;
        this.activeTriggerReason = "";
        if (ringSeq != null) {
            for (int i = 0; i < ringSeq.length; i++) {
                ringSeq[i] = -1L;
                ringMeta[i] = null;
                ringVisual[i] = null;
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        armed = false;
        state = State.IDLE;
        if (pendingDumpFuture != null) {
            pendingDumpFuture.completeExceptionally(
                    new IllegalStateException("BlackBoxFlightRecorder closed"));
            pendingDumpFuture = null;
        }
        if (slab != null) {
            ops.destroy(slab);
            slab = null;
        }
    }
}
