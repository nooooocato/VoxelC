package dev.voxelc.core.rendergraph;

import dev.voxelc.api.RenderStageId;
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
 */
public record RenderPassSpec(
        String id,
        RenderStageId stage,
        HookPoint hookPoint,
        int priority,
        boolean defaultPass,
        boolean hasSideEffect,
        DispatchRule dispatchRule,
        List<ResourceUsage> usages
) {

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
