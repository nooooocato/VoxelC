# Implementation Plan: Priority 3.2 — Host CPU/Cache/JVM/I/O Stabilization & Moving-World Streaming Sign-Off

*Baseline: `ec61972b` (`world_streaming_lod_v4_20261203` remains open until Phase 4 consolidated `conductor-review` completes, then `P3` and `P3.2` archive together). Anti-bloat guardrail: zero dead code (`ArchitectureBoundaryGuardTest`), `jscpd < 3%`, and auditable net production LOC vs `ec61972b` (prefer net-negative without fragile line-golfing); every task follows `workflow.md` TDD (failing test first -> minimal passing implementation -> tiered verification) and names the `e2a-live` / host metric it improves without regressing green metrics.*

---

## Phase 0 (`S0`): Bonsai Purge, Data-Plane CI Guard, Dev-Mod Isolation & Moving-World `e2a-live` Baseline `[checkpoint: be1b228]`

*Goal: Strip dead/unwired subsystems (`-700L+`), lock mechanical data-plane reachability in CI, separate `C2ME`/`ScalableLux` from the vanilla baseline, and capture an honest moving-world `e2a-live` + JFR "before" baseline on `ec61972b`.*

- [x] Task: Upgrade `ArchitectureBoundaryGuardTest` with method-level data-plane reachability assertions & remove unwired bonsai (`AsyncTransferUploadDispatcher`, `LiveTransferOps`, dead `16 KB` `volTexels`, zero-filled `ClipmapVolume3DManager` uploads, telescoping `MacroVoxelDownsampler` compat constructors) `cbe4dc9`
  - [x] Write failing L1 `contractTest` assertions in `ArchitectureBoundaryGuardTest` catching ceremonial `new`/`close`-only mounts (`0` production data-plane callers) and asserting `Set 0 [18..19]` binds a `1×1×1` dummy when `uClipmapVolume3D` has `0` active shader readers
  - [x] Physically delete `AsyncTransferUploadDispatcher` / `LiveTransferOps` (`-416L`), enforce `RingStagingBelt` zero-alloc `MemoryUtil.memCopy` + `<= 0.35 ms/f` drain cap, strip `MacroSectionMesher` `int[4096] volTexels` + `ClipmapVolume3DManager` zero-uploads (`-24 MiB` VRAM), delete `MacroVoxelDownsampler` compat constructors, and verify `./gradlew build` + `./gradlew gpuSmoke` green
- [x] Task: Flip `perfCompatMods` (`c2me`, `scalablelux`) to default-OFF opt-in (`-Dvoxelc.perfCompat=true`) and implement moving-world `e2a-live` harness in `tools/E2aLiveCommand.java` + `tools/E2aLiveEvaluator.java` (keeping `ClientCaptureService` focused rather than bloating it) `be1b228`
  - [x] Write failing L0 `fastTest` unit tests for `e2a-live` verdict schema, stale `gitHead != HEAD` / dirty-diff / `!perturbedByVvl` mechanical failure, and threshold evaluators (aligned with `spec.md FR-4` / `tools/E2aLiveEvaluator.java`)
  - [x] Implement `e2a-live` mode (`1440p`, `tickFreeze=false`, `128c` horizon, `30 m/s` flight + `360°` sweep + `Y=400` dive + world exit) + Gradle `perfCompat` toggle (`default OFF`), and capture the initial `ec61972b` baseline `e2a-live` + JFR snapshot (establishing red "before" numbers)
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, `./gradlew gpuSmoke`, Lane-3 `runClientSyncVal` for `RingStagingBelt`/`ClipmapVolume3D` dummy binding, and attach E2A verification git note)

---

## Phase 1 (`S1`): Single-Authority Flat SoA Residency, `37×24×37` L1/L2 Local-Window BFS & Callback Horizon State `[checkpoint: 67773f0]`

*Goal: Eliminate the `33.3 MB` L3 AoS scan, full-`HashMap` eviction sorts, `131,072` BFS queue overflow holes, `synchronized` scheduler full-table scans, `3×3` cliff stalls, and permanent `horizonColumns` holes — driving Render-Thread visibility/scheduling well under `1.0 ms` p99 with zero shader edits.*

- [x] Task: Collapse `ArenaResidentTracker` to flat compacted SoA & replace `VmaRegionArena:508` full-`HashMap` sort with clock-hand eviction `21b11ca`
  - [x] Write failing L0/L2 tests (`fastTest` + `ThreadMXBean` `0 B` steady-state `integrationTest`) covering dense `int[] activeSlots[0..residentCount]` iteration, swap-remove slot stability, and `O(K)` clock-hand eviction over dense `int[] lastUsedFrame`
  - [x] Refactor `ArenaResidentTracker` into contiguous `long[] packedPosLod` + `int[] activeSlots` + `int[] lastUsedFrame` (deleting redundant boxed maps/arrays), migrate `VmaRegionArena` eviction to bounded clock-hand selection, and verify `0 B` hot-path allocation
- [x] Task: Replace `SectionVisibilityTraverser` global hash BFS & `highAltitudeOpenSky` with an overflow-proof `37×24×37` camera-local dense window `b176fb8`
  - [x] Write failing L0 unit tests in `SectionVisibilityTraverserTest` proving: (a) open-sky `Y=240..400` never overflows queue or skips `chebXz <= 18` near terrain, (b) underground `Y=-30` cave occlusion stays active during rapid `90°` turns, and (c) working set stays within `32 KB` visited-face mask + `128 KB` slot window + `128 KB` single-enqueue queue (`0 B` steady-state alloc)
  - [x] Implement the `37×24×37` camera-local window BFS with incremental camera-cell slot refresh, delete `highAltitudeOpenSky` and the `chebXz <= 18` veto, and verify tests green
- [x] Task: Replace `WorldStreamingScheduler` `synchronized` scans with lock-free MPSC dirty rings, fix `ChunkResidencyTable` `3×3` cliff stall, and move `VclodHorizonStreamer.horizonColumns` strictly into GPU upload/drop/evict callbacks `77e277f`
  - [x] Write failing L0 unit tests proving: (a) queued-then-trimmed / stale-dropped / 85%-arena-rejected horizon columns are retried instead of stranded forever, (b) cliff/valley borders do not deadlock on `3×3` neighbor caps, and (c) worker completion/drop never blocks Render Thread on a full-table monitor
  - [x] Implement lock-free MPSC dirty-index handoff in `WorldStreamingScheduler` / `ChunkResidencyTable`, remove the `3×3` neighbor-cap cliff deadlock, and enforce callback-only `horizonColumns` transitions in `VclodHorizonStreamer`
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, live `e2a-live` checking `horizonHoleCount == 0` and overall RT p99 `<= 1.5 ms`, and attach E2A git note; record the `S1` escalation check for GPU `SECTION_CULL` only if Render-Thread visibility sub-stage p99 exceeds `0.5 ms`)

---

## Phase 2 (`S2`): Unified `<= 3`-Core Thread Governor, Light-Only Fast Path, `BlockStateFlagBit` & `LOD 1->2` L1d Fold `[checkpoint: f90319c]`

*Goal: End `6C/12T` CPU saturation (`~34` threads), `9×` geo + `7×` light remesh storms, `11,664` `CHM.get` model scans, and `~656 KB/section` macro heap churn — bringing steady GC allocation `<= 150 MB/s` and unifying `LOD 0..3` optical/material truth.*

- [x] Task: Consolidate VoxelC worker pools into a unified priority executor (`clamp(P_phys - 3, 1, 4)`), wire `VmaRegionArena.updateSectionLighting`, stop `9×` neighbor remesh & move neighbor edits off Render Thread `5cce08b`
  - [x] Write failing L0/L2 tests asserting: (a) CPU-hot VoxelC thread count `<= clamp(P_phys - 3, 1, 4)`, (b) `DIRTY_LIGHT` updates invoke `VmaRegionArena.updateSectionLighting` with `0` `SubchunkExtractor`/`GreedyMesher` geometry calls, (c) chunk load dirties neighbors only when shared-face visibility changes, and (d) near edit (`cheb <= 2`) meshes only the edited section synchronously while enqueueing `<= 26` neighbors to the high-priority worker lane
  - [x] Implement the unified priority executor, wire `updateSectionLighting` into `CowSectionStreamDriver` / `SectionUploadController`, restrict neighbor dirtying to shared-face deltas, and move neighbor edit meshing off the Render Thread
- [x] Task: Bake `CUSTOM_3D_MODEL` & `VOLUMETRIC_HIGH_FILL_CUTOUT` into reload-time `BlockStateFlagBit` and replace `MacroCellAggregator` / `LOD 1+2` double-downsampling with `<= 128 KB` thread-local SoA (`~8 KB` L1d `LOD 1->2` fold) + `.vclod` `LOD 1` / `R_1` optical continuity `ac461ac`
  - [x] Write failing L0/L2 tests verifying: (a) `BlockStateFlagBit` parity against `Custom3DModelCache` & `CutoutSpriteMaskCache` with `0` `CHM` lookups in `MinecraftSubchunkSource.classify()`, (b) `LOD 1 (8³) -> LOD 2 (4³)` `2×2×2` fold preserves `min(topDrop4)` (`0.000m` sea level) & `max(exposedWaterTopSky)` at `0 B` steady-state heap alloc (`ThreadMXBean`), and (c) `.vclod` `LOD 1` pure Stream-0 query + fixed-distance `R_1` water/glass optical transition
  - [x] Bake the two immutable flags into `BlockStateDescriptorBaker`, replace per-section `CellAccum`/`VoteChannel` allocations with thread-local flat SoA + `LOD 1->2` fold in `MacroCellAggregator`/`CowSectionStreamDriver`, and enable `.vclod` `LOD 1` lookup + `R_1` fade decoupling
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, live `e2a-live` + `T0/B1–B3` verifying `GC alloc <= 150 MB/s`, thread census, light fast-path, and optical continuity, and attach E2A git note)

---

## Phase 3 (`S3`): Quiescent-Region `.vclod` v3, Adapter-Edge MC `lz4-java`, Travel Prefetch & `<= 250 ms` Bounded Exit `[checkpoint: 070fadc]`

*Goal: Eliminate worker disk-read stalls, `300–1000×` write amplification, wasted Render-Thread unload captures, and unbounded exit freezes — achieving `<= 3×` write-amp and `<= 250 ms` exit latency without inventing a v4 database.*

- [x] Task: Make worker `findSection` strictly RAM-only, upgrade `VclodAsyncIoWorker` to preemptive 2-deque priority (`LoadDeque > QuiescentFlushDeque`), delete `8 MiB/min` throttle, and move LZ4 compression to `voxelc-adapter` via MC-bundled `at.yawk.lz4:lz4-java:1.10.1` `2de977e`
  - [x] Write failing L0 tests in `VclodRegionDiskCacheTest` proving: (a) `findSection` never triggers disk I/O or waits on `reg.ioMonitor`, (b) queued loads strictly preempt pending flushes, (c) quiescent regions outside `RD + 2` flush once with encode -> intrinsic `CRC32` -> unchanged-skip -> `LZ4Factory.fastestInstance()` using a single reusable buffer, and (d) `VclodCodec` in `voxelc-core` emits raw v3 payloads with zero pure-Java LZ4 byte loops and intact resource-pack hash + scope-safe `purgeStaleOnDiskRegionIfClean`
  - [x] Implement RAM-only `findSection`, 2-deque preemptive `VclodAsyncIoWorker`, quiescent-region `RD + 2` flush trigger, adapter-edge `lz4-java` compression (removing `8 MiB/min` throttle and deleting pure-Java LZ4), and verify tests green
- [x] Task: Add `[RD-2, RD]` travel-ahead prefetch, hard dirty-region cap (`128`), budgeted unload fallback (`<= 0.3 ms/f`), and `<= 250 ms` bounded `close()` exit `78003a0`
  - [x] Write failing L0 tests proving: (a) prefetched regions hit `findSectionInRam` and skip `captureForLod`, (b) fallback `captureForLod` obeys `<= 0.3 ms/f` budget, (c) dirty cache exceeding `128` regions evicts oldest regenerable region instead of growing unboundedly, and (d) `ClientFramePipeline.close()` completes in `<= 250 ms` under a full `128`-region dirty backlog
  - [x] Implement travel-ahead prefetch in `VclodHorizonStreamer`, bounded dirty cap + `<= 250 ms` `close()` timeout in `VclodRegionDiskCache`, and verify tests green
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, live `e2a-live` verifying `.vclod` write-amp `<= 3×`, `exit <= 250 ms`, zero worker disk stalls, and attach E2A git note; record escalation check for `.vclod` v4 only if write-amp `> 3×`)

---

## Phase 4 (`Stage C`): Carried `P3 Task 4.5` 4-Lane Dual-Matrix Sign-Off, Anti-Bloat Audit & Consolidated `conductor-review` `[checkpoint: 66a3f8c]`

*Goal: Close the carried-over `P3 Task 4.5` Go/No-Go gate under real moving-world gameplay across both Vanilla and `perfCompat` columns (Lane-4 VVL-free `e2a-live` for performance + Lanes 1–3 for VVL/VMA/SyncVal/visual correctness), audit net production LOC and `repoAtlas` vs `ec61972b`, complete one consolidated `conductor-review` covering `ec61972b..HEAD`, and archive both `P3` and `P3.2` cleanly.*

- [x] Task: Execute dual-matrix Lane-4 `e2a-live` sign-off (`runClientWithAgent` VVL OFF, `--mode warm`, `3×` consecutive green on Vanilla baseline + green on `-Dvoxelc.perfCompat=true`, verified via `verify-verdict`), Lane-1 `gpuSmoke`, Lane-2 `runClientVvl` `e2a-run` + `T0/B1–B3`, Lane-3 `runClientSyncVal`, `DebugViewMode.GEOMETRY_LOD (id=12)` / `xray` check, 4-bookmark visual check, and anti-bloat + `./gradlew repoAtlas` audit (`ec61972b..HEAD`) `66a3f8c`
  - [x] Verify all `spec.md` `FR-4` acceptance criteria pass across Lane 4 (validity + hard perf/silicon gates in `tools/E2aLiveEvaluator.java`), Lanes 1–3 (`0` visual/temporal/VVL/VMA/SyncVal errors), and codebase hygiene (`0` dead bonsai, `jscpd < 3%`, `repoAtlas` review)
- [x] Task: Present Track E2E Verification Checklist to user (per `workflow.md` Final Phase Step 5) — user confirmed expectations and elected to perform manual review before archival (both `world_streaming_lod_v4_20261203` and `host_perf_and_streaming_stabilization_20261209` marked completed and retained unarchived) `66a3f8c`

## Phase: Review Fixes
- [x] Task: Apply review suggestions (`P3` + `P3.2` consolidated review) `76d91ce`
