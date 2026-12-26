package dev.voxelc.core.visibility;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.VoxelCoords;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for FR-4.1 {@link SectionVisibilityBuilder} 15-bit 6-face flood-fill and per-slot
 * visibility mask storage in {@link VmaRegionArena}.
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
        assertFalse(
                SectionVisibilityBuilder.canSeeThrough(
                        fullMask, QuadDirection.EAST.dir(), QuadDirection.WEST.dir()));
        assertFalse(
                SectionVisibilityBuilder.canSeeThrough(
                        fullMask, QuadDirection.UP.dir(), QuadDirection.DOWN.dir()));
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

        assertFalse(
                SectionVisibilityBuilder.canSeeThrough(
                        mask, QuadDirection.EAST.dir(), QuadDirection.WEST.dir()),
                "Solid X=8 wall must disconnect EAST (+X) from WEST (-X)");
        assertTrue(
                SectionVisibilityBuilder.canSeeThrough(
                        mask, QuadDirection.EAST.dir(), QuadDirection.UP.dir()));
        assertTrue(
                SectionVisibilityBuilder.canSeeThrough(
                        mask, QuadDirection.WEST.dir(), QuadDirection.UP.dir()));
        assertTrue(
                SectionVisibilityBuilder.canSeeThrough(
                        mask, QuadDirection.UP.dir(), QuadDirection.DOWN.dir()));
        assertTrue(
                SectionVisibilityBuilder.canSeeThrough(
                        mask, QuadDirection.NORTH.dir(), QuadDirection.SOUTH.dir()));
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
        assertTrue(
                SectionVisibilityBuilder.canSeeThrough(
                        mask, QuadDirection.EAST.dir(), QuadDirection.WEST.dir()));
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
        assertFalse(
                SectionVisibilityBuilder.canSeeThrough(
                        first, QuadDirection.UP.dir(), QuadDirection.DOWN.dir()));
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
            var sec =
                    arena.uploadSection(
                            SectionUploadPayload.builder(key, 1L, _ -> true, _ -> 1)
                                    .voxelQuads(ByteBuffer.allocate(0), 0)
                                    .generalQuads(ByteBuffer.allocate(0), 0)
                                    .visibilityMask(customMask)
                                    .build());
            assertEquals(customMask, arena.visibilityMask(sec.sectionSlot()));

            arena.evictSection(key);
            assertEquals(
                    SectionVisibilityBuilder.ALL_VISIBLE, arena.visibilityMask(sec.sectionSlot()));
        }
    }

    @Test
    void swarFloodFillMatchesReferenceScalarBfsAcrossRandom3DCavesAndWindingTunnels() {
        Random rng = new Random(0xC0FFEE1234L);
        // 1. Winding 1-voxel tunnel crossing all Z-group word boundaries (z=3->4, 7->8, 11->12)
        // connecting NORTH (z=0) to SOUTH (z=15) through an otherwise solid cube.
        boolean[] tunnel = new boolean[VoxelCoords.PADDED_VOLUME];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    tunnel[VoxelCoords.paddedIndex(x, y, z)] = true;
                }
            }
        }
        int x = 2, y = 2;
        for (int z = 0; z < 16; z++) {
            tunnel[VoxelCoords.paddedIndex(x, y, z)] = false;
            if (z == 3 || z == 7 || z == 11) {
                for (int step = 0; step < 3; step++) {
                    x++;
                    tunnel[VoxelCoords.paddedIndex(x, y, z)] = false;
                }
                y += 2;
                tunnel[VoxelCoords.paddedIndex(x, y - 1, z)] = false;
                tunnel[VoxelCoords.paddedIndex(x, y, z)] = false;
            }
        }
        assertEquals(
                referenceScalarBuild(tunnel),
                SectionVisibilityBuilder.build(tunnel),
                "SWAR flood-fill must match scalar BFS on winding 1-voxel tunnel across Z-group boundaries");

        // 2. 25 random 3D cave grids spanning sparse-to-dense fill ratios (40%..95% solid).
        for (int trial = 0; trial < 25; trial++) {
            double solidProb = 0.40 + (trial / 24.0) * 0.55;
            boolean[] grid = new boolean[VoxelCoords.PADDED_VOLUME];
            int solidCount = 0;
            for (int gy = 0; gy < 16; gy++) {
                for (int gz = 0; gz < 16; gz++) {
                    for (int gx = 0; gx < 16; gx++) {
                        if (rng.nextDouble() < solidProb) {
                            grid[VoxelCoords.paddedIndex(gx, gy, gz)] = true;
                            solidCount++;
                        }
                    }
                }
            }
            assertEquals(
                    referenceScalarBuild(grid),
                    SectionVisibilityBuilder.build(grid, solidCount),
                    "SWAR flood-fill mismatch on random 3D grid trial="
                            + trial
                            + " solidCount="
                            + solidCount);
        }
    }

    private static short referenceScalarBuild(boolean[] solid) {
        boolean[] visited = new boolean[4096];
        int[] queue = new int[4096];
        int resultMask = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (x != 0 && x != 15 && y != 0 && y != 15 && z != 0 && z != 15) {
                        continue;
                    }
                    int start = (y << 8) | (z << 4) | x;
                    if (visited[start] || solid[VoxelCoords.paddedIndex(x, y, z)]) {
                        continue;
                    }
                    int head = 0, tail = 0;
                    visited[start] = true;
                    queue[tail++] = start;
                    int faces = 0;
                    while (head < tail) {
                        int idx = queue[head++];
                        int cx = idx & 15, cz = (idx >>> 4) & 15, cy = (idx >>> 8) & 15;
                        if (cx == 15) faces |= 1 << 0;
                        else if (!visited[idx + 1]
                                && !solid[VoxelCoords.paddedIndex(cx + 1, cy, cz)]) {
                            visited[idx + 1] = true;
                            queue[tail++] = idx + 1;
                        }
                        if (cx == 0) faces |= 1 << 1;
                        else if (!visited[idx - 1]
                                && !solid[VoxelCoords.paddedIndex(cx - 1, cy, cz)]) {
                            visited[idx - 1] = true;
                            queue[tail++] = idx - 1;
                        }
                        if (cy == 15) faces |= 1 << 2;
                        else if (!visited[idx + 256]
                                && !solid[VoxelCoords.paddedIndex(cx, cy + 1, cz)]) {
                            visited[idx + 256] = true;
                            queue[tail++] = idx + 256;
                        }
                        if (cy == 0) faces |= 1 << 3;
                        else if (!visited[idx - 256]
                                && !solid[VoxelCoords.paddedIndex(cx, cy - 1, cz)]) {
                            visited[idx - 256] = true;
                            queue[tail++] = idx - 256;
                        }
                        if (cz == 15) faces |= 1 << 4;
                        else if (!visited[idx + 16]
                                && !solid[VoxelCoords.paddedIndex(cx, cy, cz + 1)]) {
                            visited[idx + 16] = true;
                            queue[tail++] = idx + 16;
                        }
                        if (cz == 0) faces |= 1 << 5;
                        else if (!visited[idx - 16]
                                && !solid[VoxelCoords.paddedIndex(cx, cy, cz - 1)]) {
                            visited[idx - 16] = true;
                            queue[tail++] = idx - 16;
                        }
                    }
                    int bit = 0;
                    for (int a = 0; a < 6; a++) {
                        for (int b = a + 1; b < 6; b++) {
                            if ((faces & (1 << a)) != 0 && (faces & (1 << b)) != 0) {
                                resultMask |= 1 << bit;
                            }
                            bit++;
                        }
                    }
                }
            }
        }
        return (short) resultMask;
    }
}
