package dev.voxelc.compiler.api;

import java.util.Objects;

/**
 * Immutable request to compile a single shader entry point.
 *
 * @param moduleName   logical or classpath-relative module name (e.g. {@code "passes/clear"})
 * @param entryPoint   shader entry point function name
 * @param stage        explicit shader stage, or {@code null} when declared via {@code [shader(...)]}
 * @param inlineSource optional in-memory shader source, or {@code null} to load from classpath/filesystem
 * @param options      compilation options
 */
public record CompileRequest(
        String moduleName,
        String entryPoint,
        ShaderStage stage,
        String inlineSource,
        ShaderCompileOptions options) {

    public CompileRequest {
        Objects.requireNonNull(moduleName, "moduleName");
        Objects.requireNonNull(entryPoint, "entryPoint");
        Objects.requireNonNull(options, "options");
    }

    /**
     * Creates a classpath-loaded compile request relying on {@code [shader(...)]} stage attributes.
     *
     * @param moduleName classpath-relative module name
     * @param entryPoint entry point function name
     * @param options    compilation options
     * @return compile request
     */
    public static CompileRequest classpath(String moduleName, String entryPoint, ShaderCompileOptions options) {
        return new CompileRequest(moduleName, entryPoint, null, null, options);
    }

    /**
     * Creates a classpath-loaded compile request with an explicit stage.
     *
     * @param moduleName classpath-relative module name
     * @param entryPoint entry point function name
     * @param stage      explicit shader stage, or {@code null}
     * @param options    compilation options
     * @return compile request
     */
    public static CompileRequest classpath(
            String moduleName, String entryPoint, ShaderStage stage, ShaderCompileOptions options) {
        return new CompileRequest(moduleName, entryPoint, stage, null, options);
    }

    /**
     * Creates an in-memory source compile request.
     *
     * @param moduleName logical module name
     * @param source     UTF-8 shader source code
     * @param entryPoint entry point function name
     * @param stage      explicit shader stage, or {@code null}
     * @param options    compilation options
     * @return compile request
     */
    public static CompileRequest inline(
            String moduleName,
            String source,
            String entryPoint,
            ShaderStage stage,
            ShaderCompileOptions options) {
        Objects.requireNonNull(source, "source");
        return new CompileRequest(moduleName, entryPoint, stage, source, options);
    }
}
