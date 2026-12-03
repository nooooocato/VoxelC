# Specification: Dual-Tier Bindless Texture System, `voxelc-texture` Offline BCn/Macro-Block Pipeline & GPU Binary Contract De-Overloading (`P0`)

**Track Type:** Feature + Architectural Refactor  
**Ordering / Prerequisite:** Standalone `P0` track executed **prior to** `world_streaming_lod_v4_20261203` (establishes clean `MaterialEntry` / `GeneralQuad` / `StaticGeneralLodSidecar` binary contracts and dual-tier bindless texture infrastructure).

## 1. Overview
This track overhauls VoxelC's texture management, offline material preprocessing, GPU binary struct contracts, and cutout rasterization path to eliminate atlas-size bottlenecks, resolve bitfield overloading in `GeneralQuad`, and enable high-resolution resource packs (`64²–1024²`) without blowing up L1 texture bandwidth or VGPR budgets:

1. **Dual-Tier Bindless Texture Architecture (`set = 1`)**: Extend `VulkanBindlessDescriptorSet` from a single `Sampler2D[]` binding to three `UPDATE_AFTER_BIND | PARTIALLY_BOUND` bindings—dynamic `(width, height, VkFormat)` Tier A `Sampler2DArray[]` color pools, dedicated Tier A `Sampler2DArray<float>[]` cutout alpha-only pools (`BC4_UNORM` / `R8_UNORM`), and existing Tier B `Sampler2D[]` fallback—with automatic runtime fallback to uncompressed `RGBA8_SRGB` / `R8_UNORM` on GPUs without `textureCompressionBC`.
2. **Standalone `voxelc-texture` Gradle Module**: Introduce a pure, Vulkan-free and Minecraft-free Gradle module (`voxelc-texture`, depending only on `voxelc-api` + a third-party BCn encoder) for layered JSON rule resolution, coverage-preserving alpha mip generation, dynamic 2-bit macro-block mask baking, asynchronous startup/reload + progressive on-demand BC7/BC4 encoding, and pack-scoped persistent disk caching with content-hash invalidation and orphan GC (no arbitrary byte quota).
3. **Zero-Conflict GPU Binary Contract De-Overloading**: Unify texture/alpha/animation/macro-block indirection into 32B `MaterialEntry`, enable zero-copy layer-interpolated animations in 32B `DynamicAnimFrame`, clean all bitfield collisions in 80B `GeneralQuad` by extracting Micro-LOD V3 metadata into an 8B `StaticGeneralLodSidecar`, and store per-variant `colorTexHandle` in 24B `MaterialVariant`.
4. **Macro-Block + Analytic-Derivative Cutout Rasterization**: Upgrade `raster_larrabee` `CutoutPolicy` to query dynamic 2-bit macro-block masks at near range (Mip `0–1`, fast-rejecting empty cells and fast-promoting solid cells to opaque writes), sampling `g_AlphaArrays` (`BC4`) only on mixed-edge cells and bypassing macro-blocks at mid/far range via analytic derivatives.

## 2. Functional Requirements

### FR-1: Dual-Tier Bindless Texture System (`voxelc-core`)
- **Descriptor Set 1 Layout (`VulkanBindlessDescriptorSet`)**: Expand `set = 1` (all `UPDATE_AFTER_BIND | PARTIALLY_BOUND`, compute stage):
  - `binding = 0`: `Sampler2D<float4> g_Tex2D[4096]` — **Tier B fallback** (entities, particles, non-square/non-PoT sprites, dynamic mod textures, unadapted mod out-of-bounds atlas UVs).
  - `binding = 1`: `Sampler2DArray<float4> g_ColorArrays[64]` — **Tier A color pools**, dynamically created per active `(width, height, VkFormat)` tuple; animated sprites occupy contiguous `N` layers (Plan A, zero per-frame texture copies).
  - `binding = 2`: `Sampler2DArray<float> g_AlphaArrays[64]` — **Tier A cutout alpha-only pools** (`BC4_UNORM` or JSON-configured `R8_UNORM`) with coverage-preserving mip chains.
- **Runtime Hardware Capability Fallback**: Query `VkPhysicalDeviceFeatures.textureCompressionBC` at device initialization. When unsupported (e.g., mobile TBDR), transparently route all BC7/BC4 pool requests to `RGBA8_SRGB` / `R8_UNORM` pools without shader permutation changes.
- **Mod Registration Boundary (`voxelc-api` & `voxelc-adapter`)**:
  - Expose pure JDK 25 DTOs and SPI in `voxelc-api` (e.g., `SpriteRegistration`, `SpriteFormatHint`, `TextureRegistryApi` with `registerSprite(key, width, height, rgba8Pixels, formatHint, animFrames)`).
  - Explicitly registered mod sprites enter Tier A; unregistered sprites or models with UVs escaping single-sprite bounds automatically fall back to Tier B `g_Tex2D[]` during meshing.

### FR-2: Standalone `voxelc-texture` Module & Persistent Pack Cache
- **Module Isolation & Tech-Stack Governance**:
  - Register the new `voxelc-texture` Gradle module and the selected third-party BCn encoder dependency (preferring FFM binding or high-performance pure-Java library; bundled multi-platform JNI binaries as fallback) in `settings.gradle`, `gradle/libs.versions.toml`, and `conductor/tech-stack.md` **before** implementation.
  - Enforce module boundaries: `voxelc-texture` depends only on `voxelc-api` and its encoder/JSON libraries (zero dependency on Vulkan, LWJGL, Minecraft, Fabric, `voxelc-core`, `voxelc-adapter`, or `voxelc-agent`).
- **3-Tier Layered JSON Configuration**:
  - Merge rules in precedence order: `defaults` (resolution thresholds, default cutout alpha format, macro-block `enabledMinRes` & `cellSize`) → wildcard `overrides` (`match` globs) → exact single-sprite overrides.
- **Coverage-Preserving Alpha Mips & Dynamic 2-Bit Macro-Block Masks**:
  - Generate alpha mip chains preserving cutout coverage at target alpha cutoff thresholds.
  - Bake 2-bit macro-block state grids (`00 = empty`, `01 = solid`, `10/11 = mixed`) dynamically per sprite resolution and configured `cellSize` (default `8×8` texels), packed into a compact global `uint32` word buffer (`g_MacroMaskWords`) indexed by `MacroMaskHeader[]` (`wordOffset`, `gridW`, `gridH`, `maxMipThreshold`).
- **Batch Pre-Encoding, Progressive Encoding & Pack-Scoped Disk Cache (No Arbitrary Byte Cap)**:
  - Run multithreaded async encoding during game startup / resource-pack reload to compile active packs + mod sprites into persistent disk cache, and support progressive on-demand async encoding for late-loaded mod sprites during gameplay or single-file edits on hot-reload.
  - Cache key: `SHA-256(rawImageBytes + mcmetaBytes + effectiveRuleConfig + encoderVersion + bcSupportFlag)`.
  - **No fixed MiB LRU quota**: Total disk footprint naturally equals the encoded size of active resource packs and mods. Prevent unbounded growth via content-hash invalidation, stale/orphan entry GC (pruning entries unreferenced across `N` launches plus an explicit clear-cache action), and Magic + CRC32 verification that silently discards and re-encodes corrupted entries.

### FR-3: GPU Binary Contract De-Overloading (`voxelc-core` + `v2_types.slang`)
- **`MaterialEntry` (32B, `std430 ArrayStride = 32`, zero bloat)**:
  - `+0` `variantOffset`, `+4` `variantCount`, `+8` `tintType`, `+12` `flags` (`emissive`, `doubleSided`, `alphaCutoffMode`, `lightEmission`, `pbrClass`), `+16` `overlayMatId`.
  - `+20` `colorTexHandle`: `[31] isTierB`; Tier A = `[30:24] arrayPoolId (0..63)` + `[23:0] baseLayer`; Tier B = `[23:0] bindlessSlot`.
  - `+24` `alphaTexHandle`: `0xFFFFFFFFu` if no standalone alpha; otherwise same handle encoding targeting `g_AlphaArrays` / Tier B.
  - `+28` `animAndMacroId`: `[15:0] animSlot` (`0 = static`), `[31:16] macroMaskId` (`0 = none`, `1..N` indexes `MacroMaskHeader`).
- **`MaterialVariant` (24B, `std430 ArrayStride = 24`, zero bloat)**:
  - Retain `uvMin` (`+0`), `uvMax` (`+8`), `uvTransform` (`+16`).
  - Repurpose `+20` (`extraFlags`) as `colorTexHandle` (always populated on CPU upload—defaulting to `MaterialEntry.colorTexHandle` or overridden per variant for multi-texture random variants / Tier B fallback), enabling branch-free sampling in `blit_voxel.slang` with zero extra cache-line reads.
- **`DynamicAnimFrame` (32B, `std430 ArrayStride = 32`, dual-mode)**:
  - Add `ANIM_FLAG_LAYER_MODE` in `flags`: Tier A reads `layerOffsetA`, `layerOffsetB`, `blendFactor` to interpolate `baseLayer + layerOffsetA/B` directly with zero texture copies; Tier B preserves existing `uvOffsetA/B` + `uvSize` offset interpolation.
- **`GeneralQuad` (80B, `std430 ArrayStride = 80`) + `StaticGeneralLodSidecar` (8B)**:
  - Extract all Micro-LOD V3 metadata (`lodProfileId`, `planeRank`, `facingGroup`, `coherentHash`, `canStretch`, `solidifyPreblend`, `isOuterShell`, and 1D chain topology `rank/remaining/axis/strandHash`) into a parallel 8B `StaticGeneralLodSidecar` buffer matching `STATIC_GENERAL_QUAD` indexing (read only by `quad_setup_general` / chain stretch; zero bandwidth in `blit_general` and `raster_translucent`).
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
  2. When `macroMaskId != 0` and mip level falls within `MacroMaskHeader.maxMipThreshold` (near range, Mip `0–1`): look up 2-bit state in `g_MacroMaskWords` — `empty` discards immediately, `solid` degrades to opaque write without texture fetch, `mixed` samples `g_AlphaArrays` (`BC4` / `R8`).
  3. At mid/far range (mip > `maxMipThreshold`) or when `macroMaskId == 0`: skip macro-block lookup and sample `g_AlphaArrays` directly at analytic mip level.
- Branch between Tier A (`g_ColorArrays` / `g_AlphaArrays`) and Tier B (`g_Tex2D`) strictly inside minimal sampling helpers to prevent double-inlining of shading functions.

## 3. Non-Functional Requirements
- **Strict Module Boundaries (`AGENTS.md`)**: `voxelc-api` JDK 25 stdlib only; `voxelc-texture` zero Vulkan/LWJGL/MC dependencies; `voxelc-shader-compiler` Vulkan-free; `voxelc-core` zero MC/Fabric/slang-java imports.
- **Shader Static Metrics & Occupancy Gate**: `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`, `sm_61` / `sm_86`) MUST maintain `0/0` register spills across all passes and preserve target VGPR ceilings (`RASTER_LARRABEE <= 64`, `BLIT_VOXEL <= 64`, `QUAD_SETUP <= 64`, `RASTER_TRANSLUCENT <= 96`).
- **Code Quality & Cohesion**: All new/refactored Java files `< 600` lines; `npx jscpd` duplication `< 3%` across Java + Slang; unit test coverage `> 80%` for new code.
- **Portability**: Pure Vulkan 1.2+ bindless compute pipeline supporting both desktop IMR (`BC7`/`BC4`) and mobile TBDR (`RGBA8`/`R8` fallback).

## 4. Acceptance Criteria
1. All updated GPU binary layouts (`MaterialEntry` 32B, `MaterialVariant` 24B, `DynamicAnimFrame` 32B, `GeneralQuad` 80B, `StaticGeneralLodSidecar` 8B, `MacroMaskHeader`) pass Java serialization round-trip tests and SPIR-V 1.5 `ArrayStride` contract tests.
2. `VulkanBindlessDescriptorSet` creates and updates `set = 1` bindings `0/1/2` (`g_Tex2D[4096]`, `g_ColorArrays[64]`, `g_AlphaArrays[64]`), dynamic `(res, VkFormat)` pool allocation, Tier A layer-interpolated animation, and `textureCompressionBC = false` fallback to `RGBA8_SRGB`/`R8_UNORM`.
3. `voxelc-texture` passes unit tests for 3-tier JSON rule merging, coverage-preserving alpha mip generation, dynamic `cellSize` 2-bit macro-block baking, BC4/BC7 encoding, content-hash incremental cache hits, progressive on-demand encoding, CRC32 corruption self-healing, and orphan GC.
4. `ShaderStaticMetricsReportTest` passes with `0/0` register spills and VGPR counts within ceilings (`RASTER_LARRABEE <= 64`, `BLIT_VOXEL <= 64`, `QUAD_SETUP <= 64`, `RASTER_TRANSLUCENT <= 96`).
5. Full `./gradlew build` across all 6 Gradle modules and `npx jscpd < 3%` pass cleanly.
6. Real-GPU `:voxelc-adapter:runClientWithAgent` with live `/api/shader-isa` + `/api/metrics` inspection verifies: (a) zero visual regression on vanilla 16² textures, entities/overlays, animated blocks, and Micro-LOD V3; (b) measurable cutout pass time & L1 bandwidth improvement on high-res (`128²–1024²`) foliage scenes.

## 5. Out of Scope
- `P2` translucent pipeline decoupling and 64-bit atomic-free fallback.
- `world_streaming_lod_v4_20261203` work (`BlockStateDescriptorTable`, `SizeClassSlabAllocator`, Clipmap LOD `1..5`, `.vclod` cache, 4-Port adapter refactor).
- LabPBR normal/specular texture array channels (`_n` / `_s` pools can reuse the same dynamic pool mechanism in a future track).
- ASTC / ETC2 hardware compression encoders for mobile (mobile uses `RGBA8_SRGB` / `R8_UNORM` fallback in this track).
