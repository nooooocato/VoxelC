package dev.voxelc.debug.fabric;

import dev.voxelc.adapter.render.ShaderPipelineManager;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Dual-pipeline steady-frame convergence barrier tracking VoxelC {@code TerrainCoordinator} queues,
 * Vanilla chunk compilation queues, shader pipeline readiness, and consecutive upload-free world
 * frames.
 */
public final class SteadyFrameCoordinator {

    /** Default consecutive steady world frames required for Hi-Z and temporal stabilization. */
    public static final int DEFAULT_MIN_STEADY_FRAMES = 4;

    /**
     * Per-frame convergence observation captured at the end of a world render frame.
     *
     * @param frameIndex monotonic client frame index
     * @param worldLoaded whether a client world is loaded
     * @param currentScreenClass blocking GUI screen class name, or {@code null}
     * @param windowIconified whether the window is minimized ({@code 0x0} viewport)
     * @param pipelineState current {@link ShaderPipelineManager.PipelineState}
     * @param shaderReloadBusy whether a shader reload is queued or in flight
     * @param terrainPendingCount sum of VoxelC queued, meshing, and pending-upload sections
     * @param vanillaChunksCompiling active Vanilla chunk compile queue size ({@code 0} if idle)
     * @param uploadedThisFrame whether VoxelC uploaded any sections or invalidated state this frame
     */
    public record FrameConvergenceSample(
            long frameIndex,
            boolean worldLoaded,
            String currentScreenClass,
            boolean windowIconified,
            ShaderPipelineManager.PipelineState pipelineState,
            boolean shaderReloadBusy,
            int terrainPendingCount,
            int vanillaChunksCompiling,
            boolean uploadedThisFrame) {}

    /**
     * Result of awaiting steady-frame convergence.
     *
     * @param ok {@code true} when convergence succeeded
     * @param convergedFrameIndex frame index at which convergence completed ({@code -1} on failure)
     * @param steadyFramesObserved number of consecutive steady frames observed
     * @param error empty on success, or diagnostic failure message
     */
    public record SteadyFrameOutcome(
            boolean ok, long convergedFrameIndex, int steadyFramesObserved, String error) {
        /** Normalizes {@code error} to non-null. */
        public SteadyFrameOutcome {
            error = Objects.requireNonNullElse(error, "");
        }
    }

    private static final class Waiter {
        private final int minSteadyFrames;
        private final boolean requireVanillaIdle;
        private final boolean ignoreTerrainPending;
        private final CompletableFuture<SteadyFrameOutcome> future = new CompletableFuture<>();
        private int consecutiveSteady;

        private Waiter(
                int minSteadyFrames, boolean requireVanillaIdle, boolean ignoreTerrainPending) {
            this.minSteadyFrames = Math.max(1, minSteadyFrames);
            this.requireVanillaIdle = requireVanillaIdle;
            this.ignoreTerrainPending = ignoreTerrainPending;
        }
    }

    private final List<Waiter> waiters = new ArrayList<>();
    private int consecutiveSteadyFrames;
    private int consecutiveDualSteadyFrames;

    /**
     * Registers an asynchronous barrier completing once {@code minSteadyFrames} consecutive active
     * world frames complete with settled queues, or fast-failing if world rendering is blocked.
     *
     * @param minSteadyFrames minimum consecutive idle frames (clamped to {@code >= 1})
     * @param requireVanillaIdle {@code true} to also require Vanilla's chunk compile queue to
     *     settle
     * @return future resolving to {@link SteadyFrameOutcome}
     */
    public synchronized CompletableFuture<SteadyFrameOutcome> awaitSteadyFrame(
            int minSteadyFrames, boolean requireVanillaIdle) {
        return awaitSteadyFrame(minSteadyFrames, requireVanillaIdle, false);
    }

    /**
     * Registers an asynchronous barrier completing once {@code minSteadyFrames} consecutive active
     * world frames complete with settled queues (or purely render-ready frames when {@code
     * ignoreTerrainPending} is {@code true} under frozen streaming).
     *
     * @param minSteadyFrames minimum consecutive idle frames (clamped to {@code >= 1})
     * @param requireVanillaIdle {@code true} to also require Vanilla's chunk compile queue to
     *     settle
     * @param ignoreTerrainPending {@code true} when streaming is frozen and GPU-only view capture
     *     should settle on render frames
     * @return future resolving to {@link SteadyFrameOutcome}
     */
    public synchronized CompletableFuture<SteadyFrameOutcome> awaitSteadyFrame(
            int minSteadyFrames, boolean requireVanillaIdle, boolean ignoreTerrainPending) {
        Waiter waiter = new Waiter(minSteadyFrames, requireVanillaIdle, ignoreTerrainPending);
        waiters.add(waiter);
        return waiter.future;
    }

    /**
     * @return consecutive VoxelC-steady world frames observed most recently.
     */
    public synchronized int consecutiveSteadyFrames() {
        return consecutiveSteadyFrames;
    }

    /**
     * @return consecutive VoxelC + Vanilla dual-steady world frames observed most recently.
     */
    public synchronized int consecutiveDualSteadyFrames() {
        return consecutiveDualSteadyFrames;
    }

    /** Resets steady-frame counters immediately after world mutations or teleportation. */
    public synchronized void markWorldMutated() {
        consecutiveSteadyFrames = 0;
        consecutiveDualSteadyFrames = 0;
        for (Waiter waiter : waiters) {
            waiter.consecutiveSteady = 0;
        }
    }

    private record CompletionItem(Waiter waiter, SteadyFrameOutcome outcome) {}

    /**
     * Evaluates convergence at the end of a completed world render frame.
     *
     * @param sample frame convergence state
     */
    public void onWorldFrameCompleted(FrameConvergenceSample sample) {
        Objects.requireNonNull(sample, "sample");
        List<CompletionItem> completions = null;
        synchronized (this) {
            String blocking =
                    blockingReason(
                            sample.worldLoaded(),
                            sample.currentScreenClass(),
                            sample.windowIconified());
            if (blocking != null) {
                consecutiveSteadyFrames = 0;
                consecutiveDualSteadyFrames = 0;
                completions = drainWaitersWithFailureLocked(blocking);
            } else if (sample.pipelineState()
                    == ShaderPipelineManager.PipelineState.FALLBACK_ERROR) {
                consecutiveSteadyFrames = 0;
                consecutiveDualSteadyFrames = 0;
                completions =
                        drainWaitersWithFailureLocked("Shader pipeline is in FALLBACK_ERROR state");
            } else {
                boolean renderReady =
                        !isTransientLoadingScreen(sample.currentScreenClass())
                                && sample.pipelineState()
                                        == ShaderPipelineManager.PipelineState.READY
                                && !sample.shaderReloadBusy();
                boolean voxelcSteady =
                        renderReady
                                && sample.terrainPendingCount() == 0
                                && !sample.uploadedThisFrame();
                boolean dualSteady = voxelcSteady && sample.vanillaChunksCompiling() == 0;

                consecutiveSteadyFrames = voxelcSteady ? consecutiveSteadyFrames + 1 : 0;
                consecutiveDualSteadyFrames = dualSteady ? consecutiveDualSteadyFrames + 1 : 0;

                if (!waiters.isEmpty()) {
                    Iterator<Waiter> it = waiters.iterator();
                    while (it.hasNext()) {
                        Waiter waiter = it.next();
                        boolean okThisFrame =
                                waiter.ignoreTerrainPending
                                        ? renderReady
                                        : (waiter.requireVanillaIdle ? dualSteady : voxelcSteady);
                        if (okThisFrame) {
                            waiter.consecutiveSteady++;
                            if (waiter.consecutiveSteady >= waiter.minSteadyFrames) {
                                it.remove();
                                if (completions == null) {
                                    completions = new ArrayList<>();
                                }
                                completions.add(
                                        new CompletionItem(
                                                waiter,
                                                new SteadyFrameOutcome(
                                                        true,
                                                        sample.frameIndex(),
                                                        waiter.consecutiveSteady,
                                                        "")));
                            }
                        } else {
                            waiter.consecutiveSteady = 0;
                        }
                    }
                }
            }
        }
        completeOutsideLock(completions);
    }

    /**
     * Periodic tick check failing queued waiters immediately if the client is on a blocking GUI
     * screen, has no loaded world, or is minimized to {@code 0x0}.
     *
     * @param worldLoaded whether a client world is loaded
     * @param currentScreenClass active GUI screen class name, or {@code null}
     * @param windowIconified whether the window is minimized
     */
    public void onClientStateCheck(
            boolean worldLoaded, String currentScreenClass, boolean windowIconified) {
        List<CompletionItem> completions = null;
        synchronized (this) {
            String blocking = blockingReason(worldLoaded, currentScreenClass, windowIconified);
            if (blocking != null) {
                consecutiveSteadyFrames = 0;
                consecutiveDualSteadyFrames = 0;
                completions = drainWaitersWithFailureLocked(blocking);
            }
        }
        completeOutsideLock(completions);
    }

    /** Cancels all pending waiters when the client runtime shuts down. */
    public void close() {
        List<CompletionItem> completions;
        synchronized (this) {
            completions =
                    drainWaitersWithFailureLocked(
                            "Client runtime closed before steady frame converged");
        }
        completeOutsideLock(completions);
    }

    private List<CompletionItem> drainWaitersWithFailureLocked(String reason) {
        if (waiters.isEmpty()) {
            return List.of();
        }
        SteadyFrameOutcome failed = new SteadyFrameOutcome(false, -1L, 0, reason);
        List<CompletionItem> out = new ArrayList<>(waiters.size());
        for (Waiter waiter : waiters) {
            out.add(new CompletionItem(waiter, failed));
        }
        waiters.clear();
        return out;
    }

    private static void completeOutsideLock(List<CompletionItem> completions) {
        if (completions == null || completions.isEmpty()) {
            return;
        }
        for (CompletionItem item : completions) {
            item.waiter().future.complete(item.outcome());
        }
    }

    private static String blockingReason(
            boolean worldLoaded, String currentScreenClass, boolean windowIconified) {
        if (!worldLoaded) {
            String suffix =
                    currentScreenClass != null && !currentScreenClass.isBlank()
                            ? " (currentScreen=" + currentScreenClass + ")"
                            : "";
            return "Cannot await steady frame: no active world is loaded" + suffix;
        }
        if (windowIconified) {
            return "Cannot await steady frame: client window is iconified/minimized (0x0 viewport)";
        }
        if (currentScreenClass != null && !currentScreenClass.isBlank()) {
            if (isTransientLoadingScreen(currentScreenClass)) {
                return null;
            }
            return "Cannot await steady frame while blocking screen is open: " + currentScreenClass;
        }
        return null;
    }

    /**
     * Returns {@code true} for transient dimension/world transition screens that resolve
     * automatically.
     */
    static boolean isTransientLoadingScreen(String screenClass) {
        return screenClass != null
                && (screenClass.endsWith("ReceivingLevelScreen")
                        || screenClass.endsWith("LevelLoadingScreen"));
    }
}
