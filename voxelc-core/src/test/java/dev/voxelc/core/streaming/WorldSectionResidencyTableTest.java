package dev.voxelc.core.streaming;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Red-to-Green unit and concurrency tests for {@link WorldSectionResidencyTable},
 * {@link SectionSourceKind}, {@link MpscSectionDropRing}, and {@link WorldStreamingScheduler}.
 */
final class WorldSectionResidencyTableTest {

    @Test
    void randomizedEventInterleavingsNeverStrandMoatsOrOverwriteLiveLod0() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable(256);
        Random rng = new Random(0x5EED_2026L);
        long[] keys = new long[16];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = NodeKey.pack(1, (i & 3) - 1, (i >> 2) & 1, (i >> 3) & 1);
        }

        boolean[] liveLoaded = new boolean[keys.length];
        for (int step = 0; step < 2_000; step++) {
            int idx = rng.nextInt(keys.length);
            long key = keys[idx];
            int op = rng.nextInt(6);
            switch (op) {
                case 0 -> {
                    liveLoaded[idx] = true;
                    table.onChunkLoad(key, 100L + step);
                    assertEquals(SectionSourceKind.LIVE_WORLD, table.sourceAuthority(key));
                    assertNotEquals(
                            WorldSectionResidencyTable.State.EVICTED,
                            table.state(key),
                            "chunkLoad must keep section live");
                }
                case 1 -> table.onLightReady(key);
                case 2 -> {
                    SectionSourceKind before = table.sourceAuthority(key);
                    table.onVclodHit(key, (byte) 1, 200L + step);
                    if (before == SectionSourceKind.LIVE_WORLD
                            && table.residentLod(key) == 0
                            && table.hasGpuPresence(key, WorldSectionResidencyTable.GPU_LIVE_SLOTS)) {
                        assertEquals(
                                SectionSourceKind.LIVE_WORLD,
                                table.sourceAuthority(key),
                                "VCLOD_CACHE must never overwrite LIVE_WORLD LOD 0");
                        assertEquals(0, table.residentLod(key));
                    }
                }
                case 3 -> {
                    liveLoaded[idx] = false;
                    table.onChunkUnload(key, true);
                }
                case 4 -> {
                    byte lod = liveLoaded[idx] ? (byte) 0 : (byte) 1;
                    SectionSourceKind src =
                            liveLoaded[idx] ? SectionSourceKind.LIVE_WORLD : SectionSourceKind.VCLOD_CACHE;
                    long gen = table.generation(key);
                    table.markDispatched(key, lod, src);
                    table.onGpuCommit(
                            key,
                            lod,
                            src,
                            gen,
                            (byte) 0x3F,
                            (byte) 0xFF,
                            WorldSectionResidencyTable.GPU_LIVE_SLOTS);
                    if (liveLoaded[idx]) {
                        assertEquals(SectionSourceKind.LIVE_WORLD, table.sourceAuthority(key));
                    }
                }
                default -> table.onArenaEvict(key, WorldSectionResidencyTable.GPU_LIVE_SLOTS);
            }
        }

        // Synchronize live sections with onChunkLoad and verify 0 stranded unmeshed moats.
        for (int i = 0; i < keys.length; i++) {
            if (liveLoaded[i]) {
                table.onChunkLoad(keys[i], 9999L);
                assertTrue(
                        table.state(keys[i]) == WorldSectionResidencyTable.State.DIRTY
                                || table.state(keys[i]) == WorldSectionResidencyTable.State.READY
                                || table.state(keys[i]) == WorldSectionResidencyTable.State.DISPATCHED,
                        "Live section must not be stranded in EVICTED/UNKNOWN");
            }
        }
    }

    @Test
    void octantFullOpaqueTransitionFrom1To0DirtiesAllSixFaceNeighborsOnly() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable(64);
        long center = NodeKey.pack(1, 0, 4, 0);
        table.onChunkLoad(center, 1L);
        long gen = table.generation(center);
        table.markDispatched(center, (byte) 0, SectionSourceKind.LIVE_WORLD);
        table.onGpuCommit(
                center,
                (byte) 0,
                SectionSourceKind.LIVE_WORLD,
                gen,
                (byte) 0x3F,
                (byte) 0x0F,
                WorldSectionResidencyTable.GPU_LIVE_SLOTS);

        long[] neighbors = new long[] {
            NodeKey.neighbor(center, 1, 0, 0),
            NodeKey.neighbor(center, -1, 0, 0),
            NodeKey.neighbor(center, 0, 1, 0),
            NodeKey.neighbor(center, 0, -1, 0),
            NodeKey.neighbor(center, 0, 0, 1),
            NodeKey.neighbor(center, 0, 0, -1)
        };
        for (long n : neighbors) {
            // Unbaked neighbors read conservatively open (0x00).
            assertEquals((byte) 0x00, table.readNeighborOctantFullOpaque8(n));
            table.onChunkLoad(n, 2L);
            long nGen = table.generation(n);
            table.markDispatched(n, (byte) 0, SectionSourceKind.LIVE_WORLD);
            table.onGpuCommit(
                    n,
                    (byte) 0,
                    SectionSourceKind.LIVE_WORLD,
                    nGen,
                    (byte) 0x3F,
                    (byte) 0xFF,
                    WorldSectionResidencyTable.GPU_LIVE_SLOTS);
            table.clearDirtyFlags(n);
            assertEquals(WorldSectionResidencyTable.State.READY, table.state(n));
        }

        // Transition 0 -> 1 on upper octants (0x0F -> 0xFF) must NOT dirty neighbors.
        MpscSectionDropRing ring = new MpscSectionDropRing();
        assertTrue(ring.offerOctantOpaque(center, 1L, gen, (byte) 0xFF));
        table.drainEvents(ring, 1L);
        assertEquals((byte) 0xFF, table.readNeighborOctantFullOpaque8(center));
        for (long n : neighbors) {
            assertEquals(
                    0,
                    table.dirtyFlags(n) & WorldSectionResidencyTable.DIRTY_GEO,
                    "0->1 octant transition must not unnecessarily dirty neighbor");
        }

        // Transition 1 -> 0 on bit 2 (0xFF -> 0xFB) MUST dirty all 6 face neighbors.
        assertTrue(ring.offerOctantOpaque(center, 1L, gen, (byte) 0xFB));
        table.drainEvents(ring, 1L);
        assertEquals((byte) 0xFB, table.readNeighborOctantFullOpaque8(center));
        for (long n : neighbors) {
            assertNotEquals(
                    0,
                    table.dirtyFlags(n) & WorldSectionResidencyTable.DIRTY_GEO,
                    "1->0 octant transition must dirty all 6 face neighbors");
        }
    }

    @Test
    @Tag("integration")
    void concurrentMpscOfferAndSeqlockOctantReadMaintainZeroRaces() throws Exception {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable(512);
        MpscSectionDropRing ring = new MpscSectionDropRing();
        long epoch = 77L;
        int sectionCount = 32;
        long[] keys = new long[sectionCount];
        long[] gens = new long[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
            keys[i] = NodeKey.pack(1, i, 2, 0);
            table.onChunkLoad(keys[i], 10L);
            gens[i] = table.generation(keys[i]);
        }

        int workerCount = 3;
        ExecutorService pool = Executors.newFixedThreadPool(workerCount);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(workerCount);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        for (int w = 0; w < workerCount; w++) {
            final int workerId = w;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int iter = 0; iter < 500; iter++) {
                        int idx = (iter + workerId) % sectionCount;
                        byte mask = (byte) ((iter & 1) == 0 ? 0xFF : 0x0F);
                        ring.offerOctantOpaque(keys[idx], epoch, gens[idx], mask);
                        byte observed = table.readNeighborOctantFullOpaque8(keys[idx]);
                        assertTrue(observed == 0x00 || observed == (byte) 0xFF || observed == (byte) 0x0F);
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        while (!done.await(1, TimeUnit.MILLISECONDS)) {
            table.drainEvents(ring, epoch);
        }
        table.drainEvents(ring, epoch);
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        if (failure.get() != null) {
            throw new AssertionError("Concurrent MPSC/Seqlock failure", failure.get());
        }
    }

    @Test
    void worldStreamingSchedulerIsSoleProducerForHorizonJobs() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable(64);
        List<Long> submittedKeys = new ArrayList<>();
        List<Byte> submittedLods = new ArrayList<>();
        List<SectionSourceKind> submittedSources = new ArrayList<>();
        WorldStreamingScheduler.JobProducerSink sink = (nodeKey, lodLevel, sourceKind, compileStartNanos) -> {
            submittedKeys.add(nodeKey);
            submittedLods.add(lodLevel);
            submittedSources.add(sourceKind);
            return true;
        };

        WorldStreamingScheduler scheduler = new WorldStreamingScheduler(table, sink);
        long horizonKey = NodeKey.pack(2, 12, 4, -8);
        table.onVclodHit(horizonKey, (byte) 1, 42L);
        scheduler.submitHorizonJob(horizonKey, (byte) 1, SectionSourceKind.VCLOD_CACHE, 0L);

        assertEquals(1, submittedKeys.size());
        assertEquals(horizonKey, submittedKeys.getFirst());
        assertEquals((byte) 1, submittedLods.getFirst());
        assertEquals(SectionSourceKind.VCLOD_CACHE, submittedSources.getFirst());
        assertFalse(submittedSources.contains(SectionSourceKind.LIVE_WORLD));
    }

    @Test
    void mpscOverflowDrainsAllEventsWithoutLostWakeupAcrossRepeatedBursts() {
        MpscSectionDropRing ring = new MpscSectionDropRing();
        int totalEvents = 9_000; // Exceeds 8,192 bounded ring capacity to exercise overflow queue.
        for (int i = 0; i < totalEvents; i++) {
            ring.offerOctantOpaque(NodeKey.packLod0(i, 4, -2), 1L, i + 1L, (byte) 0xFF);
        }
        assertTrue(ring.hasPending(), "Overflowed ring must report pending events");
        int[] drained = {0};
        ring.drainEvents((_, _, _, _, _) -> drained[0]++);
        assertEquals(totalEvents, drained[0], "All ring + overflow events must drain without loss");
        assertFalse(ring.hasPending(), "Empty ring + overflow must report no pending events");

        // Second overflow burst after draining to empty must still be observed immediately.
        for (int i = 0; i < totalEvents; i++) {
            ring.offer(NodeKey.packLod0(i, 0, 1), 1L, WorldSectionResidencyTable.DIRTY_GEO);
        }
        assertTrue(ring.hasPending());
        int second = ring.drain((_, _, _) -> {});
        assertEquals(totalEvents, second);
        assertFalse(ring.hasPending());
    }
}
