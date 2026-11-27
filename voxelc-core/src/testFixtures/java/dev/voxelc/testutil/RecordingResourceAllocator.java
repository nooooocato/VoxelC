package dev.voxelc.testutil;

import dev.voxelc.core.rendergraph.CanonicalResource;
import dev.voxelc.core.rendergraph.RenderResourceRegistry;
import dev.voxelc.core.rendergraph.ResourceSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Shared GPU-free {@link RenderResourceRegistry.ResourceAllocator} test double that records every
 * allocation and destruction event with deterministic synthetic Vulkan handles.
 */
public final class RecordingResourceAllocator implements RenderResourceRegistry.ResourceAllocator {

    /**
     * Recorded allocation event.
     *
     * @param spec   resource specification
     * @param key    validity key
     * @param handle allocated handle
     */
    public record AllocationEvent(
            ResourceSpec spec,
            RenderResourceRegistry.ResourceKey key,
            RenderResourceRegistry.AllocatedHandle handle
    ) {
    }

    private long nextHandle = 1000L;
    private final List<AllocationEvent> allocations = new ArrayList<>();
    private final List<RenderResourceRegistry.AllocatedHandle> destructions = new ArrayList<>();

    @Override
    public RenderResourceRegistry.AllocatedHandle allocate(
            ResourceSpec spec,
            RenderResourceRegistry.ResourceKey key
    ) {
        long handle = nextHandle++;
        long view = spec.kind() == CanonicalResource.ResourceKind.IMAGE ? nextHandle++ : 0L;
        int mipLevels = spec.mipmapped() ? computeMipLevels(key.width(), key.height()) : 1;
        RenderResourceRegistry.AllocatedHandle allocated = new RenderResourceRegistry.AllocatedHandle(
                spec.name(),
                spec.kind(),
                handle,
                view,
                mipLevels,
                key
        );
        allocations.add(new AllocationEvent(spec, key, allocated));
        return allocated;
    }

    @Override
    public void destroy(RenderResourceRegistry.AllocatedHandle handle) {
        destructions.add(handle);
    }

    /**
     * Returns all recorded allocation events in chronological order.
     *
     * @return unmodifiable list of allocations
     */
    public List<AllocationEvent> allocations() {
        return Collections.unmodifiableList(allocations);
    }

    /**
     * Returns all recorded destruction events in chronological order.
     *
     * @return unmodifiable list of destroyed handles
     */
    public List<RenderResourceRegistry.AllocatedHandle> destructions() {
        return Collections.unmodifiableList(destructions);
    }

    /**
     * Returns the number of allocations recorded for a specific resource name.
     *
     * @param resourceName resource name
     * @return allocation count
     */
    public long allocationCountFor(String resourceName) {
        return allocations.stream().filter(e -> e.spec().name().equals(resourceName)).count();
    }

    /**
     * Returns the number of destructions recorded for a specific resource name.
     *
     * @param resourceName resource name
     * @return destruction count
     */
    public long destructionCountFor(String resourceName) {
        return destructions.stream().filter(h -> h.name().equals(resourceName)).count();
    }

    /**
     * Clears all recorded events without resetting the monotonic handle counter.
     */
    public void clearEvents() {
        allocations.clear();
        destructions.clear();
    }

    private static int computeMipLevels(int width, int height) {
        int maxDim = Math.max(1, Math.max(width, height));
        return 32 - Integer.numberOfLeadingZeros(maxDim);
    }
}
