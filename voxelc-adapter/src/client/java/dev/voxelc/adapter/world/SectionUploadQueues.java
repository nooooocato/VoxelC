package dev.voxelc.adapter.world;

import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Thread-safe upload queue triad ({@code sync}, {@code priority}, {@code background}), per-section
 * tracking refcounts, and monotonic sequence validation for {@link TerrainCoordinator}.
 */
final class SectionUploadQueues {

    private static final class ColumnSeqs {
        private static final int FAST_MIN_SY = -4;
        private static final int FAST_SLOTS = 32;
        private final AtomicLongArray fast = new AtomicLongArray(FAST_SLOTS);
        private volatile ConcurrentHashMap<Integer, Long> overflow;

        void setMonotonic(int sy, long seq) {
            int idx = sy - FAST_MIN_SY;
            if (idx >= 0 && idx < FAST_SLOTS) {
                long prev = fast.get(idx);
                while (seq > prev && !fast.compareAndSet(idx, prev, seq)) {
                    prev = fast.get(idx);
                }
                return;
            }
            ConcurrentHashMap<Integer, Long> map = overflow;
            if (map == null) {
                synchronized (this) {
                    map = overflow;
                    if (map == null) {
                        map = new ConcurrentHashMap<>(4);
                        overflow = map;
                    }
                }
            }
            map.merge(sy, seq, Math::max);
        }

        long get(int sy) {
            int idx = sy - FAST_MIN_SY;
            if (idx >= 0 && idx < FAST_SLOTS) {
                return fast.get(idx);
            }
            ConcurrentHashMap<Integer, Long> map = overflow;
            if (map == null) {
                return 0L;
            }
            Long v = map.get(sy);
            return v != null ? v.longValue() : 0L;
        }

        int count() {
            int c = 0;
            for (int i = 0; i < FAST_SLOTS; i++) {
                if (fast.get(i) != 0L) {
                    c++;
                }
            }
            ConcurrentHashMap<Integer, Long> map = overflow;
            return map != null ? c + map.size() : c;
        }
    }

    private static final class EpochTracker {
        final long epoch;
        final AtomicInteger inFlightCount = new AtomicInteger(0);
        final ConcurrentHashMap<TerrainCoordinator.SectionCoordKey, AtomicInteger> trackedCounts =
                new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, ColumnSeqs> latestSeqByColumn = new ConcurrentHashMap<>();

        EpochTracker(long epoch) {
            this.epoch = epoch;
        }
    }

    private final AtomicLong enqueueSeq = new AtomicLong(0L);
    private final AtomicInteger pendingUploadCount = new AtomicInteger(0);
    private final AtomicLong pendingUploadBytes = new AtomicLong(0L);
    private final AtomicInteger priorityPendingUploadCount = new AtomicInteger(0);
    private final AtomicInteger syncPendingUploadCount = new AtomicInteger(0);
    private final ConcurrentLinkedQueue<TerrainCoordinator.CompletedSection> pendingUploads =
            new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<TerrainCoordinator.CompletedSection>
            priorityPendingUploads = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<TerrainCoordinator.CompletedSection> syncPendingUploads =
            new ConcurrentLinkedQueue<>();
    private volatile EpochTracker currentTracker = new EpochTracker(0L);
    private volatile TerrainCoordinator.SectionDropListener dropListener;

    void setDropListener(TerrainCoordinator.SectionDropListener listener) {
        this.dropListener = listener;
    }

    void notifySectionDropped(int sx, int sy, int sz) {
        TerrainCoordinator.SectionDropListener listener = dropListener;
        if (listener != null) {
            listener.onSectionDropped(sx, sy, sz);
        }
    }

    boolean isSectionTracked(int sectionX, int sectionY, int sectionZ) {
        AtomicInteger count =
                currentTracker.trackedCounts.get(
                        new TerrainCoordinator.SectionCoordKey(sectionX, sectionY, sectionZ));
        return count != null && count.get() > 0;
    }

    void incrementTracked(long epoch, TerrainCoordinator.SectionCoordKey key) {
        EpochTracker tracker = currentTracker;
        if (tracker.epoch != epoch) {
            return;
        }
        tracker.trackedCounts.computeIfAbsent(key, _ -> new AtomicInteger(0)).incrementAndGet();
    }

    void decrementTracked(long epoch, int sectionX, int sectionY, int sectionZ) {
        EpochTracker tracker = currentTracker;
        if (tracker.epoch != epoch) {
            return;
        }
        TerrainCoordinator.SectionCoordKey key =
                new TerrainCoordinator.SectionCoordKey(sectionX, sectionY, sectionZ);
        AtomicInteger count = tracker.trackedCounts.get(key);
        if (count != null && count.decrementAndGet() <= 0) {
            tracker.trackedCounts.remove(key, count);
        }
    }

    private static long mixedColumnKey(int cx, int cz) {
        // Bijective SplitMix64 on packed column key eliminates diagonal cx == cz XOR-hash
        // treeification in CHM.
        long z = PackedNodeKey.columnKey(0, cx, cz);
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    long assignSectionSeq(long epoch, TerrainCoordinator.SectionCoordKey key) {
        EpochTracker tracker = currentTracker;
        if (tracker.epoch != epoch) {
            return -1L;
        }
        long colKey = mixedColumnKey(key.x(), key.z());
        long seq = enqueueSeq.incrementAndGet();
        ColumnSeqs col = tracker.latestSeqByColumn.get(colKey);
        if (col == null) {
            col = tracker.latestSeqByColumn.computeIfAbsent(colKey, _ -> new ColumnSeqs());
        }
        col.setMonotonic(key.y(), seq);
        return seq;
    }

    boolean isCurrentSectionSeq(long epoch, TerrainCoordinator.SectionCoordKey key, long seq) {
        EpochTracker tracker = currentTracker;
        if (tracker.epoch != epoch) {
            return false;
        }
        if (seq <= 0L) {
            return true;
        }
        ColumnSeqs col = tracker.latestSeqByColumn.get(mixedColumnKey(key.x(), key.z()));
        return col != null && col.get(key.y()) == seq;
    }

    int trackedSequenceMapSize() {
        int total = 0;
        for (ColumnSeqs col : currentTracker.latestSeqByColumn.values()) {
            total += col.count();
        }
        return total;
    }

    void incrementEpochInFlight(long epoch) {
        EpochTracker tracker = currentTracker;
        if (tracker.epoch == epoch) {
            tracker.inFlightCount.incrementAndGet();
        }
    }

    void decrementEpochInFlight(long epoch) {
        EpochTracker tracker = currentTracker;
        if (tracker.epoch == epoch) {
            tracker.inFlightCount.decrementAndGet();
        }
    }

    int currentEpochInFlightCount() {
        return Math.max(0, currentTracker.inFlightCount.get());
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
            decrementTracked(
                    syncItem.epoch(),
                    syncItem.sectionX(),
                    syncItem.sectionY(),
                    syncItem.sectionZ());
            if (syncItem.epoch() == currentEpoch
                    && isCurrentSectionSeq(
                            currentEpoch,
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
            decrementTracked(prio.epoch(), prio.sectionX(), prio.sectionY(), prio.sectionZ());
            if (prio.epoch() == currentEpoch
                    && isCurrentSectionSeq(
                            currentEpoch,
                            new TerrainCoordinator.SectionCoordKey(
                                    prio.sectionX(), prio.sectionY(), prio.sectionZ()),
                            prio.seq())) {
                return prio;
            }
        }
    }

    TerrainCoordinator.CompletedSection pollBackgroundUpload(
            long currentEpoch, CameraSectionPriorityQueue priorityQueue) {
        while (true) {
            TerrainCoordinator.CompletedSection item = pendingUploads.poll();
            if (item == null) {
                return null;
            }
            pendingUploadBytes.addAndGet(-payloadBytesOf(item.packed()));
            pendingUploadCount.decrementAndGet();
            decrementTracked(item.epoch(), item.sectionX(), item.sectionY(), item.sectionZ());
            if (item.epoch() == currentEpoch
                    && !priorityQueue.isStaleSection(item.sectionX(), item.sectionZ())
                    && isCurrentSectionSeq(
                            currentEpoch,
                            new TerrainCoordinator.SectionCoordKey(
                                    item.sectionX(), item.sectionY(), item.sectionZ()),
                            item.seq())) {
                return item;
            }
            if (item.epoch() == currentEpoch
                    && priorityQueue.isStaleSection(item.sectionX(), item.sectionZ())) {
                notifySectionDropped(item.sectionX(), item.sectionY(), item.sectionZ());
            }
        }
    }

    void drainForWorldSwitch(long newEpoch, CameraSectionPriorityQueue priorityQueue) {
        currentTracker = new EpochTracker(newEpoch);
        priorityQueue.clear();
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
        EpochTracker tracker = currentTracker;
        tracker.latestSeqByColumn.remove(mixedColumnKey(chunkX, chunkZ));
        priorityQueue.removeChunkColumn(
                chunkX,
                chunkZ,
                q -> decrementTracked(q.epoch(), q.sectionX(), q.sectionY(), q.sectionZ()));
        purgeColumnFromQueue(syncPendingUploads, syncPendingUploadCount, null, chunkX, chunkZ);
        purgeColumnFromQueue(
                priorityPendingUploads, priorityPendingUploadCount, null, chunkX, chunkZ);
        purgeColumnFromQueue(
                pendingUploads, pendingUploadCount, pendingUploadBytes, chunkX, chunkZ);
    }

    void clearAllOnClose(long closedEpoch, CameraSectionPriorityQueue priorityQueue) {
        currentTracker = new EpochTracker(closedEpoch);
        pendingUploads.clear();
        priorityPendingUploads.clear();
        syncPendingUploads.clear();
        priorityQueue.clear();
        pendingUploadCount.set(0);
        pendingUploadBytes.set(0L);
        priorityPendingUploadCount.set(0);
        syncPendingUploadCount.set(0);
    }

    int backgroundPendingUploadCount() {
        return pendingUploadCount.get();
    }

    int totalPendingUploadCount() {
        return pendingUploadCount.get()
                + priorityPendingUploadCount.get()
                + syncPendingUploadCount.get();
    }

    long pendingUploadBytes() {
        return Math.max(0L, pendingUploadBytes.get());
    }

    private void purgeColumnFromQueue(
            ConcurrentLinkedQueue<TerrainCoordinator.CompletedSection> queue,
            AtomicInteger countCounter,
            AtomicLong bytesCounter,
            int chunkX,
            int chunkZ) {
        var it = queue.iterator();
        while (it.hasNext()) {
            TerrainCoordinator.CompletedSection item = it.next();
            if (item.sectionX() == chunkX && item.sectionZ() == chunkZ) {
                it.remove();
                countCounter.decrementAndGet();
                if (bytesCounter != null) {
                    bytesCounter.addAndGet(-payloadBytesOf(item.packed()));
                }
                decrementTracked(item.epoch(), item.sectionX(), item.sectionY(), item.sectionZ());
            }
        }
    }

    private static long payloadBytesOf(PackedSectionPayload packed) {
        return packed != null ? packed.totalBytes() : 0L;
    }
}
