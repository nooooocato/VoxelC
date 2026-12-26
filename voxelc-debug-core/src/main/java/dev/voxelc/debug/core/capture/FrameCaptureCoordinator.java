package dev.voxelc.debug.core.capture;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.PassBoundaryCaptureHook;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Coordinates cold-path GPU frame capture sessions across World + Hand sub-frames and completes
 * async staging readbacks at {@code currentFrameIndex >= captureFrameIndex + completionDelayFrames}
 * (default {@code 3}, matching the triple-buffered frames-in-flight contract).
 *
 * <p>When no capture is armed or in flight, every per-frame hook returns immediately via a single
 * field/empty check with strict {@code 0 B} heap allocation.
 */
public final class FrameCaptureCoordinator implements AutoCloseable {

    public static final int DEFAULT_COMPLETION_DELAY_FRAMES = 3;

    /**
     * Passive background frame recorder (e.g. rolling black-box watch) attached only when neither a
     * temporal burst nor a cold-path capture session is active on the current frame.
     */
    public interface BackgroundRecorder extends AutoCloseable {
        boolean isArmed();

        void pollCompleted(long currentFrameIndex);

        PassBoundaryCaptureHook bindFrame(
                long frameIndex,
                ViewportSizing sizing,
                ComputeOutputTarget target,
                FrameCaptureCommandSink.CopyRecorder copyRecorder);

        @Override
        void close();
    }

    private final CaptureStagingPool.StagingOps stagingOps;
    private final CaptureStagingPool stagingPool;
    private final TemporalBurstRecorder temporalBurstRecorder;
    private volatile BackgroundRecorder backgroundRecorder;
    private final FrameCaptureCommandSink captureSink;
    private final FrameCaptureCommandSink.VulkanCopyRecorder vulkanCopyRecorder =
            new FrameCaptureCommandSink.VulkanCopyRecorder();
    private final CapturePassTimestampRecorder passTimestampRecorder =
            new CapturePassTimestampRecorder();
    private final int completionDelayFrames;
    private final ArrayDeque<CaptureSession> armedQueue = new ArrayDeque<>();
    private final List<CaptureSession> inFlightSessions = new ArrayList<>();

    private CaptureSession activeFrameSession;
    private boolean attachedNonSessionHook;
    private volatile boolean hasArmed;
    private volatile boolean hasInFlight;
    private volatile boolean hasRetiredStaging;
    private boolean closed;

    private record CompletedOutcome(
            CaptureSession session, CaptureSnapshot snapshot, Throwable failure) {}

    /** Creates a coordinator backed by a real VMA allocator. */
    public static FrameCaptureCoordinator forVmaAllocator(long allocator) {
        return new FrameCaptureCoordinator(
                new CaptureStagingPool.VmaStagingOps(allocator), DEFAULT_COMPLETION_DELAY_FRAMES);
    }

    /**
     * Creates a coordinator backed by custom {@link CaptureStagingPool.StagingOps} (for tests or
     * VMA).
     */
    public FrameCaptureCoordinator(
            CaptureStagingPool.StagingOps stagingOps, int completionDelayFrames) {
        if (completionDelayFrames < 0) {
            throw new IllegalArgumentException(
                    "completionDelayFrames must be >= 0: " + completionDelayFrames);
        }
        this.stagingOps = Objects.requireNonNull(stagingOps, "stagingOps");
        this.stagingPool = new CaptureStagingPool(stagingOps, Math.max(1, completionDelayFrames));
        this.temporalBurstRecorder =
                new TemporalBurstRecorder(stagingOps, Math.max(1, completionDelayFrames));
        this.captureSink = new FrameCaptureCommandSink(stagingPool);
        this.completionDelayFrames = completionDelayFrames;
    }

    /**
     * Arms a new cold-path capture session to execute on the next rendered World (+ optional Hand)
     * frame.
     */
    public synchronized CompletableFuture<CaptureSnapshot> armCapture(CaptureRequest request) {
        return armCapture(request, null);
    }

    /**
     * Arms a new cold-path capture session with an optional Render-Thread callback invoked at the
     * exact moment the capture binds to its World frame (strictly after Stage 1 residency updates
     * and before GPU buffer/image copies, guaranteeing 0-frame CPU/GPU audit skew).
     */
    public synchronized CompletableFuture<CaptureSnapshot> armCapture(
            CaptureRequest request, Runnable onFrameBound) {
        Objects.requireNonNull(request, "request");
        if (closed) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("FrameCaptureCoordinator is closed"));
        }
        CaptureSession session = new CaptureSession(request, onFrameBound);
        armedQueue.addLast(session);
        hasArmed = true;
        return session.future();
    }

    /**
     * @return {@code true} if at least one capture request is queued to record on the next frame.
     */
    public boolean hasArmedCapture() {
        return hasArmed;
    }

    /**
     * @return shared single-slab {@link TemporalBurstRecorder} reusing the same VMA allocator.
     */
    public TemporalBurstRecorder temporalBurstRecorder() {
        return temporalBurstRecorder;
    }

    /**
     * @return underlying staging buffer allocator ops shared with companion background recorders.
     */
    public CaptureStagingPool.StagingOps stagingOps() {
        return stagingOps;
    }

    /**
     * @return configured N+k async readback completion delay in frames.
     */
    public int completionDelayFrames() {
        return completionDelayFrames;
    }

    /**
     * Registers or clears an optional passive {@link BackgroundRecorder} (closed with this
     * coordinator).
     */
    public void setBackgroundRecorder(BackgroundRecorder recorder) {
        this.backgroundRecorder = recorder;
    }

    /**
     * @return {@code true} if any capture session is awaiting N+3 GPU completion.
     */
    public boolean hasInFlightCapture() {
        return hasInFlight;
    }

    /**
     * Polls any in-flight capture sessions whose {@code captureFrameIndex + completionDelayFrames
     * <= currentFrameIndex} and drains expired staging buffers from {@link CaptureStagingPool}.
     * Zero allocations when idle.
     */
    public void pollCompleted(long currentFrameIndex) {
        temporalBurstRecorder.pollCompleted(currentFrameIndex);
        BackgroundRecorder bg = backgroundRecorder;
        if (bg != null) {
            bg.pollCompleted(currentFrameIndex);
        }
        if (!hasInFlight && !hasRetiredStaging) {
            return;
        }
        List<CompletedOutcome> outcomes = null;
        synchronized (this) {
            if (stagingPool.pendingRetiredCount() > 0) {
                stagingPool.drainExpired(currentFrameIndex);
            }
            if (!inFlightSessions.isEmpty()) {
                int i = 0;
                while (i < inFlightSessions.size()) {
                    CaptureSession session = inFlightSessions.get(i);
                    if (currentFrameIndex >= session.captureFrameIndex() + completionDelayFrames) {
                        inFlightSessions.remove(i);
                        if (activeFrameSession == session) {
                            activeFrameSession = null;
                        }
                        if (outcomes == null) {
                            outcomes = new ArrayList<>(2);
                        }
                        CapturePassTimestampRecorder.TimestampSlot tsSlot =
                                session.takeTimestampSlot();
                        try {
                            CapturePassTimestampRecorder.PassTimings timings =
                                    passTimestampRecorder.readAndRelease(
                                            tsSlot, stagingPool, currentFrameIndex);
                            CaptureSnapshot snap =
                                    session.extractAndRetire(
                                            stagingPool,
                                            currentFrameIndex,
                                            timings.worldMs(),
                                            timings.handMs());
                            outcomes.add(new CompletedOutcome(session, snap, null));
                        } catch (RuntimeException ex) {
                            outcomes.add(new CompletedOutcome(session, null, ex));
                        }
                    } else {
                        i++;
                    }
                }
            }
            hasInFlight = !inFlightSessions.isEmpty();
            hasRetiredStaging = stagingPool.pendingRetiredCount() > 0;
        }
        if (outcomes != null) {
            for (CompletedOutcome outcome : outcomes) {
                if (outcome.failure() != null) {
                    outcome.session().failFuture(outcome.failure());
                } else if (outcome.snapshot() != null) {
                    outcome.session().completeFuture(outcome.snapshot());
                }
            }
        }
    }

    /**
     * Production World-frame entry point wiring {@link VmaVulkanRuntime}'s capture hook when armed.
     */
    public void beginWorldFrame(
            long frameIndex,
            VkCommandBuffer cmd,
            VmaVulkanRuntime runtime,
            ViewportSizing sizing,
            ComputeOutputTarget target) {
        beginWorldFrame(frameIndex, cmd, runtime, sizing, target, null);
    }

    /**
     * Production World-frame entry point supporting cold-path captures, temporal bursts, and
     * background watch.
     */
    public void beginWorldFrame(
            long frameIndex,
            VkCommandBuffer cmd,
            VmaVulkanRuntime runtime,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            TemporalBurstRecorder.FrameTelemetrySupplier burstTelemetry) {
        attachedNonSessionHook = false;
        if (temporalBurstRecorder.isRecording()) {
            vulkanCopyRecorder.bind(cmd, null);
            temporalBurstRecorder.bindLiveFrame(
                    frameIndex, sizing, target, vulkanCopyRecorder, burstTelemetry);
            runtime.setPassBoundaryCaptureHook(temporalBurstRecorder.captureHook());
            attachedNonSessionHook = true;
            return;
        }
        if (hasArmed) {
            CaptureSession session = dequeueArmed();
            if (session != null) {
                session.bindFrame(
                        frameIndex,
                        sizing.width(),
                        sizing.height(),
                        target.colorPrecision(),
                        sizing.hiZMipCount());
                session.runOnFrameBound();
                CapturePassTimestampRecorder.TimestampSlot tsSlot =
                        passTimestampRecorder.beginWorldFrame(cmd, stagingPool, frameIndex);
                session.setTimestampSlot(tsSlot);
                vulkanCopyRecorder.bind(cmd, passTimestampRecorder);
                captureSink.bind(session, sizing, target, vulkanCopyRecorder);
                activeFrameSession = session;
                runtime.setPassBoundaryCaptureHook(captureSink);
                return;
            }
        }
        BackgroundRecorder bg = backgroundRecorder;
        if (bg != null && bg.isArmed()) {
            vulkanCopyRecorder.bind(cmd, null);
            PassBoundaryCaptureHook bgHook =
                    bg.bindFrame(frameIndex, sizing, target, vulkanCopyRecorder);
            if (bgHook != null) {
                runtime.setPassBoundaryCaptureHook(bgHook);
                attachedNonSessionHook = true;
            } else {
                vulkanCopyRecorder.unbind();
            }
        }
    }

    /**
     * Production World-frame completion point detaching the capture hook and moving the session
     * in-flight.
     */
    public void endWorldFrame(long frameIndex, VmaVulkanRuntime runtime) {
        if (activeFrameSession == null || !activeFrameSession.isBoundToFrame(frameIndex)) {
            if (attachedNonSessionHook || temporalBurstRecorder.isBusy()) {
                runtime.setPassBoundaryCaptureHook(null);
                vulkanCopyRecorder.unbind();
                attachedNonSessionHook = false;
            }
            return;
        }
        runtime.setPassBoundaryCaptureHook(null);
        captureSink.unbind();
        vulkanCopyRecorder.unbind();
        passTimestampRecorder.unbindRecordingSlot();
        enqueueInFlight(activeFrameSession);
    }

    /** Production Hand sub-frame entry point sharing the same frame's {@link CaptureSession}. */
    public void beginHandSubFrame(
            long frameIndex,
            VkCommandBuffer cmd,
            VmaVulkanRuntime runtime,
            ViewportSizing sizing,
            ComputeOutputTarget target) {
        CaptureSession session = activeFrameSession;
        if (session == null
                || !session.isBoundToFrame(frameIndex)
                || !session.request().includeHand()) {
            return;
        }
        passTimestampRecorder.bindHandSubFrameSlot(session.timestampSlot());
        vulkanCopyRecorder.bind(cmd, passTimestampRecorder);
        captureSink.bind(session, sizing, target, vulkanCopyRecorder);
        runtime.setPassBoundaryCaptureHook(captureSink);
    }

    /** Production Hand sub-frame completion point detaching the capture hook. */
    public void endHandSubFrame(long frameIndex, VmaVulkanRuntime runtime) {
        CaptureSession session = activeFrameSession;
        if (session == null || !session.isBoundToFrame(frameIndex)) {
            return;
        }
        runtime.setPassBoundaryCaptureHook(null);
        captureSink.unbind();
        vulkanCopyRecorder.unbind();
        passTimestampRecorder.unbindRecordingSlot();
        activeFrameSession = null;
    }

    /**
     * Headless/unit-test World-frame entry point binding a custom {@link
     * FrameCaptureCommandSink.CopyRecorder}.
     */
    public void beginWorldFrame(
            long frameIndex,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            FrameCaptureCommandSink.CopyRecorder copyRecorder,
            RenderGraphExecutor executor) {
        if (!hasArmed) {
            return;
        }
        CaptureSession session = dequeueArmed();
        if (session == null) {
            return;
        }
        session.bindFrame(
                frameIndex,
                sizing.width(),
                sizing.height(),
                target.colorPrecision(),
                sizing.hiZMipCount());
        session.runOnFrameBound();
        captureSink.bind(session, sizing, target, copyRecorder);
        activeFrameSession = session;
        executor.setCaptureHook(captureSink);
    }

    /** Headless/unit-test World-frame completion point. */
    public void endWorldFrame(long frameIndex, RenderGraphExecutor executor) {
        if (activeFrameSession == null || !activeFrameSession.isBoundToFrame(frameIndex)) {
            return;
        }
        executor.setCaptureHook(null);
        captureSink.unbind();
        enqueueInFlight(activeFrameSession);
    }

    /**
     * Headless/unit-test Hand sub-frame entry point sharing the World frame's {@link
     * CaptureSession}.
     */
    public void beginHandSubFrame(
            long frameIndex,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            FrameCaptureCommandSink.CopyRecorder copyRecorder,
            RenderGraphExecutor executor) {
        CaptureSession session = activeFrameSession;
        if (session == null
                || !session.isBoundToFrame(frameIndex)
                || !session.request().includeHand()) {
            return;
        }
        captureSink.bind(session, sizing, target, copyRecorder);
        executor.setCaptureHook(captureSink);
    }

    /** Headless/unit-test Hand sub-frame completion point. */
    public void endHandSubFrame(long frameIndex, RenderGraphExecutor executor) {
        CaptureSession session = activeFrameSession;
        if (session == null || !session.isBoundToFrame(frameIndex)) {
            return;
        }
        executor.setCaptureHook(null);
        captureSink.unbind();
        activeFrameSession = null;
    }

    private synchronized CaptureSession dequeueArmed() {
        CaptureSession session = armedQueue.pollFirst();
        hasArmed = !armedQueue.isEmpty();
        return session;
    }

    private synchronized void enqueueInFlight(CaptureSession session) {
        if (!inFlightSessions.contains(session)) {
            inFlightSessions.add(session);
            hasInFlight = true;
        }
    }

    /**
     * Allocates a bounded scratch directory under {@code directoryManager} and decodes {@code
     * snapshot} into it.
     */
    public static PassArtifactDecoder.ArtifactManifest writeArtifactsToDirectory(
            CaptureSnapshot snapshot, CaptureDirectoryManager directoryManager) throws IOException {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(directoryManager, "directoryManager");
        Path dir = directoryManager.allocateCaptureDirectory(snapshot.label());
        return PassArtifactDecoder.writeArtifacts(snapshot, dir);
    }

    @Override
    public void close() {
        List<CaptureSession> cancelledSessions = new ArrayList<>();
        IllegalStateException cancelled =
                new IllegalStateException("FrameCaptureCoordinator closed before completion");
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            while (!armedQueue.isEmpty()) {
                CaptureSession s = armedQueue.pollFirst();
                passTimestampRecorder.releaseWithoutRead(
                        s.takeTimestampSlot(), stagingPool, Long.MAX_VALUE);
                if (s.retireForCancellation(stagingPool, Long.MAX_VALUE)) {
                    cancelledSessions.add(s);
                }
            }
            for (CaptureSession session : inFlightSessions) {
                passTimestampRecorder.releaseWithoutRead(
                        session.takeTimestampSlot(), stagingPool, Long.MAX_VALUE);
                if (session.retireForCancellation(stagingPool, Long.MAX_VALUE)) {
                    cancelledSessions.add(session);
                }
            }
            inFlightSessions.clear();
            activeFrameSession = null;
            temporalBurstRecorder.close();
            BackgroundRecorder bg = backgroundRecorder;
            backgroundRecorder = null;
            if (bg != null) {
                bg.close();
            }
            hasArmed = false;
            hasInFlight = false;
            hasRetiredStaging = false;
            passTimestampRecorder.retireAllSlots(stagingPool, Long.MAX_VALUE);
            stagingPool.close();
        }
        for (CaptureSession s : cancelledSessions) {
            s.failFuture(cancelled);
        }
    }
}
