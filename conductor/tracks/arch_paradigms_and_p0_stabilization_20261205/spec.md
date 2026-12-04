# Specification: Architecture Paradigms Constitution, CI Guardrails, P0 Bug Stabilization & API Contract Freeze (Track A)

**Track Type:** Chore + Bug Fix + Architectural Contract Freeze  
**Execution Role:** Serial Prerequisite for Parallel Tracks B (`rendergraph_production_unification_20261205`), C (`adapter_hexagonal_lifecycle_refactor_20261205`), and D (`shader_modularization_and_sidecar_cleanup_20261205`).

## 1. Overview
Establish VoxelC's authoritative 6-module Software Architecture Paradigms Constitution (`conductor/architecture-paradigms.md`) and automated CI boundary guardrails, eliminate all P0 correctness, synchronization, and resource-leak bugs exposed between `528da499` and `HEAD`, and freeze the shared `voxelc-api` contracts (`PackedTextureHandle` and the 4-Port `dev.voxelc.api.host` interfaces) so Tracks B, C, and D can execute concurrently in Swarm without contract drift or merge conflicts.

## 2. Functional Requirements

### FR-A1: Architecture Paradigms Constitution & Rule Alignment
- Link `conductor/architecture-paradigms.md` from `conductor/index.md` and `AGENTS.md`.
- Record the explicit shader register gate in `AGENTS.md` (live driver ISA `/api/shader-isa` target `<= 64` VGPRs, offline `ptxas <= 76` for hot passes, `0/0` register spills across all passes).

### FR-A2: Automated CI Architecture Guardrails (`ArchitectureBoundaryGuardTest`)
Expand `ArchitectureBoundaryGuardTest` to enforce hard CI fitness gates:
1. **6-Module Import Isolation**:
   - `voxelc-api`: JDK 25 stdlib only (no Minecraft, Fabric, LWJGL, `voxelc-core`, `voxelc-shader-compiler`, `voxelc-texture`, or `voxelc-agent`).
   - `voxelc-texture`: `voxelc-api` + `lwjgl-ktx`/`lwjgl-core`/SLF4J only (no Vulkan, Minecraft, Fabric, or `voxelc-core`).
   - `voxelc-shader-compiler`: zero Vulkan, LWJGL, Minecraft, Fabric, `voxelc-api`, `voxelc-core`, `voxelc-adapter`, or `voxelc-agent`; `io.github.refux.slang` strictly confined to `dev.voxelc.compiler.backend.refux`.
   - `voxelc-core`: zero `net.minecraft.*`, `com.mojang.*`, Fabric API, `voxelc-agent`, or `io.github.refux.slang.*`.
   - `voxelc-adapter`: zero `voxelc-agent` or `io.github.refux.slang.*`.
   - `voxelc-agent`: `voxelc-api` + JDK 25 APIs only (no JFR, `voxelc-core`, or `voxelc-adapter`).
2. **Renderpearl Boundary Guardrail**: `com.mojang.renderpearl.backend.vulkan.*` confined to the `HostGraphicsPort` backend implementation package (using a minimal temporary allowlist in Track A that Track C shrinks to zero).
3. **Sync2 Barrier Guardrail**: Prohibit direct `VK13.vkCmdPipelineBarrier2` calls anywhere in the repository outside `VulkanSync2` and `Sync2BarrierEmitter`.
*(Note: The ~600-line file guideline and zero-mutable-static-state discipline remain code-review standards rather than failing unit tests.)*

### FR-A3: P0 Correctness & Resource-Leak Stabilization
1. **Hand Capture Phase Guard**: Add an explicit `capturePhase == CapturePhase.FIRST_PERSON_HAND` check inside `Stream2FeatureCapture.finishHandCaptureAndUpload()` so non-suppressed debug views (`suppressVanillaHand == false && diffCompare == false`) never re-upload and re-render world Stream 2 quads with HUD projection.
2. **Sky & Clouds NaN + Bandwidth Fix (`sky_and_clouds.slang`)**: Check `dot(rawCross, rawCross) < 1e-6` *before* `normalize()` in `evaluateCelestialSprite` (preventing NaN propagation from `normalize(0)`), and defer `uOutColor[tid.xy]` reads/writes on `!isSky` terrain pixels until `marchCloudLayer` produces `cloud.a > 0.001`.
3. **IEEE-754 Subnormal FTZ Elimination (`DynamicAnimFrame`)**: Replace `float2 uvOffsetA/B` bit-pun integer storage in `DynamicAnimFrameLayout` and `v2_types.slang` with `uint2` storage (`asfloat()` for UV mode, direct unsigned read for `ANIM_FLAG_LAYER_MODE`), eliminating silent FTZ zeroing of layer offsets `< 0x0080_0000`.
4. **`VulkanTierAArrayBackend` & `TierATextureArrayPoolManager` Fixes**:
   - Switch `transitionSubresource` from `VK13.vkCmdPipelineBarrier2` to `VulkanSync2.cmdPipelineBarrier2`.
   - Fix `VkSampler` ownership transfer during `growAndCopyPool` so sampler handles never leak.
   - Replace silent layer-copy drop when `pendingCmd == null` with an explicit pending-copy queue or fail-fast error.
   - Replace per-layer-per-mip `createHostStagingBuffer` + 2-barrier storm with batched staging + coalesced barriers.
   - Make `TierATextureArrayPoolManager.setCurrentFrame(long)` `synchronized` (or `volatile`) for visibility consistency.
5. **CPU/GPU Cutout Mask Parity (`GeneralQuadCodec`)**: Match `v2_types.slang`'s `isGeneralCameraRelative(q)` guard in `GeneralQuadCodec.resolveCutoutMaskId(...)` (returning `0`).
6. **Tier B Animation UV & Tiered Alpha Fixes**: Separate `localUv` from `atlasUv` in `IGeneralAlbedoSampler` (`blit_general.slang`, `raster_translucent.slang`) so Tier B animated quads do not multiply `anim.uvSize` twice; fix `sampleTieredAlpha*` to respect Tier B `animSlot` and fall back to `g_ColorArrays` for Tier A when `alphaTexHandle == ALPHA_HANDLE_NONE`.
7. **Explicit Bindless Slot Sentinel**: Return `BindlessTextureRegistry.INVALID_SLOT = -1` on allocation failure instead of `BLOCK_ATLAS_SLOT (0)`, removing the fragile `!location.getPath().contains("blocks")` heuristic in `Stream2FeatureCapture` and `SkyAndCloudExtractor`.

### FR-A4: Freeze `voxelc-api` Shared Contracts & Split `DiagnosticsSpiBridge`
1. Introduce `dev.voxelc.api.contract.PackedTextureHandle` (immutable pure-Java value object enforcing Tier A/B encoding and valid 6-bit `poolId` bounds, eliminating the raw `0` -> Tier A `(0,0)` footgun across `MaterialEntryLayout`, `MaterialTable`, and `BlockMaterialRegistry`; align `MaterialEntryLayout`'s `[30:24]` comment with its 6-bit `0x3F` mask).
2. Define the pure JDK 25 4-Port interfaces in `dev.voxelc.api.host`: `HostWorldPort`, `HostModelPort`, `HostGraphicsPort`, and `HostClientPort` (zero LWJGL/Vulkan/JOML/Minecraft dependencies) ready for Track B and Track C alignment.
3. Split the 5 package-private `Foreign*` cross-ClassLoader proxy classes out of `DiagnosticsSpiBridge.java` (644 lines -> `< 600` lines) while preserving exact behavior and all existing tests.

## 3. Non-Functional Requirements & Acceptance Criteria
- All 6 Gradle modules pass `./gradlew test` and `./gradlew build`, including new unit tests covering `ArchitectureBoundaryGuardTest` extensions, `PackedTextureHandle`, `dev.voxelc.api.host` 4-Port contracts, and all 7 P0 fixes.
- `ShaderStaticMetricsReportTest` passes with `0/0` spills and within budgets; `npx jscpd` duplication stays `< 3%`.
- Live verification (`:voxelc-adapter:runClientWithAgent`) confirms clean rendering (World, Sky/Clouds, Hand, Diff View) and healthy `/api/shader-isa` + `/api/metrics`.

## 4. Out of Scope
- Switching `VulkanFrameExecutor` onto `RenderGraph` or deleting `ComputeDispatchTemplate` (Track B).
- Refactoring `VoxelCClientRuntime`, `Stream2FeatureCapture` FSM, or `ClientResourceReloadCoordinator` beyond the FR-A3/FR-A4 P0 fixes (Track C).
- Changing `StaticGeneralLodSidecar` shader bindings or splitting `shading_common.slang` (Track D).
- Implementing `voxelc-texture` Phase 3/4 KTX2 encoding or transcoding.
