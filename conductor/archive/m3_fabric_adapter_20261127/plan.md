# Track 3 Implementation Plan: M3 Fabric & Minecraft 26.3 Adapter Layer

## Phase 1: Adapter Ports, World Extraction & Dynamic Stream 2 Collection [checkpoint: 26b37d8]

- [x] Implement `dev.voxelc.adapter.port.*` (`VulkanBackendPort`, `TerrainWorldPort`, `FrameRenderPort`, `DynamicSubmissionPort`) (`26b37d8`)
- [x] Implement `dev.voxelc.adapter.world.*` (`TerrainCoordinator`, `SubchunkExtractor`, `FluidQuadExtractor`) (`26b37d8`)
- [x] Implement `dev.voxelc.adapter.dynamic.*` (`DynamicCollectionController`, `DynamicVertexConsumer`, `DynamicTextureResolver`) (`26b37d8`)
- [x] Implement `RecordingSubmitNodeCollector` in `testFixtures` and pass all `world.*` and `dynamic.*` JUnit 5 tests (`26b37d8`)
- [x] Independent verification: `@verifier` audits Phase 1 (`26b37d8`)

## Phase 2: Controls, F3 HUD, Mixin Consolidation & Fabric Client Entrypoint [checkpoint: a46a152]

- [x] Initialize Conductor Track 3 (`conductor/tracks.md`, `conductor/tracks/m3_fabric_adapter_20261127/*`) (`c128395`)
- [x] Implement `dev.voxelc.adapter.control.*` (`VoxelCControlController`, `VoxelCKeybinds`) (`a46a152`)
- [x] Implement `dev.voxelc.adapter.hud.*` (`CompactF3HudFormatter`, `F3LinePadder`) (`a46a152`)
- [x] Implement `dev.voxelc.adapter.mixin.*` (`DebugScreenOverlayMixin`, `GameRendererMixin`, `LevelRendererMixin`, `ClientLevelMixin`, `VulkanDeviceAccessor`, `VulkanCommandEncoderAccessor`) and wire `voxelc.client.mixins.json` + `VoxelCClientMod` (`a46a152`)
- [x] Implement `FakeClientHost` in `testFixtures` and pass `:voxelc-adapter:compileClientJava` and `control.*` / `hud.*` JUnit 5 tests (`a46a152`)
- [x] Independent verification: `@verifier` audits Phase 2 (`a46a152`)

## Phase 3: User Real-GPU Client Verification (`runClient`) [Manual Checkpoint]

- [ ] User runs `./gradlew :voxelc-adapter:runClient` on local Vulkan 1.2+ GPU
- [ ] Verify F3 compact HUD, F7 detailed HUD (with `-javaagent:voxelc-agent.jar`), F8 / Shift+F8 view modes, F9 shader reload, F10 vanilla suppression
- [ ] Verify Stream 0/1/2 rendering parity vs vanilla, dense forest cutout bitmask hit rate, split-tile 1% Low stability, multi-layer stained-glass deferred K-buffer, and Web Inspector (`127.0.0.1:26300`)
