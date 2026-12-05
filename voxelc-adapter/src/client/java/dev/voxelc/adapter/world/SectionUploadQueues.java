package dev.voxelc.adapter.world;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe upload queue triad ({@code sync}, {@code priority}, {@code background}), per-section
 * tracking refcounts, and monotonic sequence validation for {@link TerrainCoordinator}.
 */
final class SectionUploadQueues {

    private final AtomicLong enqueueSeq = new AtomicLong(0L);
    private final AtomicInteger pendingUploadCount = new AtomicInteger(0);
    private final AtomicLong pendingUploadBytes = new AtomicLong(0L);
    private final AtomicInteger priorityPendingUploadCount = new AtomicInteger(0);
    private final AtomicInteger syncPendingUploadCount = new AtomicInteger(0);
    private final ConcurrentLinkedQueue<TerrainCoordinator.CompletedSection> pendingUploads =
            new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<TerrainCoordinator.CompletedSection> priorityPendingUploads =
            new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<TerrainCoordinator.CompletedSection> syncPendingUploads =
            new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<TerrainCoordinator.SectionCoordKey, AtomicInteger> trackedCounts =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<TerrainCoordinator.SectionCoordKey, Long> latestSeqBySection =
            new ConcurrentHashMap<>();

    boolean isSectionTracked(int sectionX, int sectionY, int sectionZ) {
        AtomicInteger count = trackedCounts.get(
                new TerrainCoordinator.SectionCoordKey(sectionX, sectionY, sectionZ));
        return count != null && count.get() > 0;
    }

    void incrementTracked(TerrainCoordinator.SectionCoordKey key) {
        trackedCounts.computeIfAbsent(key, _ -> new AtomicInteger(0)).incrementAndGet();
    }

    void decrementTracked(int sectionX, int sectionY, int sectionZ) {
        TerrainCoordinator.SectionCoordKey key =
                new TerrainCoordinator.SectionCoordKey(sectionX, sectionY, sectionZ);
        AtomicInteger count = trackedCounts.get(key);
        if (count != null && count.decrementAndGet() <= 0) {
            trackedCounts.remove(key, count);
        }
    }

    long assignSectionSeq(TerrainCoordinator.SectionCoordKey key) {
        long[] assigned = new long[1];
        latestSeqBySection.compute(key, (_, _) -> (assigned[0] = enqueueSeq.incrementAndGet()));
        return assigned[0];
    }

    boolean isCurrentSectionSeq(TerrainCoordinator.SectionCoordKey key, long seq) {
        if (seq <= 0L) {
            return true;
        }
        Long latest = latestSeqBySection.get(key);
        return latest != null && latest.longValue() == seq;
    }

    int trackedSequenceMapSize() {
        return latestSeqBySection.size();
    }

    void addSyncUpload(TerrainCoordinator.CompletedSection item) {
        syncPendingUploadCount.incrementAndGet();
        syncPendingUploads.add(item);
    }

    void addPriorityUpload(TerrainCoordinator.CompletedSection item) {
        priorityPendingUploadCount.incrementAndGet();
        priorityPendingUploads.add(item);
    }

    void addBackgroundUpload(TerrainCoordinator.CompletedSection item) {
        pendingUploadBytes.addAndGet(payloadBytesOf(item.packed()));
        pendingUploadCount.incrementAndGet();
        pendingUploads.add(item);
    }

    TerrainCoordinator.CompletedSection pollSyncUpload(long currentEpoch) {
        while (true) {
            TerrainCoordinator.CompletedSection syncItem = syncPendingUploads.poll();
            if (syncItem == null) {
                return null;
            }
            syncPendingUploadCount.decrementAndGet();
            decrementTracked(syncItem.sectionX(), syncItem.sectionY(), syncItem.sectionZ());
            if (syncItem.epoch() == currentEpoch
                    && isCurrentSectionSeq(
                            new TerrainCoordinator.SectionCoordKey(
                                    syncItem.sectionX(), syncItem.sectionY(), syncItem.sectionZ()),
                            syncItem.seq())) {
                return syncItem;
            }
        }
    }

    TerrainCoordinator.CompletedSection pollPriorityUpload(long currentEpoch) {
        while (true) {
            TerrainCoordinator.CompletedSection prio = priorityPendingUploads.poll();
            if (prio == null) {
                return null;
            }
            priorityPendingUploadCount.decrementAndGet();
            decrementTracked(prio.sectionX(), prio.sectionY(), prio.sectionZ());
            if (prio.epoch() == currentEpoch
                    && isCurrentSectionSeq(
                            new TerrainCoordinator.SectionCoordKey(
                                    prio.sectionX(), prio.sectionY(), prio.sectionZ()),
                            prio.seq())) {
                return prio;
            }
        }
    }

    TerrainCoordinator.CompletedSection pollBackgroundUpload(
            long currentEpoch,
            CameraSectionPriorityQueue priorityQueue
    ) {
        while (true) {
            TerrainCoordinator.CompletedSection item = pendingUploads.poll();
            if (item == null) {
                return null;
            }
            pendingUploadBytes.addAndGet(-payloadBytesOf(item.packed()));
            pendingUploadCount.decrementAndGet();
            decrementTracked(item.sectionX(), item.sectionY(), item.sectionZ());
            if (item.epoch() == currentEpoch
                    && !priorityQueue.isStaleSection(item.sectionX(), item.sectionZ())
                    && isCurrentSectionSeq(
                            new TerrainCoordinator.SectionCoordKey(
                                    item.sectionX(), item.sectionY(), item.sectionZ()),
                            item.seq())) {
                return item;
            }
        }
    }

    void drainForWorldSwitch(CameraSectionPriorityQueue priorityQueue) {
        priorityQueue.clear();
        trackedCounts.clear();
        latestSeqBySection.clear();
        TerrainCoordinator.CompletedSection item;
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
    }

    void purgeChunkColumn(int chunkX, int chunkZ, CameraSectionPriorityQueue priorityQueue) {
        latestSeqBySection.keySet().removeIf(k -> k.x() == chunkX && k.z() == chunkZ);
        priorityQueue.removeChunkColumn(
                chunkX, chunkZ, key -> decrementTracked(key.x(), key.y(), key.z()));
        purgeColumnFromQueue(syncPendingUploads, syncPendingUploadCount, null, chunkX, chunkZ);
        purgeColumnFromQueue(priorityPendingUploads, priorityPendingUploadCount, null, chunkX, chunkZ);
        purgeColumnFromQueue(pendingUploads, pendingUploadCount, pendingUploadBytes, chunkX, chunkZ);
    }

    void clearAllOnClose(CameraSectionPriorityQueue priorityQueue) {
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

    int backgroundPendingUploadCount() {
        return pendingUploadCount.get();
    }

    int totalPendingUploadCount() {
        return pendingUploadCount.get() + priorityPendingUploadCount.get() + syncPendingUploadCount.get();
    }

    long pendingUploadBytes() {
        return Math.max(0L, pendingUploadBytes.get());
    }

    private void purgeColumnFromQueue(
            ConcurrentLinkedQueue<TerrainCoordinator.CompletedSection> queue,
            AtomicInteger countCounter,
            AtomicLong bytesCounter,
            int chunkX,
            int chunkZ
    ) {
        var it = queue.iterator();
        while (it.hasNext()) {
            TerrainCoordinator.CompletedSection item = it.next();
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

    private static long payloadBytesOf(BackgroundSectionPacker.PackedSectionPayload packed) {
        return packed != null ? packed.totalBytes() : 0L;
    }
}
