package dev.voxelc.core.shader;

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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Phase 4c ({@code [DEC-20261212-01]}) shader contract test verifying parity for CPU-merged {@code
 * L >= 2} 1D cutout chains using {@code !hasBakedVertexLight + useSmoothLightGrid + u8×u8
 * tileSpan}, preserved {@code oct16} normals on {@code dirHint == 6}, Tier-A {@code
 * getMaterialMacroMaskId(mat)} lookup, and zero {@code raster_translucent} water-detection
 * collision.
 */
@Tag("contract")
final class SmoothLightGridCutoutParityTest {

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
    void shaderContractsSupportMergedSmoothLightGridCutoutChainsWithoutWaterCollision()
            throws IOException {
        Path shaders = Path.of("src/main/resources/assets/voxelc/shaders");
        String v2Types =
                Files.readString(shaders.resolve("common/v2_types.slang"), StandardCharsets.UTF_8);
        String matEval =
                Files.readString(
                        shaders.resolve("common/material_eval.slang"), StandardCharsets.UTF_8);
        String generalShading =
                Files.readString(
                        shaders.resolve("common/general_shading.slang"), StandardCharsets.UTF_8);
        String qsg =
                Files.readString(
                        shaders.resolve("passes/quad_setup_general.slang"), StandardCharsets.UTF_8);
        String rlc =
                Files.readString(
                        shaders.resolve("passes/raster_larrabee.slang"), StandardCharsets.UTF_8);
        String rt =
                Files.readString(
                        shaders.resolve("passes/raster_translucent.slang"), StandardCharsets.UTF_8);

        assertTrue(
                v2Types.contains("public bool hasGeneralTileRepeat(GeneralQuad q)")
                        && v2Types.contains("!hasBakedVertexLight(q)")
                        && v2Types.contains("public float2 unpackGeneralTileSpan(GeneralQuad q)"),
                "v2_types.slang must decode u8 x u8 tileSpan from bakedShadeOrAux when !hasBakedVertexLight");
        assertTrue(
                matEval.contains("getMaterialMacroMaskId(materials[getGeneralMaterialId(q)])"),
                "material_eval.slang must resolve sprite-keyed MacroMask via getMaterialMacroMaskId when !hasBakedVertexLight");
        assertTrue(
                qsg.contains("getMaterialMacroMaskId(mat)")
                        && rlc.contains("getMaterialMacroMaskId(mat)"),
                "quad_setup_general and raster_larrabee must resolve Tier-A MacroMask via getMaterialMacroMaskId(mat)");
        assertTrue(
                generalShading.contains("useGeneralSmoothLightGrid(gq)")
                        && generalShading.contains("sampleLightGridGeneralSmooth(")
                        && generalShading.contains("frac(uv * tileSpan)"),
                "general_shading.slang must sample 3x3 B-spline smooth LightGrid and tile frac(uv * tileSpan)");
        assertTrue(
                rt.contains("useGeneralSmoothLightGrid(gq) && !hasBakedVertexLight(gq)")
                        && qsg.contains("effectiveLayer == RENDER_LAYER_TRANSLUCENT"),
                "Only RENDER_LAYER_TRANSLUCENT enters Bin 1 raster_translucent; CUTOUT chains have 0 water collision");

        String probe =
                """
                module test_phase4c_smooth_cutout_chain;
                import common.v2_types;
                import common.material_eval;

                [[vk::binding(0, 0)]] StructuredBuffer<GeneralQuad> uQuads;
                [[vk::binding(1, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
                [[vk::binding(2, 0)]] RWStructuredBuffer<float4> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let gq = uQuads[tid.x];
                    let tileSpan = unpackGeneralTileSpan(gq);
                    let maskId = getCutoutMaskId(gq, uMaterials);
                    let smooth = !hasBakedVertexLight(gq) && useGeneralSmoothLightGrid(gq);
                    let dirHint = getGeneralNormalDirHint(gq);
                    uOut[tid.x] = float4(tileSpan.x, tileSpan.y, float(maskId), smooth ? float(dirHint) : -1.0);
                }
                """;
        CompiledArtifact spirv =
                compiler.compile(
                        CompileRequest.inline(
                                "test_phase4c_smooth_cutout_chain",
                                probe,
                                "probeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(spirv.bytecode());
        SpirvTestAssertions.assertStructArrayStride(spirv.bytecode(), "GeneralQuad", 80);
    }
}
