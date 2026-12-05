package dev.voxelc.core.rendergraph;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.vulkan.runtime.ViewportSizing;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;

/**
 * Complete ordinal-indexed catalog of live engine RenderGraph resources (intermediate compute buffers,
 * persistent {@link ArenaPoolId} pools, per-frame uniforms, and external/imported images).
 *
 * <p>Ordinals index directly into {@link RuntimeResourceStateTracker}'s flat primitive state arrays
 * for zero-allocation steady-state execution.
 */
public enum EngineGraphResource {
    // Viewport intermediate compute buffers
    VIS_BUFFER("vis_buffer", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    TILE_COUNTS("tileCounts", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    TILE_OFFSETS("tileOffsets", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    TILE_CURSORS("tileCursors", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    TILE_TOTAL_COUNTS("tileTotalCounts", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    TILE_QUAD_INDICES("tileQuadIndices", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    ACTIVE_TILE_WORK_LIST("activeTileWorkList", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    RASTER_QUADS("rasterQuads", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    QUAD_TILE_RECTS("quadTileRects", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    SETUP_COUNT_BUF("setupCountBuf", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    INDIRECT_ARGS("indirectArgs", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    OCCLUDED_LIST("occludedList", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    OCCLUDED_QUADS("occludedQuads", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),
    DIAG_COUNTERS("diagCounters", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, false),

    // Per-frame / external SSBOs
    U_FRAME("uFrame", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, true),
    U_SHADING("uShading", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, true),
    U_SKY_CLOUD("uSkyCloud", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, true),
    SECTION_ORDER("sectionOrder", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),
    DYNAMIC_GENERAL_QUADS("dynamicGeneralQuads", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, false, true),

    // Persistent ArenaPoolId buffers
    QUADS("quads", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),
    STATIC_GENERAL_QUADS("staticGeneralQuads", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),
    STATIC_GENERAL_LOD_SIDECARS("staticGeneralLodSidecars", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),
    SECTION_METAS("sectionMetas", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),
    OCCUPANCY_BITMAPS("occupancyBitmaps", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),
    LIGHT_GRID_WORDS("lightGridWords", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),
    BIOME_PALETTES("biomePalettes", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),
    MATERIALS("materials", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),
    MATERIAL_VARIANTS("materialVariants", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),
    CUTOUT_ALPHA_MASKS("cutoutAlphaMasks", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),
    DYNAMIC_ANIM_FRAMES("dynamicAnimFrames", CanonicalResource.ResourceKind.BUFFER, VK10.VK_FORMAT_UNDEFINED, false, true, true),

    // Images (persistent Hi-Z pyramid + external/imported targets & samplers)
    HIZ_PYRAMID("hiz_pyramid", CanonicalResource.ResourceKind.IMAGE, VK10.VK_FORMAT_R32_SFLOAT, true, true, false),
    CLOUD_LAYER("uCloudLayer", CanonicalResource.ResourceKind.IMAGE, VK10.VK_FORMAT_R32G32_UINT, false, false, false),
    OUT_COLOR("uOutColor", CanonicalResource.ResourceKind.IMAGE, VK10.VK_FORMAT_R8G8B8A8_UNORM, false, false, true),
    OUT_DEPTH("uOutDepth", CanonicalResource.ResourceKind.IMAGE, VK10.VK_FORMAT_R32_SFLOAT, false, false, true),
    BLOCK_ATLAS("uBlockAtlas", CanonicalResource.ResourceKind.IMAGE, VK10.VK_FORMAT_R8G8B8A8_UNORM, true, true, true),
    LIGHTMAP("uLightmap", CanonicalResource.ResourceKind.IMAGE, VK10.VK_FORMAT_R8G8B8A8_UNORM, false, true, true);

    /** Total number of engine graph resources in the flat ordinal space. */
    public static final int COUNT = values().length;

    private static final Map<String, EngineGraphResource> BY_NAME = buildIndex();

    private final String resourceName;
    private final CanonicalResource.ResourceKind kind;
    private final int defaultFormat;
    private final boolean mipmapped;
    private final boolean persistent;
    private final boolean external;

    EngineGraphResource(
            String resourceName,
            CanonicalResource.ResourceKind kind,
            int defaultFormat,
            boolean mipmapped,
            boolean persistent,
            boolean external
    ) {
        this.resourceName = resourceName;
        this.kind = kind;
        this.defaultFormat = defaultFormat;
        this.mipmapped = mipmapped;
        this.persistent = persistent;
        this.external = external;
    }

    /** @return canonical resource name in {@link RenderGraph}. */
    public String resourceName() {
        return resourceName;
    }

    /** @return buffer or image kind. */
    public CanonicalResource.ResourceKind kind() {
        return kind;
    }

    /** @return default Vulkan format ({@code VK_FORMAT_UNDEFINED} for buffers). */
    public int defaultFormat() {
        return defaultFormat;
    }

    /** @return {@code true} for mipmapped images such as {@link #HIZ_PYRAMID}. */
    public boolean mipmapped() {
        return mipmapped;
    }

    /** @return {@code true} if state/contents survive across frames. */
    public boolean persistent() {
        return persistent;
    }

    /** @return {@code true} for external/imported buffers or images (uniforms, arenas, {@code ComputeOutputTarget}). */
    public boolean external() {
        return external;
    }

    /**
     * Resolves an {@link EngineGraphResource} from a RenderGraph resource name or Slang descriptor binding name.
     *
     * @param bindingName binding or canonical name
     * @return matching resource, or {@code null} if unrecognized
     */
    public static EngineGraphResource fromBindingName(String bindingName) {
        Objects.requireNonNull(bindingName, "bindingName");
        return BY_NAME.get(bindingName);
    }

    /**
     * Builds a concrete {@link ResourceSpec} from {@link ViewportSizing}.
     *
     * @param sizing viewport sizing
     * @return resource specification
     */
    public ResourceSpec toSpec(ViewportSizing sizing) {
        Objects.requireNonNull(sizing, "sizing");
        return new ResourceSpec(resourceName, kind, defaultFormat, mipmapped, persistent, computeByteSize(sizing));
    }

    /**
     * Builds a concrete {@link ResourceSpec} for {@code width x height} using default capacities.
     *
     * @param width  viewport width ({@code > 0})
     * @param height viewport height ({@code > 0})
     * @return resource specification
     */
    public ResourceSpec toSpec(int width, int height) {
        return toSpec(ViewportSizing.compute(width, height, 4096, 4096));
    }

    /**
     * Computes exact byte size under {@code sizing} ({@code 0L} for images or externally sized arena pools).
     *
     * @param sizing viewport sizing
     * @return byte size
     */
    public long computeByteSize(ViewportSizing sizing) {
        return switch (this) {
            case VIS_BUFFER -> sizing.visBufferBytes();
            case TILE_COUNTS -> sizing.tileCountsBytes();
            case TILE_OFFSETS -> sizing.tileOffsetsBytes();
            case TILE_CURSORS -> sizing.tileCursorsBytes();
            case TILE_TOTAL_COUNTS -> sizing.tileTotalCountsBytes();
            case TILE_QUAD_INDICES -> sizing.tileQuadIndicesBytes();
            case ACTIVE_TILE_WORK_LIST -> sizing.activeTileWorkListBytes();
            case RASTER_QUADS -> sizing.rasterQuadsBytes();
            case QUAD_TILE_RECTS -> sizing.quadTileRectsBytes();
            case SETUP_COUNT_BUF -> sizing.setupCountBufBytes();
            case INDIRECT_ARGS -> sizing.indirectDispatchArgsBytes();
            case OCCLUDED_LIST -> sizing.occludedSectionListBytes();
            case OCCLUDED_QUADS -> sizing.occludedQuadsBytes();
            case DIAG_COUNTERS -> sizing.diagCountersBytes();
            case U_FRAME -> FrameUniformsLayout.BYTE_SIZE;
            case U_SHADING -> ShadingUniformsLayout.BYTE_SIZE;
            case U_SKY_CLOUD -> SkyAndCloudUniformsLayout.BYTE_SIZE;
            case SECTION_ORDER -> sizing.sectionOrderBytes();
            default -> 0L;
        };
    }

    private static Map<String, EngineGraphResource> buildIndex() {
        Map<String, EngineGraphResource> map = new LinkedHashMap<>();
        for (EngineGraphResource res : values()) {
            map.put(res.resourceName, res);
        }
        map.put("visBuffer", VIS_BUFFER);
        map.put("hizPyramid", HIZ_PYRAMID);
        map.put("hiZSampler", HIZ_PYRAMID);
        map.put("srcMip", HIZ_PYRAMID);
        for (int i = 0; i <= 6; i++) {
            map.put("dstMip" + i, HIZ_PYRAMID);
        }
        map.put("g_SceneColor", OUT_COLOR);
        map.put("g_SceneDepth", OUT_DEPTH);
        map.put("g_CloudLayer", CLOUD_LAYER);
        map.put("g_Lightmap", LIGHTMAP);
        return Collections.unmodifiableMap(map);
    }
}
