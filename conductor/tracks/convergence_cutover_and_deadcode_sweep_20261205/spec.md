# Specification: Cross-Module DTO Cutover, Shim Deletion, Zero-Orphan Audit & Live VVL Torture Gate (Track E)

**Track Type:** Serial Convergence Refactor & End-to-End Integration Gate  
**Dependencies:** Requires Tracks B (`rendergraph_production_unification_20261205`), C (`adapter_hexagonal_lifecycle_refactor_20261205`), and D (`shader_modularization_and_sidecar_cleanup_20261205`) to be merged. Must complete before resuming `dual_tier_texture_contract_p0_20261204` (Phase 3/4) and `world_streaming_lod_v4_20261203`.

## 1. Overview
To allow Tracks B (`voxelc-core` Java), C (`voxelc-adapter`), and D (`shaders` + `ComputePassId`) to execute concurrently in Swarm with strictly disjoint file write sets and zero merge conflicts, Track B retained thin `@Deprecated(forRemoval = true)` forwarding shims on its adapter-facing signatures. Track E is the mandatory serial convergence and cleanup ("zero leftover debt") gate that cuts Track C's freshly decomposed `voxelc-adapter` components over to Track B's immutable request DTOs, deletes **every** transitional shim, reconciles Track B's `RenderGraph` with Track D's updated `ComputePassId` bindings, verifies via automated tests that **zero un-wired ("architectural bonsai") classes remain**, and executes the full live-GPU Vulkan Validation Layer + lifecycle torture matrix.

## 2. Functional Requirements

### FR-E1: Adapter -> Core DTO Cutover & Complete Shim Deletion
1. **Migrate `voxelc-adapter` Call Sites (`src/client` & `src/test`)**:
   - Switch Track C's split `VoxelCGpuBridge` / frame dispatchers from the 20-arg `recordFrame` and 17-arg `recordDynamicSubFrame` to `VulkanFrameExecutor.recordFrame(FrameDispatchRequest)` and `recordHandSubFrame(HandSubFrameRequest)` (invoking `dynamicQuadRing.beginFrame(frameIndex)` every frame).
   - Switch `SectionUploadController` (and `SectionUploadControllerTest`, `VanillaVisibilityBridgeTest`, `Phase2MaterialAndHookTest`) to `VmaRegionArena.uploadSection(SectionUploadPayload, ...)`.
   - Switch `VoxelCGpuBridge` and `dev.voxelc.adapter.backend.vulkan` resolve targets to `ViewportResourceSet`'s nested sub-records.
   - Switch `SkyAndCloudExtractor` and `SkyCloudsAndHandIntegrationTest` to Track B's grouped `SkyAndCloudUniforms` sub-records / Builder.
2. **Zero `@Deprecated(forRemoval = true)` Shims Remaining**:
   - Delete all `@Deprecated(forRemoval = true)` compatibility constructors, methods, and delegate getters from `VulkanFrameExecutor`, `VmaRegionArena`, `ViewportResourceSet`, `VmaVulkanRuntime`, and `SkyAndCloudUniformsLayout`.

### FR-E2: `RenderGraph` × `ComputePassId` Binding Reconciliation & Automated Zero-Orphan Gate
1. **Cross-Track Binding Verification**:
   - Verify `RenderGraphExecutor` and `RuntimeResourceStateTracker` reflect Track D's `ComputePassId` updates (`staticGeneralLodSidecars` bound on `BLIT_GENERAL`, `DEBUG_BLIT`, `RASTER_TRANSLUCENT`; dead `hiZSampler` removed from `RASTER_TRANSLUCENT`), and ensure `RenderGraphProductionPlanTest` + `ShaderDescriptorBindingParityTest` + `VulkanRuntimeTest` assert exact post-convergence counts.
2. **Automated Zero-Orphan & Zero-Allowlist Guardrails (`ArchitectureBoundaryGuardTest`)**:
   - Verify `ArchitectureBoundaryGuardTest` has **zero** temporary Renderpearl allowlist entries remaining (only `dev.voxelc.adapter.backend.vulkan` and SpongePowered Mixin's `dev.voxelc.adapter.mixin`).
   - Add an automated test asserting:
     - Zero `@Deprecated(forRemoval = true)` annotations remain anywhere in `src/main` or `src/client`.
     - ReBAR `DynamicQuadRingBuffer.mapSlot` zero-copy path is active when attached to `VulkanDynamicQuadRing` (zero 5 MiB heap fallback allocation).
     - All Java files in refactored packages and all `.slang` files in `shaders/common/` are `< 600` lines.
     - Only the 5 explicitly documented paused-track classes (`VulkanTierAArrayBackend`, `TierATextureArrayPoolManager`, `GpuTextureFormatNegotiator`, `MacroMaskHeaderLayout`, `DynamicAnimRegistry` — reserved for `dual_tier_texture_contract_p0_20261204` Phase 3/4) are allowlisted as staged components.

### FR-E3: End-to-End Real-GPU VVL, Shader ISA & Lifecycle Torture Matrix
Execute `:voxelc-adapter:runClientWithAgent` with **Vulkan Validation Layers (`VK_LAYER_KHRONOS_validation`)** enabled and verify **zero validation errors/warnings** and **zero visual regressions** across:
1. **Render Pipeline & Telemetry**: World (Stream 0 + Stream 1 + Stream 2), Two-Phase SPD Hi-Z (`runPhase2` ON/OFF), conditional `BLIT_GENERAL` skip, Sky/Clouds (Overworld sunrise/noon/night, Nether, End flash), First-Person Hand, `/api/shader-isa` (`<= 64` VGPR target, `0/0` spills), and `/api/metrics` (`ENV_SKY_CLOUDS` & `HAND_SUBFRAME` timestamps populated, `gpuTotalMs <= gpuSpanMs`).
2. **FSM & Debug Modes**: Cycling all `F8` `DebugViewMode`s (with `F10` Diff View both OFF and ON), `F1` hide HUD, `F5` third-person, and Spectator mode — zero `IllegalStateException`s and zero world-entity ghosting in HUD projection.
3. **Lifecycle, Reload & Window Torture**:
   - `F3+T` resource reload (both bindless ON and simulated fallback, plus modified `lod_profiles/*.json` triggering `ShaderPipelineManager` Slang overlay recompile).
   - Nether/End portal dimension transitions (no sky/entity flicker or dropped initial chunks).
   - Singleplayer *"Save & Quit to Title"* -> verify `VmaRegionArena` VRAM is released on Title Screen -> re-enter world cleanly.
   - Window minimize (`0x0` iconify) for 5 seconds -> restore to `1920x1080` -> zero `DEVICE_LOST` or `1x1` reallocation hazards.
4. **World & Shading Edge Cases**: Multi-section piston extension/retraction (`compileSync` zero frame tear), chunk fly-away unload (`onChunkUnload` zero zombie re-upload), stretched vine chains (`span = 1..4` exact tiling + LightGrid + fog), clear vs. stained glass, water next to torches/lava (smooth LightGrid + greedy merge), grass-side overlays, Tier A stairs/slabs/torches, and Creeper fuse / TNT white-flash intensity.

## 3. Acceptance Criteria
- Full `./gradlew build` across all 6 Gradle modules passes.
- `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`, `sm_61` & `sm_86`) passes with `0/0` spills and hot passes `ptxas <= 76`.
- 6-module `npx jscpd` duplication stays `< 3%`.
- Zero `@Deprecated(forRemoval = true)` shims, zero temporary Renderpearl allowlist entries, and 100% green VVL + `/api/shader-isa` + `/api/metrics` live torture run.
