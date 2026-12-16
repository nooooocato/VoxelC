# Track L-4 Specification: LOD Clean Closure, Continuity-First Control Plane & Honest Acceptance Gates

- **Track ID**: `lod_clean_closure_and_honest_gates_l4_20261217`
- **Track Type**: `Feature & Architectural Hardening` *(LOD Clean Closure, Council Wave 0/1 Remediation & Honest One-Shot Acceptance Gate)*
- **Governing Decisions**: `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261210-02]`, `[DEC-20261217-01]`
- **Baseline Commit**: `HEAD c8a606ed` *(stay on `HEAD` and surgically simplify in place — rollback to pre-`L-0` `aef2244b`/`main` is explicitly rejected because it would destroy the 10-module split, magic-last/tail-CRC FFM `.vclod5` `<= 100 ms` exit, runtime `[56:55]` tier isolation, `SectionVisualIR`/`BakeDictionary v3`, clean `CanvasSurface.baseAlbedo`, R1–R4 Epoch-7 visual/water/tint fixes, and `c8a606ed` zero-GC streaming wins).*
- **Scope Boundary & Clean Deferral**:
  - **In Scope**: Full LOD live visual/streaming closure (`L0 -> L1` retention-gated handoff, in-place `L1 -> L4` reparenting, 33-ring radial star-burst, `FM-2` closure), Council Wave 0 (`A1`, `A2`, `A3`, `A4`, `A5-docs`), Council Wave 1 (real-allocator fuzz & 3 bounded extractions), and One-Shot Honest Acceptance Gate.
  - **Explicitly Deferred (Post-L-4 Follow-Up Track)**: The standalone zero-VoxelC external two-JVM Vanilla-vs-VoxelC Fabric benchmark mod (`A5` Bench) is cleanly deferred to an independent follow-up track immediately after Track L-4 merges to `main`. Track L-4 retains `A5-docs` honest positioning and the reusable `FrameJudge` / raw `frames.csv` + `env.json` contract so the future bench mod benchmarks the locked release JAR once without adding Loom/packaging churn during LOD closure.
  - **Shelved (`NO-GO`)**: `Track L-3` anisotropic column-slabs remain archived/deferred per Phase 0 `NO-GO` (`l3l4AnisoEligibleRatio` `0.1717` terrain / `0.2000` amplified `< 0.30`).

---

## 1. Overview & Root-Cause Diagnosis

### Why `c8a606ed` Still Escaped Live Visual & Governance Gates
Post-`L-0..L-2` live flight audits and Council review uncovered four classes of defects that must be closed atomically before unlocking `Track U4`:
1. **Three Live Unbaked-World Visual Regressions**:
   - **Unbaked Sky Rift / Moat**: Aggressive `L0_LIVE` eviction before `L1_2M` readiness (compounded by ephemeral `ClipDerivedChild` / `fine1m` dual-tier races) opened sustained sky moats behind the live frontier during cold RD=16 flight.
   - **Whole-Page Multi-Frame Flash**: When an `L4` parent arrived or split, resident fallback `L1_2M` pages were torn down and re-uploaded out-of-place instead of reparented in-place, producing multi-frame page-sized (`~5–15%` screen area) flashes.
   - **Row-Scan Loading Pattern**: Section/horizon scheduling regressed toward grid/row-scan order instead of camera-centered radial rings.
2. **Control-Plane `FM-2` Split-Brain & Dead Surface Area**:
   - `HorizonArenaPort` did not distinguish capacity failure from null/missing/empty payload outcomes (`UPLOADED | FAILED_CAPACITY | MISSING_LRU | EMPTY_GEOMETRY | EMPTY_SHED`), allowing null payloads to hide a parent and register a ghost child as `ACTIVE`.
   - `PyramidResidencyFuzzTest` suffered an injection tautology (`totalForcedCapacityInjections` / `totalRollbacks` not strictly asserted `> 0`) and `FuzzArenaOracle` COW flag-reset / N+3 double-occupancy blind spots, while ~33 dead 0-caller public methods and 3 orphaned `commitNodeSwap` paths lingered across LOD/arena classes.
3. **Dishonest / Blind Automated Judges**:
   - `E2aLiveEvaluator` / `E2aLiveCommand` subtracted GC pauses from frame times and accepted a `45 FPS` warning-pass fallback; `droppedFrameCount` was ungated; `verify-verdict` did not enforce `--nonce`, clean git tree, `signoffEligible == true`, or raw-CSV recomputation; and `ColdFrontierAndFlightCommand` / `TemporalOscilloscope` / `FrameVramAuditAnalyzer` were blind to sustained sky moats, `>= 2%` screen-area multi-frame page flashes during unfrozen yaw sweeps, and non-radial upload ordering.
4. **Cross-Vendor Subgroup, Packaging & CI Gaps**:
   - `raster_translucent.slang` used unguarded `WaveActiveBallot` across non-Wave32 lanes and `hiz_build_pass_a.slang` used `WaveReadLaneAt(d1, hwLane ^ 8u)` (OOB on SIMD8); `gradlew` lacked executable bit `100755`; `ci.yml` pooled test clones into the `jscpd` gate and lacked `concurrency`, `push: ['**']`, and a `[GATE-EDIT]` guard; `release.yml` was missing; `voxelc-adapter` / `voxelc-texture` bundled x86_64 `natives-macos` alongside `macos-aarch64` Slang natives and omitted JiJ `lz4-java`; `RepoAtlasIndex` matched the first `"percentage"` in `jscpd-report.json`; and docs still cited 8 modules and `"Hybrid Nanite + Larrabee"`.

---

## 2. Protected Pre-LOD Foundations (DO NOT REGRESS)

Every change in Track L-4 MUST strictly preserve:
- **GPU Binary ABI & Arena Pools**: Infinite Reversed-Z `VisBuffer64`, `8 B QuadData`, `64 B SectionMeta`, `80 B GeneralQuad`, gap-free `Set 0 [0..19]`, `STATIC_GENERAL_QUAD = 640 MiB`, `VOXEL_QUADS = 192 MiB`, `RingStagingBelt` `3×8 MiB`, `N+3` fence-free retirement.
- **Stage-3 Narrow Waist & Silicon Ceilings**: Clean unbaked `CanvasSurface.baseAlbedo` + post-TMU branchless ARGB8 `macroOpticalAux`, `0 B LocalMem`, `0/0` register spills, `BLIT_VOXEL <= 48` live GP104 VGPR / `<= 3,500` insts / `<= 162` br, `QUAD_SETUP <= 48` VGPR / `<= 3,000` insts.
- **Sync & Pipeline**: Declarative `RenderGraphExecutor` + single-SSOT `VulkanSync2` (`0` SyncVal hazards, `0` raw `vkCmdPipelineBarrier*` outside `VulkanSync2`).
- **10-Module Acyclic DAG & Release Purity**: `:voxelc-schema` never on `-Xbootclasspath/a`; pure-JDK `:voxelc-lod` via `BlockCompressor` SPI (zero Vulkan/MC/LZ4); zero `core -> lod`; `0 B` `voxelc-debug-*` in release `voxelc.jar`.
- **Visual & Perf Foundations**: R1–R4 Epoch-7 visual/water/tint/sky fidelity (`0` untinted leaves/grass), `BSK-on-80B` + 4-shell SWAR canopy, `PalettedSectionFastReader`, `FrameLightLayerCache`, safe FFM `.vclod5` magic-last + tail-CRC, `<= 100 ms` exit flush.

---

## 3. Functional Requirements

### FR-1: Continuity-First LOD Runtime Closure
1. **Continuity-First Retention-Gated `L0 -> L1` Handoff**:
   - Retain uploaded `L0_LIVE` GPU sections in VRAM up to the ~75% high-water retention ceiling until their covering `L1_2M` horizon node is resident, while strictly keeping **zero `LevelChunk` Java heap retention** (vanilla chunks unload normally on CPU while GPU `L0_LIVE` holds the bridge).
   - Simplify/collapse redundant ephemeral `ClipDerivedChild` (`DERIVED` synthesis) and `fine1m` dual-tier contention races wherever retention-gated `L0` + clean `L1_2M` eliminates the need.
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
   - **Honest `e2a-live` (`A2-live`)**: Delete ALL GC pause subtraction and the 45-FPS warning pass from `E2aLiveEvaluator` / `E2aLiveCommand`; persist raw `frames.csv` + `env.json`; gate `droppedFrameCount == 0`; implement 3-state verdict (`PASS` exit `0`, `INCONCLUSIVE_HOST_NOISE` exit `2` blocking Final Sign-Off only, `FAIL` exit `1`); harden `verify-verdict` (`--nonce` required, `dirtyDiffSha == clean`, `signoffEligible == true`, full recomputation from raw `frames.csv`); switch `ClientAutomationController` GC telemetry to STW-only GC MXBean; isolate thresholds in `tools/E2aGateThresholds.java` guarded by CI `[GATE-EDIT]`.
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

### FR-3: Council Wave 1 — Real-Allocator Fuzz & 3 Bounded Extractions
1. **Real-Allocator Integration Fuzz (`AdapterPyramidArenaFuzzTest`, `@Tag("integration")`)**:
   - Drive real `VmaRegionArena` + `SizeClassSlabAllocator` across multi-Y `-2..12` and `LOD 1..4` under `FM-2` null-payload storms, `18.6%` fragmentation, `111%` COW double-occupancy pressure, and retention-gated `L0` unloads, asserting zero holes, zero overlap, zero VMA/slab leaks, and bounded rollbacks.
2. **Three Bounded Structural Extractions** *(keeping `CutSetMaskSolver`, `MacroCellAggregator`, `ArenaResidentTracker`, and `VclodPyramidDiskStore` explicitly unsplit per Council ruling)*:
   - Extract `VclodOctantHydrator` from `VclodV5Codec`.
   - Extract `PipelineTelemetryState`, `WorldStreamingStage1Coordinator`, and `RenderOwnership` from `ClientFramePipeline`.
   - Extract `ArenaPressureEvictionGovernor` from `VmaRegionArena`.

---

## 4. SSOT Honest One-Shot Acceptance Gate

| Verification Tier | Mandatory Pass Criteria (Zero Waivers, Zero GC Subtraction) |
| :--- | :--- |
| **Deterministic `L0`/`L1`/`L2`** | `.\gradlew build --max-workers=2` 100% green: fixed `PyramidResidencyFuzzTest` (`totalForcedCapacityInjections > 0 && totalRollbacks > 0`), new `AdapterPyramidArenaFuzzTest` (real `VmaRegionArena`/`SizeClassSlabAllocator`/multi-Y `-2..12`/LOD `1..4`/FM-2 18.6% frag & 111% COW/retention-gated L0), `18×3` SPIR-V subgroup lint, `ReleaseJarPurityTest` (all 3 `targetOs` + `LZ4Factory.class`), and planted-fault negative-control tests (15×90 ms freeze CSV rejected, forged/`--quick` verdict rejected, broken controller caught). |
| **Real-GPU `L3` Lane 1 (`gpuSmoke`)** | `<= 48` live GP104 VGPR on `BLIT_VOXEL` / `QUAD_SETUP`, `0 B` LocalMem, `0/0` register spills, `0` VVL/SyncVal/VMA leaks. |
| **Real-GPU `L3` Lanes 2–3 (`runClientVvl` / `runClientSyncVal`)** | `0` VVL errors, `0` VMA leaks, `0` `SYNC-*` synchronization hazards. |
| **Real-GPU `L3` Lane 4 (`e2a-live` Honest Gate)** | VVL-free `runClientWithAgent`, **NO GC subtraction**, **NO 45-FPS warning pass**: raw `1% low >= 60.0 FPS`, raw `spikes > 50 ms == 0`, `rtVoxelCP99Ms <= 1.50 ms`, `droppedFrameCount == 0`, `exitFlushMs <= 100 ms`, `teardownVerified: true`, `verify-verdict --nonce <n>` returns `PASS` with `dirtyDiffSha == clean` & `signoffEligible == true`. |
| **Real-GPU `L3` Cold Unbaked RD=16 Oracle** | Fresh unbaked coordinates (`--perf-compat`), backward-flight + live unfrozen yaw sweep + radial-load audit: `0` moat/rift sky pixels, `0` multi-frame page flashes (`>= 2%` screen area depth-drop/patch-luma), radial distance-monotonic upload ordering (Spearman/ring check passes). |
| **Real-GPU `L3` Pre-Baked Amplified Vista** | `voxelc_autotest_amplified` 6-bookmark X-ray seam/tint/sky parity + Epoch-7 `.vclod5` audit (`0` untinted leaves/grass). |
| **Clean Packaging, CI & Docs** | `git ls-files -s gradlew` is `100755`; prod+`tools/` `jscpd <= 1.5%` (test observational); `pmdBlocking` green across 10 modules + `tools/`; release `voxelc.jar` verified `0 B` debug + `LZ4Factory.class` + `targetOs` natives for `windows`, `linux`, `macos` (`natives-macos-arm64`); `ACTIVE.md`, `tracks.md`, `README*.md`, `fabric.mod.json`, and `conductor/*.md` synced. |

---

## 5. Kill-Switch / Revisit Triggers

- Any raw Lane-4 `e2a-live` run failing `1% low >= 60`, `spikes > 50 ms == 0`, `droppedFrameCount == 0`, or `exitFlushMs <= 100 ms` after 2 fix cycles (stop and diagnose root cause or classify honest host noise — never re-introduce GC subtraction or threshold weakening).
- Retention-gated `L0` holding any `LevelChunk` Java heap references or breaching `VOXEL_QUADS` / `STATIC_GENERAL_QUAD` VRAM ceilings.
- Subgroup fallback regressions causing `LocalMem > 0 B`, register spills, or `> 48` live GP104 VGPR on `IMR_SSBO_MINMAX`.
- Unbaked cold RD=16 flight exhibiting any sustained sky moat, `>= 2%` page flash, or row-scan regression.
