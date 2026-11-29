# Specification — Shading, Translucent & Zero-Copy Resolve Optimization (`shading_translucent_resolve_opt_20261129`)

## 1. Overview
Live GPU telemetry on an NVIDIA GeForce GTX 1070 (1920×1009, 90-frame average) shows VoxelC's post-rasterization stages (`BlitVoxel`, `BlitGeneral`, `Translucent`, and `Resolve`) consuming **1.554 ms** (**24.4%** of the 6.356 ms GPU frame span).

This track optimizes Shading, Translucent, and Resolve while **strictly preserving visual equivalence (C1 3×3 Uniform Quadratic B-Spline lighting, 4-layer K-buffer) and all frozen `std430` GPU binary contracts (`shaders/common/v2_types.slang`)**, and introduces a backend-agnostic zero-copy resolve adapter layer for clean future migration:
1. Keep `BlitVoxel` / `BlitGeneral` pass isolation, eliminate the redundant compute barrier between them, and skip pure-voxel tiles in `BlitGeneral` via a `hasGeneral` bit in `uTileTotalCounts`.
2. Add a zero-degradation `WaveActiveAllEqual(primId)` uniform fast path in `blit_voxel`, `blit_general`, and `raster_translucent` to share inverse screen homography (`invH`) and metadata loads across uniform warps without serializing noisy warps.
3. Coalesce X-adjacent `LightGrid` 3-tap lookups into 1–2 `uint32` SSBO word reads in `light_sampling.slang` (cutting 9–18 scalar reads per pixel while producing bit-identical B-Spline lighting).
4. Remove `groupshared g_TileColor[512]` in `raster_translucent.slang` (saving 4 KiB shared memory and avoiding FP16 quantization) in favor of on-demand `g_SceneColor` reads during K-buffer flush, and ensure `TRANSLUCENT_BATCH_SIZE` adaptive macro propagation is active (idempotently coordinated with `larrabee_raster_opt_20261129` FR-5).
5. Introduce a two-layer zero-copy resolve abstraction — pure-Vulkan `ComputeOutputTarget` (`voxelc-core`) + backend-agnostic `ResolveTargetPort` (`voxelc-adapter`) — so Compute writes directly to Renderpearl's `VK_IMAGE_USAGE_STORAGE_BIT` targets, eliminating 2 full-screen `vkCmdCopyImage` calls + 2 barriers while supporting automatic copy-path fallback for future host backends.

## 2. Baseline Telemetry & Verified Bottlenecks (GTX 1070 · 1920×1009, 90-Frame Avg)
- `BlitVoxel`: **0.353 ms** (full-screen 1920×1009 dispatch, per-pixel `computeInvScreenHomography`, 10 `LightGrid` SSBO reads/px).
- `BlitGeneral`: **0.441 ms** (separate full-screen dispatch behind an unnecessary `emitComputeBarrier`, re-reads 15.5 MB `uVisBuffer` even on pure-voxel tiles, per-pixel `invH` + up to 11 `LightGrid` SSBO reads/px).
- `Translucent`: **0.492 ms** avg / **0.753 ms** max (`TRANSLUCENT_BATCH_SIZE` stuck at default `4` unless adaptive macros are forwarded; preloads `g_SceneColor` for all 512 half-tile pixels into 4 KiB `g_TileColor`; water `sampleFluidColumnLight` executes 18 `LightGrid` SSBO reads/px per K-buffer layer).
- `Resolve`: **0.268 ms** (copies VMA `overlayColor` + `overlayDepth` into Renderpearl's storage-enabled targets via 2 full-screen `vkCmdCopyImage` + 2 barriers = ~31 MB/frame bandwidth before the 3-vertex `SV_Depth` draw).

## 3. Functional Requirements

### FR-1: Dual-Pass Shading Barrier Removal & `hasGeneral` Tile Bitmask
- Remove the redundant `emitComputeBarrier(cmd)` between `recordBlitVoxel` and `recordBlitGeneral` in the built-in Path A default `VulkanFrameExecutor` sequence (both passes write strictly disjoint pixels and neither reads `uOutColor`/`uOutDepth`). Future Shader Pack `RenderGraph` hooks (`BEFORE`/`REPLACE`/`AFTER`) remain strictly governed by `BarrierPlanner` automatic synchronization and must never assume omitted barriers.
- Reserve bit 31 (`0x80000000u`, `TILE_FLAG_HAS_GENERAL`) of `uTileTotalCounts[tileIdx]` behind shared Slang helpers (`hasTileGeneralFlag(raw)`, `unpackTileQuadCount(raw)`):
  - Set bit 31 via `InterlockedOr` in `quad_setup.slang` (Stream 1 opaque/cutout binned and micro-quads) and `quad_setup_dynamic.slang` (Stream 2 opaque/cutout binned and micro-quads).
  - Preserve bit 31 safely during `tile_prefix_sum.slang` and `recordMicroQuadTiles` (tile quad counts stay far below `2^31`).
  - In `blit_general.slang`, exit immediately before reading `uVisBuffer` whenever `!hasTileGeneralFlag(uTileTotalCounts[tileIdx])`.
  - In `blit_voxel.slang` and `debug_blit.slang`, read counts via `unpackTileQuadCount(...)` (`& 0x7FFFFFFFu`) so `TILE_HEATMAP` and empty-tile detection remain exact.

### FR-2: Zero-Degradation Uniform-Warp Homography Coalescing (`WaveActiveAllEqual`)
- In `blit_voxel.slang`, `blit_general.slang`, and `raster_translucent.slang` (K-buffer flush):
  - Add a tightly scoped uniform fast path guarded by `WaveActiveAllEqual(primId)` (for active lanes participating in the pass) that evaluates **only** `SectionMeta`, quad lookup, and `computeInvScreenHomography(...)` once on the first active lane and broadcasts `invH0`/`invH1`/`invH2` (and quad metadata) via `WaveReadLaneFirst`, immediately converging back into the single shared shading body to prevent VGPR/SGPR bloat and occupancy drops on mobile TBDR and older desktop GPUs.
  - Non-uniform warps execute the existing parallel per-lane setup path with zero waterfall serialization penalty.

### FR-3: Bit-Exact X-Row Word-Coalesced `LightGrid` Sampling (`light_sampling.slang`)
- Add a shared `sampleLightGridRow3X(...)` helper in `light_sampling.slang` that fetches `(x - 1, x, x + 1)` at a given `(y, z)` using at most 1–2 `uint32` SSBO reads instead of 3 individual reads, decoding byte lanes identically to `sampleLightGrid`.
- Apply `sampleLightGridRow3X` to:
  - `blit_voxel.slang` for X-aligned U-axis faces (`+Y`, `-Y`, `+Z`, `-Z`), reducing 9 neighbor reads to 3–6 `uint32` loads;
  - `sampleSurfaceBSpline3x3Light` in `light_sampling.slang` when `iU == int3(1, 0, 0)`;
  - `sampleFluidColumnLight` / `sampleGeneralQuadSmoothLight` in `light_sampling.slang` (always XZ-planar), reducing water lighting from 18 SSBO reads to 6–12 `uint32` loads per pixel.
- Output values MUST be bit-for-bit identical to the existing 3×3 Quadratic B-Spline implementation.

### FR-4: `raster_translucent.slang` On-Demand Background Read & Adaptive Macro Idempotency
- Remove `groupshared uint2 g_TileColor[512]` from `raster_translucent.slang` (saving 4 KiB groupshared memory and eliminating `packRgba16f`/`unpackRgba16f` quantization).
- In Step 3 (Deferred Back-to-Front Flush), read `g_SceneColor[uint2(px, py)]` lazily only for pixels where `g_KPrimId[0][i] != EMPTY_PRIM_ID`.
- Coordinate idempotently with `larrabee_raster_opt_20261129` FR-5: if `VoxelCGpuBridge.compileAllShaders` does not yet forward `TRANSLUCENT_BATCH_SIZE` (and sibling adaptive macros from `AdaptiveParameterSolver`), wire that forwarding; if already landed, reuse it directly without duplicating logic.

### FR-5: Decoupled Zero-Copy & HDR-Safe Resolve Adapter Layer (`ComputeOutputTarget` + `ResolveTargetPort`)
- **`voxelc-core` (`dev.voxelc.core.vulkan.runtime.ComputeOutputTarget`)**:
  - Immutable record encapsulating `(colorImage, colorView, depthImage, depthView, initialColorLayout, initialDepthLayout, finalColorLayout, finalDepthLayout, directWrite, colorPrecision)` (where `ColorPrecision` distinguishes `LDR_RGBA8` vs `HDR_RGBA16F`) with zero Minecraft/Renderpearl dependencies.
  - Provide factories `fromViewportResources(vr, imagesInitialized)` (internal VMA fallback) and `externalDirect(colorImg, colorView, depthImg, depthView, initialColorLayout, initialDepthLayout, finalColorLayout, finalDepthLayout, colorPrecision)`.
  - Update `VulkanFrameExecutor.recordFrame(...)` to accept a `ComputeOutputTarget` (preserving existing overloads defaulting to internal VMA targets for headless tests), binding its views for `blit_voxel`, `blit_general`, `debug_blit`, and `raster_translucent`, and transitioning its exact image handles between `initial*Layout -> GENERAL -> final*Layout`.
- **`voxelc-adapter` (`dev.voxelc.adapter.port.ResolveTargetPort`)**:
  - Backend-agnostic port exposing `ensureTargets(w, h)`, `ensurePipelines(...)`, `acquireComputeOutputTarget(boolean requiresHdrSceneColor)` (cached per resize, zero per-frame heap allocation), `copyFromInternalOverlayIfNeeded(cmd, srcColor, srcDepth, w, h, copyDepth)`, `resolveToMainTarget(mode, mainTarget)`, and `resolveDiffToMainTarget(mainTarget)`.
  - Implement `ResolveTargetPort` in `RenderpearlResolveBridge`:
    - For default Path A (`requiresHdrSceneColor == false`): return a cached `directWrite = true`, `LDR_RGBA8` `ComputeOutputTarget` referencing Renderpearl's `VK_IMAGE_USAGE_STORAGE_BIT` `overlayColorTex`/`overlayDepthTex` (`UNDEFINED -> GENERAL -> SHADER_READ_ONLY_OPTIMAL`) so `copyFromInternalOverlayIfNeeded` is a no-op;
    - For future HDR Shader Packs (`requiresHdrSceneColor == true`, matching `CanonicalResource.SCENE_COLOR = R16G16B16A16_SFLOAT`): never silently clamp HDR color into Renderpearl's `RGBA8_UNORM` target — automatically route via `directWrite = false` (internal FP16 `SCENE_COLOR` target) unless the host backend provides a native `RGBA16_FLOAT` storage target;
    - Preserve full copy fallback whenever `directWrite == false` (also enabling TBDR AFBC/UBWC A/B testing or future host backend migration) and keep F10 `diffCompare` intact.
  - Refactor `VoxelCGpuBridge` to depend on `ResolveTargetPort` rather than hardcoding Renderpearl copy logic.

## 4. Non-Functional Requirements
- **Visual Equivalence & Shader Pack HDR Freedom**: Zero visual regression across Stream 0, Stream 1, Stream 2, translucent water/stained glass, `TILE_HEATMAP`, and `F10` Vanilla Diff View; zero HDR clamping impediment for future `R16G16B16A16_SFLOAT` Shader Pack pipelines.
- **Binary Contract Stability**: Zero modifications to `std430` struct layouts or sizes in `shaders/common/v2_types.slang`.
- **Strict Module Isolation**: `voxelc-core` never imports `net.minecraft.*`, `com.mojang.*`, Fabric API, or `voxelc-agent`; `voxelc-adapter` never depends on `voxelc-agent`.
- **Zero-Allocation Hot Paths**: `ComputeOutputTarget` is cached on viewport resize; zero per-frame heap allocations in `VoxelCGpuBridge`, `RenderpearlResolveBridge`, or `VulkanFrameExecutor`.
- **Quality Gates**: `./gradlew test` / `./gradlew build` pass; `npx jscpd` duplication `< 3%`.

## 5. Acceptance Criteria
1. All GPU-free Gradle tests pass (`./gradlew test`), including new tests covering:
   - SPIR-V 1.5 compilation of modified `blit_voxel`, `blit_general`, `debug_blit`, `quad_setup`, `quad_setup_dynamic`, and `raster_translucent` (across `TRANSLUCENT_BATCH_SIZE` `4` and `8`);
   - `ComputeOutputTarget` factory/validation contracts (internal VMA vs external direct-write layouts and `LDR_RGBA8` vs `HDR_RGBA16F` precision);
   - `ResolveTargetPort` direct-write LDR no-op vs `requiresHdrSceneColor == true` / `directWrite == false` copy-fallback delegation tests (using pure test doubles without live GPU).
2. `npx jscpd` duplication gate passes (`< 3%`).
3. Real-GPU verification on GTX 1070 (same savanna village scene, 1920×1009, via `http://127.0.0.1:26300/api/metrics`):
   - Combined `BlitVoxel + BlitGeneral + Translucent + Resolve` drops from `1.55 ms` baseline toward `<= 1.05 ms` (and overall `gpuSpanMs` decreases measurably);
   - `F10` Vanilla Diff View shows zero lighting, translucency, or depth-resolve regressions;
   - `TILE_HEATMAP` (`F8`) renders accurate quad counts without bit-31 contamination.

## 6. Out of Scope
- Merging `BlitVoxel` and `BlitGeneral` into a single shader pass.
- Downgrading Stream 1 lighting to baked vertex light or reducing K-buffer depth below 4 layers.
- Converting `LightGrid` SSBO into a 3D hardware texture or changing `visBuffer` 64-bit encoding.
- `raster_larrabee` core renovation and `CutoutAlphaMask` wiring (owned by `larrabee_raster_opt_20261129`).
- Hi-Z Phase 2 conditional skip and CPU occlusion culling (owned by `hiz_occlusion_culling_20261129`).
