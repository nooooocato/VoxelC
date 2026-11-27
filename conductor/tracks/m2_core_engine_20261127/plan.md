# Track 2 Implementation Plan: M2 Core Engine Subsystems

## Phase 1: Hardware Probing, Capability Evaluation, Adaptive Solver & `TerrainConfig` [checkpoint: 45ac38c]

- [x] Initialize Conductor Track 2 (`conductor/tracks.md`, `conductor/tracks/m2_core_engine_20261127/*`) (`3cb028c`)
- [x] Write failing JUnit 5 tests (Red phase) for `CapabilityEvaluator`, `VulkanPhysicalDeviceProber`, `OpenClDeviceProber`, `VulkanOpenClDeviceMatcher`, `AdaptiveParameterSolver`, `TerrainConfig`, and `HardwareProbeFixtures` (`45ac38c`)
- [x] Implement `dev.voxelc.core.hardware.*` (`CapabilityEvaluator`, `GpuArchitectureTier`, `PciBusInfo`, `VulkanPhysicalDeviceInfo`, `OpenClDeviceInfo`, `VulkanPhysicalDeviceProber`, `OpenClInfoReader`, `OpenClDeviceProber`, `VulkanOpenClDeviceMatcher`, `AdaptiveParameterSolver`) (`45ac38c`)
- [x] Implement `dev.voxelc.core.config.TerrainConfig` and `dev.voxelc.testutil.HardwareProbeFixtures` (`45ac38c`)
- [x] Run `:voxelc-core:test --tests "dev.voxelc.core.hardware.*" --tests "dev.voxelc.core.config.*"` and confirm all Phase 1 tests pass (Green phase) (`45ac38c`)
- [x] Independent verification: `@verifier` audits Phase 1 against Spec 3.6/4.1/5.2/5.3/6.2/6.3, runs tests and `jscpd` (`45ac38c`)

## Phase 2: Arena, Stream 0 Greedy Mesher, `CutoutAlphaMask` & Material/Bindless Registries [checkpoint: 37edb6e]

- [x] Implement `dev.voxelc.core.arena.*` (`RegionArenaAllocator`, `ArenaEvictionHelper`, `VmaBufferFactory`, `VmaRegionArena`, `DynamicQuadRingBuffer`, `StagingTransferBuffer`) (`37edb6e`)
- [x] Implement `dev.voxelc.core.meshing.*` (`VoxelCoords`, `SectionSnapshot`, `GreedyMesher`) (`37edb6e`)
- [x] Implement `dev.voxelc.core.material.*` (`CutoutAlphaMaskRegistry`, `MaterialTable`, `BindlessTextureRegistry`, `DynamicAnimRegistry`) (`37edb6e`)
- [x] Implement shared `testFixtures` (`RecordingArenaPoolBackend`, `RecordingBindlessBackend`, `FakeDynamicQuadRingBackend`, `StubRegionSource`) and pass JUnit 5 tests (`37edb6e`)
- [x] Independent verification: `@verifier` audits Phase 2, runs tests and `jscpd` (`37edb6e`)

## Phase 3: Vulkan Compute Dispatch Template & RenderGraph [checkpoint: f471ac8]

- [x] Implement `dev.voxelc.core.vulkan.compute.*` (`DescriptorPlan`, `ComputePassId`, `ComputePipelineRegistry`, `ComputeDispatchTemplate`, `ComputePipelineHandle`, `SectionSortOrder`) and `dev.voxelc.core.telemetry.*` (`VulkanTimestampProfiler`, `CounterReadbackLedger`) (`f471ac8`)
- [x] Implement `dev.voxelc.core.rendergraph.*` (`RenderGraph`, `BarrierPlanner`, `RenderResourceRegistry`, `Sync2BarrierEmitter`) (`f471ac8`)
- [x] Pass all compute, rendergraph, and telemetry JUnit 5 tests (`f471ac8`)
- [x] Independent verification: `@verifier` audits Phase 3, runs tests and `jscpd` (`f471ac8`)

## Phase 4: All 11 Slang Compute Passes, `resolve.slang` & Async Hot-Reload [checkpoint: 55d2ee0]

- [x] Implement all 11 `shaders/passes/*.slang` compute passes and `shaders/resolve.slang` (`55d2ee0`)
- [x] Implement `ShaderReloadState` and `ShaderPackHotReloadBridge` (`55d2ee0`)
- [x] Pass SPIR-V 1.5 (all 11 passes, `raster_larrabee` under both `USE_SHARED_INT64_ATOMICS=0/1`) and GLSL 460 (`resolve.slang`) contract tests (`55d2ee0`)
- [x] Independent verification: `@verifier` audits Phase 4, runs tests and `jscpd` (`55d2ee0`)
