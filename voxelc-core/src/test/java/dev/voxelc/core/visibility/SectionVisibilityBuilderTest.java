package dev.voxelc.core.visibility;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.meshing.VoxelCoords;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for FR-4.1 {@link SectionVisibilityBuilder} 15-bit 6-face flood-fill
 * and per-slot visibility mask storage in {@link VmaRegionArena}.
 */
class SectionVisibilityBuilderTest {

    @Test
    void emptySectionHasAll15BitsSetAndFullSolidHasZeroBits() {
        boolean[] empty = new boolean[VoxelCoords.PADDED_VOLUME];
        short emptyMask = SectionVisibilityBuilder.build(empty, 0);
        assertEquals(SectionVisibilityBuilder.ALL_VISIBLE, emptyMask);
        for (int a = 0; a < 6; a++) {
            for (int b = 0; b < 6; b++) {
                assertTrue(SectionVisibilityBuilder.canSeeThrough(emptyMask, a, b));
            }
        }

        boolean[] full = new boolean[VoxelCoords.PADDED_VOLUME];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    full[VoxelCoords.paddedIndex(x, y, z)] = true;
                }
            }
        }
        short fullMask = SectionVisibilityBuilder.build(full, 4096);
        assertEquals(SectionVisibilityBuilder.NONE_VISIBLE, fullMask);
        assertFalse(SectionVisibilityBuilder.canSeeThrough(fullMask, QuadDirection.EAST.dir(), QuadDirection.WEST.dir()));
        assertFalse(SectionVisibilityBuilder.canSeeThrough(fullMask, QuadDirection.UP.dir(), QuadDirection.DOWN.dir()));
    }

    @Test
    void solidVerticalDividerWallDisconnectsEastFromWestButKeepsOtherFacesConnected() {
        boolean[] solid = new boolean[VoxelCoords.PADDED_VOLUME];
        int count = 0;
        // Solid wall at x = 8 spanning full 16x16 Y-Z plane
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                solid[VoxelCoords.paddedIndex(8, y, z)] = true;
                count++;
            }
        }
        short mask = SectionVisibilityBuilder.build(solid, count);

        assertFalse(SectionVisibilityBuilder.canSeeThrough(mask, QuadDirection.EAST.dir(), QuadDirection.WEST.dir()),
                "Solid X=8 wall must disconnect EAST (+X) from WEST (-X)");
        assertTrue(SectionVisibilityBuilder.canSeeThrough(mask, QuadDirection.EAST.dir(), QuadDirection.UP.dir()));
        assertTrue(SectionVisibilityBuilder.canSeeThrough(mask, QuadDirection.WEST.dir(), QuadDirection.UP.dir()));
        assertTrue(SectionVisibilityBuilder.canSeeThrough(mask, QuadDirection.UP.dir(), QuadDirection.DOWN.dir()));
        assertTrue(SectionVisibilityBuilder.canSeeThrough(mask, QuadDirection.NORTH.dir(), QuadDirection.SOUTH.dir()));
    }

    @Test
    void oneVoxelTunnelOpeningInSolidDividerConnectsAllSixFaces() {
        boolean[] solid = new boolean[VoxelCoords.PADDED_VOLUME];
        int count = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                if (y == 7 && z == 7) {
                    continue; // 1-voxel tunnel opening
                }
                solid[VoxelCoords.paddedIndex(8, y, z)] = true;
                count++;
            }
        }
        short mask = SectionVisibilityBuilder.build(solid, count);
        assertEquals(SectionVisibilityBuilder.ALL_VISIBLE, mask);
        assertTrue(SectionVisibilityBuilder.canSeeThrough(mask, QuadDirection.EAST.dir(), QuadDirection.WEST.dir()));
    }

    @Test
    void repeatedCallsReuseThreadLocalScratchDeterministically() {
        boolean[] floor = new boolean[VoxelCoords.PADDED_VOLUME];
        int count = 0;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                floor[VoxelCoords.paddedIndex(x, 4, z)] = true;
                count++;
            }
        }
        short first = SectionVisibilityBuilder.build(floor, count);
        assertFalse(SectionVisibilityBuilder.canSeeThrough(first, QuadDirection.UP.dir(), QuadDirection.DOWN.dir()));
        for (int i = 0; i < 64; i++) {
            assertEquals(first, SectionVisibilityBuilder.build(floor, count));
        }
    }

    @Test
    void vmaRegionArenaStoresAndResetsPerSlotVisibilityMasks() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 16)) {
            SectionKey key = new SectionKey(1, 2, 3);
            short customMask = 0x1234;
            var sec = arena.uploadSection(
                    key,
                    ByteBuffer.allocate(0), 0,
                    ByteBuffer.allocate(0), 0,
                    null, null, null, false, 1L,
                    _ -> true, _ -> 1, customMask);
            assertEquals(customMask, arena.visibilityMask(sec.sectionSlot()));

            arena.evictSection(key);
            assertEquals(SectionVisibilityBuilder.ALL_VISIBLE, arena.visibilityMask(sec.sectionSlot()));
        }
    }
}
