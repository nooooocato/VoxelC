# Implementation Plan — M3 End-to-End Integration, Wiring & Non-Mock Verification (`m3_integration_wiring_20261127`)

## Phase 1: Composition Root Wiring, Mixin/ClassLoader Fixes & Non-Mock Verification Tests (TDD Red → Green)

- [ ] Task: Write failing non-mock `WiringVerificationTest` (Red Phase)
    - [ ] Verify every Mixin class declared in `voxelc.client.mixins.json` exists, loads cleanly, and declares **zero non-private `static` methods** (preventing `InvalidMixinException` like `crash-2026-11-27_20.10.48-client.txt`)
    - [ ] Simulate Fabric's child-first `KnotClassLoader` with an isolated `URLClassLoader` and assert `DiagnosticsSpi` state (`isAgentAttached()`, `registerControlHost()`, `telemetrySink()`) is shared across ClassLoader boundaries
    - [ ] Assert `VoxelCLiveRenderer` / `VoxelCClientMod` registers a non-null `SectionCompileHooks.SectionCompileListener` on creation/init and clears it on `close()`
    - [ ] Assert feeding a synthetic `SectionSnapshot` through the production ingestion chain (`TerrainCoordinator` → `GreedyMesher` → upload staging) yields `residentSections > 0` and `allocatedQuadSlots > 0`
    - [ ] Assert `VoxelCLiveRenderer.reloadShadersImmediate()` replaces the active `CompiledPipelineBundle` inside `ShaderPackHotReloadBridge`
    - [ ] Run `.\gradlew :voxelc-adapter:test --offline --console=plain` and confirm the new tests fail as expected (Red)

- [ ] Task: Fix `SectionCompilerMixin` visibility, `DiagnosticsSpi` ClassLoader split, section ingestion, hot-reload swap & silent early returns (Green Phase)
    - [ ] Extract `SectionCompileListener`, `setCompileListener(...)`, and `resolveSuppressedRenderShape(...)` from `SectionCompilerMixin` into a non-Mixin `SectionCompileHooks` bridge class so `SectionCompilerMixin` only has `private` `@Inject`/`@Redirect` methods
    - [ ] Fix `DiagnosticsSpi` cross-ClassLoader sharing so `VoxelCAgent.premain` (Bootstrap) and `VoxelCClientMod` (`KnotClassLoader`) share the exact same provider/host/sink state
    - [ ] Register `SectionCompileHooks.setCompileListener(...)` in `VoxelCLiveRenderer` / `VoxelCClientMod` to extract sections via `SubchunkExtractor` and enqueue them into `TerrainCoordinator`, and clear on `close()`
    - [ ] Fix `VoxelCLiveRenderer.reloadShadersImmediate()` to publish the newly compiled `CompiledPipelineBundle` into `ShaderPackHotReloadBridge` (adding a synchronous swap method if needed)
    - [ ] Replace all silent `return;` early exits in active rendering (`VoxelCLiveRenderer.executeActiveFrameStep` and `VoxelCGpuBridge.executeFrame` / `copyOverlayToResolveTargets`) with rate-limited `LOGGER.warn` / `LOGGER.error` logs (keeping compact F3 strictly 4 lines)
    - [ ] Run `.\gradlew test --offline --console=plain` and confirm `WiringVerificationTest` and all existing tests pass (Green)

- [ ] Task: Phase 1 Verification & Checkpoint (Refer to workflow.md)
    - [ ] Run full 4-module `.\gradlew build --offline --console=plain` (JBR 25) and `npx jscpd --threshold 3`
    - [ ] Confirm zero forbidden cross-module imports and all modified files ≤ 600 lines
    - [ ] Commit Phase 1 changes with git notes and record checkpoint SHA

## Phase 2: Walking Skeleton — Minimal Visible Frame & Agent Loop on Real GPU

- [ ] Task: Audit and fix `LevelRendererMixin` render injection point & baseline `MaterialTable` upload (TDD Red → Green)
    - [ ] Inspect Minecraft 26.3 `LevelRenderer.render` bytecode (`javap`) to identify the exact post-clear / post-opaque-terrain injection point so `resolveToMainTarget` is never overwritten by sky or framebuffer clear
    - [ ] Write headless tests verifying baseline `MaterialTable` population & SSBO upload buffer packing (`MaterialEntryLayout`) and `LevelRendererMixin` camera capture + render dispatch separation
    - [ ] Update `LevelRendererMixin` so camera capture runs before world render while VoxelC compute + resolve runs at the verified post-clear/post-terrain hook
    - [ ] Wire `MaterialTable` baseline upload into `VoxelCGpuBridge` (`VmaVulkanRuntime` / `VmaRegionArena` material SSBO) so `SECTION_BOUNDARY`, `NORMAL_MATERIAL`, and `SHADED` modes shade uploaded quads cleanly
    - [ ] Verify `F10` vanilla suppression + `F9` hot-reload pipeline rebuild + `runClientWithAgent` JVM args

- [ ] Task: Phase 2 Verification & Real-GPU Client Checkpoint (Refer to workflow.md)
    - [ ] Run full 4-module `.\gradlew build --offline --console=plain` (JBR 25) and `npx jscpd --threshold 3`
    - [ ] Hand off to user to run `.\gradlew :voxelc-adapter:runClientWithAgent` on GTX 1070 and verify:
        - `agent attached: true`, `http://127.0.0.1:26300` live, `F7` 19-line HUD & 4-line `F3`
        - `residentSections > 0` and visible VoxelC rendering in `SECTION_BOUNDARY`, `NORMAL_MATERIAL`, and `SHADED`
        - Persistent `F10` vanilla suppression and crash-free `F9` shader reload
    - [ ] Record user confirmation in git notes and checkpoint Phase 2

## Phase 3: Remaining Core Subsystem Wiring & Registry Hygiene

- [ ] Task: Wire GPU telemetry (`VulkanTimestampProfiler` & `CounterReadbackLedger`) (TDD Red → Green)
    - [ ] Write failing tests asserting non-empty per-pass GPU timings and diagnostic counters flow into `FrameTelemetryRecord` and `CompactF3HudFormatter`
    - [ ] Integrate `VulkanTimestampProfiler` and `CounterReadbackLedger` into `VoxelCGpuBridge` and `VoxelCLiveRenderer.publishTelemetry(...)`
    - [ ] Verify F3, F7, and Web Inspector JSON report real GPU timings and counters instead of `NaN` / all-zero arrays

- [ ] Task: Wire remaining geometry & material registries (`FluidQuadExtractor`, `CutoutAlphaMaskRegistry`, `DynamicAnimRegistry`, `DynamicCollectionController`) (TDD Red → Green)
    - [ ] Write integration tests verifying fluid quads, cutout alpha masks, animated sprite metadata, and dynamic stream-2 quads flow into `VoxelCGpuBridge` upload buffers
    - [ ] Wire `FluidQuadExtractor` into `SubchunkExtractor` / section ingestion and upload `CutoutAlphaMaskRegistry`, `DynamicAnimRegistry`, and `DynamicCollectionController` buffers in `VoxelCGpuBridge`
    - [ ] Synchronize `conductor/tracks.md` and `conductor/index.md` with all completed/active tracks

- [ ] Task: Phase 3 Verification & Final Real-GPU Checkpoint (Refer to workflow.md)
    - [ ] Run full 4-module `.\gradlew build --offline --console=plain` (JBR 25) and `npx jscpd --threshold 3`
    - [ ] Hand off to user for final real-GPU `runClientWithAgent` verification (live GPU ms, diagnostic counters, fluids/cutouts/dynamic entities)
    - [ ] Attach verification git note and mark track completed
