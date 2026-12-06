package dev.voxelc.adapter.render;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Coordinates awaitable live {@code .slang} hot-reloads across background Slang compilation,
 * render-thread {@link ShaderPipelineManager#pollCompletedShaderSwap}, and
 * {@link GpuRenderSession#ensureReady} PSO swap + {@code /api/shader-isa} publication.
 */
final class ShaderHotReloadTracker {

    private final List<CompletableFuture<ShaderReloadOutcome>> waitingForCompile = new ArrayList<>();
    private final List<CompletableFuture<ShaderReloadOutcome>> waitingForGpuSwap = new ArrayList<>();
    private CompiledPipelineBundle pendingGpuSwapBundle;

    synchronized CompletableFuture<ShaderReloadOutcome> enqueueAwaiter() {
        CompletableFuture<ShaderReloadOutcome> future = new CompletableFuture<>();
        waitingForCompile.add(future);
        return future;
    }

    synchronized void onBundleSwappedPendingGpu(CompiledPipelineBundle bundle) {
        this.pendingGpuSwapBundle = bundle;
        if (!waitingForCompile.isEmpty()) {
            waitingForGpuSwap.addAll(waitingForCompile);
            waitingForCompile.clear();
        }
    }

    synchronized void onReloadFailed(
            String errorMessage,
            int shaderRecompileCount,
            int reloadAttemptCount) {
        if (waitingForCompile.isEmpty()) {
            return;
        }
        List<CompletableFuture<ShaderReloadOutcome>> failed = List.copyOf(waitingForCompile);
        waitingForCompile.clear();
        ShaderReloadOutcome outcome = new ShaderReloadOutcome(
                false,
                shaderRecompileCount,
                reloadAttemptCount,
                0L,
                errorMessage,
                0);
        for (CompletableFuture<ShaderReloadOutcome> future : failed) {
            future.complete(outcome);
        }
    }

    synchronized void onGpuPipelineSwapped(
            CompiledPipelineBundle bundle,
            int refreshedIsaPassCount,
            int shaderRecompileCount,
            int reloadAttemptCount) {
        if (pendingGpuSwapBundle == bundle) {
            pendingGpuSwapBundle = null;
        }
        if (waitingForGpuSwap.isEmpty()) {
            return;
        }
        List<CompletableFuture<ShaderReloadOutcome>> ready = List.copyOf(waitingForGpuSwap);
        waitingForGpuSwap.clear();
        ShaderReloadOutcome outcome = new ShaderReloadOutcome(
                true,
                shaderRecompileCount,
                reloadAttemptCount,
                bundle != null ? bundle.compileElapsedMs() : 0L,
                "",
                Math.max(0, refreshedIsaPassCount));
        for (CompletableFuture<ShaderReloadOutcome> future : ready) {
            future.complete(outcome);
        }
    }

    synchronized void closeAll(int shaderRecompileCount, int reloadAttemptCount) {
        List<CompletableFuture<ShaderReloadOutcome>> all = new ArrayList<>(
                waitingForCompile.size() + waitingForGpuSwap.size());
        all.addAll(waitingForCompile);
        all.addAll(waitingForGpuSwap);
        waitingForCompile.clear();
        waitingForGpuSwap.clear();
        pendingGpuSwapBundle = null;
        if (all.isEmpty()) {
            return;
        }
        ShaderReloadOutcome closedOutcome = new ShaderReloadOutcome(
                false,
                shaderRecompileCount,
                reloadAttemptCount,
                0L,
                "ShaderPipelineManager closed before hot-reload completed",
                0);
        for (CompletableFuture<ShaderReloadOutcome> future : all) {
            future.complete(closedOutcome);
        }
    }
}
