package dev.voxelc.core.rendergraph.resource;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;
import org.lwjgl.vulkan.VK10;

/**
 * Single declarative catalog of all live engine RenderGraph GPU resources (viewport compute SSBOs,
 * triple-buffered frame uniform/order rings, persistent {@link ArenaPoolId} pools, viewport images,
 * output targets, and global external samplers/buffers).
 *
 * <p>Ordinals index directly into {@code ViewportResourceSet}, {@code RuntimeResourceStateTracker},
 * and descriptor resolvers for zero-allocation steady-state execution. The 20 read-only Set 0
 * resources pre-assign canonical {@link #set0Binding()} indices {@code [0, 19]} for the 3-Set
 * descriptor architecture.
 */
public enum EngineGraphResource {

    // -------------------------------------------------------------------------
    // Viewport intermediate compute buffers (14 entries, Set 1 transient)
    // -------------------------------------------------------------------------
    VIS_BUFFER(
            "vis_buffer",
            "uVisBuffer",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::visBufferBytes,
            Flag.STORAGE_SSBO),
    TILE_COUNTS(
            "tileCounts",
            "uTileCounts",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::tileCountsBytes,
            Flag.STORAGE_SSBO),
    TILE_OFFSETS(
            "tileOffsets",
            "uTileOffsets",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::tileOffsetsBytes,
            Flag.STORAGE_SSBO),
    TILE_CURSORS(
            "tileCursors",
            "uTileCursors",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::tileCursorsBytes,
            Flag.STORAGE_SSBO),
    TILE_TOTAL_COUNTS(
            "tileTotalCounts",
            "uTileTotalCounts",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::tileTotalCountsBytes,
            Flag.STORAGE_SSBO),
    TILE_QUAD_INDICES(
            "tileQuadIndices",
            "uTileQuadIndices",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::tileQuadIndicesBytes,
            Flag.STORAGE_SSBO),
    ACTIVE_TILE_WORK_LIST(
            "activeTileWorkList",
            "uActiveTileWorkList",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::activeTileWorkListBytes,
            Flag.STORAGE_SSBO),
    TILE_META(
            "tileMeta",
            "uTileMeta",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::tileMetaBytes,
            Flag.STORAGE_SSBO),
    RASTER_QUADS(
            "rasterQuads",
            "uRasterQuads",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::rasterQuadsBytes,
            Flag.STORAGE_SSBO),
    QUAD_TILE_RECTS(
            "quadTileRects",
            "uQuadTileRects",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::quadTileRectsBytes,
            Flag.STORAGE_SSBO),
    SETUP_COUNT_BUF(
            "setupCountBuf",
            "uSetupCountBuf",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::setupCountBufBytes,
            Flag.TRANSFER_SRC_SSBO),
    INDIRECT_ARGS(
            "indirectArgs",
            "uIndirectArgs",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::indirectDispatchArgsBytes,
            Flag.INDIRECT_SSBO),
    OCCLUDED_LIST(
            "occludedList",
            "uOccludedList",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::occludedSectionListBytes,
            Flag.STORAGE_SSBO),
    OCCLUDED_QUADS(
            "occludedQuads",
            "uOccludedQuads",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::occludedQuadsBytes,
            Flag.STORAGE_SSBO),
    DIAG_COUNTERS(
            "diagCounters",
            "uDiagCounters",
            StorageClass.VIEWPORT_BUFFER,
            ViewportSizing::diagCountersBytes,
            Flag.TRANSFER_SRC_SSBO),

    // -------------------------------------------------------------------------
    // Triple-buffered per-frame rings (4 entries, Set 0 bindings 0..3)
    // -------------------------------------------------------------------------
    U_FRAME(
            "uFrame",
            "uFrame",
            StorageClass.FRAME_RING,
            false,
            true,
            0,
            _ -> FrameUniformsLayout.BYTE_SIZE,
            Flag.UNIFORM_AND_SSBO),
    U_SHADING(
            "uShading",
            "uShading",
            StorageClass.FRAME_RING,
            false,
            true,
            1,
            _ -> ShadingUniformsLayout.BYTE_SIZE,
            Flag.UNIFORM_AND_SSBO),
    U_SKY_CLOUD(
            "uSkyCloud",
            "uSkyCloud",
            StorageClass.FRAME_RING,
            false,
            false,
            2,
            _ -> SkyAndCloudUniformsLayout.BYTE_SIZE,
            Flag.UNIFORM_AND_SSBO),
    SECTION_ORDER(
            "sectionOrder",
            "uSectionOrder",
            StorageClass.FRAME_RING,
            true,
            false,
            3,
            ViewportSizing::sectionOrderBytes,
            Flag.STORAGE_SSBO),

    // -------------------------------------------------------------------------
    // Global external dynamic stream buffer (Set 0 binding 4)
    // -------------------------------------------------------------------------
    DYNAMIC_GENERAL_QUADS(
            "dynamicGeneralQuads",
            "uDynamicGeneralQuads",
            StorageClass.GLOBAL_EXTERNAL,
            ResourceKind.BUFFER,
            VK10.VK_FORMAT_UNDEFINED,
            false,
            false,
            true,
            4,
            null,
            null,
            0,
            null,
            false,
            false),

    // -------------------------------------------------------------------------
    // Persistent ArenaPoolId buffers (bindings 5..15)
    // Roadmap: 0..17 through P4 (9 = uMacroMaskWords, 14 = uMacroMaskHeaders),
    // 18..19 uClipmapVolume3D / uClipmapVolume3DMax (P5), 20 uTemporal (Stage 2).
    // -------------------------------------------------------------------------
    QUADS(ArenaPoolId.QUAD_DATA, "uQuads", 5),
    STATIC_GENERAL_QUADS(ArenaPoolId.STATIC_GENERAL_QUAD, "uStaticGeneralQuads", 6),
    SECTION_VISIBLE_BITS(
            "sectionVisibleBits",
            "uSectionVisibleBits",
            StorageClass.GLOBAL_EXTERNAL,
            ResourceKind.BUFFER,
            VK10.VK_FORMAT_UNDEFINED,
            false,
            true,
            true,
            7,
            null,
            null,
            Flag.TRANSFER_SRC_SSBO,
            null,
            false,
            false),
    SECTION_METAS(ArenaPoolId.SECTION_META, "uSectionMetas", 8),
    MACRO_MASK_WORDS(ArenaPoolId.MACRO_MASK_WORD, "uMacroMaskWords", 9),
    LIGHT_GRID_WORDS(ArenaPoolId.LIGHT_GRID, "uLightGridWords", 10),
    BIOME_PALETTES(ArenaPoolId.BIOME_PALETTE, "uBiomePalettes", 11),
    MATERIALS(ArenaPoolId.MATERIAL_TABLE, "uMaterials", 12),
    MATERIAL_VARIANTS(ArenaPoolId.MATERIAL_VARIANTS, "uMaterialVariants", 13),
    MACRO_MASK_HEADERS(ArenaPoolId.MACRO_MASK_HEADER, "uMacroMaskHeaders", 14),
    DYNAMIC_ANIM_FRAMES(ArenaPoolId.DYNAMIC_ANIM_FRAME, "uDynamicAnimFrames", 15),

    // -------------------------------------------------------------------------
    // Viewport images (Set 1 transient)
    // -------------------------------------------------------------------------
    HIZ_PYRAMID(
            "hiz_pyramid",
            "uHiZSampler",
            StorageClass.VIEWPORT_IMAGE,
            ResourceKind.IMAGE,
            VK10.VK_FORMAT_R32_SFLOAT,
            true,
            true,
            false,
            -1,
            null,
            null,
            0,
            ViewportSizing::hiZMipCount,
            true,
            true),
    CLOUD_LAYER(
            "uCloudLayer",
            "uCloudLayer",
            StorageClass.VIEWPORT_IMAGE,
            ResourceKind.IMAGE,
            VK10.VK_FORMAT_R32G32_UINT,
            false,
            false,
            false,
            -1,
            null,
            null,
            0,
            _ -> 1,
            false,
            true),

    // -------------------------------------------------------------------------
    // Output color/depth targets (Set 1 transient)
    // -------------------------------------------------------------------------
    OUT_COLOR(
            "uOutColor",
            "uOutColor",
            StorageClass.OUTPUT_TARGET,
            ResourceKind.IMAGE,
            VK10.VK_FORMAT_R8G8B8A8_UNORM,
            false,
            false,
            true,
            -1,
            null,
            null,
            0,
            _ -> 1,
            false,
            true),
    OUT_DEPTH(
            "uOutDepth",
            "uOutDepth",
            StorageClass.OUTPUT_TARGET,
            ResourceKind.IMAGE,
            VK10.VK_FORMAT_R32_SFLOAT,
            false,
            false,
            true,
            -1,
            null,
            null,
            0,
            _ -> 1,
            false,
            true),

    // -------------------------------------------------------------------------
    // Global external sampled images (Set 0 bindings 16..19 & Set 1 transient)
    // -------------------------------------------------------------------------
    BLOCK_ATLAS(
            "uBlockAtlas",
            "uBlockAtlas",
            StorageClass.GLOBAL_EXTERNAL,
            ResourceKind.IMAGE,
            VK10.VK_FORMAT_R8G8B8A8_UNORM,
            true,
            true,
            true,
            16,
            null,
            null,
            0,
            _ -> 1,
            false,
            false),
    LIGHTMAP(
            "uLightmap",
            "uLightmap",
            StorageClass.GLOBAL_EXTERNAL,
            ResourceKind.IMAGE,
            VK10.VK_FORMAT_R8G8B8A8_UNORM,
            false,
            true,
            true,
            17,
            null,
            null,
            0,
            _ -> 1,
            false,
            false),
    CLIPMAP_VOLUME_3D(
            "uClipmapVolume3D",
            "uClipmapVolume3D",
            StorageClass.GLOBAL_EXTERNAL,
            ResourceKind.IMAGE,
            VK10.VK_FORMAT_R8G8B8A8_UNORM,
            false,
            true,
            true,
            18,
            null,
            null,
            0,
            _ -> 1,
            false,
            false),
    CLIPMAP_VOLUME_3D_MAX(
            "uClipmapVolume3DMax",
            "uClipmapVolume3DMax",
            StorageClass.GLOBAL_EXTERNAL,
            ResourceKind.IMAGE,
            VK10.VK_FORMAT_R8G8B8A8_UNORM,
            false,
            true,
            true,
            19,
            null,
            null,
            0,
            _ -> 1,
            true,
            false),
    VANILLA_SOLID_COLOR(
            "uVanillaSolidColor",
            "uVanillaSolidColor",
            StorageClass.GLOBAL_EXTERNAL,
            ResourceKind.IMAGE,
            VK10.VK_FORMAT_R8G8B8A8_UNORM,
            false,
            false,
            true,
            -1,
            null,
            null,
            0,
            _ -> 1,
            false,
            false),
    VANILLA_SOLID_DEPTH(
            "uVanillaSolidDepth",
            "uVanillaSolidDepth",
            StorageClass.GLOBAL_EXTERNAL,
            ResourceKind.IMAGE,
            VK10.VK_FORMAT_D32_SFLOAT,
            false,
            false,
            true,
            -1,
            null,
            null,
            0,
            _ -> 1,
            false,
            false);

    /** Storage lifetime and ownership category of a cataloged GPU resource. */
    public enum StorageClass {
        /** Triple-buffered per-frame uniform/order ring in {@code ViewportResourceSet}. */
        FRAME_RING,
        /** Persistent device-local {@link ArenaPoolId} SSBO in {@code VmaVulkanRuntime}. */
        ARENA_POOL,
        /**
         * Externally supplied per-frame buffer or sampled texture (Stream 2, block atlas,
         * lightmap).
         */
        GLOBAL_EXTERNAL,
        /** Per-viewport transient compute SSBO allocated by {@code ViewportResourceSet}. */
        VIEWPORT_BUFFER,
        /** Per-viewport GPU image (Hi-Z pyramid, cloud layer) recreated on view resize. */
        VIEWPORT_IMAGE,
        /** Per-frame compute output color/depth target ({@code ComputeOutputTarget}). */
        OUTPUT_TARGET
    }

    private static final class Flag {
        static final int STORAGE_SSBO =
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                        | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
                        | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
        static final int UNIFORM_AND_SSBO = STORAGE_SSBO | VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
        static final int INDIRECT_SSBO = STORAGE_SSBO | VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT;
        static final int TRANSFER_SRC_SSBO = STORAGE_SSBO;
    }

    /** Total number of engine graph resources in the flat ordinal space. */
    public static final int COUNT = values().length;

    /** Number of fixed read-only Set 0 descriptor bindings ({@code 0..19}). */
    public static final int SET0_BINDING_COUNT = 20;

    /**
     * Number of Shader Pack custom color target reservation slots ({@code custom_colortex0..7}).
     */
    public static final int CUSTOM_COLORTEX_COUNT = 8;

    private static final EngineGraphResource[] BY_SET0_BINDING = buildSet0Index();
    private static final Map<String, EngineGraphResource> BY_NAME = buildNameIndex();

    private final String resourceName;
    private final String slangName;
    private final StorageClass storageClass;
    private final ResourceKind kind;
    private final int defaultFormat;
    private final boolean mipmapped;
    private final boolean persistent;
    private final boolean external;
    private final boolean hasHandRing;
    private final int set0Binding;
    private final ArenaPoolId arenaPoolId;
    private final ToLongFunction<ViewportSizing> byteSizeFormula;
    private final int vkBufferUsageFlags;
    private final ToIntFunction<ViewportSizing> mipCountFormula;
    private final boolean supportsMinmax;
    private final boolean resizeOnViewChange;

    EngineGraphResource(
            String resourceName,
            String slangName,
            StorageClass storageClass,
            ToLongFunction<ViewportSizing> byteSizeFormula,
            int vkBufferUsageFlags) {
        this(
                resourceName,
                slangName,
                storageClass,
                ResourceKind.BUFFER,
                VK10.VK_FORMAT_UNDEFINED,
                false,
                false,
                false,
                false,
                -1,
                null,
                byteSizeFormula,
                vkBufferUsageFlags,
                null,
                false,
                false);
    }

    EngineGraphResource(
            String resourceName,
            String slangName,
            StorageClass storageClass,
            boolean persistent,
            boolean hasHandRing,
            int set0Binding,
            ToLongFunction<ViewportSizing> byteSizeFormula,
            int vkBufferUsageFlags) {
        this(
                resourceName,
                slangName,
                storageClass,
                ResourceKind.BUFFER,
                VK10.VK_FORMAT_UNDEFINED,
                false,
                persistent,
                true,
                hasHandRing,
                set0Binding,
                null,
                byteSizeFormula,
                vkBufferUsageFlags,
                null,
                false,
                false);
    }

    EngineGraphResource(ArenaPoolId arenaPoolId, String slangName, int set0Binding) {
        this(
                arenaPoolId.shaderBindingName(),
                slangName,
                StorageClass.ARENA_POOL,
                ResourceKind.BUFFER,
                VK10.VK_FORMAT_UNDEFINED,
                false,
                true,
                true,
                false,
                set0Binding,
                arenaPoolId,
                null,
                Flag.STORAGE_SSBO,
                null,
                false,
                false);
    }

    EngineGraphResource(
            String resourceName,
            String slangName,
            StorageClass storageClass,
            ResourceKind kind,
            int defaultFormat,
            boolean mipmapped,
            boolean persistent,
            boolean external,
            int set0Binding,
            ArenaPoolId arenaPoolId,
            ToLongFunction<ViewportSizing> byteSizeFormula,
            int vkBufferUsageFlags,
            ToIntFunction<ViewportSizing> mipCountFormula,
            boolean supportsMinmax,
            boolean resizeOnViewChange) {
        this(
                resourceName,
                slangName,
                storageClass,
                kind,
                defaultFormat,
                mipmapped,
                persistent,
                external,
                false,
                set0Binding,
                arenaPoolId,
                byteSizeFormula,
                vkBufferUsageFlags,
                mipCountFormula,
                supportsMinmax,
                resizeOnViewChange);
    }

    EngineGraphResource(
            String resourceName,
            String slangName,
            StorageClass storageClass,
            ResourceKind kind,
            int defaultFormat,
            boolean mipmapped,
            boolean persistent,
            boolean external,
            boolean hasHandRing,
            int set0Binding,
            ArenaPoolId arenaPoolId,
            ToLongFunction<ViewportSizing> byteSizeFormula,
            int vkBufferUsageFlags,
            ToIntFunction<ViewportSizing> mipCountFormula,
            boolean supportsMinmax,
            boolean resizeOnViewChange) {
        this.resourceName = resourceName;
        this.slangName = slangName;
        this.storageClass = storageClass;
        this.kind = kind;
        this.defaultFormat = defaultFormat;
        this.mipmapped = mipmapped;
        this.persistent = persistent;
        this.external = external;
        this.hasHandRing = hasHandRing;
        this.set0Binding = set0Binding;
        this.arenaPoolId = arenaPoolId;
        this.byteSizeFormula = byteSizeFormula;
        this.vkBufferUsageFlags = vkBufferUsageFlags;
        this.mipCountFormula = mipCountFormula;
        this.supportsMinmax = supportsMinmax;
        this.resizeOnViewChange = resizeOnViewChange;
    }

    /**
     * @return canonical resource name in {@link dev.voxelc.core.rendergraph.RenderGraph}.
     */
    public String resourceName() {
        return resourceName;
    }

    /**
     * @return canonical Slang shader binding identifier (exact SPIR-V {@code OpName}).
     */
    public String slangName() {
        return slangName;
    }

    /**
     * @return declarative storage ownership class.
     */
    public StorageClass storageClass() {
        return storageClass;
    }

    /**
     * @return buffer or image kind.
     */
    public ResourceKind kind() {
        return kind;
    }

    /**
     * @return default Vulkan format ({@code VK_FORMAT_UNDEFINED} for buffers).
     */
    public int defaultFormat() {
        return defaultFormat;
    }

    /**
     * @return {@code true} for mipmapped images such as {@link #HIZ_PYRAMID}.
     */
    public boolean mipmapped() {
        return mipmapped;
    }

    /**
     * @return {@code true} if state/contents survive across frames.
     */
    public boolean persistent() {
        return persistent;
    }

    /**
     * @return {@code true} for external/imported buffers or images.
     */
    public boolean external() {
        return external;
    }

    /**
     * @return {@code true} if this {@link StorageClass#FRAME_RING} resource allocates an isolated
     *     First-Person Hand ring.
     */
    public boolean hasHandRing() {
        return hasHandRing;
    }

    /**
     * @return canonical Set 0 binding index in {@code [0, 19]}, or {@code -1} for Set 1 transient
     *     resources.
     */
    public int set0Binding() {
        return set0Binding;
    }

    /**
     * @return {@code true} if this resource lives in persistent read-only Set 0.
     */
    public boolean isSet0Global() {
        return set0Binding >= 0;
    }

    /**
     * Returns the Vulkan {@code VkDescriptorType} used by this resource in Set 0, or {@code -1} if
     * this resource is not bound in Set 0.
     */
    public int set0VkDescriptorType() {
        if (!isSet0Global()) {
            return -1;
        }
        if (kind == ResourceKind.BUFFER) {
            return (vkBufferUsageFlags & VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT) != 0
                    ? VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                    : VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        }
        return VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    }

    /**
     * @return backing {@link ArenaPoolId}, or {@code null} if not an {@link
     *     StorageClass#ARENA_POOL}.
     */
    public ArenaPoolId arenaPoolId() {
        return arenaPoolId;
    }

    /**
     * @return Vulkan {@code VkBufferUsageFlags} for buffer resources ({@code 0} for
     *     images/external).
     */
    public int vkBufferUsageFlags() {
        return vkBufferUsageFlags;
    }

    /**
     * @return {@code true} if this viewport image supports {@code VK_SAMPLER_REDUCTION_MODE_MIN}.
     */
    public boolean supportsMinmax() {
        return supportsMinmax;
    }

    /**
     * @return {@code true} if this viewport image must be recreated on partial viewport resize.
     */
    public boolean resizeOnViewChange() {
        return resizeOnViewChange;
    }

    /**
     * Computes the Vulkan mip level count for an image resource under {@code sizing} (default
     * {@code 1}).
     */
    public int computeMipCount(ViewportSizing sizing) {
        Objects.requireNonNull(sizing, "sizing");
        return mipCountFormula != null ? mipCountFormula.applyAsInt(sizing) : 1;
    }

    /**
     * Computes exact byte size under {@code sizing} ({@code 0L} for images or externally sized
     * arena pools).
     */
    public long computeByteSize(ViewportSizing sizing) {
        Objects.requireNonNull(sizing, "sizing");
        return byteSizeFormula != null ? byteSizeFormula.applyAsLong(sizing) : 0L;
    }

    /** Returns the Set 0 resource bound at {@code binding} in {@code [0, 19]}. */
    public static EngineGraphResource bySet0Binding(int binding) {
        if (binding < 0 || binding >= SET0_BINDING_COUNT) {
            throw new IllegalArgumentException(
                    "Set 0 binding out of range [0, " + (SET0_BINDING_COUNT - 1) + "]: " + binding);
        }
        return BY_SET0_BINDING[binding];
    }

    /**
     * Resolves an {@link EngineGraphResource} from a RenderGraph resource name or canonical Slang
     * binding name.
     *
     * @param bindingName canonical resource or Slang binding name
     * @return matching resource, or {@code null} if unrecognized
     */
    public static EngineGraphResource fromBindingName(String bindingName) {
        Objects.requireNonNull(bindingName, "bindingName");
        return BY_NAME.get(bindingName);
    }

    /** Builds a concrete {@link ResourceSpec} from {@link ViewportSizing}. */
    public ResourceSpec toSpec(ViewportSizing sizing) {
        Objects.requireNonNull(sizing, "sizing");
        return new ResourceSpec(
                resourceName, kind, defaultFormat, mipmapped, persistent, computeByteSize(sizing));
    }

    /**
     * @return {@code true} if this resource is a per-viewport transient SSBO.
     */
    public boolean isViewportBuffer() {
        return storageClass == StorageClass.VIEWPORT_BUFFER;
    }

    /**
     * Builds a concrete {@link ResourceSpec} for {@code width x height} using default capacities.
     */
    public ResourceSpec toSpec(int width, int height) {
        return toSpec(ViewportSizing.compute(width, height, 4096, 4096));
    }

    /**
     * Creates a Shader Pack custom color target {@link ResourceSpec} for {@code
     * custom_colortex0..7} with the specified Vulkan format.
     */
    public static ResourceSpec customColorTexSpec(int index, int vkFormat) {
        if (index < 0 || index >= CUSTOM_COLORTEX_COUNT) {
            throw new IllegalArgumentException(
                    "custom_colortex index must be in [0, "
                            + (CUSTOM_COLORTEX_COUNT - 1)
                            + "], got "
                            + index);
        }
        return new ResourceSpec(
                "custom_colortex" + index, ResourceKind.IMAGE, vkFormat, false, false, 0L);
    }

    /**
     * Resolves a default Shader Pack custom color target spec if {@code name} is {@code
     * custom_colortex0..7}.
     */
    public static ResourceSpec defaultCustomColorTexSpecOrNull(String name) {
        if (name != null
                && name.startsWith("custom_colortex")
                && name.length() == "custom_colortex".length() + 1) {
            int idx = name.charAt(name.length() - 1) - '0';
            if (idx >= 0 && idx < CUSTOM_COLORTEX_COUNT) {
                return customColorTexSpec(idx, VK10.VK_FORMAT_R16G16B16A16_SFLOAT);
            }
        }
        return null;
    }

    private static EngineGraphResource[] buildSet0Index() {
        EngineGraphResource[] table = new EngineGraphResource[SET0_BINDING_COUNT];
        EnumSet<ArenaPoolId> seenPools = EnumSet.noneOf(ArenaPoolId.class);
        for (EngineGraphResource res : values()) {
            if (res.set0Binding >= 0) {
                if (res.set0Binding >= SET0_BINDING_COUNT) {
                    throw new IllegalStateException("Set 0 binding out of range for " + res);
                }
                if (table[res.set0Binding] != null) {
                    throw new IllegalStateException(
                            "Duplicate Set 0 binding "
                                    + res.set0Binding
                                    + ": "
                                    + table[res.set0Binding]
                                    + ", "
                                    + res);
                }
                table[res.set0Binding] = res;
                if (res.storageClass == StorageClass.ARENA_POOL
                        && (res.arenaPoolId == null || !seenPools.add(res.arenaPoolId))) {
                    throw new IllegalStateException(
                            "Duplicate or null ArenaPoolId in Set 0 for "
                                    + res
                                    + ": "
                                    + res.arenaPoolId);
                }
            }
        }
        for (int i = 0; i < SET0_BINDING_COUNT; i++) {
            if (table[i] == null) {
                throw new IllegalStateException("Gap in Set 0 bindings at index " + i);
            }
        }
        return table;
    }

    private static Map<String, EngineGraphResource> buildNameIndex() {
        Map<String, EngineGraphResource> map = new LinkedHashMap<>();
        for (EngineGraphResource res : values()) {
            map.put(res.resourceName, res);
            map.put(res.slangName, res);
        }
        map.put("uSrcMip", HIZ_PYRAMID);
        for (int i = 0; i <= 6; i++) {
            map.put("uDstMip" + i, HIZ_PYRAMID);
        }
        return Collections.unmodifiableMap(map);
    }
}
