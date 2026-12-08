package dev.voxelc.core.arena;

import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Persistent device-local VMA Arena GPU buffer pools (Spec Section 2.8 + Stream 1 LOD sidecar).
 *
 * <p>Each pool declares both its {@code std430} element byte stride and its canonical shader
 * descriptor binding name so {@code VulkanFrameDescriptorBinder} resolves pool SSBOs from a
 * single source of truth.
 */
public enum ArenaPoolId {
    /** Stream 0 greedy-meshed voxel quads (8B each). */
    QUAD_DATA(QuadData.BYTE_SIZE, "quads"),
    /** Stream 1 static general quads (80B each). */
    STATIC_GENERAL_QUAD(GeneralQuadLayout.BYTE_SIZE, "staticGeneralQuads"),
    /** Stream 1 parallel Micro-LOD V3 sidecar metadata (8B each, aligned with {@link #STATIC_GENERAL_QUAD}). */
    STATIC_GENERAL_LOD_SIDECAR(StaticGeneralLodSidecarLayout.BYTE_SIZE, "staticGeneralLodSidecars"),
    /** Per-section metadata (64B each). */
    SECTION_META(SectionMetaLayout.BYTE_SIZE, "sectionMetas"),
    /** Global packed 2-bit macro-block cutout state words (4B uint32 each, Set 0 binding 9). */
    MACRO_MASK_WORD(Integer.BYTES, "macroMaskWords"),
    /** Per-section padded 18x18x18 light grid (5,832B each). */
    LIGHT_GRID(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION, "lightGridWords"),
    /** Per-section 256-entry ARGB biome palette (1,024B each). */
    BIOME_PALETTE(SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION, "biomePalettes"),
    /** Global material entries (32B each, max 65,536). */
    MATERIAL_TABLE(MaterialEntryLayout.BYTE_SIZE, "materials"),
    /** Global material variants (24B each, max 262,144). */
    MATERIAL_VARIANTS(MaterialVariantLayout.BYTE_SIZE, "materialVariants"),
    /** Dynamic 2-bit macro-block cutout mask headers (16B each, Set 0 binding 14). */
    MACRO_MASK_HEADER(MacroMaskHeaderLayout.BYTE_SIZE, "macroMaskHeaders"),
    /** Dynamic animated sprite frame table (32B each, Tier A layer-mode &amp; Tier B UV-mode). */
    DYNAMIC_ANIM_FRAME(DynamicAnimFrameLayout.BYTE_SIZE, "dynamicAnimFrames");

    private static final Map<String, ArenaPoolId> BY_BINDING_NAME = buildBindingIndex();

    private final int elementByteSize;
    private final String shaderBindingName;

    ArenaPoolId(int elementByteSize, String shaderBindingName) {
        this.elementByteSize = elementByteSize;
        this.shaderBindingName = shaderBindingName;
    }

    /** @return byte stride of one element in this pool. */
    public int elementByteSize() {
        return elementByteSize;
    }

    /** @return canonical {@code DescriptorPlan} SSBO binding name for this pool. */
    public String shaderBindingName() {
        return shaderBindingName;
    }

    /**
     * Resolves an {@link ArenaPoolId} from its canonical {@code DescriptorPlan} binding name,
     * or returns {@code null} if {@code name} does not correspond to a VMA arena pool.
     */
    public static ArenaPoolId fromShaderBindingName(String name) {
        return name != null ? BY_BINDING_NAME.get(name) : null;
    }

    private static Map<String, ArenaPoolId> buildBindingIndex() {
        Map<String, ArenaPoolId> map = new HashMap<>();
        for (ArenaPoolId id : values()) {
            map.put(id.shaderBindingName, id);
        }
        return Collections.unmodifiableMap(map);
    }
}
