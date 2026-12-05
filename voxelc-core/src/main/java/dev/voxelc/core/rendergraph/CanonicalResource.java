package dev.voxelc.core.rendergraph;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.VisBuffer64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.lwjgl.vulkan.VK10;

/**
 * The 17 canonical RenderGraph resources defined in Spec Section 3.5.
 */
public enum CanonicalResource {
    VIS_BUFFER("vis_buffer", ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    TILE_LIGHT_LIST("tile_light_list", ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    HIZ_PYRAMID("hiz_pyramid", ResourceKind.IMAGE, VK10.VK_FORMAT_R32_SFLOAT, true, true, false),
    GBUFFER_ALBEDO("gbuffer_albedo", ResourceKind.IMAGE, VK10.VK_FORMAT_R8G8B8A8_UNORM, false, false, false),
    GBUFFER_NORMAL("gbuffer_normal", ResourceKind.IMAGE, VK10.VK_FORMAT_A2B10G10R10_UNORM_PACK32, false, false, false),
    GBUFFER_LIGHT("gbuffer_light", ResourceKind.IMAGE, VK10.VK_FORMAT_R8G8_UNORM, false, false, false),
    GBUFFER_MATERIAL("gbuffer_material", ResourceKind.IMAGE, VK10.VK_FORMAT_R32_UINT, false, false, false),
    SCENE_COLOR("scene_color", ResourceKind.IMAGE, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, false, false, false),
    SCENE_DEPTH("scene_depth", ResourceKind.IMAGE, VK10.VK_FORMAT_R32_SFLOAT, false, false, false),
    CUSTOM_COLORTEX0("custom_colortex0", ResourceKind.IMAGE, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, false, false, true),
    CUSTOM_COLORTEX1("custom_colortex1", ResourceKind.IMAGE, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, false, false, true),
    CUSTOM_COLORTEX2("custom_colortex2", ResourceKind.IMAGE, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, false, false, true),
    CUSTOM_COLORTEX3("custom_colortex3", ResourceKind.IMAGE, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, false, false, true),
    CUSTOM_COLORTEX4("custom_colortex4", ResourceKind.IMAGE, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, false, false, true),
    CUSTOM_COLORTEX5("custom_colortex5", ResourceKind.IMAGE, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, false, false, true),
    CUSTOM_COLORTEX6("custom_colortex6", ResourceKind.IMAGE, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, false, false, true),
    CUSTOM_COLORTEX7("custom_colortex7", ResourceKind.IMAGE, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, false, false, true);

    /** Number of canonical resources defined by the specification. */
    public static final int CANONICAL_COUNT = 17;
    private static final long VIS_BUFFER_SUBBLOCK_PIXELS = 1024L;
    private static final long LIGHTS_PER_TILE = 64L;
    private static final long LIGHT_INDEX_BYTES = 4L;

    private static final Map<String, CanonicalResource> BY_NAME;

    static {
        Map<String, CanonicalResource> map = new LinkedHashMap<>();
        for (CanonicalResource resource : values()) {
            map.put(resource.resourceName, resource);
        }
        BY_NAME = Collections.unmodifiableMap(map);
    }

    /**
     * Backing GPU resource type.
     */
    public enum ResourceKind {
        BUFFER,
        IMAGE
    }

    private final String resourceName;
    private final ResourceKind kind;
    private final int defaultFormat;
    private final boolean mipmapped;
    private final boolean persistent;
    private final boolean formatOverridable;

    CanonicalResource(
            String resourceName,
            ResourceKind kind,
            int defaultFormat,
            boolean mipmapped,
            boolean persistent,
            boolean formatOverridable
    ) {
        this.resourceName = resourceName;
        this.kind = kind;
        this.defaultFormat = defaultFormat;
        this.mipmapped = mipmapped;
        this.persistent = persistent;
        this.formatOverridable = formatOverridable;
    }

    /**
     * Returns the canonical resource identifier (e.g. {@code "vis_buffer"}).
     *
     * @return canonical name
     */
    public String resourceName() {
        return resourceName;
    }

    /**
     * Returns whether this resource is a GPU buffer or image.
     *
     * @return resource kind
     */
    public ResourceKind kind() {
        return kind;
    }

    /**
     * Returns the default Vulkan {@code VkFormat} (or {@code VK_FORMAT_UNDEFINED} for buffers).
     *
     * @return default Vulkan format
     */
    public int defaultFormat() {
        return defaultFormat;
    }

    /**
     * Returns whether this image allocates a full mip chain.
     *
     * @return {@code true} if mipmapped
     */
    public boolean mipmapped() {
        return mipmapped;
    }

    /**
     * Returns whether contents persist across frames (e.g. {@code hiz_pyramid}).
     *
     * @return {@code true} if persistent across frames
     */
    public boolean persistent() {
        return persistent;
    }

    /**
     * Returns whether Shader Packs may override the image format of this resource.
     *
     * @return {@code true} for {@code custom_colortex0..7}
     */
    public boolean formatOverridable() {
        return formatOverridable;
    }

    /**
     * Computes the exact byte size of this resource for the given viewport dimensions.
     *
     * @param width  viewport width in pixels ({@code > 0})
     * @param height viewport height in pixels ({@code > 0})
     * @return byte size for buffer resources, or {@code 0L} for image resources
     */
    public long computeByteSize(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Viewport must be positive, got " + width + "x" + height);
        }
        return switch (this) {
            case VIS_BUFFER -> (long) FrameUniformsLayout.tileCount(width)
                    * FrameUniformsLayout.tileCount(height)
                    * VIS_BUFFER_SUBBLOCK_PIXELS
                    * VisBuffer64.BYTE_SIZE;
            case TILE_LIGHT_LIST -> (long) FrameUniformsLayout.tileCount(width)
                    * FrameUniformsLayout.tileCount(height)
                    * LIGHTS_PER_TILE
                    * LIGHT_INDEX_BYTES;
            default -> 0L;
        };
    }

    /**
     * Creates a concrete {@link ResourceSpec} for this canonical resource at the given viewport dimensions.
     *
     * @param width  viewport width in pixels
     * @param height viewport height in pixels
     * @return concrete resource spec with default format
     */
    public ResourceSpec toSpec(int width, int height) {
        return new ResourceSpec(
                resourceName,
                kind,
                defaultFormat,
                mipmapped,
                persistent,
                computeByteSize(width, height)
        );
    }

    /**
     * Creates a concrete {@link ResourceSpec} with a format override (only valid for format-overridable resources).
     *
     * @param width          viewport width in pixels
     * @param height         viewport height in pixels
     * @param formatOverride Vulkan format override
     * @return concrete resource spec
     * @throws IllegalArgumentException if this resource is not format-overridable
     */
    public ResourceSpec toSpecWithFormat(int width, int height, int formatOverride) {
        if (!formatOverridable) {
            throw new IllegalArgumentException(
                    "Canonical resource " + resourceName + " does not allow format overrides"
            );
        }
        return new ResourceSpec(
                resourceName,
                kind,
                formatOverride,
                mipmapped,
                persistent,
                computeByteSize(width, height)
        );
    }

    /**
     * Looks up a canonical resource by its exact canonical name.
     *
     * @param name canonical resource name
     * @return matching resource, or empty if unrecognized
     */
    public static Optional<CanonicalResource> fromName(String name) {
        Objects.requireNonNull(name, "name");
        return Optional.ofNullable(BY_NAME.get(name));
    }

    /**
     * Returns an unmodifiable map of all 17 canonical resources keyed by name.
     *
     * @return canonical resource map
     */
    public static Map<String, CanonicalResource> allByName() {
        return BY_NAME;
    }
}
