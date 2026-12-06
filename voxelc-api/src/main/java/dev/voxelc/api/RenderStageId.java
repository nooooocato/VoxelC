package dev.voxelc.api;

/**
 * Ordered RenderGraph execution stages shared between {@code voxelc-core} and Shader Pack hooks.
 */
public enum RenderStageId {
    PREPARE(true),
    SHADOW(true),
    GEOMETRY_SETUP_BIN(true),
    LARRABEE_VBUFFER(true),
    HIZ_PHASE2(true),
    GBUFFER_RESOLVE(true),
    DEFERRED_LIGHTING(true),
    TRANSLUCENT(true),
    POST_PROCESS(true),
    PRESENT_RESOLVE(false);

    private final boolean compute;

    RenderStageId(boolean compute) {
        this.compute = compute;
    }

    /**
     * Returns the zero-based canonical execution order index of this stage.
     *
     * @return order index in {@code [0, 9]}
     */
    public int orderIndex() {
        return ordinal();
    }

    /**
     * Returns whether this stage executes compute passes.
     *
     * @return {@code true} for compute stages
     */
    public boolean isCompute() {
        return compute;
    }

    /**
     * Returns whether this stage executes a graphics pipeline pass.
     *
     * @return {@code true} for graphics stages
     */
    public boolean isGraphics() {
        return !compute;
    }
}
