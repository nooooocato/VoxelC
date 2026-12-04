# Specification: Adapter Hexagonal 4-Port Boundary, Root Runtime & Explicit Lifecycle FSM (Track C)

**Track Type:** Architectural Refactor  
**Dependencies:** Requires Track A (`arch_paradigms_and_p0_stabilization_20261205`). Runs in parallel with Tracks B and D.

## 1. Overview
Align `voxelc-adapter` with VoxelC's 4-Port hexagonal boundary (`HostWorldPort`, `HostModelPort`, `HostGraphicsPort`, `HostClientPort` defined in Track A), eliminate scattered mutable `static` global state in favor of an instantiated `VoxelCClientRuntime` root container, consolidate Mixins behind a thin `ClientFrameLifecycleBridge`, formalize Stream 2 / First-Person Hand capture as an explicit FSM (`DynamicFrameCaptureSession`), decouple resource reload / world-switch orchestration onto an ordered `ClientLifecycleParticipant` bus, and prevent out-of-order `compileSync` overrides in `TerrainCoordinator`.

## 2. Functional Requirements

### FR-C1: Instantiated Root Container, Thin Mixin ACL & 4-Port Convergence
1. **4-Port Hexagonal Convergence**: Implement `HostWorldPort`, `HostModelPort`, `HostGraphicsPort`, and `HostClientPort` in `voxelc-adapter` and retire the 5 legacy port interfaces (`TerrainWorldPort`, `FrameRenderPort`, `DynamicSubmissionPort`, `ResolveTargetPort`, `VulkanBackendPort`).
2. **Renderpearl Handle Consolidation**: Move all `com.mojang.renderpearl.backend.vulkan.*` handle unwrapping (currently duplicated across 4 classes) into the `HostGraphicsPort` backend implementation package, closing the temporary Renderpearl allowlist in `ArchitectureBoundaryGuardTest` to zero violations.
3. **`VoxelCClientRuntime` Root Container**: Move mutable static frame/runtime state out of `VoxelCClientMod`, `RenderpearlCameraExtractor`, `SkyAndCloudExtractor`, and `Stream2FeatureCapture` into an instantiated `VoxelCClientRuntime`; remove dead fields (`inWorldRender`, `initialCatchUpFrames`, `consecutiveDrainedFrames`).
4. **Thin Mixin Forwarder**: Route `LevelRendererMixin`, `GameRendererMixin`, `CloudRendererMixin`, etc., through a single `ClientFrameLifecycleBridge` with one authoritative per-frame viewport source (eliminating 3 inconsistent width/height sources and renaming `LevelRendererMixin`'s stale `renderClouds` parameter to `hasPostEffects`).

### FR-C2: Explicit Stream 2 / First-Person Hand FSM
1. **`DynamicFrameCaptureSession` FSM**: Replace the 11 mutable static fields in `Stream2FeatureCapture` and 7 scattered `finishCaptureForFrame()` calls with an explicit state machine: `IDLE -> WORLD_3D -> WORLD_FLUSHED -> FIRST_PERSON_HAND -> IDLE`.
2. **Pool & Classifier Decomposition**: Split `Stream2FeatureCapture` (617 lines) into `DynamicFrameCaptureSession`, `Stream2PipelineClassifier`, and `Stream2ConsumerPool`, keying pooled consumers by `(RenderType, BatchConfig)` so shared `RenderType` instances do not overwrite active batches.

### FR-C3: Ordered Lifecycle & Resource Reload Bus
1. **`ClientResourceReloadCoordinator` & `ClientLifecycleParticipant`**: Decouple `F3+T` / mipmap / world-unload handling from `BindlessTextureRegistry` slot 0 side effects using Fabric resource reload hooks + an atlas-handle guard independent of `liveBindlessBackend`.
2. **Ordered Participant Sequence & Real Frame Index**: Ensure reload notifies `VoxelCRegistrySync`, `BindlessTextureRegistry`, `TierATextureArrayPoolManager`, `SkyAndCloudExtractor`, `RenderpearlCameraExtractor`, and `TerrainCoordinator` in deterministic order without clobbering same-frame sky capture; make `syncBlockAtlasPin(long frameIndex)` a pure descriptor sync receiving the authoritative `frameIndex` (eliminating `VoxelCGpuBridge` dropping its boolean return and preventing premature 3-frame deferred descriptor reclamation).

### FR-C4: Section Versioning, Packing Deduplication & Class Slimming
1. **Per-Section Sequence Guard**: Add per-section `AtomicLong` sequence numbers in `TerrainCoordinator` so stale background packing completions never overwrite newer `compileSync` edits; separate `sync` edits from the ordinary 2ms priority budget cap; move `installSectionCompileHook` out of `VoxelCRegistrySync`.
2. **Deduplication & Parallel-List Elimination**: Introduce `Stream1QuadList` to enforce lockstep `GeneralQuad` / `StaticGeneralLodSidecar` invariants across the 8 world extraction classes; make `SectionUploadController` reuse `BackgroundSectionPacker.pack(...)` when `packed == null`; hoist `encodeOct16Normal` into `voxelc-core`; fix `SkyAndCloudExtractor`'s hardcoded `0.8f` cloud alpha, magic `400L` period, per-frame celestial atlas lookup churn, and shared failure log latch; switch `VanillaFluidQuadBridge` emissive detection to `blockState.getLightEmission()`.
3. **Decompose Oversized Adapter Classes**: Split `VoxelCGpuBridge` (730 lines), `TerrainCoordinator` (665 lines), `VoxelCLiveRenderer` (653 lines), and `RenderpearlCameraExtractor` (612 lines) to stay `< 600` lines each.

## 3. Non-Functional Requirements & Acceptance Criteria
- `ArchitectureBoundaryGuardTest` passes with zero Renderpearl allowlist entries remaining.
- Unit tests verify FSM transition guards, non-bindless resource reload triggering, ordered lifecycle callbacks (preserving same-frame sky state), and per-section sequence rejection of stale background builds.
- All refactored `voxelc-adapter` classes `< 600` lines; `npx jscpd < 3%`.
- Live `:voxelc-adapter:runClientWithAgent` verifies `F3+T` reloads, world switches, `F8`/`F10` Diff View, pistons/`compileSync`, particles, first-person hand, and sky/clouds without regression.

## 4. Out of Scope
- Clipmap `LOD 0..5`, COW `PalettedContainer.copy()` streaming, and `.vclod` disk caching (`world_streaming_lod_v4_20261203` consumes these 4 ports later).
- NeoForge/Forge Gradle subprojects or Slang shader edits (Track D).
