package dev.voxelc.schema.layout;

import java.nio.ByteBuffer;
import java.util.function.IntUnaryOperator;

/**
 * {@code GeneralQuad} binary layout (80 bytes = 5x {@code float4}, 16-byte aligned, {@code std430})
 * for Stream 1 static and Stream 2 dynamic primitives with zero bitfield overloading.
 */
public final class GeneralQuadLayout {

    /** Size in bytes of one {@code GeneralQuad} struct. */
    public static final int BYTE_SIZE = 80;

    /** Alignment in bytes of {@code GeneralQuad}. */
    public static final int ALIGNMENT = 16;

    /** Offset of {@code float3 origin} (12B). */
    public static final int OFFSET_ORIGIN = 0;

    /** Offset of {@code uint packedMeta} (4B). */
    public static final int OFFSET_PACKED_META = 12;

    /** Offset of {@code float3 edgeU} (12B). */
    public static final int OFFSET_EDGE_U = 16;

    /** Offset of {@code uint packedColor} (4B, little-endian RGBA8). */
    public static final int OFFSET_PACKED_COLOR = 28;

    /** Offset of {@code float3 edgeV} (12B). */
    public static final int OFFSET_EDGE_V = 32;

    /** Offset of {@code uint packedLight} (4B). */
    public static final int OFFSET_PACKED_LIGHT = 44;

    /** Offset of {@code float2 uvOrigin} (8B). */
    public static final int OFFSET_UV_ORIGIN = 48;

    /** Offset of {@code float2 uvAxisU} (8B). */
    public static final int OFFSET_UV_AXIS_U = 56;

    /** Offset of {@code float2 uvAxisV} (8B). */
    public static final int OFFSET_UV_AXIS_V = 64;

    /** Offset of {@code uint bakedShadeOrAux} (4B). */
    public static final int OFFSET_BAKED_SHADE_OR_AUX = 72;

    /** Offset of {@code uint auxFlags} (4B). */
    public static final int OFFSET_AUX_FLAGS = 76;

    /** Render layer 0: opaque geometry. */
    public static final int LAYER_OPAQUE = 0;

    /** Render layer 1: alpha-tested cutout geometry. */
    public static final int LAYER_CUTOUT = 1;

    /** Render layer 2: translucent geometry (Bin 1 K-buffer). */
    public static final int LAYER_TRANSLUCENT = 2;

    /**
     * Stream 1 {@code packedLight[15:0]} tag on {@link #LAYER_TRANSLUCENT} quads indicating
     * zero-hole opaque-alpha sprites/fluids (e.g. ice, water) that can bypass Stage 2 alpha
     * pruning.
     */
    public static final int TRANSLUCENT_NO_ZERO_ALPHA_TAG = 1;

    /** Alpha cutoff mode 0: none. */
    public static final int ALPHA_CUTOFF_NONE = 0;

    /** Alpha cutoff mode 1: 0.1 threshold. */
    public static final int ALPHA_CUTOFF_0_1 = 1;

    /** Alpha cutoff mode 2: 0.5 threshold. */
    public static final int ALPHA_CUTOFF_0_5 = 2;

    /** Alpha cutoff mode 3: dithered cutoff. */
    public static final int ALPHA_CUTOFF_DITHER = 3;

    /** {@code normalDirHint} value 6: decode normal from {@code packedLight[31:16]} oct16. */
    public static final int NORMAL_DIR_HINT_OCT16 = 6;

    /**
     * {@code normalDirHint} value 7: decode normal from {@code packedLight[31:16]} oct16 for
     * non-cullface volumetric canopy Shell-0 leaves (e.g. bushy 3D leaf resource packs) so they
     * stay in survival Bucket 1 across {@code [0..R_live]} without solidifying into cardinal cards.
     */
    public static final int NORMAL_DIR_HINT_VOLUMETRIC_OCT16 = 7;

    /** {@code packedMeta} bit 4: double-sided face. */
    public static final int META_DOUBLE_SIDED = 1 << 4;

    /** {@code packedMeta} bit 5: camera-relative coordinates (Stream 2). */
    public static final int META_IS_CAMERA_RELATIVE = 1 << 5;

    /** {@code packedMeta} bit 6: sample smooth 18^3 {@code LightGrid}. */
    public static final int META_USE_SMOOTH_LIGHT_GRID = 1 << 6;

    /** {@code packedMeta} bit 7: disable directional face shading. */
    public static final int META_DISABLE_DIR_SHADE = 1 << 7;

    /**
     * {@code packedMeta} bit 11: explicit Stream 1 {@code BlockModelLighter} baked vertex
     * light/shade.
     */
    public static final int META_HAS_BAKED_VERTEX_LIGHT = 1 << 11;

    /** {@code packedMeta} bit 12: native 3-vertex triangle primitive. */
    public static final int META_IS_TRIANGLE = 1 << 12;

    /**
     * {@code packedMeta} bit 13: Stream 1 STRUCTURAL_LATTICE (exempt from &lt;0.35 px filament
     * cull).
     */
    public static final int META_STRUCTURAL_LATTICE = 1 << 13;

    /**
     * {@code packedMeta} bit 14: Stream 1 emissive protection ({@code lightEmission >= 4}, never
     * culled).
     */
    public static final int META_EMISSIVE_PROTECT = 1 << 14;

    /**
     * {@code packedMeta} bit 15: layer-scoped flag ({@code OPAQUE}=Shell-1 backplate, {@code
     * CUTOUT}=Shell-0 canopy holeFill4, {@code TRANSLUCENT}=Way-A solid-alpha skip).
     */
    public static final int META_LAYER_FLAG_15 = 1 << 15;

    /**
     * {@code packedMeta} bit 15 on {@link #LAYER_OPAQUE}: Stream 1 Forest Shell-1 backplate
     * porosity AO (~0.50).
     */
    public static final int META_POROSITY_AO = META_LAYER_FLAG_15;

    /**
     * {@code packedMeta} bit 15 on {@link #LAYER_CUTOUT}: Stream 1 Forest Shell-0 volumetric canopy
     * eligible for Bayer {@code holeFill4}.
     */
    public static final int META_SHELL0_CANOPY = META_LAYER_FLAG_15;

    /**
     * {@code packedMeta} bit 15 on {@link #LAYER_TRANSLUCENT}: Way-A solid-alpha sprite/fluid
     * skipping Stage-2 texture taps.
     */
    public static final int META_TRANSLUCENT_SOLID_ALPHA = META_LAYER_FLAG_15;

    /**
     * Bit shift of {@code materialId} (Stream 1) or Tier B {@code bindlessSlot} (Stream 2) in
     * {@code packedMeta[31:16]}.
     */
    public static final int MATERIAL_OR_TEX_SLOT_SHIFT = 16;

    /**
     * Mask of {@code packedMeta[31:16]} after shifting right by {@link
     * #MATERIAL_OR_TEX_SLOT_SHIFT}.
     */
    public static final int MATERIAL_OR_TEX_SLOT_MASK = 0xFFFF;

    /** Maximum 4-bit {@code lodProfileId} value ({@code 15}). */
    public static final int LOD_PROFILE_MAX = 0xF;

    /** Maximum value for Stream 1 {@code planeRank}. */
    public static final int LOD_PLANE_RANK_MAX = 3;

    /** Maximum value for Stream 1 {@code facingGroup}. */
    public static final int LOD_FACING_GROUP_MAX = 7;

    /** Stream 1 {@code facingGroup} value 6: diagonal X/Z plane A ({@code dx * dz >= 0}). */
    public static final int LOD_FACING_DIAGONAL_A = 6;

    /** Stream 1 {@code facingGroup} value 7: diagonal X/Z plane B ({@code dx * dz < 0}). */
    public static final int LOD_FACING_DIAGONAL_B = 7;

    /** Maximum value for Stream 1 {@code coherentHash}. */
    public static final int LOD_COHERENT_HASH_MAX = 255;

    /** Cutout LOD tag 0: Protected / Default (glass, bars, colliding, dynamic, unknown). */
    public static final int CUTOUT_LOD_PROTECTED = 0;

    /**
     * Cutout LOD tag 1: Volumetric high-fill Shell 0 (outer skin, eligible for opaque promotion).
     */
    public static final int CUTOUT_LOD_SHELL_0 = 1;

    /** Cutout LOD tag 2: Volumetric high-fill Shell 1 (1 block deep inside volume). */
    public static final int CUTOUT_LOD_SHELL_1 = 2;

    /** Cutout LOD tag 3: Volumetric high-fill Shell 2 (2 blocks deep inside volume). */
    public static final int CUTOUT_LOD_SHELL_2 = 3;

    /** Cutout LOD tag 4: Volumetric high-fill Shell 3 (3 blocks deep inside volume). */
    public static final int CUTOUT_LOD_SHELL_3 = 4;

    /**
     * Cutout LOD tag 5: Non-solid foliage/decoration clutter (cross 2->1->0 / distance-thinned).
     */
    public static final int CUTOUT_LOD_CLUTTER = 5;

    /** Cutout LOD tag 6: X/Y/Z 1D continuous chain (vines, straight rails, redstone). */
    public static final int CUTOUT_LOD_VINE = 6;

    /** Backward-compatible alias for Cutout LOD tag 6 ({@link #CUTOUT_LOD_VINE}). */
    public static final int CUTOUT_LOD_RESERVED = CUTOUT_LOD_VINE;

    /** Cutout LOD tag 7: Solid-backed non-colliding single-face overlay (sub-pixel/far culled). */
    public static final int CUTOUT_LOD_OVERLAY = 7;

    /** Micro-LOD profile 8: Crop {@code #} 4-plane grid (4->2->1->0 plane collapse + far cull). */
    public static final int LOD_PROFILE_CROP_GRID = 8;

    /** Micro-LOD profile 9: Clear glass inner multi-layer shell (mid-distance cull). */
    public static final int LOD_PROFILE_CLEAR_GLASS_INNER = 9;

    /**
     * Micro-LOD profile 10: Stained glass outer skin (extreme far/sub-pixel Bin 1 -> Bin 0
     * solidify).
     */
    public static final int LOD_PROFILE_STAINED_GLASS_OUTER = 10;

    /** Micro-LOD profile 11: Stained glass inner multi-layer shell (mid-distance cull). */
    public static final int LOD_PROFILE_STAINED_GLASS_INNER = 11;

    /**
     * Micro-LOD profile 12: Cross/X vertical 1D chain (sugar cane, weeping/twisting vines: cross +
     * chain).
     */
    public static final int LOD_PROFILE_CROSS_CHAIN_1D = 12;

    /**
     * Micro-LOD profile 13: Translucent water fluid (extreme far Bin 1 -> Bin 0 solidification).
     */
    public static final int LOD_PROFILE_FLUID_WATER = 13;

    /**
     * Micro-LOD profile 14: Emissive multi-plane (fire / soul fire: progressive plane reduction,
     * never culled).
     */
    public static final int LOD_PROFILE_EMISSIVE_MULTIPLANE = 14;

    /** 1D continuous chain axis: vertical Y (hanging vines, curtains). */
    public static final int CHAIN_AXIS_Y = 0;

    /** 1D continuous chain axis: horizontal X (straight rails, redstone). */
    public static final int CHAIN_AXIS_X = 1;

    /** 1D continuous chain axis: horizontal Z (straight rails, redstone). */
    public static final int CHAIN_AXIS_Z = 2;

    /** Stream 2 {@code overlayFlags} bit 0: hurt flash overlay. */
    public static final int OVERLAY_HURT_FLASH = 1 << 0;

    /** Stream 2 {@code overlayFlags} bit 1: white flash overlay. */
    public static final int OVERLAY_WHITE_FLASH = 1 << 1;

    /** Stream 2 {@code overlayFlags} bit 2: enchantment glint overlay. */
    public static final int OVERLAY_ENCHANT_GLINT = 1 << 2;

    /** Stream 2 {@code overlayFlags} bit 3: block crack overlay. */
    public static final int OVERLAY_BLOCK_CRACK = 1 << 3;

    private GeneralQuadLayout() {}

    /**
     * Immutable CPU mirror of the 80-byte {@code GeneralQuad} GPU struct.
     *
     * @param originX vertex {@code p0.x}
     * @param originY vertex {@code p0.y}
     * @param originZ vertex {@code p0.z}
     * @param packedMeta packed metadata bitfield ({@code [31:16]} holds Stream 1 {@code materialId}
     *     or Stream 2 Tier B {@code bindlessSlot})
     * @param edgeUX vector {@code (p1 - p0).x}
     * @param edgeUY vector {@code (p1 - p0).y}
     * @param edgeUZ vector {@code (p1 - p0).z}
     * @param packedColor little-endian RGBA8 color
     * @param edgeVX vector {@code (p3 - p0).x} (or {@code p2 - p0} when triangle)
     * @param edgeVY vector {@code (p3 - p0).y}
     * @param edgeVZ vector {@code (p3 - p0).z}
     * @param packedLight light/cutoutMaskId in {@code [15:0]} and oct16 normal in {@code [31:16]}
     * @param uvOriginU UV origin U (local {@code [0,1]} for Tier A; atlas/tex U for Tier B)
     * @param uvOriginV UV origin V
     * @param uvAxisUU affine U delta along {@code edgeU}
     * @param uvAxisUV affine V delta along {@code edgeU}
     * @param uvAxisVU affine U delta along {@code edgeV}
     * @param uvAxisVV affine V delta along {@code edgeV}
     * @param bakedShadeOrAux 4x uint8 baked vertex shade multipliers when {@code
     *     hasBakedVertexLight}, else fluid {@code tileSpan} / aux parameters
     * @param auxFlags 4x uint8 baked vertex light when {@code hasBakedVertexLight}, else {@code
     *     [19:16]} Stream 2 {@code overlayFlags}, {@code [23:20]} white-flash intensity, {@code
     *     [27:24]} {@code depthBiasTier}
     */
    public record GeneralQuad(
            float originX,
            float originY,
            float originZ,
            int packedMeta,
            float edgeUX,
            float edgeUY,
            float edgeUZ,
            int packedColor,
            float edgeVX,
            float edgeVY,
            float edgeVZ,
            int packedLight,
            float uvOriginU,
            float uvOriginV,
            float uvAxisUU,
            float uvAxisUV,
            float uvAxisVU,
            float uvAxisVV,
            int bakedShadeOrAux,
            int auxFlags) {}

    /**
     * Packs {@code packedMeta} bitfields with explicit {@code hasBakedVertexLight} and {@code
     * hasLodSidecar}.
     *
     * @param renderLayer {@code 0=OPAQUE, 1=CUTOUT, 2=TRANSLUCENT}
     * @param alphaCutoffMode {@code 0=NONE, 1=0.1, 2=0.5, 3=DITHER}
     * @param doubleSided double-sided flag
     * @param isCameraRelative camera-relative coordinate flag (Stream 2)
     * @param useSmoothLightGrid smooth {@code LightGrid} sampling flag
     * @param disableDirShade disable directional shading flag
     * @param normalDirHint {@code 0..5} cardinal direction or {@code 6} for oct16
     * @param hasBakedVertexLight explicit Stream 1 baked per-vertex light/shade flag ({@code [11]})
     * @param isTriangle native 3-vertex triangle flag ({@code [12]})
     * @param materialIdOrTexSlot 16-bit {@code materialId} (Stream 1) or Tier B {@code
     *     bindlessSlot} (Stream 2)
     * @return packed 32-bit {@code packedMeta}
     */
    public static int packMeta(
            int renderLayer,
            int alphaCutoffMode,
            boolean doubleSided,
            boolean isCameraRelative,
            boolean useSmoothLightGrid,
            boolean disableDirShade,
            int normalDirHint,
            boolean hasBakedVertexLight,
            boolean isTriangle,
            int materialIdOrTexSlot) {
        return GeneralQuadCodec.packMeta(
                renderLayer,
                alphaCutoffMode,
                doubleSided,
                isCameraRelative,
                useSmoothLightGrid,
                disableDirShade,
                normalDirHint,
                hasBakedVertexLight,
                isTriangle,
                materialIdOrTexSlot);
    }

    /** Convenience {@code packMeta} for non-baked quads (e.g. Stream 2 dynamic quads or fluids). */
    public static int packMeta(
            int renderLayer,
            int alphaCutoffMode,
            boolean doubleSided,
            boolean isCameraRelative,
            boolean useSmoothLightGrid,
            boolean disableDirShade,
            int normalDirHint,
            boolean isTriangle,
            int materialIdOrTexSlot) {
        return packMeta(
                renderLayer,
                alphaCutoffMode,
                doubleSided,
                isCameraRelative,
                useSmoothLightGrid,
                disableDirShade,
                normalDirHint,
                false,
                isTriangle,
                materialIdOrTexSlot);
    }

    /** Returns {@code packedMeta} with {@link #META_STRUCTURAL_LATTICE} updated. */
    public static int withStructuralLattice(int packedMeta, boolean structuralLattice) {
        return structuralLattice
                ? (packedMeta | META_STRUCTURAL_LATTICE)
                : (packedMeta & ~META_STRUCTURAL_LATTICE);
    }

    /** Returns {@code packedMeta} with {@link #META_EMISSIVE_PROTECT} updated. */
    public static int withEmissiveProtect(int packedMeta, boolean emissiveProtect) {
        return emissiveProtect
                ? (packedMeta | META_EMISSIVE_PROTECT)
                : (packedMeta & ~META_EMISSIVE_PROTECT);
    }

    /**
     * Swaps corner 1 (bits {@code [15:8]}) and corner 3 (bits {@code [31:24]}) in packed 4x uint8
     * vertex words.
     */
    public static int swapCorners1And3(int packed4Bytes) {
        return (packed4Bytes & 0x00FF00FF)
                | ((packed4Bytes >>> 16) & 0x0000FF00)
                | ((packed4Bytes & 0x0000FF00) << 16);
    }

    /**
     * Returns {@code packedMeta} with layer-scoped {@link #META_LAYER_FLAG_15} ({@code bit 15})
     * updated.
     */
    public static int withLayerFlag15(int packedMeta, boolean enabled) {
        return enabled ? (packedMeta | META_LAYER_FLAG_15) : (packedMeta & ~META_LAYER_FLAG_15);
    }

    /** Returns {@code packedMeta} with {@link #META_POROSITY_AO} ({@code bit 15}) updated. */
    public static int withShellPorosityAo(int packedMeta, boolean enabled) {
        return withLayerFlag15(packedMeta, enabled);
    }

    /** Returns {@code packedMeta} with {@link #META_SHELL0_CANOPY} ({@code bit 15}) updated. */
    public static int withShell0Canopy(int packedMeta, boolean enabled) {
        return withLayerFlag15(packedMeta, enabled);
    }

    /**
     * Returns {@code packedMeta} with {@link #META_TRANSLUCENT_SOLID_ALPHA} ({@code bit 15})
     * updated.
     */
    public static int withTranslucentSolidAlpha(int packedMeta, boolean enabled) {
        return withLayerFlag15(packedMeta, enabled);
    }

    /** Returns {@code packedMeta} with {@link #renderLayer} bits {@code [1:0]} replaced. */
    public static int withRenderLayer(int packedMeta, int renderLayer) {
        LayoutBuffers.requireRange("renderLayer", renderLayer, 0, 2);
        return (packedMeta & ~0x3) | renderLayer;
    }

    /** Returns {@code packedMeta} with {@code [31:16]} replaced by {@code materialIdOrTexSlot}. */
    public static int withMaterialIdOrTexSlot(int packedMeta, int materialIdOrTexSlot) {
        LayoutBuffers.requireRange("materialIdOrTexSlot", materialIdOrTexSlot, 0, 0xFFFF);
        return (packedMeta & 0xFFFF)
                | ((materialIdOrTexSlot & 0xFFFF) << MATERIAL_OR_TEX_SLOT_SHIFT);
    }

    /**
     * @param packedMeta packed word @return render layer ({@code 0..2}).
     */
    public static int renderLayer(int packedMeta) {
        return packedMeta & 0x3;
    }

    /**
     * @param packedMeta packed word @return alpha cutoff mode ({@code 0..3}).
     */
    public static int alphaCutoffMode(int packedMeta) {
        return (packedMeta >>> 2) & 0x3;
    }

    /**
     * @param packedMeta packed word @return {@code true} if double-sided.
     */
    public static boolean isDoubleSided(int packedMeta) {
        return (packedMeta & META_DOUBLE_SIDED) != 0;
    }

    /**
     * @param packedMeta packed word @return {@code true} if camera-relative (Stream 2).
     */
    public static boolean isCameraRelative(int packedMeta) {
        return (packedMeta & META_IS_CAMERA_RELATIVE) != 0;
    }

    /**
     * @param packedMeta packed word @return {@code true} if smooth {@code LightGrid} is enabled.
     */
    public static boolean useSmoothLightGrid(int packedMeta) {
        return (packedMeta & META_USE_SMOOTH_LIGHT_GRID) != 0;
    }

    /**
     * @param packedMeta packed word @return {@code true} if directional shading is disabled.
     */
    public static boolean disableDirShade(int packedMeta) {
        return (packedMeta & META_DISABLE_DIR_SHADE) != 0;
    }

    /**
     * @param packedMeta packed word @return normal direction hint ({@code 0..6}).
     */
    public static int normalDirHint(int packedMeta) {
        return (packedMeta >>> 8) & 0x7;
    }

    /**
     * @param packedMeta packed word @return {@code true} if explicit baked vertex light/shade is
     *     active.
     */
    public static boolean hasBakedVertexLight(int packedMeta) {
        return !isCameraRelative(packedMeta) && (packedMeta & META_HAS_BAKED_VERTEX_LIGHT) != 0;
    }

    /**
     * @param packedMeta packed word @return {@code true} if primitive is a native triangle.
     */
    public static boolean isTriangle(int packedMeta) {
        return (packedMeta & META_IS_TRIANGLE) != 0;
    }

    /**
     * @param packedMeta packed word @return {@code true} if {@link #META_STRUCTURAL_LATTICE}
     *     ({@code bit 13}) is set.
     */
    public static boolean isStructuralLattice(int packedMeta) {
        return !isCameraRelative(packedMeta) && (packedMeta & META_STRUCTURAL_LATTICE) != 0;
    }

    /**
     * @param packedMeta packed word @return {@code true} if {@link #META_EMISSIVE_PROTECT} ({@code
     *     bit 14}) is set.
     */
    public static boolean isEmissiveProtect(int packedMeta) {
        return !isCameraRelative(packedMeta) && (packedMeta & META_EMISSIVE_PROTECT) != 0;
    }

    /**
     * @param packedMeta packed word @return {@code true} if layer-scoped {@code bit 15} is set on a
     *     static quad.
     */
    public static boolean hasLayerFlag15(int packedMeta) {
        return !isCameraRelative(packedMeta) && (packedMeta & META_LAYER_FLAG_15) != 0;
    }

    /**
     * @param packedMeta packed word @return {@code true} if {@code LAYER_OPAQUE} Shell-1 backplate
     *     flag ({@code bit 15}) is set.
     */
    public static boolean isShell1Backplate(int packedMeta) {
        return hasLayerFlag15(packedMeta) && renderLayer(packedMeta) == LAYER_OPAQUE;
    }

    /**
     * @param packedMeta packed word @return {@code true} if {@code LAYER_CUTOUT} Shell-0 canopy
     *     flag ({@code bit 15}) is set.
     */
    public static boolean isShell0Canopy(int packedMeta) {
        return hasLayerFlag15(packedMeta) && renderLayer(packedMeta) == LAYER_CUTOUT;
    }

    /**
     * @param packedMeta packed word @return {@code true} if {@code LAYER_TRANSLUCENT} Way-A
     *     solid-alpha flag ({@code bit 15}) is set.
     */
    public static boolean isTranslucentSolidAlpha(int packedMeta) {
        return hasLayerFlag15(packedMeta) && renderLayer(packedMeta) == LAYER_TRANSLUCENT;
    }

    /**
     * @param packedMeta packed word @return {@code true} if Shell-1 porosity AO flag ({@code bit
     *     15} on {@code OPAQUE}) is set.
     */
    public static boolean hasShellPorosityAo(int packedMeta) {
        return isShell1Backplate(packedMeta);
    }

    /** Extracts the {@code BSK-on-80B} {@code u8 dSurv} survival key from a {@link GeneralQuad}. */
    public static int unpackSurvivalKey(GeneralQuad q) {
        return unpackSurvivalKey(q.packedMeta(), q.packedColor(), q.packedLight());
    }

    /** Extracts the {@code BSK-on-80B} {@code u8 dSurv} survival key from raw quad words. */
    public static int unpackSurvivalKey(int packedMeta, int packedColor, int packedLight) {
        if (isCameraRelative(packedMeta)) {
            return 0xFF;
        }
        if (renderLayer(packedMeta) != LAYER_TRANSLUCENT) {
            return (packedColor >>> 24) & 0xFF;
        }
        return normalDirHint(packedMeta) < NORMAL_DIR_HINT_OCT16
                ? ((packedLight >>> 24) & 0xFF)
                : 0xFF;
    }

    /**
     * Guarded {@code depthBiasTier} returning {@code 0} whenever {@code
     * hasBakedVertexLight(packedMeta)} is set.
     */
    public static int depthBiasTier(int packedMeta, int auxFlags) {
        return hasBakedVertexLight(packedMeta) ? 0 : depthBiasTier(auxFlags);
    }

    /**
     * @param packedMeta packed word @return raw 16-bit {@code packedMeta[31:16]} value.
     */
    public static int materialIdOrTexSlot(int packedMeta) {
        return (packedMeta >>> MATERIAL_OR_TEX_SLOT_SHIFT) & MATERIAL_OR_TEX_SLOT_MASK;
    }

    /**
     * @param packedMeta packed word @return 16-bit {@code materialId} (Stream 1), or {@code 0} for
     *     Stream 2.
     */
    public static int materialId(int packedMeta) {
        return !isCameraRelative(packedMeta) ? materialIdOrTexSlot(packedMeta) : 0;
    }

    /**
     * @param packedMeta packed word @return Tier B bindless texture slot (Stream 2), or {@code 0}
     *     for Stream 1.
     */
    public static int textureSlot(int packedMeta) {
        return isCameraRelative(packedMeta) ? materialIdOrTexSlot(packedMeta) : 0;
    }

    /**
     * Packs {@code auxFlags} from {@code overlayFlags}, {@code whiteFlashIntensity}, and {@code
     * depthBiasTier}.
     */
    public static int packAuxFlags(int overlayFlags, int whiteFlashIntensity, int depthBiasTier) {
        return GeneralQuadCodec.packAuxFlags(overlayFlags, whiteFlashIntensity, depthBiasTier);
    }

    /**
     * @param auxFlags packed {@code auxFlags} @return Stream 2 {@code overlayFlags} in {@code [0,
     *     15]}.
     */
    public static int overlayFlags(int auxFlags) {
        return (auxFlags >>> 16) & 0xF;
    }

    /**
     * @param auxFlags packed {@code auxFlags} @return white-flash intensity in {@code [0, 15]}.
     */
    public static int whiteFlashIntensity(int auxFlags) {
        return (auxFlags >>> 20) & 0xF;
    }

    /**
     * @param auxFlags packed {@code auxFlags} @return 4-bit {@code depthBiasTier} in {@code [0,
     *     15]}.
     */
    public static int depthBiasTier(int auxFlags) {
        return (auxFlags >>> 24) & 0xF;
    }

    /**
     * Packs RGBA8 color channels in little-endian order ({@code R[7:0], G[15:8], B[23:16],
     * A[31:24]}).
     */
    public static int packRgba8(int r, int g, int b, int a) {
        return GeneralQuadCodec.packRgba8(r, g, b, a);
    }

    /** Packs block light, sky light, and oct16 normal into {@code packedLight}. */
    public static int packBlockSkyLightAndOct16(int blockLight, int skyLight, int octX, int octY) {
        return GeneralQuadCodec.packBlockSkyLightAndOct16(blockLight, skyLight, octX, octY);
    }

    /**
     * Packs a 16-bit {@code cutoutMaskId} (for Stream 1 baked-vertex-light cutout quads) and oct16
     * normal.
     */
    public static int packCutoutMaskAndOct16(int cutoutMaskId, int octX, int octY) {
        return GeneralQuadCodec.packCutoutMaskAndOct16(cutoutMaskId, octX, octY);
    }

    /**
     * @param packedLight packed word @return low 16-bit {@code cutoutMaskId}.
     */
    public static int packedCutoutMaskId(int packedLight) {
        return packedLight & 0xFFFF;
    }

    /**
     * @param packedLight packed word @return octahedral normal X in {@code [0, 255]}.
     */
    public static int normalOctX(int packedLight) {
        return (packedLight >>> 16) & 0xFF;
    }

    /**
     * @param packedLight packed word @return octahedral normal Y in {@code [0, 255]}.
     */
    public static int normalOctY(int packedLight) {
        return (packedLight >>> 24) & 0xFF;
    }

    /**
     * Packs 4 per-vertex shade multipliers {@code (b0, b1, b2, b3)} in {@code [1, 255]} for Stream
     * 1 {@code BlockModelLighter} quads.
     */
    public static int packBakedVertexShade(int b0, int b1, int b2, int b3) {
        return GeneralQuadCodec.packBakedVertexShade(b0, b1, b2, b3);
    }

    /**
     * Packs 4 per-vertex light pairs {@code (bl[3:0] | sl[7:4])} for Stream 1 {@code
     * BlockModelLighter} quads.
     */
    public static int packBakedVertexLight(
            int bl0, int sl0, int bl1, int sl1, int bl2, int sl2, int bl3, int sl3) {
        return GeneralQuadCodec.packBakedVertexLight(bl0, sl0, bl1, sl1, bl2, sl2, bl3, sl3);
    }

    /**
     * Resolves the effective {@code cutoutMaskId} using explicit {@link #hasBakedVertexLight(int)}.
     */
    public static int resolveCutoutMaskId(
            GeneralQuad quad, IntUnaryOperator materialCutoutMaskLookup) {
        return GeneralQuadCodec.resolveCutoutMaskId(quad, materialCutoutMaskLookup);
    }

    /**
     * Returns whether a {@link GeneralQuad} is a Stream 1 {@link #LAYER_TRANSLUCENT} quad tagged
     * with {@link #TRANSLUCENT_NO_ZERO_ALPHA_TAG} so Stage 2 K-buffer insertion can skip redundant
     * texture alpha fetches.
     */
    public static boolean isTranslucentOpaqueAlpha(GeneralQuad quad) {
        return GeneralQuadCodec.isTranslucentOpaqueAlpha(quad);
    }

    /**
     * Writes a {@link GeneralQuad} in little-endian {@code std430} layout at {@code byteOffset}.
     */
    public static void writeTo(GeneralQuad quad, ByteBuffer buf, int byteOffset) {
        GeneralQuadCodec.writeTo(quad, buf, byteOffset);
    }

    /**
     * Reads a {@link GeneralQuad} from little-endian {@code std430} layout at {@code byteOffset}.
     */
    public static GeneralQuad readFrom(ByteBuffer buf, int byteOffset) {
        return GeneralQuadCodec.readFrom(buf, byteOffset);
    }
}
