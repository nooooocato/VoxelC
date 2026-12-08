# Implementation Plan: Priority 0.9 (Pre-Stage-1) — Agent-First Exhaustive `FrameResourceTable`, Pipeline Plumbing De-Shotgunning & SPIR-V `std140`/Matrix-Order Guards

## Phase 1: Generic `FRAME_RING` Allocation, Slot-Metadata `RuntimeResourceStateTracker`, `FrameResourceTable` & Exhaustive `FrameResourceTableFiller`
*Goal: Eliminate hardcoded ring fields, 17-field `FrameRecordContext`, and 6 downstream `EngineGraphResource` switch blocks by routing all frame handles through a `slotCount`-parameterized `FrameResourceTable` populated by a single `default`-free Java 25 exhaustive `switch (EngineGraphResource)` expression at `VulkanFrameExecutor` entry.*

- [x] Task: Generalize `StorageClass.FRAME_RING` (`hasHandRing`) in `EngineGraphResource` / `ViewportResourceSet` / `VmaVulkanRuntime` and decouple `RuntimeResourceStateTracker` onto `slotCount` + compact per-slot metadata (`byte[] slotFlags`) (badb223)
  - [x] Write failing L0 unit tests (`ViewportResourceSetTest`, `RuntimeResourceStateTrackerTest`) verifying generic `ordinal()`-indexed World/Hand ring lookup (`U_FRAME`/`U_SHADING` with Hand ring, `U_SKY_CLOUD`/`SECTION_ORDER` World-only) and custom `slotCount > EngineGraphResource.COUNT` dynamic slot barrier tracking without `RESOURCES[ord]` index-out-of-bounds
  - [x] Implement `EngineGraphResource.hasHandRing()`, ordinal-indexed ring arrays in `ViewportResourceSet` & `VmaVulkanRuntime`, and `byte[] slotFlags` metadata baking in `RuntimeResourceStateTracker` while retiring superseded named ring accessors
- [~] Task: Implement package-private `FrameResourceTable(int slotCount)` + `default`-free exhaustive `FrameResourceTableFiller`, upgrade `EngineGlobalDescriptorSet.dirtyMask` to `long`, and collapse `FrameRecordContext`, `VulkanFrameDescriptorBinder`, and `EngineGlobalDescriptorSet` switches
  - [~] Write failing L0 unit tests (`FrameResourceTableTest`, `EngineGlobalDescriptorSetTest`, `VulkanFrameExecutorTest`) covering: (a) probe validation naming any unpopulated required `EngineGraphResource` slot and distinguishing explicit `absent(res)` from `0L` omission; (b) `long dirtyMask` bit positions `>= 31` without 32-bit shift wrap-around; (c) World, Hand, and headless recording determinism through `VulkanFrameExecutor`
  - [ ] Implement `FrameResourceTable` (implementing `RuntimeResourceStateTracker.ResourceHandleTable` by `int slot`) and `FrameResourceTableFiller` (top-level `default`-free `switch (EngineGraphResource)` expression in declaration order + `(requiredMask & ~populatedMask) == 0L` check)
  - [ ] Collapse `VulkanFrameExecutor.FrameRecordContext` (17 -> 8 core fields), replace the 4 `switch` blocks in `VulkanFrameDescriptorBinder` and 28-line `switch` in `EngineGlobalDescriptorSet.updateAndBind` with `FrameResourceTable` lookups, and delete dead legacy plumbing in the same commit
- [ ] Task: Phase 1 Verification & Checkpoint (Refer to `workflow.md`: `./gradlew fastTest contractTest gpuSmoke`)

## Phase 2: Exhaustive `FramePassActivation`, `FrameFlagBit` Registry & Zero-Allocation `FrameUniforms` Direct Buffer Serialization
*Goal: Replace `ExecutionParams` boolean sprawl with a `default`-free exhaustive `switch (ComputePassId)` activation mask, govern `binAndDebug.z` bits via `FrameFlagBit`, and achieve `0 B` steady-state heap allocation across `FrameUniforms` writing and table binding.*

- [ ] Task: Introduce `default`-free exhaustive `FramePassActivation` (`switch (ComputePassId)`) and slim `RenderGraphExecutor.ExecutionParams`
  - [ ] Write failing L0 unit tests (`FramePassActivationTest`, `RenderGraphExecutorTest`) verifying exact World/Hand `ComputePassId` activation bitmasks across `DebugViewMode`, Phase-2 skip, Sky/Cloud toggle, Stream 1/2 residency, and `VanillaSolidSeed` states
  - [ ] Implement `FramePassActivation` via a single `default`-free `switch (passId)` expression, refactor `RenderGraphExecutor` and `VulkanFrameExecutor` to consume `activePassMask`, and remove legacy telescoping boolean constructors on `ExecutionParams`
- [ ] Task: Add `FrameFlagBit` enum (`binAndDebug.z[0..15]`) and zero-copy `ByteBuffer` `FrameUniforms` writer across `FrameUniformsLayout`, `RenderpearlCameraExtractor`, `GpuRenderSession`, and `VulkanRenderGraphCommandSink`
  - [ ] Write failing L0/L2 tests (`FrameFlagBitTest`, `RenderpearlCameraExtractorTest`, and `@Tag("integration")` `ThreadMXBean` `0 B` steady-state allocation audit) asserting bit non-collision, byte-for-byte parity between direct `ByteBuffer` serialization and `FrameUniforms.builder().build()`, and `0 B` heap allocation across 100 steady-state World+Hand uniform write + `patchFrameFlags` + `FrameResourceTableFiller` iterations
  - [ ] Implement `FrameFlagBit` and direct `ByteBuffer` `FrameUniforms` writers (eliminating per-frame `new float[16]`, `new float[24]`, `CameraBlock` `.clone()`, and `VulkanRenderGraphCommandSink.patchFrameFlags` `src.duplicate()`)
- [ ] Task: Phase 2 Verification & Checkpoint (Refer to `workflow.md`: `./gradlew fastTest integrationTest gpuSmoke`)

## Phase 3: `SpirvInspector` Matrix-Majorness Fix, L1 `std140` & Architecture Boundary Guards, Constitution Promotion & Final Sign-Off
*Goal: Close the `wc == 4` `RowMajor`/`ColMajor` blind spot in `SpirvInspector`, lock L1 `std140` and exhaustive-switch CI guards ahead of Stage 1, and sync architectural governance documents.*

- [ ] Task: Fix `SpirvInspector` (`wc >= 4` `DECORATION_ROW_MAJOR` / `DECORATION_COL_MAJOR`) and add `std140` zero-padding + matrix-majorness assertions to `ShaderStructLayoutParityTest`
  - [ ] Write failing unit & `@Tag("contract")` tests (`SpirvInspectorTest`, `ShaderStructLayoutParityTest`) asserting extraction of `wc == 4` `OpMemberDecorate RowMajor (4)` / `ColMajor (5)` decorations and verifying `Offset % 16 == 0`, `0` implicit `std140` padding waste, and expected `MatrixStride == 16` + matrix majorness across `FrameUniforms` (`272B`), `ShadingUniforms` (`80B`), and `SkyCloudUniforms` (`320B`)
  - [ ] Update `SpirvInspector` and `ShaderReflection.StructMember` in `voxelc-shader-compiler` and wire the L1 `std140`/matrix-majorness checks in `ShaderStructLayoutParityTest`
- [ ] Task: Add `ArchitectureBoundaryGuardTest` exhaustive-table & package-isolation rules, promote `[DEC-20261208-01]` into `conductor/architecture-paradigms.md`, align `ACTIVE.md` & `Stage 1` baseline docs, and execute full 5-tier quality gates
  - [ ] Write failing `@Tag("contract")` rules in `ArchitectureBoundaryGuardTest` banning `FrameResourceTable*` / `FramePassActivation` imports in `voxelc-adapter` and banning `default` arms in `FrameResourceTableFiller` / `FramePassActivation` enum switch expressions
  - [ ] Update `conductor/architecture-paradigms.md` (§1 *Source-Resident Exhaustive Table Dispatch & In-Memory Shader Expansion*), align `[DEC-20261208-01]` in `conductor/decisions/ACTIVE.md` and prerequisite notes in `conductor/tracks/stage1_tile_dispatch_and_blit_opt_20261206/{spec.md,plan.md}`
  - [ ] Run `./gradlew repoAtlas`, 8-module `npx jscpd` (`< 3%`), `./gradlew build`, and `./gradlew gpuSmoke` (`0` VVL errors, `0` VMA leaks, `arch-cycles == 0`)
- [ ] Task: Phase 3 Verification & Checkpoint (Refer to `workflow.md`)
