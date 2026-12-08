package dev.voxelc.core.world;

/**
 * Closed-domain bitmask flags ({@code <= 32} ordinals) compiled into {@link BlockStateDescriptorTable}
 * during resource reload for O(1) mesher, non-bald optical downsampling, and P3.5 FRAPI gating.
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
    EMISSIVE_RENDERING;

    /** Bitmask for this ordinal ({@code 1 << ordinal()}). */
    public int mask() {
        return 1 << ordinal();
    }

    /** Returns {@code true} if this flag bit is set in {@code flags}. */
    public boolean isSet(int flags) {
        return (flags & mask()) != 0;
    }
}
