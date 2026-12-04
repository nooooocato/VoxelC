# VoxelC Architecture Paradigms Constitution (6-Module Software Engineering Standard)

> **Status**: Authoritative Architecture Standard  
> **Scope**: All 6 Gradle modules (`voxelc-api`, `voxelc-texture`, `voxelc-shader-compiler`, `voxelc-core`, `voxelc-adapter`, `voxelc-agent`) and Slang shaders (`voxelc-core/src/main/resources/assets/voxelc/shaders/`).

---

## 1. Core Engineering Laws

1. **Dependency Inversion & Platform-Independent Contract Foundation (`voxelc-api`)**
   - `voxelc-api` is the sole pure JDK 25 shared contract foundation for both external SPIs (Mods, Shader Packs, Diagnostics Agent) and internal cross-module decoupling (4-Port host boundary and shared value objects).
   - Zero external runtime dependencies (no LWJGL, Vulkan, JOML, Minecraft, or Fabric) and zero mutable business state.

2. **Declarative Render Pipeline Orchestration (`RenderGraph` + `Sync2BarrierEmitter` as Single Source of Truth)**
   - The engine's default pipelines (World, Hi-Z Phase 1/2, Sky/Clouds, and First-Person Hand sub-frame) and future Shader Pack hooks MUST execute through the same declarative `RenderGraph` + `Sync2BarrierEmitter` infrastructure.
   - Maintaining parallel "procedural production executor + test-only declarative abstraction" dual tracks is strictly prohibited.

3. **Data-Oriented Hot Paths + Type-Safe Value Object Boundaries (*Make Illegal States Unrepresentable*)**
   - Per-pixel, per-quad, and per-section hot loops remain flat, zero-allocation, data-oriented (`ByteBuffer` / primitive arrays / `std430` layouts).
   - Across method and module boundaries, raw `int` bit-overload traps and 10+ parameter telescoping overloads MUST be replaced by strongly-typed immutable value objects (`record`) and request DTOs (e.g., `PackedTextureHandle`, `FrameDispatchRequest`, `SectionUploadPayload`, `Stream1QuadList`).

4. **Hexagonal Adapter ACL, Zero Mutable Global State, and Explicit FSM**
   - Minecraft and Renderpearl dependencies MUST stay confined behind thin Mixin forwarders and the 4-Port boundary (`HostWorldPort`, `HostModelPort`, `HostGraphicsPort`, `HostClientPort`).
   - All `voxelc-adapter` runtime state MUST be owned by a single instantiated root container (`VoxelCClientRuntime`) rather than scattered mutable `static` fields.
   - Multi-phase frame capture (Stream 2 / First-Person Hand) MUST run on an explicit Finite State Machine (`IDLE -> WORLD_3D -> WORLD_FLUSHED -> FIRST_PERSON_HAND -> IDLE`).
   - Resource reloads and world switches MUST be coordinated via an explicit ordered `ClientLifecycleParticipant` bus — never piggybacked onto descriptor update side effects.

5. **Vertical Slice Evolution Discipline**
   - Every newly introduced abstraction MUST be wired into the live production path and retire the legacy path it replaces within the same Track/Phase. Zero-caller production abstractions ("architectural bonsai") are forbidden.

6. **Automated CI Fitness Functions vs. Code Review Discipline**
   - **Hard CI Gate (`ArchitectureBoundaryGuardTest` & Quality Gates)**:
     - 6-module import isolation across all `src/` trees.
     - `com.mojang.renderpearl.backend.vulkan.*` confined strictly to the `HostGraphicsPort` implementation package.
     - Direct `VK13.vkCmdPipelineBarrier2` calls prohibited outside `VulkanSync2` and `Sync2BarrierEmitter`.
     - SPIR-V descriptor parity (`ShaderDescriptorBindingParityTest`), static shader budgets (`ShaderStaticMetricsReportTest`: `0/0` register spills, offline `ptxas <= 76` for hot passes), and duplication (`npx jscpd < 3%`).
   - **Code Review Guardrails (Soft Rules)**:
     - Keep source files focused and under ~600 lines; split god classes into cohesive packages.
     - Prohibit mutable `static` global state in business/render classes and copy-pasted multi-pass executors.
     - Target live Vulkan driver ISA (`/api/shader-isa`) `<= 64` VGPRs where practical without spilling.

---

## 2. Six-Module Paradigm Matrix

| Module | Primary Paradigm | Package Layout & Key Boundaries | Forbidden Anti-Patterns |
| :--- | :--- | :--- | :--- |
| **`voxelc-api`** | Pure JDK 25 Shared Contract Foundation (SPI + Value Objects + Zero-Alloc `NO_OP`) | `dev.voxelc.api` (external Mod/ShaderPack/Agent SPIs); `dev.voxelc.api.host` (internal cross-loader 4-Port); `dev.voxelc.api.contract` (pure immutable value objects like `PackedTextureHandle`) | Importing LWJGL/Vulkan/JOML/MC; stateful implementations; >600-line bridge files |
| **`voxelc-texture`** | Stateless Offline Processing Pipeline (Pure Stages + Immutable Artifacts + Cache Port) | Depends only on `voxelc-api` + `lwjgl-ktx`; pure batch/progressive stages | Depending on Vulkan, Minecraft, Fabric, or `voxelc-core`; coupling to live GPU runtime state |
| **`voxelc-shader-compiler`** | Compiler Frontend/Backend Adapter + Virtual Overlay + Immutable Artifacts | `io.github.refux.slang` strictly confined to `dev.voxelc.compiler.backend.refux` | Depending on Vulkan, LWJGL, Minecraft, `voxelc-api`, `voxelc-core`, or `voxelc-adapter` |
| **`voxelc-core` (Java)** | Declarative `RenderGraph` + DOD Layouts/Arenas + Immutable Request DTOs | Programs against `dev.voxelc.api.host`; unifies World/Sky/Hand execution via `RenderGraph`; centralizes Sync2 barriers | Importing MC/Fabric/Renderpearl/`voxelc-agent`/`refux.slang`; bypassing `VulkanSync2`; telescoping 15–69 arg constructors; 0-caller dead abstractions |
| **`voxelc-core` (Slang)** | Orthogonal Layering + Compile-Time Polymorphism + Fast/Slow Path Separation | `v2_types.slang` (pure POD + bitfields) -> `material_eval.slang` (texture/anim/binding) -> focused lighting/shading modules; `interface`/generics/`[[vk::constant_id]]` first | Full-table scans or UV-guessing hacks to avoid a binding; dragging heavy bindless/anim logic into Stream 0 hot loops; `float` bit-pun for subnormal integers; `0/0` spill violations or `ptxas > 76` on hot passes |
| **`voxelc-adapter`** | Hexagonal 4-Port Implementation + Instantiated Root Container + Thin Mixin ACL + Explicit FSM | `VoxelCClientRuntime` root instance; Mixins 1-line forward to `ClientFrameLifecycleBridge`; Renderpearl Vulkan handles confined to `HostGraphicsPort` impl; `ClientLifecycleParticipant` bus | Mutable `static` global fields in business classes; Mixins calling multiple utilities directly; string/thread-identity guessing; reload detection via bindless side effects |
| **`voxelc-agent`** | Zero-Intrusion Sidecar Observability Agent (Class-File API / `ScopedValue` / FFM / Lock-Free Ring / Schema HTTP) | Depends only on `voxelc-api` + JDK 25 APIs; zero overhead when detached | JFR dependency; coupling to `voxelc-core` or `voxelc-adapter` |

---

## 3. Shader Resource & Performance Guardrails

- **Live Driver ISA Target**: Keep hot compute kernels `<= 64` VGPRs in `/api/shader-isa` wherever achievable.
- **Offline `ptxas` Gate**: Enforce `0/0` register spills across all passes and `ptxas <= 76` registers for hot path budgets (`CLEAR`, `QUAD_SETUP`, `TILE_PREFIX_SUM`, `TILE_SCATTER`, `RASTER_LARRABEE`, `HIZ_BUILD`, `BLIT_VOXEL`, `ENV_SKY_CLOUDS`, `BLIT_GENERAL`, `DEBUG_BLIT`), while keeping specialized heavy passes (`QUAD_SETUP_GENERAL`, `QUAD_SETUP_DYNAMIC`, `RASTER_LARRABEE_CUTOUT`, `RASTER_TRANSLUCENT`) strictly `0/0` spill within bounded budgets.
- **On-Demand Sidecar Reads**: Bind `StaticGeneralLodSidecar` where exact Micro-LOD V3 metadata is required and guard reads with `if (hasGeneralLodSidecar(gq))` so non-sidecar / Stream 2 quads incur zero sidecar bandwidth and zero heuristic patches.

---

## 4. Refactoring & Continuation DAG

```text
[Track A: arch_paradigms_and_p0_stabilization_20261205]   (Serial Prerequisite: Constitution + CI Guardrails + P0 Fixes + API Contracts)
        ├──> [Track B: rendergraph_production_unification_20261205]          (Parallel: Core RenderGraph Production Cutover)
        ├──> [Track C: adapter_hexagonal_lifecycle_refactor_20261205]      (Parallel: Adapter 4-Port / Root Runtime / FSM / Reload)
        └──> [Track D: shader_modularization_and_sidecar_cleanup_20261205] (Parallel: On-Demand Sidecar + Slang Layering)
                      └──> Converge & Resume: [dual_tier_texture_contract_p0_20261204 (Phase 3/4)] & [world_streaming_lod_v4_20261203]
```
