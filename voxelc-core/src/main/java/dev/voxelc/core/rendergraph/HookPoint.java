package dev.voxelc.core.rendergraph;

import dev.voxelc.api.ShaderPackHookDescriptor;
import java.util.Objects;

/**
 * Ordering hook point for a {@link RenderPassSpec} within a {@link dev.voxelc.api.RenderStageId}.
 */
public enum HookPoint {
    BEFORE,
    REPLACE,
    AFTER;

    /**
     * Converts a public API {@link ShaderPackHookDescriptor.HookPoint} to its core counterpart.
     *
     * @param hookPoint API hook point
     * @return corresponding core {@link HookPoint}
     */
    public static HookPoint fromApi(ShaderPackHookDescriptor.HookPoint hookPoint) {
        Objects.requireNonNull(hookPoint, "hookPoint");
        return switch (hookPoint) {
            case BEFORE -> BEFORE;
            case REPLACE -> REPLACE;
            case AFTER -> AFTER;
        };
    }
}
