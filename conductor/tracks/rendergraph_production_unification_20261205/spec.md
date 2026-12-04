# Specification: RenderGraph Production Unification & Core Runtime Slimming (Track B)

**Track Type:** Architectural Refactor  
**Dependencies:** Requires Track A (`arch_paradigms_and_p0_stabilization_20261205`). Runs in parallel with Tracks C and D.

## 1. Overview
Complete the four missing production capabilities in `voxelc-core/rendergraph/` so that VoxelC's default engine pipeline (World main frame, two-phase Hi-Z, Sky/Clouds, and First-Person Hand sub-frame) executes directly on declarative `RenderGraph` + `Sync2BarrierEmitter`. Eliminate the zero-caller `ComputeDispatchTemplate` and copy-pasted procedural executor paths, and decompose oversized runtime/arena classes (`VulkanFrameExecutor`, `VmaVulkanRuntime`, `VmaRegionArena`, `ViewportResourceSet`) into clean immutable request DTOs and cohesive components.

## 2. Functional Requirements

### FR-B1: Complete `RenderGraph` Production Modeling
1. **Transient Compute Resource Catalog**: Extend `CanonicalResource` / `EngineGraphResource` to include intermediate compute pipeline buffers (`RasterQuadBuffer`, `TileCounts`, `TileIndices`, `HeavyTileWorkItems`, `IndirectDispatchArgs`, `DynamicQuads`, etc.) alongside the 17 canonical resources.
2. **Dynamic & Conditional `DispatchRule`**: Support per-frame dynamic workgroup counts (`activeSectionSlots`, `dynamicQuadCount`), conditional pass gating (`blit_general`, Hi-Z Phase 2, `sky_and_clouds`, debug overlay), and per-mip Hi-Z dispatch loops.
3. **Pass Execution & Telemetry Binding**: Link `RenderPassSpec` to `ComputePassId`, `DescriptorPlan`, and `VulkanTimestampProfiler.Pass`, formally adding `ENV_SKY_CLOUDS` and `HAND_SUBFRAME` GPU timestamp instrumentation.
4. **SubGraph Reuse**: Support composable graph presets / sub-graphs so World and First-Person Hand share the exact same raster + shading node machinery without procedural duplication.

### FR-B2: Live Production Cutover & Dual-Track Elimination
1. **Thin `RenderGraph`-Driven `VulkanFrameExecutor`**: Refactor `VulkanFrameExecutor` (705 lines -> `< 400` lines) to accept immutable `FrameDispatchRequest` and `HandSubFrameRequest` DTOs, removing the 18/19/20-arg `recordFrame` telescoping overloads and the copy-pasted 17-arg `recordDynamicSubFrame`.
2. **Unified Sync2 Barriers**: Emit all compute pass barriers through `BarrierPlanner` + `Sync2BarrierEmitter` (supporting both VK 1.3 core and `VK_KHR_synchronization2`).
3. **Retire `ComputeDispatchTemplate`**: Migrate any non-redundant assertions from `ComputeDispatchAndDescriptorPlanTest` to real `RenderGraph` + `DescriptorPlan` contracts and delete the zero-caller `ComputeDispatchTemplate.java` (336 lines).
4. **Fix `VulkanDynamicQuadRing` & `DynamicQuadRingBuffer`**: Replace the single pending-copy slot in `VulkanDynamicQuadRing` (which silently overwrites earlier un-flushed World copies when Hand sub-frame uploads follow) with a multi-region pending copy queue or explicit un-flushed guard, fix the unsafe `isDirect()` buffer assumption, and clean stale parameter names (`materialId`, `animAndFlags`) in `DynamicQuadRingBuffer`.

### FR-B3: Runtime, Viewport & Arena Decomposition
1. **Split `VmaVulkanRuntime` & `ViewportResourceSet`**: Remove duplicate `vkDevice()`/`vmaAllocator()` helpers in `VmaVulkanRuntime` (644 lines -> `< 600` lines); split `ViewportResourceSet` (24 fields) into nested World / Sky / Hand resource sub-records and remove the null-passing 21-arg compatibility constructor.
2. **Replace Telescoping Upload/Uniform Signatures**: Introduce `SectionUploadPayload` for `VmaRegionArena.uploadSection` (splitting `VmaRegionArena` 609 lines -> `< 600` lines), restructure `SkyAndCloudUniformsLayout` (69 flat fields) into grouped sub-records/Builder, and remove the dangerous zero-sidecar `SectionMetaLayout.computeSortedBounds` fallback overload.

## 3. Non-Functional Requirements & Acceptance Criteria
- **Zero Per-Frame Heap Allocation**: Compiled `CompiledRenderGraph` and `BarrierPlan` objects are cached and reused across frames, recompiling only on viewport/mode/pack changes.
- `ComputeDispatchTemplate` completely removed; `VulkanFrameExecutor`, `VmaVulkanRuntime`, and `VmaRegionArena` all `< 600` lines.
- All `./gradlew build` tests and `npx jscpd < 3%` pass.
- Live `:voxelc-adapter:runClientWithAgent` with Vulkan Validation Layers enabled reports zero synchronization/layout hazards, and `/api/metrics` reports `ENV_SKY_CLOUDS` and `HAND_SUBFRAME` GPU pass timestamps.

## 4. Out of Scope
- Shader Pack loader UI or Path B/C deferred G-Buffer passes (only the unified engine `RenderGraph` runtime is delivered here).
- Refactoring `voxelc-adapter` Mixin/lifecycle classes (Track C) or Slang shader files (Track D).
