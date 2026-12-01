package dev.voxelc.adapter.world;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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

    /** Computes elastic background mesher thread count from available CPU cores: {@code clamp(cores - 2, 2, 8)}. */
    public static int computeMesherThreadCount(int availableProcessors) {
        return Math.clamp(availableProcessors - 2, 2, 8);
    }

    /** Number of background mesher worker threads. */
    public static final int MESHER_THREAD_COUNT =
            computeMesherThreadCount(Runtime.getRuntime().availableProcessors());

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
                SubchunkExtractor.ExtractedSection extracted
        ) {
            this(sectionX, sectionY, sectionZ, epoch, extracted, null);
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

    private record SectionCoordKey(int x, int y, int z) {
    }

    private record QueuedSection(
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
    private final ConcurrentLinkedQueue<CompletedSection> pendingUploads = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<CompletedSection> priorityPendingUploads = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<SectionCoordKey, QueuedSection> queuedByCoord = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SectionCoordKey, AtomicInteger> trackedCounts = new ConcurrentHashMap<>();
    private final PriorityQueue<QueuedSection> backgroundHeap;

    private volatile int cameraSecX;
    private volatile int cameraSecY;
    private volatile int cameraSecZ;
    private volatile boolean hasCameraSection;
    private volatile double forwardX;
    private volatile double forwardY;
    private volatile double forwardZ;
    private volatile boolean hasForwardVector;
    private volatile int maxRetentionDistanceSections;
    private boolean heapNeedsResort;
    private int outOfFrustumThisFrame;
    private volatile boolean closed;

    /**
     * Creates a coordinator backed by a background {@code voxelc-mesher-*} pool and a dedicated
     * {@code voxelc-priority-mesher-*} pool for live edits and near-camera sections.
     */
    public TerrainCoordinator() {
        this(MESHER_THREAD_COUNT, MAX_PENDING_UPLOAD_BYTES, MAX_PENDING_UPLOADS);
    }

    /**
     * Creates a coordinator with explicit thread count and backpressure limits (primarily for testing).
     *
     * @param mesherThreads         background mesher worker thread count
     * @param maxPendingUploadBytes byte watermark for pending background uploads
     * @param maxPendingUploads     count safety cap for pending background uploads
     */
    public TerrainCoordinator(int mesherThreads, long maxPendingUploadBytes, int maxPendingUploads) {
        int bgThreads = Math.max(1, mesherThreads);
        this.maxInFlight = bgThreads * 2;
        this.maxPendingUploadBytes = Math.max(1L, maxPendingUploadBytes);
        this.maxPendingUploads = Math.max(1, maxPendingUploads);
        AtomicInteger threadIndex = new AtomicInteger(1);
        this.mesherPool = Executors.newFixedThreadPool(bgThreads, runnable -> {
            Thread thread = new Thread(runnable, "voxelc-mesher-" + threadIndex.getAndIncrement());
            thread.setDaemon(true);
            thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
            return thread;
        });
        AtomicInteger priorityIndex = new AtomicInteger(1);
        this.priorityPool = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "voxelc-priority-mesher-" + priorityIndex.getAndIncrement());
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY);
            return thread;
        });
        this.backgroundHeap = new PriorityQueue<>(256, backgroundComparator());
    }

    private Comparator<QueuedSection> backgroundComparator() {
        return (a, b) -> {
            int cmp = Double.compare(
                    priorityScore(a.sectionX(), a.sectionY(), a.sectionZ()),
                    priorityScore(b.sectionX(), b.sectionY(), b.sectionZ()));
            return cmp != 0 ? cmp : Long.compare(a.seq(), b.seq());
        };
    }

    private double priorityScore(int sx, int sy, int sz) {
        long distSq = distanceSqToCamera(sx, sy, sz);
        if (!hasForwardVector || distSq == 0L) {
            return (double) distSq;
        }
        double dx = (double) sx - cameraSecX;
        double dy = (double) sy - cameraSecY;
        double dz = (double) sz - cameraSecZ;
        double len = Math.sqrt((double) distSq);
        double dot = (dx * forwardX + dy * forwardY + dz * forwardZ) / len;
        double weight = 1.0 - 0.5 * dot + (dot < 0.0 ? -0.5 * dot : 0.0);
        return distSq * weight;
    }

    private long distanceSqToCamera(int sx, int sy, int sz) {
        if (!hasCameraSection) {
            return 0L;
        }
        long dx = (long) sx - cameraSecX;
        long dy = (long) sy - cameraSecY;
        long dz = (long) sz - cameraSecZ;
        return dx * dx + dy * dy + dz * dz;
    }

    private boolean isStaleSection(int sx, int sz) {
        int limit = maxRetentionDistanceSections;
        if (limit <= 0 || !hasCameraSection) {
            return false;
        }
        return Math.max(Math.abs(sx - cameraSecX), Math.abs(sz - cameraSecZ)) > limit;
    }

    /**
     * Updates the current camera section coordinate used to prioritize nearest-first background
     * chunk meshing.
     */
    public void updateCameraSection(int camSecX, int camSecY, int camSecZ) {
        if (!hasCameraSection || camSecX != cameraSecX || camSecY != cameraSecY || camSecZ != cameraSecZ) {
            synchronized (this) {
                this.cameraSecX = camSecX;
                this.cameraSecY = camSecY;
                this.cameraSecZ = camSecZ;
                this.hasCameraSection = true;
                this.heapNeedsResort = true;
            }
        }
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
        double lenSq = fwdX * fwdX + fwdY * fwdY + fwdZ * fwdZ;
        boolean validFwd = lenSq > 1e-8;
        double nx = validFwd ? fwdX / Math.sqrt(lenSq) : 0.0;
        double ny = validFwd ? fwdY / Math.sqrt(lenSq) : 0.0;
        double nz = validFwd ? fwdZ / Math.sqrt(lenSq) : 0.0;
        boolean secChanged = !hasCameraSection
                || camSecX != cameraSecX || camSecY != cameraSecY || camSecZ != cameraSecZ;
        boolean dirChanged = validFwd && (!hasForwardVector
                || (nx * forwardX + ny * forwardY + nz * forwardZ) < 0.98);
        if (secChanged || dirChanged || this.maxRetentionDistanceSections != maxRetentionDistanceSections) {
            synchronized (this) {
                this.cameraSecX = camSecX;
                this.cameraSecY = camSecY;
                this.cameraSecZ = camSecZ;
                this.hasCameraSection = true;
                if (validFwd) {
                    this.forwardX = nx;
                    this.forwardY = ny;
                    this.forwardZ = nz;
                    this.hasForwardVector = true;
                }
                this.maxRetentionDistanceSections = Math.max(0, maxRetentionDistanceSections);
                if (secChanged || dirChanged) {
                    this.heapNeedsResort = true;
                }
            }
        }
    }

    /** @return {@code true} if the given section is within Chebyshev {@code radius} of the camera. */
    public boolean isWithinCameraRadius(int sectionX, int sectionY, int sectionZ, int radius) {
        if (!hasCameraSection) {
            return false;
        }
        return Math.max(
                Math.abs(sectionX - cameraSecX),
                Math.max(Math.abs(sectionY - cameraSecY), Math.abs(sectionZ - cameraSecZ))) <= radius;
    }

    /** @return {@code true} if the section is currently queued, meshing, or waiting for GPU upload. */
    public boolean isSectionTracked(int sectionX, int sectionY, int sectionZ) {
        AtomicInteger count = trackedCounts.get(new SectionCoordKey(sectionX, sectionY, sectionZ));
        return count != null && count.get() > 0;
    }

    private void incrementTracked(SectionCoordKey key) {
        trackedCounts.computeIfAbsent(key, _ -> new AtomicInteger(0)).incrementAndGet();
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
        queuedByCoord.clear();
        backgroundHeap.clear();
        trackedCounts.clear();
        heapNeedsResort = false;
        CompletedSection item;
        while ((item = pendingUploads.poll()) != null) {
            pendingUploadBytes.addAndGet(-payloadBytesOf(item.packed()));
            pendingUploadCount.decrementAndGet();
        }
        while (priorityPendingUploads.poll() != null) {
            priorityPendingUploadCount.decrementAndGet();
        }
        return nextEpoch;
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
            synchronized (this) {
                QueuedSection removed = queuedByCoord.remove(key);
                if (removed != null) {
                    decrementTracked(sectionX, sectionY, sectionZ);
                }
            }
            submitPrioritySection(sectionX, sectionY, sectionZ, epoch, task);
            return;
        }
        QueuedSection entry = new QueuedSection(
                sectionX, sectionY, sectionZ, epoch, enqueueSeq.getAndIncrement(), task);
        synchronized (this) {
            QueuedSection prev = queuedByCoord.put(key, entry);
            if (prev == null) {
                incrementTracked(key);
                backgroundHeap.add(entry);
            } else {
                // Replace payload in queuedByCoord; pumpQueuedSections skips superseded seqs.
                backgroundHeap.add(entry);
            }
        }
        pumpQueuedSections();
    }

    private void submitPrioritySection(
            int sectionX,
            int sectionY,
            int sectionZ,
            long capturedEpoch,
            Supplier<SubchunkExtractor.ExtractedSection> task
    ) {
        SectionCoordKey key = new SectionCoordKey(sectionX, sectionY, sectionZ);
        incrementTracked(key);
        priorityInFlightCount.incrementAndGet();
        CompletableFuture.runAsync(() -> {
            boolean queuedForUpload = false;
            try {
                if (capturedEpoch != worldEpoch.get() || closed || isStaleSection(sectionX, sectionZ)) {
                    return;
                }
                SubchunkExtractor.ExtractedSection extracted = task.get();
                if (extracted == null || capturedEpoch != worldEpoch.get() || closed) {
                    return;
                }
                BackgroundSectionPacker.PackedSectionPayload packed = BackgroundSectionPacker.pack(extracted);
                priorityPendingUploadCount.incrementAndGet();
                priorityPendingUploads.add(new CompletedSection(
                        sectionX, sectionY, sectionZ, capturedEpoch, null, packed));
                queuedForUpload = true;
            } finally {
                if (!queuedForUpload) {
                    decrementTracked(sectionX, sectionY, sectionZ);
                }
                priorityInFlightCount.decrementAndGet();
            }
        }, priorityPool);
    }

    /**
     * Dispatches queued background section extraction jobs in nearest-to-camera order while
     * {@code inFlightCount < MAX_IN_FLIGHT} and {@code pendingUploadCount < MAX_PENDING_UPLOADS}.
     *
     * @return number of jobs dispatched
     */
    public int pumpQueuedSections() {
        if (closed
                || queuedByCoord.isEmpty()
                || inFlightCount.get() >= maxInFlight
                || (inFlightCount.get() + pendingUploadCount.get()) >= maxPendingUploads
                || pendingUploadBytes.get() >= maxPendingUploadBytes) {
            return 0;
        }
        List<QueuedSection> batch = popQueuedBatch();
        if (batch.isEmpty()) {
            return 0;
        }
        int dispatched = 0;
        for (int i = 0; i < batch.size(); i++) {
            QueuedSection current = batch.get(i);
            SubmitResult res = submitSection(
                    current.sectionX(), current.sectionY(), current.sectionZ(), true, false, current.task());
            if (res == SubmitResult.ACCEPTED) {
                dispatched++;
            } else if (res == SubmitResult.REJECTED_IN_FLIGHT_CAP
                    || res == SubmitResult.REJECTED_PENDING_UPLOAD_CAP) {
                requeueBatchTail(batch, i);
                break;
            }
        }
        return dispatched;
    }

    private synchronized List<QueuedSection> popQueuedBatch() {
        if (heapNeedsResort && !backgroundHeap.isEmpty()) {
            List<QueuedSection> current = new ArrayList<>(queuedByCoord.values());
            backgroundHeap.clear();
            backgroundHeap.addAll(current);
            heapNeedsResort = false;
        }
        int availInFlight = maxInFlight - inFlightCount.get();
        int availPending = maxPendingUploads - (inFlightCount.get() + pendingUploadCount.get());
        int budget = Math.min(availInFlight, availPending);
        if (closed || budget <= 0 || pendingUploadBytes.get() >= maxPendingUploadBytes) {
            return List.of();
        }
        List<QueuedSection> batch = new ArrayList<>(Math.min(budget, 16));
        while (batch.size() < budget) {
            QueuedSection heapTop = backgroundHeap.poll();
            if (heapTop == null) {
                break;
            }
            SectionCoordKey key = new SectionCoordKey(heapTop.sectionX(), heapTop.sectionY(), heapTop.sectionZ());
            QueuedSection current = queuedByCoord.get(key);
            if (current == null || current.seq() != heapTop.seq() || current.epoch() != worldEpoch.get()) {
                continue;
            }
            queuedByCoord.remove(key);
            decrementTracked(heapTop.sectionX(), heapTop.sectionY(), heapTop.sectionZ());
            if (isStaleSection(current.sectionX(), current.sectionZ())) {
                continue;
            }
            batch.add(current);
        }
        return batch;
    }

    private synchronized void requeueBatchTail(List<QueuedSection> batch, int startIndex) {
        long currentEpoch = worldEpoch.get();
        for (int i = startIndex; i < batch.size(); i++) {
            QueuedSection item = batch.get(i);
            if (item.epoch() != currentEpoch || closed) {
                continue;
            }
            SectionCoordKey key = new SectionCoordKey(item.sectionX(), item.sectionY(), item.sectionZ());
            if (queuedByCoord.putIfAbsent(key, item) == null) {
                incrementTracked(key);
                backgroundHeap.add(item);
            }
        }
    }

    /** @return number of sections currently waiting in the extraction backlog queue. */
    public int queuedCount() {
        return queuedByCoord.size();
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

        long capturedEpoch = worldEpoch.get();
        incrementTracked(new SectionCoordKey(sectionX, sectionY, sectionZ));
        CompletableFuture.runAsync(() -> {
            boolean queuedForUpload = false;
            try {
                if (capturedEpoch != worldEpoch.get() || closed || isStaleSection(sectionX, sectionZ)) {
                    return;
                }
                SubchunkExtractor.ExtractedSection extracted = task.get();
                if (extracted == null || capturedEpoch != worldEpoch.get() || closed) {
                    return;
                }
                BackgroundSectionPacker.PackedSectionPayload packed = BackgroundSectionPacker.pack(extracted);
                pendingUploadBytes.addAndGet(payloadBytesOf(packed));
                pendingUploadCount.incrementAndGet();
                pendingUploads.add(new CompletedSection(
                        sectionX, sectionY, sectionZ, capturedEpoch, null, packed));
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
     * Drains all high-priority completed sections first (unbounded so live block edits and
     * explosions are never delayed) plus up to {@code maxUploads} background completed sections
     * belonging to the current {@code worldEpoch}.
     *
     * @param maxUploads maximum background sections to drain this frame
     * @return list of valid completed sections ready for GPU staging
     */
    public List<CompletedSection> drainPendingUploads(int maxUploads) {
        long currentEpoch = worldEpoch.get();
        List<CompletedSection> drained = new ArrayList<>(Math.max(4, Math.min(Math.max(maxUploads, 0), MAX_PENDING_UPLOADS)));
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
            if (prio.epoch() == currentEpoch) {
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
            if (item.epoch() == currentEpoch && !isStaleSection(item.sectionX(), item.sectionZ())) {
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
        return pendingUploadCount.get() + priorityPendingUploadCount.get();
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
            queuedByCoord.clear();
            backgroundHeap.clear();
            trackedCounts.clear();
            pendingUploadCount.set(0);
            pendingUploadBytes.set(0L);
            priorityPendingUploadCount.set(0);
        }
    }
}
