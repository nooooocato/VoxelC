package dev.voxelc.core.streaming;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import org.junit.jupiter.api.Test;

/**
 * Verifies that pathological high-priority dirty bursts stay O(1)-bounded in {@link
 * WorldSectionResidencyTable} and stale distant high-priority entries auto-demote to normal radial
 * {@code DIRTY_GEO} without starving near-camera {@code L0_LIVE} streaming.
 */
final class HighPriorityDirtyFloodGuardTest {

    @Test
    void distantHighPrioFloodAutoDemotesOnCameraMoveAndBoundedPollNeverStarvesNearChunks() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.setMaxStreamingDistanceSections(18);
        scheduler.updateCamera(8.0, 96.0, 8.0, 0.016, new float[] {256f, 512f, 1024f, 2048f});

        // Simulate 15,000 distant sections accidentally tagged DIRTY_HIGH_PRIORITY at cheb 6..16.
        for (int cx = -16; cx <= 16; cx++) {
            for (int cz = -16; cz <= 16; cz++) {
                if (Math.max(Math.abs(cx), Math.abs(cz)) < 6) {
                    continue;
                }
                for (int sy = -2; sy < 14; sy++) {
                    table.markSectionDirty(
                            PackedNodeKey.packLod0(cx, sy, cz),
                            WorldSectionResidencyTable.DIRTY_GEO
                                    | WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY);
                }
            }
        }
        int floodCount = table.highPrioDirtyCount();
        assertTrue(
                floodCount > 10_000,
                "Expected >10,000 high-prio dirty entries in synthetic flood, got " + floodCount);

        // Add a real near-camera missing L0_LIVE section at (1, 6, 0).
        long nearKey = PackedNodeKey.packLod0(1, 6, 0);
        table.markSectionDirty(nearKey, WorldSectionResidencyTable.DIRTY_GEO);

        // Moving one chunk automatically demotes stale distant high-prio slots back to normal
        // DIRTY_GEO.
        scheduler.updateCamera(24.0, 96.0, 8.0, 0.016, new float[] {256f, 512f, 1024f, 2048f});
        assertEquals(
                0,
                table.highPrioDirtyCount(),
                "Distant cheb > 4 high-prio entries must auto-demote to normal radial DIRTY_GEO on camera chunk change");
        assertFalse(table.hasHighPriorityDirty());
        assertEquals(
                WorldSectionResidencyTable.STATE_DIRTY,
                table.stateOf(PackedNodeKey.packLod0(10, 4, 10)),
                "Demoted entries must remain STATE_DIRTY (never silently dropped)");

        long[] keys = new long[16];
        byte[] lods = new byte[16];
        int[] flags = new int[16];
        long[] gens = new long[16];
        long startNs = System.nanoTime();
        int polled = scheduler.pollNextBatch(16, keys, lods, flags, gens, 1L);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertTrue(polled >= 1, "pollNextBatch must immediately return near-camera dirty sections");
        assertEquals(
                nearKey,
                keys[0],
                "Near-camera L0_LIVE section must win top slot without starvation");
        assertTrue(
                elapsedMs < 50L,
                "Bounded poll after demotion must finish in microseconds/ms, took "
                        + elapsedMs
                        + "ms");
    }

    @Test
    void missingInFrustumGeometryStrictlyBeatsAlreadyResidentLightOnlySectionsEvenNearCamera() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.setMaxStreamingDistanceSections(16);
        scheduler.updateCamera(8.0, 96.0, 8.0, 0.016, new float[] {256f, 512f, 1024f, 2048f});

        // Mark 8 already-resident near-camera sections (cheb 1..2) as DIRTY_LIGHT only (ScalableLux
        // light churn).
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                long resKey = PackedNodeKey.packLod0(dx, 6, dz);
                long gen = table.markSectionDirty(resKey, WorldSectionResidencyTable.DIRTY_GEO);
                table.markInFlight(resKey, (byte) 0);
                table.markUploadOutcome(resKey, (byte) 0, true, false);
                assertTrue(table.hasGpuSlot(resKey));
                table.markDirtyIfTracked(resKey, WorldSectionResidencyTable.DIRTY_LIGHT);
            }
        }

        // Add 2 completely missing (!hasGpuSlot) visible DIRTY_GEO sections at cheb = 8.
        long missing1 = PackedNodeKey.packLod0(8, 6, 0);
        long missing2 = PackedNodeKey.packLod0(0, 6, 8);
        table.markSectionDirty(missing1, WorldSectionResidencyTable.DIRTY_GEO);
        table.markSectionDirty(missing2, WorldSectionResidencyTable.DIRTY_GEO);

        long[] keys = new long[4];
        byte[] lods = new byte[4];
        int[] flags = new int[4];
        long[] gens = new long[4];
        int polled = scheduler.pollNextBatch(4, keys, lods, flags, gens, 1L);
        assertEquals(4, polled);
        assertTrue(
                (keys[0] == missing1 && keys[1] == missing2)
                        || (keys[0] == missing2 && keys[1] == missing1),
                "Missing (!hasGpuSlot) geometry sections must strictly beat already-rendered DIRTY_LIGHT tweaks");
    }

    @Test
    void visibleOuterSurfaceTerrainStrictlyBeatsNearDeepSubsurfaceCavesWhenAboveGround() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        WorldSectionResidencyTable table = scheduler.residency();
        scheduler.setMaxStreamingDistanceSections(16);
        scheduler.setColumnTopSectionY(0, 0, 8);
        scheduler.updateCamera(8.0, 180.0, 8.0, 0.016, new float[] {256f, 512f, 1024f, 2048f});

        // Near column at cheb = 3 has finished surface cap (sy = 8, 7) and 10 dirty deep subsurface
        // caves (sy = -4..5).
        scheduler.setColumnTopSectionY(3, 0, 8);
        for (int sy = 7; sy <= 8; sy++) {
            long cap = PackedNodeKey.packLod0(3, sy, 0);
            table.markSectionDirty(cap, WorldSectionResidencyTable.DIRTY_GEO);
            table.markInFlight(cap, (byte) 0);
            table.markUploadOutcome(cap, (byte) 0, true, false);
        }
        for (int sy = -4; sy <= 5; sy++) {
            table.markSectionDirty(
                    PackedNodeKey.packLod0(3, sy, 0), WorldSectionResidencyTable.DIRTY_GEO);
        }

        // Outer column at cheb = 12 has missing visible surface mountain peak (sy = 10, 9).
        scheduler.setColumnTopSectionY(12, 0, 10);
        long outerPeak1 = PackedNodeKey.packLod0(12, 10, 0);
        long outerPeak2 = PackedNodeKey.packLod0(12, 9, 0);
        table.markSectionDirty(outerPeak1, WorldSectionResidencyTable.DIRTY_GEO);
        table.markSectionDirty(outerPeak2, WorldSectionResidencyTable.DIRTY_GEO);

        long[] keys = new long[4];
        byte[] lods = new byte[4];
        int[] flags = new int[4];
        long[] gens = new long[4];
        int polled = scheduler.pollNextBatch(4, keys, lods, flags, gens, 1L);
        assertEquals(4, polled);
        assertTrue(
                (keys[0] == outerPeak1 && keys[1] == outerPeak2)
                        || (keys[0] == outerPeak2 && keys[1] == outerPeak1),
                "Visible outer mountain surface must strictly beat near deep subsurface caves when above ground");
    }

    @Test
    void boundedRadialPollCapsPathologicalHighPrioVisitCountToO1() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable();
        for (int i = 0; i < 4_000; i++) {
            table.markSectionDirty(
                    PackedNodeKey.packLod0(i & 31, (i >>> 5) & 7, (i >>> 8) & 15),
                    WorldSectionResidencyTable.DIRTY_GEO
                            | WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY);
        }
        int[] hpVisited = {0};
        table.forEachDirtyRadial(
                0,
                0,
                16,
                null,
                () -> false,
                32,
                256,
                (key, fl, gen, lod) -> {
                    if ((fl & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY) != 0) {
                        hpVisited[0]++;
                    }
                });
        assertEquals(
                WorldSectionResidencyTable.MAX_HIGH_PRIO_VISITS_PER_BOUNDED_POLL,
                hpVisited[0],
                "Bounded radial poll must cap pathological high-prio visits at MAX_HIGH_PRIO_VISITS_PER_BOUNDED_POLL");
    }
}
