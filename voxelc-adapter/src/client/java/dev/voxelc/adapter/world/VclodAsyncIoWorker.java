package dev.voxelc.adapter.world;

import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dedicated single-thread daemon I/O executor with preemptive 2-deque priority
 * ({@code LoadDeque > QuiescentFlushDeque}) for {@link VclodRegionDiskCache}.
 *
 * <p>Region loads always execute strictly ahead of pending quiescent region flushes so background
 * SSD writes never delay cold horizon streaming. Supports bounded exit draining.
 */
final class VclodAsyncIoWorker implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");
    private static final AtomicInteger WORKER_COUNTER = new AtomicInteger();

    private final ConcurrentLinkedDeque<Runnable> loadDeque = new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedDeque<Runnable> flushDeque = new ConcurrentLinkedDeque<>();
    private final ReentrantLock signalLock = new ReentrantLock();
    private final Condition hasWork = signalLock.newCondition();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Thread workerThread;

    VclodAsyncIoWorker() {
        int id = WORKER_COUNTER.incrementAndGet();
        this.workerThread = new Thread(this::runLoop, "voxelc-vclod-io-" + id);
        this.workerThread.setDaemon(true);
        this.workerThread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        this.workerThread.start();
    }

    /** Submits a high-priority cold-region disk load that strictly preempts pending flushes. */
    boolean submitLoad(Runnable task) {
        return enqueue(loadDeque, task);
    }

    /** Submits a lower-priority quiescent region flush. */
    boolean submitFlush(Runnable task) {
        return enqueue(flushDeque, task);
    }

    /** Backward-compatible alias routing generic background tasks to the flush deque. */
    boolean submit(Runnable task) {
        return submitFlush(task);
    }

    private boolean enqueue(ConcurrentLinkedDeque<Runnable> deque, Runnable task) {
        Objects.requireNonNull(task, "task");
        if (closed.get()) {
            return false;
        }
        deque.addLast(task);
        signalWorker();
        return true;
    }

    private void signalWorker() {
        signalLock.lock();
        try {
            hasWork.signal();
        } finally {
            signalLock.unlock();
        }
    }

    /** Waits until all tasks currently queued in both deques finish, up to {@code timeoutNanos}. */
    boolean drainPendingSync(long timeoutNanos) {
        if (Thread.currentThread() == workerThread) {
            return true;
        }
        CountDownLatch barrier = new CountDownLatch(1);
        flushDeque.addLast(barrier::countDown);
        signalWorker();
        try {
            return barrier.await(Math.max(1L, timeoutNanos), TimeUnit.NANOSECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Blocks up to 5 seconds until all prior tasks finish (used by deterministic tests). */
    void drainPendingSync() {
        drainPendingSync(TimeUnit.SECONDS.toNanos(5));
    }

    /** Drops remaining queued flush tasks and stops the I/O worker within {@code timeoutNanos}. */
    void closeWithin(long timeoutNanos) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        long deadline = System.nanoTime() + Math.max(1L, timeoutNanos);
        signalWorker();
        try {
            long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            workerThread.join(remMs);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        if (workerThread.isAlive()) {
            flushDeque.clear();
            loadDeque.clear();
            workerThread.interrupt();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        signalWorker();
        try {
            workerThread.join(5_000L);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        if (workerThread.isAlive()) {
            flushDeque.clear();
            loadDeque.clear();
            workerThread.interrupt();
        }
    }

    private void runLoop() {
        while (true) {
            Runnable next = loadDeque.pollFirst();
            if (next == null) {
                next = flushDeque.pollFirst();
            }
            if (next != null) {
                try {
                    next.run();
                } catch (Throwable t) {
                    LOGGER.warn("VoxelC async .vclod I/O task failed: {}", t.toString());
                }
                continue;
            }
            if (closed.get() && loadDeque.isEmpty() && flushDeque.isEmpty()) {
                return;
            }
            signalLock.lock();
            try {
                if (loadDeque.isEmpty() && flushDeque.isEmpty() && !closed.get()) {
                    hasWork.await(50L, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException _) {
                if (closed.get()) {
                    return;
                }
            } finally {
                signalLock.unlock();
            }
        }
    }
}
