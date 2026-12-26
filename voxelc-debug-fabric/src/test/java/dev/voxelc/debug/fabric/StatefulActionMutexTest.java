package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link StatefulActionMutex} FIFO queueing, timeout/cancellation recovery, and
 * trampoline safety.
 */
final class StatefulActionMutexTest {

    @Test
    void serializesOverlappingTasksInStrictFifoOrderAndSupportsFailIfBusy() throws Exception {
        StatefulActionMutex mutex = new StatefulActionMutex();
        List<String> events = Collections.synchronizedList(new ArrayList<>());

        CompletableFuture<String> gate1 = new CompletableFuture<>();
        CompletableFuture<String> f1 =
                mutex.submit(
                        "cmd",
                        false,
                        () -> "BUSY",
                        () -> {
                            events.add("start:1");
                            return gate1.whenComplete((_, _) -> events.add("end:1"));
                        });
        assertTrue(mutex.isBusy());
        assertEquals("cmd", mutex.activeActionName());

        // failIfBusy=true immediately returns BUSY without queuing
        String busyRes =
                mutex.submit(
                                "compare",
                                true,
                                () -> "BUSY",
                                () -> {
                                    events.add("should_not_run");
                                    return CompletableFuture.completedFuture("OK");
                                })
                        .get(2, TimeUnit.SECONDS);
        assertEquals("BUSY", busyRes);

        // failIfBusy=false queues behind task 1
        CompletableFuture<String> f2 =
                mutex.submit(
                        "compare",
                        false,
                        () -> "BUSY",
                        () -> {
                            events.add("start:2");
                            return CompletableFuture.completedFuture("ok2");
                        });
        CompletableFuture<String> f3 =
                mutex.submit(
                        "profile",
                        false,
                        () -> "BUSY",
                        () -> {
                            events.add("start:3");
                            return CompletableFuture.completedFuture("ok3");
                        });
        assertEquals(2, mutex.queuedCount());
        assertFalse(f2.isDone());
        assertFalse(f3.isDone());

        gate1.complete("ok1");
        assertEquals("ok1", f1.get(2, TimeUnit.SECONDS));
        assertEquals("ok2", f2.get(2, TimeUnit.SECONDS));
        assertEquals("ok3", f3.get(2, TimeUnit.SECONDS));
        assertEquals(List.of("start:1", "end:1", "start:2", "start:3"), events);
        assertFalse(mutex.isBusy());
    }

    @Test
    void timesOutHungActionAndAdvancesQueueCleanly() throws Exception {
        StatefulActionMutex mutex = new StatefulActionMutex();
        CompletableFuture<String> hung = new CompletableFuture<>();
        CompletableFuture<String> f1 = mutex.submit("hung", false, 80L, () -> "BUSY", () -> hung);
        CompletableFuture<String> f2 =
                mutex.submit(
                        "next",
                        false,
                        2_000L,
                        () -> "BUSY",
                        () -> CompletableFuture.completedFuture("recovered"));

        ExecutionException ex =
                assertThrows(ExecutionException.class, () -> f1.get(2, TimeUnit.SECONDS));
        assertInstanceOf(TimeoutException.class, ex.getCause());
        assertEquals("recovered", f2.get(2, TimeUnit.SECONDS));
        assertFalse(mutex.isBusy());
    }

    @Test
    void cancellingActiveActionCancelsInnerFutureAndAdvancesQueue() throws Exception {
        StatefulActionMutex mutex = new StatefulActionMutex();
        CompletableFuture<String> inner = new CompletableFuture<>();
        CompletableFuture<String> f1 =
                mutex.submit("cancellable", false, 5_000L, () -> "BUSY", () -> inner);
        CompletableFuture<String> f2 =
                mutex.submit(
                        "after_cancel",
                        false,
                        5_000L,
                        () -> "BUSY",
                        () -> CompletableFuture.completedFuture("ran"));

        assertTrue(f1.cancel(true));
        assertTrue(
                inner.isCancelled(), "Cancelling outer future must cancel underlying inner future");
        assertEquals("ran", f2.get(2, TimeUnit.SECONDS));
        assertFalse(mutex.isBusy());
    }

    @Test
    void continuationSeesIdleStateAndTrampolineAvoidsStackOverflow() throws Exception {
        StatefulActionMutex mutex = new StatefulActionMutex();
        CompletableFuture<String> gate = new CompletableFuture<>();
        CompletableFuture<String> f1 = mutex.submit("first", false, () -> "BUSY", () -> gate);
        AtomicReference<String> followUp = new AtomicReference<>();
        CompletableFuture<Void> chained =
                f1.thenAccept(_ -> {
                    assertFalse(
                            mutex.isBusy(),
                            "activeActionName must be cleared before resultFuture completes");
                    followUp.set(
                            mutex.submit(
                                            "immediate",
                                            true,
                                            () -> "BUSY",
                                            () -> CompletableFuture.completedFuture("OK_NOT_BUSY"))
                                    .join());
                });
        gate.complete("done");
        chained.get(2, TimeUnit.SECONDS);
        assertEquals("OK_NOT_BUSY", followUp.get());

        // Stress 250 queued synchronous tasks behind an async gate (trampoline must not recurse
        // deeply)
        CompletableFuture<String> bulkGate = new CompletableFuture<>();
        mutex.submit("bulk_head", false, () -> "BUSY", () -> bulkGate);
        List<CompletableFuture<Integer>> bulk = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            int val = i;
            bulk.add(
                    mutex.submit(
                            "sync_" + val,
                            false,
                            () -> -1,
                            () -> CompletableFuture.completedFuture(val)));
        }
        bulkGate.complete("go");
        assertEquals(249, bulk.getLast().get(3, TimeUnit.SECONDS));
        assertFalse(mutex.isBusy());
    }
}
