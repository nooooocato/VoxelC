package dev.voxelc.core.rendergraph;

/**
 * Cold-path pass-boundary callback invoked by {@link RenderGraphExecutor} only when a frame
 * capture session is actively armed. Remains {@code null} on steady-state frames for strict
 * zero-allocation execution.
 */
@FunctionalInterface
public interface PassBoundaryCaptureHook {

    /**
     * Invoked at the start ({@code begin == true}) or completion ({@code begin == false}) of a
     * RenderGraph pass or {@code "present_transition"}.
     *
     * @param passId  canonical RenderGraph pass identifier
     * @param begin   {@code true} before pass barriers/dispatch, {@code false} after pass dispatch
     * @param isHand  {@code true} during {@link RenderGraphExecutor#executeHand}
     * @param tracker live {@link RuntimeResourceStateTracker} owning exact image layouts and stages
     * @param sink    active {@link RenderGraphCommandSink} for Sync2 barrier emission
     */
    void onPassBoundary(
            String passId,
            boolean begin,
            boolean isHand,
            RuntimeResourceStateTracker tracker,
            RenderGraphCommandSink sink
    );
}
