# Track 1 Implementation Plan: M1 Contracts, Binary Layouts & Slang Common Library

## Phase 1: `voxelc-api` SPI & Routing Contracts [checkpoint: 6c1eb0d]

- [x] Initialize Conductor Track 1 (`conductor/index.md`, `conductor/tracks.md`, `conductor/tracks/m1_contracts_20261127/*`) (`5067a0f`)
- [x] Write failing JUnit 5 tests (Red phase) for `DebugViewMode`, `RenderStageId`, `ShaderPackHookDescriptor`, `HardwareSnapshot`, `FrameTelemetryRecord`, and `DiagnosticsSpi` (`6c1eb0d`)
- [x] Implement `DebugViewMode` (10 modes, exact cycle order, `shaderModeId`, blit branch, depth write, auto vanilla suppression, translucent dispatch, cycling helpers) (`6c1eb0d`)
- [x] Implement `RenderStageId`, `ShaderPackHookDescriptor`, `HardwareSnapshot`, and `FrameTelemetryRecord` (`6c1eb0d`)
- [x] Implement `TelemetrySink`, `DetailedHudProvider`, `ControlHostBridge`, `GpuDiagnosticsReader` (`MemorySegment`), `DiagnosticsProvider`, and `DiagnosticsSpi` with zero-alloc no-op defaults, `ServiceLoader` discovery, and explicit `premain` registration (`6c1eb0d`)
- [x] Run `:voxelc-api:test` and confirm all Phase 1 tests pass (Green phase) (`6c1eb0d`)
- [x] Independent verification: `@verifier` audits `voxelc-api` against Spec 1/3.1/3.2/3.6, runs `:voxelc-api:test` and `jscpd` (`6c1eb0d`)

## Phase 2: `voxelc-core` CPU/GPU Binary Layouts & Codecs [checkpoint: 2706909]

- [x] Write failing JUnit 5 tests for `PrimId`, 64-bit `VisBuffer`, `QuadData`, `SectionMeta`, `GeneralQuad`, `EdgeEq`, `RasterQuad`, `TileWorkItem`, `MaterialEntry`, `MaterialVariant`, `DynamicAnimFrame`, `CutoutAlphaMask`, `FrameUniforms`, `ShadingUniforms`, and auxiliary pools (`2706909`)
- [x] Implement `dev.voxelc.core.layout.*` binary layouts, bitfield codecs, and unified constants (`MAX_RESIDENT_SECTIONS = 16,384`, `MAX_RASTER_QUADS = 4,194,304`) (`2706909`)
- [x] Run `:voxelc-core:test --tests "dev.voxelc.core.layout.*"` and confirm all Phase 2 tests pass (`2706909`)
- [x] Independent verification: `@verifier` audits `dev.voxelc.core.layout` byte offsets/bitfields against Spec 2.x/5.2, runs layout tests and `jscpd` (`2706909`)

## Phase 3: Slang Common Library, Compiler & SPIR-V `ArrayStride` Contracts [checkpoint: 13a66ae]

- [x] Author all 9 `shaders/common/*.slang` modules and `shaders/api/voxelc_api.slang` with all Section 5.1 bug fixes (`13a66ae`)
- [x] Implement `SlangShaderCompiler` (`dev.voxelc.core.shader`) and `SpirvTestAssertions` (`dev.voxelc.testutil`) (`13a66ae`)
- [x] Write and pass SPIR-V 1.5 probe compilation & `OpDecorate ArrayStride` tests (`8`, `16`, `24`, `32`, `48`, `64`, `80`, `144`, `256`) under both `USE_SHARED_INT64_ATOMICS=1` and `USE_SHARED_INT64_ATOMICS=0` (`13a66ae`)
- [x] Independent verification: `@verifier` audits Slang shaders & SPIR-V stride assertions against Spec 2.x/3.4/5.1/6.1, runs shader tests and `jscpd` (`13a66ae`)
