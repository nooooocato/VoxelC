# Implementation Plan: Large Java File Modularization & Responsibility Decoupling

## Phase 1: Render Package Decoupling (`VoxelCLiveRenderer` & `VoxelCGpuBridge`)

- [ ] Task: Extract `CompiledPipelineBundle` and `ShaderPipelineManager`
  - [ ] Identify existing shader compilation, macro-building, and hot-reload tests referencing `VoxelCLiveRenderer` / `VoxelCGpuBridge`, and add unit tests for `ShaderPipelineManager` state transitions (`UNINITIALIZED` -> `COMPILING_SHADERS` -> `READY` / `FALLBACK_ERROR`, seamless reload)
  - [ ] Extract `CompiledPipelineBundle` (including `PrebuiltComputeHolder`) into a top-level class in `dev.voxelc.adapter.render`
  - [ ] Extract `ShaderPipelineManager` consolidating `compileAllShaders`, `buildComputeCompileMacros`, `ShaderArtifactCache` setup, async pre-warm, hot-reload polling, and compute pipeline pre-building
  - [ ] Migrate affected tests directly to `ShaderPipelineManager` / `CompiledPipelineBundle` and verify `./gradlew test` passes

- [ ] Task: Extract `SectionUploadController` and relocate Renderpearl handle helpers
  - [ ] Update/add unit tests targeting `SectionUploadController` for dual-budget drain (`drainWithDualBudget`), Chebyshev eviction distance, and quad/occupancy/light/biome buffer packing
  - [ ] Extract `SectionUploadController` from `VoxelCGpuBridge` (including scratch buffers, `pack*` helpers, `drainAndUploadSections`, `uploadCompletedSection`)
  - [ ] Relocate `tryUnwrapVkDevice`, `tryUnwrapCommandBuffer`, and `unwrapVulkanDevice` into the dedicated Renderpearl adapter helper

- [ ] Task: Converge `VoxelCLiveRenderer` and `VoxelCGpuBridge`
  - [ ] Wire `VoxelCLiveRenderer` to delegate shader lifecycle to `ShaderPipelineManager` and remove migrated fields/methods while keeping takeover gating and adaptive viewport caching inline
  - [ ] Update `VoxelCGpuBridge.executeFrame(...)` to accept `RenderTarget mainTarget` and `boolean diffCompare` as parameters, removing direct `Minecraft.getInstance()` / `VoxelCClientMod` calls
  - [ ] Verify both classes are under 600 lines and run `./gradlew test`

- [ ] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 2: Terrain Coordinator Concurrency Isolation (`TerrainCoordinator`)

- [ ] Task: Write unit tests for `CameraSectionPriorityQueue`
  - [ ] Add unit tests covering camera-direction priority scoring (`priorityScore`), coordinate deduplication, stale section filtering (`isStaleSection`), and batch pop/requeue under concurrent updates (Red phase)

- [ ] Task: Extract `CameraSectionPriorityQueue` and converge `TerrainCoordinator`
  - [ ] Implement `CameraSectionPriorityQueue` in `dev.voxelc.adapter.world` with a private lock protecting the heap, camera state, and `queuedByCoord`
  - [ ] Refactor `TerrainCoordinator` to delegate priority queuing/scoring to `CameraSectionPriorityQueue` while retaining executor pools, `worldEpoch`, and backpressure watermarks
  - [ ] Verify `TerrainCoordinator` is under 600 lines and run `./gradlew test` (Green phase)

- [ ] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 3: Lightweight Vulkan Boilerplate Extraction & Final Verification

- [ ] Task: Simplify `VulkanFrameExecutor` using `VulkanSync2`, `FrameRecordContext`, and `DescriptorPlan`
  - [ ] Add/verify unit tests in `voxelc-core` validating `DescriptorPlan`-driven resource resolution for all 11 compute passes (Red/Green check)
  - [ ] Move `emit*Barrier`, `initImageBarrier`, and `transitionToFinalLayout` helpers into `VulkanSync2`
  - [ ] Introduce `FrameRecordContext` inside `VulkanFrameExecutor` and replace manual `long[]` SSBO/sampler arrays with `ComputePassId.descriptorPlan()`-driven binding
  - [ ] Verify `VulkanFrameExecutor` is under 600 lines and run `./gradlew :voxelc-core:test`

- [ ] Task: Simplify `VmaVulkanRuntime`
  - [ ] Extract `ViewportResources` and its allocation/destruction helpers into `ViewportResourceSet` in `dev.voxelc.core.vulkan.runtime`
  - [ ] Extract `VmaSlabOps` into package-private `VmaStagingSlabOps`
  - [ ] Verify `VmaVulkanRuntime` is under 600 lines and run `./gradlew :voxelc-core:test`

- [ ] Task: Full Quality Gate & Real-GPU Smoke Verification
  - [ ] Run `./gradlew build` and confirm all GPU-free unit and SPIR-V contract tests pass
  - [ ] Run `npx jscpd voxelc-api voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` and verify duplication < 3%
  - [ ] Audit all Java files in the repository to confirm none exceed 600 lines
  - [ ] Run `./gradlew :voxelc-adapter:runClient` for real-GPU rendering smoke verification

- [ ] Task: Phase Verification & Checkpoint (Refer to workflow.md)
