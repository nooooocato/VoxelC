# Specification: Adapter Hexagonal 4-Port Boundary, Root Runtime & Complete Lifecycle FSM (Track C)

**Track Type:** Architectural Refactor + Bug Fix  
**Dependencies:** Requires Track A (`arch_paradigms_and_p0_stabilization_20261205`). Runs in parallel with Tracks B and D; final DTO cutover onto Track B's `FrameDispatchRequest` / `SectionUploadPayload` occurs in Track E (`convergence_cutover_and_deadcode_sweep_20261205`).

## 1. Overview & Parallel Write-Scope Isolation
Align `voxelc-adapter` with VoxelC's 4-Port hexagonal boundary (`HostWorldPort`, `HostModelPort`, `VulkanHostGraphicsPort`, `HostClientPort` frozen in Track A), replace scattered mutable `static` global state with an instantiated `VoxelCClientRuntime` root container, consolidate all 11 `@Mixin` classes behind a thin `ClientFrameLifecycleBridge` with a single authoritative `mainRenderTarget` viewport source (fixing minimized-window `0x0 -> 1x1` GPU `DEVICE_LOST` hazards), formalize Stream 2 / Hand capture as a complete real-world FSM (`DynamicFrameCaptureSession`), move resource reload / dimension switch / singleplayer quit orchestration onto synchronous Fabric `v1` lifecycle hooks + an ordered `ClientLifecycleParticipant` bus, and eliminate `compileSync` / `onChunkUnload` races in `TerrainCoordinator`.

- **Strict Parallel Write Scope**: Exclusively `voxelc-adapter/**` (plus closing the 7-file temporary Renderpearl allowlist in `ArchitectureBoundaryGuardTest.java` if agreed, or verifying zero remaining imports outside `dev.voxelc.adapter.backend.vulkan` + `dev.voxelc.adapter.mixin`). Consumes `PackedTextureHandle`, 4-Port, `Oct16NormalCodec`, and `Stream1QuadList` already delivered by Track A — **zero edits to `voxelc-core` business/layout classes or `*.slang`**.

## 2. Functional Requirements

### FR-C1: Instantiated Root Container, Thin Mixin ACL, Authoritative Viewport & 4-Port Convergence
1. **4-Port Convergence & Dead-Port/Registry Retirement**:
   - Implement `HostWorldPort`, `HostModelPort`, `VulkanHostGraphicsPort` (`extends HostGraphicsPort`), and `HostClientPort` in `voxelc-adapter`.
   - Retire all 5 legacy ports (`TerrainWorldPort` [0 callers], `FrameRenderPort` [0 callers], `DynamicSubmissionPort`, `ResolveTargetPort`, `VulkanBackendPort` — updating `VulkanConstMixin` to reference `HostGraphicsPort.CUSTOM_STORAGE_IMAGE_USAGE_BIT`) **and** delete the 0-caller `DynamicExtractor` / `DynamicExtractorRegistry` / `VoxelCRenderModule.registerDynamicExtractors` dead scaffolding.
2. **Renderpearl Handle Consolidation (`dev.voxelc.adapter.backend.vulkan`)**:
   - Move all non-Mixin `com.mojang.renderpearl.backend.vulkan.*` handle unwrapping and feature descriptors (across `RenderpearlCameraExtractor`, `RenderpearlResolveBridge`, `SkyAndCloudExtractor`, `Stream2FeatureCapture`, `RenderpearlVulkanBackendPort`, `VoxelCFeatureSets`, and `VoxelCFeatureSetsTest`) into the dedicated **`dev.voxelc.adapter.backend.vulkan`** package, leaving only `dev.voxelc.adapter.backend.vulkan` and the 4 mandatory SpongePowered Mixin/Accessor files in `dev.voxelc.adapter.mixin` (`VulkanCommandEncoderAccessor`, `VulkanConstMixin`, `VulkanDeviceAccessor`, `VulkanFeatureSetsMixin`).
3. **`VoxelCClientRuntime` Root Container & Static/Dead-Code Purge**:
   - Move mutable `static` runtime state out of `VoxelCClientMod`, `RenderpearlCameraExtractor`, `SkyAndCloudExtractor`, `Stream2FeatureCapture`, and `SectionCompileHooks` (fixing the non-atomic `minTrackedSecY`/`maxTrackedSecY` worker race) into an instantiated `VoxelCClientRuntime` (referenced solely via a single `static volatile` pointer in `ClientFrameLifecycleBridge` for Mixin entrypoints); lifecycle-scope caches in `CutoutSpriteMaskHelper` and `MinecraftSubchunkSource`.
   - Delete dead fields and 0-caller methods: `VoxelCClientMod.inWorldRender`, `VoxelCLiveRenderer.initialCatchUpFrames` & `consecutiveDrainedFrames`, `VoxelCGpuBridge.isSectionResident` & `measureVisibleCoverage`, `VanillaVisibilityBridge.measureVisibleCoverage`, `VoxelCLiveRenderer.prewarmShadersAsync`, `reloadShadersImmediate`, `SectionCompileHooks.resolveSuppressedRenderShape`, and the per-frame `new Matrix4f()` heap allocation in `GameRendererMixin:57`.
4. **Thin 1-Line Mixin Forwarders, LVT Fixes & Minimized-Window (`0x0`) Guard**:
   - Route `LevelRendererMixin`, `GameRendererMixin`, `CloudRendererMixin`, `ChunkSectionsToRenderMixin`, `ClientLevelMixin`, `DebugScreenOverlayMixin`, `QuadParticleFeatureRendererMixin`, `RenderTypeFeatureRendererMixin`, `SectionCompilerMixin`, plus a `Minecraft.clearClientLevel` / `GameRenderer.resetData` teardown Mixin through 1-line forwarders on `ClientFrameLifecycleBridge`.
   - Fix **all 4** misnamed LVT boolean parameters in `LevelRendererMixin` (verified against MC 26.3 bytecode: in `voxelc$onBeforeMainPassExecute`, rename `renderBlockOutline -> useImprovedTransparency`, `hasOit -> hasAlwaysOnTopGizmos`, `renderClouds -> consistentDepthRequired`; in `voxelc$onAfterFrameGraphExecute`, rename `renderClouds -> hasPostEffects`).
   - **Authoritative Viewport & Iconified Short-Circuit**: Derive per-frame viewport width/height exclusively from `mainRenderTarget.width / height` (eliminating the 3 inconsistent sources). When `Window.isIconified()` or `width <= 0 || height <= 0`, short-circuit VoxelC frame dispatch cleanly **without** clamping and reallocating `ViewportResourceSet` / resolve targets to `1x1` (preventing `1920x1080` shader writes into `1x1` buffers -> `VK_ERROR_DEVICE_LOST`).

### FR-C2: Complete `DynamicFrameCaptureSession` FSM, Zero-Alloc Classifier & ReBAR Wiring
1. **Complete Real-World FSM Transition Table (`DynamicFrameCaptureSession`)**:
   Replace `Stream2FeatureCapture`'s 11 static fields and 7 scattered `finishCaptureForFrame()` calls with an explicit instance state machine handling all MC 26.3 render paths without false exceptions:
   - `IDLE --beginWorld3D(frameIndex)--> WORLD_3D` (remains `IDLE` if takeover not ready, view mode `OFF`, non-bindless, or window iconified).
   - `WORLD_3D --finishWorld3DAndUpload()--> WORLD_FLUSHED` (`IDLE --finishWorld3DIfActive()--> IDLE` valid no-op returning 0 quads).
   - `WORLD_FLUSHED --beginFirstPersonHand()--> FIRST_PERSON_HAND` **only when** `capturedFrameIndex == currentFrameIndex` and `VulkanFrameExecutor.shouldRecordMode(mode)` is true; `IDLE --beginFirstPersonHand()--> IDLE` returns `false` gracefully without throwing (preventing post-world-switch frame-1 mid-frame `initialTakeoverReady = true` from appending onto an un-rotated ring slot!).
   - `FIRST_PERSON_HAND --finishHandAndUpload()--> IDLE` (`WORLD_FLUSHED | IDLE --finishHandIfActive()--> IDLE` valid non-throwing transition returning `HandCaptureRange.EMPTY`, supporting non-F10 `F8` debug views and `F1`/`F5`/spectator/mod-cancelled hand passes).
   - `{IDLE, WORLD_3D, WORLD_FLUSHED, FIRST_PERSON_HAND} --endFrameOrAbort()--> IDLE` (invoked unconditionally at `renderLevel` RETURN, `onWorldUnload`, `onFrameThrowable`, and `close` so `ScreenEffectRenderer` and 2D GUI are never captured).
   - Throw `IllegalStateException` on true illegal re-entrancy (`WORLD_3D -> FIRST_PERSON_HAND`, `WORLD_3D -> WORLD_3D`, `FIRST_PERSON_HAND -> WORLD_3D`, `FIRST_PERSON_HAND -> FIRST_PERSON_HAND`).
2. **Pool/Classifier Decomposition & ReBAR `mapSlot` Activation**:
   - Split `Stream2FeatureCapture` (`617L`) into `DynamicFrameCaptureSession`, `Stream2PipelineClassifier` (keying config cache by `(RenderType, RendererOverrideKind)` `DEFAULT | FLAME | SHADOW` to eliminate per-frame `ArrayList` + hex `String` allocations on entity shadows & flames), and `Stream2ConsumerPool` (keyed by `(RenderType, BatchConfig)`).
   - Forward `mapSlot(int, int)` in `VoxelCRegistrySync`'s `DynamicQuadRingBackend` proxy (`:72-90`) and invoke `DynamicQuadRingBuffer.rebindBackend()` (or construct after backend attach) so VMA persistent-mapped / ReBAR zero-copy actually activates in production instead of allocating 15 MiB of heap fallback buffers.

### FR-C3: Synchronous Fabric `v1` Reload, Dimension-Switch & Singleplayer-Quit Lifecycle Bus
1. **Fabric `0.166.2+26.3` `ResourceLoader` (`v1`) & Synchronous World Hooks**:
   - Register resource reload via `net.fabricmc.fabric.api.resource.v1.ResourceLoader.get(PackType.CLIENT_RESOURCES).registerReloadListener(...)` ordered **after** `ResourceReloaderKeys.Client.ATLAS` and `MODELS` (executing on the render thread after `AtlasManager`/`ModelManager` and *before* `levelExtractor.allChanged()`, completely outside `LevelRenderer.render`), supplemented by an atlas-handle fallback check independent of `liveBindlessBackend`.
   - Wire `ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE` **and** a `Minecraft.clearClientLevel` / `GameRenderer.resetData` teardown hook so Nether/End portal dimension switches and Singleplayer *"Save & Quit to Title"* execute `onWorldSwitch` / `onWorldUnload` synchronously at level transition time — **eliminating** mid-frame `syncMinecraftWorldState(false)` resets inside `onLevelRenderFrame` (which clobbered same-frame sky, Stream 2 slots, and early Nether chunks) and freeing hundreds of MiBs of `VmaRegionArena` VRAM on Title Screen!
2. **Ordered `ClientLifecycleParticipant` Sequence & Authoritative `frameIndex`**:
   - Distinguish `onResourceReload(ReloadContext)` vs. `onWorldUnload()` across ordered participants:
     1. `DynamicFrameCaptureSession` (`endFrameOrAbort` + `invalidateRenderTypeCache`),
     2. `VoxelCRegistrySync` (`BindlessTextureRegistry`, `BlockMaterialRegistry`, `CutoutAlphaMaskRegistry`, `CutoutSpriteMaskHelper`, `MinecraftSubchunkSource`, `MicroLodGsonLoader` — note `TierATextureArrayPoolManager` exposes the participant hook without creating dead un-wired instances prior to `dual_tier_texture_contract_p0` Phase 4),
     3. **`ShaderPipelineManager`** (queues shader recompilation whenever `MicroLodGsonLoader.reloadFromClient()` changes the compiled `LodProfileGpu` Slang overlay so CPU `lodProfileId`s and GPU tables never drift after `F3+T`!),
     4. `SkyAndCloudExtractor` & `RenderpearlCameraExtractor` (invalidate cached bindless texture slots on reload *without* wiping same-frame sky state; full `reset()` on `onWorldUnload`),
     5. `TerrainCoordinator` + `SectionCompileHooks` + `VoxelCGpuBridge` (`resetWorld` / arena / visibility reset + section rebuild).
   - Make `syncBlockAtlasPin(long frameIndex)` a pure descriptor sync receiving the authoritative `VoxelCLiveRenderer.frameIndex` (preventing 0-frame premature reclamation of 3-frame deferred bindless slots after `OFF`-mode reloads).

### FR-C4: Dual-Point Section Versioning, `onChunkUnload` Cleanup, Packing Dedup & Class Slimming
1. **`TerrainCoordinator` Dual-Point Sequence Guard, `sync` Queue & `onChunkUnload` Cleanup**:
   - Assign monotonic per-section sequence numbers across all 3 enqueue paths (`bg`, `priority`, `sync`) and validate `seq == latestSeq(coord)` **at BOTH worker completion (`before pendingUploads.add`) AND upload drain (`pollPriorityUpload` / `pollBackgroundUpload`)** so a `pendingUploads` item queued 0.1 ms earlier cannot overwrite a `sync`/`priority` edit drained earlier in the same frame!
   - Separate `syncPendingUploads` (drained unconditionally per frame for multi-section piston `compileSync`, bounded only by hard 100% staging capacity) from async 2ms-budgeted `priorityPendingUploads`; move `installSectionCompileHook` out of `VoxelCRegistrySync`.
   - Wire `onChunkUnload(chunkX, chunkZ)` into `TerrainCoordinator` to discard queued/completed sections for that column and remove per-section sequence entries (fixing zombie chunk resurrection into `VmaRegionArena` and unbounded sequence-map growth).
2. **Extraction/Packing Deduplication & Sky/Fluid Fixes**:
   - Adopt Track A's `Stream1QuadList` across all 8 adapter world extraction classes (`SubchunkExtractor`, `SubchunkStream1Baker`, `MinecraftSubchunkSource`, `VanillaFluidQuadBridge`, `FluidQuadExtractor`, `FluidQuadGreedyMerger`, `BackgroundSectionPacker`, `SectionUploadController`); make `SectionUploadController` reuse `BackgroundSectionPacker.pack(...)` when `packed == null` (updating `SectionUploadControllerTest` & `BiomePaletteTrimTest`); replace duplicate `encodeOct16Normal` copies in `DynamicVertexConsumer` and `VanillaFluidQuadBridge` with Track A's `Oct16NormalCodec`.
   - Fix all 4 `SkyAndCloudExtractor` defects: use `cloudAlphaByte / 255.0f` instead of hardcoded `0.8f`, replace magic `400L` with named `CLOUD_WRAP_TICKS`, cache celestial/sky bindless slots across frames (invalidated on reload), and use per-stage reload-resettable failure log flags.
   - Fix `VanillaFluidQuadBridge` (`:158`): replace `((vLight[0] >>> 4) & 0xF) >= 15` (which misclassified water adjacent to torches/lava as emissive, breaking smooth LightGrid and `FluidQuadGreedyMerger`!) with `blockState.getLightEmission() > 0`.
3. **Decompose All `>= 600`-Line Adapter Classes**:
   - Split `VoxelCGpuBridge` (`730L`), `TerrainCoordinator` (`665L`), `VoxelCLiveRenderer` (`653L`), `RenderpearlCameraExtractor` (`612L`), **and `RenderpearlResolveBridge` (`600L`)** (while keeping `SubchunkExtractor` `594L` well `< 600L`) so every Java file in `voxelc-adapter` is strictly `< 600` lines.

## 3. Non-Functional Requirements & Acceptance Criteria
- Zero Renderpearl imports outside `dev.voxelc.adapter.backend.vulkan` and `dev.voxelc.adapter.mixin`.
- Unit tests verify: complete FSM legal/short-circuit/illegal transitions (incl. `F8` debug views & post-world-switch frame 1), minimized `0x0` window short-circuit, non-bindless `F3+T` reload + `MicroLodGsonLoader -> ShaderPipelineManager` notification, synchronous dimension switch & singleplayer quit teardown, dual-point per-section sequence rejection, and `onChunkUnload` zombie-upload prevention.
- Every Java file in `voxelc-adapter` `< 600` lines; zero files modified in `voxelc-core` business/layout packages or `*.slang`; 6-module `./gradlew build` and `npx jscpd < 3%` pass.

## 4. Out of Scope
- Switching `VoxelCGpuBridge` / `SectionUploadController` / `SkyAndCloudExtractor` onto Track B's `FrameDispatchRequest` / `SectionUploadPayload` / grouped `SkyAndCloudUniforms` (executed cleanly in Track E once Tracks B and C merge).
- Clipmap `LOD 0..5`, COW `PalettedContainer.copy()` streaming, and `.vclod` disk caching (`world_streaming_lod_v4_20261203`).
