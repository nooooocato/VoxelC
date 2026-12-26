package dev.voxelc.core.rendergraph;

import dev.voxelc.core.rendergraph.resource.ResourceKind;
import dev.voxelc.core.rendergraph.resource.ResourceSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Unwired Shader Pack custom-target reservation slot managing live GPU handles for compiled
 * RenderGraph resources (e.g. {@code custom_colortex0..7}), keying validity strictly on {@code
 * (width, height, format, mipmapped, byteSize)} and retiring replaced handles via a {@link
 * DeferredCloseQueue}.
 *
 * <p>Engine-default World/Hand resources are owned directly by {@code ViewportResourceSet}; this
 * registry is intentionally preserved without live engine wiring until Shader Pack custom targets
 * are activated (see {@code conductor/architecture-paradigms.md} Section 5).
 */
public final class RenderResourceRegistry implements AutoCloseable {

    /** Validity key for a managed GPU resource handle (Spec Section 5.2.3). */
    public record ResourceKey(
            int width, int height, int format, boolean mipmapped, long byteSize) {}

    /** Allocated GPU resource handle paired with its specification and mip level count. */
    public record AllocatedHandle(
            String name,
            ResourceKind kind,
            long handle,
            long view,
            int mipLevels,
            ResourceKey key) {
        public AllocatedHandle {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(key, "key");
        }
    }

    /** Backend allocator interface decoupled from live Vulkan devices for GPU-free testing. */
    public interface ResourceAllocator {
        AllocatedHandle allocate(ResourceSpec spec, ResourceKey key);

        void destroy(AllocatedHandle handle);
    }

    private final ResourceAllocator allocator;
    private final DeferredCloseQueue<AutoCloseable> retiredQueue;
    private final Map<String, AllocatedHandle> liveHandles = new LinkedHashMap<>();

    /** Creates a registry with immediate destruction ({@code framesInFlight = 0}). */
    public RenderResourceRegistry(ResourceAllocator allocator) {
        this(allocator, 0);
    }

    /**
     * Creates a registry retiring old handles after {@code framesInFlight} frames (typically 3).
     */
    public RenderResourceRegistry(ResourceAllocator allocator, int framesInFlight) {
        this.allocator = Objects.requireNonNull(allocator, "allocator");
        this.retiredQueue = new DeferredCloseQueue<>(framesInFlight);
    }

    /** Synchronizes allocated GPU resources using immediate retirement ({@code frameIndex = 0}). */
    public boolean sync(RenderGraph.CompiledRenderGraph graph, int width, int height) {
        return sync(graph, width, height, 0L);
    }

    /**
     * Synchronizes allocated GPU resources with {@code graph} at viewport {@code width x height},
     * draining expired handles and deferring destroyed/reallocated handles at {@code frameIndex}.
     */
    public boolean sync(
            RenderGraph.CompiledRenderGraph graph, int width, int height, long frameIndex) {
        Objects.requireNonNull(graph, "graph");
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Viewport must be positive, got " + width + "x" + height);
        }
        retiredQueue.drainExpired(frameIndex);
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
                retireHandle(removed, frameIndex);
                changed = true;
            }
        }

        for (String resName : graph.liveResources()) {
            ResourceSpec spec = graph.resourceSpecs().get(resName);
            if (spec == null) {
                throw new IllegalStateException(
                        "Missing ResourceSpec for live resource: " + resName);
            }
            ResourceKey expectedKey =
                    new ResourceKey(
                            width, height, spec.format(), spec.mipmapped(), spec.byteSize());
            AllocatedHandle existing = liveHandles.get(resName);
            if (existing != null && existing.key().equals(expectedKey)) {
                continue;
            }
            if (existing != null) {
                retireHandle(existing, frameIndex);
            }
            AllocatedHandle allocated = allocator.allocate(spec, expectedKey);
            liveHandles.put(resName, Objects.requireNonNull(allocated, "allocated"));
            changed = true;
        }
        retiredQueue.drainExpired(frameIndex);
        return changed;
    }

    private void retireHandle(AllocatedHandle handle, long frameIndex) {
        retiredQueue.retire(() -> allocator.destroy(handle), frameIndex);
    }

    /** Looks up the currently live handle for a resource name. */
    public Optional<AllocatedHandle> get(String resourceName) {
        Objects.requireNonNull(resourceName, "resourceName");
        return Optional.ofNullable(liveHandles.get(resourceName));
    }

    /** Returns an unmodifiable view of all currently allocated handles. */
    public Map<String, AllocatedHandle> liveHandles() {
        return Collections.unmodifiableMap(liveHandles);
    }

    /** Creates a {@link Sync2BarrierEmitter.HandleResolver} backed by this registry. */
    public Sync2BarrierEmitter.HandleResolver asHandleResolver() {
        return new Sync2BarrierEmitter.HandleResolver() {
            @Override
            public long bufferHandle(String resourceName) {
                AllocatedHandle handle = requireHandle(resourceName);
                if (handle.kind() != ResourceKind.BUFFER) {
                    throw new IllegalArgumentException(
                            "Resource " + resourceName + " is not a buffer");
                }
                return handle.handle();
            }

            @Override
            public long imageHandle(String resourceName) {
                AllocatedHandle handle = requireHandle(resourceName);
                if (handle.kind() != ResourceKind.IMAGE) {
                    throw new IllegalArgumentException(
                            "Resource " + resourceName + " is not an image");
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
                    throw new IllegalStateException(
                            "Resource not allocated in registry: " + resourceName);
                }
                return handle;
            }
        };
    }

    /** Destroys all live and deferred-retired resources. */
    @Override
    public void close() {
        for (AllocatedHandle handle : liveHandles.values()) {
            allocator.destroy(handle);
        }
        liveHandles.clear();
        retiredQueue.close();
    }
}
