package dev.voxelc.core.arena;

import dev.voxelc.core.layout.CutoutAlphaMaskLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;

/**
 * The 9 persistent device-local VMA Arena GPU buffer pools defined in Spec Section 2.8.
 */
public enum ArenaPoolId {
    /** Stream 0 greedy-meshed voxel quads (8B each). */
    QUAD_DATA(QuadData.BYTE_SIZE),
    /** Stream 1 static general quads (80B each). */
    STATIC_GENERAL_QUAD(GeneralQuadLayout.BYTE_SIZE),
    /** Per-section metadata (64B each). */
    SECTION_META(SectionMetaLayout.BYTE_SIZE),
    /** Reserved per-section 4096-bit occupancy bitmap (512B each). */
    OCCUPANCY_BITMAP(SectionMetaLayout.OCCUPANCY_BYTES_PER_SECTION),
    /** Per-section padded 18x18x18 light grid (5,832B each). */
    LIGHT_GRID(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION),
    /** Per-section 256-entry ARGB biome palette (1,024B each). */
    BIOME_PALETTE(SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION),
    /** Global material entries (32B each, max 65,536). */
    MATERIAL_TABLE(MaterialEntryLayout.BYTE_SIZE),
    /** Global material variants (24B each, max 262,144). */
    MATERIAL_VARIANTS(MaterialVariantLayout.BYTE_SIZE),
    /** Precomputed 16x16 cutout alpha bitmasks (64B each, max 4,096). */
    CUTOUT_ALPHA_MASK(CutoutAlphaMaskLayout.BYTE_SIZE);

    private final int elementByteSize;

    ArenaPoolId(int elementByteSize) {
        this.elementByteSize = elementByteSize;
    }

    /** @return byte stride of one element in this pool. */
    public int elementByteSize() {
        return elementByteSize;
    }
}
