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
 * Single source of truth for resolving compute shader compilation configuration across both the live
 * client runtime and {@code HeadlessVulkanGpuSmokeTest}.
 *
 * <p>Clamps {@link BackendProfile} to SSBO-supported live profiles, enforces {@code samplerFilterMinmax}
 * capability guards, constructs the Tier A compute macro map, and derives Tier B
 * {@link SpecializationConstants}.
 *
 * @param backendProfile          clamped live-supported {@link BackendProfile}
 * @param computeMacros           Tier A Slang preprocessor macros
 * @param specializationConstants Tier B Vulkan specialization constants
 */
public record ComputePipelineCompilePlan(
        BackendProfile backendProfile,
        Map<String, String> computeMacros,
        SpecializationConstants specializationConstants
) {

    public ComputePipelineCompilePlan {
        Objects.requireNonNull(backendProfile, "backendProfile");
        computeMacros = computeMacros == null ? Map.of() : Map.copyOf(computeMacros);
        specializationConstants = specializationConstants != null
                ? specializationConstants
                : SpecializationConstants.DEFAULT;
    }

    /**
     * Clamps {@code requested} to live SSBO-backed profiles and guards {@code samplerFilterMinmax}
     * usage when the device does not support hardware MIN/MAX sampler reduction.
     *
     * @param requested           requested profile (nullable -> {@link BackendProfile#BASELINE_SSBO})
     * @param samplerFilterMinmax whether the active Vulkan device supports {@code samplerFilterMinmax}
     * @return safe live {@link BackendProfile}
     */
    public static BackendProfile clampProfile(BackendProfile requested, boolean samplerFilterMinmax) {
        if (requested == null) {
            return BackendProfile.BASELINE_SSBO;
        }
        BackendProfile ssboClamped = requested.usesImage64VisBuffer()
                ? BackendProfile.IMR_SSBO_MINMAX
                : requested;
        if (ssboClamped.usesSamplerFilterMinmax() && !samplerFilterMinmax) {
            return BackendProfile.BASELINE_SSBO;
        }
        return ssboClamped;
    }

    /**
     * Builds the Tier A compute preprocessor macro map from {@code hw} and {@code useSharedInt64Atomics}.
     *
     * @param hw                    resolved hardware snapshot (nullable -> {@link HardwareSnapshot#UNKNOWN})
     * @param useSharedInt64Atomics whether {@code shaderSharedInt64Atomics} is enabled
     * @return immutable macro map
     */
    public static Map<String, String> buildComputeMacros(
            HardwareSnapshot hw,
            boolean useSharedInt64Atomics
    ) {
        HardwareSnapshot resolved = hw != null ? hw : HardwareSnapshot.UNKNOWN;
        int heavyTileChunkQuads = resolved.heavyTileChunkQuads() > 0 ? resolved.heavyTileChunkQuads() : 256;
        int cutoutCompactCap = heavyTileChunkQuads > 256 ? 512 : 256;
        int rasterBatchSize = resolved.rasterBatchSize() > 0 ? resolved.rasterBatchSize() : 8;
        int translucentBatchSize = resolved.translucentBatchSize() > 0 ? resolved.translucentBatchSize() : 4;

        Map<String, String> macros = new LinkedHashMap<>(4);
        macros.put("RASTER_BATCH_SIZE", Integer.toString(rasterBatchSize));
        macros.put("TRANSLUCENT_BATCH_SIZE", Integer.toString(translucentBatchSize));
        macros.put("CUTOUT_COMPACT_CAP", Integer.toString(cutoutCompactCap));
        macros.put("USE_SHARED_INT64_ATOMICS", useSharedInt64Atomics ? "1" : "0");
        return Collections.unmodifiableMap(macros);
    }

    /**
     * Resolves a full {@link ComputePipelineCompilePlan} using {@code hw.samplerFilterMinmax()}.
     */
    public static ComputePipelineCompilePlan resolve(
            HardwareSnapshot hw,
            BackendProfile requestedProfile,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights,
            boolean enableDiagCounters
    ) {
        boolean samplerFilterMinmax = hw != null && hw.samplerFilterMinmax();
        return resolve(
                hw,
                requestedProfile,
                samplerFilterMinmax,
                useSharedInt64Atomics,
                enableCutoutAlphaMask,
                enableTileLights,
                enableDiagCounters
        );
    }

    /**
     * Resolves a full {@link ComputePipelineCompilePlan} with explicit {@code samplerFilterMinmax}
     * override/capability flag.
     */
    public static ComputePipelineCompilePlan resolve(
            HardwareSnapshot hw,
            BackendProfile requestedProfile,
            boolean samplerFilterMinmax,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights,
            boolean enableDiagCounters
    ) {
        BackendProfile effectiveProfile = clampProfile(requestedProfile, samplerFilterMinmax);
        Map<String, String> macros = buildComputeMacros(hw, useSharedInt64Atomics);
        SpecializationConstants spec = SpecializationConstants.from(
                hw, enableCutoutAlphaMask, enableTileLights, enableDiagCounters);
        return new ComputePipelineCompilePlan(effectiveProfile, macros, spec);
    }

    /**
     * Returns a copy of this plan with {@code kEnableDiagCounters} toggled.
     *
     * @param enableDiagCounters whether hot-loop diagnostic counters are enabled
     * @return updated plan sharing the same {@link BackendProfile} and Tier A macros
     */
    public ComputePipelineCompilePlan withDiagCounters(boolean enableDiagCounters) {
        if (specializationConstants.enableDiagCounters() == enableDiagCounters) {
            return this;
        }
        SpecializationConstants updatedSpec = new SpecializationConstants(
                specializationConstants.heavyTileChunkQuads(),
                specializationConstants.enableCutoutAlphaMask(),
                specializationConstants.enableTileLights(),
                enableDiagCounters,
                specializationConstants.enableTierATextures(),
                specializationConstants.enableStaticBindless());
        return new ComputePipelineCompilePlan(backendProfile, computeMacros, updatedSpec);
    }

    /**
     * Merges global compute macros with per-pass {@link ComputePassId#compileMacros()}.
     *
     * @param pass target compute pass
     * @return immutable merged macro map for {@code pass}
     */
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
     * Generates the virtual Slang {@code common/backend_config.slang} overlay for {@link #backendProfile()}.
     *
     * @return virtual shader overlay
     */
    public VirtualShaderOverlay backendOverlay() {
        return BackendConfigGenerator.generateOverlay(backendProfile);
    }

    /**
     * Converts this plan into an immutable {@link PipelineCompileConfig} for {@code voxelc-api} diagnostics.
     *
     * @return API compile config snapshot
     */
    public PipelineCompileConfig toApiConfig() {
        return new PipelineCompileConfig(
                backendProfile.name(),
                computeMacros,
                specializationConstants.toMetadataMap());
    }
}
