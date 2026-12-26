package dev.voxelc.adapter.world;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.streaming.SectionSourceKind;
import dev.voxelc.lod.PackedSectionPayload;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Coordinates background chunk-section extraction and meshing with two-lane priority scheduling,
 * camera-distance ordering, epoch invalidation, air-only short-circuiting, and strict backpressure.
 *
 * <p>High-priority live edits (near-camera / already-resident / synchronous player rebuilds) run on
 * a dedicated {@code voxelc-priority-mesher-*} lane and bypass background backpressure so block
 * placement, breaking, and explosions never stall behind distant chunk loading.
 */
public final class TerrainCoordinator implements AutoCloseable {

    /**
     * Computes the unified CPU-hot VoxelC worker budget {@code clamp(P_phys - 3, 1, 4)} (e.g.
     * {@code 3} total threads on a {@code 6C/12T} i7-8700, reserving headroom for MC Render Thread,
     * integrated server, GC, and OS).
     */
    public static int computeUnifiedWorkerThreadCount(int availableProcessors) {
        int physicalCores =
                availableProcessors >= 4
                        ? (availableProcessors / 2)
                        : Math.max(1, availableProcessors);
        return Math.clamp(physicalCores - 3, 1, 4);
    }

    /**
     * Computes conservative default background mesher concurrency slots for backward-compatible
     * callers.
     */
    public static int computeMesherThreadCount(int availableProcessors) {
        int maxTotal = Math.max(1, availableProcessors);
        int defaultTotal = Math.min(ConfigKey.MESHER_THREADS.defaultInt(), maxTotal);
        return Math.max(1, defaultTotal - 1);
    }

    /** Number of default background mesher worker threads. */
    public static final int MESHER_THREAD_COUNT =
            computeMesherThreadCount(Runtime.getRuntime().availableProcessors());

    /** Default number of dedicated priority-lane worker threads. */
    public static final int DEFAULT_PRIORITY_THREAD_COUNT = 1;

    /** Maximum out-of-frustum section jobs accepted per frame (Spec 4.2). */
    public static final int MAX_OUT_OF_FRUSTUM_PER_FRAME = 1;

    /** Maximum concurrent in-flight background meshing jobs ({@code MESHER_THREAD_COUNT * 2}). */
    public static final int MAX_IN_FLIGHT = MESHER_THREAD_COUNT * 2;

    /** Maximum pending completed background uploads queued for GPU staging (count safety cap). */
    public static final int MAX_PENDING_UPLOADS = 128;

    /** Maximum pending completed background upload payload bytes (48 MiB byte watermark). */
    public static final long MAX_PENDING_UPLOAD_BYTES = 48L * 1024L * 1024L;

    /**
     * Hard cap on queued {@code LANE_CODEC} live {@code LOD 1} archive tasks (~360 chunks headroom
     * under fast flight).
     */
    public static final int MAX_QUEUED_CODEC_TASKS = 4096;

    /**
     * Dedicated burst ceiling for last-chance unloading-chunk {@code LANE_CODEC} archival before MC
     * drops the chunk.
     */
    public static final int MAX_UNLOAD_CODEC_TASKS = MAX_QUEUED_CODEC_TASKS * 2;

    /**
     * Section extraction result queued for GPU upload.
     *
     * @param sectionX world section X
     * @param sectionY world section Y
     * @param sectionZ world section Z
     * @param epoch {@code worldEpoch} at submission time
     * @param seq per-section monotonic sequence number for stale-worker deduplication
     * @param compileStartNanos captured Vanilla compile start timestamp ({@code Util.getNanos()})
     *     for transient block eviction
     * @param extracted extracted section payload
     * @param packed pre-meshed and pre-packed binary payload (built on background mesher thread)
     */
    public record CompletedSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long epoch,
            long seq,
            long compileStartNanos,
            SectionSourceKind sourceKind,
            SubchunkExtractor.ExtractedSection extracted,
            PackedSectionPayload packed) {
        public CompletedSection {
            sourceKind = sourceKind != null ? sourceKind : SectionSourceKind.LIVE_WORLD;
            if (extracted == null && packed == null) {
                throw new IllegalArgumentException("Either extracted or packed must be non-null");
            }
        }

        public CompletedSection(
                int sectionX,
                int sectionY,
                int sectionZ,
                long epoch,
                long seq,
                long compileStartNanos,
                SubchunkExtractor.ExtractedSection extracted,
                PackedSectionPayload packed) {
            this(
                    sectionX,
                    sectionY,
                    sectionZ,
                    epoch,
                    seq,
                    compileStartNanos,
                    SectionSourceKind.LIVE_WORLD,
                    extracted,
                    packed);
        }

        public CompletedSection(
                int sectionX,
                int sectionY,
                int sectionZ,
                long epoch,
                long seq,
                SubchunkExtractor.ExtractedSection extracted,
                PackedSectionPayload packed) {
            this(
                    sectionX,
                    sectionY,
                    sectionZ,
                    epoch,
                    seq,
                    0L,
                    SectionSourceKind.LIVE_WORLD,
                    extracted,
                    packed);
        }

        public CompletedSection(
                int sectionX,
                int sectionY,
                int sectionZ,
                long epoch,
                SubchunkExtractor.ExtractedSection extracted,
                PackedSectionPayload packed) {
            this(
                    sectionX,
                    sectionY,
                    sectionZ,
                    epoch,
                    0L,
                    0L,
                    SectionSourceKind.LIVE_WORLD,
                    extracted,
                    packed);
        }

        public CompletedSection(
                int sectionX,
                int sectionY,
                int sectionZ,
                long epoch,
                SubchunkExtractor.ExtractedSection extracted) {
            this(
                    sectionX,
                    sectionY,
                    sectionZ,
                    epoch,
                    0L,
                    0L,
                    SectionSourceKind.LIVE_WORLD,
                    extracted,
                    null);
        }
    }

    /**
     * Callback invoked whenever a queued, in-flight, or pending-upload section is dropped without
     * reaching GPU upload.
     */
    @FunctionalInterface
    public interface SectionDropListener {
        void onSectionDropped(int sectionX, int sectionY, int sectionZ);
    }

    /** Outcome of attempting to submit a section extraction job. */
    public enum SubmitResult {
        ACCEPTED,
        SKIPPED_AIR_ONLY,
        REJECTED_IN_FLIGHT_CAP,
        REJECTED_PENDING_UPLOAD_CAP,
        REJECTED_OUT_OF_FRUSTUM_BUDGET,
        REJECTED_CLOSED
    }

    record SectionCoordKey(int x, int y, int z) {}

    record QueuedSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long epoch,
            long seq,
            long compileStartNanos,
            SectionSourceKind sourceKind,
            Supplier<SubchunkExtractor.ExtractedSection> task,
            Supplier<PackedSectionPayload> packedTask) {
        QueuedSection(
                int sectionX,
                int sectionY,
                int sectionZ,
                long epoch,
                long seq,
                long compileStartNanos,
                Supplier<SubchunkExtractor.ExtractedSection> task) {
            this(
                    sectionX,
                    sectionY,
                    sectionZ,
                    epoch,
                    seq,
                    compileStartNanos,
                    SectionSourceKind.LIVE_WORLD,
                    task,
                    null);
        }

        QueuedSection(
                int sectionX,
                int sectionY,
                int sectionZ,
                long epoch,
                long seq,
                Supplier<SubchunkExtractor.ExtractedSection> task) {
            this(
                    sectionX,
                    sectionY,
                    sectionZ,
                    epoch,
                    seq,
                    0L,
                    SectionSourceKind.LIVE_WORLD,
                    task,
                    null);
        }
    }

    private final long maxPendingUploadBytes;
    private final int maxPendingUploads;
    private final AtomicLong worldEpoch = new AtomicLong(0L);
    private final SectionExtractionWorkers workers;
    private final SectionUploadQueues uploadQueues = new SectionUploadQueues();
    private final CameraSectionPriorityQueue priorityQueue;
    private final AtomicBoolean pumping = new AtomicBoolean(false);
    private final int backgroundThreadCount;
    private final int priorityThreadCount;
    private final int maxQueuedSections;

    private final AtomicInteger outOfFrustumThisFrame = new AtomicInteger(0);
    private volatile boolean closed;
    private final LongSupplier epochSupplier = worldEpoch::get;
    private final BooleanSupplier closedSupplier = () -> closed;
    private final Runnable pumpQueuedCallback = this::pumpQueuedSections;
    private final Consumer<QueuedSection> decrementTrackedConsumer =
            q -> uploadQueues.decrementTracked(q.epoch(), q.sectionX(), q.sectionY(), q.sectionZ());
    private final Consumer<QueuedSection> notifyDroppedConsumer =
            q -> uploadQueues.notifySectionDropped(q.sectionX(), q.sectionY(), q.sectionZ());
    private final Consumer<QueuedSection> incrementTrackedConsumer =
            q ->
                    uploadQueues.incrementTracked(
                            q.epoch(),
                            new SectionCoordKey(q.sectionX(), q.sectionY(), q.sectionZ()));

    /**
     * Creates a coordinator backed by a unified priority {@code voxelc-mesher-*} pool capped at
     * {@link #computeUnifiedWorkerThreadCount(int)}.
     */
    public TerrainCoordinator() {
        this(
                computeUnifiedWorkerThreadCount(Runtime.getRuntime().availableProcessors()),
                MAX_PENDING_UPLOAD_BYTES,
                MAX_PENDING_UPLOADS,
                ConfigKey.MAX_QUEUED_SECTIONS.defaultInt(),
                MAX_IN_FLIGHT);
    }

    /**
     * Creates a coordinator configured from the resolved {@link ConfigTable}, capped at the unified
     * host physical-core ceiling.
     *
     * @param config resolved configuration table
     */
    public TerrainCoordinator(ConfigTable config) {
        this(
                Math.clamp(
                        Objects.requireNonNull(config, "config").getInt(ConfigKey.MESHER_THREADS),
                        1,
                        computeUnifiedWorkerThreadCount(
                                Runtime.getRuntime().availableProcessors())),
                MAX_PENDING_UPLOAD_BYTES,
                MAX_PENDING_UPLOADS,
                config.getInt(ConfigKey.MAX_QUEUED_SECTIONS),
                Math.max(2, Math.clamp(config.getInt(ConfigKey.MESHER_THREADS), 1, 4) * 2));
    }

    /**
     * Creates a coordinator with explicit unified worker thread count and backpressure limits
     * (primarily for testing).
     *
     * @param workerThreads unified worker thread count
     * @param maxPendingUploadBytes byte watermark for pending background uploads
     * @param maxPendingUploads count safety cap for pending background uploads
     */
    public TerrainCoordinator(
            int workerThreads, long maxPendingUploadBytes, int maxPendingUploads) {
        this(
                workerThreads,
                maxPendingUploadBytes,
                maxPendingUploads,
                ConfigKey.MAX_QUEUED_SECTIONS.defaultInt(),
                Math.max(1, workerThreads) * 2);
    }

    /**
     * Creates a coordinator with explicit worker budget, backpressure limits, and priority queue
     * cap.
     */
    public TerrainCoordinator(
            int mesherThreads,
            int priorityThreads,
            long maxPendingUploadBytes,
            int maxPendingUploads,
            int maxQueuedSections) {
        this(
                Math.clamp(Math.max(1, mesherThreads) + Math.max(0, priorityThreads), 1, 4),
                maxPendingUploadBytes,
                maxPendingUploads,
                maxQueuedSections,
                Math.max(1, mesherThreads) * 2);
    }

    private TerrainCoordinator(
            int totalWorkers,
            long maxPendingUploadBytes,
            int maxPendingUploads,
            int maxQueuedSections,
            int maxBackgroundInFlight) {
        int clampedWorkers = Math.max(1, totalWorkers);
        this.backgroundThreadCount = clampedWorkers;
        this.priorityThreadCount = 1;
        this.maxPendingUploadBytes = Math.max(1L, maxPendingUploadBytes);
        this.maxPendingUploads = Math.max(1, maxPendingUploads);
        this.maxQueuedSections = Math.max(1, maxQueuedSections);
        this.priorityQueue = new CameraSectionPriorityQueue(this.maxQueuedSections);
        this.workers = new SectionExtractionWorkers(clampedWorkers, maxBackgroundInFlight);
    }

    /** Returns the total number of CPU-hot worker threads in the unified priority pool. */
    public int totalWorkerThreadCount() {
        return workers.totalWorkerThreads();
    }

    /** Registers a callback invoked when a section is dropped/pruned before reaching GPU upload. */
    public void setSectionDropListener(SectionDropListener listener) {
        uploadQueues.setDropListener(listener);
    }

    /** Returns the configured maximum queued section capacity in the background priority heap. */
    public int maxQueuedSections() {
        return maxQueuedSections;
    }

    /** Returns the configured background mesher thread count. */
    public int backgroundThreadCount() {
        return backgroundThreadCount;
    }

    /** Returns the configured priority mesher thread count. */
    public int priorityThreadCount() {
        return priorityThreadCount;
    }

    /**
     * Updates the current camera section coordinate used to prioritize nearest-first background
     * chunk meshing.
     */
    public void updateCameraSection(int camSecX, int camSecY, int camSecZ) {
        priorityQueue.updateCameraSection(camSecX, camSecY, camSecZ);
    }

    /**
     * Updates camera section, normalized forward/flight direction, and 2D XZ retention distance for
     * flight-aware prioritization and dual-node Stale Culling.
     */
    public void updateCameraState(
            int camSecX,
            int camSecY,
            int camSecZ,
            double fwdX,
            double fwdY,
            double fwdZ,
            int maxRetentionDistanceSections) {
        priorityQueue.updateCameraState(
                camSecX, camSecY, camSecZ, fwdX, fwdY, fwdZ, maxRetentionDistanceSections);
    }

    /**
     * @return {@code true} if the given section is within Chebyshev {@code radius} of the camera.
     */
    public boolean isWithinCameraRadius(int sectionX, int sectionY, int sectionZ, int radius) {
        return priorityQueue.isWithinCameraRadius(sectionX, sectionY, sectionZ, radius);
    }

    /**
     * @return {@code true} if the section is currently queued, meshing, or waiting for GPU upload.
     */
    public boolean isSectionTracked(int sectionX, int sectionY, int sectionZ) {
        return uploadQueues.isSectionTracked(sectionX, sectionY, sectionZ);
    }

    /** Resets per-frame budgets (such as the 1 out-of-frustum submission/frame cap). */
    public void beginFrame() {
        outOfFrustumThisFrame.set(0);
    }

    /**
     * Advances {@code worldEpoch} on dimension change or disconnect, immediately discarding all
     * queued uploads and causing any in-flight jobs from previous epochs to drop on completion.
     *
     * @return new monotonic {@code worldEpoch}
     */
    public synchronized long onWorldSwitch() {
        long nextEpoch = worldEpoch.incrementAndGet();
        uploadQueues.drainForWorldSwitch(nextEpoch, priorityQueue);
        return nextEpoch;
    }

    /**
     * Purges all queued, completed, and in-flight entries for unloaded chunk column {@code (chunkX,
     * chunkZ)} and removes per-section sequence map entries so stale workers neither resurrect
     * chunks nor leak memory.
     */
    public void onChunkUnload(int chunkX, int chunkZ) {
        uploadQueues.purgeChunkColumn(chunkX, chunkZ, priorityQueue);
    }

    /** Returns current entry count of the per-section sequence table (for memory leak testing). */
    public int trackedSequenceMapSize() {
        return uploadQueues.trackedSequenceMapSize();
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

    public void enqueueSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            Supplier<SubchunkExtractor.ExtractedSection> task) {
        enqueueSection(sectionX, sectionY, sectionZ, false, 0L, task);
    }

    public void enqueueSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            boolean highPriority,
            Supplier<SubchunkExtractor.ExtractedSection> task) {
        enqueueSection(sectionX, sectionY, sectionZ, highPriority, 0L, task);
    }

    public void enqueueSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            boolean highPriority,
            long compileStartNanos,
            Supplier<SubchunkExtractor.ExtractedSection> task) {
        enqueueInternal(
                sectionX,
                sectionY,
                sectionZ,
                highPriority,
                compileStartNanos,
                SectionSourceKind.LIVE_WORLD,
                Objects.requireNonNull(task, "task"),
                null);
    }

    public void enqueuePackedSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            boolean highPriority,
            long compileStartNanos,
            Supplier<PackedSectionPayload> packedTask) {
        enqueuePackedSection(
                sectionX,
                sectionY,
                sectionZ,
                highPriority,
                compileStartNanos,
                SectionSourceKind.LIVE_WORLD,
                packedTask);
    }

    public void enqueuePackedSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            boolean highPriority,
            long compileStartNanos,
            SectionSourceKind sourceKind,
            Supplier<PackedSectionPayload> packedTask) {
        enqueueInternal(
                sectionX,
                sectionY,
                sectionZ,
                highPriority,
                compileStartNanos,
                Objects.requireNonNull(sourceKind, "sourceKind"),
                null,
                Objects.requireNonNull(packedTask, "packedTask"));
    }

    private void enqueueInternal(
            int sx,
            int sy,
            int sz,
            boolean highPriority,
            long compileStartNanos,
            SectionSourceKind sourceKind,
            Supplier<SubchunkExtractor.ExtractedSection> task,
            Supplier<PackedSectionPayload> packedTask) {
        SectionCoordKey key = new SectionCoordKey(sx, sy, sz);
        synchronized (this) {
            if (closed) {
                closeQuietly(task);
                closeQuietly(packedTask);
                return;
            }
            long epoch = worldEpoch.get();
            if (highPriority) {
                QueuedSection removed = priorityQueue.remove(key);
                if (removed != null) {
                    uploadQueues.decrementTracked(removed.epoch(), sx, sy, sz);
                    closeQuietly(removed.task());
                    closeQuietly(removed.packedTask());
                }
                long seq = uploadQueues.assignSectionSeq(epoch, key);
                if (packedTask != null) {
                    workers.submitPriorityPackedSection(
                            sx,
                            sy,
                            sz,
                            epoch,
                            seq,
                            compileStartNanos,
                            sourceKind,
                            packedTask,
                            worldEpoch::get,
                            () -> closed,
                            uploadQueues,
                            priorityQueue);
                } else {
                    workers.submitPrioritySection(
                            sx,
                            sy,
                            sz,
                            epoch,
                            seq,
                            compileStartNanos,
                            sourceKind,
                            task,
                            worldEpoch::get,
                            () -> closed,
                            uploadQueues,
                            priorityQueue);
                }
                return;
            }
            long seq = uploadQueues.assignSectionSeq(epoch, key);
            priorityQueue.enqueue(
                    new QueuedSection(
                            sx,
                            sy,
                            sz,
                            epoch,
                            seq,
                            compileStartNanos,
                            sourceKind,
                            task,
                            packedTask),
                    k -> uploadQueues.incrementTracked(epoch, k));
        }
        pumpQueuedSections();
    }

    /**
     * Synchronously extracts and packs an immediate render-thread section update (matching
     * Vanilla's {@code RenderSection.compileSync} contract for player block edits, pistons, and
     * falling blocks) directly into the unbounded synchronous upload queue so the GPU arena updates
     * on the exact same frame.
     */
    public void enqueueSectionSync(
            int sectionX,
            int sectionY,
            int sectionZ,
            Supplier<SubchunkExtractor.ExtractedSection> task) {
        enqueueSectionSync(sectionX, sectionY, sectionZ, 0L, task);
    }

    /**
     * Synchronously extracts and packs an immediate render-thread section update carrying the
     * captured {@code compileStartNanos} timestamp for {@code TransientBlock} eviction.
     */
    public void enqueueSectionSync(
            int sectionX,
            int sectionY,
            int sectionZ,
            long compileStartNanos,
            Supplier<SubchunkExtractor.ExtractedSection> task) {
        Objects.requireNonNull(task, "task");
        SectionCoordKey key = new SectionCoordKey(sectionX, sectionY, sectionZ);
        final long capturedEpoch;
        final long capturedSeq;
        synchronized (this) {
            if (closed) {
                return;
            }
            capturedEpoch = worldEpoch.get();
            QueuedSection removed = priorityQueue.remove(key);
            if (removed != null) {
                uploadQueues.decrementTracked(removed.epoch(), sectionX, sectionY, sectionZ);
                closeQuietly(removed.task());
                closeQuietly(removed.packedTask());
            }
            capturedSeq = uploadQueues.assignSectionSeq(capturedEpoch, key);
            uploadQueues.incrementTracked(capturedEpoch, key);
        }
        workers.runSyncExtractAndPackTracked(
                sectionX,
                sectionY,
                sectionZ,
                capturedEpoch,
                capturedSeq,
                compileStartNanos,
                task,
                worldEpoch::get,
                () -> closed,
                uploadQueues);
    }

    /**
     * Synchronously runs an already-fused extract-and-pack task directly into the unbounded
     * synchronous upload queue so COW snapshots stay retained through Stream 0 biome tinting.
     */
    public void enqueuePackedSectionSync(
            int sectionX,
            int sectionY,
            int sectionZ,
            long compileStartNanos,
            Supplier<PackedSectionPayload> packedTask) {
        Objects.requireNonNull(packedTask, "packedTask");
        SectionCoordKey key = new SectionCoordKey(sectionX, sectionY, sectionZ);
        final long capturedEpoch;
        final long capturedSeq;
        synchronized (this) {
            if (closed) {
                closeQuietly(packedTask);
                return;
            }
            capturedEpoch = worldEpoch.get();
            QueuedSection removed = priorityQueue.remove(key);
            if (removed != null) {
                uploadQueues.decrementTracked(removed.epoch(), sectionX, sectionY, sectionZ);
                closeQuietly(removed.task());
                closeQuietly(removed.packedTask());
            }
            capturedSeq = uploadQueues.assignSectionSeq(capturedEpoch, key);
            uploadQueues.incrementTracked(capturedEpoch, key);
        }
        workers.runSyncPackedTracked(
                sectionX,
                sectionY,
                sectionZ,
                capturedEpoch,
                capturedSeq,
                compileStartNanos,
                packedTask,
                epochSupplier,
                closedSupplier,
                uploadQueues);
    }

    /**
     * Dispatches queued background section extraction jobs in nearest-to-camera order while {@code
     * inFlightCount < MAX_IN_FLIGHT} and {@code pendingUploadCount < MAX_PENDING_UPLOADS}.
     *
     * @return number of jobs dispatched
     */
    public int pumpQueuedSections() {
        if (closed
                || priorityQueue.isEmpty()
                || workers.backgroundInFlightCount() >= workers.maxInFlight()
                || (workers.backgroundInFlightCount() + uploadQueues.backgroundPendingUploadCount())
                        >= maxPendingUploads
                || uploadQueues.pendingUploadBytes() >= maxPendingUploadBytes) {
            return 0;
        }
        if (!pumping.compareAndSet(false, true)) {
            return 0;
        }
        try {
            int inFlight = workers.backgroundInFlightCount();
            int availInFlight = workers.maxInFlight() - inFlight;
            int availPending =
                    maxPendingUploads - (inFlight + uploadQueues.backgroundPendingUploadCount());
            int budget = Math.min(availInFlight, availPending);
            if (budget <= 0 || uploadQueues.pendingUploadBytes() >= maxPendingUploadBytes) {
                return 0;
            }
            List<QueuedSection> batch =
                    priorityQueue.popBatch(
                            budget,
                            worldEpoch.get(),
                            closedSupplier,
                            decrementTrackedConsumer,
                            notifyDroppedConsumer);
            if (batch.isEmpty()) {
                return 0;
            }
            int dispatched = 0;
            for (int i = 0; i < batch.size(); i++) {
                QueuedSection current = batch.get(i);
                SubmitResult res =
                        submitBackgroundInternal(
                                current.sectionX(),
                                current.sectionY(),
                                current.sectionZ(),
                                true,
                                false,
                                current.task(),
                                current.packedTask(),
                                current.compileStartNanos(),
                                current.sourceKind(),
                                current.epoch(),
                                current.seq());
                if (res == SubmitResult.ACCEPTED) {
                    dispatched++;
                } else if (res == SubmitResult.REJECTED_IN_FLIGHT_CAP
                        || res == SubmitResult.REJECTED_PENDING_UPLOAD_CAP) {
                    priorityQueue.requeueTail(
                            batch, i, epochSupplier, closedSupplier, incrementTrackedConsumer);
                    break;
                }
            }
            return dispatched;
        } finally {
            pumping.set(false);
        }
    }

    /**
     * @return number of sections currently waiting in the extraction backlog queue.
     */
    public int queuedCount() {
        return priorityQueue.size();
    }

    public SubmitResult submitSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            boolean inFrustum,
            boolean airOnly,
            Supplier<SubchunkExtractor.ExtractedSection> task) {
        return submitBackgroundInternal(
                sectionX,
                sectionY,
                sectionZ,
                inFrustum,
                airOnly,
                Objects.requireNonNull(task, "task"),
                null,
                0L,
                SectionSourceKind.LIVE_WORLD,
                -1L,
                0L);
    }

    private SubmitResult submitBackgroundInternal(
            int sx,
            int sy,
            int sz,
            boolean inFrustum,
            boolean airOnly,
            Supplier<SubchunkExtractor.ExtractedSection> task,
            Supplier<PackedSectionPayload> packedTask,
            long compileStartNanos,
            SectionSourceKind sourceKind,
            long preAssignedEpoch,
            long preAssignedSeq) {
        if (closed) {
            closeQuietly(task);
            closeQuietly(packedTask);
            return SubmitResult.REJECTED_CLOSED;
        }
        if (airOnly) {
            closeQuietly(task);
            closeQuietly(packedTask);
            return SubmitResult.SKIPPED_AIR_ONLY;
        }
        if (packedTask == null
                && !inFrustum
                && outOfFrustumThisFrame.get() >= MAX_OUT_OF_FRUSTUM_PER_FRAME) {
            return SubmitResult.REJECTED_OUT_OF_FRUSTUM_BUDGET;
        }
        if (uploadQueues.backgroundPendingUploadCount() >= maxPendingUploads
                || uploadQueues.pendingUploadBytes() >= maxPendingUploadBytes) {
            return SubmitResult.REJECTED_PENDING_UPLOAD_CAP;
        }
        if (!workers.tryAcquireBackgroundSlot()) {
            return SubmitResult.REJECTED_IN_FLIGHT_CAP;
        }
        if (packedTask == null && !inFrustum && !tryReserveOutOfFrustumSlot()) {
            workers.releaseBackgroundSlot();
            return SubmitResult.REJECTED_OUT_OF_FRUSTUM_BUDGET;
        }
        SectionCoordKey key = new SectionCoordKey(sx, sy, sz);
        synchronized (this) {
            if (closed || (preAssignedEpoch >= 0L && preAssignedEpoch != worldEpoch.get())) {
                workers.releaseBackgroundSlot();
                closeQuietly(task);
                closeQuietly(packedTask);
                return SubmitResult.REJECTED_CLOSED;
            }
            long capturedEpoch = worldEpoch.get();
            long capturedSeq =
                    preAssignedSeq > 0L
                            ? preAssignedSeq
                            : uploadQueues.assignSectionSeq(capturedEpoch, key);
            if (packedTask != null) {
                workers.submitBackgroundPackedSection(
                        sx,
                        sy,
                        sz,
                        capturedEpoch,
                        capturedSeq,
                        compileStartNanos,
                        sourceKind,
                        packedTask,
                        epochSupplier,
                        closedSupplier,
                        uploadQueues,
                        priorityQueue,
                        pumpQueuedCallback);
            } else {
                workers.submitBackgroundSection(
                        sx,
                        sy,
                        sz,
                        capturedEpoch,
                        capturedSeq,
                        compileStartNanos,
                        sourceKind,
                        task,
                        epochSupplier,
                        closedSupplier,
                        uploadQueues,
                        priorityQueue,
                        pumpQueuedCallback);
            }
        }
        return SubmitResult.ACCEPTED;
    }

    private boolean tryReserveOutOfFrustumSlot() {
        while (true) {
            int current = outOfFrustumThisFrame.get();
            if (current >= MAX_OUT_OF_FRUSTUM_PER_FRAME) {
                return false;
            }
            if (outOfFrustumThisFrame.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    /**
     * Drains all synchronous edits first, then high-priority completed sections, then up to {@code
     * maxUploads} background completed sections belonging to the current epoch and sequence.
     *
     * @param maxUploads maximum background sections to drain this frame
     * @return list of valid completed sections ready for GPU staging
     */
    public List<CompletedSection> drainPendingUploads(int maxUploads) {
        long currentEpoch = worldEpoch.get();
        List<CompletedSection> drained =
                new ArrayList<>(
                        Math.max(4, Math.min(Math.max(maxUploads, 0), MAX_PENDING_UPLOADS)));
        CompletedSection syncItem;
        while ((syncItem = uploadQueues.pollSyncUpload(currentEpoch)) != null) {
            drained.add(syncItem);
        }
        CompletedSection prio;
        while ((prio = uploadQueues.pollPriorityUpload(currentEpoch)) != null) {
            drained.add(prio);
        }
        int bgDrained = 0;
        while (bgDrained < maxUploads) {
            CompletedSection item = uploadQueues.pollBackgroundUpload(currentEpoch, priorityQueue);
            if (item == null) {
                break;
            }
            drained.add(item);
            bgDrained++;
        }
        pumpQueuedSections();
        return drained;
    }

    /**
     * Polls the next valid synchronous edit ({@code syncPendingUploads}) verifying epoch and
     * sequence.
     */
    public CompletedSection pollSyncUpload() {
        return uploadQueues.pollSyncUpload(worldEpoch.get());
    }

    /**
     * Polls the next valid high-priority completed section for the current {@code worldEpoch}.
     *
     * @return next priority section, or {@code null} if none available
     */
    public CompletedSection pollPriorityUpload() {
        return uploadQueues.pollPriorityUpload(worldEpoch.get());
    }

    /**
     * Polls the next valid background completed section for the current {@code worldEpoch},
     * updating byte-watermark and count tracking.
     *
     * @return next background section, or {@code null} if none available
     */
    public CompletedSection pollBackgroundUpload() {
        return uploadQueues.pollBackgroundUpload(worldEpoch.get(), priorityQueue);
    }

    /**
     * @return number of lowest-priority {@code LANE_CODEC} live-archive tasks currently queued or
     *     running.
     */
    public int queuedCodecTaskCount() {
        return workers.queuedCodecCount();
    }

    /** Returns {@code true} iff the bounded {@code LANE_CODEC} archive queue has headroom. */
    public boolean hasCodecQueueHeadroom() {
        return hasCodecQueueHeadroom(false);
    }

    /**
     * Returns {@code true} iff {@code LANE_CODEC} has headroom for either proactive archiving
     * ({@link #MAX_QUEUED_CODEC_TASKS}) or last-chance unloading-chunk archival ({@link
     * #MAX_UNLOAD_CODEC_TASKS}).
     */
    public boolean hasCodecQueueHeadroom(boolean urgentUnload) {
        int cap = urgentUnload ? MAX_UNLOAD_CODEC_TASKS : MAX_QUEUED_CODEC_TASKS;
        return !closed && workers.queuedCodecCount() < cap;
    }

    /**
     * Enqueues a lowest-priority {@code LANE_CODEC} task (strictly preempted by {@code EDIT},
     * {@code VISIBLE}, and {@code HORIZON} lanes) bounded by {@link #MAX_QUEUED_CODEC_TASKS}.
     * Always invokes {@code onDrop} if rejected, invalidated by {@link #onWorldSwitch()}, or
     * closed.
     */
    public boolean trySubmitCodecTask(long expectedEpoch, Runnable task, Runnable onDrop) {
        return trySubmitCodecTask(expectedEpoch, false, task, onDrop);
    }

    /**
     * Enqueues a {@code LANE_CODEC} task using {@link #MAX_UNLOAD_CODEC_TASKS} when {@code
     * urgentUnload} is {@code true} (last-chance unload/pre-teleport capture before Minecraft
     * destroys {@code LevelChunk}), or {@link #MAX_QUEUED_CODEC_TASKS} for proactive speculative
     * archiving.
     */
    public boolean trySubmitCodecTask(
            long expectedEpoch, boolean urgentUnload, Runnable task, Runnable onDrop) {
        Objects.requireNonNull(task, "task");
        int cap = urgentUnload ? MAX_UNLOAD_CODEC_TASKS : MAX_QUEUED_CODEC_TASKS;
        return workers.trySubmitCodecTask(
                expectedEpoch, cap, worldEpoch::get, () -> closed, task, onDrop);
    }

    /**
     * @return current monotonic {@code worldEpoch}.
     */
    public long worldEpoch() {
        return worldEpoch.get();
    }

    /**
     * @return current number of in-flight extraction jobs across all epochs.
     */
    public int inFlightCount() {
        return workers.totalInFlightCount();
    }

    /**
     * @return current number of in-flight extraction jobs belonging to the active {@code
     *     worldEpoch}.
     */
    public int currentEpochInFlightCount() {
        return uploadQueues.currentEpochInFlightCount();
    }

    /**
     * @return current number of completed uploads queued for staging.
     */
    public int pendingUploadCount() {
        return uploadQueues.totalPendingUploadCount();
    }

    /**
     * @return current byte size of completed background uploads queued for staging.
     */
    public long pendingUploadBytes() {
        return uploadQueues.pendingUploadBytes();
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            long closedEpoch = worldEpoch.incrementAndGet();
            workers.shutdownNow();
            uploadQueues.clearAllOnClose(closedEpoch, priorityQueue);
        }
    }
}
