module v2_types;

// Authoritative std430 GPU structs and bitfield contracts (Spec 2.1 - 2.8, 3.3).
// Every struct size and ArrayStride MUST match Java codecs and SPIR-V contract tests.

// --- PrimId Constants & Bitfields (Spec 2.1) ---
public static const uint PRIM_STREAM_STATIC_VOXEL = 0u;
public static const uint PRIM_STREAM_STATIC_GENERAL = 1u;
public static const uint PRIM_STREAM_DYNAMIC_GENERAL = 2u;
public static const uint PRIM_STREAM_RESERVED = 3u;
public static const uint EMPTY_PRIM_ID = 0xFFFFFFFFu;
public static const uint EMPTY_PAYLOAD_HI8 = 0xFFu;
public static const uint64_t EMPTY_VIS_PAYLOAD_40 = 0xFFFFFFFFFFULL;

// --- Render Layer & Alpha Cutoff Constants (Spec 2.4) ---
public static const uint RENDER_LAYER_OPAQUE = 0u;
public static const uint RENDER_LAYER_CUTOUT = 1u;
public static const uint RENDER_LAYER_TRANSLUCENT = 2u;

public static const uint ALPHA_CUTOFF_NONE = 0u;
public static const uint ALPHA_CUTOFF_0_1 = 1u;
public static const uint ALPHA_CUTOFF_0_5 = 2u;
public static const uint ALPHA_CUTOFF_DITHER = 3u;

// --- Stream 1 Topology & Protected Bit Constants ---
public static const uint CUTOUT_LOD_PROTECTED = 0u;

public static const uint LOD_FACING_DIAG_A = 6u;
public static const uint LOD_FACING_DIAG_B = 7u;

public static const uint CHAIN_AXIS_Y = 0u;
public static const uint CHAIN_AXIS_X = 1u;
public static const uint CHAIN_AXIS_Z = 2u;

public static const uint CUTOUT_LOD_FLAG_ENABLED = 1u;
public static const uint CUTOUT_LOD_FLAG_DISTANCE_CULL = 2u;
public static const uint CUTOUT_LOD_FLAG_OPAQUE_PROMO = 4u;
public static const uint CUTOUT_LOD_FLAG_OVERLAY_CULL = 8u;

public static const uint LOD_ACTION_ENABLED = 1u << 0u;
public static const uint LOD_ACTION_SHELL_CULL = 1u << 1u;
public static const uint LOD_ACTION_PLANE_COLLAPSE = 1u << 2u;
public static const uint LOD_ACTION_CHAIN_STRETCH = 1u << 3u;
public static const uint LOD_ACTION_SOLIDIFY_OPAQUE = 1u << 4u;
public static const uint LOD_ACTION_HOLE_RGB_FALLBACK = 1u << 5u;
public static const uint LOD_ACTION_FAR_CULL = 1u << 6u;
public static const uint LOD_ACTION_SUBPIXEL_CULL = 1u << 7u;

public static const uint PLANE_COLLAPSE_NONE = 0u;
public static const uint PLANE_COLLAPSE_CROSS = 1u;
public static const uint PLANE_COLLAPSE_CROP_GRID = 2u;
public static const uint PLANE_COLLAPSE_MULTIPLANE = 3u;

// --- Material Tint Types (Spec 2.6) ---
public static const uint TINT_NONE = 0u;
public static const uint TINT_GRASS = 1u;
public static const uint TINT_FOLIAGE = 2u;
public static const uint TINT_DRY_FOLIAGE = 3u;
public static const uint TINT_WATER = 4u;
public static const uint TINT_CONSTANT = 5u;
public static const uint TINT_GRASS_SIDE = 6u;

// --- QuadData Flags (Spec 2.2) ---
public static const uint QUAD_FLAG_BIOME_TINT = 1u;

// --- 40-Bit VisPayload Helpers ([DEC-20261207-02]: [39:38]=stream, [37:16]=22b ownerSlot, [15:0]=16b localIndex) ---
// Returned as uint2(lo32, hi8) for zero-overhead register passing and STG.E.64 coalesced storage.
public uint2 packStaticPayload40(uint streamType, uint ownerSlot, uint localIndex)
{
    let lo32 = ((ownerSlot & 0xFFFFu) << 16u) | (localIndex & 0xFFFFu);
    let hi8 = ((streamType & 0x3u) << 6u) | ((ownerSlot >> 16u) & 0x3Fu);
    return uint2(lo32, hi8);
}

public uint2 packDynamicPayload40(uint dynamicIndex)
{
    return uint2(dynamicIndex, PRIM_STREAM_DYNAMIC_GENERAL << 6u);
}

public uint unpackPayloadStreamType(uint payloadHi8)
{
    return (payloadHi8 >> 6u) & 0x3u;
}

public uint unpackPayloadStreamType(uint2 payload40)
{
    return unpackPayloadStreamType(payload40.y);
}

public uint unpackPayloadOwnerSlot(uint payloadLo32, uint payloadHi8)
{
    return ((payloadHi8 & 0x3Fu) << 16u) | ((payloadLo32 >> 16u) & 0xFFFFu);
}

public uint unpackPayloadOwnerSlot(uint2 payload40)
{
    return unpackPayloadOwnerSlot(payload40.x, payload40.y);
}

public uint unpackPayloadLocalIndex(uint payloadLo32)
{
    return payloadLo32 & 0xFFFFu;
}

public uint unpackPayloadLocalIndex(uint2 payload40)
{
    return unpackPayloadLocalIndex(payload40.x);
}

public uint unpackPayloadDynamicIndex(uint payloadLo32)
{
    return payloadLo32;
}

public uint unpackPayloadDynamicIndex(uint2 payload40)
{
    return payload40.x;
}

// --- 2.2 QuadData (8 Bytes, std430 ArrayStride = 8) ---
public struct QuadData
{
    public uint word0;
    public uint word1;
};

public uint3 unpackQuadPos(QuadData q)
{
    return uint3(q.word0 & 0xFu, (q.word0 >> 4u) & 0xFu, (q.word0 >> 8u) & 0xFu);
}

public uint2 unpackQuadSize(QuadData q)
{
    return uint2(((q.word0 >> 12u) & 0xFu) + 1u, ((q.word0 >> 16u) & 0xFu) + 1u);
}

public uint unpackQuadDir(QuadData q)
{
    return (q.word0 >> 20u) & 0x7u;
}

public uint unpackQuadCornerAoBits(QuadData q)
{
    return (q.word0 >> 23u) & 0xFFu;
}

public uint unpackQuadFlags(QuadData q)
{
    return (q.word0 >> 31u) & 0x1u;
}

public uint unpackQuadMaterialId(QuadData q)
{
    return q.word1 & 0xFFFFu;
}

public bool isQuadCenterOccluded(QuadData q)
{
    return ((q.word1 >> 16u) & 0x1u) != 0u;
}

public bool isQuadFloraSplat(QuadData q)
{
    return ((q.word1 >> 17u) & 0x1u) != 0u;
}

public uint unpackQuadTopDrop4(QuadData q)
{
    return (q.word1 >> 18u) & 0xFu;
}

[ForceInline]
public bool isQuadMacroFluidInset(QuadData q)
{
    return ((q.word1 >> 16u) & 0x1u) != 0u;
}

// Exact Vanilla MC 26.3 FluidRenderer still water top inset: 1.0 - (8/9 - 0.001) = 1/9 + 0.001 = 0.1121111 m.
public static const float FLUID_INSET_METERS = (1.0 / 9.0) + 0.001;

[ForceInline]
public float evalQuadTopDropMeters(QuadData q, float cellScale)
{
    let d = unpackQuadTopDrop4(q);
    return float(d) * (cellScale * 0.0625) + select(isQuadMacroFluidInset(q), FLUID_INSET_METERS, 0.0);
}

[ForceInline]
public float evalQuadFloorSkirtMeters(QuadData q, uint dir, uint sectionLod, float lodScale)
{
    return select((sectionLod > 0u) & (dir != 2u) & (dir != 3u) & isQuadFloraSplat(q), 2.0 * lodScale, 0.0);
}

public uint unpackQuadBiomeIdx(QuadData q)
{
    return (q.word1 >> 24u) & 0xFFu;
}

[ForceInline]
public float2 unpackQuadMacroLightCoords(QuadData q)
{
    return float2(float((q.word0 >> 23u) & 0xFu), float((q.word0 >> 27u) & 0xFu));
}

[ForceInline]
public uint unpackQuadMacroPorosityAo2(QuadData q)
{
    return (q.word1 >> 22u) & 0x3u;
}

// --- Track L-2 / Stage-3 Clean CanvasSurface & Post-TMU macroOpticalAux Contract ---
// Bit-aligned 1:1 with U3.5 uHorizonReliefShadow[31:16] so Stream 0 (LOD 0..4) and
// Stream 3 (LOD 5..7) share identical downstream optical decoders with zero bit-shuffling:
//   [19:16] canopyDensity4   (on WATER: waterDepth4)
//   [23:20] macroAo4         (on WATER: seabedLuma4)
//   [27:24] canopyThickness4 (on WATER: seabedHue2)
//   [31:28] skyLight4
public static const uint MACRO_AUX_DENSITY_OR_DEPTH_SHIFT = 16u;
public static const uint MACRO_AUX_AO_OR_SEABED_LUMA_SHIFT = 20u;
public static const uint MACRO_AUX_THICKNESS_OR_HUE_SHIFT = 24u;
public static const uint MACRO_AUX_SKYLIGHT_SHIFT = 28u;

public struct CanvasSurface
{
    public float3 baseAlbedo;      // Strictly tex * biomeTint (0% floraSplat / water Beer-Lambert / porosityAo2)
    public float  ao;              // Smooth corner AO (LOD 0) or porosityAo2-derived AO (LOD >= 1)
    public float  blockLight;      // Smooth blockLight (LOD 0) or macro blk4 (LOD >= 1), strictly [0..15]
    public float  skyLight;        // Smooth skyLight (LOD 0) or macro sky4 (LOD >= 1), strictly [0..15]
    public float  emissive;        // Strictly MaterialEntry.lightEmission / isMaterialEmissive (never macro blk4)
    public uint   macroOpticalAux; // Post-TMU branchless U3.5-aligned [31:16] macro optical metadata
};

// Post-TMU branchless ARGB8-in-place packer for macroOpticalAux (bit-aligned with U3.5 uHorizonReliefShadow[31:16]).
[ForceInline]
public uint packMacroOpticalAux(
    uint rawPaletteArgb,
    QuadData q,
    bool isMacro,
    bool isMacroWater,
    bool isFloraSplat)
{
    let porAo2 = unpackQuadMacroPorosityAo2(q);
    let densityOrDepth = select(isMacroWater | isFloraSplat, (rawPaletteArgb >> 12u) & 0x000F0000u, 0u);
    let aoOrSeabedLuma = select(isMacroWater, (rawPaletteArgb >> 4u) & 0x00F00000u, (porAo2 * 5u) << 20u);
    let thickOrHue = select(isMacroWater, porAo2 << 24u, 0u);
    let sky4 = (q.word0 << 1u) & 0xF0000000u;
    return select(isMacro, densityOrDepth | aoOrSeabedLuma | thickOrHue | sky4, 0u);
}

[ForceInline]
public uint unpackMacroAuxCanopyDensity4(uint macroOpticalAux)
{
    return (macroOpticalAux >> MACRO_AUX_DENSITY_OR_DEPTH_SHIFT) & 0xFu;
}

[ForceInline]
public uint unpackMacroAuxWaterDepth4(uint macroOpticalAux)
{
    return unpackMacroAuxCanopyDensity4(macroOpticalAux);
}

[ForceInline]
public uint unpackMacroAuxMacroAo4(uint macroOpticalAux)
{
    return (macroOpticalAux >> MACRO_AUX_AO_OR_SEABED_LUMA_SHIFT) & 0xFu;
}

[ForceInline]
public uint unpackMacroAuxSeabedLuma4(uint macroOpticalAux)
{
    return unpackMacroAuxMacroAo4(macroOpticalAux);
}

[ForceInline]
public uint unpackMacroAuxCanopyThickness4(uint macroOpticalAux)
{
    return (macroOpticalAux >> MACRO_AUX_THICKNESS_OR_HUE_SHIFT) & 0xFu;
}

[ForceInline]
public uint unpackMacroAuxSeabedHue2(uint macroOpticalAux)
{
    return (macroOpticalAux >> MACRO_AUX_THICKNESS_OR_HUE_SHIFT) & 0x3u;
}

[ForceInline]
public uint unpackMacroAuxSkyLight4(uint macroOpticalAux)
{
    return (macroOpticalAux >> MACRO_AUX_SKYLIGHT_SHIFT) & 0xFu;
}

// --- 2.5 TileWorkItem (16 Bytes, std430 ArrayStride = 16) ---
public struct TileWorkItem
{
    public uint tileId;
    public uint quadOffset;
    public uint quadCount;
    public uint flags;
};

public bool isSplitTileWorkItem(TileWorkItem item)
{
    return (item.flags & 0x1u) != 0u;
}

// Packs low 4-bit control flags with 14-bit (tx, ty) tile coordinates in flags[31:4]
// while keeping +0 tileId linear (Stage 1 Phase 2 Task 2).
[ForceInline]
public uint packTileWorkItemFlags(uint baseFlags, uint tx, uint ty)
{
    return (baseFlags & 0xFu) | ((tx & 0x3FFFu) << 4u) | ((ty & 0x3FFFu) << 18u);
}

[ForceInline]
public uint unpackTileWorkItemTx(TileWorkItem item)
{
    return (item.flags >> 4u) & 0x3FFFu;
}

[ForceInline]
public uint unpackTileWorkItemTy(TileWorkItem item)
{
    return (item.flags >> 18u) & 0x3FFFu;
}

// --- 2.5 TileMeta (16 Bytes, std430 ArrayStride = 16) ---
// Per-8x8-tile classification record emitted by TILE_CLASSIFY ([DEC-20261207-02]).
//   word0[7:0]   = flags (HAS_VOXEL, HAS_GENERAL, HAS_SKY, UNIFORM_VOXEL_PRIM, UNIFORM_GENERAL_PRIM)
//   word0[31:24] = uniformPayloadHi8 (40-bit VisPayload high 8 bits when uniform)
//   word1[15:0]  = tile8x8X
//   word1[31:16] = tile8x8Y
//   minRevZBits  = minimum Reversed-Z float bits across non-sky pixels in this 8x8 tile
//   uniformPayloadLo32 = low 32 bits of 40-bit VisPayload when uniform
public static const uint TILE_META_FLAG_HAS_VOXEL = 1u << 0u;
public static const uint TILE_META_FLAG_HAS_GENERAL = 1u << 1u;
public static const uint TILE_META_FLAG_HAS_SKY = 1u << 2u;
public static const uint TILE_META_FLAG_UNIFORM_VOXEL_PRIM = 1u << 3u;
public static const uint TILE_META_FLAG_UNIFORM_GENERAL_PRIM = 1u << 4u;

public struct TileMeta
{
    public uint word0;
    public uint word1;
    public uint minRevZBits;
    public uint uniformPayloadLo32;
};

[ForceInline]
public uint packTileMetaWord0(uint flags, uint uniformPayloadHi8)
{
    return (flags & 0xFFu) | ((uniformPayloadHi8 & 0xFFu) << 24u);
}

[ForceInline]
public uint packTileMetaCoord8x8(uint tile8x8X, uint tile8x8Y)
{
    return (tile8x8X & 0xFFFFu) | ((tile8x8Y & 0xFFFFu) << 16u);
}

[ForceInline]
public uint unpackTileMetaFlags(TileMeta meta)
{
    return meta.word0 & 0xFFu;
}

[ForceInline]
public uint unpackTileMetaPayloadHi8(TileMeta meta)
{
    return (meta.word0 >> 24u) & 0xFFu;
}

[ForceInline]
public uint2 unpackTileMetaCoord8x8(TileMeta meta)
{
    return uint2(meta.word1 & 0xFFFFu, meta.word1 >> 16u);
}

[ForceInline]
public bool isTileMetaUniformVoxel(TileMeta meta)
{
    return (meta.word0 & TILE_META_FLAG_UNIFORM_VOXEL_PRIM) != 0u;
}

[ForceInline]
public bool isTileMetaUniformGeneral(TileMeta meta)
{
    return (meta.word0 & TILE_META_FLAG_UNIFORM_GENERAL_PRIM) != 0u;
}

// Maps 1D thread index gtid in [0..63] to 2D pixel offset in [0..7] x [0..7]:
//   - Lanes 0..31 (Warp 0) cover top 8x4 VisBufferSsbo subblock (256B coalesced LDG.E.64)
//   - Lanes 32..63 (Warp 1) cover bottom 8x4 VisBufferSsbo subblock (256B coalesced LDG.E.64)
//   - Contiguous 4-lane groups (4k..4k+3) form 2x2 pixel quads for TMU/L1 spatial locality.
[ForceInline]
public uint2 swizzleQuad8x4(uint gtid)
{
    let lane = gtid & 31u;
    let lx = ((lane >> 1u) & 6u) | (lane & 1u);
    let ly = ((gtid >> 3u) & 4u) | ((lane >> 3u) & 2u) | ((lane >> 1u) & 1u);
    return uint2(lx, ly);
}

// --- 2.6 MaterialVariant (24 Bytes, std430 ArrayStride = 24) ---
public struct MaterialVariant
{
    public float2 uvMin;
    public float2 uvMax;
    public uint uvTransform;
    public uint colorTexHandle;
};

// --- 2.6 MaterialEntry (32 Bytes, std430 ArrayStride = 32) ---
public static const uint TIER_B_FLAG = 0x80000000u;
public static const uint ALPHA_HANDLE_NONE = 0xFFFFFFFFu;

public struct MaterialEntry
{
    public uint variantOffset;
    public uint variantCount;
    public uint tintType;
    public uint flags;
    public uint overlayMatId;
    public uint colorTexHandle;
    public uint alphaTexHandle;
    public uint animAndMacroId;
};

public uint packTierAHandle(uint arrayPoolId, uint baseLayer)
{
    return ((arrayPoolId & 0x3Fu) << 24u) | (baseLayer & 0x00FFFFFFu);
}

public uint packTierBHandle(uint bindlessSlot)
{
    return TIER_B_FLAG | (bindlessSlot & 0x00FFFFFFu);
}

public bool isTierBHandle(uint handle)
{
    return (handle & TIER_B_FLAG) != 0u;
}

public uint getTierAPoolId(uint handle)
{
    return (handle >> 24u) & 0x3Fu;
}

public uint getTierABaseLayer(uint handle)
{
    return handle & 0x00FFFFFFu;
}

public uint getTierBBindlessSlot(uint handle)
{
    return handle & 0x00FFFFFFu;
}

public uint getMaterialAnimSlot(MaterialEntry m)
{
    return m.animAndMacroId & 0xFFFFu;
}

public uint getMaterialMacroMaskId(MaterialEntry m)
{
    return (m.animAndMacroId >> 16u) & 0xFFFFu;
}

public bool isMaterialEmissive(MaterialEntry m)
{
    return (m.flags & 0x1u) != 0u;
}

public bool isMaterialDoubleSided(MaterialEntry m)
{
    return ((m.flags >> 1u) & 0x1u) != 0u;
}

public uint getMaterialAlphaCutoffMode(MaterialEntry m)
{
    return (m.flags >> 2u) & 0x3u;
}

public static const uint MAT_CLASS_DEFAULT = 0u;
public static const uint MAT_CLASS_WATER = 1u;
public static const uint MAT_CLASS_GLASS = 2u;
public static const uint MAT_CLASS_FOLIAGE = 3u;

// BSK-on-80B logarithmic survival key constants ([DEC-20261212-01]).
public static const uint BSK_KEY_PROMINENT_BRIDGE = 254u;
public static const uint BSK_KEY_ALWAYS_KEEP = 0xFFu;
public static const float BSK_KEY_TO_LOG2_SCALE = 9.0 / 254.0;

[ForceInline]
public float decodeBskSurvivalMeters(uint key)
{
    return exp2(float(key) * BSK_KEY_TO_LOG2_SCALE);
}

// Layer-scoped packedMeta[15] decoders:
//   RENDER_LAYER_OPAQUE      -> Shell-1 canopy backplate (porosity AO + 0.88 * R_live cull)
//   RENDER_LAYER_CUTOUT      -> Shell-0 volumetric canopy (Bayer holeFill4 + AO on holes)
//   RENDER_LAYER_TRANSLUCENT -> Way-A solid-alpha sprite/fluid (skip Stage-2 texture tap)
[ForceInline]
public bool isGeneralShell1Backplate(GeneralQuad q)
{
    return !isGeneralCameraRelative(q)
        && getGeneralRenderLayer(q) == RENDER_LAYER_OPAQUE
        && ((q.packedMeta >> 15u) & 0x1u) != 0u;
}

[ForceInline]
public bool isGeneralShell0Canopy(GeneralQuad q)
{
    return !isGeneralCameraRelative(q)
        && getGeneralRenderLayer(q) == RENDER_LAYER_CUTOUT
        && ((q.packedMeta >> 15u) & 0x1u) != 0u;
}

public bool isGeneralShellPorosityAo(GeneralQuad q)
{
    return isGeneralShell1Backplate(q);
}

public uint getMaterialLightEmission(MaterialEntry m)
{
    return (m.flags >> 4u) & 0xFu;
}

public uint getMaterialPbrClass(MaterialEntry m)
{
    return (m.flags >> 8u) & 0xFFu;
}

// --- 2.6 DynamicAnimFrame (32 Bytes, std430 ArrayStride = 32) ---
public static const uint ANIM_FLAG_INTERPOLATE_ENABLED = 1u << 0u;
public static const uint ANIM_FLAG_LAB_PBR_SYNC = 1u << 1u;
public static const uint ANIM_FLAG_LAYER_MODE = 1u << 2u;

public struct DynamicAnimFrame
{
    public uint2 uvOffsetA;
    public uint2 uvOffsetB;
    public float2 uvSize;
    public float blendFactor;
    public uint flags;
};

public bool isAnimLayerMode(DynamicAnimFrame anim)
{
    return (anim.flags & ANIM_FLAG_LAYER_MODE) != 0u;
}

public uint getAnimLayerOffsetA(DynamicAnimFrame anim)
{
    return anim.uvOffsetA.x;
}

public uint getAnimLayerOffsetB(DynamicAnimFrame anim)
{
    return anim.uvOffsetB.x;
}

// --- 2.3 SectionMeta (64 Bytes, std430 ArrayStride = 64) ---
public static const uint SECTION_BIOME_PALETTE_NONE = 0x00FFFFFFu;

public struct SectionMeta
{
    public int3 sectionCoord;
    public uint voxelQuadOffset;
    public uint voxelQuadCount;
    public uint generalQuadOffset;
    public uint generalQuadCount;
    public uint packedModifyStamps;
    public uint lodAndFlags;
    public uint lightGridSlot;
    public uint2 reserved;
    public uint voxelDirEnd01;
    public uint voxelDirEnd23;
    public uint voxelDirEnd45;
    public uint uniformLightAndReserved;
};

public uint getSectionGeoModifyFrame16(SectionMeta meta)
{
    return meta.packedModifyStamps & 0xFFFFu;
}

public uint getSectionLightModifyFrame16(SectionMeta meta)
{
    return (meta.packedModifyStamps >> 16u) & 0xFFFFu;
}

public uint getSectionLod(SectionMeta meta)
{
    return meta.lodAndFlags & 0x7u;
}

public bool isSectionActive(SectionMeta meta)
{
    return ((meta.lodAndFlags >> 3u) & 0x1u) != 0u;
}

public bool sectionHasTranslucent(SectionMeta meta)
{
    return ((meta.lodAndFlags >> 4u) & 0x1u) != 0u;
}

public bool sectionHasStream1Bounds(SectionMeta meta)
{
    return ((meta.lodAndFlags >> 5u) & 0x1u) != 0u;
}

public bool sectionHasUniformLight(SectionMeta meta)
{
    return ((meta.lodAndFlags >> 6u) & 0x1u) != 0u;
}

public bool isSectionContinuationSlice(SectionMeta meta)
{
    return ((meta.lodAndFlags >> 7u) & 0x1u) != 0u;
}

public bool sectionHasFine1mCells(SectionMeta meta)
{
    return ((meta.lodAndFlags >> 11u) & 0x1u) != 0u;
}

public uint getSectionNodeShift(SectionMeta meta)
{
    return (meta.lodAndFlags >> 8u) & 0x7u;
}

public float getSectionExtentMeters(SectionMeta meta)
{
    return float(16u << getSectionNodeShift(meta));
}

public uint getSectionUniformBlockLight(SectionMeta meta)
{
    return meta.uniformLightAndReserved & 0xFu;
}

public uint getSectionUniformSkyLight(SectionMeta meta)
{
    return (meta.uniformLightAndReserved >> 4u) & 0xFu;
}

public uint getSectionBiomePaletteSlot(SectionMeta meta)
{
    return (meta.uniformLightAndReserved >> 8u) & SECTION_BIOME_PALETTE_NONE;
}

public static const uint kUniformLightSlotFlag = 0x80000000u;

public uint encodeUniformLightState(SectionMeta meta)
{
    return kUniformLightSlotFlag | (meta.uniformLightAndReserved & 0xFFu);
}

public bool isUniformLightState(uint lightSlotOrUniform)
{
    return (lightSlotOrUniform & kUniformLightSlotFlag) != 0u;
}

public float2 unpackUniformLightCoords(uint lightSlotOrUniform)
{
    return float2(float(lightSlotOrUniform & 0xFu), float((lightSlotOrUniform >> 4u) & 0xFu));
}

// --- 2.6 MacroMaskHeader (16 Bytes, std430 ArrayStride = 16) ---
public static const uint MACRO_STATE_EMPTY = 0u;
public static const uint MACRO_STATE_SOLID = 1u;
public static const uint MACRO_STATE_MIXED = 2u;

public struct MacroMaskHeader
{
    public uint wordOffset;
    public uint gridW;
    public uint gridH;
    public uint maxMipThreshold;
};

// --- 2.4 GeneralQuad (80 Bytes = 5 x float4, std430 ArrayStride = 80) ---
public struct GeneralQuad
{
    public float3 origin;
    public uint packedMeta;
    public float3 edgeU;
    public uint packedColor;
    public float3 edgeV;
    public uint packedLight;
    public float2 uvOrigin;
    public float2 uvAxisU;
    public float2 uvAxisV;
    public uint bakedShadeOrAux;
    public uint auxFlags;
};

public uint getGeneralRenderLayer(GeneralQuad q) { return q.packedMeta & 0x3u; }
public uint getGeneralAlphaCutoffMode(GeneralQuad q) { return (q.packedMeta >> 2u) & 0x3u; }
public bool isGeneralDoubleSided(GeneralQuad q) { return ((q.packedMeta >> 4u) & 0x1u) != 0u; }
public bool isGeneralCameraRelative(GeneralQuad q) { return ((q.packedMeta >> 5u) & 0x1u) != 0u; }
public bool useGeneralSmoothLightGrid(GeneralQuad q) { return ((q.packedMeta >> 6u) & 0x1u) != 0u; }
public bool isGeneralDirShadeDisabled(GeneralQuad q) { return ((q.packedMeta >> 7u) & 0x1u) != 0u; }
public uint getGeneralNormalDirHint(GeneralQuad q) { return (q.packedMeta >> 8u) & 0x7u; }
public bool hasBakedVertexLight(GeneralQuad q) { return !isGeneralCameraRelative(q) && ((q.packedMeta >> 11u) & 0x1u) != 0u; }
public bool isGeneralTriangle(GeneralQuad q) { return ((q.packedMeta >> 12u) & 0x1u) != 0u; }
public bool isGeneralStructuralLattice(GeneralQuad q) { return !isGeneralCameraRelative(q) && ((q.packedMeta >> 13u) & 0x1u) != 0u; }
public bool isGeneralEmissiveProtect(GeneralQuad q) { return !isGeneralCameraRelative(q) && ((q.packedMeta >> 14u) & 0x1u) != 0u; }
public uint getGeneralMaterialId(GeneralQuad q) { return !isGeneralCameraRelative(q) ? ((q.packedMeta >> 16u) & 0xFFFFu) : 0u; }
public uint getGeneralTextureSlot(GeneralQuad q) { return isGeneralCameraRelative(q) ? ((q.packedMeta >> 16u) & 0xFFFFu) : 0u; }
public uint getGeneralOverlayFlags(GeneralQuad q) { return (q.auxFlags >> 16u) & 0xFu; }
public uint getGeneralWhiteFlashIntensity(GeneralQuad q) { return (q.auxFlags >> 20u) & 0xFu; }
public uint getGeneralDepthBiasTier(GeneralQuad q) { return hasBakedVertexLight(q) ? 0u : ((q.auxFlags >> 24u) & 0xFu); }

// BSK-on-80B u8 dSurv survival key decoder:
//   Non-translucent static quads -> packedColor[31:24]
//   Cardinal translucent quads (dirHint < 6) -> packedLight[31:24]
//   Non-cardinal translucent / dynamic quads -> 0xFF (always-keep)
[ForceInline]
public uint unpackGeneralSurvivalKey(GeneralQuad q)
{
    let layer = getGeneralRenderLayer(q);
    if (layer != RENDER_LAYER_TRANSLUCENT)
    {
        return (q.packedColor >> 24u) & 0xFFu;
    }
    return (getGeneralNormalDirHint(q) < 6u) ? ((q.packedLight >> 24u) & 0xFFu) : BSK_KEY_ALWAYS_KEEP;
}

// Cross-band u8 x u8 tileSpan stored in bakedShadeOrAux when !hasBakedVertexLight (Stream 1 & U3 MacroCard16).
[ForceInline]
public bool hasGeneralTileRepeat(GeneralQuad q)
{
    return !isGeneralCameraRelative(q)
        && !hasBakedVertexLight(q)
        && (q.bakedShadeOrAux & 0xFFFFu) != 0u;
}

[ForceInline]
public float2 unpackGeneralTileSpan(GeneralQuad q)
{
    return hasGeneralTileRepeat(q)
        ? float2(float(max(q.bakedShadeOrAux & 0xFFu, 1u)), float(max((q.bakedShadeOrAux >> 8u) & 0xFFu, 1u)))
        : float2(1.0, 1.0);
}

// Way-A layer-scoped packedMeta[15] on RENDER_LAYER_TRANSLUCENT marks solid-alpha stained glass,
// ice, portals, and fluids so raster_translucent Stage 2 skips redundant UV + texture alpha taps.
public bool isGeneralTranslucentOpaqueAlpha(GeneralQuad q)
{
    return !isGeneralCameraRelative(q)
        && getGeneralRenderLayer(q) == RENDER_LAYER_TRANSLUCENT
        && getGeneralAlphaCutoffMode(q) == ALPHA_CUTOFF_NONE
        && ((q.packedColor >> 24u) & 0xFFu) != 0u
        && (((q.packedMeta >> 15u) & 0x1u) != 0u);
}

// --- 2.7 ShadingUniforms (80 Bytes = 5 x vec4, std430 ArrayStride = 80) ---
public struct ShadingUniforms
{
    public float4 fogColor;
    public float4 fogDistances;
    public float4 fogAndSky;
    public float4 shadeXY;
    public float4 shadeZAndDepth;
};

// --- 2.5 RasterQuad (64 Bytes = 4 x float4, std430 ArrayStride = 64) ---
public struct RasterQuad
{
    public float3 invH_row0;
    public uint primId;
    public float3 invH_row1;
    public uint rasterFlags;
    public float3 invH_row2;
    public float maxNdcZ;
    public float3 depthPlane;
    public uint edgeCornerBits;
};

public uint getRasterRenderLayer(RasterQuad rq)
{
    return rq.rasterFlags & 0x3u;
}

public bool isRasterTriangle(RasterQuad rq)
{
    return ((rq.rasterFlags >> 2u) & 0x1u) != 0u;
}

public float2 unpackRasterChainTileSpan(uint rasterFlags)
{
    let spanU = ((rasterFlags >> 19u) & 0xFu) + 1u;
    let spanV = ((rasterFlags >> 23u) & 0xFu) + 1u;
    return float2(float(spanU), float(spanV));
}

public uint unpackRasterCutoutHoleFill4(uint rasterFlags)
{
    return (rasterFlags >> 27u) & 0xFu;
}

public uint unpackRasterPayloadHi8(RasterQuad rq)
{
    return (rq.edgeCornerBits >> 24u) & 0xFFu;
}

public uint2 unpackRasterPayload40(RasterQuad rq)
{
    return uint2(rq.primId, unpackRasterPayloadHi8(rq));
}

public float2 unpackRasterChainTileSpan(RasterQuad rq)
{
    return unpackRasterChainTileSpan(rq.rasterFlags);
}

// --- 2.7 FrameUniforms (336 Bytes = 21 x vec4, std140/std430 ArrayStride = 336) ---
// Bound as ConstantBuffer<FrameUniforms> uFrame (UBO at Set 0 binding 0, LDC constant-cache path).
// prevCamRelViewProj (offset 272, 64B) carries the previous frame's view-projection matrix
// reprojected from current camera-relative space for Phase-1 Hi-Z occlusion (0 extra SSBO).
public struct FrameUniforms
{
    public float4x4 camRelViewProj;
    public float4 frustumPlanes[6];
    public int4 camSectionAndSlots;
    public float4 camFracAndMaxDist;
    public uint4 viewportAndTiles;
    public uint4 binAndDebug;
    public float4 timingAndClip;
    public uint4 hiZParams;
    public uint4 tuningParams;   // x = microMaxPixels | (activeSectionSlotCap << 8), y = microCutoutMaxPixels, z = lodFocalGain, w = liveLod0RadiusBlocks[15:0] | solidifyFarM[23:16] | cutoutLodFlags[31:24]
    public float4x4 prevCamRelViewProj;
};

// Canonical FrameUniforms.flags (binAndDebug.z) bitfield flags.
public static const uint FRAME_FLAG_CLOUD_LAYER_ACTIVE = 1u << 0u;
public static const uint FRAME_FLAG_NETHER_ENTITY_LIGHT = 1u << 1u;
public static const uint FRAME_FLAG_VANILLA_SOLID_FALLBACK = 1u << 2u;
public static const uint FRAME_FLAG_TILE_ROI_ACTIVE = 1u << 3u;
public static const uint FRAME_FLAG_CAMERA_SUBMERGED = 1u << 4u;

// Decodes inclusive 32x32 HandTileRoi uint4(minTx, minTy, maxTx, maxTy) from camSectionAndSlots.xy
// when FRAME_FLAG_TILE_ROI_ACTIVE is set (Hand sub-frame); returns full viewport tiles otherwise.
[ForceInline]
public uint4 decodeFrameTileRoi(FrameUniforms frame)
{
    let maxTxLimit = max(frame.viewportAndTiles.z, 1u) - 1u;
    let maxTyLimit = max(frame.viewportAndTiles.w, 1u) - 1u;
    if ((frame.binAndDebug.z & FRAME_FLAG_TILE_ROI_ACTIVE) == 0u)
    {
        return uint4(0u, 0u, maxTxLimit, maxTyLimit);
    }
    let packedMin = uint(frame.camSectionAndSlots.x);
    let packedMax = uint(frame.camSectionAndSlots.y);
    let minTx = min(packedMin & 0xFFFFu, maxTxLimit);
    let minTy = min(packedMin >> 16u, maxTyLimit);
    let maxTx = clamp(packedMax & 0xFFFFu, minTx, maxTxLimit);
    let maxTy = clamp(packedMax >> 16u, minTy, maxTyLimit);
    return uint4(minTx, minTy, maxTx, maxTy);
}

[ForceInline]
public uint packUnorm4x8Bits(float4 c)
{
    let q = uint4(saturate(c) * 255.0 + 0.5);
    return q.x | (q.y << 8u) | (q.z << 16u) | (q.w << 24u);
}

[ForceInline]
public float4 unpackUnorm4x8Bits(uint p)
{
    return float4(float(p & 0xFFu), float((p >> 8u) & 0xFFu), float((p >> 16u) & 0xFFu), float((p >> 24u) & 0xFFu)) * (1.0 / 255.0);
}

// Scalar-word decoders avoiding 272B FrameUniforms full-struct loads inside hot loops.
[ForceInline]
public uint decodeCutoutLodFlagsWord(uint tuningParamsW)
{
    return (tuningParamsW >> 24u) & 0xFFu;
}

// Decodes canopy solidify far distance (meters) from tuningParams.w[23:16]; falls back to 84 m when < 16.
[ForceInline]
public float decodeSolidifyFarMetersWord(uint tuningParamsW)
{
    let raw = (tuningParamsW >> 16u) & 0xFFu;
    return raw >= 16u ? float(raw) : 84.0;
}

// Decodes live LOD 0 radius R_live (blocks) from tuningParams.w[15:0]; falls back to maxFrustumDist when 0.
[ForceInline]
public float decodeLiveLod0RadiusWord(uint tuningParamsW, float fallbackMaxDistBlocks)
{
    let raw = tuningParamsW & 0xFFFFu;
    return select(raw > 0u, float(raw), fallbackMaxDistBlocks);
}

public static const float MICRO_FOCAL_SCALE_REF = 1028.3 / 1.5;

[ForceInline]
public float decodeMicroFocalScaleWord(uint tuningParamsZ)
{
    let raw = asfloat(tuningParamsZ);
    if (tuningParamsZ == 0u || raw <= 0.0)
    {
        return MICRO_FOCAL_SCALE_REF;
    }
    return (raw >= 32.0)
        ? clamp(raw, 0.125 * MICRO_FOCAL_SCALE_REF, 16.0 * MICRO_FOCAL_SCALE_REF)
        : clamp(raw, 0.125, 16.0) * MICRO_FOCAL_SCALE_REF;
}

[ForceInline]
public float decodeLodFocalGainWord(uint tuningParamsZ)
{
    let raw = asfloat(tuningParamsZ);
    let gain = select(raw >= 32.0, raw * (1.0 / MICRO_FOCAL_SCALE_REF), raw);
    let clamped = clamp(gain, 0.125, 16.0);
    return select((tuningParamsZ == 0u) | (raw <= 0.0), 1.0, clamped);
}

// Decodes runtime resident-section slot cap packed into tuningParams.x[31:8] (0 -> Stage-1 default 16384).
[ForceInline]
public uint decodeActiveSectionSlotCapWord(uint tuningParamsX)
{
    let cap = tuningParamsX >> 8u;
    return cap > 0u ? min(cap, 4194304u) : 16384u;
}

public uint decodeActiveSectionSlotCap(FrameUniforms frame)
{
    return decodeActiveSectionSlotCapWord(frame.tuningParams.x);
}

// Canonical FrameUniforms.tuningParams.w Micro-LOD master flags decoder.
public uint decodeFrameCutoutLodFlags(FrameUniforms frame)
{
    return decodeCutoutLodFlagsWord(frame.tuningParams.w);
}

// Canonical FrameUniforms.tuningParams.w canopy solidify far distance (meters) decoder.
public float decodeFrameSolidifyFarMeters(FrameUniforms frame)
{
    return decodeSolidifyFarMetersWord(frame.tuningParams.w);
}

// Canonical FrameUniforms.tuningParams.w live LOD 0 radius R_live (blocks) decoder.
public float decodeFrameLiveLod0Radius(FrameUniforms frame)
{
    return decodeLiveLod0RadiusWord(frame.tuningParams.w, frame.camFracAndMaxDist.w);
}

// Canonical FrameUniforms.tuningParams.z FOV/Spyglass focal-length LOD gain (1.0 at 70 deg FOV).
public float decodeFrameLodFocalGain(FrameUniforms frame)
{
    return decodeLodFocalGainWord(frame.tuningParams.z);
}
