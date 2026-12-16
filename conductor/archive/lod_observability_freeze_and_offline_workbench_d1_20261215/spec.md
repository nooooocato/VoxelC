# Track D1 Specification: LOD Observability, Streaming Freeze & Offline Workbench

- **Track ID**: `lod_observability_freeze_and_offline_workbench_d1_20261215`
- **Track Type**: `Infra` / `Feature` *(Dev-Only Observability & Closed-Loop Verification Workbench)*
- **Governing Decisions**: `[DEC-20261207-01]`, `[DEC-20261210-01]`, `[DEC-20261210-02]` *(Explicit user-approved pause of `Track U3.1` Phase 6 to land `D1` tooling first, then return to `U3.1` polish and joint Human E2E sign-off / review)*, `[DEC-20261215-01]`
- **Prerequisite Baseline**:
  - `HEAD = daad4c21` (`Track U3.1` Phases 1–5 complete and 4 live fast-flight / water-seam bugs fixed & verified across GPU-free and 4-Lane Real-GPU gates; `Track U3.1` Phase 6 Human E2E remains **unchecked**, pending `D1` delivery, `U3.1` polish with the new tools, and joint acceptance).
  - Existing frozen GPU binary contracts (`VisBuffer64`, `8 B QuadData`, `80 B GeneralQuad`, `Set 0[0..19]`, `FrameUniforms` 336 B) and production hot-pass register ceilings (`BLIT_VOXEL <= 48/56 VGPR`, `RASTER_TRANSLUCENT <= 64`, `LocalMem == 0 B`) remain strictly unbroken.

---

## 1. Overview

### Problem
When investigating `LOD 0..4` boundaries, water/terrain elevation steps, cold fast-flight fragmentation, or quadtree ring lag, existing tools only show the combined rendered frame and a single-point GPU visibility hit. Developers and E2A harnesses cannot isolate single or pairwise LOD layers (`L0|L1`, `L1|L2`, `L1-fine1m` vs `L1-2m`), cannot freeze world/LOD streaming and fly right up to distant `LOD 1..4` voxels without triggering Vanilla chunk loads or LOD updates, cannot inspect all four residency layers (`Vanilla / VRAM / RAM / Disk / Quadtree`) from a pixel X-Ray or top-down map, and have zero headless/GPU-free `.vclod5` disk-cache diagnostics.

### Target End-State
Deliver a unified-core, multi-surface **LOD Observability, Freeze & Offline Workbench**:
- **`voxelc-core` & `voxelc-adapter`**: Only minimal, zero-cost, default-off hooks (`RenderDebugFilter.ALL`, `StreamingFreezeState` `frozen=false`); release `voxelc.jar` carries strictly **`0 B`** of debug UI, FreeCam, or offline analyzer classes.
- **`voxelc-debug-core`**: Pure-Java shared offline `.vclod5` / `pyramid_v5` reader & anomaly auditor (reusing `VclodV5Codec` + `lz4-java` + `Gson`, zero MC/Fabric deps), 4-layer lineage DTOs, and standalone offline HTTP Inspector server.
- **`voxelc-debug-fabric` + `voxelc-agent` Web Inspector + `tools/VoxelCDebugCli.java` + E2A**: All four surfaces consume the exact same filtering, freeze/FreeCam, 4-layer inspection, and offline audit primitives.

---

## 2. Functional Requirements

### FR-1: Orthogonal Render Debug Filter (`voxelc-core` + `voxelc-adapter` + `debug_blit.slang`)
- Introduce immutable value record `RenderDebugFilter` containing:
  - `lodMask5` (5-bit mask for `LOD 0..4`, arbitrary single / pairwise / subset selection; default `0x1F`),
  - `allowLod1Fine1m` (default `true`),
  - `allowLod1Coarse2m` (default `true`),
  - `allowStream0Voxel` (default `true`),
  - `allowStream1General` (default `true`).
- Upgrade `boolean maskFarLod` in `SectionVisibilityTraverser` to `RenderDebugFilter`:
  - `RenderDebugFilter.ALL` executes a zero-overhead fast path;
  - existing `diffCompare` mode maps cleanly to `only LOD 0` (`lodMask5 = 0x01`).
- Implement `Stream 0` / `Stream 1` toggles via CPU-side `FramePassActivation` skipping the corresponding raster passes (`+0` shader instructions, `+0` VGPR on all production passes).
- Strictly orthogonal to all `DebugViewMode`s (`SHADED`, `GEOMETRY_LOD`, `WIREFRAME`, `SECTION_BOUNDARY`, `NORMAL_MATERIAL`, `REVERSED_Z_DEPTH`).
- Update `debug_blit.slang` (`DEBUG_MODE_GEOMETRY_LOD`) to visually distinguish `L1-fine1m` vs `L1-2m` tinting via `sectionHasFine1mCells(meta)` (debug-only pass; zero impact on production `BLIT_VOXEL`).

### FR-2: Streaming & LOD Freeze + Detached Inspection FreeCam (`voxelc-adapter` hook + `voxelc-debug-fabric`)
- Extract standalone state machine `StreamingFreezeState` (never adding loose state fields onto `>= 1,000L` `ClientFramePipeline`):
  - When frozen, lock `LodDesiredField` / `SectionResidencyCoordinator` ring center at freeze origin and pause `CowSectionStreamDriver`, `SectionUploadController`, `NestedMonotoneResidencyController`, `evictRetentionSectionsIfDue`, and `onLiveChunkUnloaded` arena eviction;
  - On unfreeze, smoothly reconcile all rings, residency, and pending queues back to the live player position.
- Implement dev-only `InspectionFreeCamController` (`voxelc-debug-fabric` Mixin):
  - Anchors the player entity at the freeze origin (zero Vanilla server chunk loading/unloading, zero biome/fog drift);
  - Detached camera flies freely with mouse + WASD + scroll-wheel speed adjustment up close to any `LOD 1..4` voxel;
  - While frozen, automatically disables temporal Hi-Z reprojection (`useHiZ = false`) and expands frustum distance limits so close-up inspection of distant `LOD 1..4` geometry is never culled;
  - Exposes `/api/control/freeze`, `/api/control/freecam`, and `/api/control/render-filter` for Web Inspector, CLI, and deterministic E2A pose control.

### FR-3: Live 4-Layer LOD/Quadtree Inspection & X-Ray Enrichment (`voxelc-debug-core` + `voxelc-debug-fabric`)
- Extract pure read-only `QuadtreeTelemetrySnapshotter` (without bloating `>= 1,000L` `NestedMonotoneResidencyController` / `SectionResidencyCoordinator`) powering three live inspection endpoints:
  1. **Enriched X-Ray (`/api/inspect/pixel`)**: Appends `lodContext` containing the `L4 -> L1` quadtree path, node states, `desiredLod` vs `actualLod`, `needsLod1Reconcile`, `overlapsLod0`, full vertical VRAM `sy` slot stack, RAM/Disk `pyramid_v5` presence & dirty state, and Vanilla live/light state. When the pixel hits `SKY`, trace the ray through traversed columns to pinpoint which layer failed to supply geometry.
  2. **4-Layer Column Profile (`/api/inspect/column?cx=&cz=`)**: Returns complete vertical `sy` details across Vanilla / VRAM / RAM / Disk, active quadtree node lineage, and `L0..L4` surface/water top-elevation comparison.
  3. **2D Top-Down Quadtree Map (`/api/inspect/lod-map`)**: Returns compact JSON of tiles/columns around the camera/freeze origin with `actualLod`, `desiredLod`, `R0..R4` ring radii, `fine1m` coverage, dirty flags, empty columns, and stale `LOD 0` markers.

### FR-4: Shared Pure-Java Offline `.vclod5` / `pyramid_v5` Analyzer Engine (`voxelc-debug-core` + `tools/`)
- Build pure-Java, read-only `VclodPackReader` + `VclodOfflineAnalyzer` in `voxelc-debug-core` reusing `voxelc-core`'s `VclodV5Codec` alongside `at.yawk.lz4:lz4-java` and `Gson` (strictly zero MC/Fabric deps; `voxelc-core` keeps zero `java.nio.file.Files` I/O).
- Supported operations:
  - `summary`: pack fragmentation ratio, live/dead bytes, `geometryEpoch` distribution, `fine1m` ratio, sidecar byte overhead;
  - `audit`: detects isolated empty columns / vertical strata breaks, parent-child rollup orphans, cross-`L1(fine1m/2m)/L2/L3/L4` surface & water elevation steps (`> 0.15 m`), sunlit surface `uniformLight == 0`, and stale epochs;
  - `column`: full vertical section & cell decode for a single `(cx, cz)` across all stored LOD levels;
  - `page`: decode and inspect a specific `.vclod5` page record;
  - `map`: export compact JSON + headless `BufferedImage` PNG visualization.
- Expose via CLI: `java tools/VoxelCDebugCli.java vclod-inspect summary|audit|column|page|map <cacheDir>` (launched sub-second via `build/trace-classpath.argfile`).

### FR-5: Dual-Mode Web Inspector `LOD Workbench` & Dev Hotkeys (`voxelc-agent` + `voxelc-debug-core` + `voxelc-debug-fabric`)
- Add modular `lod_workbench.js` tab in Web Inspector (`voxelc-agent/src/main/resources/assets/voxelc/inspector/`):
  - Render Filter controls (`L0..L4` checkboxes + single / adjacent-pair presets + `fine1m`/`2m` + `Stream 0/1`);
  - Freeze & FreeCam control bar (status, pose readout, teleport/return-to-origin);
  - Interactive zoom/pan/click 2D `<canvas>` top-down LOD / Quadtree / anomaly map;
  - 4-layer column profile & crosshair X-Ray drawer.
- Dual-mode execution using the exact same frontend bundle:
  - **Live mode**: attached to Minecraft (`127.0.0.1:26300`), also exposing `/api/offline/*` to browse any local `pyramid_v5` cache directory side-by-side;
  - **Standalone offline mode**: `java tools/VoxelCDebugCli.java inspector-server --cache-dir <dir>` serving the `LOD Workbench` with zero Minecraft process required.
- Dev-only in-game hotkeys (`VoxelCDebugKeybinds` in `voxelc-debug-fabric`):
  - Toggle Freeze + FreeCam;
  - Cycle LOD Mask presets (`ALL`, `L0`, `L1`, `L0|L1`, `L1|L2`, `L2|L3`);
  - Crosshair 4-layer LOD X-Ray (prints compact summary in chat and broadcasts highlight coordinates to Web Inspector).

### FR-6: E2A Closed-Loop Integration (`tools/` + `voxelc-debug-core`)
- **Post-Flush Offline `.vclod5` Gate**: `e2a-live` (`warm` and `cold`) runs `VclodOfflineAnalyzer.audit` automatically after clean client exit & disk flush, recording metrics in `e2a_live_verdict.json` and gating `staleEpochCount == 0`, `verticalStrataBreakCount == 0`, and `crossLodWaterElevationStepCount == 0`.
- **Lane 2 Frozen Close-Up Pairwise LOD Seam Probe**: In `e2a-run` (and `run-scenario`) water/terrain boundary scenes, freeze streaming, position FreeCam close to `L0 <-> L1` and `L1 <-> L2` seams, switch pairwise `RenderDebugFilter` (`L0|L1`, `L1|L2`), and run close-up `frame-audit` + X-Ray checks.
- **Automatic 4-Layer Failure Forensics**: Whenever `e2a-live`, `e2a-run`, or `run-scenario` detects holes, seams, missing columns, or ring lag, automatically capture offending pixel `lodContext` and 4-layer column profiles into failure logs and JSON verdicts.

---

## 3. Non-Functional Invariants & SSOT Budgets

| Invariant / Gate | SSOT Threshold / Contract |
| :--- | :--- |
| **Release Hygiene (`voxelc.jar`)** | Strictly **`0 B`** of `voxelc-debug-*`, `InspectionFreeCam*`, or `VclodOfflineAnalyzer*` classes (`ArchitectureBoundaryGuardTest`). |
| **Default Render-Thread Overhead** | With `RenderDebugFilter.ALL` and `frozen == false`: `0 B/frame` heap allocation on hot path; Lane 4 `rtVoxelCP99Ms <= 1.50 ms` (`128c` / `256c` zero regression). |
| **GPU Register / Contract Freeze** | Production compute/raster passes retain exact VGPR ceilings and `LocalMem == 0 B`; `ShaderStructLayoutParityTest` 100% green. |
| **Offline Audit Throughput** | Single `vclod-inspect audit` over `<= 100 MiB` `pyramid_v5` cache completes in `< 3.0 s` (pure JVM, zero GPU). |
| **Cross-LOD Water Elevation Step (SSOT)** | Flat-water surface delta across `L1/L2/L3/L4` within the same column `> 0.15 m` flagged as violation (`0` tolerance in E2A gate). |
| **Vertical Strata Break Definition (SSOT)** | Column has an occupied upper section `sy` while immediately adjacent lower non-empty terrain section `sy - 1` is missing without a valid cross-region boundary exemption (`0` tolerance in E2A gate). |
| **Code & Architecture Hygiene** | `pmdBlocking` green across all modules, 10-module `npx jscpd < 3%`, zero new loose state fields on `ClientFramePipeline` or `NestedMonotoneResidencyController` / `SectionResidencyCoordinator`. |

---

## 4. Acceptance Criteria (`L0`–`L3`)

- **L0 (`fastTest`)**: Unit tests covering all `RenderDebugFilter` mask/sub-filter combinations, `StreamingFreezeState` FSM transitions & unfreeze reconciliation, `VclodPackReader` + `VclodOfflineAnalyzer` 100% detection on synthetic `.vclod5` faults (empty column / vertical strata break, rollup orphan, `+1.0 m` water elevation step, `uniformLight == 0`, stale epoch), HTTP router contracts, and `E2aLiveEvaluator` offline-audit gating.
- **L1 (`contractTest`)**: `ArchitectureBoundaryGuardTest` (`voxelc-debug-core` zero MC/Fabric deps, `voxelc-core` zero `Files` I/O, release `voxelc.jar` `0 B` debug classes), `ShaderStaticMetricsReportTest`, `IntraModulePackageCycleGuardTest`.
- **L2 (`integrationTest`)**: `RenderDebugFilter.ALL` zero-allocation verification and standalone offline `inspector-server` HTTP end-to-end contract test.
- **L3 (4-Lane Real GPU, Sequential)**:
  - **Lane 1 (`gpuSmoke`)**: `0` VVL errors, `0` VMA leaks, `debug_blit.slang` compiles cleanly with distinct `fine1m`/`2m` tinting.
  - **Lane 2 (`e2a-run --rd 8`)**: Passes all existing watertight/seam gates plus the new frozen close-up `L0|L1` & `L1|L2` seam probe + `verify-verdict`.
  - **Lane 4 (`e2a-live`)**: `--mode warm` (`128c` / `256c`) and `--mode cold --quick` pass all live + Leg D gates plus post-flush offline `.vclod5` audit gate (`rtVoxelCP99Ms <= 1.50 ms`) + `verify-verdict`.
- **Final Human E2E**: Live verification of Freeze + FreeCam close-up inspection of distant `LOD 2..4`, single/pairwise LOD Mask switching, in-game crosshair X-Ray linked to Web Inspector 2D map, and standalone offline inspection of a real local `pyramid_v5` cache without launching Minecraft.

---

## 5. Kill-Switch & Out of Scope

- **Kill-Switch**: Stop and re-evaluate immediately if `InspectionFreeCam` Mixin breaks Vanilla camera/render synchronization or introduces any VVL error, or if `RenderDebugFilter` causes Lane 4 `rtVoxelCP99Ms > 1.50 ms`.
- **Out of Scope**: No 3D WebGL offline voxel renderer (2D top-down `<canvas>` + vertical column profile is sufficient and fast); no exposing Freeze/FreeCam UI in release builds; no changes to the `.vclod5` on-disk binary format.
