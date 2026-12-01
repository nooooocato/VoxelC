package dev.voxelc.api;

import java.util.Objects;

/**
 * Immutable driver-reported pipeline executable statistic from {@code VK_KHR_pipeline_executable_properties}.
 *
 * @param name        statistic name (e.g. {@code "SGPRs"}, {@code "VGPRs"}, {@code "Spill bytes"})
 * @param description human-readable description from the Vulkan driver
 * @param format      value format ({@code "BOOL32"}, {@code "INT64"}, {@code "UINT64"}, {@code "FLOAT64"})
 * @param value       formatted statistic value
 */
public record ExecutableStatistic(
        String name,
        String description,
        String format,
        String value
) {
    public ExecutableStatistic {
        name = Objects.requireNonNullElse(name, "");
        description = Objects.requireNonNullElse(description, "");
        format = Objects.requireNonNullElse(format, "");
        value = Objects.requireNonNullElse(value, "");
    }
}
