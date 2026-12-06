# Specification: Stage 3 — Composable Slang Shader Operators, Deterministic Binary-Cut Pass Fusion, and `GpuProfileRegistry` ISA Gating

**Track ID:** `stage3_shader_operator_fusion_20261207`  
**Track Type:** Feature (Computational Shader Architecture & Deterministic Hardware-Adaptive Fusion)  
**Prerequisite Baseline:** `agent_closed_loop_debug_harness_20261206` (Cold-path pass inspection, `.voxelc-repro`, Visual Diff Oracle), `stage1_tile_dispatch_and_blit_opt_20261206` (`8x8` `TILE_CLASSIFY` indirect queues, direct ray-plane solver, `IMR_SSBO_MODERN_FP16`), and `stage2_temporal_substrate_and_light_cache_20261206` (Declarative `prev_` Ping-Pong history, `uLightHistory`, `uTemporal`)  
**Priority:** Priority 3 — Executes immediately after `stage2_temporal_substrate_and_light_cache_20261206` and ahead of `dual_tier_texture_contract_p0_20261204` (Phase 3/4) and `world_streaming_lod_v4_20261203`

## 1. Overview
This track upgrades VoxelC's shading and post-processing pipeline to a **composable Slang operator architecture with strictly bounded, zero-noise compile-time fusion**, unifying engine-built-in shading ("Pack 0") and external Shader Packs while preserving 100% CI testability and strict orthogonality to VoxelC's existing hardware auto-tuning system (`AdaptiveParameterSolver`, `GpuProfileRegistry`, `BackendProfile`, `SpecializationConstants`):

1. **Typed Slang Operator Modules & Thin Glue Entry-Point Synthesis (`voxelc-shader-compiler` & `voxelc-core`)**: Author modular, side-effect-free Slang operators (`ISurfaceOperator`, `IShadingOperator`, `IPostOperator`) exchanging typed register structs (`VoxelSurfacePayload`, `GeneralSurfacePayload`, `LitSurfacePayload`, `PostColorPayload`) backed by standard G-Buffer / `colortex` codecs and optional Shader Pack `IPayloadCodec<T>` extensions. Synthesize human-readable ~25-line Slang glue entry points via `VirtualShaderOverlay` with exact pruned Set 1 `DescriptorPlan` bindings, delegating cross-operator field pruning and live-range compression to Slang's SSA inliner and Dead-Code Elimination.
2. **Zero Combinatorial Explosion via Canonical Bounded Topologies (Only 2 Shading Tiers + 1 Unconditional Post Tier)**:
   - **`POST_PROCESS` Same-Resolution Pointwise Chains (`FullScreen8x8`)**: Contiguous pointwise post-processing operators (`float4 -> float4`, typically `30–48` VGPRs) are **unconditionally fused at compile time** into a single compute pass (`1` canonical topology — never dynamically split unless forced by a spatial boundary or `FORCE_SPLIT`).
   - **Tile-Classified Indirect Shading (`GBUFFER_RESOLVE` → `DEFERRED_LIGHTING` on Stage 1's `8x8` worklists)**: Collapse arbitrary $2^{K-1}$ cut-point search to **1 single canonical cut point**, yielding **exactly 2 global topologies** (100% exhaustively testable in CI):
     - **`DIRECT_FUSED`**: Evaluates Surface + Material + Lighting + Fog in registers on active `8x8` tiles with `0` G-Buffer VRAM allocation/bandwidth (`~88 B/px` saved; Pack 0 default `SHADED` always resolves here).
     - **`SPLIT_GBUFFER`**: Cuts cleanly at the canonical G-Buffer / `IPayloadCodec<T>` boundary when a heavy Shader Pack lighting operator triggers register spills or exceeds the architecture's register ceiling, or when a spatial/neighborhood pass sits between Surface and Lighting.
3. **Zero-Noise Compile-Time ISA Gating Integrated into `GpuProfileRegistry` (No Runtime A/B Graph Swapping)**:
   - Align with `AdaptiveParameterSolver`'s golden rule (*"zero frame-time feedback noise"*): eliminate runtime online multi-frame A/B graph swapping and schedule caches.
   - Extend `GpuProfileRegistry`'s cascaded JSON profiles (`default -> tier -> vendor -> arch`) with architecture-calibrated fusion thresholds (`maxFusedShadingVgprs`, `minFusedOccupancyPercent`), calibrated offline using P0's fixed 5-station testbench.
   - At shader-pack load / `F9` reload time, inspect the compiled `DIRECT_FUSED` PSO once via deterministic `DriverIsaMetrics` + `GpuOccupancyModel` (with `SpirvInspector` static fallback on `UNMODELED` drivers) to lock either `DIRECT_FUSED` or `SPLIT_GBUFFER` from Frame 0 onward.
4. **Strict Unidirectional 4-Level Auto-Tuning Cascade & Stable Stage Attribution**:
   - **Level 1 (Init)**: `CapabilityEvaluator` + `GpuProfileRegistry` locks the single `BackendProfile` (`FP16`/`FP32`, `VisBuffer` strategy).
   - **Level 2 (Shader Load / `F9`)**: Under that locked `BackendProfile`, `OperatorFusionPlanner` makes its one-shot binary decision (`DIRECT_FUSED` vs `SPLIT_GBUFFER`) and elides unused G-Buffer VRAM via `VmaGraphResourceAllocator` + `DeferredCloseQueue`.
   - **Level 3 (Resize / Per-Frame)**: `AdaptiveParameterSolver` solves `microMaxPixels`, `microCutoutMaxPixels`, and `heavyTileChunkQuads` purely into `FrameUniforms` (isolated upstream of `VisBuffer`; zero shader recompilation or graph topology mutation).
   - **Level 4 (Telemetry)**: GPU Pass Timestamps anchor on stable stage-level rollups (`SHADING_RESOLVE`, `POST_PROCESS`) regardless of whether shading runs `DIRECT_FUSED` or `SPLIT_GBUFFER`.
5. **Cold-Path On-Demand Unfusing & Web Inspector Transparency**: Provide `OperatorFusionPolicy` (`AUTO`, `FORCE_SPLIT`, `FORCE_FUSE_SAFE`), automatically unfuse to `FORCE_SPLIT` during cold-path `F8` G-Buffer inspection or P0 `STAGE_STRIP` / parity captures, and expose the active topology, ISA verdict, and saved `Bytes/px` in `/api/gpu-profile`.

## 2. Functional Requirements

### FR-1: Typed Slang Operator Contracts, Payload Codecs & Thin Glue Synthesis
- **Public & Internal Descriptors (`voxelc-api`)**:
  - Preserve `ShaderPackHookDescriptor` unchanged as the raw compute pass escape hatch for spatial/neighborhood/LDS/multi-resolution passes (e.g., SSAO, Bloom downsample, blur).
  - Add pure JDK 25 `ShaderOperatorDescriptor` (`operatorId`, `OperatorDomain` [`TILE_VOXEL_SHADE`, `TILE_GENERAL_SHADE`, `TILE_SKY_CLOUD`, `FULLSCREEN_POST`], `RenderStageId`, `HookPoint`, `priority`, `slangModule`, `operatorStructName`, `inputPayloadId`, `outputPayloadId`, `payloadCodecModule`, `reads`, `writes`), `OperatorFusionPolicy` (`AUTO`, `FORCE_SPLIT`, `FORCE_FUSE_SAFE`), `ShadingFusionTopology` (`DIRECT_FUSED`, `SPLIT_GBUFFER`), and `FusionScheduleReport`.
- **Standard Payloads & Extensible `IPayloadCodec<T>` (`shaders/operators/` & `api/voxelc_api.slang`)**:
  - Provide built-in payloads (`VoxelSurfacePayload`, `GeneralSurfacePayload`, `LitSurfacePayload`, `PostColorPayload`) with engine-supplied `IPayloadCodec<T>` codecs (`StandardGBufferCodec` using `Oct16` normals + albedo + light + material, and `StandardColortexCodec`).
  - Allow advanced Shader Packs to define custom inter-operator structs by implementing `IPayloadCodec<CustomT>` mapping fields to declared `custom_colortex0..7` slots.
  - **Native Register Precision in Fused Mode**: Pass structs directly in VGPRs at native `float` / `PrecisionFastHalf` precision under `DIRECT_FUSED` / fused `POST_PROCESS` without artificial `pack -> unpack` quantization overhead; verify `DIRECT_FUSED` vs `SPLIT_GBUFFER` visual parity within bounded quantization tolerance (`PSNR >= 45 dB`, `0` NaN/Inf).
- **Deterministic Glue Synthesis & Transitive Cache Digest (`voxelc-core` & `voxelc-shader-compiler`)**:
  - Implement `SlangOperatorGlueGenerator` emitting clean, human-readable (~20–35 lines) Slang entry points via `VirtualShaderOverlay` with exact pruned Set 1 / Set 2 `DescriptorPlan` bindings (`0` dead bindings, passing `ShaderDescriptorBindingParityTest`), Stage-1 indirect `8x8` tile or `FullScreen8x8` prologues, and sequential struct chaining for Slang SSA inlining & DCE.
  - Guarantee `RefuxSlangBackend` / `ShaderCacheKey` folds transitive SHA-256 digests of all imported operator and codec modules plus generated glue source.

### FR-2: Pack-0 Built-In Operator Refactoring & Canonical Bounded `RenderGraph` Fusion
- **Pack-0 Built-In Shading Refactoring (Core Law #5: Zero Architectural Bonsai)**:
  - Refactor VoxelC's built-in `SHADED` passes (`blit_voxel`, `blit_general`, and built-in color-resolve/post hooks) into canonical Pack-0 Slang operators (`VoxelSurfaceResolveOp`, `GeneralSurfaceResolveOp`, `TemporalSmoothLightOp`, `VanillaDirectionalFogOp`) executing through the exact same operator glue pipeline as external Shader Packs (retiring monolithic legacy bodies).
  - **Strict Stage-1 / Stage-2 / Stage-4 Forward-Compatibility Preservation**:
    - Preserve Stage-1's direct axis-aligned ray-plane solver, `UNIFORM_VOXEL_PRIM` `visBuffer`-skip fast path, `float(1u << getSectionLod(meta))` (`world_streaming_lod_v4` Handoff #1) scaling, and footprint-adaptive light LOD.
    - Preserve Stage-2's `uPrevLightHistory` (`4B/px`) bilateral reuse and strict `common/v2_types.slang` `PrimId` helper delegation (`world_streaming_lod_v4` Handoff #2: zero hardcoded `0x3FFFu` / `>> 16u` shifts).
- **Canonical Fusion Rules (`OperatorFusionPlanner`)**:
  - **Geometry / Visibility Half (`QUAD_SETUP*`, `TILE_PREFIX_SUM`, `TILE_SCATTER`, `RASTER_LARRABEE*`, `HIZ_BUILD`, `TILE_CLASSIFY`)**: Remains specialized hand-tuned passes outside operator fusion, completely isolated from shading fusion by `VisBuffer`.
  - **`POST_PROCESS` Domain (`FULLSCREEN_POST`)**: Unconditionally fuse every contiguous run of same-resolution pointwise `FULLSCREEN_POST` operators into 1 pass; split strictly at raw `ShaderPackHookDescriptor` spatial/LDS/downsampling boundaries or `"prev_<name>"` cross-frame history edges.
  - **Tile Shading Domain (`TILE_VOXEL_SHADE` / `TILE_GENERAL_SHADE` / `TILE_SKY_CLOUD`)**: Support strictly **2 canonical topologies** across `GBUFFER_RESOLVE` → `DEFERRED_LIGHTING`: `DIRECT_FUSED` (1 pass per active tile queue, `0` G-Buffer VRAM) vs `SPLIT_GBUFFER` (2 passes split at the single canonical G-Buffer boundary). Any intervening spatial/neighborhood `ShaderPackHookDescriptor` or `"prev_gbuffer_*"` history read forces `SPLIT_GBUFFER` statically.
- **Transient VRAM & `VulkanSync2` Barrier Elision**:
  - Under `DIRECT_FUSED` (and inside fused `POST_PROCESS` runs), omit elided `g_GBuffer*` / intermediate `custom_colortex*` targets from `CompiledRenderGraph.liveResources()`, elide intermediate `VulkanSync2` barriers, and ensure `VmaGraphResourceAllocator` + `RenderResourceRegistry` (`DeferredCloseQueue` 3-frame retirement) allocate `0 B` VRAM for elided targets.

### FR-3: Deterministic `GpuProfileRegistry` + `DriverIsaMetrics` Compile-Time Gating
- **`GpuProfileRegistry` Fusion Thresholds (`/gpu_profiles/*.json`)**:
  - Add cascaded architecture fields `maxFusedShadingVgprs` (e.g., `64` on Pascal `sm_61` / tight-register GPUs, `96` on Ampere/Ada/Blackwell & RDNA2–4, `80` on Intel Xe/TBDR) and `minFusedOccupancyPercent` (e.g., `25%` discrete IMR, `33%` iGPU/TBDR) to `GpuProfileRegistry.GpuProfile`.
- **One-Shot Load-Time Decision (`DeterministicIsaFusionGate`)**:
  - At shader load / `F9` reload (strictly after `BackendProfile` is locked):
    - Compile candidate `DIRECT_FUSED` PSO and inspect live `DriverIsaMetrics` + `GpuOccupancyModel`:
      - Select `DIRECT_FUSED` (`ISA_APPROVED_FUSED`) iff `explicitSpillBytes == 0`, `spillInstructionCount == 0`, local/scratch within architecture cap, AMD `sgprs <= sgprArchCap`, `vgprs <= profile.maxFusedShadingVgprs()`, and decoded Occupancy `>= profile.minFusedOccupancyPercent()` (or `FORCE_FUSE_SAFE` with `0` spills).
      - Otherwise deterministically fall back to `SPLIT_GBUFFER` (`ISA_SPILL_REJECT` or `ISA_VGPR_CAP_REJECT`) and immediately destroy the rejected `DIRECT_FUSED` PSO before Frame 0.
    - On `UNMODELED` drivers lacking `VK_KHR_pipeline_executable_properties`, evaluate the deterministic `SpirvInspector` static instruction/register heuristic fallback.
  - **Zero Runtime Graph Mutation**: Never swap between `DIRECT_FUSED` and `SPLIT_GBUFFER` automatically during gameplay frames; topology changes only on explicit `F9` reload, Shader Pack swap, explicit `OperatorFusionPolicy` toggle, or cold-path debug unfusing.

### FR-4: Stable Stage Telemetry, Cold-Path On-Demand Unfusing & Web Inspector
- **Stable Auto-Tuning & Timestamp Attribution**:
  - Keep `GpuPassId` / stage-level GPU timestamp aggregation stable across `DIRECT_FUSED` and `SPLIT_GBUFFER` (`SHADING_RESOLVE`, `POST_PROCESS`) so external telemetry, P0 benchmarks, and future dynamic quality scalers observe consistent stage budgets regardless of topology.
  - Keep `SpecializationConstants` orthogonal (toggling `kEnableDiagCounters` never triggers a fusion topology flip).
- **Cold-Path On-Demand Unfusing (`AUTO` / `FORCE_SPLIT` / `FORCE_FUSE_SAFE`)**:
  - Expose `OperatorFusionPolicy` in `TerrainConfig`, `ControlHostBridge`, and `/api/config`.
  - Automatically switch to `FORCE_SPLIT` (lazily materializing intermediate G-Buffer / `colortex` targets via `VmaGraphResourceAllocator`) whenever an `F8` intermediate debug view is active or P0's `PassBoundaryCaptureHook` / `VoxelCDebugCli` requests intermediate operator capture or `DIRECT_FUSED` vs `SPLIT_GBUFFER` parity verification; restore `AUTO` and retire transient debug targets via 3-frame `DeferredCloseQueue` when inspection exits.
- **Web Inspector Transparency (`voxelc-agent`)**:
  - Extend `/api/gpu-profile` and the Web Inspector UI with a **Shader Operator Fusion & Topology** card displaying the locked topology (`DIRECT_FUSED` vs `SPLIT_GBUFFER`), constituent operators per stage, deterministic ISA verdict (`ISA_APPROVED_FUSED`, `ISA_SPILL_REJECT`, `ISA_VGPR_CAP_REJECT`, `SPATIAL_BOUNDARY_SPLIT`, `FORCED_POLICY`, `DEBUG_UNFUSED`), active `GpuProfileRegistry` threshold, live VGPR/Occupancy, and saved `Bytes/px` & VRAM bytes.

## 3. Non-Functional Requirements & Guardrails
- Strict module isolation across all Gradle modules (`AGENTS.md` & `ArchitectureBoundaryGuardTest`), zero per-frame heap allocations (`ThreadMXBean` `0 B`), all `shaders/common/*.slang` and `shaders/operators/*.slang` `< 600` lines, and repo-wide `npx jscpd < 3%`.
- **100% Canonical Topology CI Coverage**: `contractTest` and `gpuSmoke` MUST deterministically exercise both `DIRECT_FUSED` and `SPLIT_GBUFFER` topologies (plus fused `POST_PROCESS`), verifying `0` dead bindings, `0/0` register spills, and `0` VVL errors across every supported topology.
- Zero performance or VGPR regression on Pack-0 built-in `SHADED` (`BLIT_VOXEL` `DIRECT_FUSED` PSO maintains `0/0` spills, `ptxas <= 76`, and `/api/shader-isa <= 64` VGPR target).

## 4. Acceptance Criteria
1. Pack-0 built-in `SHADED` executes exclusively through composed Slang operators (`VoxelSurfaceResolveOp`, `GeneralSurfaceResolveOp`, `TemporalSmoothLightOp`, `VanillaDirectionalFogOp`), resolving deterministically to `DIRECT_FUSED` on desktop GPUs (`0/0` spills, `ptxas <= 76`, `<= 64` live VGPRs) while preserving Stage-1 `getSectionLod(meta)` scaling and Stage-2 `uPrevLightHistory` reuse + `v2_types.slang` `PrimId` helper discipline.
2. External multi-operator test Shader Pack (`Surface -> CustomPbrLighting -> SpatialBloomBoundary -> Exposure -> Tonemap -> Vignette`) unconditionally fuses `Exposure + Tonemap + Vignette` into 1 `POST_PROCESS` pass, materializes cleanly at `SpatialBloomBoundary`, and deterministically selects `DIRECT_FUSED` (eliding `88 B/px` G-Buffer VRAM) or `SPLIT_GBUFFER` according to `DriverIsaMetrics` vs `GpuProfileRegistry` thresholds with `0` dead descriptor bindings.
3. Injecting high-VGPR/spill `DriverIsaMetrics` fixtures or tightening `GpuProfileRegistry.maxFusedShadingVgprs` deterministically triggers `SPLIT_GBUFFER` before Frame 0 with zero runtime graph oscillation; `AdaptiveParameterSolver` viewport/per-frame updates and `kEnableDiagCounters` toggles remain 100% orthogonal (zero fusion topology flips).
4. Switching to `F8` G-Buffer debug views or invoking P0 operator-boundary capture / `VoxelCDebugCli` parity checks automatically unfuses to `FORCE_SPLIT`, yields `PSNR >= 45 dB` visual parity against `DIRECT_FUSED` on `.voxelc-repro` scenes, and restores `AUTO` with `0` VMA leaks and `0` VVL errors after 3-frame `DeferredCloseQueue` retirement.
5. `./gradlew repoAtlas`, `./gradlew build`, `ShaderStaticMetricsReportTest`, `npx jscpd < 3%`, `./gradlew gpuSmoke`, and live `./gradlew :voxelc-adapter:runClientVvl` + `./gradlew liveGpuCheck` pass cleanly across both `DIRECT_FUSED` and `SPLIT_GBUFFER`.

## 5. Out of Scope
- Arbitrary $2^{K-1}$ per-edge operator cut-point search or runtime online A/B frame-time calibration / persistent schedule caches (deliberately excluded to avoid combinatorial test explosion and frame-time feedback noise).
- Operator fusion across Geometry Setup, Tile Binning, Larrabee Visibility Buffer rasterization, or Two-Phase Hi-Z passes.
- Epilogue fusion into multi-resolution, `groupshared` LDS halo, or neighborhood-convolution passes (explicit materialization boundaries in V1).
- Persistent megakernels or `VK_AMDX_shader_enqueue` / Work Graphs cross-domain fusion.
