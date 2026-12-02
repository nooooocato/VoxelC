# Specification: Large Java File Modularization & Responsibility Decoupling

## 1. Overview
Refactor the 5 Java source files in VoxelC that currently exceed 600 lines (`VoxelCLiveRenderer`, `VoxelCGpuBridge`, `TerrainCoordinator`, `VulkanFrameExecutor`, and `VmaVulkanRuntime`). The goal is to eliminate god-object responsibility overload, cyclic dependencies, and mixed concurrency primitives while preserving static type safety, IDE navigability, and a low cognitive load across packages.

## 2. Functional Requirements

### FR-1: Render Package Decoupling (`dev.voxelc.adapter.render`)
- **FR-1.1 (`CompiledPipelineBundle`)**: Extract `CompiledPipelineBundle` (including its `SpecializationConstants` / `BackendProfile` metadata and `PrebuiltComputeHolder`) from `VoxelCLiveRenderer` into a top-level type `CompiledPipelineBundle` to break the `VoxelCGpuBridge -> VoxelCLiveRenderer` reverse dependency.
- **FR-1.2 (`ShaderPipelineManager`)**: Consolidate shader compilation (`compileAllShaders`, `buildComputeCompileMacros`, Tier B `SpecializationConstants` derivation), disk artifact cache wiring, async pre-warm, hot-reload state machine (`PipelineState`, `HotReloadBridge`, `reloadInFlight`, `pendingShaderReload`, `shaderRecompileCount`), and prebuilt compute pipeline management into `ShaderPipelineManager`.
- **FR-1.3 (`SectionUploadController`)**: Consolidate dual-budget section drain/upload throttling (`drainAndUploadSections`, `drainWithDualBudget`, `uploadCompletedSection`, `chebyshevDistXz`) and CPU-side `ByteBuffer` packing (`packVoxelQuads`, `packGeneralQuads`, `packOccupancy`, `packLightGrid`, `packBiomePalette`, scratch buffers) into `SectionUploadController`.
- **FR-1.4 (`VoxelCLiveRenderer` & `VoxelCGpuBridge` Convergence)**:
  - Keep takeover readiness gating and adaptive viewport parameter caching inside `VoxelCLiveRenderer` to avoid file explosion (target total files in `dev.voxelc.adapter.render` <= 9-10).
  - Relocate Renderpearl handle unwrapping (`tryUnwrapVkDevice`, `tryUnwrapCommandBuffer`, `unwrapVulkanDevice`) to the dedicated Renderpearl adapter helper.
  - Inject `RenderTarget mainTarget` and `boolean diffCompare` into `VoxelCGpuBridge.executeFrame(...)` to remove direct `Minecraft.getInstance()` / `VoxelCClientMod` coupling.

### FR-2: Terrain Coordinator Concurrency Isolation (`dev.voxelc.adapter.world`)
- **FR-2.1 (`CameraSectionPriorityQueue`)**: Extract camera-relative scoring (`priorityScore`, `distanceSqToCamera`), stale section culling (`isStaleSection`), deduplication (`queuedByCoord`), and the priority heap (`backgroundHeap`) from `TerrainCoordinator` into `CameraSectionPriorityQueue` guarded by its own private lock.
- **FR-2.2 (`TerrainCoordinator` Convergence)**: Restrict `TerrainCoordinator` to executor pool lifecycle (`mesherPool`, `priorityPool`), `worldEpoch` invalidation, backpressure watermarks (`inFlightCount`, `pendingUploadCount`, `pendingUploadBytes`), and result queues.

### FR-3: Lightweight Vulkan Boilerplate Extraction (`dev.voxelc.core.vulkan.runtime`)
- **FR-3.1 (`VulkanFrameExecutor` Simplification)**:
  - Introduce `FrameRecordContext` to eliminate long repeated parameter lists (`cmd`, `pipelines`, `runtime`, `vr`, `target`, `dynBuf`, `atlasView`/`atlasSmp`, `lmView`/`lmSmp`, `bindlessDescriptorSet`) across `recordXxx` helpers.
  - Merge `VulkanFrameExecutor`'s local synchronization2 barrier helpers (`emit*Barrier`, `initImageBarrier`, `transitionToFinalLayout`) into the existing `VulkanSync2`.
  - Drive per-pass descriptor binding directly from `ComputePassId`'s existing `DescriptorPlan` (single source of truth), replacing duplicated manual `DescriptorScratch` `.ssbo(...)`/`.sampler(...)` chains while preserving zero-allocation `DESCRIPTOR_SCRATCH` reuse and static sequential pass recording in pure Java.
- **FR-3.2 (`VmaVulkanRuntime` Simplification)**:
  - Extract `ViewportResources` and its allocation, destruction, and deferred frame-retirement helpers (`retiredViewportResources`, `destroyViewportResourcesSet`) into `ViewportResourceSet`.
  - Extract `VmaSlabOps` into package-private `VmaStagingSlabOps`.

### FR-4: Clean Test & Interface Migration
- Migrate package-private static helper methods (`drainWithDualBudget`, `buildComputeCompileMacros`, `compileAllShaders`, etc.) directly to their new owning classes without leaving forwarding wrapper methods in old classes.
- Update corresponding unit, reflection, and source-scanning contract tests (`WiringVerificationTest`, `DualBudgetUploadTest`, `PerQuadHiZCullingContractTest`, `ResolveTargetPortTest`, `ShadingAndLightGridContractTest`, `Tier1MicroArchContractTest`, etc.) to target the new owning classes directly.

## 3. Non-Functional Requirements & Guardrails
- **Module Boundaries**: Preserve all `AGENTS.md` module rules (`voxelc-core` must never import `net.minecraft.*`, `com.mojang.*`, Fabric API, or `voxelc-agent`).
- **Binary & Shader Contracts**: Zero changes to frozen `std430` GPU struct layouts (`v2_types.slang` and Java counterparts) or shader outputs.
- **File Size Target**: All 5 refactored primary classes reduced below 600 lines (target ~380-500 lines each).
- **Code Duplication**: `npx jscpd` duplication across Java and Slang remains strictly `< 3%`.
- **Java 25 Conventions**: Follow `conductor/code_styleguides/java.md` with concise Javadoc on new public/package-private types.

## 4. Acceptance Criteria
1. Every refactored phase passes `./gradlew test` (all GPU-free unit and SPIR-V contract tests green).
2. Final codebase passes `./gradlew build` and the `npx jscpd` `< 3%` duplication gate.
3. None of the 5 target Java files exceed 600 lines.
4. Manual real-GPU smoke check via `./gradlew :voxelc-adapter:runClient` launches and renders terrain without regressions or crashes.

## 5. Out of Scope
- Replacing the core 11-pass Vulkan compute pipeline with JSON configuration or a dynamic RenderGraph (deferred to future Shader Pack tracks).
- Altering runtime rendering behavior, shader algorithms, or performance tuning heuristics.
- Splitting `DiagnosticsSpiBridge` (644 lines) and `RenderpearlResolveBridge` (642 lines), which are deferred from this track.
- Functional changes planned in `native_visibility_compute_opt_20261202` (recommended to execute after this modularization track).
