package dev.voxelc.debug.fabric;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for {@link StatefulActionMutex} FIFO queueing and {@code failIfBusy} fast-fail. */
final class StatefulActionMutexTest {

    @Test
    void serializesOverlappingTasksInStrictFifoOrderAndSupportsFailIfBusy() throws Exception {
        StatefulActionMutex mutex = new StatefulActionMutex();
        List<String> events = Collections.synchronizedList(new ArrayList<>());

        CompletableFuture<String> gate1 = new CompletableFuture<>();
        CompletableFuture<String> f1 = mutex.submit("cmd", false, () -> "BUSY", () -> {
            events.add("start:1");
            return gate1.whenComplete((_, _) -> events.add("end:1"));
        });
        assertTrue(mutex.isBusy());
        assertEquals("cmd", mutex.activeActionName());

        // failIfBusy=true immediately returns BUSY without queuing
        String busyRes = mutex.submit("compare", true, () -> "BUSY", () -> {
            events.add("should_not_run");
            return CompletableFuture.completedFuture("OK");
        }).get(2, TimeUnit.SECONDS);
        assertEquals("BUSY", busyRes);

        // failIfBusy=false queues behind task 1
        CompletableFuture<String> f2 = mutex.submit("compare", false, () -> "BUSY", () -> {
            events.add("start:2");
            return CompletableFuture.completedFuture("ok2");
        });
        CompletableFuture<String> f3 = mutex.submit("profile", false, () -> "BUSY", () -> {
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
}
