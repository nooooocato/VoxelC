package dev.voxelc.adapter.world;

import dev.voxelc.api.ConfigKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Thread-safe camera-relative section priority queue with lock-free ingress, coordinate
 * deduplication, bounded capacity trimming, and stale-section culling.
 */
final class CameraSectionPriorityQueue {

    private final Object lock = new Object();
    private final ConcurrentHashMap<
                    TerrainCoordinator.SectionCoordKey, TerrainCoordinator.QueuedSection>
            queuedByCoord = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<TerrainCoordinator.QueuedSection> ingressQueue =
            new ConcurrentLinkedQueue<>();
    private final PriorityQueue<TerrainCoordinator.QueuedSection> backgroundHeap;
    private final int maxQueuedSections;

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

    CameraSectionPriorityQueue() {
        this(ConfigKey.MAX_QUEUED_SECTIONS.defaultInt());
    }

    CameraSectionPriorityQueue(int maxQueuedSections) {
        this.maxQueuedSections = Math.max(1, maxQueuedSections);
        this.backgroundHeap = new PriorityQueue<>(256, backgroundComparator());
    }

    private Comparator<TerrainCoordinator.QueuedSection> backgroundComparator() {
        return (a, b) -> {
            int cmp =
                    Double.compare(
                            priorityScore(a.sectionX(), a.sectionY(), a.sectionZ()),
                            priorityScore(b.sectionX(), b.sectionY(), b.sectionZ()));
            return cmp != 0 ? cmp : Long.compare(a.seq(), b.seq());
        };
    }

    double priorityScore(int sx, int sy, int sz) {
        if (!hasCameraSection) {
            return 0.0;
        }
        long dx = (long) sx - cameraSecX;
        long dz = (long) sz - cameraSecZ;
        long horizDistSq = dx * dx + dz * dz;
        double topDownBias = Math.clamp(32 - sy, 0, 64) * 0.005;
        if (!hasForwardVector || horizDistSq == 0L) {
            return (double) horizDistSq + topDownBias;
        }
        double horizFwdLen = Math.hypot(forwardX, forwardZ);
        if (horizFwdLen <= 1e-4) {
            return (double) horizDistSq + topDownBias;
        }
        double len = Math.sqrt((double) horizDistSq);
        double dot = (dx * (forwardX / horizFwdLen) + dz * (forwardZ / horizFwdLen)) / len;
        double weight = 1.0 - 0.35 * dot + (dot < 0.0 ? -0.35 * dot : 0.0);
        return horizDistSq * weight + topDownBias;
    }

    long distanceSqToCamera(int sx, int sy, int sz) {
        if (!hasCameraSection) {
            return 0L;
        }
        long dx = (long) sx - cameraSecX;
        long dy = (long) sy - cameraSecY;
        long dz = (long) sz - cameraSecZ;
        return dx * dx + dy * dy + dz * dz;
    }

    boolean isStaleSection(int sx, int sz) {
        int limit = maxRetentionDistanceSections;
        if (limit <= 0 || !hasCameraSection) {
            return false;
        }
        return Math.max(Math.abs(sx - cameraSecX), Math.abs(sz - cameraSecZ)) > limit;
    }

    boolean isWithinCameraRadius(int sectionX, int sectionY, int sectionZ, int radius) {
        if (!hasCameraSection) {
            return false;
        }
        return Math.max(
                        Math.abs(sectionX - cameraSecX),
                        Math.max(Math.abs(sectionY - cameraSecY), Math.abs(sectionZ - cameraSecZ)))
                <= radius;
    }

    void updateCameraSection(int camSecX, int camSecY, int camSecZ) {
        if (!hasCameraSection
                || camSecX != cameraSecX
                || camSecY != cameraSecY
                || camSecZ != cameraSecZ) {
            synchronized (lock) {
                this.cameraSecX = camSecX;
                this.cameraSecY = camSecY;
                this.cameraSecZ = camSecZ;
                this.hasCameraSection = true;
                this.heapNeedsResort = true;
            }
        }
    }

    void updateCameraState(
            int camSecX,
            int camSecY,
            int camSecZ,
            double fwdX,
            double fwdY,
            double fwdZ,
            int maxRetentionDistanceSections) {
        double lenSq = fwdX * fwdX + fwdY * fwdY + fwdZ * fwdZ;
        boolean validFwd = lenSq > 1e-8;
        double nx = validFwd ? fwdX / Math.sqrt(lenSq) : 0.0;
        double ny = validFwd ? fwdY / Math.sqrt(lenSq) : 0.0;
        double nz = validFwd ? fwdZ / Math.sqrt(lenSq) : 0.0;
        boolean secChanged =
                !hasCameraSection
                        || camSecX != cameraSecX
                        || camSecY != cameraSecY
                        || camSecZ != cameraSecZ;
        boolean dirChanged =
                validFwd
                        && (!hasForwardVector
                                || (nx * forwardX + ny * forwardY + nz * forwardZ) < 0.98);
        if (secChanged
                || dirChanged
                || this.maxRetentionDistanceSections != maxRetentionDistanceSections) {
            synchronized (lock) {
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

    void enqueue(
            TerrainCoordinator.QueuedSection entry,
            Consumer<TerrainCoordinator.SectionCoordKey> onNewKey) {
        TerrainCoordinator.SectionCoordKey key =
                new TerrainCoordinator.SectionCoordKey(
                        entry.sectionX(), entry.sectionY(), entry.sectionZ());
        TerrainCoordinator.QueuedSection prev = queuedByCoord.put(key, entry);
        if (prev != null && prev != entry) {
            releaseQueuedTasks(prev);
        }
        if (prev == null && onNewKey != null) {
            onNewKey.accept(key);
        }
        ingressQueue.offer(entry);
    }

    TerrainCoordinator.QueuedSection remove(TerrainCoordinator.SectionCoordKey key) {
        return queuedByCoord.remove(key);
    }

    int removeChunkColumn(
            int chunkX, int chunkZ, Consumer<TerrainCoordinator.QueuedSection> onRemoved) {
        synchronized (lock) {
            int removed = 0;
            var it = queuedByCoord.entrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                TerrainCoordinator.SectionCoordKey k = e.getKey();
                if (k.x() == chunkX && k.z() == chunkZ) {
                    TerrainCoordinator.QueuedSection removedItem = e.getValue();
                    it.remove();
                    removed++;
                    if (onRemoved != null) {
                        onRemoved.accept(removedItem);
                    }
                    releaseQueuedTasks(removedItem);
                }
            }
            if (removed > 0) {
                backgroundHeap.removeIf(q -> q.sectionX() == chunkX && q.sectionZ() == chunkZ);
                ingressQueue.removeIf(q -> q.sectionX() == chunkX && q.sectionZ() == chunkZ);
            }
            return removed;
        }
    }

    List<TerrainCoordinator.QueuedSection> popBatch(
            int budget,
            long currentEpoch,
            BooleanSupplier closedSupplier,
            Consumer<TerrainCoordinator.QueuedSection> onRemovedItem) {
        return popBatch(budget, currentEpoch, closedSupplier, onRemovedItem, null);
    }

    List<TerrainCoordinator.QueuedSection> popBatch(
            int budget,
            long currentEpoch,
            BooleanSupplier closedSupplier,
            Consumer<TerrainCoordinator.QueuedSection> onRemovedItem,
            Consumer<TerrainCoordinator.QueuedSection> onDroppedItem) {
        synchronized (lock) {
            drainIngressIntoHeap(currentEpoch);
            if (queuedByCoord.size() > maxQueuedSections) {
                trimAndRebuildHeap(currentEpoch, onRemovedItem, onDroppedItem);
            } else if (heapNeedsResort && !backgroundHeap.isEmpty()) {
                rebuildHeapFromLiveEntries(currentEpoch, onRemovedItem, onDroppedItem);
            }
            if (closedSupplier.getAsBoolean() || budget <= 0) {
                return List.of();
            }
            List<TerrainCoordinator.QueuedSection> batch = new ArrayList<>(Math.min(budget, 16));
            while (batch.size() < budget) {
                TerrainCoordinator.QueuedSection heapTop = backgroundHeap.poll();
                if (heapTop == null) {
                    break;
                }
                TerrainCoordinator.SectionCoordKey key =
                        new TerrainCoordinator.SectionCoordKey(
                                heapTop.sectionX(), heapTop.sectionY(), heapTop.sectionZ());
                TerrainCoordinator.QueuedSection current = queuedByCoord.get(key);
                if (current == null
                        || current.seq() != heapTop.seq()
                        || current.epoch() != currentEpoch) {
                    if (current == null
                            || current.seq() != heapTop.seq()
                            || heapTop.epoch() != currentEpoch) {
                        releaseQueuedTasks(heapTop);
                    }
                    continue;
                }
                if (!queuedByCoord.remove(key, current)) {
                    releaseQueuedTasks(heapTop);
                    continue;
                }
                if (onRemovedItem != null) {
                    onRemovedItem.accept(current);
                }
                if (isStaleSection(current.sectionX(), current.sectionZ())) {
                    if (onDroppedItem != null) {
                        onDroppedItem.accept(current);
                    }
                    releaseQueuedTasks(current);
                    continue;
                }
                batch.add(current);
            }
            return batch;
        }
    }

    private void drainIngressIntoHeap(long currentEpoch) {
        TerrainCoordinator.QueuedSection entry;
        while ((entry = ingressQueue.poll()) != null) {
            if (entry.epoch() != currentEpoch) {
                releaseQueuedTasks(entry);
                continue;
            }
            backgroundHeap.add(entry);
        }
    }

    private void rebuildHeapFromLiveEntries(
            long currentEpoch,
            Consumer<TerrainCoordinator.QueuedSection> onRemovedItem,
            Consumer<TerrainCoordinator.QueuedSection> onDroppedItem) {
        List<TerrainCoordinator.QueuedSection> live =
                collectLiveEntriesAndPruneStale(currentEpoch, onRemovedItem, onDroppedItem);
        backgroundHeap.clear();
        backgroundHeap.addAll(live);
        heapNeedsResort = false;
    }

    private void trimAndRebuildHeap(
            long currentEpoch,
            Consumer<TerrainCoordinator.QueuedSection> onRemovedItem,
            Consumer<TerrainCoordinator.QueuedSection> onDroppedItem) {
        List<TerrainCoordinator.QueuedSection> live =
                collectLiveEntriesAndPruneStale(currentEpoch, onRemovedItem, onDroppedItem);
        if (live.size() > maxQueuedSections) {
            live.sort(backgroundComparator());
            for (int i = maxQueuedSections, n = live.size(); i < n; i++) {
                TerrainCoordinator.QueuedSection dropped = live.get(i);
                TerrainCoordinator.SectionCoordKey key =
                        new TerrainCoordinator.SectionCoordKey(
                                dropped.sectionX(), dropped.sectionY(), dropped.sectionZ());
                if (queuedByCoord.remove(key, dropped)) {
                    if (onRemovedItem != null) {
                        onRemovedItem.accept(dropped);
                    }
                    if (onDroppedItem != null && dropped.epoch() == currentEpoch) {
                        onDroppedItem.accept(dropped);
                    }
                    releaseQueuedTasks(dropped);
                }
            }
            live = live.subList(0, maxQueuedSections);
        }
        backgroundHeap.clear();
        backgroundHeap.addAll(live);
        heapNeedsResort = false;
    }

    private List<TerrainCoordinator.QueuedSection> collectLiveEntriesAndPruneStale(
            long currentEpoch,
            Consumer<TerrainCoordinator.QueuedSection> onRemovedItem,
            Consumer<TerrainCoordinator.QueuedSection> onDroppedItem) {
        List<TerrainCoordinator.QueuedSection> live = new ArrayList<>(queuedByCoord.size());
        for (TerrainCoordinator.QueuedSection item : queuedByCoord.values()) {
            if (item.epoch() != currentEpoch || isStaleSection(item.sectionX(), item.sectionZ())) {
                TerrainCoordinator.SectionCoordKey key =
                        new TerrainCoordinator.SectionCoordKey(
                                item.sectionX(), item.sectionY(), item.sectionZ());
                if (queuedByCoord.remove(key, item)) {
                    if (onRemovedItem != null) {
                        onRemovedItem.accept(item);
                    }
                    if (onDroppedItem != null && item.epoch() == currentEpoch) {
                        onDroppedItem.accept(item);
                    }
                    releaseQueuedTasks(item);
                }
            } else {
                live.add(item);
            }
        }
        return live;
    }

    void requeueTail(
            List<TerrainCoordinator.QueuedSection> batch,
            int startIndex,
            LongSupplier epochSupplier,
            BooleanSupplier closedSupplier,
            Consumer<TerrainCoordinator.QueuedSection> onNewItem) {
        synchronized (lock) {
            long currentEpoch = epochSupplier.getAsLong();
            for (int i = startIndex; i < batch.size(); i++) {
                TerrainCoordinator.QueuedSection item = batch.get(i);
                if (item.epoch() != currentEpoch || closedSupplier.getAsBoolean()) {
                    releaseQueuedTasks(item);
                    continue;
                }
                TerrainCoordinator.SectionCoordKey key =
                        new TerrainCoordinator.SectionCoordKey(
                                item.sectionX(), item.sectionY(), item.sectionZ());
                if (queuedByCoord.putIfAbsent(key, item) == null) {
                    if (onNewItem != null) {
                        onNewItem.accept(item);
                    }
                    backgroundHeap.add(item);
                } else {
                    releaseQueuedTasks(item);
                }
            }
        }
    }

    void clear() {
        synchronized (lock) {
            for (TerrainCoordinator.QueuedSection item : queuedByCoord.values()) {
                releaseQueuedTasks(item);
            }
            TerrainCoordinator.QueuedSection q;
            while ((q = ingressQueue.poll()) != null) {
                releaseQueuedTasks(q);
            }
            queuedByCoord.clear();
            ingressQueue.clear();
            backgroundHeap.clear();
            heapNeedsResort = false;
        }
    }

    private static void releaseQueuedTasks(TerrainCoordinator.QueuedSection item) {
        if (item != null) {
            closeQuietly(item.task());
            closeQuietly(item.packedTask());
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

    int size() {
        return queuedByCoord.size();
    }

    boolean isEmpty() {
        return queuedByCoord.isEmpty();
    }
}
