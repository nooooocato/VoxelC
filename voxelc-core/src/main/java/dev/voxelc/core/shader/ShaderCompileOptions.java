package dev.voxelc.core.shader;

import io.github.refux.slang.CompileTarget;
import io.github.refux.slang.MatrixLayout;
import io.github.refux.slang.OptimizationLevel;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable configuration for a Slang compilation session.
 *
 * @param target            compilation output format (e.g. {@link CompileTarget#SPIRV})
 * @param profile           Slang target profile name (e.g. {@code "spirv_1_5"})
 * @param capabilities      explicit Slang capability atoms to enable on the session
 * @param defines           preprocessor macro definitions
 * @param matrixLayout      default matrix memory layout
 * @param optimizationLevel Slang optimization level
 */
public record ShaderCompileOptions(
        CompileTarget target,
        String profile,
        List<String> capabilities,
        Map<String, String> defines,
        MatrixLayout matrixLayout,
        OptimizationLevel optimizationLevel) {

    /** Default SPIR-V 1.5 target profile. */
    public static final String PROFILE_SPIRV_1_5 = "spirv_1_5";

    /** Default GLSL 460 target profile for Renderpearl resolve shaders. */
    public static final String PROFILE_GLSL_460 = "glsl_460";

    /** Required SPIR-V capabilities for VoxelC Hybrid Nanite + Larrabee compute passes. */
    public static final List<String> DEFAULT_SPIRV_CAPABILITIES = List.of(
            "spvGroupNonUniformBallot",
            "spvGroupNonUniformQuad",
            "spvInt64Atomics"
    );

    public ShaderCompileOptions {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(profile, "profile");
        if (profile.isBlank()) {
            throw new IllegalArgumentException("profile must not be blank");
        }
        capabilities = List.copyOf(Objects.requireNonNull(capabilities, "capabilities"));
        defines = Map.copyOf(Objects.requireNonNull(defines, "defines"));
        Objects.requireNonNull(matrixLayout, "matrixLayout");
        Objects.requireNonNull(optimizationLevel, "optimizationLevel");
    }

    /**
     * Creates default VoxelC SPIR-V 1.5 compute compilation options with column-major matrices,
     * {@link OptimizationLevel#HIGH}, and the required subgroup and 64-bit atomic capabilities.
     *
     * @param defines preprocessor macro overrides
     * @return immutable SPIR-V 1.5 compile options
     */
    public static ShaderCompileOptions spirv15(Map<String, String> defines) {
        return new ShaderCompileOptions(
                CompileTarget.SPIRV,
                PROFILE_SPIRV_1_5,
                DEFAULT_SPIRV_CAPABILITIES,
                defines,
                MatrixLayout.COLUMN_MAJOR,
                OptimizationLevel.HIGH
        );
    }

    /**
     * Creates default VoxelC SPIR-V 1.5 compute compilation options with no extra macro overrides.
     *
     * @return immutable SPIR-V 1.5 compile options
     */
    public static ShaderCompileOptions spirv15() {
        return spirv15(Map.of());
    }

    /**
     * Creates default GLSL 460 compilation options for graphics resolve passes.
     *
     * @param defines preprocessor macro overrides
     * @return immutable GLSL 460 compile options
     */
    public static ShaderCompileOptions glsl460(Map<String, String> defines) {
        return new ShaderCompileOptions(
                CompileTarget.GLSL,
                PROFILE_GLSL_460,
                List.of(),
                defines,
                MatrixLayout.COLUMN_MAJOR,
                OptimizationLevel.HIGH
        );
    }
}
