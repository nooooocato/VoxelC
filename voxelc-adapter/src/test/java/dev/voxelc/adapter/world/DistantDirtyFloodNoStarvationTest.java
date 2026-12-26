package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.schema.layout.PackedNodeKey;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

/**
 * Verifies that distant {@code onBlockDirty} / {@code onSectionDirtyWithNeighbors} notifications
 * never flood {@code DIRTY_HIGH_PRIORITY}, never manufacture phantom all-air sky sections, and
 * never starve near-camera {@code L0_LIVE} sections during {@code RD=16} flight.
 */
final class DistantDirtyFloodNoStarvationTest {

    @Test
    void distantBlockAndSectionDirtyNeverFloodHighPrioOrCreateAirSkySections() {
        CowSectionStreamDriver driver = new CowSectionStreamDriver();
        WorldSectionResidencyTable residency = driver.scheduler().residency();
        driver.scheduler().setMaxStreamingDistanceSections(16);
        driver.scheduler()
                .updateCamera(8.0, 140.0, 8.0, 0.016, new float[] {256f, 512f, 1024f, 2048f});

        // Distant light/chunk neighbor broadcasts across RD=16 (simulating ScalableLux /
        // ClientLevel flood).
        for (int cx = -16; cx <= 16; cx++) {
            for (int cz = -16; cz <= 16; cz++) {
                if (Math.max(Math.abs(cx), Math.abs(cz)) <= 2) {
                    continue;
                }
                for (int sy = -4; sy <= 20; sy++) {
                    driver.onSectionDirtyWithNeighbors(cx, sy, cz);
                }
            }
        }
        assertEquals(
                0,
                residency.highPrioDirtyCount(),
                "Distant onSectionDirtyWithNeighbors must never enter highPrioDirtySlotList");
        assertEquals(
                0,
                residency.dirtyCount(),
                "Distant onSectionDirtyWithNeighbors must not manufacture phantom dirty entries for untracked air sections");

        // Distant block update (e.g., falling gravel 10 chunks away) marks ONLY center section at
        // normal DIRTY_GEO.
        driver.onBlockDirty(new BlockPos(10 * 16, 64, 10 * 16));
        long distantKey = PackedNodeKey.packLod0(10, 4, 10);
        assertEquals(
                1,
                residency.dirtyCount(),
                "Distant corner-block dirty must only mark center section when neighbors are untracked");
        assertEquals(
                0,
                residency.highPrioDirtyCount(),
                "Distant onBlockDirty must never tag DIRTY_HIGH_PRIORITY");
        assertEquals(WorldSectionResidencyTable.DIRTY_GEO, residency.dirtyFlagsOf(distantKey));

        // Near-camera player edit within cheb3D <= 2 MUST still get immediate DIRTY_HIGH_PRIORITY +
        // DIRTY_SYNC_EDIT.
        // Camera is at section (0, 8, 0).
        driver.onBlockDirty(new BlockPos(16, 8 * 16, 0));
        long nearCenter = PackedNodeKey.packLod0(1, 8, 0);
        assertTrue(
                (residency.dirtyFlagsOf(nearCenter) & WorldSectionResidencyTable.DIRTY_SYNC_EDIT)
                        != 0);
        assertTrue(
                (residency.dirtyFlagsOf(nearCenter)
                                & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY)
                        != 0);
        assertTrue(residency.highPrioDirtyCount() > 0 && residency.highPrioDirtyCount() <= 8);

        // Out-of-vertical-bounds section dirty must be silently ignored (never leaks undeletable
        // ghost entries).
        driver.onBlockDirty(new BlockPos(0, -100, 0));
        driver.onSectionDirtyWithNeighbors(0, 25, 0);
        assertEquals(
                WorldSectionResidencyTable.STATE_UNLOADED,
                residency.stateOf(PackedNodeKey.packLod0(0, -7, 0)));
        assertEquals(
                WorldSectionResidencyTable.STATE_UNLOADED,
                residency.stateOf(PackedNodeKey.packLod0(0, 25, 0)));

        // Distant section outside RD is ignored completely.
        driver.onBlockDirty(new BlockPos(25 * 16, 64, 0));
        assertFalse(
                residency.stateOf(PackedNodeKey.packLod0(25, 4, 0))
                        == WorldSectionResidencyTable.STATE_DIRTY);
    }
}
