package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeometryLayoutsTest {

    @Test
    void sectionMetaLayoutExactOffsetsAndFlags() {
        assertEquals(48, SectionMetaLayout.BYTE_SIZE);
        assertEquals(16, SectionMetaLayout.ALIGNMENT);
        assertEquals(0, SectionMetaLayout.OFFSET_SECTION_COORD);
        assertEquals(12, SectionMetaLayout.OFFSET_VOXEL_QUAD_OFFSET);
        assertEquals(16, SectionMetaLayout.OFFSET_VOXEL_QUAD_COUNT);
        assertEquals(20, SectionMetaLayout.OFFSET_GENERAL_QUAD_OFFSET);
        assertEquals(24, SectionMetaLayout.OFFSET_GENERAL_QUAD_COUNT);
        assertEquals(28, SectionMetaLayout.OFFSET_OCCUPANCY_OFFSET);
        assertEquals(32, SectionMetaLayout.OFFSET_LOD_AND_FLAGS);
        assertEquals(36, SectionMetaLayout.OFFSET_LIGHT_GRID_SLOT);
        assertEquals(40, SectionMetaLayout.OFFSET_RESERVED);

        int lodAndFlags = SectionMetaLayout.packLodAndFlags(2, true, true);
        assertEquals(2, SectionMetaLayout.unpackLod(lodAndFlags));
        assertTrue(SectionMetaLayout.isActive(lodAndFlags));
        assertTrue(SectionMetaLayout.hasTranslucent(lodAndFlags));

        SectionMetaLayout.SectionMeta meta = new SectionMetaLayout.SectionMeta(
                -12, 4, 33,
                1_000, 250,
                5_000, 80,
                7 * SectionMetaLayout.OCCUPANCY_WORDS_PER_SECTION,
                lodAndFlags,
                7
        );

        ByteBuffer buf = ByteBuffer.allocate(SectionMetaLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        SectionMetaLayout.writeTo(meta, buf, 0);

        assertEquals(-12, buf.getInt(0));
        assertEquals(4, buf.getInt(4));
        assertEquals(33, buf.getInt(8));
        assertEquals(1_000, buf.getInt(12));
        assertEquals(250, buf.getInt(16));
        assertEquals(5_000, buf.getInt(20));
        assertEquals(80, buf.getInt(24));
        assertEquals(448, buf.getInt(28));
        assertEquals(lodAndFlags, buf.getInt(32));
        assertEquals(7, buf.getInt(36));
        assertEquals(0, buf.getInt(40));
        assertEquals(0, buf.getInt(44));
        assertEquals(meta, SectionMetaLayout.readFrom(buf, 0));

        SectionMetaLayout.writeZeroed(buf, 0);
        for (int i = 0; i < SectionMetaLayout.BYTE_SIZE; i += 4) {
            assertEquals(0, buf.getInt(i));
        }

        // Stream 1 survival-sorted prefix bounds packed into SectionMeta.reserved.xy
        int boundsFlags = SectionMetaLayout.packLodAndFlags(1, true, false, true);
        assertTrue(SectionMetaLayout.hasStream1Bounds(boundsFlags));
        List<GeneralQuadLayout.GeneralQuad> sorted = List.of(
                dummyQuadWithTag(GeneralQuadLayout.CUTOUT_LOD_SHELL_0),
                dummyQuadWithTag(GeneralQuadLayout.CUTOUT_LOD_CLUTTER),
                dummyQuadWithTag(GeneralQuadLayout.CUTOUT_LOD_SHELL_1),
                dummyQuadWithTag(GeneralQuadLayout.CUTOUT_LOD_SHELL_2),
                dummyQuadWithTag(GeneralQuadLayout.CUTOUT_LOD_SHELL_3)
        );
        SectionMetaLayout.Stream1Bounds bounds = SectionMetaLayout.computeSortedBounds(sorted);
        assertTrue(bounds.valid());
        assertEquals(1 | (2 << 16), bounds.boundsLow());
        assertEquals(3 | (4 << 16), bounds.boundsHigh());

        List<GeneralQuadLayout.GeneralQuad> unsorted = List.of(
                dummyQuadWithTag(GeneralQuadLayout.CUTOUT_LOD_SHELL_3),
                dummyQuadWithTag(GeneralQuadLayout.CUTOUT_LOD_SHELL_0)
        );
        assertFalse(SectionMetaLayout.computeSortedBounds(unsorted).valid());

        SectionMetaLayout.SectionMeta withBounds = new SectionMetaLayout.SectionMeta(
                1, 2, 3, 10, 5, 20, 5, 0, boundsFlags, 0,
                bounds.boundsLow(), bounds.boundsHigh());
        SectionMetaLayout.writeTo(withBounds, buf, 0);
        assertEquals(withBounds, SectionMetaLayout.readFrom(buf, 0));
    }

    private static GeneralQuadLayout.GeneralQuad dummyQuadWithTag(int cutoutLodTag) {
        int meta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, 0, false, cutoutLodTag, 0);
        return new GeneralQuadLayout.GeneralQuad(
                0f, 0f, 0f, meta,
                1f, 0f, 0f, 0xFFFFFFFF,
                0f, 1f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f,
                0xFFFFFFFF, 0xF0F0F0F0);
    }

    @Test
    void generalQuadLayoutOffsetsBitfieldsAndCutoutMaskContract() {
        assertEquals(80, GeneralQuadLayout.BYTE_SIZE);
        assertEquals(16, GeneralQuadLayout.ALIGNMENT);
        assertEquals(0, GeneralQuadLayout.OFFSET_ORIGIN);
        assertEquals(12, GeneralQuadLayout.OFFSET_PACKED_META);
        assertEquals(16, GeneralQuadLayout.OFFSET_EDGE_U);
        assertEquals(28, GeneralQuadLayout.OFFSET_PACKED_COLOR);
        assertEquals(32, GeneralQuadLayout.OFFSET_EDGE_V);
        assertEquals(44, GeneralQuadLayout.OFFSET_PACKED_LIGHT);
        assertEquals(48, GeneralQuadLayout.OFFSET_UV_ORIGIN);
        assertEquals(56, GeneralQuadLayout.OFFSET_UV_AXIS_U);
        assertEquals(64, GeneralQuadLayout.OFFSET_UV_AXIS_V);
        assertEquals(72, GeneralQuadLayout.OFFSET_MATERIAL_ID);
        assertEquals(76, GeneralQuadLayout.OFFSET_ANIM_AND_FLAGS);

        int bakedMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT,
                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, true,
                GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                true,
                19
        );
        assertEquals(GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.renderLayer(bakedMeta));
        assertEquals(GeneralQuadLayout.ALPHA_CUTOFF_0_5, GeneralQuadLayout.alphaCutoffMode(bakedMeta));
        assertFalse(GeneralQuadLayout.isDoubleSided(bakedMeta));
        assertFalse(GeneralQuadLayout.isCameraRelative(bakedMeta));
        assertFalse(GeneralQuadLayout.useSmoothLightGrid(bakedMeta));
        assertTrue(GeneralQuadLayout.disableDirShade(bakedMeta));
        assertEquals(GeneralQuadLayout.NORMAL_DIR_HINT_OCT16, GeneralQuadLayout.normalDirHint(bakedMeta));
        assertTrue(GeneralQuadLayout.isTriangle(bakedMeta));
        assertEquals(19, GeneralQuadLayout.textureSlot(bakedMeta));

        int packedColor = GeneralQuadLayout.packRgba8(0x11, 0x22, 0x33, 0xFF);
        assertEquals(0xFF332211, packedColor);

        int packedLightBaked = GeneralQuadLayout.packCutoutMaskAndOct16(77, 128, 255);
        assertEquals(77, GeneralQuadLayout.packedCutoutMaskId(packedLightBaked));
        assertEquals(128, GeneralQuadLayout.normalOctX(packedLightBaked));
        assertEquals(255, GeneralQuadLayout.normalOctY(packedLightBaked));

        int bakedShade = GeneralQuadLayout.packBakedVertexShade(200, 210, 220, 255);
        int bakedLight = GeneralQuadLayout.packBakedVertexLight(12, 15, 10, 14, 8, 13, 6, 12);

        GeneralQuadLayout.GeneralQuad bakedQuad = new GeneralQuadLayout.GeneralQuad(
                1.0f, 2.0f, 3.0f,
                bakedMeta,
                0.5f, 0.0f, 0.0f,
                packedColor,
                0.0f, 0.5f, 0.0f,
                packedLightBaked,
                0.1f, 0.2f,
                0.05f, 0.0f,
                0.0f, 0.05f,
                bakedShade,
                bakedLight
        );

        assertTrue(GeneralQuadLayout.hasBakedVertexLight(bakedQuad.packedMeta(), bakedQuad.materialId()));
        assertEquals(77, GeneralQuadLayout.resolveCutoutMaskId(bakedQuad, _ -> 999));

        // Non-baked quad resolves cutoutMaskId via MaterialEntry lookup
        int smoothMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT,
                GeneralQuadLayout.ALPHA_CUTOFF_0_1,
                true, false, true, false,
                2, false, 0
        );
        GeneralQuadLayout.GeneralQuad smoothQuad = new GeneralQuadLayout.GeneralQuad(
                0f, 0f, 0f, smoothMeta,
                1f, 0f, 0f, packedColor,
                0f, 1f, 0f, GeneralQuadLayout.packBlockSkyLightAndOct16(14, 15, 0, 0),
                0f, 0f, 1f, 0f, 0f, 1f,
                42, 0
        );
        assertFalse(GeneralQuadLayout.hasBakedVertexLight(smoothQuad.packedMeta(), smoothQuad.materialId()));
        assertEquals(321, GeneralQuadLayout.resolveCutoutMaskId(smoothQuad, matId -> matId == 42 ? 321 : 0));

        ByteBuffer buf = ByteBuffer.allocate(GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        GeneralQuadLayout.writeTo(bakedQuad, buf, 0);
        assertEquals(1.0f, buf.getFloat(0));
        assertEquals(bakedMeta, buf.getInt(12));
        assertEquals(packedColor, buf.getInt(28));
        assertEquals(packedLightBaked, buf.getInt(44));
        assertEquals(0.1f, buf.getFloat(48));
        assertEquals(bakedShade, buf.getInt(72));
        assertEquals(bakedLight, buf.getInt(76));
        assertEquals(bakedQuad, GeneralQuadLayout.readFrom(buf, 0));

        // Default 9-arg packMeta sets cutoutLodTag to PROTECTED (0)
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED, GeneralQuadLayout.cutoutLodTag(bakedMeta));

        // 10-arg packMeta round-trips all 3-bit cutoutLodTag values (0..7) without disturbing adjacent bits
        for (int tag = 0; tag <= 7; tag++) {
            int metaWithTag = GeneralQuadLayout.packMeta(
                    GeneralQuadLayout.LAYER_CUTOUT,
                    GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                    true, false, true, true,
                    GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                    true,
                    tag,
                    0xBEEF
            );
            assertEquals(tag, GeneralQuadLayout.cutoutLodTag(metaWithTag));
            assertEquals(GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.renderLayer(metaWithTag));
            assertEquals(GeneralQuadLayout.ALPHA_CUTOFF_0_5, GeneralQuadLayout.alphaCutoffMode(metaWithTag));
            assertTrue(GeneralQuadLayout.isDoubleSided(metaWithTag));
            assertTrue(GeneralQuadLayout.useSmoothLightGrid(metaWithTag));
            assertTrue(GeneralQuadLayout.disableDirShade(metaWithTag));
            assertEquals(GeneralQuadLayout.NORMAL_DIR_HINT_OCT16, GeneralQuadLayout.normalDirHint(metaWithTag));
            assertTrue(GeneralQuadLayout.isTriangle(metaWithTag));
            assertEquals(0xBEEF, GeneralQuadLayout.textureSlot(metaWithTag));
        }
        assertEquals(1, GeneralQuadLayout.CUTOUT_LOD_SHELL_0);
        assertEquals(2, GeneralQuadLayout.CUTOUT_LOD_SHELL_1);
        assertEquals(3, GeneralQuadLayout.CUTOUT_LOD_SHELL_2);
        assertEquals(4, GeneralQuadLayout.CUTOUT_LOD_SHELL_3);
        assertEquals(5, GeneralQuadLayout.CUTOUT_LOD_CLUTTER);
        assertEquals(6, GeneralQuadLayout.CUTOUT_LOD_RESERVED);
        assertEquals(7, GeneralQuadLayout.CUTOUT_LOD_OVERLAY);

        // Stream 1 16-bit CPU topology pre-bake metadata in packedMeta[31:16]
        int stream1Base = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT,
                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                true, false, false, false,
                3, false, 8, 0);
        int bakedUpper = GeneralQuadLayout.packStream1LodMeta(
                2, GeneralQuadLayout.LOD_FACING_DIAGONAL_B, 173, true, true, false);
        int stream1Packed = GeneralQuadLayout.withStream1LodMeta(
                stream1Base, 2, GeneralQuadLayout.LOD_FACING_DIAGONAL_B, 173, true, true, false);
        assertEquals(bakedUpper << 16, stream1Packed & 0xFFFF0000);
        assertEquals(stream1Base & 0xFFFF, stream1Packed & 0xFFFF);
        assertEquals(8, GeneralQuadLayout.lodProfileId(stream1Packed));
        assertEquals(3, GeneralQuadLayout.normalDirHint(stream1Packed));
        assertEquals(2, GeneralQuadLayout.lodPlaneRank(stream1Packed));
        assertEquals(GeneralQuadLayout.LOD_FACING_DIAGONAL_B, GeneralQuadLayout.lodFacingGroup(stream1Packed));
        assertEquals(173, GeneralQuadLayout.lodCoherentHash(stream1Packed));
        assertTrue(GeneralQuadLayout.lodCanStretch(stream1Packed));
        assertTrue(GeneralQuadLayout.lodSolidifyPreblend(stream1Packed));
        assertFalse(GeneralQuadLayout.lodIsOuterShell(stream1Packed));
    }

    @Test
    void rasterQuadLayoutExact144BytesAndTileWorkItem16Bytes() {
        assertEquals(16, RasterQuadLayout.EDGE_EQ_BYTE_SIZE);
        assertEquals(144, RasterQuadLayout.BYTE_SIZE);
        assertEquals(16, RasterQuadLayout.ALIGNMENT);
        assertEquals(0, RasterQuadLayout.OFFSET_EDGES);
        assertEquals(80, RasterQuadLayout.OFFSET_INV_H_ROW0);
        assertEquals(92, RasterQuadLayout.OFFSET_PRIM_ID);
        assertEquals(96, RasterQuadLayout.OFFSET_INV_H_ROW1);
        assertEquals(108, RasterQuadLayout.OFFSET_RASTER_FLAGS);
        assertEquals(112, RasterQuadLayout.OFFSET_INV_H_ROW2);
        assertEquals(124, RasterQuadLayout.OFFSET_MAX_NDC_Z);
        assertEquals(128, RasterQuadLayout.OFFSET_DEPTH_PLANE);
        assertEquals(140, RasterQuadLayout.OFFSET_PAD0);

        assertEquals(0b11, RasterQuadLayout.packCornerBits(1.0f, 2.0f));
        assertEquals(0b01, RasterQuadLayout.packCornerBits(1.0f, -2.0f));
        assertEquals(0b10, RasterQuadLayout.packCornerBits(-1.0f, 2.0f));
        assertEquals(0b00, RasterQuadLayout.packCornerBits(0.0f, 0.0f));

        int rasterFlags = RasterQuadLayout.packRasterFlags(GeneralQuadLayout.LAYER_CUTOUT, 55_555);
        assertEquals(GeneralQuadLayout.LAYER_CUTOUT, RasterQuadLayout.unpackRenderLayer(rasterFlags));
        assertEquals(55_555, RasterQuadLayout.unpackMaterialId(rasterFlags));

        RasterQuadLayout.EdgeEq[] edges = new RasterQuadLayout.EdgeEq[] {
                RasterQuadLayout.EdgeEq.of(1f, 0f, -10f),
                RasterQuadLayout.EdgeEq.of(-1f, 0f, 20f),
                RasterQuadLayout.EdgeEq.of(0f, 1f, -5f),
                RasterQuadLayout.EdgeEq.of(0f, -1f, 15f),
                RasterQuadLayout.EdgeEq.of(0.01f, -0.02f, 0.9f)
        };
        int primId = PrimId.packStaticVoxel(12, 345);
        RasterQuadLayout.RasterQuad rq = new RasterQuadLayout.RasterQuad(
                edges,
                1f, 2f, 3f, primId,
                4f, 5f, 6f, rasterFlags,
                7f, 8f, 9f, 0.875f,
                0.001f, -0.002f, 0.75f
        );

        ByteBuffer buf = ByteBuffer.allocate(RasterQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        RasterQuadLayout.writeTo(rq, buf, 0);
        assertEquals(primId, buf.getInt(92));
        assertEquals(rasterFlags, buf.getInt(108));
        assertEquals(0.875f, buf.getFloat(124));
        assertEquals(0.75f, buf.getFloat(136));
        assertEquals(0, buf.getInt(140));
        assertEquals(rq, RasterQuadLayout.readFrom(buf, 0));

        // TileWorkItem 16B
        assertEquals(16, TileWorkItemLayout.BYTE_SIZE);
        assertEquals(16, TileWorkItemLayout.ALIGNMENT);
        TileWorkItemLayout.TileWorkItem normal = TileWorkItemLayout.TileWorkItem.ofNormal(5, 100, 64);
        TileWorkItemLayout.TileWorkItem split = TileWorkItemLayout.TileWorkItem.ofSplit(5, 356, 256);
        assertFalse(normal.isSplit());
        assertTrue(split.isSplit());

        ByteBuffer tileBuf = ByteBuffer.allocate(TileWorkItemLayout.BYTE_SIZE * 2)
                .order(ByteOrder.LITTLE_ENDIAN);
        TileWorkItemLayout.writeTo(normal, tileBuf, 0);
        TileWorkItemLayout.writeTo(split, tileBuf, TileWorkItemLayout.BYTE_SIZE);
        assertEquals(normal, TileWorkItemLayout.readFrom(tileBuf, 0));
        assertEquals(split, TileWorkItemLayout.readFrom(tileBuf, TileWorkItemLayout.BYTE_SIZE));
        assertEquals(0, tileBuf.getInt(12));
        assertEquals(1, tileBuf.getInt(28));
    }
}
