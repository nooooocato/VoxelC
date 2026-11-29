# Implementation Plan — Shading, Translucent & Zero-Copy Resolve Optimization (`shading_translucent_resolve_opt_20261129`)

Follows `conductor/workflow.md` (TDD Red → Green → Refactor, `./gradlew test`, `npx jscpd < 3%`, and Phase Verification Checkpoints).

## Phase 1: Shading & `LightGrid` Optimization (`voxelc-core`) [checkpoint: b550d62]

- [x] Task: Write failing SPIR-V & shading contract tests (Red phase)
    - [x] Add unit tests in `voxelc-core` verifying `light_sampling.slang` exports `sampleLightGridRow3X`, `blit_general.slang` checks `TILE_FLAG_HAS_GENERAL` before reading `uVisBuffer`, `debug_blit.slang` masks tile counts with `0x7FFFFFFFu`, and `blit_voxel.slang` / `blit_general.slang` / `quad_setup.slang` / `quad_setup_dynamic.slang` compile cleanly to SPIR-V 1.5.
    - [x] Add unit test verifying `VulkanFrameExecutor` records `BlitVoxel` and `BlitGeneral` without a redundant compute barrier between them.
    - [x] Run `./gradlew :voxelc-core:test` to confirm new tests fail (Red phase).
- [x] Task: Implement X-row word-coalesced `LightGrid` sampling (`light_sampling.slang`)
    - [x] Add bit-exact `sampleLightGridRow3X` helper reading `(x - 1, x, x + 1)` in 1–2 `uint32` SSBO word loads.
    - [x] Apply `sampleLightGridRow3X` in `blit_voxel.slang` (X-aligned faces `+Y`, `-Y`, `+Z`, `-Z`), `sampleSurfaceBSpline3x3Light`, and `sampleFluidColumnLight` / `sampleGeneralQuadSmoothLight`.
- [x] Task: Wire `TILE_FLAG_HAS_GENERAL` (`0x80000000u`) & remove redundant Path A Blit barrier
    - [x] Define `kTileFlagHasGeneral = 0x80000000u`, `kTileCountMask = 0x7FFFFFFFu`, `hasTileGeneralFlag(uint)`, and `unpackTileQuadCount(uint)` in `common/v2_types.slang` or `common/config.slang` (zero `std430` struct layout change).
    - [x] Set `kTileFlagHasGeneral` via `InterlockedOr` on `uTileTotalCounts[tileIdx]` when emitting or micro-rasterizing non-translucent Stream 1 / Stream 2 quads in `quad_setup_common.slang`, `quad_setup.slang`, and `quad_setup_dynamic.slang`.
    - [x] Guard `blit_general.slang` with `!hasTileGeneralFlag(uTileTotalCounts[tileIdx])` early exit; read counts via `unpackTileQuadCount(...)` in `blit_voxel.slang` and `debug_blit.slang`.
    - [x] Remove the redundant `emitComputeBarrier(cmd)` between `recordBlitVoxel` and `recordBlitGeneral` in the default Path A `VulkanFrameExecutor.java` path (leaving RenderGraph `BarrierPlanner` untouched for Shader Pack hooks).
- [x] Task: Implement tightly scoped `WaveActiveAllEqual(primId)` uniform-warp homography coalescing
    - [x] Add uniform fast path in `blit_voxel.slang` and `blit_general.slang` wrapping **only** `SectionMeta`, quad lookup, and `computeInvScreenHomography` (broadcasting via `WaveReadLaneFirst` before converging into the single shared shading body to avoid VGPR bloat on mobile TBDR and older GPUs).
    - [x] Run `./gradlew :voxelc-core:test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 2: Translucent Shader Slimming & Macro Coordination (`voxelc-core` & `voxelc-adapter`) [checkpoint: f62a19f]

- [x] Task: Write failing SPIR-V & macro coordination tests (Red phase)
    - [x] Add SPIR-V compilation test in `voxelc-core` for `raster_translucent.slang` across `TRANSLUCENT_BATCH_SIZE` (`4`, `8`) verifying reduced shared-memory footprint (no `g_TileColor`) and valid compilation.
    - [x] Check whether `larrabee_raster_opt_20261129` FR-5 adaptive macro forwarding is already present in `VoxelCGpuBridge`; if absent, add a failing unit test in `voxelc-adapter` asserting `TRANSLUCENT_BATCH_SIZE` and sibling solved macros are forwarded to Slang.
    - [x] Run `./gradlew test` to confirm new tests fail (Red phase).
- [x] Task: Optimize `raster_translucent.slang` shared memory & flush shading
    - [x] Remove `groupshared uint2 g_TileColor[512]` and preload-time `g_SceneColor` reads (saving 4 KiB groupshared memory and removing FP16 quantization).
    - [x] Lazily read `g_SceneColor[uint2(px, py)]` in Step 3 flush only when `g_KPrimId[0][i] != EMPTY_PRIM_ID`.
    - [x] Add `WaveActiveAllEqual(pid)` uniform-warp homography fast path inside K-buffer flush (`shadeKBufferPrim`).
- [x] Task: Coordinate adaptive shader macro forwarding idempotently
    - [x] If not already landed by `larrabee_raster_opt_20261129`, forward `TRANSLUCENT_BATCH_SIZE` (and solved adaptive macros from `HardwareSnapshot` / `AdaptiveParameterSolver`) in `VoxelCGpuBridge.compileAllShaders` and `VoxelCLiveRenderer`; otherwise reuse existing wiring cleanly.
    - [x] Run `./gradlew test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 3: Decoupled Zero-Copy & HDR-Safe Resolve Adapter Layer (`ComputeOutputTarget` + `ResolveTargetPort`) [checkpoint: dd580e0]

- [x] Task: Write failing unit tests for `ComputeOutputTarget` and `ResolveTargetPort` (Red phase)
    - [x] Add unit tests in `voxelc-core` verifying `ComputeOutputTarget` factories (`fromViewportResources` vs `externalDirect`), layout validation, `directWrite` flags, and `ColorPrecision` (`LDR_RGBA8` vs `HDR_RGBA16F`).
    - [x] Add unit tests in `voxelc-adapter` using pure test doubles verifying `ResolveTargetPort` direct-write LDR path skips `copyFromInternalOverlayIfNeeded` while `requiresHdrSceneColor == true` or `directWrite == false` safely falls back to the FP16/copy path, with zero per-frame object re-allocation.
    - [x] Run `./gradlew test` to confirm new tests fail (Red phase).
- [x] Task: Implement `ComputeOutputTarget` & update `VulkanFrameExecutor` (`voxelc-core`)
    - [x] Create immutable record `dev.voxelc.core.vulkan.runtime.ComputeOutputTarget` (with `ColorPrecision`: `LDR_RGBA8`, `HDR_RGBA16F`) and `fromViewportResources` / `externalDirect` factories (zero Minecraft/Renderpearl imports).
    - [x] Update `VulkanFrameExecutor.recordFrame(...)` to accept `ComputeOutputTarget` (preserving existing overloads defaulting to internal VMA targets) and bind/transition its color & depth image/view handles using its declared initial and final layouts.
- [x] Task: Introduce `ResolveTargetPort` & wire zero-copy direct write (`voxelc-adapter`)
    - [x] Create `dev.voxelc.adapter.port.ResolveTargetPort` consolidating target lifecycle, cached `acquireComputeOutputTarget(boolean requiresHdrSceneColor)`, fallback copy hook, and main/diff resolve execution.
    - [x] Implement `ResolveTargetPort` in `RenderpearlResolveBridge`: cache a `directWrite = true` `LDR_RGBA8` `ComputeOutputTarget` on `ensureTargets` pointing at Renderpearl's storage-enabled `overlayColorTex`/`overlayDepthTex` (`UNDEFINED -> GENERAL -> SHADER_READ_ONLY_OPTIMAL`) when `requiresHdrSceneColor == false`, route `requiresHdrSceneColor == true` safely to FP16/fallback without clamping HDR values to `RGBA8_UNORM`, move fallback `vkCmdCopyImage` logic into `copyFromInternalOverlayIfNeeded`, and preserve F10 `diffCompare`.
    - [x] Refactor `VoxelCGpuBridge` to depend on `ResolveTargetPort`, eliminating `copyOverlayToResolveTargets` on the live direct-write path while keeping automatic copy fallback intact.
    - [x] Run `./gradlew test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 4: Quality Gates & Real-GPU Verification [checkpoint: dd580e0]

- [x] Task: Run full automated build and duplication gates
    - [x] Run `./gradlew build` and verify all 4 modules compile and pass all GPU-free tests.
    - [x] Run `npx jscpd voxelc-api voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` and verify duplication `< 3%`.
- [x] Task: Real-GPU performance & visual parity verification on GTX 1070
    - [x] Capture live telemetry from `http://127.0.0.1:26300/api/metrics` in the same savanna village scene (1920×1009) and compare against baseline (`BlitVoxel 0.353 ms`, `BlitGeneral 0.441 ms`, `Translucent 0.492 ms`, `Resolve 0.268 ms`, combined `1.554 ms`, `gpuSpanMs 6.356 ms`).
    - [x] Verify visual parity with `F10` Vanilla Diff View (terrain lighting, foliage, water, stained glass, depth occlusion with block outline/clouds/hand) and `F8` `TILE_HEATMAP`.
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)


## Phase: Review Fixes
- [x] Task: Apply review suggestions 458441a
