package dev.voxelc.adapter.world;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Coordinates background chunk-section extraction and meshing with epoch invalidation,
 * air-only short-circuiting, and strict backpressure (Spec Section 4.2).
 *
 * <p>Uses a 2-thread daemon pool ({@code voxelc-mesher-1}, {@code voxelc-mesher-2}) at
 * {@code Thread.NORM_PRIORITY - 1}, dropping stale jobs whenever {@code worldEpoch} advances.
 */
public final class TerrainCoordinator implements AutoCloseable {

    /** Number of background mesher worker threads (Spec 4.2). */
    public static final int MESHER_THREAD_COUNT = 2;

    /** Maximum out-of-frustum section jobs accepted per frame (Spec 4.2). */
    public static final int MAX_OUT_OF_FRUSTUM_PER_FRAME = 1;

    /** Maximum concurrent in-flight meshing jobs (Spec 4.2). */
    public static final int MAX_IN_FLIGHT = 4;

    /** Maximum pending completed uploads queued for GPU staging (Spec 4.2). */
    public static final int MAX_PENDING_UPLOADS = 24;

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
            Objects.requireNonNull(extracted, "extracted");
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
            Supplier<SubchunkExtractor.ExtractedSection> task
    ) {
    }

    private final ExecutorService mesherPool;
    private final AtomicLong worldEpoch = new AtomicLong(0L);
    private final AtomicInteger inFlightCount = new AtomicInteger(0);
    private final AtomicInteger pendingUploadCount = new AtomicInteger(0);
    private final ConcurrentLinkedQueue<CompletedSection> pendingUploads = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<SectionCoordKey, QueuedSection> queuedByCoord = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<SectionCoordKey> queuedOrder = new ConcurrentLinkedQueue<>();

    private int outOfFrustumThisFrame;
    private volatile boolean closed;

    /**
     * Creates a coordinator backed by the standard 2-thread {@code voxelc-mesher-1/2} daemon pool.
     */
    public TerrainCoordinator() {
        AtomicInteger threadIndex = new AtomicInteger(1);
        this.mesherPool = Executors.newFixedThreadPool(MESHER_THREAD_COUNT, runnable -> {
            Thread thread = new Thread(runnable, "voxelc-mesher-" + threadIndex.getAndIncrement());
            thread.setDaemon(true);
            thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
            return thread;
        });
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
    public long onWorldSwitch() {
        long nextEpoch = worldEpoch.incrementAndGet();
        queuedByCoord.clear();
        queuedOrder.clear();
        while (pendingUploads.poll() != null) {
            pendingUploadCount.decrementAndGet();
        }
        return nextEpoch;
    }

    /**
     * Enqueues a section extraction job without dropping it under backpressure, deduplicating
     * repeated compiles for the same section coordinate and pumping up to {@link #MAX_IN_FLIGHT}.
     *
     * @param sectionX world section X
     * @param sectionY world section Y
     * @param sectionZ world section Z
     * @param task     background extraction task
     */
    public void enqueueSection(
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
        QueuedSection entry = new QueuedSection(sectionX, sectionY, sectionZ, worldEpoch.get(), task);
        if (queuedByCoord.put(key, entry) == null) {
            queuedOrder.add(key);
        }
        pumpQueuedSections();
    }

    /**
     * Dispatches queued section extraction jobs while {@code inFlightCount < MAX_IN_FLIGHT} and
     * {@code pendingUploadCount < MAX_PENDING_UPLOADS}.
     *
     * @return number of jobs dispatched
     */
    public synchronized int pumpQueuedSections() {
        int dispatched = 0;
        while (!closed
                && inFlightCount.get() < MAX_IN_FLIGHT
                && (inFlightCount.get() + pendingUploadCount.get()) < MAX_PENDING_UPLOADS) {
            SectionCoordKey key = queuedOrder.poll();
            if (key == null) {
                break;
            }
            QueuedSection item = queuedByCoord.remove(key);
            if (item == null || item.epoch() != worldEpoch.get()) {
                continue;
            }
            SubmitResult res = submitSection(
                    item.sectionX(), item.sectionY(), item.sectionZ(), true, false, item.task());
            if (res == SubmitResult.ACCEPTED) {
                dispatched++;
            } else if (res == SubmitResult.REJECTED_IN_FLIGHT_CAP
                    || res == SubmitResult.REJECTED_PENDING_UPLOAD_CAP) {
                if (queuedByCoord.putIfAbsent(key, item) == null) {
                    queuedOrder.add(key);
                }
                break;
            }
        }
        return dispatched;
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
        if (pendingUploadCount.get() >= MAX_PENDING_UPLOADS) {
            return SubmitResult.REJECTED_PENDING_UPLOAD_CAP;
        }
        if (!tryAcquireInFlightSlot()) {
            return SubmitResult.REJECTED_IN_FLIGHT_CAP;
        }
        if (!inFrustum) {
            outOfFrustumThisFrame++;
        }

        long capturedEpoch = worldEpoch.get();
        CompletableFuture.runAsync(() -> {
            try {
                if (capturedEpoch != worldEpoch.get() || closed) {
                    return;
                }
                SubchunkExtractor.ExtractedSection extracted = task.get();
                if (extracted == null || capturedEpoch != worldEpoch.get() || closed) {
                    return;
                }
                BackgroundSectionPacker.PackedSectionPayload packed = BackgroundSectionPacker.pack(extracted);
                pendingUploadCount.incrementAndGet();
                pendingUploads.add(new CompletedSection(
                        sectionX, sectionY, sectionZ, capturedEpoch, extracted, packed));
            } finally {
                inFlightCount.decrementAndGet();
                pumpQueuedSections();
            }
        }, mesherPool);

        return SubmitResult.ACCEPTED;
    }

    /**
     * Drains up to {@code maxUploads} completed sections belonging to the current {@code worldEpoch}.
     *
     * @param maxUploads maximum sections to drain this frame
     * @return list of valid completed sections ready for GPU staging
     */
    public List<CompletedSection> drainPendingUploads(int maxUploads) {
        if (maxUploads <= 0) {
            return List.of();
        }
        long currentEpoch = worldEpoch.get();
        List<CompletedSection> drained = new ArrayList<>(Math.min(maxUploads, MAX_PENDING_UPLOADS));
        while (drained.size() < maxUploads) {
            CompletedSection item = pendingUploads.poll();
            if (item == null) {
                break;
            }
            pendingUploadCount.decrementAndGet();
            if (item.epoch() == currentEpoch) {
                drained.add(item);
            }
        }
        pumpQueuedSections();
        return drained;
    }

    /** @return current monotonic {@code worldEpoch}. */
    public long worldEpoch() {
        return worldEpoch.get();
    }

    /** @return current number of in-flight extraction jobs. */
    public int inFlightCount() {
        return inFlightCount.get();
    }

    /** @return current number of completed uploads queued for staging. */
    public int pendingUploadCount() {
        return pendingUploadCount.get();
    }

    private boolean tryAcquireInFlightSlot() {
        while (true) {
            int current = inFlightCount.get();
            if (current >= MAX_IN_FLIGHT) {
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
            pendingUploads.clear();
            pendingUploadCount.set(0);
        }
    }
}
