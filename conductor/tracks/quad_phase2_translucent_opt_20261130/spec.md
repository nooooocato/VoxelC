# Specification — QuadSetup, Phase-2 Hi-Z & Translucent Compute Optimization (`quad_phase2_translucent_opt_20261130`)

## 1. Overview & Live Telemetry Baseline
Live GPU telemetry on an NVIDIA GeForce GTX 1070 (`1920×1009`, `SHADED`) via `http://127.0.0.1:26300/api/metrics` after `cull_scatter_tile_opt_20261130` shows `RASTER_LARRABEE` dropped to `0.832 ms` p50 (`0.975 ms` avg), but total `FRAME_SPAN` did not improve (`5.543 ms` p50 / `5.504 ms` avg, heavy view; `3.923 ms` p50 / `3.954 ms` avg, medium occluded view) due to regressions in `QUAD_SETUP` and `PHASE2`, plus remaining bottlenecks in `TRANSLUCENT`:
- **`QUAD_SETUP`** (`1.497 ms` p50 / `1.741 ms` avg, `31.6%`):
  1. Per-Quad Hi-Z calls the 4×4 (up to 16-tap) `isScreenRectOccludedByHiZ` after full `setupClipQuad` (`invH`, `depthPlane`, 5 edges, shoelace area).
  2. `microMaxPixels = 39` with `4×` thin-strip multiplier (`<= 156 px` AABB) pushes `50,236` quads into single-thread SIMT loops with global 64-bit `InterlockedMax` instead of parallel `raster_larrabee`.
  3. Unaggregated scalar global `InterlockedAdd` on `uSetupCountBuf[0]`, `uOccludedQuads[0]`, and `uDiagCounters`.
- **`PHASE2`** (`0.368 ms` p50 heavy / `0.588 ms` p50 occluded, up to `0.83 ms` even when `HIZ_RESURRECTED_SECTIONS = 0`):
  1. Phase 2 unconditionally re-processes all `uOccludedQuads` (random-access Stream 0/1 loads + full `setupClipQuad` + 16-tap Hi-Z).
  2. Any single resurrected Bin-0 quad triggers `g_WorkItemCount > 0`, forcing a full second 11-mip `HIZ_BUILD` (`+0.205 ms`) and re-scattering all Phase-1 Bin-1 translucent quads in `tile_scatter.slang`.
- **`TRANSLUCENT`** (`0.676 ms` p50 / `0.758 ms` avg, `13.8%`):
  1. `g_HalfSubblockMinDepth[16]` initialization issues `512 × 2 = 1,024` shared `InterlockedMin` atomics/tile with 8-way intra-warp contention.
  2. Flush iterates `32×1` horizontal strips, breaking `WaveActiveAllEqual(primId)` and 2D texture locality, and recomputes `computeInvScreenHomography` per layer/pixel despite `uRasterQuads` already storing `invH`.
  3. Each active Bin-1 tile processes both `32×16` half-tiles sequentially in one workgroup, reading `uRasterQuads` twice and halving parallelism.

## 2. Functional Requirements

### FR-1: Fast Pre-Homography 2×2 Hi-Z, Wave Aggregation & Selective Phase-2 (`voxelc-core`)
- Add `isScreenRectOccludedByHiZ2x2` (≤4-tap `2×2` mip selection) in `shaders/common/quad_math.slang` for Per-Quad Hi-Z testing, keeping `isScreenRectOccludedByHiZ` (≤4×4) for Section-level Hi-Z.
- In `shaders/common/quad_setup_common.slang` and `shaders/passes/quad_setup.slang`, project vertices, clip `w >= nearEps`, compute screen AABB and `maxNdcZ`, and run `isScreenRectOccludedByHiZ2x2` **before** computing `invH`, `depthPlane`, 5 edge equations, and shoelace area.
- Aggregate global counter increments (`uSetupCountBuf[0]`, `uOccludedQuads[0]`, and `uDiagCounters`) using subgroup `WaveActiveCountBits` / `WavePrefixCountBits` / `WaveActiveSum` (portable across Wave16/32/64).
- In `quad_setup.slang`, `tile_prefix_sum.slang`, and `tile_scatter.slang`:
  - Track whether any Bin-1 translucent quad was resurrected in Phase 2 (`setupCountBuf[2]` or flag word); skip Phase-2 `tile_scatter` re-scatter of Phase-1 Bin-1 quads when zero Bin-1 quads resurrected.
  - Gate Phase-2 `uOccludedQuads` recording / conditional `HiZBuild` rebuild cleanly so static frames with zero real resurrections do not trigger redundant 11-mip `HIZ_BUILD` or Bin-1 re-scatter.

### FR-2: IMR Micro-Scatter Threshold & Thin-Strip Tuning (`voxelc-core`)
- Tighten IMR/Pascal GPU profile micro-quad thresholds (`tier_imr.json`, `vendor_nvidia.json`, `arch_pascal.json`) so 1080p `microMaxPixels` targets `~16–20` (cutout `~8–12`) while preserving `tier_tbdr.json` (`4–8 px`) unchanged.
- In `quad_setup_common.slang` (`shouldMicroRasterize`), tighten the thin-strip AABB cap from `maxPixels * 4u` to `min(maxPixels * 2u, 48u)` (and `aabbArea <= maxPixels * 2u` generally) so medium/long thin quads route to parallel `raster_larrabee`.

### FR-3: `raster_translucent` Zero-Atomic Early-Z, 8×4 Flush, `invH` Reuse & Half-Tile Split (`voxelc-core`)
- **Zero-Atomic `g_HalfSubblockMinDepth[16]`**: On `WaveGetLaneCount() == 32u`, map lanes to `8×4` subblocks and compute `g_HalfSubblockMinDepth` via `WaveActiveMin` with **zero** shared atomics; preserve a conservative `groupshared` fallback for non-Wave32 GPUs (ARM Mali Wave16 / Adreno Wave64).
- **8×4 2D Flush**: Remap Step 3 Flush (`i = 0..511`) from `32×1` horizontal strips to `8×4` 2D subblocks per warp to maximize `WaveActiveAllEqual(primId)` hits and 2D texture/LightGrid cache locality.
- **Reuse `uRasterQuads` `invH`**: Store `quadIdx` (raster-quad buffer index) alongside depth in the K-buffer (or resolve `primId` + `invH_row0..2` directly from `uRasterQuads[quadIdx]`) so Flush skips per-pixel/per-layer `computeInvScreenHomography`.
- **32×16 Half-Tile Workgroup Split**: In `tile_prefix_sum.slang` (Bin 1) and `raster_translucent.slang`, emit per-half-tile `TileWorkItem` entries (encoding `halfPass` bit in `TileWorkItem.flags`, preserving 16B `std430` layout) so each `32×16` half-tile runs as an independent workgroup, reading `uRasterQuads` once per half-tile and doubling Bin-1 SM occupancy.

## 3. Non-Functional Requirements & Acceptance Criteria
- **Frozen Contracts Preserved**: Zero changes to `std430` struct layouts (`shaders/common/v2_types.slang`), `VisBuffer64`, `voxelc_api.slang`, or Shader Pack `RenderGraph` stages (`BLIT_VOXEL`, `BLIT_GENERAL`, `TRANSLUCENT` remain strictly separate).
- **Cross-GPU Portability**: All subgroup optimizations remain safe on Wave16, Wave32, and Wave64; TBDR profiles remain isolated.
- **Quality Gates**: `./gradlew build` passes across all 4 modules; `npx jscpd` duplication `< 3%`.
- **Real-GPU Verification (GTX 1070, `1920×1009`, `SHADED`)**:
  - `QUAD_SETUP + PHASE2` drops substantially from `~1.87–2.17 ms` combined toward `<= 1.0 ms`;
  - `TRANSLUCENT` drops substantially from `~0.68–0.76 ms` toward `<= 0.35–0.45 ms`;
  - Overall `gpuSpanMs` improves clearly below the `5.713 ms` pre-track baseline with zero visual regressions in `F10` Diff View.
