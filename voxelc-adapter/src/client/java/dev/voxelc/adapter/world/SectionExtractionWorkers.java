package dev.voxelc.adapter.world;

import dev.voxelc.core.streaming.SectionSourceKind;
import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import java.util.AbstractQueue;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Unified bounded priority daemon executor ({@code voxelc-mesher-1..N}, capped at {@code
 * clamp(P_phys - 3, 1, 4)}) serving {@code edit > visible > horizon > codec} lanes with shared
 * monotonic-sequence extraction/packing for {@link TerrainCoordinator}.
 */
final class SectionExtractionWorkers {

    static final int LANE_EDIT = 0;
    static final int LANE_VISIBLE = 1;
    static final int LANE_HORIZON = 2;
    static final int LANE_CODEC = 3;

    static final class PrioritizedTask implements Runnable, Comparable<PrioritizedTask> {
        final int lane;
        final long order;
        final Runnable body;

        PrioritizedTask(int lane, long order, Runnable body) {
            this.lane = lane;
            this.order = order;
            this.body = body;
        }

        @Override
        public void run() {
            body.run();
        }

        @Override
        public int compareTo(PrioritizedTask other) {
            int cmp = Integer.compare(this.lane, other.lane);
            return cmp != 0 ? cmp : Long.compare(this.order, other.order);
        }
    }

    /**
     * Lock-free 4-lane priority {@link BlockingQueue} eliminating {@code PriorityBlockingQueue}'s
     * single {@code ReentrantLock} so the Render Thread can never block on an OS-preempted worker.
     */
    static final class LockFreeLaneQueue extends AbstractQueue<Runnable>
            implements BlockingQueue<Runnable> {
        private static final int LANE_COUNT = 4;

        @SuppressWarnings("unchecked")
        private final ConcurrentLinkedQueue<Runnable>[] lanes =
                new ConcurrentLinkedQueue[LANE_COUNT];

        private final Semaphore permits = new Semaphore(0);
        private final AtomicInteger size = new AtomicInteger(0);

        LockFreeLaneQueue() {
            for (int i = 0; i < LANE_COUNT; i++) {
                lanes[i] = new ConcurrentLinkedQueue<>();
            }
        }

        private static int laneOf(Runnable r) {
            if (r instanceof PrioritizedTask pt) {
                return Math.clamp(pt.lane, 0, LANE_COUNT - 1);
            }
            return LANE_VISIBLE;
        }

        private Runnable pollHighestLane() {
            for (int i = 0; i < LANE_COUNT; i++) {
                Runnable r = lanes[i].poll();
                if (r != null) {
                    size.decrementAndGet();
                    return r;
                }
            }
            return null;
        }

        @Override
        public boolean offer(Runnable r) {
            Objects.requireNonNull(r, "task");
            lanes[laneOf(r)].offer(r);
            size.incrementAndGet();
            permits.release();
            return true;
        }

        @Override
        public void put(Runnable r) {
            offer(r);
        }

        @Override
        public boolean offer(Runnable r, long timeout, TimeUnit unit) {
            return offer(r);
        }

        @Override
        public Runnable take() throws InterruptedException {
            while (true) {
                permits.acquire();
                Runnable r = pollHighestLane();
                if (r != null) {
                    return r;
                }
            }
        }

        @Override
        public Runnable poll(long timeout, TimeUnit unit) throws InterruptedException {
            if (!permits.tryAcquire(timeout, unit)) {
                return null;
            }
            return pollHighestLane();
        }

        @Override
        public Runnable poll() {
            if (!permits.tryAcquire()) {
                return null;
            }
            return pollHighestLane();
        }

        @Override
        public Runnable peek() {
            for (int i = 0; i < LANE_COUNT; i++) {
                Runnable r = lanes[i].peek();
                if (r != null) {
                    return r;
                }
            }
            return null;
        }

        @Override
        public int remainingCapacity() {
            return Integer.MAX_VALUE;
        }

        @Override
        public int drainTo(Collection<? super Runnable> c) {
            return drainTo(c, Integer.MAX_VALUE);
        }

        @Override
        public int drainTo(Collection<? super Runnable> c, int maxElements) {
            Objects.requireNonNull(c, "collection");
            if (c == this) {
                throw new IllegalArgumentException("Cannot drain queue into itself");
            }
            int drained = 0;
            while (drained < maxElements && permits.tryAcquire()) {
                Runnable r = pollHighestLane();
                if (r != null) {
                    c.add(r);
                    drained++;
                }
            }
            return drained;
        }

        @Override
        public int size() {
            return Math.max(0, size.get());
        }

        @Override
        public Iterator<Runnable> iterator() {
            List<Runnable> snap = new ArrayList<>();
            for (int i = 0; i < LANE_COUNT; i++) {
                snap.addAll(lanes[i]);
            }
            return snap.iterator();
        }
    }

    private final ThreadPoolExecutor unifiedPool;
    private final ThreadPoolExecutor dedicatedCodecPool;
    private final int totalWorkerThreads;
    private final int maxInFlight;
    private final AtomicInteger inFlightCount = new AtomicInteger(0);
    private final AtomicInteger priorityInFlightCount = new AtomicInteger(0);
    private final AtomicInteger queuedCodecCount = new AtomicInteger(0);
    private final AtomicLong submitOrder = new AtomicLong(0L);

    SectionExtractionWorkers(int totalWorkerThreads, int maxBackgroundInFlight) {
        this.totalWorkerThreads = Math.max(1, totalWorkerThreads);
        this.maxInFlight = Math.max(1, maxBackgroundInFlight);
        AtomicInteger threadIndex = new AtomicInteger(1);
        this.unifiedPool =
                new ThreadPoolExecutor(
                        this.totalWorkerThreads,
                        this.totalWorkerThreads,
                        5L,
                        TimeUnit.SECONDS,
                        new LockFreeLaneQueue(),
                        runnable -> {
                            Thread thread =
                                    new Thread(
                                            runnable,
                                            "voxelc-mesher-" + threadIndex.getAndIncrement());
                            thread.setDaemon(true);
                            thread.setPriority(
                                    Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
                            return thread;
                        });
        this.unifiedPool.allowCoreThreadTimeOut(true);
        // When running with >= 2 mesher workers, dedicate clamp(workers / 2, 2, 3) low-priority
        // daemon
        // threads to LANE_CODEC live LOD 1 archiving so unbaked RD=16 + C2ME flight never falls
        // behind!
        // Single-worker test coordinators keep LANE_CODEC on unifiedPool for deterministic priority
        // ordering.
        if (this.totalWorkerThreads > 1) {
            int codecThreads = computeDedicatedArchiverThreadCount(this.totalWorkerThreads);
            AtomicInteger codecThreadIndex = new AtomicInteger(1);
            this.dedicatedCodecPool =
                    new ThreadPoolExecutor(
                            codecThreads,
                            codecThreads,
                            5L,
                            TimeUnit.SECONDS,
                            new LinkedBlockingQueue<>(),
                            runnable -> {
                                Thread thread =
                                        new Thread(
                                                runnable,
                                                "voxelc-lod1-archiver-"
                                                        + codecThreadIndex.getAndIncrement());
                                thread.setDaemon(true);
                                thread.setPriority(
                                        Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
                                return thread;
                            });
            this.dedicatedCodecPool.allowCoreThreadTimeOut(true);
        } else {
            this.dedicatedCodecPool = null;
        }
    }

    static int computeDedicatedArchiverThreadCount(int workerThreads) {
        return workerThreads > 1 ? Math.clamp(workerThreads / 2, 2, 3) : 0;
    }

    int dedicatedArchiverThreadCount() {
        return dedicatedCodecPool != null ? dedicatedCodecPool.getMaximumPoolSize() : 0;
    }

    int totalWorkerThreads() {
        return totalWorkerThreads;
    }

    int maxInFlight() {
        return maxInFlight;
    }

    int backgroundInFlightCount() {
        return inFlightCount.get();
    }

    int totalInFlightCount() {
        return inFlightCount.get() + priorityInFlightCount.get();
    }

    int queuedCodecCount() {
        return queuedCodecCount.get();
    }

    boolean trySubmitCodecTask(
            long capturedEpoch,
            int maxQueued,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            Runnable body,
            Runnable onDrop) {
        if (closed.getAsBoolean() || capturedEpoch != worldEpoch.getAsLong()) {
            runQuietly(onDrop);
            return false;
        }
        while (true) {
            int cur = queuedCodecCount.get();
            if (cur >= maxQueued) {
                runQuietly(onDrop);
                return false;
            }
            if (queuedCodecCount.compareAndSet(cur, cur + 1)) {
                break;
            }
        }
        Runnable guarded =
                new CodecGuardTask(
                        capturedEpoch, worldEpoch, closed, body, onDrop, queuedCodecCount);
        try {
            if (dedicatedCodecPool != null) {
                dedicatedCodecPool.execute(guarded);
            } else {
                unifiedPool.execute(
                        new PrioritizedTask(LANE_CODEC, submitOrder.incrementAndGet(), guarded));
            }
            return true;
        } catch (RejectedExecutionException _) {
            queuedCodecCount.decrementAndGet();
            runQuietly(onDrop);
            return false;
        }
    }

    private static final class CodecGuardTask implements Runnable, AutoCloseable {
        private final long capturedEpoch;
        private final LongSupplier worldEpoch;
        private final BooleanSupplier closed;
        private final Runnable body;
        private final Runnable onDrop;
        private final AtomicInteger queuedCounter;
        private final AtomicBoolean settled = new AtomicBoolean(false);

        CodecGuardTask(
                long capturedEpoch,
                LongSupplier worldEpoch,
                BooleanSupplier closed,
                Runnable body,
                Runnable onDrop,
                AtomicInteger queuedCounter) {
            this.capturedEpoch = capturedEpoch;
            this.worldEpoch = worldEpoch;
            this.closed = closed;
            this.body = body;
            this.onDrop = onDrop;
            this.queuedCounter = queuedCounter;
        }

        @Override
        public void run() {
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            try {
                if (closed.getAsBoolean() || capturedEpoch != worldEpoch.getAsLong()) {
                    runQuietly(onDrop);
                } else {
                    body.run();
                }
            } finally {
                queuedCounter.decrementAndGet();
            }
        }

        @Override
        public void close() {
            if (settled.compareAndSet(false, true)) {
                queuedCounter.decrementAndGet();
                runQuietly(onDrop);
            }
        }
    }

    private static void runQuietly(Runnable r) {
        if (r != null) {
            try {
                r.run();
            } catch (Exception _) {
                // Best-effort drop release
            }
        }
    }

    boolean tryAcquireBackgroundSlot() {
        while (true) {
            int current = inFlightCount.get();
            if (current >= maxInFlight) {
                return false;
            }
            if (inFlightCount.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    void releaseBackgroundSlot() {
        inFlightCount.decrementAndGet();
    }

    void runSyncExtractAndPackTracked(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            Supplier<SubchunkExtractor.ExtractedSection> task,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues) {
        executeIfCurrent(
                sectionX,
                sectionY,
                sectionZ,
                capturedEpoch,
                capturedSeq,
                compileStartNanos,
                SectionSourceKind.LIVE_WORLD,
                false,
                () -> {
                    SubchunkExtractor.ExtractedSection extracted = task.get();
                    return extracted != null
                            ? SectionPayloadPacker.packDirect(
                                    extracted.snapshot(), extracted.stream1().quads(), true)
                            : null;
                },
                worldEpoch,
                closed,
                uploadQueues,
                null,
                uploadQueues::addSyncUpload);
    }

    void runSyncPackedTracked(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            Supplier<PackedSectionPayload> packedTask,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues) {
        executeIfCurrent(
                sectionX,
                sectionY,
                sectionZ,
                capturedEpoch,
                capturedSeq,
                compileStartNanos,
                SectionSourceKind.LIVE_WORLD,
                false,
                packedTask,
                worldEpoch,
                closed,
                uploadQueues,
                null,
                uploadQueues::addSyncUpload);
    }

    void submitPrioritySection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            SectionSourceKind sourceKind,
            Supplier<SubchunkExtractor.ExtractedSection> task,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue) {
        submitPriorityPackedSection(
                sectionX,
                sectionY,
                sectionZ,
                capturedEpoch,
                capturedSeq,
                compileStartNanos,
                sourceKind,
                wrapExtractAndPack(task),
                worldEpoch,
                closed,
                uploadQueues,
                priorityQueue);
    }

    void submitBackgroundSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            SectionSourceKind sourceKind,
            Supplier<SubchunkExtractor.ExtractedSection> task,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue,
            Runnable onCompletePump) {
        submitBackgroundPackedSection(
                sectionX,
                sectionY,
                sectionZ,
                capturedEpoch,
                capturedSeq,
                compileStartNanos,
                sourceKind,
                wrapExtractAndPack(task),
                worldEpoch,
                closed,
                uploadQueues,
                priorityQueue,
                onCompletePump);
    }

    private static Supplier<PackedSectionPayload> wrapExtractAndPack(
            Supplier<SubchunkExtractor.ExtractedSection> task) {
        return new PackClosingSupplier(task);
    }

    private static final class PackClosingSupplier
            implements Supplier<PackedSectionPayload>, AutoCloseable {
        private final Supplier<SubchunkExtractor.ExtractedSection> task;

        PackClosingSupplier(Supplier<SubchunkExtractor.ExtractedSection> task) {
            this.task = task;
        }

        @Override
        public PackedSectionPayload get() {
            try {
                SubchunkExtractor.ExtractedSection extracted = task.get();
                return extracted != null
                        ? SectionPayloadPacker.packDirect(
                                extracted.snapshot(), extracted.stream1().quads(), true)
                        : null;
            } finally {
                close();
            }
        }

        @Override
        public void close() {
            closeQuietly(task);
        }
    }

    private static void closeQuietly(Object candidate) {
        if (candidate instanceof AutoCloseable c) {
            try {
                c.close();
            } catch (Exception _) {
                // Best-effort drop release
            }
        }
    }

    void submitPriorityPackedSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            SectionSourceKind sourceKind,
            Supplier<PackedSectionPayload> packedTask,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue) {
        uploadQueues.incrementTracked(
                capturedEpoch,
                new TerrainCoordinator.SectionCoordKey(sectionX, sectionY, sectionZ));
        uploadQueues.incrementEpochInFlight(capturedEpoch);
        priorityInFlightCount.incrementAndGet();
        unifiedPool.execute(
                new PrioritizedTask(
                        LANE_EDIT,
                        submitOrder.incrementAndGet(),
                        () -> {
                            try {
                                executeIfCurrent(
                                        sectionX,
                                        sectionY,
                                        sectionZ,
                                        capturedEpoch,
                                        capturedSeq,
                                        compileStartNanos,
                                        sourceKind,
                                        true,
                                        packedTask,
                                        worldEpoch,
                                        closed,
                                        uploadQueues,
                                        priorityQueue,
                                        uploadQueues::addPriorityUpload);
                            } finally {
                                uploadQueues.decrementEpochInFlight(capturedEpoch);
                                priorityInFlightCount.decrementAndGet();
                            }
                        }));
    }

    void submitBackgroundPackedSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            SectionSourceKind sourceKind,
            Supplier<PackedSectionPayload> packedTask,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue,
            Runnable onCompletePump) {
        submitBackgroundPackedSection(
                LANE_VISIBLE,
                sectionX,
                sectionY,
                sectionZ,
                capturedEpoch,
                capturedSeq,
                compileStartNanos,
                sourceKind,
                packedTask,
                worldEpoch,
                closed,
                uploadQueues,
                priorityQueue,
                onCompletePump);
    }

    void submitBackgroundPackedSection(
            int lane,
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            SectionSourceKind sourceKind,
            Supplier<PackedSectionPayload> packedTask,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue,
            Runnable onCompletePump) {
        uploadQueues.incrementTracked(
                capturedEpoch,
                new TerrainCoordinator.SectionCoordKey(sectionX, sectionY, sectionZ));
        uploadQueues.incrementEpochInFlight(capturedEpoch);
        unifiedPool.execute(
                new PrioritizedTask(
                        lane,
                        submitOrder.incrementAndGet(),
                        () -> {
                            try {
                                executeIfCurrent(
                                        sectionX,
                                        sectionY,
                                        sectionZ,
                                        capturedEpoch,
                                        capturedSeq,
                                        compileStartNanos,
                                        sourceKind,
                                        true,
                                        packedTask,
                                        worldEpoch,
                                        closed,
                                        uploadQueues,
                                        priorityQueue,
                                        uploadQueues::addBackgroundUpload);
                            } finally {
                                uploadQueues.decrementEpochInFlight(capturedEpoch);
                                inFlightCount.decrementAndGet();
                                onCompletePump.run();
                            }
                        }));
    }

    void shutdownNow() {
        for (Runnable r : unifiedPool.shutdownNow()) {
            if (r instanceof PrioritizedTask pt) {
                closeQuietly(pt.body);
            } else {
                closeQuietly(r);
            }
        }
        if (dedicatedCodecPool != null) {
            for (Runnable r : dedicatedCodecPool.shutdownNow()) {
                closeQuietly(r);
            }
        }
    }

    private static void executeIfCurrent(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            SectionSourceKind sourceKind,
            boolean checkStaleDistance,
            Supplier<PackedSectionPayload> packedTask,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue,
            Consumer<TerrainCoordinator.CompletedSection> uploadSink) {
        TerrainCoordinator.SectionCoordKey key =
                new TerrainCoordinator.SectionCoordKey(sectionX, sectionY, sectionZ);
        boolean queuedForUpload = false;
        try {
            if (capturedEpoch != worldEpoch.getAsLong()
                    || closed.getAsBoolean()
                    || !uploadQueues.isCurrentSectionSeq(capturedEpoch, key, capturedSeq)
                    || (checkStaleDistance
                            && priorityQueue != null
                            && priorityQueue.isStaleSection(sectionX, sectionZ))) {
                return;
            }
            PackedSectionPayload packed = packedTask.get();
            if (packed == null
                    || capturedEpoch != worldEpoch.getAsLong()
                    || closed.getAsBoolean()
                    || !uploadQueues.isCurrentSectionSeq(capturedEpoch, key, capturedSeq)) {
                return;
            }
            uploadSink.accept(
                    new TerrainCoordinator.CompletedSection(
                            sectionX,
                            sectionY,
                            sectionZ,
                            capturedEpoch,
                            capturedSeq,
                            compileStartNanos,
                            sourceKind,
                            null,
                            packed));
            queuedForUpload = true;
        } finally {
            closeQuietly(packedTask);
            if (!queuedForUpload) {
                uploadQueues.decrementTracked(capturedEpoch, sectionX, sectionY, sectionZ);
                if (capturedEpoch == worldEpoch.getAsLong() && !closed.getAsBoolean()) {
                    uploadQueues.notifySectionDropped(sectionX, sectionY, sectionZ);
                }
            }
        }
    }
}
