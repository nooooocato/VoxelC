package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.BitSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Unit and MPMC concurrency stress tests for lock-free {@link BoundedArrayPool}. */
final class BoundedArrayPoolTest {

    @Test
    void fifoCapacityBoundsClearAndNullRejection() {
        assertThrows(IllegalArgumentException.class, () -> new BoundedArrayPool<>(0));
        assertThrows(IllegalArgumentException.class, () -> new BoundedArrayPool<>(3));

        BoundedArrayPool<Integer> pool = new BoundedArrayPool<>(4);
        assertEquals(0, pool.size());
        assertFalse(pool.isFull());
        assertNull(pool.poll());
        assertFalse(pool.offer(null));

        assertTrue(pool.offer(10));
        assertTrue(pool.offer(20));
        assertTrue(pool.offer(30));
        assertTrue(pool.offer(40));
        assertTrue(pool.isFull());
        assertEquals(4, pool.size());
        assertFalse(pool.offer(50));

        assertEquals(10, pool.poll());
        assertEquals(20, pool.poll());
        assertEquals(2, pool.size());
        assertFalse(pool.isFull());

        assertTrue(pool.offer(50));
        assertTrue(pool.offer(60));
        assertTrue(pool.isFull());
        assertEquals(30, pool.poll());
        pool.clear();
        assertEquals(0, pool.size());
        assertNull(pool.poll());
    }

    @Test
    void concurrentMpmcProducersAndConsumersPreserveUniquenessAndZeroDrops() throws Exception {
        BoundedArrayPool<Integer> pool = new BoundedArrayPool<>(64);
        int producers = 4;
        int itemsPerProducer = 2_000;
        int totalItems = producers * itemsPerProducer;
        AtomicInteger consumed = new AtomicInteger();
        BitSet seen = new BitSet(totalItems);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(producers + 2);

        try (ExecutorService exec = Executors.newFixedThreadPool(producers + 2)) {
            for (int p = 0; p < producers; p++) {
                int base = p * itemsPerProducer;
                exec.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < itemsPerProducer; i++) {
                            Integer val = base + i;
                            while (!pool.offer(val)) {
                                Thread.onSpinWait();
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            for (int c = 0; c < 2; c++) {
                exec.submit(() -> {
                    try {
                        start.await();
                        while (consumed.get() < totalItems) {
                            Integer v = pool.poll();
                            if (v != null) {
                                synchronized (seen) {
                                    assertFalse(seen.get(v), "Duplicate item popped: " + v);
                                    seen.set(v);
                                }
                                consumed.incrementAndGet();
                            } else {
                                Thread.onSpinWait();
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(
                    done.await(15, TimeUnit.SECONDS),
                    "MPMC stress test must finish without deadlock");
        }
        assertEquals(totalItems, consumed.get());
        assertEquals(totalItems, seen.cardinality());
        assertEquals(0, pool.size());
    }
}
