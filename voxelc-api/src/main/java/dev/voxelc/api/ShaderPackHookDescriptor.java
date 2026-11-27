package dev.voxelc.api;

import java.util.List;
import java.util.Objects;

/**
 * Immutable descriptor for a Shader Pack pass attached to a RenderGraph stage.
 *
 * @param passId         globally unique pass identifier within a shader pack
 * @param stage          target RenderGraph stage
 * @param hookPoint      ordering hook relative to the stage's default passes
 * @param priority       deterministic tie-break priority (ascending for BEFORE/AFTER; highest wins for REPLACE)
 * @param shaderResource classpath or pack-relative Slang shader resource path
 * @param entryPoint     Slang compute/graphics entry point function name
 * @param hasSideEffect  whether this pass anchors backward liveness pruning
 * @param reads          canonical resource names read by this pass
 * @param writes         canonical resource names written by this pass
 */
public record ShaderPackHookDescriptor(
        String passId,
        RenderStageId stage,
        HookPoint hookPoint,
        int priority,
        String shaderResource,
        String entryPoint,
        boolean hasSideEffect,
        List<String> reads,
        List<String> writes
) {

    /**
     * Attachment point of a shader pack pass within a {@link RenderStageId}.
     */
    public enum HookPoint {
        BEFORE,
        REPLACE,
        AFTER
    }

    public ShaderPackHookDescriptor {
        passId = requireNonBlank(passId, "passId");
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(hookPoint, "hookPoint");
        shaderResource = requireNonBlank(shaderResource, "shaderResource");
        entryPoint = requireNonBlank(entryPoint, "entryPoint");
        reads = List.copyOf(Objects.requireNonNull(reads, "reads"));
        writes = List.copyOf(Objects.requireNonNull(writes, "writes"));
    }

    private static String requireNonBlank(String value, String fieldName) {
        Objects.requireNonNull(value, fieldName);
        if (value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value;
    }
}
