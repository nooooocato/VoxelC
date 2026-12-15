# Track L-1b Specification: Core Arena Tier Isolation, Adapter Thin Cut-Over & 4-Lane Real-GPU Gate

- **Track ID**: `lod_arena_tier_isolation_and_adapter_wiring_l1b_20261216`
- **Track Type**: `Architecture Refactor` *(`:voxelc-core` Arena/Visibility + `:voxelc-adapter` Wiring & Legacy Deletion)*
- **Governing Decisions**: `[DEC-20261207-01]`, `[DEC-20261210-02]`, `[DEC-20261216-01]`
- **Prerequisite Baseline**:
  - **Phase 1 (Wave 1-C — `:voxelc-core` Only)**: Depends strictly on `L-0` (`lod_module_split_schema_and_lod_l0_20261216`, specifically `C-0` `PackedNodeKey[56:55]` `ResidencyTier` bit constants and `HorizonArenaPort` / `CutSetDelta` contracts). **Runs in parallel** with `T-1`, `L-1a`, and `L-2` with zero overlapping files!
  - **Phases 2–3 (Wave 2-A / 2-B — `:voxelc-adapter` Cut-Over & 4-Lane Real-GPU Gate)**: Integrates `L-1a` (`lod_nested_monotone_control_and_storage_l1a_20261216`) + `L-1b` Phase 1, verified via `T-1` (`lod_e2a_verification_harness_and_oracles_t1_20261216`) live and offline oracles.
  - **Frozen Contracts Preserved**: `VisBuffer64`, `8 B QuadData`, `80 B GeneralQuad`, `Set 0[0..19]`, `STATIC_GENERAL_QUAD = 640 MiB`, `VOXEL_QUADS = 192 MiB`, `RingStagingBelt` `3×8 MiB`, `Local Memory == 0 B`, `0/0` register spills, and `0 B` debug leakage in release `voxelc.jar`.
  - **Swarm Parallel Ownership Boundary (Zero Overlap)**:
    - **Phase 1 Owned Write Paths (Wave 1-C)**: `voxelc-core/src/main/java/dev/voxelc/core/arena/**`, `voxelc-core/src/main/java/dev/voxelc/core/visibility/**`, `voxelc-core/src/test/java/dev/voxelc/core/{arena,visibility}/**` (ZERO `:voxelc-lod`, `:voxelc-adapter`, `tools/**`, `voxelc-debug-*/**`, or Slang shader edits).
    - **Phase 2 Owned Write Paths (Wave 2-A, after `L-1a` + Phase 1)**: `voxelc-adapter/src/client/java/dev/voxelc/adapter/{render,world,lod,storage,baker}/**` + `voxelc-adapter/src/test/**` (plus minimal read-only telemetry adapter updates in `voxelc-debug-fabric` only if referencing retired `RadialHorizonQuadtreeStreamer` accessors).

---

## 1. Overview

### Problem
Even with `L-1a`'s pure-JDK nested monotone control plane and safe storage engine ready, four GPU-arena and adapter-edge architectural defects prevent watertight, leak-free, zero-churn live rendering:
1. **`L1` Contaminating `L0` Arena & Cave-BFS State**: `VmaRegionArena` and `ArenaResidentTracker` key `nodeShift == 0` slots purely by `(sx, sy, sz)` without runtime tier isolation, allowing `L1` horizon slots to collide with `slotWindow`, `mutationDelta`, `evictChunkColumn`, `findSectionSlot`, and eviction callbacks — wiping `L0` cave portal-BFS visibility or triggering false `L0` unloads.
2. **Dormant Nested Parents & Quarantine Staging Overhead**: Under 1-Slice Nested Monotone residency, dormant parents must remain allocated in VRAM without dispatching dead workgroups in `uSectionOrder` or getting swept by 4-frame GPU-occlusion (`GPU_VIS_OCCLUSION_GRACE_FRAMES`) / 180-frame cold eviction (`HOT_SECTION_PROTECTION_FRAMES`). Additionally, unsorted `N+3` quarantine `FLAG_ACTIVE = 0` writes trigger `O(K^2)` `carveOutOverlap` scans in `RingStagingBelt`, and under-roof partial columns leak unhidden `L1` horizon geometry inside `SectionVisibilityTraverser`'s `bfsRadius`.
3. **Ghost Buildings & Split-Brain Legacy Controllers**: Live `L0` air/demolished sections lack an explicit `64b+` per-column empty mask covering both `ALL_VISIBLE` and `NONE_VISIBLE` empty sections across tall worlds, while `RadialHorizonQuadtreeStreamer` (`2,443 L`), `LiveChunkUnloadRescuer` coverage hacks, `fine1m` bitflag spaghetti, and 7 scattered open-loop controllers duplicate and fight over residency decisions.
4. **Unverified Live Gates & Missing `L-3` Data**: Six live E2A gates (`fwdHolePx`, `turnaroundMissingCols`, `fwdRingMis`, `settledRingMis`, `verticalStrataBreak`, `waterElevationStep`) plus `exitFlushMs <= 100 ms`, sprint-FOV churn, and cave-BFS leak probes must be proven green on real GPU hardware (Lanes 1–4), and Amplified D1 `(delta_xz, delta_y)` histograms must be captured to gate `L-3`.

### Target End-State
- **`:voxelc-core`**: Strict runtime `PackedNodeKey[56:55]` `ResidencyTier` isolation (`L0_LIVE`/`L1_1M`/`L1_2M`/`SUPER`), compacted active-only `uSectionOrder` via idempotent `ArenaRegionBuckets` hide/unhide + `mutationVersion` bump, pinned dormant nested parents, under-roof `bfsRadius` `L1` suppression, and ascending-`ownerSlot` sorted `N+3` quarantine writes (`0` `O(K^2)` overlap scans) while preserving `STATIC_GENERAL_QUAD = 640 MiB` and `VOXEL_QUADS = 192 MiB`.
- **`:voxelc-adapter`**: Thin `HorizonArenaPort` cut-over to `L-1a`, explicit `64b+` per-column `l0CpuEmptyMask` (with `minSecY`), `lz4-java` `BlockCompressor` edge injection, and atomic deletion of `RadialHorizonQuadtreeStreamer`, `LiveChunkUnloadRescuer` coverage hacks, `fine1m` bitflag spaghetti, and the 7 scattered open-loop controllers (**Zero Architectural Bonsai**).
- **Real-GPU Proof**: All 4 isolated GPU lanes green, all 6 previously failing gates + new `T-1` probes passing on Lane 4, and Amplified D1 `(delta_xz, delta_y)` histogram exported for `L-3`.

---

## 2. Functional Requirements

### FR-1: Runtime `PackedNodeKey[56:55]` `ResidencyTier` Isolation (`VmaRegionArena`, `ArenaResidentTracker` — Wave 1-C)
- Use `C-0`'s runtime-only 2-bit `PackedNodeKey[56:55]` **`ResidencyTier`** (`L0_LIVE`, `L1_1M`, `L1_2M`, `SUPER`) inside `VmaRegionArena` and `ArenaResidentTracker` so `L0_LIVE` and `L1_1M`/`L1_2M` sections at the same `(sx, sy, sz)` coexist cleanly without key collisions (while `L-1a` guarantees bits `[56:55]` are stripped prior to disk/RAM cache storage).
- **Strict `tier == L0_LIVE` Gating**:
  - `slotWindow` (full rebuild + incremental refresh) and `mutationDelta` ring buffer MUST record and expose strictly **`tier == L0_LIVE`** slots (zero `L1` slots contaminating `SectionVisibilityTraverser`'s `37×24×37` cave-BFS window).
  - `evictChunkColumn(int chunkX, int chunkZ)` MUST evict strictly **`tier == L0_LIVE`** slots (never wiping resident `L1` horizon slots when Vanilla unloads a live chunk).
  - `findSectionSlot(int sx, int sy, int sz)` MUST return strictly **`tier == L0_LIVE`** (exposing explicit tier/node-key lookup `findNodeSlot(long tieredNodeKey)` for horizon control).
  - `DetailedEvictionListener` / `L0` residency eviction callbacks MUST fire strictly for **`tier == L0_LIVE`** (horizon evictions route through explicit horizon handles without perturbing `WorldSectionResidencyTable` / `CowSectionStreamDriver`).
- **Frozen VRAM Budgets**: Keep **`STATIC_GENERAL_QUAD = 640 MiB`** and **`VOXEL_QUADS = 192 MiB`** strictly intact (`1,843.2 MiB` VRAM ceiling and `U3.5 >= 149.3 MiB` reserve untouched).
- **Stateful-Controller Pre-Extraction**: Because `VmaRegionArena` (`~2,151 L`) and `ArenaResidentTracker` (`~1,423 L`) exceed `1,000 L`, extract pure stateless helpers (e.g., tier-key filter / quarantine batch sorter) before adding new control branches.

### FR-2: Active-Only `uSectionOrder`, Dormant Parent Pinning, Under-Roof Suppression & Sorted Quarantine (`ArenaRegionBuckets`, `SectionVisibilityTraverser`, `ArenaSectionPoolWriter` — Wave 1-C)
- **Idempotent Hide/Unhide & Active-Only `uSectionOrder`**:
  - Add idempotent `hideSlot(int slot)` / `unhideSlot(int slot)` operations on `ArenaRegionBuckets` (coordinated via `VmaRegionArena` / `ArenaResidentTracker`) that detach/re-attach dormant nested parent slots from active traversal buckets without freeing their VRAM slabs.
  - Every state-changing hide/unhide MUST increment **`mutationVersion`** so `VanillaVisibilityBridge` detects the change (`lastCleanArenaVersion != arenaVer`) and re-uploads a strictly compacted active-only **`uSectionOrder`** (`0` dead GPU workgroups dispatched for hidden dormant parents).
  - Repeated hide on an already-hidden slot (or unhide on an active slot) MUST be a strict no-op (`0` spurious `mutationVersion` bumps).
- **Dormant Nested Parent Pinning**:
  - Pin dormant (hidden) nested parent slots in `ArenaResidentTracker` so both 4-frame GPU-occlusion eviction (`GPU_VIS_OCCLUSION_GRACE_FRAMES = 4`) and 180-frame cold-idle eviction (`HOT_SECTION_PROTECTION_FRAMES = 180`) strictly skip them, guaranteeing `0 B` allocation when children coarsen back to their parent.
- **Under-Roof Cave-BFS `L1` Suppression (`SectionVisibilityTraverser`)**:
  - When `cameraUnderSolidRoof == true`, suppress unhidden `L1` slots whose horizontal bounds intersect the active under-roof **`bfsRadius`** (`<= MAX_UNDER_ROOF_BFS_RADIUS`), preventing partial live columns from leaking `L1` surface/sky geometry into subterranean caves.
- **Ascending-`ownerSlot` Sorted `N+3` Quarantine Writes (`VmaRegionArena` + `ArenaSectionPoolWriter` + `RingStagingBelt`)**:
  - Collect `N+3` quarantine / retirement `SectionMeta` `FLAG_ACTIVE = 0` writes per batch, sort them in **ascending `ownerSlot` order** before staging via `ArenaSectionPoolWriter` into `RingStagingBelt`, allowing linear coalescing and eliminating `RingStagingBelt`'s `O(K^2)` `carveOutOverlap` scans during burst retirements/coarsening.

### FR-3: `:voxelc-adapter` Thin Cut-Over, `64b+` `l0CpuEmptyMask` & LZ4 Edge Injection (Wave 2-A)
- **Thin `HorizonArenaPort` Integration**:
  - Wire `L-1a`'s `PyramidResidencyCache`, `CutSetMaskSolver`, and `LodDesiredField` into `SectionResidencyCoordinator` and `ClientFramePipeline` via a thin `:voxelc-adapter` `HorizonArenaPort` implementation translating `CutSetDelta` into `VmaRegionArena` uploads, idempotent hide/unhide, and `N+3` retirements.
  - Preserve `StreamingFreezeState`, `RenderDebugFilter`, and `D1` live inspection hooks by routing read-only telemetry snapshots directly to `PyramidResidencyCache`.
- **Explicit `64b+` Per-Column `l0CpuEmptyMask` (with `minSecY`)**:
  - Maintain an explicit `64b+` per-column `l0CpuEmptyMask` (e.g., `long` fast path + overflow word(s) anchored at `minSecY` for modded/tall worlds `> 64` sections) tracking authoritative empty `L0` sections:
    - Seeded on `lightReady` chunk load (`CowSectionStreamDriver.isColumnLightReady`);
    - Updated on every 0-quad section compile or block demolition for **both `ALL_VISIBLE` and `NONE_VISIBLE`** empty sections;
    - Queried by `PyramidResidencyCache` / `CutSetMaskSolver` so mined/demolished air immediately suppresses underlying `L1` proxies (`0` ghost buildings on mined air).
- **LZ4 `BlockCompressor` Edge Injection**:
  - Provide the classpath `at.yawk.lz4:lz4-java` (`LZ4Factory.fastestInstance()`) implementation of `C-0`'s `BlockCompressor` SPI at the `:voxelc-adapter` (and child-JVM baker launcher) boundary, injecting it into `:voxelc-lod` storage components so `:voxelc-lod` remains 100% LZ4-free.

### FR-4: Atomic Legacy Deletion — Zero Architectural Bonsai (Wave 2-A)
- In the **same atomic task** that cuts over to `L-1a`, verify production callers and delete:
  1. **`RadialHorizonQuadtreeStreamer`** (`voxelc-adapter/src/client/java/dev/voxelc/adapter/lod/RadialHorizonQuadtreeStreamer.java`) and its obsolete helpers (`QuadtreeSectionPayloadBuilder`, `LongTileNodeMap`, `LongCoordSet`) plus dead `:voxelc-lod` legacy cut-set classes (`QuadtreeCutSetSolver`, `QuadtreeTileNode`) once zero production callers remain.
  2. **`LiveChunkUnloadRescuer`** coverage-rescue hacks (`voxelc-adapter/src/client/java/dev/voxelc/adapter/world/LiveChunkUnloadRescuer.java`) superseded by `L-1a`'s column-atomic archival and bounded `1m` disk LRU.
  3. **`fine1m` bitflag spaghetti** (`fine1mVoxelQuadPaused`, `ThinShellStructureDetector` pause-ratio glue, ad-hoc `fine1m` bypass flags) superseded by unified `L0 > L1f(1m) > L1(2m)` residency ownership.
  4. **The 7 scattered open-loop controllers / shims** collapsed into `L-1a`'s single closed-loop nested monotone + dual-watermark control plane:
     - (1) `RadialHorizonQuadtreeStreamer` (Phase A/B/C open-loop radial thresholds & `fine1m` pause),
     - (2) `QuadtreeCutSetSolver` (mutually-exclusive swap/2:1 cut-set heuristics),
     - (3) `LiveChunkUnloadRescuer` (budget-hacked unload coverage rescuer),
     - (4) `ClipmapLodManager` (legacy cylindrical open-loop ring radii split from `LodDesiredField`),
     - (5) `FocalZoomConeScheduler` (standalone Spyglass cone/slot controller absorbed into `LodDesiredField`),
     - (6) `AdaptiveStreamingBudgetController` (open-loop horizon-swap & unload-rescue heuristic controller replaced by `P_admit`/`P_evict` + `headroom / T_compile`),
     - (7) `SectionUploadController` / `VmaArenaCoarsenPolicy` ad-hoc open-loop staging/coarsen-reserve watermark shims (retaining only the thin mechanical GPU upload pipe governed by `L-1a`'s unified budget).

### FR-5: 4-Lane Real-GPU E2A Verification & Amplified D1 `(delta_xz, delta_y)` Capture (Wave 2-B)
- Execute the full 4-Lane physically isolated real-GPU verification suite (`T-1` oracles + `VoxelCDebugCli`) clearing all 6 previously failing gates, the new sprint-FOV and cave-BFS probes, and `exitFlushMs <= 100 ms`.
- Run `T-1`'s `vclod-inspect` `(delta_xz, delta_y)` histogram export on an Amplified world capture and archive the Go/No-Go report artifact as the mandatory entry input for data-gated `L-3`.

---

## 3. Non-Functional Invariants & SSOT Numeric Budgets

| Invariant / Gate | SSOT Threshold / Contract |
| :--- | :--- |
| **VRAM Pool Budgets (Frozen)** | `STATIC_GENERAL_QUAD = 640 MiB`, `VOXEL_QUADS = 192 MiB`, total VRAM `<= 1,843.2 MiB`, `U3.5 >= 149.3 MiB` reserve intact. |
| **Shader & ABI Freeze** | `0` Slang changes required; `gpuSmoke` `LocalMem == 0 B`, `0/0` register spills, `ShaderStructLayoutParityTest` 100% green. |
| **Active-Only `uSectionOrder`** | `0` hidden/dormant parent slots emitted into `uSectionOrder` (`0` dead GPU workgroups); idempotent hide/unhide bumps `mutationVersion` iff state actually changes. |
| **Quarantine Staging Complexity** | Ascending-`ownerSlot` sorted `FLAG_ACTIVE = 0` writes trigger **`0`** `RingStagingBelt` `carveOutOverlap` splits/scans on linear batch retirements. |
| **Release Hygiene (`voxelc.jar`)** | Strictly **`0 B`** of `voxelc-debug-*` classes; zero `core -> lod` imports (`ArchitectureBoundaryGuardTest`). |
| **Lane 1–3 Correctness** | `gpuSmoke` `0` VVL/SyncVal/VMA leaks; `runClientVvl` + `e2a-run` `0` VVL/VMA; `runClientSyncVal` `0` `SYNC-*` hazards. |
| **Lane 4 Visual & Streaming Gates (1440p RD12 `128c`/`256c`)** | `fwdHolePx == 0`, `turnaroundMissingCols == 0`, `fwdRingMis == 0`, `settledRingMis == 0`, `verticalStrataBreak == 0`, `waterElevationStep == 0`, `exitFlushMs <= 100 ms`, `0` sprint-FOV ring-tile churn (`70° <-> 80.5°`), `0` under-roof cave-BFS `L1` leaks. |
| **Lane 4 Host-RT Perf Gate** | VVL-free `runClientWithAgent` `e2a-live`: `rtVoxelCP99Ms <= 1.50 ms` (`!perturbedByVvl`, `gitHead == HEAD`, `teardownVerified: true`). |
| **Code & Architecture Hygiene** | `pmdBlocking` green across all 10 modules, 10-module `npx jscpd < 3%`, `RadialHorizonQuadtreeStreamer` & 7 legacy open-loop controllers deleted with `0` dead shims left behind. |

---

## 4. Proportionate Acceptance Criteria (`L0`–`L3`)

- **L0 (`fastTest`)**:
  - `:voxelc-core:fastTest`: runtime `PackedNodeKey[56:55]` `ResidencyTier` isolation (`slotWindow`, `mutationDelta`, `evictChunkColumn`, `findSectionSlot`, eviction callbacks strictly `L0_LIVE`-only); idempotent `ArenaRegionBuckets` hide/unhide + `mutationVersion` bump + active-only traversal; dormant parent pinning against 4f/180f eviction; under-roof `bfsRadius` `L1` suppression in `SectionVisibilityTraverser`; ascending-`ownerSlot` sorted quarantine `FLAG_ACTIVE = 0` writes producing `0` `RingStagingBelt` overlap scans.
  - `:voxelc-adapter:fastTest`: `64b+` per-column `l0CpuEmptyMask` (including `> 64`-section tall worlds, `lightReady` seeding, 0-quad `ALL_VISIBLE` & `NONE_VISIBLE` demolition clearing ghost `L1`); `HorizonArenaPort` delta wiring; `lz4-java` `BlockCompressor` round-trip.
- **L1 (`contractTest`)**: `ArchitectureBoundaryGuardTest` (10-module boundaries, zero `core -> lod`, `0 B` debug in release JAR), `IntraModulePackageCycleGuardTest`, `ShaderStructLayoutParityTest`, `ShaderStaticMetricsReportTest`.
- **L1.5 (`./gradlew replayTrace`)**: Headless `.vctrace` streaming/arena replay confirming `0` OOM, `0` `O(K^2)` staging regression, and `0` dormant-parent eviction leaks.
- **L2 (`./gradlew integrationTest` + `build` + 10-module `npx jscpd < 3%`)**: `ThreadMXBean` `0 B` hot-path allocation audits, `DebugAllocator` zero-leak checks, `pmdBlocking`, `repoAtlas`, and Tier-1 `coverageReport`.
- **L3 (4-Lane Physically Isolated Real-GPU Gate, Sequential)**:
  - **Lane 1 (`.\gradlew gpuSmoke`)**: `0` VVL/SyncVal errors, `0` VMA leaks, `0/0` spills, `0 B` LocalMem.
  - **Lane 2 (`runClientVvl` + `e2a-run` / `liveGpuCheck`)**: `0` VVL/VMA, watertight seam & frozen close-up checks green, under-roof cave-BFS leak probe (`0` leaks), sprint-FOV churn probe (`0` churn).
  - **Lane 3 (`.\gradlew :voxelc-adapter:runClientSyncVal`)**: `0` `SYNC-*` hazards.
  - **Lane 4 (`java tools/VoxelCDebugCli.java e2a-live` + `verify-verdict`)**: All 6 previously failing gates cleared (`fwdHolePx==0`, `turnaroundMissingCols==0`, `fwdRingMis==0`, `settledRingMis==0`, `verticalStrataBreak==0`, `waterElevationStep==0`), `exitFlushMs <= 100 ms`, `rtVoxelCP99Ms <= 1.50 ms`, plus Amplified D1 `(delta_xz, delta_y)` histogram exported for `L-3`.
- **Final Human E2E Sign-Off**: Interactive flight (`40+ m/s`), `180°` sharp turnarounds, sprint-tapping (`70° <-> 80.5°`), cave descent under solid roof, building demolition to air (`0` ghost buildings), MP reconnect/`/tp` `1m` static `L1` cache retention, and clean `< 100 ms` world exit.

---

## 5. Kill-Switch & Out of Scope (Strictly Deferred)

- **Kill-Switch (Stop & Re-Evaluate Immediately If)**:
  1. Lane-4 1440p RD12 `128c` fails `fwdHolePx == 0`, `turnaroundMissingCols == 0`, `exitFlushMs <= 100 ms`, or `rtVoxelCP99Ms <= 1.50 ms` after **2** distinct fix cycles.
  2. Any `VVL`, `SyncVal`, or `VMA` residual error appears in Lanes 1–3 or `STATIC_GENERAL_QUAD` / `VOXEL_QUADS` overflows `640 MiB` / `192 MiB` under standard `256c` flight.
  3. Under-roof cave-BFS `L1` suppression or `l0CpuEmptyMask` leaves visible surface holes or subterranean leaks.
- **Out of Scope (Strictly Forbidden in `L-1b`)**:
  - Zero edits to `:voxelc-lod/control`, `:voxelc-lod/storage`, or `:voxelc-lod/rollup` core algorithms during Phase 1 (owned by `L-1a`).
  - Zero `SectionVisualIR` / `BakeDictionary v3` / `D0..D7` decoration or `CanvasSurface.baseAlbedo` / `macroOpticalAux` shader edits (owned by `L-2`).
  - Zero anisotropic `G2..G5` mesher, outer-rim closure, or `VOXEL_QUADS 192 -> 256 MiB` expansion (strictly data-gated inside `L-3` on `L-1b`'s captured Amplified D1 `(delta_xz, delta_y)` histogram).
