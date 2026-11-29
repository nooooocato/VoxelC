# Specification — Per-Quad Hi-Z Culling, GPU Profile Micro-Scatter & Tile Optimization (`cull_scatter_tile_opt_20261130`)

## 1. Overview & Baseline Telemetry
Live GPU telemetry on an NVIDIA GeForce GTX 1070 (`1920×1009`, `60×32 = 1920` tiles, Frame 112263) in underground/horizon spectator views shows:
- **Total GPU span**: `5.713 ms`, dominated by `RASTER_LARRABEE` (**`1.756 ms` / 30.7%**) and `TRANSLUCENT` (**`1.589 ms` / 27.8%**), totaling **58.5%** of frame time, plus `QUAD_SETUP` (`0.891 ms` / 15.6%).
- **Verified Root Causes**:
  1. `quad_setup.slang` only performs Section-level Hi-Z culling (27.9% cull rate at 1080p, 4.9% at 641×511), with **zero Per-Quad Hi-Z culling**; `46.07%` (`4.68M / 10.16M`) of Larrabee subblock slots and large numbers of Bin 1 translucent quads are occluded only after binning and rasterization setup.
  2. `kMicroMaxPixels = 16` (`Cutout = 8`) using conservative integer AABB area causes `microRasterizedQuads` to drop from `70.0%` (641×511) to **`14.5%`** at 1080p, routing `245,449` small quads (avg `7.98 px` written, `2.11 / 32` subblocks accepted) into Larrabee.
  3. `raster_translucent.slang` uses a single `g_HalfTileMinDepth` across all 512 pixels of a 32×16 half-tile, so any single gap/sky pixel disables Early-Z pruning for the entire half-tile.
  4. `uTileTotalCounts` mixes Micro-Quad `InterlockedAdd` traffic with Larrabee/Translucent counts, and `debug_blit.slang` saturates `TILE_HEATMAP` at 256 quads/tile.

## 2. Functional Requirements

### FR-1: Zero-Artifact Per-Quad Hi-Z Culling (Bin 0 + Bin 1)
- In `quad_setup.slang` Phase 1 (`hiZMode == 1u`), run `isScreenRectOccludedByHiZ(pixelRect, maxNdcZ)` using `uHiZSampler` for surviving Stream 0 / Stream 1 quads (Opaque, Cutout, and Translucent).
- Occluded quads skip micro-scatter and tile binning and append their `uint32 primId` (4B) to a dedicated `uOccludedQuads` SSBO (`262,144 × 4B = 1 MiB`); if `uOccludedQuads` overflows, fall back to normal Phase-1 emission for zero-hole safety.
- In Phase 2 (`hiZMode == 2u`), re-test both `uOccludedList` (sections) and `uOccludedQuads` (individual quads) against current-frame exact Hi-Z without re-rasterizing quads already drawn in Phase 1, and ensure resurrected Bin 1 translucent quads are scattered before `raster_translucent`.

### FR-2: Data-Driven GPU Profile System & Micro-Scatter Routing Upgrade
- Introduce a composable classpath JSON GPU Profile system in `voxelc-core` (`default → tier (imr/tbdr) → vendor → arch/device` cascade) feeding `AdaptiveParameterSolver` while preserving `HardwareSnapshot` and `SolvedParameters` contracts.
- **Geometry Routing Upgrade (All Platforms)**: Replace pure integer AABB `pixelArea` routing in `quad_setup_common.slang` with real screen coverage + thin-strip detection (`min(rectW, rectH) <= 2` with bounded pixel loop).
- **Architecture-Isolated Thresholds**:
  - `TBDR` profile: `resolutionScaleEnabled = false`, keeping conservative `4–8 px` thresholds to avoid global atomic contention on mobile high-DPI screens.
  - `IMR` profile: `resolutionScaleEnabled = true` with hard caps (e.g., 1080p Opaque `32–48 px` / Cutout `16 px`, 4K capped `<= 64 px` to avoid Wave32 SIMT divergence).
- Tighten `raster_larrabee.slang` Early-Z depth-refresh interval for small heavy-tile chunks (e.g., every 2 batches instead of 4) so chunks do not run mostly on stale `minDepth`.

### FR-3: `raster_translucent.slang` 8×4 Subblock Early-Z
- Upgrade `g_HalfTileMinDepth` to `groupshared uint g_HalfSubblockMinDepth[16]` (+64 bytes shared memory) and prune per-8×4-subblock (`maxZBits < g_HalfSubblockMinDepth[sb]`) in `classifyBatch`.

### FR-4: Zero-Memory `uTileTotalCounts` Bitmask & `TILE_HEATMAP` Cleanup
- Keep `Bit 31` (`kTileFlagHasGeneral`), reserve `Bit 30` (`kTileFlagHasMicro = 0x40000000u`), and use `Bits [29:0]` (`kTileCountMask = 0x3FFFFFFFu`) strictly for Larrabee Bin 0 + Translucent Bin 1 tile-quad counts.
- Update `recordMicroQuadTiles` to use read-before-`InterlockedOr(tileTotalCounts[tileIdx], kTileFlagHasMicro)`, eliminating Micro-Scatter `InterlockedAdd` contention.
- Keep `blit_voxel.slang` empty-tile skip `(raw & 0x7FFFFFFFu) == 0u`; update `debug_blit.slang` `TILE_HEATMAP` to map only `Bits [29:0]` with a `512` log ceiling and render micro-only tiles (`count == 0 && hasMicro`) in a distinct low-intensity cool tint.

## 3. Non-Functional Requirements & Acceptance Criteria
- **Frozen Contracts Preserved**: Zero changes to `std430` struct layouts (`shaders/common/v2_types.slang`), `VisBuffer64`, `voxelc_api.slang`, or Shader Pack `RenderGraph` stages.
- **Module Boundaries**: Strictly follow `AGENTS.md` (`voxelc-core` free of MC/Fabric/agent deps; `voxelc-adapter` free of agent deps).
- **Quality Gates**: `./gradlew build` passes across all 4 modules; `npx jscpd` duplication `< 3%`.
- **Real-GPU Verification (GTX 1070, `1920×1009`)**:
  - Combined `RASTER_LARRABEE + TRANSLUCENT` drops substantially from `3.345 ms` baseline (target `<= 1.8 ms`) with measurable `gpuSpanMs` reduction;
  - Fast camera turns show zero 1-frame holes/flicker; `F10` Diff View shows zero visual regressions; `F8` `TILE_HEATMAP` accurately distinguishes binned hotspots from micro-only tiles.
