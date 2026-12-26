package dev.voxelc.testutil;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderTarget;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/**
 * Lightweight zero-native {@link ShaderCompilerBackend} stub for pure-Java unit tests that exercise
 * pipeline state machines, hot-reload lifecycles, telemetry, or wiring without inspecting real
 * Slang or SPIR-V output.
 */
public final class StubShaderCompilerBackend implements ShaderCompilerBackend {

    private static final byte[] MINIMAL_SPIRV_15 =
            ByteBuffer.allocate(20)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(0x07230203) // SPIR-V magic
                    .putInt(0x00010500) // Version 1.5
                    .putInt(0) // Generator
                    .putInt(1) // Bound
                    .putInt(0) // Schema
                    .array();

    private static final byte[] MINIMAL_GLSL_460 =
            "#version 460\nvoid main() {}\n".getBytes(StandardCharsets.UTF_8);

    private static final byte[] MINIMAL_TEXT_STUB = "// stub\n".getBytes(StandardCharsets.UTF_8);

    @Override
    public String backendId() {
        return "stub";
    }

    @Override
    public String compilerVersionTag() {
        return "stub-1.0";
    }

    @Override
    public CompiledArtifact compile(CompileRequest request) {
        Objects.requireNonNull(request, "request");
        ShaderTarget target = request.options().target();
        byte[] payload =
                switch (target) {
                    case SPIRV -> MINIMAL_SPIRV_15;
                    case GLSL -> MINIMAL_GLSL_460;
                    case SPIRV_ASM, HLSL, WGSL, METAL, DXIL, PTX -> MINIMAL_TEXT_STUB;
                };
        return new CompiledArtifact(
                request.moduleName(),
                request.entryPoint(),
                target,
                payload,
                List.of(),
                ShaderReflection.empty());
    }

    @Override
    public void close() {
        // Nothing to release.
    }
}
