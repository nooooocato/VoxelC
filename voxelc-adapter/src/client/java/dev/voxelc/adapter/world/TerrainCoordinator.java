package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.VoxelCOptions;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Coordinates background chunk-section extraction and meshing with two-lane priority scheduling,
 * camera-distance ordering, epoch invalidation, air-only short-circuiting, and strict backpressure.
 *
 * <p>High-priority live edits (near-camera / already-resident / synchronous player rebuilds) run
 * on a dedicated {@code voxelc-priority-mesher-*} lane and bypass background backpressure so block
 * placement, breaking, and explosions never stall behind distant chunk loading.
 */
public final class TerrainCoordinator implements AutoCloseable {

    /**
     * Computes conservative default background mesher thread count (default {@code 2} background +
     * {@code 1} priority = {@code 3} total threads) so background meshing never starves the host OS.
     */
    public static int computeMesherThreadCount(int availableProcessors) {
        int maxTotal = Math.max(1, availableProcessors);
        int defaultTotal = Math.min(VoxelCOptions.DEFAULT_MESHER_THREADS, maxTotal);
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
     * Section extraction result queued for GPU upload.
     *
     * @param sectionX  world section X
     * @param sectionY  world section Y
     * @param sectionZ  world section Z
     * @param epoch     {@code worldEpoch} at submission time
     * @param extracted extracted section payload
     * @param packed    pre-meshed and pre-packed binary payload (built on background mesher thread)
     */
    public record CompletedSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long epoch,
            long seq,
            SubchunkExtractor.ExtractedSection extracted,
            BackgroundSectionPacker.PackedSectionPayload packed
    ) {
        public CompletedSection {
            if (extracted == null && packed == null) {
                throw new IllegalArgumentException("Either extracted or packed must be non-null");
            }
        }

        public CompletedSection(
                int sectionX,
                int sectionY,
                int sectionZ,
                long epoch,
                SubchunkExtractor.ExtractedSection extracted,
                BackgroundSectionPacker.PackedSectionPayload packed
        ) {
            this(sectionX, sectionY, sectionZ, epoch, 0L, extracted, packed);
        }

        public CompletedSection(
                int sectionX,
                int sectionY,
                int sectionZ,
                long epoch,
                SubchunkExtractor.ExtractedSection extracted
        ) {
            this(sectionX, sectionY, sectionZ, epoch, 0L, extracted, null);
        }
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

    record SectionCoordKey(int x, int y, int z) {
    }

    record QueuedSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long epoch,
            long seq,
            Supplier<SubchunkExtractor.ExtractedSection> task
    ) {
    }

    private final ExecutorService mesherPool;
    private final ExecutorService priorityPool;
    private final int maxInFlight;
    private final long maxPendingUploadBytes;
    private final int maxPendingUploads;
    private final AtomicLong worldEpoch = new AtomicLong(0L);
    private final AtomicLong enqueueSeq = new AtomicLong(0L);
    private final AtomicInteger inFlightCount = new AtomicInteger(0);
    private final AtomicInteger priorityInFlightCount = new AtomicInteger(0);
    private final AtomicInteger pendingUploadCount = new AtomicInteger(0);
    private final AtomicLong pendingUploadBytes = new AtomicLong(0L);
    private final AtomicInteger priorityPendingUploadCount = new AtomicInteger(0);
    private final AtomicInteger syncPendingUploadCount = new AtomicInteger(0);
    private final ConcurrentLinkedQueue<CompletedSection> pendingUploads = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<CompletedSection> priorityPendingUploads = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<CompletedSection> syncPendingUploads = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<SectionCoordKey, AtomicInteger> trackedCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SectionCoordKey, Long> latestSeqBySection = new ConcurrentHashMap<>();
    private final CameraSectionPriorityQueue priorityQueue;
    private final AtomicBoolean pumping = new AtomicBoolean(false);
    private final int backgroundThreadCount;
    private final int priorityThreadCount;

    private int outOfFrustumThisFrame;
    private volatile boolean closed;

    /**
     * Creates a coordinator backed by a conservative default {@code voxelc-mesher-*} pool and a
     * dedicated {@code voxelc-priority-mesher-*} pool for live edits and near-camera sections.
     */
    public TerrainCoordinator() {
        this(MESHER_THREAD_COUNT, DEFAULT_PRIORITY_THREAD_COUNT,
                MAX_PENDING_UPLOAD_BYTES, MAX_PENDING_UPLOADS, VoxelCOptions.DEFAULT_MAX_QUEUED_SECTIONS);
    }

    /**
     * Creates a coordinator configured from {@link VoxelCOptions} ({@code VoxelCoptions.txt}).
     *
     * @param options loaded client options
     */
    public TerrainCoordinator(VoxelCOptions options) {
        this(
                Objects.requireNonNull(options, "options").backgroundMesherThreads(),
                options.priorityMesherThreads(),
                MAX_PENDING_UPLOAD_BYTES,
                MAX_PENDING_UPLOADS,
                options.maxQueuedSections());
    }

    /**
     * Creates a coordinator with explicit thread count and backpressure limits (primarily for testing).
     *
     * @param mesherThreads         background mesher worker thread count
     * @param maxPendingUploadBytes byte watermark for pending background uploads
     * @param maxPendingUploads     count safety cap for pending background uploads
     */
    public TerrainCoordinator(int mesherThreads, long maxPendingUploadBytes, int maxPendingUploads) {
        this(mesherThreads, DEFAULT_PRIORITY_THREAD_COUNT,
                maxPendingUploadBytes, maxPendingUploads, VoxelCOptions.DEFAULT_MAX_QUEUED_SECTIONS);
    }

    /**
     * Creates a coordinator with explicit background/priority thread counts, backpressure limits,
     * and priority queue retention cap.
     */
    public TerrainCoordinator(
            int mesherThreads,
            int priorityThreads,
            long maxPendingUploadBytes,
            int maxPendingUploads,
            int maxQueuedSections) {
        int bgThreads = Math.max(1, mesherThreads);
        int prioThreads = Math.max(1, priorityThreads);
        this.backgroundThreadCount = bgThreads;
        this.priorityThreadCount = prioThreads;
        this.maxInFlight = bgThreads * 2;
        this.maxPendingUploadBytes = Math.max(1L, maxPendingUploadBytes);
        this.maxPendingUploads = Math.max(1, maxPendingUploads);
        this.priorityQueue = new CameraSectionPriorityQueue(maxQueuedSections);
        AtomicInteger threadIndex = new AtomicInteger(1);
        this.mesherPool = Executors.newFixedThreadPool(bgThreads, runnable -> {
            Thread thread = new Thread(runnable, "voxelc-mesher-" + threadIndex.getAndIncrement());
            thread.setDaemon(true);
            thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
            return thread;
        });
        AtomicInteger priorityIndex = new AtomicInteger(1);
        this.priorityPool = Executors.newFixedThreadPool(prioThreads, runnable -> {
            Thread thread = new Thread(runnable, "voxelc-priority-mesher-" + priorityIndex.getAndIncrement());
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY);
            return thread;
        });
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
     * Updates camera section, normalized forward/flight direction, and 2D XZ retention distance
     * for flight-aware prioritization and dual-node Stale Culling.
     */
    public void updateCameraState(
            int camSecX,
            int camSecY,
            int camSecZ,
            double fwdX,
            double fwdY,
            double fwdZ,
            int maxRetentionDistanceSections
    ) {
        priorityQueue.updateCameraState(
                camSecX, camSecY, camSecZ, fwdX, fwdY, fwdZ, maxRetentionDistanceSections);
    }

    /** @return {@code true} if the given section is within Chebyshev {@code radius} of the camera. */
    public boolean isWithinCameraRadius(int sectionX, int sectionY, int sectionZ, int radius) {
        return priorityQueue.isWithinCameraRadius(sectionX, sectionY, sectionZ, radius);
    }

    /** @return {@code true} if the section is currently queued, meshing, or waiting for GPU upload. */
    public boolean isSectionTracked(int sectionX, int sectionY, int sectionZ) {
        AtomicInteger count = trackedCounts.get(new SectionCoordKey(sectionX, sectionY, sectionZ));
        return count != null && count.get() > 0;
    }

    private void incrementTracked(SectionCoordKey key) {
        trackedCounts.computeIfAbsent(key, _ -> new AtomicInteger(0)).incrementAndGet();
    }

    private long assignSectionSeq(SectionCoordKey key) {
        long[] assigned = new long[1];
        latestSeqBySection.compute(key, (_, _) -> (assigned[0] = enqueueSeq.incrementAndGet()));
        return assigned[0];
    }

    private boolean isCurrentSectionSeq(SectionCoordKey key, long seq) {
        if (seq <= 0L) {
            return true;
        }
        Long latest = latestSeqBySection.get(key);
        return latest != null && latest.longValue() == seq;
    }

    private void decrementTracked(int sectionX, int sectionY, int sectionZ) {
        SectionCoordKey key = new SectionCoordKey(sectionX, sectionY, sectionZ);
        AtomicInteger count = trackedCounts.get(key);
        if (count != null && count.decrementAndGet() <= 0) {
            trackedCounts.remove(key, count);
        }
    }

    /**
     * Resets per-frame budgets (such as the 1 out-of-frustum submission/frame cap).
     */
    public void beginFrame() {
        outOfFrustumThisFrame = 0;
    }

    /**
     * Advances {@code worldEpoch} on dimension change or disconnect, immediately discarding all
     * queued uploads and causing any in-flight jobs from previous epochs to drop on completion.
     *
     * @return new monotonic {@code worldEpoch}
     */
    public synchronized long onWorldSwitch() {
        long nextEpoch = worldEpoch.incrementAndGet();
        priorityQueue.clear();
        trackedCounts.clear();
        latestSeqBySection.clear();
        CompletedSection item;
        while ((item = pendingUploads.poll()) != null) {
            pendingUploadBytes.addAndGet(-payloadBytesOf(item.packed()));
            pendingUploadCount.decrementAndGet();
        }
        while (priorityPendingUploads.poll() != null) {
            priorityPendingUploadCount.decrementAndGet();
        }
        while (syncPendingUploads.poll() != null) {
            syncPendingUploadCount.decrementAndGet();
        }
        return nextEpoch;
    }

    /**
     * Purges all queued, completed, and in-flight entries for unloaded chunk column {@code (chunkX, chunkZ)}
     * and removes per-section sequence map entries so stale workers neither resurrect chunks nor leak memory.
     */
    public synchronized void onChunkUnload(int chunkX, int chunkZ) {
        latestSeqBySection.keySet().removeIf(k -> k.x() == chunkX && k.z() == chunkZ);
        priorityQueue.removeChunkColumn(chunkX, chunkZ, key -> decrementTracked(key.x(), key.y(), key.z()));
        purgeColumnFromQueue(syncPendingUploads, syncPendingUploadCount, null, chunkX, chunkZ);
        purgeColumnFromQueue(priorityPendingUploads, priorityPendingUploadCount, null, chunkX, chunkZ);
        purgeColumnFromQueue(pendingUploads, pendingUploadCount, pendingUploadBytes, chunkX, chunkZ);
    }

    private void purgeColumnFromQueue(
            ConcurrentLinkedQueue<CompletedSection> queue,
            AtomicInteger countCounter,
            AtomicLong bytesCounter,
            int chunkX,
            int chunkZ) {
        var it = queue.iterator();
        while (it.hasNext()) {
            CompletedSection item = it.next();
            if (item.sectionX() == chunkX && item.sectionZ() == chunkZ) {
                it.remove();
                countCounter.decrementAndGet();
                if (bytesCounter != null) {
                    bytesCounter.addAndGet(-payloadBytesOf(item.packed()));
                }
                decrementTracked(item.sectionX(), item.sectionY(), item.sectionZ());
            }
        }
    }

    /** Returns current entry count of the per-section sequence table (for memory leak testing). */
    public int trackedSequenceMapSize() {
        return latestSeqBySection.size();
    }

    /**
     * Enqueues a background section extraction job without dropping it under backpressure.
     */
    public void enqueueSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            Supplier<SubchunkExtractor.ExtractedSection> task
    ) {
        enqueueSection(sectionX, sectionY, sectionZ, false, task);
    }

    /**
     * Enqueues a section extraction job. When {@code highPriority} is {@code true}, the section
     * bypasses the background distance heap and backpressure caps, running immediately on the
     * dedicated priority pool so live block edits and explosions never stall behind world load.
     */
    public void enqueueSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            boolean highPriority,
            Supplier<SubchunkExtractor.ExtractedSection> task
    ) {
        Objects.requireNonNull(task, "task");
        if (closed) {
            return;
        }
        SectionCoordKey key = new SectionCoordKey(sectionX, sectionY, sectionZ);
        long epoch = worldEpoch.get();
        if (highPriority) {
            QueuedSection removed = priorityQueue.remove(key);
            if (removed != null) {
                decrementTracked(sectionX, sectionY, sectionZ);
            }
            long seq = assignSectionSeq(key);
            submitPrioritySection(sectionX, sectionY, sectionZ, epoch, seq, task);
            return;
        }
        long seq = assignSectionSeq(key);
        QueuedSection entry = new QueuedSection(sectionX, sectionY, sectionZ, epoch, seq, task);
        priorityQueue.enqueue(entry, this::incrementTracked);
        pumpQueuedSections();
    }

    /**
     * Synchronously extracts and packs an immediate render-thread section update (matching Vanilla's
     * {@code RenderSection.compileSync} contract for player block edits, pistons, and falling blocks)
     * directly into the unbounded synchronous upload queue so the GPU arena updates on the exact same frame.
     */
    public void enqueueSectionSync(
            int sectionX,
            int sectionY,
            int sectionZ,
            Supplier<SubchunkExtractor.ExtractedSection> task
    ) {
        Objects.requireNonNull(task, "task");
        if (closed) {
            return;
        }
        SectionCoordKey key = new SectionCoordKey(sectionX, sectionY, sectionZ);
        QueuedSection removed = priorityQueue.remove(key);
        if (removed != null) {
            decrementTracked(sectionX, sectionY, sectionZ);
        }
        long capturedEpoch = worldEpoch.get();
        long capturedSeq = assignSectionSeq(key);
        incrementTracked(key);
        runSyncExtractAndPack(sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, task);
    }

    private void runSyncExtractAndPack(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            Supplier<SubchunkExtractor.ExtractedSection> task) {
        SectionCoordKey key = new SectionCoordKey(sectionX, sectionY, sectionZ);
        boolean queuedForUpload = false;
        try {
            if (capturedEpoch != worldEpoch.get() || closed || !isCurrentSectionSeq(key, capturedSeq)) {
                return;
            }
            SubchunkExtractor.ExtractedSection extracted = task.get();
            if (extracted == null || capturedEpoch != worldEpoch.get()
                    || closed || !isCurrentSectionSeq(key, capturedSeq)) {
                return;
            }
            BackgroundSectionPacker.PackedSectionPayload packed = BackgroundSectionPacker.pack(extracted);
            if (!isCurrentSectionSeq(key, capturedSeq)) {
                return;
            }
            syncPendingUploadCount.incrementAndGet();
            syncPendingUploads.add(new CompletedSection(
                    sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, null, packed));
            queuedForUpload = true;
        } finally {
            if (!queuedForUpload) {
                decrementTracked(sectionX, sectionY, sectionZ);
            }
        }
    }

    private void submitPrioritySection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            Supplier<SubchunkExtractor.ExtractedSection> task
    ) {
        SectionCoordKey key = new SectionCoordKey(sectionX, sectionY, sectionZ);
        incrementTracked(key);
        priorityInFlightCount.incrementAndGet();
        CompletableFuture.runAsync(() -> {
            try {
                runPriorityExtractAndPack(sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, true, task);
            } finally {
                priorityInFlightCount.decrementAndGet();
            }
        }, priorityPool);
    }

    private void runPriorityExtractAndPack(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            long capturedSeq,
            boolean checkStaleDistance,
            Supplier<SubchunkExtractor.ExtractedSection> task
    ) {
        SectionCoordKey key = new SectionCoordKey(sectionX, sectionY, sectionZ);
        boolean queuedForUpload = false;
        try {
            if (capturedEpoch != worldEpoch.get() || closed
                    || !isCurrentSectionSeq(key, capturedSeq)
                    || (checkStaleDistance && priorityQueue.isStaleSection(sectionX, sectionZ))) {
                return;
            }
            SubchunkExtractor.ExtractedSection extracted = task.get();
            if (extracted == null || capturedEpoch != worldEpoch.get()
                    || closed || !isCurrentSectionSeq(key, capturedSeq)) {
                return;
            }
            BackgroundSectionPacker.PackedSectionPayload packed = BackgroundSectionPacker.pack(extracted);
            if (!isCurrentSectionSeq(key, capturedSeq)) {
                return;
            }
            priorityPendingUploadCount.incrementAndGet();
            priorityPendingUploads.add(new CompletedSection(
                    sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, null, packed));
            queuedForUpload = true;
        } finally {
            if (!queuedForUpload) {
                decrementTracked(sectionX, sectionY, sectionZ);
            }
        }
    }

    /**
     * Dispatches queued background section extraction jobs in nearest-to-camera order while
     * {@code inFlightCount < MAX_IN_FLIGHT} and {@code pendingUploadCount < MAX_PENDING_UPLOADS}.
     *
     * @return number of jobs dispatched
     */
    public int pumpQueuedSections() {
        if (closed
                || priorityQueue.isEmpty()
                || inFlightCount.get() >= maxInFlight
                || (inFlightCount.get() + pendingUploadCount.get()) >= maxPendingUploads
                || pendingUploadBytes.get() >= maxPendingUploadBytes) {
            return 0;
        }
        if (!pumping.compareAndSet(false, true)) {
            return 0;
        }
        try {
            int availInFlight = maxInFlight - inFlightCount.get();
            int availPending = maxPendingUploads - (inFlightCount.get() + pendingUploadCount.get());
            int budget = Math.min(availInFlight, availPending);
            if (budget <= 0 || pendingUploadBytes.get() >= maxPendingUploadBytes) {
                return 0;
            }
            List<QueuedSection> batch = priorityQueue.popBatch(
                    budget,
                    worldEpoch.get(),
                    () -> closed,
                    key -> decrementTracked(key.x(), key.y(), key.z()));
            if (batch.isEmpty()) {
                return 0;
            }
            int dispatched = 0;
            for (int i = 0; i < batch.size(); i++) {
                QueuedSection current = batch.get(i);
                SubmitResult res = submitSectionWithSeq(
                        current.sectionX(), current.sectionY(), current.sectionZ(),
                        true, false, current.task(), current.seq());
                if (res == SubmitResult.ACCEPTED) {
                    dispatched++;
                } else if (res == SubmitResult.REJECTED_IN_FLIGHT_CAP
                        || res == SubmitResult.REJECTED_PENDING_UPLOAD_CAP) {
                    priorityQueue.requeueTail(batch, i, worldEpoch::get, () -> closed, this::incrementTracked);
                    break;
                }
            }
            return dispatched;
        } finally {
            pumping.set(false);
        }
    }

    /** @return number of sections currently waiting in the extraction backlog queue. */
    public int queuedCount() {
        return priorityQueue.size();
    }

    /**
     * Attempts to submit a section extraction job subject to air-only short-circuit and
     * backpressure caps.
     *
     * @param sectionX  world section X
     * @param sectionY  world section Y
     * @param sectionZ  world section Z
     * @param inFrustum whether the section is inside the camera frustum
     * @param airOnly   {@code true} if the section contains only air (short-circuits immediately)
     * @param task      background extraction task
     * @return submission disposition
     */
    public SubmitResult submitSection(
            int sectionX,
            int sectionY,
            int sectionZ,
            boolean inFrustum,
            boolean airOnly,
            Supplier<SubchunkExtractor.ExtractedSection> task) {
        return submitSectionWithSeq(sectionX, sectionY, sectionZ, inFrustum, airOnly, task, 0L);
    }

    private SubmitResult submitSectionWithSeq(
            int sectionX,
            int sectionY,
            int sectionZ,
            boolean inFrustum,
            boolean airOnly,
            Supplier<SubchunkExtractor.ExtractedSection> task,
            long preAssignedSeq) {
        Objects.requireNonNull(task, "task");
        if (closed) {
            return SubmitResult.REJECTED_CLOSED;
        }
        if (airOnly) {
            return SubmitResult.SKIPPED_AIR_ONLY;
        }
        if (!inFrustum && outOfFrustumThisFrame >= MAX_OUT_OF_FRUSTUM_PER_FRAME) {
            return SubmitResult.REJECTED_OUT_OF_FRUSTUM_BUDGET;
        }
        if (pendingUploadCount.get() >= maxPendingUploads
                || pendingUploadBytes.get() >= maxPendingUploadBytes) {
            return SubmitResult.REJECTED_PENDING_UPLOAD_CAP;
        }
        if (!tryAcquireInFlightSlot()) {
            return SubmitResult.REJECTED_IN_FLIGHT_CAP;
        }
        if (!inFrustum) {
            outOfFrustumThisFrame++;
        }

        SectionCoordKey key = new SectionCoordKey(sectionX, sectionY, sectionZ);
        long capturedEpoch = worldEpoch.get();
        long capturedSeq = preAssignedSeq > 0L ? preAssignedSeq : assignSectionSeq(key);
        incrementTracked(key);
        CompletableFuture.runAsync(() -> {
            boolean queuedForUpload = false;
            try {
                if (capturedEpoch != worldEpoch.get() || closed
                        || !isCurrentSectionSeq(key, capturedSeq)
                        || priorityQueue.isStaleSection(sectionX, sectionZ)) {
                    return;
                }
                SubchunkExtractor.ExtractedSection extracted = task.get();
                if (extracted == null || capturedEpoch != worldEpoch.get()
                        || closed || !isCurrentSectionSeq(key, capturedSeq)) {
                    return;
                }
                BackgroundSectionPacker.PackedSectionPayload packed = BackgroundSectionPacker.pack(extracted);
                if (!isCurrentSectionSeq(key, capturedSeq)) {
                    return;
                }
                pendingUploadBytes.addAndGet(payloadBytesOf(packed));
                pendingUploadCount.incrementAndGet();
                pendingUploads.add(new CompletedSection(
                        sectionX, sectionY, sectionZ, capturedEpoch, capturedSeq, null, packed));
                queuedForUpload = true;
            } finally {
                if (!queuedForUpload) {
                    decrementTracked(sectionX, sectionY, sectionZ);
                }
                inFlightCount.decrementAndGet();
                pumpQueuedSections();
            }
        }, mesherPool);

        return SubmitResult.ACCEPTED;
    }

    /**
     * Drains all synchronous edits first, then high-priority completed sections, then up to
     * {@code maxUploads} background completed sections belonging to the current epoch and sequence.
     *
     * @param maxUploads maximum background sections to drain this frame
     * @return list of valid completed sections ready for GPU staging
     */
    public List<CompletedSection> drainPendingUploads(int maxUploads) {
        long currentEpoch = worldEpoch.get();
        List<CompletedSection> drained = new ArrayList<>(Math.max(4, Math.min(Math.max(maxUploads, 0), MAX_PENDING_UPLOADS)));
        CompletedSection syncItem;
        while ((syncItem = pollSyncUpload(currentEpoch)) != null) {
            drained.add(syncItem);
        }
        CompletedSection prio;
        while ((prio = pollPriorityUpload(currentEpoch)) != null) {
            drained.add(prio);
        }
        int bgDrained = 0;
        while (bgDrained < maxUploads) {
            CompletedSection item = pollBackgroundUpload(currentEpoch);
            if (item == null) {
                break;
            }
            drained.add(item);
            bgDrained++;
        }
        pumpQueuedSections();
        return drained;
    }

    /** Polls the next valid synchronous edit ({@code syncPendingUploads}) verifying epoch and sequence. */
    public CompletedSection pollSyncUpload() {
        return pollSyncUpload(worldEpoch.get());
    }

    private CompletedSection pollSyncUpload(long currentEpoch) {
        while (true) {
            CompletedSection syncItem = syncPendingUploads.poll();
            if (syncItem == null) {
                return null;
            }
            syncPendingUploadCount.decrementAndGet();
            decrementTracked(syncItem.sectionX(), syncItem.sectionY(), syncItem.sectionZ());
            if (syncItem.epoch() == currentEpoch
                    && isCurrentSectionSeq(
                            new SectionCoordKey(syncItem.sectionX(), syncItem.sectionY(), syncItem.sectionZ()),
                            syncItem.seq())) {
                return syncItem;
            }
        }
    }

    /**
     * Polls the next valid high-priority completed section for the current {@code worldEpoch}.
     *
     * @return next priority section, or {@code null} if none available
     */
    public CompletedSection pollPriorityUpload() {
        return pollPriorityUpload(worldEpoch.get());
    }

    private CompletedSection pollPriorityUpload(long currentEpoch) {
        while (true) {
            CompletedSection prio = priorityPendingUploads.poll();
            if (prio == null) {
                return null;
            }
            priorityPendingUploadCount.decrementAndGet();
            decrementTracked(prio.sectionX(), prio.sectionY(), prio.sectionZ());
            if (prio.epoch() == currentEpoch
                    && isCurrentSectionSeq(
                            new SectionCoordKey(prio.sectionX(), prio.sectionY(), prio.sectionZ()),
                            prio.seq())) {
                return prio;
            }
        }
    }

    /**
     * Polls the next valid background completed section for the current {@code worldEpoch},
     * updating byte-watermark and count tracking.
     *
     * @return next background section, or {@code null} if none available
     */
    public CompletedSection pollBackgroundUpload() {
        return pollBackgroundUpload(worldEpoch.get());
    }

    private CompletedSection pollBackgroundUpload(long currentEpoch) {
        while (true) {
            CompletedSection item = pendingUploads.poll();
            if (item == null) {
                return null;
            }
            pendingUploadBytes.addAndGet(-payloadBytesOf(item.packed()));
            pendingUploadCount.decrementAndGet();
            decrementTracked(item.sectionX(), item.sectionY(), item.sectionZ());
            if (item.epoch() == currentEpoch
                    && !priorityQueue.isStaleSection(item.sectionX(), item.sectionZ())
                    && isCurrentSectionSeq(
                            new SectionCoordKey(item.sectionX(), item.sectionY(), item.sectionZ()),
                            item.seq())) {
                return item;
            }
        }
    }

    /** @return current monotonic {@code worldEpoch}. */
    public long worldEpoch() {
        return worldEpoch.get();
    }

    /** @return current number of in-flight extraction jobs. */
    public int inFlightCount() {
        return inFlightCount.get() + priorityInFlightCount.get();
    }

    /** @return current number of completed uploads queued for staging. */
    public int pendingUploadCount() {
        return pendingUploadCount.get() + priorityPendingUploadCount.get() + syncPendingUploadCount.get();
    }

    /** @return current byte size of completed background uploads queued for staging. */
    public long pendingUploadBytes() {
        return Math.max(0L, pendingUploadBytes.get());
    }

    private static long payloadBytesOf(BackgroundSectionPacker.PackedSectionPayload packed) {
        return packed != null ? packed.totalBytes() : 0L;
    }

    private boolean tryAcquireInFlightSlot() {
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

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            worldEpoch.incrementAndGet();
            mesherPool.shutdownNow();
            priorityPool.shutdownNow();
            pendingUploads.clear();
            priorityPendingUploads.clear();
            syncPendingUploads.clear();
            priorityQueue.clear();
            trackedCounts.clear();
            latestSeqBySection.clear();
            pendingUploadCount.set(0);
            pendingUploadBytes.set(0L);
            priorityPendingUploadCount.set(0);
            syncPendingUploadCount.set(0);
        }
    }
}
