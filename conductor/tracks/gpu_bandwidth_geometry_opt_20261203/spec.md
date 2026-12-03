# Specification: GPU Bandwidth, Geometry Fast-Paths & Binary Contract Optimization

**Track Type:** Refactor (Performance & Binary Contract Optimization)  
**Baseline Profile:** `IMR_SSBO_MINMAX` (`ptxas -arch=sm_86`, `ShaderStaticMetricsReportTest`)

## 1. Overview
Building on the completed `native_visibility_compute_opt_20261202` and `slang_compute_occupancy_opt_20261203` baselines, this track eliminates the remaining GPU memory bandwidth, geometry setup, and SSBO cache-locality bottlenecks while preserving cross-platform IMR/TBDR portability, Two-Phase Hi-Z zero-flicker accuracy, and future shader-pack extensibility:

1. **64B `SectionMeta` & Stream 0 Geometry / Light Redundancy Elimination:** Upgrade `SectionMeta` from 48B to 64B cache-line alignment (preserving `Stream1Bounds`), add Stream 0 six-direction cumulative bucket offsets + Section basis-vector 3-FMA projection (with a compile-time nonlinear deformation fallback switch), and add `FLAG_UNIFORM_LIGHT` fast-path skipping 3×3 `LightGrid` sampling when a section's `18³` light grid is strictly uniform.
2. **64B Compact `RasterQuad` (`-55.6%` Struct Bandwidth):** Remove redundant `EdgeEq[5]` from `RasterQuad` (144B → 64B), storing `invH0..2`, `depthPlane`, `primId`, `maxNdcZ`, `rasterFlags`, and packed `edgeCornerBits`, while reducing per-pixel inside/depth dot products in `raster_larrabee` from 6 to 4.
3. **Tile-Subblock-Major `VisBufferSsbo`:** Reorder SSBO `uVisBuffer` addressing into 32×32 Tile / 8×4 Subblock-major layout inside `IVisBuffer` (`VisBufferSsbo` only; `VisBufferImageR64` stays hardware 2D), giving `raster_larrabee`, `hiz_build`, and `blit_*` contiguous 2D cache locality.
4. **Portable Wave Atomic Coalescing:** Add loop-free `WaveActiveAllEqual` (and bounded `<= 2`-step uniform coalescing) in `quad_setup_common` / `tile_scatter` / Micro-Scatter without `WaveMatch` or unbounded `while` loops.
5. **Zero-Cost Phase 2 Empty Skip & Fast-Clear Sky Skip:** Make Phase 2 `TILE_PREFIX_SUM` / downstream passes skip cleanly when zero sections/quads resurrect, and use hardware `vkCmdClearColorImage` Fast Clear on `uOutColor`/`uOutDepth` so `blit_voxel` exits early on empty sky tiles with zero writes and zero ghosting.
6. **`R32_SFLOAT` `STORAGE_IMAGE_BIT` Capability Probe:** Probe `VK_FORMAT_R32_SFLOAT` storage-image support in `CapabilityEvaluator` / adapter device probe and fall back cleanly to an internal copy path in `RenderpearlResolveBridge` when unsupported.

## 2. Functional Requirements

### FR-1: 64B `SectionMeta`, Stream 0 6-Direction Bucketing & `UNIFORM_LIGHT` Fast Path
- **64B Cache-Line-Aligned `SectionMeta` (`v2_types.slang` & `SectionMetaLayout.java`, Forward-Compatible with V4 Streaming/LOD)**:
  - Expand `SectionMeta` from 48B to **64B** (`std430 ArrayStride = 64`), retaining existing offsets `0..47` (including `Stream1Bounds` at `+40`), and appending:
    - `+48`: `voxelDirEnd01` (`uint16 dirEnd0 | (dirEnd1 << 16)`)
    - `+52`: `voxelDirEnd23` (`uint16 dirEnd2 | (dirEnd3 << 16)`)
    - `+56`: `voxelDirEnd45` (`uint16 dirEnd4 | (dirEnd5 << 16)`)
    - `+60`: `uniformLightAndReserved` (`[7:0]` packed uniform `(sky << 4) | block` when `FLAG_UNIFORM_LIGHT` is set; `[31:8]` zero-reserved for future pooled `biomePaletteSlot` in World Streaming / Clipmap LOD v4).
  - Reserve **3-bit `LOD` (`[2:0]`, `LOD_MASK = 0x7`, `0..7`)** in `lodAndFlags` now so future Clipmap `LOD 0..5` requires zero secondary binary-contract breaks; shift flags cleanly to:
    - `[3]` `FLAG_ACTIVE` (`1 << 3`)
    - `[4]` `FLAG_HAS_TRANSLUCENT` (`1 << 4`)
    - `[5]` `FLAG_HAS_STREAM1_BOUNDS` (`1 << 5`)
    - `[6]` `FLAG_UNIFORM_LIGHT` (`1 << 6`)
- **Stream 0 6-Direction Bucketing (`GreedyMesher` & uploaders)**:
  - `GreedyMesher.mesh(...)` emits Stream 0 `QuadData` grouped contiguously by `QuadDirection` (`0..5`: `+X, -X, +Y, -Y, +Z, -Z`) and returns cumulative end offsets (`dirEnds[6]`).
  - `VmaRegionArena` / `SectionUploadController` / `BackgroundSectionPacker` pack `dirEnds[0..5]` into the 64B `SectionMeta`.
- **Strict `UNIFORM_LIGHT` Detection & Blit Fast Path**:
  - Detect during section light packing whether all `18×18×18` entries in `lightGrid` are strictly identical (`minLight == maxLight`, 100% visual equivalence).
  - When equal, set `FLAG_UNIFORM_LIGHT` and pack `(sky << 4) | block` in `SectionMeta`; in `blit_voxel.slang` (and `blit_general.slang` smooth-light path), bypass all 3×3 `uLightGridWords` SSBO reads whenever `FLAG_UNIFORM_LIGHT` is set (or `lightGridSlot == 0xFFFFFFFFu`, unifying with future LOD/pooled-light fallback) and sample `uLightmap` directly using the uniform light coordinates (preserving emissive/AO behavior).

### FR-2: Section Basis-Vector 3-FMA Projection & Section-Level Axial Backface Skipping (`quad_setup.slang`)
- **Section Basis-Vector 3-FMA Projection**:
  - Precompute section `clipOrigin = mul(camRelViewProj, float4(secOrigin, 1.0))` and axis steps `stepX/Y/Z = mul(camRelViewProj, float4(axis, 0.0))` once per visible section in `quad_setup.slang`.
  - Evaluate per-quad `c0`, `du`, `dv` via 3 FMAs instead of per-quad 4×4 matrix multiplies.
  - Guard with compile-time specialization constant / `common/config.slang` toggle (`kUseSectionBasisProjection`, default enabled) so nonlinear Stream 0 vertex-deformation shader packs can fall back cleanly to full per-quad matrix projection.
- **Section-Level 6-Direction Backface Skip**:
  - When the camera is outside the section bounds and `kUseSectionBasisProjection` is enabled, skip back-facing direction buckets (`0..5`) via `SectionMeta` `dirEnds` before reading any `QuadData` (skipping up to 3/6 directions); when inside the section or in fallback mode, evaluate all 6 buckets.

### FR-3: Compact 64B `RasterQuad` (`v2_types.slang`, `RasterQuadLayout.java` & Rasterizers)
- Replace 144B `RasterQuad` with a **64B (`4 × float4`, `std430 ArrayStride = 64`)** layout removing redundant `EdgeEq[5]`:
  - `+0`: `float3 invH_row0; uint primId;`
  - `+16`: `float3 invH_row1; uint rasterFlags;` (`[1:0]` `renderLayer`, `[2]` `isTriangle`, `[31:3]` reserved/material)
  - `+32`: `float3 invH_row2; float maxNdcZ;`
  - `+48`: `float3 depthPlane; uint edgeCornerBits;` (`[9:0]` packed 2-bit corner bits for edges `0..4`)
- Extract shared homography edge-evaluation helpers in `common/quad_setup_common.slang` so:
  - Pixel-level tests (`raster_larrabee.slang`, `evalMicroQuadPixel`, `raster_translucent.slang`) perform 4 dot products (`invH0`, `invH1`, `invH2`, `depthPlane`) and check `u >= 0 && v >= 0 && u <= w && v <= w && z <= 1.0` (or triangle `u >= 0 && v >= 0 && (w - u - v) >= 0`).
  - Subblock 8×4 coarse tests derive edge equations `(eU, eW-eU, eV, eW-eV)` and `(-depthPlane.x, -depthPlane.y, 1 - depthPlane.z)` using `edgeCornerBits`.
- Update `RasterQuadLayout.java`, `ViewportSizing.java`, and SPIR-V / shader contract tests (`SlangCommonLibraryContractTest`, etc.).

### FR-4: `VisBufferSsbo` Tile-Subblock-Major Layout (`backend_interfaces.slang`)
- Keep `VisBufferImageR64` (`RWTexture2D<uint64_t>`) unchanged.
- Reorder `VisBufferSsbo` indexing inside `common/backend_interfaces.slang` to 32×32 Tile / 8×4 Subblock-major:
  - `numTilesX = (width + 31u) >> 5u`, tile index `ty * numTilesX + tx`, subblock `0..15`, lane `0..31`:
    `offset = ((ty * numTilesX + tx) << 10u) | (sb << 5u) | lane`.
  - Pass `numTilesX` (or compute `(width + 31u) >> 5u`) uniformly inside `IVisBuffer` helpers without leaking raw linear `y * width + x` indexing anywhere in passes or `voxelc_api.slang`.
  - Size `visBuffer` allocation in `ViewportSizing` to `totalTiles * 1024 * 8` bytes and dispatch `clear.slang` over `totalTiles * 1024` lanes.

### FR-5: Portable Wave Atomic Coalescing (Binning & Micro-Scatter)
- Use Vulkan 1.2 core subgroup intrinsics only (strictly forbidding `WaveMatch` / NV-only ops and unbounded `while` loops):
  - **Binning (`recordTileBins` in `quad_setup_common.slang` & `tile_scatter.slang`)**: For single-tile quads (`tx0 == tx1 && ty0 == ty1`), coalesce uniform waves via `WaveActiveAllEqual(tileIdx)` into a single `InterlockedAdd` on `WaveIsFirstLane()`, distributing offsets via `WaveReadLaneFirst` + `WavePrefixCountBits`.
  - **Micro-Scatter (`commitMicroQuadPixel` / `rasterizeMicroQuadOpaqueHomography`)**: When all active lanes in a wave target the same packed pixel coordinate (`WaveActiveAllEqual(packedCoord)`), reduce the winning `uint64_t` payload (`WaveActiveMax` / bounded `<= 2`-round uniform merge) and issue a single `writeVisMaxPrecheckedNoReturn`.

### FR-6: Zero-Cost Hi-Z Phase 2 Empty Skip & Hardware Fast Clear Empty-Sky Skip
- **Two-Phase Hi-Z Exactness + Zero-Cost Empty Phase 2**:
  - Keep Two-Phase Hi-Z active whenever occluded sections/quads exist (`Phase2SkipPolicy` + GPU counters).
  - Eliminate unconditional Phase 2 work when Phase 1 records 0 occluded sections and 0 occluded quads (gate Phase 2 `TILE_PREFIX_SUM` / downstream indirect work via GPU-populated indirect args / count guard so 0-resurrection frames execute zero Phase 2 `TILE_PREFIX_SUM` / `TILE_SCATTER` / `RASTER_LARRABEE` / `HIZ_BUILD` workgroups).
- **Hardware Fast Clear + Empty Sky Tile Early Return**:
  - Issue `vkCmdClearColorImage` (zero clear on `uOutColor` & `uOutDepth` via `VulkanSync2` layout transitions) before `BLIT_VOXEL` in shaded modes.
  - In `blit_voxel.slang`, exit immediately (`return;`) when `(g_TileTotal & 0x7FFFFFFFu) == 0u` or `isSkyVis(packed)` with zero `RWTexture2D` stores, preserving `resolve.slang` (`alpha <= 0.001` discard) and clean zero-cleared targets for future shader packs.

### FR-7: `CapabilityEvaluator` `R32_SFLOAT` `STORAGE_IMAGE_BIT` Probe & Fallback
- Probe `VK_FORMAT_R32_SFLOAT` `VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT` support during adapter Vulkan device capability inspection and pass it into `CapabilityEvaluator.CapabilityInput` / `CapabilityDecision`.
- When unsupported, force `RenderpearlResolveBridge` / `ComputeOutputTarget` onto an internal copy fallback path instead of relying on direct `CUSTOM_STORAGE_IMAGE_USAGE_BIT` on `R32_FLOAT` targets.

## 3. Non-Functional Requirements
- **Module Isolation (`AGENTS.md`)**: `voxelc-api` JDK 25 stdlib only; `voxelc-shader-compiler` Vulkan-free; `voxelc-core` Minecraft-free.
- **Shader Static Metrics & Occupancy Gate**: `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`, `sm_86`) must maintain `0/0` register spills across all compute passes and preserve or improve register ceilings (`BLIT_VOXEL <= 64`, `RASTER_LARRABEE <= 64`, `RASTER_TRANSLUCENT <= 96`, `QUAD_SETUP <= 64`).
- **Duplication & File Size**: `npx jscpd` across Java + Slang `< 3%`; refactored Java files remain cohesive and `< 600` lines.
- **Portability & Visual Equivalence**: Standard Vulkan 1.2+ compute ops benefiting desktop IMR and mobile TBDR; bit-equivalent / artifact-free output across all `DebugViewMode`s (especially Vanilla Diff View `F10`).

## 4. Acceptance Criteria
1. `SectionMetaLayout` (64B) and `RasterQuadLayout` (64B) pass Java serialization tests and SPIR-V `ArrayStride` contract tests (`SectionMeta = 64`, `RasterQuad = 64`).
2. `GreedyMesher` emits 6-direction contiguous buckets with verified `dirEnds[6]`, `UNIFORM_LIGHT` triggers exclusively when `18³` `LightGrid` entries are identical, and `quad_setup.slang` passes basis-projection & fallback equivalence checks.
3. `VisBufferSsbo` Tile-Subblock-Major mapping is bijective across padded dimensions (`clear`, `raster_larrabee`, `hiz_build`, `blit_voxel`, `blit_general`, `debug_blit`, `voxelc_api`) and verified by unit & shader contract tests.
4. Phase 2 zero-resurrection skips `TILE_PREFIX_SUM` / downstream workgroups via indirect dispatch; Fast Clear + empty-sky `return` in `blit_voxel.slang` compiles and resolves cleanly without ghosting.
5. `CapabilityEvaluator` tests cover `R32_SFLOAT` `STORAGE_IMAGE_BIT` supported vs unsupported fallback decisions.
6. `./gradlew build`, `ShaderStaticMetricsReportTest`, `npx jscpd < 3%`, and real-GPU `:voxelc-adapter:runClient` (incl. `F10` Diff View and `voxelc-agent` Web Inspector / ISA checks) pass cleanly.

## 5. Out of Scope
- Single-phase parallax-dilated Hi-Z replacement (explicitly rejected to guarantee zero block-break flicker and 1% low stability).
- Dual-buffer Hot/Cold `RasterQuad` split (superseded by single 64B `invH` compact layout).
- Future World Streaming / Clipmap LOD v4 architecture (`SizeClassSlabAllocator`, 17-bit `PrimId`, `.vclod` disk cache, `BlockStateDescriptorTable`, or Path B/C shader-pack G-Buffer / CSM / RTGI pipelines).
