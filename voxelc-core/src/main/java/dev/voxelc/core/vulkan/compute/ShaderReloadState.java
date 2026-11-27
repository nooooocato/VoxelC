package dev.voxelc.core.vulkan.compute;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Thread-safe active handle holder supporting atomic pipeline swaps and deferred destruction of
 * superseded handles (e.g. after {@code FRAMES_IN_FLIGHT} frames complete on the GPU).
 *
 * @param <T> managed resource handle type
 */
public final class ShaderReloadState<T> {

    private record RetiredHandle<T>(T handle, long retireAfterFrame) {
    }

    private final AtomicReference<T> active = new AtomicReference<>();
    private final Deque<RetiredHandle<T>> retiredQueue = new ArrayDeque<>();

    /**
     * Returns the currently active handle, if any.
     *
     * @return active handle or empty
     */
    public Optional<T> current() {
        return Optional.ofNullable(active.get());
    }

    /**
     * Atomically swaps the active handle to {@code nextHandle} and queues any previous handle for
     * deferred destruction once {@code currentFrame + retireDelayFrames} is reached.
     *
     * @param nextHandle        new valid handle (must not be {@code null})
     * @param currentFrame      current monotonic frame index
     * @param retireDelayFrames number of frames to wait before destroying the previous handle ({@code >= 0})
     * @return previous handle, or {@code null} if none was active
     */
    public T swap(T nextHandle, long currentFrame, int retireDelayFrames) {
        Objects.requireNonNull(nextHandle, "nextHandle");
        if (retireDelayFrames < 0) {
            throw new IllegalArgumentException("retireDelayFrames must be >= 0, got " + retireDelayFrames);
        }
        T previous = active.getAndSet(nextHandle);
        if (previous != null) {
            synchronized (retiredQueue) {
                retiredQueue.addLast(new RetiredHandle<>(previous, currentFrame + retireDelayFrames));
            }
        }
        return previous;
    }

    /**
     * Destroys all retired handles whose retirement frame is {@code <= completedFrame}.
     *
     * @param completedFrame current frame index
     * @param destroyer      cleanup callback invoked for each eligible retired handle
     * @return number of destroyed handles
     */
    public int drainRetired(long completedFrame, Consumer<T> destroyer) {
        Objects.requireNonNull(destroyer, "destroyer");
        int count = 0;
        synchronized (retiredQueue) {
            while (!retiredQueue.isEmpty() && retiredQueue.peekFirst().retireAfterFrame() <= completedFrame) {
                RetiredHandle<T> retired = retiredQueue.removeFirst();
                destroyer.accept(retired.handle());
                count++;
            }
        }
        return count;
    }

    /**
     * Destroys the active handle (if any) and every queued retired handle immediately.
     *
     * @param destroyer cleanup callback
     */
    public void destroyAll(Consumer<T> destroyer) {
        Objects.requireNonNull(destroyer, "destroyer");
        T current = active.getAndSet(null);
        if (current != null) {
            destroyer.accept(current);
        }
        synchronized (retiredQueue) {
            while (!retiredQueue.isEmpty()) {
                destroyer.accept(retiredQueue.removeFirst().handle());
            }
        }
    }

    /**
     * Returns the number of superseded handles waiting for deferred destruction.
     *
     * @return pending retired handle count
     */
    public int pendingRetiredCount() {
        synchronized (retiredQueue) {
            return retiredQueue.size();
        }
    }
}
