package dev.voxelc.core.rendergraph;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Manages live GPU handles for compiled RenderGraph resources, keying handle validity strictly on
 * {@code (width, height, format, mipmapped, byteSize)} so viewport resizes or Shader Pack format
 * overrides always trigger clean reallocation (Spec Section 5.2.3).
 */
public final class RenderResourceRegistry implements AutoCloseable {

    /**
     * Validity key for a managed GPU resource handle (Spec Section 5.2.3).
     *
     * @param width     viewport width in pixels
     * @param height    viewport height in pixels
     * @param format    Vulkan {@code VkFormat}
     * @param mipmapped whether full mip chain is allocated
     * @param byteSize  buffer byte size ({@code 0L} for images)
     */
    public record ResourceKey(int width, int height, int format, boolean mipmapped, long byteSize) {
    }

    /**
     * Allocated GPU resource handle paired with its specification and mip level count.
     *
     * @param name      resource name
     * @param kind      buffer or image kind
     * @param handle    native Vulkan handle ({@code VkBuffer} or {@code VkImage})
     * @param view      native {@code VkImageView} handle ({@code 0L} for buffers)
     * @param mipLevels mip level count ({@code 1} for buffers or non-mipmapped images)
     * @param key       validity key under which this handle was allocated
     */
    public record AllocatedHandle(
            String name,
            CanonicalResource.ResourceKind kind,
            long handle,
            long view,
            int mipLevels,
            ResourceKey key
    ) {
        public AllocatedHandle {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(key, "key");
        }
    }

    /**
     * Backend allocator interface decoupled from live Vulkan devices for GPU-free testing.
     */
    public interface ResourceAllocator {
        /**
         * Allocates a GPU buffer or image matching {@code spec} and {@code key}.
         *
         * @param spec resource specification
         * @param key  allocation key
         * @return newly allocated handle
         */
        AllocatedHandle allocate(ResourceSpec spec, ResourceKey key);

        /**
         * Destroys a previously allocated GPU handle.
         *
         * @param handle handle to destroy
         */
        void destroy(AllocatedHandle handle);
    }

    private final ResourceAllocator allocator;
    private final Map<String, AllocatedHandle> liveHandles = new LinkedHashMap<>();

    /**
     * Creates a registry backed by the given {@link ResourceAllocator}.
     *
     * @param allocator resource allocator backend
     */
    public RenderResourceRegistry(ResourceAllocator allocator) {
        this.allocator = Objects.requireNonNull(allocator, "allocator");
    }

    /**
     * Synchronizes allocated GPU resources with {@code graph} at viewport {@code width x height}.
     * Destroys handles no longer in {@code liveResources} and reallocates any handle whose
     * {@link ResourceKey} changed (e.g. resize or Shader Pack format override).
     *
     * @param graph  compiled RenderGraph
     * @param width  viewport width in pixels ({@code > 0})
     * @param height viewport height in pixels ({@code > 0})
     * @return {@code true} if any resource was allocated, reallocated, or destroyed
     */
    public boolean sync(RenderGraph.CompiledRenderGraph graph, int width, int height) {
        Objects.requireNonNull(graph, "graph");
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Viewport must be positive, got " + width + "x" + height);
        }

        boolean changed = false;

        List<String> staleNames = new ArrayList<>();
        for (String existingName : liveHandles.keySet()) {
            if (!graph.liveResources().contains(existingName)) {
                staleNames.add(existingName);
            }
        }
        for (String staleName : staleNames) {
            AllocatedHandle removed = liveHandles.remove(staleName);
            if (removed != null) {
                allocator.destroy(removed);
                changed = true;
            }
        }

        for (String resName : graph.liveResources()) {
            ResourceSpec spec = graph.resourceSpecs().get(resName);
            if (spec == null) {
                throw new IllegalStateException("Missing ResourceSpec for live resource: " + resName);
            }
            ResourceKey expectedKey = new ResourceKey(
                    width,
                    height,
                    spec.format(),
                    spec.mipmapped(),
                    spec.byteSize()
            );
            AllocatedHandle existing = liveHandles.get(resName);
            if (existing != null && existing.key().equals(expectedKey)) {
                continue;
            }
            if (existing != null) {
                allocator.destroy(existing);
            }
            AllocatedHandle allocated = allocator.allocate(spec, expectedKey);
            liveHandles.put(resName, Objects.requireNonNull(allocated, "allocated"));
            changed = true;
        }

        return changed;
    }

    /**
     * Looks up the currently live handle for a resource name.
     *
     * @param resourceName logical resource name
     * @return live handle, or empty if not allocated
     */
    public Optional<AllocatedHandle> get(String resourceName) {
        Objects.requireNonNull(resourceName, "resourceName");
        return Optional.ofNullable(liveHandles.get(resourceName));
    }

    /**
     * Returns an unmodifiable view of all currently allocated handles.
     *
     * @return map of resource name to allocated handle
     */
    public Map<String, AllocatedHandle> liveHandles() {
        return Collections.unmodifiableMap(liveHandles);
    }

    /**
     * Creates a {@link Sync2BarrierEmitter.HandleResolver} backed by this registry.
     *
     * @return handle resolver
     */
    public Sync2BarrierEmitter.HandleResolver asHandleResolver() {
        return new Sync2BarrierEmitter.HandleResolver() {
            @Override
            public long bufferHandle(String resourceName) {
                AllocatedHandle handle = requireHandle(resourceName);
                if (handle.kind() != CanonicalResource.ResourceKind.BUFFER) {
                    throw new IllegalArgumentException("Resource " + resourceName + " is not a buffer");
                }
                return handle.handle();
            }

            @Override
            public long imageHandle(String resourceName) {
                AllocatedHandle handle = requireHandle(resourceName);
                if (handle.kind() != CanonicalResource.ResourceKind.IMAGE) {
                    throw new IllegalArgumentException("Resource " + resourceName + " is not an image");
                }
                return handle.handle();
            }

            @Override
            public int imageMipLevels(String resourceName) {
                return requireHandle(resourceName).mipLevels();
            }

            private AllocatedHandle requireHandle(String resourceName) {
                AllocatedHandle handle = liveHandles.get(resourceName);
                if (handle == null) {
                    throw new IllegalStateException("Resource not allocated in registry: " + resourceName);
                }
                return handle;
            }
        };
    }

    /**
     * Destroys all currently allocated resources.
     */
    @Override
    public void close() {
        for (AllocatedHandle handle : liveHandles.values()) {
            allocator.destroy(handle);
        }
        liveHandles.clear();
    }
}
