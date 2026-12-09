package dev.voxelc.adapter.world;

import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dedicated single-thread daemon I/O executor for {@link VclodRegionDiskCache} background region
 * loads and write-behind SSD flushes.
 *
 * <p>Keeps 100% of {@code java.nio.file.Files} syscalls, NTFS atomic temp-file renames, and LZ4
 * archive compression/decompression off the Minecraft Render Thread while supporting deterministic
 * FIFO barrier draining ({@link #drainPendingSync()}) for {@code flushAllSync()} and shutdown.
 */
final class VclodAsyncIoWorker implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");
    private static final AtomicInteger WORKER_COUNTER = new AtomicInteger();

    private final ExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile Thread workerThread;

    VclodAsyncIoWorker() {
        int id = WORKER_COUNTER.incrementAndGet();
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "voxelc-vclod-io-" + id);
            t.setDaemon(true);
            t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
            this.workerThread = t;
            return t;
        });
    }

    /** Submits a background region load or flush task without blocking the caller. */
    boolean submit(Runnable task) {
        Objects.requireNonNull(task, "task");
        if (closed.get()) {
            return false;
        }
        try {
            executor.execute(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    LOGGER.warn("VoxelC async .vclod I/O task failed: {}", t.toString());
                }
            });
            return true;
        } catch (RuntimeException _) {
            return false;
        }
    }

    /**
     * Blocks until all tasks submitted prior to this call have finished executing on the background
     * I/O thread (no-op if invoked re-entrantly from the I/O thread itself).
     */
    void drainPendingSync() {
        if (Thread.currentThread() == workerThread) {
            return;
        }
        try {
            Future<?> barrier = executor.submit(() -> { });
            barrier.get();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | RuntimeException _) {
            // Executor already shut down or task already logged its warning.
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        drainPendingSync();
        executor.shutdown();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
