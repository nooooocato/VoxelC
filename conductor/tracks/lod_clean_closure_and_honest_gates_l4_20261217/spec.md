# Track L-4 Specification: LOD Clean Closure, Continuity-First Control Plane & Honest Acceptance Gates

- **Track ID**: `lod_clean_closure_and_honest_gates_l4_20261217`
- **Track Type**: `Feature & Architectural Hardening` *(Unified LOD Clean Closure, Carbon `512c`/`1m` Convergence Hardening, Council Wave 0/1 Remediation & Honest One-Shot Acceptance Gate — single unified SSOT, no separate `Track L-1c` needed)*
- **Governing Decisions**: `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261210-02]`, `[DEC-20261217-01]`
- **Baseline Commit**: `HEAD c8a606ed` *(stay on `HEAD` and surgically harden in place — rollback to pre-`L-0` `aef2244b`/`main` is explicitly rejected because it would destroy the 10-module split, magic-last/tail-CRC FFM `.vclod5` `<= 100 ms` exit, runtime `[56:55]` tier isolation, `SectionVisualIR`/`BakeDictionary v3`, clean `CanvasSurface.baseAlbedo`, R1–R4 Epoch-7 visual/water/tint fixes, and `c8a606ed` zero-GC streaming wins).*
- **Scope Boundary & Clean Deferral**:
  - **In Scope**: Full LOD live visual/streaming closure (`L0 -> L1` retention-gated handoff, Option A `fine1m` preservation for thin-shell structures/spyglass, in-place `L1 -> L4` reparenting, 33-ring radial star-burst, `FM-2` closure), all **Carbon Convergence Blueprint** items absorbed directly into Track L-4 (4 hardware budget relaxations + 3 `512c`/`1m` landmine fixes + `ConfigKey.LOD_FINE_1M_DISK_CAP_MIB` + Swarm Anti-Regression Rules), Council Wave 0 (`A1`, `A2`, `A3`, `A4`, `A5-docs`), Council Wave 1 (real-allocator full-Y `-4..19` fuzz & bounded extractions), and One-Shot Honest Acceptance Gate.
  - **Forward Contract (Post-Stage 3 Only — `Track U3.5`)**: Carbon §4 smooth `512c -> 2048c` (`Stream 3`) transition contract (`[384c..512c]` blue-noise dissolve, `[256c..512c]` horizon normal smoothing + shared `voxelcSampleHorizonShadow`, single-pass `HorizonHfCellSummary` in `SectionVisualIR`) is locked in §3 FR-5 strictly for `Track U3.5` after `Stage 3` (NOT implemented inside Track L-4).
  - **Explicitly Deferred (Post-L-4 Follow-Up Track)**: The standalone zero-VoxelC external two-JVM Vanilla-vs-VoxelC Fabric benchmark mod (`A5` Bench) is cleanly deferred to an independent follow-up track immediately after Track L-4 merges to `main`. Track L-4 retains `A5-docs` honest positioning and the reusable `FrameJudge` / raw `frames.csv` + `env.json` contract so the future bench mod benchmarks the locked release JAR once without adding Loom/packaging churn during LOD closure.
  - **Shelved (`NO-GO`)**: `Track L-3` anisotropic column-slabs remain archived/deferred per Phase 0 `NO-GO` (`l3l4AnisoEligibleRatio` `0.1717` terrain / `0.2000` amplified `< 0.30`).

---

## 1. Overview & Root-Cause Diagnosis

### Why `c8a606ed` Still Escaped Live Visual, `512c` Working-Set & Governance Gates
Post-`L-0..L-2` live flight audits, Council review, and Carbon Convergence analysis uncovered five classes of defects that must be closed atomically before unlocking `Track U4`:
1. **Three Live Unbaked-World Visual Regressions**:
   - **Unbaked Sky Rift / Moat**: Aggressive `L0_LIVE` eviction before `L1_2M` readiness (compounded by `1m` LRU quadrant wipes) opened sustained sky moats behind the live frontier during cold RD=16 flight.
   - **Whole-Page Multi-Frame Flash**: When an `L4` parent arrived or split, resident fallback `L1_2M` pages were torn down and re-uploaded out-of-place instead of reparented in-place, producing multi-frame page-sized (`~5–15%` screen area) flashes.
   - **Row-Scan Loading Pattern**: Section/horizon scheduling regressed toward grid/row-scan order instead of camera-centered radial rings.
2. **`512c` Working-Set & `1m` Disk-LRU Landmines (Absorbed Carbon §3)**:
   - **High-Altitude Air-Slice Thrash & COW Clone Storm**: At `512c` across full overworld Y (`minSecY = -4..19`), `~3,217` `LOD 4` pages exceed `VclodSuperNodePageCache.MAX_CACHED_PAGES = 512`; per-frame scans over `12,675` roots (`ny ∈ [-1, 0, +1]`) re-queue empty `ny = +1` sky slices onto async disk I/O with false `pendingWork = true`, while each 513th-page eviction calls `remove(victim)` 64× in a loop on copy-on-write `PrimitiveLongObjectMap` (65 full table reallocations + `Long[]` boxing sorts per page load).
   - **Collateral 63-Chunk Wipe on `1m` Disk LRU Eviction**: `VclodPyramidDiskStore.evictOverflow1mVictims` deletes an entire `8×8` (64-chunk) `LOD 1` quadrant record when `static1mLru` exceeds its `256 MiB` cap without clearing `PyramidPageRecord.persistedLod1QuadrantMask`, wiping 63 innocent `2m` terrain chunks down to `4m` `LOD 2` and causing directory/record split-brain.
   - **`BIOME_PALETTE` Pressure & Derived Single-Palette Waste**: 8 GB `VOXEL_QUADS` (`192 MiB`) and `BIOME_PALETTE` (`65,536` / `64 MiB`) choke under nested-monotone dormant ancestors + `2^n` slab rounding, worsened when `ClipDerivedChildBuilder` allocates palette slots for `<= 1`-entry clipped children.
3. **Control-Plane `FM-2` Split-Brain & Dead Surface Area**:
   - `HorizonArenaPort` did not distinguish capacity failure from null/missing/empty payload outcomes (`UPLOADED | FAILED_CAPACITY | MISSING_LRU | EMPTY_GEOMETRY | EMPTY_SHED`), allowing null payloads to hide a parent and register a ghost child as `ACTIVE`.
   - `PyramidResidencyFuzzTest` suffered an injection tautology (`totalForcedCapacityInjections` / `totalRollbacks` not strictly asserted `> 0`) and `FuzzArenaOracle` COW flag-reset / N+3 double-occupancy blind spots, while ~33 dead 0-caller public methods and 3 orphaned `commitNodeSwap` paths lingered across LOD/arena classes.
4. **Dishonest / Blind Automated Judges**:
   - `E2aLiveEvaluator` / `E2aLiveCommand` subtracted GC pauses from frame times and accepted a `45 FPS` warning-pass fallback; `droppedFrameCount` was ungated; `verify-verdict` did not enforce `--nonce`, clean git tree, `signoffEligible == true`, or raw-CSV recomputation; and `ColdFrontierAndFlightCommand` / `TemporalOscilloscope` / `FrameVramAuditAnalyzer` were blind to sustained sky moats, `>= 2%` screen-area multi-frame page flashes during unfrozen yaw sweeps, and non-radial upload ordering.
5. **Cross-Vendor Subgroup, Packaging & CI Gaps**:
   - `raster_translucent.slang` used unguarded `WaveActiveBallot` across non-Wave32 lanes and `hiz_build_pass_a.slang` used `WaveReadLaneAt(d1, hwLane ^ 8u)` (OOB on SIMD8); `gradlew` lacked executable bit `100755`; `ci.yml` pooled test clones into the `jscpd` gate and lacked `concurrency`, `push: ['**']`, and a `[GATE-EDIT]` guard; `release.yml` was missing; `voxelc-adapter` / `voxelc-texture` bundled x86_64 `natives-macos` alongside `macos-aarch64` Slang natives and omitted JiJ `lz4-java`; `RepoAtlasIndex` matched the first `"percentage"` in `jscpd-report.json`; and docs still cited 8 modules and `"Hybrid Nanite + Larrabee"`.

---

## 2. Protected Foundations & Re-Calibrated Hardware Budgets (Carbon §2)

### Frozen Invariants (DO NOT REGRESS)
- **Frozen Topology & GPU Binary ABI**: Retain 1-Slice Nested Monotone Residency (`DORMANT_HIDDEN` resident parents -> `0 B` coarsening; never revert to mutually exclusive cut-set or revive 4-quadrant super-nodes) and frozen layouts: Infinite Reversed-Z `VisBuffer64`, `8 B QuadData`, `64 B SectionMeta`, `80 B GeneralQuad`, gap-free `Set 0 [0..19]`, `RingStagingBelt` `3×8 MiB`, `N+3` fence-free retirement.
- **Hard Silicon & Latency Floors (Zero Compromise)**: `0 B LocalMem`, `0/0` register spills, `rtVoxelCP99Ms <= 1.50 ms`, raw `1% low >= 60.0 FPS` (host-noise floor `45.0 FPS`, zero GC subtraction), `0` sky/seam holes (`fwdHolePx == 0`), `exitFlushMs <= 100 ms`.
- **Stage-3 Narrow Waist, Sync & 10-Module DAG**: Clean unbaked `CanvasSurface.baseAlbedo` + post-TMU branchless ARGB8 `macroOpticalAux`; declarative `RenderGraphExecutor` + single-SSOT `VulkanSync2` (`0` SyncVal hazards, `0` raw `vkCmdPipelineBarrier*` outside `VulkanSync2`); `:voxelc-schema` never on `-Xbootclasspath/a`; pure-JDK `:voxelc-lod` via `BlockCompressor` SPI (zero Vulkan/MC/LZ4); zero `core -> lod`; `0 B` `voxelc-debug-*` in release `voxelc.jar`.
- **Visual & Storage Foundations**: R1–R4 Epoch-7 visual/water/tint/sky fidelity (`0` untinted leaves/grass), `BSK-on-80B` + 4-shell SWAR canopy, `PalettedSectionFastReader`, `FrameLightLayerCache`, safe FFM `.vclod5` magic-last + tail-CRC (zero `.vclod5` Epoch bump).

### Re-Calibrated Hardware Budgets (4 Carbon Relaxations)
1. **`BLIT_VOXEL` Live VGPR**: Relaxed from `<= 48` to **`<= 60..64` live GP104 VGPR** (aligned with `E2aGateThresholds.MAX_HOT_VGPR = 64`; preserves 50% GP104 occupancy = 32 Warps/SM, `< 0.05 ms` frame delta, while still strictly requiring **`0 B LocalMem` & `0/0` register spills**; `QUAD_SETUP <= 48` VGPR / `<= 3,000` insts, `BLIT_VOXEL <= 3,500` insts / `<= 162` br).
2. **8 GB VRAM Ceiling (`VRAM_8GB_CAP`) & Arena V3 Re-Tiering**: Relaxed from `1.8 GiB` to **`2.45 GiB` (`2,508.8 MiB`)** (`E2aGateThresholds.MAX_VRAM_8GB_MIB = 2508.8`), upgrading `AdaptiveParameterSolver` & `VmaBufferFactory` as follows:

| VRAM Tier | `VOXEL_QUADS` (8 B) | `STATIC_GENERAL_QUAD` (80 B) | `SECTION_META` (64 B) | `LIGHT_GRID` (5,832 B) | `BIOME_PALETTE` (1,024 B) | Arena V3 Total |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `< 4 GiB` / TBDR | `2,097,152` (`16 MiB`) | `524,288` (`40 MiB`) | `16,384` (`1 MiB`) | `4,096` (`22.8 MiB`) | `8,192` (`8 MiB`) | `~100 MiB` |
| `4..6 GiB` Entry | `8,388,608` (`64 MiB`) | `2,097,152` (`160 MiB`) | `65,536` (`4 MiB`) | `8,192` (`45.6 MiB`) | `32,768` (`32 MiB`) | `~318 MiB` |
| **`8 GiB` Baseline (GTX 1070)** | **`50,331,648` (`384 MiB`)** | **`8,388,608` (`640 MiB`)** | **`262,144` (`16 MiB`)** | **`32,768` (`182.25 MiB`)** | **`131,072` (`128 MiB`)** | **`1,362.4 MiB` (`1.33 GiB`)** |
| `>= 12 GiB` High-End | `67,108,864` (`512 MiB`) | `16,777,216` (`1,280 MiB`) | `262,144` (`16 MiB`) | `32,768` (`182.25 MiB`) | `262,144` (`256 MiB`) | `2,258.4 MiB` (`2.21 GiB`) |

   *(8 GB Arena V3 `1,362.4 MiB` + `24 MiB` `ClipmapVolume3D` + future `149.3 MiB` `U3.5` = `1,535.7 MiB`, well within `2,508.8 MiB`.)*
3. **Host RAM Super-Node Cache & `1m` Disk LRU Cap**: Expand `VclodSuperNodePageCache` from `512` to **`4,096` pages** with **`192 MiB` soft cap** (`MAX_CACHED_PREPACKED_BYTES`), and raise default `1m` disk LRU cap from `256 MiB` to **`1024 MiB`** via `ConfigKey.LOD_FINE_1M_DISK_CAP_MIB` (`128..4096 MiB`).
4. **90 m/s Fast-Flight Transient Ring Lag**: Relax `MAX_FAST_FLIGHT_FWD_RING_MIS` from `8` to **`24` in-flight**, while strictly enforcing **`fwdHolePx == 0`** in-flight and **`settledRingMis == 0`** after `250 ms` settle.

---

## 3. Functional Requirements

### FR-1: Continuity-First LOD Runtime Closure *(Option A `fine1m` Locked)*
1. **Continuity-First Retention-Gated `L0 -> L1` Handoff & Option A `fine1m` Preservation**:
   - Retain uploaded `L0_LIVE` GPU sections in VRAM up to the ~75% high-water retention ceiling until their covering `L1_2M` horizon node is resident, while strictly keeping **zero `LevelChunk` Java heap retention** (vanilla chunks unload normally on CPU while GPU `L0_LIVE` holds the bridge).
   - **User Option A Locked**: KEEP `fine1m` active in `LodDesiredField`/`CutSetMaskSolver` for thin-shell structures and spyglass fidelity; resolve dual-tier disk eviction bugs cleanly via in-place `1m -> 2m` folding (FR-4.2) rather than deleting `fine1m`.
2. **Zero-Flash In-Place `L1 -> L4` Reparenting**:
   - When a covering `L4` parent arrives or transitions state, reparent resident fallback `L1_2M` slots in-place via metadata/ownership handoff without evicting-then-reuploading whole pages (`0` multi-frame page flashes).
3. **33-Ring Radial Star-Burst Scheduling**:
   - Restore deterministic camera-centered radial distance-ring scheduling (`33` rings around the camera frustum/horizon) so live and horizon uploads radiate monotonically outward in distance rather than row-scanning.
4. **FM-2 Null-Payload Split-Brain Closure (`A4`)**:
   - Extend `HorizonArenaPort` -> `AdapterHorizonArenaPort` -> `NestedMonotoneResidencyController` with a zero-allocation `byte[] uploadOutcomes` contract (`UPLOADED | FAILED_CAPACITY | MISSING_LRU | EMPTY_GEOMETRY | EMPTY_SHED`) so null/missing/empty payloads never hide a resident parent and register a ghost child as `ACTIVE`.

### FR-2: Council Wave 0 — CI, Packaging, Honest Judges, Cross-Vendor Subgroups, Dead-Code Sweep & Honest Positioning
1. **`A1` CI, Packaging & Hygiene**:
   - Set executable mode `100755` on `gradlew` (`git update-index --chmod=+x gradlew`).
   - Upgrade `.github/workflows/ci.yml`: `push: branches: ['**']` + `pull_request: branches: ['main']`; `concurrency: { group: ci-${{ github.ref }}, cancel-in-progress: true }`; derive module directories from `settings.gradle`; decouple blocking `jscpd` (`--threshold 1.5`) strictly to production sources (`src/main` + `src/client`) + `tools/` while reporting `src/test` + `src/testFixtures` observationally (`|| true`); add lightweight `[GATE-EDIT]` diff-guard rejecting changes to `tools/E2aGateThresholds.java` unless commit/PR includes `[GATE-EDIT]`.
   - Add `.github/workflows/release.yml` (`push: tags: ['v*']`): Ubuntu builds all 3 OS JARs (`-Pvoxelc.targetOs=windows|linux|macos`, artifact names include target OS + tag version) + `voxelc-agent` + `SHA256SUMS.txt`, followed by zero-Loom 3-OS (`windows-latest`, `ubuntu-latest`, `macos-latest`) native `System.load` smoke verification before creating the GitHub Release.
   - Fix Mach-O mismatch in `voxelc-adapter/build.gradle` & `voxelc-texture/build.gradle`: switch `natives-macos` -> `natives-macos-arm64`, fail-clean on `macos-x86_64`, add JiJ `include libs.lz4.java`, and pass `systemProperty 'voxelc.targetOs', targetOs` to `voxelc-adapter` `Test` tasks.
   - Update `ReleaseJarPurityTest`: resolve expected natives from `voxelc.targetOs` (falling back to host `os.name`) and assert `net/jpountz/lz4/LZ4Factory.class` is bundled in JiJ.
   - Fix `tools/RepoAtlasIndex.java` to parse `statistics.total.percentage` from `jscpd-report.json` accurately.
   - Sync stale 8-module references -> 10 modules in `conductor/{tech-stack.md, product.md, product-guidelines.md, release-checklist.md}` and `config/pmd/ci-blocking-ruleset.xml`.
2. **`A2` Honest Live Judges, Fuzz Fixes & New Unbaked Oracles**:
   - **Honest `e2a-live` (`A2-live`)**: Delete ALL GC pause subtraction and the 45-FPS warning pass from `E2aLiveEvaluator` / `E2aLiveCommand`; persist raw `frames.csv` + `env.json`; gate `droppedFrameCount == 0`; implement the Council 3-state verdict (`PASS` raw `1% low >= 60.0 FPS` exit `0`, `INCONCLUSIVE_HOST_NOISE` raw `[45.0, 60.0)` exit `2` blocking Final Sign-Off only, `FAIL` exit `1`); harden `verify-verdict` (`--nonce` required, `dirtyDiffSha == clean`, `signoffEligible == true`, full recomputation from raw `frames.csv`); switch `ClientAutomationController` GC telemetry to STW-only GC MXBean; isolate thresholds in `tools/E2aGateThresholds.java` guarded by CI `[GATE-EDIT]` with Carbon's 4 calibrated hardware constants (`MAX_HOT_VGPR = 64`, `MAX_LOCAL_MEM_BYTES = 0`, `MAX_VRAM_8GB_MIB = 2508.8`, `MAX_FAST_FLIGHT_FWD_RING_MIS = 24` with `fwdHolePx == 0` & `settledRingMis == 0` after `250 ms`, `MIN_RAW_ONE_PERCENT_LOW_FPS = 60.0`, `INCONCLUSIVE_HOST_NOISE_FLOOR_FPS = 45.0`, `MAX_RT_VOXELC_P99_MS = 1.5`, `MAX_EXIT_FLUSH_MS = 100.0`).
   - **New Cold Unbaked Oracles (`A2-live`)**: Add Cold Unbaked RD=16 Backward-Flight + Live Unfrozen Yaw Sweep + Radial-Load Oracle (`--perf-compat`) extending `frame-audit` to detect foreground-cutoff voids and unloaded-column sky moats, detecting `>= 2%` screen-area multi-frame page flashes (depth-drop / patch-luma) without `tickFreeze` or `pending == 0` pre-wait, and asserting radial distance-monotonic upload ordering (Spearman/ring check).
   - **Deterministic Fuzz Fixes & Negative Controls (`A2-fuzz`)**: Fix `PyramidResidencyFuzzTest` injection tautology (`totalForcedCapacityInjections > 0 && totalRollbacks > 0`) and `FuzzArenaOracle` COW flag-reset; add N+3 COW double-occupancy checks to `InMemoryHorizonArenaOracle`; add planted-fault negative-control tests proving a 15×90 ms GPU freeze CSV is rejected, forged/`--quick` verdicts are rejected, and a broken controller is caught by `ResidencyFuzzOracle`.
3. **`A3` Cross-Vendor Subgroup Safety**:
   - Guard `WaveActiveBallot` in `raster_translucent.slang` on `isWave32` with `if (covered) InterlockedOr(g_TransBatchMask[q], 1u << laneId)` fallback.
   - Guard `WaveReadLaneAt(d1, hwLane ^ 8u)` in `hiz_build_pass_a.slang` with `kIsWave32Guaranteed || WaveGetLaneCount() >= 16u` + expanded LDS fallback (`kPassALdsFloats` `32u -> 128u/256u`).
   - In `ShaderStaticMetricsReportTest`, retain PTX/`STRICT_BUDGETS` on `IMR_SSBO_MINMAX`, add SPIR-V-only `18×3` `BackendProfile` compile + subgroup lint, and emit a clear `[CI_STATIC_ONLY]` banner when `ptxas`/`rga` are absent.
4. **`A4` Dead-Code Sweep**:
   - Prune ~33 dead 0-caller public methods and 3 orphaned `commitNodeSwap` paths across `VclodRegionDiskCache` (16), `VmaRegionArena` (8 + 3), `VclodPyramidDiskStore` (5), `ArenaResidentTracker` (1), and `VclodV5Codec` (3 unused records).
5. **`A5-docs` Honest Positioning**:
   - Replace `"Hybrid Nanite + Larrabee"` with `"Dual-Path Compute Software Rasterizer (VisBuffer64 Micro-Quad + 32x32 Tile Binning)"` in `README.md`, `README_zh.md`, `voxelc-adapter/src/main/resources/fabric.mod.json`, and `conductor/product.md`, paired with honest Minecraft 26.3 Renderpearl Vulkan ecosystem positioning.

### FR-3: Council Wave 1 — Real-Allocator Fuzz & Bounded Extractions
1. **Real-Allocator Integration Fuzz (`AdapterPyramidArenaFuzzTest`, `@Tag("integration")`)**:
   - Drive real `VmaRegionArena` + `SizeClassSlabAllocator` across full overworld Y (`-4..19`) and `LOD 1..4` under `FM-2` null-payload storms, `18.6%` fragmentation, `111%` COW double-occupancy pressure, and retention-gated `L0` unloads, asserting zero holes, zero overlap, zero VMA/slab leaks, and bounded rollbacks.
2. **Bounded Structural Extractions** *(obeying the `>= 1,500L` net `<= 0` LOC rule on modified stateful core controllers while keeping `MacroCellAggregator` and `ArenaResidentTracker` unsplit)*:
   - Extract `VclodOctantHydrator` from `VclodV5Codec`.
   - Extract `PipelineTelemetryState`, `WorldStreamingStage1Coordinator`, and `RenderOwnership` from `ClientFramePipeline`.
   - Extract `ArenaPressureEvictionGovernor` from `VmaRegionArena`.
   - Extract `RootHorizonGridScanner` from `CutSetMaskSolver` and `VclodFine1mDowngrader` from `VclodPyramidDiskStore` (per FR-4 below).

### FR-4: `512c` Working-Set & `1m` Disk-LRU Hardening *(Absorbed Carbon §3 — Zero `.vclod5` Epoch Bump)*
1. **Landmine 1 — `512c` Sky-Slice Quiescence, `4,096`-Page Cache & Incremental Root Scan**:
   - Add `volatile int[] nonEmptyNyMaskByLod` on `PyramidPageRecord` (`LOD 2..4`, mapping signed `ny ∈ [-16..+15]` to `1 << (ny + 16)`, initial unknown `0xFFFF_FFFF`), populated with actual non-empty `PageNodeEntry` `ny` bits whenever `VclodPyramidPageFlusher` flushes or `VclodSuperNodePageCache` decodes a page.
   - Short-circuit `VclodPyramidDataSource.hasNonEmptyTerrainInBounds` via `PyramidPageRecord.mightHaveNonEmptyNy(shift, ny)` **before** `isSuperNodePageLoaded` so empty `ny = +1` sky slices return `false` in O(1) with `0` async disk loads and `0` false `pendingWork`.
   - Raise `VclodSuperNodePageCache.MAX_CACHED_PAGES` to **`4,096`** with **`MAX_CACHED_PREPACKED_BYTES = 192 MiB`** soft cap; add `PrimitiveLongObjectMap.removeBatch(long[] keys, int count)` (single table rebuild under lock, eliminating 64× per-eviction COW table-clone storms); replace `Long[]` boxed sorting in `trimIfNeeded` with primitive `long[]` packed `(distance << 32) | index` sorting.
   - Extract `RootHorizonGridScanner` from `CutSetMaskSolver` (net `<= 0` LOC on `CutSetMaskSolver`) to skip per-frame `12,675`-root enumeration when `(camNx, camNz)`, `horizonRadiusChunks`, and `dataRevision` are unchanged and prior frame had no pending root admissions.
   - Add mandatory L0 regression test **`Full512cSkySliceQuiescenceTest`** (`horizonRadiusChunks = 512`, `minSecY = -4, maxSecY = 19`, `3,217` persisted `LOD 4` pages with `ny = 0` non-empty and `ny = +1` empty -> after quiescence, 120 consecutive frames assert `asyncPageLoadRequests == 0`, `superNodeCacheEvictions == 0`, `step.hasPendingWork() == false`).
2. **Landmine 2 — Option A `fine1m` Preservation & In-Place `2m` Fold Downgrade**:
   - Add `ConfigKey.LOD_FINE_1M_DISK_CAP_MIB` (`voxelc-api`, `Kind.INT`, default **`1024`**, min **`128`**, max **`4096`**, `ReloadImpact.POLICY`, `Layers.RUNTIME`) and wire it into `VclodRegionDiskCache`.
   - Extract `VclodFine1mDowngrader` from `VclodPyramidDiskStore` (net `<= 0` LOC on `VclodPyramidDiskStore`): when `static1mLru.drainVictimsOverCap(keepPageKey)` selects an `8×8` quadrant `victimKey`, decode its `PageNodeEntry`/`PageBeacon` lists, fold ONLY `node.fine1m() == true` entries in-place via `VclodV5Codec.foldSingleFine1mPageNodeTo2m(node)`, keep all 63 innocent `2m` terrain chunks intact, re-compress and atomically append a `containsFine1m = false` pure-`2m` record updating `directory` (dead bytes reclaimed at the `35%` compaction threshold). Only if CRC corruption prevents decode, remove via `indexRemoveIfMatch` and clear `PyramidPageRecord.persistedLod1QuadrantMask` via `LongConsumer onQuadrantEvicted`.
   - Add mandatory L0 regression test **`Fine1mLruDowngradePreserves2mTerrainTest`** (write multiple quadrants containing 1 `fine1m` structure + 63 `2m` terrain columns against a small `1m` cap until LRU eviction triggers -> assert `store.hasPage(1, rx, rz) == true`, every node has `fine1m() == false`, `2m` terrain primitive count `> 0`, and 100% parity with `PyramidPageRecord.hasPersistedQuadrant`).
3. **Landmine 3 — 8 GB Arena 2× `VOXEL_QUADS` / `BIOME_PALETTE` & `ClipDerivedChildBuilder` Single-Palette Skip**:
   - Apply §2's 4-tier `AdaptiveParameterSolver` / `VmaBufferFactory` table (`8 GiB`: `VOXEL_QUADS = 50,331,648 / 384 MiB`, `BIOME_PALETTE = 131,072 / 128 MiB`, Arena V3 total `1,362.4 MiB`) and update `AdaptiveParameterSolverTest` + `U2SidecarRetirementContractTest`.
   - Mirror `SectionPayloadPacker`'s single-palette skip inside `ClipDerivedChildBuilder`: when a clipped `DERIVED` child references `<= 1` effective biome palette entry, emit `BIOME_PALETTE_SLOT_NONE` instead of consuming a `BIOME_PALETTE` slot.

### FR-5: Forward Architecture Contract for `Track U3.5` *(Strictly Post-Stage 3 — Carbon §4)*
Tracked here as the locked handoff contract so Track L-4's `60..64` VGPR budget and `SectionVisualIR` pipeline transition cleanly into `Track U3.5` (`384..2048c` `Stream 3` smooth heightfield) after `Stage 3` without rewriting `8 B QuadData` or re-scanning `.mca` files:
1. **`[384c..512c]` Blue-Noise Dissolve Overlap**: Pull `Stream 3` `H0` near clip inward to `384c` (skipping pixels already written to `VisBuffer64` with `0` atomic contention); dissolve non-structure (`!isStructure`) `LOD 4` terrain across `[384c..512c]` using deterministic blue-noise dithering so discarded pixels leave Sky Sentinel `0ULL` for `STREAM3_HORIZON_TRACE` to fill seamlessly.
2. **Horizon Normal Smoothing & Shared Shadow**: In Stage-3's `CanvasSurface` decode tail (`sectionLod >= 3`, `[256c..512c]` natural terrain), blend `CanvasSurface.shadedNormal` toward `2 B uHorizonNormal` by `smoothstep(256c, 448c, d)` (leaving `geoNormal` planar and structure weight `0`), and call the shared `voxelcSampleHorizonShadow(camRelPos, sunDir)` interface across both `LOD 3..4` and `Stream 3`.
3. **Single-Pass Online/Offline Baking (`HorizonHfCellSummary`)**: Never write a second `.mca` NBT heightfield baker; extract `HorizonHfCellSummary` (max surface elevation, smoothed gradient, dominant PBR class, canopy thickness, max emissive, max single-span overhang `carveFloorY / upperThick`) inside `:voxelc-lod`'s existing `SectionVisualIR` -> `CanonicalColumnSectionCarrier` pass to feed both `.vclod5` (`<= 512c`) and `.vchf` (`384..2048c`).

---

## 4. SSOT Honest One-Shot Acceptance Gate

| Verification Tier | Mandatory Pass Criteria (Zero Waivers, Zero GC Subtraction) |
| :--- | :--- |
| **Deterministic `L0`/`L1`/`L2`** | `.\gradlew build --max-workers=2` 100% green: `ConfigTableTest` (`LOD_FINE_1M_DISK_CAP_MIB`), `Full512cSkySliceQuiescenceTest`, `Fine1mLruDowngradePreserves2mTerrainTest`, `AdaptiveParameterSolverTest` (`384 MiB VOXEL_QUADS` + `128 MiB BIOME_PALETTE`), fixed `PyramidResidencyFuzzTest` (`totalForcedCapacityInjections > 0 && totalRollbacks > 0`), new `AdapterPyramidArenaFuzzTest` (real `VmaRegionArena`/`SizeClassSlabAllocator`/full overworld Y `-4..19`/LOD `1..4`/FM-2 18.6% frag & 111% COW/retention-gated L0), `18×3` SPIR-V subgroup lint, `ReleaseJarPurityTest` (all 3 `targetOs` + `LZ4Factory.class`), and planted-fault negative-control tests (15×90 ms freeze CSV rejected, forged/`--quick` verdict rejected, broken controller caught). |
| **Real-GPU `L3` Lane 1 (`gpuSmoke`)** | **`BLIT_VOXEL <= 60..64` live GP104 VGPR** (`MAX_HOT_VGPR = 64`), `QUAD_SETUP <= 48` VGPR, **`0 B` LocalMem**, **`0/0` register spills**, `0` VVL/SyncVal/VMA leaks, 8 GB Arena VRAM `<= 2.45 GiB (2,508.8 MiB)`. |
| **Real-GPU `L3` Lanes 2–3 (`runClientVvl` / `runClientSyncVal`)** | `0` VVL errors, `0` VMA leaks, `0` `SYNC-*` synchronization hazards. |
| **Real-GPU `L3` Lane 4 (`e2a-live` Honest 3-State Gate)** | VVL-free `runClientWithAgent`, **NO GC subtraction**, **NO 45-FPS warning pass**: raw `1% low >= 60.0 FPS` (`PASS`, exit `0`; `[45.0, 60.0)` -> `INCONCLUSIVE_HOST_NOISE`, exit `2` blocking Final Sign-Off only; `< 45.0` or any hard breach -> `FAIL`, exit `1`), raw `spikes > 50 ms == 0`, `rtVoxelCP99Ms <= 1.50 ms`, `droppedFrameCount == 0`, `exitFlushMs <= 100 ms`, `VRAM <= 2,508.8 MiB (2.45 GiB)`, `MAX_FAST_FLIGHT_FWD_RING_MIS <= 24` in-flight (`fwdHolePx == 0` & `settledRingMis == 0` after `250 ms`), `teardownVerified: true`, `verify-verdict --nonce <n>` returns `PASS` with `dirtyDiffSha == clean` & `signoffEligible == true`. |
| **Real-GPU `L3` Cold Unbaked RD=16 & `512c` Quiescence Oracle** | Fresh unbaked coordinates (`--perf-compat`), backward-flight + live unfrozen yaw sweep + radial-load audit + `512c` residency quiescence probe: `0` moat/rift sky pixels, `0` multi-frame page flashes (`>= 2%` screen area depth-drop/patch-luma), radial distance-monotonic upload ordering (Spearman/ring check passes), `512c` quiescent async-load & eviction churn `== 0`. |
| **Real-GPU `L3` Pre-Baked Amplified Vista** | `voxelc_autotest_amplified` 6-bookmark X-ray seam/tint/sky parity + Epoch-7 `.vclod5` audit (`0` untinted leaves/grass, Option A thin-shell `fine1m` fidelity intact). |
| **Clean Packaging, CI & Docs** | `git ls-files -s gradlew` is `100755`; prod+`tools/` `jscpd <= 1.5%` (test observational); `pmdBlocking` green across 10 modules + `tools/`; release `voxelc.jar` verified `0 B` debug + `LZ4Factory.class` + `targetOs` natives for `windows`, `linux`, `macos` (`natives-macos-arm64`); `AGENTS.md`, `workflow.md`, `ACTIVE.md`, `tracks.md`, `README*.md`, `fabric.mod.json`, and `conductor/*.md` synced. |

---

## 5. Kill-Switch / Revisit Triggers

- Any raw Lane-4 `e2a-live` run failing `1% low >= 60`, `spikes > 50 ms == 0`, `droppedFrameCount == 0`, `exitFlushMs <= 100 ms`, or `VRAM <= 2,508.8 MiB` after 2 fix cycles (stop and diagnose root cause or classify honest host noise — never re-introduce GC subtraction or threshold weakening).
- Retention-gated `L0` holding any `LevelChunk` Java heap references, `fine1m` LRU eviction destroying innocent `2m` terrain or splitting `PyramidPageRecord.persistedLod1QuadrantMask`, or `512c` empty `ny = +1` sky slices re-triggering async disk loads / cache evictions after quiescence.
- Any shader or subgroup fallback regression causing `LocalMem > 0 B`, register spills, `BLIT_VOXEL > 64` live GP104 VGPR, or `QUAD_SETUP > 48` live GP104 VGPR on `IMR_SSBO_MINMAX`.
- Unbaked cold RD=16 flight exhibiting any sustained sky moat, `>= 2%` page flash, row-scan regression, `fwdHolePx > 0`, or `settledRingMis > 0` after `250 ms`.
