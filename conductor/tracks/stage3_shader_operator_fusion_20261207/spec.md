# Specification: Stage 3 — Composable Slang Shader Operators, RenderGraph Pass Fusion Planner, and Two-Stage Hardware-Adaptive Schedule Calibration

**Track ID:** `stage3_shader_operator_fusion_20261207`  
**Track Type:** Feature (Computational Shader Architecture & Hardware-Adaptive Optimization)  
**Prerequisite Baseline:** `agent_closed_loop_debug_harness_20261206` (Cold-path pass inspection, `.voxelc-repro`, Visual Diff Oracle), `stage1_tile_dispatch_and_blit_opt_20261206` (`8x8` `TILE_CLASSIFY` indirect queues, direct ray-plane solver, `IMR_SSBO_MODERN_FP16`), and `stage2_temporal_substrate_and_light_cache_20261206` (Declarative `prev_` Ping-Pong history, `uLightHistory`, `uTemporal`)  
**Priority:** Priority 3 — Executes immediately after `stage2_temporal_substrate_and_light_cache_20261206` and ahead of `dual_tier_texture_contract_p0_20261204` (Phase 3/4) and `world_streaming_lod_v4_20261203`

## 1. Overview
This track upgrades VoxelC's shading and post-processing pipeline from static hand-split/hand-fused compute passes to a **three-layer computational shader compilation and scheduling architecture** unifying engine-built-in shading ("Pack 0") and external Shader Packs:

1. **Typed Slang Operator Modules & Thin Glue Entry-Point Synthesis (`voxelc-shader-compiler` & `voxelc-core`)**: Author modular, side-effect-free Slang operators (`ISurfaceOperator`, `IShadingOperator`, `IPostOperator`) exchanging typed register structs (`VoxelSurfacePayload`, `GeneralSurfacePayload`, `LitSurfacePayload`, `PostColorPayload`) backed by standard G-Buffer / `colortex` codecs and optional Shader Pack `IPayloadCodec<T>` extensions. Synthesize human-readable ~25-line Slang glue entry points via `VirtualShaderOverlay` with exact pruned Set 1 `DescriptorPlan` bindings, delegating cross-operator field pruning and live-range compression to Slang's SSA inliner and Dead-Code Elimination.
2. **Dual-Track Engine + Shader Pack Operator SDK (`voxelc-api` & `api/voxelc_api.slang`)**: Refactor VoxelC's built-in `SHADED` pipeline into canonical **Pack 0** operators (strictly obeying Core Law #5: Zero Architectural Bonsai) while exposing `ShaderOperatorDescriptor` to external Shader Packs alongside the preserved raw `ShaderPackHookDescriptor` compute escape hatch for neighborhood/spatial/LDS algorithms (e.g., SSAO, Bloom downsample, blur).
3. **Domain-Scoped `RenderGraph` Pass Fusion & Transient VRAM Elision**: Fuse contiguous operators strictly within the two highest-ROI pointwise domains — **Tile-Classified `8x8` Indirect Shading** (`voxelShadeTiles`, `generalShadeTiles`, `skyCloudTiles` across `GBUFFER_RESOLVE` → `DEFERRED_LIGHTING`) and **Same-Resolution `FullScreen8x8` `POST_PROCESS` Chains** — treating spatial/neighborhood/multi-resolution passes as hard materialization boundaries and reclaiming elided G-Buffer / `custom_colortex` VRAM (`~88 B/px` bandwidth + hundreds of MBs at 4K) via `VmaGraphResourceAllocator` and `DeferredCloseQueue`.
4. **Two-Stage Hardware-Adaptive Decision Funnel (`DriverIsaMetrics` Gate + Steady-State Gray-Zone A/B Cache)**: Filter candidate fused PSOs at compile time using live `VK_KHR_pipeline_executable_properties` (`DriverIsaMetrics` + `GpuOccupancyModel`, with static SPIR-V cost fallback on `UNMODELED` drivers) to hard-reject any register spill or severe occupancy cliff and immediately lock lightweight fusions (`<= 64` VGPRs); for ambiguous "Gray-Zone" candidates (trading Occupancy in the ~`68..112` VGPR band against heavy G-Buffer round-trips), run a zero-stutter steady-state interleaved GPU Timestamp A/B calibration and persist the winning schedule per `(gpuIdentity, driverVersion, graphDigest, resolutionTier)`.
5. **Cold-Path On-Demand Unfusing & Fusion Topology Telemetry**: Provide `OperatorFusionPolicy` (`AUTO`, `FORCE_SPLIT`, `FORCE_FUSE_SAFE`), automatically unfuse to `FORCE_SPLIT` on cold-path `F8` G-Buffer debug views or P0 `STAGE_STRIP` / operator-boundary captures, and visualize the active fusion DAG, elided `Bytes/px`, ISA metrics, and Gray-Zone A/B deltas in Web Inspector (`/api/gpu-profile`).

## 2. Functional Requirements

### FR-1: Typed Slang Operator Contracts, Payload Codecs & Glue Synthesis
- **Public & Internal Descriptors (`voxelc-api`)**:
  - Preserve `ShaderPackHookDescriptor` unchanged as the raw compute pass escape hatch for spatial/neighborhood/LDS passes.
  - Add pure JDK 25 `ShaderOperatorDescriptor` (`operatorId`, `OperatorDomain` [`TILE_VOXEL_SHADE`, `TILE_GENERAL_SHADE`, `TILE_SKY_CLOUD`, `FULLSCREEN_POST`], `RenderStageId`, `HookPoint`, `priority`, `slangModule`, `operatorStructName`, `inputPayloadId`, `outputPayloadId`, `payloadCodecModule`, `reads`, `writes`), `OperatorFusionPolicy` (`AUTO`, `FORCE_SPLIT`, `FORCE_FUSE_SAFE`), and `FusionScheduleReport`.
- **Standard Payloads & Extensible `IPayloadCodec<T>` (`shaders/operators/payloads.slang` & `api/voxelc_api.slang`)**:
  - Provide built-in payloads (`VoxelSurfacePayload`, `GeneralSurfacePayload`, `LitSurfacePayload`, `PostColorPayload`) paired with engine-provided `IPayloadCodec<T>` implementations (`StandardGBufferCodec` using `Oct16` normals + albedo + light + material, and `StandardColortexCodec`).
  - Allow advanced Shader Packs to define custom inter-operator structs by implementing `IPayloadCodec<CustomT>` mapping fields to declared `custom_colortex0..7` slots.
  - **Native Register Precision in Fused Mode**: When operators are fused, pass payload structs directly in registers at native `float` / `PrecisionFastHalf` precision without inserting artificial `pack -> unpack` quantization instructions; validate `Fused` vs `Split` visual parity within bounded quantization tolerance (`PSNR >= 45 dB`, `0` NaN/Inf).
- **Deterministic Glue Entry-Point Synthesis & Transitive Caching (`voxelc-core` & `voxelc-shader-compiler`)**:
  - Implement `SlangOperatorGlueGenerator` emitting clean, human-readable (~20–35 lines) Slang entry-point modules via `VirtualShaderOverlay`:
    - Declare *only* the union of Set 1 / Set 2 bindings referenced by the fused operator slice + boundary codec (100% compliance with `ShaderDescriptorBindingParityTest`, zero dead bindings).
    - Emit domain dispatch prologues (`voxelShadeTiles` / `generalShadeTiles` / `skyCloudTiles` indirect `8x8` tile lookup from Stage 1, or `FullScreen8x8` bounds check).
    - Chain `Op_0 -> Op_1 -> ... -> Op_k` by value so Slang's SSA inliner + DCE eliminates unconsumed struct fields and shortens live VGPR ranges.
  - Ensure `RefuxSlangBackend` / `ShaderCacheKey` incorporates transitive SHA-256 digests of all imported operator and codec modules plus generated glue source.

### FR-2: Pack-0 Built-In Operator Refactoring & Domain-Scoped `RenderGraph` Fusion Planner
- **Pack-0 Built-In Shading Refactoring (Core Law #5 Compliance)**:
  - Refactor VoxelC's built-in `SHADED` passes (`blit_voxel`, `blit_general`, and built-in color-resolve/post stages) into canonical Pack-0 Slang operators (`VoxelSurfaceResolveOp`, `GeneralSurfaceResolveOp`, `TemporalSmoothLightOp`, `VanillaDirectionalFogOp`) executed through the exact same `OperatorFusionPlanner` + glue pipeline as external Shader Packs (zero dual-track legacy monoliths).
  - **Strict Stage-1 / Stage-2 / Stage-4 Forward-Compatibility Preservation**:
    - Preserve Stage-1's direct axis-aligned ray-plane solver, `UNIFORM_VOXEL_PRIM` `visBuffer`-skip fast path, `float(1u << getSectionLod(meta))` (`world_streaming_lod_v4` Handoff #1) scaling, and footprint-adaptive light LOD.
    - Preserve Stage-2's `uPrevLightHistory` (`4B/px`) bilateral reuse and strict `common/v2_types.slang` `PrimId` helper delegation (`world_streaming_lod_v4` Handoff #2: zero hardcoded `0x3FFFu` / `>> 16u` shifts).
- **Domain-Scoped `RenderGraph` Fusion Boundary Rules (`OperatorFusionPlanner`)**:
  - **Supported Fusion Domains (V1)**:
    1. **Tile-Classified Indirect Shading Domain**: Contiguous operators sharing the same `8x8` indirect tile worklist (`TILE_VOXEL_SHADE`, `TILE_GENERAL_SHADE`, or `TILE_SKY_CLOUD`) across `GBUFFER_RESOLVE` and `DEFERRED_LIGHTING`.
    2. **Same-Resolution Full-Screen Post Domain**: Contiguous `FULLSCREEN_POST` (`FullScreen8x8`) pointwise operators in `POST_PROCESS`.
  - **Hard Materialization Boundaries**: Geometry/Binning/Larrabee VBuffer stages remain specialized hand-tuned passes outside operator fusion. Any raw `ShaderPackHookDescriptor` pass, spatial/neighborhood `SAMPLER` read of a predecessor's output, resolution change, LDS halo pass, or `"prev_<name>"` cross-frame history producer/consumer boundary forces intermediate texture materialization at that edge.
- **Transient VRAM & Sync2 Barrier Elision**:
  - When a boundary between `Op_i` and `Op_{i+1}` is fused and no external pass reads the intermediate payload target, omit the intermediate `g_GBuffer*` / `custom_colortex*` from `CompiledRenderGraph.liveResources()` and elide intermediate `VulkanSync2` barriers; wire `VmaGraphResourceAllocator` + `RenderResourceRegistry` (`DeferredCloseQueue` 3-frame retirement) so elided targets consume `0 B` VRAM once the schedule locks.

### FR-3: Two-Stage Hardware-Adaptive Cost Model & Persistent Calibration Cache
- **Stage 1 — Compile-Time ISA Hard Gate (`DriverIsaMetrics` + `GpuOccupancyModel`)**:
  - Greedily form maximal candidate fusion groups per domain, compile candidate PSOs, and inspect `DriverIsaMetrics` + `GpuOccupancyModel`:
    - **Immediate Split**: Reject a fused candidate and split at the highest-register boundary if `explicitSpillBytes > 0`, `spillInstructionCount > 0`, local/scratch memory exceeds architecture allowance (`DriverIsaMetrics`), AMD `sgprs > sgprArchCap`, or decoded Occupancy falls below the architecture's bandwidth-adjusted floor. On `UNMODELED` drivers without `VK_KHR_pipeline_executable_properties`, fall back to `SpirvInspector` static instruction/branch/live-value heuristics.
    - **Immediate Lock (`Fused`)**: Lock `Fused` with zero runtime benchmarking when a candidate passes with `0` spills and stays within the no-penalty register tier (`vgprs <= 64`, covering Pack-0 default `SHADED` on desktop GPUs and lightweight `POST_PROCESS` chains).
- **Stage 2 — Steady-State Gray-Zone GPU Timestamp A/B Calibration**:
  - When a candidate clears the `0`-spill gate but lands in the **Gray Zone** (e.g., `vgprs > 64` or `>= 1` occupancy-step drop vs split passes while saving `>= 16 B/px` VRAM traffic), check `FusionScheduleCache` (`(gpuIdentity, driverVersion, compilerVersionTag, fusionGroupDigest, resolutionTier)`).
  - On cache miss under `OperatorFusionPolicy.AUTO`: keep both `Fused` and `Split` PSOs + transient buffers alive briefly after `SteadyFrameCoordinator` / steady world rendering begins, alternate `N` steady frames (`default N = 8`, trimmed median of GPU Pass Timestamps for the subgraph including `Split` barrier cost), lock the faster variant, write `FusionScheduleCache` to disk, and retire unused PSOs and elided intermediate textures via 3-frame `DeferredCloseQueue`.

### FR-4: Cold-Path On-Demand Unfusing & Web Inspector Telemetry
- **Cold-Path Debug & Inspection Unfusing**:
  - Support `OperatorFusionPolicy` (`AUTO` default, `FORCE_SPLIT`, `FORCE_FUSE_SAFE` [fuses everything passing the `0`-spill ISA hard gate]) in config, `ControlHostBridge`, and `/api/config`.
  - Automatically override active execution to `FORCE_SPLIT` (lazily allocating intermediate G-Buffer / `colortex` targets via `VmaGraphResourceAllocator`) whenever an `F8` debug view requires intermediate G-Buffer inspection or P0's `PassBoundaryCaptureHook` / `VoxelCDebugCli` requests intermediate operator capture or `Fused vs Split` parity diffing; return seamlessly to `AUTO` once inspection ends.
- **Fusion Topology & Cost Telemetry (`voxelc-agent`)**:
  - Extend `/api/gpu-profile` and the Web Inspector UI with a **Shader Operator Fusion & Schedule** panel showing each fusion group, constituent operators, decision reason (`ISA_FAST_LOCK`, `ISA_SPILL_REJECT`, `GRAY_ZONE_AB_WIN_FUSED`, `GRAY_ZONE_AB_WIN_SPLIT`, `FORCED_POLICY`, `DEBUG_UNFUSED`), saved `Bytes/px` & VRAM bytes, `Fused` vs `Split` VGPR/Occupancy, and calibrated GPU `ms` delta.

## 3. Non-Functional Requirements & Guardrails
- Strict module isolation across all Gradle modules (`AGENTS.md` & `ArchitectureBoundaryGuardTest`), zero per-frame heap allocations (`ThreadMXBean` `0 B` in steady locked execution), all `shaders/common/*.slang` and `shaders/operators/*.slang` `< 600` lines, and repo-wide `npx jscpd < 3%`.
- Zero performance or VGPR regression on Pack-0 built-in `SHADED` (`BLIT_VOXEL` fused Pack-0 PSO maintains `0/0` register spills, `ptxas <= 76`, and `/api/shader-isa <= 64` VGPR target).
- Zero loading-screen stutter during Gray-Zone calibration (strictly asynchronous/steady-frame interleaved timestamps) and `0` Vulkan Validation Layer errors across `AUTO` <-> `FORCE_SPLIT` transitions and `DeferredCloseQueue` resource retirement.

## 4. Acceptance Criteria
1. Pack-0 built-in `SHADED` executes entirely via composed Slang operators (`VoxelSurfaceResolveOp`, `GeneralSurfaceResolveOp`, `TemporalSmoothLightOp`, `VanillaDirectionalFogOp`), fusing into single-pass `blit_voxel` / `blit_general` PSOs on desktop GPUs with `0/0` spills, `ptxas <= 76`, and `<= 64` live VGPRs while preserving Stage-1 `getSectionLod(meta)` scaling and Stage-2 `uPrevLightHistory` reuse + `v2_types.slang` `PrimId` helper discipline.
2. External multi-operator test Shader Pack (`Surface -> CustomPbrLighting -> SpatialBloomBoundary -> Exposure -> Tonemap -> Vignette`) automatically fuses `Surface + CustomPbrLighting` (eliding `88 B/px` G-Buffer allocation when ISA-safe), materializes cleanly across `SpatialBloomBoundary`, and fuses `Exposure + Tonemap + Vignette` into 1 `POST_PROCESS` pass with `0` dead descriptor bindings.
3. Injecting synthetic high-VGPR/spill pressure or `DriverIsaMetrics` fixtures deterministically triggers `ISA_SPILL_REJECT` split fallback; Gray-Zone candidates calibrate via steady-state GPU timestamps, persist to `FusionScheduleCache`, and release elided transient textures via 3-frame `DeferredCloseQueue` (`0` VMA leaks, `0` VVL errors).
4. Switching to `F8` intermediate debug views or triggering P0 operator-boundary capture / `VoxelCDebugCli` parity check automatically unfuses to `FORCE_SPLIT`, produces `PSNR >= 45 dB` visual equivalence against `Fused` on `.voxelc-repro` scenes, and restores `AUTO` cleanly.
5. `./gradlew repoAtlas`, `./gradlew build`, `ShaderStaticMetricsReportTest`, `npx jscpd < 3%`, `./gradlew gpuSmoke`, and live `./gradlew :voxelc-adapter:runClientVvl` + `./gradlew liveGpuCheck` pass cleanly.

## 5. Out of Scope
- Operator fusion across Geometry Setup, Tile Binning, Larrabee Visibility Buffer rasterization, or Two-Phase Hi-Z passes.
- Epilogue fusion into multi-resolution, `groupshared` LDS halo, or neighborhood-convolution passes (kept as explicit materialization boundaries in V1; extensible via `OperatorDomain` if proven worthwhile by future telemetry).
- Persistent megakernels or `VK_AMDX_shader_enqueue` / Work Graphs cross-domain fusion.
