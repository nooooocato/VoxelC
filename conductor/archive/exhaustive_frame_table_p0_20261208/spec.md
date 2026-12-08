# Specification: Priority 0.9 (Pre-Stage-1) — Agent-First Exhaustive `FrameResourceTable`, Pipeline Plumbing De-Shotgunning & SPIR-V `std140`/Matrix-Order Guards

**Track ID:** `exhaustive_frame_table_p0_20261208`  
**Track Type:** Refactor (Pipeline Architecture & Compile-Time Safety Hardening)  
**Governing Decisions:** `[DEC-20261208-01]`, `[DEC-20261207-01]`, `[DEC-20261207-03]`, `[DEC-20261207-04]`, `[DEC-20261207-05]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** `track0_anti_bloat_sanitization_20261207`  
**Priority:** **Priority 0.9** — Executes immediately ahead of `stage1_tile_dispatch_and_blit_opt_20261206` (`#1 Stage 1`) so Stage 1, P4, P5, and Stage 2 land on a flat, compile-time exhaustive resource/activation backbone without mixing 7-layer Java plumbing refactoring into Stage 1's heavy GPU SASS diff.

## 1. Overview
Today, adding a pure internal viewport compute pass touches only 5–7 files, whereas adding a `Set 0` `FRAME_RING` UBO or `GLOBAL_EXTERNAL` handle/texture ripples across **14–18 files and 4 Gradle modules** due to a 7-layer manual pass-through and 6 duplicate `switch (EngineGraphResource)` blocks (`RenderpearlCameraExtractor` -> `GpuRenderSession` -> `FrameDispatchRequest` -> `ViewportResourceSet` hardcoded `FrameRings`/`SkyAndHandRings` -> 17-field `FrameRecordContext` -> `VulkanRenderGraphCommandSink` -> `VulkanFrameDescriptorBinder` & `EngineGlobalDescriptorSet` -> 10-boolean `RenderGraphExecutor.ExecutionParams`). Simultaneously, per-frame `FrameUniforms` assembly allocates transient `float[]` clones, nested `Record` wrappers, and `ByteBuffer.duplicate()` views on the hot path, while `SpirvInspector` (`wc >= 5`) silently misses 0-operand `RowMajor`/`ColMajor` (`wc == 4`) matrix decorations needed before Stage 1 switches `Set 0 [0..2]` to `ConstantBuffer<T>` (`std140`).

Designed specifically for VoxelC's **AI-Agent-first (`rg` + `javac` + `fastTest`, zero IDE LSP, zero `build/generated` hidden codegen)** workflow per `[DEC-20261208-01]`, this track:
1. Replaces the 7-layer `FRAME_RING` / `GLOBAL_EXTERNAL` pass-through chain and 6 downstream `switch` blocks with a package-private, pre-allocated, `slotCount`-parameterized flat primitive-array **`FrameResourceTable`** inside `dev.voxelc.core.vulkan.runtime`, populated exclusively at `VulkanFrameExecutor` entry via a single **`default`-free Java 25 exhaustive `switch (EngineGraphResource)` expression** (`FrameResourceTableFiller`).
2. Replaces hardcoded `FrameRings` / `SkyAndHandRings` named fields in `ViewportResourceSet` with generic `EngineGraphResource.ordinal()`-indexed ring arrays (`StorageClass.FRAME_RING` + `hasHandRing`), upgrades `EngineGlobalDescriptorSet.dirtyMask` from `int` to `long`, and decouples `RuntimeResourceStateTracker` from hardcoded `RESOURCES[ord]` enum indexing via baked per-slot metadata arrays (preserving a zero-bonsai seam for Stage 2/3 `RenderResourceRegistry` `[COUNT .. totalSlots-1]` dynamic slots).
3. Replaces `ExecutionParams`'s 10 telescoping booleans with a **`default`-free exhaustive `switch (ComputePassId)` expression** (`FramePassActivation` -> `long` bitmask), centralizes `FrameUniforms.binAndDebug.z[15:3]` free flag bits in a **`FrameFlagBit`** enum, and eliminates hot-path heap allocations in `FrameUniforms` serialization (`0 B` `ThreadMXBean` across table fill, uniform write, and descriptor bind).
4. Fixes `SpirvInspector` (`wc >= 4`) to capture `OpMemberDecorate RowMajor / ColMajor` and adds reusable `std140` zero-padding + matrix-majorness parity assertions to `ShaderStructLayoutParityTest` ahead of Stage 1's `ConstantBuffer<T>` switch, then promotes the constitutional rules into `conductor/architecture-paradigms.md`.

## 2. Functional Requirements

### FR-1: `slotCount`-Parameterized `FrameResourceTable` & `default`-Free Exhaustive `FrameResourceTableFiller`
- **`FrameResourceTable` (`dev.voxelc.core.vulkan.runtime`, package-private)**:
  - Parameterized by `int slotCount` (`EngineGraphResource.COUNT` in this track: `0` unused slots, `0` dead code; `<= 64` bitmask capacity).
  - Pre-allocated per `(subFrame: WORLD/HAND)` (or per active recording context) using flat primitive arrays (`long[] bufferHandles`, `long[] barrierHandles`, `long[] imageViews`, `long[] samplers`, `int[] imageLayouts`, `int[] mipLevels`, `int[] aspectMasks`, plus `long populatedMask` and `long absentMask`), implementing `RuntimeResourceStateTracker.ResourceHandleTable` directly by `int slot`.
  - Typed write helpers accept `EngineGraphResource` (`bindBuffer`, `bindImage`, `absent`, `bindFallbackImage` — delegating 1-line to `res.ordinal()`) and forbid silent `0L` bindings without explicit `absent(res)` or fallback handle assignment.
- **`FrameResourceTableFiller` (`dev.voxelc.core.vulkan.runtime`, package-private)**:
  - Invoked exclusively inside `VulkanFrameExecutor` (`recordFrame` and `recordHandSubFrame`), keeping World, First-Person Hand, `./gradlew gpuSmoke`, and `.voxelc-repro` (`HeadlessReproRunner`) 100% deterministic through one gateway.
  - Top-level dispatch MUST be a **`default`-free Java 25 `switch (EngineGraphResource)` expression** listing every enum constant in declaration order (never a `switch` statement, never `switch (res.storageClass())`, and never embedding `vulkan.runtime` lambdas into `EngineGraphResource` constructor).
  - Validates `(graphRequiredMask & ~table.populatedMask()) == 0L` before pass execution so any slot required by an active pass but marked `absent` or unpopulated fails fast in L0/debug rather than triggering `VK_ERROR_DEVICE_LOST`.
- **Downstream Collapse & `long dirtyMask`**:
  - Shrink `VulkanFrameExecutor.FrameRecordContext` from 17 flat handle fields down to execution essentials (`cmd`, `pipelines`, `runtime`, `vr`, `target`, `table`, `bindlessDescriptorSet`, `timestampSink` — reusable/zero-alloc).
  - Collapse the nested `FRAME_RING` / `GLOBAL_EXTERNAL` / `bindSampler` / `resolveStorageImageView` `switch` blocks in `VulkanFrameDescriptorBinder` and the 28-line `switch` in `EngineGlobalDescriptorSet.updateAndBind` into direct `FrameResourceTable` lookups.
  - Upgrade `EngineGlobalDescriptorSet.dirtyMask` (and `DescriptorOps.updateDescriptors` signature) from 32-bit `int` (`1 << b`) to 64-bit `long` (`1L << b`).

### FR-2: Generic `FRAME_RING` Allocation in `ViewportResourceSet` & Metadata-Driven `RuntimeResourceStateTracker`
- **`ViewportResourceSet` Ring Generalization**:
  - Extend `EngineGraphResource` metadata for `StorageClass.FRAME_RING` with `boolean hasHandRing` (`true` for `U_FRAME` and `U_SHADING`, `false` for `U_SKY_CLOUD` and `SECTION_ORDER`).
  - Allocate, resize, and destroy all `FRAME_RING` buffers generically by `EngineGraphResource.ordinal()` (`GpuBuffer[COUNT][ringSlots]` for World and Hand) in `ViewportResourceSet` and `VmaVulkanRuntime`, retiring hardcoded named ring fields where callers can query `activeRingBuffer(EngineGraphResource, boolean isHand)`.
- **`RuntimeResourceStateTracker` Slot-Metadata Decoupling**:
  - Replace hardcoded `static final int CAP = EngineGraphResource.COUNT` and direct `RESOURCES[ord]` calls inside `RuntimeResourceStateTracker`'s hot loops with constructor-supplied `slotCount` (defaulting to `EngineGraphResource.COUNT`) and baked compact per-slot metadata arrays (`byte[] slotFlags` encoding `isBuffer`, `isPersistentHiZ`, `isIndirectArgs`, `isUniformBuffer`), while preserving typed `EngineGraphResource` convenience overloads for `primeImage` and `voxelc-debug-core` readback barriers.

### FR-3: Exhaustive `FramePassActivation`, `FrameFlagBit` Registry & Zero-Copy `FrameUniforms` Serialization
- **`FramePassActivation` (`default`-free exhaustive `switch (ComputePassId)` expression)**:
  - Compute a `long activePassMask` (or `shouldExecute` table) over all `ComputePassId` constants via a single `default`-free `switch (passId)` expression, collapsing `RenderGraphExecutor.ExecutionParams` boolean sprawl (`hasStaticGeneralQuads`, `runPhase2`, `dispatchSkyClouds`, `hasVanillaSolidSeed`) into a clean activation mask + numeric dispatch counts (`activeSectionSlots`, `dynamicQuadCount`, `dynamicQuadOffset`, `preservePersistentHiZ`, `outputTarget`). Adding a new `ComputePassId` without defining its activation rule MUST fail `javac` compilation.
- **`FrameFlagBit` Enum**:
  - Define `FrameFlagBit` in `dev.voxelc.core.layout` governing `FrameUniforms.binAndDebug.z` bits (`[0..2]` existing flags + `[3..15]` reserved free bits), with L0 bit-uniqueness and Slang constant-parity checks.
- **Zero-Allocation `FrameUniforms` Direct Buffer Writer**:
  - Consolidate `RenderpearlCameraExtractor` World/Hand `FrameUniforms` writing to serialize directly into pre-allocated little-endian `ByteBuffer` staging buffers (eliminating per-frame `new float[16]`, `new float[24]`, `CameraBlock` `.clone()`, nested record allocations, and `VulkanRenderGraphCommandSink.patchFrameFlags` `src.duplicate()` heap views — patching `binAndDebug.z` flags via indexed `putInt(offset, value)` with `0 B` allocation). Keep immutable `FrameUniforms` record/builder intact for cold-path unit tests and `.voxelc-repro` inspection.

### FR-4: `SpirvInspector` Matrix-Majorness Fix, `std140` L1 Parity Guard & Documentation Promotion
- **`SpirvInspector` (`voxelc-shader-compiler`)**:
  - Fix `OP_MEMBER_DECORATE` parsing (`SpirvInspector.java:210`) to handle `wc >= 4` zero-operand decorations (`DECORATION_ROW_MAJOR = 4`, `DECORATION_COL_MAJOR = 5`) and expose member matrix majorness on `ShaderReflection.StructMember`.
- **L1 `ShaderStructLayoutParityTest` & `ArchitectureBoundaryGuardTest`**:
  - Add reusable `std140`-compatibility and matrix-majorness assertions in `ShaderStructLayoutParityTest` verifying that `FrameUniforms` (`272B`), `ShadingUniforms` (`80B`), and `SkyCloudUniforms` (`320B`) maintain 16-byte-aligned member offsets (`Offset % 16 == 0`), `0` implicit padding holes (`std140 == std430`), and expected `MatrixStride == 16` + `RowMajor`/`ColMajor` orientation.
  - Add an `ArchitectureBoundaryGuardTest` rule forbidding `voxelc-adapter` from importing `FrameResourceTable` / `FrameResourceTableFiller`, plus an AST/source guard ensuring `FrameResourceTableFiller` and `FramePassActivation` contain no `default ->` catch-all in their exhaustive enum switches.
- **Constitution & Roadmap Alignment**:
  - Promote the *Source-Resident Exhaustive Table Dispatch & In-Memory Shader Expansion* invariant (`[DEC-20261208-01]`) into `conductor/architecture-paradigms.md`, update `[DEC-20261208-01]`'s delivery vehicle note in `conductor/decisions/ACTIVE.md`, and update `stage1_tile_dispatch_and_blit_opt_20261206` (`spec.md` / `plan.md`) prerequisite baseline to reference `exhaustive_frame_table_p0_20261208`.

## 3. Non-Functional Requirements
- **Zero GPU Silicon / ABI Regression (`0%` Tax)**: Zero changes to emitted SPIR-V binaries, descriptor bindings, VGPR/SGPR counts, LDS bytes, or live GPU pass execution timings (`./gradlew gpuSmoke` bit-identical behavior).
- **Deterministic `0 B` Steady-State Hot-Path Allocation**: `ThreadMXBean` (`AllocationAssertions`) in `integrationTest` MUST measure `0 B` heap allocation per steady-state frame across `FrameUniforms` direct ByteBuffer writing, `FrameResourceTableFiller`, `EngineGlobalDescriptorSet.updateAndBind`, `VulkanFrameDescriptorBinder`, and `RenderGraphExecutor`.
- **Zero Architectural Bonsai (`§1.5`)**: Legacy duplicate switches, 17-field `FrameRecordContext`, and superseded `ExecutionParams` boolean constructors MUST be deleted in the same track (zero `@Deprecated` shims, zero unwired production classes).

## 4. Acceptance Criteria
1. Adding a synthetic enum constant in L0 probe tests / compile verification proves `FrameResourceTableFiller` (`EngineGraphResource`) and `FramePassActivation` (`ComputePassId`) are exhaustive `default`-free switch expressions, and L0 probe tests report exact missing slot names when unpopulated.
2. `SpirvInspectorTest` verifies `DECORATION_ROW_MAJOR` / `DECORATION_COL_MAJOR` (`wc == 4`) extraction, and `ShaderStructLayoutParityTest` asserts `std140 == std430` 16B alignment + matrix majorness across `FrameUniforms`, `ShadingUniforms`, and `SkyCloudUniforms`.
3. `integrationTest` `ThreadMXBean` zero-allocation audit passes (`0 B/frame`) covering the end-to-end `FrameUniforms` direct writer + `FrameResourceTableFiller` + `RenderGraphExecutor` recording loop.
4. `ArchitectureBoundaryGuardTest` enforces zero `FrameResourceTable*` imports in `voxelc-adapter`, zero unwired core classes, and zero intra-module package cycles (`repoAtlas` `arch-cycles == 0`).
5. `./gradlew build repoAtlas gpuSmoke` and 8-module `npx jscpd` (`< 3%`) pass with `0` VVL errors and `0` VMA leaks.

## 5. Out of Scope
- Switching `Set 0 [0..2]` from `VK_DESCRIPTOR_TYPE_STORAGE_BUFFER` to `VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER` (`ConstantBuffer<T>`), modifying `.slang` shader logic, or introducing dual-slot `visBufferRing` / `HandTileRoi` (strictly deferred to `#1 Stage 1`).
- Introducing any Gradle `buildSrc`, `annotationProcessor` (APT), or `build/generated/**` code generator (`[DEC-20261207-03]`, `[DEC-20261208-01]`).
- Wiring `RenderResourceRegistry` into active frame execution before `#4 Stage 2` (`prev_*`) and `#5 Stage 3` (`custom_colortex0..7`).
