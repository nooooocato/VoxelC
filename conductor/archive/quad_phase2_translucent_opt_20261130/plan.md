# Implementation Plan — QuadSetup, Phase-2 Hi-Z & Translucent Compute Optimization (`quad_phase2_translucent_opt_20261130`)

Follows `conductor/workflow.md` (TDD Red → Green → Refactor, `./gradlew test`, `npx jscpd < 3%`, and Phase Verification Checkpoints).

## Phase 1: Fast Pre-Homography 2×2 Hi-Z, Wave Aggregation & Selective Phase-2 (`voxelc-core`) [checkpoint: 2963cae]

- [x] Task: Write failing SPIR-V & shader contract tests (Red phase)
  - [x] Add unit tests verifying `quad_math.slang` exports `isScreenRectOccludedByHiZ2x2`, `quad_setup.slang` performs Per-Quad Hi-Z before `invH` / `depthPlane` setup and uses Wave aggregation, and `tile_prefix_sum.slang` / `tile_scatter.slang` conditionally skip Bin-1 re-scatter when zero Bin-1 quads resurrect.
  - [x] Run `./gradlew :voxelc-core:test` to confirm new tests fail (Red phase).
- [x] Task: Implement Pre-Homography 2×2 Hi-Z, Wave aggregation & selective Phase-2 (2963cae)
  - [x] Implement `isScreenRectOccludedByHiZ2x2` (≤4-tap) in `quad_math.slang` while keeping `isScreenRectOccludedByHiZ` (≤4×4) for Section-level Hi-Z.
  - [x] Split `setupClipQuad` / add pre-homography AABB + `maxNdcZ` projection in `quad_setup_common.slang` and run `isScreenRectOccludedByHiZ2x2` before computing `invH`, `depthPlane`, 5 edges, and shoelace area in `quad_setup.slang`.
  - [x] Add `WaveActiveCountBits` / `WavePrefixCountBits` / `WaveActiveSum` aggregation for `uSetupCountBuf[0]`, `uOccludedQuads[0]`, and `uDiagCounters`.
  - [x] Track Bin-1 Phase-2 resurrections and skip redundant Phase-2 `tile_scatter` Bin-1 re-scatter (and unnecessary 11-mip `HiZBuild` rebuilds) when 0 Bin-1 quads resurrect.
  - [x] Run `./gradlew :voxelc-core:test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 2: IMR Micro-Scatter Threshold & Thin-Strip Tuning (`voxelc-core`) [checkpoint: 9a9ebf6]

- [x] Task: Write failing GPU Profile & routing tests (Red phase)
  - [x] Update/add tests in `GpuProfileRegistryTest` and `MicroScatterAndLarrabeeContractTest` verifying IMR/Pascal `microMaxPixels` solves to `~16–20` at 1080p (TBDR `4–8 px` unchanged) and `shouldMicroRasterize` enforces the tightened thin-strip AABB cap (`<= 48 px`).
  - [x] Run `./gradlew :voxelc-core:test` to confirm tests fail (Red phase).
- [x] Task: Tune IMR JSON profiles & `shouldMicroRasterize` thin-strip cap (9a9ebf6)
  - [x] Update `tier_imr.json`, `vendor_nvidia.json`, and `arch_pascal.json` micro-quad base/cap thresholds.
  - [x] Tighten `shouldMicroRasterize` thin-strip AABB cap in `quad_setup_common.slang`.
  - [x] Run `./gradlew :voxelc-core:test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 3: `raster_translucent` Zero-Atomic Early-Z, 8×4 Flush, `invH` Reuse & Half-Tile Split (`voxelc-core`) [checkpoint: 488ad89]

- [x] Task: Write failing SPIR-V & contract tests (Red phase)
  - [x] Add tests verifying `raster_translucent.slang` compiles cleanly to SPIR-V 1.5 with subgroup-safe `g_HalfSubblockMinDepth[16]` (`WaveActiveMin` + fallback), 8×4 2D Flush, `quadIdx` K-buffer `invH` reuse, and half-tile `TileWorkItem.flags` handling, and `tile_prefix_sum.slang` splits Bin-1 active tiles into `32×16` half-tile `TileWorkItem`s.
  - [x] Run `./gradlew :voxelc-core:test` to confirm new tests fail (Red phase).
- [x] Task: Implement `raster_translucent` 4-part optimization & Bin-1 half-tile split (488ad89)
  - [x] Replace `512 × 2` shared `InterlockedMin` in `raster_translucent.slang` with zero-atomic Wave32 `WaveActiveMin` + non-Wave32 conservative fallback.
  - [x] Store `quadIdx` in `g_KPrimId` and resolve `primId` + `invH_row0..2` from `uRasterQuads[quadIdx]` during Flush, eliminating per-pixel/per-layer `computeInvScreenHomography`.
  - [x] Remap Flush loop (`i = 0..511`) to `8×4` 2D subblocks per warp to restore `WaveActiveAllEqual(primId)` and 2D texture/LightGrid locality.
  - [x] Split Bin-1 active tiles into `32×16` half-tile `TileWorkItem`s in `tile_prefix_sum.slang` (encoding half-tile index in `TileWorkItem.flags`) and update `raster_translucent.slang` to process the assigned half-tile per workgroup.
  - [x] Run `./gradlew :voxelc-core:test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 4: Quality Gates & Real-GPU Verification [checkpoint: 488ad89]

- [x] Task: Run full automated build and duplication gates
  - [x] Run `./gradlew build` across all 4 modules.
  - [x] Run `npx jscpd` gate and verify duplication `< 3%`.
- [x] Task: Real-GPU performance & visual parity verification on GTX 1070
  - [x] Capture live telemetry via `http://127.0.0.1:26300/api/metrics` (`1920×1009`, `SHADED`) and verify `QUAD_SETUP`, `PHASE2`, `TRANSLUCENT`, and overall `gpuSpanMs` reductions.
  - [x] Verify `F10` Vanilla Diff View visual parity and `F8` `TILE_HEATMAP` accuracy.
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase: Review Fixes
- [x] Task: Apply review suggestions d4b83aa
