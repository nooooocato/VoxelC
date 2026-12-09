# VoxelC Architecture Paradigms Constitution (8-Module Software Engineering Standard)

> **Status**: Authoritative Architecture Standard (Aligned with `[DEC-20261207-01..06]` and `[DEC-20261208-01]` in [decisions/ACTIVE.md](./decisions/ACTIVE.md))  
> **Scope**: All 8 Gradle modules (`voxelc-api`, `voxelc-texture`, `voxelc-shader-compiler`, `voxelc-core`, `voxelc-adapter`, `voxelc-agent`, plus dev-only `voxelc-debug-core` and `voxelc-debug-fabric`) and Slang shaders (`voxelc-core/src/main/resources/assets/voxelc/shaders/`).

---

## 1. Core Engineering Laws

1. **Dependency Inversion & Platform-Independent Contract Foundation (`voxelc-api`)**
   - `voxelc-api` is the sole pure JDK 25 shared contract foundation for external SPIs (Mods, Shader Packs, Diagnostics Agent), live host ports (`HostGraphicsPort`, `HostClientPort`), and shared immutable value objects (`PackedTextureHandle`).
   - Zero external runtime dependencies (no LWJGL, Vulkan, JOML, SLF4J, Minecraft, or Fabric) and zero mutable business state.
   - Native Vulkan handles cross `voxelc-api` as primitive `long` handles; LWJGL-typed dispatchable handle wrappers (`VkDevice` preserving extension `VKCapabilities`) live strictly in `voxelc-core` (`VulkanHostGraphicsPort extends HostGraphicsPort`).
   - World and block/model geometry cross from `voxelc-adapter` into `voxelc-core` strictly via zero-MC-dependency push DTOs and primitive/ByteBuffer arenas (unwired `HostWorldPort` / `HostModelPort` shells were retired in `Track 0` per `[DEC-20261207-05]`).

2. **Declarative Render Pipeline Orchestration (`RenderGraph` + `RenderGraphExecutor` + `VulkanSync2` as Single Source of Truth)**
   - The engine's default pipelines (World, Two-Stage SPD Hi-Z Phase 1/2, Sky/Clouds, and First-Person `HandTileRoi` sub-frame) and Shader Pack hooks MUST execute through the same declarative `RenderGraph` + zero-allocation `RenderGraphExecutor` + `Sync2BarrierEmitter` (`-> VulkanSync2`) infrastructure.
   - Maintaining parallel "procedural production executor + test-only declarative abstraction" dual tracks is strictly prohibited.
   - Conditional pass skipping MUST reconcile barriers and image layouts against a zero-allocation flat `RuntimeResourceStateTracker` (never indexing blindly into static RAR-elided `BarrierBatch`es when passes are skipped at runtime).

3. **Data-Oriented Hot Paths + Type-Safe Value Object Boundaries (*Make Illegal States Unrepresentable*)**
   - Per-pixel, per-quad, and per-section hot loops remain flat, zero-allocation, data-oriented (`ByteBuffer` / primitive arrays / `std430` and `std140` layouts).
   - Across method and module boundaries, raw `int` bit-overload traps and 10+ parameter telescoping overloads MUST be replaced by strongly-typed immutable value objects and request DTOs (`PackedTextureHandle` with private constructor + explicit factories, `FrameDispatchRequest`, `HandSubFrameRequest`, `SectionUploadPayload`, `Stream1QuadList`).

4. **Adapter ACL, Zero Mutable Global State, Authoritative Viewport & Explicit FSM**
   - Minecraft and Renderpearl dependencies MUST stay confined behind thin 1-line Mixin forwarders (`ClientFrameLifecycleBridge`), the 3-layer flattened adapter orchestration (`ClientFrameLifecycleBridge` -> `VoxelCClientRuntime` + `ClientLifecycleBus` + `ResourcePackAssetContext` -> `ClientFramePipeline` + `FrameContext` + `GpuRenderSession`), and the live host ports (`HostGraphicsPort` / `VulkanHostGraphicsPort`, `HostClientPort`).
   - All `voxelc-adapter` runtime and resource-pack state MUST be owned by a single instantiated root container (`VoxelCClientRuntime` + `ResourcePackAssetContext`) rather than scattered mutable `static` fields or `.shared()` singletons (the sole permitted static reference is `ClientFrameLifecycleBridge`'s volatile pointer to the active `VoxelCClientRuntime`).
   - Per-frame transient data (reusable `Matrix4f` projections, current-frame frustum planes, viewport, camera/sky snapshots, quad counts, adaptive parameters) MUST flow through a reusable zero-allocation `FrameContext` with stateless pure extractors (`RenderpearlCameraExtractor`, `SkyAndCloudExtractor` keeping only cross-frame texture slot caching) and a single current-frame-frustum section drain in Stage 1 (`onBeforeLevelRender`, with Frame-0 catch-up fallback in Stage 2 only when the arena was not yet initialized).
   - Per-frame viewport dimensions MUST come from a single authoritative source (`mainRenderTarget.width/height`); iconified (`0x0`) windows MUST short-circuit frame dispatch cleanly without reallocating GPU viewport targets to `1x1`.
   - Multi-phase dynamic capture (Stream 2 / First-Person Hand) MUST run on a complete Finite State Machine (`DynamicFrameCaptureSession`):
     - Normal full cycle: `IDLE -> WORLD_3D -> WORLD_FLUSHED -> FIRST_PERSON_HAND -> IDLE`.
     - Valid non-throwing short-circuits: `IDLE -> IDLE` (disabled/pre-ready/non-bindless), `WORLD_FLUSHED -> IDLE` (when hand is skipped in `F8` debug views, `F1`/`F5`/spectator, or cancelled HUD), `IDLE --beginFirstPersonHand()--> IDLE` (gracefully rejected if `WORLD_3D` did not run in the same `frameIndex`, preventing mid-frame takeover corruption), and universal `{*} --endFrameOrAbort()--> IDLE` at `renderLevel` RETURN / throwable / world unload.
   - Cold-path 1-to-N events (`onResourceReload`, idempotent `onWorldUnload`, `onChunkUnload`, `onConfigChanged`) MUST run synchronously outside `LevelRenderer.render` on the ordered `ClientLifecycleBus` (with Participant #1 advancing `TerrainCoordinator.worldEpoch` first and `ResourcePackAssetContext` reloading strictly on `onResourceReload`, never on `onWorldUnload`). Fallback block-atlas handle diff detection runs strictly at Stage 0 (frame boundary, top of `onBeforeLevelRender`) — never mid-frame.

5. **Vertical Slice Evolution Discipline (Zero "Architectural Bonsai" & Data-Plane Closure)**
   - Every newly introduced abstraction MUST be wired end-to-end into the live production data plane and retire the legacy path it replaces within the same track. Ceremonial lifecycle-only mounts (`new`/`close` fields whose real mutators/consumers have `0` production callers), zero-filled placeholder uploads, split-brain shadow maps alongside SoA tables, and telescoping backward-compat record constructors are forbidden.
   - When splitting an oversized file (`>= 800L`), sub-components should share flat primitive buffers rather than wrapping boxed intermediate graphs or inflating combined LOC.

6. **Automated CI Fitness Functions vs. Observational Repo Atlas & Code Review Discipline**
   - **Hard CI Gates (`build` / `contractTest` / `integrationTest` & Quality Gates)**:
     - Comment- and string/text-block-stripped AST/token import isolation across all 8 modules (`src/main`, `src/client`, `src/test`, `src/testFixtures`), plus `0 B` dev-debug leakage in release `voxelc.jar`.
     - `com.mojang.renderpearl.backend.vulkan.*` confined strictly to `dev.voxelc.adapter.backend.vulkan` (`HostGraphicsPort` impl + tests) and `@Mixin`/`@Accessor` types in `dev.voxelc.adapter.mixin` (required by SpongePowered Mixin); zero direct Renderpearl Vulkan imports in `voxelc-debug-fabric`.
     - Direct `vkCmdPipelineBarrier2` / `vkCmdPipelineBarrier2KHR` / `VK10.vkCmdPipelineBarrier` calls prohibited anywhere outside `VulkanSync2` (and `Sync2BarrierEmitter`).
     - SPIR-V descriptor & `OpName` parity (`ShaderDescriptorBindingParityTest`), field-level `OpMemberDecorate Offset` + `ArrayStride` parity (`ShaderStructLayoutParityTest`), static shader budgets (`ShaderStaticMetricsReportTest`: `0/0` register spills, offline `ptxas <= 76` for hot passes), blocking method-level PMD complexity gate (`config/pmd/ci-blocking-ruleset.xml`: `methodReportLevel=80`, `classReportLevel=999999` wired into `./gradlew check` across all 8 modules via `pmdBlockingMain`/`pmdBlockingClient`), `ThreadMXBean` `0 B` hot-path allocation & `DebugAllocator` zero-leak checks (`integrationTest`), and 8-module duplication (`npx jscpd < 3%`).
   - **Observational Repo Atlas & Code Review Radar (`./gradlew repoAtlas`, Non-Blocking)**:
     - Files `>= 800` lines (plus `600–799` watchlist) are surfaced in `build/reports/atlas/large-files.md` as a **soft review warning** for `conductor-review` (never a hard CI failure, preventing artificial companion-class splitting).
     - Observational PMD 7 hotspot reports and ArchUnit 1.4.1 intra-module package cycle radar (`arch-cycles.md`) guide targeted refactoring without forcing artificial class splits.

7. **Source-Resident Exhaustive Table Dispatch, Closed-vs-Open Domain Law & In-Memory Shader Expansion (`[DEC-20261208-01]`, `[DEC-20261208-03]`)**
   - **Closed Compile-Time Finite Domains (`|K| <= 64`)**: Frame resource handles (`FrameResourceTable` over `EngineGraphResource`), persistent Set-2 bindings (`Set2Binding`), pass activation (`FramePassActivation` over `ComputePassId`), unified scalar engine/LOD configuration (`ConfigTable` over `ConfigKey` using `int[COUNT]` canonical raw bits + `long presentMask/clampedMask` + `byte layerMask`), slab size classes (`SizeClassSlabAllocator`), Clipmap cascades (`0..5`), and packed flag bits (`FrameFlagBit`, `BlockStateFlagBit`, `SectionMetaFlagBit`) MUST use `enum`-ordinal-indexed flat primitive arrays + `long` bitmasks + `default`-free Java 25 exhaustive `switch` tables. Runtime `Map<String, Object>` string bags, multi-file duplicated string `switch`es, hand-rolled JSON parsers in `voxelc-api`, and unverified disk codegen (`build/generated`, `buildSrc`, APT) are strictly prohibited.
   - **Open-Ended Asset/World Rule Domains (`|K| -> ∞`)**: Unbounded sprite globs (`texture_rules.json`), block tags/overrides (`lod.json`), and `10^4–10^5` modded `BlockState` properties MUST be parsed and deep-merged exclusively at cold reload edges via existing `Gson` (`voxelc-adapter` / `voxelc-texture` / `voxelc-core`), compiled once into dense `int`-indexed primitive SoA tables (`BlockStateDescriptorTable`), and discarded immediately (zero retained JSON/String maps in hot paths; zero `java.nio.file.Files` disk I/O inside `voxelc-core`).
   - `binAndDebug.z` frame flag bits are governed solely by `FrameFlagBit` (paired with `v2_types.slang`), serialized directly into reusable `ByteBuffer` slices with zero per-frame `float[]` / `Matrix4f` / `.duplicate()` allocations; compiler-generated shader glue uses strictly in-memory `VirtualShaderOverlay`.

---

## 2. Eight-Module Paradigm Matrix

| Module | Primary Paradigm | Package Layout & Key Boundaries | Forbidden Anti-Patterns |
| :--- | :--- | :--- | :--- |
| **`voxelc-api`** | Pure JDK 25 Shared Contract Foundation (SPI + Host Ports + Value Objects + Zero-Alloc `NO_OP`) | `dev.voxelc.api` (external Mod/ShaderPack/Agent SPIs); `dev.voxelc.api.host` (`HostGraphicsPort`, `HostClientPort`); `dev.voxelc.api.contract` (`PackedTextureHandle`) | Importing LWJGL/Vulkan/JOML/SLF4J/MC/Fabric; public raw-`int` constructors on bit-packed handles; zero-caller fake ports |
| **`voxelc-texture`** | Stateless Offline Processing Pipeline (Pure Stages + Immutable Artifacts + Cache Port) | Depends only on `voxelc-api` + `lwjgl-ktx`/`lwjgl-core` + SLF4J; pure batch/progressive stages | Depending on Vulkan, VMA, JOML, Minecraft, Fabric, or `voxelc-core`; coupling to live GPU runtime state |
| **`voxelc-shader-compiler`** | Compiler Frontend/Backend Adapter + Virtual Overlay + Immutable Artifacts | `io.github.refux.slang` strictly confined to `dev.voxelc.compiler.backend.refux` | Depending on Vulkan, LWJGL, JOML, Minecraft, `voxelc-api`, `voxelc-core`, `voxelc-texture`, or `voxelc-adapter` |
| **`voxelc-core` (Java)** | Declarative `RenderGraph` + DOD Layouts/Arenas + 5-Level Silicon Routing | Programs against `dev.voxelc.api.host` (`VulkanHostGraphicsPort`); unifies World/Sky/Hand execution via `RenderGraphExecutor`; centralizes Sync2 barriers in `VulkanSync2` | Importing MC/Fabric/Renderpearl/`voxelc-adapter`/`voxelc-texture`/`voxelc-agent`/`refux.slang`; bypassing `VulkanSync2`; 0-caller dead abstractions |
| **`voxelc-core` (Slang)** | Orthogonal Layering + Compile-Time Specialization + Silicon-Aware Fast/Slow Separation | `v2_types.slang` (POD + bitfields) -> `material_eval.slang` -> `chain_lod.slang` / `cutout_lod.slang` -> `lighting_fog.slang` / `general_quad_resolve.slang` / `general_shading.slang` -> `api/voxelc_api.slang` | Uncoalesced writes; dragging heavy bindless/anim logic into Stream 0 hot loops; `readonly RWTexture2D` (`SULD.P`) where `Sampler2D.Load` (`TLD.LZ`) applies; compiler-emulated pseudo-accelerations in hot loops |
| **`voxelc-adapter`** | Thin Mixin ACL + Instantiated Root Container + Push-DTO World/Model Extraction + Complete FSM | `VoxelCClientRuntime` root instance; Mixins 1-line forward to `ClientFrameLifecycleBridge`; Renderpearl Vulkan handles confined to `dev.voxelc.adapter.backend.vulkan` (+ `adapter.mixin`); `ClientLifecycleParticipant` bus | Mutable `static` fields in business classes; Mixins calling multiple utilities directly; multiple inconsistent viewport sources; mid-frame dimension-switch resets |
| **`voxelc-agent`** | Zero-Intrusion Sidecar Observability Agent (Class-File API / `ScopedValue` / FFM / Lock-Free Ring / Schema HTTP) | Depends only on `voxelc-api` + JDK 25 APIs; zero overhead when detached | JFR/LWJGL/JOML/SLF4J dependency; coupling to `voxelc-core` or `voxelc-adapter` |
| **`voxelc-debug-core` & `voxelc-debug-fabric`** | Dev-Only Closed-Loop Render Testbench, N+3 Cold Capture, Pixel X-Ray & `.voxelc-repro` Replay | `0 B` in release `voxelc.jar`; `voxelc-debug-core` is pure Java/Vulkan; `voxelc-debug-fabric` consumes `voxelc-adapter`/`voxelc-api` without direct `com.mojang.renderpearl.backend.vulkan.*` imports | Shipping in release builds; polluting hot-path production classes; direct Renderpearl Vulkan imports in `voxelc-debug-fabric` |

---

## 3. Hardware Silicon Specialization & Shader Resource Guardrails (`[DEC-20261207-05]`, `[DEC-20261207-06]`)

- **Five-Level Hardware Specialization Cascade**: Route hardware capabilities and tuning defaults through `default -> tier (IMR_DESKTOP / TBDR_MOBILE / COMPUTE_HEADLESS) -> vendor -> arch -> chip` (`GpuProfileRegistry`), explicitly distinguishing intra-generation die differences (e.g., `GP104 sm_61` with hardware `DP4A` + `96 KB` SM shared memory / `48 KB` per-workgroup cap vs `GP100 sm_60`; `TU116` without Tensor cores vs `TU106`). Always intersect static chip presets against live Vulkan feature bits (`CapabilityEvaluator` / `clampProfile`).
- **Physical Silicon Circuit Verification Over Compiler Pseudo-Acceleration**:
  - **Constant Broadcast (`LDC`)**: Frame-immutable small uniforms (`Set 0 [0..2]` and Stage 2 `Set 0 [20]`) use `ConstantBuffer<T>` (`VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER` guarded by `VK_ACCESS_2_UNIFORM_READ_BIT`) for 1-cycle `LDC` uniform cache broadcast rather than `StructuredBuffer` `LDG`.
  - **Read-Only Cache Paths (`LDG.E.CI` & `TLD.LZ`)**: Mark read-only SSBOs non-writable (`LDG.E.CI`), and bind read-only Set-1 images as `Sampler2D.Load` (`COMBINED_IMAGE_SAMPLER` -> `TLD.LZ` through `24 KB` TEX/RO L1 on `GP104`) rather than `readonly RWTexture2D` (`SULD.P` L2-only) or bare `Texture2D`.
  - **Dedicated ALUs vs Spin-Loops / Multi-Op Emulations**: Keep `raster_larrabee` on 0-atomic 32-bit SoA shared memory (do not regress to `ATOMS.CAST.SPIN.64` 64-bit LDS CAS spin-loops); gate `pack_u8`/`dot4add_i8packed` behind `IPackedMath` (`4x8BitPacked` -> `DP4A` on `GP104+`, never `DP2A` or scalar fallback in hot loops); avoid 64-bit integer multiplies (`~10–15` `XMAD` ops) and 32-bit integer `%`/`/` (`~15–20` instructions) inside per-pixel/per-quad hot loops; use 2-arg discard-return `InterlockedAdd`/`Max` (`RED.E`) when return values are unused; never emit pre-Turing `WaveMatch` or unguarded divergent `WaveActive*` without waterfall loops on pre-Volta `sm_61`.
- **Live Driver ISA, Occupancy & Zero Local Memory Target**:
  - Keep hot compute kernels `<= 64` VGPRs in `/api/shader-isa` wherever achievable (`DIRECT_FUSED` cap `<= 64` VGPR on Pascal `GP104`, `<= 96` on Ampere+/RDNA2+).
  - Decode NVIDIA `Local Memory Size` via `val & 0xFFFFFFFFL` (`DriverIsaMetrics`), eliminating the pre-Stage-1 dynamic-local-array spills (`16/96/144/160 B` in `BLIT_VOXEL`/`QUAD_SETUP*`) to enforce **`Local Memory == 0 B` across all passes from `Stage 1` onward**.
  - Enforce `0/0` register spills across all passes, `ptxas <= 76` registers on hot passes, and AMD `SGPR <= 106` (`<= 96` soft) on RDNA / `<= 102` on GCN.
- **Metric Decision Priority**: `Live Fixed-View GPU Pass ms > Nsight/RGP Hardware PMU > Live Vulkan Driver ISA (/api/shader-isa & gpuSmoke) > Offline ptxas/rga Trends > Static SPIR-V Counts` (manual `runClientVvl` / `runClientWithAgent` remains authoritative for visual correctness and real-scene performance).

### 3.5 Host Silicon, Cache Hierarchy, JVM Runtime & Storage I/O Law (`[DEC-20261208-03]`, `[DEC-20261209-01]`)
- **Reference Host Baseline**: **Intel Core i7-8700 (`6C/12T`, `32 KB` L1d / `256 KB` L2 / `12 MB` shared L3, `64 B` cache line, AVX2, dual-channel DDR4, NVMe/SATA SSD)** running JDK 25 + Minecraft 26.3 (`-XX:+UseZGC -XX:+UseCompactObjectHeaders`).
- **Render-Thread Budget (`<= 1.5 ms` p99)**: Enforce explicit time tokens on hot Render-Thread work (visibility, streaming dispatch, staging drain, unload fallback); prohibit synchronous disk syscalls, worker-shared `synchronized` monitors, unbudgeted chunk-unload storms, and host-blocking `vkWaitSemaphores` on the Render Thread.
- **Cache-Aware Flat Data & Single Source of Truth**: Per-frame scans over `> 256 KB` (L2) MUST iterate contiguous primitive SoA / dense active-slot arrays rather than pointer-chasing heap graphs (`HashMap$Node`, boxed keys, AoS records); keep one authoritative residency/tracking table per domain (no unsynced shadow maps).
- **ZGC Allocation Headroom & Worker Scratchpads**: Keep steady-state VoxelC heap allocation `<= 50 MB/s` to avoid Render-Thread ZGC allocation stalls; reuse thread-local primitive scratchpad buffers sized to share L2 comfortably (`<= 128 KB/worker` with an SMT sibling), and bake immutable `BlockState` classifications once at resource reload (`BlockStateFlagBit`).
- **Global Thread Census & Event Fan-Out Discipline**: Size VoxelC CPU-hot worker pools against total process concurrency (`VoxelC + Vanilla MC + active perf mods`) rather than in isolation (typically `clamp(P_phys - 3, 1, 4)` inside a unified priority executor); keep `C2ME`/`ScalableLux` opt-in in dev harness so vanilla baseline regressions are never masked. Every world event must minimize remesh fan-out (light-only updates take `updateSectionLighting` with `0` geometry remesh; neighbors dirty only on shared-face changes).
- **Storage & Compression I/O Hygiene**: Keep background meshing workers strictly RAM-only (no synchronous disk fallback under shared region monitors); prioritize horizon reads over flushes; flush regenerable `.vclod` regions only when quiescent (write amplification `<= 3×`), compress at the `voxelc-adapter` I/O edge via classpath-bundled `lz4-java` (no pure-Java byte-loop reinvention in `voxelc-core`), never throttle steady writes below flight generation rates while accumulating unbounded dirty RAM, and bound shutdown/reload flush latency (`<= 250 ms`, dropping regenerable dirty tails).
- **Honest Moving-World Telemetry (`e2a-live`)**: Performance sign-off gates MUST execute on real moving worlds (`tickFreeze=false`, target `1440p`, full horizon distance, rapid turns, high-altitude dive, and world exit) with mechanical `gitHead == HEAD` freshness enforcement.

---

## 4. Gap-Free `Set 0 [0..20]` Global Descriptor Contract (`[DEC-20261207-02]`, `[DEC-20261207-05]`)

All active tracks share a single gap-free `Set 0` binding layout (preventing cross-track binding shifts) paired with `Set 1` Push Descriptors (`PushDescriptorWriter[16]`) and `Set 2` Bindless Textures:
- **`0..2`**: `uFrame (272B)`, `uShading (80B)`, `uSkyCloud (320B)` (`Stage 1+`: `ConstantBuffer<T>` `UNIFORM_BUFFER` via `EngineGlobalDescriptorSet`).
- **`3..8`**: `uSectionOrder` (`3`), `uDynamicGeneralQuads` (`4`), `uQuads` (`5`, Stream 0), `uStaticGeneralQuads` (`6`, Stream 1), `uStaticGeneralLodSidecars` (`7`), `uSectionMetas` (`8`).
- **`9`**: `uReservedSlot9` (`64B` fallback placeholder after `Track 0` retired dead `OCCUPANCY_BITMAP` pool) -> `P4` Phase 4 replaces in-place with `uMacroMaskWords`.
- **`10..13`**: `uLightGridWords` (`NonWritable` `LDG.E.CI`), `uBiomePalettes`, `uMaterials`, `uMaterialVariants`.
- **`14`**: `uCutoutAlphaMasks` -> `P4` Phase 4 replaces in-place with `uMacroMaskHeaders`.
- **`15..17`**: `uDynamicAnimFrames` (`15`), `uBlockAtlas` (`16`), `uLightmap` (`17`) (`SET0_BINDING_COUNT = 18` through `P4`).
- **`18..19` (`P5`, `COUNT = 20`)**: `uClipmapVolume3D` (`18`, `LINEAR` trilinear `Sampler3D`, `24 MiB` `R8G8B8A8_UNORM`) + `uClipmapVolume3DMax` (`19`, `MAX` reduction sampler sharing the same `VkImageView`, `0 B` extra VRAM).
- **`20` (`Stage 2`, `COUNT = 21`)**: `uTemporal` (`176B` `ConstantBuffer<TemporalUniforms>` `UNIFORM_BUFFER`).

---

## 5. Authoritative Ledger of Scheduled Retirements vs. Preserved Staging Slots

- **Completed Retirements in `Track 0` (`track0_anti_bloat_sanitization_20261207`)**:
  - Physically deleted zero-caller `HostWorldPort` / `HostModelPort` interfaces and `MinecraftHostWorldPort` / `MinecraftHostModelPort` shells (`[DEC-20261207-05]`).
  - Physically removed `org.lwjgl:lwjgl-opencl` (`OpenClDeviceProber*`, `VulkanOpenClDeviceMatcher`, banned in `ArchitectureBoundaryGuardTest`), replaced by pure Vulkan `pNext` device probing (`VK_NV_shader_sm_builtins`, `VK_AMD_shader_core_properties`, `VK_ARM_shader_core_builtins`, `VK_KHR_shader_integer_dot_product`).
  - Physically retired dead `OCCUPANCY_BITMAP` pool (`Set 0 slot 9` bound to lazy `64B` `fallbackStorageBuffer` until `P4` Phase 4), unwired `ILightGrid`, unwired 8-way `R64_UINT` (`VisBufferImageR64` / `IVisBuffer` / `VisBufferStorageStrategy` / `IMAGE_INT64_ATOMICS`), `TBDR_LOW_BANDWIDTH`, and dead `USE_SHARED_INT64_ATOMICS` shader toggle (retaining `VoxelCFeatureSets.SHARED_INT64_ATOMICS` device probe bit for future research).
- **Completed Retirements in `Stage 1` (`stage1_tile_dispatch_and_blit_opt_20261206`)**:
  - Physically retired `hand_fast_setup.slang`, `hand_fast_raster.slang`, `ComputePassId.HAND_FAST_*`, and `ExecutionKind.HAND_FAST_PRE_TRANSFER`, replaced by the dual-slot `visBufferRing` (`Curr`/`Prev`) + full-coverage `HandTileRoi` (`hand_clear`, `hand_quad_setup_dynamic`, `hand_blit_general`, `hand_debug_blit`, `hand_raster_translucent`), and locked the repo-wide `Local Memory == 0 B` CI gate across all 17 compute passes.
- **Completed Live-Wiring Convergence (`dual_tier_texture_contract_p0_20261204`)**:
  - `VulkanTierAArrayBackend`, `TierATextureArrayPoolManager`, `GpuTextureFormatNegotiator`, `MacroMaskHeaderLayout`, `DynamicAnimRegistry`, and `LiveTierAVulkanOps` are fully live-wired into production (`PAUSED_DUAL_TIER_ALLOWLIST` and `PAUSED_DUAL_TIER_INTERNAL_HELPERS` converged to `0` entries in `ArchitectureBoundaryGuardTest`).
- **Explicitly Preserved Shader Pack Custom-Target Slots**:
  - `RenderResourceRegistry`, `VmaGraphResourceAllocator`, and `VmaVulkanRuntime.customTargetRegistry(...)` (`custom_colortex0..7` with 3-frame `DeferredCloseQueue` retirement), wired into the `Stage 2` `prev_` history allocator and `Stage 3` `CanvasSurface` LayerStack.
