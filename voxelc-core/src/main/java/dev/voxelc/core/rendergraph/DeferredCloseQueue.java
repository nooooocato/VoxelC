package dev.voxelc.core.rendergraph;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;

/**
 * Triple-buffered (or N-frame) deferred destruction queue for native Vulkan resources such as
 * {@code VulkanComputePipelineSet} or resized viewport targets.
 *
 * <p>Resources retired at {@code retiredAtFrame} are closed only once {@code currentFrame -
 * retiredAtFrame >= framesInFlight}, guaranteeing in-flight GPU command buffers have completed
 * without stalling the render thread on {@code vkDeviceWaitIdle}.
 *
 * @param <T> resource type implementing {@link AutoCloseable}
 */
public final class DeferredCloseQueue<T extends AutoCloseable> implements AutoCloseable {

    private record Entry<T>(T resource, long retiredAtFrame) {}

    private final int framesInFlight;
    private final Deque<Entry<T>> pending = new ArrayDeque<>();

    /**
     * Creates a deferred close queue with the given frame-in-flight delay.
     *
     * @param framesInFlight minimum frames to wait before closing retired resources ({@code >= 0})
     */
    public DeferredCloseQueue(int framesInFlight) {
        if (framesInFlight < 0) {
            throw new IllegalArgumentException(
                    "framesInFlight must be >= 0, got " + framesInFlight);
        }
        this.framesInFlight = framesInFlight;
    }

    /**
     * Enqueues {@code resource} for deferred closure after {@code framesInFlight} frames.
     *
     * @param resource resource to close (no-op if {@code null})
     * @param retiredAtFrame render frame index at retirement
     */
    public void retire(T resource, long retiredAtFrame) {
        if (resource != null) {
            pending.addLast(new Entry<>(resource, retiredAtFrame));
        }
    }

    /**
     * Closes all entries whose retirement age is at least {@code framesInFlight}.
     *
     * @param currentFrame current render frame index
     */
    public void drainExpired(long currentFrame) {
        while (!pending.isEmpty()) {
            Entry<T> head = pending.peekFirst();
            if (currentFrame - head.retiredAtFrame() < framesInFlight) {
                break;
            }
            pending.removeFirst();
            closeQuietly(head.resource());
        }
    }

    /** Returns the number of resources currently awaiting deferred destruction. */
    public int pendingCount() {
        return pending.size();
    }

    @Override
    public void close() {
        while (!pending.isEmpty()) {
            closeQuietly(Objects.requireNonNull(pending.removeFirst().resource()));
        }
    }

    private static void closeQuietly(AutoCloseable resource) {
        try {
            resource.close();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to close deferred Vulkan resource", ex);
        }
    }
}
