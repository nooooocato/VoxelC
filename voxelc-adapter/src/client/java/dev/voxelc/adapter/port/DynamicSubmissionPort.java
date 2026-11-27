package dev.voxelc.adapter.port;

/**
 * Adapter port consolidating dynamic entity, block entity, first-person hand, and particle
 * submission Mixin hooks (Spec Section 3.7 & 4.3).
 */
public interface DynamicSubmissionPort {

    /** Dynamic submission categories with independent volatile A/B toggles (Spec 4.3). */
    enum Category {
        ENTITY,
        BLOCK_ENTITY,
        FIRST_PERSON_HAND,
        PARTICLE
    }

    /**
     * Returns whether interception is currently enabled for {@code category} within the active
     * 3D world rendering window.
     *
     * @param category dynamic submission category
     * @return {@code true} if submissions should be intercepted
     */
    boolean shouldIntercept(Category category);

    /**
     * Wraps a submission collector delegate during 3D world rendering, returning the untouched
     * delegate outside the 3D world window or when {@code category} is disabled.
     *
     * @param category dynamic submission category
     * @param delegate original vanilla collector
     * @param <T>      collector type
     * @return wrapped collector or untouched {@code delegate}
     */
    <T> T interceptCollector(Category category, T delegate);
}
