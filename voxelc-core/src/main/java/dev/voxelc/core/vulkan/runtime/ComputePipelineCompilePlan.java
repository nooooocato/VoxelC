package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.PipelineCompileConfig;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Single source of truth for resolving compute shader compilation configuration across both the
 * live client runtime and {@code HeadlessVulkanGpuSmokeTest}.
 *
 * <p>Clamps {@link BackendProfile} against live hardware capabilities ({@code samplerFilterMinmax}
 * and {@code fastHalfSupported}), constructs the Tier A compute macro map, and derives Tier B
 * {@link SpecializationConstants}.
 *
 * @param backendProfile clamped live-supported {@link BackendProfile}
 * @param computeMacros Tier A Slang preprocessor macros
 * @param specializationConstants Tier B Vulkan specialization constants
 * @param supportsWave32 whether the target device supports Wave32 subgroup fast-path
 * @param hasPackedDp4a whether the target device supports hardware 4x8-bit packed DP4A
 */
public record ComputePipelineCompilePlan(
        BackendProfile backendProfile,
        Map<String, String> computeMacros,
        SpecializationConstants specializationConstants,
        boolean supportsWave32,
        boolean hasPackedDp4a) {

    public ComputePipelineCompilePlan {
        Objects.requireNonNull(backendProfile, "backendProfile");
        computeMacros = computeMacros == null ? Map.of() : Map.copyOf(computeMacros);
        specializationConstants =
                specializationConstants != null
                        ? specializationConstants
                        : SpecializationConstants.DEFAULT;
    }

    public ComputePipelineCompilePlan(
            BackendProfile backendProfile,
            Map<String, String> computeMacros,
            SpecializationConstants specializationConstants) {
        this(
                backendProfile,
                computeMacros,
                specializationConstants,
                backendProfile != null && backendProfile.usesWave32FastPath(),
                false);
    }

    /**
     * Clamps {@code requested} against {@code samplerFilterMinmax}, allowing {@code fastHalf} when
     * already requested by {@code requested}.
     */
    public static BackendProfile clampProfile(
            BackendProfile requested, boolean samplerFilterMinmax) {
        return clampProfile(requested, samplerFilterMinmax, true);
    }

    /**
     * Clamps {@code requested} against live {@code samplerFilterMinmax} and {@code
     * fastHalfSupported} capability gates.
     *
     * @param requested requested profile (nullable -> {@link BackendProfile#BASELINE_SSBO})
     * @param samplerFilterMinmax whether the active Vulkan device supports {@code
     *     samplerFilterMinmax}
     * @param fastHalfSupported whether {@code shaderFloat16 && profile.fastHalfEnabled()} is true
     * @return safe live {@link BackendProfile}
     */
    public static BackendProfile clampProfile(
            BackendProfile requested, boolean samplerFilterMinmax, boolean fastHalfSupported) {
        if (requested == null) {
            return BackendProfile.BASELINE_SSBO;
        }
        if (requested.usesSamplerFilterMinmax() && !samplerFilterMinmax) {
            return BackendProfile.BASELINE_SSBO;
        }
        if (requested.usesFastHalf() && !fastHalfSupported) {
            return BackendProfile.IMR_SSBO_MINMAX;
        }
        return requested;
    }

    /**
     * Builds the Tier A compute preprocessor macro map from {@code hw}.
     *
     * @param hw resolved hardware snapshot (nullable -> {@link HardwareSnapshot#UNKNOWN})
     * @return immutable macro map
     */
    public static Map<String, String> buildComputeMacros(HardwareSnapshot hw) {
        HardwareSnapshot resolved = hw != null ? hw : HardwareSnapshot.UNKNOWN;
        int heavyTileChunkQuads =
                resolved.heavyTileChunkQuads() > 0 ? resolved.heavyTileChunkQuads() : 256;
        int cutoutCompactCap = heavyTileChunkQuads > 256 ? 512 : 256;
        int rasterBatchSize = resolved.rasterBatchSize() > 0 ? resolved.rasterBatchSize() : 8;
        int translucentBatchSize =
                resolved.translucentBatchSize() > 0 ? resolved.translucentBatchSize() : 4;

        Map<String, String> macros = new LinkedHashMap<>(3);
        macros.put("RASTER_BATCH_SIZE", Integer.toString(rasterBatchSize));
        macros.put("TRANSLUCENT_BATCH_SIZE", Integer.toString(translucentBatchSize));
        macros.put("CUTOUT_COMPACT_CAP", Integer.toString(cutoutCompactCap));
        return Collections.unmodifiableMap(macros);
    }

    /**
     * Resolves a full {@link ComputePipelineCompilePlan} using {@code hw.samplerFilterMinmax()}.
     */
    public static ComputePipelineCompilePlan resolve(
            HardwareSnapshot hw,
            BackendProfile requestedProfile,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights,
            boolean enableDiagCounters) {
        boolean samplerFilterMinmax = hw != null && hw.samplerFilterMinmax();
        boolean supportsWave32 =
                hw == null || hw == HardwareSnapshot.UNKNOWN || hw.subgroupSize() == 32;
        boolean hasPackedDp4a = hw != null && hw.hasPackedDp4a();
        return resolve(
                hw,
                requestedProfile,
                samplerFilterMinmax,
                true,
                supportsWave32,
                hasPackedDp4a,
                enableCutoutAlphaMask,
                enableTileLights,
                enableDiagCounters);
    }

    /**
     * Resolves a full {@link ComputePipelineCompilePlan} with explicit {@code samplerFilterMinmax}
     * capability flag.
     */
    public static ComputePipelineCompilePlan resolve(
            HardwareSnapshot hw,
            BackendProfile requestedProfile,
            boolean samplerFilterMinmax,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights,
            boolean enableDiagCounters) {
        boolean supportsWave32 =
                hw == null || hw == HardwareSnapshot.UNKNOWN || hw.subgroupSize() == 32;
        boolean hasPackedDp4a = hw != null && hw.hasPackedDp4a();
        return resolve(
                hw,
                requestedProfile,
                samplerFilterMinmax,
                true,
                supportsWave32,
                hasPackedDp4a,
                enableCutoutAlphaMask,
                enableTileLights,
                enableDiagCounters);
    }

    /**
     * Resolves a full {@link ComputePipelineCompilePlan} with all explicit hardware capability
     * flags.
     */
    public static ComputePipelineCompilePlan resolve(
            HardwareSnapshot hw,
            BackendProfile requestedProfile,
            boolean samplerFilterMinmax,
            boolean fastHalfSupported,
            boolean supportsWave32,
            boolean hasPackedDp4a,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights,
            boolean enableDiagCounters) {
        BackendProfile effectiveProfile =
                clampProfile(requestedProfile, samplerFilterMinmax, fastHalfSupported);
        Map<String, String> macros = buildComputeMacros(hw);
        SpecializationConstants spec =
                SpecializationConstants.fromHardware(hw)
                        .enableTileLights(enableTileLights)
                        .enableDiagCounters(enableDiagCounters)
                        .build();
        return new ComputePipelineCompilePlan(
                effectiveProfile, macros, spec, supportsWave32, hasPackedDp4a);
    }

    /** Returns a copy of this plan with {@code kEnableDiagCounters} toggled. */
    public ComputePipelineCompilePlan withDiagCounters(boolean enableDiagCounters) {
        if (specializationConstants.enableDiagCounters() == enableDiagCounters) {
            return this;
        }
        SpecializationConstants updatedSpec =
                specializationConstants.toBuilder().enableDiagCounters(enableDiagCounters).build();
        return new ComputePipelineCompilePlan(
                backendProfile, computeMacros, updatedSpec, supportsWave32, hasPackedDp4a);
    }

    /** Returns a copy of this plan with {@code kEnableTierATextures} toggled. */
    public ComputePipelineCompilePlan withTierATextures(boolean enableTierATextures) {
        if (specializationConstants.enableTierATextures() == enableTierATextures) {
            return this;
        }
        SpecializationConstants updatedSpec =
                specializationConstants.toBuilder()
                        .enableTierATextures(enableTierATextures)
                        .build();
        return new ComputePipelineCompilePlan(
                backendProfile, computeMacros, updatedSpec, supportsWave32, hasPackedDp4a);
    }

    /** Merges global compute macros with per-pass {@link ComputePassId#compileMacros()}. */
    public Map<String, String> macrosForPass(ComputePassId pass) {
        Objects.requireNonNull(pass, "pass");
        if (pass.compileMacros().isEmpty()) {
            return computeMacros;
        }
        Map<String, String> merged = new HashMap<>(computeMacros);
        merged.putAll(pass.compileMacros());
        return Map.copyOf(merged);
    }

    /**
     * Generates the virtual Slang {@code common/backend_config.slang} overlay for {@link
     * #backendProfile()}.
     */
    public VirtualShaderOverlay backendOverlay() {
        return BackendConfigGenerator.generateOverlay(
                backendProfile, supportsWave32, hasPackedDp4a);
    }

    /**
     * Converts this plan into an immutable {@link PipelineCompileConfig} for {@code voxelc-api}
     * diagnostics.
     */
    public PipelineCompileConfig toApiConfig() {
        return new PipelineCompileConfig(
                backendProfile.name(), computeMacros, specializationConstants.toMetadataMap());
    }
}
