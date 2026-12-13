package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.Stream1QuadList;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 &amp; L2 tests verifying {@link CowSectionSnapshot}'s refcounted release-on-drop bounded halo
 * buffer pool and zero-leak cleanup across cancelled, pruned, and overwritten tasks.
 */
final class CowSnapshotPoolTest {

    @BeforeAll
    static void bootstrapMc() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @SuppressWarnings("unchecked")
    private static CowSectionSnapshot newPooledTestSnapshot(int sx, int sy, int sz) {
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        PalettedContainer<BlockState>[] states = new PalettedContainer[27];
        PalettedContainer<BlockState> center = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        center.set(0, 0, 0, Blocks.STONE.defaultBlockState());
        states[CowSectionSnapshot.neighborIndex(0, 0, 0)] = center;
        PalettedContainer<BlockState> east = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        east.set(0, 0, 0, Blocks.OAK_LOG.defaultBlockState());
        states[CowSectionSnapshot.neighborIndex(1, 0, 0)] = east;
        PalettedContainerRO<HolderPlaceholder> unused = null;
        PalettedContainerRO[] biomes = new PalettedContainerRO[27];
        DataLayer[] sky = new DataLayer[27];
        DataLayer[] block = new DataLayer[27];
        return CowSectionSnapshot.fromContainers(
                sx, sy, sz, -64, 384, 1L, 1L, false, 2, states, biomes, sky, block);
    }

    private interface HolderPlaceholder {}

    @Test
    void retainAndReleaseHonorRefcountAndRecycleBuffersCleanly() {
        CowSectionSnapshot.clearHaloPoolForTest();
        CowSectionSnapshot snap = newPooledTestSnapshot(1, 2, 3);
        assertFalse(snap.isReleased());

        snap.retain();
        snap.release();
        assertFalse(snap.isReleased(), "Extra retain must keep snapshot live until final release");
        assertEquals(0, CowSectionSnapshot.pooledLightHaloCount());

        snap.release();
        assertTrue(snap.isReleased(), "Final release must recycle buffers to bounded pool");
        assertTrue(CowSectionSnapshot.pooledLightHaloCount() >= 1);
        assertTrue(CowSectionSnapshot.pooledBorderArrayCount() >= 1);
        assertThrows(IllegalStateException.class, snap::retain,
                "Retaining an already-released snapshot must fail loudly");
    }

    @Test
    void prunedAndCancelledCoordinatorTasksReleaseSnapshotsAutomatically() throws Exception {
        CowSectionSnapshot.clearHaloPoolForTest();
        CowSectionSnapshot snapOverwrite1 = newPooledTestSnapshot(4, 4, 4);
        CowSectionSnapshot snapOverwrite2 = newPooledTestSnapshot(4, 4, 4);
        CowSectionSnapshot snapUnload = newPooledTestSnapshot(9, 4, 9);

        try (TerrainCoordinator coordinator = new TerrainCoordinator(
                1, 0, 64L * 1024L * 1024L, 128, 16)) {
            CountDownLatch gate = new CountDownLatch(1);
            // Saturate both in-flight slots (maxInFlight = mesherThreads * 2 = 2) so later tasks sit in priorityQueue.
            for (int b = 0; b < 2; b++) {
                coordinator.enqueuePackedSection(0, 0, b, false, 0L, () -> {
                    try {
                        gate.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return BackgroundSectionPacker.emptyAirPayload((byte) 0);
                });
            }

            // Overwrite same section coordinate -> first queued snapshot must be released immediately on drop.
            coordinator.enqueuePackedSection(4, 4, 4, false, 0L,
                    CowSectionSnapshot.wrapReleaseTask(snapOverwrite1,
                            _ -> BackgroundSectionPacker.emptyAirPayload((byte) 0)));
            coordinator.enqueuePackedSection(4, 4, 4, false, 0L,
                    CowSectionSnapshot.wrapReleaseTask(snapOverwrite2,
                            _ -> BackgroundSectionPacker.emptyAirPayload((byte) 0)));
            assertTrue(snapOverwrite1.isReleased(), "Overwritten queued task must release snapshot immediately");

            // Chunk unload purges queued column task -> must release snapUnload before execution.
            coordinator.enqueuePackedSection(9, 4, 9, false, 0L,
                    CowSectionSnapshot.wrapReleaseTask(snapUnload,
                            _ -> BackgroundSectionPacker.emptyAirPayload((byte) 0)));
            coordinator.onChunkUnload(9, 9);
            assertTrue(snapUnload.isReleased(), "Chunk-unloaded queued task must release snapshot immediately");

            // World switch discards remaining queued tasks -> snapOverwrite2 must release cleanly.
            coordinator.onWorldSwitch();
            assertTrue(snapOverwrite2.isReleased(), "World-switch purge must release queued snapshot immediately");
            gate.countDown();
        }
    }

    @Test
    @Tag("integration")
    void steadyStatePooledAcquisitionAndReleaseAllocatesZeroHaloArrays() {
        CowSectionSnapshot.clearHaloPoolForTest();
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        PalettedContainer<BlockState>[] states = new PalettedContainer[27];
        states[CowSectionSnapshot.neighborIndex(0, 0, 0)] =
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        PalettedContainerRO[] biomes = new PalettedContainerRO[27];
        DataLayer[] sky = new DataLayer[27];
        DataLayer[] block = new DataLayer[27];

        // Warm pool with 1 capture/release cycle before measuring halo pool growth.
        CowSectionSnapshot warm = CowSectionSnapshot.fromContainers(
                0, 0, 0, -64, 384, 1L, 1L, false, 0, states, biomes, sky, block);
        warm.release();
        int pooledBefore = CowSectionSnapshot.pooledLightHaloCount();

        for (int i = 0; i < 64; i++) {
            CowSectionSnapshot s = CowSectionSnapshot.fromContainers(
                    0, 0, 0, -64, 384, 1L, i + 2L, false, 0, states, biomes, sky, block);
            s.release();
        }
        assertEquals(pooledBefore, CowSectionSnapshot.pooledLightHaloCount(),
                "Steady-state acquire+release must reuse pooled halo arrays without pool growth");
    }

    @Test
    @Tag("integration")
    void highPrioritySyncAndAsyncPackedTasksKeepSnapshotAliveThroughPackingBeforeRelease() throws Exception {
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        PalettedContainer<BlockState>[] states = new PalettedContainer[27];
        states[CowSectionSnapshot.neighborIndex(0, 0, 0)] =
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        PalettedContainerRO[] biomes = new PalettedContainerRO[27];
        DataLayer[] sky = new DataLayer[27];
        DataLayer[] block = new DataLayer[27];

        CowSectionSnapshot syncSnap = CowSectionSnapshot.fromContainers(
                2, 4, 3, -64, 384, 1L, 1L, false, 0, states, biomes, sky, block);
        CowSectionSnapshot asyncSnap = CowSectionSnapshot.fromContainers(
                3, 4, 3, -64, 384, 1L, 2L, false, 0, states, biomes, sky, block);

        java.util.concurrent.atomic.AtomicBoolean syncAliveDuringPack = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean asyncAliveDuringPack = new java.util.concurrent.atomic.AtomicBoolean();
        CountDownLatch asyncDone = new CountDownLatch(1);

        try (TerrainCoordinator coordinator = new TerrainCoordinator(1, 16L * 1024L * 1024L, 16)) {
            coordinator.enqueuePackedSectionSync(2, 4, 3, 0L,
                    CowSectionSnapshot.wrapReleaseTask(syncSnap, s -> {
                        syncAliveDuringPack.set(!s.isReleased());
                        return BackgroundSectionPacker.emptyAirPayload(0);
                    }));
            assertTrue(syncAliveDuringPack.get(),
                    "Sync high-priority packed task must run extract+pack before CowSectionSnapshot.release()");
            assertTrue(syncSnap.isReleased(),
                    "Sync high-priority packed task must release snapshot right after packing");
            org.junit.jupiter.api.Assertions.assertNotNull(
                    coordinator.pollSyncUpload(), "Sync packed upload must be immediately available");

            coordinator.enqueuePackedSection(3, 4, 3, true, 0L,
                    CowSectionSnapshot.wrapReleaseTask(asyncSnap, s -> {
                        asyncAliveDuringPack.set(!s.isReleased());
                        asyncDone.countDown();
                        return BackgroundSectionPacker.emptyAirPayload(0);
                    }));
            assertTrue(asyncDone.await(5, TimeUnit.SECONDS), "Async high-priority packed task must finish");
            assertTrue(asyncAliveDuringPack.get(),
                    "Async high-priority packed task must run extract+pack before CowSectionSnapshot.release()");
            // Wait briefly for wrapReleaseTask finally block to complete release() after countDown.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!asyncSnap.isReleased() && System.nanoTime() < deadline) {
                Thread.yield();
            }
            assertTrue(asyncSnap.isReleased(),
                    "Async high-priority packed task must release snapshot right after packing");
        }
    }

    @Test
    @Tag("integration")
    void concurrentSupplierCloseDuringWorkerExecutionNeverThrowsOrFreesEarly() throws Exception {
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        PalettedContainer<BlockState>[] states = new PalettedContainer[27];
        states[CowSectionSnapshot.neighborIndex(0, 0, 0)] =
                new PalettedContainer<>(Blocks.STONE.defaultBlockState(), strategy);
        PalettedContainerRO[] biomes = new PalettedContainerRO[27];
        DataLayer[] sky = new DataLayer[27];
        DataLayer[] block = new DataLayer[27];

        CowSectionSnapshot snap = CowSectionSnapshot.fromContainers(
                4, 4, 4, -64, 384, 1L, 10L, false, 0, states, biomes, sky, block);
        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch cancelDone = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean retainSucceeded = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<Throwable> workerError =
                new java.util.concurrent.atomic.AtomicReference<>();

        var supplier = CowSectionSnapshot.wrapReleaseTask(snap, s -> {
            workerEntered.countDown();
            try {
                assertTrue(cancelDone.await(3, TimeUnit.SECONDS));
                // Simulates CowSectionStreamDriver.scheduleLiveLod1Archive calling retain() after main-thread cancel!
                s.retain();
                retainSucceeded.set(true);
                s.release();
                return "ok";
            } catch (Throwable t) {
                workerError.set(t);
                return null;
            }
        });

        Thread worker = new Thread(supplier::get, "test-cow-concurrent-worker");
        worker.start();
        assertTrue(workerEntered.await(3, TimeUnit.SECONDS));
        // Main thread cancels/supersedes the task while worker is mid-execution!
        CowSectionSnapshot.releaseIfAutoCloseable(supplier);
        cancelDone.countDown();
        worker.join(3000);

        org.junit.jupiter.api.Assertions.assertNull(workerError.get(),
                "Concurrent cancel must never cause IllegalStateException on snapshot.retain()");
        assertTrue(retainSucceeded.get(), "Snapshot must stay retainable while worker executes");
        assertTrue(snap.isReleased(), "Snapshot must release cleanly once worker exits");

        // Invoking supplier.get() AFTER cancellation must return null cleanly without throwing.
        CowSectionSnapshot cancelledSnap = CowSectionSnapshot.fromContainers(
                5, 4, 5, -64, 384, 1L, 11L, false, 0, states, biomes, sky, block);
        var cancelledSupplier = CowSectionSnapshot.wrapReleaseTask(cancelledSnap, _ -> "should-not-run");
        CowSectionSnapshot.releaseIfAutoCloseable(cancelledSupplier);
        org.junit.jupiter.api.Assertions.assertNull(cancelledSupplier.get(),
                "Cancelled supplier must return null without executing on a released snapshot");
    }
}
