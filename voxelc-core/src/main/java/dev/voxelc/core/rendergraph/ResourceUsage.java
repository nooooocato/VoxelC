package dev.voxelc.core.rendergraph;

import java.util.Objects;

/**
 * Declares how a single RenderGraph pass accesses a named resource.
 *
 * @param resourceName canonical or custom resource identifier
 * @param accessMode   access mode (read, write, read-write, sampled, transfer, attachment)
 */
public record ResourceUsage(String resourceName, ResourceAccessMode accessMode) {

    public ResourceUsage {
        Objects.requireNonNull(resourceName, "resourceName");
        if (resourceName.isBlank()) {
            throw new IllegalArgumentException("resourceName must not be blank");
        }
        Objects.requireNonNull(accessMode, "accessMode");
    }

    /**
     * Creates a {@link ResourceUsage} referencing a {@link CanonicalResource}.
     *
     * @param resource   canonical resource
     * @param accessMode access mode
     * @return resource usage
     */
    public static ResourceUsage of(CanonicalResource resource, ResourceAccessMode accessMode) {
        Objects.requireNonNull(resource, "resource");
        return new ResourceUsage(resource.resourceName(), accessMode);
    }
}
