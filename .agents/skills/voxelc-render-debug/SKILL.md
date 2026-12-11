---
name: voxelc-render-debug
description: AI-native closed-loop Vulkan rendering debugging and live E2A verification SOP for VoxelC using tools/VoxelCDebugCli.java, dev-only voxelc-debug-core + voxelc-debug-fabric, JSON scenarios (tools/scenarios/*.json), cold-path N+3 pass capture, single-frame batch pixel X-ray, and headless .voxelc-repro replay.
---

# VoxelC Closed-Loop Rendering Debug SOP

Use this skill whenever diagnosing rendering glitches (holes/moats, LOD patchwork, Arena eviction cracks, UV/atlas offsets, biome tint, cutout alpha, translucent sorting, lighting/AO, Hi-Z culling, or VVL errors) or running live-GPU verification in VoxelC.

> **Architecture & Live-TDD Layering**: All debug harness code lives strictly in dev-only `voxelc-debug-core` + `voxelc-debug-fabric` (**0 B** in release `voxelc.jar`). Every stateful HTTP/CLI call serializes through a FIFO `StatefulActionMutex`. Keep reusable engine primitives and clients (`dev.voxelc.debug.core.client.LiveDebugClient`, analyzers, CLI helpers) generic and unit-tested; write Track-specific live TDD assertions either declaratively in `tools/scenarios/*.json` (`snapshot-status` / `assert-status` / `xray-batch` `asserts` / `fuzz-walk`) or as JUnit 5 `@Tag("liveGpu")` tests importing `LiveDebugClient` instead of adding hardcoded Track probes into `tools/ProbeCommand.java`.

## Non-Negotiable Guardrails

1. **Execution-Capable Subagent Only**: Never run live GPU checks (`gpuSmoke`, `runClientVvl`, `runClientSyncVal`, `runClientWithAgent`) inside a read-only `research` subagent; use `self`.
2. **4-Lane Physical Isolation**: Never mix `validate_sync` into 60Hz sweeps or perf runs, and **never run FPS / host-RT gates under `runClientVvl`** (VVL + `DebugAllocator` skew host timings):
   - **Lane 1 (`./gradlew gpuSmoke`, `< 20s`)**: Headless SyncVal + VVL + VMA zero-leak + live ISA.
   - **Lane 2 (`:voxelc-adapter:runClientVvl`)**: Visual, temporal, semantic, LOD-integrity & `0` VVL/VMA (`720p` warm `voxelc_autotest_terrain`, seed `20260326`).
   - **Lane 3 (`:voxelc-adapter:runClientSyncVal`)**: Capture-OFF `VoxelC::*` synchronization hazard audit (when `e2a-plan` flags `T-C`).
   - **Lane 4 (`:voxelc-adapter:runClientWithAgent`)**: VVL/DebugAllocator/VSync/FPS-cap OFF — **sole valid lane for FPS / host-RT (`e2a-live`)**.
3. **Zero Orphan JVMs & Single GPU Seat**: Launch background clients in a dedicated `IsDaemon: true` task (Windows Job Objects kill child trees when short commands exit) and unconditionally execute `VoxelCDebugCli shutdown` (plus `manage_task kill` on the daemon wrapper if needed) on pass, failure, or timeout. Only one live GPU automation client may run per host across worktrees (enforced fail-fast by `~/.voxelc/gpu-client.lock`); parallel worktrees must stay on headless `L0`–`L2` (`fastTest`/`contractTest`/`replayTrace`/`integrationTest`).
4. **Evidence-First Escalation**: If live telemetry/JFR proves a gate breach is external (GC STW, vanilla server, OS floor) or a flawed premise, report measured data directly instead of retrying or weakening code.
5. **Match Verification to Failure Class**: A single static frame (`diagnose` / `frame-audit` / `compare`) is not sufficient sign-off for streaming, LOD-ring, eviction, temporal, or lifecycle changes—verify across motion and state transitions (`run-scenario` round-trip/sweeps and/or `L1.5 replayTrace`).

## Quick Setup & Warm-Client Lifecycle

Ensure JDK 25 is active on `PATH` (use `./gradlew` on POSIX or `.\gradlew` on Windows PowerShell):

```powershell
# 1. Start warm VVL client in an IsDaemon: true task (writes instance.json for auto-port discovery)
.\gradlew :voxelc-adapter:runClientVvl "-Dvoxelc.automation=true"
# Optional high-RD stress: add "-Dvoxelc.automation.renderDistance=16"

# 2. Wait for world load & dual-pipeline convergence (auto-restores minimized SDL3 windows)
java tools/VoxelCDebugCli.java wait-ready --timeout 180

# 3. Always tear down cleanly when finished (or before relaunching after src/main|src/client Java edits)
java tools/VoxelCDebugCli.java shutdown
```

- Reuse **one warm client** across iterations. Warm automation clients auto-throttle to `10 FPS` after `10s` of inactivity and wake to uncapped `260 FPS` immediately on the next request (`-Dvoxelc.automation.idleThrottleSec=0` disables). For `.slang`-only edits, never reboot Minecraft — use `hot-eval` or `reload`.
- After runtime `.java` edits (`src/main` / `src/client`; `src/test` is ignored), try `java tools/VoxelCDebugCli.java hot-reload` first (uses JBR `-XX:+AllowEnhancedClassRedefinition` via `/api/agent/hot-reload` to swap changed `.class` files in ~2s; add `--reload-shaders` / `--rebuild-sections` when needed). If `hot-reload` exits `3` (`NEEDS_RESTART` — e.g. `@Mixin` edits, startup-only init/Vulkan pool layout changes, or JVM rejection), or before formal Phase E2A sign-off, `shutdown` + relaunch cold. For streaming/arena logic you can also iterate sub-second via `.\gradlew replayTrace`.

## 3-Tier Command Routing Map

Pick the lightest tier that answers your question, matching the failure shape first:
- **Static / Spatial Defects** *(holes, UVs, biome tint, lighting, single-frame VVL/ISA)* -> start with `diagnose`, `frame-audit`, `xray`, or `compare`.
- **Dynamic / Control-Plane & Temporal Defects** *(frame-pacing spikes, slow convergence, eviction/readmit oscillation, moving LOD patchwork, shimmer/ghosting, RD/dimension transitions)* -> start with `run-scenario` (round-trip flight, sharp turns, state transitions) and `L1.5 replayTrace` to inspect queue depth, effective pool occupancy (including deferred frees), and transition trajectories before single-frame X-ray.

### Tier 1 — Daily Fast Iteration (Warm Client, Seconds)

| Command | Use When |
|---|---|
| `hot-reload [--modules m1,m2] [--reload-shaders] [--rebuild-sections] [--dry-run]` | Editing `.java`: incremental compile + JBR DCEVM class swap via `/api/agent/hot-reload` in ~2s without rebooting (exit `3` = `NEEDS_RESTART` on `@Mixin` / unsupported schema). |
| `hot-eval [--pass P] [--bookmark B] [--samples 3] [--append-tsv F]` | Editing `.slang`: single ~3s loop (`reload` + optional `bookmark goto` + zero-copy `profile-passes` + live `/api/shader-isa` + 0-VVL/0-spill gate). Pass `--no-reload` to sample without recompiling. |
| `run-scenario <preset\|file.json> [--only ids] [--list] [--launch] [--rd N] [--seed N] [--export-repro-on-fail] [--debug-view-on-fail VIEW]` | On-demand JSON regression & exploratory suites chaining bookmarks, poses (incl. optical `zoomFactor`), `snapshot-status` + `assert-status`, `xray-batch` declarative `asserts`, roundtrip `flight`, seeded `fuzz-walk`, `frame-audit` (incl. `strict360`), and probes. |
| `reload` | Recompile disk `.slang`, await PSO swap + ISA refresh, assert `0` new VVL errors. |

*`run-scenario` presets (`tools/scenarios/`):* `quick_smoke` (`<5s`), `u1_watertight`, `forest_roundtrip_rd16`, `seeded_fuzz_explore`. Failure flags: `--export-repro-on-fail` (headless `.voxelc-repro` bundle) and `--debug-view-on-fail <view>` (e.g., `geometry_lod`).

### Tier 2 — Single-Point Visual, Pixel & Timing Triage

| Command | Use When |
|---|---|
| `diagnose [--samples 3]` | First look at a broken scene: `agent_summary.json` (status, top-5 GPU sub-passes, alerts, center X-ray) + `<= 1280px` coordinate-ruled `preview_ruled.png`. |
| `frame-audit [--strict] [--strict360] [--xray-first]` | Single-frame full-screen `VIS_BUFFER` + `SECTION_METAS` + `R0_xz` transition-band & LOD-integrity check (`--strict360` disables the `RD>=24` behind-camera frustum waiver; `--xray-first` auto-X-rays the first defect at native viewport coordinates). |
| `compare --baseline vanilla\|golden\|save-golden [--no-auto-xray]` | Pixel diff against live Vanilla or golden PNG (`diff_report.json` -> `crop_cluster_1.png` 8x triplet -> `diff_llm_overview.png` + Top-2 auto-XRay). |
| `xray center \| <x> <y> [--patch] \| --pixels x1,y1;x2,y2 [--gpu-only]` | Root-cause exact pixels (GPU `VisBuffer` + `QuadData` + light + biome + material). Use `--pixels ... --gpu-only` for single-frame multi-pixel batch X-ray. |
| `profile-passes [--samples 5]` / `isa [--pass P]` | Zero-copy `min/median/p90` GPU pass timings (never benchmark using `stage_strip`) and live driver VGPR/SGPR/spill/LDS table. |
| `capture --view <mode\|all> \| --tier stage_strip [--roi x,y,w,h] [--ruler]` | Export DebugViews or cold-path N+3 pass stages (`--hand` for Hand sub-frame). |
| `crop <png> --roi x,y,w,h [--zoom 8]` | Zero-GPU offline nearest-neighbor ROI crop with 1px grid and ruler. |
| `goto` / `bookmark` / `scenario` / `world` / `cmd` / `testbench` / `rollback` | Position camera (`terrain_overlook`, `terrain_canopy`, `terrain_cave`, `terrain_aerial_y320`), apply 8 presets (`ScenarioPresetCatalog`), mutate blocks/items, build 5-station testbench, and losslessly `rollback`. |
| `export-repro [--label L] [--mode SCRUBBED_CI\|LOCAL_EXACT]` | Capture a `< 2s` headless `.voxelc-repro` regression bundle for `L1.5` replay. |

### Tier 3 — Formal Phase E2A Sign-Off (Cold Teardown + Signed Verdicts)

| Command | Use When |
|---|---|
| `e2a-plan --base <sha>` | Deterministically maps changed files to mandatory lanes (`T-A` / `T-B` / `T-C` / `T-P`). |
| `probe [--frames 32 --yaw-rate 6]` | Zero-stall `720p` single-slab temporal oscilloscope (`abaFlicker`, `rotationalHole`, `flash`, `steadyRef`). |
| `e2a-run [--warm-iter] [--scene a..e] [--rd N] [--no-fail-fast]` | Lane-2 VVL formal matrix (yaw sweep + fixed/seeded flight + 5-scene watertight + ISA + verified PID teardown -> `e2a_verdict.json`). Use `--warm-iter` during interactive iteration; reserve cold full run for phase sign-off. |
| `e2a-live [--mode warm\|cold] [--quick] [--roundtrip] [--strict-arena] [--reuse-running --keep-running]` | Lane-4 VVL-free moving-world perf gate (30 m/s flight + 360° sweep + Y=400 dive -> `e2a_live_verdict.json`; pre-flight fail-fast on VGPR/localMem/VSync/VVL; `--strict-arena` hard-fails on any Arena pause or LOD 0 pressure eviction). |
| `verify-verdict [path] [--nonce U]` | Mechanically checks `e2a_live_verdict.json` / `e2a_verdict.json` (`passed`, `gitHead == HEAD`, `dirtyDiffSha`, `teardownVerified`, `!perturbedByVvl`, `!enableVsync`, uncapped `maxFps`). |
| `watertight-probe` / `semantic-probe` / `p33-probe` | Focused standalone runners for the U1 5-scene watertight, `B1–B3` material, and `P3.3` continuity oracles (for new suites prefer `run-scenario` JSON presets). |
