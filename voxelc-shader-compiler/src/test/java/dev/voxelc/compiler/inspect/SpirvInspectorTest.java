package dev.voxelc.compiler.inspect;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("contract")
class SpirvInspectorTest {

    @Test
    void inspectsBindingsSpecConstantsWorkgroupSizeAndSharedMemory() {
        String source = """
                [[vk::constant_id(7)]]
                const uint kBatch = 16u;

                [[vk::binding(0, 0)]] RWStructuredBuffer<uint> g_Out;
                [[vk::binding(1, 0)]] StructuredBuffer<uint> g_In;

                groupshared uint g_Scratch[64];

                [shader("compute")]
                [numthreads(8, 4, 1)]
                void inspectMain(uint3 tid : SV_DispatchThreadID, uint3 ltid : SV_GroupThreadID)
                {
                    g_Scratch[ltid.x] = g_In[tid.x] + kBatch;
                    GroupMemoryBarrierWithGroupSync();
                    if (ltid.x == 0u)
                    {
                        g_Out[tid.x] = g_Scratch[0];
                    }
                }
                """;

        try (RefuxSlangBackend backend = new RefuxSlangBackend()) {
            CompiledArtifact artifact = backend.compile(CompileRequest.inline(
                    "inspect_probe", source, "inspectMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));

            ShaderReflection reflection = SpirvInspector.inspect(artifact.bytecode());
            assertEquals(List.of(8, 4, 1), reflection.workgroupSize());
            assertTrue(reflection.bindings().stream().anyMatch(b -> b.set() == 0 && b.binding() == 0));
            assertTrue(reflection.bindings().stream().anyMatch(b -> b.set() == 0 && b.binding() == 1));
            assertTrue(reflection.specConstants().stream().anyMatch(s -> s.constantId() == 7));
            assertTrue(reflection.sharedMemoryBytes() >= 256,
                    "Expected >= 256 bytes shared memory, got " + reflection.sharedMemoryBytes());

            String asm = SpirvInspector.disassemble(artifact.bytecode());
            assertTrue(asm.contains("; SPIR-V"));
            assertTrue(asm.contains("OpEntryPoint"));
            assertTrue(asm.contains("LocalSize"));
            assertTrue(asm.contains("SpecId"));
            assertFalse(asm.isBlank());
        }
    }

    @Test
    void inspectsStructFieldOffsetsArrayStrideAndPaddingWaste() {
        String source = """
                struct PaddedSample
                {
                    float3 pos;
                    uint flags;
                    float4x4 xf;
                    uint tail;
                };

                [[vk::binding(0, 0)]] RWStructuredBuffer<PaddedSample> g_Samples;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void structMain(uint3 tid : SV_DispatchThreadID)
                {
                    g_Samples[tid.x].flags = g_Samples[tid.x].tail;
                }
                """;

        try (RefuxSlangBackend backend = new RefuxSlangBackend()) {
            CompiledArtifact artifact = backend.compile(CompileRequest.inline(
                    "struct_probe", source, "structMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));

            ShaderReflection reflection = SpirvInspector.inspect(artifact.bytecode());
            ShaderReflection.StructLayout layout = reflection.structs().stream()
                    .filter(s -> s.name().equals("PaddedSample") || s.name().startsWith("PaddedSample_"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Missing PaddedSample in " + reflection.structs()));

            assertEquals(96, layout.arrayStride());
            assertEquals(4, layout.fields().size());
            assertEquals(0, layout.fields().get(0).offset());
            assertEquals(12, layout.fields().get(1).offset());
            assertEquals(16, layout.fields().get(2).offset());
            assertEquals(80, layout.fields().get(3).offset());
            assertEquals(12, layout.paddingBytes());
            assertTrue(layout.paddingWasteRatio() > 0.1 && layout.paddingWasteRatio() < 0.2);

            String asm = SpirvInspector.disassemble(artifact.bytecode());
            assertTrue(asm.contains("OpMemberDecorate"));
            assertTrue(asm.contains("ArrayStride 96"));
        }
    }

    @Test
    void countsSfuOpsIncludingOpFDivLengthDistanceNormalizeAndPow() {
        String pureAluSource = """
                [[vk::binding(0, 0)]] RWStructuredBuffer<float> g_Out;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void aluMain(uint3 tid : SV_DispatchThreadID)
                {
                    float a = g_Out[tid.x];
                    g_Out[tid.x] = a * 2.0 + 1.0;
                }
                """;
        String sfuSource = """
                [[vk::binding(0, 0)]] RWStructuredBuffer<float4> g_In;
                [[vk::binding(1, 0)]] RWStructuredBuffer<float4> g_Out;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void sfuMain(uint3 tid : SV_DispatchThreadID)
                {
                    float4 a = g_In[tid.x];
                    float4 b = g_In[tid.x + 1u];
                    float divVal = a.x / max(b.x, 0.001);
                    float lenVal = length(a.xyz);
                    float distVal = distance(a.xyz, b.xyz);
                    float3 normVal = normalize(a.xyz + float3(0.0, 0.0, 0.001));
                    float powVal = pow(max(a.w, 0.001), 2.2);
                    g_Out[tid.x] = float4(divVal + lenVal, distVal + powVal, normVal.x, normVal.y);
                }
                """;

        try (RefuxSlangBackend backend = new RefuxSlangBackend()) {
            CompiledArtifact alu = backend.compile(CompileRequest.inline(
                    "alu_sfu_probe", pureAluSource, "aluMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
            CompiledArtifact sfu = backend.compile(CompileRequest.inline(
                    "sfu_ops_probe", sfuSource, "sfuMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));

            assertEquals(0, SpirvInspector.countSfuOps(alu.bytecode()),
                    "Pure FMA/add shader must report 0 SFU ops");
            int sfuCount = SpirvInspector.countSfuOps(sfu.bytecode());
            assertTrue(sfuCount >= 5,
                    "Expected OpFDiv + Length + Distance + Normalize + Pow to yield >= 5 SFU ops, got " + sfuCount);
            assertTrue(SpirvInspector.isGlslStd450SfuOpcode(26), "GLSL Pow (26) must count as SFU");
            assertTrue(SpirvInspector.isGlslStd450SfuOpcode(66), "GLSL Length (66) must count as SFU");
            assertTrue(SpirvInspector.isGlslStd450SfuOpcode(67), "GLSL Distance (67) must count as SFU");
            assertTrue(SpirvInspector.isGlslStd450SfuOpcode(69), "GLSL Normalize (69) must count as SFU");
            assertFalse(SpirvInspector.isGlslStd450SfuOpcode(68), "GLSL Cross (68) is FMA, not SFU");
        }
    }

    @Test
    void rejectsInvalidSpirvBinary() {
        assertThrows(IllegalArgumentException.class, () -> SpirvInspector.inspect(new byte[]{1, 2, 3}));
        assertThrows(IllegalArgumentException.class, () -> SpirvInspector.disassemble(new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}));
    }
}
