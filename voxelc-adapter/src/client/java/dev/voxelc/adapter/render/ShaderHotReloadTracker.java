package dev.voxelc.adapter.render;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntSupplier;

/**
 * Coordinates awaitable live {@code .slang} hot-reloads across three strict cohorts: {@code
 * queuedForNextCompile} -&gt; {@code inFlightCompile} -&gt; {@code waitingForGpuSwap} (keyed by
 * exact {@link CompiledPipelineBundle} identity), completing futures strictly outside monitors.
 */
final class ShaderHotReloadTracker {

    private record PendingGpuSwap(
            List<CompletableFuture<ShaderReloadOutcome>> awaiters, boolean seamless) {}

    private final List<CompletableFuture<ShaderReloadOutcome>> queuedForNextCompile =
            new ArrayList<>();
    private final List<CompletableFuture<ShaderReloadOutcome>> inFlightCompile = new ArrayList<>();
    private final Map<CompiledPipelineBundle, PendingGpuSwap> waitingForGpuSwap =
            new IdentityHashMap<>();

    synchronized CompletableFuture<ShaderReloadOutcome> enqueueAwaiter() {
        CompletableFuture<ShaderReloadOutcome> future = new CompletableFuture<>();
        queuedForNextCompile.add(future);
        return future;
    }

    /**
     * Atomically promotes queued awaiters into the active compile cohort when compilation starts.
     */
    synchronized void onCompileStarted() {
        if (!queuedForNextCompile.isEmpty()) {
            inFlightCompile.addAll(queuedForNextCompile);
            queuedForNextCompile.clear();
        }
    }

    /**
     * Moves the active compile cohort into GPU-swap wait keyed by exact {@code bundle} identity.
     */
    synchronized void onBundleSwappedPendingGpu(CompiledPipelineBundle bundle, boolean seamless) {
        if (bundle == null) {
            return;
        }
        List<CompletableFuture<ShaderReloadOutcome>> cohort =
                inFlightCompile.isEmpty() ? List.of() : List.copyOf(inFlightCompile);
        inFlightCompile.clear();
        PendingGpuSwap existing = waitingForGpuSwap.get(bundle);
        if (existing != null) {
            List<CompletableFuture<ShaderReloadOutcome>> merged =
                    new ArrayList<>(existing.awaiters().size() + cohort.size());
            merged.addAll(existing.awaiters());
            merged.addAll(cohort);
            waitingForGpuSwap.put(
                    bundle, new PendingGpuSwap(merged, existing.seamless() || seamless));
        } else {
            waitingForGpuSwap.put(bundle, new PendingGpuSwap(cohort, seamless));
        }
    }

    /**
     * Fails only the currently compiling cohort; queued callers wait for the next compile cycle.
     */
    void onReloadFailed(String errorMessage, int shaderRecompileCount, int reloadAttemptCount) {
        List<CompletableFuture<ShaderReloadOutcome>> failed;
        synchronized (this) {
            if (inFlightCompile.isEmpty()) {
                return;
            }
            failed = List.copyOf(inFlightCompile);
            inFlightCompile.clear();
        }
        ShaderReloadOutcome outcome =
                new ShaderReloadOutcome(
                        false, shaderRecompileCount, reloadAttemptCount, 0L, errorMessage, 0);
        completeAll(failed, outcome);
    }

    /**
     * Fails all callers awaiting GPU pipeline creation when {@link GpuRenderSession#ensureReady}
     * fails, preventing 45s HTTP timeouts on driver/resolve errors.
     */
    void onGpuSwapFailed(String errorMessage, int shaderRecompileCount, int reloadAttemptCount) {
        List<CompletableFuture<ShaderReloadOutcome>> failed = new ArrayList<>();
        synchronized (this) {
            for (PendingGpuSwap pending : waitingForGpuSwap.values()) {
                failed.addAll(pending.awaiters());
            }
            waitingForGpuSwap.clear();
        }
        if (failed.isEmpty()) {
            return;
        }
        ShaderReloadOutcome outcome =
                new ShaderReloadOutcome(
                        false, shaderRecompileCount, reloadAttemptCount, 0L, errorMessage, 0);
        completeAll(failed, outcome);
    }

    /**
     * Consumes the pending GPU swap entry for {@code bundle} and returns whether it was a seamless
     * hot-reload (used to increment {@code shaderRecompileCount} strictly after GPU swap succeeds).
     */
    boolean onGpuPipelineSwapped(
            CompiledPipelineBundle bundle,
            int refreshedIsaPassCount,
            IntSupplier onSeamlessIncrement,
            int currentRecompileCount,
            int reloadAttemptCount) {
        PendingGpuSwap pending;
        synchronized (this) {
            pending = bundle != null ? waitingForGpuSwap.remove(bundle) : null;
        }
        if (pending == null) {
            return false;
        }
        int finalRecompileCount =
                pending.seamless() ? onSeamlessIncrement.getAsInt() : currentRecompileCount;
        if (!pending.awaiters().isEmpty()) {
            ShaderReloadOutcome outcome =
                    new ShaderReloadOutcome(
                            true,
                            finalRecompileCount,
                            reloadAttemptCount,
                            bundle.compileElapsedMs(),
                            "",
                            Math.max(0, refreshedIsaPassCount));
            completeAll(pending.awaiters(), outcome);
        }
        return pending.seamless();
    }

    void closeAll(int shaderRecompileCount, int reloadAttemptCount) {
        List<CompletableFuture<ShaderReloadOutcome>> all = new ArrayList<>();
        synchronized (this) {
            all.addAll(queuedForNextCompile);
            all.addAll(inFlightCompile);
            for (PendingGpuSwap pending : waitingForGpuSwap.values()) {
                all.addAll(pending.awaiters());
            }
            queuedForNextCompile.clear();
            inFlightCompile.clear();
            waitingForGpuSwap.clear();
        }
        if (all.isEmpty()) {
            return;
        }
        ShaderReloadOutcome closedOutcome =
                new ShaderReloadOutcome(
                        false,
                        shaderRecompileCount,
                        reloadAttemptCount,
                        0L,
                        "ShaderPipelineManager closed before hot-reload completed",
                        0);
        completeAll(all, closedOutcome);
    }

    private static void completeAll(
            List<CompletableFuture<ShaderReloadOutcome>> futures, ShaderReloadOutcome outcome) {
        for (CompletableFuture<ShaderReloadOutcome> future : futures) {
            future.complete(outcome);
        }
    }
}
