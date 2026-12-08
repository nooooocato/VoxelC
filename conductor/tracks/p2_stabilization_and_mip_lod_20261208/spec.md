# Specification — P2.1: Tier-A Reload/Vulkan Stabilization, Anti-Shotgun Pass Bijection & `TEXTURE_MIP_LOD` Observability

**Track ID:** `p2_stabilization_and_mip_lod_20261208`  
**Type:** Stabilization / Bugfix / Rendering-Domain Observability (`~1.5 Days`)  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-03]`, `[DEC-20261208-01]`, `[DEC-20261208-02]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Target Modules:** `voxelc-api`, `voxelc-core`, `voxelc-adapter`, `voxelc-agent`, `voxelc-debug-core`, `voxelc-debug-fabric`, `tools/LiveGpuCheck.java`

---

## 1. Overview & Motivation

Following the completion of `dual_tier_texture_contract_p0_20261204`, the post-P2 Architecture & Silicon Council (`[DEC-20261208-02]`) identified four live stabilization defects on `main`, one 23-file pass-telemetry shotgun chain, and the immediate need for zero-bloat Material Texture Mip LOD inspection ahead of `P3` (`world_streaming_lod_v4_20261203`):

1. **Main-Thread Reload Freeze (`72–90 s`) & Warm-Cache PNG Decode Spike (`6.72 s` / `~1.8 GB` 512x Heap)**: `ClientLifecycleBus` runs `TierATextureCoordinator` synchronously on Minecraft's `gameExecutor` (GLFW main thread), and `ResourcePackSpriteDecoder` decodes every PNG via `ImageIO.read` + `getRGB` *before* checking `PackTextureDiskCache` (`index.txt`), while `prewarmedArtifacts` retains `.ktx2` `byte[]` blobs in heap after VRAM upload.
2. **Vulkan `UPDATE_AFTER_BIND` Layout Race & Single-Pool `2,048`-Layer Cliff**: Stage-0 pool growth (`activeCmd == null`) updates `Set 2` `g_ColorArrays[poolId]` immediately with a `VK_IMAGE_LAYOUT_UNDEFINED` `VkImageView` while Frame `N-1` is still sampling `Set 2`; failed alpha allocation leaves unuploaded `UNDEFINED` layers `< highWaterLayer`; and `poolsByKey` caps each `(kind, W, H, vkFormat)` to a single `2,048`-layer pool (`63/64` pool slots unused).
3. **23-File Pass/Telemetry Shotgun-Edit Chain & SDK Header Guard**: Adding `TILE_CLASSIFY` touched 23 files due to hardcoded pass-name lists in `LiveGpuCheck.java` and missing L1 bijection assertions; `voxelc_api.slang` also needs an explicit `voxelc_api`-only compile contract fixture before Stage 3.
4. **Zero-Hot-VGPR Material Texture Mip LOD View & Agent X-Ray (`TEXTURE_MIP_LOD`)**: Analyzing KTX2 mip chains, Tier-A vs Tier-B coverage, and under/over-sampling requires a dedicated `DebugViewMode` (`F8` + `VoxelCDebugCli capture --view TEXTURE_MIP_LOD`) and quantitative `VoxelCDebugCli xray` fields (`lodProbe`) with **0 VGPR impact** on hot shading PSOs (`BLIT_VOXEL`, `BLIT_GENERAL`, `RASTER_TRANSLUCENT`).

---

## 2. Functional Requirements

### FR-1: Non-Blocking `PreparableReloadListener`, `index.txt`-First Warm Cache & Streaming Option (`voxelc-adapter`)
1. **Off-Main-Thread Reload (`PreparableReloadListener`)**:
   - Switch `ClientLifecycleBus` + `TierATextureCoordinator` reload registration from synchronous `ResourceManagerReloadListener` to `PreparableReloadListener` (`prepare` runs discovery, cache lookup, and bounded 3-thread low-priority `.ktx2` compilation on `backgroundExecutor` so `LoadingOverlay` renders smoothly at 60 FPS; `apply` atomically swaps prepared registry state on `gameExecutor`).
2. **Hash-Before-Decode Warm-Cache Fast Path & Heap Eviction**:
   - Hash compressed PNG stream bytes + compile rules to query `PackTextureDiskCache` (`index.txt`) **before** invoking `ImageIO.read` / `getRGB`. Decode raw RGBA pixels **strictly on cache misses inside worker batches** (keeping peak `512x` raw image heap `< 32 MB` and 100%-hit warm reload `< 0.2 s`).
   - Remove `.ktx2` `byte[]` payloads from `prewarmedArtifacts` immediately once promoted/uploaded into GPU `TierATextureArrayPoolManager` layers.
3. **Release Streaming Toggle & Progress Milestones**:
   - Expose `enableStreamingTextureCompile` in `VoxelCoptions.txt` (default `true`, `-Dvoxelc.texture.streaming` override, auto-appended on legacy config upgrade) wired to `TierATextureCoordinator.setStreamingCompilationEnabled(...)`.
   - Emit structured milestone progress logs (`[encoded/total] %, threads=N`) every 10% or 200 newly encoded sprites when `freshlyEncoded > 0`.

### FR-2: Vulkan `Set 2` Layout-Safe Pool Growth, Multi-Pool Spill (`>2,048` Layers) &GP104 Shader Polish (`voxelc-core`)
1. **Eliminate `UPDATE_AFTER_BIND` Undefined-Layout Race & Orphan Layer Hazard**:
   - Defer `vkUpdateDescriptorSets` for newly grown `TierATextureArrayPoolManager` array images until the active command buffer records the `UNDEFINED -> TRANSFER_DST_OPTIMAL` + old-layer copy + `SHADER_READ_ONLY_OPTIMAL` barrier (`VulkanSync2`), and ensure old `VkImage`/`VkImageView` retirement goes through the frame-ring `DeferredCloseQueue` so in-flight Frame `N-1` never samples `VK_IMAGE_LAYOUT_UNDEFINED` or freed handles.
   - Ensure `releaseLayers` rollback on failed companion alpha allocation never leaves an uninitialized `UNDEFINED` layer below `highWaterLayer` during subsequent `recordCopyArrayLayers` transitions.
2. **Multi-Pool Spill Past `2,048` Layers & `MUTABLE_FORMAT_BIT`**:
   - Change `TierATextureArrayPoolManager` `poolsByKey` from single `PoolState` to `List<PoolState>`, spilling to a new `poolId` (`0..63`) when an existing pool reaches `maxLayersPerPool` (`2,048`).
   - Set `VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT` on `PoolKind.COLOR` array image creation (`LiveTierAVulkanOps`) to reserve zero-copy dual `UNORM`/`SRGB` image views for Stage 3 (keep `ALPHA` and future linear PBR pools strictly non-sRGB/non-mutable).
3. **GP104 Uniform Waterfall Guard & `voxelc_api.slang` Boundary**:
   - Wrap the second `.mcmeta` animation frame tap and alpha fallback in `material_eval.slang` with the same `WaveActiveAllEqual(poolId)` uniform fast path used by primary taps.
   - Update `voxelc_api.slang` header comment (`g_AlphaArrays = 2`, explicit note that Tier-A material sampling becomes public via `Stage 3 CanvasSurface` / `voxelcSampleMaterial`), add an L1 compile fixture compiling a dummy pack `.slang` importing **only** `voxelc_api`, and add an `ArchitectureBoundaryGuardTest` rule forbidding pack shaders from importing `common.*` directly.

### FR-3: Eliminate 23-File Pass/Telemetry Shotgun Chain (`voxelc-api`, `voxelc-core`, `voxelc-agent`, `tools`)
1. Serve the canonical pass catalog directly from `GpuPassId.values()` (`shaderPassNames`) in Agent `/api/shader-isa` and `/api/metrics`, updating `tools/LiveGpuCheck.java` to validate against the served catalog rather than maintaining a duplicate hardcoded pass-name list.
2. Add an L1 contract bijection test asserting `ComputePassId.shaderPassName ∈ ⋃ GpuPassId.shaderPassNames` (and zero orphan `GpuPassId` shader pass names) plus non- brittle enum assertions in `ApiContractsTest`.

### FR-4: Zero-Hot-VGPR `DebugViewMode.TEXTURE_MIP_LOD` & `VoxelCDebugCli xray` `LodProbe`
1. **Cold-Pass `DebugViewMode.TEXTURE_MIP_LOD` (`id = 11`)**:
   - Append `TEXTURE_MIP_LOD` (`id = 11`, placed immediately before `WHITE_AO` so `F8` ordinal cycling stays natural; `writesDepth = false`, `dispatchesTranslucent = false`) in `DebugViewMode.java` and `DEBUG_MODE_TEXTURE_MIP_LOD = 11u` in `config.slang`.
   - **Strict Zero-Hot-VGPR Rule**: Do **NOT** modify `blit_voxel.slang`, `blit_general.slang`, or `raster_translucent.slang` (and do not add `TEXTURE_MIP_LOD` to `evalGeneralQuadDebugColor` used by translucent). Implement solely inside cold `debug_blit.slang` / `common/debug_shading.slang` (`ptxas <= 76`, `0/0` spills).
   - Compute isotropic upper-bound texel mip LOD from `debug_blit.slang`'s existing `solveScreenToPlaneUv` screen derivatives (`dUvDx`, `dUvDy`) scaled by texture dimensions (`GetDimensions` on `g_ColorArrays[poolId]` for Tier A, `uBlockAtlas` for Tier B): `lod = 0.5 * log2(max(dot(dTx, dTx), dot(dTy, dTy)))`.
   - Heatmap encoding: `lod < 0` = Blue (magnification); `0 <= lod <= mipCount - 1` = discrete/smooth Green→Yellow per-mip bands; `lod > mipCount - 1` = Red warning (mip chain exhausted / aliasing risk); subtle 2×2 pixel checker (`Tier A`) vs diagonal stripe (`Tier B`) pattern overlay.
   - Verify `java tools/VoxelCDebugCli.java capture --view TEXTURE_MIP_LOD` works out-of-the-box via `ClientDebugViewExporter`.
2. **Agent CLI `xray` Quantitative `LodProbe`**:
   - Add a nested `LodProbe` record component to `PixelXRayReport` (serialized by `PixelXRayJsonFormatter` into `VoxelCDebugCli xray` JSON): `computedMipLod`, `mipCount`, `texelWidth`, `texelHeight`, `mipBand` (`MAGNIFIED` / `MIP_0..N` / `EXHAUSTED_ALIASING`), and reserved `clipmapLod` (`-1` until `P3` lights up `Clipmap LOD 0..5`).
   - Add an L1/L0 CPU↔GPU Mip LOD parity unit test modeled on `PixelXRayUvParityTest`.

---

## 3. Acceptance Criteria

1. **Reload UX & Heap**: Warm resource-pack reload (`100%` `.ktx2` disk cache hit on `1,755` sprites) completes in **`< 0.25 s`** (`0` `ImageIO.read` calls on hits), `LoadingOverlay` never freezes the GLFW window during cold encode, `prewarmedArtifacts` retains `0 B` of uploaded `.ktx2` blobs, and `enableStreamingTextureCompile:false` works cleanly.
2. **Vulkan & Silicon Safety**: Live `runClientVvl` during Stage-0 pool growth and multi-pool spill (`> 2,048` layers test) produces **`0` VVL errors/warnings**; `/api/shader-isa` confirms all 17 compute passes stay at **`LocalMem == 0 B`**, **`Spill == 0`**, and hot passes (`BLIT_VOXEL = 53`, `BLIT_GENERAL = 48`, `RASTER_TRANSLUCENT = 64`) have **`0` VGPR increase** (`DEBUG_BLIT` `0/0` spills, `ptxas <= 76`).
3. **Observability & Anti-Shotgun**: `F8` and `java tools/VoxelCDebugCli.java capture --view TEXTURE_MIP_LOD` render clear Tier-A/B mip heatmaps; `java tools/VoxelCDebugCli.java xray --x <cx> --y <cy>` emits `lodProbe` matching GPU mip math; `GpuPassId`↔`ComputePassId` bijection test and `voxelc_api`-only compile fixture pass under `./gradlew build gpuSmoke` and `npx jscpd < 3%`.
