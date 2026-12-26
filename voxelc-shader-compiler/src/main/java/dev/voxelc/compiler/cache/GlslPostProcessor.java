package dev.voxelc.compiler.cache;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Post-processes Slang-generated GLSL 460 source for Renderpearl graphics pipelines. */
public final class GlslPostProcessor {

    private static final Pattern COLOR_SAMPLER_SUFFIX = Pattern.compile("\\bInColorSampler_0\\b");
    private static final Pattern DEPTH_SAMPLER_SUFFIX = Pattern.compile("\\bInDepthSampler_0\\b");
    private static final Pattern VANILLA_SAMPLER_SUFFIX =
            Pattern.compile("\\bVanillaColorSampler_0\\b");

    private GlslPostProcessor() {}

    /**
     * Strips Slang's {@code _0} uniform sampler suffix from resolve GLSL 460 source.
     *
     * @param glslSource raw GLSL source emitted by Slang
     * @return sanitized GLSL source with canonical sampler names
     */
    public static String stripResolveSamplerSuffixes(String glslSource) {
        Objects.requireNonNull(glslSource, "glslSource");
        String cleaned = COLOR_SAMPLER_SUFFIX.matcher(glslSource).replaceAll("InColorSampler");
        cleaned = DEPTH_SAMPLER_SUFFIX.matcher(cleaned).replaceAll("InDepthSampler");
        return VANILLA_SAMPLER_SUFFIX.matcher(cleaned).replaceAll("VanillaColorSampler");
    }

    /**
     * Compiles {@code resolve.slang} to GLSL 460 and strips Slang's {@code _0} sampler suffixes.
     *
     * @param compiler active shader compiler backend
     * @param entryPoint entry point name ({@code "vertexMain"} or {@code "fragmentMain"})
     * @param stage shader stage ({@link ShaderStage#VERTEX} or {@link ShaderStage#FRAGMENT})
     * @param writeDepth {@code true} to define {@code VOXELC_WRITE_DEPTH=1} for shaded resolve
     * @return sanitized GLSL 460 source
     */
    public static String compileResolveGlsl460(
            ShaderCompilerBackend compiler,
            String entryPoint,
            ShaderStage stage,
            boolean writeDepth) {
        Objects.requireNonNull(compiler, "compiler");
        Objects.requireNonNull(entryPoint, "entryPoint");
        Objects.requireNonNull(stage, "stage");

        Map<String, String> defines = writeDepth ? Map.of("VOXELC_WRITE_DEPTH", "1") : Map.of();
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "resolve",
                                entryPoint,
                                stage,
                                ShaderCompileOptions.glsl460(defines)));
        return stripResolveSamplerSuffixes(compiled.asUtf8Text());
    }
}
