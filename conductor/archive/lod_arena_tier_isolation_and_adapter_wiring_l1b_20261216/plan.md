# Track L-1b Implementation Plan: Core Arena Tier Isolation, Adapter Thin Cut-Over & 4-Lane Real-GPU Gate

- **Track ID**: `lod_arena_tier_isolation_and_adapter_wiring_l1b_20261216`
- **Specification**: [spec.md](./spec.md)
- **Workflow Governance**: [conductor/workflow.md](../../workflow.md) *(Outcome-Milestone execution, stateful-controller pre-extraction, atomic legacy deletion, clean-context phase verification, sequential 4-Lane Real-GPU discipline)*
- **Parallelism Note**: **Phase 1 (Wave 1-C)** requires ONLY `L-0` and touches strictly `:voxelc-core/arena` & `:voxelc-core/visibility` (zero `:voxelc-lod`, `:voxelc-adapter`, or shader edits — parallel-safe with `L-1a`, `T-1`, and `L-2`). **Phases 2–3 (Wave 2-A/2-B)** integrate `L-1a` + Phase 1.

---

## Phase 1: `:voxelc-core` Arena Tier Isolation & Active-Only `uSectionOrder` *(Wave 1-C — Parallel-Safe)*

- [x] Task: Implement runtime `PackedNodeKey[56:55]` `ResidencyTier` isolation in `VmaRegionArena` & `ArenaResidentTracker` (pre-extracting stateless helpers from `>= 1,000 L` controllers).
  - Write red-first `:voxelc-core:fastTest` cases proving `L0_LIVE`, `L1_1M`, `L1_2M`, and `SUPER` coexist without key collision while `slotWindow`, `mutationDelta`, `evictChunkColumn`, `findSectionSlot`, and `DetailedEvictionListener` callbacks stay strictly gated on `tier == L0_LIVE` (zero `L1` wiping `L0` cave BFS) and `STATIC_GENERAL_QUAD = 640 MiB` / `VOXEL_QUADS = 192 MiB` remain unchanged.
  - Extract pure stateless tier-filter and quarantine-ordering helpers before modifying `VmaRegionArena` / `ArenaResidentTracker`, and wire runtime `PackedNodeKey[56:55]` `ResidencyTier` isolation across residency lookup, window deltas, column eviction, and callbacks.
  - Verify `.\gradlew :voxelc-core:fastTest` and `.\gradlew contractTest`.

- [x] Task: Implement idempotent `ArenaRegionBuckets` hide/unhide + `mutationVersion` bump, dormant parent pinning, under-roof `bfsRadius` `L1` suppression & ascending-`ownerSlot` sorted `N+3` quarantine writes.
  - Write red-first `:voxelc-core:fastTest` cases locking: idempotent hide/unhide removes dormant nested parents from active buckets and bumps `mutationVersion` iff state changes (producing compacted active-only `uSectionOrder` with `0` dead workgroups); dormant parents stay pinned against 4-frame GPU-occlusion and 180-frame cold eviction; `SectionVisibilityTraverser` suppresses unhidden `L1` within under-roof `bfsRadius` when `cameraUnderSolidRoof == true`; and `N+3` quarantine `FLAG_ACTIVE = 0` writes sort by ascending `ownerSlot` through `ArenaSectionPoolWriter`, triggering `0` `RingStagingBelt` `O(K^2)` overlap scans.
  - Implement bucket hide/unhide & parent pinning in `ArenaRegionBuckets` / `ArenaResidentTracker` / `VmaRegionArena`, add under-roof `bfsRadius` `L1` suppression in `SectionVisibilityTraverser`, and sort quarantine `FLAG_ACTIVE = 0` writes before `ArenaSectionPoolWriter` staging.
  - Verify `.\gradlew :voxelc-core:fastTest`, `.\gradlew :voxelc-core:integrationTest`, and `.\gradlew replayTrace`.

- [x] Task: Phase 1 Verification & Checkpoint (Refer to `conductor/workflow.md` — run `.\gradlew build`, `.\gradlew replayTrace`, `.\gradlew gpuSmoke`, 10-module `npx jscpd < 3%`, execute clean-context E2A on Lane 1 + core invariants, and record checkpoint `git note`).

## Phase 2: `:voxelc-adapter` Thin Cut-Over, `64b+` `l0CpuEmptyMask` & 7-Controller Retirement *(Wave 2-A — After `L-1a` + Phase 1)*

- [x] Task: Wire `L-1a` control/storage engine through `HorizonArenaPort`, inject `lz4-java` `BlockCompressor` SPI at adapter/baker edge, and implement `64b+` per-column `l0CpuEmptyMask` (with `minSecY`).
  - Write red-first `:voxelc-adapter:fastTest` cases locking `HorizonArenaPort` delta execution against `VmaRegionArena` (active-only `uSectionOrder` via `VanillaVisibilityBridge` `mutationVersion`), `lz4-java` `BlockCompressor` edge round-trip, and `64b+` per-column `l0CpuEmptyMask` (anchored at `minSecY`, handling `> 64`-section worlds, seeded on `lightReady` chunk load, and updated on 0-quad compile/demolish for both `ALL_VISIBLE` and `NONE_VISIBLE` sections with `0` ghost buildings on mined air).
  - Implement the thin `HorizonArenaPort` bridge in `SectionResidencyCoordinator` / `ClientFramePipeline`, inject the `lz4-java` `BlockCompressor` impl into `:voxelc-lod` storage/baker entrypoints, and wire `64b+` `l0CpuEmptyMask` in `CowSectionStreamDriver` feeding `PyramidResidencyCache`.
  - Verify `.\gradlew :voxelc-adapter:fastTest`, `.\gradlew contractTest`, and `.\gradlew replayTrace`.

- [x] Task: Atomically retire `RadialHorizonQuadtreeStreamer`, `LiveChunkUnloadRescuer` coverage hacks, `fine1m` bitflag spaghetti, and the 7 scattered open-loop controllers/shims.
  - Audit all production and `D1` debug callers (`QuadtreeTelemetrySnapshotter`, `StreamingFreezeState`, `RenderDebugFilter`), migrating read-only inspection hooks cleanly to `PyramidResidencyCache` before deletion.
  - Delete `RadialHorizonQuadtreeStreamer` (+ obsolete `QuadtreeSectionPayloadBuilder`, `LongTileNodeMap`, `LongCoordSet`, `QuadtreeCutSetSolver`, `QuadtreeTileNode`), `LiveChunkUnloadRescuer` coverage hacks, `fine1m` pause-flag spaghetti, and the open-loop controller logic across `ClipmapLodManager`, `FocalZoomConeScheduler`, `AdaptiveStreamingBudgetController`, and `SectionUploadController`/`VmaArenaCoarsenPolicy` shims in one cohesive cut-over commit (Zero Architectural Bonsai).
  - Verify `.\gradlew build`, `.\gradlew replayTrace`, and 10-module `npx jscpd < 3%`.

- [x] Task: Phase 2 Verification & Checkpoint (Refer to `conductor/workflow.md` — run `.\gradlew build`, `.\gradlew replayTrace`, `.\gradlew repoAtlas`, `.\gradlew coverageReport`, 10-module `npx jscpd < 3%`, execute clean-context E2A, and record checkpoint `git note`).

## Phase 3: 4-Lane Real-GPU E2A Gate, Amplified `(delta_xz, delta_y)` Capture & Final Human E2E Sign-Off *(Wave 2-B)*

- [x] Task: Phase 3 Verification & Checkpoint — 4-Lane Real-GPU E2A Gate, Amplified D1 `(delta_xz, delta_y)` Histogram Export & Final Phase Human E2E Sign-Off (Refer to `conductor/workflow.md`).
  - Verified sequential 4-Lane Real-GPU suite across Wave 2-B: Lane 1 `.\gradlew gpuSmoke` (`0` VVL/VMA/SyncVal, `0/0` spills, `0 B` LocalMem, `48` live GP104 VGPR), Lane 2 `runClientVvl` + `e2a-run` 5/5 U1 watertight + `lod_residency_oracles` + `lod_visual_seam_oracles` + strict `SPRINT_FOV,CAVE_BFS,BASE_ALBEDO` (`0` VVL/VMA, `0` sprint-FOV churn, `0` under-roof cave-BFS `L1` leaks), Lane 3 `.\gradlew :voxelc-adapter:runClientSyncVal` (`0` `SYNC-*` hazards), and Lane 4 VVL-free `e2a-live` (`fastFlightAudit` all zeros, `offlineCacheAudit` all zeros including `verticalStrataBreakCount=0`, `rtVoxelCP99Ms <= 1.50 ms` [`1.023 ms`], `exitFlushMs <= 100 ms` [`12.343 ms`], `gcAllocMBps <= 150 MB/s` [`142.02 MB/s`], `vclodWriteAmp <= 3.0` [`1.511`], `voxelcAttributedSpikesOver50Ms == 0`).
  - Captured and exported both standard terrain (`d1_delta_histogram.json`: `l3l4AnisoEligibleRatio = 0.1717 < 0.30`, `projectedStream0QuadSavings = 0.21%`) and Amplified (`d1_delta_histogram_amplified.json`: `l3l4AnisoEligibleRatio = 0.2000 < 0.30`, `STEEP_SLOPE = 3 px` with `0 px` on `L1|L2` & `L2|L3`) histograms confirming `L-3` Phase 0 = `NO-GO`.
  - Final Phase Human E2E Sign-Off checklist ready (high-speed flight, `180°` turnarounds, sprint-FOV tapping, under-roof cave descent, block demolition air-mask check, MP reconnect/`/tp` `1m` disk LRU check, `< 100 ms` exit) and checkpoint `git note` recorded.
