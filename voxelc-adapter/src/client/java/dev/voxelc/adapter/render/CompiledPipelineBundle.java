package dev.voxelc.adapter.render;

import dev.voxelc.api.PipelineCompileConfig;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.SpecializationConstants;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import java.util.EnumMap;
import java.util.Map;

/**
 * Immutable bundle of all compiled VoxelC shaders produced by {@code ShaderPipelineManager}.
 *
 * @param computeSpirv SPIR-V 1.5 bytecode for all 11 {@link ComputePassId} passes
 * @param resolveVertGlsl GLSL 460 fullscreen resolve vertex shader
 * @param resolveFragNoDepthGlsl GLSL 460 debug resolve fragment shader (no depth write)
 * @param resolveFragDepthGlsl GLSL 460 shaded resolve fragment shader ({@code VOXELC_WRITE_DEPTH})
 * @param resolveFragDiffGlsl GLSL 460 vanilla-diff resolve fragment shader
 * @param compileElapsedMs total compilation wall time in milliseconds
 * @param backendProfile resolved {@link BackendProfile}
 * @param specializationConstants Tier B Vulkan specialization constants
 * @param compileConfig effective API compile configuration snapshot
 * @param prebuiltCompute optional background-built Vulkan compute pipelines
 */
public record CompiledPipelineBundle(
        EnumMap<ComputePassId, byte[]> computeSpirv,
        String resolveVertGlsl,
        String resolveFragNoDepthGlsl,
        String resolveFragDepthGlsl,
        String resolveFragDiffGlsl,
        long compileElapsedMs,
        BackendProfile backendProfile,
        SpecializationConstants specializationConstants,
        PipelineCompileConfig compileConfig,
        PrebuiltComputeHolder prebuiltCompute) {

    /**
     * Holds an optional background-built {@link VulkanComputePipelineSet} until claimed by the
     * render thread.
     */
    public static final class PrebuiltComputeHolder {
        private VulkanComputePipelineSet pipelines;
        private final long bindlessLayout;
        private final boolean subgroupSizeControlEnabled;
        private final int minSubgroupSize;
        private final int maxSubgroupSize;

        PrebuiltComputeHolder(
                VulkanComputePipelineSet pipelines,
                long bindlessLayout,
                boolean subgroupSizeControlEnabled,
                int minSubgroupSize,
                int maxSubgroupSize) {
            this.pipelines = pipelines;
            this.bindlessLayout = bindlessLayout;
            this.subgroupSizeControlEnabled = subgroupSizeControlEnabled;
            this.minSubgroupSize = minSubgroupSize;
            this.maxSubgroupSize = maxSubgroupSize;
        }

        synchronized VulkanComputePipelineSet takeIfMatches(
                long expectedBindlessLayout,
                boolean expectedSubgroupControl,
                int expectedMinSubgroup,
                int expectedMaxSubgroup) {
            if (pipelines == null) {
                return null;
            }
            if (bindlessLayout != expectedBindlessLayout
                    || subgroupSizeControlEnabled != expectedSubgroupControl
                    || minSubgroupSize != expectedMinSubgroup
                    || maxSubgroupSize != expectedMaxSubgroup) {
                return null;
            }
            VulkanComputePipelineSet claimed = pipelines;
            pipelines = null;
            return claimed;
        }

        synchronized void closeIfUnused() {
            if (pipelines != null) {
                pipelines.close();
                pipelines = null;
            }
        }
    }

    public CompiledPipelineBundle {
        backendProfile = backendProfile != null ? backendProfile : BackendProfile.BASELINE_SSBO;
        specializationConstants =
                specializationConstants != null
                        ? specializationConstants
                        : SpecializationConstants.DEFAULT;
        compileConfig =
                compileConfig != null
                        ? compileConfig
                        : new PipelineCompileConfig(
                                backendProfile.name(),
                                Map.of(),
                                specializationConstants.toMetadataMap());
    }

    public CompiledPipelineBundle(
            EnumMap<ComputePassId, byte[]> computeSpirv,
            String resolveVertGlsl,
            String resolveFragNoDepthGlsl,
            String resolveFragDepthGlsl,
            String resolveFragDiffGlsl,
            long compileElapsedMs,
            BackendProfile backendProfile,
            SpecializationConstants specializationConstants,
            PrebuiltComputeHolder prebuiltCompute) {
        this(
                computeSpirv,
                resolveVertGlsl,
                resolveFragNoDepthGlsl,
                resolveFragDepthGlsl,
                resolveFragDiffGlsl,
                compileElapsedMs,
                backendProfile,
                specializationConstants,
                null,
                prebuiltCompute);
    }

    public CompiledPipelineBundle(
            EnumMap<ComputePassId, byte[]> computeSpirv,
            String resolveVertGlsl,
            String resolveFragNoDepthGlsl,
            String resolveFragDepthGlsl,
            String resolveFragDiffGlsl,
            long compileElapsedMs,
            PrebuiltComputeHolder prebuiltCompute) {
        this(
                computeSpirv,
                resolveVertGlsl,
                resolveFragNoDepthGlsl,
                resolveFragDepthGlsl,
                resolveFragDiffGlsl,
                compileElapsedMs,
                BackendProfile.BASELINE_SSBO,
                SpecializationConstants.DEFAULT,
                null,
                prebuiltCompute);
    }

    public CompiledPipelineBundle(
            EnumMap<ComputePassId, byte[]> computeSpirv,
            String resolveVertGlsl,
            String resolveFragNoDepthGlsl,
            String resolveFragDepthGlsl,
            String resolveFragDiffGlsl,
            long compileElapsedMs) {
        this(
                computeSpirv,
                resolveVertGlsl,
                resolveFragNoDepthGlsl,
                resolveFragDepthGlsl,
                resolveFragDiffGlsl,
                compileElapsedMs,
                BackendProfile.BASELINE_SSBO,
                SpecializationConstants.DEFAULT,
                null,
                null);
    }

    public CompiledPipelineBundle(
            EnumMap<ComputePassId, byte[]> computeSpirv,
            String resolveVertGlsl,
            String resolveFragNoDepthGlsl,
            String resolveFragDepthGlsl,
            long compileElapsedMs) {
        this(
                computeSpirv,
                resolveVertGlsl,
                resolveFragNoDepthGlsl,
                resolveFragDepthGlsl,
                "",
                compileElapsedMs,
                BackendProfile.BASELINE_SSBO,
                SpecializationConstants.DEFAULT,
                null,
                null);
    }

    public static final CompiledPipelineBundle EMPTY =
            new CompiledPipelineBundle(
                    new EnumMap<>(ComputePassId.class),
                    "",
                    "",
                    "",
                    "",
                    0L,
                    BackendProfile.BASELINE_SSBO,
                    SpecializationConstants.DEFAULT,
                    PipelineCompileConfig.EMPTY,
                    null);

    public boolean isCompiled() {
        return computeSpirv.size() == ComputePassId.PASS_COUNT
                && !resolveVertGlsl.isEmpty()
                && !resolveFragNoDepthGlsl.isEmpty()
                && !resolveFragDepthGlsl.isEmpty();
    }

    CompiledPipelineBundle withPrebuiltCompute(PrebuiltComputeHolder holder) {
        return new CompiledPipelineBundle(
                computeSpirv,
                resolveVertGlsl,
                resolveFragNoDepthGlsl,
                resolveFragDepthGlsl,
                resolveFragDiffGlsl,
                compileElapsedMs,
                backendProfile,
                specializationConstants,
                compileConfig,
                holder);
    }

    VulkanComputePipelineSet takePrebuiltCompute(
            long bindlessLayout, boolean subgroupControl, int minSubgroup, int maxSubgroup) {
        return prebuiltCompute != null
                ? prebuiltCompute.takeIfMatches(
                        bindlessLayout, subgroupControl, minSubgroup, maxSubgroup)
                : null;
    }

    void closeUnusedPrebuilt() {
        if (prebuiltCompute != null) {
            prebuiltCompute.closeIfUnused();
        }
    }
}
