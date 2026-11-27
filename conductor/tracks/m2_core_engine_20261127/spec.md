# Track 2 Specification: M2 Core Engine Subsystems

## Goal

Implement all pure-Java and Slang subsystems of `voxelc-core` with zero `net.minecraft.*`, `com.mojang.*`, Fabric, or `voxelc-agent` dependencies, verified by GPU-free JUnit 5 tests, SPIR-V 1.5 / GLSL 460 shader contract tests, and the `< 3%` `jscpd` duplication gate.

## Scope

### Phase 1 — Hardware Probing, Capability Evaluation, Adaptive Solver & `TerrainConfig`
- `CapabilityEvaluator` enforcing precedence `DISABLED_BY_USER -> UNSUPPORTED_BACKEND -> MISSING_INT64_ATOMICS -> INIT_FAILED -> ACTIVE` while tracking optional `shaderSharedInt64Atomics`, `bindlessTextures`, and `subgroupSizeControl`.
- `VulkanPhysicalDeviceProber` (gating `SubgroupSizeControlProperties` on `hasVk13 || extensions.contains(VK_EXT_SUBGROUP_SIZE_CONTROL)`), `OpenClInfoReader`, `OpenClDeviceProber` (degrading gracefully on `UnsatisfiedLinkError | NoClassDefFoundError | Throwable`), and `VulkanOpenClDeviceMatcher` (`UUID -> LUID -> PCI BDF -> Vendor+name`).
- `GpuArchitectureTier` (`TBDR`, `IMR_DISCRETE`, `IMR_INTEGRATED`, `OTHER`) and `AdaptiveParameterSolver` (32x32 locked tile topology; Desktop IMR vs Mobile TBDR thresholds for Nanite micro-quads, split heavy tiles, Larrabee/translucent shared-memory batches; VRAM-safe caps `maxSetupQuads <= 4,194,304`, `maxResidentSections <= 16,384`).
- `TerrainConfig` enforcing all Spec 3.6 bounds, `applyAutoBaseline()`, and preserving startup-only fields on `resetDefaults()`.
- Shared `HardwareProbeFixtures` (`rtx4090()`, `pascal1070()`, `intelIrisXe32k()`, `armMaliTbdr()`) in `testFixtures`.

### Phase 2 — VMA Region Arena, Stream 0 Greedy Mesher, `CutoutAlphaMask` & Material/Bindless Registries
- `RegionArenaAllocator`, `ArenaEvictionHelper`, `SectionSortOrder` (isolated 16 KiB `MemoryStack` chunks), `DynamicQuadRingBuffer`, and `StagingTransferBuffer`.
- `VoxelCoords` and `GreedyMesher` (gated on `solidVoxelCount > 0`, buried 6-solid fast-skip, 64-bit merge key).
- `CutoutAlphaMaskRegistry`, `MaterialTable` (with pack-reload compaction), `BindlessTextureRegistry` (4,096 slots, slot 0 pinned, 3-frame deferred reclamation), and `DynamicAnimRegistry`.

### Phase 3 — Vulkan Compute Dispatch Template & RenderGraph
- `DescriptorPlan` / `DescriptorPlanBuilder`, `ComputePassId`, `ComputePipelineRegistry`, `ComputeDispatchTemplate`, `VulkanComputePipelineHandle`, and `CounterReadbackLedger`.
- `RenderGraph` (9 stages, `BEFORE`/`REPLACE`/`AFTER` hooks, backward liveness pruning), `BarrierPlanner` (intra-pass duplicate coalescing), `RenderResourceRegistry` (format-change reallocation), and `Sync2BarrierEmitter`.

### Phase 4 — All 11 Slang Compute Passes, `resolve.slang` & Async Hot-Reload
- All 11 `shaders/passes/*.slang` passes matching Spec 3.4 Set 0/1 bindings, plus `shaders/resolve.slang` (GLSL 460 with `_0` suffix stripping).
- `ShaderReloadState` and `ShaderPackHotReloadBridge` with Path A fallback and bindless layout transition reload trigger.
