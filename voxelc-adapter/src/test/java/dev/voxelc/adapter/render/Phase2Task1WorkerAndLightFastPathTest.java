package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.world.CowSectionStreamDriver;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.meshing.VoxelCoords;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Phase 2 (S2) Task 1 tests: (a) unified priority executor capped at {@code clamp(P_phys - 3, 1,
 * 4)}, (b) {@code DIRTY_LIGHT} fast path via {@link VmaRegionArena#updateSectionLighting} with zero
 * geometry remesh, (c) shared-face-only chunk-load neighbor dirtying, and (d) sync-only edited
 * section + worker-lane neighbor edits.
 */
final class Phase2Task1WorkerAndLightFastPathTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void unifiedPriorityExecutorCapsWorkersToPhysicalCoresMinusThreeAndPreemptsBackground()
            throws Exception {
        assertEquals(
                3,
                TerrainCoordinator.computeUnifiedWorkerThreadCount(12),
                "6C/12T i7-8700 -> 3 workers");
        assertEquals(
                4,
                TerrainCoordinator.computeUnifiedWorkerThreadCount(16),
                "8C/16T -> 4 workers cap");
        assertEquals(1, TerrainCoordinator.computeUnifiedWorkerThreadCount(8), "4C/8T -> 1 worker");
        assertEquals(
                1, TerrainCoordinator.computeUnifiedWorkerThreadCount(2), "2T -> 1 worker floor");

        try (TerrainCoordinator coordinator = new TerrainCoordinator(1, 16L * 1024 * 1024, 32)) {
            assertEquals(
                    1,
                    coordinator.totalWorkerThreadCount(),
                    "Unified pool must not spawn extra separate priority threads beyond total cap");

            CountDownLatch blockerEntered = new CountDownLatch(1);
            CountDownLatch releaseBlocker = new CountDownLatch(1);
            AtomicInteger order = new AtomicInteger();
            AtomicInteger bgOrder = new AtomicInteger();
            AtomicInteger editOrder = new AtomicInteger();
            CountDownLatch allDone = new CountDownLatch(2);

            // Occupy the single worker thread, then queue a background task followed by a
            // high-priority edit task.
            coordinator.enqueuePackedSection(
                    0,
                    0,
                    0,
                    false,
                    0L,
                    () -> {
                        blockerEntered.countDown();
                        try {
                            releaseBlocker.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return null;
                    });
            assertTrue(blockerEntered.await(2, TimeUnit.SECONDS));

            coordinator.enqueuePackedSection(
                    1,
                    0,
                    0,
                    false,
                    0L,
                    () -> {
                        bgOrder.set(order.incrementAndGet());
                        allDone.countDown();
                        return null;
                    });
            coordinator.enqueuePackedSection(
                    2,
                    0,
                    0,
                    true,
                    0L,
                    () -> {
                        editOrder.set(order.incrementAndGet());
                        allDone.countDown();
                        return null;
                    });

            releaseBlocker.countDown();
            assertTrue(allDone.await(3, TimeUnit.SECONDS));
            assertEquals(
                    1,
                    editOrder.get(),
                    "High-priority edit lane must preempt queued background lane on unified pool");
            assertEquals(2, bgOrder.get());
        }
    }

    @Test
    void dirtyLightFastPathUpdatesArenaLightingInPlaceWithoutGeometryRemeshOrSlotReallocation() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaRegionArena arena = new VmaRegionArena(backend, 16, 1024);
        SectionUploadController controller = new SectionUploadController(null, (_, _) -> {});

        // Initial LOD 0 section upload with uniform sky=15 light (consumes 0 lightGridSlots).
        VmaRegionArena.SectionKey key = new VmaRegionArena.SectionKey(3, 4, -2);
        byte[] uniformSky15 = new byte[VoxelCoords.PADDED_VOLUME];
        Arrays.fill(uniformSky15, (byte) 0xF0);
        ByteBuffer quadBuf = ByteBuffer.allocate(QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        quadBuf.putInt(0, 0x00112233);
        quadBuf.putInt(4, 0x00000001);
        SectionMetaLayout.Stream0LayoutHints hints =
                SectionMetaLayout.Stream0LayoutHints.of(
                        new int[] {1, 1, 1, 1, 1, 1},
                        SectionMetaLayout.detectUniformLight(uniformSky15));

        var initial =
                arena.uploadSection(
                        SectionUploadPayload.builder(key, 10L, _ -> true, _ -> 0)
                                .voxelQuads(quadBuf, 1)
                                .lightGrid(ByteBuffer.wrap(uniformSky15))
                                .stream0Hints(hints)
                                .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                .lodLevel(0)
                                .build());
        int initialSlot = initial.sectionSlot();
        assertEquals(0, arena.deferredFreePendingCount());

        // Fast-path light update: non-uniform torch at (8,8,8) -> must allocate lightGridSlot &
        // update in place!
        byte[] torchGrid = Arrays.copyOf(uniformSky15, uniformSky15.length);
        torchGrid[VoxelCoords.paddedIndex(8, 8, 8)] = (byte) 0xFE;
        PackedSectionPayload lightPayload = SectionPayloadPacker.packLightOnly(torchGrid, 0);
        assertTrue(lightPayload.lightOnly());
        TerrainCoordinator.CompletedSection lightSec =
                new TerrainCoordinator.CompletedSection(3, 4, -2, 0L, 1L, 0L, null, lightPayload);

        assertTrue(controller.uploadCompletedSectionForTest(arena, lightSec, 3, -2, 15L));
        assertEquals(
                0,
                arena.deferredFreePendingCount(),
                "Light-only fast path must update lighting in place without retiring geometry slots");
        assertEquals(initialSlot, arena.findSectionSlot(3, 4, -2));
        SectionMetaLayout.SectionMeta afterTorch = arena.sectionMetaAtSlot(initialSlot);
        assertEquals(
                10,
                SectionMetaLayout.unpackGeoModifyFrame16(afterTorch.packedModifyStamps()),
                "geoModifyFrame16 must remain unchanged on light-only update");
        assertEquals(
                15,
                SectionMetaLayout.unpackLightModifyFrame16(afterTorch.packedModifyStamps()),
                "lightModifyFrame16 must advance to frame 15");
        assertEquals(0, afterTorch.lodAndFlags() & SectionMetaLayout.FLAG_UNIFORM_LIGHT);
        assertNotEquals(
                0xFFFFFFFF,
                afterTorch.lightGridSlot(),
                "Transitioning uniform -> non-uniform light must allocate a valid lightGridSlot");

        // Second light-only update back to uniform sky=12 -> updates metadata flag/byte in place!
        byte[] uniformSky12 = new byte[VoxelCoords.PADDED_VOLUME];
        Arrays.fill(uniformSky12, (byte) 0xC0);
        TerrainCoordinator.CompletedSection uniformSec =
                new TerrainCoordinator.CompletedSection(
                        3,
                        4,
                        -2,
                        0L,
                        2L,
                        0L,
                        null,
                        SectionPayloadPacker.packLightOnly(uniformSky12, 0));
        assertTrue(controller.uploadCompletedSectionForTest(arena, uniformSec, 3, -2, 20L));
        assertEquals(0, arena.deferredFreePendingCount());
        SectionMetaLayout.SectionMeta afterUniform = arena.sectionMetaAtSlot(initialSlot);
        assertNotEquals(0, afterUniform.lodAndFlags() & SectionMetaLayout.FLAG_UNIFORM_LIGHT);
        assertEquals(
                12,
                SectionMetaLayout.unpackUniformSkyLight(afterUniform.uniformLightAndReserved()));
        assertEquals(
                0,
                SectionMetaLayout.unpackUniformBlockLight(afterUniform.uniformLightAndReserved()));
    }

    @Test
    void sharedFaceDeltaHelperDirtiesNeighborOnlyWhenBoundaryBlocksTouch() {
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();

        PalettedContainer<BlockState> emptyStates = new PalettedContainer<>(air, strategy);
        PalettedContainer<BlockState> interiorOnly = new PalettedContainer<>(air, strategy);
        interiorOnly.set(8, 8, 8, stone);

        PalettedContainer<BlockState> eastFaceStone = new PalettedContainer<>(air, strategy);
        eastFaceStone.set(15, 5, 5, stone);

        PalettedContainer<BlockState> westFaceStone = new PalettedContainer<>(air, strategy);
        westFaceStone.set(0, 5, 5, stone);

        // Air or interior-only newly loaded section -> 0 shared boundary change with neighbor (-1,
        // 0)
        assertFalse(
                CowSectionStreamDriver.hasSharedBoundaryFaceChange(
                        emptyStates, eastFaceStone, -1, 0));
        assertFalse(
                CowSectionStreamDriver.hasSharedBoundaryFaceChange(
                        interiorOnly, eastFaceStone, -1, 0));
        // Loaded section has stone at x=0, neighbor has air at x=15 -> 0 boundary change
        assertFalse(
                CowSectionStreamDriver.hasSharedBoundaryFaceChange(
                        westFaceStone, emptyStates, -1, 0));
        // Loaded section has stone at x=0 AND neighbor (-1, 0) has stone at x=15 -> shared face
        // changed!
        assertTrue(
                CowSectionStreamDriver.hasSharedBoundaryFaceChange(
                        westFaceStone, eastFaceStone, -1, 0));
    }

    @Test
    void nearEditMarksOnlyCenterSectionSyncAndNeighborsAsPriorityWorkerLane() {
        CowSectionStreamDriver driver = new CowSectionStreamDriver();
        WorldSectionResidencyTable residency = driver.scheduler().residency();

        driver.onSectionDirtyWithNeighbors(0, 4, 0);
        long center = PackedNodeKey.packLod0(0, 4, 0);
        long neighbor = PackedNodeKey.packLod0(1, 4, 0);
        assertTrue(
                (residency.dirtyFlagsOf(center) & WorldSectionResidencyTable.DIRTY_SYNC_EDIT) != 0,
                "Edited center section must carry DIRTY_SYNC_EDIT for immediate Render-Thread sync");
        assertTrue(
                (residency.dirtyFlagsOf(center) & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY)
                        != 0);
        assertEquals(
                0,
                residency.dirtyFlagsOf(neighbor) & WorldSectionResidencyTable.DIRTY_SYNC_EDIT,
                "26 neighbor sections must NOT run synchronous meshing on Render Thread");
        assertTrue(
                (residency.dirtyFlagsOf(neighbor) & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY)
                        != 0,
                "26 neighbor sections must dispatch to high-priority worker lane");

        driver.onWorldReset();
        driver.onBlockDirty(new BlockPos(0, 64, 0)); // corner (0,0,0) of section (0,4,0)
        assertTrue(
                (residency.dirtyFlagsOf(center) & WorldSectionResidencyTable.DIRTY_SYNC_EDIT) != 0);
        long diagNeighbor = PackedNodeKey.packLod0(-1, 3, -1);
        assertEquals(
                0,
                residency.dirtyFlagsOf(diagNeighbor) & WorldSectionResidencyTable.DIRTY_SYNC_EDIT);
        assertTrue(
                (residency.dirtyFlagsOf(diagNeighbor)
                                & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY)
                        != 0);
    }
}
