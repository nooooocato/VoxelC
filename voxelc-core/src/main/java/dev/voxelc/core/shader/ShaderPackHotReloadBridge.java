package dev.voxelc.core.shader;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Coordinates asynchronous Shader Pack compilation and RenderGraph hot-reload on a dedicated {@code
 * VoxelC-Slang-Compiler} daemon thread (Spec 4.5).
 *
 * <p>On any compile error or invalid pack configuration (such as duplicate pass IDs), the bridge
 * immediately falls back to the supplied Path A ({@code vanillaDirectPack}) bundle while preserving
 * the diagnostic error message.
 *
 * @param <T> compiled pack/pipeline bundle type
 */
public final class ShaderPackHotReloadBridge<T> implements AutoCloseable {

    /** Canonical daemon thread name per Spec 4.5. */
    public static final String COMPILER_THREAD_NAME = "VoxelC-Slang-Compiler";

    /** Default deferred handle destruction delay (triple-buffered frames in flight). */
    public static final int DEFAULT_FRAMES_IN_FLIGHT = 3;

    private final ExecutorService compilerExecutor;
    private final ShaderReloadState<T> reloadState;
    private final Supplier<T> vanillaDirectPackFallback;
    private final int framesInFlight;
    private volatile boolean usingFallback;
    private volatile String lastFallbackReason;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /**
     * Creates a new hot-reload bridge initialized with the Path A fallback bundle.
     *
     * @param initialPack initial active pack bundle
     * @param vanillaDirectPackFallback supplier returning the Path A fallback bundle on error
     */
    public ShaderPackHotReloadBridge(T initialPack, Supplier<T> vanillaDirectPackFallback) {
        this(initialPack, vanillaDirectPackFallback, DEFAULT_FRAMES_IN_FLIGHT);
    }

    /**
     * Creates a new hot-reload bridge with an explicit deferred-destruction frame count.
     *
     * @param initialPack initial active pack bundle
     * @param vanillaDirectPackFallback supplier returning the Path A fallback bundle on error
     * @param framesInFlight deferred destruction delay in frames
     */
    public ShaderPackHotReloadBridge(
            T initialPack, Supplier<T> vanillaDirectPackFallback, int framesInFlight) {
        Objects.requireNonNull(initialPack, "initialPack");
        this.vanillaDirectPackFallback =
                Objects.requireNonNull(vanillaDirectPackFallback, "vanillaDirectPackFallback");
        if (framesInFlight < 0) {
            throw new IllegalArgumentException("framesInFlight must be >= 0");
        }
        this.framesInFlight = framesInFlight;
        this.reloadState = new ShaderReloadState<>(initialPack);
        ThreadPoolExecutor exec =
                new ThreadPoolExecutor(
                        1,
                        1,
                        5L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(),
                        runnable -> {
                            Thread thread = new Thread(runnable, COMPILER_THREAD_NAME);
                            thread.setDaemon(true);
                            return thread;
                        });
        exec.allowCoreThreadTimeOut(true);
        this.compilerExecutor = exec;
    }

    /**
     * Stages a pack reload asynchronously on {@code VoxelC-Slang-Compiler}.
     *
     * <p>If {@code packCompiler} throws any exception (compile error, duplicate pass ID, etc.), the
     * bridge automatically installs the Path A {@code vanillaDirectPackFallback} and records the
     * failure reason.
     *
     * @param packCompiler background compilation & RenderGraph validation task
     * @return future completing when staging finishes
     */
    public CompletableFuture<Void> requestReload(Supplier<T> packCompiler) {
        return requestReload(packCompiler, false);
    }

    /**
     * Stages a pack reload asynchronously on {@code VoxelC-Slang-Compiler}.
     *
     * @param packCompiler background compilation & RenderGraph validation task
     * @param keepPreviousOnError when {@code true}, compile/build errors leave the active bundle
     *     intact in {@link ShaderReloadState} instead of replacing it with {@code
     *     vanillaDirectPackFallback}
     * @return future completing when staging finishes
     */
    public CompletableFuture<Void> requestReload(
            Supplier<T> packCompiler, boolean keepPreviousOnError) {
        Objects.requireNonNull(packCompiler, "packCompiler");
        ensureOpen();
        return reloadState.submitAsyncReload(
                compilerExecutor,
                () -> {
                    if (closed.get()) {
                        throw new CancellationException(
                                "ShaderPackHotReloadBridge has been closed");
                    }
                    try {
                        T compiled =
                                Objects.requireNonNull(
                                        packCompiler.get(), "packCompiler returned null");
                        usingFallback = false;
                        lastFallbackReason = null;
                        return compiled;
                    } catch (Throwable t) {
                        String reason =
                                t.getMessage() != null
                                        ? t.getMessage()
                                        : t.getClass().getSimpleName();
                        usingFallback = true;
                        lastFallbackReason = reason;
                        if (keepPreviousOnError) {
                            if (t instanceof RuntimeException re) {
                                throw re;
                            }
                            if (t instanceof Error err) {
                                throw err;
                            }
                            throw new IllegalStateException(reason, t);
                        }
                        return Objects.requireNonNull(
                                vanillaDirectPackFallback.get(),
                                "vanillaDirectPackFallback returned null");
                    }
                });
    }

    /**
     * Observes the bindless descriptor set layout handle and automatically triggers a reload if it
     * transitions from {@code 0L} to non-zero after generation {@code 0} (Spec 4.5).
     *
     * @param bindlessLayoutHandle current Vulkan bindless descriptor set layout handle
     * @param packCompiler reload task to execute if a transition occurred
     * @return optional future if a reload was triggered, otherwise empty
     */
    public Optional<CompletableFuture<Void>> onBindlessLayoutObserved(
            long bindlessLayoutHandle, Supplier<T> packCompiler) {
        if (reloadState.observeBindlessLayout(bindlessLayoutHandle)) {
            return Optional.of(requestReload(packCompiler));
        }
        return Optional.empty();
    }

    /**
     * Polls for completed background reloads on the render thread and retires superseded bundles.
     *
     * @param currentFrame current render frame index
     * @param destroyer callback releasing retired bundles after {@code framesInFlight} frames
     * @return {@code true} if a new bundle was swapped in
     */
    public boolean pollRenderThread(long currentFrame, Consumer<T> destroyer) {
        return reloadState.pollAndSwap(currentFrame, framesInFlight, destroyer);
    }

    /**
     * Synchronously installs a newly compiled pack bundle on the render thread (e.g. immediate F9
     * reload in {@code OFF} mode) and retires any previous bundle.
     *
     * @param bundle newly compiled pack bundle
     * @param currentFrame current render frame index
     * @param destroyer callback releasing retired bundles after {@code framesInFlight} frames
     */
    public void installSync(T bundle, long currentFrame, Consumer<T> destroyer) {
        Objects.requireNonNull(bundle, "bundle");
        Objects.requireNonNull(destroyer, "destroyer");
        ensureOpen();
        usingFallback = false;
        lastFallbackReason = null;
        reloadState.installSync(bundle, currentFrame, framesInFlight, destroyer);
    }

    /**
     * Returns the currently active pack bundle.
     *
     * @return active bundle
     */
    public Optional<T> activePack() {
        return reloadState.activeHandle();
    }

    /**
     * Returns whether the bridge is currently running on the Path A fallback pack.
     *
     * @return {@code true} if fell back to Path A
     */
    public boolean isUsingFallback() {
        return usingFallback;
    }

    /**
     * Returns the reason for the last Path A fallback, if active.
     *
     * @return fallback error reason
     */
    public Optional<String> lastFallbackReason() {
        return Optional.ofNullable(lastFallbackReason);
    }

    /**
     * Returns the underlying {@link ShaderReloadState}.
     *
     * @return reload state
     */
    public ShaderReloadState<T> reloadState() {
        return reloadState;
    }

    /**
     * Shuts down the compiler daemon thread and releases all active and retired bundles.
     *
     * @param destroyer callback releasing bundles
     */
    public void close(Consumer<T> destroyer) {
        if (closed.compareAndSet(false, true)) {
            compilerExecutor.shutdown();
            reloadState.destroyAll(destroyer);
        }
    }

    @Override
    public void close() {
        close(_ -> {});
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("ShaderPackHotReloadBridge has been closed");
        }
    }
}
