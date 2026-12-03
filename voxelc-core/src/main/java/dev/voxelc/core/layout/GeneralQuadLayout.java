package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.function.IntUnaryOperator;

/**
 * {@code GeneralQuad} binary layout (80 bytes = 5x {@code float4}, 16-byte aligned, {@code std430})
 * for Stream 1 static and Stream 2 dynamic primitives matching Spec Section 2.4.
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
    /** Offset of {@code uint materialId} (4B). */
    public static final int OFFSET_MATERIAL_ID = 72;
    /** Offset of {@code uint animAndFlags} (4B). */
    public static final int OFFSET_ANIM_AND_FLAGS = 76;

    /** Render layer 0: opaque geometry. */
    public static final int LAYER_OPAQUE = 0;
    /** Render layer 1: alpha-tested cutout geometry. */
    public static final int LAYER_CUTOUT = 1;
    /** Render layer 2: translucent geometry (Bin 1 K-buffer). */
    public static final int LAYER_TRANSLUCENT = 2;
    /**
     * Stream 1 {@code packedLight[15:0]} tag on {@link #LAYER_TRANSLUCENT} quads indicating zero-hole
     * opaque-alpha sprites/fluids (e.g. ice, water) that can bypass Stage 2 alpha pruning.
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

    /** {@code packedMeta} bit 4: double-sided face. */
    public static final int META_DOUBLE_SIDED = 1 << 4;
    /** {@code packedMeta} bit 5: camera-relative coordinates (Stream 2). */
    public static final int META_IS_CAMERA_RELATIVE = 1 << 5;
    /** {@code packedMeta} bit 6: sample smooth 18^3 {@code LightGrid}. */
    public static final int META_USE_SMOOTH_LIGHT_GRID = 1 << 6;
    /** {@code packedMeta} bit 7: disable directional face shading. */
    public static final int META_DISABLE_DIR_SHADE = 1 << 7;
    /** {@code packedMeta} bit 12: native 3-vertex triangle primitive. */
    public static final int META_IS_TRIANGLE = 1 << 12;

    /** Bit shift of the low 3 bits of {@code lodProfileId} ({@code packedMeta[15:13]}). */
    public static final int CUTOUT_LOD_SHIFT = 13;
    /** Bit mask of the low 3 bits of {@code lodProfileId} ({@code packedMeta[15:13]}). */
    public static final int CUTOUT_LOD_MASK = 0x7;
    /** Reclaimed bit 11 carrying bit 3 of the 4-bit {@code lodProfileId} ({@code 0..15}). */
    public static final int LOD_PROFILE_HIGH_BIT = 1 << 11;
    /** Maximum 4-bit {@code lodProfileId} value ({@code 15}). */
    public static final int LOD_PROFILE_MAX = 0xF;

    /** {@code packedMeta} bit shift for Stream 1 pre-baked 2-bit {@code planeRank} ({@code [17:16]}). */
    public static final int LOD_PLANE_RANK_SHIFT = 16;
    /** Bit mask for Stream 1 2-bit {@code planeRank} ({@code 0..3}). */
    public static final int LOD_PLANE_RANK_MASK = 0x3;
    /** Maximum value for Stream 1 {@code planeRank}. */
    public static final int LOD_PLANE_RANK_MAX = 3;

    /** {@code packedMeta} bit shift for Stream 1 pre-baked 3-bit {@code facingGroup} ({@code [20:18]}). */
    public static final int LOD_FACING_GROUP_SHIFT = 18;
    /** Bit mask for Stream 1 3-bit {@code facingGroup} ({@code 0..7}). */
    public static final int LOD_FACING_GROUP_MASK = 0x7;
    /** Maximum value for Stream 1 {@code facingGroup}. */
    public static final int LOD_FACING_GROUP_MAX = 7;
    /** Stream 1 {@code facingGroup} value 6: diagonal X/Z plane A ({@code dx * dz >= 0}). */
    public static final int LOD_FACING_DIAGONAL_A = 6;
    /** Stream 1 {@code facingGroup} value 7: diagonal X/Z plane B ({@code dx * dz < 0}). */
    public static final int LOD_FACING_DIAGONAL_B = 7;

    /** {@code packedMeta} bit shift for Stream 1 pre-baked 8-bit {@code coherentHash} ({@code [28:21]}). */
    public static final int LOD_COHERENT_HASH_SHIFT = 21;
    /** Bit mask for Stream 1 8-bit {@code coherentHash} ({@code 0..255}). */
    public static final int LOD_COHERENT_HASH_MASK = 0xFF;
    /** Maximum value for Stream 1 {@code coherentHash}. */
    public static final int LOD_COHERENT_HASH_MAX = 255;

    /** {@code packedMeta} bit 29 (Stream 1 only): quad belongs to a stretchable full-cell 1D chain. */
    public static final int META_LOD_CAN_STRETCH = 1 << 29;
    /** {@code packedMeta} bit 30 (Stream 1 only): apply solidify fog pre-blend / hole RGB fallback. */
    public static final int META_LOD_SOLIDIFY_PREBLEND = 1 << 30;
    /** {@code packedMeta} bit 31 (Stream 1 only): quad is on the outer volumetric boundary shell. */
    public static final int META_LOD_IS_OUTER_SHELL = 1 << 31;

    /** Cutout LOD tag 0: Protected / Default (glass, bars, colliding, dynamic, unknown). */
    public static final int CUTOUT_LOD_PROTECTED = 0;
    /** Cutout LOD tag 1: Volumetric high-fill Shell 0 (outer skin, eligible for opaque promotion). */
    public static final int CUTOUT_LOD_SHELL_0 = 1;
    /** Cutout LOD tag 2: Volumetric high-fill Shell 1 (1 block deep inside volume). */
    public static final int CUTOUT_LOD_SHELL_1 = 2;
    /** Cutout LOD tag 3: Volumetric high-fill Shell 2 (2 blocks deep inside volume). */
    public static final int CUTOUT_LOD_SHELL_2 = 3;
    /** Cutout LOD tag 4: Volumetric high-fill Shell 3 (3 blocks deep inside volume). */
    public static final int CUTOUT_LOD_SHELL_3 = 4;
    /** Cutout LOD tag 5: Non-solid foliage/decoration clutter (cross 2->1->0 / distance-thinned). */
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
    /** Micro-LOD profile 10: Stained glass outer skin (extreme far/sub-pixel Bin 1 -> Bin 0 solidify). */
    public static final int LOD_PROFILE_STAINED_GLASS_OUTER = 10;
    /** Micro-LOD profile 11: Stained glass inner multi-layer shell (mid-distance cull). */
    public static final int LOD_PROFILE_STAINED_GLASS_INNER = 11;
    /** Micro-LOD profile 12: Cross/X vertical 1D chain (sugar cane, weeping/twisting vines: cross + chain). */
    public static final int LOD_PROFILE_CROSS_CHAIN_1D = 12;
    /** Micro-LOD profile 13: Translucent water fluid (extreme far Bin 1 -> Bin 0 solidification). */
    public static final int LOD_PROFILE_FLUID_WATER = 13;
    /** Micro-LOD profile 14: Emissive multi-plane (fire / soul fire: progressive plane reduction, never culled). */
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

    private GeneralQuadLayout() {
    }

    /**
     * Immutable CPU mirror of the 80-byte {@code GeneralQuad} GPU struct.
     *
     * @param originX      vertex {@code p0.x}
     * @param originY      vertex {@code p0.y}
     * @param originZ      vertex {@code p0.z}
     * @param packedMeta   packed metadata bitfield
     * @param edgeUX       vector {@code (p1 - p0).x}
     * @param edgeUY       vector {@code (p1 - p0).y}
     * @param edgeUZ       vector {@code (p1 - p0).z}
     * @param packedColor  little-endian RGBA8 color
     * @param edgeVX       vector {@code (p3 - p0).x} (or {@code p2 - p0} when triangle)
     * @param edgeVY       vector {@code (p3 - p0).y}
     * @param edgeVZ       vector {@code (p3 - p0).z}
     * @param packedLight  light/cutoutMaskId in {@code [15:0]} and oct16 normal in {@code [31:16]}
     * @param uvOriginU    atlas U at {@code (0, 0)}
     * @param uvOriginV    atlas V at {@code (0, 0)}
     * @param uvAxisUU     affine U delta along {@code edgeU}
     * @param uvAxisUV     affine V delta along {@code edgeU}
     * @param uvAxisVU     affine U delta along {@code edgeV}
     * @param uvAxisVV     affine V delta along {@code edgeV}
     * @param materialId   material ID or 4x uint8 baked vertex shade multipliers
     * @param animAndFlags anim slot + overlay/AO flags or 4x uint8 baked vertex light
     */
    public record GeneralQuad(
            float originX, float originY, float originZ,
            int packedMeta,
            float edgeUX, float edgeUY, float edgeUZ,
            int packedColor,
            float edgeVX, float edgeVY, float edgeVZ,
            int packedLight,
            float uvOriginU, float uvOriginV,
            float uvAxisUU, float uvAxisUV,
            float uvAxisVU, float uvAxisVV,
            int materialId,
            int animAndFlags
    ) {
    }

    /**
     * Packs {@code packedMeta} bitfields matching Spec Section 2.4.
     *
     * @param renderLayer        {@code 0=OPAQUE, 1=CUTOUT, 2=TRANSLUCENT}
     * @param alphaCutoffMode    {@code 0=NONE, 1=0.1, 2=0.5, 3=DITHER}
     * @param doubleSided        double-sided flag
     * @param isCameraRelative   camera-relative coordinate flag (Stream 2)
     * @param useSmoothLightGrid smooth {@code LightGrid} sampling flag
     * @param disableDirShade    disable directional shading flag
     * @param normalDirHint      {@code 0..5} cardinal direction or {@code 6} for oct16
     * @param isTriangle         native 3-vertex triangle flag
     * @param textureSlot        bindless texture slot ({@code 0..65,535}, {@code 0 = uBlockAtlas})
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
            boolean isTriangle,
            int textureSlot
    ) {
        return packMeta(
                renderLayer,
                alphaCutoffMode,
                doubleSided,
                isCameraRelative,
                useSmoothLightGrid,
                disableDirShade,
                normalDirHint,
                isTriangle,
                CUTOUT_LOD_PROTECTED,
                textureSlot
        );
    }

    /**
     * Packs {@code packedMeta} bitfields including {@code cutoutLodTag} in {@code [15:13]}.
     *
     * @param renderLayer        {@code 0=OPAQUE, 1=CUTOUT, 2=TRANSLUCENT}
     * @param alphaCutoffMode    {@code 0=NONE, 1=0.1, 2=0.5, 3=DITHER}
     * @param doubleSided        double-sided flag
     * @param isCameraRelative   camera-relative coordinate flag (Stream 2)
     * @param useSmoothLightGrid smooth {@code LightGrid} sampling flag
     * @param disableDirShade    disable directional shading flag
     * @param normalDirHint      {@code 0..5} cardinal direction or {@code 6} for oct16
     * @param isTriangle         native 3-vertex triangle flag
     * @param cutoutLodTag       3-bit Cutout LOD tag ({@code 0..7})
     * @param textureSlot        bindless texture slot ({@code 0..65,535}, {@code 0 = uBlockAtlas})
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
            boolean isTriangle,
            int cutoutLodTag,
            int textureSlot
    ) {
        LayoutBuffers.requireRange("renderLayer", renderLayer, 0, 2);
        LayoutBuffers.requireRange("alphaCutoffMode", alphaCutoffMode, 0, 3);
        LayoutBuffers.requireRange("normalDirHint", normalDirHint, 0, 6);
        LayoutBuffers.requireRange("cutoutLodTag", cutoutLodTag, 0, LOD_PROFILE_MAX);
        LayoutBuffers.requireRange("textureSlot", textureSlot, 0, 0xFFFF);
        int highProfileBit = (cutoutLodTag & 0x8) != 0 ? LOD_PROFILE_HIGH_BIT : 0;
        return renderLayer
                | (alphaCutoffMode << 2)
                | (doubleSided ? META_DOUBLE_SIDED : 0)
                | (isCameraRelative ? META_IS_CAMERA_RELATIVE : 0)
                | (useSmoothLightGrid ? META_USE_SMOOTH_LIGHT_GRID : 0)
                | (disableDirShade ? META_DISABLE_DIR_SHADE : 0)
                | ((normalDirHint & 0x7) << 8)
                | highProfileBit
                | (isTriangle ? META_IS_TRIANGLE : 0)
                | ((cutoutLodTag & CUTOUT_LOD_MASK) << CUTOUT_LOD_SHIFT)
                | (textureSlot << 16);
    }

    /**
     * Packs {@code packedLight} for generalized X/Y/Z 1D continuous chain quads
     * ({@link #CUTOUT_LOD_VINE}, strictly guarded by {@code dirHint < 6}):
     * {@code [15:0]=cutoutMaskId, [19:16]=rank, [23:20]=remaining, [25:24]=axis, [31:26]=strandHash6}.
     */
    public static int packChain1dLight(
            int cutoutMaskId, int rankFromStart, int remainingCount, int chainAxis, int strandHash6) {
        LayoutBuffers.requireRange("chainAxis", chainAxis, 0, 3);
        return (cutoutMaskId & 0xFFFF)
                | ((rankFromStart & 0xF) << 16)
                | ((remainingCount & 0xF) << 20)
                | ((chainAxis & 0x3) << 24)
                | ((strandHash6 & 0x3F) << 26);
    }

    /** @return packed {@code packedLight} word for vertical Y-axis {@link #CUTOUT_LOD_VINE} quads. */
    public static int packVineChainLight(int cutoutMaskId, int rankFromTop, int belowCount, int colId) {
        return packChain1dLight(cutoutMaskId, rankFromTop, belowCount, CHAIN_AXIS_Y, colId & 0x3F);
    }

    /** @param packedLight packed word @return 4-bit rank from chain start ({@code 0..15}). */
    public static int chain1dRank(int packedLight) {
        return (packedLight >>> 16) & 0xF;
    }

    /** @param packedLight packed word @return 4-bit remaining quads after this quad ({@code 0..15}). */
    public static int chain1dRemaining(int packedLight) {
        return (packedLight >>> 20) & 0xF;
    }

    /** @param packedLight packed word @return 2-bit chain axis ({@code 0=Y, 1=X, 2=Z}). */
    public static int chain1dAxis(int packedLight) {
        return (packedLight >>> 24) & 0x3;
    }

    /** @param packedLight packed word @return 6-bit per-strand hash ({@code 0..63}). */
    public static int chain1dStrandHash(int packedLight) {
        return (packedLight >>> 26) & 0x3F;
    }

    /** @param packedMeta packed word @return render layer ({@code 0..2}). */
    public static int renderLayer(int packedMeta) {
        return packedMeta & 0x3;
    }

    /** @param packedMeta packed word @return alpha cutoff mode ({@code 0..3}). */
    public static int alphaCutoffMode(int packedMeta) {
        return (packedMeta >>> 2) & 0x3;
    }

    /** @param packedMeta packed word @return {@code true} if double-sided. */
    public static boolean isDoubleSided(int packedMeta) {
        return (packedMeta & META_DOUBLE_SIDED) != 0;
    }

    /** @param packedMeta packed word @return {@code true} if camera-relative (Stream 2). */
    public static boolean isCameraRelative(int packedMeta) {
        return (packedMeta & META_IS_CAMERA_RELATIVE) != 0;
    }

    /** @param packedMeta packed word @return {@code true} if smooth {@code LightGrid} is enabled. */
    public static boolean useSmoothLightGrid(int packedMeta) {
        return (packedMeta & META_USE_SMOOTH_LIGHT_GRID) != 0;
    }

    /** @param packedMeta packed word @return {@code true} if directional shading is disabled. */
    public static boolean disableDirShade(int packedMeta) {
        return (packedMeta & META_DISABLE_DIR_SHADE) != 0;
    }

    /** @param packedMeta packed word @return normal direction hint ({@code 0..6}). */
    public static int normalDirHint(int packedMeta) {
        return (packedMeta >>> 8) & 0x7;
    }

    /** @param packedMeta packed word @return {@code true} if primitive is a native triangle. */
    public static boolean isTriangle(int packedMeta) {
        return (packedMeta & META_IS_TRIANGLE) != 0;
    }

    /** @param packedMeta packed word @return 4-bit Micro-LOD profile ID ({@code 0..15}). */
    public static int lodProfileId(int packedMeta) {
        int low = (packedMeta >>> CUTOUT_LOD_SHIFT) & CUTOUT_LOD_MASK;
        int high = (packedMeta & LOD_PROFILE_HIGH_BIT) != 0 ? 0x8 : 0;
        return low | high;
    }

    /** @param packedMeta packed word @return 4-bit Cutout/Micro-LOD profile ID ({@code 0..15}). */
    public static int cutoutLodTag(int packedMeta) {
        return lodProfileId(packedMeta);
    }

    /** @param packedMeta packed word @return bindless texture slot ({@code 0..65,535}, Stream 2 only). */
    public static int textureSlot(int packedMeta) {
        return (packedMeta >>> 16) & 0xFFFF;
    }

    /**
     * Packs the 16-bit Stream 1 CPU-prebaked LOD topology payload stored in {@code packedMeta[31:16]}
     * (Stream 1 static world quads always use {@code uBlockAtlas} slot 0).
     *
     * @param planeRank        2-bit collapse priority rank ({@code 0..3})
     * @param facingGroup      3-bit orientation group ({@code 0..5 = cardinal, 6/7 = diagonal A/B})
     * @param coherentHash     8-bit block/strand-coherent deterministic hash ({@code 0..255})
     * @param canStretch       {@code true} when quad is part of a full-cell continuous 1D chain
     * @param solidifyPreblend {@code true} when solidify fog pre-blend / hole fallback applies
     * @param isOuterShell     {@code true} for outer boundary shell faces
     * @return unsigned 16-bit value for {@code packedMeta[31:16]}
     */
    public static int packStream1LodMeta(
            int planeRank,
            int facingGroup,
            int coherentHash,
            boolean canStretch,
            boolean solidifyPreblend,
            boolean isOuterShell
    ) {
        LayoutBuffers.requireRange("planeRank", planeRank, 0, LOD_PLANE_RANK_MAX);
        LayoutBuffers.requireRange("facingGroup", facingGroup, 0, LOD_FACING_GROUP_MAX);
        LayoutBuffers.requireRange("coherentHash", coherentHash, 0, LOD_COHERENT_HASH_MAX);
        return (planeRank & LOD_PLANE_RANK_MASK)
                | ((facingGroup & LOD_FACING_GROUP_MASK) << (LOD_FACING_GROUP_SHIFT - LOD_PLANE_RANK_SHIFT))
                | ((coherentHash & LOD_COHERENT_HASH_MASK) << (LOD_COHERENT_HASH_SHIFT - LOD_PLANE_RANK_SHIFT))
                | (canStretch ? (1 << 13) : 0)
                | (solidifyPreblend ? (1 << 14) : 0)
                | (isOuterShell ? (1 << 15) : 0);
    }

    /**
     * Replaces {@code packedMeta[31:16]} on a Stream 1 quad with the given CPU-prebaked LOD bits
     * while preserving {@code packedMeta[15:0]}.
     *
     * @param packedMeta       existing low 16 bits of {@code packedMeta}
     * @param planeRank        2-bit collapse priority rank ({@code 0..3})
     * @param facingGroup      3-bit orientation group ({@code 0..7})
     * @param coherentHash     8-bit block/strand-coherent hash ({@code 0..255})
     * @param canStretch       stretch eligibility bit
     * @param solidifyPreblend solidify pre-blend / hole fallback bit
     * @param isOuterShell     outer shell bit
     * @return updated 32-bit {@code packedMeta}
     */
    public static int withStream1LodMeta(
            int packedMeta,
            int planeRank,
            int facingGroup,
            int coherentHash,
            boolean canStretch,
            boolean solidifyPreblend,
            boolean isOuterShell
    ) {
        int upper16 = packStream1LodMeta(
                planeRank, facingGroup, coherentHash, canStretch, solidifyPreblend, isOuterShell);
        return (packedMeta & 0xFFFF) | (upper16 << 16);
    }

    /** @param packedMeta Stream 1 packed word @return pre-baked 2-bit {@code planeRank} ({@code 0..3}). */
    public static int lodPlaneRank(int packedMeta) {
        return (packedMeta >>> LOD_PLANE_RANK_SHIFT) & LOD_PLANE_RANK_MASK;
    }

    /** @param packedMeta Stream 1 packed word @return pre-baked 3-bit {@code facingGroup} ({@code 0..7}). */
    public static int lodFacingGroup(int packedMeta) {
        return (packedMeta >>> LOD_FACING_GROUP_SHIFT) & LOD_FACING_GROUP_MASK;
    }

    /** @param packedMeta Stream 1 packed word @return pre-baked 8-bit {@code coherentHash} ({@code 0..255}). */
    public static int lodCoherentHash(int packedMeta) {
        return (packedMeta >>> LOD_COHERENT_HASH_SHIFT) & LOD_COHERENT_HASH_MASK;
    }

    /** @param packedMeta Stream 1 packed word @return {@code true} if 1D chain stretching is permitted. */
    public static boolean lodCanStretch(int packedMeta) {
        return (packedMeta & META_LOD_CAN_STRETCH) != 0;
    }

    /** @param packedMeta Stream 1 packed word @return {@code true} if solidify pre-blend is active. */
    public static boolean lodSolidifyPreblend(int packedMeta) {
        return (packedMeta & META_LOD_SOLIDIFY_PREBLEND) != 0;
    }

    /** @param packedMeta Stream 1 packed word @return {@code true} if marked as outer shell face. */
    public static boolean lodIsOuterShell(int packedMeta) {
        return (packedMeta & META_LOD_IS_OUTER_SHELL) != 0;
    }

    /**
     * Packs RGBA8 color channels in little-endian order ({@code R[7:0], G[15:8], B[23:16], A[31:24]}).
     *
     * @param r red in {@code [0, 255]}
     * @param g green in {@code [0, 255]}
     * @param b blue in {@code [0, 255]}
     * @param a alpha in {@code [0, 255]}
     * @return packed RGBA8 word
     */
    public static int packRgba8(int r, int g, int b, int a) {
        LayoutBuffers.requireRange("r", r, 0, 255);
        LayoutBuffers.requireRange("g", g, 0, 255);
        LayoutBuffers.requireRange("b", b, 0, 255);
        LayoutBuffers.requireRange("a", a, 0, 255);
        return r | (g << 8) | (b << 16) | (a << 24);
    }

    /**
     * Packs block light, sky light, and oct16 normal into {@code packedLight}.
     *
     * @param blockLight block light in {@code [0, 15]}
     * @param skyLight   sky light in {@code [0, 15]}
     * @param octX       octahedral normal X in {@code [0, 255]}
     * @param octY       octahedral normal Y in {@code [0, 255]}
     * @return packed {@code packedLight} word
     */
    public static int packBlockSkyLightAndOct16(int blockLight, int skyLight, int octX, int octY) {
        LayoutBuffers.requireRange("blockLight", blockLight, 0, 15);
        LayoutBuffers.requireRange("skyLight", skyLight, 0, 15);
        LayoutBuffers.requireRange("octX", octX, 0, 255);
        LayoutBuffers.requireRange("octY", octY, 0, 255);
        return blockLight | (skyLight << 8) | (octX << 16) | (octY << 24);
    }

    /**
     * Packs a 16-bit {@code cutoutMaskId} (for Stream 1 baked-vertex-light cutout quads) and oct16 normal.
     *
     * @param cutoutMaskId 16-bit {@code CutoutAlphaMask} ID ({@code 0 = none})
     * @param octX         octahedral normal X in {@code [0, 255]}
     * @param octY         octahedral normal Y in {@code [0, 255]}
     * @return packed {@code packedLight} word
     */
    public static int packCutoutMaskAndOct16(int cutoutMaskId, int octX, int octY) {
        LayoutBuffers.requireRange("cutoutMaskId", cutoutMaskId, 0, 0xFFFF);
        LayoutBuffers.requireRange("octX", octX, 0, 255);
        LayoutBuffers.requireRange("octY", octY, 0, 255);
        return cutoutMaskId | (octX << 16) | (octY << 24);
    }

    /** @param packedLight packed word @return low 16-bit {@code cutoutMaskId}. */
    public static int packedCutoutMaskId(int packedLight) {
        return packedLight & 0xFFFF;
    }

    /** @param packedLight packed word @return octahedral normal X in {@code [0, 255]}. */
    public static int normalOctX(int packedLight) {
        return (packedLight >>> 16) & 0xFF;
    }

    /** @param packedLight packed word @return octahedral normal Y in {@code [0, 255]}. */
    public static int normalOctY(int packedLight) {
        return (packedLight >>> 24) & 0xFF;
    }

    /**
     * Packs 4 per-vertex shade multipliers {@code (b0, b1, b2, b3)} in {@code [1, 255]} for Stream 1
     * {@code BlockModelLighter} quads.
     *
     * @param b0 corner 0 shade in {@code [1, 255]}
     * @param b1 corner 1 shade in {@code [1, 255]}
     * @param b2 corner 2 shade in {@code [1, 255]}
     * @param b3 corner 3 shade in {@code [1, 255]}
     * @return packed 32-bit shade word stored in {@code materialId}
     */
    public static int packBakedVertexShade(int b0, int b1, int b2, int b3) {
        LayoutBuffers.requireRange("b0", b0, 1, 255);
        LayoutBuffers.requireRange("b1", b1, 1, 255);
        LayoutBuffers.requireRange("b2", b2, 1, 255);
        LayoutBuffers.requireRange("b3", b3, 1, 255);
        return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
    }

    /**
     * Packs 4 per-vertex light pairs {@code (bl[3:0] | sl[7:4])} for Stream 1 {@code BlockModelLighter} quads.
     *
     * @param bl0 corner 0 block light {@code [0, 15]}
     * @param sl0 corner 0 sky light {@code [0, 15]}
     * @param bl1 corner 1 block light {@code [0, 15]}
     * @param sl1 corner 1 sky light {@code [0, 15]}
     * @param bl2 corner 2 block light {@code [0, 15]}
     * @param sl2 corner 2 sky light {@code [0, 15]}
     * @param bl3 corner 3 block light {@code [0, 15]}
     * @param sl3 corner 3 sky light {@code [0, 15]}
     * @return packed 32-bit vertex light word stored in {@code animAndFlags}
     */
    public static int packBakedVertexLight(
            int bl0, int sl0, int bl1, int sl1, int bl2, int sl2, int bl3, int sl3
    ) {
        int c0 = packNibbleLight(bl0, sl0);
        int c1 = packNibbleLight(bl1, sl1);
        int c2 = packNibbleLight(bl2, sl2);
        int c3 = packNibbleLight(bl3, sl3);
        return c0 | (c1 << 8) | (c2 << 16) | (c3 << 24);
    }

    private static int packNibbleLight(int blockLight, int skyLight) {
        LayoutBuffers.requireRange("blockLight", blockLight, 0, 15);
        LayoutBuffers.requireRange("skyLight", skyLight, 0, 15);
        return blockLight | (skyLight << 4);
    }

    /**
     * Returns {@code true} if the quad carries Stream 1 {@code BlockModelLighter} baked per-vertex light
     * and shade multipliers.
     *
     * @param packedMeta {@code GeneralQuad.packedMeta}
     * @param materialId {@code GeneralQuad.materialId}
     * @return {@code true} when baked per-vertex light overload is active
     */
    public static boolean hasBakedVertexLight(int packedMeta, int materialId) {
        return !isCameraRelative(packedMeta) && !useSmoothLightGrid(packedMeta) && materialId != 0;
    }

    /**
     * Resolves the effective {@code cutoutMaskId} per Spec Section 2.4's Cutout Mask ID Resolution Contract.
     *
     * @param quad                     general quad
     * @param materialCutoutMaskLookup lookup returning {@code materials[materialId].cutoutMaskId}
     * @return resolved {@code cutoutMaskId} ({@code 0} = none)
     */
    public static int resolveCutoutMaskId(GeneralQuad quad, IntUnaryOperator materialCutoutMaskLookup) {
        Objects.requireNonNull(quad, "quad");
        Objects.requireNonNull(materialCutoutMaskLookup, "materialCutoutMaskLookup");
        if (hasBakedVertexLight(quad.packedMeta(), quad.materialId())) {
            return packedCutoutMaskId(quad.packedLight());
        }
        return materialCutoutMaskLookup.applyAsInt(quad.materialId());
    }

    /**
     * Returns whether a {@link GeneralQuad} is a Stream 1 {@link #LAYER_TRANSLUCENT} quad tagged
     * with {@link #TRANSLUCENT_NO_ZERO_ALPHA_TAG} so Stage 2 K-buffer insertion can skip redundant
     * texture alpha fetches.
     */
    public static boolean isTranslucentOpaqueAlpha(GeneralQuad quad) {
        Objects.requireNonNull(quad, "quad");
        int meta = quad.packedMeta();
        return !isCameraRelative(meta)
                && renderLayer(meta) == LAYER_TRANSLUCENT
                && alphaCutoffMode(meta) == ALPHA_CUTOFF_NONE
                && (useSmoothLightGrid(meta) || hasBakedVertexLight(meta, quad.materialId()))
                && ((quad.packedColor() >>> 24) & 0xFF) != 0
                && packedCutoutMaskId(quad.packedLight()) != 0;
    }

    /**
     * Writes a {@link GeneralQuad} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param quad       quad to serialize
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(GeneralQuad quad, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(quad, "quad");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putFloat(byteOffset + OFFSET_ORIGIN, quad.originX());
        buf.putFloat(byteOffset + OFFSET_ORIGIN + 4, quad.originY());
        buf.putFloat(byteOffset + OFFSET_ORIGIN + 8, quad.originZ());
        buf.putInt(byteOffset + OFFSET_PACKED_META, quad.packedMeta());
        buf.putFloat(byteOffset + OFFSET_EDGE_U, quad.edgeUX());
        buf.putFloat(byteOffset + OFFSET_EDGE_U + 4, quad.edgeUY());
        buf.putFloat(byteOffset + OFFSET_EDGE_U + 8, quad.edgeUZ());
        buf.putInt(byteOffset + OFFSET_PACKED_COLOR, quad.packedColor());
        buf.putFloat(byteOffset + OFFSET_EDGE_V, quad.edgeVX());
        buf.putFloat(byteOffset + OFFSET_EDGE_V + 4, quad.edgeVY());
        buf.putFloat(byteOffset + OFFSET_EDGE_V + 8, quad.edgeVZ());
        buf.putInt(byteOffset + OFFSET_PACKED_LIGHT, quad.packedLight());
        buf.putFloat(byteOffset + OFFSET_UV_ORIGIN, quad.uvOriginU());
        buf.putFloat(byteOffset + OFFSET_UV_ORIGIN + 4, quad.uvOriginV());
        buf.putFloat(byteOffset + OFFSET_UV_AXIS_U, quad.uvAxisUU());
        buf.putFloat(byteOffset + OFFSET_UV_AXIS_U + 4, quad.uvAxisUV());
        buf.putFloat(byteOffset + OFFSET_UV_AXIS_V, quad.uvAxisVU());
        buf.putFloat(byteOffset + OFFSET_UV_AXIS_V + 4, quad.uvAxisVV());
        buf.putInt(byteOffset + OFFSET_MATERIAL_ID, quad.materialId());
        buf.putInt(byteOffset + OFFSET_ANIM_AND_FLAGS, quad.animAndFlags());
    }

    /**
     * Reads a {@link GeneralQuad} from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link GeneralQuad}
     */
    public static GeneralQuad readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new GeneralQuad(
                buf.getFloat(byteOffset + OFFSET_ORIGIN),
                buf.getFloat(byteOffset + OFFSET_ORIGIN + 4),
                buf.getFloat(byteOffset + OFFSET_ORIGIN + 8),
                buf.getInt(byteOffset + OFFSET_PACKED_META),
                buf.getFloat(byteOffset + OFFSET_EDGE_U),
                buf.getFloat(byteOffset + OFFSET_EDGE_U + 4),
                buf.getFloat(byteOffset + OFFSET_EDGE_U + 8),
                buf.getInt(byteOffset + OFFSET_PACKED_COLOR),
                buf.getFloat(byteOffset + OFFSET_EDGE_V),
                buf.getFloat(byteOffset + OFFSET_EDGE_V + 4),
                buf.getFloat(byteOffset + OFFSET_EDGE_V + 8),
                buf.getInt(byteOffset + OFFSET_PACKED_LIGHT),
                buf.getFloat(byteOffset + OFFSET_UV_ORIGIN),
                buf.getFloat(byteOffset + OFFSET_UV_ORIGIN + 4),
                buf.getFloat(byteOffset + OFFSET_UV_AXIS_U),
                buf.getFloat(byteOffset + OFFSET_UV_AXIS_U + 4),
                buf.getFloat(byteOffset + OFFSET_UV_AXIS_V),
                buf.getFloat(byteOffset + OFFSET_UV_AXIS_V + 4),
                buf.getInt(byteOffset + OFFSET_MATERIAL_ID),
                buf.getInt(byteOffset + OFFSET_ANIM_AND_FLAGS)
        );
    }
}
