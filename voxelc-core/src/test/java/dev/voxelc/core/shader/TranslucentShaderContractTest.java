package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;

import dev.voxelc.testutil.SpirvTestAssertions;
import dev.voxelc.compiler.api.ShaderStage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for Phase 2 {@code raster_translucent.slang} shared-memory slimming,
 * on-demand {@code g_SceneColor} reads, uniform-warp homography coalescing, and
 * {@code TRANSLUCENT_BATCH_SIZE} specialization.
 */
final class TranslucentShaderContractTest {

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
    void rasterTranslucentRemovesTileColorGroupsharedAndUsesUniformWarpHomography() throws IOException {
        Path path = Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang");
        String src = Files.readString(path, StandardCharsets.UTF_8);
        assertFalse(src.contains("g_TileColor"),
                "raster_translucent.slang must not allocate groupshared g_TileColor[512]");
        assertTrue(src.contains("resolveTranslucentAlphaMetaWarp("),
                "raster_translucent.slang must hoist Stage 2 GeneralQuad alpha metadata once per warp");
        assertTrue(src.contains("sampleTranslucentAlpha("),
                "raster_translucent.slang must prune zero-alpha pixels before K-buffer insertion");
    }

    @ParameterizedTest
    @ValueSource(strings = {"4", "8"})
    void compilesRasterTranslucentAcrossTranslucentBatchSizes(String batchSize) {
        ShaderCompileOptions options = ShaderCompileOptions.spirv15(Map.of(
                "TRANSLUCENT_BATCH_SIZE", batchSize
        ));
        CompiledArtifact compiled = compiler.compile(CompileRequest.classpath(
                "passes/raster_translucent", "rasterTranslucentMain", ShaderStage.COMPUTE, options
        ));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void rasterTranslucentEliminatesDoubleInliningAndReducesSpirvSizeByAtLeast40Percent() {
        CompiledArtifact compiled = compiler.compile(CompileRequest.classpath(
                "passes/raster_translucent", "rasterTranslucentMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        byte[] spirv = compiled.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirv);
        var bindings = SpirvTestAssertions.extractDescriptorBindings(spirv);
        assertTrue(bindings.contains("0:12"), "raster_translucent must preserve uBlockAtlas binding 0:12");
        assertTrue(bindings.contains("1:0"), "raster_translucent must preserve bindless g_Textures binding 1:0");

        int instCount = SpirvTestAssertions.countInstructions(spirv);
        // Baseline with double-inlining was 12,565 instructions; >= 40% reduction requires <= 7,539.
        assertTrue(instCount <= 7539,
                "Expected RASTER_TRANSLUCENT SPIR-V instruction count <= 7539 (>=40% below 12565), got " + instCount);
    }

    @Test
    void rasterTranslucentKeepsKBufferInLdsAndGatesHotLoopDiagnostics() throws IOException {
        String src = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("groupshared float g_KDepth[4][512];")
                        && src.contains("groupshared uint g_KPrimId[4][512];"),
                "raster_translucent.slang must preserve on-chip LDS K-buffer arrays");
        assertTrue(src.contains("kEnableDiagCounters"),
                "raster_translucent.slang must gate hot-loop diagnostic counters behind kEnableDiagCounters");

        CompiledArtifact compiled = compiler.compile(CompileRequest.classpath(
                "passes/raster_translucent", "rasterTranslucentMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        byte[] spirv = compiled.bytecode();
        var bindings = SpirvTestAssertions.extractDescriptorBindings(spirv);
        assertTrue(bindings.size() <= 18
                        && bindings.contains("0:15")
                        && bindings.contains("0:16")
                        && bindings.contains("1:0")
                        && bindings.stream().noneMatch(b -> {
                            String[] parts = b.split(":");
                            return "0".equals(parts[0]) && Integer.parseInt(parts[1]) >= 17;
                        }),
                "raster_translucent must keep existing descriptor bindings (<= 18 active from 0:0..0:16 + 1:0) without extra VRAM K-buffer bindings, got " + bindings);
        assertTrue(SpirvTestAssertions.extractSpecConstantIds(spirv).contains(3),
                "raster_translucent must emit SpecId 3 for kEnableDiagCounters");
    }

    @Test
    void rasterTranslucentSpecializesLayerPolicyAndChecksKDepthBeforeAlphaSample() throws IOException {
        String rtSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                StandardCharsets.UTF_8);
        assertTrue(rtSrc.contains("TranslucentOnlyLayerPolicy"),
                "raster_translucent.slang must specialize shadeGeneralQuadPixel with TranslucentOnlyLayerPolicy to eliminate dead cutout fallback samples");

        String bgSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_general.slang"),
                StandardCharsets.UTF_8);
        assertTrue(bgSrc.contains("OpaqueAndCutoutLayerPolicy"),
                "blit_general.slang must specialize shadeGeneralQuadPixel with OpaqueAndCutoutLayerPolicy to eliminate dead translucent solidify math");

        int depthGateIdx = rtSrc.indexOf("let backD = g_KDepth[3][halfIdx];");
        int alphaSampleIdx = rtSrc.indexOf("sampleTranslucentAlpha(");
        assertTrue(depthGateIdx >= 0 && alphaSampleIdx > depthGateIdx,
                "raster_translucent.slang must reject fragDepth < g_KDepth[3][halfIdx] BEFORE solveScreenToPlaneUv and sampleTranslucentAlpha");
    }
}
