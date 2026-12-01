# Implementation Plan: Universal Compiler Module, Slang Interface Abstraction & Compile-Time Specialization Foundation

**Track ID:** `compiler_abstraction_foundation_20261201`  
**Spec:** [spec.md](./spec.md)

## Phase 1: Standalone `voxelc-shader-compiler` Submodule & Backend SPI Isolation [checkpoint: 8baf496]
- [x] Task: Document 5-module architecture in `conductor/tech-stack.md` and `AGENTS.md` (1786ae1)
  - [x] Add `voxelc-shader-compiler` module boundary rules (zero Vulkan/LWJGL/MC/Fabric/agent deps; `io.github.refux.slang` confined to `backend.refux`)
  - [x] Update `settings.gradle`, `voxelc-shader-compiler/build.gradle`, `voxelc-core/build.gradle`, and `voxelc-adapter/build.gradle` (including Jar-in-Jar packaging)
- [x] Task: Define pure compiler SPI & domain types in `dev.voxelc.compiler.api` (TDD) (5953684)
  - [x] Write failing unit tests for `ShaderStage`, `ShaderTarget`, `ShaderMatrixLayout`, `ShaderOptLevel`, `CompileRequest`, `CompiledArtifact`, `VirtualShaderOverlay`, and `ShaderCompilerBackend`
  - [x] Implement pure domain types and `ShaderCompilerBackend` SPI with zero third-party compiler imports
- [x] Task: Migrate `refux.slang` implementation, session pool, and disk cache into `voxelc-shader-compiler` (TDD) (6eed257)
  - [x] Write failing tests for `RefuxSlangBackend`, `SlangSessionPool`, `ClasspathSlangFileSystem` with virtual overlay injection, `ShaderCacheKey` (hashing virtual module content), `ShaderArtifactCache`, and `GlslPostProcessor`
  - [x] Migrate and refactor classes from `dev.voxelc.core.shader` into `dev.voxelc.compiler.{api,cache,backend.refux}` (ensuring no class exceeds ~600 lines)
- [x] Task: Rewire `voxelc-core` and add boundary guard test (TDD) (8baf496)
  - [x] Write a failing architecture guard test asserting zero `io.github.refux.slang` imports exist in `voxelc-core`, `voxelc-api`, `voxelc-adapter`, or `voxelc-agent`
  - [x] Update `voxelc-core` call sites (`ShaderPackHotReloadBridge`, `VulkanPipelineCache`, and SPIR-V contract tests) to consume `voxelc-shader-compiler` SPI and pass all existing tests
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) (8baf496)

## Phase 2: Two-Tier Compile-Time Optimization & Slang `interface` Abstractions [checkpoint: 23b54b6]
- [x] Task: Implement virtual configuration module generator & `BackendProfile` enum (TDD) (7b9a4cc)
  - [x] Write failing unit tests mapping `CapabilityEvaluator` + `HardwareProbeFixtures` (`pascal1070`, `rtx4090`, `intelIrisXe32k`, `armMaliTbdr`) to discrete `BackendProfile` values (`BASELINE_SSBO`, `IMR_IMAGE64_MINMAX`, `IMR_MODERN_FP16`, `TBDR_LOW_BANDWIDTH`) and deterministic `common/backend_config.slang` virtual source output
  - [x] Implement `BackendProfile`, `BackendConfigGenerator`, and `CapabilityEvaluator` profile resolution (retaining `BASELINE_SSBO` as overridable golden reference)
- [x] Task: Introduce Slang `interface` abstractions in `shaders/common/` (TDD) (908f5ad)
  - [x] Write failing multi-profile SPIR-V contract tests compiling all compute passes across every `BackendProfile` and asserting zero `#if USE_VIS_R64_IMAGE` / `#if USE_SAMPLER_MINMAX` / `#if USE_FAST_HALF` macros in `passes/*.slang`
  - [x] Implement `IVisBuffer` (`VisBufferSsbo`, `VisBufferImageR64`), `IHiZQuery` (`HiZManual4Tap`, `HiZMinmaxSampler`), `ISubgroupMath` / `IPrecisionPolicy`, plus single-impl reserved seams `ILightGrid` (`LightGridSsbo`) and `IPackedMath` (`PackedMathScalar`)
  - [x] Refactor `passes/*.slang` to call interfaces exclusively via `common/backend_config.slang` `typealias` bindings while keeping all frozen `std430` `ArrayStride` contracts intact
- [x] Task: Implement Vulkan Specialization Constants tier for scalar tuning knobs (TDD) (3c0f798)
  - [x] Write failing unit & SPIR-V reflection tests verifying `[[vk::constant_id(N)]]` bindings and `VkSpecializationInfo` serialization for scalar tuning constants
  - [x] Add `SpecializationConstants` descriptor in `voxelc-core`, wire `VkSpecializationInfo` into compute pipeline creation, and bind scalar tuning constants in Slang compute passes
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) (23b54b6)

## Phase 3: Initialization-Time Strategy Assembly, FeatureSet Parity & Layered `voxelc_api.slang` [checkpoint: 5e4089f]
- [x] Task: Extract initialization-time backend strategies out of `VulkanFrameExecutor` hot loop (TDD) (f9c2f30)
  - [x] Write failing unit tests for strategy assembly (`VisBufferStorageStrategy`, `HiZSamplingStrategy`) verifying `BackendProfile`-driven descriptor binding and barrier selection
  - [x] Implement strategy interfaces and factory assembly in `voxelc-core`, removing hardware capability branching from `VulkanFrameExecutor.recordFrame(...)`
- [x] Task: Enforce cross-module `BackendProfile` <-> `VoxelCFeatureSets` parity (TDD) (3cee48b)
  - [x] Write failing contract test asserting every Vulkan extension/feature required by any `BackendProfile` in `voxelc-core` (including `VK_EXT_shader_image_atomic_int64` for `IMR_IMAGE64_MINMAX`) is declared in `VoxelCFeatureSets`
  - [x] Align `VoxelCFeatureSets` and `RenderpearlVulkanBackendPort` with the shared capability requirement contract
- [x] Task: Refactor `shaders/api/voxelc_api.slang` into layered Shader Pack SDK contract (TDD) (5e4089f)
  - [x] Write failing SPIR-V contract test compiling a sample external Shader Pack module against `voxelc_api.slang` across both `BASELINE_SSBO` and `IMR_IMAGE64_MINMAX` profiles without modifying the pack shader
  - [x] Update `voxelc_api.slang` to expose stable capability accessors (`voxelcGetFrame`, `voxelcReadVisBuffer`, `voxelcSampleLightGrid`, `voxelcQueryHiZ`) alongside explicitly documented minimal storage-stable low-level handles
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) (5e4089f)

## Phase 4: Dual-Layer Cross-Vendor Shader Diagnostics & Agent-Gated ISA Dump [checkpoint: a0d21e1]
- [x] Task: Implement GPU-free offline SPIR-V reflection & disassembly dump in `voxelc-shader-compiler` (TDD) (9dee6b3)
  - [x] Write failing unit tests for `SpirvInspector` verifying descriptor bindings, specialization constant IDs, workgroup size, shared memory estimate, and readable SPIR-V disassembly text output
  - [x] Implement `SpirvInspector` in `dev.voxelc.compiler.inspect`
- [x] Task: Add `voxelc-api` agent-gated shader inspection SPI & DTOs (TDD) (eaf8664)
  - [x] Write failing unit tests verifying default no-op `DiagnosticsSpi.isShaderIsaInspectionEnabled() == false` and immutable DTO behavior (`PipelineExecutableReport`, `ExecutableStatistic`, `InternalRepresentation`)
  - [x] Implement SPI methods and zero-alloc no-op defaults in `voxelc-api`
- [x] Task: Implement `VK_KHR_pipeline_executable_properties` runtime capture in `voxelc-core` & `voxelc-adapter` (TDD) (2446f6d)
  - [x] Write failing unit tests verifying zero capture flags and zero extension requests when `isShaderIsaInspectionEnabled()` is `false`, and structured report extraction when enabled
  - [x] Conditionally register `VK_KHR_pipeline_executable_properties` in `VoxelCFeatureSets` when agent inspection is active, add `CAPTURE_STATISTICS_BIT_KHR | CAPTURE_INTERNAL_REPRESENTATIONS_BIT_KHR` on compute pipeline creation, and publish reports via `voxelc-api`
- [x] Task: Expose Shader ISA/Statistics viewer & dump endpoint in `voxelc-agent` Web Inspector (TDD) (ce52d02)
  - [x] Write failing HTTP handler tests for `/api/shader-isa` (JSON summary + raw ISA/ASM text download)
  - [x] Register the `voxelc-api` shader-inspection SPI in `voxelc-agent` and wire `/api/shader-isa` into the embedded Web Inspector
- [x] Task: Final Full-Suite Verification, `jscpd` (< 3%) Gate & Phase Checkpoint (Refer to workflow.md) (a0d21e1)

## Phase: Review Fixes
- [x] Task: Apply review suggestions (4d385a1)
