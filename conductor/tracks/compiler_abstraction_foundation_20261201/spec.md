# Specification: Universal Compiler Module, Slang Interface Abstraction & Compile-Time Specialization Foundation

**Track ID:** `compiler_abstraction_foundation_20261201`  
**Type:** Refactor / Architecture Foundation  
**Status:** New

## 1. Overview
Extract VoxelC's shader compilation pipeline into a dedicated Vulkan-free Gradle submodule (`voxelc-shader-compiler`), introduce a two-tier compile-time optimization architecture leveraging Slang `interface` monomorphization and Vulkan Specialization Constants, consolidate hardware-varying code paths behind discrete `BackendProfile` strategies, establish a layered `voxelc_api.slang` contract for future Shader Packs, and provide cross-vendor shader diagnostics (offline SPIR-V disassembly/reflection + `voxelc-agent`-gated runtime `VK_KHR_pipeline_executable_properties` ISA/VGPR/spill inspection).

All existing frozen `std430` GPU struct layouts (e.g., 144B `RasterQuad`, 272B `FrameUniforms`, 80B `GeneralQuad`, 8B `QuadData`) and SPIR-V contract tests MUST remain 100% binary-compatible throughout this track.

## 2. Module & Architecture Boundaries
Update the project module graph from 4 to 5 modules (and document in `conductor/tech-stack.md` and `AGENTS.md`):
1. **`voxelc-api`**: JDK 25 stdlib only. Adds zero-alloc no-op SPI contracts and immutable DTOs for agent-gated shader ISA/statistics inspection (`PipelineExecutableReport`, `ExecutableStatistic`, `InternalRepresentation`).
2. **`voxelc-shader-compiler`** *(New)*: Zero dependency on Vulkan, LWJGL, Minecraft, Fabric, `voxelc-core`, `voxelc-adapter`, or `voxelc-agent`.
   - Exposes pure VoxelC domain types (`ShaderStage`, `ShaderTarget`, `ShaderMatrixLayout`, `ShaderOptLevel`, `CompileRequest`, `CompiledArtifact`, `ShaderReflection`, `ShaderCompilerBackend` SPI).
   - Isolates `io.github.refux:slang-java` strictly inside `dev.voxelc.compiler.backend.refux` so future backends (Java 25 FFM `libslang` or `slangc` CLI) can drop in without touching `voxelc-core`.
   - Hosts virtual module injection (`SlangFileSystem` / `VirtualShaderOverlay`), session pooling, disk artifact caching (`ShaderArtifactCache`), and offline SPIR-V disassembly + static reflection dump.
3. **`voxelc-core`**: Depends on `voxelc-api` and `voxelc-shader-compiler`. Zero direct imports of `io.github.refux.slang.*`. Owns `BackendProfile`, strategy assembly, Vulkan Specialization Constant binding, and optional `VK_KHR_pipeline_executable_properties` runtime query when enabled via `voxelc-api` SPI.
4. **`voxelc-adapter`**: Registers `VoxelCFeatureSets` aligned with `voxelc-core` capability probes (with a unit-tested shared contract) and conditionally requests `VK_KHR_pipeline_executable_properties` only when `voxelc-api` reports agent inspection active.
5. **`voxelc-agent`**: Registers the `voxelc-api` shader-inspection SPI when attached, and exposes pipeline statistics (VGPR/SGPR, spill bytes, shared memory) and driver ISA/ASM via Web Inspector (`127.0.0.1:26300/api/shader-isa`) and exportable dumps.

## 3. Functional Requirements

### FR-1: Independent `voxelc-shader-compiler` Submodule & Backend SPI
- Move compilation, session pooling, classpath/virtual filesystem, cache key, disk artifact cache, and GLSL post-processing out of `dev.voxelc.core.shader` into `voxelc-shader-compiler` with clean subpackages (`api`, `cache`, `backend.refux`, `inspect`).
- Keep `ShaderPackHotReloadBridge` and `ShaderReloadState` in `voxelc-core` depending solely on `voxelc-shader-compiler`'s pure SPI.
- Add an automated architecture/dependency test verifying zero `io.github.refux.slang` imports exist anywhere in `voxelc-core`, `voxelc-adapter`, `voxelc-api`, or `voxelc-agent`.
- Ensure Fabric Jar-in-Jar packaging (`voxelc-adapter`) includes `voxelc-shader-compiler` cleanly.

### FR-2: Two-Tier Compile-Time Optimization (Slang + Specialization Constants)
- **Tier A — Compile-Time Monomorphization (Structure & Operators):**
  - Support virtual configuration module injection (`common/backend_config.slang`) generated from the active `BackendProfile` via the compiler's virtual filesystem overlay, binding concrete `typealias` and `extern static const` implementations.
  - Slang performs full monomorphization, inlining, and dead-code elimination at compile time; cache keys (`ShaderCacheKey`) hash the generated virtual module content alongside source modules and capabilities.
- **Tier B — Vulkan Specialization Constants (Scalar Tuning):**
  - Introduce a typed `SpecializationConstants` descriptor in `voxelc-core` for scalar tuning knobs (e.g., workgroup/batch/tile-split constants that do not alter descriptor layouts) mapped to `[[vk::constant_id(N)]]` in Slang, enabling driver-level constant folding and loop unrolling without triggering Slang recompilation.

### FR-3: Slang `interface` Abstractions (3 Multi-Impl + 2 Reserved Seams)
Eliminate `#if` hardware branching from compute pass shaders (`passes/*.slang`) by introducing zero-overhead Slang `interface` contracts in `shaders/common/`:
1. `IVisBuffer`: Concrete implementations `VisBufferSsbo` (1D `uint64_t` SSBO, golden reference) and `VisBufferImageR64` (2D `R64_UINT` Storage Image).
2. `IHiZQuery`: Concrete implementations `HiZManual4Tap` and `HiZMinmaxSampler`.
3. `ISubgroupMath` / `IPrecisionPolicy`: Concrete implementations for Wave32 fast-path vs generic subgroup/`groupshared` fallback, and `float` (Pascal/strict) vs `half` (`fast_half`).
4. `ILightGrid` *(Reserved single-impl seam)*: `LightGridSsbo` (zero behavior change; prepares for future 3D Texture backend).
5. `IPackedMath` *(Reserved single-impl seam)*: `PackedMathScalar` (zero behavior change; prepares for future `DP4A` backend).

### FR-4: Discrete `BackendProfile` & Initialization-Time Strategy Assembly
- Collapse fragmented capability booleans in `CapabilityEvaluator` into a small, bounded set of discrete `BackendProfile` enum values (e.g., `BASELINE_SSBO`, `IMR_IMAGE64_MINMAX`, `IMR_MODERN_FP16`, `TBDR_LOW_BANDWIDTH`), always keeping `BASELINE_SSBO` as an overridable golden reference.
- Move hardware-variant resource binding/setup branching out of `VulkanFrameExecutor.recordFrame(...)` into initialization-time Strategy objects assembled once from `BackendProfile`.
- Add a cross-module contract test verifying that every Vulkan extension/feature required by any `BackendProfile` in `voxelc-core` is declared in `VoxelCFeatureSets` (preventing silent core/adapter drift).

### FR-5: Layered `voxelc_api.slang` Contract for Future Shader Packs
- **Default Stable Layer:** Expose `voxelcGetFrame()`, `voxelcReadVisBuffer(...)`, `voxelcSampleLightGrid(...)`, `voxelcQueryHiZ(...)` backed by the active `BackendProfile` interfaces so future Shader Packs inherit hardware specializations automatically.
- **Minimal Low-Level Escape Hatch:** Explicitly document and expose only storage-stable handles (`g_Textures` bindless array, `custom_colortex0..7`, G-Buffer targets, read-only `FrameUniforms` value) without leaking mutable internal storage layouts (`visBuffer` SSBO vs Image, `LightGrid` word layout).

### FR-6: Dual-Layer Cross-Vendor Shader Diagnostics & Dump
- **Offline Layer (`voxelc-shader-compiler`, GPU-free):** Emit structured SPIR-V reflection (descriptor bindings, specialization constants, workgroup size, shared memory bytes) and human-readable SPIR-V disassembly usable in CI and headless tests.
- **Runtime Layer (`voxelc-agent`-gated `VK_KHR_pipeline_executable_properties`):**
  - Strictly gated behind `voxelc-api` SPI (`DiagnosticsSpi.isShaderIsaInspectionEnabled()`): returns `false` when `voxelc-agent` is detached (zero overhead, extension not requested, pipeline flags untouched, no capture).
  - When `voxelc-agent` is attached and the physical device supports `VK_KHR_pipeline_executable_properties`: request the extension, create compute pipelines with `CAPTURE_STATISTICS_BIT_KHR | CAPTURE_INTERNAL_REPRESENTATIONS_BIT_KHR`, query `vkGetPipelineExecutablePropertiesKHR` / `StatisticsKHR` / `InternalRepresentationsKHR`, and publish reports via `voxelc-api` to Web Inspector (`127.0.0.1:26300`) for live viewing and dump export.

## 4. Non-Functional Requirements
- **Zero Binary Regression:** All existing `std430` struct `ArrayStride` tests and SPIR-V contract tests must pass unmodified (or with pure import-path updates to `voxelc-shader-compiler`).
- **Zero Detached Agent Overhead:** Running without `-javaagent:voxelc-agent.jar` must incur zero extra Vulkan extension requests, zero pipeline capture flags, and zero per-frame allocations.
- **Code Quality & Duplication:** Maintain Java + Slang duplication `< 3%` (`npx jscpd`), keep source files under ~600 lines, and maintain `> 80%` unit test coverage for new code.
- **Cross-Platform CI:** Full `./gradlew build` and multi-profile SPIR-V compilation matrix (`pascal1070`, `rtx4090`, `intelIrisXe32k`, `armMaliTbdr`) must pass headlessly without a GPU.

## 5. Acceptance Criteria
1. `voxelc-shader-compiler` builds as a standalone Gradle subproject with zero Vulkan/LWJGL/MC dependencies, and zero `io.github.refux.slang` references exist outside `dev.voxelc.compiler.backend.refux`.
2. All compute passes compile cleanly across all discrete `BackendProfile`s via Slang `interface` + virtual config module injection, with zero `#if USE_VIS_R64_IMAGE` / `#if USE_SAMPLER_MINMAX` / `#if USE_FAST_HALF` macros remaining in `passes/*.slang`.
3. Vulkan Specialization Constants are wired into compute pipeline creation and verified by headless unit + SPIR-V reflection tests.
4. Cross-module feature-set parity test passes between `voxelc-core` `BackendProfile` requirements and `voxelc-adapter` `VoxelCFeatureSets`.
5. Offline SPIR-V reflection & disassembly dump works in headless JUnit tests; runtime `VK_KHR_pipeline_executable_properties` capture is verified as no-op when agent is detached and functional via mocked/real SPI when agent is attached.
6. `./gradlew build` and `npx jscpd` (< 3%) pass cleanly.

## 6. Out of Scope
- Modifying frozen `std430` binary layouts (`RasterQuad` 144B -> 64B hot/cold split, `FrameUniforms` SSBO -> UBO migration) — deferred to the immediately following Track.
- Implementing new hardware backends (`LightGrid` 3D Texture, `DP4A` integer dot product, Java 25 FFM `libslang` binding) — enabled cleanly by this Track's seams, implemented in dedicated follow-up Tracks.
- External Shader Pack `.zip`/folder discovery, manifest parsing (`pack.json`), and dynamic `RenderGraph` execution in `VulkanFrameExecutor`.
- `flight_streaming_perf_20261201` terrain streaming optimizations.
