---
name: voxelc-render-debug
description: >-
  VoxelC closed-loop Vulkan rendering debugging and live 4-lane GPU verification (L3/L3-perf)
  via tools/VoxelCDebugCli.java, dev-only voxelc-debug-core/fabric, JSON scenarios, N+3 cold
  capture, batch pixel X-ray, DCEVM hot-reload, and .voxelc-repro replay.
  Use when diagnosing live rendering glitches, running hot-eval/hot-reload, or executing L3/L3-perf
  GPU sign-off; do not trigger for pure headless L0/L1 unit tests or non-VoxelC projects.
---

# VoxelC Closed-Loop Rendering Debug & Live Verification

All debug harness code lives strictly in dev-only `voxelc-debug-core` + `voxelc-debug-fabric` (**`0 B`** in release `voxelc.jar`), serialized via `StatefulActionMutex`. Write new Track-specific live assertions declaratively in `tools/scenarios/*.json` or as `@Tag("liveGpu")` JUnit 5 tests using `LiveDebugClient` rather than hardcoding one-off probes into `tools/ProbeCommand.java`.

## 1. Hard Guardrails (Non-Negotiable)

1. **Execution-Capable Subagent Only**: Delegate `gpuSmoke`, `runClientVvl`, `runClientSyncVal`, and `runClientWithAgent` strictly to execution-capable `self` subagents — never read-only `research`.
2. **4-Lane Physical Isolation**: Never mix `validate_sync` into 60Hz sweeps or perf runs, and **never measure FPS or host-RT gates under `runClientVvl`** (VVL + `DebugAllocator` skew timings):
   - **Lane 1 (`gpuSmoke`, `< 20s`)**: Headless SyncVal + VVL + VMA zero-leak + live driver ISA.
   - **Lane 2 (`:voxelc-adapter:runClientVvl`)**: Visual, temporal, semantic, LOD-integrity & `0` VVL/VMA (`720p` warm `voxelc_autotest_terrain`, seed `20260326`).
   - **Lane 3 (`:voxelc-adapter:runClientSyncVal`)**: Capture-OFF `VoxelC::*` SyncVal hazard audit (when `e2a-plan` flags `T-C`).
   - **Lane 4 (`:voxelc-adapter:runClientWithAgent`, `L3-perf`)**: VVL / `DebugAllocator` / `VSync` / `maxFps` OFF — **sole valid lane for FPS / host-RT (`e2a-live`)**.
3. **Zero Orphan JVMs & Single GPU Seat**: Launch live clients in a dedicated `IsDaemon: true` task (Windows Job Objects kill child trees when short commands exit) and always run `npm run debug:cli -- shutdown` on pass, failure, or timeout (never kill unverified PIDs). Host allows strictly one live GPU client across worktrees (`~/.voxelc/gpu-client.lock`); parallel worktrees stay on headless `L0`–`L2`.
4. **Match Verification to Failure Class**: Never sign off streaming, LOD-ring, eviction, temporal, or lifecycle changes from one static frame (`diagnose`/`compare`) — verify across motion and state transitions (`run-scenario` round-trip/sweeps and/or `L1.5 replayTrace`).
5. **Evidence-First Escalation**: If live telemetry/JFR proves a gate breach comes from external noise (GC STW, vanilla server, OS floor) or a broken premise, stop and report the measured data instead of retrying or weakening gates.

## 2. Warm-Client Lifecycle & Fast Iteration

Use `node ./scripts/run-gradle.mjs` and `npm run debug:cli -- <subcommand>` (both auto-detect JDK 25 from `AGENTS.local.md`; direct `java tools/VoxelCDebugCli.java` works when JDK 25 is already on `PATH`):

```powershell
# 1. Start one warm client in an IsDaemon: true task (writes instance.json for auto-port discovery)
# Lane 2 (visual / temporal / 0-VVL):
node ./scripts/run-gradle.mjs :voxelc-adapter:runClientVvl "-Dvoxelc.automation=true"
# Lane 4 (L3-perf / hot-eval timing, VVL & DebugAllocator OFF):
node ./scripts/run-gradle.mjs :voxelc-adapter:runClientWithAgent "-Dvoxelc.automation=true"
# Optional high-RD stress: add "-Dvoxelc.automation.renderDistance=16"

# 2. Wait for world convergence (auto-restores minimized SDL3 windows)
npm run debug:cli -- wait-ready --timeout 180

# 3. Always tear down cleanly when done (or before cold sign-off)
npm run debug:cli -- shutdown
```

- **Reuse one warm client**: Idle clients auto-throttle to `10 FPS` after `10s` and wake uncapped immediately on the next request (`-Dvoxelc.automation.idleThrottleSec=0` disables).
- **`.slang`-only edits**: Never reboot Minecraft — run `hot-eval` or `reload` (~3s).
- **Runtime `.java` edits** (`src/main` / `src/client`): Run `npm run debug:cli -- hot-reload` first (JBR DCEVM class swap in ~2s; add `--reload-shaders` / `--rebuild-sections` as needed). If it exits `3` (`NEEDS_RESTART` — `@Mixin`, startup pool layout, or JVM rejection), or before formal Phase E2A sign-off, `shutdown` and relaunch cold.

## 3. Command Routing (Pick the Lightest Tier That Answers the Question)

- **Static / spatial defects** *(holes, UVs, tint, lighting, single-frame VVL/ISA)* -> start with `diagnose`, `frame-audit`, `xray`, or `compare`.
- **Dynamic / control-plane / temporal defects** *(pacing spikes, eviction oscillation, moving LOD patchwork, shimmer/ghosting, RD/dimension transitions)* -> start with `run-scenario` and `L1.5` `node ./scripts/run-gradle.mjs replayTrace`.

### Tier 1 — Daily Warm-Client Loop (Seconds)
| Subcommand (`npm run debug:cli -- ...`) | Purpose |
| :--- | :--- |
| `hot-reload [--modules m1,m2] [--reload-shaders] [--rebuild-sections] [--dry-run]` | Incremental compile + DCEVM class swap (~2s; exit `3` = `NEEDS_RESTART`). |
| `hot-eval [--pass P] [--bookmark B] [--samples 3] [--append-tsv F] [--no-reload]` | Single ~3s shader loop (`reload` + pose + zero-copy `profile-passes` + live `/api/shader-isa` + 0-VVL/0-spill gate). |
| `run-scenario <preset\|file.json> [--only ids] [--list] [--launch] [--rd N] [--seed N] [--export-repro-on-fail] [--debug-view-on-fail VIEW]` | Declarative JSON suites (`tools/scenarios/`: `quick_smoke`, `u1_watertight`, `forest_roundtrip_rd16`, `seeded_fuzz_explore`, `lod_residency_oracles`, `lod_visual_seam_oracles`, `cold_backward_frontier`, `cold_random_amplified_flight`). |
| `reload` | Recompile disk `.slang`, await PSO swap + ISA refresh, assert `0` new VVL errors. |

### Tier 2 — Single-Point Visual, Pixel & Timing Triage
| Subcommand | Purpose |
| :--- | :--- |
| `diagnose [--samples 3]` | First look: `agent_summary.json` (status, top-5 passes, alerts, center X-ray) + ruled preview PNG. |
| `frame-audit [--strict] [--strict360] [--xray-first]` | Full-screen `VIS_BUFFER` + `SECTION_METAS` + `R0_xz` transition-band & LOD-integrity check (`--xray-first` auto-X-rays first defect). |
| `compare --baseline vanilla\|golden\|save-golden [--no-auto-xray]` | Pixel diff vs Vanilla/golden (`diff_report.json` + 8x crop + Top-2 auto-XRay). |
| `xray center \| <x> <y> [--patch] \| --pixels "x1,y1;x2,y2" [--gpu-only]` | Exact GPU pixel root-cause (`VisBuffer` + `QuadData` + light/biome/material; `--pixels` also accepts `\|` or `:` separators to avoid PowerShell `;` splitting). |
| `profile-passes [--samples 5]` / `isa [--pass P]` | Zero-copy `min/median/p90` GPU pass timings (never benchmark via `stage_strip`) and live driver ISA table. |
| `capture --view <mode\|all> \| --tier stage_strip [--roi x,y,w,h] [--ruler] [--hand]` | DebugViews or cold-path N+3 pass stages. |
| `crop <png> --roi x,y,w,h [--zoom 8]` | Pure-offline nearest-neighbor ROI crop with 1px grid & ruler. |
| `goto` / `bookmark` / `scenario` / `world` / `cmd` / `testbench` / `rollback` | Camera/preset control, 5-station testbench, and lossless rollback. |
| `export-repro [--label L] [--mode SCRUBBED_CI\|LOCAL_EXACT]` | Export `< 2s` headless `.voxelc-repro` regression bundle for `L1.5` replay. |

### Tier 3 — Formal Phase E2A Sign-Off (Domain-Scoped + Auto-Escalation + Signed Verdicts)
| Subcommand | Purpose |
| :--- | :--- |
| `e2a-plan [--base <sha>] [--files <p1,p2>] [--full]` | Fail-closed change-domain & 4-lane classifier (`OFFLINE`/`SHADER_OPTICS`/`STREAM1_ENTITY`/`LOD_STREAMING`/`SYNC_GRAPH`/`PERF_HOTPATH`/`FULL`; unknown top-level dirs or `>= 3` GPU domains trigger `FULL`; `--full` forces all lanes). |
| `probe [--frames 32 --yaw-rate 6]` | Zero-stall `720p` single-slab temporal oscilloscope (`abaFlicker`, `rotationalHole`, `flash`, `steadyRef`). |
| `e2a-run --nonce <uuid> [--profile <domain\|full>] [--full] [--auto-escalate] [--warm-iter] [--scene a..e] [--rd N] [--no-fail-fast]` | Cold Lane-2 VVL matrix (auto-launches & shuts down client unless `--reuse-running`/`--warm-iter`) -> `build/reports/e2a/e2a_verdict.json` (`profile`, `executedSuites`, `escalation`); `--auto-escalate` expands a failing scoped run in-place to `FULL` without rebooting, while cross-lane anomalies emit structured `escalation` JSON for sequential handoff. |
| `e2a-live --nonce <uuid> [--mode warm\|cold] [--quick] [--roundtrip] [--strict-arena] [--reuse-running --keep-running]` | Cold Lane-4 VVL-free moving-world perf gate (auto-launches & shuts down client unless `--reuse-running`) -> `build/reports/e2a/e2a_live_verdict.json` + raw `frames.csv` + `env.json` (honest 3-state exit `0`/`1`/`2`). |
| `verify-verdict <path> --nonce <uuid> [--base <sha>]` | Tamper & anti-cheat check (`--nonce` mandatory; `<path>` defaults to `build/reports/e2a/e2a_live_verdict.json`, pass `build/reports/e2a/e2a_verdict.json` for Lane 2; pass `--base <sha>` to mechanically verify scoped `profile` covers all changed domains — omitting `--base` requires `fullMatrix=true`; rejects unresolved `escalation`). |
| `watertight-probe` / `semantic-probe` / `p33-probe` | Standalone U1 5-scene watertight, `B1–B3` material, and `P3.3` continuity oracles (prefer `run-scenario` JSON for new suites). |
