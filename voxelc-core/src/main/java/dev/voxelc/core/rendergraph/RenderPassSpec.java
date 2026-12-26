package dev.voxelc.core.rendergraph;

import dev.voxelc.api.GpuPassId;
import dev.voxelc.api.RenderStageId;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.util.List;
import java.util.Objects;

/**
 * Immutable declarative specification of a RenderGraph pass, including its execution primitive,
 * runtime skip predicate, push-constant binding, and GPU timestamp brackets.
 *
 * @param id globally unique pass identifier
 * @param stage target {@link RenderStageId}
 * @param hookPoint ordering hook ({@link HookPoint#BEFORE}, {@link HookPoint#REPLACE}, {@link
 *     HookPoint#AFTER})
 * @param priority deterministic ordering priority
 * @param defaultPass {@code true} for engine-default passes; {@code false} for Shader Pack hook
 *     passes
 * @param hasSideEffect whether this pass anchors backward liveness pruning
 * @param dispatchRule dispatch geometry rule
 * @param usages declared resource reads and writes (coalesced before barrier planning/execution)
 * @param executionKind low-level executor primitive ({@link ExecutionKind#COMPUTE}, {@link
 *     ExecutionKind#PRE_TRANSFER}, {@link ExecutionKind#PHASE2_TRANSFER})
 * @param condition zero-allocation runtime execution predicate (defaults to {@link
 *     PassCondition#ALWAYS})
 * @param pushConstantBinding declarative push-constant payload selector (defaults to {@link
 *     PushConstantBinding#NONE})
 * @param computePassId optional backing {@link ComputePassId} ({@code null} for transfer or custom
 *     passes)
 * @param timestampPass optional single-pass {@link GpuPassId} timestamp bracket ({@code null} if
 *     unmeasured)
 * @param groupTimestampPass optional multi-pass span {@link GpuPassId} timestamp bracket ({@code
 *     null} if none)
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
        ExecutionKind executionKind,
        PassCondition condition,
        PushConstantBinding pushConstantBinding,
        ComputePassId computePassId,
        GpuPassId timestampPass,
        GpuPassId groupTimestampPass) {

    /** Executor dispatch primitive for a RenderGraph pass. */
    public enum ExecutionKind {
        COMPUTE,
        PRE_TRANSFER,
        PHASE2_TRANSFER
    }

    /** Push-constant binding strategy for compute passes. */
    public enum PushConstantBinding {
        NONE(-1),
        DYNAMIC_QUADS(-1),
        HIZ_STAGE_A(0),
        HIZ_STAGE_B(1);

        private final int hiZStage;

        PushConstantBinding(int hiZStage) {
            this.hiZStage = hiZStage;
        }

        /**
         * @return Hi-Z merged SPD stage index ({@code 0} or {@code 1}), or {@code -1} if not a Hi-Z
         *     pass.
         */
        public int hiZStage() {
            return hiZStage;
        }
    }

    /** Zero-allocation runtime execution predicate evaluated by {@link RenderGraphExecutor}. */
    @FunctionalInterface
    public interface PassCondition {
        /** Predicate that always executes the pass. */
        PassCondition ALWAYS = (_, _) -> true;

        boolean shouldExecute(RenderGraphExecutor.ExecutionParams params, boolean isHand);
    }

    /**
     * Convenience 8-argument constructor for synthetic or custom passes without explicit execution
     * overrides, compute pipeline, or timestamp brackets.
     */
    public RenderPassSpec(
            String id,
            RenderStageId stage,
            HookPoint hookPoint,
            int priority,
            boolean defaultPass,
            boolean hasSideEffect,
            DispatchRule dispatchRule,
            List<ResourceUsage> usages) {
        this(
                id,
                stage,
                hookPoint,
                priority,
                defaultPass,
                hasSideEffect,
                dispatchRule,
                usages,
                ExecutionKind.COMPUTE,
                PassCondition.ALWAYS,
                PushConstantBinding.NONE,
                null,
                null,
                null);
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
        Objects.requireNonNull(executionKind, "executionKind");
        condition = condition != null ? condition : PassCondition.ALWAYS;
        pushConstantBinding =
                pushConstantBinding != null ? pushConstantBinding : PushConstantBinding.NONE;
    }

    /** Returns all resource usages that perform a read (including {@code READ_WRITE_STORAGE}). */
    public List<ResourceUsage> readUsages() {
        return usages.stream().filter(u -> u.accessMode().isRead()).toList();
    }

    /** Returns all resource usages that perform a write (including {@code READ_WRITE_STORAGE}). */
    public List<ResourceUsage> writeUsages() {
        return usages.stream().filter(u -> u.accessMode().isWrite()).toList();
    }
}
