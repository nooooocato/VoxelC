package dev.voxelc.core.vulkan.compute;

import java.util.EnumMap;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Central registry holding an {@link EnumMap} of {@link ShaderReloadState} entries for all 11
 * {@link ComputePassId} compute passes (Spec Section 6.2).
 */
public final class ComputePipelineRegistry {

    /** Default number of frames in flight before retired pipelines are destroyed. */
    public static final int DEFAULT_RETIRE_DELAY_FRAMES = 3;

    private final EnumMap<ComputePassId, ShaderReloadState<ComputePipelineHandle>> states;
    private final Consumer<ComputePipelineHandle> destroyer;

    /**
     * Creates a new registry with the supplied pipeline destruction callback.
     *
     * @param destroyer callback invoked to release retired or closed {@link ComputePipelineHandle}s
     */
    public ComputePipelineRegistry(Consumer<ComputePipelineHandle> destroyer) {
        this.destroyer = Objects.requireNonNull(destroyer, "destroyer");
        this.states = new EnumMap<>(ComputePassId.class);
        for (ComputePassId passId : ComputePassId.values()) {
            states.put(passId, new ShaderReloadState<>());
        }
    }

    /**
     * Returns the {@link ShaderReloadState} for {@code passId}.
     *
     * @param passId compute pass identifier
     * @return reload state entry
     */
    public ShaderReloadState<ComputePipelineHandle> state(ComputePassId passId) {
        return states.get(Objects.requireNonNull(passId, "passId"));
    }

    /**
     * Returns the currently active pipeline handle for {@code passId}, if compiled and installed.
     *
     * @param passId compute pass identifier
     * @return active handle or empty
     */
    public Optional<ComputePipelineHandle> get(ComputePassId passId) {
        return state(passId).current();
    }

    /**
     * Returns the active pipeline handle for {@code passId}, throwing if not yet installed.
     *
     * @param passId compute pass identifier
     * @return active handle
     * @throws IllegalStateException if no pipeline is installed for {@code passId}
     */
    public ComputePipelineHandle require(ComputePassId passId) {
        return get(passId).orElseThrow(
                () -> new IllegalStateException("No active compute pipeline installed for " + passId)
        );
    }

    /**
     * Installs or atomically swaps the active pipeline for {@code handle.passId()}.
     *
     * @param handle            new compiled pipeline handle
     * @param currentFrame      current monotonic frame index
     * @param retireDelayFrames frames to wait before destroying the previous handle
     * @return previous handle, or {@code null} if none was installed
     */
    public ComputePipelineHandle install(
            ComputePipelineHandle handle,
            long currentFrame,
            int retireDelayFrames
    ) {
        Objects.requireNonNull(handle, "handle");
        return state(handle.passId()).swap(handle, currentFrame, retireDelayFrames);
    }

    /**
     * Installs or atomically swaps using {@link #DEFAULT_RETIRE_DELAY_FRAMES}.
     *
     * @param handle       new compiled pipeline handle
     * @param currentFrame current monotonic frame index
     * @return previous handle, or {@code null}
     */
    public ComputePipelineHandle install(ComputePipelineHandle handle, long currentFrame) {
        return install(handle, currentFrame, DEFAULT_RETIRE_DELAY_FRAMES);
    }

    /**
     * Returns whether all 11 {@link ComputePassId} passes currently have an active pipeline installed.
     *
     * @return {@code true} if all passes are ready
     */
    public boolean isComplete() {
        for (ShaderReloadState<ComputePipelineHandle> state : states.values()) {
            if (state.current().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Drains all retired handles across all passes whose retirement frame is {@code <= completedFrame}.
     *
     * @param completedFrame current monotonic frame index
     * @return total number of destroyed handles
     */
    public int drainRetired(long completedFrame) {
        int destroyed = 0;
        for (ShaderReloadState<ComputePipelineHandle> state : states.values()) {
            destroyed += state.drainRetired(completedFrame, destroyer);
        }
        return destroyed;
    }

    /**
     * Immediately destroys all active and pending retired handles across all passes.
     */
    public void destroyAll() {
        for (ShaderReloadState<ComputePipelineHandle> state : states.values()) {
            state.destroyAll(destroyer);
        }
    }
}
