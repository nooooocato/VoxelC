package dev.voxelc.adapter.render;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.meshing.VoxelCoords;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    void uploadsDirEndsAndStrictUniformLightInto64ByteSectionMeta() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaRegionArena arena = new VmaRegionArena(backend, 64, 4);

        byte[] uniformLight = new byte[VoxelCoords.PADDED_VOLUME];
        Arrays.fill(uniformLight, (byte) 0xD3); // sky=13, block=3
        SectionMetaLayout.LightUniformity detectedUniform = SectionMetaLayout.detectUniformLight(uniformLight);
        assertTrue(detectedUniform.uniform());
        assertEquals(0xD3, detectedUniform.packedLightByte());

        int[] dirEnds = {1, 2, 4, 4, 7, 9};
        SectionMetaLayout.Stream0LayoutHints hints =
                SectionMetaLayout.Stream0LayoutHints.of(dirEnds, detectedUniform);

        ByteBuffer quads = ByteBuffer.allocate(9 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer empty = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer lightBuf = ByteBuffer.wrap(uniformLight).order(ByteOrder.LITTLE_ENDIAN);

        var sec = arena.uploadSection(
                new VmaRegionArena.SectionKey(0, 1, 2),
                quads, 9,
                empty, 0,
                empty, lightBuf, empty,
                false, 1L, _ -> true, _ -> 0,
                SectionVisibilityBuilder.ALL_VISIBLE,
                SectionMetaLayout.Stream1Bounds.EMPTY,
                hints);

        ByteBuffer metaBuf = backend.poolBuffer(ArenaPoolId.SECTION_META);
        SectionMetaLayout.SectionMeta written = SectionMetaLayout.readFrom(
                metaBuf, sec.sectionSlot() * SectionMetaLayout.BYTE_SIZE);
        assertTrue(SectionMetaLayout.hasUniformLight(written.lodAndFlags()));
        assertEquals(3, SectionMetaLayout.unpackUniformBlockLight(written.uniformLightAndReserved()));
        assertEquals(13, SectionMetaLayout.unpackUniformSkyLight(written.uniformLightAndReserved()));
        assertEquals(SectionMetaLayout.packDirEndPair(1, 2), written.voxelDirEnd01());
        assertEquals(SectionMetaLayout.packDirEndPair(4, 4), written.voxelDirEnd23());
        assertEquals(SectionMetaLayout.packDirEndPair(7, 9), written.voxelDirEnd45());

        uniformLight[17] = (byte) 0xE3;
        SectionMetaLayout.LightUniformity varied = SectionMetaLayout.detectUniformLight(uniformLight);
        assertFalse(varied.uniform());
        SectionMetaLayout.Stream0LayoutHints variedHints =
                SectionMetaLayout.Stream0LayoutHints.of(dirEnds, varied);
        arena.uploadSection(
                new VmaRegionArena.SectionKey(1, 1, 2),
                quads, 9,
                empty, 0,
                empty, ByteBuffer.wrap(uniformLight).order(ByteOrder.LITTLE_ENDIAN), empty,
                false, 2L, _ -> true, _ -> 0,
                SectionVisibilityBuilder.ALL_VISIBLE,
                SectionMetaLayout.Stream1Bounds.EMPTY,
                variedHints);
        SectionMetaLayout.SectionMeta variedMeta = SectionMetaLayout.readFrom(
                metaBuf, SectionMetaLayout.BYTE_SIZE);
        assertFalse(SectionMetaLayout.hasUniformLight(variedMeta.lodAndFlags()));
        assertEquals(0, variedMeta.uniformLightAndReserved());
    }
}
