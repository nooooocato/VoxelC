package dev.voxelc.api;

import java.util.Map;

/**
 * Immutable snapshot of the resolved compute pipeline compile configuration ({@code
 * BackendProfile}, preprocessor macros, and Tier B specialization constants).
 *
 * @param backendProfile resolved {@code BackendProfile} name (e.g. {@code IMR_SSBO_MINMAX})
 * @param compileMacros effective Slang compute preprocessor macro map
 * @param specConstants effective Tier B {@code [[vk::constant_id]]} specialization constant map
 */
public record PipelineCompileConfig(
        String backendProfile,
        Map<String, String> compileMacros,
        Map<String, String> specConstants) {

    /** Empty fallback compile config before any compute pipelines are compiled. */
    public static final PipelineCompileConfig EMPTY =
            new PipelineCompileConfig("UNKNOWN", Map.of(), Map.of());

    public PipelineCompileConfig {
        backendProfile =
                (backendProfile == null || backendProfile.isBlank()) ? "UNKNOWN" : backendProfile;
        compileMacros = compileMacros == null ? Map.of() : Map.copyOf(compileMacros);
        specConstants = specConstants == null ? Map.of() : Map.copyOf(specConstants);
    }
}
