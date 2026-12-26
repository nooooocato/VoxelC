package dev.voxelc.adapter.render;

import dev.voxelc.api.DebugViewMode;

/**
 * Explicit frame rendering ownership state for {@link ClientFramePipeline}, collapsing scattered
 * takeover, diff-compare, pause, and Vanilla compile short-circuit booleans into one deterministic
 * state machine.
 */
public enum RenderOwnership {
    /** Vanilla owns world rendering (VoxelC mode {@code OFF} or Vulkan backend inactive). */
    VANILLA,
    /** VoxelC is enabled and warming up pipelines/initial sections before first takeover frame. */
    BOOTSTRAP,
    /** VoxelC owns world terrain rendering and short-circuits Vanilla section compilation. */
    TAKEOVER,
    /**
     * Both Vanilla and VoxelC render concurrently ({@code F10} Diff View or non-suppressing
     * overlay).
     */
    DIFF,
    /** Window iconified or pipeline closed; world rendering paused. */
    PAUSED;

    /**
     * Returns {@code true} iff Vanilla section compilation should be short-circuited in this state.
     */
    public boolean shortCircuitsVanillaCompile() {
        return this == TAKEOVER;
    }

    /**
     * Returns {@code true} iff VoxelC is actively rendering (bootstrap, takeover, or diff/overlay).
     */
    public boolean isVoxelCActive() {
        return this == BOOTSTRAP || this == TAKEOVER || this == DIFF;
    }

    /** Resolves the authoritative ownership state from current pipeline inputs. */
    public static RenderOwnership resolve(
            DebugViewMode activeMode,
            boolean backendActive,
            boolean vanillaSuppressionEffective,
            boolean diffCompare,
            boolean terrainReadyForTakeover,
            boolean windowIconified,
            boolean closed) {
        if (closed || windowIconified) {
            return PAUSED;
        }
        if (activeMode == null || !activeMode.isEnabled() || !backendActive) {
            return VANILLA;
        }
        if (diffCompare || !vanillaSuppressionEffective) {
            return DIFF;
        }
        return terrainReadyForTakeover ? TAKEOVER : BOOTSTRAP;
    }
}
