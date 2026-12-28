package dev.voxelc.core.streaming;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import org.junit.jupiter.api.Test;

/**
 * Phase 3 M3.1 red-lock contract tests for {@link WorldStreamingScheduler} retention-evicted {@code
 * LOD 0} re-entry promotion under large {@code RD = 16} residency tables.
 *
 * <p>When a live vanilla chunk column drifts outside {@code R0} and its sections are
 * retention-evicted via {@link WorldStreamingScheduler#onArenaSectionEvicted(int, int, int,
 * boolean)} ({@code pressureEviction = false} -> {@code STATE_EMPTY}, {@code residentLod = 1}),
 * moving or teleporting the camera back strictly inside {@code R0 - HYSTERESIS_BLOCKS} MUST
 * re-promote all sections of that column to {@code STATE_DIRTY} within {@code <= 2} {@link
 * WorldStreamingScheduler#updateCamera} ticks instead of starving behind thousands of {@code
 * STATE_RESIDENT} {@code LOD 0} entries in the incremental table sweep.
 */
final class RetentionEvictedLod0ReentryPromotionContractTest {

    private static final float R0_BLOCKS = 256.0f;
    private static final double HYSTERESIS_BLOCKS = 32.0;
    private static final float[] RD16_RING_RADII = {R0_BLOCKS, 512.0f, 1024.0f, 2048.0f};

    private static WorldStreamingScheduler createScheduler(WorldSectionResidencyTable table) {
        WorldStreamingScheduler scheduler =
                new WorldStreamingScheduler(table, new VelocityPredictor());
        scheduler.setLodRingSelector((horizDist, dist3d, curLod) -> {
            int base = 3;
            for (int lod = 0; lod < RD16_RING_RADII.length; lod++) {
                if (horizDist <= RD16_RING_RADII[lod]) {
                    base = lod;
                    break;
                }
            }
            if (curLod >= 0 && curLod < RD16_RING_RADII.length && base != curLod) {
                if (base > curLod && horizDist <= RD16_RING_RADII[curLod] + HYSTERESIS_BLOCKS) {
                    return curLod;
                }
                if (base < curLod
                        && curLod > 0
                        && horizDist
                                >= Math.max(0.0, RD16_RING_RADII[curLod - 1] - HYSTERESIS_BLOCKS)) {
                    return curLod;
                }
            }
            return base;
        });
        return scheduler;
    }

    private static void markSectionResidentLod0(
            WorldSectionResidencyTable table, int sx, int sy, int sz) {
        long key = PackedNodeKey.packLod0(sx, sy, sz);
        table.onChunkLoad(key, 1L);
        long gen = table.generation(key);
        table.markDispatched(key, (byte) 0, SectionSourceKind.LIVE_WORLD);
        table.onGpuCommit(
                key,
                (byte) 0,
                SectionSourceKind.LIVE_WORLD,
                gen,
                (byte) 0x3F,
                (byte) 0xFF,
                WorldSectionResidencyTable.GPU_LIVE_SLOTS);
    }

    private static void populateLargeRd16ResidentGrid(WorldSectionResidencyTable table) {
        // 29 x 29 = 841 columns x 6 vertical sections = 5,046 STATE_RESIDENT LOD 0 entries.
        for (int cx = -14; cx <= 14; cx++) {
            for (int cz = -14; cz <= 14; cz++) {
                for (int sy = 0; sy < 6; sy++) {
                    markSectionResidentLod0(table, cx, sy, cz);
                }
            }
        }
    }

    @Test
    void retentionEvictedColumnInsideRdRePromotesWithinTwoTicksUnderLargeResidencyTable() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable(16_384);
        WorldStreamingScheduler scheduler = createScheduler(table);
        populateLargeRd16ResidentGrid(table);

        // Target live column strictly outside R0 + HYSTERESIS_BLOCKS from initial camera (8, 64,
        // 8):
        // centerX = 22 * 16 + 8 = 360.0 -> horizDist = 352.0 > 288.0.
        int targetCx = 22;
        int targetCz = 0;
        int sectionCount = 8;
        for (int sy = 0; sy < sectionCount; sy++) {
            markSectionResidentLod0(table, targetCx, sy, targetCz);
        }
        assertTrue(
                table.residentCount() >= 4_500,
                "Expected >= 4,500 STATE_RESIDENT LOD 0 sections; got " + table.residentCount());

        scheduler.updateCamera(8.0, 64.0, 8.0, 0.016, RD16_RING_RADII);

        // Retention-evict all 8 sections of the target column while it sits outside R0.
        for (int sy = 0; sy < sectionCount; sy++) {
            assertTrue(
                    scheduler.onArenaSectionEvicted(targetCx, sy, targetCz, false),
                    "Retention eviction must transition STATE_RESIDENT section sy=" + sy);
            long key = PackedNodeKey.packLod0(targetCx, sy, targetCz);
            assertEquals(
                    WorldSectionResidencyTable.STATE_EMPTY,
                    table.stateOf(key),
                    "Retention-evicted section must enter STATE_EMPTY");
            assertEquals(
                    (byte) 1,
                    table.residentLodOf(key),
                    "Retention-evicted LOD 0 section must record residentLod=1");
        }

        // Reverse/teleport camera directly onto (targetCx, targetCz) (distance = 0 << R0 - 32).
        double targetX = (targetCx << 4) + 8.0;
        double targetZ = (targetCz << 4) + 8.0;
        scheduler.updateCamera(targetX, 64.0, targetZ, 0.016, RD16_RING_RADII);
        scheduler.updateCamera(targetX, 64.0, targetZ, 0.016, RD16_RING_RADII);

        int promotedToDirty = 0;
        for (int sy = 0; sy < sectionCount; sy++) {
            long key = PackedNodeKey.packLod0(targetCx, sy, targetCz);
            if (table.stateOf(key) == WorldSectionResidencyTable.STATE_DIRTY) {
                promotedToDirty++;
            }
        }
        assertEquals(
                sectionCount,
                promotedToDirty,
                "All "
                        + sectionCount
                        + " retention-evicted sections of column ("
                        + targetCx
                        + ","
                        + targetCz
                        + ") strictly inside R0 - HYSTERESIS_BLOCKS must transition back to"
                        + " STATE_DIRTY within <= 2 updateCamera ticks without starving behind "
                        + table.residentCount()
                        + " STATE_RESIDENT entries; promoted="
                        + promotedToDirty);
    }

    @Test
    void retentionEvictedColumnOutsideR0DoesNotPingPongReDirty() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable(16_384);
        WorldStreamingScheduler scheduler = createScheduler(table);
        populateLargeRd16ResidentGrid(table);

        int targetCx = 22;
        int targetCz = 0;
        int sectionCount = 8;
        for (int sy = 0; sy < sectionCount; sy++) {
            markSectionResidentLod0(table, targetCx, sy, targetCz);
        }
        scheduler.updateCamera(8.0, 64.0, 8.0, 0.016, RD16_RING_RADII);

        for (int sy = 0; sy < sectionCount; sy++) {
            assertTrue(scheduler.onArenaSectionEvicted(targetCx, sy, targetCz, false));
        }

        // Keep camera strictly outside R0 + HYSTERESIS_BLOCKS (dist >= 320 > 288) for 10 ticks.
        for (int tick = 0; tick < 10; tick++) {
            double camX = 8.0 + ((tick & 1) == 0 ? 0.0 : 12.0);
            double camZ = 8.0 + ((tick & 2) == 0 ? 0.0 : 12.0);
            scheduler.updateCamera(camX, 64.0, camZ, 0.016, RD16_RING_RADII);
        }
        scheduler.forceReconcileResidentLods();

        int redirtied = 0;
        for (int sy = 0; sy < sectionCount; sy++) {
            long key = PackedNodeKey.packLod0(targetCx, sy, targetCz);
            if (table.stateOf(key) == WorldSectionResidencyTable.STATE_DIRTY) {
                redirtied++;
            }
        }
        assertEquals(
                0,
                redirtied,
                "Retention-evicted column remaining outside R0 + HYSTERESIS_BLOCKS must never"
                        + " ping-pong back to STATE_DIRTY");
    }

    @Test
    void alreadyResidentLod0InsideRdIsNotReDirtied() {
        WorldSectionResidencyTable table = new WorldSectionResidencyTable(4_096);
        WorldStreamingScheduler scheduler = createScheduler(table);

        // Populate a compact grid strictly inside R0 - HYSTERESIS_BLOCKS (max corner ~181 < 224).
        for (int cx = -8; cx <= 8; cx++) {
            for (int cz = -8; cz <= 8; cz++) {
                for (int sy = 0; sy < 4; sy++) {
                    markSectionResidentLod0(table, cx, sy, cz);
                }
            }
        }
        int expectedResidents = 17 * 17 * 4;
        assertEquals(expectedResidents, table.residentCount());
        assertEquals(0, table.dirtyCount());

        for (int tick = 0; tick < 6; tick++) {
            double camX = 8.0 + tick * 4.0;
            double camZ = 8.0 - tick * 3.0;
            scheduler.updateCamera(camX, 64.0, camZ, 0.016, RD16_RING_RADII);
        }

        assertEquals(
                0,
                table.dirtyCount(),
                "Resident LOD 0 sections remaining inside R0 must not be spuriously re-dirtied");
        assertEquals(
                expectedResidents,
                table.residentCount(),
                "All in-R0 LOD 0 sections must remain STATE_RESIDENT");
        for (int sy = 0; sy < 4; sy++) {
            assertEquals(
                    WorldSectionResidencyTable.STATE_RESIDENT,
                    table.stateOf(PackedNodeKey.packLod0(0, sy, 0)));
        }
    }
}
