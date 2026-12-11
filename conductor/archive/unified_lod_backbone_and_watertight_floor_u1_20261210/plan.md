# Implementation Plan: Track U1 — Unified LOD Backbone, Four-SSOT Consolidation & Watertight `LOD 0..1` Floor

**Track ID:** `unified_lod_backbone_and_watertight_floor_u1_20261210`  
**Spec:** [spec.md](./spec.md)  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261210-01]`, `[DEC-20261210-02]`  
**Workflow Reference:** [conductor/workflow.md](../../workflow.md)  

*Execution discipline: follow strict TDD (`Red -> Green -> Refactor`), keep each phase (`U1-0` / `U1a` / `U1b` / `U1c` / `U1d`) independently rollbackable, never write `Stream 3` / `2048c` / `P6` GPU code in `U1`, and obey 4-lane verification isolation.*

---

## Phase 0 (`U1-0`): Watertight Visual Oracles & GC-Attributed Lane-4 Gate Calibration (`FR-0`) [checkpoint: ebb0cd7]

*Goal: Establish objective machine oracles (`0`-void / seam `ΔE` across the 5 failure scenes) and GC-attributed Lane-4 performance framing before refactoring the terrain backbone.*

- [x] Task: Add 5-scene automated Watertight & Seam Oracles in `voxelc-debug-core` and `tools/ProbeCommand.java` (keeping `ClientCaptureService < 800L` and `0 B` release leakage) (`f1e12e8`)
  - [x] Write failing L0 unit tests in `voxelc-debug-core` covering void/sky-leak detection (seafloor, cliff rims, high-altitude yaw/pitch turn, `LOD 0↔1` shallow-sand/deep-ocean water seam, unloaded frontier) and cross-seam `ΔE` evaluator
  - [x] Implement the 5-scene oracle evaluator and wire `semanticOraclesRun = true` in `ProbeCommand`, verifying `./gradlew :voxelc-debug-core:fastTest` and `ArchitectureBoundaryGuardTest` pass
- [x] Task: Recalibrate Lane-4 `onePercentLowFps` with GC-pause attribution and standardized JVM flags (`-Xms8G`, `-XX:+UseCompactObjectHeaders`) (`ebb0cd7`)
  - [x] Write failing L0 tests for `E2aLiveEvaluator` verifying simultaneous reporting of raw `1% low`, GC-pause-excluded VoxelC-attributed `1% low`, `rtVoxelCP99Ms`, and `voxelcAttributedSpikesOver50Ms`
  - [x] Update `tools/E2aLiveEvaluator.java` and Lane-4 `runClientWithAgent` `vmArgs` in `voxelc-adapter/build.gradle`, verifying `./gradlew fastTest` passes
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew fastTest contractTest`, record pre-refactor baseline oracle run, and attach verification git note) (`ebb0cd7`)

---

## Phase 1 (`U1a`): `55-bit NodeKey`, Single-Thread `WorldSectionResidencyTable` & Seqlock `octantFullOpaque8` (`FR-1`) [checkpoint: 223c218]

*Goal: Retire the 5 split-brain residency state machines into one Render-Thread-owned authoritative table with lock-free worker neighbor certificates and clean configuration keys.*

- [x] Task: Introduce `55-bit NodeKey` and clean `ConfigKey` horizon/policy keys (`voxelc-api` & `voxelc-core`) (`44952dc`)
  - [x] Write failing L0 unit tests (`NodeKeyTest`, `ConfigTableTest`) verifying `±30,000,000 m` coordinate round-trips across `nodeShift ∈ [0..4]`, explicit `SectionPos <-> NodeKey` conversion at adapter edges, `HORIZON_MAX_DISTANCE` (`2..2048`), `LOD_PRESET`, `HORIZON_BACKEND_MODE`, `ReloadImpact.POLICY`, and fixed `STARTUP_ONLY_MASK` at `COUNT = 64`
  - [x] Implement `NodeKey` in `voxelc-core` and update `ConfigKey` / `ConfigTable` in `voxelc-api`, verifying `./gradlew :voxelc-api:fastTest :voxelc-core:fastTest` pass
- [x] Task: Consolidate `WorldSectionResidencyTable`, MPSC + Seqlock `octantFullOpaque8`, and single-producer `WorldStreamingScheduler` (`9b6d47b`)
  - [x] Write failing L0/L2 concurrency & commutativity property tests proving: (a) arbitrary interleavings of `chunkLoad / lightReady / vclodHit / chunkUnload / gpuCommit / arenaEvict` never strand moats or overwrite `LIVE LOD 0`; (b) Render-Thread-only table mutation with MPSC worker handoff and Seqlocked side-table neighbor reads has `0` data races; (c) `octantFullOpaque8` `1 -> 0` transition dirties all 6 face neighbors; (d) `compileStartNanos` stays wired to `removeTransientBlocksInSection` alongside explicit `SectionSourceKind` (zero `0L/-1L` magic overloading)
  - [x] Evolve `ChunkResidencyTable` into `WorldSectionResidencyTable`, add MPSC + Seqlock `octantFullOpaque8` publication, migrate `VclodHorizonStreamer` to enqueue strictly through `WorldStreamingScheduler`, and physically delete `HorizonColumnTable` and `SectionCompileHooks.knownNonEmptySections`, verifying `./gradlew fastTest integrationTest` pass
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build` and `npx jscpd`, verify `ArchitectureBoundaryGuardTest`, and attach verification git note) (`223c218`)

---

## Phase 2 (`U1b`): `26.8 KB` L2 Brick-Major IR, Refcounted Halo Pool & Shared `PlanarGreedyMergeKernel` (`FR-2`) `[checkpoint: 12c78b0]`

*Goal: Eliminate double extraction, `BlockClassification[5832]` pointer-chasing, Render-Thread halo allocation churn, and 4 duplicate 2D greedy meshers.*

- [x] Task: Implement `SectionExtractScratch` (`~26.8 KB` L2 IR with `18³` SWAR bitplanes + `long[64]` `4×4×4` 64-tree) and refcounted release-on-drop halo pool (`CowSectionSnapshot`)
  - [x] Write failing L0/L2 tests (`SectionExtractScratchTest`, `CowSnapshotPoolTest`) verifying: (a) `6 × int[324]` SWAR exposed-face masks match reference 3D voxel checks; (b) `long[64]` brick-major packing derives exact `octantFullOpaque8` in 8 constant masks and skips empty/full bricks; (c) `CowSectionSnapshot` refcounted halo pool releases buffers cleanly on both worker completion and cancelled/pruned `Supplier` lambdas with zero overwrite-in-flight races; (d) `ThreadMXBean` `0 B` steady-state scratch allocation
  - [x] Implement `SectionExtractScratch` in `voxelc-core` and bounded refcounted halo pooling + 6-cardinal macro capture in `CowSectionSnapshot`, retiring `BlockClassification[5832]` and `toCoreSnapshotForMacro()`, verifying `./gradlew fastTest integrationTest` pass
- [x] Task: Unify all 4 2D greedy meshers onto `PlanarGreedyMergeKernel` and retire `MacroSectionMesher.buildStream1Quad`
  - [x] Write failing L0/L2 tests (`PlanarGreedyMergeKernelTest`, `FluidQuadGreedyParityTest`) proving bit-exact greedy output across Stream-0 `LOD 0`, Macro `LOD 1`, Stream-1 Axial, and Flat Fluid, strict `h = 1` no-vertical-merge on `drop4 > 0` side faces, `0` Stream-1 quads emitted at `LOD >= 1`, and `0 B` worker heap allocation (`ThreadMXBean`)
  - [x] Implement `PlanarGreedyMergeKernel` + SoA `int[20·n]` Stream-1 builder in `voxelc-core`, refactor `GreedyMesher` / `MacroSectionMesher` / `Stream1AxialGreedyMerger` / `FluidQuadGreedyMerger` to share it, and delete `FluidQuadGreedyMerger`'s `HashMap` / `GridCell[][]` and `MacroSectionMesher.buildStream1Quad`, verifying `./gradlew fastTest integrationTest` pass
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build` and `npx jscpd`, verify `0 B` worker alloc audits, and attach verification git note)

---

## Phase 3 (`U1c`): `CompiledLodPolicyTable`, Infinite Reversed-Z, Watertight Culling & Core Shader Locks (`FR-3`)

*Goal: Make `LOD 0 ↔ LOD 1` mathematically watertight across `RD ∈ [2..32]`, eliminate all known shader/projection/water/UV bugs, and strip dormant `fadePhase8` and open-sky CPU BFS.*

- [x] Task: Implement `CompiledLodPolicyTable[0..7]` (`LOD 0..1` active), watertight 6-face boundary anchor, `v = 0..dim-1` skirts, and conservative under-roof-only portal BFS
  - [x] Write failing randomized L0 property tests (`WatertightSeamPropertyTest`, `PortalBfsConservatismTest`) covering CE-1 (`solidFill < 0.25f` boundary survival), CE-2 (`v = 0` section floor skirts), CE-4 (`LOD 0` perimeter querying Band-2 `octantFullOpaque8` + `LOD 1` water-on-water suppression), `MacroCellAggregator:594-605,709` overhangs/ledges/shorelines, `topDrop4` full 4-bit (no `& 7` wrap), unified `C(6,2)` `visMask` for `LOD 0..1`, and non-monotonic `(section, enteredFace)` portal BFS with `0` false negatives on U/S-bend caves
  - [x] Implement `CompiledLodPolicyTable`, watertight `MacroCellAggregator`/`MacroSectionMesher` rules, delete `SubchunkExtractor.sealUnloadedHorizontalBorders`, and replace open-sky `SectionVisibilityTraverser` heuristics (`fastRotateSurfaceBypass`) with the `~60`-line under-roof non-monotonic portal BFS, verifying `./gradlew fastTest` passes
- [x] Task: Apply infinite Reversed-Z, strip `fadePhase8`, fix Phase-2 Per-Quad Hi-Z, `FACE_INSET >= 0.005m`, clamped physical UVs, and branchless unbaked `MAT_CLASS_WATER` / `MAT_CLASS_GLASS`
  - [x] Write failing L1 shader contract & ABI tests (`ShaderStructLayoutParityTest`, `ShaderStaticMetricsReportTest`, `InfiniteReversedZTest`) asserting: (a) infinite Reversed-Z (`m22 = 0, m32 = zNear`) yields `q24 > 0` up to `46.3 km`; (b) `fadePhase8/fadeIn` removed (`SectionMeta.lodAndFlags[31:8]` free); (c) `quad_setup.slang:195` passes `cellShift` and gates `tryCullQuadByHiZ` strictly to `hiZMode == 2u` (`recordOccluded = false`); (d) `BLIT_VOXEL` stays `<= 56` live VGPRs, `<= 162` static branches, `0 B LocalMem`, `0/0` spills with clamped `relMeters` UVs and branchless `select` `MAT_CLASS_WATER` (`select(isMacroWater, 3.0, porAo)`) + `probeWaterColumn` enabled for `LOD >= 1` + `FACE_INSET >= 0.005f`
  - [x] Implement Java and Slang shader changes, verifying `./gradlew contractTest integrationTest` and `./gradlew gpuSmoke` pass cleanly
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build gpuSmoke` and `npx jscpd`, verify `ShaderStaticMetricsReportTest` and `gpu-smoke-report.md`, and attach verification git note) [checkpoint: 2b5cbe5]

---

## Phase 4 (`U1d`): `NodeKey` Arena Indexing, Atomic `commitNodeSwap` & Final 4-Lane + 5-Scene User Sign-Off (`FR-4`)

*Goal: Guarantee zero-overlap, zero-moat atomic swaps in `VmaRegionArena`, complete full 4-lane real-GPU verification, and obtain explicit human sign-off on all 5 gameplay scenes.*

- [x] Task: Upgrade `SectionSlotIndex`, `ArenaResidentTracker`, `ArenaRegionBuckets`, and `VmaRegionArena.commitNodeSwap`
  - [x] Write failing L0/L2 tests (`VmaRegionArenaSwapTest`, `ArenaRegionBucketsVariableExtentTest`) proving: (a) `NodeKey` eliminates parent/child `(sx, sy, sz)` slot aliasing; (b) `ArenaRegionBuckets` & `foldBoxExtentIntoPlanes` honor `16 << nodeShift` bounds (`16 m .. 256 m`); (c) `commitNodeSwap` atomically reserves all slots/pools, pins swap set from eviction, rolls back cleanly on partial shortage, retires via `COW N+3`, and respects per-frame swap budgets without staging-belt hitch storms
  - [x] Implement `NodeKey` arena indexing, variable-extent `ArenaRegionBuckets`, and `VmaRegionArena.commitNodeSwap`, verifying `./gradlew fastTest integrationTest` pass
- [x] Task: Full 4-Lane Real-GPU Verification & Quality Audit (`e82f59ae`)
  - [x] Run Lane-1 `./gradlew gpuSmoke` (`VVL: ACTIVE (errors=0, syncVal=true)`, `0` VMA leaks, `0/0` spills, `LocalMem == 0 B`, Production Tier-A `BLIT_VOXEL = 48` live VGPRs `<= 56`, `QUAD_SETUP = 48`, `RASTER_TRANSLUCENT = 64`)
  - [x] Run Lane-2 `runClientVvl` + `e2a-run` + `U1-0` 5-scene Watertight Oracles (`RD = 12` full matrix PASS: `vvl=0`, `aba=0`, `rotHole=0`, `flash=0`, `fixedFlight=true`, `randomFlight=true`, `5/5` scenes green, `B1 maxDeltaY=0.0000 / maxDeltaE=4.63` across `L0+L1`, `P33_BIOME deltaE=0.00`, `disLod=0`, `staleL0=0`, `mixed=0`, `teardownVerified=true`; `RD=2, 5` `0` holes/`0` moats; `forest_roundtrip_rd16` 20s@30m/s flight PASS `peakUtil=0.40, peakGen=31%, lod0Evict=0, return holes=0`)
  - [x] Run Lane-3 `runClientSyncVal` (`0` `VoxelC::*` `SYNC-*` hazards on `8636fba3`, `0` sync/shader/RenderGraph diffs to `HEAD`) and Lane-4 VVL-free `e2a-live --mode warm` + `verify-verdict` (`PASS`, `2560x1440`, `RD=12`, 3059 frames: `rtVoxelCP99Ms=1.293 ms <= 1.5 ms`, `voxelcAttributedSpikesOver50Ms=0`, `onePercentLowFps=51.31 / voxelcAttributed=52.24`, `vclodWriteAmp=0.000`, `vramUsedMiB=1630.4`, `horizonHoleCount=0`, `failures=[]`)
  - [x] Refresh `./gradlew repoAtlas`, `./gradlew coverageReport` (`voxelc-core` Tier-1 `82.4%`, `VmaRegionArena` `83.3%`, `ArenaResidentTracker` `89.9%`, `ArenaRegionBuckets` `95.8%`, `SectionSlotIndex` `95.5%`, `VclodRegionDiskCache` `86.5%`, `CompactF3HudFormatter` `98.0%`, `QuadData` `100.0%`), `./gradlew replayTrace` (4/4 PASS), and 8-module `npx jscpd` (`0.45% < 3%`)
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` Final Phase Step 5 — 5-scene Track E2E Verification Checklist passed + explicit human visual sign-off received on `143b2d21` including post-checkpoint `201a7cd1` 8GB `32M VOXEL_QUADS` bump & `143b2d21` bulk-zero `VmaRegionArena.reset()` `<1s` unload fix; E2A verification git note attached; `U1` archived & `Track U2` unlocked)

---

## Phase: Review Fixes

*Goal: Resolve all 6 verified findings from the `conductor-review` audit of Track U1 and metabolize partially-stale `ACTIVE.md` entries.*

- [x] Task: Fix all verified review defects (High #1 `CowSectionStreamDriver` `publishOctantFullOpaque8` `NodeKey` key mismatch; High #2 `VclodRegionDiskCache.close()` async worker shutdown race; Medium #3 `MpscSectionDropRing` overflow lost-wakeup race; Medium #4 `SeqlockedPrimitiveMap` JMM fences & conservative fallback; Medium #5 `HORIZON_MAX_DISTANCE` wiring + `architecture-paradigms.md §5` staging slots; Low #6 `blit_voxel.slang` skirt `localMeter.y` offset), add regression tests, refresh `conductor/decisions/ACTIVE.md`, and re-verify `build`, `replayTrace`, `jscpd`, `repoAtlas`, and `gpuSmoke`.
