# Implementation Plan — Per-Quad Hi-Z Culling, GPU Profile Micro-Scatter & Tile Optimization (`cull_scatter_tile_opt_20261130`)

Follows `conductor/workflow.md` (TDD Red → Green → Refactor, `./gradlew test`, `npx jscpd < 3%`, and Phase Verification Checkpoints).

## Phase 1: Zero-Artifact Per-Quad Hi-Z Culling & Phase-2 Resurrection (`voxelc-core`) [checkpoint: 703c747]

- [x] Task: Write failing SPIR-V & buffer contract tests (Red phase)
  - [x] Add unit tests verifying `VmaVulkanRuntime` / `ViewportResources` exposes `occludedQuads` buffer (`262,144 × 4B`), `VulkanFrameExecutor` binds `uOccludedQuads` and executes Phase-2 Bin-1 scatter before `TRANSLUCENT`, and `quad_setup.slang` compiles cleanly to SPIR-V 1.5 with per-quad Hi-Z culling + `uOccludedQuads` bindings.
  - [x] Run `./gradlew :voxelc-core:test` to confirm new tests fail (Red phase).
- [x] Task: Wire `uOccludedQuads` & implement two-phase per-quad Hi-Z culling (`703c747`)
  - [x] Allocate `occludedQuads` SSBO (`262,144 × 4B = 1 MiB`) in `VmaVulkanRuntime.ViewportResources` and clear its atomic counter `[0]` in `clear.slang` / `VulkanFrameExecutor`.
  - [x] In `quad_setup.slang` Phase 1 (`hiZMode == 1u`), run `isScreenRectOccludedByHiZ` per surviving Stream 0 / Stream 1 quad (Bin 0 & Bin 1); occluded quads skip scatter/binning and append `primId` to `uOccludedQuads` (falling back to normal Phase-1 emission if `uOccludedQuads` overflows).
  - [x] In Phase 2 (`hiZMode == 2u`), dispatch both `uOccludedList` (sections) and `uOccludedQuads` (individual quads) against current-frame exact Hi-Z with zero duplicate rasterization of Phase-1 visible quads, and ensure resurrected Bin 1 quads are scattered before `raster_translucent`.
  - [x] Run `./gradlew :voxelc-core:test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)


## Phase 2: Data-Driven GPU Profile System & Micro-Scatter Routing Upgrade (`voxelc-core` & `voxelc-adapter`) [checkpoint: f2de8e9]

- [x] Task: Write failing GPU Profile & routing tests (Red phase)
  - [x] Add unit tests for classpath JSON GPU Profile cascade (`default → tier → vendor → arch/device`), verifying TBDR keeps `resolutionScaleEnabled=false` (`4–8 px`) while IMR applies capped resolution scaling (`<= 64 px`).
  - [x] Add SPIR-V 1.5 compilation & contract tests for `quad_setup_common.slang`, `quad_setup.slang`, `quad_setup_dynamic.slang`, and `raster_larrabee.slang` (real-area / thin-strip micro-quad routing + tightened Early-Z refresh interval).
  - [x] Run `./gradlew test` to confirm new tests fail (Red phase).
- [x] Task: Implement JSON GPU Profile loader & upgrade Micro-Scatter routing (`f2de8e9`)
  - [x] Add `GpuProfileRegistry` + classpath JSON profiles (`default.json`, `tier_imr.json`, `tier_tbdr.json`, vendor/arch overrides) in `voxelc-core` and wire into `AdaptiveParameterSolver`.
  - [x] Forward resolution-aware capped `MICRO_MAX_PIXELS` / `MICRO_CUTOUT_MAX_PIXELS` macros in `VoxelCGpuBridge` / `VoxelCLiveRenderer` on viewport resize and shader compilation.
  - [x] Upgrade `quad_setup_common.slang` (`ClipSetupResult` real screen coverage + thin-strip `min(w, h) <= 2` fast path with bounded pixel loop) and tighten `raster_larrabee.slang` Early-Z refresh interval for small chunks.
  - [x] Run `./gradlew test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)


## Phase 3: `TRANSLUCENT` Subblock Early-Z & `TILE_HEATMAP` Bitmask Cleanup (`voxelc-core`) [checkpoint: b0c1bef]

- [x] Task: Write failing SPIR-V & bitmask contract tests (Red phase)
  - [x] Add unit tests verifying `config.slang` exports `kTileFlagHasMicro = 0x40000000u` and `kTileCountMask = 0x3FFFFFFFu`, `raster_translucent.slang` compiles cleanly with `g_HalfSubblockMinDepth[16]`, and `debug_blit.slang` / `blit_voxel.slang` / `quad_setup_common.slang` compile cleanly to SPIR-V 1.5.
  - [x] Run `./gradlew :voxelc-core:test` to confirm new tests fail (Red phase).
- [x] Task: Implement 8×4 Subblock Early-Z & `uTileTotalCounts` bit-30 compression (`b0c1bef`)
  - [x] Upgrade `raster_translucent.slang` to compute `g_HalfSubblockMinDepth[16]` (64B shared memory) and prune per-8×4-subblock in `classifyBatch`.
  - [x] Update `config.slang`, `quad_setup_common.slang` (`recordMicroQuadTiles` read-before-`InterlockedOr` with `kTileFlagHasMicro`), `blit_voxel.slang`, and `debug_blit.slang` (`TILE_HEATMAP` 512 log scale + cold-tint micro-only tiles).
  - [x] Run `./gradlew :voxelc-core:test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)


## Phase 4: Quality Gates & Real-GPU Verification [checkpoint: 8faeab1]

- [x] Task: Run full automated build and duplication gates
  - [x] Run `./gradlew build` across all 4 modules.
  - [x] Run `npx jscpd` gate and verify duplication `< 3%` (`1.26%` total).
- [x] Task: Real-GPU performance & visual parity verification on GTX 1070
  - [x] Capture live telemetry via `http://127.0.0.1:26300/api/metrics` (`1920×1009` underground & horizon views) and compare against baseline (`RASTER_LARRABEE 1.756 ms`, `TRANSLUCENT 1.589 ms`, `gpuSpanMs 5.713 ms`).
  - [x] Verify fast-turn zero-flicker, `F10` Vanilla Diff View visual parity, and `F8` `TILE_HEATMAP` accuracy.
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase: Review Fixes
- [x] Task: Apply review suggestions e58b463

