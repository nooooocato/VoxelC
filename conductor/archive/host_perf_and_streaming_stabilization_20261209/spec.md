# Specification: Priority 3.2 — Host CPU/Cache/JVM/I/O Stabilization & Moving-World Streaming Sign-Off

**Track ID:** `host_perf_and_streaming_stabilization_20261209`  
**Track Type:** Host Performance Refactor & Streaming Stabilization (`refactor`)  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261208-03]`, `[DEC-20261209-01]` in [ACTIVE.md](../../decisions/ACTIVE.md) and `§1.5` / `§3.5` in [architecture-paradigms.md](../../architecture-paradigms.md)  
**Baseline Commit:** `ec61972b` (`world_streaming_lod_v4_20261203` Phases 0–5 landed; `P3` remains unarchived in `conductor/tracks/world_streaming_lod_v4_20261203/` until `P3.2` passes `e2a-live` + consolidated `conductor-review`, after which both `P3` and `P3.2` archive together)  
**Priority:** **Priority 3.2** — Hard-blocks `P3.5 frapi_ctm`, `Stage 2`, `Stage 3`, and `P6` until all acceptance gates below pass.

---

## 1. Overview & Diagnosis

While GPU `FRAME_SPAN` sits at **`0.788 ms`** (`maxHotVgpr <= 64`, `Local Memory == 0 B`) on `GTX 1070`, real gameplay on the reference host (**Intel Core i7-8700 `6C/12T`, `32 KB` L1d / `256 KB` L2 / `12 MB` L3, `64 B` cache line, AVX2, DDR4, NVMe/SATA SSD, JDK 25 + MC 26.3) suffered severe Render-Thread hitching, `6C/12T` CPU saturation, `.vclod` I/O stalls/exit backlog, and persistent horizon holes because of four host-side structural defects:

1. **Per-frame L2/L3 pointer-chasing & monitor contention**: `ArenaResidentTracker` retains `~33.3 MB` (`2.77× L3`) of boxed AoS graphs scanned across `0..262,144` slots (`VmaRegionArena:508` full-`HashMap` sort on pool pressure); `SectionVisibilityTraverser` probes a `3.0 MB` global hash and overflows `131,072` queue capacity under `highAltitudeOpenSky`; `WorldStreamingScheduler` linearly scans `2.69 MB` under a single `synchronized` monitor.
2. **Thread oversubscription, event fan-out & allocation churn**: `~34` active threads on `6C/12T` (4 VoxelC pools + Vanilla MC + default-ON `c2me`/`scalablelux`), `9×` neighbor-column dirtying, `7×` full `LOD 0` remesh on light updates (while `VmaRegionArena.updateSectionLighting` has `0` callers), `11,664` `CHM.get` + `5,832` quad-scans/section in `classify()`, `~656 KB/section` `MacroCellAggregator` heap churn, `LOD 1+2` double-downsampling, and unwired bonsai (`AsyncTransferUploadDispatcher`, dead `16 KB` `volTexels`, zero-filled `24 MiB` `ClipmapVolume3DManager`).
3. **`.vclod` write amplification, blocking worker reads & unbounded exit backlog**: Worker `findSection()` still falls back to synchronous `loadRegionIntoRam()` under `reg.ioMonitor`; `8×8` full-region rewrites run pure-Java byte-loop LZ4 + double `CRC32`; the `8 MiB/min` (`140 KB/s`) throttle lags `30 m/s` flight output (`3.5–10 MB/s`) by `25–70×`, creating an unbounded dirty backlog that blocks `ClientFramePipeline.close()` (`flushAllSync()`); and `horizonColumns` pre-insertion before GPU upload causes permanent horizon holes on queue trim or 85% arena rejection.
4. **Blind E2A harness**: Previous `e2a-run` tested `720p / RD=8 / tickFreeze=true / 18m` with `0` Render-Thread/1% Low/alloc/I/O/exit gates and allowed stale `gitHead != HEAD` verdicts to pass unnoticed.

This track builds **directly forward on `ec61972b`** (preserving its real wins: async title-screen unload, `1.25 ms` snapshot budget, column-top `topNonAirSecY` LOD ring alignment, auto-heal stale `.vclod` cleanup, and `ProbeCommand` pose lock) and resolves all four root causes while adhering to strict anti-bloat hygiene (zero dead code, `jscpd < 3%`, auditable net LOC).

---

## 2. Hard Circuit-Breakers, Soft Guardrails & Scope Boundaries

- **Anti-Bloat Soft Guardrail (No Hard LOC Line-Golfing)**: Aim for net-negative or tightly bounded auditable production LOC vs `ec61972b` (`git diff --stat ec61972b..HEAD`), enforced mechanically via `ArchitectureBoundaryGuardTest` (zero dead/unwired bonsai), blocking method-level PMD (`methodReportLevel=80`), and 8-module `npx jscpd < 3%`—never compress readable multi-line statements into fragile single-liners to chase an arbitrary net LOC or `799L` single-file cap. Keep new debug probes in dedicated classes rather than piling responsibilities into `ClientCaptureService` (`repoAtlas` `>= 800L` soft warning).
- **Zero GPU Regression**: Maintain `Local Memory == 0 B`, `0/0` register spills, GP104 hot passes `<= 64` VGPR (`QUAD_SETUP_GENERAL` temporary `ptxas=90` exemption unchanged for `P3.5` lock-back to `<= 76`, excluding cold `DEBUG_BLIT` / `HAND_DEBUG_BLIT`), `FRAME_SPAN < 1.0 ms`, and `<= 1.8 GiB` VRAM.
- **Existing Classpath Reuse**: Compress `.vclod` at the `voxelc-adapter` I/O edge via MC 26.3's bundled **`at.yawk.lz4:lz4-java:1.10.1`** (`net.jpountz.lz4.LZ4Factory`, `0` new Gradle dependencies, keeping `voxelc-core` free of disk/compression deps).
- **Explicitly Deferred (Escalation-Only — Do NOT Pre-Build in `P3.2`)**:
  - GPU `SECTION_CULL` indirect pass (escalate **only** if `e2a-live` Render-Thread visibility p99 remains `> 0.5 ms` after `S1`);
  - `.vclod` v4 append-log + `MemorySegment` RAM index (escalate **only** if `e2a-live` write-amp remains `> 3×` after `S3`);
  - Worker-direct-packed persistent staging ring (escalate **only** if `e2a-live` `RingStagingBelt` staging p99 remains `> 0.3 ms`);
  - Stage 2/3 `uClipmapVolume3D` cone-tracing data population (stays bound to `1×1×1` dummy until pack-declared `usesClipmapConeTrace` in Stage 2/3);
  - `P3.5` FRAPI/CTM, `Stage 2` temporal history, `Stage 3` `CanvasSurface`/LabPBR, and `P6` workbench.

---

## 3. Functional & Host-Silicon Requirements

### FR-0 (`S0`): Bonsai Purge, Data-Plane CI Guard, Dev-Mod Isolation & `e2a-live` Baseline
- **Delete Unwired Bonsai (`-700L+` target)**:
  - Physically delete `AsyncTransferUploadDispatcher` and `LiveTransferOps` (`-416L`), retaining batched `RingStagingBelt` (`3×8 MiB` persistent mapped slabs, capped `<= 0.35 ms/f` drain, zero-alloc `MemoryUtil.memCopy`).
  - Delete dead `16 KB` `int[4096] volTexels` allocation/emission in `MacroSectionMesher` and pause zero-filled `ClipmapVolume3DManager` uploads behind a `1×1×1` dummy `Sampler3D` binding (reclaiming `24 MiB` VRAM + per-slice transfer barriers while preserving `Set 0 [18..19]` slot indices).
  - Delete telescoping backward-compat record constructors in `MacroVoxelDownsampler`.
- **CI Data-Plane Reachability Guard**: Upgrade `ArchitectureBoundaryGuardTest` beyond class-name token reachability so ceremonial lifecycle-only mounts (`new`/`close` with `0` production callers on data-plane mutators/consumers) fail L1 `contractTest`.
- **Perf-Mod Test Matrix Isolation**: Flip `perfCompatMods` (`c2me`, `scalablelux`) in `voxelc-adapter/build.gradle` to **default-OFF**, exposing opt-in `-Dvoxelc.perfCompat=true` as the explicit second test-matrix column so Vanilla baseline regressions are never masked or confounded.
- **Moving-World Lane-4 `e2a-live` Harness & `ec61972b` Baseline**: Implement **`e2a-live`** in `tools/E2aLiveCommand.java` + `tools/E2aLiveEvaluator.java` (paired with `voxelc-debug-fabric` live telemetry while keeping new probes isolated from `ClientCaptureService`) running on **Lane 4 (`runClientWithAgent`, VVL OFF, `DebugAllocator` OFF, in-memory `enableVsync=false` & `maxFps=260`)**: i7-8700/GTX1070, `1440p`, `tickFreeze=false`, `RD=12` + `128`-chunk Clipmap horizon (`--mode warm` default reproducible streaming baseline; `--mode cold` optional new-chunk stress), scripted `30–60 s` `30 m/s` elytra flight + `360°` sweeps + settled `Y=400` dive + full world exit, emitting: `1% Low`, `0.1% Low` (default G1GC), `frameSpikesOver50Ms` (with VoxelC-vs-GC/host attribution), Render-Thread VoxelC `p99` & `max` ms, client GC allocation (`Render thread + voxelc-*` alongside `jvmTotalAllocMBps`, `gcCount`, `gcTimeMs`), `.vclod` write-amp, permanent horizon-hole count, exit flush ms, VRAM MiB, hot-pass VGPR / `Local Memory`, optional `--with-semantic` `B1–B3` checks (primary `T0`/`B1–B3` sign-off runs on Lane 2 `runClientVvl`), environment fingerprint (`vvlEnabled`, `enableVsync`, `maxFps`, `gcName`, `sampleCount`, `droppedFrameCount`), and mechanical **`gitHead == HEAD` + `dirtyDiffSha` + `!perturbedByVvl` freshness** (`verify-verdict`; stale verdict = mechanical FAIL). Capture an initial `ec61972b` baseline + JFR snapshot before `S1`.

### FR-1 (`S1`): Single-Authority Flat SoA Residency, `37×24×37` L1/L2 Local-Window BFS & Callback Horizon State
- **Flat Compacted `ArenaResidentTracker`**: Collapse the 4 duplicated residency/tracking structures (`33.3 MB` AoS) into contiguous primitive SoA (`long[] packedPosLod`, `int[] activeSlots[0..residentCount]`, dense `int[] lastUsedFrame`) scanned sequentially (`~80–120 µs`, `0` shader/RenderGraph changes).
- **Clock-Hand Pool Eviction**: Replace `VmaRegionArena:508-535` full-`HashMap` `ArrayList.sort` with an `O(K)` clock-hand sweep over dense `int[] lastUsedFrame` taking `<= K` candidates per frame.
- **Overflow-Proof `37×24×37` Camera-Local Window BFS (`SectionVisibilityTraverser`)**: Replace global `3.0 MB` hash probes and `highAltitudeOpenSky` (`131,072` queue saturation) with 3 reusable camera-local dense arrays (`37×24×37 = 32,856` cells): `byte[32856]` visited-face mask (`32 KB`, L1d), `int[32856]` slot window updated incrementally on camera-cell step (`128 KB`, L2), and `int[32856]` single-enqueue queue (`128 KB`). Remove the `chebXz <= 18` near-terrain veto while retaining underground cave occlusion safety for rapid `90°` Hi-Z bypass turns.
- **Lock-Free Scheduling & Callback Horizon Ownership**: Replace `WorldStreamingScheduler`'s per-frame `synchronized` full-table scans (`2.69 MB`) with lock-free MPSC dirty-index rings; fix `ChunkResidencyTable`'s `3×3` neighbor-cap cliff-wall stall; commit and remove `VclodHorizonStreamer.horizonColumns` entries strictly inside GPU upload/drop/evict callbacks (eliminating permanent horizon holes).

### FR-2 (`S2`): Unified Thread Governor, Light-Only Fast Path, Single Material Truth & `LOD 1->2` L1d Fold
- **Unified Priority Executor & Thread Cap**: Consolidate VoxelC's fragmented CPU worker pools into a single priority executor (`edit > visible > horizon > codec`) capping CPU-hot workers at `clamp(P_phys - 3, 1, 4)` (`= 3` on i7-8700 `6C/12T`); keep texture/Slang compilation workers dormant outside resource/shader reloads.
- **Light-Only Fast Path & Minimal Remesh Fan-Out**: Wire `VmaRegionArena.updateSectionLighting` for `DIRTY_LIGHT` (`5,896 B` light grid or `64 B` uniform meta, `0` geometry remesh); mark neighbor columns dirty **only** when a shared boundary face changes (eliminating the `9×` remesh storm); on near edits (`cheb <= 2`), mesh only the edited section synchronously (vanilla parity) and dispatch its `<= 26` neighbors to the priority worker lane (pre-packed off-thread) for next-frame upload.
- **Reload-Baked `BlockStateFlagBit` Single Material Truth**: Bake `CUSTOM_3D_MODEL` and `VOLUMETRIC_HIGH_FILL_CUTOUT` (verified `BlockState`-only in `Custom3DModelCache`/`CutoutSpriteMaskCache`) into spare `BlockStateFlagBit` bits at resource reload, replacing `11,664` `CHM.get` + `5,832` model-quad scans/section with an `O(1)` L2-resident `int[stateId]` read and unifying `LOD 0..3` material classification.
- **Zero-Alloc `LOD 1 -> LOD 2` L1d SoA Fold & Optical Continuity**: Replace `MacroCellAggregator`'s `~656 KB/section` `CellAccum`/`VoteChannel` allocations and `CowSectionStreamDriver`'s `LOD 1+2` double-downsampling with reusable thread-local primitive SoA scratchpads (`<= 128 KB/worker`; `~8 KB` L1d `2×2×2` fold from `LOD 1` `8³=512` cells to `LOD 2` `4³=64`, preserving `min(topDrop4)` and `max(exposedWaterTopSky)`, `0 B` steady GC). Permit `.vclod` `LOD 1` lookup for pure Stream-0 land and drive water/glass `ITranslucentOperator` -> `MAT_CLASS_WATER` optical transition by fixed distance `R_1` rather than Vanilla RD edge.

### FR-3 (`S3`): Quiescent-Region `.vclod` v3, Adapter-Edge `lz4-java`, Prefetch & `<= 250 ms` Exit
- **RAM-Only Worker Lookups**: Make `VclodRegionDiskCache.findSection` strictly RAM-only on worker lanes (delete synchronous `loadRegionIntoRam` fallback under `reg.ioMonitor` so cold regions or flushes never stall the mesher pool).
- **Preemptive 2-Queue Single I/O Thread & Quiescent `v3` Flush**: Run 1 I/O worker with two priority deques (`LoadDeque` strictly preempting `QuiescentFlushDeque`); flush a dirty `8×8` region once it becomes quiescent outside live `RD + 2` chunks (`~1×` write per region visit, preserving `.vclod` v3 + resource-pack hash invalidation and `purgeStaleOnDiskRegionIfClean` scope safety).
- **Delete `8 MiB/min` Throttle & Use MC `lz4-java`**: Remove the `8 MiB/min` (`140 KB/s`) Layer-3 throttle so steady writes keep pace with flight generation (`3.5–10 MB/s`); execute flush order: encode raw into 1 reusable grow-only buffer -> intrinsic `CRC32` -> skip if unchanged -> compress at `voxelc-adapter` I/O edge via MC's bundled `LZ4Factory.fastestInstance()` (deleting pure-Java byte-loop LZ4 from `voxelc-core`).
- **Travel-Ahead Prefetch, Dirty Cap & Bounded Exit**: Prefetch `[RD-2, RD]` regions ahead of travel (~4 s lead time at `30 m/s`) so unload checks hit RAM and skip redundant `captureForLod` (keep fallback `captureForLod` strictly capped at `<= 0.3 ms/f`); cap dirty RAM (`128` regions, dropping oldest regenerable region if I/O lags); bound `ClientFramePipeline.close()` flush to **`<= 250 ms`** then drop the regenerable dirty tail (`0` exit freeze).

---

## 4. Acceptance Criteria (`FR-4` — Carried `P3 Task 4.5` Exit Gate)

Every `S0..S3` commit must name the exact `e2a-live` / test metric it improves without regressing any green metric. `P3.2` completes (and unlocks consolidated `conductor-review` + dual archival of `P3` & `P3.2`) ONLY when ALL criteria pass:

1. **Dual-Matrix Lane-4 `e2a-live` Green (`runClientWithAgent`, VVL OFF, `DebugAllocator` OFF, in-memory VSync/FPS-cap OFF, `i7-8700` + `GTX 1070`, `1440p`, `tickFreeze=false`, `RD=12` + `128`-chunk Clipmap horizon, `30–60 s` `30 m/s` elytra + `360°` sweep + settled `Y=400` dive + world exit, `--mode warm`, verified via `verify-verdict`)**:
   - **`3×` consecutive green** on Vanilla baseline (`perfCompat=false`) + **green** on `-Dvoxelc.perfCompat=true` (`C2ME + ScalableLux`, validating zero deadlock/thread oversubscription and VoxelC RT/horizon stability).
   - **Measurement Validity (Non-Negotiable)**: `nonce` match, `pid > 0`, `gitHead == HEAD`, `dirtyDiffSha` match, `teardownVerified == true`, `perturbedByVvl == false`, `vvlEnabled == false`, `enableVsync == false`, `sampleCount >= 300`.
   - **Hard Perf & Silicon Gates (SSOT: `tools/E2aLiveEvaluator.java` `Thresholds.DEFAULT`)**: `1% Low >= 60 FPS`, Render-Thread VoxelC `p99 <= 1.5 ms`, `voxelcAttributedSpikesOver50Ms == 0` (frames `> 50 ms` where VoxelC `cpuTotalMs > 5.0 ms`), client GC steady allocation (`Render thread + voxelc-*`) `<= 150 MB/s`, `.vclod` write-amp `<= 3×`, world/game exit flush `<= 250 ms`, `horizonHoleCount == 0`, `VRAM <= 1.8 GiB` (`1843.2 MiB`), GP104 hot passes `<= 64` VGPR & `Local Memory == 0 B`, `0/0` register spills.
   - **Diagnostic Telemetry (Reported for Attribution, Not Hard-Gated Against External G1GC/OS Floor)**: `pointOnePercentLowFps`, `rtVoxelCMaxMs`, `frameSpikesOver50Ms`, `jvmTotalAllocMBps`, `gcCollectionCount`, `gcCollectionTimeMs`, `droppedFrameCount`. Extended `10-min` soak flights and `RD=32` stress runs remain optional pre-release/manual soak tests rather than automated gates.
2. **Visual, Temporal & Vulkan Correctness Parity (Lanes 1–3 — Carried `P3 Task 4.5`)**:
   - Lane 2 (`runClientVvl` `e2a-run` + `semantic-probe --oracles B1,B2,B3` + `T0` CPU invariant tests in `WaterloggedLeafAndReloadDagT0Test`): `0` permanent horizon holes, `0` `abaFlicker` / `rotationalHole` / `flash`, `T0` + `B1–B3` green, 4-bookmark visual check clean, `DebugViewMode.GEOMETRY_LOD (id=12)` + `xray` `lodProbe.clipmapLod (0..3)` zero hot-path VGPR delta, `0` VVL / VMA errors.
   - Lane 1 (`gpuSmoke`) + Lane 3 (`runClientSyncVal`): `0` VVL / VMA / SyncVal errors.
3. **Codebase Hygiene & Consolidated Review**:
   - `./gradlew build` + 8-module `npx jscpd < 3%` + `./gradlew gpuSmoke` + `./gradlew repoAtlas` all green; zero dead/unwired bonsai (`ArchitectureBoundaryGuardTest`); net production LOC vs `ec61972b` audited in review (prefer net-negative or bounded justified delta; no fragile line-golfing).
   - Consolidated `conductor-review` (`ec61972b..HEAD` + `repoAtlas` `>= 800L` review) completed and fixes landed; both `P3` and `P3.2` archived cleanly afterward.
