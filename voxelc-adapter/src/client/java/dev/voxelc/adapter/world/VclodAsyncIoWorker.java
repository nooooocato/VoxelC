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
 * Dual-pool daemon I/O executor for {@link VclodRegionDiskCache}:
 * <ul>
 *   <li><b>1 single writer thread</b> ({@code FlushDeque}): owns all FFM append writes, {@code LOD 2..4}
 *       parent rollups, inbox adoption, segment compaction, and quiesced segment unmapping.</li>
 *   <li><b>1..2 lock-free read-only decoder threads</b> ({@code LoadDeque}): concurrently decompress
 *       and decode immutable appended FFM slices without ever blocking or being blocked by writes.</li>
 * </ul>
 */
final class VclodAsyncIoWorker implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");
    private static final AtomicInteger WORKER_COUNTER = new AtomicInteger();

    private final ConcurrentLinkedDeque<Runnable> loadDeque = new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedDeque<Runnable> flushDeque = new ConcurrentLinkedDeque<>();
    private final ReentrantLock readSignalLock = new ReentrantLock();
    private final Condition hasReadWork = readSignalLock.newCondition();
    private final ReentrantLock writeSignalLock = new ReentrantLock();
    private final Condition hasWriteWork = writeSignalLock.newCondition();
    private final Object readDrainMonitor = new Object();
    private final AtomicInteger pendingReadTasks = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Thread writerThread;
    private final Thread[] readerThreads;

    VclodAsyncIoWorker() {
        this(defaultReaderThreadCount());
    }

    VclodAsyncIoWorker(int readerThreadCount) {
        int id = WORKER_COUNTER.incrementAndGet();
        int readers = Math.clamp(readerThreadCount, 1, 4);
        int prio = Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1);

        this.writerThread = new Thread(this::runWriterLoop, "voxelc-vclod-write-" + id);
        this.writerThread.setDaemon(true);
        this.writerThread.setPriority(prio);
        this.writerThread.start();

        this.readerThreads = new Thread[readers];
        for (int i = 0; i < readers; i++) {
            Thread t = new Thread(this::runReaderLoop, "voxelc-vclod-read-" + id + "-" + i);
            t.setDaemon(true);
            t.setPriority(prio);
            t.start();
            this.readerThreads[i] = t;
        }
    }

    static int defaultReaderThreadCount() {
        return Math.clamp(Runtime.getRuntime().availableProcessors() / 4, 1, 2);
    }

    int readerThreadCount() {
        return readerThreads.length;
    }

    /** Submits a read-only disk decode task onto the concurrent reader pool. */
    boolean submitLoad(Runnable task) {
        Objects.requireNonNull(task, "task");
        if (closed.get()) {
            return false;
        }
        pendingReadTasks.incrementAndGet();
        loadDeque.addLast(task);
        signalReaders();
        return true;
    }

    /** Submits a write/rollup/compaction/inbox task onto the single writer thread. */
    boolean submitFlush(Runnable task) {
        Objects.requireNonNull(task, "task");
        if (closed.get()) {
            return false;
        }
        flushDeque.addLast(task);
        signalWriter();
        return true;
    }

    /** Backward-compatible alias routing generic background tasks to the single writer thread. */
    boolean submit(Runnable task) {
        return submitFlush(task);
    }

    /** Wait-free check whether any read tasks are queued or actively decoding. */
    boolean hasQueuedLoads() {
        return !loadDeque.isEmpty() || pendingReadTasks.get() > 0;
    }

    private void signalReaders() {
        readSignalLock.lock();
        try {
            hasReadWork.signal();
        } finally {
            readSignalLock.unlock();
        }
    }

    private void signalAllReaders() {
        readSignalLock.lock();
        try {
            hasReadWork.signalAll();
        } finally {
            readSignalLock.unlock();
        }
    }

    private void signalWriter() {
        writeSignalLock.lock();
        try {
            hasWriteWork.signal();
        } finally {
            writeSignalLock.unlock();
        }
    }

    private boolean isWorkerThread(Thread current) {
        if (current == writerThread) {
            return true;
        }
        for (Thread r : readerThreads) {
            if (current == r) {
                return true;
            }
        }
        return false;
    }

    /** Waits until all tasks currently queued/in-flight in both reader and writer pools finish. */
    boolean drainPendingSync(long timeoutNanos) {
        if (isWorkerThread(Thread.currentThread())) {
            return true;
        }
        long deadline = System.nanoTime() + Math.max(1L, timeoutNanos);
        if (!awaitPendingReadsZero(deadline)) {
            return false;
        }
        CountDownLatch writerBarrier = new CountDownLatch(1);
        flushDeque.addLast(writerBarrier::countDown);
        signalWriter();
        long rem = deadline - System.nanoTime();
        if (rem <= 0L) {
            return false;
        }
        try {
            if (!writerBarrier.await(rem, TimeUnit.NANOSECONDS)) {
                return false;
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
        return awaitPendingReadsZero(deadline);
    }

    private boolean awaitPendingReadsZero(long deadlineNanos) {
        synchronized (readDrainMonitor) {
            while (pendingReadTasks.get() > 0 && !closed.get()) {
                long remNs = deadlineNanos - System.nanoTime();
                if (remNs <= 0L) {
                    return false;
                }
                long waitMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remNs));
                try {
                    readDrainMonitor.wait(Math.min(waitMs, 50L));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return pendingReadTasks.get() == 0 || closed.get();
        }
    }

    /** Blocks up to 5 seconds until all prior tasks finish (used by deterministic tests). */
    void drainPendingSync() {
        drainPendingSync(TimeUnit.SECONDS.toNanos(5));
    }

    /** Drops remaining queued tasks and stops all reader and writer threads within {@code timeoutNanos}. */
    void closeWithin(long timeoutNanos) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        flushDeque.clear();
        while (loadDeque.pollFirst() != null) {
            pendingReadTasks.decrementAndGet();
        }
        long deadline = System.nanoTime() + Math.max(1L, timeoutNanos);
        signalWriter();
        signalAllReaders();
        synchronized (readDrainMonitor) {
            readDrainMonitor.notifyAll();
        }
        joinThreadWithin(writerThread, deadline);
        for (Thread r : readerThreads) {
            joinThreadWithin(r, deadline);
        }
    }

    private static void joinThreadWithin(Thread thread, long deadlineNanos) {
        try {
            long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            thread.join(remMs);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) {
            thread.interrupt();
            try {
                thread.join(100L);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void close() {
        closeWithin(TimeUnit.SECONDS.toNanos(5));
    }

    private void runReaderLoop() {
        while (!closed.get()) {
            Runnable next = loadDeque.pollFirst();
            if (next != null) {
                try {
                    next.run();
                } catch (Throwable t) {
                    LOGGER.warn("VoxelC async .vclod read task failed: {}", t.toString());
                } finally {
                    if (pendingReadTasks.decrementAndGet() <= 0) {
                        synchronized (readDrainMonitor) {
                            readDrainMonitor.notifyAll();
                        }
                    }
                }
                continue;
            }
            if (closed.get()) {
                return;
            }
            readSignalLock.lock();
            try {
                if (loadDeque.isEmpty() && !closed.get()) {
                    hasReadWork.await(50L, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException _) {
                if (closed.get()) {
                    return;
                }
            } finally {
                readSignalLock.unlock();
            }
        }
    }

    private void runWriterLoop() {
        while (!closed.get()) {
            Runnable next = flushDeque.pollFirst();
            if (next != null) {
                try {
                    next.run();
                } catch (Throwable t) {
                    LOGGER.warn("VoxelC async .vclod write task failed: {}", t.toString());
                }
                continue;
            }
            if (closed.get()) {
                return;
            }
            writeSignalLock.lock();
            try {
                if (flushDeque.isEmpty() && !closed.get()) {
                    hasWriteWork.await(50L, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException _) {
                if (closed.get()) {
                    return;
                }
            } finally {
                writeSignalLock.unlock();
            }
        }
    }
}
