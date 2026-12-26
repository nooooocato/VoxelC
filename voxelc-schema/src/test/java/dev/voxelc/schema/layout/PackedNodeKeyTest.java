package dev.voxelc.schema.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * L0 unit tests for the unified 55-bit {@link PackedNodeKey} packing across {@code +-30,000,000 m}
 * world coordinates, {@code nodeShift in [0..4]}, and hierarchy navigation ({@code
 * parent/child/neighbor}).
 */
final class PackedNodeKeyTest {

    @Test
    void roundTripsExtremeWorldCoordinatesAcrossAllNodeShifts() {
        int[] blockCoords = {
            -30_000_000,
            -29_999_999,
            -16_777_216,
            -1_024,
            -17,
            -16,
            -1,
            0,
            1,
            15,
            16,
            1_024,
            16_777_216,
            29_999_999,
            30_000_000
        };
        int[] blockYs = {-2048, -64, -1, 0, 63, 319, 2032};

        for (int shift = 0; shift <= PackedNodeKey.MAX_NODE_SHIFT; shift++) {
            int extentMeters = 16 << shift;
            for (int bx : blockCoords) {
                for (int bz : blockCoords) {
                    for (int by : blockYs) {
                        long key = PackedNodeKey.fromBlock(shift, bx, by, bz);
                        assertEquals(0L, key >>> 55, "PackedNodeKey must strictly fit in 55 bits");
                        assertEquals(shift, PackedNodeKey.nodeShift(key));
                        assertEquals(bx >> (4 + shift), PackedNodeKey.nx(key));
                        assertEquals(bz >> (4 + shift), PackedNodeKey.nz(key));
                        assertEquals(by >> (4 + shift), PackedNodeKey.ny(key));
                        assertEquals(extentMeters, PackedNodeKey.extentMeters(key));

                        long repacked =
                                PackedNodeKey.pack(
                                        PackedNodeKey.nodeShift(key),
                                        PackedNodeKey.nx(key),
                                        PackedNodeKey.nz(key),
                                        PackedNodeKey.ny(key));
                        assertEquals(key, repacked);
                    }
                }
            }
        }
    }

    @Test
    void enforcesBitFieldLayoutAndHierarchyOperations() {
        long key = PackedNodeKey.pack(2, -123_456, 654_321, -42);
        assertEquals(2, PackedNodeKey.nodeShift(key));
        assertEquals(-123_456, PackedNodeKey.nx(key));
        assertEquals(654_321, PackedNodeKey.nz(key));
        assertEquals(-42, PackedNodeKey.ny(key));
        assertEquals(-123_456 << 2, PackedNodeKey.originSectionX(key));
        assertEquals(654_321 << 2, PackedNodeKey.originSectionZ(key));
        assertEquals(-42 << 2, PackedNodeKey.originSectionY(key));
        assertEquals(4, PackedNodeKey.extentSections(key));
        assertEquals(64, PackedNodeKey.extentMeters(key));

        long parent = PackedNodeKey.parent(key);
        assertEquals(3, PackedNodeKey.nodeShift(parent));
        assertEquals(-123_456 >> 1, PackedNodeKey.nx(parent));
        assertEquals(654_321 >> 1, PackedNodeKey.nz(parent));
        assertEquals(-42 >> 1, PackedNodeKey.ny(parent));

        long[] children = new long[8];
        for (int oct = 0; oct < 8; oct++) {
            children[oct] = PackedNodeKey.child(parent, oct);
            assertEquals(parent, PackedNodeKey.parent(children[oct]));
            for (int prev = 0; prev < oct; prev++) {
                assertNotEquals(children[prev], children[oct]);
            }
        }
        assertTrue(Arrays.stream(children).anyMatch(c -> c == key));

        assertEquals(
                PackedNodeKey.pack(2, -123_455, 654_321, -42),
                PackedNodeKey.neighbor(key, 1, 0, 0));
        assertEquals(
                PackedNodeKey.pack(2, -123_457, 654_321, -42),
                PackedNodeKey.neighbor(key, -1, 0, 0));
        assertEquals(
                PackedNodeKey.pack(2, -123_456, 654_322, -42),
                PackedNodeKey.neighbor(key, 0, 0, 1));
        assertEquals(
                PackedNodeKey.pack(2, -123_456, 654_321, -41),
                PackedNodeKey.neighbor(key, 0, 1, 0));

        assertThrows(IllegalArgumentException.class, () -> PackedNodeKey.pack(-1, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> PackedNodeKey.pack(5, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> PackedNodeKey.pack(0, 1 << 21, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> PackedNodeKey.pack(0, 0, 0, 128));
    }
}
