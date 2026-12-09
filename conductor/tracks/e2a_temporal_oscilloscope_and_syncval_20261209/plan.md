# Implementation Plan — P3.1: Zero-Stall Temporal E2A Oscilloscope, 3-Lane Vulkan SyncVal, `visBufferRing` Cross-Frame Fix & Non-Forgeable Live Verification SOP

**Track ID:** `e2a_temporal_oscilloscope_and_syncval_20261209`  
**Spec:** [spec.md](./spec.md)  
**Workflow Reference:** [conductor/workflow.md](../../workflow.md)

---

## Phase 1: 3-Lane Vulkan `SyncVal`, `VoxelC::*` Debug Scoping, Red-then-Green `visBufferRing` Fix, Persisted 3D Terrain World & Windows 11 Anti-Zombie Teardown (`FR-1`, `FR-2`, `FR-4` Teardown) [checkpoint: 34e1445f]
*Goal: Prove unfenced SyncVal catches real historical cross-frame hazards (`0bef0d7f` & `67578f01`) Red, fix the 3-edge 2-slot `visBufferRing` race Green, switch automation to persisted 3D `voxelc_autotest_terrain` (`20260326L` + `Y=260` Sky-Deck), and guarantee 0 orphan Minecraft JVMs on Windows 11.*

- [x] Task: `VoxelC::*` `VK_EXT_debug_utils` Object/Command Naming, Pre-Frame-0 `VvlErrorTracker` & Unfenced 3-Frame `gpuSmoke` SyncVal (Red Canary First!) `6fdf1c67`
  - [x] Write failing unit tests in `voxelc-debug-fabric` (`VvlErrorTrackerTest`) for pre-Frame-0 `onGpuInitialized` attachment and `VoxelC::*` object/label fail-closed scoping vs `externalHostWarnings`, plus update `HeadlessVulkanContext` & `HeadlessVulkanGpuSmokeTest` to enable `VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT` and run a **3-frame unfenced back-to-back queue submission (`cmd[0..2]` before `vkWaitForFences`)** on the real `ProductionRenderGraphBuilder` World + Hand + `TierA=1` + `ClipmapVolume3D` pipeline
  - [x] Implement gated `vkSetDebugUtilsObjectNameEXT("VoxelC::...")` and `vkCmdBeginDebugUtilsLabelEXT("VoxelC::...")` in `voxelc-core` + pre-Frame-0 `VvlErrorTracker` hook in `GpuRenderSession.onGpuInitialized`, and **confirm `./gradlew gpuSmoke` fails Red** on the unfixed `visBufferRing` cross-frame hazard (and on `0bef0d7f` `world_pre_transfer` via temporary read-only git worktree / unit reproducer)
- [x] Task: 2-Slot Handle-Keyed `visBufferRing` Cross-Frame Barrier Fix & Dedicated `:voxelc-adapter:runClientSyncVal` Task (Green Phase) `fd3e08f9`
  - [x] Write failing unit tests in `RuntimeResourceStateTrackerTest` covering `W0(B0) -> H0(B1) -> W1(B1)` (`Hand(N) -> World(N+1)`), `W1(B1) -> H1(B0)` (`World(N-1) -> Hand(N)`), skipped-Hand `W0(B0) -> W1(B1) -> W2(B0)`, and resize handle-reset sequences with zero false intra-frame `W0(B0) -> H0(B1)` barrier
  - [x] Remove `FLAG_RESET_ON_SUBFRAME` from `VIS_BUFFER`, implement 2-slot handle-keyed `visSlot` parking/loading in `RuntimeResourceStateTracker` + `VulkanFrameExecutor`, add `:voxelc-adapter:runClientSyncVal` (`640x360`, 8 chunks, submit-time SyncVal, capture OFF) in `voxelc-adapter/build.gradle`, and confirm `./gradlew gpuSmoke` passes **Green (`0` `VoxelC::*` hazards in `< 20 s`)**
- [x] Task: Persisted Fixed-Seed 3D World (`voxelc_autotest_terrain`), `Y=260` Sky-Deck & 3-Layer Windows 11 Anti-Zombie Teardown `01623e45`
  - [x] Write failing unit tests for `AutoTestWorldCreator` (`WorldPresets.NORMAL` seed `20260326L` default vs `-Dvoxelc.autotest.preset=flat` fallback, 4 deterministic `BookmarkStore` presets `terrain_overlook`/`terrain_canopy`/`terrain_cave`/`terrain_aerial_y320`, `Y=260` non-flat `testbench build` default) and `VoxelCDebugCli` PID+`startInstant` shutdown verification + in-client `-Dvoxelc.e2a.nonce` TTL/idle watchdog
  - [x] Implement `voxelc_autotest_terrain` + 4 auto-seeded bookmarks + `Y=260` Sky-Deck in `voxelc-debug-fabric`, fix `ClientAutomationController.requestGracefulShutdown()` (`instance.json` kept until JVM shutdown hook), add the in-client E2A TTL watchdog (`Runtime.halt(2)` fallback), and harden `VoxelCDebugCli shutdown` with `ProcessHandle` + `automation.lock` verification
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) `34e1445f`
  - [x] Run `./gradlew build gpuSmoke` and verify live `runClientSyncVal` (`30f` + `256`-block teleport + `F9` reload + Hand -> `0` `VoxelC::*` hazards, verified clean PID & port teardown)

---

## Phase 2: Zero-Stall `720p` Single-Slab Readback, Pure-Java `TemporalOscilloscope`, JEP 458 `ProbeCommand`, `TickTrace*` Retirement & Mechanical `self`-Subagent SOP (`FR-3`, `FR-4` SOP) [checkpoint: 848df5a9]
*Goal: Deliver the `< 1 ms/frame` `720p` single-slab burst capture, 0%-FP `abaFlicker` / `rotationalHole` / `flash` / `steadyRef` temporal oracles, retire ~435 LOC of 20Hz `TickTrace*` (`<= +450` net main LOC), and enforce non-forgeable `-Dvoxelc.e2a.nonce` `e2a_verdict.json` verification in `workflow.md` & `voxelc-render-debug`.*

- [x] Task: Pure-Java `ProbeSpec` & `TemporalOscilloscope` Oracles (`abaFlicker`, `rotationalHole`, `flash`, `steadyRef`) `ddb46ea7`
  - [x] Write failing pure-Java L0 unit tests in `voxelc-debug-core` (`TemporalOscilloscopeTest`) verifying: (1) `abaFlicker` flags 1–3 frame depth drop-outs and intra-tick (`gameTick(t) == gameTick(t-k)`) `A -> B -> A` color blinks while producing **0% false positives** across 20Hz `.mcmeta` animation ticks; (2) `rotationalHole` zero-parallax 2D homography ($K R_{k+m} R_k^T K^{-1}$) flags leading-edge disocclusion holes while producing **0% false positives** on synthetic jagged mountain skylines; (3) `flash` flags 1-frame black/NaN spikes; and (4) `steadyRef` measures same-view pose convergence & ignores unknown JSON keys
  - [x] Implement `ProbeSpec` and `TemporalOscilloscope` in `voxelc-debug-core` (`0` MC/Fabric dependencies)
- [x] Task: Pre-Allocated `720p` Single-Slab Burst Readback, Per-Frame `PoseLockState` Motion & `TickTrace*` Retirement (`<= +450` Net LOC) `dde8d64b`
  - [x] Write failing unit/integration tests verifying single-slab `HOST_CACHED | MAPPED` VMA allocation reuse (`<= 256 MB`, `<= 1280x720` / `<= 64` frames bounds guard, `0` `vmaCreateBuffer` or `ImageIO` calls mid-burst, post-`N+3` `DataBufferInt` PNG export only for flagged `(k*-1, k*, k*+1)` triplets), frame-indexed `PoseLockState` angular stepping + deterministic noise seed, and narrowed `FRAGMENT_SHADER_BIT` tail restore barrier
  - [x] Implement single-slab burst readback (`OUT_COLOR` + `OUT_DEPTH` + `HiZ_Mip3` + telemetry scalars) & `POST /api/capture/probe` (plus `compare --settle none|steady`), and **physically delete** superseded 20Hz `TickTraceRecorder`, `TickTracePlayer`, `Shift+F6` keybind, and `/voxelc trace` (`~435 LOC` offset; keeping `BookmarkStore` & `UndoSnapshotJournal` 100% intact)
- [x] Task: JEP 458 `tools/ProbeCommand.java` (`probe`, `e2a-plan`, `e2a-run`), Nonce-Signed `e2a_verdict.json` & Mandatory `self` SOP Sync `45714719`
  - [x] Write failing tests for `e2a-plan` path-glob lane classification (`T-A` / `T-B` / `T-C`), client-echoed `-Dvoxelc.e2a.nonce` + `teardownVerified` validation in `e2a_verdict.json` (rejecting missing/mismatched nonces or lingering PIDs), and net main LOC budget check (`<= +450 LOC` production release SLOC per user-approved scoping)
  - [x] Implement sibling `tools/ProbeCommand.java` (`probe`, `e2a-plan`, `e2a-run` with `try/finally` anti-zombie teardown, zero growth in `VoxelCDebugCli.java`), and update `conductor/workflow.md` + `.agents/skills/voxelc-render-debug/SKILL.md` (banning `research` subagents for E2A, mandating `self` + `e2a-plan` + `e2a_verdict.json`, removing `trace` docs)
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) `848df5a9`
  - [x] Run `./gradlew repoAtlas build gpuSmoke`, 8-module `npx jscpd < 3%`, net LOC diff check (`+237` production release SLOC `<= +450`), and live GTX 1070 `e2a-run` across `voxelc_autotest_terrain` (`terrain_overlook` + `terrain_cave` stream-in/reload burst + `360°/s` yaw sweep + fixed & seeded-random dual flight probes + `Y=260` 5-station Sky-Deck `build`/`rollback` + determinism double-run hash parity + verified PID/port teardown; caught 3 real `P3` engine bugs handed off to `P3` Phase 4)

---

## Phase: Review Fixes
- [x] Task: Apply review suggestions af3b03f
