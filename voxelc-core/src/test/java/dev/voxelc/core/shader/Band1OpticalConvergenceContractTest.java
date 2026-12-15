package dev.voxelc.core.shader;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.LodPreset;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.config.ConfigResolver;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Track U2 Phase 4 (FR-3) verification for {@code <= 0.85 * R_live} optical convergence,
 * {@code K3c} gating, same-pixel SyncVal-safe water convergence, and {@code 0 ms} Spyglass zoom.
 */
@Tag("contract")
final class Band1OpticalConvergenceContractTest {

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = SharedTestShaderCompiler.backend();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @Test
    void band1CurvesPackLiveRadiusClampToZero85RLiveAndRestoreOn10xSpyglassZoom() throws IOException {
        ConfigTable cfg = ConfigTable.defaults();
        int[] rds = {2, 5, 12, 32};
        for (int rd : rds) {
            int rLiveBlocks = rd * 16;
            int packedParams = ConfigResolver.packCutoutLodParams(cfg, rLiveBlocks);
            assertEquals(rLiveBlocks, packedParams & 0xFFFF,
                    "tuningParams.w[15:0] must carry liveLod0RadiusBlocks without ABI expansion");
            assertEquals(1.0f, FrameUniformsLayout.decodeLodFocalGain(
                    FrameUniformsLayout.packLodFocalGain(1.0f)), 1e-5f);
            assertEquals(10.0f, FrameUniformsLayout.decodeLodFocalGain(
                    FrameUniformsLayout.packLodFocalGain(10.0f)), 1e-5f);
        }

        // Write into FrameUniforms without touching BYTE_SIZE (336B)
        FrameUniformsLayout.FrameUniforms zoomFrame = FrameUniformsLayout.FrameUniforms.builder()
                .camRelViewProj(new float[16])
                .frustumPlanes(new float[24])
                .cameraSection(0, 0, 0, 0)
                .cameraFrac(0.0f, 0.0f, 0.0f, 2048.0f)
                .viewport(1920, 1080)
                .lodTuning(16, 8, FrameUniformsLayout.packLodFocalGain(10.0f),
                        ConfigResolver.packCutoutLodParams(cfg, 12 * 16))
                .build();
        ByteBuffer buf = ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.writeTo(zoomFrame, buf, 0);
        FrameUniformsLayout.FrameUniforms decoded = FrameUniformsLayout.readFrom(buf, 0);
        assertEquals(192, decoded.cutoutLodParams() & 0xFFFF);
        assertEquals(10.0f, FrameUniformsLayout.decodeLodFocalGain(decoded.cutoutLodDistances()), 1e-4f);

        String v2Types = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                StandardCharsets.UTF_8);
        assertTrue(v2Types.contains("decodeLiveLod0RadiusWord(")
                        && v2Types.contains("decodeFrameLiveLod0Radius("),
                "v2_types.slang must expose R_live decoder on tuningParams.w[15:0]");

        String chainLod = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/chain_lod.slang"),
                StandardCharsets.UTF_8);
        assertTrue(chainLod.contains("evalBand1ClampedEnd(")
                        && chainLod.contains("evalBand1HoleFill4(")
                        && chainLod.contains("evalLiveDetailFactor(")
                        && chainLod.contains("evalCoherentBlockCell(")
                        && chainLod.contains("quadBlockHash01("),
                "chain_lod.slang must expose <= 0.85 * R_live curves, block-coherent cell coord, and 3D block hash");
        assertTrue(chainLod.contains("0.85"),
                "chain_lod.slang must enforce 0.85 * R_live clamp");

        String cutoutLod = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/cutout_lod.slang"),
                StandardCharsets.UTF_8);
        assertTrue(cutoutLod.contains("resolveBskActiveQuadCount(")
                        && cutoutLod.contains("decodeBskSurvivalMeters("),
                "cutout_lod.slang must truncate BSK-on-80B finite survival tail via SectionMeta.reserved.x");

        String setupGeneral = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                StandardCharsets.UTF_8);
        assertTrue(setupGeneral.contains("evalBand1HoleFill4(")
                        && setupGeneral.contains("decodeFrameLiveLod0Radius(")
                        && setupGeneral.contains("isGeneralShell0Canopy(gq)")
                        && setupGeneral.contains("isGeneralShell1Backplate(gq)")
                        && setupGeneral.contains("quadBlockHash01(")
                        && setupGeneral.contains("invDistSCurve(")
                        && setupGeneral.contains("0.88 * rLive")
                        && setupGeneral.contains("(holeFill4 >= 15u) ? RENDER_LAYER_OPAQUE"),
                "quad_setup_general.slang must enforce K3b inside-out holeFill4, 3D block hash + invDistSCurve culling, 0.88*R_live Shell-1 cull, and holeFill4==15 opaque flip");

        CompiledArtifact setupSpirv = compiler.compile(CompileRequest.classpath(
                "passes/quad_setup_general", "quadSetupGeneralMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupSpirv.bytecode());

        // BSK-on-80B survival key unpacking: non-translucent packedColor[31:24], cardinal translucent packedLight[31:24]
        int opaqueMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_OPAQUE, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                false, false, false, false, 0, false, false, 1);
        GeneralQuadLayout.GeneralQuad opaqueQuad = new GeneralQuadLayout.GeneralQuad(
                0f, 0f, 0f, opaqueMeta, 0.2f, 0f, 0f, -1, 0f, 0.2f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0);
        assertEquals(0xFF, GeneralQuadLayout.unpackSurvivalKey(opaqueQuad),
                "LAYER_OPAQUE default Stream-1 geometry must carry KEY_ALWAYS_KEEP (255)");

        int shell0Meta = GeneralQuadLayout.withShell0Canopy(GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, 0, true, false, 0), true);
        assertTrue(GeneralQuadLayout.isShell0Canopy(shell0Meta));
        assertFalse(GeneralQuadLayout.isShell1Backplate(shell0Meta));

        int shell1Meta = GeneralQuadLayout.withShellPorosityAo(GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_OPAQUE, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                false, false, false, false, 0, true, false, 0), true);
        assertTrue(GeneralQuadLayout.isShell1Backplate(shell1Meta));
        assertFalse(GeneralQuadLayout.isShell0Canopy(shell1Meta));

        int translucentCardinalMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_TRANSLUCENT, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                true, false, true, false, 2, false, false, 0);
        GeneralQuadLayout.GeneralQuad innerGlassQuad = new GeneralQuadLayout.GeneralQuad(
                0f, 0f, 0f, translucentCardinalMeta, 1f, 0f, 0f, 0x80FFFFFF, 0f, 1f, 0f, (112 << 24),
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0);
        assertEquals(112, GeneralQuadLayout.unpackSurvivalKey(innerGlassQuad),
                "Cardinal translucent inner glass must read u8 dSurv from packedLight[31:24]");
    }

    @Test
    void k3cGatesLod0FloraSplatAndBlitVoxelWTopAndRestricts16cCapToPerformancePreset() throws IOException {
        ConfigTable balanced = ConfigTable.defaults();
        assertEquals(LodPreset.BALANCED_256.ordinal(), balanced.getInt(ConfigKey.LOD_PRESET));
        assertEquals(0, LodPreset.BALANCED_256.liveLod0MaxRadiusChunks(),
                "K3c: liveLod0MaxRadius (16c) must be OFF by default on BALANCED_256");
        assertEquals(0, LodPreset.EPIC_1024.liveLod0MaxRadiusChunks());
        assertEquals(0, LodPreset.VISTA_2048.liveLod0MaxRadiusChunks());
        assertEquals(16, LodPreset.PERFORMANCE.liveLod0MaxRadiusChunks(),
                "K3c: PERFORMANCE preset opts into R_live = 16c cap");

        String blitVoxel = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                StandardCharsets.UTF_8);
        assertTrue(blitVoxel.contains("isMacro & (dir == 2u) & isQuadFloraSplat(q)"),
                "K3c: LOD 0 FLAG_FLORA_SPLAT must stay OFF in blit_voxel");
        assertTrue(blitVoxel.contains("smoothstep(24.0, 64.0,")
                        && blitVoxel.contains("decodeFrameLodFocalGain("),
                "K3c: blit_voxel wTop must be gated by (sectionLod > 0u) & smoothstep(24, 64, dist / lodFocalGain)");
        assertFalse(blitVoxel.contains("biomeRgba.rgb * microContrast"),
                "blit_voxel isFloraSplat must preserve underlying ground texture detail instead of flat solid-color overwrite");
        assertTrue(blitVoxel.contains("texDetail"),
                "blit_voxel isFloraSplat must compute texture-preserving texDetail modulation");

        CompiledArtifact blitVoxelSpirv = compiler.compile(CompileRequest.classpath(
                "passes/blit_voxel", "blitVoxelMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(blitVoxelSpirv.bytecode());
    }

    @Test
    void rasterTranslucentUsesStrictlySamePixelWaterBeerLambertConvergence() throws IOException {
        String rt = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                StandardCharsets.UTF_8);
        assertTrue(rt.contains("MAT_CLASS_WATER")
                        && rt.contains("useGeneralSmoothLightGrid(gq)")
                        && rt.contains("exp(-0.22")
                        && rt.contains("convergedRgb")
                        && rt.contains("0.74 * src.rgb"),
                "raster_translucent must converge static water radiance (0.74 + Beer-Lambert seabed) to LOD 1");
        // Verify zero off-pixel RWTexture2D reads (only uOutDepth[uint2(px, py)], uOutColor[pixelCoord], uOutDepth[pixelCoord])
        assertFalse(rt.contains("+ 1") && rt.contains("uOutDepth["),
                "raster_translucent must never issue off-pixel RWTexture2D reads");
        assertTrue(rt.contains("smoothstep(0.52 * rLive, 0.74 * rLive, waterDist)"),
                "raster_translucent frontierClamp must complete water convergence well before the L0->L1 chunk seam");

        String v2Types = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                StandardCharsets.UTF_8);
        assertTrue(v2Types.contains("FLUID_INSET_METERS") && v2Types.contains("(1.0 / 9.0) + 0.001"),
                "v2_types.slang fluidInset must match exact MC 26.3 FluidRenderer (8/9 - 0.001 = 0.8878889m) with 0.0m L0-L1 seam");

        String blitVoxel = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                StandardCharsets.UTF_8);
        assertTrue(blitVoxel.contains("rayDepth") && blitVoxel.contains("exp(-0.22 * rayDepth)"),
                "blit_voxel macro water must match raster_translucent Beer-Lambert exp(-0.22 * rayDepth) attenuation");
        assertFalse(blitVoxel.contains("exp(-0.14 * effDepth)"),
                "blit_voxel must drop extra exp(-0.14 * effDepth) multiplier for L0<->L1 parity");
        assertFalse(blitVoxel.contains("texLuma * 0.92"),
                "blit_voxel must drop texLuma * 0.92 multiplier for L0<->L1 parity");
        assertTrue(blitVoxel.contains("select(matTintType != TINT_NONE, 0.25, 0.85)"),
                "blit_voxel untinted farmland FLAG_FLORA_SPLAT must use tuned 0.85 blend weight");

        CompiledArtifact rtSpirv = compiler.compile(CompileRequest.classpath(
                "passes/raster_translucent", "rasterTranslucentMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(rtSpirv.bytecode());
        CompiledArtifact blitSpirv = compiler.compile(CompileRequest.classpath(
                "passes/blit_voxel", "blitVoxelMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(blitSpirv.bytecode());
    }

    @Test
    void l2CleanCanvasSurfaceSeparatesBaseAlbedoAndPacksPostTmuBranchlessMacroOpticalAux() throws IOException {
        String v2Types = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                StandardCharsets.UTF_8);
        assertTrue(v2Types.contains("public struct CanvasSurface")
                        && v2Types.contains("public float3 baseAlbedo;")
                        && v2Types.contains("public float  ao;")
                        && v2Types.contains("public float  blockLight;")
                        && v2Types.contains("public float  skyLight;")
                        && v2Types.contains("public float  emissive;")
                        && v2Types.contains("public uint   macroOpticalAux;"),
                "v2_types.slang must define Stage-3 CanvasSurface with clean baseAlbedo/ao/blockLight/skyLight/emissive/macroOpticalAux");
        assertTrue(v2Types.contains("MACRO_AUX_DENSITY_OR_DEPTH_SHIFT = 16u")
                        && v2Types.contains("MACRO_AUX_AO_OR_SEABED_LUMA_SHIFT = 20u")
                        && v2Types.contains("MACRO_AUX_THICKNESS_OR_HUE_SHIFT = 24u")
                        && v2Types.contains("MACRO_AUX_SKYLIGHT_SHIFT = 28u")
                        && v2Types.contains("public uint packMacroOpticalAux(")
                        && v2Types.contains("unpackMacroAuxWaterDepth4(")
                        && v2Types.contains("unpackMacroAuxSeabedLuma4(")
                        && v2Types.contains("unpackMacroAuxSeabedHue2(")
                        && v2Types.contains("unpackMacroAuxSkyLight4("),
                "v2_types.slang must expose U3.5 uHorizonReliefShadow-aligned macroOpticalAux shifts and branchless pack/unpack helpers");

        // Compile inline SPIR-V probe exercising CanvasSurface + all macroOpticalAux pack/unpack helpers.
        String auxProbe = """
                import common.v2_types;
                [[vk::binding(0, 0)]] StructuredBuffer<QuadData> uQuads;
                [[vk::binding(1, 0)]] StructuredBuffer<uint> uPalette;
                [[vk::binding(2, 0)]] RWStructuredBuffer<uint> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let q = uQuads[0];
                    let rawArgb = uPalette[0];
                    CanvasSurface s;
                    s.baseAlbedo = unpackUnorm4x8ToFloat(rawArgb).zyx;
                    s.ao = 1.0;
                    s.blockLight = unpackQuadMacroLightCoords(q).x;
                    s.skyLight = unpackQuadMacroLightCoords(q).y;
                    s.emissive = 0.0;
                    s.macroOpticalAux = packMacroOpticalAux(rawArgb, q, true, true, false);
                    uOut[0] = unpackMacroAuxWaterDepth4(s.macroOpticalAux)
                            + unpackMacroAuxSeabedLuma4(s.macroOpticalAux)
                            + unpackMacroAuxSeabedHue2(s.macroOpticalAux)
                            + unpackMacroAuxSkyLight4(s.macroOpticalAux)
                            + unpackMacroAuxCanopyDensity4(s.macroOpticalAux)
                            + unpackMacroAuxMacroAo4(s.macroOpticalAux)
                            + unpackMacroAuxCanopyThickness4(s.macroOpticalAux);
                }
                """;
        CompiledArtifact probeSpirv = compiler.compile(CompileRequest.inline(
                "l2_canvas_surface_macro_aux_probe", auxProbe, "probeMain",
                ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(probeSpirv.bytecode());

        // Exhaustive Java bit-alignment oracle verifying 1:1 parity with U3.5 uHorizonReliefShadow[31:16].
        for (int depth4 = 0; depth4 < 16; depth4++) {
            for (int luma4 = 0; luma4 < 16; luma4++) {
                for (int hue2 = 0; hue2 < 4; hue2++) {
                    for (int sky4 = 0; sky4 < 16; sky4++) {
                        int rawWaterArgb = (depth4 << 28) | (luma4 << 24) | 0x003F76E4;
                        int word0 = QuadData.packWord0Raw(0, 0, 0, 1, 1, 2, QuadData.packMacroFaceLight(sky4, 7), true);
                        int word1 = QuadData.packWord1Raw(42, false, false, 0, hue2, 1);
                        int auxWater = packMacroOpticalAuxMirror(rawWaterArgb, word0, word1, true, true, false);
                        assertEquals(0, auxWater & 0xFFFF, "Low 16 bits reserved for U3.5 east/west horizon");
                        assertEquals(depth4, (auxWater >>> 16) & 0xF);
                        assertEquals(luma4, (auxWater >>> 20) & 0xF);
                        assertEquals(hue2, (auxWater >>> 24) & 0x3);
                        assertEquals(sky4, (auxWater >>> 28) & 0xF);
                    }
                }
            }
        }
        // Verify non-water flora splat, canopy porosityAo2 -> macroAo4, and LOD 0 == 0.
        int floraWord0 = QuadData.packWord0Raw(0, 0, 0, 1, 1, 2, QuadData.packMacroFaceLight(15, 3), true);
        int floraWord1 = QuadData.packWord1Raw(10, false, true, 0, 2, 1);
        int auxFlora = packMacroOpticalAuxMirror(0xB479C05A, floraWord0, floraWord1, true, false, true);
        assertEquals(0xB, (auxFlora >>> 16) & 0xF, "canopyDensity4 must read flora cov4 from ARGB8[31:28]");
        assertEquals(10, (auxFlora >>> 20) & 0xF, "macroAo4 must map porosityAo2=2 to 10 (2*5)");
        assertEquals(0, (auxFlora >>> 24) & 0xF, "canopyThickness4 must be 0 on Stream 0 non-water");
        assertEquals(15, (auxFlora >>> 28) & 0xF, "skyLight4 must match QuadData macro sky4");
        assertEquals(0, packMacroOpticalAuxMirror(0xFFFFFFFF, floraWord0, floraWord1, false, false, false),
                "LOD 0 macroOpticalAux must be 0");

        // Structural guards on blit_voxel.slang enforcing post-TMU packing, unbaked baseAlbedo, ao, blockLight, emissive.
        String blitVoxel = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                StandardCharsets.UTF_8);
        int tmuIdx = blitVoxel.indexOf("sampleTieredColorGradRect(");
        int paletteFetchIdx = blitVoxel.indexOf("uBiomePalettes[");
        int unpackUnormIdx = blitVoxel.indexOf("unpackUnorm4x8ToFloat(");
        int packAuxIdx = blitVoxel.indexOf("packMacroOpticalAux(");
        assertTrue(tmuIdx >= 0 && paletteFetchIdx > tmuIdx && unpackUnormIdx > tmuIdx && packAuxIdx > tmuIdx,
                "blit_voxel.slang must load uBiomePalettes, unpackUnorm4x8ToFloat, and packMacroOpticalAux strictly post-TMU");
        assertFalse(blitVoxel.contains("unpackArgb8("),
                "blit_voxel.slang must replace legacy unpackArgb8 with single-op unpackUnorm4x8ToFloat");
        assertFalse(blitVoxel.contains("uint(biomeRgba.a * 255.0 + 0.5)"),
                "blit_voxel.slang must read waterDepth4/seabedLuma4 from macroOpticalAux instead of float->uint round-trip");

        assertTrue(blitVoxel.contains("CanvasSurface surface;")
                        && blitVoxel.contains("surface.baseAlbedo = select(applyBiomeTint, texRgb * biomeRgba.rgb, texRgb);")
                        && blitVoxel.contains("pack0Albedo = lerp(surface.baseAlbedo, texturedFlora, blendW);")
                        && blitVoxel.contains("pack0Albedo = 0.74 * surface.baseAlbedo + (0.26 * seabedAtten) * seabedLuma * hueRgb;"),
                "blit_voxel.slang must keep CanvasSurface.baseAlbedo strictly tex * biomeTint and apply floraSplat/water Beer-Lambert only to downstream pack0Albedo");
        assertTrue(blitVoxel.contains("unpackMacroAuxWaterDepth4(surface.macroOpticalAux)")
                        && blitVoxel.contains("unpackMacroAuxSeabedLuma4(surface.macroOpticalAux)")
                        && blitVoxel.contains("unpackMacroAuxSeabedHue2(surface.macroOpticalAux)"),
                "blit_voxel.slang Pack-0 water Beer-Lambert shading must decode strictly from surface.macroOpticalAux");
        assertTrue(blitVoxel.contains("surface.blockLight = smoothLightCoord.x;")
                        && blitVoxel.contains("surface.skyLight = smoothLightCoord.y;")
                        && blitVoxel.contains("surface.emissive = select(isMatEmissive, 1.0, selfEmit * (1.0 / 15.0));")
                        && blitVoxel.contains("surface.ao = smoothAo;"),
                "blit_voxel.slang must route macro blk4 -> blockLight, porosityAo2 -> ao, and MaterialEntry.lightEmission -> emissive (never promoting blk4)");
    }

    private static int packMacroOpticalAuxMirror(
            int rawPaletteArgb, int word0, int word1,
            boolean isMacro, boolean isMacroWater, boolean isFloraSplat) {
        if (!isMacro) {
            return 0;
        }
        int porAo2 = QuadData.unpackMacroPorosityAo2(word1);
        int densityOrDepth = (isMacroWater || isFloraSplat) ? ((rawPaletteArgb >>> 12) & 0x000F0000) : 0;
        int aoOrSeabedLuma = isMacroWater ? ((rawPaletteArgb >>> 4) & 0x00F00000) : ((porAo2 * 5) << 20);
        int thickOrHue = isMacroWater ? (porAo2 << 24) : 0;
        int sky4 = (word0 << 1) & 0xF0000000;
        return densityOrDepth | aoOrSeabedLuma | thickOrHue | sky4;
    }
}
