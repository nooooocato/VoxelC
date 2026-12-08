package dev.voxelc.adapter.world;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Dual-lane daemon thread pools ({@code voxelc-mesher-*} and {@code voxelc-priority-mesher-*}) and
 * shared monotonic-sequence extract-and-pack runner for {@link TerrainCoordinator}.
 */
final class SectionExtractionWorkers {

    private final ExecutorService mesherPool;
    private final ExecutorService priorityPool;
    private final int maxInFlight;
    private final AtomicInteger inFlightCount = new AtomicInteger(0);
    private final AtomicInteger priorityInFlightCount = new AtomicInteger(0);

    SectionExtractionWorkers(int backgroundThreads, int priorityThreads) {
        this.maxInFlight = backgroundThreads * 2;
        AtomicInteger threadIndex = new AtomicInteger(1);
        this.mesherPool = Executors.newFixedThreadPool(backgroundThreads, runnable -> {
            Thread thread = new Thread(runnable, "voxelc-mesher-" + threadIndex.getAndIncrement());
            thread.setDaemon(true);
            thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
            return thread;
        });
        AtomicInteger priorityIndex = new AtomicInteger(1);
        this.priorityPool = Executors.newFixedThreadPool(priorityThreads, runnable -> {
            Thread thread = new Thread(runnable, "voxelc-priority-mesher-" + priorityIndex.getAndIncrement());
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY);
            return thread;
        });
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
            SectionUploadQueues uploadQueues
    ) {
        executeAndPackIfCurrent(
                sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, compileStartNanos, false, task,
                worldEpoch, closed, uploadQueues, null, uploadQueues::addSyncUpload);
    }

    void submitPrioritySection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            Supplier<SubchunkExtractor.ExtractedSection> task,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue
    ) {
        uploadQueues.incrementTracked(
                capturedEpoch, new TerrainCoordinator.SectionCoordKey(sectionX, sectionY, sectionZ));
        uploadQueues.incrementEpochInFlight(capturedEpoch);
        priorityInFlightCount.incrementAndGet();
        CompletableFuture.runAsync(() -> {
            try {
                executeAndPackIfCurrent(
                        sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, compileStartNanos, true, task,
                        worldEpoch, closed, uploadQueues, priorityQueue, uploadQueues::addPriorityUpload);
            } finally {
                uploadQueues.decrementEpochInFlight(capturedEpoch);
                priorityInFlightCount.decrementAndGet();
            }
        }, priorityPool);
    }

    void submitBackgroundSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            Supplier<SubchunkExtractor.ExtractedSection> task,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue,
            Runnable onCompletePump
    ) {
        uploadQueues.incrementTracked(
                capturedEpoch, new TerrainCoordinator.SectionCoordKey(sectionX, sectionY, sectionZ));
        uploadQueues.incrementEpochInFlight(capturedEpoch);
        CompletableFuture.runAsync(() -> {
            try {
                executeAndPackIfCurrent(
                        sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, compileStartNanos, true, task,
                        worldEpoch, closed, uploadQueues, priorityQueue, uploadQueues::addBackgroundUpload);
            } finally {
                uploadQueues.decrementEpochInFlight(capturedEpoch);
                inFlightCount.decrementAndGet();
                onCompletePump.run();
            }
        }, mesherPool);
    }

    void submitPriorityPackedSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            Supplier<BackgroundSectionPacker.PackedSectionPayload> packedTask,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue
    ) {
        uploadQueues.incrementTracked(
                capturedEpoch, new TerrainCoordinator.SectionCoordKey(sectionX, sectionY, sectionZ));
        uploadQueues.incrementEpochInFlight(capturedEpoch);
        priorityInFlightCount.incrementAndGet();
        CompletableFuture.runAsync(() -> {
            try {
                executePackedIfCurrent(
                        sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, compileStartNanos, true, packedTask,
                        worldEpoch, closed, uploadQueues, priorityQueue, uploadQueues::addPriorityUpload);
            } finally {
                uploadQueues.decrementEpochInFlight(capturedEpoch);
                priorityInFlightCount.decrementAndGet();
            }
        }, priorityPool);
    }

    void submitBackgroundPackedSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            Supplier<BackgroundSectionPacker.PackedSectionPayload> packedTask,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue,
            Runnable onCompletePump
    ) {
        uploadQueues.incrementTracked(
                capturedEpoch, new TerrainCoordinator.SectionCoordKey(sectionX, sectionY, sectionZ));
        uploadQueues.incrementEpochInFlight(capturedEpoch);
        CompletableFuture.runAsync(() -> {
            try {
                executePackedIfCurrent(
                        sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, compileStartNanos, true, packedTask,
                        worldEpoch, closed, uploadQueues, priorityQueue, uploadQueues::addBackgroundUpload);
            } finally {
                uploadQueues.decrementEpochInFlight(capturedEpoch);
                inFlightCount.decrementAndGet();
                onCompletePump.run();
            }
        }, mesherPool);
    }

    void shutdownNow() {
        mesherPool.shutdownNow();
        priorityPool.shutdownNow();
    }

    private static void executeAndPackIfCurrent(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            boolean checkStaleDistance,
            Supplier<SubchunkExtractor.ExtractedSection> task,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue,
            Consumer<TerrainCoordinator.CompletedSection> uploadSink
    ) {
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
            SubchunkExtractor.ExtractedSection extracted = task.get();
            if (extracted == null
                    || capturedEpoch != worldEpoch.getAsLong()
                    || closed.getAsBoolean()
                    || !uploadQueues.isCurrentSectionSeq(capturedEpoch, key, capturedSeq)) {
                return;
            }
            BackgroundSectionPacker.PackedSectionPayload packed = BackgroundSectionPacker.pack(extracted);
            if (capturedEpoch != worldEpoch.getAsLong()
                    || closed.getAsBoolean()
                    || !uploadQueues.isCurrentSectionSeq(capturedEpoch, key, capturedSeq)) {
                return;
            }
            uploadSink.accept(new TerrainCoordinator.CompletedSection(
                    sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, compileStartNanos, null, packed));
            queuedForUpload = true;
        } finally {
            if (!queuedForUpload) {
                uploadQueues.decrementTracked(capturedEpoch, sectionX, sectionY, sectionZ);
                if (capturedEpoch == worldEpoch.getAsLong() && !closed.getAsBoolean()) {
                    uploadQueues.notifySectionDropped(sectionX, sectionY, sectionZ);
                }
            }
        }
    }

    private static void executePackedIfCurrent(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            long compileStartNanos,
            boolean checkStaleDistance,
            Supplier<BackgroundSectionPacker.PackedSectionPayload> packedTask,
            LongSupplier worldEpoch,
            BooleanSupplier closed,
            SectionUploadQueues uploadQueues,
            CameraSectionPriorityQueue priorityQueue,
            Consumer<TerrainCoordinator.CompletedSection> uploadSink
    ) {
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
            BackgroundSectionPacker.PackedSectionPayload packed = packedTask.get();
            if (packed == null
                    || capturedEpoch != worldEpoch.getAsLong()
                    || closed.getAsBoolean()
                    || !uploadQueues.isCurrentSectionSeq(capturedEpoch, key, capturedSeq)) {
                return;
            }
            uploadSink.accept(new TerrainCoordinator.CompletedSection(
                    sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, compileStartNanos, null, packed));
            queuedForUpload = true;
        } finally {
            if (!queuedForUpload) {
                uploadQueues.decrementTracked(capturedEpoch, sectionX, sectionY, sectionZ);
                if (capturedEpoch == worldEpoch.getAsLong() && !closed.getAsBoolean()) {
                    uploadQueues.notifySectionDropped(sectionX, sectionY, sectionZ);
                }
            }
        }
    }
}
