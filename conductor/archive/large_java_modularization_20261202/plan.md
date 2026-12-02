# Implementation Plan: Large Java File Modularization & Responsibility Decoupling

## Phase 1: Render Package Decoupling (`VoxelCLiveRenderer` & `VoxelCGpuBridge`)

- [x] Task: Extract `CompiledPipelineBundle` and `ShaderPipelineManager` (cecf331)
  - [x] Identify existing shader compilation, macro-building, and hot-reload tests referencing `VoxelCLiveRenderer` / `VoxelCGpuBridge`, and add unit tests for `ShaderPipelineManager` state transitions (`UNINITIALIZED` -> `COMPILING_SHADERS` -> `READY` / `FALLBACK_ERROR`, seamless reload)
  - [x] Extract `CompiledPipelineBundle` (including `PrebuiltComputeHolder`) into a top-level class in `dev.voxelc.adapter.render`
  - [x] Extract `ShaderPipelineManager` consolidating `compileAllShaders`, `buildComputeCompileMacros`, `ShaderArtifactCache` setup, async pre-warm, hot-reload polling, and compute pipeline pre-building
  - [x] Migrate affected tests directly to `ShaderPipelineManager` / `CompiledPipelineBundle` and verify `./gradlew test` passes

- [x] Task: Extract `SectionUploadController` and relocate Renderpearl handle helpers (3d0c582)
  - [x] Update/add unit tests targeting `SectionUploadController` for dual-budget drain (`drainWithDualBudget`), Chebyshev eviction distance, and quad/occupancy/light/biome buffer packing
  - [x] Extract `SectionUploadController` from `VoxelCGpuBridge` (including scratch buffers, `pack*` helpers, `drainAndUploadSections`, `uploadCompletedSection`)
  - [x] Relocate `tryUnwrapVkDevice`, `tryUnwrapCommandBuffer`, and `unwrapVulkanDevice` into the dedicated Renderpearl adapter helper

- [x] Task: Converge `VoxelCLiveRenderer` and `VoxelCGpuBridge` (3ea911c)
  - [x] Wire `VoxelCLiveRenderer` to delegate shader lifecycle to `ShaderPipelineManager` and remove migrated fields/methods while keeping takeover gating and adaptive viewport caching inline
  - [x] Update `VoxelCGpuBridge.executeFrame(...)` to accept `RenderTarget mainTarget` and `boolean diffCompare` as parameters, removing direct `Minecraft.getInstance()` / `VoxelCClientMod` calls
  - [x] Verify both classes are under 600 lines and run `./gradlew test`

- [x] Task: Phase Verification & Checkpoint (3ea911c)

## Phase 2: Terrain Coordinator Concurrency Isolation (`TerrainCoordinator`)

- [x] Task: Write unit tests for `CameraSectionPriorityQueue` (881c9b9)
  - [x] Add unit tests covering camera-direction priority scoring (`priorityScore`), coordinate deduplication, stale section filtering (`isStaleSection`), and batch pop/requeue under concurrent updates (Red phase)

- [x] Task: Extract `CameraSectionPriorityQueue` and converge `TerrainCoordinator` (881c9b9)
  - [x] Implement `CameraSectionPriorityQueue` in `dev.voxelc.adapter.world` with a private lock protecting the heap, camera state, and `queuedByCoord`
  - [x] Refactor `TerrainCoordinator` to delegate priority queuing/scoring to `CameraSectionPriorityQueue` while retaining executor pools, `worldEpoch`, and backpressure watermarks
  - [x] Verify `TerrainCoordinator` is under 600 lines and run `./gradlew test` (Green phase)

- [x] Task: Phase Verification & Checkpoint (881c9b9)

## Phase 3: Lightweight Vulkan Boilerplate Extraction & Final Verification

- [x] Task: Simplify `VulkanFrameExecutor` using `VulkanSync2`, `FrameRecordContext`, and `DescriptorPlan` (1f28b53)
  - [x] Add/verify unit tests in `voxelc-core` validating `DescriptorPlan`-driven resource resolution for all 11 compute passes (Red/Green check)
  - [x] Merge `VulkanFrameExecutor`'s local `emit*Barrier`, `initImageBarrier`, and `transitionToFinalLayout` helpers into the existing `VulkanSync2`, and update source-scanning contract tests (`ShadingAndLightGridContractTest`, `Tier1MicroArchContractTest`)
  - [x] Introduce `FrameRecordContext` inside `VulkanFrameExecutor` (holding `cmd`, `pipelines`, `runtime`, `vr`, `target`, `dynBuf`, atlas/lightmap views & samplers, and `bindlessDescriptorSet`) and replace manual `DescriptorScratch` `.ssbo(...)`/`.sampler(...)` chains with `ComputePassId.descriptorPlan()`-driven zero-alloc binding
  - [x] Verify `VulkanFrameExecutor` is under 600 lines and run `./gradlew :voxelc-core:test`

- [x] Task: Simplify `VmaVulkanRuntime` (7589784)
  - [x] Extract `ViewportResources` and its allocation, destruction, and deferred frame-retirement helpers (`retiredViewportResources`, `destroyViewportResourcesSet`) into `ViewportResourceSet` in `dev.voxelc.core.vulkan.runtime`, and update `PerQuadHiZCullingContractTest` / `ResolveTargetPortTest`
  - [x] Extract `VmaSlabOps` into package-private `VmaStagingSlabOps`
  - [x] Verify `VmaVulkanRuntime` is under 600 lines and run `./gradlew :voxelc-core:test`

- [x] Task: Full Quality Gate & Real-GPU Smoke Verification (4c79205)
  - [x] Run `./gradlew build` and confirm all GPU-free unit and SPIR-V contract tests pass
  - [x] Run `npx jscpd voxelc-api voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` and verify duplication < 3%
  - [x] Audit the 5 target Java files and all newly extracted files to confirm none exceed 600 lines (`DiagnosticsSpiBridge` and `RenderpearlResolveBridge` at ~640 lines are deferred)
  - [x] Run `./gradlew :voxelc-adapter:runClient` for real-GPU rendering smoke verification

- [x] Task: Phase Verification & Checkpoint (4c79205)

## Phase: Review Fixes
- [x] Task: Apply review suggestions ade10eb
