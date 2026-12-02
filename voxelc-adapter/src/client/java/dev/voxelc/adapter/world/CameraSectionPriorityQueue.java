package dev.voxelc.adapter.world;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Thread-safe camera-relative section priority queue with coordinate deduplication and
 * stale-section culling, guarded by its own private lock.
 */
final class CameraSectionPriorityQueue {

    private final Object lock = new Object();
    private final ConcurrentHashMap<TerrainCoordinator.SectionCoordKey, TerrainCoordinator.QueuedSection> queuedByCoord =
            new ConcurrentHashMap<>();
    private final PriorityQueue<TerrainCoordinator.QueuedSection> backgroundHeap;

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
        this.backgroundHeap = new PriorityQueue<>(256, backgroundComparator());
    }

    private Comparator<TerrainCoordinator.QueuedSection> backgroundComparator() {
        return (a, b) -> {
            int cmp = Double.compare(
                    priorityScore(a.sectionX(), a.sectionY(), a.sectionZ()),
                    priorityScore(b.sectionX(), b.sectionY(), b.sectionZ()));
            return cmp != 0 ? cmp : Long.compare(a.seq(), b.seq());
        };
    }

    double priorityScore(int sx, int sy, int sz) {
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
                Math.max(Math.abs(sectionY - cameraSecY), Math.abs(sectionZ - cameraSecZ))) <= radius;
    }

    void updateCameraSection(int camSecX, int camSecY, int camSecZ) {
        if (!hasCameraSection || camSecX != cameraSecX || camSecY != cameraSecY || camSecZ != cameraSecZ) {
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
        boolean secChanged = !hasCameraSection
                || camSecX != cameraSecX || camSecY != cameraSecY || camSecZ != cameraSecZ;
        boolean dirChanged = validFwd && (!hasForwardVector
                || (nx * forwardX + ny * forwardY + nz * forwardZ) < 0.98);
        if (secChanged || dirChanged || this.maxRetentionDistanceSections != maxRetentionDistanceSections) {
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
                new TerrainCoordinator.SectionCoordKey(entry.sectionX(), entry.sectionY(), entry.sectionZ());
        synchronized (lock) {
            TerrainCoordinator.QueuedSection prev = queuedByCoord.put(key, entry);
            if (prev == null && onNewKey != null) {
                onNewKey.accept(key);
            }
            backgroundHeap.add(entry);
        }
    }

    TerrainCoordinator.QueuedSection remove(TerrainCoordinator.SectionCoordKey key) {
        synchronized (lock) {
            return queuedByCoord.remove(key);
        }
    }

    List<TerrainCoordinator.QueuedSection> popBatch(
            int budget,
            long currentEpoch,
            BooleanSupplier closedSupplier,
            Consumer<TerrainCoordinator.SectionCoordKey> onRemovedKey) {
        synchronized (lock) {
            if (heapNeedsResort && !backgroundHeap.isEmpty()) {
                List<TerrainCoordinator.QueuedSection> current = new ArrayList<>(queuedByCoord.values());
                backgroundHeap.clear();
                backgroundHeap.addAll(current);
                heapNeedsResort = false;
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
                TerrainCoordinator.SectionCoordKey key = new TerrainCoordinator.SectionCoordKey(
                        heapTop.sectionX(), heapTop.sectionY(), heapTop.sectionZ());
                TerrainCoordinator.QueuedSection current = queuedByCoord.get(key);
                if (current == null || current.seq() != heapTop.seq() || current.epoch() != currentEpoch) {
                    continue;
                }
                queuedByCoord.remove(key);
                if (onRemovedKey != null) {
                    onRemovedKey.accept(key);
                }
                if (isStaleSection(current.sectionX(), current.sectionZ())) {
                    continue;
                }
                batch.add(current);
            }
            return batch;
        }
    }

    void requeueTail(
            List<TerrainCoordinator.QueuedSection> batch,
            int startIndex,
            LongSupplier epochSupplier,
            BooleanSupplier closedSupplier,
            Consumer<TerrainCoordinator.SectionCoordKey> onNewKey) {
        synchronized (lock) {
            long currentEpoch = epochSupplier.getAsLong();
            for (int i = startIndex; i < batch.size(); i++) {
                TerrainCoordinator.QueuedSection item = batch.get(i);
                if (item.epoch() != currentEpoch || closedSupplier.getAsBoolean()) {
                    continue;
                }
                TerrainCoordinator.SectionCoordKey key =
                        new TerrainCoordinator.SectionCoordKey(item.sectionX(), item.sectionY(), item.sectionZ());
                if (queuedByCoord.putIfAbsent(key, item) == null) {
                    if (onNewKey != null) {
                        onNewKey.accept(key);
                    }
                    backgroundHeap.add(item);
                }
            }
        }
    }

    void clear() {
        synchronized (lock) {
            queuedByCoord.clear();
            backgroundHeap.clear();
            heapNeedsResort = false;
        }
    }

    int size() {
        return queuedByCoord.size();
    }

    boolean isEmpty() {
        return queuedByCoord.isEmpty();
    }
}
