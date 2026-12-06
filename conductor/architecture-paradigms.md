# VoxelC Architecture Paradigms Constitution (6-Module Software Engineering Standard)

> **Status**: Authoritative Architecture Standard  
> **Scope**: All 6 Gradle modules (`voxelc-api`, `voxelc-texture`, `voxelc-shader-compiler`, `voxelc-core`, `voxelc-adapter`, `voxelc-agent`) and Slang shaders (`voxelc-core/src/main/resources/assets/voxelc/shaders/`).

---

## 1. Core Engineering Laws

1. **Dependency Inversion & Platform-Independent Contract Foundation (`voxelc-api`)**
   - `voxelc-api` is the sole pure JDK 25 shared contract foundation for both external SPIs (Mods, Shader Packs, Diagnostics Agent) and internal cross-module decoupling (4-Port host boundary and shared value objects).
   - Zero external runtime dependencies (no LWJGL, Vulkan, JOML, SLF4J, Minecraft, or Fabric) and zero mutable business state.
   - Native Vulkan handles cross `voxelc-api` as primitive `long` handles; LWJGL-typed dispatchable handle wrappers (`VkDevice` preserving extension `VKCapabilities`) live strictly in `voxelc-core` (`VulkanHostGraphicsPort extends HostGraphicsPort`).

2. **Declarative Render Pipeline Orchestration (`RenderGraph` + `RenderGraphExecutor` + `VulkanSync2` as Single Source of Truth)**
   - The engine's default pipelines (World, Two-Stage SPD Hi-Z Phase 1/2, Sky/Clouds, and First-Person Hand sub-frame) and future Shader Pack hooks MUST execute through the same declarative `RenderGraph` + zero-allocation `RenderGraphExecutor` + `Sync2BarrierEmitter` (`-> VulkanSync2`) infrastructure.
   - Maintaining parallel "procedural production executor + test-only declarative abstraction" dual tracks is strictly prohibited.
   - Conditional pass skipping MUST reconcile barriers and image layouts against a zero-allocation flat `RuntimeResourceStateTracker` (never indexing blindly into static RAR-elided `BarrierBatch`es when passes are skipped at runtime).

3. **Data-Oriented Hot Paths + Type-Safe Value Object Boundaries (*Make Illegal States Unrepresentable*)**
   - Per-pixel, per-quad, and per-section hot loops remain flat, zero-allocation, data-oriented (`ByteBuffer` / primitive arrays / `std430` layouts).
   - Across method and module boundaries, raw `int` bit-overload traps and 10+ parameter telescoping overloads MUST be replaced by strongly-typed immutable value objects and request DTOs (e.g., `PackedTextureHandle` with private constructor + explicit factories, `FrameDispatchRequest`, `HandSubFrameRequest`, `SectionUploadPayload`, `Stream1QuadList`).

4. **Hexagonal Adapter ACL, Zero Mutable Global State, Authoritative Viewport & Explicit FSM**
   - Minecraft and Renderpearl dependencies MUST stay confined behind thin 1-line Mixin forwarders (`ClientFrameLifecycleBridge`), the 3-layer flattened adapter orchestration (`ClientFrameLifecycleBridge` -> `VoxelCClientRuntime` + `ClientLifecycleBus` + `ResourcePackAssetContext` -> `ClientFramePipeline` + `FrameContext` + `GpuRenderSession`), and the 4-Port boundary (`HostWorldPort`, `HostModelPort`, `HostGraphicsPort`, `HostClientPort`).
   - All `voxelc-adapter` runtime and resource-pack state MUST be owned by a single instantiated root container (`VoxelCClientRuntime` + `ResourcePackAssetContext`) rather than scattered mutable `static` fields or `.shared()` singletons (the sole permitted static reference is `ClientFrameLifecycleBridge`'s volatile pointer to the active `VoxelCClientRuntime`).
   - Per-frame transient data (reusable `Matrix4f` projections, current-frame frustum planes, viewport, camera/sky snapshots, quad counts, adaptive parameters) MUST flow through a reusable zero-allocation `FrameContext` with stateless pure extractors (`RenderpearlCameraExtractor`, `SkyAndCloudExtractor` keeping only cross-frame texture slot caching) and a single current-frame-frustum section drain in Stage 1 (`onBeforeLevelRender`, with Frame-0 catch-up fallback in Stage 2 only when the arena was not yet initialized).
   - Per-frame viewport dimensions MUST come from a single authoritative source (`mainRenderTarget.width/height`); iconified (`0x0`) windows MUST short-circuit frame dispatch cleanly without reallocating GPU viewport targets to `1x1`.
   - Multi-phase dynamic capture (Stream 2 / First-Person Hand) MUST run on a complete Finite State Machine (`DynamicFrameCaptureSession`):
     - Normal full cycle: `IDLE -> WORLD_3D -> WORLD_FLUSHED -> FIRST_PERSON_HAND -> IDLE`.
     - Valid non-throwing short-circuits: `IDLE -> IDLE` (disabled/pre-ready/non-bindless), `WORLD_FLUSHED -> IDLE` (when hand is skipped in `F8` debug views, `F1`/`F5`/spectator, or cancelled HUD), `IDLE --beginFirstPersonHand()--> IDLE` (gracefully rejected if `WORLD_3D` did not run in the same `frameIndex`, preventing mid-frame takeover corruption), and universal `{*} --endFrameOrAbort()--> IDLE` at `renderLevel` RETURN / throwable / world unload.
   - Cold-path 1-to-N events (`onResourceReload`, idempotent `onWorldUnload`, `onChunkUnload`, `onConfigChanged`) MUST run synchronously outside `LevelRenderer.render` on the ordered `ClientLifecycleBus` (with Participant #1 advancing `TerrainCoordinator.worldEpoch` first and `ResourcePackAssetContext` reloading strictly on `onResourceReload`, never on `onWorldUnload`). Fallback block-atlas handle diff detection runs strictly at Stage 0 (frame boundary, top of `onBeforeLevelRender`) — never mid-frame.

5. **Vertical Slice Evolution Discipline (Zero "Architectural Bonsai")**
   - Every newly introduced abstraction MUST be wired into the live production path and retire the legacy path it replaces within the same campaign. Zero-caller production abstractions and permanent `@Deprecated` compatibility shims are forbidden (except explicitly documented paused-track staging classes listed in Section 5).

6. **Automated CI Fitness Functions vs. Observational Repo Atlas & Code Review Discipline**
   - **Hard CI Gates (`build` / `contractTest` / `integrationTest` & Quality Gates)**:
     - Comment- and string/text-block-stripped AST/token import isolation across all 6 modules (`src/main`, `src/client`, `src/test`, `src/testFixtures`).
     - `com.mojang.renderpearl.backend.vulkan.*` confined strictly to `dev.voxelc.adapter.backend.vulkan` (`HostGraphicsPort` impl + tests) and `@Mixin`/`@Accessor` types in `dev.voxelc.adapter.mixin` (required by SpongePowered Mixin).
     - Direct `vkCmdPipelineBarrier2` / `vkCmdPipelineBarrier2KHR` / `VK10.vkCmdPipelineBarrier` calls prohibited anywhere outside `VulkanSync2` (and `Sync2BarrierEmitter`).
     - SPIR-V descriptor & `OpName` parity (`ShaderDescriptorBindingParityTest`), field-level `OpMemberDecorate Offset` + `ArrayStride` parity (`ShaderStructLayoutParityTest`), static shader budgets (`ShaderStaticMetricsReportTest`: `0/0` register spills, offline `ptxas <= 76` for hot passes), `ThreadMXBean` `0 B` hot-path allocation & `DebugAllocator` zero-leak checks (`integrationTest`), and 6-module duplication (`npx jscpd < 3%`).
   - **Observational Repo Atlas & Code Review Radar (`./gradlew repoAtlas`, Non-Blocking)**:
     - Files `>= 800` lines (plus `600–799` watchlist) are surfaced in `build/reports/atlas/large-files.md` as a **soft review warning** for `conductor-review` (never a hard CI failure, preventing artificial companion-class splitting).
     - PMD 7 design complexity hotspots (`CognitiveComplexity`, `CyclomaticComplexity`, `ExcessiveParameterList`, `NPathComplexity`) and ArchUnit 1.4.1 intra-module package cycle radar (`arch-cycles.md`) run in observational mode to guide refactoring without blocking commits.
     - Prohibit mutable `static` global state in business/render classes and copy-pasted multi-pass executors; target live Vulkan driver ISA (`/api/shader-isa` & `gpuSmoke`) `<= 64` VGPRs where practical without spilling.

---

## 2. Six-Module Paradigm Matrix

| Module | Primary Paradigm | Package Layout & Key Boundaries | Forbidden Anti-Patterns |
| :--- | :--- | :--- | :--- |
| **`voxelc-api`** | Pure JDK 25 Shared Contract Foundation (SPI + Value Objects + Zero-Alloc `NO_OP`) | `dev.voxelc.api` (external Mod/ShaderPack/Agent SPIs); `dev.voxelc.api.host` (internal cross-loader 4-Port); `dev.voxelc.api.contract` (`PackedTextureHandle`) | Importing LWJGL/Vulkan/JOML/SLF4J/MC/Fabric; public raw-`int` constructors on bit-packed handles; `600–799` watchlist / `>=800` soft review bridge files |
| **`voxelc-texture`** | Stateless Offline Processing Pipeline (Pure Stages + Immutable Artifacts + Cache Port) | Depends only on `voxelc-api` + `lwjgl-ktx`/`lwjgl-core` + SLF4J; pure batch/progressive stages | Depending on Vulkan, VMA, JOML, Minecraft, Fabric, or `voxelc-core`; coupling to live GPU runtime state |
| **`voxelc-shader-compiler`** | Compiler Frontend/Backend Adapter + Virtual Overlay + Immutable Artifacts | `io.github.refux.slang` strictly confined to `dev.voxelc.compiler.backend.refux` | Depending on Vulkan, LWJGL, JOML, Minecraft, `voxelc-api`, `voxelc-core`, `voxelc-texture`, or `voxelc-adapter` |
| **`voxelc-core` (Java)** | Declarative `RenderGraph` + DOD Layouts/Arenas + Immutable Request DTOs | Programs against `dev.voxelc.api.host` (`VulkanHostGraphicsPort`); unifies World/Sky/Hand execution via `RenderGraphExecutor`; centralizes Sync2 barriers in `VulkanSync2` | Importing MC/Fabric/Renderpearl/`voxelc-adapter`/`voxelc-texture`/`voxelc-agent`/`refux.slang`; bypassing `VulkanSync2`; telescoping 15–65 arg constructors; 0-caller dead abstractions |
| **`voxelc-core` (Slang)** | Orthogonal Layering + Compile-Time Polymorphism + Fast/Slow Path Separation | `v2_types.slang` (pure POD + bitfields) -> `material_eval.slang` (texture/anim/binding) -> `chain_lod.slang` / `cutout_lod.slang` -> `lighting_fog.slang` / `general_quad_resolve.slang` / `general_shading.slang` (re-exported via `shading_common.slang` facade) | Full-table scans or UV-guessing hacks; dead sampler bindings; dragging heavy bindless/anim logic into Stream 0 hot loops; `float` bit-pun for subnormal integers; `0/0` spill violations or `ptxas > 76` on hot passes |
| **`voxelc-adapter`** | Hexagonal 4-Port Implementation + Instantiated Root Container + Thin Mixin ACL + Complete FSM | `VoxelCClientRuntime` root instance; Mixins 1-line forward to `ClientFrameLifecycleBridge`; Renderpearl Vulkan handles confined to `dev.voxelc.adapter.backend.vulkan` (+ `adapter.mixin`); `ClientLifecycleParticipant` bus | Mutable `static` fields in business classes; Mixins calling multiple utilities directly; multiple inconsistent viewport sources; mid-frame dimension-switch resets; reload detection via Bindless Slot 0 |
| **`voxelc-agent`** | Zero-Intrusion Sidecar Observability Agent (Class-File API / `ScopedValue` / FFM / Lock-Free Ring / Schema HTTP) | Depends only on `voxelc-api` + JDK 25 APIs; zero overhead when detached | JFR/LWJGL/JOML/SLF4J dependency; coupling to `voxelc-core` or `voxelc-adapter` |

---

## 3. Shader Resource & Performance Guardrails

- **Live Driver ISA & Occupancy Target**: Keep hot compute kernels `<= 64` VGPRs in `/api/shader-isa` wherever achievable, and inspect decoded theoretical **Occupancy % / Active Blocks per SM / Limiter (`Regs` / `LDS` / `SGPR` / `MaxBlocks`)** across NVIDIA (Pascal–Blackwell), AMD (GCN5 / RDNA2–4 Wave32 & Wave64), and Intel Xe/Arc via `GpuOccupancyModel` (honest `UNMODELED` fallback on Apple/mobile TBDR/unknown GPUs).
- **Cross-Vendor SGPR, Intel GRF & Local Scratch Decoding**: Enforce `0` explicit spill/scratch across all clean passes and fail on any Intel `Spill count > 0`. On NVIDIA Vulkan drivers, `Local Memory Size` sets high-32-bit flag `0x10_0000_0000`; always decode `val & 0xFFFFFFFFL` (`DriverIsaMetrics`) and calibrate tight Pascal `sm_61` baselines (`16/96/144/160 B`) vs cross-vendor `<= 256 B` scratch headroom for the 4 known dynamic-local-array passes (`BLIT_VOXEL`, `QUAD_SETUP*`). On AMD targets, enforce `SGPR <= 106` cap on RDNA (`<= 96` soft) and `<= 102` cap on GCN (`<= 80` ref).
- **Offline `ptxas`, SPIR-V SFU & Optional `rga` Gate**: Enforce `0/0` register spills across all passes and `ptxas <= 76` registers for hot path budgets (`CLEAR`, `QUAD_SETUP`, `TILE_PREFIX_SUM`, `TILE_SCATTER`, `RASTER_LARRABEE`, `HIZ_BUILD`, `BLIT_VOXEL`, `ENV_SKY_CLOUDS` [`<= 64`], `BLIT_GENERAL`, `DEBUG_BLIT`), while keeping specialized heavy passes (`QUAD_SETUP_GENERAL` [`<= 96`], `QUAD_SETUP_DYNAMIC` [`<= 104`], `RASTER_LARRABEE_CUTOUT` [`<= 96`], `RASTER_TRANSLUCENT` [`<= 96`]) strictly `0/0` spill within bounded budgets; track static SPIR-V `SFU Ops` (`GLSL.std.450` opcodes 13–32) and optional `rga` RDNA stats.
- **Runtime Non-Automatable PMU Triage**: Dynamic hardware metrics that cannot be reliably asserted offline (Branch Divergence, Barrier Stall, LDS Bank Conflicts, Coalescing, L1/L2 Hit Rate, Sync2 Bubbles) are surfaced in Web Inspector (`/api/gpu-profile` + Nsight Graphics / AMD RGP counter checklist).
- **Metric Decision Priority**: `Live Fixed-View GPU Pass ms > Nsight/RGP Hardware PMU > Live Vulkan Driver ISA (/api/shader-isa & gpuSmoke) > Offline ptxas/rga Trends > Static SPIR-V Counts` (manual `runClientVvl` / `runClientWithAgent` remains authoritative for visual correctness and real-scene performance).
- **On-Demand Sidecar Reads & Zero-Binding Chain Stretch**: Bind `StaticGeneralLodSidecar` (`staticGeneralLodSidecars`) in `QUAD_SETUP_GENERAL`, `BLIT_GENERAL`, `RASTER_TRANSLUCENT` (replacing dead `hiZSampler`), and `DEBUG_BLIT`, guarding all reads with `!isDynamic && hasGeneralLodSidecar(gq)` and wave-coalescing where uniform so non-sidecar / Stream 2 quads incur zero sidecar bandwidth; carry 4-bit `(spanU - 1, spanV - 1)` in `RasterQuad` so `RASTER_LARRABEE_CUTOUT` tiles stretched chains in LDS with zero extra bindings.

---

## 4. Five-Track Refactoring DAG & Parallel Swarm File-Ownership Protocol

```text
[Track A: arch_paradigms_and_p0_stabilization_20261205]     (Serial Prerequisite: Constitution + CI Gates + 7 P0 Fixes + Frozen API/Core Contracts)
        ├──> [Track B: rendergraph_production_unification_20261205]          (Parallel 1: Core RenderGraphExecutor Cutover & Runtime/Arena Slimming)
        ├──> [Track C: adapter_hexagonal_lifecycle_refactor_20261205]        (Parallel 2: Adapter 4-Port, VoxelCClientRuntime, Complete FSM & Reload Bus)
        └──> [Track D: shader_modularization_and_sidecar_cleanup_20261205]   (Parallel 3: On-Demand Sidecar, Chain Stretch, Slang Split & VGPR Guard)
                      └──> [Track E: convergence_cutover_and_deadcode_sweep_20261205] (Serial Convergence: Adapter->DTO Cutover, Shim Deletion, Dead-Code Audit & VVL Torture Gate)
                                    └──> Resume: [dual_tier_texture_contract_p0_20261204 (Phase 3/4)] & [world_streaming_lod_v4_20261203]
```

### Disjoint Write-Ownership Rules During Parallel Phase (`B // C // D`)
To guarantee **zero Git merge conflicts** and independently green `./gradlew build` runs across parallel Swarm workers after Track A completes:
1. **Track B Write Scope**: Exclusively `voxelc-core/src/{main,test,testFixtures}/java/**` **except** `ComputePassId.java` and `voxelc-core/src/test/java/dev/voxelc/core/shader/**`. Track B MUST NOT edit `voxelc-adapter/**`, `voxelc-api/**`, `voxelc-agent/**`, or `*.slang`; it retains 5-line `@Deprecated(forRemoval = true)` forwarding shims on `VulkanFrameExecutor`, `VmaRegionArena`, `ViewportResourceSet`, and `SkyAndCloudUniformsLayout` until Track E deletes them.
2. **Track C Write Scope**: Exclusively `voxelc-adapter/**` (consuming `PackedTextureHandle`, `dev.voxelc.api.host.*`, `VulkanHostGraphicsPort`, `Oct16NormalCodec`, and `Stream1QuadList` frozen in Track A). Track C MUST NOT edit `voxelc-core/**`, `voxelc-api/**`, or `*.slang`.
3. **Track D Write Scope**: Exclusively `voxelc-core/src/main/resources/assets/voxelc/shaders/**`, `ComputePassId.java`, and `voxelc-core/src/test/java/dev/voxelc/core/shader/**` (+ `VulkanRuntimeTest` descriptor count assertions if needed). Track D MUST NOT edit `SkyAndCloudUniformsLayout.java`, `DescriptorPlan.java`, `rendergraph/**`, or `voxelc-adapter/**`.

---

## 5. Authoritative Ledger of Un-Wired vs. Paused Abstractions

- **MUST Wire into Live Production (Tracks B–E)**: `dev.voxelc.core.rendergraph.*` (`RenderGraph`, `BarrierPlanner`, `Sync2BarrierEmitter`, new `RenderGraphExecutor` + `RuntimeResourceStateTracker`), `dev.voxelc.api.host.*` 4-Port (`HostWorldPort`, `HostModelPort`, `HostGraphicsPort`/`VulkanHostGraphicsPort`, `HostClientPort`), `PackedTextureHandle`, `DynamicQuadRingBuffer.mapSlot` ReBAR zero-copy path.
- **MUST Delete / Retire (Tracks B–E)**: `ComputeDispatchTemplate`, `ComputePassRecorder`, `ComputePipelineRegistry`, `ComputePipelineHandle`, duplicate `dev.voxelc.core.vulkan.compute.ShaderReloadState`, `StagingTransferBuffer`, `RenderResourceRegistry` (unless upgraded with 3-frame `DeferredCloseQueue` for custom pack targets), legacy 5 Adapter ports (`TerrainWorldPort`, `FrameRenderPort`, `DynamicSubmissionPort`, `ResolveTargetPort`, `VulkanBackendPort`), `DynamicExtractor` / `DynamicExtractorRegistry` / `VoxelCRenderModule.registerDynamicExtractors`, `VanillaVisibilityBridge.measureVisibleCoverage`, dead `uHiZSampler` binding on `RASTER_TRANSLUCENT`, and all transitional `@Deprecated(forRemoval = true)` shims (deleted in Track E).
- **Explicitly Preserved Paused-Track Staging Classes (`dual_tier_texture_contract_p0_20261204` Phase 3/4 ONLY)**: `VulkanTierAArrayBackend` (stabilized in Track A), `TierATextureArrayPoolManager` (stabilized in Track A), `GpuTextureFormatNegotiator`, `MacroMaskHeaderLayout`, and `DynamicAnimRegistry` (wired to resource-pack animated sprites in `dual_tier_texture_contract_p0` Phase 4). Do NOT delete these 5 classes during Tracks A–E, and do NOT half-wire them with dummy production stubs prior to Phase 4.
- **Explicitly Reserved Multi-Host 4-Port Adapter Shells (Unwired on Minecraft 26.3)**: `MinecraftHostWorldPort` (`HostWorldPort`) and `MinecraftHostModelPort` (`HostModelPort`) are instantiated by `VoxelCClientRuntime` and retained intact (without `@Deprecated`) as multi-host reservation slots preserving the 4-Port hexagonal contract for future non-Minecraft / multi-loader hosts, while Minecraft 26.3 live frame orchestration routes directly through `ClientFramePipeline`, `GpuRenderSession`, `ResourcePackAssetContext`, and `ClientLifecycleBus`.
- **Explicitly Reserved Shader Pack Custom-Target Slots (Unwired until Shader Packs Activate)**: `RenderResourceRegistry`, `VmaGraphResourceAllocator`, and `VmaVulkanRuntime.customTargetRegistry(...)` are retained intact (without `@Deprecated`) as unwired Shader Pack custom-target reservation slots (`custom_colortex0..7`) with 3-frame `DeferredCloseQueue` retirement, while all engine-default World/Hand GPU resources are owned directly by `ViewportResourceSet` via `EngineGraphResource`.
