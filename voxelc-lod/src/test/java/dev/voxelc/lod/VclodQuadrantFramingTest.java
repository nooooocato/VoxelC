package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@link VclodQuadrantFraming}: canonical {@code 128 m} {@code (1, rx, rz)}
 * quadrant keying alongside {@code 256 m} {@code (2..4, pageX, pageZ)} super-node pages.
 */
final class VclodQuadrantFramingTest {

    @Test
    void unitCenterAndPageCoordMappingHandleSignedCoordinatesCleanly() {
        // LOD 1 uses 8x8-chunk (128m) quadrants; LOD 2..4 use 16x16-chunk (256m) pages.
        assertEquals(4, VclodQuadrantFraming.unitCenterChunk(1, 0));
        assertEquals(-4, VclodQuadrantFraming.unitCenterChunk(1, -1));
        assertEquals(8, VclodQuadrantFraming.unitCenterChunk(2, 0));
        assertEquals(-8, VclodQuadrantFraming.unitCenterChunk(2, -1));

        for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
            int rx = VclodQuadrantFraming.quadrantXFromPage(-2, q);
            int rz = VclodQuadrantFraming.quadrantZFromPage(3, q);
            long l1Key = VclodQuadrantFraming.unitPageKey(1, -2, 3, q);
            assertEquals(1, VclodV5Codec.unpackLodLevel(l1Key));
            assertEquals(rx, VclodV5Codec.unpackPageX(l1Key));
            assertEquals(rz, VclodV5Codec.unpackPageZ(l1Key));
            assertEquals(-2, VclodQuadrantFraming.pageXFromUnitKey(l1Key));
            assertEquals(3, VclodQuadrantFraming.pageZFromUnitKey(l1Key));
            assertEquals(q, PyramidPageRecord.quadrantIndex(rx, rz));
        }

        long l3Key = VclodQuadrantFraming.unitPageKey(3, -2, 3, 2);
        assertEquals(3, VclodV5Codec.unpackLodLevel(l3Key));
        assertEquals(-2, VclodQuadrantFraming.pageXFromUnitKey(l3Key));
        assertEquals(3, VclodQuadrantFraming.pageZFromUnitKey(l3Key));
    }

    @Test
    void splitPageNodesByQuadrantPartitionsAllFourQuadrantsExactly() {
        int[] vq = {0x0020_0001, 1};
        int[] pal = {0xFFFFFFFF};
        VclodV5Codec.PageNodeEntry q0 = node(-30, 4, 2, vq, pal); // rx=-4, rz=0 -> px=-2, pz=0, q=0
        VclodV5Codec.PageNodeEntry q1 = node(-20, 4, 2, vq, pal); // rx=-3, rz=0 -> px=-2, pz=0, q=1
        VclodV5Codec.PageNodeEntry q2 =
                node(-30, 4, 10, vq, pal); // rx=-4, rz=1 -> px=-2, pz=0, q=2
        VclodV5Codec.PageNodeEntry q3 =
                node(-20, 4, 10, vq, pal); // rx=-3, rz=1 -> px=-2, pz=0, q=3

        List<VclodV5Codec.PageNodeEntry>[] split =
                VclodQuadrantFraming.splitPageNodesByQuadrant(List.of(q0, q1, q2, q3));
        assertEquals(List.of(q0), split[0]);
        assertEquals(List.of(q1), split[1]);
        assertEquals(List.of(q2), split[2]);
        assertEquals(List.of(q3), split[3]);
        assertTrue(VclodQuadrantFraming.belongsToQuadrant(-4, 0, q0.nodeKey()));
        assertFalse(VclodQuadrantFraming.belongsToQuadrant(-3, 0, q0.nodeKey()));
    }

    private static VclodV5Codec.PageNodeEntry node(int sx, int sy, int sz, int[] vq, int[] pal) {
        return new VclodV5Codec.PageNodeEntry(
                PackedNodeKey.fromSection(0, sx, sy, sz),
                (byte) 1,
                (byte) 0,
                (byte) 0xF0,
                (short) 0x7FFF,
                (short) (sy << 4),
                (short) ((sy << 4) + 15),
                vq,
                new int[0],
                pal);
    }
}
