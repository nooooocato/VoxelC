# Specification — Larrabee Rasterizer Optimization & Cutout/Macro Wiring (`larrabee_raster_opt_20261129`)

## 1. Overview
Live GPU telemetry on an NVIDIA GeForce GTX 1070 (1920×1009, 90-frame average) shows VoxelC's `raster_larrabee` compute pass consuming **3.25 ms** (**51.1%** of the 6.36 ms GPU frame span), making it the primary performance bottleneck relative to Minecraft 26.3's vanilla `multidrawindirect` hardware rasterizer.

This track optimizes `raster_larrabee` and wires two already-designed peripheral accelerations while **strictly preserving all frozen `std430` GPU struct layouts (`shaders/common/v2_types.slang`) and the 2-Bin tile buffer contract**:
1. Replace dynamic per-quad subblock striping + 64-bit shared-memory atomics with a **2×2 checkerboard static warp-to-subblock ownership** model (zero shared atomics, zero per-quad barriers, unified across IMR and TBDR GPUs).
2. Eliminate redundant full-list rescanning in the Cutout subpass via a **2 KiB groupshared Cutout index compaction buffer (`g_CutoutIndices[512]`)** with automatic overflow fallback.
3. Introduce **4-warp parallel `WaveActiveMin` subblock depth reduction** and periodic intra-pass Early-Z refreshes every **4 Opaque batches** (skipped when no pixels were written in the interval).
4. Wire **`CutoutAlphaMaskRegistry`** into `MinecraftSubchunkSource` strictly for full-sprite, unrotated, uncropped cutout `BakedQuad`s (keeping sub-rect/rotated models safely at `cutoutMaskId = 0` for exact `SampleGrad` fallback).
5. Propagate all **`AdaptiveParameterSolver` compile-time macros** (`RASTER_BATCH_SIZE`, `TRANSLUCENT_BATCH_SIZE`, `MICRO_MAX_PIXELS`, `MICRO_CUTOUT_MAX_PIXELS`, `HEAVY_TILE_CHUNK_QUADS`) into `VoxelCGpuBridge.compileAllShaders`.

## 2. Baseline Telemetry & Verified Bottlenecks (GTX 1070 · 1920×1009)
- `Larrabee` pass: **3.249 ms** avg (51.1% of 6.356 ms `gpuSpanMs`).
- `rasterSharedAtomics`: **4,482,687 / frame** (Pascal compiles 64-bit shared `InterlockedMax` to CAS loops; `sbIdx = 0` reset inside `for (q)` also concentrates all 1-subblock micro-faces onto Warp 0).
- `subblockSlotsTested` / `Accepted`: **14,767,808 / 763,724 (5.17%)** — inflated ~2× because Subpass 1 rescans all Opaque `RasterQuad`s.
- `cutoutMaskHits`: **0 / frame** — `MinecraftSubchunkSource` hardcodes `cutoutMaskId = 0`, forcing `SampleGrad` + random `GeneralQuad` loads on every grass/leaf pixel.
- Compile macros: `VoxelCGpuBridge.compileAllShaders` only forwards `USE_SHARED_INT64_ATOMICS`, leaving `RASTER_BATCH_SIZE=8` and `TRANSLUCENT_BATCH_SIZE=4` instead of hardware-solved `12 / 8`.

## 3. Functional Requirements

### FR-1: Static 2×2 Checkerboard Warp-to-Subblock Ownership (`raster_larrabee.slang`)
- Partition the 32 `8×4` subblocks of each `32×32` tile across 4 warps via 2×2 spatial checkerboard ownership:
  `ownerWarp(sb) = ((sb & 1u) | (((sb >> 2u) & 1u) << 1u))`, giving each warp 8 permanently disjoint subblocks (`warpSubblockMask` precomputed per `warpId`).
- Remove all 64-bit shared-memory `InterlockedMax` calls and per-quad `GroupMemoryBarrierWithGroupSync()` barriers inside the rasterization loop; update `g_TileVis[localIdx]` via plain read-compare-write (`if (packed > g_TileVis[localIdx]) g_TileVis[localIdx] = packed`).
- Unify shared visibility storage to `g_TileVis[1024]` (8 KiB) across all GPUs regardless of `shaderSharedInt64Atomics` support (preserving dual-mode global writeout: plain store for `isSplit == 0`, Read-Before-Atomic 64-bit `InterlockedMax` for `isSplit == 1`).
- Retain `DIAG_RASTER_SHARED_ATOMICS` telemetry by counting winning on-chip tile pixel writes so Web Inspector overdraw observability remains intact.

### FR-2: Groupshared Cutout Index Compaction with Overflow Fallback (`raster_larrabee.slang`)
- Add `groupshared uint g_CutoutIndices[512]` (2 KiB) and `groupshared uint g_CutoutCount` + `groupshared uint g_CutoutOverflow`.
- During Subpass 0 (Opaque): skip subblock edge classification for `RENDER_LAYER_CUTOUT` quads and append their `quadIdx` to `g_CutoutIndices` (setting `g_CutoutOverflow = 1` if count exceeds 512).
- Count `localSlotsTested` only for quads actually classified in their matching subpass.
- Before Subpass 1 (Cutout): if `g_CutoutCount == 0`, skip Subpass 1 (and its pre-cutout min-depth refresh) completely.
- During Subpass 1: when `g_CutoutOverflow == 0`, iterate only over `g_CutoutIndices[0 .. g_CutoutCount - 1]`; when `g_CutoutOverflow != 0`, fall back to scanning `0 .. work.quadCount - 1` filtered by `RENDER_LAYER_CUTOUT` so zero quads are ever dropped.

### FR-3: 4-Warp Parallel Early-Z Refresh & Periodic Opaque Refresh (`raster_larrabee.slang`)
- Replace single-warp `updateSubblockAndTileMinDepth` with a 4-warp parallel reduction where each warp reduces its 8 owned subblocks via `WaveActiveMin` (32 lanes = 32 pixels per subblock), followed by a single-wave min reduction for `g_TileMinDepth`.
- Track per-interval pixel writes (`g_WgWroteInInterval`); in Subpass 0, refresh `g_SubblockMinDepth` / `g_TileMinDepth` every **4 Opaque batches** (`batchIdx % 4 == 3`, with remaining batches ahead) only if `g_WgWroteInInterval != 0`.
- Keep the pre-Subpass-1 min-depth refresh whenever `g_CutoutCount > 0`.

### FR-4: Thread-Safe, UV-Guarded `CutoutAlphaMask` Wiring (`voxelc-core` & `voxelc-adapter`)
- Make `CutoutAlphaMaskRegistry` safe for concurrent registration from background mesher threads (`voxelc-mesher-*`) and incremental GPU upload from the render thread (`syncCutoutAlphaMasks`).
- In `MinecraftSubchunkSource`, for `LAYER_CUTOUT` `BakedQuad`s, verify that the quad's UVs map **strictly to the full unrotated, uncropped sprite rect** `(sprite.u0, sprite.v0) -> (sprite.u1, sprite.v1)` within epsilon (`1e-4`), extract/cache sprite alpha bytes once per sprite, register via `CutoutAlphaMaskRegistry.registerOrGet`, and emit the 1-based `cutoutMaskId` into `StaticModelQuad`.
- Sub-rect, rotated, animated, or non-standard UV cutout quads (e.g., torches, fences, flower pots) MUST safely keep `cutoutMaskId = 0` and fall back to exact `SampleGrad` alpha testing.

### FR-5: Full Adaptive Shader Macro Propagation (`voxelc-adapter`)
- Forward `AdaptiveParameterSolver.SolvedParameters` (or `HardwareSnapshot` solved fields) into `VoxelCGpuBridge.compileAllShaders` so Slang receives `RASTER_BATCH_SIZE`, `TRANSLUCENT_BATCH_SIZE`, `MICRO_MAX_PIXELS`, `MICRO_CUTOUT_MAX_PIXELS`, `HEAVY_TILE_CHUNK_QUADS`, and `USE_SHARED_INT64_ATOMICS`.
- Update `VoxelCLiveRenderer` pre-warm and hot-reload (`F9`) paths to compile with the probed hardware parameter profile.

## 4. Non-Functional Requirements
- **Binary Contract Stability**: Zero changes to `std430` struct layouts, descriptor bindings, or 2-Bin buffer sizing (`ViewportSizing`, `tile_prefix_sum`, `tile_scatter`).
- **Shared-Memory Budget**: Total `groupshared` usage in `raster_larrabee.slang` must stay well within 32 KiB (target ~12–13 KiB) to preserve SM occupancy on both desktop IMR and mobile TBDR GPUs.
- **Module Boundaries**: `voxelc-core` remains free of `net.minecraft.*` / `com.mojang.*` imports; `voxelc-adapter` does not depend on `voxelc-agent`.
- **Code Quality**: `./gradlew test` passes; `npx jscpd` duplication stays `< 3%`.

## 5. Acceptance Criteria
1. All GPU-free Gradle unit and SPIR-V contract tests pass (`./gradlew test`), including new tests for:
   - `raster_larrabee.slang` SPIR-V compilation across multiple `RASTER_BATCH_SIZE` (`8`, `12`, `16`) and `USE_SHARED_INT64_ATOMICS` (`0`, `1`) variants;
   - `CutoutAlphaMaskRegistry` thread-safety under concurrent registration + dirty upload;
   - Full-sprite UV alignment predicate (accepts identity full-sprite UVs, rejects sub-rect / rotated / flipped UVs);
   - Adaptive shader compile macro forwarding in `VoxelCGpuBridge`.
2. `npx jscpd` duplication gate passes (`< 3%`).
3. Real-GPU verification on GTX 1070 (same savanna village scene, 1920×1009, via `http://127.0.0.1:26300/api/metrics`):
   - `Larrabee` pass timing drops substantially from `3.25 ms` baseline (target `<= 2.0 ms`);
   - `cutoutMaskHits > 0`;
   - `subblockSlotsTested` drops significantly and accept rate rises;
   - `F10` Vanilla Diff View shows zero cutout clipping regressions (torches, grass, leaves, fences match vanilla).

## 6. Out of Scope
- Splitting Bin 0 into separate Opaque/Cutout 3-Bin buffers.
- Hi-Z Phase 2 conditional skip / CPU visibility-graph occlusion culling (tracked separately).
- `QuadSetup` wave atomic aggregation, `BlitVoxel`/`BlitGeneral` merging, or `Resolve` zero-copy optimization (tracked separately).
