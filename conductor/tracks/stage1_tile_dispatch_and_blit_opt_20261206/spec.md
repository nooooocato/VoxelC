# Specification: Stage 1 — VisBuffer Ping-Pong & Hand ROI, 8x8 Tile Classification & Indirect Shading, BLIT_VOXEL De-Hotspotting, and FP16 Profile Unlock

**Track ID:** `stage1_tile_dispatch_and_blit_opt_20261206`  
**Track Type:** Performance Optimization & Scheduling Infrastructure  
**Priority:** Executes immediately ahead of `dual_tier_texture_contract_p0_20261204` (Phase 3/4) and `world_streaming_lod_v4_20261203`

## 1. Overview
This track establishes VoxelC's Stage-1 performance and tile-scheduling substrate, eliminating redundant full-screen memory traffic and `BLIT_VOXEL` ALU/SSBO hotspots while laying down forward-compatible infrastructure for Stage-2 temporal caching/extrapolation and Stage-3/4 localized surface/contextual effects:

1. **`IMR_SSBO_MODERN_FP16` Unlock & Ping-Pong `VisBuffer` + Hand Tile ROI**: Decouple modern desktop `FP16` + `Wave32` + `sharedInt64Atomics` from `VK_EXT_shader_image_atomic_int64` so Turing+/RDNA2+/Arc GPUs activate `PrecisionFastHalf` on the `8x4` subblock-swizzled SSBO backend (keeping Pascal `sm_61` on `FP32`); upgrade `visBuffer` to a dual-buffer (`Curr`/`Prev`) ring where First-Person Hand borrows the retired `Prev` slot at end-of-frame and clears/blits strictly within its projected screen-space Tile ROI.
2. **Engine-Internal `16B TileMeta` & `8x8` `TILE_CLASSIFY` Indirect Shading**: Add a single lightweight `TILE_CLASSIFY` pass at the start of `GBUFFER_RESOLVE` (decoupled from Two-Phase Hi-Z skip state) producing `16B` per-`8x8`-tile metadata (`streamMask`, `HAS_CLOUD_CANDIDATE`, `UNIFORM_VOXEL_PRIM` + `uniformPrimId`, `minRevZ/maxRevZ`, and reserved Stage-2/3 bits) and compacted `vkCmdDispatchIndirect` queues for `BLIT_VOXEL`, `BLIT_GENERAL`, and `ENV_SKY_CLOUDS`.
3. **`BLIT_VOXEL` Direct Axis-Aligned Ray-Plane Solver & Footprint-Adaptive Smooth Light LOD**: Replace per-pixel `3x3` inverse homography construction (`computeInvScreenHomography`, 9 VGPRs) with direct camera-ray to axis-aligned-plane intersection, skip `visBuffer` reads entirely on `UNIFORM_VOXEL_PRIM` `8x8` tiles, and smoothly transition `sampleLightGrid3x3` from 9-tap C1 quadratic B-Spline in near field to 1-tap `cL` in mid/far field (preserving register-resident 4-corner `smoothAo`).

## 2. Functional Requirements

### FR-1: `IMR_SSBO_MODERN_FP16` Profile, Dual `VisBuffer` Ring & Hand Sub-Graph ROI
- **BackendProfile Decoupling (`voxelc-core` & `voxelc-adapter`)**:
  - Add `BackendProfile.IMR_SSBO_MODERN_FP16(false, true, true, true, true, Set.of())`.
  - Update `ComputePipelineCompilePlan.clampProfile` and `CapabilityEvaluator` so SSBO-clamped `IMR_MODERN_FP16` (and modern IMR devices supporting `fastHalf` + `samplerFilterMinmax` without `image64`) resolves to `IMR_SSBO_MODERN_FP16` rather than `IMR_SSBO_MINMAX`; preserve `arch_pascal.json` `fastHalfEnabled = false` on Pascal (`sm_61`).
- **Ping-Pong `VisBuffer` Pair (`ViewportResourceSet` & `RenderGraphExecutor`)**:
  - Allocate a 2-slot `visBufferRing` (`Curr = frameIndex & 1`, `Prev = (frameIndex ^ 1) & 1`) in `ViewportResourceSet.WorldComputeBuffers`.
  - World `RenderGraph` binds `Curr`, preserving the complete World `VisBuffer` untouched at frame end for Stage-2 temporal reprojection.
  - Hand Sub-Graph binds the retired `Prev` slot as its scratch `VisBuffer`.
- **Hand Screen-Space Tile ROI & Sub-Pass Telemetry**:
  - Accumulate conservative 3D bounds of captured Hand quads on CPU during Stream 2 hand capture and project through `handFrameUniforms.camRelViewProj` to derive `HandTileRoi(minTileX, minTileY, spanTileX, spanTileY)` (short-circuiting the entire Hand Sub-Graph when off-screen/empty).
  - Restrict `hand_clear` and `hand_blit_general` (and internal fallback overlay copy bounds when active) to `HandTileRoi` while resetting scalar counters (`uSetupCountBuf`, `uIndirectArgs`, `uDiagCounters`) cleanly; ensure accurate `HAND_SUBFRAME` and sub-pass GPU timestamp attribution.

### FR-2: `8x8` `TILE_CLASSIFY` Pass, `16B TileMeta` & Indirect Shading Queues
- **Engine-Internal `16B TileMeta` (`std430 ArrayStride = 16`, `uint4` per `8x8` block)**:
  - Keep `api/voxelc_api.slang` unchanged in Stage 1.
  - `word0` (`flags`): `[0] HAS_SKY`, `[1] HAS_VOXEL`, `[2] HAS_GENERAL`, `[3] HAS_DYNAMIC`, `[4] HAS_CLOUD_CANDIDATE`, `[5] UNIFORM_VOXEL_PRIM`, `[6..7]` reserved Stage-2 temporal bits (`HAS_DISOCCLUSION`, `TEMPORAL_VALID`), `[8..15]` reserved Stage-3/4 material/context bits (`HAS_HEIGHT_DETAIL`, `HAS_EMISSIVE`, `HAS_REFLECTIVE`).
  - `word1`: `asuint(minRevZ)` (`f32`); `word2`: `asuint(maxRevZ)` (`f32`); `word3`: `uniformPrimId` (`uint32`, valid when `UNIFORM_VOXEL_PRIM` is set).
- **`TILE_CLASSIFY` Compute Pass & Compacted Indirect Queues**:
  - Execute `passes/tile_classify.slang` (`[numthreads(8, 8, 1)]`) once at the entry of `GBUFFER_RESOLVE` before `blit_voxel`.
  - Emit `uTileMetas` and compacted `uint32` `(tx8 | (ty8 << 16))` worklists + `uIndirectArgs` counts for `voxelShadeTiles`, `generalShadeTiles`, and `skyCloudTiles`.
- **Downstream Shading Cutover**:
  - Switch World `blit_voxel`, `blit_general`, and `env_sky_clouds` to `vkCmdDispatchIndirect` (`DEBUG_BLIT` remains `FullScreen8x8` gated by `IF_DEBUG_OVERLAY`).
  - In `blit_voxel.slang`: when `UNIFORM_VOXEL_PRIM` is set, bypass `uVisBuffer` reads (`512 B` saved per `8x8` block) and evaluate `meta.uniformPrimId` + analytic plane `revZ` directly, scaling section-local quad origin and size by `float(1u << getSectionLod(meta))` (`1.0` at `LOD 0`) for zero-rework `Clipmap LOD 1..5` compatibility.
  - In `sky_and_clouds.slang` & `raster_translucent.slang`: gate `uCloudLayer` reads in `raster_translucent` on `HAS_CLOUD_CANDIDATE`, removing full-screen `uCloudLayer = uint2(0, 0)` zero-writes on close/non-cloud tiles.

### FR-3: `BLIT_VOXEL` Direct Axis-Aligned Ray-Plane Solver & Adaptive Smooth Light LOD
- **Direct Axis-Aligned Ray-Plane Intersection (`common/quad_math.slang` & `passes/blit_voxel.slang`)**:
  - Solve perspective-correct `quadUv`, `(duvDx, duvDy)`, `camRelPos`, and analytic `revZ` directly by intersecting camera view rays with the constant axis plane (`+X/-X/+Y/-Y/+Z/-Z`) of `QuadData` without breaking `FrameUniforms` `272B` stride, retiring `computeInvScreenHomography` from `blit_voxel.slang`.
  - **Forward-Compatible `LOD 0..7` Scale Parameterization (`world_streaming_lod_v4` Handoff #1)**: Scale `QuadData` local position, `basis.originOffset`, quad `size` (and integer `worldVoxel` scale step relative to `sectionCoord * 16`) by `let lodScale = float(1u << getSectionLod(meta))` (`1.0` at `LOD 0`, zero extra VGPRs) across both the normal per-pixel path and the `UNIFORM_VOXEL_PRIM` fast path so `world_streaming_lod_v4_20261203` (`Clipmap LOD 1..5`, `2m..32m` macro-voxels) inherits the solver with zero rework.
- **Footprint-Adaptive Smooth Light LOD (`passes/blit_voxel.slang`)**:
  - Measure voxel-space pixel footprint `voxelFootprint = max(length(dstDx), length(dstDy))` (FOV/Spyglass-invariant):
    - `< 0.30`: full 9-tap C1 quadratic B-Spline (`sampleLightGrid3x3` with zero-bleed neighbor protection).
    - `[0.30, 0.55]`: smooth `smoothstep` transition to 1-tap center light `cL`.
    - `>= 0.55`: wave-coherent fast path skipping all 8 neighbor `uLightGridWords` SSBO loads while keeping register-resident 4-corner `smoothAo`.

## 3. Non-Functional Requirements & Guardrails
- Strict 6-module isolation (`AGENTS.md`), zero per-frame heap allocations (`ThreadMXBean` `0 B`), cohesive single-purpose Slang/Java modules (`>= 800` lines tracked via `large-files.md` soft review radar without hard line caps), and 6-module `npx jscpd < 3%`.
- `ShaderStaticMetricsReportTest`: `0/0` register spills across all compute passes (including `TILE_CLASSIFY`), hot passes `ptxas <= 76`, live `/api/shader-isa <= 64` VGPR target, and measurable VGPR/GPU-ms reduction in `BLIT_VOXEL` & `HAND_SUBFRAME`.

## 4. Acceptance Criteria
1. `IMR_SSBO_MODERN_FP16` activates `PrecisionFastHalf` on supported modern IMR GPUs while keeping Pascal `sm_61` on FP32; World `Curr` `visBuffer` remains untouched after `recordHandSubFrame`; Hand clears/shades only `HandTileRoi` tiles.
2. `TILE_CLASSIFY` emits exact `16B TileMeta` and indirect queues (`0` `env_sky_clouds` workgroups in enclosed caves; `0` `blit_general` workgroups in pure-Stream-0 views; `UNIFORM_VOXEL_PRIM` bypasses `uVisBuffer` loads identically to per-pixel path).
3. `BLIT_VOXEL` direct axis-aligned solver matches `solveScreenToPlaneUv` within sub-ULP tolerance across all 6 directions, FOVs, and grazing angles, and accurately applies `float(1u << getSectionLod(meta))` scaling (`lod = 0` identity `1.0` and `lod = 1..5` macro-voxel scales) for `(quadUv, duvDx, duvDy, camRelPos, revZ)` across both per-pixel and `UNIFORM_VOXEL_PRIM` paths; adaptive light LOD exhibits zero popping and preserves 4-corner AO.
4. `./gradlew build`, `ShaderStaticMetricsReportTest`, `npx jscpd < 3%`, `gpuSmoke`, `F10` Vanilla Diff View, and per-slice `liveGpuCheck` before/after telemetry reports pass cleanly.

## 5. Out of Scope
- Stage-2 cross-frame `TemporalUniforms`, `SectionMeta.reserved` epoch stamps, and `PrimId` shading history reuse (prepared via preserved `Curr`/`Prev` `visBuffer` and reserved `TileMeta` bits).
- Exposing `TileMeta` in public `api/voxelc_api.slang` or implementing `VK_EXT_shader_image_atomic_int64` `VkImage` dual-buffers.
