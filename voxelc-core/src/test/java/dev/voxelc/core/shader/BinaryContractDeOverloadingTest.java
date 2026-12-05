package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * SPIR-V 1.5 contract tests verifying zero-conflict binary struct de-overloading in {@code v2_types.slang}:
 * {@code MaterialEntry} (32B), {@code MaterialVariant} (24B), {@code DynamicAnimFrame} (32B),
 * {@code GeneralQuad} (80B), {@code StaticGeneralLodSidecar} (8B), and {@code MacroMaskHeader} (16B).
 */
@Tag("contract")
final class BinaryContractDeOverloadingTest {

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
    void probeCompilesDeOverloadedContractsWithExactSpirvArrayStrides() {
        String probeSource = """
                module test_deoverloaded_contracts;
                import common.v2_types;
                import common.material_eval;

                [[vk::binding(0, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
                [[vk::binding(1, 0)]] StructuredBuffer<MaterialVariant> uVariants;
                [[vk::binding(2, 0)]] StructuredBuffer<DynamicAnimFrame> uAnimFrames;
                [[vk::binding(3, 0)]] StructuredBuffer<GeneralQuad> uGeneralQuads;
                [[vk::binding(4, 0)]] StructuredBuffer<StaticGeneralLodSidecar> uSidecars;
                [[vk::binding(5, 0)]] StructuredBuffer<MacroMaskHeader> uMacroHeaders;
                [[vk::binding(6, 0)]] RWStructuredBuffer<uint> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let idx = tid.x;
                    let mat = uMaterials[idx];
                    let var = uVariants[mat.variantOffset];
                    let animSlot = getMaterialAnimSlot(mat);
                    let macroId = getMaterialMacroMaskId(mat);
                    let anim = uAnimFrames[animSlot];
                    let gq = uGeneralQuads[idx];
                    let texHandle = resolveGeneralTexHandle(gq, uMaterials);
                    let sidecar = uSidecars[idx];
                    let header = uMacroHeaders[macroId];

                    uint accum = mat.colorTexHandle
                        ^ mat.alphaTexHandle
                        ^ var.colorTexHandle
                        ^ texHandle
                        ^ (isAnimLayerMode(anim) ? (getAnimLayerOffsetA(anim) + getAnimLayerOffsetB(anim)) : 0u)
                        ^ (hasBakedVertexLight(gq) ? gq.bakedShadeOrAux : gq.auxFlags)
                        ^ (hasGeneralLodSidecar(gq) ? getSidecarLodProfileId(sidecar) : 0u)
                        ^ header.wordOffset
                        ^ header.maxMipThreshold;
                    uOut[idx] = accum;
                }
                """;

        CompiledArtifact compiled = compiler.compile(CompileRequest.inline(
                "test_deoverloaded_contracts",
                probeSource,
                "probeMain",
                ShaderStage.COMPUTE,
                ShaderCompileOptions.spirv15()));
        byte[] spirv = compiled.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirv);
        SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);
        SpirvTestAssertions.assertStructArrayStride(spirv, "MaterialEntry", 32);
        SpirvTestAssertions.assertStructArrayStride(spirv, "MaterialVariant", 24);
        SpirvTestAssertions.assertStructArrayStride(spirv, "DynamicAnimFrame", 32);
        SpirvTestAssertions.assertStructArrayStride(spirv, "GeneralQuad", 80);
        SpirvTestAssertions.assertStructArrayStride(spirv, "StaticGeneralLodSidecar", 8);
        SpirvTestAssertions.assertStructArrayStride(spirv, "MacroMaskHeader", 16);
    }
}
