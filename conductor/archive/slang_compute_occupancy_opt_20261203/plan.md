# Implementation Plan: Slang Compute Pipeline, Compile-Time Specialization & Occupancy Optimization

## Phase 1: Eliminate `shadeGeneralQuadPixel` Double-Inlining & Static Metrics Gate Baseline (FR-1 & FR-5) [checkpoint: 73eb284]

- [x] Task: Formalize `ShaderStaticMetricsReportTest` with structured SPIR-V & `ptxas` regression assertions (FR-5) `9af5963`
  - [x] Write/update unit test assertions in `ShaderStaticMetricsReportTest` covering valid SPIR-V reflection, instruction/branch metrics across all `ComputePassId`s, `0/0` spill verification when `ptxas` is present, and configurable strict threshold enforcement (`-Dvoxelc.metrics.enforce=true`).
  - [x] Run `:voxelc-core:test --tests dev.voxelc.core.shader.ShaderStaticMetricsReportTest` to confirm baseline metrics and failing strict targets before shader refactors.

- [x] Task: Extract minimal sampler helper and eliminate `shadeGeneralQuadPixel` / `sampleGeneralQuadAlpha` double-inlining (FR-1) `73eb284`
  - [x] Write/update shader contract test in `voxelc-core` asserting `BLIT_GENERAL` and `RASTER_TRANSLUCENT` SPIR-V instruction counts drop by >= 40% vs baseline (`11,329` and `12,565`) while preserving bindless `set=1` and `uBlockAtlas` sampling contracts.
  - [x] Extract minimal texture sampling helpers (encapsulating `texSlot == 0u ? uBlockAtlas : g_Textures[NonUniformResourceIndex(texSlot)]` exclusively around `SampleGrad` / `SampleLevel`) in `common/shading_common.slang`, and refactor `shadeGeneralQuadPixel`, `blit_general.slang`, and `raster_translucent.slang` to instantiate each shading routine once.
  - [x] Run `:voxelc-core:test` and `ShaderStaticMetricsReportTest` to verify contract tests pass and instruction/VGPR reductions are achieved.

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 2: Slang Specialization Constants, Subgroup Pruning & <= 64 VGPRs on `RASTER_LARRABEE` / `BLIT_VOXEL` (FR-3 & FR-4) [checkpoint: dcdd8c4]

- [x] Task: Add `kEnableDiagCounters` (`[[vk::constant_id(3)]]`) and enforce compile-time Wave32 pruning (FR-3) `da0ef55`
  - [x] Write failing unit tests for `SpecializationConstants` (`constant_id = 3`, `VkSpecializationInfo` layout) and SPIR-V contract tests verifying `kEnableDiagCounters` specialization constant emission and zero dead non-Wave32 fallback instructions when `kProfileWave32 == true`.
  - [x] Add `[[vk::constant_id(3)]] public const uint kEnableDiagCounters` in `common/config.slang`, wire `enableDiagCounters` into `SpecializationConstants.java` and `VulkanComputePipelineSet`, and ensure `ISubgroupMath` in `common/backend_interfaces.slang` evaluates compile-time constants cleanly.
  - [x] Run `:voxelc-core:test` to verify tests pass.

- [x] Task: Refactor `raster_larrabee.slang` to Slang `interface` policy & push `RASTER_LARRABEE` <= 64 VGPRs (FR-3 & FR-4) `99803d2`
  - [x] Write failing contract & metrics assertions verifying `raster_larrabee.slang` eliminates `#if LARRABEE_OPAQUE_ONLY` binding drift via Slang `interface`/generic policy and compiles `RASTER_LARRABEE` to `<= 64` VGPRs with `0/0` spill under `IMR_SSBO_MINMAX` / `sm_86`.
  - [x] Introduce `IRasterCutoutPolicy` (`OpaqueOnlyPolicy` / `CutoutEnabledPolicy`) in `raster_larrabee.slang`, gate hot-loop diagnostic accumulators behind `kEnableDiagCounters`, and tighten inner-loop live ranges.
  - [x] Run `:voxelc-core:test` and `ShaderStaticMetricsReportTest` to verify `RASTER_LARRABEE <= 64` VGPRs and zero regressions.

- [x] Task: Stream-accumulate 3x3 `LightGrid` weights in `blit_voxel.slang` to reach <= 64 VGPRs (FR-4) `dcdd8c4`
  - [x] Write failing shader contract & metrics assertions verifying `blit_voxel.slang` preserves wave-coalesced `(primId, localVoxel)` `LightGrid` reads and compiles to `<= 64` VGPRs with `0/0` spill under `IMR_SSBO_MINMAX` / `sm_86`.
  - [x] Refactor `sampleLightGrid3x3` / `evalBSpline3x3SeamlessLight` in `blit_voxel.slang` and `common/light_sampling.slang` to stream-accumulate B-spline row weights incrementally and shorten `quadOrigin`/`edgeU`/`edgeV`/`invH0..2` live ranges.
  - [x] Run `:voxelc-core:test` and `ShaderStaticMetricsReportTest` to verify `BLIT_VOXEL <= 64` VGPRs and exact shader contracts.

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 3: Dual-PSO Split of `QUAD_SETUP` (Stream 0 Voxel vs Stream 1 General/Cutout) (FR-2)

- [x] Task: Wire `QUAD_SETUP` (Stream 0 Voxel) and `QUAD_SETUP_GENERAL` (Stream 1) in `voxelc-core` runtime & dispatch plan (FR-2) `c7c26c1`
  - [x] Write failing unit & descriptor contract tests (`ComputeDispatchAndDescriptorPlanTest`, `PerQuadHiZCullingContractTest`, `PhysicalCutoutLodShaderContractTest`, `Tier1MicroArchContractTest`) defining separate descriptor plans, indirect/direct dispatches, and barrier-free intra-setup execution before `TILE_PREFIX_SUM`.
  - [x] Update `ComputePassId`, `ComputeDispatchTemplate`, `VulkanFrameExecutor`, and `VulkanTimestampProfiler` to support `QUAD_SETUP` (Stream 0 Voxel-only, zero bindless `set=1`) and `QUAD_SETUP_GENERAL` (Stream 1 General/Cutout).
  - [x] Run `:voxelc-core:test` (excluding shader-compile targets until shader split is complete) / verify runtime wiring tests pass.

- [x] Task: Implement Stream 0 / Stream 1 Slang split for `quad_setup` reusing `quad_setup_common.slang` (FR-2) `00837a1`
  - [x] Write failing static metrics assertions requiring Stream-0 `QUAD_SETUP <= 64` VGPRs and Stream-1 `QUAD_SETUP_GENERAL` well below the `166` VGPR baseline with `0/0` spill.
  - [x] Split `quad_setup.slang` (via dedicated Stream 0 `quad_setup.slang` & Stream 1 `quad_setup_general.slang` entry points sharing `quad_setup_common.slang` helpers) so Stream 0 strips `GeneralQuad`, `CutoutAlphaMask`, Micro-LOD V3, and bindless `set=1` bindings, while Stream 1 handles `GeneralQuad` + Cutout + Translucent binning and Phase-2 `uOccludedQuads`.
  - [x] Run full `:voxelc-core:test` and `ShaderStaticMetricsReportTest` to verify all shader contracts and VGPR targets pass.

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) [checkpoint: 00837a1]

## Phase 4: `RASTER_TRANSLUCENT` <= 96 VGPRs, Full Quality Gates & Real-GPU ISA Verification (FR-4 & FR-5)

- [x] Task: Optimize `raster_translucent.slang` register live ranges to <= 96 VGPRs keeping K-Buffer in LDS (FR-4) `ca38ec2`
  - [x] Write failing static metrics assertions requiring `RASTER_TRANSLUCENT <= 96` VGPRs, `0/0` spill, and on-chip LDS K-Buffer preservation (no extra VRAM K-buffer bindings).
  - [x] Tighten variable lifetimes in `raster_translucent.slang` (hoist/separate alpha-pruning `GeneralQuad` decode, share `InvH` computation, and gate diagnostic accumulators via `kEnableDiagCounters`).
  - [x] Run `ShaderStaticMetricsReportTest` to verify `RASTER_TRANSLUCENT <= 96` VGPRs and `0/0` spill.

- [x] Task: Enforce strict regression gate, duplication check, and real-GPU ISA / visual verification (FR-5) `6291eb5`
  - [x] Enable default strict ceiling assertions in `ShaderStaticMetricsReportTest` across all `ComputePassId`s and run `./gradlew build` across all 5 modules.
  - [x] Run `npx jscpd voxelc-api voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` and verify `< 3%`.
  - [x] Run `./gradlew :voxelc-adapter:runClient` with `voxelc-agent` (`VK_KHR_pipeline_executable_properties` ISA inspection) to verify driver-reported register/occupancy improvements and visual equivalence across `DebugViewMode`s.

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) [checkpoint: 6291eb5]

## Phase: Review Fixes
- [x] Task: Apply review suggestions `6365e90`
