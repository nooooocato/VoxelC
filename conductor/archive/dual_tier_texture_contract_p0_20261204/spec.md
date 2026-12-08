# Specification: Dual-Tier Bindless Texture System, `voxelc-texture` KTX2 (Basis Universal) Pipeline & GPU Binary Contract De-Overloading (`P0`)

**Track Type:** Feature + Architectural Refactor  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-03]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Ordering / Prerequisite:** Phase 1 & Phase 2 completed; **Priority 2 — Phase 3 & Phase 4 resume immediately after `stage1_tile_dispatch_and_blit_opt_20261206`** and execute **prior to** `world_streaming_lod_v4_20261203` (so `MacroBlockMaskBaker` opaque coverage metadata and hardware `BC7/BC4` TMU decompression are locked before P5 `BlockStateDescriptorTable` and Clipmap streaming).

## 1. Overview
This track overhauls VoxelC's texture management, offline material preprocessing, GPU binary struct contracts, and cutout rasterization path to eliminate atlas-size bottlenecks, resolve bitfield overloading in `GeneralQuad`, and enable high-resolution resource packs (`64²–1024²`) by exploiting **fixed-function GPU TMU hardware block decompression (`BC7/BC4` on Desktop Vulkan 1.2+, e.g. offloading GTX 1070's 120 TMUs at `0` shader ALU and 4–8× lower memory bandwidth, while preserving `ASTC_4x4/EAC_R11` transcode codec coverage in `libktx`)** without blowing up VGPR budgets:

1. **Dual-Tier Bindless Texture Architecture (`set = 2` Bindless + In-Place `Set 0` `9 & 14` Macro-Mask Slots)**: Extend `VulkanBindlessDescriptorSet` (`set = 2`, `bindless_bindings.slang`) to three `UPDATE_AFTER_BIND | PARTIALLY_BOUND` bindings—dynamic `(width, height, VkFormat)` Tier A `Sampler2DArray[]` color pools, dedicated Tier A `Sampler2DArray<float>[]` cutout alpha-only pools (`[[vk::binding(2, 2)]]`), and existing Tier B `Sampler2D[]` fallback—with desktop Vulkan 1.2+ `BC7/BC4` hardware TMU decompression (`RGBA8/R8` lossless fallback; `ASTC_4x4/EAC_R11` retained as offline `libktx` codec coverage for GPU-agnostic `.ktx2` caches), while slotting `g_MacroMaskWords` and `MacroMaskHeader[]` in-place at **`Set 0 binding 9`** (replacing retired `OCCUPANCY_BITMAP` fallback) and **`Set 0 binding 14`** (replacing retired `uCutoutAlphaMasks`, keeping `SET0_BINDING_COUNT = 18`).
2. **Standalone `voxelc-texture` Gradle Module (KTX2 + Basis Universal)**: Introduce a pure, Vulkan-free and Minecraft-free Gradle module (`voxelc-texture`, depending only on `voxelc-api` + `org.lwjgl:lwjgl-ktx` / `libktx`) for 3-tier semantic JSON rule resolution (`LOSSLESS` / `UASTC` / `ETC1S`), coverage-preserving alpha mip generation, dynamic 2-bit macro-block mask baking, asynchronous startup/reload + progressive on-demand KTX2 encoding, and GPU-agnostic pack-scoped persistent disk caching with content-hash invalidation and orphan GC (no arbitrary byte quota).
3. **Zero-Conflict GPU Binary Contract De-Overloading**: Unify texture/alpha/animation/macro-block indirection into 32B `MaterialEntry`, enable zero-copy layer-interpolated animations in 32B `DynamicAnimFrame`, clean all bitfield collisions in 80B `GeneralQuad` by extracting Micro-LOD V3 metadata into an 8B `StaticGeneralLodSidecar`, and store per-variant `colorTexHandle` in 24B `MaterialVariant`.
4. **Macro-Block + Analytic-Derivative Cutout Rasterization**: Upgrade `raster_larrabee` `CutoutPolicy` to query dynamic 2-bit macro-block masks at near range (Mip `0–1`, fast-rejecting empty cells and fast-promoting solid cells to opaque writes), sampling `g_AlphaArrays` (hardware-transcoded `BC4` / `EAC_R11` / `ASTC_4x4` / `R8`) only on mixed-edge cells and bypassing macro-blocks at mid/far range via analytic derivatives.

## 2. Functional Requirements

### FR-1: Dual-Tier Bindless Texture System & Resolution-Scaled Pool Sizing (`voxelc-core`)
- **Descriptor Set 2 Layout (`VulkanBindlessDescriptorSet` / `bindless_bindings.slang`)**: Expand `set = 2` (all `UPDATE_AFTER_BIND | PARTIALLY_BOUND`, compute stage; note live engine uses `set = 1` for Push Descriptors and `set = 2` for Bindless):
  - `binding = 0`: `Sampler2D<float4> g_Tex2D[4096]` — **Tier B fallback** (entities, particles, non-square/non-PoT sprites, dynamic mod textures, unadapted mod out-of-bounds atlas UVs, and transient first-load async compilation fallback).
  - `binding = 1`: `Sampler2DArray<float4> g_ColorArrays[64]` — **Tier A color pools**, dynamically created per active `(width, height, VkFormat)` tuple with **resolution-scaled initial layer capacity** (`64` layers at `<= 64²`, `16` layers at `128²–256²`, `4..8` layers at `512²–1024²` so HD packs never spike `341–682 MiB/pool` on 8 GB GPUs); animated sprites occupy contiguous `N` layers (Plan A, zero per-frame texture copies).
  - `binding = 2`: `Sampler2DArray<float> g_AlphaArrays[64]` — **Tier A cutout alpha-only pools** with coverage-preserving mip chains.
- **Runtime Hardware Target Negotiation & Microsecond Transcoding**:
  - Query Vulkan `VkPhysicalDeviceFeatures` (`textureCompressionBC`, `textureCompressionASTC_LDR`, `textureCompressionETC2`) at device initialization and select optimal native `VkFormat` targets for KTX2 Basis Universal payloads:
    - **Color (`UASTC` / `ETC1S`)**: `BC7_SRGB` (Desktop) → `ASTC_4x4_SRGB` (Mobile TBDR) → `ETC2_R8G8B8A8_SRGB` → `RGBA8_SRGB` fallback.
    - **Cutout Alpha (`UASTC` / `ETC1S`)**: `BC4_UNORM` (Desktop) → `EAC_R11_UNORM` or `ASTC_4x4_UNORM` (Mobile TBDR) → `R8_UNORM` fallback.
    - **`LOSSLESS` profile** (e.g., `<= 32²` pixel-art sprites or explicit overrides): direct `RGBA8_SRGB` / `R8_UNORM` with zero lossy compression.
  - Perform microsecond CPU transcode from cached `.ktx2` into the negotiated native `VkFormat` during GPU upload with zero shader permutation changes.
- **Mod Registration Boundary (`voxelc-api` & `voxelc-adapter`)**:
  - Expose pure JDK 25 DTOs and SPI in `voxelc-api` (e.g., `SpriteRegistration`, `SpriteCompressionProfile`, `TextureRegistryApi` with `registerSprite(key, width, height, rgba8Pixels, profileHint, animFrames)`).
  - Explicitly registered mod sprites enter Tier A; unregistered sprites or models with UVs escaping single-sprite bounds automatically fall back to Tier B `g_Tex2D[]` during meshing.

### FR-2: Standalone `voxelc-texture` Module (`KTX2` + Basis Universal) & Persistent Pack Cache
- **Module Isolation & Tech-Stack Governance**:
  - Register the new `voxelc-texture` Gradle module and `org.lwjgl:lwjgl-ktx` (`3.4.3`, with multi-platform `libktx` natives) in `settings.gradle`, `gradle/libs.versions.toml`, and `conductor/tech-stack.md` **before** implementation.
  - Enforce module boundaries: `voxelc-texture` depends only on `voxelc-api`, `lwjgl-core`, and `lwjgl-ktx` (zero dependency on Vulkan, Minecraft, Fabric, `voxelc-core`, `voxelc-adapter`, or `voxelc-agent`).
- **3-Tier Layered Semantic JSON Configuration**:
  - Merge rules in precedence order: `defaults` (resolution thresholds mapping e.g. `<= 32` to `LOSSLESS` and `> 32` to `UASTC`, default cutout alpha profile `UASTC`, macro-block `enabledMinRes` & `cellSize`) → wildcard `overrides` (`match` globs) → exact single-sprite overrides.
  - Rules express cross-platform semantic compression profiles (`LOSSLESS`, `UASTC`, `ETC1S`) rather than hardware-locked formats (`BC7`/`ASTC`), with optional debug target overrides.
- **Coverage-Preserving Alpha Mips & Dynamic 2-Bit Macro-Block Masks**:
  - Generate alpha mip chains preserving cutout coverage at target alpha cutoff thresholds before KTX2 encoding.
  - Bake 2-bit macro-block state grids (`00 = empty`, `01 = solid`, `10/11 = mixed`) dynamically per sprite resolution and configured `cellSize` (default `8×8` texels), packed into a compact global `uint32` word buffer (`g_MacroMaskWords` bound in-place at **`Set 0 binding 9`**) indexed by `MacroMaskHeader[]` (`Set 0 binding 14`, replacing obsolete `uCutoutAlphaMasks` and cleaning `PixelXRayReport.java` `CutoutAlphaMaskLayout` references; `SET0_BINDING_COUNT = 18` preserved).
- **Batch Pre-Encoding, Non-Blocking HD First-Load Fallback & GPU-Agnostic Pack-Scoped Disk Cache (No Arbitrary Byte Cap)**:
  - Run multithreaded async KTX2 encoding (Basis Universal `UASTC` / `ETC1S` with Zstd supercompression for compressed profiles; lossless KTX2/raw mip payload for `LOSSLESS`) during startup / resource-pack reload and progressive on-demand async encoding: **when a cold `256²–1024²` pack has uncached sprites still encoding in the background, display immediate raw/Tier-B sprites (`0` client freeze, `0` purple-black missing-texture checkers) and atomically swap handles to Tier-A `BC7/BC4` at Stage-0 frame boundaries as `.ktx2` entries complete**.
  - Cache key is **100% GPU-agnostic**: `SHA-256(rawImageBytes + mcmetaBytes + effectiveRuleConfig + encoderVersion)` — a compiled pack cache can be shared across Desktop (`BC7/BC4`) and Mobile (`ASTC/EAC`) without re-encoding.
  - **No fixed MiB LRU quota**: Total disk footprint naturally equals the encoded size of active resource packs and mods. Prevent unbounded growth via content-hash invalidation, stale/orphan entry GC (pruning entries unreferenced across `N` launches plus an explicit clear-cache action), and KTX2 header + CRC32 verification that silently discards and re-encodes corrupted entries.

### FR-3: GPU Binary Contract De-Overloading (`voxelc-core` + `v2_types.slang`)
- **`MaterialEntry` (32B, `std430 ArrayStride = 32`, zero bloat)**:
  - `+0` `variantOffset`, `+4` `variantCount`, `+8` `tintType`, `+12` `flags` (`emissive`, `doubleSided`, `alphaCutoffMode`, `lightEmission`, `pbrClass`), `+16` `overlayMatId`.
  - `+20` `colorTexHandle`: `[31] isTierB`; Tier A = `[30] reserved(0)` + `[29:24] arrayPoolId (0..63)` + `[23:0] baseLayer`; Tier B = `[23:0] bindlessSlot` (represented in Java via `dev.voxelc.api.contract.PackedTextureHandle`; `alphaNone()` forbidden on `colorTexHandle`).
  - `+24` `alphaTexHandle`: `0xFFFFFFFFu` if no standalone alpha; otherwise same handle encoding targeting `g_AlphaArrays` / Tier B.
  - `+28` `animAndMacroId`: `[15:0] animSlot` (`0 = static`), `[31:16] macroMaskId` (`0 = none`, `1..N` indexes `MacroMaskHeader`).
- **`MaterialVariant` (24B, `std430 ArrayStride = 24`, zero bloat)**:
  - Retain `uvMin` (`+0`), `uvMax` (`+8`), `uvTransform` (`+16`).
  - Repurpose `+20` (`extraFlags`) as `colorTexHandle` (always populated on CPU upload—defaulting to `MaterialEntry.colorTexHandle` or overridden per variant for multi-texture random variants / Tier B fallback), enabling branch-free sampling in `blit_voxel.slang` with zero extra cache-line reads.
- **`DynamicAnimFrame` (32B, `std430 ArrayStride = 32`, dual-mode)**:
  - Add `ANIM_FLAG_LAYER_MODE` in `flags`: Tier A reads `layerOffsetA`, `layerOffsetB`, `blendFactor` to interpolate `baseLayer + layerOffsetA/B` directly with zero texture copies; Tier B preserves existing `uvOffsetA/B` + `uvSize` offset interpolation.
- **`GeneralQuad` (80B, `std430 ArrayStride = 80`) + `StaticGeneralLodSidecar` (8B)**:
  - Extract all Micro-LOD V3 metadata (`lodProfileId`, `planeRank`, `facingGroup`, `coherentHash`, `canStretch`, `solidifyPreblend`, `isOuterShell`, and 1D chain topology `rank/remaining/axis/strandHash`) into a parallel 8B `StaticGeneralLodSidecar` buffer matching `STATIC_GENERAL_QUAD` indexing (bound in `quad_setup_general`, `blit_general`, `raster_translucent`, and `debug_blit` under strict `!isDynamic && hasGeneralLodSidecar(gq)` on-demand guards per Track D — do **not** strip those conditional sidecar bindings in Phase 4; `raster_larrabee` receives 4-bit `(spanU - 1, spanV - 1)` via `RasterQuad`).
  - Cleaned `GeneralQuad` layout (zero bitfield collisions):
    - `+0` `float3 origin`
    - `+12` `uint packedMeta`: `[10:0]` unchanged (`renderLayer[1:0]`, `alphaCutoff[3:2]`, `doubleSided[4]`, `isCameraRelative[5]`, `useSmoothLightGrid[6]`, `disableDirShade[7]`, `normalDirHint[10:8]`); `[11]` explicit `hasBakedVertexLight`; `[12]` `isTriangle` (unchanged); `[13]` `hasLodSidecar`; `[15:14]` reserved; `[31:16]` **`16-bit materialId` for Stream 1** (`isCameraRelative == 0`) or **Tier B `bindlessSlot` for Stream 2** (`isCameraRelative == 1`), unified in Slang via a minimal `resolveGeneralTexHandle()` helper.
    - `+16` `float3 edgeU`, `+28` `uint packedColor`, `+32` `float3 edgeV`.
    - `+44` `uint packedLight`: 4×`uint8` baked vertex light if `hasBakedVertexLight`; else block/sky light + oct16 normal (no 1D chain overload).
    - `+48` `float2 uvOrigin`, `+56` `float2 uvAxisU`, `+64` `float2 uvAxisV` (local `[0,1]` sprite UVs for Tier A; texture UVs for Tier B).
    - `+72` `uint bakedShadeOrAux`: 4×`uint8` baked vertex shade if `hasBakedVertexLight`; else fluid `tileSpan` / aux params.
    - `+76` `uint auxFlags`: preserves full 4-bit `depthBiasTier` (`[27:24]`) and Stream 2 `overlayFlags` (`[19:16]`: hurt flash, white flash, enchant glint, block crack), with `animSlot` migrated to `MaterialEntry`.

### FR-4: Cutout Rasterization Switch (`raster_larrabee` + `CutoutPolicy`)
- Replace fixed 16×16 `CutoutAlphaMask` (64B) lookups in `raster_larrabee` `CutoutPolicy` with:
  1. Compute analytic UV derivatives (`dUV/dx`, `dUV/dy`) to determine target mip level.
  2. When `macroMaskId != 0` and mip level falls within `MacroMaskHeader.maxMipThreshold` (near range, Mip `0–1`): look up 2-bit state in `g_MacroMaskWords` — `empty` discards immediately, `solid` degrades to opaque write without texture fetch, `mixed` samples `g_AlphaArrays` (`BC4` / `EAC_R11` / `ASTC_4x4` / `R8`).
  3. At mid/far range (mip > `maxMipThreshold`) or when `macroMaskId == 0`: skip macro-block lookup and sample `g_AlphaArrays` directly at analytic mip level.
- Branch between Tier A (`g_ColorArrays` / `g_AlphaArrays`) and Tier B (`g_Tex2D`) strictly inside minimal sampling helpers to prevent double-inlining of shading functions, and guard bindless array indexing with a **uniform-warp fast path (`if (WaveActiveAllEqual(poolOrSlot)) arr[WaveReadLaneFirst(poolOrSlot)] else arr[NonUniformResourceIndex(poolOrSlot)]`)** so coherent warps bypass pre-Turing (`GP104 / sm_61`) `VOTE+SHFL+BRA` waterfall loops and TMU header serialization.

## 3. Non-Functional Requirements
- **Strict Module Boundaries (`AGENTS.md`)**: `voxelc-api` JDK 25 stdlib only; `voxelc-texture` zero Vulkan/MC/Fabric dependencies (`voxelc-api` + `lwjgl-ktx` only); `voxelc-shader-compiler` Vulkan-free; `voxelc-core` zero MC/Fabric/slang-java imports.
- **Shader Static Metrics & Occupancy Gate**: `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`, `sm_61` / `sm_86`) MUST maintain `0/0` register spills AND `Local Memory == 0 B` across all passes and preserve authoritative register ceilings (hot passes `ptxas <= 76`, `ENV_SKY_CLOUDS <= 64`, live driver ISA `/api/shader-isa <= 64` target, heavy passes `RASTER_LARRABEE_CUTOUT <= 96` & production `RASTER_TRANSLUCENT <= 64`).
- **Code Quality & Cohesion**: Single-purpose cohesive Java/Slang modules (no hard file line-count cap; `>= 800` lines surfaced via `build/reports/atlas/large-files.md` soft review warning); `npx jscpd` duplication `< 3%` across Java + Slang; unit test coverage `> 80%` for new code.
- **Cross-Format KTX2 Cache & Desktop `BC7/BC4` Runtime Focus**: Pure Vulkan 1.2+ bindless compute pipeline delivering zero-ALU TMU hardware `BC7`/`BC4` decompression on desktop GPUs (`ASTC_4x4`/`EAC_R11` transcode paths verified via `voxelc-texture` `libktx` unit tests to keep `.ktx2` disk caches 100% format-agnostic).

## 4. Acceptance Criteria
1. All updated GPU binary layouts (`MaterialEntry` 32B, `MaterialVariant` 24B, `DynamicAnimFrame` 32B, `GeneralQuad` 80B, `StaticGeneralLodSidecar` 8B, `MacroMaskHeader`) pass Java serialization round-trip tests and SPIR-V 1.5 `ArrayStride` contract tests.
2. `VulkanBindlessDescriptorSet` (`set = 2` bindings `0/1/2`: `g_Tex2D[4096]`, `g_ColorArrays[64]`, `g_AlphaArrays[64]`) and in-place `Set 0` slots (`9 = uMacroMaskWords`, `14 = uMacroMaskHeaders`, `COUNT = 18`) pass descriptor parity tests, resolution-scaled initial layer allocation (`64/16/4..8`), Tier A layer-interpolated animation, and non-blocking cold HD pack Tier-B -> Tier-A Stage-0 frame-boundary atomic swap.
3. `voxelc-texture` passes unit tests for 3-tier semantic JSON rule merging, coverage-preserving alpha mip generation, dynamic `cellSize` 2-bit macro-block baking, KTX2 Basis Universal (`UASTC`/`ETC1S`) encoding and transcoding to `BC7`/`BC4`/`ASTC_4x4`/`EAC_R11`/`RGBA8`/`R8`, GPU-agnostic content-hash incremental cache hits, progressive on-demand encoding, CRC32 corruption self-healing, and orphan GC.
4. `ShaderStaticMetricsReportTest` passes with `0/0` register spills and register counts within authoritative ceilings (hot passes `ptxas <= 76`, live ISA `<= 64` target, `RASTER_LARRABEE_CUTOUT <= 96`, `RASTER_TRANSLUCENT <= 96`).
5. Full `./gradlew build` across all 8 Gradle modules (including `PMD Cyclomatic <= 80` gate from `Track 0`) and 8-module `npx jscpd < 3%` pass cleanly.
6. Real-GPU `:voxelc-adapter:runClientWithAgent` with live `/api/shader-isa` + `/api/metrics` inspection verifies: (a) zero visual regression on vanilla 16² textures, entities/overlays, animated blocks, and Micro-LOD V3; (b) measurable cutout pass time & L1 bandwidth improvement on high-res (`128²–1024²`) foliage scenes.

## 5. Out of Scope
- `P2` translucent pipeline decoupling and 64-bit atomic-free fallback.
- `world_streaming_lod_v4_20261203` work (`BlockStateDescriptorTable`, `SizeClassSlabAllocator`, Clipmap LOD `1..5`, `.vclod` cache, 4-Port adapter refactor).
- LabPBR normal/specular texture array channels (`_n` / `_s` pools can reuse the same KTX2 + dynamic pool mechanism in a future track).
