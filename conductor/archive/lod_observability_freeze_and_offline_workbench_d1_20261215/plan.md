# Track D1 Implementation Plan: LOD Observability, Streaming Freeze & Offline Workbench

- **Track ID**: `lod_observability_freeze_and_offline_workbench_d1_20261215`
- **Specification**: [spec.md](./spec.md)
- **Workflow Governance**: [conductor/workflow.md](../../workflow.md) *(Outcome-Milestone execution, categorized small commits, fast outside judges, clean-context phase verification, sequential 4-Lane Real-GPU discipline)*
- **Sequencing Note**: All 5 Phases completed (`[checkpoint: 83dc33da]`). The legacy `Track U3.1` handoff target was subsequently superseded by the `L-0..L-2` LOD architecture overhaul (`[DEC-20261216-01]`), which actively consumed D1's FreeCam, Render Filter, offline `vclod-inspect`, and E2A audit probes.

---

## Phase 1: Core Orthogonal Render Filter, `GEOMETRY_LOD` `fine1m` Tint & Streaming Freeze Hooks [checkpoint: c771118]
- [x] Task: Extract `RenderDebugFilter` & wire 5-bit LOD / `fine1m` / Stream-0/1 filtering across `SectionVisibilityTraverser`, `FramePassActivation`, and `debug_blit.slang` (`GEOMETRY_LOD` `fine1m` vs `2m` distinct tint), backed by L0 filter & zero-alloc tests.
  - [x] Write failing L0 tests for `RenderDebugFilter` mask combinations (`L0..L4` single/pairwise/subset, `fine1m` vs `2m`, `Stream 0/1`, `diffCompare` mapping to `only L0`) and `ALL` fast-path zero allocation.
  - [x] Implement immutable `RenderDebugFilter` in `voxelc-core`, widen `SectionVisibilityTraverser` (`maskFarLod` -> `RenderDebugFilter`), wire `FramePassActivation` Stream 0/1 pass gating, and add distinct `L1-fine1m` vs `L1-2m` tinting in `debug_blit.slang` (`DEBUG_MODE_GEOMETRY_LOD`).
  - [x] Verify `fastTest`, `contractTest` (`ShaderStaticMetricsReportTest` zero VGPR regression on production passes), and `integrationTest`.
- [x] Task: Extract `StreamingFreezeState` & wire zero-cost freeze gates in `ClientFramePipeline` / `LodDesiredField` / `SectionResidencyCoordinator` (freezing ring center, uploads, quadtree, retention eviction, and unload eviction cleanly with full unfreeze reconciliation), backed by L0 FSM tests.
  - [x] Write failing L0 FSM tests for `StreamingFreezeState` (freeze origin lock, paused driver/uploader/quadtree/eviction gates, unfreeze transition and clean reconciliation without stale flags).
  - [x] Implement standalone `StreamingFreezeState` (avoiding loose fields on `ClientFramePipeline` / `NestedMonotoneResidencyController` / `SectionResidencyCoordinator`) and wire zero-cost default-off hooks across `LodDesiredField`, `SectionResidencyCoordinator`, `CowSectionStreamDriver`, `SectionUploadController`, `NestedMonotoneResidencyController`, retention eviction, and `onLiveChunkUnloaded`.
  - [x] Verify `fastTest` and `ArchitectureBoundaryGuardTest`.
- [x] Task: Phase 1 Verification & Checkpoint (`build`, `gpuSmoke`, `jscpd`, clean-context E2A, checkpoint `git note`).

## Phase 2: Detached Inspection FreeCam, Dev Hotkeys & Live 4-Layer LOD/Quadtree/X-Ray APIs [checkpoint: dd45c14]
- [x] Task: Implement dev-only `InspectionFreeCamController` (player-anchored FreeCam Mixin in `voxelc-debug-fabric`, WASD/mouse/scroll speed, Hi-Z=0 & expanded frustum under freeze, `/api/control/freeze` & `/api/control/freecam` & `/api/control/render-filter`) + dev hotkeys in `VoxelCDebugKeybinds`.
  - Write failing L0 tests for FreeCam kinematics/bounds, control payload validation, and release-JAR boundary guard (`0 B` debug classes in `voxelc.jar`).
  - Implement `InspectionFreeCamController` and dev-only Mixin anchoring the player entity while detaching the render camera (mouse + WASD + scroll speed, automatic Hi-Z disable & frustum expansion under freeze), wire HTTP control routes via `AutomationHostBridge`, and register dev hotkeys in `VoxelCDebugKeybinds`.
  - Verify `build` + release `voxelc.jar` hygiene check.
- [x] Task: Extract `QuadtreeTelemetrySnapshotter` & implement live 4-layer inspection endpoints (`/api/inspect/column`, `/api/inspect/lod-map`) plus upgrade `/api/inspect/pixel` with `lodContext`, SKY ray column diagnosis, and in-game crosshair 4-layer X-Ray broadcast.
  - Write failing L0 tests for `QuadtreeTelemetrySnapshotter`, 4-layer column profile assembly, SKY ray traversal column diagnosis, and compact `lod-map` JSON serialization.
  - Implement read-only `QuadtreeTelemetrySnapshotter` + 4-layer lineage DTOs in `voxelc-debug-core`, wire `/api/inspect/column`, `/api/inspect/lod-map`, enriched `/api/inspect/pixel` `lodContext`, and crosshair X-Ray chat summary + Web Inspector broadcast in `voxelc-debug-fabric`.
  - Verify `build` and `jscpd < 3%`.
- [x] Task: Phase 2 Verification & Checkpoint (`build`, `e2a-run --rd 8`, live FreeCam + Mask + 4-layer X-Ray E2A, checkpoint `git note`).

## Phase 3: Shared Pure-Java Offline `.vclod5` / `pyramid_v5` Analyzer Engine & CLI [checkpoint: 8e7c065]
- [x] Task: Build pure-Java `VclodPackReader` + `VclodOfflineAnalyzer` (`summary`, `audit` with missing-column/vertical-gap/rollup-orphan/cross-LOD elevation step/bad-light detectors, `column`, `page`, `map` JSON + PNG export) in `voxelc-debug-core` with deterministic synthetic-corrupt `.vclod5` L0 tests.
  - Add `lz4-java` and `libs.gson` to `voxelc-debug-core/build.gradle` while preserving strict zero MC/Fabric deps (`ArchitectureBoundaryGuardTest`).
  - Write failing L0 tests constructing synthetic `.vclod5` packs exhibiting all 5 defect classes (empty column / vertical strata break, rollup orphan, `> 0.15 m` cross-LOD water elevation step, sunlit `uniformLight == 0`, stale epoch) and asserting 100% detection plus valid PNG/JSON `map` output.
  - Implement `VclodPackReader` and `VclodOfflineAnalyzer` reusing `VclodV5Codec`, verifying `< 3.0 s` throughput on `<= 100 MiB` caches.
- [x] Task: Wire `java tools/VoxelCDebugCli.java vclod-inspect` (via `build/trace-classpath.argfile`) and live/offline `/api/offline/*` bridge routes; validate against real local `sp_voxelc_autotest_terrain` `pyramid_v5` cache.
  - Add `vclod-inspect summary|audit|column|page|map <cacheDir>` subcommand to `tools/VoxelCDebugCli.java` and wire `/api/offline/*` routes.
  - Smoke-test CLI subcommands directly against an existing local `pyramid_v5` cache directory and confirm sub-second startup + clean JSON/PNG artifacts.
- [x] Task: Phase 3 Verification & Checkpoint (`build`, `replayTrace`, offline CLI smoke on real cache, checkpoint `git note`).

## Phase 4: Unified Web Inspector `LOD Workbench` UI (Live + Standalone Offline Server) [checkpoint: a755778]
- [x] Task: Implement `StandaloneInspectorServer` (`java tools/VoxelCDebugCli.java inspector-server --cache-dir ...`) in `voxelc-debug-core` + extend `voxelc-agent` `AutomationHttpRouter` for all new `/api/control/*`, `/api/inspect/*`, and `/api/offline/*` routes with HTTP contract tests.
  - Write failing L0/L2 HTTP contract tests for `AutomationHttpRouter` and `StandaloneInspectorServer` (serving static Web Inspector bundle + `/api/offline/*` without Minecraft).
  - Implement `StandaloneInspectorServer` in `voxelc-debug-core`, wire `inspector-server` CLI subcommand, and register all new routes in `AutomationHttpRouter`.
- [x] Task: Build modular `lod_workbench.js` Web Inspector tab (Render Filter presets, Freeze & FreeCam controls, interactive zoom/pan 2D `<canvas>` LOD/Quadtree/anomaly map, clickable 4-layer column profile & crosshair X-Ray drawer) working identically in live and standalone offline modes.
  - Follow [conductor/code_styleguides/javascript.md](../../code_styleguides/javascript.md) to build `lod_workbench.js` and wire minimal tab/CSS hooks in `index.html` / `app.js` / `styles.css`.
  - Verify live crosshair X-Ray auto-highlight, interactive 2D map click-to-profile, and seamless mode detection (live vs standalone offline).
- [x] Task: Phase 4 Verification & Checkpoint (`build`, `jscpd`, live + standalone offline Web Inspector browser/HTTP verification, checkpoint `git note`).

## Phase 5: E2A Closed-Loop Integration & Joint Verification Prep
- [x] Task: Integrate `VclodOfflineAnalyzer.audit` post-flush disk gate and auto 4-layer failure forensics into `e2a-live` / `E2aLiveEvaluator` / `run-scenario` (with L0 evaluator & flow tests).
  - Write failing L0 tests for `E2aLiveEvaluator` offline-audit gate thresholds (`staleEpochCount == 0`, `verticalStrataBreakCount == 0`, `crossLodWaterElevationStepCount == 0`) and failure-forensics serialization.
  - Wire post-exit `VclodOfflineAnalyzer.audit` execution into `E2aLiveCommand` (`warm` and `cold`) and automatic 4-layer `lodContext` / column forensics on any detected hole, seam, missing column, or ring lag across `e2a-live` / `e2a-run` / `run-scenario`.
- [x] Task: Add frozen close-up pairwise LOD seam probe (`L0|L1` and `L1|L2` via Freeze + FreeCam + `RenderDebugFilter`) into Lane 2 `e2a-run` & `run-scenario`.
  - Extend `lodWaterSeam` / terrain seam scenario checks to freeze streaming, fly FreeCam close to `L0 <-> L1` and `L1 <-> L2` borders, toggle `L0|L1` and `L1|L2` masks, and assert zero close-up seam regression.
- [x] Task: Phase 5 Final Verification, 4-Lane Real-GPU Stamp & Handoff to `Track U3.1` Polish + Joint Human E2E Sign-Off / `/conductor-review`.
  - Run full GPU-free suite (`build`, `replayTrace`, 10-module `npx jscpd < 3%`) and sequential Real-GPU lanes (Lane 1 `gpuSmoke`, Lane 2 `e2a-run --rd 8`, Lane 4 `e2a-live` `warm` `128c/256c` + `cold --quick` with offline audit gate & `rtVoxelCP99Ms <= 1.50 ms`).
  - Record final verification checkpoint `git note` and hand off to `Track U3.1` polish + joint Human E2E verification and `/conductor-review`. [checkpoint: 83dc33da]
