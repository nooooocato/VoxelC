package dev.voxelc.core.meshing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.GreedyMesher;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.meshing.VoxelCoords;
import dev.voxelc.testutil.StubRegionSource;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

class GreedyMesherTest {

    @Test
    void voxelCoordsCoreAndPaddedIndexing() {
        assertEquals(0, VoxelCoords.coreIndex(0, 0, 0));
        assertEquals(4_095, VoxelCoords.coreIndex(15, 15, 15));
        assertEquals(0, VoxelCoords.paddedIndex(-1, -1, -1));
        assertEquals(5_831, VoxelCoords.paddedIndex(16, 16, 16));
        assertEquals(18 * 18 + 18 + 1, VoxelCoords.paddedIndex(0, 0, 0));
    }

    @Test
    void stream1OnlySectionSkipsGreedyMeshingAndOccupancyScan() {
        SectionSnapshot snapshot = new StubRegionSource().build();
        assertEquals(0, snapshot.solidVoxelCount());

        GreedyMesher.MeshResult result = GreedyMesher.mesh(snapshot);
        assertTrue(result.quads().isEmpty());
        assertEquals(0, result.materialQueries());
        assertEquals(0, result.buriedSolidSkipped());
        assertEquals(6, result.dirEnds().length);
        for (int end : result.dirEnds()) {
            assertEquals(0, end);
        }
        for (long word : result.occupancyBitmap()) {
            assertEquals(0L, word);
        }
    }

    @Test
    void emitsContiguousDirectionBucketsWithAccurateCumulativeDirEnds() {
        // Two non-adjacent solids on X=0 and X=15 -> uneven per-direction counts with merged/split
        // slabs.
        SectionSnapshot snapshot =
                new StubRegionSource()
                        .fillSolidBox(0, 0, 0, 2, 1, 0) // 3x2x1 slab
                        .fillSolidBox(8, 5, 5, 8, 5, 5) // 1x1x1 isolated voxel
                        .build();

        GreedyMesher.MeshResult result = GreedyMesher.mesh(snapshot);
        int[] dirEnds = result.dirEnds();
        assertEquals(6, dirEnds.length);
        assertEquals(result.quads().size(), dirEnds[5]);

        int start = 0;
        for (int d = 0; d < 6; d++) {
            int end = dirEnds[d];
            assertTrue(end >= start && end <= result.quads().size());
            QuadDirection expectedDir = QuadDirection.fromDir(d);
            for (int i = start; i < end; i++) {
                assertEquals(expectedDir, result.quads().get(i).direction());
            }
            start = end;
        }
        assertEquals(2, dirEnds[QuadDirection.EAST.dir()]);
        assertEquals(4, dirEnds[QuadDirection.WEST.dir()]);
    }

    @Test
    void buriedSolidSkipsMaterialQueriesWhilePreservingOccupancyBit() {
        SectionSnapshot snapshot =
                new StubRegionSource()
                        .fillSolidBox(4, 4, 4, 6, 6, 6) // 3x3x3 cube; center (5,5,5) is buried
                        .build();

        GreedyMesher.MeshResult result = GreedyMesher.mesh(snapshot);
        assertEquals(1, result.buriedSolidSkipped());
        // Center (5,5,5) occupancy bit must still be set
        int word = VoxelCoords.occupancyWord(5, 5, 5);
        long mask = VoxelCoords.occupancyBitMask(5, 5, 5);
        assertNotEquals(0L, result.occupancyBitmap()[word] & mask);
        // 3x3x3 uniform cube merges into exactly 6 faces (one 3x3 quad per direction)
        assertEquals(6, result.quads().size());
        for (QuadData q : result.quads()) {
            assertEquals(3, q.width());
            assertEquals(3, q.height());
        }
    }

    @Test
    void mergesAcrossDifferentPerVoxelLightAndDecouplesAoSolidFromSolidOpaque() {
        // 4x1x1 solid row with varying light levels and an AO-only BlockEntity adjacent to (0,0,0)
        SectionSnapshot snapshot =
                new StubRegionSource()
                        .fillSolidBox(0, 0, 0, 3, 0, 0)
                        .setLight(0, 1, 0, 15, 15)
                        .setLight(1, 1, 0, 8, 12)
                        .setLight(2, 1, 0, 4, 8)
                        .setLight(3, 1, 0, 0, 0)
                        .setAoOnlyBlock(1, 1, 1) // casts AO on UP face without culling it
                        .build();

        GreedyMesher.MeshResult result = GreedyMesher.mesh(snapshot);
        // All 4 UP faces must be emitted (none culled by AO-only block)
        int upArea =
                result.quads().stream()
                        .filter(q -> q.direction() == QuadDirection.UP)
                        .mapToInt(q -> q.width() * q.height())
                        .sum();
        assertEquals(4, upArea);

        // DOWN faces have identical AO and ignore light -> merge into a single 4x1 quad
        var downQuads =
                result.quads().stream().filter(q -> q.direction() == QuadDirection.DOWN).toList();
        assertEquals(1, downQuads.size());
        assertEquals(4, downQuads.getFirst().width());
        assertEquals(1, downQuads.getFirst().height());

        GreedyMesher.PackedBytesResult packed = GreedyMesher.meshToPackedBytes(snapshot);
        assertEquals(result.quads().size(), packed.quadCount());
        assertArrayEquals(result.dirEnds(), packed.dirEnds());
        ByteBuffer expected =
                ByteBuffer.allocate(result.quads().size() * QuadData.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < result.quads().size(); i++) {
            result.quads().get(i).writeTo(expected, i * QuadData.BYTE_SIZE);
        }
        assertArrayEquals(expected.array(), packed.voxelQuadBytes());
    }
}
