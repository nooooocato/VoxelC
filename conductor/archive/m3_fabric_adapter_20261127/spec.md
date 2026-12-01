# Track 3 Specification: M3 Fabric & Minecraft 26.3 Adapter Layer

## Scope
Implements the `voxelc-adapter` Fabric client mod bridging Minecraft 26.3 + Renderpearl Vulkan backend to `voxelc-core` and `voxelc-api` without ever depending on `voxelc-agent` (Spec Sections 1.1, 3.1, 3.2, 3.6, 3.7, 4.2, 4.3, 4.5, 5.3, 6.3).

## Deliverables
1. **Phase 1 — Adapter Ports, World Extraction & Dynamic Stream 2 (`dev.voxelc.adapter.{port,world,dynamic}`)**:
   - 4 consolidated adapter port interfaces (`VulkanBackendPort`, `TerrainWorldPort`, `FrameRenderPort`, `DynamicSubmissionPort`).
   - `TerrainCoordinator` (2-thread daemon mesher pool, monotonic `worldEpoch`, backpressure limits, air-only short-circuit).
   - `SubchunkExtractor` & `FluidQuadExtractor` (3-pass `18^3` extraction, decoupled `solidOpaque`/`aoSolid`/`lightBlocking`, buried 6-solid fast-skip, fluid diagonal-behind-solid guard, native triangle splits, `0.001f` inset).
   - `DynamicCollectionController`, `DynamicVertexConsumer` (`NO_OVERLAY = (0, 10)` reset, geometric normal, degenerate rollback), `DynamicTextureResolver` (`Sampler0` lookup, `0L` rejection).
2. **Phase 2 — Controls, F3 HUD, Mixin Consolidation & Fabric Entrypoint (`dev.voxelc.adapter.{control,hud,mixin}`, `VoxelCClientMod`)**:
   - `VoxelCControlController` implementing `ControlHostBridge`: F7 detailed F3 toggle, F8 / Shift+F8 mode cycle + vanilla suppression flip rebuild, F9 shader reload (immediate when OFF, queued when active), F10 manual vanilla suppression toggle + rebuild, `resetDefaults` preserving startup-only `TerrainConfig` fields, fail-safe `onFrameThrowable` marking `INIT_FAILED`.
   - `VoxelCKeybinds` registering F7–F10 Fabric `KeyMapping`s.
   - `CompactF3HudFormatter` (4-line compact F3 summary + delegation to `DiagnosticsSpi.detailedHudProvider()` when F7 active & agent attached) and `F3LinePadder` (character + proportional pixel-width padding).
   - Clean, compiling MC 26.3 / Renderpearl mixins (`DebugScreenOverlayMixin`, `GameRendererMixin`, `LevelRendererMixin`, `ClientLevelMixin`, `VulkanDeviceAccessor`, `VulkanCommandEncoderAccessor`) registered in `voxelc.client.mixins.json`.
   - `FakeClientHost` in `voxelc-core` `testFixtures`.
3. **Phase 3 — User Real-GPU Client Verification (`runClient`)**:
   - Manual checkpoint executed by the user on local Vulkan hardware via `./gradlew :voxelc-adapter:runClient`.
