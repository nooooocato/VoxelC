package dev.voxelc.adapter.render;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.meshing.VoxelCoords;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Unit tests for {@link SectionUploadController} covering Chebyshev eviction distance
 * and CPU-side quad/occupancy/light/biome buffer packing.
 */
final class SectionUploadControllerTest {

    @Test
    void chebyshevDistXzComputesMaxAxisDeltaIgnoringY() {
        assertEquals(0, SectionUploadController.chebyshevDistXz(new VmaRegionArena.SectionKey(3, 10, -2), 3, -2));
        assertEquals(5, SectionUploadController.chebyshevDistXz(new VmaRegionArena.SectionKey(8, -4, 0), 3, -2));
        assertEquals(7, SectionUploadController.chebyshevDistXz(new VmaRegionArena.SectionKey(1, 0, -9), 3, -2));
    }

    @Test
    void packsVoxelAndGeneralQuadsAndSectionMetadataBuffers() {
        SectionUploadController controller = new SectionUploadController();

        ByteBuffer emptyVoxel = SectionUploadController.packVoxelQuads(List.of());
        assertEquals(0, emptyVoxel.remaining());

        QuadData q = new QuadData(
                0, 0, 0, 1, 1, dev.voxelc.core.layout.QuadDirection.values()[0], 3, 3, 3, 3, false, 1, false, 0);
        ByteBuffer voxelBuf = SectionUploadController.packVoxelQuads(List.of(q));
        assertEquals(QuadData.BYTE_SIZE, voxelBuf.remaining());

        ByteBuffer emptyGeneral = SectionUploadController.packGeneralQuads(List.of());
        assertEquals(0, emptyGeneral.remaining());

        GeneralQuadLayout.GeneralQuad gq = new GeneralQuadLayout.GeneralQuad(
                0f, 0f, 0f, 0,
                1f, 0f, 0f, 0xFFFFFFFF,
                0f, 1f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f,
                0, 0);
        ByteBuffer generalBuf = SectionUploadController.packGeneralQuads(List.of(gq));
        assertEquals(GeneralQuadLayout.BYTE_SIZE, generalBuf.remaining());

        long[] words = new long[VoxelCoords.OCCUPANCY_WORDS];
        words[0] = 0x1234_5678_9ABC_DEF0L;
        ByteBuffer occ = controller.packOccupancy(words);
        assertEquals(VoxelCoords.OCCUPANCY_WORDS * Long.BYTES, occ.remaining());
        assertEquals(0x1234_5678_9ABC_DEF0L, occ.getLong(0));

        byte[] light = new byte[VoxelCoords.PADDED_VOLUME];
        light[5] = (byte) 0xAB;
        ByteBuffer lightBuf = controller.packLightGrid(light);
        assertEquals(VoxelCoords.PADDED_VOLUME, lightBuf.remaining());
        assertEquals((byte) 0xAB, lightBuf.get(5));

        int[] palette = new int[256];
        java.util.Arrays.fill(palette, 0xFFFFFFFF);
        palette[0] = 0x11223344;
        palette[2] = 0x55667788;
        ByteBuffer paletteBuf = controller.packBiomePalette(palette);
        assertEquals(3 * Integer.BYTES, paletteBuf.remaining());
        assertEquals(0x11223344, paletteBuf.getInt(0));
        assertEquals(0x55667788, paletteBuf.getInt(2 * Integer.BYTES));
    }
}
