package dev.voxelc.core.vulkan.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Red-phase tests for {@link DeferredCloseQueue} (FR-1: 3-frame deferred PSO destruction).
 */
final class DeferredCloseQueueTest {

    @Test
    void closesRetiredEntriesOnlyAfterThreeFramesAndOnShutdown() {
        List<String> closed = new ArrayList<>();
        DeferredCloseQueue<AutoCloseable> queue = new DeferredCloseQueue<>(3);

        queue.retire(() -> closed.add("pso-1"), 10L);
        assertEquals(List.of(), closed);

        queue.drainExpired(11L);
        queue.drainExpired(12L);
        assertEquals(List.of(), closed, "must not close before 3 frames have elapsed");

        queue.drainExpired(13L);
        assertEquals(List.of("pso-1"), closed, "must close once frameIndex - retiredAt >= 3");

        queue.retire(() -> closed.add("pso-2"), 20L);
        queue.close();
        assertEquals(List.of("pso-1", "pso-2"), closed, "close() must drain all remaining entries");
    }

    @Test
    void rejectsNegativeFramesInFlight() {
        assertThrows(IllegalArgumentException.class, () -> new DeferredCloseQueue<>(-1));
    }
}
