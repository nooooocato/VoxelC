package dev.voxelc.lod.storage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Three-pool daemon I/O executor for {@link VclodRegionDiskCache}:
 *
 * <ul>
 *   <li><b>1 single writer thread</b> ({@code FlushDeque}): owns strictly lightweight FFM append
 *       {@code memcpy}, inbox adoption, segment compaction, and quiesced segment unmapping.
 *   <li><b>1..2 parallel rollup/LZ4 encode threads</b> ({@code EncodeDeque}): runs CPU-bound RMW
 *       merging, {@code LOD 1 -> 2 -> 3 -> 4} rollup, and LZ4-fast compression concurrently off the
 *       single writer thread, handing pre-encoded bytes to the writer.
 *   <li><b>1..2 lock-free read-only decoder threads</b> (bounded dynamic-priority read queue):
 *       re-evaluates priority against the live camera/look-ahead anchor at dequeue time ({@code
 *       priorityTier} ascending, then Euclidean distance to anchor ascending) and drops
 *       stale/out-of-horizon requests immediately on sharp turns or high-speed flight.
 * </ul>
 */
public final class VclodAsyncIoWorker implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");
    private static final AtomicInteger WORKER_COUNTER = new AtomicInteger();

    /**
     * Hard cap on queued async read tasks (~512 pages/regions) to bound memory under flight bursts.
     */
    public static final int MAX_QUEUED_READS = 512;

    /**
     * Three-band reader priority tiers: Urgent near-camera (0) > Visible Horizon LOD4..1 (1..4) >
     * Corridor Prefetch (5).
     */
    public static final int BAND_URGENT = 0;

    public static final int BAND_HORIZON_LOD4 = 1;
    public static final int BAND_HORIZON_LOD3 = 2;
    public static final int BAND_HORIZON_LOD2 = 3;
    public static final int BAND_HORIZON_LOD1 = 4;
    public static final int BAND_SPECULATIVE_PREFETCH = 5;

    private static final class PrioritizedReadTask {
        final int priorityTier;
        final boolean hasSpatialCoord;
        final int targetChunkX;
        final int targetChunkZ;
        final long seq;
        final BooleanSupplier staleCheck;
        final Runnable task;
        final Runnable onDroppedOrExpired;

        PrioritizedReadTask(
                int priorityTier,
                boolean hasSpatialCoord,
                int targetChunkX,
                int targetChunkZ,
                long seq,
                BooleanSupplier staleCheck,
                Runnable task,
                Runnable onDroppedOrExpired) {
            this.priorityTier = priorityTier;
            this.hasSpatialCoord = hasSpatialCoord;
            this.targetChunkX = targetChunkX;
            this.targetChunkZ = targetChunkZ;
            this.seq = seq;
            this.staleCheck = staleCheck;
            this.task = task;
            this.onDroppedOrExpired = onDroppedOrExpired;
        }
    }

    private final ArrayList<PrioritizedReadTask> readQueue = new ArrayList<>(64);
    private final ConcurrentLinkedDeque<Runnable> encodeDeque = new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedDeque<Runnable> flushDeque = new ConcurrentLinkedDeque<>();
    private final ReentrantLock readSignalLock = new ReentrantLock();
    private final Condition hasReadWork = readSignalLock.newCondition();
    private final ReentrantLock encodeSignalLock = new ReentrantLock();
    private final Condition hasEncodeWork = encodeSignalLock.newCondition();
    private final ReentrantLock writeSignalLock = new ReentrantLock();
    private final Condition hasWriteWork = writeSignalLock.newCondition();
    private final Object readDrainMonitor = new Object();
    private final Object encodeDrainMonitor = new Object();
    private final AtomicInteger pendingReadTasks = new AtomicInteger(0);
    private final AtomicInteger pendingEncodeTasks = new AtomicInteger(0);
    private final AtomicLong readSeqGen = new AtomicLong(0L);
    private final AtomicLong droppedStaleReads = new AtomicLong(0L);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile long closeDeadlineNanos;
    private final Thread writerThread;
    private final Thread[] encodeThreads;
    private final Thread[] readerThreads;

    private volatile int camChunkX;
    private volatile int camChunkZ;
    private volatile int anchorChunkX;
    private volatile int anchorChunkZ;
    private volatile int maxReadRadiusChunks;
    private volatile int urgentNearRadiusChunks;

    public VclodAsyncIoWorker() {
        this(defaultReaderThreadCount());
    }

    public VclodAsyncIoWorker(int readerThreadCount) {
        int id = WORKER_COUNTER.incrementAndGet();
        int readers = Math.clamp(readerThreadCount, 1, 4);
        int readPrio = Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1);
        int bgPrio = Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2);

        this.writerThread = new Thread(this::runWriterLoop, "voxelc-vclod-write-" + id);
        this.writerThread.setDaemon(true);
        this.writerThread.setPriority(bgPrio);
        this.writerThread.start();

        int encoders = Math.clamp(defaultReaderThreadCount(), 1, 2);
        this.encodeThreads = new Thread[encoders];
        for (int i = 0; i < encoders; i++) {
            Thread t = new Thread(this::runEncodeLoop, "voxelc-vclod-encode-" + id + "-" + i);
            t.setDaemon(true);
            t.setPriority(bgPrio);
            t.start();
            this.encodeThreads[i] = t;
        }

        this.readerThreads = new Thread[readers];
        for (int i = 0; i < readers; i++) {
            Thread t = new Thread(this::runReaderLoop, "voxelc-vclod-read-" + id + "-" + i);
            t.setDaemon(true);
            t.setPriority(readPrio);
            t.start();
            this.readerThreads[i] = t;
        }
    }

    static int defaultReaderThreadCount() {
        return Math.clamp(Runtime.getRuntime().availableProcessors() / 4, 1, 2);
    }

    public int readerThreadCount() {
        return readerThreads.length;
    }

    public long droppedStaleReads() {
        return droppedStaleReads.get();
    }

    /**
     * Updates the live camera and velocity look-ahead anchor used to prioritize & expire queued
     * reads.
     */
    public void updateReadAnchor(
            int camChunkX,
            int camChunkZ,
            int anchorChunkX,
            int anchorChunkZ,
            int maxReadRadiusChunks) {
        updateReadAnchor(camChunkX, camChunkZ, anchorChunkX, anchorChunkZ, maxReadRadiusChunks, 0);
    }

    /**
     * Updates the live camera, look-ahead anchor, expiration radius, and urgent near-camera radius
     * within which visible {@code LOD 1..4} horizon reads dynamically promote to {@link
     * #BAND_URGENT}.
     */
    public void updateReadAnchor(
            int camChunkX,
            int camChunkZ,
            int anchorChunkX,
            int anchorChunkZ,
            int maxReadRadiusChunks,
            int urgentNearRadiusChunks) {
        this.camChunkX = camChunkX;
        this.camChunkZ = camChunkZ;
        this.anchorChunkX = anchorChunkX;
        this.anchorChunkZ = anchorChunkZ;
        this.maxReadRadiusChunks = Math.max(0, maxReadRadiusChunks);
        this.urgentNearRadiusChunks = Math.max(0, urgentNearRadiusChunks);
    }

    public int queuedReadCount() {
        return pendingReadTasks.get();
    }

    /** Submits a top-priority non-expiring read task onto the concurrent reader pool. */
    public boolean submitLoad(Runnable task) {
        Objects.requireNonNull(task, "task");
        return submitReadInternal(0, false, 0, 0, null, task, null);
    }

    /**
     * Submits a spatially prioritized read task onto the concurrent reader pool.
     *
     * @param priorityTier lower executes first ({@code 1=LOD4, 2=LOD3, 3=LOD2, 4=LOD1})
     * @param targetChunkX target page/region center chunk X
     * @param targetChunkZ target page/region center chunk Z
     * @param staleCheck optional fast predicate returning {@code true} if the task is no longer
     *     needed
     * @param task read-only decode task
     * @param onDroppedOrExpired cleanup callback invoked if evicted/expired/closed before running
     */
    public boolean submitPrioritizedLoad(
            int priorityTier,
            int targetChunkX,
            int targetChunkZ,
            BooleanSupplier staleCheck,
            Runnable task,
            Runnable onDroppedOrExpired) {
        Objects.requireNonNull(task, "task");
        return submitReadInternal(
                priorityTier,
                true,
                targetChunkX,
                targetChunkZ,
                staleCheck,
                task,
                onDroppedOrExpired);
    }

    private boolean submitReadInternal(
            int priorityTier,
            boolean hasSpatialCoord,
            int targetChunkX,
            int targetChunkZ,
            BooleanSupplier staleCheck,
            Runnable task,
            Runnable onDroppedOrExpired) {
        if (closed.get()) {
            return false;
        }
        PrioritizedReadTask entry =
                new PrioritizedReadTask(
                        priorityTier,
                        hasSpatialCoord,
                        targetChunkX,
                        targetChunkZ,
                        readSeqGen.incrementAndGet(),
                        staleCheck,
                        task,
                        onDroppedOrExpired);
        PrioritizedReadTask evicted = null;
        readSignalLock.lock();
        try {
            if (closed.get()) {
                return false;
            }
            if (readQueue.size() >= MAX_QUEUED_READS) {
                int worstIdx =
                        findWorstQueuedIndex(
                                camChunkX,
                                camChunkZ,
                                anchorChunkX,
                                anchorChunkZ,
                                urgentNearRadiusChunks);
                if (worstIdx >= 0
                        && isHigherPriority(
                                entry,
                                readQueue.get(worstIdx),
                                camChunkX,
                                camChunkZ,
                                anchorChunkX,
                                anchorChunkZ,
                                urgentNearRadiusChunks)) {
                    evicted = readQueue.set(worstIdx, entry);
                    pendingReadTasks.incrementAndGet();
                    hasReadWork.signal();
                } else {
                    droppedStaleReads.incrementAndGet();
                    return false;
                }
            } else {
                pendingReadTasks.incrementAndGet();
                readQueue.add(entry);
                hasReadWork.signal();
            }
        } finally {
            readSignalLock.unlock();
        }
        if (evicted != null) {
            droppedStaleReads.incrementAndGet();
            completeDroppedRead(evicted);
        }
        return true;
    }

    /**
     * Submits a CPU-bound rollup/LZ4 pre-encode task onto the parallel encode pool (off the single
     * writer).
     */
    public boolean submitEncode(Runnable task) {
        Objects.requireNonNull(task, "task");
        if (closed.get()) {
            return false;
        }
        pendingEncodeTasks.incrementAndGet();
        encodeDeque.addLast(task);
        signalEncoders();
        return true;
    }

    /** Submits a write/rollup/compaction/inbox task onto the single writer thread. */
    public boolean submitFlush(Runnable task) {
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
        return pendingReadTasks.get() > 0;
    }

    private void signalAllReaders() {
        readSignalLock.lock();
        try {
            hasReadWork.signalAll();
        } finally {
            readSignalLock.unlock();
        }
    }

    private void signalEncoders() {
        encodeSignalLock.lock();
        try {
            hasEncodeWork.signal();
        } finally {
            encodeSignalLock.unlock();
        }
    }

    private void signalAllEncoders() {
        encodeSignalLock.lock();
        try {
            hasEncodeWork.signalAll();
        } finally {
            encodeSignalLock.unlock();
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
        for (Thread e : encodeThreads) {
            if (current == e) {
                return true;
            }
        }
        for (Thread r : readerThreads) {
            if (current == r) {
                return true;
            }
        }
        return false;
    }

    /**
     * Waits until all tasks currently queued/in-flight across read, encode, and write pools finish.
     */
    public boolean drainPendingSync(long timeoutNanos) {
        if (isWorkerThread(Thread.currentThread())) {
            return true;
        }
        long deadline = System.nanoTime() + Math.max(1L, timeoutNanos);
        for (int round = 0; round < 4; round++) {
            if (!awaitPendingReadsZero(deadline) || !awaitPendingEncodesZero(deadline)) {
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
            if (pendingReadTasks.get() == 0 && pendingEncodeTasks.get() == 0) {
                return true;
            }
        }
        return awaitPendingReadsZero(deadline) && awaitPendingEncodesZero(deadline);
    }

    private boolean awaitPendingEncodesZero(long deadlineNanos) {
        synchronized (encodeDrainMonitor) {
            while (pendingEncodeTasks.get() > 0 && !closed.get()) {
                long remNs = deadlineNanos - System.nanoTime();
                if (remNs <= 0L) {
                    return false;
                }
                long waitMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remNs));
                try {
                    encodeDrainMonitor.wait(Math.min(waitMs, 50L));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return pendingEncodeTasks.get() == 0 || closed.get();
        }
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
    public void drainPendingSync() {
        drainPendingSync(TimeUnit.SECONDS.toNanos(5));
    }

    /**
     * Cooperatively drops unencoded encode/read tasks, lets already-queued lightweight FFM writer
     * tasks drain within {@code timeoutNanos}, and joins all worker threads without calling {@link
     * Thread#interrupt()}.
     */
    void closeWithin(long timeoutNanos) {
        long deadline = System.nanoTime() + Math.max(1L, timeoutNanos);
        this.closeDeadlineNanos = deadline;
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        while (encodeDeque.pollFirst() != null) {
            pendingEncodeTasks.decrementAndGet();
        }
        List<PrioritizedReadTask> dropped = null;
        readSignalLock.lock();
        try {
            if (!readQueue.isEmpty()) {
                dropped = new ArrayList<>(readQueue);
                readQueue.clear();
            }
            hasReadWork.signalAll();
        } finally {
            readSignalLock.unlock();
        }
        if (dropped != null) {
            for (PrioritizedReadTask item : dropped) {
                completeDroppedRead(item);
            }
        }
        signalWriter();
        signalAllEncoders();
        signalAllReaders();
        synchronized (readDrainMonitor) {
            readDrainMonitor.notifyAll();
        }
        synchronized (encodeDrainMonitor) {
            encodeDrainMonitor.notifyAll();
        }
        joinThreadWithin(writerThread, deadline);
        flushDeque.clear();
        for (Thread e : encodeThreads) {
            joinThreadWithin(e, deadline);
        }
        for (Thread r : readerThreads) {
            joinThreadWithin(r, deadline);
        }
    }

    private void completeDroppedRead(PrioritizedReadTask item) {
        try {
            if (item.onDroppedOrExpired != null) {
                item.onDroppedOrExpired.run();
            }
        } catch (Throwable t) {
            LOGGER.warn("VoxelC async .vclod read drop cleanup failed: {}", t.toString());
        } finally {
            decrementPendingReads();
        }
    }

    private void decrementPendingReads() {
        if (pendingReadTasks.decrementAndGet() <= 0) {
            synchronized (readDrainMonitor) {
                readDrainMonitor.notifyAll();
            }
        }
    }

    private static void joinThreadWithin(Thread thread, long deadlineNanos) {
        long remNs = deadlineNanos - System.nanoTime();
        if (remNs <= 0L || !thread.isAlive()) {
            return;
        }
        try {
            thread.join(Duration.ofNanos(remNs));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        closeWithin(TimeUnit.SECONDS.toNanos(5));
    }

    private PrioritizedReadTask pollNextReadTask() throws InterruptedException {
        List<PrioritizedReadTask> expired = null;
        PrioritizedReadTask best = null;
        readSignalLock.lock();
        try {
            while (!closed.get()) {
                if (readQueue.isEmpty()) {
                    hasReadWork.await(50L, TimeUnit.MILLISECONDS);
                    continue;
                }
                int cx = this.camChunkX;
                int cz = this.camChunkZ;
                int ax = this.anchorChunkX;
                int az = this.anchorChunkZ;
                int maxR = this.maxReadRadiusChunks;
                int urgentR = this.urgentNearRadiusChunks;

                int bestIdx = -1;
                PrioritizedReadTask bestCand = null;
                int i = 0;
                while (i < readQueue.size()) {
                    PrioritizedReadTask cand = readQueue.get(i);
                    if (isExpired(cand, cx, cz, ax, az, maxR)) {
                        if (expired == null) {
                            expired = new ArrayList<>(4);
                        }
                        expired.add(swapRemove(readQueue, i));
                        continue;
                    }
                    if (bestCand == null
                            || isHigherPriority(cand, bestCand, cx, cz, ax, az, urgentR)) {
                        bestCand = cand;
                        bestIdx = i;
                    }
                    i++;
                }
                if (bestIdx >= 0) {
                    best = swapRemove(readQueue, bestIdx);
                }
                break;
            }
        } finally {
            readSignalLock.unlock();
        }
        if (expired != null) {
            droppedStaleReads.addAndGet(expired.size());
            for (PrioritizedReadTask exp : expired) {
                completeDroppedRead(exp);
            }
        }
        return best;
    }

    private int findWorstQueuedIndex(int camCx, int camCz, int ax, int az, int urgentR) {
        int worstIdx = -1;
        PrioritizedReadTask worst = null;
        for (int i = 0; i < readQueue.size(); i++) {
            PrioritizedReadTask cand = readQueue.get(i);
            if (worst == null || isHigherPriority(worst, cand, camCx, camCz, ax, az, urgentR)) {
                worst = cand;
                worstIdx = i;
            }
        }
        return worstIdx;
    }

    private static boolean isExpired(
            PrioritizedReadTask cand,
            int camCx,
            int camCz,
            int anchorCx,
            int anchorCz,
            int maxRadiusChunks) {
        if (cand.staleCheck != null && cand.staleCheck.getAsBoolean()) {
            return true;
        }
        if (!cand.hasSpatialCoord || maxRadiusChunks <= 0) {
            return false;
        }
        int distCam =
                Math.max(Math.abs(cand.targetChunkX - camCx), Math.abs(cand.targetChunkZ - camCz));
        int distAnchor =
                Math.max(
                        Math.abs(cand.targetChunkX - anchorCx),
                        Math.abs(cand.targetChunkZ - anchorCz));
        return Math.min(distCam, distAnchor) > maxRadiusChunks;
    }

    private static int effectiveBand(
            PrioritizedReadTask task, int camCx, int camCz, int urgentNearRadiusChunks) {
        int tier = task.priorityTier;
        if (tier <= BAND_URGENT) {
            return BAND_URGENT;
        }
        if (tier <= BAND_HORIZON_LOD1) {
            boolean nearCam =
                    task.hasSpatialCoord
                            && urgentNearRadiusChunks > 0
                            && Math.max(
                                            Math.abs(task.targetChunkX - camCx),
                                            Math.abs(task.targetChunkZ - camCz))
                                    <= urgentNearRadiusChunks;
            // Near-camera tasks preempt outer horizon to protect the L0<->L1 seam, while preserving
            // strict top-down LOD4 > LOD3 > LOD2 > LOD1 skeleton-first ordering inside both zones.
            return nearCam ? tier : (BAND_HORIZON_LOD1 + tier);
        }
        return (BAND_HORIZON_LOD1 << 1) + 1 + (tier - BAND_SPECULATIVE_PREFETCH);
    }

    private static boolean isHigherPriority(
            PrioritizedReadTask a,
            PrioritizedReadTask b,
            int camCx,
            int camCz,
            int ax,
            int az,
            int urgentNearRadiusChunks) {
        int bandA = effectiveBand(a, camCx, camCz, urgentNearRadiusChunks);
        int bandB = effectiveBand(b, camCx, camCz, urgentNearRadiusChunks);
        if (bandA != bandB) {
            return bandA < bandB;
        }
        if (a.hasSpatialCoord && b.hasSpatialCoord) {
            int refX = bandA == BAND_URGENT ? camCx : ax;
            int refZ = bandA == BAND_URGENT ? camCz : az;
            long dxA = (long) a.targetChunkX - refX;
            long dzA = (long) a.targetChunkZ - refZ;
            long dxB = (long) b.targetChunkX - refX;
            long dzB = (long) b.targetChunkZ - refZ;
            long distSqA = dxA * dxA + dzA * dzA;
            long distSqB = dxB * dxB + dzB * dzB;
            if (distSqA != distSqB) {
                return distSqA < distSqB;
            }
        }
        return a.seq < b.seq;
    }

    private static PrioritizedReadTask swapRemove(ArrayList<PrioritizedReadTask> list, int index) {
        int last = list.size() - 1;
        PrioritizedReadTask removed = list.get(index);
        if (index != last) {
            list.set(index, list.get(last));
        }
        list.remove(last);
        return removed;
    }

    private void runReaderLoop() {
        while (!closed.get()) {
            PrioritizedReadTask next;
            try {
                next = pollNextReadTask();
            } catch (InterruptedException _) {
                if (closed.get()) {
                    return;
                }
                continue;
            }
            if (next == null) {
                continue;
            }
            try {
                next.task.run();
            } catch (Throwable t) {
                LOGGER.warn("VoxelC async .vclod read task failed: {}", t.toString());
            } finally {
                decrementPendingReads();
            }
        }
    }

    private void runEncodeLoop() {
        while (!closed.get()) {
            Runnable next = encodeDeque.pollFirst();
            if (next != null) {
                try {
                    next.run();
                } catch (Throwable t) {
                    LOGGER.warn("VoxelC async .vclod encode task failed: {}", t.toString());
                } finally {
                    if (pendingEncodeTasks.decrementAndGet() <= 0) {
                        synchronized (encodeDrainMonitor) {
                            encodeDrainMonitor.notifyAll();
                        }
                    }
                }
                continue;
            }
            if (closed.get()) {
                return;
            }
            encodeSignalLock.lock();
            try {
                if (encodeDeque.isEmpty() && !closed.get()) {
                    hasEncodeWork.await(50L, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException _) {
                if (closed.get()) {
                    return;
                }
            } finally {
                encodeSignalLock.unlock();
            }
        }
    }

    private void runWriterLoop() {
        while (true) {
            boolean isClosing = closed.get();
            if (isClosing && System.nanoTime() >= closeDeadlineNanos) {
                return;
            }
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
