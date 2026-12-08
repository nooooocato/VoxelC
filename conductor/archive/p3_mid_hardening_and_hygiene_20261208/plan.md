# Implementation Plan: P3-Mid Hardening, Tier-A Production Gate & Anti-Shotgun Hygiene

- **Track ID**: `p3_mid_hardening_and_hygiene_20261208`
- **Placement**: Executes between `P3` Phase 2 (`6d3ffcc3` / `15f8f66c`) and `P3` Phase 3 (`world_streaming_lod_v4_20261203`), per `[DEC-20261208-04]`.
- **Commit Hygiene (`Anti-C2`)**: Strictly `1` logical deliverable / fix per atomic commit; no omnibus multi-subsystem bundles.
- **Hard Guardrails**: Never delete `material_eval.slang::sampleTieredColorGradRect`; never split `ClientFramePipeline` / `GpuRenderSession` / `TierATextureCoordinator` (unless Phase 3 soak exposes a 2nd lock-ordering deadlock) / `v2_types.slang` / `FrameUniformsLayout`; never touch the 15 V3 Micro-LOD files slated for `P3.5` deletion; pause and consult the user if execution grows beyond `2` days.

---

## Phase 1: Production-Flag Tier-A Silicon Gate & `quad_setup_dynamic` LDC Fix (`FR-1`) [checkpoint: 5bab4816]
*Goal: Close the `kEnableTierATextures=0` CI blind spot in headless Vulkan smoke before `P3` Phase 3–4 shader/world work begins, and reclaim the 16 unnecessarily pinned matrix VGPRs in `quad_setup_dynamic.slang`.*

- [x] Task: Fix `quad_setup_dynamic.slang` by-value `uFrame` copy to use `ConstantBuffer<FrameUniforms>` `LDC` overload (`42667a8b`)
  - [x] Record baseline offline `ptxas` / SPIR-V metrics via `.\gradlew :voxelc-core:contractTest --tests dev.voxelc.core.shader.ShaderStaticMetricsReportTest --rerun-tasks --info`
  - [x] Update `voxelc-core/src/main/resources/assets/voxelc/shaders/passes/quad_setup_dynamic.slang` (`lines 41–54`) to invoke `preSetupClipQuad(..., uFrame, ...)` (`quad_clip_homography.slang:252`) instead of copying `let frame = uFrame;` and passing `frame.camRelViewProj` by value
  - [x] Re-run `ShaderStaticMetricsReportTest` and `L1 contractTest` verifying `quad_setup_dynamic` `ptxas` drops with `0/0` spills and `material_eval.slang::sampleTieredColorGradRect` remains intact
- [x] Task: Add production `kEnableTierATextures=1` live-ISA verification pass to `HeadlessVulkanGpuSmokeTest` (`db5030de`, `5bab4816`)
  - [x] Extend `voxelc-core/src/test/java/dev/voxelc/core/vulkan/runtime/HeadlessVulkanGpuSmokeTest.java` to compile and inspect pipeline executables under `primaryPlan.withTierATextures(true)` (`kEnableTierATextures=1`) in addition to the existing default smoke pass
  - [x] Assert `0` VVL errors, `0` VMA leaks, `Local Memory == 0 B`, `0/0` spills, and live driver VGPR `<= 64` on every hot pass (`RASTER_TRANSLUCENT`, `BLIT_VOXEL`, `BLIT_GENERAL`, `RASTER_LARRABEE_CUTOUT`, `QUAD_SETUP_GENERAL`, `QUAD_SETUP_DYNAMIC`), and emit the Tier-A ISA table into `voxelc-core/build/reports/gpu-smoke-report.md`
  - [x] Run `.\gradlew gpuSmoke` and confirm all Tier-A assertions pass (kill-switch triggered on `BLIT_VOXEL` `16 B` LocalMem -> escalated & approved -> surgically fixed in `db5030de` to `48` VGPR / `1280 B` LDS / `0 B` LocalMem)
- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md` — run `.\gradlew build`, `.\gradlew gpuSmoke`, independent E2A audit of `gpu-smoke-report.md`, attach git notes, and record checkpoint SHA) (`5bab4816`)

---

## Phase 2: `voxelc_api.slang` Transitive Firewall, Surgical Hygiene & `BlockClassification` Convergence (`FR-3`, `FR-4`, `FR-5`) [checkpoint: 6254df2e]
*Goal: Seal the transitive Shader Pack namespace leak, clear 3 low-cost boundary/dead-code warts, and converge `SubchunkExtractor.BlockClassification` onto Phase 2's `BlockStateDescriptorTable` so `P3` Phase 3 inherits a spotless extractor seam.*

- [x] Task: Seal `voxelc_api.slang` transitive `__exported import` firewall (`FR-4`) (`91d2c416`)
  - [x] Write Red test: upgrade `ArchitectureBoundaryGuardTest.java:646-652` to traverse transitive `__exported import` edges from `voxelc_api.slang` and ban `common.material_eval`, `common.general_shading`, `common.general_quad_resolve`, `common.bindless_bindings`, `common.lod_profile_table`, `common.cutout_lod`, `common.chain_lod`, and `StaticGeneralLodSidecar`; verify failure on current `HEAD`
  - [x] Remove unused `__exported import common.shading_common;` and `__exported import common.bindless_bindings;` from `voxelc-core/src/main/resources/assets/voxelc/shaders/api/voxelc_api.slang`, and re-scope `ShaderPackSdkContractTest.java:73-120` to test public `api.voxelc_api` surface (moving any internal `shadeGeneralQuadPixel` check to an explicit internal shader test importing `common.general_shading`; do NOT build `VoxelCFrameContext` until Stage 3)
  - [x] Run `.\gradlew contractTest` and verify Green pass
- [x] Task: Execute 3 surgical architectural hygiene cleanups (`FR-5`) (`7d24cda0`, `5ab582fd`, `b9c98709`)
  - [x] Empty stale `PAUSED_DUAL_TIER_ALLOWLIST` (and `PAUSED_DUAL_TIER_INTERNAL_HELPERS` if 0 unwired classes remain) in `ArchitectureBoundaryGuardTest.java:58-68` and remove stale paused-staging wording in `conductor/architecture-paradigms.md` §4–5; verify `.\gradlew :voxelc-core:contractTest` passes
  - [x] Add failing/Red unit tests in `RenderpearlVulkanBackendPortTest` / `ClientFramePipelineAndContextTest`, surface probed `maxSamplerAnisotropy` via `VulkanPhysicalDeviceInfo` (`VulkanPhysicalDeviceProber`) -> `RenderpearlVulkanBackendPort.ProbeResult`, and delete raw `VK10.vkGetPhysicalDeviceProperties` + `MemoryStack` from `ClientFramePipeline.java:816-830`
  - [x] Physically delete 0-prod-caller V2 cutout distance helpers (`packCutoutLodDistances`, `packCutoutLodParams`, `decodeShell1..3MaxDist`, `decodeClutterMaxDist`, `decodeOpaquePromoMaxPixels`, `decodeOverlayCullMaxPixels`, `decodeDitherHalfBandMeters`, `decodeCutoutLodFlags`) at `FrameUniformsLayout.java:535-560` and update `UniformsAndDiagnosticsLayoutTest`
- [x] Task: Collapse `SubchunkExtractor.BlockClassification` 5 telescoping constructors onto `BlockStateDescriptorTable` (`FR-3`) (`6254df2e`)
  - [x] Write Red tests in `BlockStateDescriptorTableTest` / `BlockStateDescriptorBakerTest` / `SubchunkAndFluidExtractorTest` validating newly added static `BlockState`-intrinsic bits in `BlockStateFlagBit` (reusing unused bits in the existing 32-bit mask) across full `BLOCK_STATE_REGISTRY` with `0` NPEs, and asserting `SubchunkExtractor.BlockClassification` declares strictly `1` constructor (`0` telescoping overloads)
  - [x] Extend `BlockStateFlagBit` + `BlockStateDescriptorTable` + `BlockStateDescriptorBaker` (`classifyBlockFlags` using `EmptyBlockGetter.INSTANCE, BlockPos.ZERO` per `6d3ffcc3` `B1`) with static `BlockState`-intrinsic traits (`BLOCK_ENTITY`, `LIGHT_PERMEABLE`, `FLUID_SOLID_OCCLUDES`, `BLOCKS_MOTION`, `EMISSIVE_RENDERING`), keeping model/mask-dependent flags (`routedCustom3D`, `volumetricCutout`, `cutoutLodOverride`) cleanly passed without misclassifying when `ResourcePackAssetContext` bakes with `macroMasks = null`
  - [x] Delete all 5 telescoping constructors at `SubchunkExtractor.java:81-174`, route `MinecraftSubchunkSource` static trait lookups through `BlockStateDescriptorTable` while preserving the zero-allocation canonical fast path, and update all ~9 adapter test files (`MicroLodEndToEndIntegrationTest`, `Phase2MaterialAndHookTest`, `Phase3RegistriesAndStreamsTest`, `WiringVerificationTest`, `SectionUploadControllerTest`, `TerrainCoordinatorRaceAndUnloadTest`, `SubchunkAndFluidExtractorTest`, `SkyFluidAndStream1UnificationTest`, `PhysicalCutoutLodClassifierTest`)
  - [x] Run `.\gradlew :voxelc-core:fastTest :voxelc-adapter:fastTest :voxelc-adapter:integrationTest` and verify Green pass
- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md` — run `.\gradlew build`, 8-module `npx jscpd` `< 3%`, `.\gradlew repoAtlas`, independent E2A audit verifying `0` ArchUnit cycles & net near-zero/negative prod LOC, attach git notes, and record checkpoint SHA) (`6254df2e`)

---

## Phase 3: Tier-A Multi-Threaded Reload Concurrency Soak (Headless L2 + Live E2A) & Track Sign-Off (`FR-2`) [checkpoint: 8b3847e0]
*Goal: Prove `TierATextureCoordinator` + `PackTextureDiskCache` are deadlock-free and leak-free under overlapping reload/pack-swap/cancellation storms both in headless CI and on live Minecraft 26.3 (`GTX 1070`).*

- [x] Task: Implement headless L2 multi-threaded `TierATextureCoordinator` reload/cancel/pack-swap concurrency soak (`79e4a71a`)
  - [x] Write `@Tag("integration")` soak test (`TierATextureCoordinatorConcurrencySoakTest`) driving `>= 200` overlapping cycles of render-thread `applyBindings`, async reload initiation, mid-encode `CompletableFuture` cancellation, and rapid pack-ID switches over stub Vulkan ops, armed with bounded timeouts + `ThreadMXBean.findDeadlockedThreads()` + full thread dump diagnostics and assertions for `0` deadlocks, `0` uncaught exceptions, `0` leaked pools/generations, and monotonic Set-2 bindings
  - [x] Run `.\gradlew :voxelc-adapter:integrationTest --tests "*TierATextureCoordinatorConcurrencySoakTest*"` and fix any race or lock-ordering bug discovered (do NOT split `TierATextureCoordinator` unless a 2nd distinct lock-ordering deadlock is uncovered)
- [x] Task: Live `runClientWithAgent` E2A pack-swap soak & `/api/shader-isa` verification (`3dc236f4`, `8b3847e0`)
  - [x] Execute closed-loop live E2A verification following `.agents/skills/voxelc-render-debug/SKILL.md` (`runClientVvl -Dvoxelc.automation=true` + `tools/VoxelCDebugCli.java`), performing repeated live reloads and pulling `GET http://127.0.0.1:26300/api/shader-isa` + `/api/gpu-profile` under production `kEnableTierATextures=1` (caught & fixed 2 early-init unbound-tags crashes in `BlockStateLookupCache` & `BlockProfileRegistry`)
  - [x] Confirm `0` client hangs/deadlocks, `0` VVL errors, `Local Memory == 0 B`, `0/0` spills, and `<= 64` live VGPRs across `RASTER_TRANSLUCENT` (`64`), `BLIT_VOXEL` (`48`), and `BLIT_GENERAL` (`56`)
- [x] Task: Phase Verification & Track Final E2E Checkpoint (Refer to `workflow.md` — run full `.\gradlew build`, `.\gradlew gpuSmoke`, 8-module `npx jscpd` `< 3%`, `.\gradlew repoAtlas`, independent E2A rollup, present final Track E2E Verification Checklist for user sign-off, attach git notes, and record final checkpoint SHA) (`8b3847e0`)

## Phase: Review Fixes
- [x] Task: Apply review suggestions f951912
