# Track T-1 Specification: Dev-Only LOD E2A Verification Harness & Outside-Judge Oracles

- **Track ID**: `lod_e2a_verification_harness_and_oracles_t1_20261216`
- **Track Type**: `Infra` *(Dev-Only Verification Harness, Deterministic Fuzz/Crash Oracles & Live E2A Probes — `0 B` in release `voxelc.jar`)*
- **Governing Decisions**: `[DEC-20261207-01]`, `[DEC-20261207-04]`, `[DEC-20261210-02]`, `[DEC-20261216-01]`
- **Prerequisite Baseline**:
  - Requires **`Track L-0`** (`lod_module_split_schema_and_lod_l0_20261216`, 10-module split + `C-0` Contract Freeze: `HorizonArenaPort`, `CutSetDelta`, `BlockCompressor`, `PackedNodeKey[56:55]`, `SectionMetaLayout`).
  - **Parallel Wave 1 Execution**: Designed to run in parallel with `L-1a`, `L-1b` (Phase 1), and `L-2` immediately after `L-0`, with strictly disjoint file ownership (`voxelc-lod/src/testFixtures/**`, `voxelc-debug-core/**`, `voxelc-debug-fabric/**`, `tools/**`).
  - **Strict `0 B` Release Hygiene**: Zero production classes in `voxelc-schema`, `voxelc-lod/src/main`, `voxelc-core/src/main`, or `voxelc-adapter/src` are modified; release `voxelc.jar` carries strictly **`0 B`** of `T-1` harness code.

---

## 1. Overview

### Problem
Unit tests alone cannot falsify the hardest failure modes in a multi-tier LOD engine: 10,000-frame residency holes/Z-fighting during `40 m/s` flight and `180°` turnarounds, `P_evict` bang-bang thrashing under `N+3` quarantine, torn-tail disk corruption or `> 100 ms` exit-flush stalls on Windows 11, subtle sprint-FOV ring churn, underground `L1` leaks through partial cave BFS columns, double-absorbed water / baked `baseAlbedo` seams breaking Stage-3 shader packs, or `45°` steep-slope cross-LOD sky-cracks. Without independent, non-gameable outside judges built upfront against `C-0` contracts, `L-1a`, `L-1b`, `L-2`, and `L-3` risk shipping self-grading unit tests or unverifiable visual regressions — and `L-3` cannot evaluate its mandatory data-driven Go/No-Go gate.

### Target End-State
Deliver a standalone, dev-only **Outside-Judge Verification Suite (`T-1`)** powering automated acceptance across `L-1a`, `L-1b`, `L-2`, and `L-3`:
1. **Headless Deterministic 10k-Frame Residency & `N+3` Fuzz Oracle** (`voxelc-lod/src/testFixtures/**`): Pure-JDK deterministic simulator + invariant judge replaying synthetic and `.vctrace` timelines against `HorizonArenaPort` / `CutSetDelta`.
2. **Storage Crash/Torn-Tail & Exit-Flush Soak Oracle** (`voxelc-lod/src/testFixtures/**`): Deterministic random-offset torn-tail fault injector, `<= 256 MiB` `1m` static `L1` LRU reconnect simulator, and `<= 100 ms` exit-flush benchmark harness.
3. **Offline D1 `(delta_xz, delta_y)` Amplified Histogram & `L-3` Go/No-Go Analyzer** (`voxelc-debug-core/**` + `tools/VoxelCDebugCli.java`): Extends `VclodOfflineAnalyzer` / `vclod-inspect` with per-LOD `(delta_xz, delta_y)` roughness histograms and an automated `L-3` Go/No-Go report.
4. **Live E2A Semantic/Visual Probe Upgrades & Lane-4 Gate Tightening** (`voxelc-debug-core/**`, `voxelc-debug-fabric/**`, `tools/E2aLiveEvaluator.java`, `tools/VisualOracleProbes.java`, `tools/ScenarioRunnerCommand.java`, `tools/scenarios/*.json`): Adds automated Sprint-FOV churn, under-roof cave BFS leak, clean `CanvasSurface.baseAlbedo` / `macroOpticalAux` seam, and `45°` steep-slope close-up seam probes, plus tightened Lane-4 hard gates (`exitFlushMs <= 100 ms`, `fwdHolePx == 0`, `turnaroundMissingCols == 0`, `verticalStrataBreak == 0`, `waterElevationStep == 0`).

---

## 2. Functional Requirements

### FR-1: Headless Deterministic 10k-Frame Residency & `N+3` Fuzz Oracle (`voxelc-lod/src/testFixtures/**`)
- Build pure-JDK test-fixture harness (`ResidencyFuzzOracle`, `InMemoryHorizonArenaOracle`, `ResidencyTimelineGenerator`, `ResidencyFuzzVerdict`) programming strictly against `C-0`'s `HorizonArenaPort`, `CutSetDelta`, `ArenaPressureSnapshot`, and `PackedNodeKey`:
  - **Timeline Stressors (`>= 10,000` frames per seeded run, deterministic PRNG + optional `.vctrace` import)**:
    - Sustained `40 m/s` straight and curved flight;
    - Immediate `180°` sharp camera turnarounds;
    - Asynchronous out-of-order 3D `L0` subchunk arrivals and unloads;
    - `EMPTY_RESIDENT` demolitions (mining occupied chunks to empty air — verifying `0` ghost parent resurrect / `0` hole);
    - Dynamic `RD 2..32` runtime sweeps;
    - Dimension switches (clean epoch reset with `0` leaked slots);
    - Forced `FAILED_CAPACITY` bursts and realistic `N+3` frame-delayed quarantine reclamation.
  - **Invariants Audited on EVERY Frame**:
    - `holeCount == 0` (every live column inside horizon has continuous coverage);
    - `overlapCount == 0` (zero concurrent unhidden parent+child Z-fighting across `L0..L4`);
    - `oomCount == 0` (hard pool/slot caps never exceeded);
    - `pausedFrameRatio <= 0.10` (`<= 10%` frames paused under sustained pressure);
    - `pEvictBangBangCycles == 0` (zero frame-to-frame pause/unpause oscillation violating hysteresis `(P_evict <= 0.75 && P_admit < 0.85)`);
    - `unstrippedTierKeyViolations == 0` (every disk/cache-bound key has `PackedNodeKey[56:55] == 0`).
  - Emits machine-readable JSON verdict (`ResidencyFuzzVerdict.toJson()`) and includes self-test fault injectors proving the oracle deterministically **fails** when fed a buggy mock with injected holes, overlaps, OOM, `> 10%` pause storms, or bang-bang oscillations.

### FR-2: Storage Crash/Torn-Tail & Exit-Flush Soak Oracle (`voxelc-lod/src/testFixtures/**`)
- Build pure-JDK storage fault & soak harness (`StorageCrashAndFlushOracle`, `TornTailFaultInjector`, `StorageSoakVerdict`) operating against `:voxelc-lod`'s `.vclod5` storage engine and `BlockCompressor` SPI:
  - **Torn-Tail Recovery Fault Injection**: Appends committed `.vclod5` pages, then injects mid-record truncated writes / partial random-byte tails at random offsets across active segment files (`1..recordLen-1` bytes past the last valid record) and remounts the store; asserts **`0` lost previously-committed pages**, `0` mount crashes, and `0` corrupt decodes.
  - **MP Reconnect / Warp `1m` Static `L1` LRU Soak**: Simulates high-churn multiplayer travel, disconnect/reconnect, and `/tp` warps under a `<= 256 MiB` bounded disk LRU cap (scaled proportionally in fast CI soak tests + full-scale opt-in soak), asserting disk footprint never exceeds cap and recently visited `1m` static `L1` pages survive reconnect cleanly.
  - **Exit-Flush Deadline Benchmark**: Accumulates a heavy dirty backlog and triggers graceful shutdown (`close()`), asserting `exitFlushMs <= 100 ms`, `0` lost previously-committed pages, and `0` hung/interrupted IO threads.
  - Emits machine-readable JSON verdict (`StorageSoakVerdict.toJson()`) with negative self-tests proving the oracle detects corrupted tails, lost committed pages, cap violations, and `> 100 ms` close stalls.

### FR-3: Offline D1 `(delta_xz, delta_y)` Amplified Histogram & `L-3` Go/No-Go Report (`voxelc-debug-core/**` + `tools/`)
- Extend `VclodOfflineAnalyzer` (`voxelc-debug-core/src/main/java/dev/voxelc/debug/core/offline/VclodOfflineAnalyzer.java`) and `VclodInspectCli` (`VclodInspectCli.java` + `tools/VoxelCDebugCli.java`) with subcommand:
  - `java tools/VoxelCDebugCli.java vclod-inspect delta-histogram <cacheDir> [--out report.json]`
- Behavior:
  - Reads per-node 2-byte `(delta_xz, delta_y)` terrain roughness fields from `.vclod5` page headers (gracefully reporting `schemaHasDeltaFields: false` on legacy pre-`L-1a` caches without crashing);
  - Aggregates per-LOD (`L1..L4`) 2D `(delta_xz, delta_y)` histogram bins, computes `l3l4AnisoEligibleRatio` (fraction of `L3`/`L4` non-empty nodes satisfying `delta_y >= 2 * delta_xz`), estimates projected `L-3` Stream-0 quad savings and `SectionMeta` / `BIOME_PALETTE` slab pressure, and emits an explicit automated `L-3` Go/No-Go decision object (`go: true` iff `l3l4AnisoEligibleRatio >= 0.30` and projected quad savings exceed threshold).
- Expose the same histogram JSON via `VclodOfflineHttpRouter` (`/api/offline/delta-histogram`) for standalone Web Inspector inspection.

### FR-4: Live E2A Semantic/Visual Probe Upgrades & Lane-4 Gate Tightening (`voxelc-debug-core/**`, `voxelc-debug-fabric/**`, `tools/**`)
- Add four deterministic automated live probes (callable via `tools/VisualOracleProbes.java`, `tools/ScenarioRunnerCommand.java`, and new JSON scenarios `tools/scenarios/lod_residency_oracles.json` & `tools/scenarios/lod_visual_seam_oracles.json`), each emitting structured JSON metrics and supporting `--report-only` baseline capture pre-implementation vs strict gating post-implementation:
  1. **Sprint-FOV Churn Probe (`sprintFovChurn`)**: Toggles sprint FOV (`70° <-> 80.5°`, `>= 10` transitions) while monitoring Clipmap/Quadtree tile transitions via `/api/inspect/lod-map` + telemetry counters; asserts `ringTileChurnCount == 0` (`L-1a`/`L-1b` gate).
  2. **Under-Roof Cave BFS Leak Probe (`underRoofCaveBfsLeak`)**: Positions camera inside an enclosed underground cavern (`cameraUnderSolidRoof == true`) with partially unloaded outer columns, runs `/api/inspect/frame-audit` + pixel X-Ray across ceiling/wall/corridor samples, and asserts `underRoofLod1LeakCount == 0` (`L-1b` gate).
  3. **Clean `CanvasSurface.baseAlbedo` & `macroOpticalAux` Seam Probe (`cleanBaseAlbedoSeam`)**: Captures paired `L0 <-> L1..4` close-up/horizon views (via `RenderDebugFilter` + `/api/inspect/pixel` + `VisualDiffOracle`) across sunlit grass/foliage and shallow shoreline water, verifying unbaked albedo continuity across `L0 <-> L1` boundaries and zero double-absorption water darkening step (`L-2` gate).
  4. **`45°` Steep-Slope Cross-LOD Close-Up Seam Probe (`steepSlopeCrossLodSeam`)**: Freezes streaming via `/api/control/freeze`, flies detached `InspectionFreeCamController` close to `45°` mountain slopes across pairwise `L0|L1`, `L1|L2`, and `L2|L3` `RenderDebugFilter` views, and counts interior sky-crack pixels along the LOD boundary (`steepSlopeSkyCrackPx == 0` for `L-3`, diagnostic baseline pre-`L-3`).
- Upgrade `tools/E2aLiveEvaluator.java` and `tools/E2aLiveCommand.java`:
  - Tighten `Thresholds.DEFAULT.maxExitFlushMs` from `250.0` -> **`100.0` ms** per `[DEC-20261216-01]`;
  - Keep/enforce hard Lane-4 failure gates for `fwdHolePx == 0`, `turnaroundMissingCols == 0`, `verticalStrataBreakCount == 0`, `crossLodWaterElevationStepCount == 0`, and `exitFlushMs <= 100.0`, plus structured optional fields in `LiveMetrics` / `Verdict` for `sprintFovRingChurn == 0` and `underRoofLod1LeakCount == 0` (preserving backward-compatible verdict verification via `verify-verdict`).

---

## 3. Non-Functional Invariants, Swarm Parallel Ownership & SSOT Budgets

### Swarm Parallel Write-Ownership Boundary (Wave 1 Zero-Conflict Guarantee)
| Path Scope | Ownership in `T-1` |
| :--- | :--- |
| `voxelc-lod/src/testFixtures/**` & `voxelc-lod/src/test/java/dev/voxelc/lod/harness/**` | **Owned by `T-1`** (Fuzz & Storage Crash/Soak Oracles + self-tests) |
| `voxelc-debug-core/**` | **Owned by `T-1`** (D1 `(delta_xz, delta_y)` histogram, probe evaluators) |
| `voxelc-debug-fabric/**` | **Owned by `T-1`** (Live Sprint-FOV, cave-BFS, albedo seam, `45°` slope probes) |
| `tools/**` (`E2aLiveEvaluator.java`, `VisualOracleProbes.java`, `ScenarioRunnerCommand.java`, `VoxelCDebugCli.java`, `scenarios/*.json`) | **Owned by `T-1`** |
| `voxelc-lod/src/main/**`, `voxelc-core/src/main/**`, `voxelc-core/src/main/resources/assets/voxelc/shaders/**`, `voxelc-adapter/src/**` | **STRICTLY READ-ONLY / UNTOUCHED by `T-1`** (owned by `L-1a`, `L-1b`, `L-2`, `L-3`) |

### SSOT Numeric Budgets & Gate Thresholds
| Invariant / Gate | SSOT Threshold / Contract |
| :--- | :--- |
| **Release Hygiene (`voxelc.jar`)** | Strictly **`0 B`** of `T-1` harness, `testFixtures`, or `voxelc-debug-*` classes (`ArchitectureBoundaryGuardTest` & `DebugCompanionJarContractTest`). |
| **10k-Frame Residency Fuzz Oracle** | `frames >= 10,000`, `holeCount == 0`, `overlapCount == 0`, `oomCount == 0`, `pausedFrameRatio <= 0.10`, `pEvictBangBangCycles == 0`, `unstrippedTierKeyViolations == 0`; executes in `< 5.0 s` pure JVM. |
| **Storage Crash & Exit-Flush Oracle** | `tornTailLostCommittedPages == 0`, `mountErrors == 0`, `lruDiskBytes <= 256 MiB` (or scaled test cap), `exitFlushMs <= 100.0 ms`. |
| **Offline `L-3` Go/No-Go Threshold** | `l3l4AnisoEligibleRatio >= 0.30` (`delta_y >= 2 * delta_xz` across non-empty `L3`/`L4` nodes) + positive projected Stream-0 quad savings; runs `< 3.0 s` on `<= 100 MiB` cache. |
| **Live E2A Semantic & Lane-4 Gates** | `exitFlushMs <= 100.0 ms`, `fwdHolePx == 0`, `turnaroundMissingCols == 0`, `verticalStrataBreakCount == 0`, `crossLodWaterElevationStepCount == 0`, `sprintFovRingChurn == 0`, `underRoofLod1LeakCount == 0`, `steepSlopeSkyCrackPx == 0` (`L-3`). |
| **Code Hygiene** | `pmdBlockingMain` + `pmdBlockingClient` + `pmdBlockingTools` green; 10-module `npx jscpd < 3%`. |

---

## 4. Acceptance Criteria (`L0`–`L3`)

- **L0 (`fastTest`)**:
  - Negative fault-injection self-tests prove `ResidencyFuzzOracle` catches every single violation class (hole, overlap, OOM, `> 10%` pause storm, `P_evict` bang-bang, unstripped tier key) and passes on a clean reference fixture;
  - Negative fault-injection self-tests prove `StorageCrashAndFlushOracle` catches torn-tail corruption, dropped committed pages, LRU cap overrun, and `> 100 ms` close stalls;
  - Unit tests for `VclodOfflineAnalyzer` `(delta_xz, delta_y)` histogram verify exact bin counts, `>= 30%` `L-3` Go vs `< 30%` No-Go classification, and graceful handling of pre-`L-1a` caches;
  - Unit tests for `E2aLiveEvaluator` verify `maxExitFlushMs == 100.0`, `fwdHolePx`, `turnaroundMissingCols`, `verticalStrataBreakCount`, `crossLodWaterElevationStepCount`, `sprintFovRingChurn`, `underRoofLod1LeakCount`, and `verify-verdict` freshness;
  - Scenario schema tests validate `lod_residency_oracles.json` and `lod_visual_seam_oracles.json` via `ScenarioRunnerCommand.handleListOffline` and `KNOWN_AUDIT_CHECKS`.
- **L1 (`contractTest`)**: `ArchitectureBoundaryGuardTest` and `DebugCompanionJarContractTest` confirm `0 B` debug/harness leakage in release `voxelc.jar` and zero forbidden imports across all 10 modules.
- **L1.5 (`replayTrace`)**: `.\gradlew replayTrace` stays green and exports `.vctrace` traces consumable by `ResidencyFuzzOracle`.
- **L3 (Lane 2 Dry-Run Smoke)**: Execute `lod_residency_oracles.json` and `lod_visual_seam_oracles.json` in baseline `--report-only` mode on `runClientVvl` (`0` VVL errors, valid JSON artifacts + teardown verification) proving all 4 live probes execute end-to-end cleanly against a live client.

---

## 5. Kill-Switch & Out of Scope

- **Kill-Switch**: Stop and re-evaluate immediately if any `T-1` probe requires mutating production hot-path shaders/arena logic outside `L-0`'s `C-0` contracts, introduces `> 0 B` into release `voxelc.jar`, causes non-deterministic flake across identical PRNG seeds, or takes `> 10 s` for the 10k-frame headless fuzz suite.
- **Out of Scope**:
  - Implementing the actual `L-1a` residency/storage fixes, `L-1b` arena/adapter wiring, `L-2` decoration/albedo pipeline, or `L-3` anisotropic shaders (`T-1` strictly builds the independent outside judges that grade them).
  - Adding GUI panels in Web Inspector beyond wiring `/api/offline/delta-histogram` JSON (full UI visualization is unnecessary for automated Go/No-Go gating).
