package dev.voxelc.core.streaming;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 unit tests for the 55-bit {@link NodeKey} packing across {@code ±30,000,000 m}
 * world coordinates and {@code nodeShift ∈ [0..4]}.
 */
final class NodeKeyTest {

    @Test
    void roundTripsExtremeWorldCoordinatesAcrossAllNodeShifts() {
        int[] blockCoords = {
                -30_000_000, -29_999_999, -16_777_216, -1_024, -17, -16, -1,
                0, 1, 15, 16, 1_024, 16_777_216, 29_999_999, 30_000_000
        };
        int[] blockYs = {-2048, -64, -1, 0, 63, 319, 2032};

        for (int shift = 0; shift <= NodeKey.MAX_NODE_SHIFT; shift++) {
            int extentMeters = 16 << shift;
            for (int bx : blockCoords) {
                for (int bz : blockCoords) {
                    for (int by : blockYs) {
                        long key = NodeKey.fromBlock(shift, bx, by, bz);
                        assertEquals(0L, key >>> 55, "NodeKey must strictly fit in 55 bits");
                        assertEquals(shift, NodeKey.nodeShift(key));
                        assertEquals(bx >> (4 + shift), NodeKey.nx(key));
                        assertEquals(bz >> (4 + shift), NodeKey.nz(key));
                        assertEquals(by >> (4 + shift), NodeKey.ny(key));
                        assertEquals(extentMeters, NodeKey.extentMeters(key));

                        long repacked = NodeKey.pack(
                                NodeKey.nodeShift(key), NodeKey.nx(key), NodeKey.nz(key), NodeKey.ny(key));
                        assertEquals(key, repacked);
                    }
                }
            }
        }
    }

    @Test
    void enforcesBitFieldLayoutAndHierarchyOperations() {
        long key = NodeKey.pack(2, -123_456, 654_321, -42);
        assertEquals(2, NodeKey.nodeShift(key));
        assertEquals(-123_456, NodeKey.nx(key));
        assertEquals(654_321, NodeKey.nz(key));
        assertEquals(-42, NodeKey.ny(key));
        assertEquals(-123_456 << 2, NodeKey.originSectionX(key));
        assertEquals(654_321 << 2, NodeKey.originSectionZ(key));
        assertEquals(-42 << 2, NodeKey.originSectionY(key));
        assertEquals(4, NodeKey.extentSections(key));
        assertEquals(64, NodeKey.extentMeters(key));

        long parent = NodeKey.parent(key);
        assertEquals(3, NodeKey.nodeShift(parent));
        assertEquals(-123_456 >> 1, NodeKey.nx(parent));
        assertEquals(654_321 >> 1, NodeKey.nz(parent));
        assertEquals(-42 >> 1, NodeKey.ny(parent));

        // All 8 children of parent cover distinct nodes and map back to parent
        long[] children = new long[8];
        for (int oct = 0; oct < 8; oct++) {
            children[oct] = NodeKey.child(parent, oct);
            assertEquals(parent, NodeKey.parent(children[oct]));
            for (int prev = 0; prev < oct; prev++) {
                assertNotEquals(children[prev], children[oct]);
            }
        }
        assertTrue(java.util.Arrays.stream(children).anyMatch(c -> c == key));

        // 6 face neighbors at same nodeShift
        assertEquals(NodeKey.pack(2, -123_455, 654_321, -42), NodeKey.neighbor(key, 1, 0, 0));
        assertEquals(NodeKey.pack(2, -123_457, 654_321, -42), NodeKey.neighbor(key, -1, 0, 0));
        assertEquals(NodeKey.pack(2, -123_456, 654_322, -42), NodeKey.neighbor(key, 0, 0, 1));
        assertEquals(NodeKey.pack(2, -123_456, 654_321, -41), NodeKey.neighbor(key, 0, 1, 0));

        assertThrows(IllegalArgumentException.class, () -> NodeKey.pack(-1, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> NodeKey.pack(5, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> NodeKey.pack(0, 1 << 21, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> NodeKey.pack(0, 0, 0, 128));
    }
}
