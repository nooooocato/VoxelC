package dev.voxelc.compiler.inspect;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void rejectsInvalidSpirvBinary() {
        assertThrows(IllegalArgumentException.class, () -> SpirvInspector.inspect(new byte[]{1, 2, 3}));
        assertThrows(IllegalArgumentException.class, () -> SpirvInspector.disassemble(new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}));
    }
}
