# Track L-4 Implementation Plan: LOD Clean Closure, Continuity-First Control Plane & Honest Acceptance Gates

- **Track ID**: `lod_clean_closure_and_honest_gates_l4_20261217`
- **Specification**: [spec.md](./spec.md)
- **Workflow Governance**: [conductor/workflow.md](../../workflow.md) *(Outcome-Milestone execution, zero GC-subtraction honest gates, sequential 4-Lane Real-GPU discipline, clean deferral of standalone external two-JVM bench mod to post-L-4 follow-up)*

---

## Phase 1: Council Wave 0 — CI, Packaging, Docs, Subgroups & Honest Judge Foundations *(Parallel-Safe Slices)*

- [x] Task (Slice S1 — `A1` + `A5-docs` + Conductor Metabolism): Archive 8 finished/deferred tracks (`U3`, `D1`, `L-0`, `T-1`, `L-1a`, `L-1b`, `L-2`, `L-3`), create Track `L-4`, metabolize `ACTIVE.md` & `tracks.md`, harden CI/Release packaging & sync docs.
  - Set `gradlew` mode to `100755`; upgrade `.github/workflows/ci.yml` (`push: ['**']`, `concurrency`, `settings.gradle`-derived modules, decoupled blocking `jscpd <= 1.5%` on prod+`tools/` with observational test report, `[GATE-EDIT]` diff-guard for `tools/E2aGateThresholds.java`); author `.github/workflows/release.yml` (3-OS JARs + `voxelc-agent` + `SHA256SUMS.txt` + zero-Loom 3-OS `System.load` smoke).
  - Fix `natives-macos` -> `natives-macos-arm64` (fail-clean `macos-x86_64`) in `voxelc-adapter/build.gradle` & `voxelc-texture/build.gradle`, JiJ `include libs.lz4.java`, pass `voxelc.targetOs` to test tasks, update `ReleaseJarPurityTest` (`voxelc.targetOs` + `LZ4Factory.class`), and fix `tools/RepoAtlasIndex.java` `statistics.total.percentage` JSON extraction.
  - Sync 8->10 module docs (`tech-stack.md`, `product.md`, `product-guidelines.md`, `release-checklist.md`, `ci-blocking-ruleset.xml`) and replace `"Hybrid Nanite + Larrabee"` with `"Dual-Path Compute Software Rasterizer (VisBuffer64 Micro-Quad + 32x32 Tile Binning)"` in `README.md`, `README_zh.md`, `fabric.mod.json`, and `conductor/product.md`.
  - Verify `git ls-files -s gradlew` (`100755`), `.\gradlew :voxelc-adapter:contractTest --tests "*ReleaseJarPurityTest" --max-workers=2` (including cross-OS `-Pvoxelc.targetOs=macos` / `linux`), and `.\gradlew pmdBlockingTools --max-workers=2`.

- [ ] Task (Slice S2 — `A3` Cross-Vendor Subgroups): Guard `WaveActiveBallot` & `WaveReadLaneAt` across non-Wave32/SIMD8 hardware and add `18×3` SPIR-V subgroup lint.
  - Guard `WaveActiveBallot` in `raster_translucent.slang` on `isWave32` with `InterlockedOr` fallback; guard `WaveReadLaneAt(d1, hwLane ^ 8u)` in `hiz_build_pass_a.slang` on `kIsWave32Guaranteed || WaveGetLaneCount() >= 16u` with expanded LDS fallback (`kPassALdsFloats` `32u -> 128u/256u`).
  - Keep PTX/`STRICT_BUDGETS` on `IMR_SSBO_MINMAX` in `ShaderStaticMetricsReportTest`, add SPIR-V-only `18×3` `BackendProfile` compile + subgroup lint + `[CI_STATIC_ONLY]` banner when `ptxas`/`rga` are absent.
  - Verify `.\gradlew :voxelc-core:contractTest --max-workers=2` and Lane-1 `.\gradlew gpuSmoke --max-workers=2` (`<= 48` VGPR, `0 B` LocalMem, `0/0` spills).

- [ ] Task (Slice S4 — `A2-live` Honest Judges & New Unbaked Oracles): Remove GC subtraction & 45-FPS warning pass, implement 3-state `e2a-live` / hardened `verify-verdict` / `E2aGateThresholds`, and add Cold Unbaked RD=16 Rift + Page-Flash + Radial-Load Oracles.
  - Delete all GC subtraction and 45-FPS warning pass from `E2aLiveEvaluator` / `E2aLiveCommand`; persist raw `frames.csv` + `env.json`; gate `droppedFrameCount == 0`; implement 3-state verdict (`PASS` / `INCONCLUSIVE_HOST_NOISE` exit `2` / `FAIL` exit `1`); harden `verify-verdict` (`--nonce` required, `dirtyDiffSha == clean`, `signoffEligible == true`, full raw CSV recompute); switch `ClientAutomationController` to STW-only GC MXBean; extract `tools/E2aGateThresholds.java`.
  - Extend `frame-audit`, `TemporalOscilloscope`, and `ColdFrontierAndFlightCommand` / `VisualOracleProbes` with cold unbaked RD=16 foreground-cutoff/unloaded-column moat detection, live unfrozen `>= 2%` screen-area multi-frame page-flash detection, and radial distance-monotonic upload ordering (Spearman/ring check), plus planted-fault negative-control tests (15×90 ms freeze CSV & forged/`--quick` verdict rejected).
  - Verify `.\gradlew :voxelc-debug-core:fastTest pmdBlockingTools --max-workers=2`.

- [ ] Task: Phase 1 Verification & Checkpoint (Verify `.\gradlew build --max-workers=2`, decoupled prod+`tools/` `jscpd <= 1.5%`, and attach checkpoint `git note`).

## Phase 2: Continuity-First LOD Closure, `FM-2` Null-Payload Fix & Dead-Code Sweep *(Slice S3 — Wave 0 `A2-fuzz` / `A4` + Runtime Closure)*

- [ ] Task: Close `FM-2` null-payload split-brain (`byte[] uploadOutcomes`) and prune ~33 dead 0-caller methods + 3 orphaned `commitNodeSwap` paths.
  - Add zero-allocation `byte[] uploadOutcomes` (`UPLOADED | FAILED_CAPACITY | MISSING_LRU | EMPTY_GEOMETRY | EMPTY_SHED`) across `HorizonArenaPort`, `AdapterHorizonArenaPort`, and `NestedMonotoneResidencyController` so null/empty payloads never hide a parent and register a ghost child `ACTIVE`.
  - Fix `PyramidResidencyFuzzTest` (`totalForcedCapacityInjections > 0 && totalRollbacks > 0`), `FuzzArenaOracle` COW flag-reset, and `InMemoryHorizonArenaOracle` N+3 COW double-occupancy, plus planted-fault negative-control tests.
  - Prune ~33 dead 0-caller public methods and 3 orphaned `commitNodeSwap` paths across `VclodRegionDiskCache`, `VmaRegionArena`, `VclodPyramidDiskStore`, `ArenaResidentTracker`, and `VclodV5Codec`.
  - Verify `.\gradlew :voxelc-lod:fastTest :voxelc-core:fastTest :voxelc-adapter:fastTest --max-workers=2`.

- [ ] Task: Implement Continuity-First Retention-Gated `L0 -> L1` Handoff, Zero-Flash In-Place `L1 -> L4` Reparenting & 33-Ring Radial Star-Burst Scheduling.
  - Retain uploaded `L0_LIVE` in VRAM up to ~75% high-water until `L1_2M` is resident with strictly zero `LevelChunk` heap retention; strip/collapse redundant `ClipDerivedChild` / `fine1m` dual-tier races superseded by retention-gated `L0` + clean `L1_2M`.
  - Implement zero-flash in-place reparenting of resident fallback `L1_2M` slots when parent `L4` arrives/splits.
  - Restore 33-ring camera-centered radial star-burst upload ordering (killing row-scan).
  - Verify `.\gradlew build replayTrace --max-workers=2`.

- [ ] Task: Phase 2 Verification & Checkpoint (Verify deterministic `L0`/`L1`/`L1.5`/`L2`, `.\gradlew repoAtlas`, and attach checkpoint `git note`).

## Phase 3: Council Wave 1 — Real-Allocator Integration Fuzz & 3 Bounded Extractions

- [ ] Task: Add `AdapterPyramidArenaFuzzTest` (`@Tag("integration")`) driving real `VmaRegionArena` + `SizeClassSlabAllocator` across multi-Y `-2..12`, `LOD 1..4`, `FM-2` (`18.6%` frag & `111%` COW), and retention-gated `L0` unloads.
  - Verify `.\gradlew :voxelc-adapter:integrationTest --tests "*AdapterPyramidArenaFuzzTest" --max-workers=2`.

- [ ] Task: Execute the 3 bounded structural extractions (strictly keeping `CutSetMaskSolver`, `MacroCellAggregator`, `ArenaResidentTracker`, and `VclodPyramidDiskStore` unsplit).
  - Extract `VclodOctantHydrator` from `VclodV5Codec`.
  - Extract `PipelineTelemetryState`, `WorldStreamingStage1Coordinator`, and `RenderOwnership` from `ClientFramePipeline`.
  - Extract `ArenaPressureEvictionGovernor` from `VmaRegionArena`.
  - Verify zero behavior change via `.\gradlew build replayTrace --max-workers=2` and decoupled `jscpd <= 1.5%`.

- [ ] Task: Phase 3 Verification & Checkpoint (Refresh `.\gradlew repoAtlas`, `.\gradlew coverageReport`, verify zero ArchUnit cycles & `pmdBlocking`, and attach checkpoint `git note`).

## Phase 4: Honest One-Shot Acceptance Gate & Final Human E2E Sign-Off

- [ ] Task: Execute full sequential 4-Lane Real-GPU Honest One-Shot Acceptance Gate & Final Human E2E Sign-Off (Refer to `conductor/workflow.md` & [spec.md](./spec.md) §4).
  - Deterministic `L0`/`L1`/`L2`: `.\gradlew build --max-workers=2` + decoupled prod+`tools/` `jscpd <= 1.5%` + 3-OS release JAR purity checks (`windows`, `linux`, `macos`).
  - Lane 1 `gpuSmoke`: `<= 48` VGPR, `0 B` LocalMem, `0/0` spills, `0` VVL/SyncVal/VMA leaks.
  - Lanes 2–3 `runClientVvl` / `runClientSyncVal`: `0` VVL/VMA/`SYNC-*` hazards.
  - Lane 4 Honest `e2a-live` (NO GC subtraction, NO 45-FPS warning pass): raw `1% low >= 60`, raw `spikes > 50 ms == 0`, `rtP99 <= 1.50 ms`, `droppedFrameCount == 0`, `exitFlushMs <= 100 ms`, `teardownVerified: true`, `verify-verdict --nonce <n>` clean (`PASS`, `signoffEligible: true`).
  - Cold Unbaked RD=16 Backward-Flight + Live Unfrozen Yaw Sweep + Radial-Load Oracle (`--perf-compat`): `0` moat/rift sky pixels, `0` multi-frame page flashes (`>= 2%` screen area), radial distance-monotonic upload ordering green.
  - Pre-baked `voxelc_autotest_amplified` vista check: 6-bookmark X-ray seam/tint/sky parity + Epoch-7 `.vclod5` audit (`0` untinted leaves/grass).
  - Present Final Phase Human E2E Verification Checklist (confirming clean deferral of standalone external two-JVM Vanilla-vs-VoxelC bench mod to the post-L-4 follow-up track) and record final checkpoint `git note`.
