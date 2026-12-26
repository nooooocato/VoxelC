package dev.voxelc.debug.core.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import org.junit.jupiter.api.Test;

/**
 * CPU↔GPU Mip LOD parity and {@link PixelXRayReport.LodProbe} classification tests matching {@code
 * debug_blit.slang::DEBUG_MODE_TEXTURE_MIP_LOD}.
 */
final class PixelXRayLodProbeTest {

    private static float[] perspectiveLookNegZ(float aspect, float fovYDeg, float near) {
        float f = (float) (1.0 / Math.tan(Math.toRadians(fovYDeg * 0.5)));
        float[] m = new float[16];
        m[0] = f / aspect;
        m[5] = -f;
        m[11] = -1.0f;
        m[14] = near;
        return m;
    }

    @Test
    void computesExactIsotropicUpperBoundMipLodAndBandClassification() {
        // 1:1 texel-to-pixel => lod = 0.0 -> MIP_0
        PixelXRayReport.LodProbe mip0 =
                PixelXRayReport.LodProbe.compute(1.0f / 16.0f, 0.0f, 0.0f, 1.0f / 16.0f, 16, 16, 5);
        assertEquals(0.0f, mip0.computedMipLod(), 1e-5f);
        assertEquals(5, mip0.mipCount());
        assertEquals(16, mip0.texelWidth());
        assertEquals(16, mip0.texelHeight());
        assertEquals("MIP_0", mip0.mipBand());
        assertEquals(-1, mip0.clipmapLod());

        // 2x magnification (0.5 texel per pixel) => lod = -1.0 -> MAGNIFIED
        PixelXRayReport.LodProbe mag =
                PixelXRayReport.LodProbe.compute(0.5f / 16.0f, 0.0f, 0.0f, 0.5f / 16.0f, 16, 16, 5);
        assertEquals(-1.0f, mag.computedMipLod(), 1e-5f);
        assertEquals("MAGNIFIED", mag.mipBand());
        assertEquals(-1, mag.clipmapLod());

        // Anisotropic 4x minification along X, 1x along Y => upper bound lod = log2(4) = 2.0 ->
        // MIP_2
        PixelXRayReport.LodProbe mip2 =
                PixelXRayReport.LodProbe.compute(4.0f / 32.0f, 0.0f, 0.0f, 1.0f / 32.0f, 32, 32, 6);
        assertEquals(2.0f, mip2.computedMipLod(), 1e-5f);
        assertEquals("MIP_2", mip2.mipBand());

        // Exact top mip (lod = 4.0 for mipCount = 5 -> maxMip = 4) -> MIP_4
        PixelXRayReport.LodProbe topMip =
                PixelXRayReport.LodProbe.compute(
                        16.0f / 16.0f, 0.0f, 0.0f, 16.0f / 16.0f, 16, 16, 5);
        assertEquals(4.0f, topMip.computedMipLod(), 1e-5f);
        assertEquals("MIP_4", topMip.mipBand());

        // Mip chain exhausted (lod = 5.0 > maxMip = 4) -> EXHAUSTED_ALIASING
        PixelXRayReport.LodProbe exhausted =
                PixelXRayReport.LodProbe.compute(
                        32.0f / 16.0f, 0.0f, 0.0f, 32.0f / 16.0f, 16, 16, 5);
        assertEquals(5.0f, exhausted.computedMipLod(), 1e-5f);
        assertEquals("EXHAUSTED_ALIASING", exhausted.mipBand());
        assertEquals(-1, exhausted.clipmapLod());

        // Invalid dimensions return NONE
        assertEquals(
                PixelXRayReport.LodProbe.NONE,
                PixelXRayReport.LodProbe.compute(0.1f, 0.0f, 0.0f, 0.1f, 0, 16, 5));
        assertEquals("NONE", PixelXRayReport.LodProbe.NONE.mipBand());
        assertEquals(-1, PixelXRayReport.LodProbe.NONE.clipmapLod());
    }

    @Test
    void d4DerivativeTransformMatchesFiniteDifferenceAcrossSymmetries() {
        float eps = 1e-4f;
        float s = 0.37f;
        float t = 0.62f;
        float ds = 0.13f;
        float dt = -0.29f;
        for (int rot = 0; rot < 4; rot++) {
            for (boolean flipU : new boolean[] {false, true}) {
                for (boolean flipV : new boolean[] {false, true}) {
                    int packed = MaterialVariantLayout.packUvTransform(rot, flipU, flipV);
                    float[] uv0 = GpuScreenHomographyMath.applyD4Uv(s, t, packed);
                    float[] uv1 =
                            GpuScreenHomographyMath.applyD4Uv(s + ds * eps, t + dt * eps, packed);
                    float[] deriv = GpuScreenHomographyMath.applyD4UvDeriv(ds, dt, packed);
                    assertEquals(
                            (uv1[0] - uv0[0]) / eps,
                            deriv[0],
                            1e-2f,
                            "dU mismatch for rot=" + rot + " flipU=" + flipU + " flipV=" + flipV);
                    assertEquals(
                            (uv1[1] - uv0[1]) / eps,
                            deriv[1],
                            1e-2f,
                            "dV mismatch for rot=" + rot + " flipU=" + flipU + " flipV=" + flipV);
                }
            }
        }
    }

    @Test
    void stream0TierAAndTierBMatchGpuDerivativeMipMath() {
        int width = 1280;
        int height = 720;
        float[] vp = perspectiveLookNegZ((float) width / height, 70f, 0.05f);
        int ownerSlot = 2;
        int localIdx = 0;
        long primId = PrimId.packStaticVoxel40(ownerSlot, localIdx);
        long vis = VisBuffer64.pack(0.05f / 16.0f, primId);

        // SOUTH (+Z) 2x2 quad at section (0,0,-1) local (0,0,0), camera at (0,0,0) frac (1, 1, 1):
        // secRel = (0,0,-16) - (1,1,1) = (-1,-1,-17), SOUTH originOffset.z=+1 => plane z = -16.0.
        QuadData quad =
                new QuadData(0, 0, 0, 2, 2, QuadDirection.SOUTH, 3, 3, 3, 3, false, 7, false, 0);
        PixelXRaySnapshot.SectionMetaInfo meta =
                new PixelXRaySnapshot.SectionMetaInfo(0, 0, -1, 0, 1, 0, 0, 0, -1, 0xFF);

        // Case A: Tier A 512x512 pool (10 mips), 90 deg rotation
        MaterialEntryLayout.MaterialEntry matA =
                new MaterialEntryLayout.MaterialEntry(
                        0,
                        1,
                        0,
                        0,
                        0,
                        PackedTextureHandle.tierA(3, 12),
                        PackedTextureHandle.alphaNone(),
                        0);
        MaterialVariantLayout.MaterialVariant varA =
                new MaterialVariantLayout.MaterialVariant(
                        0.0f,
                        0.0f,
                        0.0625f,
                        0.0625f,
                        MaterialVariantLayout.packUvTransform(1, false, false),
                        PackedTextureHandle.tierA(3, 12));

        PixelXRaySnapshot snapA =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .cameraSection(0, 0, 0)
                        .cameraFrac(1.0f, 1.0f, 1.0f)
                        .visCenterOnly(vis)
                        .sectionMeta(ownerSlot, meta)
                        .voxelQuad(ownerSlot, localIdx, quad)
                        .material(7, matA)
                        .materialVariant(0, varA)
                        .tierAColorPoolDims(3, new PixelXRaySnapshot.TextureDims(512, 512, 10))
                        .build();

        PixelXRayReport repA = PixelXRayAnalyzer.analyze(snapA, 640, 360, width, height);
        assertTrue(repA.ok());
        assertNotNull(repA.lodProbe());
        // Analytic GPU expectation at z=-16, fovY=70deg, H=720:
        // dWorld/dScreenPx = 2 * 16 * tan(35deg) / 720 ≈ 0.03112 blocks/px -> 0.03112 * 512 ≈ 15.93
        // texels/px -> lod ≈ 3.994
        float dBlockPerPx = (float) (2.0 * 16.0 * Math.tan(Math.toRadians(35.0)) / height);
        float expectedLodA = (float) (Math.log(dBlockPerPx * 512.0) / Math.log(2.0));
        assertEquals(expectedLodA, repA.lodProbe().computedMipLod(), 0.03f);
        assertEquals(10, repA.lodProbe().mipCount());
        assertEquals(512, repA.lodProbe().texelWidth());
        assertEquals(512, repA.lodProbe().texelHeight());
        assertEquals("MIP_3", repA.lodProbe().mipBand());
        assertEquals(0, repA.lodProbe().clipmapLod());

        // Case B: Tier B block atlas 1024x1024 (5 mips), 16x16 sprite rect (uvSpan = 16/1024)
        MaterialEntryLayout.MaterialEntry matB =
                new MaterialEntryLayout.MaterialEntry(
                        0,
                        1,
                        0,
                        0,
                        0,
                        PackedTextureHandle.blockAtlas(),
                        PackedTextureHandle.alphaNone(),
                        0);
        MaterialVariantLayout.MaterialVariant varB =
                new MaterialVariantLayout.MaterialVariant(
                        0.25f,
                        0.25f,
                        0.25f + 16.0f / 1024.0f,
                        0.25f + 16.0f / 1024.0f,
                        MaterialVariantLayout.packUvTransform(0, true, false),
                        PackedTextureHandle.blockAtlas());

        PixelXRaySnapshot snapB =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .cameraSection(0, 0, 0)
                        .cameraFrac(1.0f, 1.0f, 1.0f)
                        .visCenterOnly(vis)
                        .sectionMeta(ownerSlot, meta)
                        .voxelQuad(ownerSlot, localIdx, quad)
                        .material(7, matB)
                        .materialVariant(0, varB)
                        .blockAtlasDims(new PixelXRaySnapshot.TextureDims(1024, 1024, 5))
                        .build();

        PixelXRayReport repB = PixelXRayAnalyzer.analyze(snapB, 640, 360, width, height);
        assertTrue(repB.ok());
        // 0.03112 blocks/px * 16 texels/block ≈ 0.498 texels/px -> lod ≈ -1.006 -> MAGNIFIED
        float expectedLodB = (float) (Math.log(dBlockPerPx * 16.0) / Math.log(2.0));
        assertEquals(expectedLodB, repB.lodProbe().computedMipLod(), 0.03f);
        assertEquals(5, repB.lodProbe().mipCount());
        assertEquals(1024, repB.lodProbe().texelWidth());
        assertEquals(1024, repB.lodProbe().texelHeight());
        assertEquals("MAGNIFIED", repB.lodProbe().mipBand());
        assertEquals(0, repB.lodProbe().clipmapLod());
    }

    @Test
    void stream1TierAAndStream2DynamicAndSkyEmitAccurateLodProbe() {
        int width = 1280;
        int height = 720;
        float[] vp = perspectiveLookNegZ((float) width / height, 70f, 0.05f);

        // Stream 1 Static General quad at z = -80 (far away -> exhausted mip chain on 16x16 texture
        // with 3 mips)
        int ownerSlot = 5;
        int localIdx = 1;
        long primId1 = PrimId.packStaticGeneral40(ownerSlot, localIdx);
        long vis1 = VisBuffer64.pack(0.05f / 80.0f, primId1);
        PixelXRaySnapshot.SectionMetaInfo meta =
                new PixelXRaySnapshot.SectionMetaInfo(0, 0, -5, 0, 0, 0, 1, 0, -1, 0xFF);
        int packedMeta1 =
                (4 << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT)
                        | GeneralQuadLayout.LAYER_CUTOUT;
        // 4x4 block quad in section (0,0,-5) at local (-2,-2,0) => plane z = -80.
        // Realistic sub-atlas uvAxisU/uvAxisV (16/1024): Tier A must use local quad derivatives
        // [0,1]^2,
        // NOT multiply by the Tier B block-atlas UV rect!
        float atlasRectSpan = 16.0f / 1024.0f;
        PixelXRaySnapshot.GeneralQuadInfo gq1 =
                new PixelXRaySnapshot.GeneralQuadInfo(
                        -2.0f,
                        -2.0f,
                        0.0f,
                        4.0f,
                        0.0f,
                        0.0f,
                        0.0f,
                        4.0f,
                        0.0f,
                        0.25f,
                        0.25f,
                        atlasRectSpan,
                        0.0f,
                        0.0f,
                        atlasRectSpan,
                        packedMeta1,
                        0xFFFFFFFF,
                        0x00FF,
                        0,
                        0);
        MaterialEntryLayout.MaterialEntry mat1 =
                new MaterialEntryLayout.MaterialEntry(
                        0,
                        1,
                        0,
                        0,
                        0,
                        PackedTextureHandle.tierA(1, 0),
                        PackedTextureHandle.alphaNone(),
                        0);

        PixelXRaySnapshot snap1 =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .visCenterOnly(vis1)
                        .sectionMeta(ownerSlot, meta)
                        .staticGeneralQuad(ownerSlot, localIdx, gq1)
                        .material(4, mat1)
                        .tierAColorPoolDims(1, new PixelXRaySnapshot.TextureDims(64, 64, 2))
                        .build();

        PixelXRayReport rep1 = PixelXRayAnalyzer.analyze(snap1, 640, 360, width, height);
        assertTrue(rep1.ok());
        // At z=-80, 1px ≈ 0.1556 blocks; quad is 4 blocks wide -> dU/dpx ≈ 0.0389 -> *64 ≈ 2.49
        // texels/px -> lod ≈ 1.316 > maxMip(1)
        assertTrue(rep1.lodProbe().computedMipLod() > 1.0f);
        assertEquals("EXHAUSTED_ALIASING", rep1.lodProbe().mipBand());
        assertEquals(0, rep1.lodProbe().clipmapLod());

        // Stream 1 Static General quad at Clipmap LOD 3 reports clipmapLod = 3
        PixelXRaySnapshot.SectionMetaInfo metaLod3 =
                new PixelXRaySnapshot.SectionMetaInfo(
                        0,
                        0,
                        -5,
                        0,
                        0,
                        0,
                        1,
                        SectionMetaLayout.packLodAndFlags(3, true, false, false, false),
                        -1,
                        0xFF);
        PixelXRaySnapshot snapLod3 =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .visCenterOnly(vis1)
                        .sectionMeta(ownerSlot, metaLod3)
                        .staticGeneralQuad(ownerSlot, localIdx, gq1)
                        .material(4, mat1)
                        .tierAColorPoolDims(1, new PixelXRaySnapshot.TextureDims(64, 64, 2))
                        .build();
        PixelXRayReport repLod3 = PixelXRayAnalyzer.analyze(snapLod3, 640, 360, width, height);
        assertTrue(repLod3.ok());
        assertEquals(
                3,
                repLod3.lodProbe().clipmapLod(),
                "X-Ray LodProbe must report active Clipmap LOD ring 0..5 from SectionMeta");

        // Unresolved texture dims on LOD 3 section must still format clipmapLod=3 in markdown (m1)
        PixelXRaySnapshot snapLod3NoTex =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .visCenterOnly(vis1)
                        .sectionMeta(ownerSlot, metaLod3)
                        .staticGeneralQuad(ownerSlot, localIdx, gq1)
                        .material(4, mat1)
                        .build();
        PixelXRayReport repLod3NoTex =
                PixelXRayAnalyzer.analyze(snapLod3NoTex, 640, 360, width, height);
        assertTrue(repLod3NoTex.ok());
        assertEquals(3, repLod3NoTex.lodProbe().clipmapLod());
        assertTrue(
                repLod3NoTex.markdownSummary().contains("NONE (clipmapLod=3)"),
                "Markdown must preserve clipmapLod=3 even when computedMipLod is NaN");

        // Stream 2 Dynamic quad with Tier B bindless slot 9 (64x64, 1 mip)
        long primId2 = PrimId.packDynamic40(0);
        long vis2 = VisBuffer64.pack(0.05f / 10.0f, primId2);
        int packedMeta2 =
                (9 << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT)
                        | GeneralQuadLayout.META_IS_CAMERA_RELATIVE
                        | GeneralQuadLayout.LAYER_OPAQUE;
        PixelXRaySnapshot.GeneralQuadInfo gq2 =
                new PixelXRaySnapshot.GeneralQuadInfo(
                        -1.0f,
                        -1.0f,
                        -10.0f,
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
                        packedMeta2,
                        0xFFFFFFFF,
                        0x00FF,
                        0,
                        0);
        PixelXRaySnapshot snap2 =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .visCenterOnly(vis2)
                        .dynamicQuad(0, gq2)
                        .bindlessTex2DDims(9, new PixelXRaySnapshot.TextureDims(64, 64, 1))
                        .build();

        PixelXRayReport rep2 = PixelXRayAnalyzer.analyze(snap2, 640, 360, width, height);
        assertTrue(rep2.ok());
        assertEquals(64, rep2.lodProbe().texelWidth());
        assertEquals(1, rep2.lodProbe().mipCount());
        assertFalse(rep2.lodProbe().mipBand().equals("NONE"));
        assertEquals(-1, rep2.lodProbe().clipmapLod());

        // Sky pixel -> LodProbe.NONE
        PixelXRaySnapshot skySnap = new PixelXRaySnapshot.Builder(width, height, vp).build();
        PixelXRayReport skyRep = PixelXRayAnalyzer.analyze(skySnap, 640, 360, width, height);
        assertTrue(skyRep.isSky());
        assertEquals(PixelXRayReport.LodProbe.NONE, skyRep.lodProbe());
    }

    @Test
    void stream0SectionLodScalingAndStream1SidecarFlagGuardMatchGpu() {
        int width = 1280;
        int height = 720;
        float[] vp = perspectiveLookNegZ((float) width / height, 70f, 0.05f);

        // Stream 0 with sectionLod = 2 (lodScale = 4): 2x2 quad covers 8x8 world blocks at z = -16,
        // so 1 block-tile UV spans 4 world blocks => dUv/dpx is 4x smaller (-2.0 mip levels) than
        // sectionLod = 0!
        int ownerSlot = 3;
        int localIdx = 0;
        long vis0 = VisBuffer64.pack(0.05f / 16.0f, PrimId.packStaticVoxel40(ownerSlot, localIdx));
        QuadData quad =
                new QuadData(0, 0, 0, 2, 2, QuadDirection.SOUTH, 3, 3, 3, 3, false, 7, false, 0);
        // SOUTH originOffset.z = 1 -> * lodScale(4) = 4; sec (0,0,-1) z=-16 -> camFrac.z=4 => plane
        // z = -16 - 4 + 4 = -16
        PixelXRaySnapshot.SectionMetaInfo lod2Meta =
                new PixelXRaySnapshot.SectionMetaInfo(
                        0, 0, -1, 0, 1, 0, 0, SectionMetaLayout.FLAG_ACTIVE | 2, -1, 0xFF);
        MaterialEntryLayout.MaterialEntry mat =
                new MaterialEntryLayout.MaterialEntry(
                        0,
                        1,
                        0,
                        0,
                        0,
                        PackedTextureHandle.tierA(1, 0),
                        PackedTextureHandle.alphaNone(),
                        0);
        MaterialVariantLayout.MaterialVariant variant =
                new MaterialVariantLayout.MaterialVariant(
                        0f, 0f, 1f, 1f, 0, PackedTextureHandle.tierA(1, 0));

        PixelXRaySnapshot lod2Snap =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .cameraSection(0, 0, 0)
                        .cameraFrac(4.0f, 4.0f, 4.0f)
                        .visCenterOnly(vis0)
                        .sectionMeta(ownerSlot, lod2Meta)
                        .voxelQuad(ownerSlot, localIdx, quad)
                        .material(7, mat)
                        .materialVariant(0, variant)
                        .tierAColorPoolDims(1, new PixelXRaySnapshot.TextureDims(512, 512, 10))
                        .build();

        PixelXRayReport lod2Rep = PixelXRayAnalyzer.analyze(lod2Snap, 640, 360, width, height);
        assertTrue(lod2Rep.ok());
        float dTilePerPx = (float) (2.0 * 16.0 * Math.tan(Math.toRadians(35.0)) / (height * 4.0));
        float expectedLod = (float) (Math.log(dTilePerPx * 512.0) / Math.log(2.0));
        assertEquals(
                expectedLod,
                lod2Rep.lodProbe().computedMipLod(),
                0.03f,
                "sectionLod=2 must scale Stream 0 plane basis by lodScale=4 matching debug_blit.slang");

        // Stream 1 quad with bakedShadeOrAux == 0 must keep exact base UV derivatives.
        long vis1 =
                VisBuffer64.pack(0.05f / 16.0f, PrimId.packStaticGeneral40(ownerSlot, localIdx));
        PixelXRaySnapshot.SectionMetaInfo sec1 =
                new PixelXRaySnapshot.SectionMetaInfo(
                        0, 0, -1, 0, 0, 0, 1, SectionMetaLayout.FLAG_ACTIVE, -1, 0xFF);
        int noSidecarMeta =
                (7 << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT)
                        | GeneralQuadLayout.LAYER_CUTOUT;
        PixelXRaySnapshot.GeneralQuadInfo gqNoSidecar =
                new PixelXRaySnapshot.GeneralQuadInfo(
                        -2.0f,
                        -2.0f,
                        0.0f,
                        4.0f,
                        0.0f,
                        0.0f,
                        0.0f,
                        4.0f,
                        0.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        noSidecarMeta,
                        0xFFFFFFFF,
                        0x00FF,
                        0,
                        0);

        PixelXRaySnapshot noSidecarSnap =
                new PixelXRaySnapshot.Builder(width, height, vp)
                        .visCenterOnly(vis1)
                        .sectionMeta(ownerSlot, sec1)
                        .staticGeneralQuad(ownerSlot, localIdx, gqNoSidecar)
                        .material(7, mat)
                        .tierAColorPoolDims(1, new PixelXRaySnapshot.TextureDims(512, 512, 10))
                        .build();

        PixelXRayReport noSidecarRep =
                PixelXRayAnalyzer.analyze(noSidecarSnap, 640, 360, width, height);
        assertTrue(noSidecarRep.ok());
        assertEquals(0, noSidecarRep.lodProfileId());
        assertEquals(expectedLod, noSidecarRep.lodProbe().computedMipLod(), 0.03f);
    }
}
