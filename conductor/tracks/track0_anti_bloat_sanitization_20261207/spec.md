# Specification: Priority 0 — Anti-Bloat Sanitization, Dead-Bonsai Amputation, Zero-Shift Descriptor Scaffolding, Intra-Gen Chip Routing & Method-Level PMD Gate

**Track ID:** `track0_anti_bloat_sanitization_20261207`  
**Track Type:** Chore / Architectural Refactor & Anti-Corruption Gate  
**Governing Decisions:** `[DEC-20261207-01]` through `[DEC-20261207-06]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Priority:** **Priority 0 (Immediate Pre-Flight Track, Time-Boxed to 2–3 Days — Zero Rendering Algorithm Changes)** — Executes ahead of `stage1_tile_dispatch_and_blit_opt_20261206`.

---

## 1. Overview

Before starting GPU algorithmic work in `#1 Stage 1`, this pre-flight track removes unwired bonsai (including the dead `OCCUPANCY_BITMAP` pool), establishes future-proof Set-0 / Set-1 / SpecConst descriptor plumbing so `Stage 1 -> Stage 3` incur zero shotgun surgery, fixes intra-generation chip-routing bugs (`[DEC-20261207-06]`), restores `GP104` `LDG.E.CI` / `TLD.LZ` read-only caching and `RED.E` atomics, freezes `voxelc_api.slang` once without future churn, locks a method-level blocking PMD CI gate, and purges documentation hallucinations:

1. **Dead-Bonsai Amputation & `BackendProfile` Convergence (`[DEC-20261207-01]`, `[DEC-20261207-05]`, `[DEC-20261207-06]`)**:
   - Retire 0-caller `MinecraftHostWorldPort` / `MinecraftHostModelPort` shells, `lwjgl-opencl` (`OpenClDeviceProber*` / `VulkanOpenClDeviceMatcher`), single-impl `ILightGrid` (`backend_interfaces.slang:313`), and the 0-reader `OCCUPANCY_BITMAP` Arena pool (`VmaBufferFactory`/`VmaRegionArena`/`SectionMetaLayout:48`, binding a zero-cost `64B` fallback buffer at `Set 0 binding 9` until `#2 P4` Phase 4 replaces slot `9` in-place with `uMacroMaskWords`).
   - Replace OpenCL `CL_DEVICE_MAX_COMPUTE_UNITS` probing with zero-dependency **pure-Vulkan `pNext` hardware probing** in `VulkanPhysicalDeviceProber`: chain `VK_NV_shader_sm_builtins` (`VkPhysicalDeviceShaderSMBuiltinsPropertiesNV.shaderSMCount()` / `shaderWarpsPerSM()`, reporting `15` SMs natively on GTX 1070 `GP104`) and optional `VK_ARM_shader_core_properties` alongside existing `VK_AMD_shader_core_properties` into unified `computeUnits` (falling back to `GpuProfileRegistry` chip profile), plus `VK_KHR_shader_integer_dot_product` (or Vulkan 1.3 core) to probe `hasPackedDp4a` (`DP4A`) natively.
   - Retire 8-way unwired `R64_UINT` (`VisBufferImageR64`, `IVisBuffer` indirection, `VisBufferStorageStrategy`, `IMR_IMAGE64_*`, `VoxelCFeatureSets.IMAGE_INT64_ATOMICS`, `kProfileVisImage64`), `TBDR_LOW_BANDWIDTH`, and dead `USE_SHARED_INT64_ATOMICS` / `kUseSharedInt64Atomics` (**strictly preserving all `P4` Phase 1/2 classes** and keeping `VoxelCFeatureSets.SHARED_INT64_ATOMICS` probed for Post-Core research).
   - Converge `BackendProfile` to **3 100%-wired SSBO profiles** (`BASELINE_SSBO`, `IMR_SSBO_MINMAX`, `IMR_SSBO_MODERN_FP16`) with `BackendConfigGenerator.generateOverlay(profile, supportsWave32, hasPackedDp4a)` and a 5-level **`default -> tier -> vendor -> arch -> chip`** `GpuProfileRegistry` cascade (`GP104` vs `GP100`, `TU106` vs `TU116`).
2. **Zero-Rebreak Set-0 / Set-1 / `LDC` Barrier / SpecConst Scaffolding**:
   - Upgrade `EngineGraphResource` (`set0VkDescriptorType()`, relaxing `5 + arenaPoolId.ordinal()` to `EnumSet` uniqueness) and `EngineGlobalDescriptorSet` (dynamic `count > 0` `VkDescriptorPoolSize` entries + exhaustive `switch (res)` replacing `:191-199` blind `else { lmView() }`), locking the gap-free **`Set 0 [0..20]`** roadmap (`0..17` through `P4`, `18..19` `P5` `uClipmapVolume3D`/`Max`, `20` `Stage 2` `uTemporal`).
   - Add **`VK_ACCESS_2_UNIFORM_READ_BIT`** to `ResourceAccessMode` / `RuntimeResourceStateTracker` / `VulkanRenderGraphCommandSink` (protecting `GP104` `LDC` Constant Cache coherency on mid-frame `vkCmdUpdateBuffer`), add `SpirvDescriptorKind.UNIFORM_BUFFER` + bare `SAMPLED_IMAGE` rejection in `SpirvTestAssertions`, widen `PushDescriptorWriter` `samplerViews[16]` / `storageImages[16]`, and replace index-based `SpecializationConstants.constantID(i)` with explicit `CONSTANT_IDS[]`.
3. **Pascal `GP104` `LDG.E.CI` & `TLD.LZ` Read-Only Caching, `RED.E` Atomics, `renderOit`, One-Shot `voxelc_api.slang` Freeze & SFU Metric Fix**:
   - Mark Set-1 pure-read SSBOs `NonWritable` (`tile_prefix_sum` `uSetupCountBuf`, `ComputePassId:100` `OCCLUDED_LIST -> READ_STORAGE` -> `LDG.E.CI`; exempting shared Phase-1/2 `quad_setup*` `uOccludedList/Quads`); convert `sky_and_clouds` `uOutDepth` & `raster_translucent` `uCloudLayer` from `RWTexture2D` (`SULD.P` L2-only!) to **`Sampler2D<float/uint2>.Load(int3(xy, 0))` (`COMBINED_IMAGE_SAMPLER` -> `TLD.LZ` hitting `2 × 24 KB` TMU/RO L1**, deferring `hiz_build` `uSrcMip` to Stage 1 Pass A/B split); remove unused 3-arg `out dummy` atomics (`RED.E`).
   - Patch `ChunkSectionsToRenderMixin` `renderOit`; stabilize `shaders/api/voxelc_api.slang` once (`import common.frame_bindings` / `bindless_bindings`, `0` hardcoded Set-1 globals, opaque `struct VisPayload { uint lo32; uint hi8; }`, function accessors `voxelcGetFrame()`/`voxelcSampleSmoothLight()`); extend `SpirvInspector` to count `OpFDiv` & `GLSL Length/Distance/Normalize/Pow` (`MUFU` ops).
4. **Hotspot Method Decomposition, Method-Level Blocking PMD Gate (`methodReportLevel=80`) & 8-Module Doc Alignment**:
   - Decompose top hotspot methods in `ClientFramePipeline`, `GpuRenderSession`, and `SkyAndCloudExtractor.extractFrameState` (`0 B` hot-path allocation), wire dedicated `config/pmd/ci-blocking-ruleset.xml` (`methodReportLevel=80`, `classReportLevel=999999` — zero forced companion-class splitting!) into `./gradlew check`, and align `architecture-paradigms.md` / `product.md` / `README*.md` with 8-module `[Live]` vs `[Planned]` truth.

---

## 2. Functional Requirements

### FR-1: Bonsai Amputation, 3-Profile SSBO + 5-Level Chip Cascade & Descriptor Scaffolding
- Delete `MinecraftHostWorldPort`, `MinecraftHostModelPort`, `OpenClDeviceProber*` / `VulkanOpenClDeviceMatcher` (`lwjgl-opencl`), `OCCUPANCY_BITMAP` pool allocations (binding a `64B` fallback buffer at `Set 0 binding 9` until `P4` Phase 4 slots in `uMacroMaskWords`), `ILightGrid`, `VisBufferStorageStrategy`, `IMAGE_INT64_ATOMICS`, `VisBufferImageR64`/`IVisBuffer`, `TBDR_LOW_BANDWIDTH`, and `USE_SHARED_INT64_ATOMICS` (**preserving all `P4` Phase 1/2 classes**).
- Extend `VulkanPhysicalDeviceProber` with pure-Vulkan `VK_NV_shader_sm_builtins` (`shaderSMCount` / `shaderWarpsPerSM`) + optional `VK_ARM_shader_core_properties` (unified with existing `VK_AMD_shader_core_properties` into `computeUnits`, zero OpenCL) and `VK_KHR_shader_integer_dot_product` (`hasPackedDp4a` probing).
- Extend `GpuProfileRegistry` to `default -> tier -> vendor -> arch -> chip` (`<= 12` chip files; `chip_nvidia_gp104.json` `fastHalfEnabled: false`); route `IMR_SSBO_MODERN_FP16` **iff** `device.shaderFloat16() && profile.fastHalfEnabled()`.
- Upgrade `EngineGraphResource` (`set0VkDescriptorType()`), `EngineGlobalDescriptorSet` (`count > 0` pool sizes + exhaustive `switch(res)`), `RuntimeResourceStateTracker` (`VK_ACCESS_2_UNIFORM_READ_BIT`), `PushDescriptorWriter` (`16` samplers / `16` storage images), `SpecializationConstants` (`CONSTANT_IDS[]`), and `SpirvTestAssertions` (`UNIFORM_BUFFER` + reject bare `SAMPLED_IMAGE`).

### FR-2: `LDG.E.CI` / `TLD.LZ` Hygiene, `RED.E`, `renderOit`, One-Shot `voxelc_api.slang` & `SpirvInspector`
- Switch `tile_prefix_sum` `uSetupCountBuf` & `ComputePassId:100` `OCCLUDED_LIST` to read-only (`LDG.E.CI`), switch `sky_and_clouds` `uOutDepth` & `raster_translucent` `uCloudLayer` to `Sampler2D.Load` (`COMBINED_IMAGE_SAMPLER` `TLD.LZ` with `SAMPLED_BIT` + nearest sampler, ordered before `STORAGE_IMAGE`), and strip unused 3rd `out dummy` atomic args in `quad_setup` & `tile_prefix_sum`.
- Cancel `renderOit` in `ChunkSectionsToRenderMixin`.
- Refactor `shaders/api/voxelc_api.slang` to import Set 0/Set 2 directly (`0` Set-1 global bindings), expose `struct VisPayload { uint lo32; uint hi8; }` and `voxelcGetFrame()` / `voxelcSampleSmoothLight()`, guarded by `PublicSdkBindingCollisionTest`.
- Add `OpFDiv` & `GLSL Length/Distance/Normalize/Pow` to `SpirvInspector` SFU counter.

### FR-3: Method-Level Blocking PMD Gate (`methodReportLevel=80`) & 8-Module Doc De-Hallucination
- Decompose top hotspot methods in `ClientFramePipeline`, `GpuRenderSession`, and `SkyAndCloudExtractor.extractFrameState` (`0 B` steady-state allocation); wire `config/pmd/ci-blocking-ruleset.xml` (`CyclomaticComplexity` `methodReportLevel=80`, `classReportLevel=999999`) into `./gradlew check` while keeping `complexity-ruleset.xml` in observational `repoAtlas`.
- Update `architecture-paradigms.md` (8 modules, tightened `§5`, `ACTIVE.md` link), `product.md`, `tech-stack.md`, and `README*.md` (`[Live]` vs `[Planned]`).

---

## 3. Acceptance Criteria
1. All listed dead bonsai & `OCCUPANCY_BITMAP` pool allocations are removed; all `P4` Phase 1/2 classes remain green; `GpuProfileRegistry` 5-level `chip` cascade routes `GP104` -> `IMR_SSBO_MINMAX` (`fastHalf=false`) and `GP100`/`TU116`/`TU106` fixtures accurately.
2. `EngineGlobalDescriptorSet`, `VK_ACCESS_2_UNIFORM_READ_BIT`, `PushDescriptorWriter[16]`, `SpecializationConstants.CONSTANT_IDS[]`, `Sampler2D.Load` (`TLD.LZ`), `NonWritable` (`LDG.E.CI`), 2-arg `RED.E` atomics, `renderOit` suppression, `PublicSdkBindingCollisionTest` (`struct VisPayload`), and non-zero `BLIT_VOXEL` SFU reporting pass L0–L3 tests with `0` VVL errors.
3. `./gradlew repoAtlas build gpuSmoke` (passing blocking method-level `ci-blocking-ruleset.xml` across all 8 modules) and 8-module `npx jscpd < 3%` pass cleanly in 3 isolated phase commits.
