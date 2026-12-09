# Specification — P3.1: Zero-Stall Temporal E2A Oscilloscope, 3-Lane Vulkan SyncVal, `visBufferRing` Cross-Frame Fix & Non-Forgeable Live Verification SOP

**Track ID:** `e2a_temporal_oscilloscope_and_syncval_20261209`  
**Type:** Feature / Dev-Only Verification Harness & Core Sync Bugfix (`~1.5 Days`)  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261208-03]`, `[DEC-20261209-01]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Position in Queue:** Executes **immediately before** `world_streaming_lod_v4_20261203` (`P3`) Phase 4 128-chunk flight Go/No-Go sign-off, and serves as the mandatory temporal gate for `P3.5` and `P4 (Stage 2: Temporal Reprojection)`.  
**Target Modules:** `voxelc-core`, `voxelc-adapter` (`build.gradle` tasks & `GpuRenderSession` lifecycle hook), `voxelc-debug-core`, `voxelc-debug-fabric`, `tools/` (`VoxelCDebugCli.java` + JEP 458 sibling `ProbeCommand.java`), `conductor/workflow.md`, `.agents/skills/voxelc-render-debug/SKILL.md`

---

## 1. Overview & Motivation

During `P3` (`world_streaming_lod_v4_20261203`), static single-frame E2A tools (`VoxelCDebugCli` + `voxelc-debug-fabric`) successfully caught static LOD defects, but four structural temporal/synchronization blind spots—combined with read-only `research` subagent delegation—allowed **1–3 frame chunk upload flicker**, **high-angular-velocity rotation screen-edge holes**, and **inter-frame `COMPUTE -> TRANSFER` / `visBufferRing` memory hazards** to escape automated phase verification:

1. **Forced Steady-State Waiting Erases Transient Bugs**: `SteadyFrameCoordinator` waits for 4 idle frames (`terrainPendingCount == 0 && !uploadedThisFrame`) and `maintainPoseLockTick()` freezes camera motion before capturing, waiting until upload blinks and rotational edge holes vanish.
2. **No Zero-Observer-Effect Burst Capture or Motion Sweep**: Naive 16-frame `CaptureStagingPool` + `PassArtifactDecoder` capture allocates `~475–950 MB` of temporary VMA buffers/`byte[]` copies and burns `1.3–2.9 s` of `ImageIO` PNG encoding across virtual threads, starving the 6C/12T `i7-8700` and distorting real 60Hz frame pacing.
3. **SyncVal (`validate_sync`) Disabled & Unscoped + Live `visBufferRing` Race**: Both `gpuSmoke` (which also inserted per-frame `submitAndWait` host fences) and `runClientVvl` ran without Vulkan Synchronization Validation, missing cross-frame WAR/WAW hazards—including a live 3-edge `visBufferRing[(N+1)&1]` race (`World(N-1)->Hand(N)`, `Hand(N)->World(N+1)`, and skipped-Hand `World(N-1)->World(N+1)`) in `RuntimeResourceStateTracker`.
4. **4-Block Superflat World & Bypassable Verification SOP**: `AutoTestWorldCreator` hardcoded `WorldPresets.FLAT` (`Y=-60`), lacking real 3D relief/caves/128-chunk horizons; `workflow.md` permitted read-only `research` subagents and prose verdicts; and `ClientAutomationController.requestGracefulShutdown()` deleted `instance.json` before JVM exit, risking orphan `-Xmx8G` zombie processes on Windows 11.

This track resolves all five gaps within a **net main-code growth cap of `<= +450 LOC`** (offset by retiring the superseded ~435-LOC 20Hz `TickTraceRecorder` / `TickTracePlayer` path) while keeping `P6` Research Workbench strictly frozen.

---

## 2. Functional Requirements

### FR-1: 3-Lane Vulkan `SyncVal` Isolation, `VoxelC::*` Debug Scoping & 2-Slot `visBufferRing` Fix (`voxelc-core`, `voxelc-adapter`, `voxelc-debug-fabric`)
1. **3-Lane Physical Isolation (Protecting 60Hz Sweep Physics on `i7-8700 + GTX 1070`)**:
   - **Lane 1 (`./gradlew gpuSmoke`, Always-On SyncVal, `< 20 s`)**: Enable `VkValidationFeaturesEXT` (`VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT`) in `HeadlessVulkanContext` / `HeadlessVulkanGpuSmokeTest` and add an **unfenced 3-frame back-to-back queue submission loop (`cmd[0..2]` submitted before a single `vkWaitForFences`)** driving the real `ProductionRenderGraphBuilder` World + Hand pipeline (`activeSectionSlots >= 1`, `world_pre_transfer`, `Hand -> World` `visBufferRing`, `TierA=1`, `ClipmapVolume3D`).
   - **Lane 2 (`:voxelc-adapter:runClientVvl`, Core VVL Only, SyncVal OFF)**: Preserve 60Hz frame pacing for `720p` live temporal `probe`, Vanilla Diff, and `/api/shader-isa` (`<= 90–120 s` per phase).
   - **Lane 3 (`:voxelc-adapter:runClientSyncVal`, Dedicated Submit-Time SyncVal, Capture OFF)**: New Gradle task enabling `VK_LAYER_ENABLES=VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT` and `VK_KHRONOS_VALIDATION_SYNCVAL_SUBMIT_TIME_VALIDATION=true` at `640x360` / `8` chunks for a 30-frame stream-in (`>= 256`-block teleport) + `F9` reload + Hand burst with frame capture **OFF** (so readback barriers never mask engine races).
2. **Pre-Frame-0 Attachment & `VK_EXT_debug_utils` `VoxelC::*` Firewall**:
   - Name all VoxelC `VkBuffer`, `VkImage`, and `VkPipeline` objects `VoxelC::<name>` (`vkSetDebugUtilsObjectNameEXT` when extension is enabled) and bracket World/Hand/Pass/AsyncTransfer scopes with `vkCmdBeginDebugUtilsLabelEXT("VoxelC::<scope>")` in `voxelc-core`.
   - Move `VvlErrorTracker` debug-messenger attachment to `GpuFrameLifecycleHook.onGpuInitialized` (pre-Frame-0). Any `SYNC-*` / `VUID-*` referencing a `VoxelC::` object or command label is a **hard failure** (`vvlVoxelCErrorCount`); purely host Renderpearl/GUI messages are bucketed into `externalHostWarnings` (fail-closed if debug-utils naming is unavailable).
3. **Red/Green Canary Proof & 2-Slot `visBufferRing` Fix (`RuntimeResourceStateTracker`)**:
   - Verify Lane-1 unfenced SyncVal fails **Red** on historical canary `0bef0d7f` (`world_pre_transfer` + `visBufferRing`) and on pre-fix `67578f01` (`visBufferRing` race).
   - Remove `FLAG_RESET_ON_SUBFRAME` from `EngineGraphResource.VIS_BUFFER` and track 2 handle-keyed `visBufferRing` shadow slots (`visSlotHandle[2]`, `stage`, `access`, `wasWrite`, `known`, `concurrentMode`, `0 B` per-frame allocation) selected via `handles.handle(VIS_BUFFER.ordinal())` on World/Hand entry, turning Lane-1 & Lane-3 SyncVal **Green (`0` `VoxelC::*` hazards)** across `World(N-1)->Hand(N)`, `Hand(N)->World(N+1)`, and skipped-Hand `World(N-1)->World(N+1)`.

### FR-2: Persisted Fixed-Seed 3D World (`voxelc_autotest_terrain`) & `Y=260` Sky-Deck Compatibility (`voxelc-debug-fabric`)
1. Switch `-Dvoxelc.automation=true` default world to persisted `voxelc_autotest_terrain` (`WorldPresets.NORMAL`, fixed seed `20260326L`, structures enabled, frozen noon/clear/mob-free, warm boot `< 4 s` after one-time spawn generation), retaining `-Dvoxelc.autotest.preset=flat` (`voxelc_autotest`, `Y=-60`) as opt-in flat fallback.
2. Auto-seed 4 deterministic 3D gameplay bookmarks in `BookmarkStore` on world creation: `terrain_overlook` (ridge + water + Clipmap rings `0..5`), `terrain_canopy` (forest foliage cutout/LOD), `terrain_cave` (subterranean occlusion/Hi-Z/light-leak stress), and `terrain_aerial_y320` (high-altitude 3D Euclidean Clipmap & `revZ24` check).
3. When `!isFlat`, default `testbench build` `originY` to **`260`** (Sky-Deck above max terrain) so the existing 5-station material testbench and `UndoSnapshotJournal` / `MinecraftRollbackApplier` `rollback` continue working with zero breakage in the same client session.

### FR-3: Zero-Observer-Effect `720p` Single-Slab Temporal `probe` & Pure-Java `TemporalOscilloscope` (`voxelc-debug-core`, `voxelc-debug-fabric`, `tools/`)
1. **Single Pre-Allocated `HOST_CACHED | MAPPED` Slab Readback (`<= 1280x720`)**:
   - Before burst frame `0`, allocate/reuse **one** pinned `HOST_CACHED | MAPPED` VMA slab (`<= 256 MB`, e.g., `32` frames × `7.44 MB/f` = `238 MB` at `1280x720`, refusing `> 720p` or `> 64` frames cleanly).
   - Per frame at frame tail (`present_transition`, narrowed from `ALL_COMMANDS_BIT` restore to `FRAGMENT_SHADER_BIT`), record 3 single-region copies (`OUT_COLOR`, `OUT_DEPTH`, `HIZ_PYRAMID` Mip 3 = `~0.65 ms` PCIe 3.0 x16 DMA) plus `FrameTelemetryRecord` / `DIAG_COUNTERS` scalars (`gameTick`, `uploadedThisFrame`, `terrainPendingCount`, reserved Stage-2 temporal scalars), with **`0` `vmaCreateBuffer`, `0` `new byte[]`, and `0` `ImageIO` PNG encoding during the burst** (hand/HUD hidden during `probe`).
   - After `N+3` fence completion post-burst, run one `vmaInvalidateAllocation`, evaluate pure-Java oracles directly over `MemoryUtil.memByteBuffer`, and export PNGs (`DataBufferInt` fast path) **strictly for anomalous `(k*-1, k*, k*+1)` triplets** directly from the mapped slab (`0` replay pass required).
2. **Flat Forward-Compatible `ProbeSpec` & Pure-Java Oracles (`TemporalOscilloscope`)**:
   - Define flat `ProbeSpec` (`schema: 1`, `frames`, `yawDegPerFrame`, `pitchDegPerFrame`, `moveVecPerFrame`, `triggerAtFrame`, `triggerAction` [`reload` / `place` / `break` / `setView` / `teleport`, open string], `viewMode`, `settle` [`none` / `steady`], `oracles`, ignoring unknown JSON keys for Stage 2/3 forward compatibility; deterministic frame-indexed blue-noise/jitter seed).
   - Drive per-render-frame camera motion by extending `PoseLockState` (`yaw(k) = yaw0 + k * yawDegPerFrame`), and implement 4 unit-testable pure-Java oracles:
     - **`abaFlicker`**: Monotonic opaque depth drop-out (`S_p(t-1) && z_p(t) == 0`) + **intra-tick color impulse oscillation** (`A -> B -> A` luma spike `>= 24/255` over `>= 64 px` cluster while `gameTick(t) == gameTick(t-k)`, guaranteeing **0% false positives** on 20Hz `.mcmeta` animated water/lava/leaves).
     - **`rotationalHole`**: Exact zero-parallax 2D homography ray tracking $u_{k+m} = K R_{k+m} R_k^T K^{-1} u_k$ inside the leading screen-edge band (`z(u_k, k) == 0 && z(u_{k+m}, k+m) > 1e-6` for $m \in \{1..3\}$, **0% false positives** on jagged mountain skylines).
     - **`flash`**: Whole-frame / tile-cluster black, NaN/Inf, or extreme luma spike outlier across `F9 reload` / Stage-0 texture swaps.
     - **`steadyRef`**: Same-view comparison of moving/post-trigger frames against `settle=steady` reference captures at subsampled poses $p_{k^*}$ (reporting error & frames-to-converge for P3 persistent frustum holes and Stage-2/3 temporal convergence).
3. **JEP 458 Sibling CLI & `TickTrace*` Retirement**:
   - Place `probe`, `e2a-plan`, and `e2a-run` CLI subcommands in sibling `tools/ProbeCommand.java` (loaded automatically by JDK 25 multi-file source launch so `tools/VoxelCDebugCli.java` does not grow) and expose `POST /api/capture/probe` (and `--settle none|steady` on `compare`).
   - Physically retire isolated 20Hz `TickTraceRecorder`, `TickTracePlayer`, `Shift+F6` trace keybind, `/voxelc trace`, and CLI `trace` (`~435 LOC`), preserving 100% of `BookmarkStore`, `UndoSnapshotJournal`, `MinecraftRollbackApplier`, and `ReproBundle*`.

### FR-4: Mechanical Anti-Cheating E2A SOP & 3-Layer Windows 11 Anti-Zombie Teardown
1. **Path-Based Classifier (`e2a-plan`) & Non-Forgeable `e2a_verdict.json`**:
   - `java tools/VoxelCDebugCli.java e2a-plan --base <sha>` deterministically maps changed file globs to mandatory verification lanes (`T-A` `gpuSmoke`+SyncVal, `T-B` `runClientVvl` `probe`+`compare`+`isa`, `T-C` `runClientSyncVal`); agents cannot self-downgrade.
   - `e2a-run` generates an orchestrator UUID `-Dvoxelc.e2a.nonce=<uuid>`; **the live client JVM itself** writes the signed runtime payload (`nonce`, `pid`, `startedAtEpochMs`, `frameIndexRange`, `worldSeed`, `preset`, `syncValEnabled`, `vvlVoxelCErrorCount`, `externalHostWarnings`, oracle verdicts, `maxHotVgpr`, `localMemBytes`, artifact SHA-256), and CLI appends `{gitHead, dirtyDiffSha, teardownVerified}`.
2. **3-Layer Windows 11 Anti-Zombie Teardown**:
   - Keep `instance.json` alive until JVM shutdown hook (fixing `ClientAutomationController:558`).
   - Add an in-client E2A watchdog (active only when `-Dvoxelc.e2a.nonce` is set): hard TTL (`default 600 s`), HTTP idle timeout (`120 s`), and parent-launcher exit hook triggering graceful stop followed by `10 s` `Runtime.halt(2)` fallback.
   - `VoxelCDebugCli shutdown` / `e2a-run` `finally` block verifies `ProcessHandle.of(pid)` (`startInstant` matched within `±5 s`) terminates—escalating to `descendants()` + `destroyForcibly()` and confirming `automation.lock` & ports `26300/26301` are free (`teardownVerified: true`).
3. **Update `conductor/workflow.md` & `.agents/skills/voxelc-render-debug/SKILL.md`**:
   - Explicitly **ban `research` subagents** for Phase E2A verification (mandating `self`), require `e2a-plan` + `e2a_verdict.json` nonce/SHA citation in phase checkpoints, and document the new `probe` / `runClientSyncVal` workflow (removing retired `trace` references).

---

## 3. Non-Functional Requirements

- **NFR-1 (Anti-Bloat Net LOC Cap):** Net production/harness main-source delta across `voxelc-core`, `voxelc-adapter`, `voxelc-debug-core`, `voxelc-debug-fabric`, and `tools/` MUST stay **`<= +450 LOC`** (after retiring `TickTrace*`), with `0` bytes added to release `voxelc.jar` and `0` direct `com.mojang.renderpearl.backend.vulkan.*` imports in `voxelc-debug-fabric`.
- **NFR-2 (Zero Hot-Shader Regression):** `0` changes to production `.slang` shaders; all 17 compute passes keep `LocalMem == 0 B`, `Spill == 0`, and unchanged VGPR counts.
- **NFR-3 (`i7-8700 + GTX 1070` Wall-Clock Budgets):** Lane-1 `gpuSmoke` (with 3-frame unfenced SyncVal) completes in `< 20 s`; warm `runClientVvl` Lane-2 `e2a-run` completes in `<= 120 s`; per-frame `720p` slab copy DMA overhead stays `< 1.0 ms` with `0 B` heap allocation during active burst recording.
- **NFR-4 (Code Quality Gates):** `./gradlew repoAtlas build gpuSmoke`, blocking PMD (`methodReportLevel=80`), and 8-module `npx jscpd < 3%` pass with `0` violations and `0` orphan Minecraft JVMs.

---

## 4. Acceptance Criteria

1. **Red-then-Green Historical Canary Proof (Mandatory Anti-Placebo Gate):**
   - Running Lane-1 unfenced SyncVal against `0bef0d7f` (`world_pre_transfer` + `visBufferRing`) and pre-fix `67578f01` (`visBufferRing`) deterministically **fails Red** with `VoxelC::*` `SYNC-*` hazards, and passes **Green (`0` `VoxelC::*` hazards)** after the 2-slot `visBufferRing` fix on both Lane 1 (`gpuSmoke`) and Lane 3 (`runClientSyncVal`).
   - Synthetic / seeded 1-frame chunk-dropout and leading-edge hole tests deterministically **fail Red** under `TemporalOscilloscope` (`abaFlicker` and `rotationalHole`) while animated water/leaves and jagged mountain skylines produce **`0` false positives**.
2. **Live `voxelc_autotest_terrain` E2A & Determinism Proof:**
   - Warm `e2a-run` on `voxelc_autotest_terrain` (`seed 20260326L`, 4 3D bookmarks + `Y=260` 5-station Sky-Deck `build` & `rollback`) executes stream-in/reload burst + `360°/s` yaw sweep + Vanilla Diff + `/api/shader-isa`, producing a valid nonce-signed `e2a_verdict.json` with `teardownVerified: true` and `0` lingering client PIDs; running the same deterministic `ProbeSpec` twice yields identical frame stat hashes.
3. **Clean Gates & Net LOC Budget:**
   - `TickTraceRecorder` / `TickTracePlayer` and `trace` CLI/keybind/doc references are cleanly removed, net main LOC delta is `<= +450`, and `./gradlew repoAtlas build gpuSmoke` + 8-module `npx jscpd < 3%` pass cleanly.

---

## 5. Out of Scope

- `P6` Rendering Research Workbench (`RGBA32F` progressive Monte Carlo accumulator & Python `.venv` `FLIP`/`2D FFT` scripts — remains frozen until `P3` 128-chunk flight gate completes).
- Web Inspector GUI wipe-sliders, DCEVM Java hot-swap (`P0.5` dropped), or arbitrary keyframe animation scripting DSLs.
