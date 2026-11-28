# Implementation Plan — Larrabee Rasterizer Optimization & Cutout/Macro Wiring (`larrabee_raster_opt_20261129`)

Follows `conductor/workflow.md` (TDD Red → Green → Refactor, `./gradlew test`, `npx jscpd < 3%`, and Phase Verification Checkpoints).

## Phase 1: Core Shader Renovation (`raster_larrabee.slang`) & SPIR-V Verification

- [ ] Task: Expand SPIR-V compilation & contract tests for `raster_larrabee.slang`
    - [ ] Add unit tests in `voxelc-core` verifying `raster_larrabee.slang` compiles cleanly to SPIR-V 1.5 across `RASTER_BATCH_SIZE` (`8`, `12`, `16`) and `USE_SHARED_INT64_ATOMICS` (`0`, `1`) with identical descriptor bindings and zero `OpAtomicUMax` on `Workgroup` storage class.
    - [ ] Run `./gradlew :voxelc-core:test` to confirm new tests fail (Red phase) on current `raster_larrabee.slang`.
- [ ] Task: Implement 2×2 checkerboard static warp-to-subblock ownership in `raster_larrabee.slang`
    - [ ] Precompute per-warp 2×2 checkerboard subblock mask (`ownerWarp(sb) = (sb & 1u) | (((sb >> 2u) & 1u) << 1u)`).
    - [ ] Unify shared visibility buffer to `g_TileVis[1024]` (8 KiB), replace 64-bit shared `InterlockedMax` with plain read-compare-write, and remove per-quad `GroupMemoryBarrierWithGroupSync()`.
    - [ ] Preserve `DIAG_RASTER_SHARED_ATOMICS` counting winning tile pixel writes and keep dual-mode global writeout (`isSplit == 0` plain store vs `isSplit == 1` prechecked global 64-bit `InterlockedMax`).
- [ ] Task: Implement groupshared Cutout index compaction with overflow fallback
    - [ ] Add `groupshared uint g_CutoutIndices[512]`, `g_CutoutCount`, and `g_CutoutOverflow`.
    - [ ] In Subpass 0, skip subblock classification for `RENDER_LAYER_CUTOUT` quads, append their `quadIdx` to `g_CutoutIndices` (setting `g_CutoutOverflow` if `>= 512`), and count `localSlotsTested` only for quads actually classified.
    - [ ] Skip Subpass 1 completely when `g_CutoutCount == 0`; otherwise iterate `g_CutoutIndices[0..g_CutoutCount-1]` (falling back to full-list filtered scan if `g_CutoutOverflow != 0`).
- [ ] Task: Implement 4-warp parallel Early-Z reduction & periodic Opaque refresh
    - [ ] Rewrite `updateSubblockAndTileMinDepth` to reduce all 32 subblocks in parallel across 4 warps using `WaveActiveMin` + single-wave `g_TileMinDepth` reduction.
    - [ ] Track per-interval pixel writes (`g_WgWroteInInterval`) and refresh subblock/tile min-depth every 4 Opaque batches (when remaining batches exist and `g_WgWroteInInterval != 0`).
    - [ ] Run `./gradlew :voxelc-core:test` to confirm all tests pass (Green phase).
- [ ] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 2: Thread-Safe `CutoutAlphaMask` Wiring & Adaptive Compile Macro Propagation

- [ ] Task: Write failing unit tests for Cutout mask concurrency, UV alignment guard, and adaptive macro forwarding (Red phase)
    - [ ] Add concurrency & incremental dirty-upload test for `CutoutAlphaMaskRegistry` in `voxelc-core`.
    - [ ] Add unit tests in `voxelc-adapter` for the full-sprite unrotated/uncropped UV alignment predicate (identity full-sprite passes; sub-rect torch/fence, 90°/180° rotated, flipped, or out-of-bounds UVs return `false`).
    - [ ] Add unit tests in `voxelc-adapter` verifying `VoxelCGpuBridge` builds the complete Slang macro map (`RASTER_BATCH_SIZE`, `TRANSLUCENT_BATCH_SIZE`, `MICRO_MAX_PIXELS`, `MICRO_CUTOUT_MAX_PIXELS`, `HEAVY_TILE_CHUNK_QUADS`, `USE_SHARED_INT64_ATOMICS`) from `HardwareSnapshot` / `SolvedParameters`.
    - [ ] Run `./gradlew test` to confirm new tests fail (Red phase).
- [ ] Task: Make `CutoutAlphaMaskRegistry` thread-safe
    - [ ] Synchronize `registerOrGet`, `writeDirtyTo`, `markClean`, `size`, `getMask`, and `clear` cleanly without introducing per-frame heap allocations on cache hits.
- [ ] Task: Wire UV-guarded `CutoutAlphaMask` extraction into `MinecraftSubchunkSource`
    - [ ] Extract a pure, unit-testable UV alignment helper + sprite alpha extraction/caching bridge backed by `VoxelCRegistrySync.cutoutAlphaMaskRegistry()`.
    - [ ] Populate `cutoutMaskId` in `MinecraftSubchunkSource.collectLitStaticQuads` for `LAYER_CUTOUT` quads passing the full-sprite UV guard; keep sub-rect/rotated/animated quads at `0`.
    - [ ] Ensure resource-pack reload (`F3+T`) clears cached sprite masks cleanly.
- [ ] Task: Propagate full adaptive shader compile macros in `VoxelCLiveRenderer` & `VoxelCGpuBridge`
    - [ ] Pass `HardwareSnapshot` / solved parameters into `VoxelCGpuBridge.compileAllShaders` (covering pre-warm, async compile, and `F9` immediate/async hot-reload).
    - [ ] Run `./gradlew test` to confirm all tests pass (Green phase).
- [ ] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 3: Quality Gates & Real-GPU Verification

- [ ] Task: Run full automated build and duplication gates
    - [ ] Run `./gradlew build` and verify zero failures across all 4 modules.
    - [ ] Run `npx jscpd voxelc-api voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` and verify duplication `< 3%`.
- [ ] Task: Real-GPU performance & visual parity verification on GTX 1070
    - [ ] Capture live telemetry from `http://127.0.0.1:26300/api/metrics` in the same savanna village scene (1920×1009) and compare against baseline (`Larrabee 3.25 ms`, `cutoutMaskHits 0`, `subblockSlotsTested 14.77M`, `gpuSpanMs 6.36 ms`).
    - [ ] Verify visual parity with `F10` Vanilla Diff View (grass, leaves, torches, fences, stained glass, water).
- [ ] Task: Phase Verification & Checkpoint (Refer to workflow.md)
