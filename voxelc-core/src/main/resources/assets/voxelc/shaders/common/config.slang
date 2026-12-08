module config;

__exported import common.backend_config;

// VoxelC compile-time specialization macros (Spec 3.4 & 6.1).
// Session-level preprocessor defines override these defaults before module compilation.

#ifndef TILE_W
#define TILE_W 32
#endif

#ifndef TILE_H
#define TILE_H 32
#endif

#ifndef TILE_W_SHIFT
#define TILE_W_SHIFT 5
#endif

#ifndef TILE_H_SHIFT
#define TILE_H_SHIFT 5
#endif

#ifndef SUB_TILE_COUNT
#define SUB_TILE_COUNT 1
#endif

#ifndef RASTER_LOCAL_X
#define RASTER_LOCAL_X 8
#endif

#ifndef RASTER_LOCAL_Y
#define RASTER_LOCAL_Y 8
#endif

#ifndef CULL_LOCAL_X
#define CULL_LOCAL_X 64
#endif

#ifndef CLEAR_LOCAL_X
#define CLEAR_LOCAL_X 64
#endif

#ifndef HIZ_LOCAL_X
#define HIZ_LOCAL_X 8
#endif

#ifndef HIZ_LOCAL_Y
#define HIZ_LOCAL_Y 8
#endif

#ifndef RASTER_BATCH_SIZE
#define RASTER_BATCH_SIZE 8
#endif

#ifndef TRANSLUCENT_BATCH_SIZE
#define TRANSLUCENT_BATCH_SIZE 4
#endif

#ifndef HEAVY_TILE_CHUNK_QUADS
#define HEAVY_TILE_CHUNK_QUADS 256
#endif

#ifndef ENABLE_TILE_LIGHTS
#define ENABLE_TILE_LIGHTS 0
#endif

#ifndef CUTOUT_COMPACT_CAP
#if HEAVY_TILE_CHUNK_QUADS > 256
#define CUTOUT_COMPACT_CAP 512
#else
#define CUTOUT_COMPACT_CAP 256
#endif
#endif

#ifndef ENABLE_CUTOUT_ALPHA_MASK
#define ENABLE_CUTOUT_ALPHA_MASK 1
#endif

#ifndef ENABLE_DIAG_COUNTERS
#define ENABLE_DIAG_COUNTERS 0
#endif

#ifndef ENABLE_TIER_A_TEXTURES
#define ENABLE_TIER_A_TEXTURES 1
#endif

#ifndef ENABLE_STATIC_BINDLESS
#define ENABLE_STATIC_BINDLESS 1
#endif

#ifndef USE_SECTION_BASIS_PROJECTION
#define USE_SECTION_BASIS_PROJECTION 1
#endif

public typealias fast_half = ActivePrecision.Scalar;
public typealias fast_half2 = ActivePrecision.Vec2;
public typealias fast_half3 = ActivePrecision.Vec3;
public typealias fast_half4 = ActivePrecision.Vec4;

public static const uint kTileW = TILE_W;
public static const uint kTileH = TILE_H;
public static const uint kTileWShift = TILE_W_SHIFT;
public static const uint kTileHShift = TILE_H_SHIFT;
public static const uint kSubTileCount = SUB_TILE_COUNT;
public static const uint kTilePixels = TILE_W * TILE_H;
public static const uint kHalfTileH = TILE_H / 2;
public static const uint kHalfTilePixels = TILE_W * (TILE_H / 2);

public static const uint kRasterLocalX = RASTER_LOCAL_X;
public static const uint kRasterLocalY = RASTER_LOCAL_Y;
public static const uint kCullLocalX = CULL_LOCAL_X;
public static const uint kClearLocalX = CLEAR_LOCAL_X;
public static const uint kHizLocalX = HIZ_LOCAL_X;
public static const uint kHizLocalY = HIZ_LOCAL_Y;

public static const uint kRasterBatchSize = RASTER_BATCH_SIZE;
public static const uint kTranslucentBatchSize = TRANSLUCENT_BATCH_SIZE;
[[vk::constant_id(0)]]
public const uint kHeavyTileChunkQuads = HEAVY_TILE_CHUNK_QUADS;

// FR-1: micro-quad routing thresholds are no longer compile-time macros. They depend on viewport
// size, so baking them in forced a full 12-pass recompile on every resize. They now travel in
// FrameUniforms.tuningParams; see decodeMicroMaxPixels / decodeMicroCutoutMaxPixels in
// common.quad_setup_common. This module stays free of a dependency on common.v2_types.
[[vk::constant_id(2)]]
public const uint kEnableTileLights = ENABLE_TILE_LIGHTS;
public static const uint kCutoutCompactCap = CUTOUT_COMPACT_CAP;
[[vk::constant_id(1)]]
public const uint kEnableCutoutAlphaMask = ENABLE_CUTOUT_ALPHA_MASK;
[[vk::constant_id(3)]]
public const uint kEnableDiagCounters = ENABLE_DIAG_COUNTERS;
[[vk::constant_id(4)]]
public const uint kEnableTierATextures = ENABLE_TIER_A_TEXTURES;
[[vk::constant_id(5)]]
public const uint kEnableStaticBindless = ENABLE_STATIC_BINDLESS;
// Default strictly 5 (DEBUG_MODE_SHADED), NEVER 0 (OFF), so production pipelines DCE debug branches.
[[vk::constant_id(6)]]
public const uint kDebugViewMode = 5u;
public static const uint kUseSectionBasisProjection =
    (USE_SECTION_BASIS_PROJECTION != 0) ? 1u : 0u;

// Hard architectural ceilings (Spec 2.1, 3.6, 5.2; [DEC-20261207-02]).
public static const uint kAbiMaxOwnerSlots = 4194304u;
public static const uint kDefaultRuntimeSectionSlotCap = 16384u;
public static const uint kMaxOccludedQuads = 262143u;
public static const uint kMaxRasterQuads = 4194304u;
public static const uint kNoTileSentinel = 0xFFFFFFFFu;
public static const uint kCoopBinTileThreshold = 32u;

// Bit 31 of uTileTotalCounts[tileIdx] marks tiles containing at least one opaque/cutout
// Stream 1 or Stream 2 general quad, allowing blit_general to skip pure-voxel tiles.
// Bit 30 marks tiles containing micro-scattered quads (eliminating Micro-Scatter InterlockedAdd contention).
// Bit 29 marks Bin 0 tiles containing at least one Cutout quad (routing to RASTER_LARRABEE_CUTOUT).
public static const uint kTileFlagHasGeneral = 0x80000000u;
public static const uint kTileFlagHasMicro = 0x40000000u;
public static const uint kTileFlagHasCutout = 0x20000000u;
public static const uint kTileCountMask = 0x1FFFFFFFu;

public bool hasTileGeneralFlag(uint rawTileTotal)
{
    return (rawTileTotal & kTileFlagHasGeneral) != 0u;
}

public bool hasTileMicroFlag(uint rawTileTotal)
{
    return (rawTileTotal & kTileFlagHasMicro) != 0u;
}

public bool hasTileCutoutFlag(uint rawTileTotal)
{
    return (rawTileTotal & kTileFlagHasCutout) != 0u;
}

public uint unpackTileQuadCount(uint rawTileTotal)
{
    return rawTileTotal & kTileCountMask;
}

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
