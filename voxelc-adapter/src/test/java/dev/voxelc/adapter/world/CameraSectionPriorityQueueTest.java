package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link CameraSectionPriorityQueue} covering flight-aware priority scoring,
 * coordinate deduplication, stale-section culling, and concurrent batch pop/requeue.
 */
final class CameraSectionPriorityQueueTest {

    @Test
    void prioritizesForwardSectionsOverBehindSectionsAtEqualDistance() {
        CameraSectionPriorityQueue queue = new CameraSectionPriorityQueue();
        queue.updateCameraState(0, 0, 0, 0.0, 0.0, 1.0, 16);

        double forwardScore = queue.priorityScore(0, 0, 5);
        double sideScore = queue.priorityScore(5, 0, 0);
        double behindScore = queue.priorityScore(0, 0, -5);

        assertTrue(
                forwardScore < sideScore,
                "Forward section should have lower score (higher priority) than side");
        assertTrue(sideScore < behindScore, "Side section should have lower score than behind");

        queue.enqueue(new TerrainCoordinator.QueuedSection(0, 0, -5, 1L, 0L, () -> null), _ -> {});
        queue.enqueue(new TerrainCoordinator.QueuedSection(5, 0, 0, 1L, 1L, () -> null), _ -> {});
        queue.enqueue(new TerrainCoordinator.QueuedSection(0, 0, 5, 1L, 2L, () -> null), _ -> {});

        List<TerrainCoordinator.QueuedSection> popped = queue.popBatch(3, 1L, () -> false, _ -> {});
        assertEquals(3, popped.size());
        assertEquals(5, popped.getFirst().sectionZ());
        assertEquals(5, popped.get(1).sectionX());
        assertEquals(-5, popped.get(2).sectionZ());
    }

    @Test
    void deduplicatesCoordinatesKeepingLatestSequenceAndFiltersStaleSections() {
        CameraSectionPriorityQueue queue = new CameraSectionPriorityQueue();
        queue.updateCameraState(0, 0, 0, 0.0, 0.0, 1.0, 4);

        AtomicInteger added = new AtomicInteger();
        AtomicInteger removed = new AtomicInteger();

        // Enqueue (1, 0, 1) twice: only first increments tracked count, latest seq wins.
        queue.enqueue(
                new TerrainCoordinator.QueuedSection(1, 0, 1, 1L, 10L, () -> null),
                _ -> added.incrementAndGet());
        queue.enqueue(
                new TerrainCoordinator.QueuedSection(1, 0, 1, 1L, 20L, () -> null),
                _ -> added.incrementAndGet());
        // Enqueue stale section beyond retention distance 4.
        queue.enqueue(
                new TerrainCoordinator.QueuedSection(6, 0, 0, 1L, 30L, () -> null),
                _ -> added.incrementAndGet());

        assertEquals(2, added.get());
        assertEquals(2, queue.size());
        assertTrue(queue.isStaleSection(6, 0));
        assertFalse(queue.isStaleSection(4, 4));

        List<TerrainCoordinator.QueuedSection> popped =
                queue.popBatch(10, 1L, () -> false, _ -> removed.incrementAndGet());
        assertEquals(1, popped.size());
        assertEquals(20L, popped.getFirst().seq());
        assertEquals(2, removed.get());
        assertEquals(0, queue.size());
    }

    @Test
    void requeueTailRestoresUnpushedItemsAndHandlesConcurrentUpdates() throws Exception {
        CameraSectionPriorityQueue queue = new CameraSectionPriorityQueue();
        queue.updateCameraSection(0, 0, 0);

        for (int i = 0; i < 6; i++) {
            queue.enqueue(
                    new TerrainCoordinator.QueuedSection(i, 0, 0, 1L, i, () -> null), _ -> {});
        }
        List<TerrainCoordinator.QueuedSection> popped = queue.popBatch(6, 1L, () -> false, _ -> {});
        assertEquals(6, popped.size());
        assertEquals(0, queue.size());

        queue.requeueTail(popped, 3, () -> 1L, () -> false, _ -> {});
        assertEquals(3, queue.size());

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> errors = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            final int tid = t;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 50; i++) {
                        queue.updateCameraSection(tid, 0, i % 5);
                        queue.enqueue(
                                new TerrainCoordinator.QueuedSection(
                                        tid, 0, i, 1L, tid * 100L + i, () -> null),
                                _ -> {});
                        queue.popBatch(2, 1L, () -> false, _ -> {});
                    }
                } catch (Throwable ex) {
                    synchronized (errors) {
                        errors.add(ex);
                    }
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        assertTrue(errors.isEmpty(), "Concurrent operations must not throw: " + errors);
    }

    @Test
    void trimsFarthestSectionsWhenExceedingMaxQueuedSections() {
        CameraSectionPriorityQueue queue = new CameraSectionPriorityQueue(8);
        queue.updateCameraState(0, 0, 0, 0.0, 0.0, 1.0, 64);

        AtomicInteger added = new AtomicInteger();
        AtomicInteger removed = new AtomicInteger();
        for (int z = 1; z <= 20; z++) {
            queue.enqueue(
                    new TerrainCoordinator.QueuedSection(0, 0, z, 1L, z, () -> null),
                    _ -> added.incrementAndGet());
        }
        assertEquals(20, added.get());

        List<TerrainCoordinator.QueuedSection> popped =
                queue.popBatch(1, 1L, () -> false, _ -> removed.incrementAndGet());
        assertEquals(1, popped.size());
        assertEquals(1, popped.getFirst().sectionZ(), "Closest section must be popped first");
        assertEquals(
                7,
                queue.size(),
                "Queue must trim excess farthest sections down to maxQueuedSections - popped");
        assertEquals(13, removed.get(), "1 popped + 12 trimmed sections must invoke onRemovedKey");
    }
}
