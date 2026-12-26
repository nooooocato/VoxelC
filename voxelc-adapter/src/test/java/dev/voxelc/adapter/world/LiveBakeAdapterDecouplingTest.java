package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TDD tests for Task 2:
 *
 * <ul>
 *   <li>{@link CowSectionSnapshot#copyCoreAndCardinalBlockStateIds} single-pass palette-cached halo
 *       unpack parity;
 *   <li>{@link TerrainCoordinator#trySubmitCodecTask} priority ordering ({@code EDIT > VISIBLE >
 *       CODEC}), bounded backpressure shedding with zero snapshot leaks, and world-epoch
 *       cancellation;
 *   <li>{@link CowSectionStreamDriver#archiveLod1Section} zero-pack archival into {@link
 *       VclodRegionDiskCache}.
 * </ul>
 */
final class LiveBakeAdapterDecouplingTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    @SuppressWarnings("unchecked")
    void cowSnapshotBulkHaloCopyMatchesPerVoxelBlockStateIdBitForBit() {
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState dirt = Blocks.DIRT.defaultBlockState();
        BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        BlockState glass = Blocks.GLASS.defaultBlockState();
        BlockState shortGrass = Blocks.SHORT_GRASS.defaultBlockState();

        PalettedContainer<BlockState> center = new PalettedContainer<>(air, strategy);
        for (int y = 0; y <= 5; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    center.set(x, y, z, y == 5 ? grass : (y >= 3 ? dirt : stone));
                }
            }
        }
        center.set(4, 6, 4, shortGrass);
        center.set(8, 6, 8, glass);
        center.set(12, 5, 12, water);

        PalettedContainer<BlockState>[] states = new PalettedContainer[27];
        states[CowSectionSnapshot.neighborIndex(0, 0, 0)] = center;
        int[][] dirs = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        BlockState[] borderBlocks = {stone, dirt, shortGrass, stone, water, glass};
        for (int d = 0; d < dirs.length; d++) {
            PalettedContainer<BlockState> nb = new PalettedContainer<>(air, strategy);
            for (int a = 0; a < 16; a++) {
                for (int b = 0; b < 16; b++) {
                    int x = dirs[d][0] > 0 ? 0 : (dirs[d][0] < 0 ? 15 : a);
                    int y = dirs[d][1] > 0 ? 0 : (dirs[d][1] < 0 ? 15 : a);
                    int z = dirs[d][2] > 0 ? 0 : (dirs[d][2] < 0 ? 15 : b);
                    if (dirs[d][0] != 0) {
                        y = a;
                        z = b;
                    } else if (dirs[d][1] != 0) {
                        x = a;
                        z = b;
                    } else {
                        x = a;
                        y = b;
                    }
                    nb.set(x, y, z, borderBlocks[d]);
                }
            }
            states[CowSectionSnapshot.neighborIndex(dirs[d][0], dirs[d][1], dirs[d][2])] = nb;
        }

        DataLayer[] sky = new DataLayer[27];
        DataLayer[] blk = new DataLayer[27];
        Arrays.fill(sky, new DataLayer(15));
        Arrays.fill(blk, new DataLayer(0));
        CowSectionSnapshot cow =
                CowSectionSnapshot.fromContainers(
                        2,
                        4,
                        3,
                        -64,
                        384,
                        1L,
                        1L,
                        false,
                        0,
                        states,
                        new PalettedContainerRO[27],
                        sky,
                        blk);
        try {
            int[] bulkHalo = new int[VoxelSectionSnapshot.HALO_VOLUME];
            Arrays.fill(bulkHalo, -1);
            cow.copyCoreAndCardinalBlockStateIds(bulkHalo);

            // Verify every core voxel and all 6 cardinal border planes match blockStateId(x, y, z)
            // identically
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        assertEquals(
                                cow.blockStateId(x, y, z),
                                bulkHalo[VoxelSectionSnapshot.index(x, y, z)],
                                "Core mismatch at (" + x + "," + y + "," + z + ")");
                    }
                }
            }
            for (int a = 0; a < 16; a++) {
                for (int b = 0; b < 16; b++) {
                    assertEquals(
                            cow.blockStateId(-1, a, b),
                            bulkHalo[VoxelSectionSnapshot.index(-1, a, b)]);
                    assertEquals(
                            cow.blockStateId(16, a, b),
                            bulkHalo[VoxelSectionSnapshot.index(16, a, b)]);
                    assertEquals(
                            cow.blockStateId(a, -1, b),
                            bulkHalo[VoxelSectionSnapshot.index(a, -1, b)]);
                    assertEquals(
                            cow.blockStateId(a, 16, b),
                            bulkHalo[VoxelSectionSnapshot.index(a, 16, b)]);
                    assertEquals(
                            cow.blockStateId(a, b, -1),
                            bulkHalo[VoxelSectionSnapshot.index(a, b, -1)]);
                    assertEquals(
                            cow.blockStateId(a, b, 16),
                            bulkHalo[VoxelSectionSnapshot.index(a, b, 16)]);
                }
            }
        } finally {
            cow.release();
        }
    }

    @Test
    void codecLaneRunsStrictlyBelowEditAndVisibleLanesAndReleasesOnBackpressureAndWorldSwitch()
            throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator(1, 16L * 1024L * 1024L, 16)) {
            CountDownLatch gateEntered = new CountDownLatch(1);
            CountDownLatch releaseGate = new CountDownLatch(1);
            List<String> order = Collections.synchronizedList(new ArrayList<>());

            // Occupy the sole worker thread via a high-priority task so queued tasks order
            // deterministically.
            coordinator.enqueuePackedSection(
                    0,
                    0,
                    0,
                    true,
                    0L,
                    () -> {
                        gateEntered.countDown();
                        try {
                            releaseGate.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                        order.add("GATE");
                        return SectionPayloadPacker.emptyAirPayload(0);
                    });
            assertTrue(gateEntered.await(5, TimeUnit.SECONDS));

            long epoch = coordinator.worldEpoch();
            CountDownLatch codecDone = new CountDownLatch(1);
            assertTrue(
                    coordinator.trySubmitCodecTask(
                            epoch,
                            () -> {
                                order.add("CODEC");
                                codecDone.countDown();
                            },
                            () -> {}));

            CountDownLatch editDone = new CountDownLatch(1);
            coordinator.enqueuePackedSection(
                    1,
                    0,
                    0,
                    true,
                    0L,
                    () -> {
                        order.add("EDIT");
                        editDone.countDown();
                        return SectionPayloadPacker.emptyAirPayload(0);
                    });

            releaseGate.countDown();
            assertTrue(editDone.await(5, TimeUnit.SECONDS));
            assertTrue(codecDone.await(5, TimeUnit.SECONDS));
            assertEquals(
                    List.of("GATE", "EDIT", "CODEC"),
                    order,
                    "LANE_EDIT must preempt LANE_CODEC strictly on unified worker pool");

            // Backpressure cap: saturate MAX_QUEUED_CODEC_TASKS and verify excess proactive drops
            // release guard,
            // while urgent unloading-chunk tasks still use dedicated burst headroom up to
            // MAX_UNLOAD_CODEC_TASKS!
            CountDownLatch bpEntered = new CountDownLatch(1);
            CountDownLatch bpRelease = new CountDownLatch(1);
            coordinator.enqueuePackedSection(
                    2,
                    0,
                    0,
                    true,
                    0L,
                    () -> {
                        bpEntered.countDown();
                        try {
                            bpRelease.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                        return SectionPayloadPacker.emptyAirPayload(0);
                    });
            assertTrue(bpEntered.await(5, TimeUnit.SECONDS));

            AtomicInteger executed = new AtomicInteger();
            AtomicInteger dropped = new AtomicInteger();
            int accepted = 0;
            for (int i = 0; i < TerrainCoordinator.MAX_QUEUED_CODEC_TASKS + 10; i++) {
                boolean ok =
                        coordinator.trySubmitCodecTask(
                                epoch, executed::incrementAndGet, dropped::incrementAndGet);
                if (ok) {
                    accepted++;
                }
            }
            assertEquals(
                    TerrainCoordinator.MAX_QUEUED_CODEC_TASKS,
                    accepted,
                    "Codec lane must enforce hard MAX_QUEUED_CODEC_TASKS backpressure cap");
            assertFalse(
                    coordinator.hasCodecQueueHeadroom(),
                    "Proactive codec headroom must report false at MAX_QUEUED_CODEC_TASKS");
            assertEquals(
                    10,
                    dropped.get(),
                    "Rejected codec tasks must synchronously invoke dropGuard (zero snapshot leaks)");

            assertTrue(
                    coordinator.hasCodecQueueHeadroom(true),
                    "Urgent unload archival must retain burst headroom above MAX_QUEUED_CODEC_TASKS");
            int unloadAccepted = 0;
            int unloadExtraCap =
                    TerrainCoordinator.MAX_UNLOAD_CODEC_TASKS
                            - TerrainCoordinator.MAX_QUEUED_CODEC_TASKS;
            for (int i = 0; i < unloadExtraCap + 5; i++) {
                boolean ok =
                        coordinator.trySubmitCodecTask(
                                epoch, true, executed::incrementAndGet, dropped::incrementAndGet);
                if (ok) {
                    unloadAccepted++;
                }
            }
            assertEquals(
                    unloadExtraCap,
                    unloadAccepted,
                    "Urgent unload codec tasks must accept up to MAX_UNLOAD_CODEC_TASKS when proactive lane is saturated");
            assertFalse(coordinator.hasCodecQueueHeadroom(true));
            assertEquals(
                    15,
                    dropped.get(),
                    "Overflow urgent unload tasks must synchronously release dropGuard");

            // World switch invalidates queued stale-epoch codec tasks: they must invoke dropGuard,
            // NOT execute!
            coordinator.onWorldSwitch();
            bpRelease.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            int totalSubmitted = accepted + unloadAccepted + 15;
            while (dropped.get() < totalSubmitted && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(
                    0,
                    executed.get(),
                    "Stale-epoch codec tasks must never execute after onWorldSwitch");
            assertEquals(
                    totalSubmitted,
                    dropped.get(),
                    "Every stale-epoch codec task must release its dropGuard cleanly");
        }
    }

    @Test
    void multiWorkerCoordinatorDedicatedCodecPoolNeverStarvesBehindSaturatedLod0Workers()
            throws Exception {
        assertTrue(
                TerrainCoordinator.MAX_QUEUED_CODEC_TASKS >= 2048,
                "MAX_QUEUED_CODEC_TASKS must provide high-speed C2ME flight headroom (>= 2048)");
        try (TerrainCoordinator coordinator = new TerrainCoordinator(3, 16L * 1024L * 1024L, 16)) {
            CountDownLatch allMeshersBusy = new CountDownLatch(3);
            CountDownLatch releaseMeshers = new CountDownLatch(1);
            // Saturate ALL 3 unified mesher threads with priority LOD 0 work!
            for (int w = 0; w < 3; w++) {
                coordinator.enqueuePackedSection(
                        w,
                        0,
                        0,
                        true,
                        0L,
                        () -> {
                            allMeshersBusy.countDown();
                            try {
                                releaseMeshers.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException _) {
                                Thread.currentThread().interrupt();
                            }
                            return SectionPayloadPacker.emptyAirPayload(0);
                        });
            }
            assertTrue(allMeshersBusy.await(3, TimeUnit.SECONDS));

            // While ALL 3 LOD 0 mesher workers are blocked, LANE_CODEC must execute immediately on
            // its dedicated thread!
            long epoch = coordinator.worldEpoch();
            CountDownLatch codecRan = new CountDownLatch(4);
            for (int i = 0; i < 4; i++) {
                assertTrue(coordinator.trySubmitCodecTask(epoch, codecRan::countDown, () -> {}));
            }
            assertTrue(
                    codecRan.await(2, TimeUnit.SECONDS),
                    "Dedicated voxelc-lod1-archiver thread must never starve behind saturated LOD 0 mesher pool");
            releaseMeshers.countDown();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void archiveLod1SectionStagesCanonicalEntryIntoDiskCache(@TempDir Path tmpDir) {
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        int stoneId = Block.BLOCK_STATE_REGISTRY.getId(stone);

        BlockStateDescriptorTable.Builder db = new BlockStateDescriptorTable.Builder(stoneId + 2);
        db.set(
                stoneId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0,
                0xFF808080,
                1.0f,
                0.0f);
        BlockStateDescriptorTable desc = db.build();

        PalettedContainer<BlockState> center = new PalettedContainer<>(air, strategy);
        for (int y = 0; y < 8; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    center.set(x, y, z, stone);
                }
            }
        }
        PalettedContainer<BlockState>[] states = new PalettedContainer[27];
        states[CowSectionSnapshot.neighborIndex(0, 0, 0)] = center;
        DataLayer[] sky = new DataLayer[27];
        DataLayer[] blk = new DataLayer[27];
        Arrays.fill(sky, new DataLayer(15));
        Arrays.fill(blk, new DataLayer(0));
        CowSectionSnapshot snap =
                CowSectionSnapshot.fromContainers(
                        3,
                        4,
                        5,
                        -64,
                        384,
                        1L,
                        1L,
                        false,
                        0,
                        states,
                        new PalettedContainerRO[27],
                        sky,
                        blk);

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tmpDir)) {
            long vclodKey = PackedNodeKey.packLod0(3, 4, 5);
            CowSectionStreamDriver.archiveLod1Section(vclodKey, false, snap, desc, cache);
            VclodCodec.RegionEntry entry = cache.findSectionInRam(vclodKey, (byte) 1);
            assertNotNull(
                    entry, "archiveLod1Section must populate LOD 1 entry in VclodRegionDiskCache");
            assertTrue(
                    entry.packedVoxelQuads().length > 0,
                    "Half-stone surface section must emit Stream-0 quads");
            assertFalse(
                    snap.isReleased(),
                    "archiveLod1Section must not prematurely release caller-owned snapshot");
        } finally {
            snap.release();
        }
    }
}
