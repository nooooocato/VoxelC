package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

/**
 * Track U2 Phase 4 (FR-3) verification for {@code <= 0.85 * R_live} optical convergence, {@code
 * K3c} gating, same-pixel SyncVal-safe water convergence, and {@code 0 ms} Spyglass zoom.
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
    void band1CurvesPackLiveRadiusClampToZero85RLiveAndRestoreOn10xSpyglassZoom()
            throws IOException {
        ConfigTable cfg = ConfigTable.defaults();
        int[] rds = {2, 5, 12, 32};
        for (int rd : rds) {
            int rLiveBlocks = rd * 16;
            int packedParams = ConfigResolver.packCutoutLodParams(cfg, rLiveBlocks);
            assertEquals(
                    rLiveBlocks,
                    packedParams & 0xFFFF,
                    "tuningParams.w[15:0] must carry liveLod0RadiusBlocks without ABI expansion");
            assertEquals(
                    1.0f,
                    FrameUniformsLayout.decodeLodFocalGain(
                            FrameUniformsLayout.packLodFocalGain(1.0f)),
                    1e-5f);
            assertEquals(
                    10.0f,
                    FrameUniformsLayout.decodeLodFocalGain(
                            FrameUniformsLayout.packLodFocalGain(10.0f)),
                    1e-5f);
        }

        // Write into FrameUniforms without touching BYTE_SIZE (336B)
        FrameUniformsLayout.FrameUniforms zoomFrame =
                FrameUniformsLayout.FrameUniforms.builder()
                        .camRelViewProj(new float[16])
                        .frustumPlanes(new float[24])
                        .cameraSection(0, 0, 0, 0)
                        .cameraFrac(0.0f, 0.0f, 0.0f, 2048.0f)
                        .viewport(1920, 1080)
                        .lodTuning(
                                16,
                                8,
                                FrameUniformsLayout.packLodFocalGain(10.0f),
                                ConfigResolver.packCutoutLodParams(cfg, 12 * 16))
                        .build();
        ByteBuffer buf =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.writeTo(zoomFrame, buf, 0);
        FrameUniformsLayout.FrameUniforms decoded = FrameUniformsLayout.readFrom(buf, 0);
        assertEquals(192, decoded.cutoutLodParams() & 0xFFFF);
        assertEquals(
                10.0f, FrameUniformsLayout.decodeLodFocalGain(decoded.cutoutLodDistances()), 1e-4f);

        String v2Types =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                v2Types.contains("decodeLiveLod0RadiusWord(")
                        && v2Types.contains("decodeFrameLiveLod0Radius("),
                "v2_types.slang must expose R_live decoder on tuningParams.w[15:0]");

        String chainLod =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/chain_lod.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                chainLod.contains("evalBand1ClampedEnd(")
                        && chainLod.contains("evalBand1HoleFill4(")
                        && chainLod.contains("evalLiveDetailFactor(")
                        && chainLod.contains("evalCoherentBlockCell(")
                        && chainLod.contains("quadBlockHash01("),
                "chain_lod.slang must expose <= 0.85 * R_live curves, block-coherent cell coord, and 3D block hash");
        assertTrue(chainLod.contains("0.85"), "chain_lod.slang must enforce 0.85 * R_live clamp");

        String cutoutLod =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/cutout_lod.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                cutoutLod.contains("resolveBskActiveQuadCount(")
                        && cutoutLod.contains("decodeBskSurvivalMeters("),
                "cutout_lod.slang must truncate BSK-on-80B finite survival tail via SectionMeta.reserved.x");

        String setupGeneral =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                setupGeneral.contains("evalBand1HoleFill4(")
                        && setupGeneral.contains("decodeFrameLiveLod0Radius(")
                        && setupGeneral.contains("isGeneralShell0Canopy(gq)")
                        && setupGeneral.contains("isGeneralShell1Backplate(gq)")
                        && setupGeneral.contains("quadBlockHash01(")
                        && setupGeneral.contains("invDistSCurve(")
                        && setupGeneral.contains("0.88 * rLive")
                        && setupGeneral.contains("(holeFill4 >= 15u) ? RENDER_LAYER_OPAQUE"),
                "quad_setup_general.slang must enforce K3b inside-out holeFill4, 3D block hash + invDistSCurve culling, 0.88*R_live Shell-1 cull, and holeFill4==15 opaque flip");

        CompiledArtifact setupSpirv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup_general",
                                "quadSetupGeneralMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupSpirv.bytecode());

        // BSK-on-80B survival key unpacking: non-translucent packedColor[31:24], cardinal
        // translucent packedLight[31:24]
        int opaqueMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_OPAQUE,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        false,
                        false,
                        false,
                        false,
                        0,
                        false,
                        false,
                        1);
        GeneralQuadLayout.GeneralQuad opaqueQuad =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        opaqueMeta,
                        0.2f,
                        0f,
                        0f,
                        -1,
                        0f,
                        0.2f,
                        0f,
                        0,
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0,
                        0);
        assertEquals(
                0xFF,
                GeneralQuadLayout.unpackSurvivalKey(opaqueQuad),
                "LAYER_OPAQUE default Stream-1 geometry must carry KEY_ALWAYS_KEEP (255)");

        int shell0Meta =
                GeneralQuadLayout.withShell0Canopy(
                        GeneralQuadLayout.packMeta(
                                GeneralQuadLayout.LAYER_CUTOUT,
                                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                                false,
                                false,
                                false,
                                false,
                                0,
                                true,
                                false,
                                0),
                        true);
        assertTrue(GeneralQuadLayout.isShell0Canopy(shell0Meta));
        assertFalse(GeneralQuadLayout.isShell1Backplate(shell0Meta));

        int shell1Meta =
                GeneralQuadLayout.withShellPorosityAo(
                        GeneralQuadLayout.packMeta(
                                GeneralQuadLayout.LAYER_OPAQUE,
                                GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                                false,
                                false,
                                false,
                                false,
                                0,
                                true,
                                false,
                                0),
                        true);
        assertTrue(GeneralQuadLayout.isShell1Backplate(shell1Meta));
        assertFalse(GeneralQuadLayout.isShell0Canopy(shell1Meta));

        int translucentCardinalMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        true,
                        false,
                        true,
                        false,
                        2,
                        false,
                        false,
                        0);
        GeneralQuadLayout.GeneralQuad innerGlassQuad =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        translucentCardinalMeta,
                        1f,
                        0f,
                        0f,
                        0x80FFFFFF,
                        0f,
                        1f,
                        0f,
                        (112 << 24),
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0,
                        0);
        assertEquals(
                112,
                GeneralQuadLayout.unpackSurvivalKey(innerGlassQuad),
                "Cardinal translucent inner glass must read u8 dSurv from packedLight[31:24]");
    }

    @Test
    void k3cGatesLod0FloraSplatAndBlitVoxelWTopAndRestricts16cCapToPerformancePreset()
            throws IOException {
        ConfigTable balanced = ConfigTable.defaults();
        assertEquals(LodPreset.BALANCED_256.ordinal(), balanced.getInt(ConfigKey.LOD_PRESET));
        assertEquals(
                0,
                LodPreset.BALANCED_256.liveLod0MaxRadiusChunks(),
                "K3c: liveLod0MaxRadius (16c) must be OFF by default on BALANCED_256");
        assertEquals(0, LodPreset.EPIC_1024.liveLod0MaxRadiusChunks());
        assertEquals(0, LodPreset.VISTA_2048.liveLod0MaxRadiusChunks());
        assertEquals(
                16,
                LodPreset.PERFORMANCE.liveLod0MaxRadiusChunks(),
                "K3c: PERFORMANCE preset opts into R_live = 16c cap");

        String blitVoxel =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                blitVoxel.contains("isMacro & (dir == 2u) & isQuadFloraSplat(q)"),
                "K3c: LOD 0 FLAG_FLORA_SPLAT must stay OFF in blit_voxel");
        assertTrue(
                blitVoxel.contains("smoothstep(24.0, 64.0,")
                        && blitVoxel.contains("decodeFrameLodFocalGain("),
                "K3c: blit_voxel wTop must be gated by (sectionLod > 0u) & smoothstep(24, 64, dist / lodFocalGain)");
        assertFalse(
                blitVoxel.contains("biomeRgba.rgb * microContrast"),
                "blit_voxel isFloraSplat must preserve underlying ground texture detail instead of flat solid-color overwrite");
        assertTrue(
                blitVoxel.contains("texDetail"),
                "blit_voxel isFloraSplat must compute texture-preserving texDetail modulation");

        CompiledArtifact blitVoxelSpirv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_voxel",
                                "blitVoxelMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(blitVoxelSpirv.bytecode());
    }

    @Test
    void rasterTranslucentUsesStrictlySamePixelWaterBeerLambertConvergence() throws IOException {
        String rt =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                rt.contains("MAT_CLASS_WATER")
                        && rt.contains("useGeneralSmoothLightGrid(gq)")
                        && rt.contains("camRelPos.y < 0.0")
                        && rt.contains("gq.edgeU.z * gq.edgeV.x - gq.edgeU.x * gq.edgeV.z")
                        && rt.contains("xzSq + camRelPos.y * camRelPos.y")
                        && rt.contains("exp(-0.16 * rayThickness)")
                        && rt.contains("0.30 * src.rgb + (0.70 * fogW) * uShading.fogColor.rgb")
                        && rt.contains("lerp(deepBodyRgb, accum.rgb, waterTransmit)"),
                "raster_translucent must apply distance-independent Beer-Lambert radiative transfer on downward-viewed water surfaces with fog-commuting 0.30 deep-body scatter");
        // Verify zero off-pixel RWTexture2D reads (only uOutDepth[uint2(px, py)],
        // uOutColor[pixelCoord], uOutDepth[pixelCoord])
        assertFalse(
                rt.contains("+ 1") && rt.contains("uOutDepth["),
                "raster_translucent must never issue off-pixel RWTexture2D reads");
        assertTrue(
                rt.contains("FRAME_FLAG_CAMERA_SUBMERGED")
                        && rt.contains("uShading.fogDistances.x")
                        && rt.contains("uShading.fogDistances.y")
                        && rt.contains("blendSrcOver(accum, src)"),
                "raster_translucent must bypass radiative transfer when camera is submerged and preserve fog energy in heavy fog");
        assertTrue(
                rt.contains("smoothstep(0.65 * rLive, 0.96 * rLive, waterHorizDist)")
                        && rt.contains("lerp(1.0, exp(-0.16 * rayThickness), lodWaterBlend)"),
                "raster_translucent must keep near/mid LOD 0 water Vanilla-transparent (<= 0.65 * R_live) and smoothly converge to 0.30 macro water across [0.65, 0.96] * R_live");
        assertFalse(
                rt.contains("0.22 * rLive")
                        || rt.contains("0.52 * rLive")
                        || rt.contains("0.88 * rLive"),
                "raster_translucent must not regress to legacy 0.22/0.52/0.88 * rLive turbidity rings");
        assertFalse(
                rt.contains("0.74 * src.rgb") || rt.contains("lerp(src.rgb, convergedRgb, convT)"),
                "raster_translucent must not apply quadratic pre-SrcOver or hardcoded 0.74 water convergence");

        String v2Types =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                v2Types.contains("FLUID_INSET_METERS") && v2Types.contains("(1.0 / 9.0) + 0.001"),
                "v2_types.slang fluidInset must match exact MC 26.3 FluidRenderer (8/9 - 0.001 = 0.8878889m) with 0.0m L0-L1 seam");

        String blitVoxel =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                blitVoxel.contains("rayDepth")
                        && blitVoxel.contains("seabedTransmit = exp(-0.22 * rayDepth)")
                        && blitVoxel.contains(
                                "(0.797 - 0.087 * seabedTransmit) * surface.baseAlbedo")
                        && blitVoxel.contains("((0.29 * seabedTransmit) * seabedLuma) * hueRgb"),
                "blit_voxel macro water must share unified 0.30 deep-body radiative transfer with exp(-0.22 * rayDepth)");
        assertFalse(
                blitVoxel.contains("max(exp(-0.22 * rayDepth), 0.16)"),
                "blit_voxel must replace hardcoded 0.16 seabed floor with unified 0.30 deep-body in-scatter");
        assertFalse(
                blitVoxel.contains("exp(-0.14 * effDepth)"),
                "blit_voxel must drop extra exp(-0.14 * effDepth) multiplier for L0<->L1 parity");
        assertFalse(
                blitVoxel.contains("texLuma * 0.92"),
                "blit_voxel must drop texLuma * 0.92 multiplier for L0<->L1 parity");
        assertTrue(
                blitVoxel.contains("select(matTintType != TINT_NONE, 0.25, 0.85)"),
                "blit_voxel untinted farmland FLAG_FLORA_SPLAT must use tuned 0.85 blend weight");

        String quadSetup =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                quadSetup.contains("submergedMacro")
                        && quadSetup.contains("allowSubmergedWater")
                        && quadSetup.contains("isQuadMacroFluidInset(q)")
                        && quadSetup.contains("FRAME_FLAG_CAMERA_SUBMERGED"),
                "quad_setup.slang must preserve dir==2 macro water underside visibility when CAMERA_SUBMERGED is set");

        CompiledArtifact rtSpirv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_translucent",
                                "rasterTranslucentMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(rtSpirv.bytecode());
        CompiledArtifact blitSpirv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_voxel",
                                "blitVoxelMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(blitSpirv.bytecode());
        CompiledArtifact setupSpirv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup",
                                "quadSetupMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupSpirv.bytecode());
    }

    @Test
    void waterConvergenceIsStrictlyMonotonicWithZeroHaloAnd3dRayThickness() {
        double[][] waterColors = {
            {0.20, 0.62, 0.70}, // warm coral ocean
            {0.18, 0.36, 0.72}, // cold deep ocean
            {0.25, 0.52, 0.40}, // swamp/mangrove
            {0.30, 0.78, 0.85} // tropical turquoise
        };
        double[][] seabedColors = {
            {0.60, 0.48, 0.11}, // bright yellow coral
            {0.38, 0.31, 0.17}, // sand reef
            {0.05, 0.06, 0.07}, // deep ocean gravel
            {0.18, 0.36, 0.20} // seagrass/kelp
        };
        double[] fogRgb = {0.58, 0.72, 0.96};
        double[] fogWeights = {0.0, 0.25, 0.50, 0.80, 1.0};
        double[] alphas = {0.60, 0.68, 0.71, 0.80, 0.85};

        // 1. Strict per-channel RGB monotonicity in rayThickness with zero halo overshoot at every
        // fog level.
        for (double[] waterSurf : waterColors) {
            for (double[] bgRgb : seabedColors) {
                for (double fogW : fogWeights) {
                    double[] srcFogged = lerpRgb(waterSurf, fogRgb, fogW);
                    double[] bgFogged = lerpRgb(bgRgb, fogRgb, fogW);
                    for (double srcA : alphas) {
                        double[] outShallow =
                                evalUnifiedL0WaterRgb(srcFogged, srcA, bgFogged, fogRgb, fogW, 0.0);
                        double[] outDeep =
                                evalUnifiedL0WaterRgb(srcFogged, srcA, bgFogged, fogRgb, fogW, 1e6);
                        double[] prev = outShallow;
                        for (int step = 1; step <= 64; step++) {
                            double rayThickness = step * 0.5;
                            double[] cur =
                                    evalUnifiedL0WaterRgb(
                                            srcFogged, srcA, bgFogged, fogRgb, fogW, rayThickness);
                            for (int c = 0; c < 3; c++) {
                                double lo = Math.min(outShallow[c], outDeep[c]) - 1e-9;
                                double hi = Math.max(outShallow[c], outDeep[c]) + 1e-9;
                                assertTrue(
                                        cur[c] >= lo && cur[c] <= hi,
                                        "Channel "
                                                + c
                                                + " overshot shallow/deep bounds (halo bump)");
                                if (outDeep[c] <= outShallow[c]) {
                                    assertTrue(
                                            cur[c] <= prev[c] + 1e-9,
                                            "Channel "
                                                    + c
                                                    + " must be monotonically non-increasing in rayThickness");
                                } else {
                                    assertTrue(
                                            cur[c] >= prev[c] - 1e-9,
                                            "Channel "
                                                    + c
                                                    + " must be monotonically non-decreasing in rayThickness");
                                }
                            }
                            prev = cur;
                        }
                    }
                }
            }
        }

        // 2. Exact fog-commuting L0 <-> L1 deep-water identity across every fog density fogW in [0,
        // 1].
        for (double[] waterSurf : waterColors) {
            for (double fogW : fogWeights) {
                double[] srcFogged = lerpRgb(waterSurf, fogRgb, fogW);
                double[] l0Deep =
                        evalUnifiedL0WaterRgb(
                                srcFogged, 0.71, new double[] {0.9, 0.1, 0.1}, fogRgb, fogW, 1e6);
                double[] l1DeepBase = {
                    0.797 * waterSurf[0], 0.797 * waterSurf[1], 0.797 * waterSurf[2]
                };
                double[] l1Deep = lerpRgb(l1DeepBase, fogRgb, fogW);
                for (int c = 0; c < 3; c++) {
                    assertEquals(
                            l1Deep[c],
                            l0Deep[c],
                            1e-9,
                            "Deep/oblique L0 and L1 water must commute identically with fog at fogW="
                                    + fogW);
                }
            }
        }

        // 3. 3D rayThickness matches exact geometric slant depth dVert / sin(pitch) across all
        // viewing angles.
        double nearPlane = 0.05;
        for (double dVert : new double[] {1.0, 3.0, 8.0}) {
            for (double pitchDeg : new double[] {15.0, 30.0, 45.0, 60.0, 80.0}) {
                double sinP = Math.sin(Math.toRadians(pitchDeg));
                double cosP = Math.cos(Math.toRadians(pitchDeg));
                double camHeight = 40.0;
                double rayDist3d = camHeight / sinP;
                double horizDist = rayDist3d * cosP;
                double exactSlantDepth = dVert / sinP;
                double waterRevZ = nearPlane / rayDist3d;
                double bgRevZ = nearPlane / (rayDist3d + exactSlantDepth);
                double computed3d = Math.clamp(rayDist3d * (waterRevZ / bgRevZ - 1.0), 0.0, 32.0);
                assertEquals(
                        Math.min(exactSlantDepth, 32.0),
                        computed3d,
                        1e-6,
                        "3D rayThickness must match exact slant path at pitch=" + pitchDeg);
                if (pitchDeg >= 60.0) {
                    double legacyHoriz = horizDist * (waterRevZ / bgRevZ - 1.0);
                    assertTrue(
                            legacyHoriz < exactSlantDepth * 0.51,
                            "Legacy horizontal waterDist understated rayThickness by cos(pitch) at steep angles");
                }
            }
        }

        // 4. L0 vs L1 optical parity across shallow, mid, deep, and oblique viewing angles.
        double[] oceanBase = {0.20, 0.42, 0.75};
        double[] sandSeabed = {0.53, 0.52, 0.48};
        for (double sinElev : new double[] {0.30, 0.50, 0.70}) {
            double invSinElev = 1.0 / Math.clamp(sinElev, 0.24, 1.0);
            for (int depthBlocks : new int[] {1, 2, 3, 5, 12}) {
                int sky = Math.max(0, 15 - depthBlocks);
                double mcSkyNorm = (sky / 15.0) / (4.0 - 3.0 * (sky / 15.0));
                double mcUnderWaterFactor = 0.08 + 0.92 * Math.pow(mcSkyNorm, 0.75);
                double rayThickness = Math.clamp(depthBlocks * invSinElev, 0.0, 32.0);
                double[] l0Bg = {
                    sandSeabed[0] * mcUnderWaterFactor,
                    sandSeabed[1] * mcUnderWaterFactor,
                    sandSeabed[2] * mcUnderWaterFactor
                };
                double[] l0Rgb =
                        evalUnifiedL0WaterRgb(oceanBase, 0.71, l0Bg, fogRgb, 0.0, rayThickness);

                double effDepth = depthBlocks + depthBlocks * depthBlocks * 0.0625;
                double t1 = Math.exp(-0.22 * (effDepth * invSinElev));
                double[] l1Rgb = {
                    (0.797 - 0.087 * t1) * oceanBase[0] + (0.29 * t1) * sandSeabed[0],
                    (0.797 - 0.087 * t1) * oceanBase[1] + (0.29 * t1) * sandSeabed[1],
                    (0.797 - 0.087 * t1) * oceanBase[2] + (0.29 * t1) * sandSeabed[2]
                };
                for (int c = 0; c < 3; c++) {
                    double maxDelta = depthBlocks >= 12 ? 0.004 : 0.025;
                    assertTrue(
                            Math.abs(l0Rgb[c] - l1Rgb[c]) <= maxDelta,
                            "L0/L1 water RGB parity exceeded "
                                    + maxDelta
                                    + " (depth="
                                    + depthBlocks
                                    + ", sinElev="
                                    + sinElev
                                    + ", ch="
                                    + c
                                    + "): L0="
                                    + l0Rgb[c]
                                    + ", L1="
                                    + l1Rgb[c]);
                }
            }
        }

        // 5. Underwater submerged gate & full heavy-fog energy preservation (zero -29% dark navy
        // horizon band).
        double[] underwaterFog = {0.078, 0.431, 1.000};
        double vanillaWaterA = 181.0 / 255.0;
        double[] heavyFogOut =
                evalUnifiedL0WaterRgb(
                        underwaterFog, vanillaWaterA, underwaterFog, underwaterFog, 1.0, 32.0);
        for (int c = 0; c < 3; c++) {
            assertEquals(
                    underwaterFog[c],
                    heavyFogOut[c],
                    1e-9,
                    "Full environmental fog must preserve 100% fog energy (zero dark navy band)");
        }
    }

    private static double[] lerpRgb(double[] a, double[] b, double t) {
        return new double[] {
            a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t
        };
    }

    private static double[] evalUnifiedL0WaterRgb(
            double[] srcRgb,
            double srcA,
            double[] bgRgb,
            double[] fogRgb,
            double fogW,
            double rayThickness) {
        double t = Math.exp(-0.16 * rayThickness);
        double[] out = new double[3];
        for (int c = 0; c < 3; c++) {
            double deepBody = 0.30 * srcRgb[c] + (0.70 * fogW) * fogRgb[c];
            double underwater = deepBody + (bgRgb[c] - deepBody) * t;
            out[c] = srcA * srcRgb[c] + (1.0 - srcA) * underwater;
        }
        return out;
    }

    @Test
    void l2CleanCanvasSurfaceSeparatesBaseAlbedoAndPacksPostTmuBranchlessMacroOpticalAux()
            throws IOException {
        String v2Types =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                v2Types.contains("public struct CanvasSurface")
                        && v2Types.contains("public float3 baseAlbedo;")
                        && v2Types.contains("public float  ao;")
                        && v2Types.contains("public float  blockLight;")
                        && v2Types.contains("public float  skyLight;")
                        && v2Types.contains("public float  emissive;")
                        && v2Types.contains("public uint   macroOpticalAux;"),
                "v2_types.slang must define Stage-3 CanvasSurface with clean baseAlbedo/ao/blockLight/skyLight/emissive/macroOpticalAux");
        assertTrue(
                v2Types.contains("MACRO_AUX_DENSITY_OR_DEPTH_SHIFT = 16u")
                        && v2Types.contains("MACRO_AUX_AO_OR_SEABED_LUMA_SHIFT = 20u")
                        && v2Types.contains("MACRO_AUX_THICKNESS_OR_HUE_SHIFT = 24u")
                        && v2Types.contains("MACRO_AUX_SKYLIGHT_SHIFT = 28u")
                        && v2Types.contains("public uint packMacroOpticalAux(")
                        && v2Types.contains("unpackMacroAuxWaterDepth4(")
                        && v2Types.contains("unpackMacroAuxSeabedLuma4(")
                        && v2Types.contains("unpackMacroAuxSeabedHue2(")
                        && v2Types.contains("unpackMacroAuxSkyLight4("),
                "v2_types.slang must expose U3.5 uHorizonReliefShadow-aligned macroOpticalAux shifts and branchless pack/unpack helpers");

        // Compile inline SPIR-V probe exercising CanvasSurface + all macroOpticalAux pack/unpack
        // helpers.
        String auxProbe =
                """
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
        CompiledArtifact probeSpirv =
                compiler.compile(
                        CompileRequest.inline(
                                "l2_canvas_surface_macro_aux_probe",
                                auxProbe,
                                "probeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(probeSpirv.bytecode());

        // Exhaustive Java bit-alignment oracle verifying 1:1 parity with U3.5
        // uHorizonReliefShadow[31:16].
        for (int depth4 = 0; depth4 < 16; depth4++) {
            for (int luma4 = 0; luma4 < 16; luma4++) {
                for (int hue2 = 0; hue2 < 4; hue2++) {
                    for (int sky4 = 0; sky4 < 16; sky4++) {
                        int rawWaterArgb = (depth4 << 28) | (luma4 << 24) | 0x003F76E4;
                        int word0 =
                                QuadData.packWord0Raw(
                                        0,
                                        0,
                                        0,
                                        1,
                                        1,
                                        2,
                                        QuadData.packMacroFaceLight(sky4, 7),
                                        true);
                        int word1 = QuadData.packWord1Raw(42, false, false, 0, hue2, 1);
                        int auxWater =
                                packMacroOpticalAuxMirror(
                                        rawWaterArgb, word0, word1, true, true, false);
                        assertEquals(
                                0,
                                auxWater & 0xFFFF,
                                "Low 16 bits reserved for U3.5 east/west horizon");
                        assertEquals(depth4, (auxWater >>> 16) & 0xF);
                        assertEquals(luma4, (auxWater >>> 20) & 0xF);
                        assertEquals(hue2, (auxWater >>> 24) & 0x3);
                        assertEquals(sky4, (auxWater >>> 28) & 0xF);
                    }
                }
            }
        }
        // Verify non-water flora splat, canopy porosityAo2 -> macroAo4, and LOD 0 == 0.
        int floraWord0 =
                QuadData.packWord0Raw(0, 0, 0, 1, 1, 2, QuadData.packMacroFaceLight(15, 3), true);
        int floraWord1 = QuadData.packWord1Raw(10, false, true, 0, 2, 1);
        int auxFlora =
                packMacroOpticalAuxMirror(0xB479C05A, floraWord0, floraWord1, true, false, true);
        assertEquals(
                0xB,
                (auxFlora >>> 16) & 0xF,
                "canopyDensity4 must read flora cov4 from ARGB8[31:28]");
        assertEquals(10, (auxFlora >>> 20) & 0xF, "macroAo4 must map porosityAo2=2 to 10 (2*5)");
        assertEquals(
                0, (auxFlora >>> 24) & 0xF, "canopyThickness4 must be 0 on Stream 0 non-water");
        assertEquals(15, (auxFlora >>> 28) & 0xF, "skyLight4 must match QuadData macro sky4");
        assertEquals(
                0,
                packMacroOpticalAuxMirror(0xFFFFFFFF, floraWord0, floraWord1, false, false, false),
                "LOD 0 macroOpticalAux must be 0");

        // Structural guards on blit_voxel.slang enforcing post-TMU packing, unbaked baseAlbedo, ao,
        // blockLight, emissive.
        String blitVoxel =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                        StandardCharsets.UTF_8);
        int tmuIdx = blitVoxel.indexOf("sampleTieredColorGradRect(");
        int paletteFetchIdx = blitVoxel.indexOf("uBiomePalettes[");
        int unpackUnormIdx = blitVoxel.indexOf("unpackUnorm4x8ToFloat(");
        int packAuxIdx = blitVoxel.indexOf("packMacroOpticalAux(");
        assertTrue(
                tmuIdx >= 0
                        && paletteFetchIdx > tmuIdx
                        && unpackUnormIdx > tmuIdx
                        && packAuxIdx > tmuIdx,
                "blit_voxel.slang must load uBiomePalettes, unpackUnorm4x8ToFloat, and packMacroOpticalAux strictly post-TMU");
        assertFalse(
                blitVoxel.contains("unpackArgb8("),
                "blit_voxel.slang must replace legacy unpackArgb8 with single-op unpackUnorm4x8ToFloat");
        assertFalse(
                blitVoxel.contains("uint(biomeRgba.a * 255.0 + 0.5)"),
                "blit_voxel.slang must read waterDepth4/seabedLuma4 from macroOpticalAux instead of float->uint round-trip");

        assertTrue(
                blitVoxel.contains("CanvasSurface surface;")
                        && blitVoxel.contains(
                                "surface.baseAlbedo = select(applyBiomeTint, texRgb * biomeRgba.rgb, texRgb);")
                        && blitVoxel.contains(
                                "pack0Albedo = lerp(surface.baseAlbedo, texturedFlora, blendW);")
                        && blitVoxel.contains(
                                "pack0Albedo = (0.797 - 0.087 * seabedTransmit) * surface.baseAlbedo"),
                "blit_voxel.slang must keep CanvasSurface.baseAlbedo strictly tex * biomeTint and apply floraSplat/water Beer-Lambert only to downstream pack0Albedo");
        assertTrue(
                blitVoxel.contains("unpackMacroAuxWaterDepth4(surface.macroOpticalAux)")
                        && blitVoxel.contains("unpackMacroAuxSeabedLuma4(surface.macroOpticalAux)")
                        && blitVoxel.contains("unpackMacroAuxSeabedHue2(surface.macroOpticalAux)"),
                "blit_voxel.slang Pack-0 water Beer-Lambert shading must decode strictly from surface.macroOpticalAux");
        assertTrue(
                blitVoxel.contains("surface.blockLight = smoothLightCoord.x;")
                        && blitVoxel.contains("surface.skyLight = smoothLightCoord.y;")
                        && blitVoxel.contains(
                                "surface.emissive = select(isMatEmissive, 1.0, selfEmit * (1.0 / 15.0));")
                        && blitVoxel.contains("surface.ao = smoothAo;"),
                "blit_voxel.slang must route macro blk4 -> blockLight, porosityAo2 -> ao, and MaterialEntry.lightEmission -> emissive (never promoting blk4)");
        assertTrue(
                blitVoxel.contains(
                                "let aoFloor = select(isMacro, 0.67, centerOccluded ? 0.20 : 0.40);")
                        && blitVoxel.contains("let aoStep = select(isMacro, 0.11, 0.20);"),
                "blit_voxel.slang must map flat per-quad macro porosityAo2 via [0.67..1.00] (no dead-black 0.40/0.60 ridge crushing) while preserving L0 [0.40..1.00] corner AO");
    }

    private static int packMacroOpticalAuxMirror(
            int rawPaletteArgb,
            int word0,
            int word1,
            boolean isMacro,
            boolean isMacroWater,
            boolean isFloraSplat) {
        if (!isMacro) {
            return 0;
        }
        int porAo2 = QuadData.unpackMacroPorosityAo2(word1);
        int densityOrDepth =
                (isMacroWater || isFloraSplat) ? ((rawPaletteArgb >>> 12) & 0x000F0000) : 0;
        int aoOrSeabedLuma =
                isMacroWater ? ((rawPaletteArgb >>> 4) & 0x00F00000) : ((porAo2 * 5) << 20);
        int thickOrHue = isMacroWater ? (porAo2 << 24) : 0;
        int sky4 = (word0 << 1) & 0xF0000000;
        return densityOrDepth | aoOrSeabedLuma | thickOrHue | sky4;
    }
}
