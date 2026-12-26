package dev.voxelc.schema.world;

/**
 * Closed-domain bitmask flags ({@code <= 64} ordinals) compiled into {@link
 * BlockStateDescriptorTable} during resource reload for O(1) mesher, non-bald optical downsampling,
 * thin-shell detection, and FRAPI gating.
 */
public enum BlockStateFlagBit {
    AIR,
    FULL_OPAQUE_CUBE,
    CUTOUT,
    TRANSLUCENT,
    FLUID,
    FOLIAGE_CANOPY,
    VERTICAL_COLUMN,
    SURFACE_FLORA,
    THIN_OVERLAY,
    BIOME_TINTED,
    GRASS_SIDE_OVERLAY,
    GLASS_SHELL,
    PORTAL_EMISSIVE,
    STATIC_BE_PROXY,
    REQUIRES_FRAPI_EMIT,
    BLOCK_ENTITY,
    LIGHT_PERMEABLE,
    FLUID_SOLID_OCCLUDES,
    BLOCKS_MOTION,
    EMISSIVE_RENDERING,
    /**
     * Full-cube block whose active resource pack replaced the standard 6-face unit cube with a
     * custom 3D model.
     */
    CUSTOM_3D_MODEL,
    /**
     * Full-cube non-emissive cutout block with high opaque sprite fill ratio (>= 0.55) eligible for
     * volumetric LOD.
     */
    VOLUMETRIC_HIGH_FILL_CUTOUT,
    /**
     * Thin non-opaque structural lattice (iron bars, glass panes, chains, copper grates) exempt
     * from &lt;0.35 px cull.
     */
    STRUCTURAL_LATTICE,
    /**
     * Set when reload-time baking evaluated live model flags so hot extractors skip CHM model
     * lookups.
     */
    MODEL_FLAGS_BAKED,
    /**
     * Shallow submerged aquatic flora (kelp, seagrass, coral, sea pickle) baked optically into
     * Stream-0 water.
     */
    SUBMERGED_FLORA,
    /**
     * Tall vertical ribbon/flora (2-block grass/flowers, bamboo, vines, sugarcane) carrying
     * cross-cell height.
     */
    MACRO_VERTICAL_RIBBON,
    /**
     * Perforated solid/semi-solid blocks (grates, leaves, scaffolding, spawners) preserving optical
     * porosity.
     */
    PERFORATED_SOLID,
    /**
     * Natural non-persistent tree leaves ({@code LeavesBlock.PERSISTENT == false}) eligible for
     * Revised K1 canopy dominance.
     */
    NATURAL_LEAVES,
    /**
     * Vertical full-cube log ({@code #minecraft:logs && AXIS == Y}) kept inside unified {@code
     * P_solid} &amp; {@code hasBoundarySolid}.
     */
    VERTICAL_LOG,
    /**
     * Manufactured architectural structure/roof/brick/plank blocks receiving 2.5x vote boost &amp;
     * 0.12 Porter-Duff survival floor.
     */
    STRUCTURE,
    /**
     * Upper half of a 2-block tall plant ({@code DoubleBlockHalf.UPPER}) deduplicated per XZ column
     * for flora splatting.
     */
    DOUBLE_PLANT_UPPER,
    /**
     * Wooden fence block eligible for {@code K3a} {@code #fence_lod1} connected-run cutout proxy
     * panels.
     */
    WOODEN_FENCE,
    /**
     * Non-cube emissive light fixture ({@code emit >= 4}, e.g. lantern/torch/campfire/end rod)
     * routed to {@code P1}.
     */
    EMISSIVE_FIXTURE,
    /** Architectural block eligible for {@code < 12 us} SWAR thin-shell wall/roof preservation. */
    THIN_SHELL_CANDIDATE,
    /**
     * Solid or motion-blocking non-fluid block capable of supporting surface crops/flora above
     * ({@code y = 0}).
     */
    SOIL_SUPPORT,
    /**
     * Sky-facing beacon emitter handled via sparse {@code <= 8/page} dynamic Stream-2 sky beams
     * ({@code GOAL-5}).
     */
    BEACON_EMITTER;

    /**
     * Frozen {@code C-0} bit offset reserving {@code flags64[63:36]} for Track {@code L-2} {@code
     * BakeDictionary v3} {@code DecoArchetype} bitfields. All {@link BlockStateFlagBit} ordinals
     * MUST remain strictly {@code < 36}.
     */
    public static final int DECO_ARCHETYPE_RESERVED_SHIFT = 36;

    /**
     * Frozen {@code C-0} bitmask covering reserved {@code flags64[63:36]} ({@code 28} upper bits).
     */
    public static final long DECO_ARCHETYPE_RESERVED_MASK = 0xFFFF_FFF0_0000_0000L;

    /** Exclusive upper bound on {@link BlockStateFlagBit} ordinals ({@code 0..35}). */
    public static final int MAX_ORDINAL_EXCLUSIVE = DECO_ARCHETYPE_RESERVED_SHIFT;

    /** Bitmask for this ordinal ({@code 1L << ordinal()}). */
    public long mask() {
        return 1L << ordinal();
    }

    /** Returns {@code true} if this flag bit is set in {@code flags}. */
    public boolean isSet(long flags) {
        return (flags & mask()) != 0L;
    }
}
