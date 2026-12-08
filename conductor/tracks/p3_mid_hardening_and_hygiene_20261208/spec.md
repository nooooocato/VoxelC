# Specification: P3-Mid Hardening, Tier-A Production Gate & Anti-Shotgun Hygiene

- **Track ID**: `p3_mid_hardening_and_hygiene_20261208`
- **Type**: Chore / Hardening
- **Placement**: Executes immediately **after `P3` Phase 2 (`6d3ffcc3` / `15f8f66c`) and before `P3` Phase 3** (`world_streaming_lod_v4_20261203`), per `[DEC-20261208-04]`.
- **Scope Circuit-Breaker**: Strict surgical hardening track (~1–1.5 days, net near-zero or negative production LOC delta). **STOP and check with the user** if implementation creeps past `2` days, proposes splitting large orchestrator classes, or turns into a structural rewrite.

---

## 1. Overview & Motivation

A 5-seat architectural forensics council (`[DEC-20261208-04]`) confirmed VoxelC's core spine is healthy (`B+`), while uncovering **two live production blind spots** and **four low-cost boundary/contract leaks** that should be sealed right at the clean `P3` Phase 2 -> Phase 3 boundary before `VoxelSectionSnapshot` and `ClipmapLodManager` land:

1. **CI Silicon Blind Spot**: `HeadlessVulkanGpuSmokeTest` compiles with `kEnableTierATextures=0`, allowing SPIR-V constant folding to DCE all Tier-A bindless sampling/waterfall paths while live Minecraft runs `kEnableTierATextures=1` and `RASTER_TRANSLUCENT` sits at `64/64` VGPRs (`0` headroom).
2. **Tier-A Reload Concurrency Risk**: `TierATextureCoordinator` (`1062L`) + `PackTextureDiskCache` (`868L`) absorbed 9 same-day fixes (including an AB-BA deadlock in `applyBindings`), lacking an automated multi-threaded reload/cancel/pack-swap deadlock soak and live E2A stress gate.
3. **Pre-Phase-3 Extractor Seam Bloat**: `SubchunkExtractor.BlockClassification` carries 5 patched-on telescoping constructors (`8..15` args) and per-voxel queries in `MinecraftSubchunkSource`, even though `P3` Phase 2 just landed `BlockStateDescriptorTable` + `BlockStateFlagBit` (17 unused flag bits).
4. **Shader & Boundary Leaks**: `quad_setup_dynamic.slang:41,51` copies `uFrame` by value (pinning 16 matrix VGPRs instead of using `ConstantBuffer` `LDC`); `voxelc_api.slang:10,12` transitively leaks `common.material_eval` & V3 structs past a single-file CI string guard; `ArchitectureBoundaryGuardTest` retains a stale 5-class `PAUSED_DUAL_TIER_ALLOWLIST`; `ClientFramePipeline:820-829` performs raw `VK10.vkGetPhysicalDeviceProperties` probing; and `FrameUniformsLayout:535-560` keeps 0-caller V2 `packCutoutLodDistances` methods colliding with `tuningParams.z` `lodFocalGain`.

---

## 2. Functional Requirements

### FR-1: Production-Flag `kEnableTierATextures=1` Headless GPU Smoke Gate + `quad_setup_dynamic` LDC Fix
- **Headless Tier-A ISA Verification**: Extend `voxelc-core/src/test/java/dev/voxelc/core/vulkan/runtime/HeadlessVulkanGpuSmokeTest.java` to compile and inspect pipeline executables (`VK_KHR_pipeline_executable_properties`) under **production `withTierATextures(true)`** (`kEnableTierATextures=1`) in addition to the existing default smoke pass.
  - Assert across all compute passes (explicitly covering `RASTER_TRANSLUCENT`, `BLIT_VOXEL`, `BLIT_GENERAL`, `RASTER_LARRABEE_CUTOUT`, `QUAD_SETUP_GENERAL`, `QUAD_SETUP_DYNAMIC`):
    - `0` VVL errors, `0` VMA leaks;
    - **`Local Memory == 0 B` and `0 / 0` register spills**;
    - **Live driver VGPR `<= 64`** on every hot pass (`sm_61` / Pascal baseline).
  - Write Tier-A live ISA results clearly into `voxelc-core/build/reports/gpu-smoke-report.md`.
- **`quad_setup_dynamic.slang` 2-Line Register Fix**: Update `voxelc-core/src/main/resources/assets/voxelc/shaders/passes/quad_setup_dynamic.slang` (`lines 41–54`) to invoke the existing `ConstantBuffer<FrameUniforms>` `LDC` overload `preSetupClipQuad(..., uFrame, ...)` (`quad_clip_homography.slang:252`, matching `quad_setup_general.slang:129`) instead of copying `let frame = uFrame;` and passing `frame.camRelViewProj` by value.
- **Hard Protection Guardrail**: **NEVER** delete or merge `material_eval.slang::sampleTieredColorGradRect` (verified `BLIT_VOXEL` 0-spill guard under `kEnableTierATextures=1`).

### FR-2: Tier-A Reload / Pack-Swap / Cancellation Concurrency Soak (Headless L2 + Live E2A)
- **Headless L2 Multi-Threaded Concurrency Soak**: Add a deterministic `@Tag("integration")` soak test for `TierATextureCoordinator` (`voxelc-adapter`) driving concurrent `applyBindings` (render thread), asynchronous resource-pack reload / cancellation mid-encode (`CompletableFuture` cancellation), and rapid pack-ID switches across repeated iterations (`>= 200` overlapping cycles) using existing pure-Java test doubles (`StubTierAVulkanOps` / in-memory sprite fixtures, zero full Minecraft launch).
  - Enforce bounded per-phase timeouts with automatic **JVM `ThreadMXBean.findDeadlockedThreads()` + full thread dump diagnostics** on stall; assert `0` deadlocks, `0` uncaught exceptions, `0` leaked texture pools / generation slots, and monotonic Set-2 binding consistency.
- **Live E2A Client Verification**: Run a real-GPU `./gradlew :voxelc-adapter:runClientWithAgent` session via `voxelc-render-debug` (`tools/VoxelCDebugCli.java`), exercising repeated live resource-pack / `F3+T` reload cycles and pulling live `GET http://127.0.0.1:26300/api/shader-isa` + `/api/gpu-profile` under `kEnableTierATextures=1`, proving `0` hangs, `0` VVL errors, `Local Memory == 0 B`, and `<= 64` live VGPRs (`RASTER_TRANSLUCENT`, `BLIT_VOXEL`, `BLIT_GENERAL`).
- **Conditional Split Rule**: Do **NOT** split `TierATextureCoordinator` (`1062L`) unless the soak exposes a concrete second lock-ordering defect.

### FR-3: Collapse `SubchunkExtractor.BlockClassification` Telescoping Seam onto `BlockStateDescriptorTable`
- **Reuse Existing SoA Table (`BlockStateDescriptorTable`)**: Extend existing `dev.voxelc.core.world.BlockStateFlagBit` (currently `15 / 32` bits used) + `BlockStateDescriptorBaker` with static `BlockState`-intrinsic classification traits needed by `SubchunkExtractor` (`BLOCK_ENTITY`, `LIGHT_PERMEABLE`, `FLUID_SOLID_OCCLUDES`, `BLOCKS_MOTION`, `EMISSIVE_RENDERING`, plus `lightEmission` already stored in `BlockStateDescriptorTable`), so `MinecraftSubchunkSource` resolves static traits in **O(1)** via `BlockStateDescriptorTable`.
  - **Phase-2 `6d3ffcc3` (`B1`/`M1`) Safety Invariant**: Every new `BlockState` query added to `BlockStateDescriptorBaker.classifyBlockFlags` MUST pass `EmptyBlockGetter.INSTANCE, BlockPos.ZERO` (never `null`) and pass `BlockStateDescriptorBakerTest` across the full bootstrapped `BLOCK_STATE_REGISTRY` with `0` NPEs. Keep model/mask-dependent flags (`routedCustom3D`, `volumetricCutout`, `cutoutLodOverride`) cleanly separated from headless `bakeFromRegistry` (where `ResourcePackAssetContext:143,177` currently passes `macroMasks = null` and no `BlockStateModelSet`) so headless/pre-model bakes never misclassify.
- **Physical Deletion of 5 Telescoping Constructors**: Delete all 5 telescoping compatibility constructors on `SubchunkExtractor.BlockClassification` (`SubchunkExtractor.java:81-174`), leaving **strictly 1 canonical constructor** (plus static factory helpers such as `BlockClassification.solid(...)` / `fromDescriptor(...)` only if genuinely clarifying test construction—no `Builder` class sprawl).
- **Test Call-Site Convergence**: Migrate all ~9 existing test files (`MicroLodEndToEndIntegrationTest`, `Phase2MaterialAndHookTest`, `Phase3RegistriesAndStreamsTest`, `WiringVerificationTest`, `SectionUploadControllerTest`, `TerrainCoordinatorRaceAndUnloadTest`, `SubchunkAndFluidExtractorTest`, `SkyFluidAndStream1UnificationTest`, `PhysicalCutoutLodClassifierTest`) to the single canonical API with zero behavioral regression.
- **Zero-Allocation Hot Path Preservation**: Keep `MinecraftSubchunkSource` common solid/cutout/air path zero-allocation (canonical table or descriptor-backed reuse).

### FR-4: Seal `voxelc_api.slang` Transitive Firewall & Upgrade CI Boundary Guard
- **Drop Unused Transitive Re-Exports**: Remove `__exported import common.bindless_bindings;` and `__exported import common.shading_common;` from `voxelc-core/src/main/resources/assets/voxelc/shaders/api/voxelc_api.slang` (`lines 10, 12`) — both have `0` local symbol uses in `voxelc_api.slang` and `0` production shader importers.
- **Re-Scope Legacy Mock-Pack Test**: Refactor `ShaderPackSdkContractTest.java:73-120` (`shaderPackCallingShadeGeneralQuadPixelCompilesWithZeroSet0BindingCollisions`) so external pack contract tests validate strictly public `api.voxelc_api` surface (no hand-built `80B GeneralQuad` calling internal 14-arg `shadeGeneralQuadPixel` with raw `uLightGridWords`/`uBlockAtlas`/`uLightmap`); move internal `shadeGeneralQuadPixel` compilation verification (if still needed) to an explicit internal shader test importing `common.general_shading`.
- **Transitive `__exported import` Graph Guard**: Upgrade `ArchitectureBoundaryGuardTest.java:646-652` from single-file string matching to a **transitive `__exported import` module-graph traversal** starting from `voxelc_api.slang`, mechanically banning transitive export of: `common.material_eval`, `common.general_shading`, `common.general_quad_resolve`, `common.bindless_bindings`, `common.lod_profile_table`, `common.cutout_lod`, `common.chain_lod`, and `StaticGeneralLodSidecar`.

### FR-5: Zero-Detour Architectural Hygiene (3 Surgical Cleanups)
1. **Empty Stale CI Allowlist**: Clear `PAUSED_DUAL_TIER_ALLOWLIST` (and `PAUSED_DUAL_TIER_INTERNAL_HELPERS` if fully live-wired) in `voxelc-core/src/test/java/dev/voxelc/core/ArchitectureBoundaryGuardTest.java:58-68`, and remove stale "paused/unwired staging" wording in `conductor/architecture-paradigms.md` §4–5.
2. **Eliminate Raw `VK10` Probe in `ClientFramePipeline`**: Move `maxSamplerAnisotropy` probing out of `ClientFramePipeline.java:816-830` (`VK10.vkGetPhysicalDeviceProperties` + `MemoryStack`) into existing `VulkanPhysicalDeviceProber` / `VulkanPhysicalDeviceInfo` -> `RenderpearlVulkanBackendPort.ProbeResult` (which already calls `vkGetPhysicalDeviceProperties`), so `ClientFramePipeline` reads a pure probed value with zero raw `VK10` device calls.
3. **Delete Dead V2 `FrameUniformsLayout` Packers**: Physically delete the 0-production-caller V2 cutout-distance helpers (`packCutoutLodDistances`, `packCutoutLodParams`, `decodeShell1..3MaxDist`, `decodeClutterMaxDist`, `decodeOpaquePromoMaxPixels`, `decodeOverlayCullMaxPixels`, `decodeDitherHalfBandMeters`, `decodeCutoutLodFlags` at `FrameUniformsLayout.java:535-560`) that collide with `asfloat(tuningParams.z)` `lodFocalGain`, updating `UniformsAndDiagnosticsLayoutTest` accordingly.

---

## 3. Non-Functional Requirements & Guardrails
- **Atomic Commit Discipline (`Anti-C2`)**: 1 logical deliverable / fix = 1 atomic commit (no omnibus multi-subsystem `fix:` bundles).
- **Module Boundaries**: Zero new dependencies; `voxelc-api` remains pure JDK 25; `voxelc-core` remains zero MC/Adapter/disk I/O.
- **Verification Gates**: `./gradlew build` (`L0 fastTest` + `L1 contractTest` + `L2 integrationTest` + blocking PMD) + `npx jscpd` (`< 3%`) + `./gradlew gpuSmoke` (with `kEnableTierATextures=1`) + live `runClientWithAgent` E2A `/api/shader-isa` verification + `./gradlew repoAtlas`.

---

## 4. Acceptance Criteria
1. `HeadlessVulkanGpuSmokeTest` executes and passes with `withTierATextures(true)` on GTX 1070 (`sm_61`): `0` VVL errors, `0` VMA leaks, `Local Memory == 0 B`, `0/0` spills, and live driver VGPR `<= 64` across all hot compute passes (including `RASTER_TRANSLUCENT`, `BLIT_VOXEL`, `BLIT_GENERAL`).
2. `quad_setup_dynamic.slang` uses `ConstantBuffer<FrameUniforms>` `LDC` `preSetupClipQuad` and shows reduced offline `ptxas` / zero spill regression in `ShaderStaticMetricsReportTest`.
3. L2 `TierATextureCoordinator` concurrency soak passes `>= 200` concurrent reload/cancel/pack-swap cycles with `0` deadlocks and `0` leaked pools; live `runClientWithAgent` E2A pack-swap + `/api/shader-isa` confirms `0` hangs and `<= 64` VGPR / `0 B` LocalMem.
4. `SubchunkExtractor.BlockClassification` has strictly `1` constructor (`0` telescoping overloads), static traits route through `BlockStateDescriptorTable`, and all `voxelc-adapter` + `voxelc-core` tests pass.
5. `ArchitectureBoundaryGuardTest` enforces transitive `__exported import` graph isolation on `voxelc_api.slang`, `PAUSED_DUAL_TIER_ALLOWLIST` is empty, `ClientFramePipeline` contains `0` `VK10.vkGetPhysicalDeviceProperties` calls, and `FrameUniformsLayout` contains `0` dead V2 `packCutoutLodDistances` methods.
6. `./gradlew build`, `./gradlew gpuSmoke`, `npx jscpd` (`< 3%`), and `./gradlew repoAtlas` (`0` ArchUnit cycles) all pass green.

---

## 5. Out of Scope (Explicitly Deferred — Zero Architectural Bonsai)
- **NO** splitting `ClientFramePipeline`, `GpuRenderSession`, `VoxelCClientRuntime`, `TierATextureCoordinator` (unless soak finds a 2nd deadlock), `v2_types.slang`, or `FrameUniformsLayout.java`.
- **NO** refactoring any of the 15 V3 Micro-LOD files (`QuadLodBaker`, `VanillaModelPrototypeScanner`, `CutoutSpriteMaskCache`, `LodSlangTableGenerator`, `cutout_lod.slang`, `chain_lod.slang`) — frozen for physical deletion in `P3.5`.
- **NO** `GpuPassId` / Web-UI / F7 table-driven collapse — deferred JIT to `P3.5` on the `RASTER_MICRO_CUTOUT` commit.
- **NO** `VoxelCFrameContext` or `CanvasSurface` — deferred strictly to `Stage 3` per Law 5.
- **NO** modifying `QUAD_SETUP_GENERAL` `STRICT_BUDGETS` (`96 -> 76`) yet — explicitly waived through `P3` and re-locked in `P3.5` (`[DEC-20261208-03]`).
