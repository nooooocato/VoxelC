package dev.voxelc.debug.core.capture;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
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

    private final CaptureStagingPool stagingPool;
    private final FrameCaptureCommandSink captureSink;
    private final FrameCaptureCommandSink.VulkanCopyRecorder vulkanCopyRecorder =
            new FrameCaptureCommandSink.VulkanCopyRecorder();
    private final CapturePassTimestampRecorder passTimestampRecorder = new CapturePassTimestampRecorder();
    private final int completionDelayFrames;
    private final ArrayDeque<CaptureSession> armedQueue = new ArrayDeque<>();
    private final List<CaptureSession> inFlightSessions = new ArrayList<>();

    private CaptureSession activeFrameSession;
    private volatile boolean hasArmed;
    private volatile boolean hasInFlight;
    private boolean closed;

    /** Creates a coordinator backed by a real VMA allocator. */
    public static FrameCaptureCoordinator forVmaAllocator(long allocator) {
        return new FrameCaptureCoordinator(new CaptureStagingPool.VmaStagingOps(allocator), DEFAULT_COMPLETION_DELAY_FRAMES);
    }

    /** Creates a coordinator backed by custom {@link CaptureStagingPool.StagingOps} (for tests or VMA). */
    public FrameCaptureCoordinator(CaptureStagingPool.StagingOps stagingOps, int completionDelayFrames) {
        if (completionDelayFrames < 0) {
            throw new IllegalArgumentException("completionDelayFrames must be >= 0: " + completionDelayFrames);
        }
        this.stagingPool = new CaptureStagingPool(stagingOps, Math.max(1, completionDelayFrames));
        this.captureSink = new FrameCaptureCommandSink(stagingPool);
        this.completionDelayFrames = completionDelayFrames;
    }

    /** Arms a new cold-path capture session to execute on the next rendered World (+ optional Hand) frame. */
    public synchronized CompletableFuture<CaptureSnapshot> armCapture(CaptureRequest request) {
        Objects.requireNonNull(request, "request");
        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("FrameCaptureCoordinator is closed"));
        }
        CaptureSession session = new CaptureSession(request);
        armedQueue.addLast(session);
        hasArmed = true;
        return session.future();
    }

    /** @return {@code true} if at least one capture request is queued to record on the next frame. */
    public boolean hasArmedCapture() {
        return hasArmed;
    }

    /** @return {@code true} if any capture session is awaiting N+3 GPU completion. */
    public boolean hasInFlightCapture() {
        return hasInFlight;
    }

    /**
     * Polls any in-flight capture sessions whose {@code captureFrameIndex + completionDelayFrames <= currentFrameIndex}
     * and drains expired staging buffers from {@link CaptureStagingPool}. Zero allocations when idle.
     */
    public void pollCompleted(long currentFrameIndex) {
        if (!hasInFlight && stagingPool.pendingRetiredCount() == 0) {
            return;
        }
        stagingPool.drainExpired(currentFrameIndex);
        if (!hasInFlight) {
            return;
        }
        synchronized (this) {
            int i = 0;
            while (i < inFlightSessions.size()) {
                CaptureSession session = inFlightSessions.get(i);
                if (currentFrameIndex >= session.captureFrameIndex() + completionDelayFrames) {
                    inFlightSessions.remove(i);
                    if (activeFrameSession == session) {
                        activeFrameSession = null;
                    }
                    CapturePassTimestampRecorder.PassTimings timings = passTimestampRecorder.readTimings();
                    session.completeAndRetire(stagingPool, currentFrameIndex, timings.worldMs(), timings.handMs());
                } else {
                    i++;
                }
            }
            hasInFlight = !inFlightSessions.isEmpty();
        }
    }

    /** Production World-frame entry point wiring {@link VmaVulkanRuntime}'s capture hook when armed. */
    public void beginWorldFrame(
            long frameIndex,
            VkCommandBuffer cmd,
            VmaVulkanRuntime runtime,
            ViewportSizing sizing,
            ComputeOutputTarget target
    ) {
        if (!hasArmed) {
            return;
        }
        CaptureSession session = dequeueArmed();
        if (session == null) {
            return;
        }
        session.bindFrame(frameIndex, sizing.width(), sizing.height(), target.colorPrecision(), sizing.hiZMipCount());
        passTimestampRecorder.beginWorldFrame(cmd);
        vulkanCopyRecorder.bind(cmd, passTimestampRecorder);
        captureSink.bind(session, sizing, target, vulkanCopyRecorder);
        activeFrameSession = session;
        runtime.setPassBoundaryCaptureHook(captureSink);
    }

    /** Production World-frame completion point detaching the capture hook and moving the session in-flight. */
    public void endWorldFrame(long frameIndex, VmaVulkanRuntime runtime) {
        if (activeFrameSession == null || !activeFrameSession.isBoundToFrame(frameIndex)) {
            return;
        }
        runtime.setPassBoundaryCaptureHook(null);
        captureSink.unbind();
        vulkanCopyRecorder.unbind();
        enqueueInFlight(activeFrameSession);
    }

    /** Production Hand sub-frame entry point sharing the same frame's {@link CaptureSession}. */
    public void beginHandSubFrame(
            long frameIndex,
            VkCommandBuffer cmd,
            VmaVulkanRuntime runtime,
            ViewportSizing sizing,
            ComputeOutputTarget target
    ) {
        CaptureSession session = activeFrameSession;
        if (session == null || !session.isBoundToFrame(frameIndex) || !session.request().includeHand()) {
            return;
        }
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
        activeFrameSession = null;
    }

    /** Headless/unit-test World-frame entry point binding a custom {@link FrameCaptureCommandSink.CopyRecorder}. */
    public void beginWorldFrame(
            long frameIndex,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            FrameCaptureCommandSink.CopyRecorder copyRecorder,
            RenderGraphExecutor executor
    ) {
        if (!hasArmed) {
            return;
        }
        CaptureSession session = dequeueArmed();
        if (session == null) {
            return;
        }
        session.bindFrame(frameIndex, sizing.width(), sizing.height(), target.colorPrecision(), sizing.hiZMipCount());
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

    /** Headless/unit-test Hand sub-frame entry point sharing the World frame's {@link CaptureSession}. */
    public void beginHandSubFrame(
            long frameIndex,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            FrameCaptureCommandSink.CopyRecorder copyRecorder,
            RenderGraphExecutor executor
    ) {
        CaptureSession session = activeFrameSession;
        if (session == null || !session.isBoundToFrame(frameIndex) || !session.request().includeHand()) {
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

    /** Allocates a bounded scratch directory under {@code directoryManager} and decodes {@code snapshot} into it. */
    public static PassArtifactDecoder.ArtifactManifest writeArtifactsToDirectory(
            CaptureSnapshot snapshot,
            CaptureDirectoryManager directoryManager
    ) throws IOException {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(directoryManager, "directoryManager");
        Path dir = directoryManager.allocateCaptureDirectory(snapshot.label());
        return PassArtifactDecoder.writeArtifacts(snapshot, dir);
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        IllegalStateException cancelled = new IllegalStateException("FrameCaptureCoordinator closed before completion");
        while (!armedQueue.isEmpty()) {
            armedQueue.pollFirst().cancelAndRetire(stagingPool, Long.MAX_VALUE, cancelled);
        }
        for (CaptureSession session : inFlightSessions) {
            session.cancelAndRetire(stagingPool, Long.MAX_VALUE, cancelled);
        }
        inFlightSessions.clear();
        activeFrameSession = null;
        hasArmed = false;
        hasInFlight = false;
        passTimestampRecorder.close();
        stagingPool.close();
    }
}
