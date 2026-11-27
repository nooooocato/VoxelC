# Specification — M3 End-to-End Integration, Wiring & Non-Mock Verification (`m3_integration_wiring_20261127`)

## 1. Overview
VoxelC's individual modules (`voxelc-api`, `voxelc-core`, `voxelc-adapter`, `voxelc-agent`) have unit tests passing in isolation, yet real-GPU client execution renders zero sections and empty telemetry due to missing Composition Root wiring, silent early-return fallbacks, and an incorrect `LevelRenderer` injection point.

This track establishes a **single-threaded, TDD-driven integration and wiring pass** that:
1. Locks down all critical wiring invariants with non-mock `WiringVerificationTest` tests before changing production code;
2. Delivers a verified **Walking Skeleton** on the user's GTX 1070 (`residentSections > 0`, visible `SECTION_BOUNDARY` / `NORMAL_MATERIAL` / `SHADED` frames, persistent `F10` vanilla suppression, live `F7` & Web Inspector on `127.0.0.1:26300`);
3. Connects the remaining already-implemented core subsystems (`VulkanTimestampProfiler`, `CounterReadbackLedger`, `MaterialTable`, `FluidQuadExtractor`, `CutoutAlphaMaskRegistry`, `DynamicAnimRegistry`, `DynamicCollectionController`) into the live render loop.

## 2. Verified Root Causes to Resolve
1. **Mixin Visibility Crash (`InvalidMixinException`)**: `SectionCompilerMixin` declares `public static` methods (`setCompileListener`, `resolveSuppressedRenderShape`) and a public nested interface (`SectionCompileListener`), which SpongePowered Mixin rejects on world entry (`crash-2026-11-27_20.10.48-client.txt`).
2. **ClassLoader Split on `DiagnosticsSpi` (`agent attached: false`)**: `runClientWithAgent` loads `instrument.dll` and passes `-Xbootclasspath/a:...voxelc-api.jar`, yet Fabric's child-first `KnotClassLoader` loads a second copy of `dev.voxelc.api.DiagnosticsSpi` from `voxelc-adapter`'s runtime classpath, isolating `VoxelCAgent.premain` (Bootstrap) from `VoxelCClientMod` (`KnotClassLoader`).
3. **Unwired Section Ingestion**: `SectionCompilerMixin` listener hook is never registered by `VoxelCClientMod` or `VoxelCLiveRenderer`, so `TerrainCoordinator` receives 0 sections and `residentSections` remains permanently `0`.
4. **Overwritten Render Injection Point**: `LevelRendererMixin` invokes `VoxelCClientMod.onLevelRenderFrame()` at `LevelRenderer.render` `@At("HEAD")`, before Minecraft clears the framebuffer and renders the sky/world, causing any resolve output to be immediately overwritten.
5. **Silent Early-Return Black Holes & Discarded Hot-Reload**: Multiple early returns in `VoxelCLiveRenderer` and `VoxelCGpuBridge` exit without logging, and `VoxelCLiveRenderer.reloadShadersImmediate()` discards the newly compiled `CompiledPipelineBundle` instead of swapping it into `hotReloadBridge`.
6. **Empty GPU Material & Telemetry Tables**: `MaterialTable`, `BindlessTextureRegistry`, `CutoutAlphaMaskRegistry`, `DynamicAnimRegistry`, `VulkanTimestampProfiler`, and `CounterReadbackLedger` are not wired into `VoxelCGpuBridge` / `VoxelCLiveRenderer`, leaving materials unpopulated and F3/F7/Web Inspector GPU timings & diagnostic counters at `NaN` / `0`.

## 3. Functional Requirements
### FR-1: Explicit Composition Root, Mixin Safety, ClassLoader SPI Sharing & Non-Mock Verification
- Extract all static hooks and pure helper methods (`SectionCompileListener`, `setCompileListener`, `resolveSuppressedRenderShape`) out of `SectionCompilerMixin` into a non-Mixin bridge class (`SectionCompileHooks`), keeping `SectionCompilerMixin` strictly limited to `private` `@Inject`/`@Redirect` handlers.
- Ensure `DiagnosticsSpi` state is shared across child-first `KnotClassLoader` and Bootstrap/App ClassLoaders so `VoxelCClientMod` sees `DiagnosticsSpi.isAgentAttached() == true` and shares `ControlHostBridge`/`TelemetrySink`/`DetailedHudProvider` with `VoxelCAgent`.
- Introduce an explicit composition/wiring entrypoint (`VoxelCClientWiring` or explicit wiring methods in `VoxelCClientMod` / `VoxelCLiveRenderer`) that binds:
  - `SectionCompileHooks.setCompileListener(...)` → `SubchunkExtractor` → `TerrainCoordinator.enqueueExtraction(...)` (and clears it on `close()`);
  - `VoxelCControlController` ↔ `VoxelCLiveRenderer` ↔ `DiagnosticsSpi`;
  - `reloadShadersImmediate()` atomically publishing the compiled `CompiledPipelineBundle` into `ShaderPackHotReloadBridge`.
- Add `WiringVerificationTest` in `voxelc-adapter` that **does not mock internal wiring**:
  - Reflectively validates every Mixin class declared in `voxelc.client.mixins.json` exists, loads cleanly, and **declares zero non-private `static` methods** (excluding `@Accessor`/`@Invoker` interfaces);
  - Simulates Fabric's child-first `KnotClassLoader` with an isolated `URLClassLoader` to assert `DiagnosticsSpi` state is shared across classloader boundaries;
  - Verifies `SectionCompileHooks` compile listener is registered on init and cleared on close;
  - Feeds a real synthetic section into the production ingestion chain (`TerrainCoordinator` → `GreedyMesher` → upload staging) and asserts `residentSections > 0` and `allocatedQuadSlots > 0`;
  - Verifies `reloadShadersImmediate()` replaces the active `CompiledPipelineBundle`.
- Eliminate silent early returns in active rendering paths: every skipped dispatch/copy/resolve must emit a rate-limited `LOGGER.warn` or `LOGGER.error` to the game `.log` (never dumped into the 4-line compact F3 HUD).

### FR-2: Walking Skeleton — Minimal Visible Frame & Agent Loop
- Move `VoxelCClientMod.onLevelRenderFrame()` execution to a post-clear / post-opaque-terrain stage inside `LevelRenderer.render` (while still capturing camera state cleanly) so `RenderpearlResolveBridge.resolveToMainTarget(...)` composites onto the live world color/depth buffer without being overwritten by sky/clear.
- Populate and upload a valid baseline `MaterialTable` (and default UV/material entries matching `SubchunkExtractor` material IDs) into the GPU material SSBO (`VmaVulkanRuntime` / `VmaRegionArena`) so `SECTION_BOUNDARY`, `NORMAL_MATERIAL`, and `SHADED` modes render visible geometry.
- Ensure `F10` vanilla suppression persists cleanly and `F9` hot-reload rebuilds and activates GPU pipelines without crashing.
- Verify `runClientWithAgent` attaches `voxelc-agent` (`agent attached: true`), serves Web Inspector on `http://127.0.0.1:26300`, and toggles the 19-line `F7` detailed HUD.

### FR-3: Remaining Core Subsystem Wiring
- Wire `VulkanTimestampProfiler` and `CounterReadbackLedger` into `VoxelCGpuBridge` & `VoxelCLiveRenderer` so real per-pass GPU timings and GPU diagnostic counters flow into F3, F7, and Web Inspector `FrameTelemetryRecord`.
- Wire `FluidQuadExtractor`, `CutoutAlphaMaskRegistry`, `DynamicAnimRegistry`, and `DynamicCollectionController` into the section/frame extraction and upload flow.
- Keep `conductor/tracks.md` and `conductor/index.md` synchronized with all active/completed tracks.

## 4. Non-Functional Requirements
- **Strict Module Boundaries**: Preserve `AGENTS.md` guardrails (`voxelc-api` JDK 25 stdlib only; `voxelc-core` zero `net.minecraft.*`/`com.mojang.*`; `voxelc-adapter` zero `voxelc-agent` dependency).
- **File Size & Duplication**: No source file exceeding ~600 lines; full 4-module `npx jscpd` duplication < 3%.
- **Single-Threaded Execution**: No swarm workers spawned for this track; every phase independently verified before committing.
- **Real-GPU Verification**: All `runClientWithAgent` executions are performed by the user on GTX 1070.

## 5. Acceptance Criteria
1. `WiringVerificationTest` fails before wiring fixes (TDD Red) and passes after fixes (TDD Green), with zero mocks on internal composition.
2. Full 4-module `.\gradlew build --offline --console=plain` (JBR 25) and `npx jscpd --threshold 3` pass at every phase checkpoint.
3. **Phase 2 Real-GPU Checkpoint (User on GTX 1070)**:
   - `latest.log` shows `agent attached: true` and `Web Inspector: http://127.0.0.1:26300`;
   - `http://127.0.0.1:26300` loads and displays live frame telemetry;
   - `F7` toggles the 19-line detailed HUD; `F3` stays clean 4 lines;
   - Entering a world shows `residentSections > 0` and visible VoxelC rendering in `SECTION_BOUNDARY`, `NORMAL_MATERIAL`, and `SHADED`;
   - `F10` persistently suppresses vanilla terrain; `F9` reloads shaders without error.
4. **Phase 3 Real-GPU Checkpoint (User on GTX 1070)**:
   - F3 / F7 / Web Inspector show non-NaN GPU timings and live diagnostic counters;
   - Fluids, cutouts, and dynamic entities render through the wired streams.

## 6. Out of Scope
- External custom third-party shader pack loading UI or file watcher beyond existing `F9` hot-reload.
- Mobile TBDR driver workarounds (deferred to post-desktop verification).
- Pushing to GitHub remote (requires explicit user confirmation).
