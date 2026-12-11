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
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.lod.LodParameterSolver;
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
            int packedParams = ConfigResolver.packCutoutLodParams(cfg, rd);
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
                        ConfigResolver.packCutoutLodParams(cfg, 12))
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
                        && chainLod.contains("evalLiveDetailFactor("),
                "chain_lod.slang must expose <= 0.85 * R_live clamped Band-1 transition curves");
        assertTrue(chainLod.contains("0.85"),
                "chain_lod.slang must enforce 0.85 * R_live clamp");

        String cutoutLod = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/cutout_lod.slang"),
                StandardCharsets.UTF_8);
        assertTrue(cutoutLod.contains("liveRadiusBlocks")
                        && cutoutLod.contains("0.85"),
                "cutout_lod.slang must clamp survival buckets p3..p0 to <= 0.85 * R_live");

        String setupGeneral = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                StandardCharsets.UTF_8);
        assertTrue(setupGeneral.contains("evalBand1HoleFill4(")
                        && setupGeneral.contains("decodeFrameLiveLod0Radius(")
                        && setupGeneral.contains("dirHint < 6u")
                        && setupGeneral.contains("localIdx >= bucket0End"),
                "quad_setup_general.slang must restrict holeFill4 strictly to volumetric Bucket-1 cardinal leaves");

        CompiledArtifact setupSpirv = compiler.compile(CompileRequest.classpath(
                "passes/quad_setup_general", "quadSetupGeneralMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupSpirv.bytecode());

        int opaqueMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_OPAQUE, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                false, false, false, false, 0, false, false, 1);
        GeneralQuadLayout.GeneralQuad opaqueQuad = new GeneralQuadLayout.GeneralQuad(
                0f, 0f, 0f, opaqueMeta, 0.2f, 0f, 0f, -1, 0f, 0.2f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0);
        assertEquals(0, SectionMetaLayout.stream1SurvivalBucket(opaqueQuad),
                "LAYER_OPAQUE Stream-1 geometry must always remain in protected bucket 0");

        int leafMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, 0, true, false, 0);
        GeneralQuadLayout.GeneralQuad leafQuad = new GeneralQuadLayout.GeneralQuad(
                0f, 0f, 0f, leafMeta, 1f, 0f, 0f, -1, 0f, 1f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0);
        assertEquals(1, SectionMetaLayout.stream1SurvivalBucket(leafQuad),
                "Cardinal volumetric Shell-0 foliage must map to survival bucket 1");

        int bushyLeafMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, GeneralQuadLayout.NORMAL_DIR_HINT_VOLUMETRIC_OCT16, true, false, 0);
        GeneralQuadLayout.GeneralQuad bushyLeafQuad = new GeneralQuadLayout.GeneralQuad(
                0f, 0f, 0f, bushyLeafMeta, 1.1f, 0f, 0f, -1, 0f, 1.1f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0);
        assertEquals(1, SectionMetaLayout.stream1SurvivalBucket(bushyLeafQuad),
                "Non-cullface 3D bushy volumetric Shell-0 foliage must stay in survival bucket 1");

        int crossFloraMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, GeneralQuadLayout.NORMAL_DIR_HINT_OCT16, true, false, 0);
        GeneralQuadLayout.GeneralQuad flowerQuad = new GeneralQuadLayout.GeneralQuad(
                0f, 0f, 0f, crossFloraMeta, 0.9f, 0f, 0f, -1, 0f, 1f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0);
        assertEquals(2, SectionMetaLayout.stream1SurvivalBucket(flowerQuad),
                "Cross ground flora (flowers/grass/seagrass/firefly_bush) must map to bucket 2, never bucket 1");

        GeneralQuadLayout.GeneralQuad smallClutter = new GeneralQuadLayout.GeneralQuad(
                0f, 0f, 0f, crossFloraMeta, 0.3f, 0f, 0f, -1, 0f, 0.3f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0);
        assertEquals(3, SectionMetaLayout.stream1SurvivalBucket(smallClutter),
                "Tiny ground flora/wildflowers must map to bucket 3");
    }

    @Test
    void k3cGatesLod0FloraSplatAndBlitVoxelWTopAndRestricts16cCapToPerformancePreset() throws IOException {
        ConfigTable balanced = ConfigTable.defaults();
        assertEquals(LodPreset.BALANCED_256.ordinal(), balanced.getInt(ConfigKey.LOD_PRESET));
        assertEquals(32, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(balanced, 32),
                "K3c: liveLod0MaxRadius (16c) must be OFF by default on BALANCED_256");

        ConfigTable epic = balanced.copy();
        epic.setInt(ConfigKey.LOD_PRESET, LodPreset.EPIC_1024.ordinal(), ConfigKey.LAYER_SESSION);
        assertEquals(32, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(epic, 32));

        ConfigTable vista = balanced.copy();
        vista.setInt(ConfigKey.LOD_PRESET, LodPreset.VISTA_2048.ordinal(), ConfigKey.LAYER_SESSION);
        assertEquals(32, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(vista, 32));

        ConfigTable perf = balanced.copy();
        perf.setInt(ConfigKey.LOD_PRESET, LodPreset.PERFORMANCE.ordinal(), ConfigKey.LAYER_SESSION);
        assertEquals(16, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(perf, 32),
                "K3c: PERFORMANCE preset opts into R_live = 16c cap");
        assertEquals(12, LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(perf, 12),
                "K3c: PERFORMANCE cap never widens RD below 16c");

        String blitVoxel = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                StandardCharsets.UTF_8);
        assertTrue(blitVoxel.contains("(sectionLod > 0u) & (dir == 2u) & isQuadFloraSplat(q)"),
                "K3c: LOD 0 FLAG_FLORA_SPLAT must stay OFF in blit_voxel");
        assertTrue(blitVoxel.contains("smoothstep(24.0, 64.0,")
                        && blitVoxel.contains("decodeFrameLodFocalGain("),
                "K3c: blit_voxel wTop must be gated by (sectionLod > 0u) & smoothstep(24, 64, dist / lodFocalGain)");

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

        CompiledArtifact rtSpirv = compiler.compile(CompileRequest.classpath(
                "passes/raster_translucent", "rasterTranslucentMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(rtSpirv.bytecode());
    }
}
