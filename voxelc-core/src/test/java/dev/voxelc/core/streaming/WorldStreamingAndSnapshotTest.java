package dev.voxelc.core.streaming;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for Phase 3 ({@code FR-4}) core streaming primitives: {@link
 * WorldSectionResidencyTable}, {@link VelocityPredictor}, {@link WorldStreamingScheduler}, and
 * {@code 18×18×18} {@code ±1} diagonal-inclusive {@link VoxelSectionSnapshot}.
 */
final class WorldStreamingAndSnapshotTest {

    @Test
    void residencyTablePacksNegativeAndFarLandsCoordsAndGuardsConcurrentEditsByGeneration() {
        int[][] coords = {
            {0, 0, 0},
            {-1, -4, -1},
            {1_875_000, 19, -1_875_000}, // Far Lands +/-30,000,000 blocks
            {-1_875_000, -4, 1_875_000}
        };
        for (int[] c : coords) {
            long packed = PackedNodeKey.packLod0(c[0], c[1], c[2]);
            assertEquals(c[0], PackedNodeKey.nx(packed));
            assertEquals(c[1], PackedNodeKey.ny(packed));
            assertEquals(c[2], PackedNodeKey.nz(packed));
        }

        WorldSectionResidencyTable table = new WorldSectionResidencyTable(32);
        long key = PackedNodeKey.packLod0(3, 4, -5);
        long gen1 = table.markSectionDirty(key, WorldSectionResidencyTable.DIRTY_GEO);
        assertEquals(WorldSectionResidencyTable.STATE_DIRTY, table.stateOf(key));
        assertEquals(1, table.dirtyCount());

        long inFlightGen = table.markInFlight(key);
        assertEquals(gen1, inFlightGen);
        assertEquals(WorldSectionResidencyTable.STATE_IN_FLIGHT, table.stateOf(key));
        assertEquals(0, table.dirtyCount());

        // Player edits the same section while worker gen1 is still in-flight!
        long gen2 = table.markSectionDirty(key, WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY);
        assertTrue(gen2 > gen1);
        assertEquals(WorldSectionResidencyTable.STATE_DIRTY, table.stateOf(key));

        // Stale gen1 worker completes -> must be rejected so gen2 stays DIRTY and is never dropped!
        assertFalse(table.markCompleted(key, table.worldEpoch(), gen1, (byte) 0, false));
        assertEquals(WorldSectionResidencyTable.STATE_DIRTY, table.stateOf(key));
        assertEquals(1, table.dirtyCount());

        // Gen2 dispatches and completes cleanly -> RESIDENT.
        assertEquals(gen2, table.markInFlight(key));
        assertTrue(table.markCompleted(key, table.worldEpoch(), gen2, (byte) 0, false));
        assertEquals(WorldSectionResidencyTable.STATE_RESIDENT, table.stateOf(key));
        assertEquals(1, table.residentCount());

        // Chunk unload evicts column; world reset bumps epoch and clears everything.
        assertEquals(1, table.markChunkColumnUnloaded(3, -5, -4, 20));
        assertEquals(WorldSectionResidencyTable.STATE_UNLOADED, table.stateOf(key));
        assertEquals(0, table.residentCount());

        table.markChunkColumnLoaded(10, 10, -4, 4);
        assertEquals(9, table.dirtyCount());
        long nextEpoch = table.resetWorld();
        assertEquals(1L, nextEpoch);
        assertEquals(0, table.size());
        assertEquals(0, table.dirtyCount());
    }

    @Test
    void schedulerExpandsCenterOutwardDuringElytraFlightAndGatesSubsurfaceCavesBehindSurfaceCap() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        float[] ringRadii = {96f, 192f, 384f, 768f};

        // Simulate steady elytra flight toward -Z at 40 blocks/s.
        double z = 0.0;
        for (int f = 0; f < 20; f++) {
            scheduler.updateCamera(0.0, 128.0, z, 0.05, ringRadii);
            z -= 2.0; // 40 blocks/s
        }
        assertTrue(
                scheduler.velocityPredictor().speedBlocksPerSec() > 25.0,
                "VelocityPredictor must track elytra flight speed");
        assertTrue(
                scheduler.velocityPredictor().dirZ() < -0.9,
                "VelocityPredictor direction must align with -Z flight");

        // Verify high-speed flight mod tracking (250 b/s), 90-deg sharp turn damping, hard braking,
        // and X=0 disable.
        VelocityPredictor highSpeed = new VelocityPredictor();
        double hx = 0.0;
        double hz = 0.0;
        for (int f = 0; f < 25; f++) {
            highSpeed.update(hx, 128.0, hz, 0.05);
            hx += 12.5; // 250 blocks/sec along +X (dx = 12.5 < 64 teleport threshold)
        }
        assertTrue(
                highSpeed.horizontalSpeedBlocksPerSec() > 220.0,
                "VelocityPredictor must track 250 b/s flight-mod speeds up to 320 b/s cap");
        assertTrue(highSpeed.horizontalDirX() > 0.99);
        assertEquals(
                0.0,
                highSpeed.lookAheadBlocks(0),
                "lookAheadChunks=0 must cleanly disable look-ahead");
        assertEquals(
                16 * 16.0,
                highSpeed.lookAheadBlocks(16),
                1e-6,
                "Look-ahead must be capped strictly at X * 16 blocks when speed * 1.5s exceeds X * 16");
        assertTrue(
                highSpeed.lookAheadBlocks(64) > 300.0
                        && highSpeed.lookAheadBlocks(64) <= 64 * 16.0);

        // Sharp 90-degree turn toward +Z: damped alpha=0.60 must pivot direction rapidly within 3
        // frames!
        for (int f = 0; f < 3; f++) {
            hz += 12.5;
            highSpeed.update(hx, 128.0, hz, 0.05);
        }
        assertTrue(
                highSpeed.horizontalDirZ() > 0.85,
                "Sharp 90-deg turn must rapidly pivot horizontalDirZ, got "
                        + highSpeed.horizontalDirZ());

        // Hard braking to stationary: speed must decay below half within 2 frames!
        double preBrakeSpeed = highSpeed.horizontalSpeedBlocksPerSec();
        highSpeed.update(hx, 128.0, hz, 0.05);
        highSpeed.update(hx, 128.0, hz, 0.05);
        assertTrue(
                highSpeed.horizontalSpeedBlocksPerSec() < preBrakeSpeed * 0.25,
                "Hard braking must rapidly collapse velocity look-ahead");

        // Teleport > 64 blocks in one frame must cleanly zero velocity.
        highSpeed.update(hx + 200.0, 128.0, hz, 0.05);
        assertEquals(
                0.0, highSpeed.horizontalSpeedBlocksPerSec(), "Teleport must reset velocity to 0");

        int camSecZ = Math.floorDiv((int) Math.floor(z), 16);
        long nearEdit = PackedNodeKey.packLod0(0, 8, camSecZ - 1);
        long midFine =
                PackedNodeKey.packLod0(0, 8, camSecZ - 4); // ~64m -> LOD 0 (must NOT starve!)
        long farCoarseAhead = PackedNodeKey.packLod0(0, 8, camSecZ - 20); // ~320m -> LOD 2 ahead
        long farCoarseBehind = PackedNodeKey.packLod0(0, 8, camSecZ + 20); // ~320m -> LOD 2 behind

        scheduler.onSectionDirty(0, 8, camSecZ - 1, WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY);
        scheduler.onSectionDirty(0, 8, camSecZ - 4, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(0, 8, camSecZ - 20, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(0, 8, camSecZ + 20, WorldSectionResidencyTable.DIRTY_GEO);

        long[] outKeys = new long[8];
        byte[] outLods = new byte[8];
        int[] outFlags = new int[8];
        long[] outGens = new long[8];
        int count = scheduler.pollNextBatch(8, outKeys, outLods, outFlags, outGens);
        assertEquals(4, count);

        assertEquals(
                nearEdit, outKeys[0], "High-priority near edit must preempt all flight streaming");
        assertEquals(
                midFine,
                outKeys[1],
                "Near LOD 0 (~64m ahead) must refine center-outward during flight (zero stop-flight mass refresh)");
        assertEquals(
                farCoarseAhead,
                outKeys[2],
                "Ahead-of-flight horizon section (~320m) must beat equal-radius behind-flight section");
        assertEquals(farCoarseBehind, outKeys[3]);

        // Cancelled section restores DIRTY so zero sections are ever dropped!
        assertTrue(
                scheduler.onSectionCancelled(
                        midFine, scheduler.worldEpoch(), outGens[1], outFlags[1]));
        assertEquals(
                WorldSectionResidencyTable.STATE_DIRTY, scheduler.residency().stateOf(midFine));

        // Surface-Before-Cave Gate: in a distant mountain column (cx=10, cz=-10) with topSy=10,
        // deep cave sy=2 MUST NOT poll until surface cap (sy=10 and sy=9) finishes GPU upload!
        scheduler.onWorldReset();
        scheduler.updateCamera(
                0.0, 68.0, 0.0, 0.05, ringRadii); // player in Y=68 valley (camSecY=4)
        scheduler.setColumnTopSectionY(0, 0, 4);
        scheduler.setColumnTopSectionY(10, -10, 10); // mountain peak at Y=160 (sy=10)
        long mountainPeak = PackedNodeKey.packLod0(10, 10, -10);
        long mountainSubCap = PackedNodeKey.packLod0(10, 9, -10);
        long deepCave = PackedNodeKey.packLod0(10, 2, -10);
        scheduler.onSectionDirty(10, 2, -10, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(10, 9, -10, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(10, 10, -10, WorldSectionResidencyTable.DIRTY_GEO);

        int gatedCount = scheduler.pollNextBatch(8, outKeys, outLods, outFlags, outGens);
        assertEquals(
                2,
                gatedCount,
                "Deep cave sy=2 must stay gated while mountain surface cap sy=10,9 is pending");
        assertEquals(
                mountainPeak, outKeys[0], "Top surface section sy=10 must dispatch before sy=9");
        assertEquals(mountainSubCap, outKeys[1]);
        assertEquals(
                WorldSectionResidencyTable.STATE_DIRTY, scheduler.residency().stateOf(deepCave));

        // Once surface cap uploads to GPU, deep cave unblocks cleanly!
        assertTrue(scheduler.onSectionUploadOutcome(10, 10, -10, outLods[0], true, false));
        assertTrue(scheduler.onSectionUploadOutcome(10, 9, -10, outLods[1], true, false));
        assertEquals(1, scheduler.pollNextBatch(8, outKeys, outLods, outFlags, outGens));
        assertEquals(deepCave, outKeys[0]);
    }

    @Test
    void voxelSectionSnapshotCoversFull18x18x18HaloIncludingAll6Faces12EdgesAnd8DiagonalCorners() {
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];

        // Fill every coordinate in [-1..16]^3 with a unique deterministic signature.
        for (int ly = -1; ly <= 16; ly++) {
            for (int lz = -1; lz <= 16; lz++) {
                for (int lx = -1; lx <= 16; lx++) {
                    int idx = VoxelSectionSnapshot.index(lx, ly, lz);
                    states[idx] = ((lx + 1) << 10) | ((ly + 1) << 5) | (lz + 1);
                    int sky = (lx + 1) & 0xF;
                    int blk = (ly + 1) & 0xF;
                    light[idx] = (byte) ((sky << 4) | blk);
                    biomes[idx] = (lz + 1) * 7 + (lx + 1);
                }
            }
        }

        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(2, 4, -3, 7L, 42L, false, states, light, biomes);

        // Verify all 8 diagonal corners (-1 or 16 on all 3 axes) for P3.5 Continuity diagonal CTM!
        int[] extreme = {-1, 16};
        for (int cx : extreme) {
            for (int cy : extreme) {
                for (int cz : extreme) {
                    int expectedState = ((cx + 1) << 10) | ((cy + 1) << 5) | (cz + 1);
                    assertEquals(
                            expectedState,
                            snap.blockStateId(cx, cy, cz),
                            "Diagonal corner (" + cx + "," + cy + "," + cz + ") must be preserved");
                    assertEquals((cx + 1) & 0xF, snap.skyLight(cx, cy, cz));
                    assertEquals((cy + 1) & 0xF, snap.blockLight(cx, cy, cz));
                    assertEquals((cz + 1) * 7 + (cx + 1), snap.biomeId(cx, cy, cz));
                }
            }
        }
        // Verify 12 edge midpoints and 6 face centers
        assertEquals(((0) << 10) | ((0) << 5) | 9, snap.blockStateId(-1, -1, 8));
        assertEquals(((17) << 10) | ((9) << 5) | 0, snap.blockStateId(16, 8, -1));
        assertEquals(((9) << 10) | ((17) << 5) | 9, snap.blockStateId(8, 16, 8));

        assertThrows(IndexOutOfBoundsException.class, () -> VoxelSectionSnapshot.index(-2, 0, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> VoxelSectionSnapshot.index(0, 17, 0));
    }

    @Test
    void
            residencyTableSupportsArbitraryLongKeysEliminatesUnloadReloadAbaAndSyncsDropAndArenaEviction() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable(16);
        // M5: Long.MIN_VALUE and Long.MIN_VALUE + 1L must NEVER collide as magic sentinels!
        long gMin = table.markSectionDirty(Long.MIN_VALUE, WorldSectionResidencyTable.DIRTY_GEO);
        long gMin1 =
                table.markSectionDirty(Long.MIN_VALUE + 1L, WorldSectionResidencyTable.DIRTY_LIGHT);
        assertEquals(WorldSectionResidencyTable.STATE_DIRTY, table.stateOf(Long.MIN_VALUE));
        assertEquals(WorldSectionResidencyTable.STATE_DIRTY, table.stateOf(Long.MIN_VALUE + 1L));
        assertTrue(gMin1 > gMin);
        assertTrue(table.removeSection(Long.MIN_VALUE));
        assertEquals(WorldSectionResidencyTable.STATE_UNLOADED, table.stateOf(Long.MIN_VALUE));
        assertEquals(WorldSectionResidencyTable.STATE_DIRTY, table.stateOf(Long.MIN_VALUE + 1L));

        // m1: Unload + immediate reload in same worldEpoch issues strictly greater generation (0
        // ABA).
        long key = PackedNodeKey.packLod0(7, 2, -9);
        long genBeforeUnload = table.markSectionDirty(key, WorldSectionResidencyTable.DIRTY_GEO);
        assertEquals(genBeforeUnload, table.markInFlight(key));
        assertTrue(table.removeSection(key));
        long genAfterReload = table.markSectionDirty(key, WorldSectionResidencyTable.DIRTY_GEO);
        assertTrue(
                genAfterReload > genBeforeUnload,
                "Reload generation must strictly exceed pre-unload generation");
        assertFalse(
                table.markCompleted(key, table.worldEpoch(), genBeforeUnload, (byte) 0, false),
                "Slow pre-unload worker must not corrupt newly reloaded section");

        // B2: Upload outcome, slab-full rejection, worker drop, and arena retention eviction stay
        // closed-loop!
        WorldStreamingScheduler scheduler =
                new WorldStreamingScheduler(table, new VelocityPredictor());
        assertEquals(genAfterReload, table.markInFlight(key));
        // Worker dropped before upload -> back to DIRTY (never stuck in IN_FLIGHT!)
        assertTrue(scheduler.onSectionDropped(7, 2, -9));
        assertEquals(WorldSectionResidencyTable.STATE_DIRTY, table.stateOf(key));

        // Dispatched again, slab full / backpressured (uploaded=false, empty=false) ->
        // STATE_PRESSURE_EVICTED (no livelock!)
        assertTrue(table.markInFlight(key) > 0L);
        assertFalse(scheduler.onSectionUploadOutcome(7, 2, -9, (byte) 0, false, false));
        assertEquals(WorldSectionResidencyTable.STATE_PRESSURE_EVICTED, table.stateOf(key));
        assertEquals(1, table.pressureEvictedCount());
        // Readmitted cleanly once pressure drops <= 75%
        assertEquals(1, scheduler.readmitPressureEvicted(16));
        assertEquals(WorldSectionResidencyTable.STATE_DIRTY, table.stateOf(key));
        assertEquals(0, table.pressureEvictedCount());

        // Uploaded cleanly -> RESIDENT with hasGpuSlot=true!
        assertTrue(table.markInFlight(key) > 0L);
        assertTrue(scheduler.onSectionUploadOutcome(7, 2, -9, (byte) 0, true, false));
        assertEquals(WorldSectionResidencyTable.STATE_RESIDENT, table.stateOf(key));
        assertTrue(table.hasGpuSlot(key));

        // Arena pressure eviction -> clears gpuPresence & transitions to STATE_PRESSURE_EVICTED
        // (NEVER immediate STATE_DIRTY!)
        assertTrue(scheduler.onArenaSectionEvicted(7, 2, -9));
        assertFalse(table.hasGpuSlot(key));
        assertEquals(WorldSectionResidencyTable.STATE_PRESSURE_EVICTED, table.stateOf(key));
        assertEquals(1, table.pressureEvictedCount());
        assertEquals(1, scheduler.readmitPressureEvicted(16));
        assertEquals(WorldSectionResidencyTable.STATE_DIRTY, table.stateOf(key));
    }

    @Test
    void cliffBorderDoesNotDeadlockOnThreeByThreeNeighborSurfaceCaps() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        float[] ringRadii = {96f, 192f, 384f, 768f};
        scheduler.updateCamera(0.0, 68.0, 0.0, 0.05, ringRadii);
        scheduler.setColumnTopSectionY(0, 0, 4);

        // Mountain column (10, 0) has its OWN surface cap (sy=10, 9) already resident on GPU.
        scheduler.setColumnTopSectionY(10, 0, 10);
        scheduler.onSectionDirty(10, 10, 0, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(10, 9, 0, WorldSectionResidencyTable.DIRTY_GEO);
        long[] keys = new long[8];
        byte[] lods = new byte[8];
        int[] flags = new int[8];
        long[] gens = new long[8];
        assertEquals(2, scheduler.pollNextBatch(8, keys, lods, flags, gens));
        assertTrue(scheduler.onSectionUploadOutcome(10, 10, 0, (byte) 0, true, false));
        assertTrue(scheduler.onSectionUploadOutcome(10, 9, 0, (byte) 0, true, false));

        // Adjacent valley column (11, 0) still has its surface cap (sy=4) pending!
        scheduler.setColumnTopSectionY(11, 0, 4);
        scheduler.onSectionDirty(11, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);

        // Mountain cliff wall (10, 4, 0) must NOT stall on neighbor (11, 0)'s surface cap.
        long cliffWall = PackedNodeKey.packLod0(10, 4, 0);
        scheduler.onSectionDirty(10, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);
        assertFalse(
                scheduler.residency().isColumnSurfaceCapPending(10, 0, 10),
                "Column surface-cap gate must inspect only the column's own (topSy, topSy - 1) cap, never 3x3 neighbors");

        int polled = scheduler.pollNextBatch(8, keys, lods, flags, gens);
        boolean foundCliff = false;
        for (int i = 0; i < polled; i++) {
            if (keys[i] == cliffWall) {
                foundCliff = true;
            }
        }
        assertTrue(
                foundCliff,
                "Cliff wall section must dispatch immediately without waiting on valley neighbor cap");
    }

    @Test
    void workerDropAndColumnTopReadNeverBlockWhileRenderThreadIteratesDirtyList() throws Exception {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable(64);
        WorldStreamingScheduler scheduler =
                new WorldStreamingScheduler(table, new VelocityPredictor());
        scheduler.updateCamera(0.0, 68.0, 0.0, 0.05, new float[] {96f, 192f, 384f, 768f});

        // Populate 50 dirty sections + 1 in-flight section + column top metadata.
        for (int i = 0; i < 50; i++) {
            table.markSectionDirty(i, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);
        }
        long inFlightKey = PackedNodeKey.packLod0(7, 3, -9);
        table.setColumnTopSectionY(7, -9, 8);
        table.markSectionDirty(inFlightKey, WorldSectionResidencyTable.DIRTY_GEO);
        assertTrue(table.markInFlight(inFlightKey) > 0L);

        CountDownLatch insideVisitor = new CountDownLatch(1);
        CountDownLatch releaseVisitor = new CountDownLatch(1);
        AtomicInteger visitedCount = new AtomicInteger();

        Thread renderThread =
                new Thread(
                        () ->
                                table.forEachDirty((k, f, g, lod) -> {
                                    if (visitedCount.incrementAndGet() == 1) {
                                        insideVisitor.countDown();
                                        try {
                                            releaseVisitor.await(3, TimeUnit.SECONDS);
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                        }
                                    }
                                }),
                        "test-render-thread");
        renderThread.start();
        assertTrue(
                insideVisitor.await(2, TimeUnit.SECONDS), "Render thread must enter forEachDirty");

        AtomicBoolean workerCompleted = new AtomicBoolean(false);
        AtomicInteger workerReadTop =
                new AtomicInteger(WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y);
        Thread workerThread =
                new Thread(
                        () -> {
                            workerReadTop.set(table.columnTopSectionY(7, -9));
                            scheduler.onSectionDropped(7, 3, -9);
                            workerCompleted.set(true);
                        },
                        "test-worker-thread");
        workerThread.start();

        try {
            workerThread.join(1000L);
            assertTrue(
                    workerCompleted.get(),
                    "Worker drop and columnTopSectionY read must complete lock-free while Render Thread is inside forEachDirty");
            assertEquals(8, workerReadTop.get());
        } finally {
            releaseVisitor.countDown();
            renderThread.join(2000L);
        }

        assertEquals(50, visitedCount.get(), "forEachDirty must visit exact dense dirty count");
        assertEquals(
                WorldSectionResidencyTable.STATE_DIRTY,
                table.stateOf(inFlightKey),
                "Lock-free MPSC worker drop must drain into STATE_DIRTY on Render Thread");
        assertEquals(51, table.dirtyCount());
    }

    @Test
    void seqlockedColumnTopTableHandlesMultipleRehashesWithoutArrayBoundsError() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable();
        for (int cx = -25; cx <= 25; cx++) {
            for (int cz = -25; cz <= 25; cz++) {
                table.setColumnTopSectionY(cx, cz, (cx ^ cz) & 15);
            }
        }
        for (int cx = -25; cx <= 25; cx++) {
            for (int cz = -25; cz <= 25; cz++) {
                assertEquals((cx ^ cz) & 15, table.columnTopSectionY(cx, cz));
            }
        }
    }

    @Test
    void highAltitudeFlightKeepsCylindricalVanillaRdAtLod0WhileFarHorizonCoarsens() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        float[] ringRadii = {
            208f, 360f, 720f, 2048f
        }; // RD=12 cylindrical floor, 1080p/90deg outer rings
        scheduler.updateCamera(8.0, 400.0, 8.0, 0.016, ringRadii);
        scheduler.setColumnTopSectionY(0, 0, 4);
        scheduler.setColumnTopSectionY(11, 0, 4);
        scheduler.setColumnTopSectionY(25, 0, 4);

        assertEquals(
                0,
                scheduler.currentTargetLodForSection(0, 4, 0, -1),
                "Ground directly below Y=400 must remain LOD 0 inside cylindrical R0_xz");
        assertEquals(
                0,
                scheduler.currentTargetLodForSection(11, 4, 0, -1),
                "Edge of RD=12 at Y=400 must remain LOD 0 inside cylindrical R0_xz");
        assertTrue(
                scheduler.currentTargetLodForSection(25, 4, 0, -1) >= 1,
                "Sections outside R0_xz must stream at LOD >= 1");
    }

    @Test
    void mismatchedVclodUploadOutcomeNeverPrematurelyCompletesInFlightLod0() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.updateCamera(8.0, 130.0, 8.0, 0.016, new float[] {144f, 384f, 768f, 1536f});

        long key = PackedNodeKey.packLod0(3, 3, 0);
        table.markSectionDirty(key, WorldSectionResidencyTable.DIRTY_GEO);
        long[] keys = new long[1];
        byte[] lods = new byte[1];
        int[] flags = new int[1];
        long[] gens = new long[1];
        assertEquals(1, scheduler.pollNextBatch(1, keys, lods, flags, gens));
        assertEquals(0, lods[0]);
        assertEquals(WorldSectionResidencyTable.STATE_IN_FLIGHT, table.stateOf(key));
        assertEquals(0, table.inFlightLodOf(key));

        // Competing .vclod LOD 2 proxy uploads while live LOD 0 is still in flight:
        // must record temporary GPU presence without completing STATE_IN_FLIGHT!
        assertTrue(table.markUploadOutcome(key, (byte) 2, true, false));
        assertEquals(
                WorldSectionResidencyTable.STATE_IN_FLIGHT,
                table.stateOf(key),
                "Mismatched LOD 2 upload must NOT prematurely settle in-flight LOD 0 to STATE_RESIDENT");
        assertTrue(table.hasGpuSlot(key));
        assertEquals(2, table.residentLodOf(key));

        // Mismatched LOD 2 empty or rejected outcome must NOT evict or empty-mark in-flight LOD 0.
        assertFalse(table.markUploadOutcome(key, (byte) 2, false, true));
        assertEquals(WorldSectionResidencyTable.STATE_IN_FLIGHT, table.stateOf(key));
        assertFalse(table.markUploadOutcome(key, (byte) 2, false, false));
        assertEquals(WorldSectionResidencyTable.STATE_IN_FLIGHT, table.stateOf(key));

        // Live LOD 0 upload completes cleanly -> STATE_RESIDENT at LOD 0.
        assertTrue(table.markUploadOutcome(key, (byte) 0, true, false));
        assertEquals(WorldSectionResidencyTable.STATE_RESIDENT, table.stateOf(key));
        assertEquals(0, table.residentLodOf(key));
    }

    @Test
    void pollNextBatchAdaptiveScanFindsNearDirtySectionInsideLargeTable() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.updateCamera(8.0, 96.0, 8.0, 0.016, new float[] {528f, 768f, 1536f, 2048f});
        scheduler.setMaxStreamingDistanceSections(40);

        for (int i = 0; i < 3500; i++) {
            int cx = 18 + (i % 16);
            int cz = 18 + (i / 16) % 16;
            int sy = 2 + (i / 256);
            table.markSectionDirty(
                    PackedNodeKey.packLod0(cx, sy, cz), WorldSectionResidencyTable.DIRTY_GEO);
        }
        long nearKey = PackedNodeKey.packLod0(1, 5, 1);
        table.markSectionDirty(nearKey, WorldSectionResidencyTable.DIRTY_GEO);

        long[] keys = new long[1];
        byte[] lods = new byte[1];
        int[] flags = new int[1];
        long[] gens = new long[1];
        assertEquals(1, scheduler.pollNextBatch(1, keys, lods, flags, gens));
        assertEquals(
                nearKey,
                keys[0],
                "Adaptive dirty scan (>640 when dirtyCount is large) must find near-camera sections in a single poll");
    }

    @Test
    void cameraSubterraneanNeverGatedBySurfaceCapWhenJustInsideTwoSectionRoofBand() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        float[] ringRadii = {96f, 192f, 384f, 768f};
        scheduler.setColumnTopSectionY(0, 0, 10);
        scheduler.setColumnTopSectionY(6, 0, 10);
        // Camera at camSecY=8 (strictly < topSy - 1 = 9 -> cameraSubterranean == true).
        scheduler.updateCamera(0.0, 8 * 16.0 + 4.0, 0.0, 0.05, ringRadii);
        long pendingTop = PackedNodeKey.packLod0(6, 10, 0);
        long caveSec = PackedNodeKey.packLod0(6, 3, 0);
        scheduler.onSectionDirty(6, 10, 0, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(6, 3, 0, WorldSectionResidencyTable.DIRTY_GEO);

        long[] keys = new long[4];
        byte[] lods = new byte[4];
        int[] flags = new int[4];
        long[] gens = new long[4];
        int n = scheduler.pollNextBatch(4, keys, lods, flags, gens);
        boolean sawCave = false;
        for (int i = 0; i < n; i++) {
            if (keys[i] == caveSec) {
                sawCave = true;
            }
        }
        assertTrue(
                sawCave,
                "Subterranean camera (camSecY=8 < topSy-1) must not stall caves behind surface cap (seen "
                        + pendingTop
                        + ")");
    }

    @Test
    void hasInRangeDirtyAtLeastStopsEarlyAndRespectsChebyshevBounds() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        scheduler.setMaxStreamingDistanceSections(4);
        scheduler.updateCamera(0.0, 64.0, 0.0, 0.016, new float[] {64f, 128f, 256f, 512f});

        // Add out-of-range dirty sections that must never count toward the threshold.
        for (int i = 0; i < 20; i++) {
            scheduler.onSectionDirty(10 + i, 4, 10, WorldSectionResidencyTable.DIRTY_GEO);
        }
        assertFalse(scheduler.hasInRangeDirtyAtLeast(1));

        // Add 3 in-range dirty sections.
        scheduler.onSectionDirty(1, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(-2, 4, 3, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(4, 4, -4, WorldSectionResidencyTable.DIRTY_GEO);
        assertTrue(scheduler.hasInRangeDirtyAtLeast(1));
        assertTrue(scheduler.hasInRangeDirtyAtLeast(3));
        assertFalse(scheduler.hasInRangeDirtyAtLeast(4));

        scheduler.onSectionDirty(0, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);
        assertTrue(scheduler.hasInRangeDirtyAtLeast(4));
        assertEquals(4, scheduler.inRangeDirtyCount());
    }

    @Test
    void boundedDirtyScanVisitsHighPrioritySlotExactlyOnceAndClearsOnCompletion() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable();
        for (int i = 0; i < 64; i++) {
            table.markSectionDirty(i, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);
        }
        long hpKey = PackedNodeKey.packLod0(99, 4, 0);
        table.markSectionDirty(
                hpKey,
                WorldSectionResidencyTable.DIRTY_GEO
                        | WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY);
        assertTrue(table.hasHighPriorityDirty());

        int[] hpHits = {0};
        table.forEachDirtyBounded(
                8,
                (key, flags, gen, lod) -> {
                    if (key == hpKey) {
                        hpHits[0]++;
                    }
                });
        assertEquals(
                1,
                hpHits[0],
                "High-priority dirty slot outside bounded window must be visited exactly once without scanning all slots");

        long gen = table.markInFlight(hpKey, (byte) 0);
        assertTrue(gen > 0L);
        assertFalse(
                table.hasHighPriorityDirty(),
                "Marking the sole high-priority slot in-flight must clear high-priority list cleanly");
    }

    @Test
    void radialStarBurstDrainsNearRingsOutwardEvenWithTenThousandRowOrderedDirtySections() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.updateCamera(8.0, 96.0, 8.0, 0.016, new float[] {512f, 768f, 1536f, 2048f});
        scheduler.setMaxStreamingDistanceSections(40);

        // Insert >10,000 dirty sections in strict X/Z row-scanline order across RD=16..34
        // (far negative corner inserted first, camera-center near rings buried in the middle,
        // plus overflow ring 32+ entries).
        int inserted = 0;
        for (int cx = -18; cx <= 18; cx++) {
            for (int cz = -18; cz <= 18; cz++) {
                for (int sy = 0; sy < 8; sy++) {
                    table.markSectionDirty(
                            PackedNodeKey.packLod0(cx, sy, cz),
                            WorldSectionResidencyTable.DIRTY_GEO);
                    inserted++;
                }
            }
        }
        // Also populate overflow bucket (cheb >= 32) at distance 34.
        for (int cz = -16; cz <= 16; cz++) {
            table.markSectionDirty(
                    PackedNodeKey.packLod0(34, 6, cz), WorldSectionResidencyTable.DIRTY_GEO);
            inserted++;
        }
        assertTrue(
                inserted > 10_000,
                "Must exceed 10,000 dirty sections to stress radial bucket scheduling");

        long[] keys = new long[32];
        byte[] lods = new byte[32];
        int[] flags = new int[32];
        long[] gens = new long[32];

        // Drain the first 10 batches (320 sections):
        // - First 100 sections are immediate (chebXz <= 2, |sy - 6| <= 2 -> sy in 4..7, 5*5*4 =
        // 100).
        // - Next 100 sections are non-immediate inside chebXz <= 2 (sy in 0..3), expanding outward.
        // - Next batches expand radially into chebXz = 3..4 (never jumping to row-start cx=-18!).
        int prevNonImmediateMaxDistSq = 0;
        for (int b = 0; b < 10; b++) {
            int n = scheduler.pollNextBatch(32, keys, lods, flags, gens);
            assertEquals(32, n);
            int batchMaxRing = 0;
            int batchMinDistSq = Integer.MAX_VALUE;
            int batchMaxDistSq = 0;
            for (int i = 0; i < n; i++) {
                int sx = PackedNodeKey.originSectionX(keys[i]);
                int sz = PackedNodeKey.originSectionZ(keys[i]);
                int cheb = Math.max(Math.abs(sx), Math.abs(sz));
                batchMaxRing = Math.max(batchMaxRing, cheb);
                int distSq = sx * sx + sz * sz;
                batchMinDistSq = Math.min(batchMinDistSq, distSq);
                batchMaxDistSq = Math.max(batchMaxDistSq, distSq);
            }
            if (b < 3) {
                assertTrue(
                        batchMaxRing <= 2,
                        "First 3 batches must drain immediate near rings (cheb <= 2), got maxRing="
                                + batchMaxRing);
            }
            assertTrue(
                    batchMaxRing <= 4,
                    "First 320 sections out of 10,000+ row-ordered dirty sections must stay within rings 0..4, got "
                            + batchMaxRing);
            if (b >= 4) {
                assertTrue(
                        batchMinDistSq >= prevNonImmediateMaxDistSq,
                        "Post-immediate batches must expand strictly radially outward (batch "
                                + b
                                + " minDistSq="
                                + batchMinDistSq
                                + " < prevMaxDistSq="
                                + prevNonImmediateMaxDistSq
                                + ")");
                prevNonImmediateMaxDistSq = batchMaxDistSq;
            }
        }

        // Camera moves to chunk (14, -14): radial anchor must re-bucket cleanly so the new
        // camera-centered near ring (cheb <= 2 around (14, -14)) drains immediately!
        scheduler.updateCamera(
                14 * 16.0 + 8.0,
                96.0,
                -14 * 16.0 + 8.0,
                0.016,
                new float[] {512f, 768f, 1536f, 2048f});
        int movedBatch = scheduler.pollNextBatch(32, keys, lods, flags, gens);
        assertEquals(32, movedBatch);
        for (int i = 0; i < movedBatch; i++) {
            int sx = PackedNodeKey.originSectionX(keys[i]);
            int sz = PackedNodeKey.originSectionZ(keys[i]);
            int cheb = Math.max(Math.abs(sx - 14), Math.abs(sz - (-14)));
            assertTrue(
                    cheb <= 2,
                    "After camera move to (14,-14), batch must drain new near ring (cheb <= 2), got cheb="
                            + cheb);
        }
    }

    @Test
    void countDirtyWithinChebyshevXzMatchesFullDirtyScanAcrossAnchorShiftsAndOverflowRing() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable(256);
        WorldStreamingScheduler scheduler =
                new WorldStreamingScheduler(table, new VelocityPredictor());
        int[] xs = {0, 4, -8, 12, 13, -15, 31, 32, -40};
        int[] zs = {0, -3, 7, -12, 5, 15, -30, 32, 10};
        for (int i = 0; i < xs.length; i++) {
            for (int sy = 0; sy < 3; sy++) {
                table.markSectionDirty(
                        PackedNodeKey.packLod0(xs[i], sy, zs[i]),
                        WorldSectionResidencyTable.DIRTY_GEO);
            }
        }
        int[] radii = {0, 4, 12, 13, 31, 32, 50};
        // 1. Before ring buckets are anchored: must match brute-force scan identically.
        for (int r : radii) {
            assertEquals(
                    bruteForceCountDirtyWithin(table, 0, 0, r),
                    table.countDirtyWithinChebyshevXz(0, 0, r),
                    "Unanchored countDirtyWithinChebyshevXz mismatch at radius=" + r);
        }
        // 2. Anchor at (0, 0) via pollNextBatch and verify O(33) ring-sum path +
        // scheduler.inRangeDirtyCount().
        scheduler.updateCamera(8.0, 64.0, 8.0, 0.016, new float[] {256f, 512f, 1024f, 2048f});
        long[] keys = new long[4];
        byte[] lods = new byte[4];
        int[] flags = new int[4];
        long[] gens = new long[4];
        assertTrue(scheduler.pollNextBatch(4, keys, lods, flags, gens) > 0);
        for (int r : radii) {
            int expected = bruteForceCountDirtyWithin(table, 0, 0, r);
            assertEquals(
                    expected,
                    table.countDirtyWithinChebyshevXz(0, 0, r),
                    "Anchored countDirtyWithinChebyshevXz mismatch at radius=" + r);
            scheduler.setMaxStreamingDistanceSections(r == 0 ? 1 : r);
            assertEquals(
                    bruteForceCountDirtyWithin(table, 0, 0, r == 0 ? 1 : r),
                    scheduler.inRangeDirtyCount(),
                    "Scheduler inRangeDirtyCount mismatch at radius=" + r);
        }
        // 3. Move camera to (10, -7) so anchor shifts on next poll; verify parity both pre-reanchor
        // and post-reanchor!
        scheduler.updateCamera(
                10 * 16.0 + 8.0,
                64.0,
                -7 * 16.0 + 8.0,
                0.016,
                new float[] {256f, 512f, 1024f, 2048f});
        scheduler.setMaxStreamingDistanceSections(13);
        assertEquals(
                bruteForceCountDirtyWithin(table, 10, -7, 13),
                scheduler.inRangeDirtyCount(),
                "Stale-anchor fallback must remain exact after chunk crossing");
        assertTrue(scheduler.pollNextBatch(2, keys, lods, flags, gens) > 0);
        assertEquals(
                bruteForceCountDirtyWithin(table, 10, -7, 13),
                scheduler.inRangeDirtyCount(),
                "Re-anchored ring-count path must remain exact after chunk crossing");
    }

    @Test
    void boundedOuterRingRadialPollKeepsInnerRingsStrictAndAdvancesOuterRollingCursor() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.updateCamera(8.0, 96.0, 8.0, 0.016, new float[] {512f, 768f, 1536f, 2048f});
        scheduler.setMaxStreamingDistanceSections(20);

        // Populate 2,000 dirty entries in outer ring 12 (cheb=12 > STRICT_INNER_RADIAL_RINGS=4)
        for (int i = 0; i < 2_000; i++) {
            int cz = -12 + (i % 25);
            int sy = (i / 25) % 16;
            int cx = ((i / 400) & 1) == 0 ? 12 : -12;
            table.markSectionDirty(
                    PackedNodeKey.packLod0(cx, sy, cz), WorldSectionResidencyTable.DIRTY_GEO);
        }
        // Plus one inner-ring entry at ring 3: MUST still be selected first even with a 1 ns outer
        // scan budget!
        long innerKey = PackedNodeKey.packLod0(3, 6, 0);
        table.markSectionDirty(innerKey, WorldSectionResidencyTable.DIRTY_GEO);

        long[] keys = new long[16];
        byte[] lods = new byte[16];
        int[] flags = new int[16];
        long[] gens = new long[16];
        int n1 = scheduler.pollNextBatch(16, keys, lods, flags, gens, 1L);
        assertTrue(n1 >= 1, "Must select inner-ring entry even under 1 ns outer-ring scan cap");
        assertEquals(
                innerKey, keys[0], "Inner ring (r <= 4) must always drain ahead of outer rings");

        // Now inner rings are empty: verify outer-ring mid-ring stop caps visited entries and
        // advances rolling cursor!
        int[] visitedFirst = {0};
        long[] firstRing12Key = {Long.MIN_VALUE};
        table.forEachDirtyRadial(
                0,
                0,
                20,
                null,
                () -> visitedFirst[0] >= 32,
                (k, f, g, l) -> {
                    if (visitedFirst[0] == 0) {
                        firstRing12Key[0] = k;
                    }
                    visitedFirst[0]++;
                });
        assertEquals(
                32,
                visitedFirst[0],
                "Outer-ring entry stop predicate must halt mid-ring instead of scanning all 2,000 entries");

        int[] visitedSecond = {0};
        long[] secondRing12Key = {Long.MIN_VALUE};
        table.forEachDirtyRadial(
                0,
                0,
                20,
                null,
                () -> visitedSecond[0] >= 32,
                (k, f, g, l) -> {
                    if (visitedSecond[0] == 0) {
                        secondRing12Key[0] = k;
                    }
                    visitedSecond[0]++;
                });
        assertEquals(32, visitedSecond[0]);
        assertTrue(
                secondRing12Key[0] != firstRing12Key[0],
                "Per-ring rolling cursor must advance across consecutive outer-ring polls");
    }

    @Test
    void pollNextBatchNeverStarvesInFrustumReadySectionsBehind15000OuterDirtyEntries() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.updateCamera(8.0, 96.0, 8.0, 0.016, new float[] {512f, 768f, 1536f, 2048f});
        scheduler.setMaxStreamingDistanceSections(16);
        // Frustum half-space strictly looking toward +Z (z >= 0) so all negative-Z sections are out
        // of frustum.
        float[] plusZFrustum = new float[24];
        for (int p = 0; p < 6; p++) {
            plusZFrustum[p * 4] = 0f;
            plusZFrustum[p * 4 + 1] = 0f;
            plusZFrustum[p * 4 + 2] = 1f;
            plusZFrustum[p * 4 + 3] = 0f;
        }
        scheduler.updateCameraViewState(plusZFrustum, 0f, 0f, 1f, 0f);

        // 1) Populate 15,000 dirty sections across outer rings 5..16, with dense out-of-frustum
        // (-Z) entries in rings 5..16
        //    and ready in-frustum (+Z) sections in rings 8..16.
        int added = 0;
        for (int r = 5; r <= 16 && added < 15_000; r++) {
            for (int cx = -r; cx <= r && added < 15_000; cx++) {
                for (int sy = -4; sy <= 19 && added < 15_000; sy++) {
                    table.markSectionDirty(
                            PackedNodeKey.packLod0(cx, sy, -r),
                            WorldSectionResidencyTable.DIRTY_GEO);
                    added++;
                }
            }
            for (int cz = -r + 1; cz < r && added < 15_000; cz++) {
                for (int sy = -4; sy <= 19 && added < 15_000; sy++) {
                    if (cz < 0) {
                        table.markSectionDirty(
                                PackedNodeKey.packLod0(-r, sy, cz),
                                WorldSectionResidencyTable.DIRTY_GEO);
                        table.markSectionDirty(
                                PackedNodeKey.packLod0(r, sy, cz),
                                WorldSectionResidencyTable.DIRTY_GEO);
                        added += 2;
                    } else if (r >= 8) {
                        table.markSectionDirty(
                                PackedNodeKey.packLod0(-r, sy, cz),
                                WorldSectionResidencyTable.DIRTY_GEO);
                        added++;
                    }
                }
            }
            if (r >= 8) {
                for (int cx = -4; cx <= 4 && added < 15_000; cx++) {
                    for (int sy = -4; sy <= 19 && added < 15_000; sy++) {
                        table.markSectionDirty(
                                PackedNodeKey.packLod0(cx, sy, r),
                                WorldSectionResidencyTable.DIRTY_GEO);
                        added++;
                    }
                }
            }
        }
        assertTrue(
                table.dirtyCount() >= 15_000,
                "Must populate >= 15,000 outer dirty entries, got " + table.dirtyCount());

        long[] keys = new long[16];
        byte[] lods = new byte[16];
        int[] flags = new int[16];
        long[] gens = new long[16];
        int inFrustumFound = 0;
        for (int p = 0; p < 8; p++) {
            int polled = scheduler.pollNextBatch(16, keys, lods, flags, gens, 1L);
            assertEquals(
                    16,
                    polled,
                    "Warm poll #" + p + " must fill full batch despite 15,000 outer dirty entries");
            for (int i = 0; i < polled; i++) {
                if (PackedNodeKey.originSectionZ(keys[i]) >= 0) {
                    inFrustumFound++;
                }
            }
        }
        assertTrue(
                inFrustumFound >= 16,
                "Per-outer-ring rolling slices must reach past 14,000+ behind-camera entries to select in-frustum +Z sections, got "
                        + inFrustumFound);

        // 2) Extreme surface-before-cave starvation test: 4,000 cave-gated entries precede 4 ready
        // sections in ring 12!
        WorldStreamingScheduler caveSched = new WorldStreamingScheduler();
        WorldSectionResidencyTable caveTable = caveSched.residency();
        caveSched.updateCamera(8.0, 128.0, 8.0, 0.016, new float[] {512f, 768f, 1536f, 2048f});
        caveSched.setMaxStreamingDistanceSections(16);
        for (int cx = -12; cx <= 12; cx++) {
            // Mark surface cap at sy=10 as DIRTY (pending), so sy=-4..8 are all cave-gated!
            caveTable.setColumnTopSectionY(cx, -12, 10);
            caveTable.markSectionDirty(
                    PackedNodeKey.packLod0(cx, 10, -12), WorldSectionResidencyTable.DIRTY_GEO);
            for (int sy = -4; sy <= 8; sy++) {
                caveTable.markSectionDirty(
                        PackedNodeKey.packLod0(cx, sy, -12), WorldSectionResidencyTable.DIRTY_GEO);
            }
        }
        // Complete all surface caps as RESIDENT? No, leave them DIRTY except move 4 ready surface
        // sections to ring 12 +Z.
        // Clear the -12 surface caps into IN_FLIGHT (so isColumnSurfaceCapPending stays true while
        // they are NOT dirty!).
        for (int cx = -12; cx <= 12; cx++) {
            caveTable.markInFlight(PackedNodeKey.packLod0(cx, 10, -12));
        }
        long[] expectedReady = {
            PackedNodeKey.packLod0(0, 6, 12),
            PackedNodeKey.packLod0(1, 6, 12),
            PackedNodeKey.packLod0(2, 6, 12),
            PackedNodeKey.packLod0(3, 6, 12)
        };
        for (long rk : expectedReady) {
            caveTable.markSectionDirty(rk, WorldSectionResidencyTable.DIRTY_GEO);
        }
        int cavePolled = caveSched.pollNextBatch(16, keys, lods, flags, gens, 1L);
        assertEquals(
                4,
                cavePolled,
                "Zero-starvation fallback must find all 4 ready sections behind cave-gated outer entries");
        java.util.Set<Long> unique = new java.util.HashSet<>();
        for (int i = 0; i < cavePolled; i++) {
            assertTrue(unique.add(keys[i]), "Fallback pass must never emit duplicate keys");
        }
        for (long rk : expectedReady) {
            assertTrue(
                    unique.contains(rk),
                    "Every ready in-range section must be selected without starvation");
        }
    }

    @Test
    void stridedOuterRingPollCapsWarmVisitsAndIncrementalLodReconcileSweepsLargeTable() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.updateCamera(8.0, 96.0, 8.0, 0.016, new float[] {96f, 256f, 512f, 1024f});
        scheduler.setMaxStreamingDistanceSections(16);

        // Populate 4,000 dirty entries across outer rings 5..14 (400 per ring, negative-Z first, +Z
        // at tail).
        for (int r = 5; r <= 14; r++) {
            for (int i = 0; i < 300; i++) {
                table.markSectionDirty(
                        PackedNodeKey.packLod0(-r + (i % (2 * r + 1)), (i / 25) % 12, -r),
                        WorldSectionResidencyTable.DIRTY_GEO);
            }
            for (int i = 0; i < 100; i++) {
                table.markSectionDirty(
                        PackedNodeKey.packLod0(-4 + (i % 9), (i / 9) % 12, r),
                        WorldSectionResidencyTable.DIRTY_GEO);
            }
        }
        int[] visits = {0};
        int[] plusZHits = {0};
        table.forEachDirtyRadial(
                0,
                0,
                16,
                null,
                null,
                32,
                256,
                (k, f, g, l) -> {
                    visits[0]++;
                    if (PackedNodeKey.originSectionZ(k) > 0) {
                        plusZHits[0]++;
                    }
                });
        assertTrue(
                visits[0] <= 256,
                "Strided warm outer-ring scan must respect total outer visit cap, got "
                        + visits[0]);
        assertTrue(
                plusZHits[0] >= 16,
                "Strided 360-deg sampling must hit tail +Z entries on first pass, got "
                        + plusZHits[0]);

        // Populate >600 settled LOD 0 residents outside new R0=64m so incremental reconcile engages
        // without a 1-frame sweep.
        WorldStreamingScheduler recSched = new WorldStreamingScheduler();
        WorldSectionResidencyTable recTable = recSched.residency();
        recSched.updateCamera(8.0, 96.0, 8.0, 0.016, new float[] {512f, 768f, 1536f, 2048f});
        int totalResidents = 0;
        for (int cx = 6; cx <= 25; cx++) {
            for (int cz = -15; cz <= 15; cz++) {
                long k = PackedNodeKey.packLod0(cx, 4, cz);
                recTable.markSectionDirty(k, WorldSectionResidencyTable.DIRTY_GEO);
                long gen = recTable.markInFlight(k, (byte) 0);
                assertTrue(recTable.markCompleted(k, recTable.worldEpoch(), gen, (byte) 0, false));
                totalResidents++;
            }
        }
        assertEquals(620, totalResidents);
        // Shrink R0 to 48m: every resident (cx >= 6 -> dist >= 96m) needs LOD transition across
        // bounded frames!
        recSched.updateCamera(8.0, 96.0, 8.0, 0.016, new float[] {48f, 256f, 512f, 1024f});
        int afterFirstFrame = recTable.dirtyCount();
        assertTrue(
                afterFirstFrame > 0 && afterFirstFrame <= 256,
                "First incremental reconcile slice must cap resident checks to <= 256, got "
                        + afterFirstFrame);
        for (int f = 0; f < 16 && recTable.dirtyCount() < totalResidents; f++) {
            recSched.updateCamera(8.0, 96.0, 8.0, 0.016, new float[] {48f, 256f, 512f, 1024f});
        }
        assertEquals(
                totalResidents,
                recTable.dirtyCount(),
                "Incremental LOD reconcile must converge all mismatched residents across bounded frame slices");
    }

    @Test
    void outerRingRd16AndRd24SurfaceSectionsNeverStarveBehindInnerRingCavesInWarmAndBurstPolls() {
        // Reproduces flying into an unfamiliar RD=16 (or RD=24) area where inner rings r=5..12 have
        // already
        // rendered their surface caps (leaving only subsurface caves & behind-camera sections
        // dirty), while
        // the outermost perimeter r=13..16 (or r=21..24) holds visible in-frustum +Z surface
        // sections.
        assertOuterRingSurfaceReachedImmediately(16, 12, 13, 16, true);
        assertOuterRingSurfaceReachedImmediately(16, 12, 13, 16, false);
        assertOuterRingSurfaceReachedImmediately(24, 20, 21, 24, true);
        assertOuterRingSurfaceReachedImmediately(24, 20, 21, 24, false);
        assertOuterRingSurfaceReachedImmediately(32, 26, 27, 30, true);
        assertOuterRingSurfaceReachedImmediately(32, 26, 27, 30, false);
    }

    @Test
    void dualTierUnrenderedSurfaceCounterStaysExactAcrossLifecycleRehashAndLateColumnTop() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.setMaxStreamingDistanceSections(16);
        scheduler.updateCamera(8.0, 160.0, 8.0, 0.016, new float[] {256f, 512f, 1024f, 2048f});

        // 1) Mark sections dirty BEFORE setColumnTopSectionY (unknown top -> initially counted as
        // unrendered surface).
        long surfKey = PackedNodeKey.packLod0(4, 10, 0);
        long subCapKey =
                PackedNodeKey.packLod0(
                        4, 9, 0); // colTopSy - 1 -> part of surface cap (not cave-gated)
        long caveKey =
                PackedNodeKey.packLod0(4, 2, 0); // colTopSy - 8 -> deep subsurface once top is set
        long farSurfKey = PackedNodeKey.packLod0(24, 10, 0); // out of RD=16 streaming range
        table.markSectionDirty(surfKey, WorldSectionResidencyTable.DIRTY_GEO);
        table.markSectionDirty(subCapKey, WorldSectionResidencyTable.DIRTY_GEO);
        table.markSectionDirty(caveKey, WorldSectionResidencyTable.DIRTY_GEO);
        table.markSectionDirty(farSurfKey, WorldSectionResidencyTable.DIRTY_GEO);
        assertEquals(4, table.unrenderedSurfaceDirtyCount());
        assertEquals(3, scheduler.inRangeUnrenderedSurfaceDirtyCount());

        // Late setColumnTopSectionY must immediately reclassify deep cave out of unrendered
        // surface!
        table.setColumnTopSectionY(4, 0, 10);
        assertEquals(3, table.unrenderedSurfaceDirtyCount());
        assertEquals(2, scheduler.inRangeUnrenderedSurfaceDirtyCount());
        assertTrue(scheduler.hasInRangeUnrenderedSurfaceAtLeast(2));
        assertFalse(scheduler.hasInRangeUnrenderedSurfaceAtLeast(3));

        // 2) Anchor radial buckets via pollNextBatch; verify in-flight / cancel / upload
        // transitions.
        long[] keys = new long[4];
        byte[] lods = new byte[4];
        int[] flags = new int[4];
        long[] gens = new long[4];
        int polled = scheduler.pollNextBatch(2, keys, lods, flags, gens, 1L);
        assertEquals(2, polled, "Tier-0 must pick both in-range surface sections first");
        assertEquals(
                1,
                table.unrenderedSurfaceDirtyCount(),
                "Only out-of-range farSurfKey remains unrendered surface");
        assertEquals(0, scheduler.inRangeUnrenderedSurfaceDirtyCount());

        // Cancel one back to dirty -> count restores immediately.
        assertTrue(
                table.markCancelled(
                        keys[0],
                        table.worldEpoch(),
                        gens[0],
                        WorldSectionResidencyTable.DIRTY_GEO));
        assertEquals(2, table.unrenderedSurfaceDirtyCount());
        assertEquals(1, scheduler.inRangeUnrenderedSurfaceDirtyCount());

        // Upload the other -> RESIDENT. Re-dirtying a RESIDENT section (DIRTY_LIGHT or DIRTY_GEO)
        // must NOT inflate unrenderedSurface!
        assertTrue(table.markUploadOutcome(keys[1], (byte) 0, true, false));
        assertTrue(table.markDirtyIfTracked(keys[1], WorldSectionResidencyTable.DIRTY_LIGHT));
        assertEquals(
                2,
                table.unrenderedSurfaceDirtyCount(),
                "Resident DIRTY_LIGHT must not count as unrendered surface");
        assertTrue(table.markDirtyIfTracked(keys[1], WorldSectionResidencyTable.DIRTY_GEO));
        assertEquals(
                2, table.unrenderedSurfaceDirtyCount(), "Resident DIRTY_GEO still has GPU slot");

        // Evicting GPU slot while STATE_DIRTY immediately promotes it back to unrendered surface!
        table.onArenaEvict(keys[1], WorldSectionResidencyTable.GPU_LIVE_SLOTS);
        assertEquals(3, table.unrenderedSurfaceDirtyCount());
        assertEquals(2, scheduler.inRangeUnrenderedSurfaceDirtyCount());

        // 3) Force hash-table growth (rehash) with 3,000 cave entries + 20 surface entries; verify
        // exact preservation.
        for (int cx = -10; cx <= 10; cx++) {
            table.setColumnTopSectionY(cx, 6, 12);
            for (int sy = -4; sy <= 6; sy++) {
                table.markSectionDirty(
                        PackedNodeKey.packLod0(cx, sy, 6), WorldSectionResidencyTable.DIRTY_GEO);
            }
        }
        int expectedBeforeGrow = table.unrenderedSurfaceDirtyCount();
        for (int i = 0; i < 3_000; i++) {
            int cx = 40 + (i % 100);
            int cz = 40 + (i / 100);
            table.setColumnTopSectionY(cx, cz, 12);
            table.markSectionDirty(
                    PackedNodeKey.packLod0(cx, 0, cz), WorldSectionResidencyTable.DIRTY_GEO);
        }
        assertEquals(
                expectedBeforeGrow,
                table.unrenderedSurfaceDirtyCount(),
                "Rehash with 3,000 deep subsurface caves must keep unrenderedSurfaceDirtyCount exact");

        // 4) World reset clears counters completely.
        scheduler.onWorldReset();
        assertEquals(0, table.unrenderedSurfaceDirtyCount());
        assertEquals(0, scheduler.inRangeUnrenderedSurfaceDirtyCount());
    }

    @Test
    void subterraneanCameraStillPollsNearCavesAheadOfFarOuterSurface() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.setMaxStreamingDistanceSections(16);
        scheduler.setColumnTopSectionY(0, 0, 10);
        scheduler.setColumnTopSectionY(2, 0, 10);
        scheduler.setColumnTopSectionY(14, 0, 10);
        // Camera deep underground at Y=24 (camSecY=1 < topSy - 1 = 9 -> cameraSubterranean ==
        // true).
        scheduler.updateCamera(8.0, 24.0, 8.0, 0.016, new float[] {256f, 512f, 1024f, 2048f});
        assertTrue(scheduler.isCameraSubterranean());

        long nearCave = PackedNodeKey.packLod0(2, 1, 0);
        long farSurface = PackedNodeKey.packLod0(14, 10, 0);
        table.markSectionDirty(nearCave, WorldSectionResidencyTable.DIRTY_GEO);
        table.markSectionDirty(farSurface, WorldSectionResidencyTable.DIRTY_GEO);

        long[] keys = new long[1];
        byte[] lods = new byte[1];
        int[] flags = new int[1];
        long[] gens = new long[1];
        assertEquals(1, scheduler.pollNextBatch(1, keys, lods, flags, gens, 1L));
        assertEquals(
                nearCave,
                keys[0],
                "Underground camera must scan both tiers radially and pick near cave first");
    }

    private static void assertOuterRingSurfaceReachedImmediately(
            int liveRd,
            int innerCaveMaxRing,
            int outerSurfaceMinRing,
            int outerSurfaceMaxRing,
            boolean warmPaced) {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.updateCamera(
                8.0, 176.0, 8.0, 0.016, new float[] {(liveRd + 1) * 16f, 512f, 1024f, 2048f});
        scheduler.setMaxStreamingDistanceSections(liveRd + 1);
        float[] plusZFrustum = new float[24];
        for (int p = 0; p < 6; p++) {
            plusZFrustum[p * 4 + 2] = 1f;
        }
        scheduler.updateCameraViewState(plusZFrustum, 0f, 0f, 1f, 0f);

        // Fill inner rings r=5..innerCaveMaxRing with non-cave-gated subsurface caves (sy=-4..5,
        // colTopSy=10,
        // surface cap already resident) so each ring exceeds the per-ring sample cap.
        for (int r = 5; r <= innerCaveMaxRing; r++) {
            for (int cx = -r; cx <= r; cx++) {
                table.setColumnTopSectionY(cx, r, 10);
                long capKey = PackedNodeKey.packLod0(cx, 10, r);
                table.markSectionDirty(capKey, WorldSectionResidencyTable.DIRTY_GEO);
                long capGen = table.markInFlight(capKey, (byte) 0);
                table.markCompleted(capKey, table.worldEpoch(), capGen, (byte) 0, false);
                for (int sy = -4; sy <= 5; sy++) {
                    table.markSectionDirty(
                            PackedNodeKey.packLod0(cx, sy, r),
                            WorldSectionResidencyTable.DIRTY_GEO);
                }
            }
        }
        // Populate outermost perimeter with visible +Z surface sections (sy=10, colTopSy=10).
        int expectedOuterSurface = 0;
        for (int r = outerSurfaceMinRing; r <= outerSurfaceMaxRing; r++) {
            for (int cx = -2; cx <= 2; cx++) {
                table.setColumnTopSectionY(cx, r, 10);
                table.markSectionDirty(
                        PackedNodeKey.packLod0(cx, 10, r), WorldSectionResidencyTable.DIRTY_GEO);
                expectedOuterSurface++;
            }
        }

        int batchSize = warmPaced ? 16 : 48;
        long[] keys = new long[batchSize];
        byte[] lods = new byte[batchSize];
        int[] flags = new int[batchSize];
        long[] gens = new long[batchSize];
        int polled =
                scheduler.pollNextBatch(batchSize, keys, lods, flags, gens, warmPaced ? 1L : 0L);
        assertEquals(batchSize, polled);

        int outerSurfacePicked = 0;
        for (int i = 0; i < polled; i++) {
            int sy = PackedNodeKey.originSectionY(keys[i]);
            int sz = PackedNodeKey.originSectionZ(keys[i]);
            if (sy == 10 && sz >= outerSurfaceMinRing && sz <= outerSurfaceMaxRing) {
                outerSurfacePicked++;
            }
        }
        int minExpected = Math.min(batchSize, expectedOuterSurface);
        assertEquals(
                minExpected,
                outerSurfacePicked,
                "RD="
                        + liveRd
                        + " warm="
                        + warmPaced
                        + ": visible outer-ring surface sections r="
                        + outerSurfaceMinRing
                        + ".."
                        + outerSurfaceMaxRing
                        + " must immediately displace inner-ring underground caves on the very first poll");
    }

    private static int bruteForceCountDirtyWithin(
            WorldSectionResidencyTable table, int camSecX, int camSecZ, int maxCheb) {
        int[] count = {0};
        table.forEachDirty((key, _, _, _) -> {
            int cheb =
                    Math.max(
                            Math.abs(PackedNodeKey.originSectionX(key) - camSecX),
                            Math.abs(PackedNodeKey.originSectionZ(key) - camSecZ));
            if (cheb <= maxCheb) {
                count[0]++;
            }
        });
        return count[0];
    }
}
