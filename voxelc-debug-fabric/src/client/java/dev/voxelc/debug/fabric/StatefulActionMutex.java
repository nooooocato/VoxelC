package dev.voxelc.debug.fabric;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Single-instance asynchronous FIFO serialization mutex for stateful automation, capture, and
 * inspection requests so overlapping CLI/HTTP commands never interleave world mutations or GPU
 * view-mode switches.
 */
public final class StatefulActionMutex {

    /**
     * Default per-action timeout safety net preventing hung tasks from stalling the FIFO queue
     * forever.
     */
    public static final long DEFAULT_TIMEOUT_MS = 60_000L;

    private record PendingTask<T>(
            String actionName,
            long timeoutMs,
            Supplier<CompletableFuture<T>> taskSupplier,
            CompletableFuture<T> resultFuture) {}

    private final ArrayDeque<PendingTask<?>> queue = new ArrayDeque<>();
    private String activeActionName;
    private boolean draining;

    /**
     * @return {@code true} if a stateful action is currently executing.
     */
    public synchronized boolean isBusy() {
        return activeActionName != null;
    }

    /**
     * @return name of the currently executing stateful action, or empty string when idle.
     */
    public synchronized String activeActionName() {
        return activeActionName != null ? activeActionName : "";
    }

    /**
     * @return number of queued tasks waiting behind the active action.
     */
    public synchronized int queuedCount() {
        return queue.size();
    }

    /**
     * Submits an asynchronous stateful task for strict FIFO execution using {@link
     * #DEFAULT_TIMEOUT_MS}. When {@code failIfBusy} is {@code true} and another action is already
     * running, returns {@code busyResponseSupplier.get()} immediately without queueing.
     */
    public <T> CompletableFuture<T> submit(
            String actionName,
            boolean failIfBusy,
            Supplier<T> busyResponseSupplier,
            Supplier<CompletableFuture<T>> taskSupplier) {
        return submit(
                actionName, failIfBusy, DEFAULT_TIMEOUT_MS, busyResponseSupplier, taskSupplier);
    }

    /**
     * Submits an asynchronous stateful task for strict FIFO execution with an explicit timeout
     * guard.
     *
     * @param actionName diagnostic action name
     * @param failIfBusy if {@code true}, reject immediately via {@code busyResponseSupplier} when
     *     busy
     * @param timeoutMs maximum runtime in milliseconds before timing out and advancing the queue
     *     (values {@code <= 0} fall back to {@link #DEFAULT_TIMEOUT_MS})
     * @param busyResponseSupplier fallback payload when {@code failIfBusy} rejects a task
     * @param taskSupplier deferred async action supplier invoked once at the head of the FIFO queue
     * @return future resolving to the action's result
     */
    public <T> CompletableFuture<T> submit(
            String actionName,
            boolean failIfBusy,
            long timeoutMs,
            Supplier<T> busyResponseSupplier,
            Supplier<CompletableFuture<T>> taskSupplier) {
        Objects.requireNonNull(taskSupplier, "taskSupplier");
        String name = (actionName == null || actionName.isBlank()) ? "action" : actionName;
        long effectiveTimeoutMs = timeoutMs > 0L ? timeoutMs : DEFAULT_TIMEOUT_MS;
        CompletableFuture<T> result = new CompletableFuture<>();
        PendingTask<T> task = new PendingTask<>(name, effectiveTimeoutMs, taskSupplier, result);
        boolean startTrampoline = false;
        synchronized (this) {
            if (activeActionName != null) {
                if (failIfBusy && busyResponseSupplier != null) {
                    return CompletableFuture.completedFuture(busyResponseSupplier.get());
                }
                queue.addLast(task);
                return result;
            }
            activeActionName = name;
            if (!draining) {
                draining = true;
                startTrampoline = true;
            } else {
                queue.addFirst(task);
                return result;
            }
        }
        if (startTrampoline) {
            drainTrampoline(task);
        }
        return result;
    }

    private void drainTrampoline(PendingTask<?> firstTask) {
        PendingTask<?> current = firstTask;
        while (current != null) {
            PendingTask<?> nextSync = startTask(current);
            if (nextSync != null) {
                current = nextSync;
                continue;
            }
            return;
        }
    }

    /**
     * Starts {@code task}. If {@code task} completes synchronously (or throws / is already
     * cancelled), polls the next queued task and returns it to the iterative trampoline without
     * recursing; otherwise attaches async completion/cancellation callbacks and returns {@code
     * null}.
     */
    private <T> PendingTask<?> startTask(PendingTask<T> task) {
        if (task.resultFuture().isCancelled()) {
            return advanceToNextSync();
        }
        CompletableFuture<T> inner;
        try {
            inner = task.taskSupplier().get();
            if (inner == null) {
                inner = CompletableFuture.completedFuture(null);
            }
        } catch (Throwable t) {
            PendingTask<?> next = advanceToNextSync();
            task.resultFuture().completeExceptionally(t);
            return next;
        }

        if (inner.isDone()) {
            PendingTask<?> next = advanceToNextSync();
            completeFromDoneFuture(task.resultFuture(), inner);
            return next;
        }

        CompletableFuture<T> guarded = inner.orTimeout(task.timeoutMs(), TimeUnit.MILLISECONDS);
        AtomicBoolean settled = new AtomicBoolean(false);

        // Allow asynchronous continuations to advance the queue once this task settles
        synchronized (this) {
            draining = false;
        }

        CompletableFuture<T> rawInner = inner;
        task.resultFuture()
                .whenComplete((_, err) -> {
                    if (task.resultFuture().isCancelled() && settled.compareAndSet(false, true)) {
                        rawInner.cancel(true);
                        guarded.cancel(true);
                        resumeQueueAsync();
                    }
                });

        guarded.whenComplete((val, err) -> {
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            // Advance activeActionName BEFORE completing resultFuture so continuations checking
            // isBusy() or submitting with failIfBusy=true never observe a stale busy state.
            PendingTask<?> next = pollNextForAsyncResume();
            if (err != null) {
                task.resultFuture().completeExceptionally(err);
            } else {
                task.resultFuture().complete(val);
            }
            if (next != null) {
                drainTrampoline(next);
            }
        });
        return null;
    }

    private PendingTask<?> advanceToNextSync() {
        synchronized (this) {
            PendingTask<?> next = queue.pollFirst();
            if (next != null) {
                activeActionName = next.actionName();
                return next;
            }
            activeActionName = null;
            draining = false;
            return null;
        }
    }

    private PendingTask<?> pollNextForAsyncResume() {
        synchronized (this) {
            PendingTask<?> next = queue.pollFirst();
            if (next != null) {
                activeActionName = next.actionName();
                draining = true;
                return next;
            }
            activeActionName = null;
            draining = false;
            return null;
        }
    }

    private void resumeQueueAsync() {
        PendingTask<?> next = pollNextForAsyncResume();
        if (next != null) {
            drainTrampoline(next);
        }
    }

    private static <T> void completeFromDoneFuture(
            CompletableFuture<T> target, CompletableFuture<T> done) {
        done.whenComplete((val, err) -> {
            if (err != null) {
                target.completeExceptionally(err);
            } else {
                target.complete(val);
            }
        });
    }
}
