package dev.voxelc.core.streaming;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link StreamingFreezeState} finite-state transitions, freeze-origin anchoring,
 * deferred chunk-unload tracking, and single-shot unfreeze reconciliation.
 */
class StreamingFreezeStateTest {

    @Test
    void defaultsToLiveAndLocksOriginOnFreezeWithoutDriftingOnDuplicateFreeze() {
        StreamingFreezeState state = new StreamingFreezeState();
        assertEquals(StreamingFreezeState.Mode.LIVE, state.mode());
        assertFalse(state.isFrozen());
        assertFalse(state.consumeReconcilePending());

        assertTrue(state.freeze(128.5, 92.0, -340.25, 100L));
        assertEquals(StreamingFreezeState.Mode.FROZEN, state.mode());
        assertTrue(state.isFrozen());
        assertEquals(128.5, state.originX());
        assertEquals(92.0, state.originY());
        assertEquals(-340.25, state.originZ());
        assertEquals(100L, state.frozenAtFrame());

        // Duplicate freeze preserves the original freeze origin.
        assertFalse(state.freeze(999.0, 200.0, 999.0, 105L));
        assertEquals(128.5, state.originX());
        assertEquals(92.0, state.originY());
        assertEquals(-340.25, state.originZ());
        assertEquals(100L, state.frozenAtFrame());
    }

    @Test
    void unfreezeEntersReconcilingAndConsumesReconcileFlagExactlyOnce() {
        StreamingFreezeState state = new StreamingFreezeState();
        assertFalse(state.unfreeze(10L), "Unfreezing while LIVE is a no-op");

        state.freeze(10.0, 64.0, 20.0, 20L);
        assertTrue(state.unfreeze(45L));
        assertEquals(StreamingFreezeState.Mode.RECONCILING, state.mode());
        assertFalse(state.isFrozen());
        assertTrue(state.isReconcilePending());
        assertEquals(45L, state.unfrozenAtFrame());

        assertTrue(state.consumeReconcilePending());
        assertEquals(StreamingFreezeState.Mode.LIVE, state.mode());
        assertFalse(state.isReconcilePending());
        assertFalse(state.consumeReconcilePending());
    }

    @Test
    void deferredUnloadsDeduplicateWhileFrozenAndDrainCleanlyOnUnfreezeOrReset() {
        StreamingFreezeState state = new StreamingFreezeState();
        assertFalse(state.recordDeferredUnload(1, 2), "Must not queue deferred unloads while LIVE");

        state.freeze(0.0, 64.0, 0.0, 1L);
        assertTrue(state.recordDeferredUnload(3, -4));
        assertFalse(state.recordDeferredUnload(3, -4), "Duplicate chunk coords must deduplicate");
        assertTrue(state.recordDeferredUnload(-12, 8));
        assertEquals(2, state.deferredUnloadCount());

        state.unfreeze(2L);
        List<String> drained = new ArrayList<>();
        int count = state.drainDeferredUnloads((cx, cz) -> drained.add(cx + "," + cz));
        assertEquals(2, count);
        assertEquals(List.of("3,-4", "-12,8"), drained);
        assertEquals(0, state.deferredUnloadCount());

        // Reset clears both frozen state and queued unloads.
        state.freeze(5.0, 70.0, 5.0, 10L);
        state.recordDeferredUnload(9, 9);
        state.reset();
        assertEquals(StreamingFreezeState.Mode.LIVE, state.mode());
        assertFalse(state.isFrozen());
        assertFalse(state.isReconcilePending());
        assertEquals(0, state.deferredUnloadCount());
    }
}
