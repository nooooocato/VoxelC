package dev.voxelc.debug.core.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Red/Green TDD test suite for {@link PixelXRayAnalyzer}: validates top-left {@code (0, 0)}
 * coordinate bounds, {@code expectedViewport} validation, Stream 0/1/2 forward GPU unpacking,
 * {@code 3x3} visibility window, Material/Variant/Sidecar/LightGrid/BiomePalette/MacroMaskHeader
 * decoding, and per-stage RGBA progression.
 */
final class PixelXRayForwardDecoderTest {

    private static float[] perspectiveLookNegZ(float aspect, float fovYDeg, float near) {
        // Reversed-Z Vulkan perspective (Y-down NDC so screen top-left is (0, 0))
        float f = (float) (1.0 / Math.tan(Math.toRadians(fovYDeg * 0.5)));
        float[] m = new float[16];
        m[0] = f / aspect; // col 0 row 0
        m[5] = -f; // col 1 row 1 (Vulkan Y-down clip space)
        m[10] = 0.0f; // infinite far revZ = near / (-z)
        m[11] = -1.0f; // w = -z
        m[14] = near; // clip.z = near
        return m;
    }

    @Test
    void rejectsViewportMismatchAndOutOfBoundsCoordinates() {
        PixelXRaySnapshot snap =
                new PixelXRaySnapshot.Builder(
                                1280, 720, perspectiveLookNegZ(1280f / 720f, 70f, 0.05f))
                        .build();

        PixelXRayReport mismatch = PixelXRayAnalyzer.analyze(snap, 640, 360, 1920, 1080);
        assertFalse(mismatch.ok());
        assertEquals("VIEWPORT_MISMATCH", mismatch.errorCode());

        PixelXRayReport oob = PixelXRayAnalyzer.analyze(snap, 1280, 10, 1280, 720);
        assertFalse(oob.ok());
        assertEquals("COORDINATE_OUT_OF_BOUNDS", oob.errorCode());
    }

    @Test
    void partialMissingArenaSliceStillPreservesRawVis64AndNeighborhood() {
        long primId = PrimId.packStaticGeneral40(4_194_303, 65_535);
        float revZ = 0.0125f;
        long vis = VisBuffer64.pack(revZ, primId);
        PixelXRaySnapshot snap =
                new PixelXRaySnapshot.Builder(
                                854, 480, perspectiveLookNegZ(854f / 480f, 70f, 0.05f))
                        .visCenterOnly(vis)
                        .build();

        PixelXRayReport partial = PixelXRayAnalyzer.analyze(snap, 427, 240, 854, 480);
        assertFalse(partial.ok());
        assertEquals("ARENA_SLICE_MISSING", partial.errorCode());
        assertFalse(
                partial.isSky(), "Partial missing-slice report must NOT overwrite isSky to true");
        assertEquals(vis, partial.rawVis64());
        assertEquals(revZ, partial.revZ(), 1e-6f);
        assertEquals(primId, partial.primId());
        assertEquals(PrimId.STREAM_STATIC_GENERAL_80B, partial.streamType());
        assertEquals(4_194_303, partial.ownerSlot());
        assertEquals(65_535, partial.localOrDynamicIndex());
        assertEquals(9, partial.neighborhood3x3().size());
    }

    @Test
    void unpacksStream0VoxelQuadMaterialVariantLightGridAndBiomeTint() {
        int width = 1280;
        int height = 720;
        float[] vp = perspectiveLookNegZ((float) width / height, 70f, 0.05f);

        // Place a SOUTH (+Z) facing 2x2 greedy voxel quad at local (0, 0, 0) in section (0, 0, -1),
        // camera at section (0, 0, 0) frac (1.0, 1.0, 11.0): quad plane is at z = -16 + 1 = -15 =>
        // camRel z = -4.0.
        int ownerSlot = 7;
        int localIdx = 3;
        long primId = PrimId.packStaticVoxel40(ownerSlot, localIdx);
        float expectedRevZ = 0.05f / 4.0f;
        long centerVis = VisBuffer64.pack(expectedRevZ, primId);

        long[] vis3x3 = new long[9];
        for (int i = 0; i < 9; i++) {
            vis3x3[i] = centerVis;
        }

        QuadData quad =
                new QuadData(0, 0, 0, 2, 2, QuadDirection.SOUTH, 3, 3, 2, 1, true, 42, false, 5);
        MaterialEntryLayout.MaterialEntry mat =
                new MaterialEntryLayout.MaterialEntry(
                        10,
                        1,
                        MaterialEntryLayout.TINT_GRASS,
                        MaterialEntryLayout.FLAG_EMISSIVE,
                        0,
                        PackedTextureHandle.tierA(2, 128),
                        PackedTextureHandle.alphaNone(),
                        0);
        MaterialVariantLayout.MaterialVariant variant =
                new MaterialVariantLayout.MaterialVariant(
                        0.25f,
                        0.50f,
                        0.50f,
                        0.75f,
                        MaterialVariantLayout.packUvTransform(0, false, false),
                        PackedTextureHandle.tierA(2, 128));

        byte[] lightGrid = new byte[SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION];
        // Pixel (640, 360) has center (640.5, 360.5): slightly +X (cellU=1) and slightly -Y in
        // Y-down (cellV=0),
        // so hit local voxel is (1, 0, 0) and adjacent light sample in front of SOUTH (+Z) is (1,
        // 0, 1).
        int lightIdx = ((0 + 1) * 18 + (1 + 1)) * 18 + (1 + 1);
        lightGrid[lightIdx] = (byte) ((14 << 4) | 9); // sky=14, block=9

        int[] biomePalette = new int[256];
        biomePalette[5] = 0xFF6A7039;

        PixelXRaySnapshot snap =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .cameraSection(0, 0, 0)
                        .cameraFrac(
                                1.0f, 1.0f,
                                -11.0f) // Wait: sec (0,0,-1) origin = (0,0,-16) - (1,1,-11) =
                        // (-1,-1,-5), SOUTH originOffset +1 => z=-4
                        .visWindow3x3(vis3x3)
                        .sectionMeta(
                                ownerSlot,
                                new PixelXRaySnapshot.SectionMetaInfo(
                                        0, 0, -1, 0, 10, 0, 0, SectionMetaLayout.FLAG_ACTIVE, 0, 0))
                        .voxelQuad(ownerSlot, localIdx, quad)
                        .material(42, mat)
                        .materialVariant(10, variant)
                        .lightGrid(0, lightGrid)
                        .biomePalette(ownerSlot, biomePalette)
                        .stageColor("2_after_blit_opaque", new float[] {0.4f, 0.6f, 0.2f, 1.0f})
                        .build();

        PixelXRayReport report = PixelXRayAnalyzer.analyze(snap, 640, 360, width, height);
        assertTrue(report.ok(), report.error());
        assertFalse(report.isSky());
        assertEquals(PrimId.STREAM_STATIC_VOXEL_8B, report.streamType());
        assertEquals(ownerSlot, report.ownerSlot());
        assertEquals(localIdx, report.localOrDynamicIndex());
        assertEquals(expectedRevZ, report.revZ(), 1e-6f);
        assertEquals(42, report.materialId());
        assertEquals(MaterialEntryLayout.TINT_GRASS, report.tintType());
        assertEquals(0xFF6A7039, report.biomeTintArgb());
        assertEquals(14, report.skyLight());
        assertEquals(9, report.blockLight());
        assertTrue(report.tierInfo().contains("TIER_A"));
        assertTrue(report.stageColors().containsKey("2_after_blit_opaque"));
        assertEquals(9, report.neighborhood3x3().size());
        assertNotNull(report.markdownSummary());
        assertTrue(report.markdownSummary().contains("STREAM_0_VOXEL"));
    }

    @Test
    void unpacksMacroLodQuadLightWhenSectionLodGreaterThanZero() {
        int width = 1280;
        int height = 720;
        float[] vp = perspectiveLookNegZ((float) width / height, 70f, 0.05f);
        int ownerSlot = 9;
        int localIdx = 0;
        long centerVis = VisBuffer64.pack(0.01f, PrimId.packStaticVoxel40(ownerSlot, localIdx));
        long[] vis3x3 = new long[9];
        Arrays.fill(vis3x3, centerVis);

        int macroLightByte = QuadData.packMacroFaceLight(5, 11);
        int w0 =
                QuadData.packWord0Raw(0, 0, 0, 1, 1, QuadDirection.UP.dir(), macroLightByte, false);
        int w1 = QuadData.packWord1Raw(42, false, false, 0, 0, 0);
        QuadData quad = QuadData.unpack(w0, w1);

        int metaFlags = SectionMetaLayout.packLodAndFlags(2, true, false, false, true, false);
        int uniformWord =
                SectionMetaLayout.packUniformLightAndBiomeSlot(
                        0, 15, SectionMetaLayout.BIOME_PALETTE_SLOT_NONE);
        PixelXRaySnapshot snap =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .cameraSection(0, 0, 0)
                        .cameraFrac(1.0f, 5.0f, 1.0f)
                        .visWindow3x3(vis3x3)
                        .sectionMeta(
                                ownerSlot,
                                new PixelXRaySnapshot.SectionMetaInfo(
                                        0, 0, -1, 0, 1, 0, 0, metaFlags, -1, uniformWord))
                        .voxelQuad(ownerSlot, localIdx, quad)
                        .build();

        PixelXRayReport report = PixelXRayAnalyzer.analyze(snap, 640, 360, width, height);
        assertTrue(report.ok(), report.error());
        assertEquals(
                5,
                report.skyLight(),
                "LOD > 0 X-Ray must read QuadData macro sky4 instead of SectionMeta uniformLight");
        assertEquals(
                11,
                report.blockLight(),
                "LOD > 0 X-Ray must read QuadData macro blk4 instead of SectionMeta uniformLight");
    }

    @Test
    void unpacksStream1GeneralQuadWithLodSidecarAndCutoutAlphaMaskAndStream2DynamicQuad() {
        int width = 1280;
        int height = 720;
        float[] vp = perspectiveLookNegZ((float) width / height, 70f, 0.05f);

        // Stream 1 cutout quad directly facing camera at z = -4.0, x in [-1, 1], y in [-1, 1]
        int ownerSlot = 2;
        int localIdx = 1;
        long primId = PrimId.packStaticGeneral40(ownerSlot, localIdx);
        long vis = VisBuffer64.pack(0.05f / 4.0f, primId);

        int packedMeta =
                GeneralQuadLayout.LAYER_CUTOUT
                        | (GeneralQuadLayout.ALPHA_CUTOFF_0_5 << 2)
                        | GeneralQuadLayout.META_USE_SMOOTH_LIGHT_GRID
                        | (12 << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT);
        PixelXRaySnapshot.GeneralQuadInfo gq =
                new PixelXRaySnapshot.GeneralQuadInfo(
                        -1.0f,
                        -1.0f,
                        12.0f, // sec (0,0,-1) => secOrigin z = -16, +12 = -4.0
                        2.0f,
                        0.0f,
                        0.0f,
                        0.0f,
                        2.0f,
                        0.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        packedMeta,
                        0xFFFFFFFF,
                        0,
                        0,
                        0);

        // 16x16 MacroMaskHeader: pixel (640, 360) center (640.5, 360.5) maps to u > 0.5 (cx=8), v <
        // 0.5 (cy=7)
        int[] maskWords = new int[MacroMaskHeaderLayout.wordCountForGrid(16, 16)];
        Arrays.fill(maskWords, 0xAAAAAAAA); // STATE_MIXED
        int centerCell = 7 * 16 + 8;
        int shift = (centerCell & 0xF) * 2;
        maskWords[centerCell >>> 4] =
                (maskWords[centerCell >>> 4] & ~(0x3 << shift))
                        | (MacroMaskHeaderLayout.STATE_SOLID << shift);
        MacroMaskHeaderLayout.MacroMaskEntry mask =
                new MacroMaskHeaderLayout.MacroMaskEntry(
                        new MacroMaskHeaderLayout.MacroMaskHeader(0, 16, 16, 1), maskWords);

        MaterialEntryLayout.MaterialEntry mat =
                new MaterialEntryLayout.MaterialEntry(
                        0,
                        1,
                        MaterialEntryLayout.TINT_NONE,
                        0,
                        0,
                        PackedTextureHandle.tierB(0),
                        PackedTextureHandle.alphaNone(),
                        (1 << 16)); // macroMaskId = 1

        PixelXRaySnapshot snap1 =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .cameraSection(0, 0, 0)
                        .cameraFrac(0.0f, 0.0f, 0.0f)
                        .visCenterOnly(vis)
                        .sectionMeta(
                                ownerSlot,
                                new PixelXRaySnapshot.SectionMetaInfo(
                                        0,
                                        0,
                                        -1,
                                        0,
                                        0,
                                        0,
                                        4,
                                        SectionMetaLayout.FLAG_ACTIVE,
                                        0xFFFFFFFF,
                                        (15 << 4) | 12))
                        .staticGeneralQuad(ownerSlot, localIdx, gq)
                        .material(12, mat)
                        .macroMask(1, mask)
                        .build();

        PixelXRayReport r1 = PixelXRayAnalyzer.analyze(snap1, 640, 360, width, height);
        assertTrue(r1.ok(), r1.error());
        assertEquals(PrimId.STREAM_STATIC_GENERAL_80B, r1.streamType());
        assertEquals(0, r1.lodProfileId());
        assertEquals(
                MacroMaskHeaderLayout.MaskClassification.OPAQUE, r1.cutoutMaskClassification());
        assertEquals(8, r1.cutoutMaskCellX());
        assertEquals(7, r1.cutoutMaskCellY());
        assertEquals(15, r1.skyLight());
        assertEquals(12, r1.blockLight());

        // Stream 2 dynamic quad (camera-relative coordinates)
        int dynIdx = 99;
        long dynPrim = PrimId.packDynamic40(dynIdx);
        long dynVis = VisBuffer64.pack(0.05f / 2.0f, dynPrim);
        int dynMeta =
                GeneralQuadLayout.LAYER_OPAQUE
                        | GeneralQuadLayout.META_IS_CAMERA_RELATIVE
                        | (17 << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT);
        PixelXRaySnapshot.GeneralQuadInfo dynGq =
                new PixelXRaySnapshot.GeneralQuadInfo(
                        -1.0f,
                        -1.0f,
                        -2.0f,
                        2.0f,
                        0.0f,
                        0.0f,
                        0.0f,
                        2.0f,
                        0.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        dynMeta,
                        0xFFCC8844,
                        (13 << 8) | 7,
                        0,
                        0);

        PixelXRaySnapshot snap2 =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .visCenterOnly(dynVis)
                        .dynamicQuad(dynIdx, dynGq)
                        .build();

        PixelXRayReport r2 = PixelXRayAnalyzer.analyze(snap2, 640, 360, width, height);
        assertTrue(r2.ok(), r2.error());
        assertEquals(PrimId.STREAM_DYNAMIC_GENERAL_80B, r2.streamType());
        assertEquals(dynIdx, r2.localOrDynamicIndex());
        assertTrue(r2.tierInfo().contains("bindlessSlot=17"));
        assertEquals(7, r2.blockLight(), "Stream 2 packedLight[7:0] must decode blockLight");
        assertEquals(13, r2.skyLight(), "Stream 2 packedLight[15:8] must decode skyLight");
        assertEquals(-2.0, r2.worldZ(), 1e-3);

        // LOD 1 fine1m section must decode at 1m cell scale instead of 2m (even though sectionLod
        // == 1)
        long finePrim = PrimId.packStaticVoxel40(ownerSlot, 0);
        float fineRevZ = 0.05f / 4.0f;
        long fineVis = VisBuffer64.pack(fineRevZ, finePrim);
        QuadData fineQuad =
                new QuadData(
                        10, 10, 10, 1, 1, QuadDirection.SOUTH, 3, 3, 3, 3, false, 42, false, 0);
        int fineFlags =
                SectionMetaLayout.packLodAndFlags(1, true, false, false, false, false, 0, true);
        PixelXRaySnapshot fineSnap =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .cameraSection(0, 0, 0)
                        .cameraFrac(10.5f, 10.5f, 15.0f)
                        .visCenterOnly(fineVis)
                        .sectionMeta(
                                ownerSlot,
                                new PixelXRaySnapshot.SectionMetaInfo(
                                        0, 0, 0, 0, 1, 0, 0, fineFlags, 0xFFFFFFFF, 0xF0))
                        .voxelQuad(ownerSlot, 0, fineQuad)
                        .material(42, mat)
                        .build();
        PixelXRayReport fineReport = PixelXRayAnalyzer.analyze(fineSnap, 640, 360, width, height);
        assertTrue(fineReport.ok(), fineReport.error());
        assertEquals(1, fineReport.lodProbe().clipmapLod());
        assertEquals(
                10.5,
                fineReport.worldY(),
                0.25,
                "fine1m section must scale local q.y()=10 by 1.0m, not 2.0m");

        // LOD >= 1 still water with FLAG_MACRO_FLUID_INSET (word1[16]) must align to exact
        // 62.887889 m
        QuadData insetWater =
                new QuadData(0, 15, 0, 2, 2, QuadDirection.UP, 3, 3, 3, 3, true, 42, true, 0);
        PixelXRaySnapshot waterSnap =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .cameraSection(0, 4, 0)
                        .cameraFrac(1.0f, 0.0f, 1.0f)
                        .visCenterOnly(
                                VisBuffer64.pack(
                                        0.05f / 2.0f, PrimId.packStaticVoxel40(ownerSlot, 0)))
                        .sectionMeta(
                                ownerSlot,
                                new PixelXRaySnapshot.SectionMetaInfo(
                                        0,
                                        3,
                                        0,
                                        0,
                                        1,
                                        0,
                                        0,
                                        SectionMetaLayout.packLodAndFlags(
                                                1, true, true, false, true, false, 0, false),
                                        0xFFFFFFFF,
                                        0xF0))
                        .voxelQuad(ownerSlot, 0, insetWater)
                        .material(42, mat)
                        .build();
        PixelXRayReport waterReport = PixelXRayAnalyzer.analyze(waterSnap, 640, 360, width, height);
        assertTrue(waterReport.ok(), waterReport.error());
        assertEquals(
                80.0 - QuadData.FLUID_SURFACE_INSET_METERS,
                waterReport.worldY(),
                1e-3,
                "LOD 1 water top with FLAG_MACRO_FLUID_INSET must decode 0.1121111m inset (62.8879m parity)");
    }
}
