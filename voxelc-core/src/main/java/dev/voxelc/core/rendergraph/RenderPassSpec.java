package dev.voxelc.core.rendergraph;

import dev.voxelc.api.RenderStageId;
import dev.voxelc.core.telemetry.VulkanTimestampProfiler;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.util.List;
import java.util.Objects;

/**
 * Immutable specification of a RenderGraph pass.
 *
 * @param id            globally unique pass identifier
 * @param stage         target {@link RenderStageId}
 * @param hookPoint     ordering hook ({@link HookPoint#BEFORE}, {@link HookPoint#REPLACE}, {@link HookPoint#AFTER})
 * @param priority      deterministic ordering priority
 * @param defaultPass   {@code true} for engine-default passes; {@code false} for Shader Pack hook passes
 * @param hasSideEffect whether this pass anchors backward liveness pruning
 * @param dispatchRule  dispatch geometry rule
 * @param usages        declared resource reads and writes (may contain duplicate resource entries to be coalesced)
 * @param computePassId optional backing {@link ComputePassId} ({@code null} for transfer or custom passes)
 * @param timestampPass optional {@link VulkanTimestampProfiler.Pass} to bracket this pass ({@code null} if unmeasured)
 */
public record RenderPassSpec(
        String id,
        RenderStageId stage,
        HookPoint hookPoint,
        int priority,
        boolean defaultPass,
        boolean hasSideEffect,
        DispatchRule dispatchRule,
        List<ResourceUsage> usages,
        ComputePassId computePassId,
        VulkanTimestampProfiler.Pass timestampPass
) {

    /**
     * Backward-compatible 8-argument constructor for synthetic or custom passes without a bound
     * {@link ComputePassId} or {@link VulkanTimestampProfiler.Pass}.
     */
    public RenderPassSpec(
            String id,
            RenderStageId stage,
            HookPoint hookPoint,
            int priority,
            boolean defaultPass,
            boolean hasSideEffect,
            DispatchRule dispatchRule,
            List<ResourceUsage> usages
    ) {
        this(id, stage, hookPoint, priority, defaultPass, hasSideEffect, dispatchRule, usages, null, null);
    }

    public RenderPassSpec {
        Objects.requireNonNull(id, "id");
        if (id.isBlank()) {
            throw new IllegalArgumentException("Pass id must not be blank");
        }
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(hookPoint, "hookPoint");
        Objects.requireNonNull(dispatchRule, "dispatchRule");
        usages = List.copyOf(Objects.requireNonNull(usages, "usages"));
    }

    /**
     * Returns all resource usages that perform a read (including {@link ResourceAccessMode#READ_WRITE_STORAGE}).
     *
     * @return list of read usages
     */
    public List<ResourceUsage> readUsages() {
        return usages.stream().filter(u -> u.accessMode().isRead()).toList();
    }

    /**
     * Returns all resource usages that perform a write (including {@link ResourceAccessMode#READ_WRITE_STORAGE}).
     *
     * @return list of write usages
     */
    public List<ResourceUsage> writeUsages() {
        return usages.stream().filter(u -> u.accessMode().isWrite()).toList();
    }
}
