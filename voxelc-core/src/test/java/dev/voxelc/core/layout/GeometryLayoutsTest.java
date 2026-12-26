package dev.voxelc.core.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

class GeometryLayoutsTest {

    @Test
    void sectionMetaLayoutExactOffsetsAndFlags() {
        assertEquals(64, SectionMetaLayout.BYTE_SIZE);
        assertEquals(16, SectionMetaLayout.ALIGNMENT);
        assertEquals(0, SectionMetaLayout.OFFSET_SECTION_COORD);
        assertEquals(12, SectionMetaLayout.OFFSET_VOXEL_QUAD_OFFSET);
        assertEquals(16, SectionMetaLayout.OFFSET_VOXEL_QUAD_COUNT);
        assertEquals(20, SectionMetaLayout.OFFSET_GENERAL_QUAD_OFFSET);
        assertEquals(24, SectionMetaLayout.OFFSET_GENERAL_QUAD_COUNT);
        assertEquals(28, SectionMetaLayout.OFFSET_PACKED_MODIFY_STAMPS);
        assertEquals(32, SectionMetaLayout.OFFSET_LOD_AND_FLAGS);
        assertEquals(36, SectionMetaLayout.OFFSET_LIGHT_GRID_SLOT);
        assertEquals(40, SectionMetaLayout.OFFSET_RESERVED);
        assertEquals(48, SectionMetaLayout.OFFSET_VOXEL_DIR_END_01);
        assertEquals(52, SectionMetaLayout.OFFSET_VOXEL_DIR_END_23);
        assertEquals(56, SectionMetaLayout.OFFSET_VOXEL_DIR_END_45);
        assertEquals(60, SectionMetaLayout.OFFSET_UNIFORM_LIGHT_AND_RESERVED);

        assertEquals(0x7, SectionMetaLayout.LOD_MASK);
        assertEquals(1 << 3, SectionMetaLayout.FLAG_ACTIVE);
        assertEquals(1 << 4, SectionMetaLayout.FLAG_HAS_TRANSLUCENT);
        assertEquals(1 << 5, SectionMetaLayout.FLAG_HAS_STREAM1_BOUNDS);
        assertEquals(1 << 6, SectionMetaLayout.FLAG_UNIFORM_LIGHT);
        assertEquals(1 << 11, SectionMetaLayout.FLAG_FINE_1M_CELLS);
        assertEquals(QuadData.FLAG_CENTER_OCCLUDED, QuadData.FLAG_MACRO_FLUID_INSET);
        assertEquals(8, QuadData.packScaledTopDrop4(1, 2));
        assertEquals(4, QuadData.packScaledTopDrop4(1, 4));
        assertEquals(2, QuadData.packScaledTopDrop4(1, 8));
        assertEquals(1, QuadData.packScaledTopDrop4(1, 16));
        assertTrue(
                SectionMetaLayout.isFine1mCells(
                        SectionMetaLayout.packLodAndFlags(
                                1, true, false, false, false, false, 0, true)));

        int lodAndFlags = SectionMetaLayout.packLodAndFlags(5, true, true, false, true);
        assertEquals(5, SectionMetaLayout.unpackLod(lodAndFlags));
        assertTrue(SectionMetaLayout.isActive(lodAndFlags));
        assertTrue(SectionMetaLayout.hasTranslucent(lodAndFlags));
        assertFalse(SectionMetaLayout.hasStream1Bounds(lodAndFlags));
        assertTrue(SectionMetaLayout.hasUniformLight(lodAndFlags));

        int dir01 = SectionMetaLayout.packDirEndPair(12, 40);
        int dir23 = SectionMetaLayout.packDirEndPair(88, 120);
        int dir45 = SectionMetaLayout.packDirEndPair(200, 250);
        int uniformLight = SectionMetaLayout.packUniformLight(9, 15);
        assertEquals(12, SectionMetaLayout.unpackDirEndLow(dir01));
        assertEquals(40, SectionMetaLayout.unpackDirEndHigh(dir01));
        assertEquals(9, SectionMetaLayout.unpackUniformBlockLight(uniformLight));
        assertEquals(15, SectionMetaLayout.unpackUniformSkyLight(uniformLight));

        SectionMetaLayout.SectionMeta meta =
                new SectionMetaLayout.SectionMeta(
                        -12,
                        4,
                        33,
                        1_000,
                        250,
                        5_000,
                        80,
                        0,
                        lodAndFlags,
                        7,
                        0,
                        0,
                        dir01,
                        dir23,
                        dir45,
                        uniformLight);

        ByteBuffer buf =
                ByteBuffer.allocate(SectionMetaLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        SectionMetaLayout.writeTo(meta, buf, 0);

        assertEquals(-12, buf.getInt(0));
        assertEquals(4, buf.getInt(4));
        assertEquals(33, buf.getInt(8));
        assertEquals(1_000, buf.getInt(12));
        assertEquals(250, buf.getInt(16));
        assertEquals(5_000, buf.getInt(20));
        assertEquals(80, buf.getInt(24));
        assertEquals(0, buf.getInt(28));
        assertEquals(lodAndFlags, buf.getInt(32));
        assertEquals(7, buf.getInt(36));
        assertEquals(0, buf.getInt(40));
        assertEquals(0, buf.getInt(44));
        assertEquals(dir01, buf.getInt(48));
        assertEquals(dir23, buf.getInt(52));
        assertEquals(dir45, buf.getInt(56));
        assertEquals(uniformLight, buf.getInt(60));
        assertEquals(meta, SectionMetaLayout.readFrom(buf, 0));

        SectionMetaLayout.writeZeroed(buf, 0);
        for (int i = 0; i < SectionMetaLayout.BYTE_SIZE; i += 4) {
            assertEquals(0, buf.getInt(i));
        }

        // Stream 1 BSK-on-80B descending u8 dSurv prefix bounds packed into SectionMeta.reserved.x
        int boundsFlags = SectionMetaLayout.packLodAndFlags(1, true, false, true);
        assertTrue(SectionMetaLayout.hasStream1Bounds(boundsFlags));
        List<GeneralQuadLayout.GeneralQuad> sorted =
                List.of(
                        dummyQuadWithSurvivalKey(0xFF),
                        dummyQuadWithSurvivalKey(0xFF),
                        dummyQuadWithSurvivalKey(180),
                        dummyQuadWithSurvivalKey(96),
                        dummyQuadWithSurvivalKey(40));
        SectionMetaLayout.Stream1Bounds bounds = SectionMetaLayout.computeSortedBounds(sorted);
        assertTrue(bounds.valid());
        assertEquals(2 | (180 << 16), bounds.boundsLow());
        assertEquals(0, bounds.boundsHigh());

        List<GeneralQuadLayout.GeneralQuad> unsorted =
                List.of(dummyQuadWithSurvivalKey(40), dummyQuadWithSurvivalKey(0xFF));
        assertFalse(SectionMetaLayout.computeSortedBounds(unsorted).valid());

        SectionMetaLayout.SectionMeta withBounds =
                new SectionMetaLayout.SectionMeta(
                        1,
                        2,
                        3,
                        10,
                        5,
                        20,
                        5,
                        0,
                        boundsFlags,
                        0,
                        bounds.boundsLow(),
                        bounds.boundsHigh());
        SectionMetaLayout.writeTo(withBounds, buf, 0);
        assertEquals(withBounds, SectionMetaLayout.readFrom(buf, 0));
    }

    private static GeneralQuadLayout.GeneralQuad dummyQuadWithSurvivalKey(int survivalKey) {
        int meta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false,
                        false,
                        false,
                        false,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        true,
                        false,
                        0);
        int packedColor = ((survivalKey & 0xFF) << 24) | 0x00FFFFFF;
        return new GeneralQuadLayout.GeneralQuad(
                0f,
                0f,
                0f,
                meta,
                1f,
                0f,
                0f,
                packedColor,
                0f,
                1f,
                0f,
                0,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0);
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
        assertEquals(72, GeneralQuadLayout.OFFSET_BAKED_SHADE_OR_AUX);
        assertEquals(76, GeneralQuadLayout.OFFSET_AUX_FLAGS);

        int bakedMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false,
                        false,
                        false,
                        true,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        true,
                        true,
                        19);
        assertEquals(GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.renderLayer(bakedMeta));
        assertEquals(
                GeneralQuadLayout.ALPHA_CUTOFF_0_5, GeneralQuadLayout.alphaCutoffMode(bakedMeta));
        assertFalse(GeneralQuadLayout.isDoubleSided(bakedMeta));
        assertFalse(GeneralQuadLayout.isCameraRelative(bakedMeta));
        assertFalse(GeneralQuadLayout.useSmoothLightGrid(bakedMeta));
        assertTrue(GeneralQuadLayout.disableDirShade(bakedMeta));
        assertEquals(
                GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                GeneralQuadLayout.normalDirHint(bakedMeta));
        assertTrue(GeneralQuadLayout.hasBakedVertexLight(bakedMeta));
        assertTrue(GeneralQuadLayout.isTriangle(bakedMeta));
        assertFalse(GeneralQuadLayout.isStructuralLattice(bakedMeta));
        assertFalse(GeneralQuadLayout.isEmissiveProtect(bakedMeta));
        assertEquals(19, GeneralQuadLayout.materialId(bakedMeta));
        assertEquals(0, GeneralQuadLayout.textureSlot(bakedMeta));

        int packedColor = GeneralQuadLayout.packRgba8(0x11, 0x22, 0x33, 0xFF);
        assertEquals(0xFF332211, packedColor);

        int packedLightBaked = GeneralQuadLayout.packCutoutMaskAndOct16(77, 128, 255);
        assertEquals(77, GeneralQuadLayout.packedCutoutMaskId(packedLightBaked));
        assertEquals(128, GeneralQuadLayout.normalOctX(packedLightBaked));
        assertEquals(255, GeneralQuadLayout.normalOctY(packedLightBaked));

        int bakedShade = GeneralQuadLayout.packBakedVertexShade(200, 210, 220, 255);
        int bakedLight = GeneralQuadLayout.packBakedVertexLight(12, 15, 10, 14, 8, 13, 6, 12);

        GeneralQuadLayout.GeneralQuad bakedQuad =
                new GeneralQuadLayout.GeneralQuad(
                        1.0f,
                        2.0f,
                        3.0f,
                        bakedMeta,
                        0.5f,
                        0.0f,
                        0.0f,
                        packedColor,
                        0.0f,
                        0.5f,
                        0.0f,
                        packedLightBaked,
                        0.1f,
                        0.2f,
                        0.05f,
                        0.0f,
                        0.0f,
                        0.05f,
                        bakedShade,
                        bakedLight);

        assertTrue(GeneralQuadLayout.hasBakedVertexLight(bakedQuad.packedMeta()));
        assertEquals(77, GeneralQuadLayout.resolveCutoutMaskId(bakedQuad, _ -> 999));

        // Non-baked quad resolves cutoutMaskId via MaterialEntry lookup using packedMeta[31:16]
        // materialId
        int smoothMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_1,
                        true,
                        false,
                        true,
                        false,
                        2,
                        false,
                        false,
                        42);
        GeneralQuadLayout.GeneralQuad smoothQuad =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        smoothMeta,
                        1f,
                        0f,
                        0f,
                        packedColor,
                        0f,
                        1f,
                        0f,
                        GeneralQuadLayout.packBlockSkyLightAndOct16(14, 15, 0, 0),
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0,
                        0);
        assertFalse(GeneralQuadLayout.hasBakedVertexLight(smoothQuad.packedMeta()));
        assertEquals(
                321,
                GeneralQuadLayout.resolveCutoutMaskId(smoothQuad, matId -> matId == 42 ? 321 : 0));

        // Stream 2 quad resolves Tier B bindlessSlot from packedMeta[31:16] and overlay/depthBias
        // from auxFlags
        int stream2Meta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_OPAQUE,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        true,
                        true,
                        false,
                        false,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        false,
                        false,
                        0xBEEF);
        int auxFlags =
                GeneralQuadLayout.packAuxFlags(
                        GeneralQuadLayout.OVERLAY_HURT_FLASH
                                | GeneralQuadLayout.OVERLAY_ENCHANT_GLINT,
                        9,
                        5);
        assertEquals(0xBEEF, GeneralQuadLayout.textureSlot(stream2Meta));
        assertEquals(0, GeneralQuadLayout.materialId(stream2Meta));
        GeneralQuadLayout.GeneralQuad stream2Quad =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        stream2Meta,
                        1f,
                        0f,
                        0f,
                        packedColor,
                        0f,
                        1f,
                        0f,
                        GeneralQuadLayout.packBlockSkyLightAndOct16(15, 15, 128, 128),
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0,
                        0);
        assertEquals(
                0,
                GeneralQuadLayout.resolveCutoutMaskId(stream2Quad, _ -> 999),
                "Stream 2 camera-relative quads must resolve cutoutMaskId to 0 matching Slang getCutoutMaskId");
        assertEquals(
                GeneralQuadLayout.OVERLAY_HURT_FLASH | GeneralQuadLayout.OVERLAY_ENCHANT_GLINT,
                GeneralQuadLayout.overlayFlags(auxFlags));
        assertEquals(9, GeneralQuadLayout.whiteFlashIntensity(auxFlags));
        assertEquals(5, GeneralQuadLayout.depthBiasTier(auxFlags));
        assertEquals(5, GeneralQuadLayout.depthBiasTier(stream2Meta, auxFlags));
        assertEquals(
                0,
                GeneralQuadLayout.depthBiasTier(bakedMeta, auxFlags),
                "hasBakedVertexLight quads store 4-corner light in auxFlags and must report depthBiasTier=0");

        ByteBuffer buf =
                ByteBuffer.allocate(GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        GeneralQuadLayout.writeTo(bakedQuad, buf, 0);
        assertEquals(1.0f, buf.getFloat(0));
        assertEquals(bakedMeta, buf.getInt(12));
        assertEquals(packedColor, buf.getInt(28));
        assertEquals(packedLightBaked, buf.getInt(44));
        assertEquals(0.1f, buf.getFloat(48));
        assertEquals(bakedShade, buf.getInt(72));
        assertEquals(bakedLight, buf.getInt(76));
        assertEquals(bakedQuad, GeneralQuadLayout.readFrom(buf, 0));
    }

    @Test
    void rasterQuadLayoutExact64BytesAndTileWorkItem16Bytes() {
        assertEquals(64, RasterQuadLayout.BYTE_SIZE);
        assertEquals(16, RasterQuadLayout.ALIGNMENT);
        assertEquals(0, RasterQuadLayout.OFFSET_INV_H_ROW0);
        assertEquals(12, RasterQuadLayout.OFFSET_PRIM_ID);
        assertEquals(16, RasterQuadLayout.OFFSET_INV_H_ROW1);
        assertEquals(28, RasterQuadLayout.OFFSET_RASTER_FLAGS);
        assertEquals(32, RasterQuadLayout.OFFSET_INV_H_ROW2);
        assertEquals(44, RasterQuadLayout.OFFSET_MAX_NDC_Z);
        assertEquals(48, RasterQuadLayout.OFFSET_DEPTH_PLANE);
        assertEquals(60, RasterQuadLayout.OFFSET_EDGE_CORNER_BITS);

        assertEquals(0b11, RasterQuadLayout.packCornerBits(1.0f, 2.0f));
        assertEquals(0b01, RasterQuadLayout.packCornerBits(1.0f, -2.0f));
        assertEquals(0b10, RasterQuadLayout.packCornerBits(-1.0f, 2.0f));
        assertEquals(0b00, RasterQuadLayout.packCornerBits(0.0f, 0.0f));

        int edgeCornerBits = RasterQuadLayout.packEdgeCornerBits(0b01, 0b10, 0b11, 0b00, 0b10);
        assertEquals(0b01, RasterQuadLayout.unpackEdgeCornerBits(edgeCornerBits, 0));
        assertEquals(0b10, RasterQuadLayout.unpackEdgeCornerBits(edgeCornerBits, 1));
        assertEquals(0b11, RasterQuadLayout.unpackEdgeCornerBits(edgeCornerBits, 2));
        assertEquals(0b00, RasterQuadLayout.unpackEdgeCornerBits(edgeCornerBits, 3));
        assertEquals(0b10, RasterQuadLayout.unpackEdgeCornerBits(edgeCornerBits, 4));

        int rasterFlags =
                RasterQuadLayout.packRasterFlags(GeneralQuadLayout.LAYER_CUTOUT, true, 55_555);
        assertEquals(
                GeneralQuadLayout.LAYER_CUTOUT, RasterQuadLayout.unpackRenderLayer(rasterFlags));
        assertTrue(RasterQuadLayout.isTriangle(rasterFlags));
        assertEquals(55_555, RasterQuadLayout.unpackMaterialId(rasterFlags));

        int primId = PrimId.packStaticVoxel(12, 345);
        RasterQuadLayout.RasterQuad rq =
                new RasterQuadLayout.RasterQuad(
                        1f,
                        2f,
                        3f,
                        primId,
                        4f,
                        5f,
                        6f,
                        rasterFlags,
                        7f,
                        8f,
                        9f,
                        0.875f,
                        0.001f,
                        -0.002f,
                        0.75f,
                        edgeCornerBits);

        ByteBuffer buf =
                ByteBuffer.allocate(RasterQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        RasterQuadLayout.writeTo(rq, buf, 0);
        assertEquals(primId, buf.getInt(12));
        assertEquals(rasterFlags, buf.getInt(28));
        assertEquals(0.875f, buf.getFloat(44));
        assertEquals(0.75f, buf.getFloat(56));
        assertEquals(edgeCornerBits, buf.getInt(60));
        assertEquals(rq, RasterQuadLayout.readFrom(buf, 0));

        // TileWorkItem 16B
        assertEquals(16, TileWorkItemLayout.BYTE_SIZE);
        assertEquals(16, TileWorkItemLayout.ALIGNMENT);
        TileWorkItemLayout.TileWorkItem normal =
                TileWorkItemLayout.TileWorkItem.ofNormal(5, 100, 64);
        TileWorkItemLayout.TileWorkItem split =
                TileWorkItemLayout.TileWorkItem.ofSplit(5, 356, 256);
        assertFalse(normal.isSplit());
        assertTrue(split.isSplit());

        ByteBuffer tileBuf =
                ByteBuffer.allocate(TileWorkItemLayout.BYTE_SIZE * 2)
                        .order(ByteOrder.LITTLE_ENDIAN);
        TileWorkItemLayout.writeTo(normal, tileBuf, 0);
        TileWorkItemLayout.writeTo(split, tileBuf, TileWorkItemLayout.BYTE_SIZE);
        assertEquals(normal, TileWorkItemLayout.readFrom(tileBuf, 0));
        assertEquals(split, TileWorkItemLayout.readFrom(tileBuf, TileWorkItemLayout.BYTE_SIZE));
        assertEquals(0, tileBuf.getInt(12));
        assertEquals(1, tileBuf.getInt(28));

        // TileWorkItem.flags[31:4] packs 14-bit (tx, ty) while preserving flags[3:0] and linear +0
        // tileId.
        int packedNormalFlags = TileWorkItemLayout.packFlags(0, 1234, 16383);
        assertEquals(0, packedNormalFlags & TileWorkItemLayout.FLAG_IS_SPLIT);
        assertEquals(1234, TileWorkItemLayout.unpackTileX(packedNormalFlags));
        assertEquals(16383, TileWorkItemLayout.unpackTileY(packedNormalFlags));

        int packedSplitQuarterFlags =
                TileWorkItemLayout.packFlags(
                        TileWorkItemLayout.FLAG_IS_SPLIT | (3 << 1), 16383, 42);
        assertEquals(TileWorkItemLayout.FLAG_IS_SPLIT | (3 << 1), packedSplitQuarterFlags & 0xF);
        assertEquals(16383, TileWorkItemLayout.unpackTileX(packedSplitQuarterFlags));
        assertEquals(42, TileWorkItemLayout.unpackTileY(packedSplitQuarterFlags));

        TileWorkItemLayout.TileWorkItem withCoords =
                TileWorkItemLayout.TileWorkItem.ofSplit(801, 41, 19, 128, 64);
        assertEquals(801, withCoords.tileId());
        assertTrue(withCoords.isSplit());
        assertEquals(41, withCoords.tileX());
        assertEquals(19, withCoords.tileY());
    }

    @Test
    void translucentOpaqueAlphaTagMatchesShaderContract() {
        int taggedMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        true,
                        false,
                        true,
                        false,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        false,
                        0);
        int opaqueLightOct =
                GeneralQuadLayout.packCutoutMaskAndOct16(
                        GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG, 128, 255);
        GeneralQuadLayout.GeneralQuad opaqueWater =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        taggedMeta,
                        1f,
                        0f,
                        0f,
                        0xFF3F76E4,
                        0f,
                        0f,
                        1f,
                        opaqueLightOct,
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0,
                        0);
        assertTrue(GeneralQuadLayout.isTranslucentOpaqueAlpha(opaqueWater));

        // Way-A layer-scoped packedMeta[15] marks solid-alpha translucent quads
        int solidAlphaMeta = GeneralQuadLayout.withTranslucentSolidAlpha(taggedMeta, true);
        GeneralQuadLayout.GeneralQuad wayAWater =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        solidAlphaMeta,
                        1f,
                        0f,
                        0f,
                        0xFF3F76E4,
                        0f,
                        0f,
                        1f,
                        GeneralQuadLayout.packCutoutMaskAndOct16(0, 128, 255),
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0,
                        0);
        assertTrue(GeneralQuadLayout.isTranslucentOpaqueAlpha(wayAWater));
        assertTrue(GeneralQuadLayout.isTranslucentSolidAlpha(solidAlphaMeta));

        // Zero packedLight[15:0] and no bit 15 disables opaque-alpha fast skip (sprite may have
        // alpha==0 texels)
        GeneralQuadLayout.GeneralQuad zeroTagQuad =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        taggedMeta,
                        1f,
                        0f,
                        0f,
                        0xFF3F76E4,
                        0f,
                        0f,
                        1f,
                        GeneralQuadLayout.packCutoutMaskAndOct16(0, 128, 255),
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0,
                        0);
        assertFalse(GeneralQuadLayout.isTranslucentOpaqueAlpha(zeroTagQuad));

        // Zero packedColor alpha or non-NONE alpha cutoff must still run Stage 2 alpha prune
        GeneralQuadLayout.GeneralQuad zeroAlphaQuad =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        taggedMeta,
                        1f,
                        0f,
                        0f,
                        0x00FFFFFF,
                        0f,
                        0f,
                        1f,
                        opaqueLightOct,
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0,
                        0);
        assertFalse(GeneralQuadLayout.isTranslucentOpaqueAlpha(zeroAlphaQuad));

        int ditherMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_DITHER,
                        true,
                        false,
                        true,
                        false,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        false,
                        0);
        GeneralQuadLayout.GeneralQuad ditherQuad =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        ditherMeta,
                        1f,
                        0f,
                        0f,
                        0xFFFFFFFF,
                        0f,
                        0f,
                        1f,
                        opaqueLightOct,
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0,
                        0);
        assertFalse(GeneralQuadLayout.isTranslucentOpaqueAlpha(ditherQuad));
    }
}
