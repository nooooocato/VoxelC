package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Contract tests for Phase 2 {@code raster_translucent.slang} shared-memory slimming, on-demand
 * {@code uOutColor} reads, uniform-warp homography coalescing, and {@code TRANSLUCENT_BATCH_SIZE}
 * specialization.
 */
@Tag("contract")
final class TranslucentShaderContractTest {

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
    void rasterTranslucentRemovesTileColorGroupsharedAndUsesUniformWarpHomography()
            throws IOException {
        Path path =
                Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang");
        String src = Files.readString(path, StandardCharsets.UTF_8);
        assertFalse(
                src.contains("g_TileColor"),
                "raster_translucent.slang must not allocate groupshared g_TileColor[512]");
        assertTrue(
                src.contains("resolveTranslucentAlphaMetaWarp("),
                "raster_translucent.slang must hoist Stage 2 GeneralQuad alpha metadata once per warp");
        assertTrue(
                src.contains("sampleTranslucentAlpha("),
                "raster_translucent.slang must prune zero-alpha pixels before K-buffer insertion");
    }

    @ParameterizedTest
    @ValueSource(strings = {"4", "8"})
    void compilesRasterTranslucentAcrossTranslucentBatchSizes(String batchSize) {
        ShaderCompileOptions options =
                ShaderCompileOptions.spirv15(Map.of("TRANSLUCENT_BATCH_SIZE", batchSize));
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_translucent",
                                "rasterTranslucentMain",
                                ShaderStage.COMPUTE,
                                options));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void rasterTranslucentEliminatesDoubleInliningAndReducesSpirvSizeByAtLeast40Percent() {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_translucent",
                                "rasterTranslucentMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        byte[] spirv = compiled.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirv);
        var bindings = SpirvTestAssertions.extractDescriptorBindings(spirv);
        assertTrue(
                bindings.contains("0:16"),
                "raster_translucent must preserve Set 0 uBlockAtlas binding 0:16");
        assertTrue(
                bindings.contains("2:0"),
                "raster_translucent must preserve bindless g_Textures binding 2:0");
        assertTrue(
                bindings.contains("2:1"),
                "raster_translucent must expose bindless Tier A g_ColorArrays binding 2:1");

        int instCount = SpirvTestAssertions.countInstructions(spirv);
        // Baseline with double-inlining was 12,565 instructions; >= 40% reduction requires <=
        // 7,539.
        assertTrue(
                instCount <= 7539,
                "Expected RASTER_TRANSLUCENT SPIR-V instruction count <= 7539 (>=40% below 12565), got "
                        + instCount);
    }

    @Test
    void rasterTranslucentKeepsKBufferInLdsAndGatesHotLoopDiagnostics() throws IOException {
        String src =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                src.contains("groupshared float g_KDepth[4][256];")
                        && src.contains("groupshared uint g_KPrimId[4][256];"),
                "raster_translucent.slang must preserve on-chip LDS K-buffer arrays sized to 16x16 quarter-tiles");
        assertTrue(
                src.contains("kEnableDiagCounters"),
                "raster_translucent.slang must gate hot-loop diagnostic counters behind kEnableDiagCounters");

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_translucent",
                                "rasterTranslucentMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        byte[] spirv = compiled.bytecode();
        var bindings = SpirvTestAssertions.extractDescriptorBindings(spirv);
        assertTrue(
                bindings.size() <= 22
                        && bindings.contains("1:6")
                        && bindings.contains("1:7")
                        && bindings.contains("1:8")
                        && bindings.contains("2:0")
                        && bindings.contains("2:1")
                        && bindings.stream()
                                .noneMatch(b -> {
                                    String[] parts = b.split(":");
                                    int set = Integer.parseInt(parts[0]);
                                    int idx = Integer.parseInt(parts[1]);
                                    return set >= 3 || (set == 1 && idx >= 9);
                                }),
                "raster_translucent must keep 3-Set bindings (Set 0 globals + Set 1 0..8 push + Set 2 bindless) without extra VRAM K-buffer bindings, got "
                        + bindings);
        assertTrue(
                SpirvTestAssertions.extractSpecConstantIds(spirv).contains(3),
                "raster_translucent must emit SpecId 3 for kEnableDiagCounters");
    }

    @Test
    void rasterTranslucentSpecializesLayerPolicyAndChecksKDepthBeforeAlphaSample()
            throws IOException {
        String rtSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                rtSrc.contains("TranslucentOnlyLayerPolicy"),
                "raster_translucent.slang must specialize shadeGeneralQuadPixel with TranslucentOnlyLayerPolicy to eliminate dead cutout fallback samples");

        String bgSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/blit_general.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                bgSrc.contains("OpaqueAndCutoutLayerPolicy"),
                "blit_general.slang must specialize shadeGeneralQuadPixel with OpaqueAndCutoutLayerPolicy to eliminate dead translucent solidify math");

        int depthGateIdx = rtSrc.indexOf("let backD = g_KDepth[3][quarterIdx];");
        int pruneMetaIdx = rtSrc.indexOf("isTranslucentAlphaPruneRequired(");
        int pruneBranchIdx = rtSrc.indexOf("if (pruneAlpha)", depthGateIdx);
        int alphaSampleIdx = rtSrc.indexOf("sampleTranslucentAlpha(", pruneBranchIdx);
        assertTrue(
                pruneMetaIdx >= 0
                        && depthGateIdx >= 0
                        && pruneBranchIdx > depthGateIdx
                        && alphaSampleIdx > pruneBranchIdx,
                "raster_translucent.slang must check g_KDepth[3][quarterIdx] and pruneAlpha BEFORE solveScreenToPlaneUv and sampleTranslucentAlpha");

        assertTrue(
                rtSrc.contains(
                        "BindlessAlbedoSampler<TieredBindlessMode>(alphaMeta.texHandle, alphaMeta.animSlot)"),
                "raster_translucent.slang Stage 2 alpha pruning must pass Dual-Tier texHandle and animSlot via shared BindlessAlbedoSampler");
        assertFalse(
                rtSrc.contains("TranslucentAlbedoSampler("),
                "raster_translucent.slang must not duplicate TranslucentAlbedoSampler");

        String typesSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                typesSrc.contains("isGeneralTranslucentOpaqueAlpha("),
                "v2_types.slang must define isGeneralTranslucentOpaqueAlpha for Stage 2 opaque-alpha skip");
    }

    @Test
    void hotBlitVoxelOverlayAndTranslucentAlphaPruneMinimizeLiveVgprsWithoutAlphaArrays()
            throws IOException {
        String materialEval =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/material_eval.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                materialEval.contains("public float4 sampleTieredColorStaticGrad("),
                "material_eval.slang must expose static single-tap sampleTieredColorStaticGrad");
        assertTrue(
                materialEval.contains("public float sampleTieredColorAlphaGrad("),
                "material_eval.slang must expose scalar sampleTieredColorAlphaGrad");

        String blitVoxel =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                blitVoxel.contains("sampleTieredColorStaticGrad("),
                "blit_voxel.slang grass-side overlay must use static single-tap sampleTieredColorStaticGrad");

        String quadResolve =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/general_quad_resolve.slang"),
                        StandardCharsets.UTF_8);
        int metaStart = quadResolve.indexOf("public struct TranslucentAlphaMeta");
        int metaEnd = quadResolve.indexOf("};", metaStart);
        String metaBody = quadResolve.substring(metaStart, metaEnd);
        assertTrue(
                metaBody.contains("effectiveMinAlpha"),
                "TranslucentAlphaMeta must fold vertAlpha & minAlpha into effectiveMinAlpha");
        assertFalse(
                metaBody.contains("uvOrigin") || metaBody.contains("vertAlpha"),
                "TranslucentAlphaMeta must not carry uvOrigin/uvAxis or vertAlpha live across Stage 2 loop");

        String rtSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                        StandardCharsets.UTF_8);
        String bindlessSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/bindless_bindings.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                rtSrc.contains("g_AlphaArrays"),
                "raster_translucent.slang must never bind Cutout-only g_AlphaArrays");
        assertTrue(
                bindlessSrc.contains("sampleTieredColorAlphaGrad("),
                "shared BindlessAlbedoSampler.sampleAlphaGrad must route through scalar sampleTieredColorAlphaGrad");
        assertTrue(
                rtSrc.contains("alpha >= alphaMeta.effectiveMinAlpha"),
                "raster_translucent.slang Stage 2 alpha pruning must compare against alphaMeta.effectiveMinAlpha");
    }
}
