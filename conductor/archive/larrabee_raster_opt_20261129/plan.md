# Implementation Plan — Larrabee Rasterizer Optimization & Cutout/Macro Wiring (`larrabee_raster_opt_20261129`)

Follows `conductor/workflow.md` (TDD Red → Green → Refactor, `./gradlew test`, `npx jscpd < 3%`, and Phase Verification Checkpoints).

## Phase 1: Core Shader Renovation (`raster_larrabee.slang`) & SPIR-V Verification [checkpoint: ec0532e]

- [x] Task: Expand SPIR-V compilation & contract tests for `raster_larrabee.slang` and subgroup-size guards `a87671a`
    - [x] Add unit tests in `voxelc-core` verifying `raster_larrabee.slang` compiles cleanly to SPIR-V 1.5 across `RASTER_BATCH_SIZE` (`8`, `12`, `16`), `CUTOUT_COMPACT_CAP` (`256`, `512`), `ENABLE_CUTOUT_ALPHA_MASK` (`0`, `1`), and `USE_SHARED_INT64_ATOMICS` (`0`, `1`) with identical descriptor bindings and zero `OpAtomicUMax` on `Workgroup` storage class.
    - [x] Add unit test verifying `VulkanComputePipelineSet` attaches `requiredSubgroupSize(32)` only when the device's `[minSubgroupSize, maxSubgroupSize]` range supports `32` (safe on Wave16-only Mali / Wave64-only GPUs).
    - [x] Run `./gradlew :voxelc-core:test` to confirm new tests fail (Red phase) on current `raster_larrabee.slang`.
- [x] Task: Implement 2×2 checkerboard static warp-to-subblock ownership in `raster_larrabee.slang` `ec0532e`
    - [x] Precompute per-warp 2×2 checkerboard subblock mask (`ownerWarp(sb) = (sb & 1u) | (((sb >> 2u) & 1u) << 1u)`).
    - [x] Unify shared visibility buffer to `g_TileVis[1024]` (8 KiB), replace 64-bit shared `InterlockedMax` with plain read-compare-write, and remove per-quad `GroupMemoryBarrierWithGroupSync()`.
    - [x] Preserve `DIAG_RASTER_SHARED_ATOMICS` counting winning tile pixel writes and keep dual-mode global writeout (`isSplit == 0` plain store vs `isSplit == 1` prechecked global 64-bit `InterlockedMax`).
- [x] Task: Implement macro-sized groupshared Cutout index compaction & `ENABLE_CUTOUT_ALPHA_MASK` guard `ec0532e`
    - [x] Define `CUTOUT_COMPACT_CAP` (default `256`, `512` when `HEAVY_TILE_CHUNK_QUADS > 256`) and `ENABLE_CUTOUT_ALPHA_MASK` (default `1`) in `common/config.slang`.
    - [x] Add `groupshared uint g_CutoutIndices[kCutoutCompactCap]`, `g_CutoutCount`, and `g_CutoutOverflow`; guard `testCutoutAlphaMask` with `ENABLE_CUTOUT_ALPHA_MASK` in `raster_larrabee.slang` and `quad_setup_common.slang`.
    - [x] In Subpass 0, skip subblock classification for `RENDER_LAYER_CUTOUT` quads, append their `quadIdx` to `g_CutoutIndices` (setting `g_CutoutOverflow` if `>= kCutoutCompactCap`), and count `localSlotsTested` only for quads actually classified.
    - [x] Skip Subpass 1 completely when `g_CutoutCount == 0`; otherwise iterate `g_CutoutIndices[0..g_CutoutCount-1]` (falling back to full-list filtered scan if `g_CutoutOverflow != 0`).
- [x] Task: Implement subgroup-safe 4-warp parallel Early-Z reduction, periodic Opaque refresh, and subgroup-size range check `ec0532e`
    - [x] Rewrite `updateSubblockAndTileMinDepth` with `WaveGetLaneCount() == 32u` pure `WaveActiveMin` fast path and a conservative `groupshared` merge fallback for non-Wave32 GPUs (Mali Wave16 / Adreno Wave64) so all 32 pixels of every `8×4` subblock are strictly included.
    - [x] Track per-interval pixel writes (`g_WgWroteInInterval`) and refresh subblock/tile min-depth every 4 Opaque batches (when remaining batches exist and `g_WgWroteInInterval != 0`).
    - [x] Update `VulkanComputePipelineSet` / capability probe so `requiredSubgroupSize(32)` is only requested when the physical device supports subgroup size `32`.
    - [x] Run `./gradlew :voxelc-core:test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) `ec0532e`

## Phase 2: Thread-Safe `CutoutAlphaMask` Wiring & Adaptive Compile Macro Propagation [checkpoint: b87d2c8]

- [x] Task: Write failing unit tests for Cutout mask concurrency, UV/animation guard, and adaptive macro forwarding (Red phase) `7e65554`
    - [x] Add concurrency & incremental dirty-upload test for `CutoutAlphaMaskRegistry` in `voxelc-core`.
    - [x] Add unit tests in `voxelc-adapter` for the full-sprite unrotated/uncropped/non-animated UV guard (identity full-sprite static passes; sub-rect torch/fence, 90°/180° rotated, flipped, out-of-bounds, or multi-frame animated sprites return `false`).
    - [x] Add unit tests in `voxelc-adapter` verifying `VoxelCGpuBridge` builds the complete Slang macro map (`RASTER_BATCH_SIZE`, `TRANSLUCENT_BATCH_SIZE`, `MICRO_MAX_PIXELS`, `MICRO_CUTOUT_MAX_PIXELS`, `HEAVY_TILE_CHUNK_QUADS`, `CUTOUT_COMPACT_CAP`, `ENABLE_CUTOUT_ALPHA_MASK`, `USE_SHARED_INT64_ATOMICS`) from `HardwareSnapshot` / `SolvedParameters`.
    - [x] Run `./gradlew test` to confirm new tests fail (Red phase).
- [x] Task: Make `CutoutAlphaMaskRegistry` thread-safe `98bc697`
    - [x] Synchronize `registerOrGet`, `writeDirtyTo`, `markClean`, `size`, `getMask`, and `clear` cleanly without introducing per-frame heap allocations on cache hits.
- [x] Task: Wire UV-guarded & animation-guarded `CutoutAlphaMask` extraction into `MinecraftSubchunkSource` `98bc697`
    - [x] Extract a pure, unit-testable UV alignment + non-animated sprite helper and sprite alpha extraction/caching bridge backed by `VoxelCRegistrySync.cutoutAlphaMaskRegistry()`.
    - [x] Populate `cutoutMaskId` in `MinecraftSubchunkSource.collectLitStaticQuads` for `LAYER_CUTOUT` quads passing both the full-sprite UV guard and single-frame non-animated sprite check; keep sub-rect/rotated/animated quads at `0`.
    - [x] Ensure resource-pack reload (`F3+T`) clears cached sprite masks cleanly.
- [x] Task: Propagate full adaptive shader compile macros in `VoxelCLiveRenderer` & `VoxelCGpuBridge` `98bc697`
    - [x] Pass `HardwareSnapshot` / solved parameters into `VoxelCGpuBridge.compileAllShaders` (including `CUTOUT_COMPACT_CAP` and `ENABLE_CUTOUT_ALPHA_MASK`, covering pre-warm, async compile, and `F9` immediate/async hot-reload).
    - [x] Run `./gradlew test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) `b87d2c8`

## Phase 3: Quality Gates & Real-GPU Verification [checkpoint: a673bce]

- [x] Task: Run full automated build and duplication gates `b87d2c8`
    - [x] Run `./gradlew build` and verify zero failures across all 4 modules.
    - [x] Run `npx jscpd voxelc-api voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` and verify duplication `< 3%`.
- [x] Task: Real-GPU performance & visual parity verification on GTX 1070 `a673bce`
    - [x] Capture live telemetry from `http://127.0.0.1:26300/api/metrics` in the same savanna village scene (1920×1009) and compare against baseline (`Larrabee 3.25 ms`, `cutoutMaskHits 0`, `subblockSlotsTested 14.77M`, `gpuSpanMs 6.36 ms`).
    - [x] Verify visual parity with `F10` Vanilla Diff View (grass, leaves, torches, fences, stained glass, water).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) `a673bce`

## Phase: Review Fixes
- [x] Task: Apply review suggestions `c92bb0f`
