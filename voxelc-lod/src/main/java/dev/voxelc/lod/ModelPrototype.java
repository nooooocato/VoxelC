package dev.voxelc.lod;

/**
 * Canonical structural geometry prototypes derived from block model {@code parent} chains (in
 * {@code voxelc-adapter}) or explicit fluid/geometry metadata for data-driven Micro-LOD matching.
 */
public enum ModelPrototype {
    /** Full-cube volumetric cutout blocks (e.g., leaves, mangrove roots). */
    CUBE_VOLUMETRIC,
    /** Full-cube or multi-layer transparent/cutout glass blocks. */
    CUBE_GLASS,
    /** Diagonal X/cross plant models (e.g., grass, flowers, saplings, sugar cane). */
    CROSS,
    /** 4-plane {@code #}-grid crop models (e.g., wheat, carrots, potatoes). */
    CROP_GRID,
    /** Emissive multi-plane volume cards (e.g., fire, soul fire). */
    FIRE_MULTIPLANE,
    /** Thin wall/floor/ceiling flat sheets (e.g., vines, rails, redstone wire). */
    FLAT_SHEET,
    /** Solid-backed partial surface overlays (e.g., moss carpet, lichen, leaf litter). */
    PARTIAL_OVERLAY,
    /** Translucent fluid volumes/surfaces (e.g., water). */
    FLUID_TRANSLUCENT,
    /**
     * Unclassified or custom programmatic block model falling back to baked geometry heuristics.
     */
    UNKNOWN
}
