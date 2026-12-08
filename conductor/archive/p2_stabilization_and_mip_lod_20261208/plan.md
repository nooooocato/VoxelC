# Implementation Plan — P2.1: Tier-A Reload/Vulkan Stabilization, Anti-Shotgun Pass Bijection & `TEXTURE_MIP_LOD` Observability

**Track ID:** `p2_stabilization_and_mip_lod_20261208`  
**Spec:** [spec.md](./spec.md)  
**Workflow Reference:** [conductor/workflow.md](../../workflow.md)

---

## Phase 1: Off-Main-Thread `PreparableReloadListener`, `index.txt`-First Warm Cache & Vulkan `Set 2` Stabilization (`FR-1`, `FR-2`, `FR-3`) [checkpoint: 54dbd44]
*Goal: Eliminate the 72–90s GLFW freeze, 6.72s warm-cache PNG decode spike, `UPDATE_AFTER_BIND` undefined-layout race, `2,048`-layer single-pool cliff, and 23-file Pass/Telemetry shotgun chain.*

- [x] Task: `PreparableReloadListener` Async Prewarm, Hash-Before-Decode Warm Hits, Blob Eviction & `enableStreamingTextureCompile` 73565b5
  - [x] Write failing unit tests in `voxelc-adapter` (`TierATextureCoordinatorTest`, `VoxelCOptionsTest`) verifying `index.txt` cache hits perform `0` `ImageIO.read` decodes, uploaded `.ktx2` `byte[]` artifacts are evicted from heap, `PreparableReloadListener.prepare` executes off `gameExecutor`, and `enableStreamingTextureCompile` + progress milestones work as specified
  - [x] Refactor `ClientLifecycleBus`, `TierATextureCoordinator`, `ResourcePackSpriteDecoder`, and `VoxelCOptions` to implement `PreparableReloadListener`, compressed-PNG-hash `index.txt` pre-check, bounded batch decode on cache misses only, post-upload `byte[]` eviction, and `enableStreamingTextureCompile`
- [x] Task: Vulkan `UPDATE_AFTER_BIND` Layout-Safe Growth, Multi-Pool `>2,048` Spill, `MUTABLE_FORMAT_BIT` & Uniform Waterfall Guards ff9ae04
  - [x] Write failing unit/contract tests in `voxelc-core` verifying `> 2,048`-layer allocations spill across `List<PoolState>` (`poolId 0 -> 1`), failed alpha rollback leaves zero `UNDEFINED` holes `< highWaterLayer`, descriptor updates never bind `VK_IMAGE_LAYOUT_UNDEFINED` views before barrier submission, `COLOR` pools request `VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT`, and `voxelc_api`-only pack shaders compile cleanly
  - [x] Implement deferred layout-safe `Set 2` descriptor swap + `DeferredCloseQueue` old-pool retirement, `List<PoolState>` multi-pool spill, `MUTABLE_FORMAT_BIT` on `COLOR` pools, `WaveActiveAllEqual(poolId)` guards on `material_eval.slang` anim/alpha taps, `voxelc_api.slang:23` header update, and `ArchitectureBoundaryGuardTest` pack-import guard
- [x] Task: `GpuPassId` ↔ `ComputePassId` Bijection & Dynamic `LiveGpuCheck` Catalog (`FR-3`) 308b166
  - [x] Write failing L1 bijection test verifying `ComputePassId` ↔ `GpuPassId.shaderPassNames` 100% coverage and non-brittle `ApiContractsTest` assertions
  - [x] Serve `GpuPassId` pass catalog from `voxelc-agent` `/api/shader-isa` & `/api/metrics` and update `tools/LiveGpuCheck.java` to validate dynamically against it
- [x] Task: Phase 1 Verification & Checkpoint (Refer to `conductor/workflow.md`) 54dbd44
  - [x] Run `./gradlew build` and `:voxelc-adapter:pmdBlockingClient` plus Phase 1 E2A verification

---

## Phase 2: Zero-Hot-VGPR `DebugViewMode.TEXTURE_MIP_LOD` & `VoxelCDebugCli xray` `LodProbe` (`FR-4`) [checkpoint: 2ff1232]
*Goal: Deliver material texture mip-level heatmap visualization (`F8` + `VoxelCDebugCli capture`) and quantitative per-pixel `xray` `lodProbe` diagnostics with 0 VGPR delta on hot shading passes.*

- [x] Task: `DebugViewMode.TEXTURE_MIP_LOD` (`id = 11`) Cold-Pass Shader & `xray` `LodProbe` 9aad184
  - [x] Write failing tests in `DebugViewModeTest`, `PixelXRayUvParityTest` / `PixelXRayLodProbeTest`, and `ShaderStaticMetricsReportTest` verifying `TEXTURE_MIP_LOD (id=11, dispatchesTranslucent=false)`, exact texel-derivative `0.5*log2(...)` mip math & band classification (`MAGNIFIED`, `MIP_0..N`, `EXHAUSTED_ALIASING`, `clipmapLod=-1`), `lodProbe` JSON serialization, and `0` VGPR increase on `BLIT_VOXEL`/`BLIT_GENERAL`/`RASTER_TRANSLUCENT`
  - [x] Implement `DebugViewMode.TEXTURE_MIP_LOD`, cold `debug_blit.slang` / `debug_shading.slang` mip heatmap + Tier-A/B pattern overlay, and `PixelXRayReport.LodProbe` + `PixelXRayJsonFormatter` + `PixelXRaySnapshot` `mipCount` plumbing
- [x] Task: Phase 2 Verification & Track E2E Checkpoint (Refer to `conductor/workflow.md`) 2ff1232
  - [x] Run live `runClientVvl` + `liveGpuCheck` + `java tools/VoxelCDebugCli.java capture --view TEXTURE_MIP_LOD` + `java tools/VoxelCDebugCli.java xray`, confirming `< 0.25 s` warm reload, `0` VVL errors, `LocalMem == 0 B`, `0` hot-pass VGPR delta, `./gradlew repoAtlas build gpuSmoke`, and 8-module `npx jscpd < 3%`

---

## Phase: Review Fixes
- [x] Task: Apply review suggestions 99c760d
