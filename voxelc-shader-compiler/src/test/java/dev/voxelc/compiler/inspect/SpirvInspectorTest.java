package dev.voxelc.compiler.inspect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("contract")
class SpirvInspectorTest {

    @Test
    void inspectsBindingsSpecConstantsWorkgroupSizeAndSharedMemory() {
        String source =
                """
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
            CompiledArtifact artifact =
                    backend.compile(
                            CompileRequest.inline(
                                    "inspect_probe",
                                    source,
                                    "inspectMain",
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15()));

            ShaderReflection reflection = SpirvInspector.inspect(artifact.bytecode());
            assertEquals(List.of(8, 4, 1), reflection.workgroupSize());
            assertTrue(
                    reflection.bindings().stream().anyMatch(b -> b.set() == 0 && b.binding() == 0));
            assertTrue(
                    reflection.bindings().stream().anyMatch(b -> b.set() == 0 && b.binding() == 1));
            assertTrue(reflection.specConstants().stream().anyMatch(s -> s.constantId() == 7));
            assertTrue(
                    reflection.sharedMemoryBytes() >= 256,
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
        String source =
                """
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
            CompiledArtifact artifact =
                    backend.compile(
                            CompileRequest.inline(
                                    "struct_probe",
                                    source,
                                    "structMain",
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15()));

            ShaderReflection reflection = SpirvInspector.inspect(artifact.bytecode());
            ShaderReflection.StructLayout layout =
                    reflection.structs().stream()
                            .filter(s ->
                                    s.name().equals("PaddedSample")
                                            || s.name().startsWith("PaddedSample_"))
                            .findFirst()
                            .orElseThrow(() ->
                                    new AssertionError(
                                            "Missing PaddedSample in " + reflection.structs()));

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
        String pureAluSource =
                """
                [[vk::binding(0, 0)]] RWStructuredBuffer<float> g_Out;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void aluMain(uint3 tid : SV_DispatchThreadID)
                {
                    float a = g_Out[tid.x];
                    g_Out[tid.x] = a * 2.0 + 1.0;
                }
                """;
        String sfuSource =
                """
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
            CompiledArtifact alu =
                    backend.compile(
                            CompileRequest.inline(
                                    "alu_sfu_probe",
                                    pureAluSource,
                                    "aluMain",
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15()));
            CompiledArtifact sfu =
                    backend.compile(
                            CompileRequest.inline(
                                    "sfu_ops_probe",
                                    sfuSource,
                                    "sfuMain",
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15()));

            assertEquals(
                    0,
                    SpirvInspector.countSfuOps(alu.bytecode()),
                    "Pure FMA/add shader must report 0 SFU ops");
            int sfuCount = SpirvInspector.countSfuOps(sfu.bytecode());
            assertTrue(
                    sfuCount >= 5,
                    "Expected OpFDiv + Length + Distance + Normalize + Pow to yield >= 5 SFU ops, got "
                            + sfuCount);
            assertTrue(SpirvInspector.isGlslStd450SfuOpcode(26), "GLSL Pow (26) must count as SFU");
            assertTrue(
                    SpirvInspector.isGlslStd450SfuOpcode(66), "GLSL Length (66) must count as SFU");
            assertTrue(
                    SpirvInspector.isGlslStd450SfuOpcode(67),
                    "GLSL Distance (67) must count as SFU");
            assertTrue(
                    SpirvInspector.isGlslStd450SfuOpcode(69),
                    "GLSL Normalize (69) must count as SFU");
            assertFalse(
                    SpirvInspector.isGlslStd450SfuOpcode(68), "GLSL Cross (68) is FMA, not SFU");
        }
    }

    @Test
    void extractsWc4RowMajorAndColMajorAndMatrixStrideDecorations() {
        // Synthetic little-endian SPIR-V 1.5 with OpMemberDecorate RowMajor (4, wc=4) & ColMajor
        // (5, wc=4).
        // %1=float(32), %2=vec4(float,4), %3=mat4(vec4,4), %4=struct(%3, %3)
        List<Integer> w = new ArrayList<>();
        w.add(0x07230203); // Magic
        w.add(0x00010500); // SPIR-V 1.5
        w.add(0);
        w.add(16);
        w.add(0);
        emitName(w, 5, 4, "ProbeStruct");
        emitMemberName(w, 6, 4, 0, "rm");
        emitMemberName(w, 6, 4, 1, "cm");
        emitOp(w, 72, 4, 0, 35, 0); // OpMemberDecorate %4 0 Offset 0
        emitOp(w, 72, 4, 0, 4); // OpMemberDecorate %4 0 RowMajor (wc == 4!)
        emitOp(w, 72, 4, 0, 7, 16); // OpMemberDecorate %4 0 MatrixStride 16
        emitOp(w, 72, 4, 1, 35, 64); // OpMemberDecorate %4 1 Offset 64
        emitOp(w, 72, 4, 1, 5); // OpMemberDecorate %4 1 ColMajor (wc == 4!)
        emitOp(w, 72, 4, 1, 7, 16); // OpMemberDecorate %4 1 MatrixStride 16
        emitOp(w, 22, 1, 32); // OpTypeFloat %1 32
        emitOp(w, 23, 2, 1, 4); // OpTypeVector %2 %1 4
        emitOp(w, 24, 3, 2, 4); // OpTypeMatrix %3 %2 4
        emitOp(w, 30, 4, 3, 3); // OpTypeStruct %4 %3 %3

        ShaderReflection reflection = SpirvInspector.inspect(toSpirvBytes(w));
        ShaderReflection.StructLayout layout =
                reflection.structs().stream()
                        .filter(s -> s.name().equals("ProbeStruct"))
                        .findFirst()
                        .orElseThrow();
        assertEquals(128, layout.arrayStride());
        assertEquals(2, layout.fields().size());
        assertEquals(ShaderReflection.MatrixOrder.ROW_MAJOR, layout.fields().get(0).matrixOrder());
        assertEquals(16, layout.fields().get(0).matrixStride());
        assertEquals(ShaderReflection.MatrixOrder.COL_MAJOR, layout.fields().get(1).matrixOrder());
        assertEquals(16, layout.fields().get(1).matrixStride());

        String asm = SpirvInspector.disassemble(toSpirvBytes(w));
        assertTrue(asm.contains("RowMajor"));
        assertTrue(asm.contains("ColMajor"));
        assertTrue(asm.contains("MatrixStride 16"));

        String slangSource =
                """
                struct MatrixOrderProbe
                {
                    column_major float4x4 colMat;
                    row_major float4x4 rowMat;
                };
                [[vk::binding(0, 0)]] ConstantBuffer<MatrixOrderProbe> g_Probe;
                [[vk::binding(1, 0)]] RWStructuredBuffer<float4> g_Out;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void matrixMain(uint3 tid : SV_DispatchThreadID)
                {
                    g_Out[0] = mul(float4(1.0, 2.0, 3.0, 1.0), g_Probe.colMat)
                             + mul(float4(1.0, 2.0, 3.0, 1.0), g_Probe.rowMat);
                }
                """;
        try (RefuxSlangBackend backend = new RefuxSlangBackend()) {
            CompiledArtifact artifact =
                    backend.compile(
                            CompileRequest.inline(
                                    "matrix_order_probe",
                                    slangSource,
                                    "matrixMain",
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15()));
            ShaderReflection slangRef = SpirvInspector.inspect(artifact.bytecode());
            ShaderReflection.StructLayout slangLayout =
                    slangRef.structs().stream()
                            .filter(s -> s.name().startsWith("MatrixOrderProbe"))
                            .findFirst()
                            .orElseThrow();
            assertEquals(2, slangLayout.fields().size());
            assertEquals(16, slangLayout.fields().get(0).matrixStride());
            assertEquals(16, slangLayout.fields().get(1).matrixStride());
            assertTrue(
                    slangLayout.fields().get(0).matrixOrder() != ShaderReflection.MatrixOrder.NONE);
            assertTrue(
                    slangLayout.fields().get(1).matrixOrder() != ShaderReflection.MatrixOrder.NONE);
            assertFalse(
                    slangLayout
                            .fields()
                            .get(0)
                            .matrixOrder()
                            .equals(slangLayout.fields().get(1).matrixOrder()),
                    "column_major vs row_major in Slang must emit opposite SPIR-V matrix orders");
        }
    }

    @Test
    void rejectsInvalidSpirvBinary() {
        assertThrows(
                IllegalArgumentException.class, () -> SpirvInspector.inspect(new byte[] {1, 2, 3}));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        SpirvInspector.disassemble(
                                new byte[] {
                                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
                                }));
    }

    private static void emitOp(List<Integer> out, int opcode, int... operands) {
        out.add(((1 + operands.length) << 16) | (opcode & 0xFFFF));
        for (int op : operands) {
            out.add(op);
        }
    }

    private static void emitName(List<Integer> out, int opcode, int targetId, String name) {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        int stringWords = (bytes.length + 1 + 3) / 4;
        out.add(((2 + stringWords) << 16) | opcode);
        out.add(targetId);
        appendStringWords(out, bytes, stringWords);
    }

    private static void emitMemberName(
            List<Integer> out, int opcode, int targetId, int memberIdx, String name) {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        int stringWords = (bytes.length + 1 + 3) / 4;
        out.add(((3 + stringWords) << 16) | opcode);
        out.add(targetId);
        out.add(memberIdx);
        appendStringWords(out, bytes, stringWords);
    }

    private static void appendStringWords(List<Integer> out, byte[] bytes, int stringWords) {
        for (int w = 0; w < stringWords; w++) {
            int word = 0;
            for (int b = 0; b < 4; b++) {
                int idx = w * 4 + b;
                int ch = idx < bytes.length ? (bytes[idx] & 0xFF) : 0;
                word |= ch << (b * 8);
            }
            out.add(word);
        }
    }

    private static byte[] toSpirvBytes(List<Integer> words) {
        ByteBuffer buf =
                ByteBuffer.allocate(words.size() * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (int w : words) {
            buf.putInt(w);
        }
        return buf.array();
    }
}
