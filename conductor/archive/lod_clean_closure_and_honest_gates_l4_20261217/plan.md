# Track L-4 Implementation Plan: LOD Clean Closure, Continuity-First Control Plane & Honest Acceptance Gates

- **Track ID**: `lod_clean_closure_and_honest_gates_l4_20261217`
- **Specification**: [spec.md](./spec.md)
- **Workflow Governance**: [conductor/workflow.md](../../workflow.md) *(Outcome-Milestone execution, Carbon Convergence Blueprint + Option A absorbed into single Track L-4 SSOT, single-writer serial discipline on coupled state machines, zero GC-subtraction 3-state honest gates, sequential 4-Lane Real-GPU discipline, clean deferral of standalone external two-JVM bench mod to post-L-4 follow-up)*

---

## Phase 1: Council Wave 0 — CI, Packaging, Docs, Subgroups & Honest Judge Foundations *(Parallel-Safe Slices)*

- [x] Task (Slice S1 — `A1` + `A5-docs` + Conductor Metabolism): Archive 8 finished/deferred tracks (`U3`, `D1`, `L-0`, `T-1`, `L-1a`, `L-1b`, `L-2`, `L-3`), create Track `L-4`, metabolize `ACTIVE.md` & `tracks.md`, harden CI/Release packaging & sync docs.
  - Set `gradlew` mode to `100755`; upgrade `.github/workflows/ci.yml` (`push: ['**']`, `concurrency`, `settings.gradle`-derived modules, decoupled blocking `jscpd <= 1.5%` on prod+`tools/` with observational test report, `[GATE-EDIT]` diff-guard for `tools/E2aGateThresholds.java`); author `.github/workflows/release.yml` (3-OS JARs + `voxelc-agent` + `SHA256SUMS.txt` + zero-Loom 3-OS `System.load` smoke).
  - Fix `natives-macos` -> `natives-macos-arm64` (fail-clean `macos-x86_64`) in `voxelc-adapter/build.gradle` & `voxelc-texture/build.gradle`, JiJ `include libs.lz4.java`, pass `voxelc.targetOs` to test tasks, update `ReleaseJarPurityTest` (`voxelc.targetOs` + `LZ4Factory.class`), and fix `tools/RepoAtlasIndex.java` `statistics.total.percentage` JSON extraction.
  - Sync 8->10 module docs (`tech-stack.md`, `product.md`, `product-guidelines.md`, `release-checklist.md`, `ci-blocking-ruleset.xml`) and replace `"Hybrid Nanite + Larrabee"` with `"Dual-Path Compute Software Rasterizer (VisBuffer64 Micro-Quad + 32x32 Tile Binning)"` in `README.md`, `README_zh.md`, `fabric.mod.json`, and `conductor/product.md`.
  - Verify `git ls-files -s gradlew` (`100755`), `.\gradlew :voxelc-adapter:contractTest --tests "*ReleaseJarPurityTest" --max-workers=2` (including cross-OS `-Pvoxelc.targetOs=macos` / `linux`), and `.\gradlew pmdBlockingTools --max-workers=2`.

- [x] Task (Slice S1b — Carbon Blueprint & Option A SSOT Absorption + `ConfigKey.LOD_FINE_1M_DISK_CAP_MIB`): Fold all Carbon Convergence Blueprint relaxations/landmines/anti-regression rules and User Option A (`fine1m` preserved + in-place `2m` LRU downgrade) into unified Track L-4 docs & API contract (no separate `Track L-1c`).
  - Add `ConfigKey.LOD_FINE_1M_DISK_CAP_MIB` (`default=1024`, `min=128`, `max=4096`, `ReloadImpact.POLICY`, `Layers.RUNTIME`) in `voxelc-api` with L0 unit coverage in `ConfigTableTest`.
  - Update `spec.md`, `plan.md`, and `[DEC-20261217-01]` in `ACTIVE.md` (`<= 5/15` entries, `<= 6` lines/entry) to lock the 4 hardware budget relaxations (`BLIT_VOXEL <= 60..64 VGPR` & `0 B LocalMem`, `VRAM_8GB_CAP = 2.45 GiB` / `384 MiB VOXEL_QUADS` / `128 MiB BIOME_PALETTE`, `4,096` RAM pages / `192 MiB` soft cap + `1 GiB` `1m` LRU, `MAX_FAST_FLIGHT_FWD_RING_MIS = 24` with `fwdHolePx == 0` & `settledRingMis == 0` after `250 ms`), Option A `fine1m` + 3 `512c`/`1m` fixes, Council 3-state honest judge, and Carbon §4 `Track U3.5` post-Stage 3 transition contract.
  - Add Carbon §5's 3 Swarm Anti-Regression Rules (single-writer serial coupled state machines, full `512c` + full overworld Y `-4..19` fuzz boundary, net `<= 0` LOC on `>= 1,500L` stateful core controllers) to `AGENTS.md` and `conductor/workflow.md`.
  - Verify `.\gradlew :voxelc-api:fastTest :voxelc-api:pmdBlockingMain --max-workers=2`.

- [x] Task (Slice S2 — `A3` Cross-Vendor Subgroups): Guard `WaveActiveBallot` & `WaveReadLaneAt` across non-Wave32/SIMD8 hardware and add `18×3` SPIR-V subgroup lint. *(Verified on GTX 1070 Lane 1 `gpuSmoke`: `maxHotVgpr=64`, `LocalMem=0 B`, `0/0` spills.)*
  - Guard `WaveActiveBallot` in `raster_translucent.slang` on `isWave32` with `InterlockedOr` fallback; guard `WaveReadLaneAt(d1, hwLane ^ 8u)` in `hiz_build_pass_a.slang` on `kIsWave32Guaranteed || WaveGetLaneCount() >= 16u` with expanded LDS fallback (`kPassALdsFloats` `32u -> 128u/256u`).
  - Keep PTX/`STRICT_BUDGETS` on `IMR_SSBO_MINMAX` in `ShaderStaticMetricsReportTest`, add SPIR-V-only `18×3` `BackendProfile` compile + subgroup lint + `[CI_STATIC_ONLY]` banner when `ptxas`/`rga` are absent.
  - Verify `.\gradlew :voxelc-core:contractTest --max-workers=2` and Lane-1 `.\gradlew gpuSmoke --max-workers=2` (`BLIT_VOXEL <= 60..64` VGPR, `QUAD_SETUP <= 48` VGPR, `0 B` LocalMem, `0/0` spills).

- [x] Task (Slice S4 — `A2-live` Honest 3-State Judges & New Unbaked Oracles): Remove GC subtraction & 45-FPS warning pass, implement 3-state `e2a-live` / hardened `verify-verdict` / `E2aGateThresholds` (with Carbon's 4 calibrated hardware ceilings), and add Cold Unbaked RD=16 Rift + Page-Flash + Radial-Load Oracles.
  - Delete all GC subtraction and 45-FPS warning pass from `E2aLiveEvaluator` / `E2aLiveCommand`; persist raw `frames.csv` + `env.json`; gate `droppedFrameCount == 0`; implement 3-state verdict (`PASS >= 60.0` exit `0` / `INCONCLUSIVE_HOST_NOISE [45.0, 60.0)` exit `2` blocking Final Sign-Off only / `FAIL` exit `1`); harden `verify-verdict` (`--nonce` required, `dirtyDiffSha == clean`, `signoffEligible == true`, full raw CSV recompute); switch `ClientAutomationController` to STW-only GC MXBean; extract `tools/E2aGateThresholds.java` (`MAX_HOT_VGPR = 64`, `MAX_LOCAL_MEM_BYTES = 0`, `MAX_VRAM_8GB_MIB = 2508.8`, `MAX_FAST_FLIGHT_FWD_RING_MIS = 24`, `fwdHolePx == 0`, `settledRingMis == 0` after `250 ms`, `MIN_RAW_ONE_PERCENT_LOW_FPS = 60.0`, `INCONCLUSIVE_HOST_NOISE_FLOOR_FPS = 45.0`, `MAX_RT_VOXELC_P99_MS = 1.5`, `MAX_EXIT_FLUSH_MS = 100.0`).
  - Extend `frame-audit`, `TemporalOscilloscope`, and `ColdFrontierAndFlightCommand` / `VisualOracleProbes` with cold unbaked RD=16 foreground-cutoff/unloaded-column moat detection, live unfrozen `>= 2%` screen-area multi-frame page-flash detection, and radial distance-monotonic upload ordering (Spearman/ring check), plus planted-fault negative-control tests (15×90 ms freeze CSV & forged/`--quick` verdict rejected).
  - Verify `.\gradlew :voxelc-debug-core:fastTest pmdBlockingTools --max-workers=2`.

- [x] Task: Phase 1 Verification & Checkpoint (`20e99ca5` / `1c02ca0f` — `.\gradlew build --max-workers=2`, decoupled prod+`tools/` `jscpd <= 1.5%`).

## Phase 2: Continuity-First LOD Closure, `FM-2` Fix, Dead-Code Sweep & Carbon `512c`/`1m` Landmine Hardening *(Single-Writer Serial Engine Slice S3)*

- [x] Task: Close `FM-2` null-payload split-brain (`byte[] uploadOutcomes`) and prune ~33 dead 0-caller methods + 3 orphaned `commitNodeSwap` paths.
  - Add zero-allocation `byte[] uploadOutcomes` (`UPLOADED | FAILED_CAPACITY | MISSING_LRU | EMPTY_GEOMETRY | EMPTY_SHED`) across `HorizonArenaPort`, `AdapterHorizonArenaPort`, and `NestedMonotoneResidencyController` so null/empty payloads never hide a parent and register a ghost child `ACTIVE`.
  - Fix `PyramidResidencyFuzzTest` (`totalForcedCapacityInjections > 0 && totalRollbacks > 0`), `FuzzArenaOracle` COW flag-reset, and `InMemoryHorizonArenaOracle` N+3 COW double-occupancy, plus planted-fault negative-control tests.
  - Prune ~33 dead 0-caller public methods and 3 orphaned `commitNodeSwap` paths across `VclodRegionDiskCache`, `VmaRegionArena`, `VclodPyramidDiskStore`, `ArenaResidentTracker`, and `VclodV5Codec`.
  - Verify `.\gradlew :voxelc-lod:fastTest :voxelc-core:fastTest :voxelc-adapter:fastTest --max-workers=2`.

- [x] Task: Implement Continuity-First Retention-Gated `L0 -> L1` Handoff (Option A: KEEP `fine1m`), Zero-Flash In-Place `L1 -> L4` Reparenting & 33-Ring Radial Star-Burst Scheduling.
  - Retain uploaded `L0_LIVE` in VRAM up to ~75% high-water until `L1_2M` is resident with strictly zero `LevelChunk` heap retention; preserve Option A `fine1m` in `LodDesiredField`/`CutSetMaskSolver` for thin-shell structures and spyglass fidelity.
  - Implement zero-flash in-place reparenting of resident fallback `L1_2M` slots when parent `L4` arrives/splits.
  - Restore 33-ring camera-centered radial star-burst upload ordering (killing row-scan).
  - Verify `.\gradlew build replayTrace --max-workers=2`.

- [x] Task: Land Carbon §3's 3 `512c` & `1m` Landmine Fixes + 8 GB Arena Re-Tiering *(same single-writer serial workspace, net `<= 0` LOC on `>= 1,500L` controllers)*.
  - **`512c` Sky-Slice Quiescence & Cache Scaling**: Add `PyramidPageRecord.nonEmptyNyMaskByLod` (`LOD 2..4`, `1 << (ny + 16)`), O(1) air-layer short-circuit in `VclodPyramidDataSource.hasNonEmptyTerrainInBounds`, raise `VclodSuperNodePageCache` to `4,096` pages / `192 MiB` soft cap, add `PrimitiveLongObjectMap.removeBatch` + primitive `long[]` trim sort, extract `RootHorizonGridScanner` from `CutSetMaskSolver`, and land `Full512cSkySliceQuiescenceTest`.
  - **Option A `1m -> 2m` In-Place LRU Downgrade**: Extract `VclodFine1mDowngrader` from `VclodPyramidDiskStore` folding only `fine1m` nodes via `VclodV5Codec.foldSingleFine1mPageNodeTo2m` (preserving all 63 innocent `2m` terrain chunks & `PyramidPageRecord.persistedLod1QuadrantMask`, with `onQuadrantEvicted` strictly on CRC corruption), wire `ConfigKey.LOD_FINE_1M_DISK_CAP_MIB` (`1024 MiB` default) into `VclodRegionDiskCache`, and land `Fine1mLruDowngradePreserves2mTerrainTest`.
  - **8 GB Arena Upgrade & `ClipDerivedChildBuilder` Single-Palette Skip**: Update `AdaptiveParameterSolver` & `VmaBufferFactory` (`VOXEL_QUADS = 384 MiB / 50,331,648`, `BIOME_PALETTE = 128 MiB / 131,072`, total `1,362.4 MiB`, syncing `AdaptiveParameterSolverTest` & `U2SidecarRetirementContractTest`) and skip `BIOME_PALETTE` allocation in `ClipDerivedChildBuilder` when `effectiveCount <= 1`.
  - Verify `.\gradlew :voxelc-lod:fastTest :voxelc-core:fastTest :voxelc-adapter:fastTest --max-workers=2`.

- [x] Task: Phase 2 Verification & Checkpoint (`0d8a2791` / `15c6b2f4` — all 6 guarded controllers net `<= 0` LOC, `.\gradlew repoAtlas`).

## Phase 3: Council Wave 1 — Real-Allocator Full-Y Integration Fuzz & Bounded Extractions

- [x] Task: Add `AdapterPyramidArenaFuzzTest` (`@Tag("integration")`) driving real `VmaRegionArena` + `SizeClassSlabAllocator` across full overworld Y (`-4..19`), `LOD 1..4`, `FM-2` (`18.6%` frag & `111%` COW), and retention-gated `L0` unloads.
  - Verify `.\gradlew :voxelc-adapter:integrationTest --tests "*AdapterPyramidArenaFuzzTest" --max-workers=2`.

- [x] Task: Execute the remaining Council Wave 1 bounded structural extractions (obeying net `<= 0` LOC on `>= 1,500L` controllers; `RootHorizonGridScanner` & `VclodFine1mDowngrader` landed in Phase 2; keeping `MacroCellAggregator` and `ArenaResidentTracker` unsplit).
  - Extract `VclodOctantHydrator` from `VclodV5Codec` (`2968 -> 1560L`).
  - Extract `PipelineTelemetryState`, `WorldStreamingStage1Coordinator`, `RetainedLod0HandoffTracker`, and `RenderOwnership` from `ClientFramePipeline` (`1683 -> 947L`).
  - Extract `ArenaPressureEvictionGovernor` from `VmaRegionArena` (`2274 -> 1438L`).
  - Verify zero behavior change via `.\gradlew build replayTrace --max-workers=2` and decoupled `jscpd <= 1.5%`.

- [x] Task: Phase 3 Verification & Checkpoint (`25cd6d6e` / `bf56d786` — all 10 modules green, `CutSetMaskSolver=1711`, `VclodPyramidDiskStore=1738`, `VclodV5Codec=1560`, `VmaRegionArena=1438`, `VclodRegionDiskCache=1378`, `ClientFramePipeline=947`).

## Phase 4: Honest One-Shot Acceptance Gate & Final Human E2E Sign-Off

- [x] Task: Execute full sequential 4-Lane Real-GPU Honest One-Shot Acceptance Gate & Final Sign-Off (`[checkpoint: bf56d786]`, Pass #21 — **7/7 Real GTX 1070 Lanes PASS**).
  - **Deterministic `L0`/`L1`/`L2` + Packaging**: `.\gradlew build repoAtlas :voxelc-adapter:jar --max-workers=2` (`51s`, `110/110`, `0` flakes), `gradlew=100755`, CI `jscpd` prod+debug+tools=`1.38% <= 1.5%`, full 10-module=`2.59% < 3.0%`, release `voxelc-0.1.0-SNAPSHOT.jar` (`26.15 MB`, `0` debug entries, `lz4-java` + Windows natives).
  - **Lane 1 (`gpuSmoke`)**: `maxHotVgpr=64 <= 64`, `LocalMem=0 B`, `0/0` spills (`sm_61`), `0` VVL/SyncVal/VMA leaks.
  - **Lane 2 (`e2a-run --nonce l4-lane2-vvl-21`)**: Exit `0`, `passed=true`, `dirtyDiffSha="clean"`, **5/5 scenes PASS** (`submergedSeafloor`, `cliffRims`, `highAltitudeTurn`, `lodWaterSeam`, `unloadedFrontier`), `B1 deltaY=0.0000/deltaE=3.20`, `P33 deltaE=0.61`, `vvl=0`, `aba=0/rotHole=0/flash=0`, close `10.65 ms`.
  - **Lane 3 (`runClientSyncVal`, `l4-lane3-syncval-21`)**: 4 explicit poses, `0` `SYNC-*`/VVL hazards, `0` leaks, `horizonHoles=0`, `stwGcMs=0`, close `9.11 ms`.
  - **Lane 4A (`e2a-live --nonce l4-signoff-20261217-21` + `verify-verdict`)**: Exit `0`, `verdictState="PASS"`, `passed=true`, `signoffEligible=true`, `dirtyDiffSha="clean"`, `failedGates=[]`, `rtVoxelCP99Ms=1.410 ms <= 1.50 ms` (`seg1 p99=1.423`, `seg2 p99=1.223`), `avgFps=132.2`, `rawOnePercentLowFps=74.232 >= 60`, `0.1% low=65.532`, `frameSpikesOver50Ms=0`, `gcCollectionTimeMs=0`, `exitFlushMs=10.174 ms <= 100`, `vclodWriteAmp=0.000`, `droppedFrameCount=0`, `vramUsedMiB=1822.375 <= 2508.8`, `fastFlightAudit` (90m/s, 5s) ALL ZEROS.
  - **Lane 4B (Cold RD=16 + `--perf-compat` C2ME + ScalableLux)**: `COLD_BACKWARD_FRONTIER` (`CBF_EXIT=0`, ALL 27+ in-flight & settled counters `= 0`, close `10.01 ms`) + `RADIAL_LOAD` (`RADIAL_EXIT=0`, `spearmanRho=0.6786`, `radialAuc=0.9916`, `RADIAL_CONCENTRIC`), `avgFps=402.28`, `1% low=190.45`, close `12.45 ms`.
  - **Lane 4C (`voxelc_autotest_amplified`, `horizonMaxDistance=512`)**: 10s quiescence (`Δresident=0`, `ΔhorizonCols=0`, `horizonHoles=0`, `writes=0`, `compactions=0`, `vvl=0`), `avgFps=547.39`, `1% low=311.25`, `p50CpuMs=0.227 ms`, `p99CpuMs=0.805 ms`, close `7.67 ms`.
  - Standalone external two-JVM Vanilla-vs-VoxelC bench mod cleanly deferred to post-`L-4` follow-up track; Carbon §4 `Track U3.5` smooth-horizon handoff contract remains queued post-Stage 3; `Track U4` is now unlocked.
- [x] Task: Post-L-4 Subtraction Refactor, Write-Amp Closure & Final Pre-Merge Sign-Off (`[checkpoint: 1fe0f91f]`, 2026-12-27).
  - **Architectural Subtraction (`cb9fc3b0..1fe0f91f`)**: Persisted 64-bit column mask across clean-RAM trim, extracted dual-tier `RadialDirtyBucketIndex` (`WorldSectionResidencyTable -188L`), unified `readableDataVersion()` & wall-clock `hostHorizSpeedMps`, unified `Stage1Regime` + atomic `L0_MASK_RECONCILE_ONLY`, eliminated Phase-4 stationary refine livelock (`549–1296 us -> 23 us`), added O(1) `populatedFine1mColMask64`, fixed per-quadrant `PyramidPageRecord.commitFlush` dirty-state re-anchoring (`1.03x` cold write-amp), and fixed orphan fallback `L1_2M` reparenting & teleport/unload archive drops.
  - **Final Gates (`1fe0f91f`)**: Human live flight QA approved (`0` visual defects); Lane-2 `e2a-run --nonce final-vvl-20261227-r2` + `verify-verdict` **5/5 scenes PASS** (`0` VVL, `64 VGPR`, `0 B LocalMem`, `B1 deltaY=0.0000/deltaE=1.60`, `P33 deltaE=0.61`, `teardownVerified=true`); Lane-1 `gpuSmoke` (`0` VVL/SyncVal/VMA leaks, `0/0` spills); 10-module `.\gradlew build gpuSmoke` (`107` tasks) + `jscpd = 2.77% < 3.0%` PASS. Archived to `conductor/archive/` prior to `main` merge.
