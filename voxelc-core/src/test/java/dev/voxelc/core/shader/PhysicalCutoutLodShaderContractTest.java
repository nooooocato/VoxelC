package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.testutil.SpirvTestAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for Physical Cutout LOD Slang decoders, wave-aggregated cutout mask diagnostics,
 * early distance culling, small-area opaque promotion, and alpha-hole RGB fallback.
 */
final class PhysicalCutoutLodShaderContractTest {

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = new RefuxSlangBackend();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @Test
    void v2TypesAndQuadSetupCommonExposeCutoutLodDecodersAndWaveAggregatedMaskHits() throws IOException {
        String v2Types = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                StandardCharsets.UTF_8);
        assertTrue(v2Types.contains("public uint getGeneralCutoutLodTag(GeneralQuad q)"),
                "v2_types.slang must expose getGeneralCutoutLodTag(GeneralQuad)");
        assertTrue(v2Types.contains("CUTOUT_LOD_SHELL_0"),
                "v2_types.slang must define CUTOUT_LOD_* constants");

        String common = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/quad_setup_common.slang"),
                StandardCharsets.UTF_8);
        assertTrue(common.contains("decodeCutoutLodShell1Dist(FrameUniforms frame)"),
                "quad_setup_common.slang must expose tuningParams.z shell1 distance decoder");
        assertTrue(common.contains("decodeCutoutLodClutterDist(FrameUniforms frame)"),
                "quad_setup_common.slang must expose tuningParams.z clutter distance decoder");
        assertTrue(common.contains("decodeCutoutOpaquePromoMaxPixels(FrameUniforms frame)"),
                "quad_setup_common.slang must expose tuningParams.w opaque promotion threshold decoder");
        assertTrue(common.contains("decodeCutoutOverlayCullMaxPixels(FrameUniforms frame)"),
                "quad_setup_common.slang must expose tuningParams.w overlay cull threshold decoder");
        assertTrue(common.contains("WaveActiveSum(maskHits)"),
                "rasterizeMicroQuadCutout must aggregate DIAG_CUTOUT_MASK_HITS with WaveActiveSum");

        CompiledArtifact setupSpirv = compiler.compile(CompileRequest.classpath(
                "passes/quad_setup", "quadSetupMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupSpirv.bytecode());
        SpirvTestAssertions.assertStructArrayStride(setupSpirv.bytecode(), "GeneralQuad", 80);
        SpirvTestAssertions.assertStructArrayStride(setupSpirv.bytecode(), "FrameUniforms", 272);
    }

    @Test
    void quadSetupAppliesEarlyDistanceCullingOpaquePromotionAndOverlayCulling() throws IOException {
        String common = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/quad_setup_common.slang"),
                StandardCharsets.UTF_8);
        assertTrue(common.contains("shouldDistanceCullCutoutLod("),
                "quad_setup_common.slang must expose shouldDistanceCullCutoutLod");

        String quadSetup = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                StandardCharsets.UTF_8);
        int earlyCullIdx = quadSetup.indexOf("shouldDistanceCullCutoutLod(");
        int preSetupIdx = quadSetup.indexOf("preSetupClipQuad(");
        int stream1PreSetupIdx = quadSetup.indexOf("preSetupClipQuad(", quadSetup.indexOf("processStream1Quad("));
        assertTrue(earlyCullIdx >= 0 && preSetupIdx >= 0 && earlyCullIdx < stream1PreSetupIdx,
                "Early Cutout LOD distance culling must run BEFORE preSetupClipQuad in processStream1Quad");
        assertTrue(quadSetup.contains("CUTOUT_LOD_SHELL_0") && quadSetup.contains("RENDER_LAYER_OPAQUE"),
                "quad_setup.slang must promote small-area tag 1 quads to RENDER_LAYER_OPAQUE");
        assertTrue(common.contains("shouldPromoteCutoutShell0ToOpaque(")
                        && common.contains("evalCoherentBlockCoord(")
                        && quadSetup.contains("shouldPromoteCutoutShell0ToOpaque("),
                "Shell 0 opaque promotion must use block-coherent world-distance shouldPromoteCutoutShell0ToOpaque");
        assertTrue(quadSetup.contains("CUTOUT_LOD_OVERLAY"),
                "quad_setup.slang must support tag 7 overlay sub-pixel culling");
        assertTrue(common.contains("resolveActiveGeneralQuadCount(")
                        && quadSetup.contains("resolveActiveGeneralQuadCount("),
                "quad_setup must truncate culled Stream 1 suffixes using resolveActiveGeneralQuadCount");
        assertTrue(common.contains("isCrossQuad") && common.contains("keepPlaneBit"),
                "CUTOUT_LOD_CLUTTER must implement 2-stage cross-to-card and extended thinning LOD");

        String quadMath = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/quad_math.slang"),
                StandardCharsets.UTF_8);
        assertTrue(quadMath.contains("decodeFrameCutoutLodFlags(frame)")
                        && quadMath.contains("decodeFrameCutoutLodClutterDist(frame)"),
                "evalVineLodStretch must use canonical v2_types tuningParams.zw decoders");

        String debugBlit = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/debug_blit.slang"),
                StandardCharsets.UTF_8);
        assertTrue(debugBlit.contains("evalVineLodStretch("),
                "debug_blit must apply evalVineLodStretch so wireframe reflects stretched vine quads");

        CompiledArtifact debugSpirv = compiler.compile(CompileRequest.classpath(
                "passes/debug_blit", "debugBlitMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(debugSpirv.bytecode());

        CompiledArtifact setupSpirv = compiler.compile(CompileRequest.classpath(
                "passes/quad_setup", "quadSetupMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupSpirv.bytecode());
        SpirvTestAssertions.assertStructArrayStride(setupSpirv.bytecode(), "SectionMeta", 48);
    }

    @Test
    void shadingCommonAppliesAlphaHoleRgbFallbackForPromotedShell0Quads() throws IOException {
        String shadingCommon = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/shading_common.slang"),
                StandardCharsets.UTF_8);
        assertTrue(shadingCommon.contains("sampleCutoutShellHoleFallbackRgb("),
                "shading_common.slang must implement sampleCutoutShellHoleFallbackRgb helper");
        assertTrue(shadingCommon.contains("getGeneralCutoutLodTag(gq) == CUTOUT_LOD_SHELL_0")
                        && shadingCommon.contains("texSample.a < 0.5"),
                "shadeGeneralQuadPixel must apply hole RGB fallback for tag 1 pixels with texSample.a < 0.5");

        CompiledArtifact blitSpirv = compiler.compile(CompileRequest.classpath(
                "passes/blit_general", "blitGeneralMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(blitSpirv.bytecode());
    }
}
