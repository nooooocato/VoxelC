package dev.voxelc.core.rendergraph;

import java.util.Objects;

/**
 * Concrete allocation specification for a RenderGraph resource.
 *
 * @param name       unique resource name
 * @param kind       buffer or image kind
 * @param format     Vulkan {@code VkFormat} ({@code VK_FORMAT_UNDEFINED} for buffers)
 * @param mipmapped  whether a full mip chain is allocated (images only)
 * @param persistent whether resource contents survive across frames
 * @param byteSize   buffer byte size ({@code 0L} for images)
 */
public record ResourceSpec(
        String name,
        CanonicalResource.ResourceKind kind,
        int format,
        boolean mipmapped,
        boolean persistent,
        long byteSize
) {
    public ResourceSpec {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("Resource name must not be blank");
        }
        Objects.requireNonNull(kind, "kind");
        if (byteSize < 0L) {
            throw new IllegalArgumentException("byteSize must be >= 0, got " + byteSize);
        }
    }
}
