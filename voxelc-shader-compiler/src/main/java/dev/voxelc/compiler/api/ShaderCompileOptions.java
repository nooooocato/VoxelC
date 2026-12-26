package dev.voxelc.compiler.api;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable configuration for a shader compilation session.
 *
 * @param target compilation output format
 * @param profile target profile name (e.g. {@code "spirv_1_5"})
 * @param capabilities explicit compiler capability atoms to enable
 * @param defines preprocessor macro definitions
 * @param matrixLayout default matrix memory layout
 * @param optimizationLevel compiler optimization level
 * @param overlay virtual shader file overlay (e.g. {@code common/backend_config.slang})
 */
public record ShaderCompileOptions(
        ShaderTarget target,
        String profile,
        List<String> capabilities,
        Map<String, String> defines,
        ShaderMatrixLayout matrixLayout,
        ShaderOptLevel optimizationLevel,
        VirtualShaderOverlay overlay) {

    /** Default SPIR-V 1.5 target profile. */
    public static final String PROFILE_SPIRV_1_5 = "spirv_1_5";

    /** Default GLSL 460 target profile for graphics resolve passes. */
    public static final String PROFILE_GLSL_460 = "glsl_460";

    /** Default PTX target profile for NVIDIA virtual assembly inspection. */
    public static final String PROFILE_PTX = "sm_6_1";

    /** Required SPIR-V capabilities for VoxelC Hybrid Nanite + Larrabee compute passes. */
    public static final List<String> DEFAULT_SPIRV_CAPABILITIES =
            List.of("spvGroupNonUniformBallot", "spvGroupNonUniformQuad", "spvInt64Atomics");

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
        overlay = overlay == null ? VirtualShaderOverlay.empty() : overlay;
    }

    /**
     * Convenience constructor with an empty {@link VirtualShaderOverlay}.
     *
     * @param target compilation output format
     * @param profile target profile name
     * @param capabilities explicit compiler capability atoms
     * @param defines preprocessor macro definitions
     * @param matrixLayout default matrix memory layout
     * @param optimizationLevel compiler optimization level
     */
    public ShaderCompileOptions(
            ShaderTarget target,
            String profile,
            List<String> capabilities,
            Map<String, String> defines,
            ShaderMatrixLayout matrixLayout,
            ShaderOptLevel optimizationLevel) {
        this(
                target,
                profile,
                capabilities,
                defines,
                matrixLayout,
                optimizationLevel,
                VirtualShaderOverlay.empty());
    }

    /**
     * Creates default VoxelC SPIR-V 1.5 compute compilation options with column-major matrices,
     * {@link ShaderOptLevel#HIGH}, and required subgroup and 64-bit atomic capabilities.
     *
     * @param defines preprocessor macro overrides
     * @return immutable SPIR-V 1.5 compile options
     */
    public static ShaderCompileOptions spirv15(Map<String, String> defines) {
        return spirv15(defines, VirtualShaderOverlay.empty());
    }

    /**
     * Creates default VoxelC SPIR-V 1.5 compute compilation options with a virtual file overlay.
     *
     * @param defines preprocessor macro overrides
     * @param overlay virtual shader overlay
     * @return immutable SPIR-V 1.5 compile options
     */
    public static ShaderCompileOptions spirv15(
            Map<String, String> defines, VirtualShaderOverlay overlay) {
        return new ShaderCompileOptions(
                ShaderTarget.SPIRV,
                PROFILE_SPIRV_1_5,
                DEFAULT_SPIRV_CAPABILITIES,
                defines,
                ShaderMatrixLayout.COLUMN_MAJOR,
                ShaderOptLevel.HIGH,
                overlay);
    }

    /**
     * Creates default VoxelC SPIR-V 1.5 compute compilation options with no extra macro overrides.
     *
     * @return immutable SPIR-V 1.5 compile options
     */
    public static ShaderCompileOptions spirv15() {
        return spirv15(Map.of(), VirtualShaderOverlay.empty());
    }

    /**
     * Creates default GLSL 460 compilation options for graphics resolve passes.
     *
     * @param defines preprocessor macro overrides
     * @return immutable GLSL 460 compile options
     */
    public static ShaderCompileOptions glsl460(Map<String, String> defines) {
        return new ShaderCompileOptions(
                ShaderTarget.GLSL,
                PROFILE_GLSL_460,
                List.of(),
                defines,
                ShaderMatrixLayout.COLUMN_MAJOR,
                ShaderOptLevel.HIGH,
                VirtualShaderOverlay.empty());
    }

    /**
     * Creates PTX compilation options for NVIDIA virtual assembly output.
     *
     * @param defines preprocessor macro overrides
     * @param overlay virtual shader overlay
     * @return immutable PTX compile options
     */
    public static ShaderCompileOptions ptx(
            Map<String, String> defines, VirtualShaderOverlay overlay) {
        return new ShaderCompileOptions(
                ShaderTarget.PTX,
                PROFILE_PTX,
                List.of(),
                defines,
                ShaderMatrixLayout.COLUMN_MAJOR,
                ShaderOptLevel.HIGH,
                overlay);
    }

    /**
     * Returns a copy of these options with the given virtual shader overlay.
     *
     * @param newOverlay virtual overlay to attach
     * @return updated options
     */
    public ShaderCompileOptions withOverlay(VirtualShaderOverlay newOverlay) {
        return new ShaderCompileOptions(
                target,
                profile,
                capabilities,
                defines,
                matrixLayout,
                optimizationLevel,
                newOverlay);
    }
}
