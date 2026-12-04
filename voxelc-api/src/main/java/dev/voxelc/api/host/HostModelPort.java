package dev.voxelc.api.host;

/**
 * Pure JDK 25 host model, material, and dynamic geometry interception port.
 */
public interface HostModelPort {

    /** Dynamic Stream 2 submission categories with independent runtime A/B toggles. */
    enum DynamicCategory {
        ENTITY,
        BLOCK_ENTITY,
        FIRST_PERSON_HAND,
        PARTICLE
    }

    /**
     * Returns whether dynamic submission interception is currently active for {@code category}.
     *
     * @param category dynamic submission category
     * @return {@code true} when submissions should be intercepted
     */
    boolean shouldInterceptDynamic(DynamicCategory category);

    /**
     * Optionally wraps a host submission collector delegate for {@code category}, returning
     * {@code delegate} untouched when interception is inactive.
     *
     * @param category dynamic submission category
     * @param delegate original host collector
     * @param <T>      collector type
     * @return wrapped collector or untouched {@code delegate}
     */
    <T> T interceptDynamicCollector(DynamicCategory category, T delegate);

    /**
     * @return monotonic material registry version incremented when new materials are registered
     */
    default int materialTableVersion() {
        return 0;
    }

    /**
     * Notifies the model/material subsystem that client resources (atlases/models) were reloaded.
     */
    default void onResourceReload() {
    }
}
