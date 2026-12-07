package dev.voxelc.debug.fabric;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Single-instance asynchronous FIFO serialization mutex for stateful automation, capture, and
 * inspection requests so overlapping CLI/HTTP commands never interleave world mutations or GPU
 * view-mode switches.
 */
public final class StatefulActionMutex {

    private record PendingTask<T>(
            String actionName,
            Supplier<CompletableFuture<T>> taskSupplier,
            CompletableFuture<T> resultFuture
    ) {
    }

    private final ArrayDeque<PendingTask<?>> queue = new ArrayDeque<>();
    private String activeActionName;

    /** @return {@code true} if a stateful action is currently executing. */
    public synchronized boolean isBusy() {
        return activeActionName != null;
    }

    /** @return name of the currently executing stateful action, or empty string when idle. */
    public synchronized String activeActionName() {
        return activeActionName != null ? activeActionName : "";
    }

    /** @return number of queued tasks waiting behind the active action. */
    public synchronized int queuedCount() {
        return queue.size();
    }

    /**
     * Submits an asynchronous stateful task for strict FIFO execution. When {@code failIfBusy} is
     * {@code true} and another action is already running, returns {@code busyResponseSupplier.get()}
     * immediately without queueing.
     */
    public <T> CompletableFuture<T> submit(
            String actionName,
            boolean failIfBusy,
            Supplier<T> busyResponseSupplier,
            Supplier<CompletableFuture<T>> taskSupplier) {
        Objects.requireNonNull(taskSupplier, "taskSupplier");
        String name = (actionName == null || actionName.isBlank()) ? "action" : actionName;
        CompletableFuture<T> result = new CompletableFuture<>();
        boolean startNow;
        synchronized (this) {
            if (activeActionName != null) {
                if (failIfBusy && busyResponseSupplier != null) {
                    return CompletableFuture.completedFuture(busyResponseSupplier.get());
                }
                queue.addLast(new PendingTask<>(name, taskSupplier, result));
                return result;
            }
            activeActionName = name;
            startNow = true;
        }
        if (startNow) {
            runTask(new PendingTask<>(name, taskSupplier, result));
        }
        return result;
    }

    private <T> void runTask(PendingTask<T> task) {
        CompletableFuture<T> inner;
        try {
            inner = task.taskSupplier().get();
            if (inner == null) {
                inner = CompletableFuture.completedFuture(null);
            }
        } catch (Throwable t) {
            task.resultFuture().completeExceptionally(t);
            advanceQueue();
            return;
        }
        inner.whenComplete((val, err) -> {
            if (err != null) {
                task.resultFuture().completeExceptionally(err);
            } else {
                task.resultFuture().complete(val);
            }
            advanceQueue();
        });
    }

    private void advanceQueue() {
        PendingTask<?> next;
        synchronized (this) {
            next = queue.pollFirst();
            activeActionName = next != null ? next.actionName() : null;
        }
        if (next != null) {
            runTask(next);
        }
    }
}
