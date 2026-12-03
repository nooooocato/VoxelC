# Specification: Slang Compute Pipeline, Compile-Time Specialization & Occupancy Optimization

**Track Type:** Refactor (Performance & Slang Specialization)  
**Baseline Profile:** `IMR_SSBO_MINMAX` (`ptxas -arch=sm_86`, `ShaderStaticMetricsReportTest`)

## 1. Overview

Static analysis of all 12 VoxelC compute passes (`voxelc-core/build/reports/shader-static-metrics.md`) shows zero register spills (`0/0`) across the board, but reveals four high-impact microarchitectural bottlenecks caused by fast/slow kernel mixing, accidental function double-inlining, and under-utilized Slang compile-time specialization:

1. **`QUAD_SETUP` Uber-Kernel (`166` VGPRs, `12,985` SPIR-V insts, `887` branches):** Mixes lightweight Stream 0 (`QuadData`, 8B) terrain culling with heavyweight Stream 1 (`GeneralQuad`, 80B + Micro-LOD V3 + Cutout `SampleGrad` + bindless `g_Textures[NonUniformResourceIndex]`) and Phase-2 per-quad Hi-Z resurrection.
2. **`shadeGeneralQuadPixel` Double-Inlining (`BLIT_GENERAL`: `11,329` insts / `92` VGPRs; `RASTER_TRANSLUCENT`: `12,565` insts / `156` VGPRs):** Ternary branching on `texSlot == 0u` at the call site forces Slang to inline two complete copies of `shadeGeneralQuadPixel` (`uBlockAtlas` vs `g_Textures[NonUniformResourceIndex(texSlot)]`), doubling I-cache footprint and inflating VGPR pressure.
3. **Near-64-VGPR Cliff (`BLIT_VOXEL`: `72` VGPRs; `RASTER_LARRABEE`: `71` VGPRs):** Both hot opaque passes sit just above the 64-register hardware occupancy step due to simultaneous 3x3 LightGrid live values (`9 × float2`) in `BLIT_VOXEL` and unconditional hot-loop diagnostic counters in `RASTER_LARRABEE`.
4. **Under-used Slang Compile-Time Mechanisms:** Preprocessor `#if LARRABEE_OPAQUE_ONLY` causes binding-index drift (`uDiagCounters` at binding 7 vs 10); `SubgroupGeneric.isWave32()` forces dual Wave32/fallback codepaths into the same SPIR-V; only 3 `[[vk::constant_id]]` specialization constants exist (`0..2`).

This refactor restructures pass boundaries, extracts minimal sampler helpers, adopts Slang `interface`/generic policies and Vulkan Specialization Constants (`[[vk::constant_id]]`), and enforces automated SPIR-V / PTX regression gates while preserving **bit-identical visual output** and **frozen `std430` GPU struct layouts** (`common/v2_types.slang`).

---

## 2. Functional Requirements

### FR-1: Eliminate `shadeGeneralQuadPixel` & `sampleGeneralQuadAlpha` Double-Inlining
- Extract a minimal bindless texture sampling helper in `common/shading_common.slang` (or `common/material_eval.slang`) that encapsulates the `texSlot == 0u ? uBlockAtlas : g_Textures[NonUniformResourceIndex(texSlot)]` branch exclusively around `SampleGrad` / `SampleLevel`.
- Refactor `shadeGeneralQuadPixel` (in `common/shading_common.slang`), `blit_general.slang`, and `raster_translucent.slang` so `shadeGeneralQuadPixel` and `sampleGeneralQuadAlpha` are instantiated **once** per entry point instead of twice.
- Preserve identical texture filtering, derivatives (`duvDx`, `duvDy`), Micro-LOD shell hole fallback (`sampleCutoutShellHoleFallbackRgb`), and `NonUniformResourceIndex` semantics.

### FR-2: Dual-PSO Split of `QUAD_SETUP` (Stream 0 Voxel vs Stream 1 General/Cutout)
- Split static geometry setup into two specialized compute PSOs:
  - **Stream 0 Voxel Setup (`QUAD_SETUP` / `QUAD_SETUP_VOXEL`):** Processes only 8B `QuadData` (`PRIM_STREAM_STATIC_VOXEL`) and opaque micro-quad scatter, with **zero** `GeneralQuad`, `CutoutAlphaMask`, `uBlockAtlas`, or bindless `set=1` dependencies/bindings.
  - **Stream 1 General/Cutout Setup (`QUAD_SETUP_GENERAL`):** Processes 80B `GeneralQuad` (`PRIM_STREAM_STATIC_GENERAL`), Micro-LOD V3 evaluation, cutout micro-quad scatter, and translucent binning.
- Share section-visibility / Hi-Z section-culling / Phase-2 `uOccludedQuads` dispatch wiring cleanly without duplicating setup math (reusing `common/quad_setup_common.slang` and shared Slang policy/generic helpers).
- Update `ComputePassId`, `ComputeDispatchTemplate`, `VulkanFrameExecutor`, `VulkanTimestampProfiler` (if needed), and descriptor/contract tests so Stream 0 and Stream 1 dispatches run without redundant intra-setup barriers before `TILE_PREFIX_SUM` (maintaining Stream 0 → Stream 1 ordering or barrier-free atomic accumulation into `uSetupCountBuf`/`uRasterQuads`/`uTileCounts`/`uVisBuffer`).

### FR-3: Slang Compile-Time Specialization (`interface` / Generics & `[[vk::constant_id]]`)
- **Replace `#if LARRABEE_OPAQUE_ONLY` in `raster_larrabee.slang`:** Express Opaque-only vs Cutout-enabled rasterization policies via Slang `interface` + generic struct/entry-point specialization (e.g., `IRasterCutoutPolicy` with `OpaqueOnlyPolicy` and `CutoutEnabledPolicy`), unifying descriptor bindings cleanly without `#if`-driven binding slot drift where feasible (or keeping deterministic `ComputePassId` binding plans).
- **Tier-B Specialization Constant for Diagnostics (`[[vk::constant_id(3)]]`):** Add `kEnableDiagCounters` in `common/config.slang` and wire it through `SpecializationConstants.java` (`VkSpecializationInfo`), allowing production/non-diagnostic pipelines to constant-fold and dead-code-eliminate hot-loop diagnostic accumulators (`localSharedAtomics`, `localEarlyZPruned`, `localSlotsTested`, `localSlotsAccepted`, `localMaskHits`) without Slang recompilation.
- **Compile-Time Subgroup Specialization:** Ensure `ISubgroupMath.isWave32()` / `SubgroupGeneric` does not retain dead non-Wave32 fallback branches when `kProfileWave32 == true` (and evaluates whether non-Wave32 profiles can use a clean compile-time constant or `[[vk::constant_id]]` subgroup policy to avoid dual-path register bloat).

### FR-4: VGPR & Occupancy Optimization Across Hot Compute Passes
- **`BLIT_VOXEL` (`72` → `<= 64` VGPRs):** Refactor `sampleLightGrid3x3` / `evalBSpline3x3SeamlessLight` in `blit_voxel.slang` (and `common/light_sampling.slang` if needed) to stream-accumulate the 3×3 quadratic B-spline LightGrid weights row-by-row instead of holding all 9 `float2` samples live simultaneously, plus tighten live ranges of `quadOrigin`/`edgeU`/`edgeV`/`invH0..2`.
- **`RASTER_LARRABEE` (`71` → `<= 64` VGPRs):** With `kEnableDiagCounters` specialization-constant gating and local variable live-range tightening in `raster_larrabee.slang`, push the Opaque Larrabee PSO to `<= 64` VGPRs (with `0/0` spill).
- **`RASTER_TRANSLUCENT` (`156` → `<= 96` VGPRs):** Keep the 4-layer K-Buffer in on-chip LDS (~19 KiB, zero extra VRAM K-buffer bandwidth), eliminate double-inlining (FR-1), hoist/share `GeneralQuad` decoding, and tighten inner-loop live ranges so register usage drops to `<= 96` VGPRs (and `0/0` spill).

### FR-5: Automated Static Metrics & Regression Gate
- Evolve `ShaderStaticMetricsReportTest` (`voxelc-core`) into a formal static regression gate:
  - Always assert valid SPIR-V reflection & instruction/branch budgets across all `ComputePassId`s (GPU-free, runs in CI).
  - When `ptxas` is present on `PATH`, compile all passes to PTX, run `ptxas -v`, verify `0/0` spill on all passes, and enforce target register ceilings (`BLIT_VOXEL <= 64`, `RASTER_LARRABEE <= 64`, `RASTER_TRANSLUCENT <= 96`, Stream-0 `QUAD_SETUP <= 64` / Stream-1 `<= 112` under `IMR_SSBO_MINMAX` / `sm_86`).

---

## 3. Non-Functional Requirements

- **Binary & Module Contract Integrity:**
  - Zero breaking changes to frozen `std430` GPU struct layouts in `common/v2_types.slang`.
  - Respect all module boundaries (`voxelc-api` JDK 25 stdlib only; `voxelc-shader-compiler` Vulkan-free; `voxelc-core` Minecraft-free).
- **Code Duplication Gate:** `npx jscpd` across Java + Slang must remain **< 3%**.
- **Cross-Vendor Portability:** Optimizations must improve baseline SPIR-V size, live register pressure, and theoretical occupancy across both desktop IMR (NVIDIA/AMD) and mobile TBDR (`TBDR_LOW_BANDWIDTH`) without relying on vendor-locked intrinsics in generic fallback paths.
- **Visual Equivalence:** Rendered output (all `DebugViewMode`s including `SHADED`, `WHITE_AO`, `UV_AO`, `TILE_HEATMAP`, translucent K-buffer blending, and Micro-LOD V3 cutout behavior) must remain visually identical.

---

## 4. Acceptance Criteria

1. `./gradlew test` and `./gradlew build` pass cleanly with zero regressions.
2. `npx jscpd voxelc-api voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` passes below 3%.
3. `ShaderStaticMetricsReportTest` (under `IMR_SSBO_MINMAX`, `sm_86`) verifies:
   - `0/0` spill across all compute passes.
   - `BLIT_GENERAL` and `RASTER_TRANSLUCENT` SPIR-V instruction counts reduced by >= 40% vs baseline (`11,329` and `12,565`).
   - `BLIT_VOXEL <= 64` regs (baseline `72`).
   - `RASTER_LARRABEE <= 64` regs (baseline `71`, with `kEnableDiagCounters` disabled/folded or tightened).
   - `RASTER_TRANSLUCENT <= 96` regs (baseline `156`).
   - Stream-0 Voxel setup pass `<= 64` regs and Stream-1 General setup pass significantly below baseline `166` regs.
4. Real-GPU verification via `./gradlew :voxelc-adapter:runClient` (with `voxelc-agent` `VK_KHR_pipeline_executable_properties` ISA inspection) confirms improved driver ISA register/occupancy metrics and zero visual artifacts.

---

## 5. Out of Scope

- Packing `RASTER_TRANSLUCENT` `g_KDepth` to `fp16`/`uint16` or spilling the K-Buffer to global VRAM.
- Rewriting `shader_pack` public API contracts (`api/voxelc_api.slang`) or changing RenderGraph hook points (`BEFORE`/`REPLACE`/`AFTER`).
- Adding new `DebugViewMode`s or modifying CPU-side greedy meshing / world streaming algorithms.
