package dev.voxelc.core.shader;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Thread-safe async shader reload state machine with atomic handle swap and deferred destruction
 * (Spec 4.5 & 6.2).
 *
 * <p>Compilation runs asynchronously on a background executor without touching the Vulkan device.
 * On the render thread, {@link #pollAndSwap(long, int, Consumer)} atomically installs newly
 * compiled handles and defers destruction of superseded handles by {@code framesInFlight} frames.
 * If compilation fails, the previously active handle remains live and the diagnostic error is
 * retained for inspection.
 *
 * @param <T> pipeline or shader bundle handle type
 */
public final class ShaderReloadState<T> {

    private record RetiredHandle<T>(T handle, long retiredFrame) {}

    private sealed interface PendingOutcome<T> permits PendingSuccess, PendingFailure {}

    private record PendingSuccess<T>(T handle) implements PendingOutcome<T> {}

    private record PendingFailure<T>(String errorMessage) implements PendingOutcome<T> {}

    private final AtomicReference<PendingOutcome<T>> pendingOutcome = new AtomicReference<>();
    private final Deque<RetiredHandle<T>> retiredHandles = new ArrayDeque<>();

    private volatile T activeHandle;
    private volatile long generation;
    private volatile String lastError;
    private volatile boolean reloading;
    private volatile long lastBindlessLayoutHandle;

    /** Creates an empty reload state at generation {@code 0}. */
    public ShaderReloadState() {}

    /**
     * Creates a reload state pre-seeded with an initial active handle at generation {@code 1}.
     *
     * @param initialHandle initial active handle (non-null)
     */
    public ShaderReloadState(T initialHandle) {
        this.activeHandle = Objects.requireNonNull(initialHandle, "initialHandle");
        this.generation = 1L;
    }

    /**
     * Submits an asynchronous compilation task on {@code executor}.
     *
     * @param executor background compiler executor
     * @param compilerTask supplier producing the newly compiled handle
     * @return future completing when the background compilation finishes
     */
    public CompletableFuture<Void> submitAsyncReload(Executor executor, Supplier<T> compilerTask) {
        Objects.requireNonNull(executor, "executor");
        Objects.requireNonNull(compilerTask, "compilerTask");
        reloading = true;
        return CompletableFuture.runAsync(
                () -> {
                    try {
                        T compiled =
                                Objects.requireNonNull(
                                        compilerTask.get(), "compilerTask returned null");
                        pendingOutcome.set(new PendingSuccess<>(compiled));
                    } catch (Throwable t) {
                        String msg =
                                t.getMessage() != null
                                        ? t.getMessage()
                                        : t.getClass().getSimpleName();
                        pendingOutcome.set(new PendingFailure<>(msg));
                    }
                },
                executor);
    }

    /**
     * Polls for a completed background compilation, atomically swaps the active handle on success,
     * and destroys any retired handles older than {@code framesInFlight}.
     *
     * @param currentFrame current render frame index
     * @param framesInFlight minimum frames to wait before destroying superseded handles
     * @param destroyer callback that releases a retired handle
     * @return {@code true} if a new handle was swapped in during this call
     */
    public boolean pollAndSwap(long currentFrame, int framesInFlight, Consumer<T> destroyer) {
        Objects.requireNonNull(destroyer, "destroyer");
        boolean swapped = false;

        PendingOutcome<T> outcome = pendingOutcome.getAndSet(null);
        if (outcome != null) {
            reloading = false;
            switch (outcome) {
                case PendingSuccess<T>(T nextHandle) -> {
                    T previous = activeHandle;
                    activeHandle = nextHandle;
                    generation++;
                    lastError = null;
                    if (previous != null) {
                        retiredHandles.addLast(new RetiredHandle<>(previous, currentFrame));
                    }
                    swapped = true;
                }
                case PendingFailure<T>(String errorMessage) -> lastError = errorMessage;
            }
        }

        flushRetired(currentFrame, framesInFlight, destroyer);
        return swapped;
    }

    /**
     * Synchronously installs {@code nextHandle} as the active handle on the render thread and
     * schedules any previous handle for deferred destruction.
     *
     * @param nextHandle newly compiled handle
     * @param currentFrame current render frame index
     * @param framesInFlight minimum frames to wait before destroying superseded handles
     * @param destroyer callback releasing retired handles
     */
    public void installSync(
            T nextHandle, long currentFrame, int framesInFlight, Consumer<T> destroyer) {
        Objects.requireNonNull(nextHandle, "nextHandle");
        Objects.requireNonNull(destroyer, "destroyer");
        reloading = false;
        pendingOutcome.set(new PendingSuccess<>(nextHandle));
        pollAndSwap(currentFrame, framesInFlight, destroyer);
    }

    /**
     * Destroys all retired handles that have aged at least {@code framesInFlight} frames.
     *
     * @param currentFrame current render frame index
     * @param framesInFlight minimum frame age before destruction
     * @param destroyer callback that releases a retired handle
     */
    public void flushRetired(long currentFrame, int framesInFlight, Consumer<T> destroyer) {
        Objects.requireNonNull(destroyer, "destroyer");
        int minAge = Math.max(0, framesInFlight);
        while (!retiredHandles.isEmpty()) {
            RetiredHandle<T> oldest = retiredHandles.peekFirst();
            if (currentFrame - oldest.retiredFrame() < minAge) {
                break;
            }
            retiredHandles.removeFirst();
            destroyer.accept(oldest.handle());
        }
    }

    /**
     * Observes the current Vulkan bindless descriptor set layout handle.
     *
     * <p>Per Spec 4.5, if {@code bindlessDescriptorSetLayout} transitions from {@code 0L} to
     * non-zero after generation {@code 0}, this returns {@code true} so the caller triggers a
     * pipeline reload attaching {@code set=1}.
     *
     * @param layoutHandle current {@code VkDescriptorSetLayout} handle ({@code 0L} if unavailable)
     * @return {@code true} if a reload must be triggered
     */
    public boolean observeBindlessLayout(long layoutHandle) {
        long previous = lastBindlessLayoutHandle;
        lastBindlessLayoutHandle = layoutHandle;
        return previous == 0L && layoutHandle != 0L && generation > 0L;
    }

    /**
     * Releases the active handle and all retired handles immediately (on shutdown).
     *
     * @param destroyer callback that releases each handle
     */
    public void destroyAll(Consumer<T> destroyer) {
        Objects.requireNonNull(destroyer, "destroyer");
        T current = activeHandle;
        activeHandle = null;
        if (current != null) {
            destroyer.accept(current);
        }
        while (!retiredHandles.isEmpty()) {
            destroyer.accept(retiredHandles.removeFirst().handle());
        }
        PendingOutcome<T> pending = pendingOutcome.getAndSet(null);
        if (pending instanceof PendingSuccess<T>(T nextHandle)) {
            destroyer.accept(nextHandle);
        }
        reloading = false;
    }

    /**
     * Returns the currently active handle, or empty if none has been installed yet.
     *
     * @return active handle
     */
    public Optional<T> activeHandle() {
        return Optional.ofNullable(activeHandle);
    }

    /**
     * Returns the current monotonic generation counter.
     *
     * @return generation ({@code 0} before first install)
     */
    public long generation() {
        return generation;
    }

    /**
     * Returns the last compilation error message, or empty if the latest reload succeeded.
     *
     * @return last error message
     */
    public Optional<String> lastError() {
        return Optional.ofNullable(lastError);
    }

    /**
     * Returns whether an asynchronous reload is currently in flight.
     *
     * @return {@code true} if compiling
     */
    public boolean isReloading() {
        return reloading;
    }

    /**
     * Returns the number of superseded handles awaiting deferred destruction.
     *
     * @return retired handle count
     */
    public int pendingRetiredCount() {
        return retiredHandles.size();
    }
}
