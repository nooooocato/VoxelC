module v2_types;

// Authoritative std430 GPU structs and bitfield contracts (Spec 2.1 - 2.8, 3.3).
// Every struct size and ArrayStride MUST match Java codecs and SPIR-V contract tests.

// --- PrimId Constants & Bitfields (Spec 2.1) ---
public static const uint PRIM_STREAM_STATIC_VOXEL = 0u;
public static const uint PRIM_STREAM_STATIC_GENERAL = 1u;
public static const uint PRIM_STREAM_DYNAMIC_GENERAL = 2u;
public static const uint PRIM_STREAM_RESERVED = 3u;
public static const uint EMPTY_PRIM_ID = 0xFFFFFFFFu;

// --- Render Layer & Alpha Cutoff Constants (Spec 2.4) ---
public static const uint RENDER_LAYER_OPAQUE = 0u;
public static const uint RENDER_LAYER_CUTOUT = 1u;
public static const uint RENDER_LAYER_TRANSLUCENT = 2u;

public static const uint ALPHA_CUTOFF_NONE = 0u;
public static const uint ALPHA_CUTOFF_0_1 = 1u;
public static const uint ALPHA_CUTOFF_0_5 = 2u;
public static const uint ALPHA_CUTOFF_DITHER = 3u;

// --- Micro-LOD Profile, Action & Pre-Baked Topology Constants ---
// Profile slot 0 is permanently reserved as Protected (no-op); slots 1..15 are dynamically
// assigned by LodRuleCompiler and injected via common/lod_profile_table.slang.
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
public static const uint LOD_ACTION_TRANSLUCENT_TO_OPAQUE = 1u << 8u;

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

// --- Debug View Mode IDs (Spec 3.2) ---
public static const uint DEBUG_MODE_OFF = 0u;
public static const uint DEBUG_MODE_NORMAL_MATERIAL = 1u;
public static const uint DEBUG_MODE_REVERSED_Z_DEPTH = 2u;
public static const uint DEBUG_MODE_TILE_HEATMAP = 3u;
public static const uint DEBUG_MODE_SHADED = 5u;
public static const uint DEBUG_MODE_SECTION_BOUNDARY = 6u;
public static const uint DEBUG_MODE_UV_AO = 7u;
public static const uint DEBUG_MODE_HIZ_PYRAMID = 8u;
public static const uint DEBUG_MODE_WIREFRAME = 9u;
public static const uint DEBUG_MODE_WHITE_AO = 10u;

// --- GpuDiagnosticCounters Indices (Spec 3.3, 20 x uint32 = 80B) ---
public static const uint DIAG_BIN_INDEX_OVERFLOWS = 0u;
public static const uint DIAG_VISIBLE_SECTIONS = 1u;
public static const uint DIAG_CULLED_SECTIONS = 2u;
public static const uint DIAG_BINNED_QUADS = 3u;
public static const uint DIAG_RASTERIZED_QUADS = 4u;
public static const uint DIAG_MAX_TILE_QUADS = 5u;
public static const uint DIAG_ACTIVE_TILES = 6u;
public static const uint DIAG_TOTAL_TILE_QUADS_SUM = 7u;
public static const uint DIAG_HIZ_CULLED_SECTIONS = 8u;
public static const uint DIAG_HIZ_RESURRECTED_SECTIONS = 9u;
public static const uint DIAG_SETUP_OVERFLOWS = 10u;
public static const uint DIAG_MICRO_RASTERIZED_QUADS = 11u;
public static const uint DIAG_SPLIT_HEAVY_TILES = 12u;
public static const uint DIAG_CUTOUT_MASK_HITS = 13u;
public static const uint DIAG_SUBBLOCK_EARLYZ_PRUNED = 14u;
public static const uint DIAG_MIN_ACTIVE_TILE_QUADS = 15u;
public static const uint DIAG_HEAVIEST_TILE_ID = 16u;
public static const uint DIAG_RASTER_SHARED_ATOMICS = 17u;
public static const uint DIAG_SUBBLOCK_SLOTS_TESTED = 18u;
public static const uint DIAG_SUBBLOCK_SLOTS_ACCEPTED = 19u;

// --- PrimId Helpers (Spec 2.1) ---
public uint packStaticPrimId(uint streamType, uint ownerSlot, uint localIndex)
{
    return ((streamType & 0x3u) << 30u)
         | ((ownerSlot & 0x3FFFu) << 16u)
         | (localIndex & 0xFFFFu);
}

public uint packDynamicPrimId(uint dynamicIndex)
{
    return (PRIM_STREAM_DYNAMIC_GENERAL << 30u) | (dynamicIndex & 0x3FFFFFFFu);
}

public uint unpackPrimStreamType(uint primId)
{
    return (primId >> 30u) & 0x3u;
}

public uint unpackPrimOwnerSlot(uint primId)
{
    return (primId >> 16u) & 0x3FFFu;
}

public uint unpackPrimLocalIndex(uint primId)
{
    return primId & 0xFFFFu;
}

public uint unpackPrimDynamicIndex(uint primId)
{
    return primId & 0x3FFFFFFFu;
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

public uint unpackQuadBiomeIdx(QuadData q)
{
    return (q.word1 >> 24u) & 0xFFu;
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

public uint getMaterialLightEmission(MaterialEntry m)
{
    return (m.flags >> 4u) & 0xFu;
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
public struct SectionMeta
{
    public int3 sectionCoord;
    public uint voxelQuadOffset;
    public uint voxelQuadCount;
    public uint generalQuadOffset;
    public uint generalQuadCount;
    public uint occupancyOffset;
    public uint lodAndFlags;
    public uint lightGridSlot;
    public uint2 reserved;
    public uint voxelDirEnd01;
    public uint voxelDirEnd23;
    public uint voxelDirEnd45;
    public uint uniformLightAndReserved;
};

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

public uint getSectionUniformBlockLight(SectionMeta meta)
{
    return meta.uniformLightAndReserved & 0xFu;
}

public uint getSectionUniformSkyLight(SectionMeta meta)
{
    return (meta.uniformLightAndReserved >> 4u) & 0xFu;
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

// --- 2.6 CutoutAlphaMask (64 Bytes, std430 ArrayStride = 64) ---
public struct CutoutAlphaMask
{
    public uint opaqueBits[8];
    public uint emptyBits[8];
};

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

// --- 2.4 StaticGeneralLodSidecar (8 Bytes, std430 ArrayStride = 8) ---
public static const uint LOD_META_CAN_STRETCH = 1u << 17u;
public static const uint LOD_META_SOLIDIFY_PREBLEND = 1u << 18u;
public static const uint LOD_META_IS_OUTER_SHELL = 1u << 19u;

public struct StaticGeneralLodSidecar
{
    public uint lodMeta;   // [3:0] lodProfileId, [5:4] planeRank, [8:6] facingGroup, [16:9] coherentHash, [17] canStretch, [18] solidifyPreblend, [19] isOuterShell
    public uint chainMeta; // [3:0] rankFromStart, [7:4] remainingCount, [9:8] chainAxis, [15:10] strandHash6
};

public uint getSidecarLodProfileIdFromMeta(uint lodMeta)
{
    return lodMeta & 0xFu;
}

public bool isSidecarSolidifyPreblendMeta(uint lodMeta)
{
    return (lodMeta & LOD_META_SOLIDIFY_PREBLEND) != 0u;
}

public uint getSidecarLodProfileId(StaticGeneralLodSidecar s)
{
    return getSidecarLodProfileIdFromMeta(s.lodMeta);
}

public uint getSidecarPlaneRank(StaticGeneralLodSidecar s)
{
    return (s.lodMeta >> 4u) & 0x3u;
}

public uint getSidecarFacingGroup(StaticGeneralLodSidecar s)
{
    return (s.lodMeta >> 6u) & 0x7u;
}

public uint getSidecarCoherentHash(StaticGeneralLodSidecar s)
{
    return (s.lodMeta >> 9u) & 0xFFu;
}

public bool isSidecarCanStretch(StaticGeneralLodSidecar s)
{
    return ((s.lodMeta >> 17u) & 0x1u) != 0u;
}

public bool isSidecarSolidifyPreblend(StaticGeneralLodSidecar s)
{
    return ((s.lodMeta >> 18u) & 0x1u) != 0u;
}

public bool isSidecarOuterShell(StaticGeneralLodSidecar s)
{
    return ((s.lodMeta >> 19u) & 0x1u) != 0u;
}

public uint getSidecarChainRank(StaticGeneralLodSidecar s)
{
    return s.chainMeta & 0xFu;
}

public uint getSidecarChainRemaining(StaticGeneralLodSidecar s)
{
    return (s.chainMeta >> 4u) & 0xFu;
}

public uint getSidecarChainAxis(StaticGeneralLodSidecar s)
{
    return (s.chainMeta >> 8u) & 0x3u;
}

public uint getSidecarChainStrandHash(StaticGeneralLodSidecar s)
{
    return (s.chainMeta >> 10u) & 0x3Fu;
}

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

public uint getGeneralRenderLayer(GeneralQuad q)
{
    return q.packedMeta & 0x3u;
}

public uint getGeneralAlphaCutoffMode(GeneralQuad q)
{
    return (q.packedMeta >> 2u) & 0x3u;
}

public bool isGeneralDoubleSided(GeneralQuad q)
{
    return ((q.packedMeta >> 4u) & 0x1u) != 0u;
}

public bool isGeneralCameraRelative(GeneralQuad q)
{
    return ((q.packedMeta >> 5u) & 0x1u) != 0u;
}

public bool useGeneralSmoothLightGrid(GeneralQuad q)
{
    return ((q.packedMeta >> 6u) & 0x1u) != 0u;
}

public bool isGeneralDirShadeDisabled(GeneralQuad q)
{
    return ((q.packedMeta >> 7u) & 0x1u) != 0u;
}

public uint getGeneralNormalDirHint(GeneralQuad q)
{
    return (q.packedMeta >> 8u) & 0x7u;
}

public bool hasBakedVertexLight(GeneralQuad q)
{
    return !isGeneralCameraRelative(q) && ((q.packedMeta >> 11u) & 0x1u) != 0u;
}

public bool isGeneralTriangle(GeneralQuad q)
{
    return ((q.packedMeta >> 12u) & 0x1u) != 0u;
}

public bool hasGeneralLodSidecar(GeneralQuad q)
{
    return !isGeneralCameraRelative(q) && ((q.packedMeta >> 13u) & 0x1u) != 0u;
}

public uint getGeneralMaterialId(GeneralQuad q)
{
    return !isGeneralCameraRelative(q) ? ((q.packedMeta >> 16u) & 0xFFFFu) : 0u;
}

public uint getGeneralTextureSlot(GeneralQuad q)
{
    return isGeneralCameraRelative(q) ? ((q.packedMeta >> 16u) & 0xFFFFu) : 0u;
}

public struct GeneralMaterialBinding
{
    public uint texHandle;
    public uint animSlot;
};

public GeneralMaterialBinding resolveGeneralMaterialBinding(
    GeneralQuad q,
    StructuredBuffer<MaterialEntry> materials)
{
    GeneralMaterialBinding b;
    if (isGeneralCameraRelative(q))
    {
        b.texHandle = packTierBHandle((q.packedMeta >> 16u) & 0xFFFFu);
        b.animSlot = 0u;
        return b;
    }
    let mat = materials[(q.packedMeta >> 16u) & 0xFFFFu];
    b.texHandle = mat.colorTexHandle;
    b.animSlot = getMaterialAnimSlot(mat);
    return b;
}

public uint resolveGeneralTexHandle(GeneralQuad q, StructuredBuffer<MaterialEntry> materials)
{
    return resolveGeneralMaterialBinding(q, materials).texHandle;
}

public uint getGeneralOverlayFlags(GeneralQuad q)
{
    return (q.auxFlags >> 16u) & 0xFFFFu;
}

public uint getGeneralDepthBiasTier(GeneralQuad q)
{
    return (q.auxFlags >> 24u) & 0xFu;
}

// Cutout Mask ID Resolution Contract (Spec 2.4).
public uint getCutoutMaskId(GeneralQuad q, StructuredBuffer<MaterialEntry> materials)
{
    if (isGeneralCameraRelative(q))
    {
        return 0u;
    }
    if (hasBakedVertexLight(q))
    {
        return q.packedLight & 0xFFFFu;
    }
    return getMaterialMacroMaskId(materials[getGeneralMaterialId(q)]);
}

// Translucent sprites with strictly non-zero alpha carry TRANSLUCENT_NO_ZERO_ALPHA_TAG (1u)
// in packedLight[15:0] on Stream 1 so raster_translucent Stage 2 can skip UV + texture alpha tests.
public bool isGeneralTranslucentOpaqueAlpha(GeneralQuad q)
{
    return !isGeneralCameraRelative(q)
        && getGeneralRenderLayer(q) == RENDER_LAYER_TRANSLUCENT
        && getGeneralAlphaCutoffMode(q) == ALPHA_CUTOFF_NONE
        && (hasBakedVertexLight(q) || useGeneralSmoothLightGrid(q))
        && ((q.packedColor >> 24u) & 0xFFu) != 0u
        && ((q.packedLight & 0xFFFFu) != 0u);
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
    let spanU = ((rasterFlags >> 19u) & 0x3u) + 1u;
    let spanV = ((rasterFlags >> 21u) & 0x3u) + 1u;
    return float2(float(spanU), float(spanV));
}

public float2 unpackRasterChainTileSpan(RasterQuad rq)
{
    return unpackRasterChainTileSpan(rq.rasterFlags);
}

// --- 2.7 FrameUniforms (272 Bytes = 17 x vec4, std430 ArrayStride = 272) ---
// NOTE: tuningParams was appended under an explicit, user-approved one-off deviation from the
// frozen-layout rule so device-adaptive parameters can be adjusted at runtime without a recompile.
// Canonical declaration is StructuredBuffer<FrameUniforms> (std430); only this struct's own
// ArrayStride changes. Every other struct in this file keeps its size and stride.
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
    public uint4 tuningParams;   // x = microMaxPixels, y = microCutoutMaxPixels, z = reserved, w = cutoutLodFlags[31:24]
};

// --- 2.8 LodProfileGpu (32 Bytes = 2 x uint4, std430 ArrayStride = 32) ---
// 16-entry data-driven Micro-LOD profile table indexed by 4-bit getGeneralLodProfileId(gq).
public struct LodProfileGpu
{
    public uint4 actionAndDist; // x=actionFlags, y=stageDistances, z=promoteAndCull, w=chainDistances
    public uint4 extraParams;   // x=planeCollapseMode, y=extraFlags, z/w=reserved
};

// Canonical FrameUniforms.tuningParams.w Micro-LOD master flags decoder.
public uint decodeFrameCutoutLodFlags(FrameUniforms frame)
{
    return (frame.tuningParams.w >> 24u) & 0xFFu;
}

// --- 2.9 SkyAndCloudUniforms (320 Bytes = 20 x vec4, std430 ArrayStride = 320) ---
public static const uint SKY_MODE_NONE = 0u;
public static const uint SKY_MODE_OVERWORLD = 1u;
public static const uint SKY_MODE_END = 2u;
public static const uint SKY_MODE_DISABLED = 3u;

public static const uint SKY_FLAG_DARK_DISC = 1u << 0u;
public static const uint SKY_FLAG_CLOUDS_ENABLED = 1u << 1u;
public static const uint SKY_FLAG_CLOUDS_FANCY = 1u << 2u;
public static const uint SKY_NO_TEX_SLOT = 0xFFFFFFFFu;

public struct SkyAndCloudUniforms
{
    public float4x4 invCamRelViewProj;
    public float4 skyColorAndMode;         // rgb = skyColor, asuint(w) = skyMode
    public float4 sunriseColor;            // rgba = dawn/dusk horizon glow
    public float4 sunDirAndRain;           // xyz = normalized sun dir, w = rainBrightness
    public float4 moonDirAndPhase;         // xyz = normalized moon dir, asuint(w) = moonPhase
    public float4 starRightAndBright;      // xyz = rotated star X axis, w = starBrightness
    public float4 starUpAndHorizon;        // xyz = rotated star Y axis, w = horizonBias
    public float4 starFwdAndFlags;         // xyz = rotated star Z axis, asuint(w) = flags
    public float4 cloudColor;              // rgba = unpacked linear cloud tint + alpha
    public float4 cloudParams;             // x = cloudHeight, y = camPosY, z = wrapX (texels), w = wrapZ (texels)
    public float4 cloudGridAndDist;        // x = texW, y = texH, z = cloudMaxDistBlocks, w = endFlashIntensity
    public float4 endFlashDirAndSunAngle;  // xyz = endFlashDir, w = sunAngleRad
    public float4 sunUvRect;               // (u0, v0, u1, v1) in celestials atlas
    public float4 moonUvRect;              // (u0, v0, u1, v1) for current moon phase
    public float4 endFlashUvRect;          // (u0, v0, u1, v1) in celestials atlas
    public uint4 texSlots;                 // x = celestialsSlot, y = endSkySlot, z = cloudsTexSlot, w = reserved0
    public float4 cloudGeomParams;         // x = cellSize, y = thickness, z = sunHalfExtent, w = moonHalfExtent
};
