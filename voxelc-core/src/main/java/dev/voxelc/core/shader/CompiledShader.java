package dev.voxelc.core.shader;

import io.github.refux.slang.CompileTarget;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/**
 * Result of compiling a single Slang entry point.
 *
 * @param moduleName  logical module name
 * @param entryPoint  compiled entry point name
 * @param target      compilation target format
 * @param bytecode    compiled output bytes (SPIR-V words or UTF-8 source text)
 * @param diagnostics non-fatal compiler diagnostics emitted during compilation
 */
public record CompiledShader(
        String moduleName,
        String entryPoint,
        CompileTarget target,
        byte[] bytecode,
        List<String> diagnostics) {

    public CompiledShader {
        Objects.requireNonNull(moduleName, "moduleName");
        Objects.requireNonNull(entryPoint, "entryPoint");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytecode, "bytecode");
        bytecode = bytecode.clone();
        diagnostics = List.copyOf(Objects.requireNonNull(diagnostics, "diagnostics"));
    }

    /**
     * Returns a defensive copy of the compiled bytecode.
     *
     * @return compiled output bytes
     */
    @Override
    public byte[] bytecode() {
        return bytecode.clone();
    }

    /**
     * Decodes text targets (such as GLSL or SPIR-V assembly) as UTF-8.
     *
     * @return decoded UTF-8 shader text
     */
    public String asUtf8Text() {
        return new String(bytecode, StandardCharsets.UTF_8);
    }
}
