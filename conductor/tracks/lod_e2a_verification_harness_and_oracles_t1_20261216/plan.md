# Track T-1 Implementation Plan: Dev-Only LOD E2A Verification Harness & Outside-Judge Oracles

- **Track ID**: `lod_e2a_verification_harness_and_oracles_t1_20261216`
- **Specification**: [spec.md](./spec.md)
- **Workflow Governance**: [conductor/workflow.md](../../workflow.md) *(Dev-only tooling — strictly `0 B` in release `voxelc.jar`, negative fault-injection self-tests on every oracle, `<= 2` subsystems per milestone, rollbackable checkpoints)*
- **Swarm Parallel Ownership**: Runs in parallel with `L-1a`, `L-1b` (Phase 1), and `L-2` immediately after `L-0`. Touches **ONLY** `voxelc-lod/src/testFixtures/**`, `voxelc-lod/src/test/java/dev/voxelc/lod/harness/**`, `voxelc-debug-core/**`, `voxelc-debug-fabric/**`, and `tools/**` (strictly zero edits to production `voxelc-lod/src/main`, `voxelc-core/src/main`, shaders, or `voxelc-adapter/src`).

---

## Phase 1: Headless Deterministic 10k-Frame Residency & `N+3` Fuzz Oracle
- [x] Task: Build the pure-JDK 10k-frame `ResidencyFuzzOracle`, `InMemoryHorizonArenaOracle`, and `ResidencyTimelineGenerator` in `voxelc-lod/src/testFixtures/**` (against `C-0` `HorizonArenaPort` / `CutSetDelta` / `PackedNodeKey`), with negative fault-injection self-tests proving every failure class is caught deterministically.
  - Write failing self-tests in `voxelc-lod/src/test/java/dev/voxelc/lod/harness/ResidencyFuzzOracleSelfTest.java` verifying that injected holes, cross-LOD overlaps, pool OOMs, `> 10%` pause storms, `P_evict` bang-bang cycles, and unstripped `PackedNodeKey[56:55]` tier keys each deterministically flip `ResidencyFuzzVerdict.passed()` to `false`, while a reference monotone fixture passes `10,000` frames in `< 5.0 s`.
  - Implement deterministic timeline stressors (`40 m/s` flight, `180°` sharp turns, out-of-order async 3D `L0` subchunks, `EMPTY_RESIDENT` demolitions, `RD 2..32` sweeps, dimension switches, forced `FAILED_CAPACITY`, `N+3` quarantine, plus `.vctrace` adapter) and machine-readable JSON verdict export in `voxelc-lod/src/testFixtures/java/dev/voxelc/lod/harness/`.
  - Verify `.\gradlew :voxelc-lod:fastTest --max-workers=2`.
- [x] Task: Phase 1 Verification & Checkpoint (Refer to `conductor/workflow.md` — run `.\gradlew :voxelc-lod:fastTest :voxelc-core:contractTest --max-workers=2`, confirm `0 B` release leakage via `ArchitectureBoundaryGuardTest`, execute clean-context E2A, and record checkpoint `git note`).

## Phase 2: Storage Crash/Torn-Tail Soak Oracle & Offline D1 `(delta_xz, delta_y)` Histogram
- [x] Task: Build `StorageCrashAndFlushOracle` and `TornTailFaultInjector` in `voxelc-lod/src/testFixtures/**` (random-offset torn tails, MP reconnect/warp `1m` static `L1` `<= 256 MiB` LRU pressure soak, and `exitFlushMs <= 100 ms` deadline benchmark) with negative fault-injection self-tests.
  - Write failing self-tests proving the oracle detects corrupted/lost previously-committed pages after random-offset mid-record truncation, catches `1m` disk LRU cap overruns across simulated MP reconnect/warp cycles, and fails any shutdown exceeding `exitFlushMs <= 100.0 ms` or leaking/interrupting writer threads.
  - Implement `StorageCrashAndFlushOracle`, `TornTailFaultInjector`, and `StorageSoakVerdict` JSON serializer programming against `:voxelc-lod`'s `.vclod5` storage engine and `BlockCompressor` SPI.
  - Verify `.\gradlew :voxelc-lod:fastTest --max-workers=2`.
- [x] Task: Extend `VclodOfflineAnalyzer`, `VclodInspectCli`, `VclodOfflineHttpRouter`, and `tools/VoxelCDebugCli.java` with the D1 `(delta_xz, delta_y)` Amplified histogram and automated `L-3` Go/No-Go report (`vclod-inspect delta-histogram <cacheDir>`).
  - Write failing L0 unit tests in `voxelc-debug-core/src/test/java/dev/voxelc/debug/core/offline/` covering synthetic `.vclod5` pages with known `(delta_xz, delta_y)` distributions (`>= 30%` `L3`/`L4` nodes with `delta_y >= 2*delta_xz` -> `go: true`; `< 30%` -> `go: false`), projected quad savings estimation, and graceful `schemaHasDeltaFields: false` handling on legacy caches.
  - Implement `VclodOfflineAnalyzer.analyzeDeltaHistogram(...)`, wire `vclod-inspect delta-histogram` in `VclodInspectCli` & `tools/VoxelCDebugCli.java`, and expose `/api/offline/delta-histogram` in `VclodOfflineHttpRouter`.
  - Verify `.\gradlew :voxelc-debug-core:fastTest :voxelc-debug-core:writeTraceClasspath --max-workers=2` and smoke-test `java tools/VoxelCDebugCli.java vclod-inspect delta-histogram` on a local/synthetic cache.
- [x] Task: Phase 2 Verification & Checkpoint (Refer to `conductor/workflow.md` — run `.\gradlew build --max-workers=2`, `.\gradlew replayTrace`, execute clean-context E2A verifying both storage soak oracle and offline delta-histogram CLI, and record checkpoint `git note`).

## Phase 3: Live E2A Semantic/Visual Probe Upgrades & Lane-4 Gate Tightening
- [x] Task: Implement the 4 live E2A probes (Sprint-FOV churn, Under-roof cave BFS leak, Clean `CanvasSurface.baseAlbedo`/`macroOpticalAux` seam, `45°` steep-slope close-up seam), dedicated JSON scenarios (`tools/scenarios/lod_residency_oracles.json` & `lod_visual_seam_oracles.json`), and Lane-4 hard gate updates in `tools/E2aLiveEvaluator.java` & `tools/E2aLiveCommand.java`.
  - Write failing L0 tests for `E2aLiveEvaluator` (`Thresholds.DEFAULT.maxExitFlushMs == 100.0`, `fwdHolePx == 0`, `turnaroundMissingCols == 0`, `verticalStrataBreak == 0`, `waterElevationStep == 0`, `sprintFovRingChurn == 0`, `underRoofLod1LeakCount == 0`, `verify-verdict` compatibility) and scenario validation (`ScenarioRunnerCommand.handleListOffline` + `KNOWN_AUDIT_CHECKS`).
  - Wire the 4 live probes across `voxelc-debug-fabric` (`ClientLodInspectService` / `AutomationActionDispatcher` / `InspectionFreeCamController` hooks), `voxelc-debug-core` evaluators, `tools/VisualOracleProbes.java`, `tools/ScenarioRunnerCommand.java`, `tools/ScenarioAssertions.java`, and `tools/scenarios/{lod_residency_oracles.json,lod_visual_seam_oracles.json}` (supporting `--report-only` baseline mode pre-`L-1`/`L-2`/`L-3` and strict fail-fast gating post-implementation).
  - Verify `.\gradlew :voxelc-debug-core:fastTest :voxelc-debug-fabric:fastTest :voxelc-debug-core:pmdBlockingTools --max-workers=2`.
- [~] Task: Phase 3 Final Verification, Lane-2 Probe Dry-Run, Final Phase Human E2E Sign-Off & Checkpoint (GPU-free gates, real `1A`/`1B` wiring against `ResidencyFuzzOracle` 10k-frame soak and `StorageCrashAndFlushOracle`, `npx jscpd < 3%`, `DebugCompanionJarContractTest`, and `ArchitectureBoundaryGuardTest` verified in Wave 2-A; single-GPU Lane-2 `runClientVvl` dry-run queued for Wave 2-B `wave-verifier`).
