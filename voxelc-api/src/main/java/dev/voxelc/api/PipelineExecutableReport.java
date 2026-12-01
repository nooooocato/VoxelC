package dev.voxelc.api;

import java.util.List;
import java.util.Objects;

/**
 * Immutable report for a single compiled Vulkan pipeline executable captured via
 * {@code VK_KHR_pipeline_executable_properties}.
 *
 * @param passName                logical pass name (e.g. {@code "raster_larrabee"})
 * @param executableName          driver-reported executable name
 * @param stages                  shader stage mask description (e.g. {@code "COMPUTE"})
 * @param subgroupSize            compiled subgroup size reported by the driver
 * @param statistics              driver-reported statistics (VGPRs, SGPRs, spill, shared mem)
 * @param internalRepresentations driver-reported ISA/IR dumps
 */
public record PipelineExecutableReport(
        String passName,
        String executableName,
        String stages,
        int subgroupSize,
        List<ExecutableStatistic> statistics,
        List<InternalRepresentation> internalRepresentations
) {
    public PipelineExecutableReport {
        passName = Objects.requireNonNullElse(passName, "");
        executableName = Objects.requireNonNullElse(executableName, "");
        stages = Objects.requireNonNullElse(stages, "");
        statistics = List.copyOf(Objects.requireNonNullElse(statistics, List.of()));
        internalRepresentations = List.copyOf(Objects.requireNonNullElse(internalRepresentations, List.of()));
    }
}
