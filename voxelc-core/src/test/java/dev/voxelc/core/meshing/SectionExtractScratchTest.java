package dev.voxelc.core.meshing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.meshing.SectionExtractScratch;
import dev.voxelc.schema.meshing.VoxelCoords;
import dev.voxelc.testutil.AllocationAssertions;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L0 &amp; L2 contract tests for {@link SectionExtractScratch} SWAR exposed-face bitplanes, {@code
 * long[64]} brick-major 64-tree packing, and {@code 0 B} steady-state worker allocation.
 */
final class SectionExtractScratchTest {

    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};

    @Test
    void footprintFitsL2CacheBudgetAround27Kilobytes() {
        SectionExtractScratch scratch = new SectionExtractScratch();
        int bytes = scratch.residentByteFootprint();
        assertTrue(
                bytes <= 28_672,
                "Scratch must stay <= 28 KB (~26.8 KB) for SMT L2 residency, got " + bytes);
    }

    @Test
    void swarExposedFaceMasksMatchBruteForce3DVoxelChecksAcrossRandomizedHalo() {
        SectionExtractScratch scratch = new SectionExtractScratch();
        boolean[] solidOpaque = new boolean[VoxelCoords.PADDED_VOLUME];
        Random rng = new Random(0x5EED_CAFE_2026L);

        for (int trial = 0; trial < 8; trial++) {
            int expectedSolid = 0;
            for (int y = -1; y <= 16; y++) {
                for (int z = -1; z <= 16; z++) {
                    for (int x = -1; x <= 16; x++) {
                        boolean s = rng.nextBoolean();
                        solidOpaque[VoxelCoords.paddedIndex(x, y, z)] = s;
                        if (s && x >= 0 && x < 16 && y >= 0 && y < 16 && z >= 0 && z < 16) {
                            expectedSolid++;
                        }
                    }
                }
            }

            scratch.reset();
            scratch.packFromSolidBooleans(solidOpaque);

            assertEquals(expectedSolid, scratch.solidVoxelCount);
            int expectedBuried = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        boolean self = solidOpaque[VoxelCoords.paddedIndex(x, y, z)];
                        boolean allNeighbors = true;
                        for (int dir = 0; dir < 6; dir++) {
                            boolean nSolid =
                                    solidOpaque[
                                            VoxelCoords.paddedIndex(
                                                    x + DX[dir], y + DY[dir], z + DZ[dir])];
                            boolean expectedExposed = self && !nSolid;
                            assertEquals(
                                    expectedExposed,
                                    scratch.isFaceExposed(dir, x, y, z),
                                    "SWAR exposed mismatch at trial="
                                            + trial
                                            + " dir="
                                            + dir
                                            + " ("
                                            + x
                                            + ","
                                            + y
                                            + ","
                                            + z
                                            + ")");
                            if (!nSolid) {
                                allNeighbors = false;
                            }
                        }
                        if (self && allNeighbors) {
                            expectedBuried++;
                        }
                    }
                }
            }
            assertEquals(expectedBuried, scratch.buriedSkippedCount);
        }
    }

    @Test
    void brickMajor64TreeDerivesExactOctantFullOpaque8AndBrickSkips() {
        SectionExtractScratch scratch = new SectionExtractScratch();
        boolean[] solidOpaque = new boolean[VoxelCoords.PADDED_VOLUME];

        // Fill octant 0 (0..7, 0..7, 0..7) completely solid -> 8 full bricks, octant bit 0 = 1.
        for (int y = 0; y < 8; y++) {
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    solidOpaque[VoxelCoords.paddedIndex(x, y, z)] = true;
                }
            }
        }
        // Fill octant 5 (ox=1, oz=0, oy=1 -> x=8..15, y=8..15, z=0..7) except 1 voxel at (15,15,7).
        for (int y = 8; y < 16; y++) {
            for (int z = 0; z < 8; z++) {
                for (int x = 8; x < 16; x++) {
                    solidOpaque[VoxelCoords.paddedIndex(x, y, z)] = !(x == 15 && y == 15 && z == 7);
                }
            }
        }
        // Add a single isolated voxel in brick (bx=3, by=0, bz=3) at (12, 1, 13).
        solidOpaque[VoxelCoords.paddedIndex(12, 1, 13)] = true;

        scratch.reset();
        scratch.packFromSolidBooleans(solidOpaque);

        assertEquals(
                0b0000_0001,
                scratch.octantFullOpaque8 & 0xFF,
                "Only complete 8x8x8 octant 0 must set its octantFullOpaque8 bit");
        // Brick (0,0,0) = 0 -> full solid & non-empty
        assertFalse(scratch.isBrickEmpty(0));
        assertTrue(scratch.isBrickFullSolid(0));
        // Brick (3,0,3) -> non-empty, not full solid
        int isolatedBrick = (0 << 4) | (3 << 2) | 3;
        assertFalse(scratch.isBrickEmpty(isolatedBrick));
        assertFalse(scratch.isBrickFullSolid(isolatedBrick));
        // Brick (2,0,2) -> completely empty
        int emptyBrick = (0 << 4) | (2 << 2) | 2;
        assertTrue(scratch.isBrickEmpty(emptyBrick));
        assertFalse(scratch.isBrickFullSolid(emptyBrick));
    }

    @Test
    @Tag("integration")
    void steadyStateResetAndSwarPackingAllocatesZeroBytes() {
        SectionExtractScratch scratch = new SectionExtractScratch();
        boolean[] solidOpaque = new boolean[VoxelCoords.PADDED_VOLUME];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    solidOpaque[VoxelCoords.paddedIndex(x, y, z)] = ((x + y + z) & 1) == 0;
                }
            }
        }
        AllocationAssertions.assertZeroAllocations(
                2_000,
                1_000,
                () -> {
                    scratch.reset();
                    scratch.packFromSolidBooleans(solidOpaque);
                },
                "SectionExtractScratch.reset+packFromSolidBooleans");
    }
}
